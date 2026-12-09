// libstep_global.so —— 全局步频 + 步态加速度合成原型（Phase 1 v2）
//
// 运行位置：system_server 进程（由 LSPosed global 作用域注入的模块 Kotlin 入口加载）。
// 目标：hook android::SensorService::SensorEventConnection::sendEvents（libsensorservice.so，
//       所有 App 传感器事件写入 BitTube 前的唯一汇聚点）。
//
// 【一致性设计——所有模拟通道由同一个标量时钟导出】
//   与 patched-source SensorStepHooker.calculateCurrentStepsFloat 公式对应（原型为无噪声形式）：
//     stepsAt(ts) = baseSteps + cadenceSpm/60 × max(0, ts − startTimestampNs)/1e9   [行走中]
//   - STEP_COUNTER(19)   → u64 = ⌊stepsAt(event.ts)⌋
//   - STEP_DETECTOR(18)  → walking 时置 1.0f（真事件跟随；静止期无真事件可改写，注入式
//     补发为 v1.1 待办，检步 handle 已实测：一加 0xb5/计步 0xbf）
//   - ACCELEROMETER(1)   → 重力EMA + 步态振荡，φ = stepsAt(ts)（步为单位，冲击峰锁定整数步）
//   - LINEAR_ACCEL(10)   → 纯步态振荡（无重力）
//   一致性推论（由同一 stepsAt 导出，必然互洽）：
//     计步增长率 = cadence 步/分；加速度基频 = cadence/60 Hz；步幅隐含值 = speed×60/cadence。
//
// 【换挡重锚契约】(baseSteps, startTimestampNs) 定义一个积分纪元。cadence/speed 变化时，
//   调用方必须以 (当前步数, 当前时刻) 重锚，否则步数会按新 cadence 重积分整段 elapsed
//   而跳变（与主工程 realismSession 线性语义一致；主工程由 start_timestamp 变更触发
//   stepBase 续接）。Phase 2 的 SystemStepNativeHooker 负责该重锚。
//
// 【作用域】加速度合成仅在「路线模拟开启且行走中（speed>0.05）」时全局改写（用户决策：
//   开启期间不影响使用）；关闭或静止时完全直通——与 App「静态定位绝不推送步频/加速度」一致。
//
// 【幂等性——threadLoop 对同一 tick 的所有连接复用同一 buffer】
//   以 (buffer 指针, count, 首事件时间戳) 识别 tick 身份，同一 tick 只改写一次：
//   ① 防止重力 EMA 吞进自己上一轮的合成值（反馈污染）；② 噪声对每个物理事件恒定。
//   SensorService 分发为单线程（threadLoop），无并发写。
//
// 符号（一加 PJZ110/PKG110 ColorOS16 实测，.gnu_debugdata mini-symtab，dlsym 不可行）：
//   sendEvents = _ZN7android13SensorService21SensorEventConnection10sendEventsEPK15sensors_event_tmPS2_PKNS_2wpIKS1_EE
// 引擎：vendored libshadowhook.so 2.0.1（hook_sym_name 搜索序 .dynsym→.symtab→.gnu_debugdata）。

#include <jni.h>
#include <dlfcn.h>
#include <android/log.h>
#include <atomic>
#include <chrono>
#include <mutex>
#include <thread>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <ctime>
#include <string>
#include <vector>

#include "xdl.h"

#define TAG "LocationSpoofer"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

#ifndef RTLD_NODELETE
#define RTLD_NODELETE 0x01000
#endif

namespace {

// 3.0.65：把本库钉在进程里（RTLD_NODELETE）。
// LSPosed 在模块 App 被更新后会就地重载模块。旧映射若被卸载，而 libsensorservice 里仍留着
// 指向它 trampoline 的内联 hook —— 下一次传感器事件就会跳进已释放内存，system_server 直接崩
// （3.0.64 真机日志：更新 APK → 热重载 → lsp-hook-failed → 20 秒后 system_server 换 pid）。
// 钉住映射后，旧 hook 在进程生命周期内始终有效；新 APK 的实例会识别出热重载并跳过二次 hook。
static std::atomic<bool> g_pinned{false};

void pinSelf(const char* tag) {
    bool expected = false;
    if (!g_pinned.compare_exchange_strong(expected, true)) return;
    Dl_info info{};
    if (dladdr(reinterpret_cast<void*>(&pinSelf), &info) == 0 || info.dli_fname == nullptr) {
        LOGW("pinSelf(%s): dladdr failed", tag);
        return;
    }
    void* h = dlopen(info.dli_fname, RTLD_NOW | RTLD_NODELETE);
    if (h == nullptr) {
        LOGW("pinSelf(%s): dlopen NODELETE failed for %s", tag, info.dli_fname);
    } else {
        LOGI("pinSelf(%s): pinned %s", tag, info.dli_fname);
    }
}


// ---- shadowhook 2.0.1 C API ----
using shadowhook_init_fn = int (*)(int /*shadowhook_mode_t*/, bool debuggable);
using shadowhook_hook_sym_name_callback_fn = void* (*)(const char* lib_name, const char* sym_name,
                                                       void* new_addr, void** orig_addr,
                                                       void (*hooked)(int error_number,
                                                                      const char* lib_name,
                                                                      const char* sym_name,
                                                                      void* sym_addr, void* new_addr,
                                                                      void* orig_addr, void* arg),
                                                       void* hooked_arg);
using shadowhook_get_errno_fn = int (*)(void);
using shadowhook_to_errmsg_fn = const char* (*)(int);

constexpr int SHADOWHOOK_MODE_UNIQUE = 1;
constexpr int SHADOWHOOK_ERRNO_PENDING = 1;

// ---- sensors_event_t 布局（LP64，总 104 字节）----
constexpr int32_t TYPE_ACCEL = 1;
constexpr int32_t TYPE_LINEAR = 10;
constexpr int32_t TYPE_STEP_DETECTOR = 18;
constexpr int32_t TYPE_STEP_COUNTER = 19;
// 3.0.87：OPPO/ColorOS 私有的「每分钟步数」传感器（qti.sensor.pedometer_minute）。
// 语义 = 过去 60 秒走过的步数，与 step_counter（累计）和 step_detector（每次一步）
// 构成三角交叉校验。只改前两者而放着它不管，读它的 App 就会看到
// 「累计步数在涨、每分钟步数还是真实值」的自相矛盾，进而判定数据异常。
constexpr int32_t TYPE_PEDO_MINUTE = 33171034;
constexpr uint64_t SENSORS_EVENT_SIZE = 104;
constexpr uint64_t OFF_TYPE = 8;
constexpr uint64_t OFF_TIMESTAMP = 16;
constexpr uint64_t OFF_VALUE = 24;

constexpr const char* TARGET_LIB = "libsensorservice.so";
constexpr const char* SEND_EVENTS_MANGLED =
    "_ZN7android13SensorService21SensorEventConnection10sendEventsEPK15sensors_event_tmPS2_PKNS_2wpIKS1_EE";

// ---- 配置锚点（nativeConfigure 写入；分发线程只读）----
struct Config {
    std::atomic<bool> active{false};
    std::atomic<int64_t> startNs{0};         // 与 App config.start_timestamp 同源（BOOTTIME 域）
    std::atomic<uint64_t> baseStepsX1e6{0};  // baseSteps × 1e6
    std::atomic<uint64_t> cadenceX1e6{0};    // cadenceSpm × 1e6
    std::atomic<uint64_t> speedX1e6{0};      // speedMs × 1e6
};
Config gConfig;

// 冻结值：静止（speed≤0.05）时保持的步数。行走中每个 tick 更新；nativeConfigure 重置为 base。
std::atomic<uint64_t> gLastStepsX1e6{0};

// 3.0.68：活动租约截止时刻（CLOCK_BOOTTIME ns，0=不限制）
std::atomic<int64_t> gLeaseUntilNs{0};

// B1 锚定偏移（×1e6）：真实计数器值 - 仿真值，首事件建立；会话结束（active=false）复位
std::atomic<int64_t> gAnchorOffsetX1e6{0};
std::atomic<bool> gAnchorSet{false};

// 3.0.68：租约截止时刻（CLOCK_BOOTTIME 纳秒；0 = 无租约，视为有效）。
// 用途是把「App 已经不在了」这件事下沉到 native 判定，这样即便 Kotlin 侧再也不会被调用
// （App 被杀 / 模块热重载 / 配置推送线程死了），步数也会在租约到期的那一刻停在冻结值上，
// 而不是拿着最后一次 speed 一直涨到下次重启。
inline bool leaseValidAt(int64_t tsNs) {
    const int64_t lease = gLeaseUntilNs.load(std::memory_order_relaxed);
    return lease <= 0 || tsNs < lease;
}

inline bool walkingNowAt(int64_t tsNs) {
    return leaseValidAt(tsNs) &&
           gConfig.active.load(std::memory_order_relaxed) &&
           gConfig.cadenceX1e6.load(std::memory_order_relaxed) > 0 &&
           gConfig.speedX1e6.load(std::memory_order_relaxed) > 50000;
}

// 当前应显示的步数：行走中按锚点公式外推，静止时冻结在最后值（对应 App 冻结语义）。
// 3.0.68：用 walkingNowAt(ts) —— 租约到期后即便配置里 active/speed 还是旧值，
// 也立刻停在冻结值上（App 被杀掉、模块再也没被调用时的最后一道闸）。
inline double currentStepsAt(int64_t tsNs) {
    if (!walkingNowAt(tsNs)) {
        return gLastStepsX1e6.load(std::memory_order_relaxed) / 1e6;
    }
    const double base = gConfig.baseStepsX1e6.load(std::memory_order_relaxed) / 1e6;
    const int64_t start = gConfig.startNs.load(std::memory_order_relaxed);
    const double cadence = gConfig.cadenceX1e6.load(std::memory_order_relaxed) / 1e6;
    const double elapsedSec = static_cast<double>(tsNs - start) / 1e9;
    const double s = elapsedSec <= 0.0 ? base : base + cadence / 60.0 * elapsedSec;
    gLastStepsX1e6.store(static_cast<uint64_t>(s * 1e6), std::memory_order_relaxed);
    return s;
}

int64_t bootNowNs() {
    timespec ts{};
    clock_gettime(CLOCK_BOOTTIME, &ts);  // 与事件时间戳（elapsedRealtimeNanos）同域
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + ts.tv_nsec;
}

// ---- 统计 ----
std::atomic<uint64_t> gStatEvents{0}, gStatStepRe{0}, gStatAccel{0};
// 3.0.63：按类型「看到过多少事件」（不论是否激活、是否改写）。
// 用来区分三种情况：①目标 App 根本没读传感器（全是 0）②读了但类型不在我们改写的范围（other 涨）
// ③读了也在改写范围（counter/accel 涨但 App 步数不动 → 投递或 App 侧问题）。
std::atomic<uint64_t> gSeenCounter{0}, gSeenAccel{0}, gSeenOther{0};
// sendEvents 被调用的次数（tick 数），与 gStatEvents（事件总数）配合看每次带几个事件
std::atomic<uint64_t> gStatTicks{0};

void countSeenType(int32_t type) {
    if (type == TYPE_STEP_COUNTER) {
        gSeenCounter.fetch_add(1, std::memory_order_relaxed);
    } else if (type == TYPE_ACCEL || type == TYPE_LINEAR) {
        gSeenAccel.fetch_add(1, std::memory_order_relaxed);
    } else if (type != TYPE_STEP_DETECTOR && type != TYPE_PEDO_MINUTE) {
        // 检步事件由 gStatDetRe 单独统计，pedo_minute 由 gStatPedo 单独统计，这里不重复计
        gSeenOther.fetch_add(1, std::memory_order_relaxed);
    }
}
// 3.0.63：检步（STEP_DETECTOR）节流统计。detRe=收到的真实检步事件数，
// detPass=放行为 1 的 beat 数。两者差距 = 被节流掉的事件（虚拟机上会很大）。
std::atomic<uint64_t> gStatDetRe{0}, gStatDetPass{0};
// 3.0.87：pedo_minute 改写次数 + 最后一次「在走」的时间戳（用于停下来后 60 秒线性衰减）。
std::atomic<uint64_t> gStatPedo{0};
std::atomic<int64_t> gLastWalkNs{0};
// 上一个放行的 beat 时间戳（BOOTTIME ns）；-1 表示本次会话还没放行过
std::atomic<int64_t> gLastBeatNs{-1};

// 3.0.70：上一个放行的 beat 对应的「仿真步整数边界」序号；-1 表示本次会话还没放行过。
//
// 3.0.63 用时间窗节流（`ts - last >= period * 8/10`），那个 80% 容差等于默许
// 1/0.8 = 1.25 倍超发：用户设 240 步/分，App 数出来正好 300 步/分
// （真机反馈「步频异常，300+，正常应该 100-200」）。时间容差还会随事件抖动越跑越偏。
// 改成整数边界认领后，60 秒里放行的 beat 数 == 仿真步频值，结构上不可能超发。
std::atomic<int64_t> gLastBeatStepIdx{-1};

// ---- 步态波形：φ 单位 = 步；冲击峰锁定整数步（触地），左右脚周期 2 步 ----
struct Vec3 {
    float x, y, z;
};

inline float fastNoise(uint64_t idx) {
    const double x = std::fmod(idx * 0.6180339887498949, 1.0);
    return static_cast<float>(x) * 2.0f - 1.0f;
}

Vec3 gaitOscillation(double phaseSteps, double speed, uint64_t eventIdx) {
    const double twoPi = 6.283185307179586;
    const double av = 1.2 + 1.8 * speed;  // 走 1.4→3.7 / 慢跑 2.8→6.2 / 快跑 5→10.2 m/s²
    const double al = 0.30 * av;
    const double af = 0.45 * av;
    const double p2 = twoPi * phaseSteps;
    const double v = std::cos(p2) + 0.35 * std::cos(2.0 * p2 + 0.6);  // 峰值 φ=0（触地）
    const double l = std::sin(twoPi * phaseSteps * 0.5);              // 周期 2 步：左/右
    const double f = std::sin(p2 + twoPi / 3.0);
    const float n = 0.08f * static_cast<float>(av) * fastNoise(eventIdx);
    return Vec3{static_cast<float>(af * f) + n, static_cast<float>(al * l) + n * 0.7f,
                static_cast<float>(av * v) + n};
}

// 重力低通估计（只吃真实 ACCEL 样本；剔除冲击峰）
std::atomic<int64_t> gGravX{0}, gGravY{0}, gGravZ{0}, gGravInit{0};

void updateGravityEstimate(const float* a) {
    const float mag = std::sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2]);
    if (mag < 7.0f || mag > 12.0f) return;
    constexpr float alpha = 0.004f;
    if (gGravInit.load(std::memory_order_relaxed) == 0) {
        gGravX.store(static_cast<int64_t>(a[0] * 1e6), std::memory_order_relaxed);
        gGravY.store(static_cast<int64_t>(a[1] * 1e6), std::memory_order_relaxed);
        gGravZ.store(static_cast<int64_t>(a[2] * 1e6), std::memory_order_relaxed);
        gGravInit.store(1, std::memory_order_relaxed);
        return;
    }
    auto mix = [](std::atomic<int64_t>& slot, float cur) {
        const double old = slot.load(std::memory_order_relaxed) / 1e6;
        slot.store(static_cast<int64_t>((old + alpha * (cur - old)) * 1e6),
                   std::memory_order_relaxed);
    };
    mix(gGravX, a[0]);
    mix(gGravY, a[1]);
    mix(gGravZ, a[2]);
}

Vec3 gravityVec() {
    return Vec3{static_cast<float>(gGravX.load(std::memory_order_relaxed) / 1e6),
                static_cast<float>(gGravY.load(std::memory_order_relaxed) / 1e6),
                static_cast<float>(gGravZ.load(std::memory_order_relaxed) / 1e6)};
}

inline Vec3 cross3(const Vec3& a, const Vec3& b) {
    return Vec3{a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x};
}
inline float dot3(const Vec3& a, const Vec3& b) { return a.x * b.x + a.y * b.y + a.z * b.z; }
inline Vec3 scale3(const Vec3& a, float s) { return Vec3{a.x * s, a.y * s, a.z * s}; }
inline Vec3 add3(const Vec3& a, const Vec3& b) { return Vec3{a.x + b.x, a.y + b.y, a.z + b.z}; }
inline float len3(const Vec3& a) { return std::sqrt(dot3(a, a)); }

// ---- tick 身份识别（见文件头【幂等性】）----
std::atomic<const void*> gTickBuf{nullptr};
std::atomic<uint64_t> gTickCount{0};
std::atomic<int64_t> gTickFirstTs{0};
// 3.0.63：本 tick 过滤后实际保留的事件数（检步节流时 < gTickCount）。
// 同一 tick 会被多个连接重复调用，改写只做一次，因此「保留数」和过滤后的副本也必须被复用，
// 否则被丢掉的多余检步事件会从第二个及之后的连接原样漏给 App。
std::atomic<uint64_t> gTickKeptCount{0};
std::atomic<bool> gTickFiltered{false};
// 过滤副本（SensorService 分发是单线程 threadLoop，thread_local 足够且无锁开销）
thread_local std::vector<uint8_t> gTickFilteredBuf;

// ---- hook 本体：sendEvents(this, buffer, count, scratch, mapFlush) → status_t ----
using SendEventsFn = int (*)(void* self, const uint8_t* buffer, uint64_t count, uint8_t* scratch,
                             const void* mapFlush);
SendEventsFn g_origSendEvents = nullptr;

// ---- LSPosed 官方 Native API（主引擎；shadowhook 的 linker 模块不支持 ColorOS16，降级为备用）----
// 契约见 LSPosed 源码 core/jni/native_api.{h,cpp}：模块在 META-INF/xposed/native_init.list 登记
// 本库名，LSPosed 钩 do_dlopen 按路径后缀命中后调用本库导出的 native_init 下发 hook_func。
typedef int (*HookFunType)(void* func, void* replace, void** backup);
typedef int (*UnhookFunType)(void* func);
typedef void (*NativeOnModuleLoaded)(const char* name, void* handle);
typedef struct {
    uint32_t version;
    HookFunType hook_func;
    UnhookFunType unhook_func;
} NativeAPIEntries;

HookFunType g_lspHook = nullptr;
std::atomic<bool> g_hookInstalled{false};
std::atomic<bool> gShutdown{false};

// 连接跟踪的构造/析构备份（每个被钩符号独立 trampoline）
void* g_origCtor[4] = {nullptr, nullptr, nullptr, nullptr};
void* g_origDtor[2] = {nullptr, nullptr};
using DtorFn = void (*)(void*);

void ctorHook1(void* self, void* a1, uint32_t uid, void* a3, void* a4, void* a5, void* a6, void* a7);
void ctorHook2(void* self, void* a1, uint32_t uid, void* a3, void* a4, void* a5, void* a6, void* a7);
void ctorHook3(void* self, void* a1, uint32_t uid, void* a3, void* a4, void* a5, void* a6, void* a7);
void ctorHook4(void* self, void* a1, uint32_t uid, void* a3, void* a4, void* a5, void* a6, void* a7);
void dtorHook1(void* self);
void dtorHook2(void* self);

int my_sendEvents(void* self, const uint8_t* buffer, uint64_t count, uint8_t* scratch,
                  const void* mapFlush);

// xdl 符号解析：与 shadowhook 原始查找链一致 —— xdl_sym(.dynsym) → xdl_dsym(.symtab/.gnu_debugdata)。
// 目标符号只在 .gnu_debugdata mini-symtab 中，缺第二步永远找不到（验证轮抓出的 bug）。
void* resolveSendEventsByXdl() {
    void* h = xdl_open(TARGET_LIB, XDL_DEFAULT);
    if (h == nullptr) {
        LOGE("xdl_open %s failed", TARGET_LIB);
        return nullptr;
    }
    void* sym = xdl_sym(h, SEND_EVENTS_MANGLED, nullptr);
    if (sym == nullptr) sym = xdl_dsym(h, SEND_EVENTS_MANGLED, nullptr);
    xdl_close(h);
    if (sym == nullptr) LOGE("xdl: %s not found in dynsym/dsym", SEND_EVENTS_MANGLED);
    return sym;
}

// 用 LSPosed hook_func 完成挂钩；0=成功，-1=符号/库未就绪，-2=hook 调用失败
// 钩 SensorEventConnection 构造/析构跟踪目标连接，注入线程按步频将合成 STEP_COUNTER
// 事件经原 sendEvents 写入各连接（客户端按未注册句柄丢弃，无目标外的可见副作用）。
// 原作者商业引擎同构（其 ctor 钩子×4 + configureAccelerationPeriod 即此用途）。

std::mutex gConnMutex;
constexpr int MAX_TRACKED_CONNECTIONS = 96;
// 3.0.58：连接跟踪+注入停用开关（见 tryHookViaLsp 内注释；3.0.59 凭崩溃证据重设计后再开）
constexpr bool ENABLE_CONNECTION_INJECTION = false;
void* gConnections[MAX_TRACKED_CONNECTIONS];
uint32_t gConnUids[MAX_TRACKED_CONNECTIONS];
int gConnCount = 0;
std::atomic<int> gStepHandle{-1};          // 设备上 STEP_COUNTER 的真实句柄（Kotlin 经系统 SensorManager 提供）
std::atomic<bool> gDtorHooked{false};      // 析构钩子全部成功才允许跟踪（防悬空指针）
std::atomic<bool> gInjectThreadStarted{false};
std::atomic<uint64_t> gStatInjected{0};

void connAdd(void* c, uint32_t uid) {
    std::lock_guard<std::mutex> lk(gConnMutex);
    for (int i = 0; i < gConnCount; ++i) if (gConnections[i] == c) return;
    if (gConnCount >= MAX_TRACKED_CONNECTIONS) return;
    gConnections[gConnCount] = c;
    gConnUids[gConnCount] = uid;
    ++gConnCount;
}

void connRemove(void* c) {
    std::lock_guard<std::mutex> lk(gConnMutex);
    for (int i = 0; i < gConnCount; ++i) if (gConnections[i] == c) {
        gConnections[i] = gConnections[gConnCount - 1];
        gConnUids[i] = gConnUids[gConnCount - 1];
        --gConnCount;
        return;
    }
}

// ctor 替身只读 this(x0) 与 uid(x2)——两种重载的 uid 均在第 3 参；多出的第 8 形参在
// AArch64 调用约定下被被调方忽略，安全。uid>=10000 过滤系统进程。
void ctorHook1(void* self, void* a1, uint32_t uid, void* a3, void* a4, void* a5, void* a6, void* a7) {
    reinterpret_cast<void(*)(void*, void*, uint32_t, void*, void*, void*, void*, void*)>(g_origCtor[0])(self, a1, uid, a3, a4, a5, a6, a7);
    if (uid >= 10000) connAdd(self, uid);
}
void ctorHook2(void* self, void* a1, uint32_t uid, void* a3, void* a4, void* a5, void* a6, void* a7) {
    reinterpret_cast<void(*)(void*, void*, uint32_t, void*, void*, void*, void*, void*)>(g_origCtor[1])(self, a1, uid, a3, a4, a5, a6, a7);
    if (uid >= 10000) connAdd(self, uid);
}
void ctorHook3(void* self, void* a1, uint32_t uid, void* a3, void* a4, void* a5, void* a6, void* a7) {
    reinterpret_cast<void(*)(void*, void*, uint32_t, void*, void*, void*, void*, void*)>(g_origCtor[2])(self, a1, uid, a3, a4, a5, a6, a7);
    if (uid >= 10000) connAdd(self, uid);
}
void ctorHook4(void* self, void* a1, uint32_t uid, void* a3, void* a4, void* a5, void* a6, void* a7) {
    reinterpret_cast<void(*)(void*, void*, uint32_t, void*, void*, void*, void*, void*)>(g_origCtor[3])(self, a1, uid, a3, a4, a5, a6, a7);
    if (uid >= 10000) connAdd(self, uid);
}
void dtorHook1(void* self) { connRemove(self); reinterpret_cast<DtorFn>(g_origDtor[0])(self); }
void dtorHook2(void* self) { connRemove(self); reinterpret_cast<DtorFn>(g_origDtor[1])(self); }

void injectionLoop() {
    uint8_t ev[104];
    uint8_t scratch[104];
    memset(ev, 0, sizeof(ev));
    *(int32_t*)(ev) = 1;  // sensors_event_t.version
    while (!gShutdown.load(std::memory_order_relaxed)) {
        bool shouldRun = false;
        if (gDtorHooked.load(std::memory_order_acquire) &&
            g_origSendEvents != nullptr &&
            gConfig.active.load(std::memory_order_relaxed) &&
            gConfig.cadenceX1e6.load(std::memory_order_relaxed) > 0 &&
            gStepHandle.load(std::memory_order_relaxed) > 0) {
            shouldRun = true;
        }
        if (!shouldRun) {
            std::this_thread::sleep_for(std::chrono::milliseconds(500));
            continue;
        }
        const int64_t now = bootNowNs();
        // 与改写路径同一取值函数，保证两条流一致（锚点共享）
        const double steps = currentStepsAt(now) +
            static_cast<double>(gAnchorOffsetX1e6.load(std::memory_order_relaxed)) / 1e6;
        const int32_t handle = gStepHandle.load(std::memory_order_relaxed);
        const int32_t type = TYPE_STEP_COUNTER;
        const int64_t value = static_cast<int64_t>(std::floor(steps));
        memcpy(ev + 4, &handle, sizeof(handle));
        memcpy(ev + 8, &type, sizeof(type));
        memcpy(ev + 16, &now, sizeof(now));
        memcpy(ev + 24, &value, sizeof(value));
        // 快照后在锁外发送：原 sendEvents 遇到慢消费者可能阻塞，若持 gConnMutex 发送
        // 会卡死构造/析构钩子（它们运行在 do_dlopen 路径上），进而拖住整个 system_server 的库加载
        void* snapshot[MAX_TRACKED_CONNECTIONS];
        uint32_t snapUids[MAX_TRACKED_CONNECTIONS];
        int snapCount = 0;
        {
            std::lock_guard<std::mutex> lk(gConnMutex);
            for (int i = 0; i < gConnCount && snapCount < MAX_TRACKED_CONNECTIONS; ++i) {
                if (gConnUids[i] < 10000) continue;
                snapshot[snapCount] = gConnections[i];
                snapUids[snapCount] = gConnUids[i];
                ++snapCount;
            }
        }
        if (g_origSendEvents != nullptr) {
            for (int i = 0; i < snapCount; ++i) {
                g_origSendEvents(snapshot[i], reinterpret_cast<const uint8_t*>(ev), 1,
                                 reinterpret_cast<uint8_t*>(scratch), nullptr);
                gStatInjected.fetch_add(1, std::memory_order_relaxed);
            }
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(1000));
    }
}

// 用 LSPosed hook_func 完成挂钩；0=成功，-1=符号/库未就绪，-2=hook 调用失败
int tryHookViaLsp() {
    if (g_hookInstalled.load(std::memory_order_acquire)) return 0;
    if (g_lspHook == nullptr) return -3;
    void* sym = resolveSendEventsByXdl();
    if (sym == nullptr) {
        LOGE("lsp: symbol not resolved yet (%s)", TARGET_LIB);
        return -1;
    }
    void* orig = nullptr;
    if (g_lspHook(sym, reinterpret_cast<void*>(&my_sendEvents), &orig) != 0 || orig == nullptr) {
        LOGE("lsp: hook_func failed for %p", sym);
        return -2;
    }
    g_origSendEvents = reinterpret_cast<SendEventsFn>(orig);
    g_hookInstalled.store(true, std::memory_order_release);
    LOGI("lsp: hook installed sym=%p orig=%p", sym, orig);

    // 连接跟踪钩子（注入引擎前提）：构造×4 + 析构。
    // 【3.0.58 停用】测试报告"勾选系统框架即重启"（system_server 启动期崩溃循环），时间线与
    // 3.0.54 首次真正执行 native 钩子吻合。嫌疑排序：析构钩子（我们自创、原作者符号表无
    // D1/D2，多线程高频析构 × 内联补丁竞争）> 构造钩子 > 注入线程。本版整体停用连接跟踪
    // 与注入线程，仅保留作者已验证形态的 sendEvents 改写（行走步频有效，静止待 3.0.59
    // 凭 LSPosed 崩溃日志证据重新设计）。
    if constexpr (ENABLE_CONNECTION_INJECTION) {
        do {
        void* h = xdl_open(TARGET_LIB, XDL_DEFAULT);
        if (h == nullptr) break;
        const char* ctorSyms[4] = {
            "_ZN7android13SensorService21SensorEventConnectionC1ERKNS_2spIS0_EEjNS_7String8EbRKNS_8String16ES9_",
            "_ZN7android13SensorService21SensorEventConnectionC2ERKNS_2spIS0_EEjNS_7String8EbRKNS_8String16ES9_",
            "_ZN7android13SensorService21SensorEventConnectionC1ERKNS_2spIS0_EEjiNS_7String8EbRKNS_8String16ES9_",
            "_ZN7android13SensorService21SensorEventConnectionC2ERKNS_2spIS0_EEjiNS_7String8EbRKNS_8String16ES9_",
        };
        void (*ctorReps[4])(void*, void*, uint32_t, void*, void*, void*, void*, void*) = {
            &ctorHook1, &ctorHook2, &ctorHook3, &ctorHook4
        };
        int ctorOk = 0;
        for (int i = 0; i < 4; ++i) {
            void* s = xdl_sym(h, ctorSyms[i], nullptr);
            if (s == nullptr) s = xdl_dsym(h, ctorSyms[i], nullptr);
            void* bk = nullptr;
            if (s != nullptr && g_lspHook(s, reinterpret_cast<void*>(ctorReps[i]), &bk) == 0 && bk != nullptr) {
                g_origCtor[i] = bk;
                ++ctorOk;
            } else {
                LOGI("lsp: ctor hook unavailable [%d] (optional)", i);
            }
        }
        const char* dtorSyms[2] = {
            "_ZN7android13SensorService21SensorEventConnectionD1Ev",
            "_ZN7android13SensorService21SensorEventConnectionD2Ev",
        };
        void (*dtorReps[2])(void*) = {&dtorHook1, &dtorHook2};
        int dtorOk = 0;
        for (int i = 0; i < 2; ++i) {
            void* s = xdl_sym(h, dtorSyms[i], nullptr);
            if (s == nullptr) s = xdl_dsym(h, dtorSyms[i], nullptr);
            void* bk = nullptr;
            if (s != nullptr && g_lspHook(s, reinterpret_cast<void*>(dtorReps[i]), &bk) == 0 && bk != nullptr) {
                g_origDtor[i] = bk;
                ++dtorOk;
            }
        }
        xdl_close(h);
        if (ctorOk > 0 && dtorOk == 2) {
            gDtorHooked.store(true, std::memory_order_release);
            LOGI("lsp: connection tracking armed (ctor=%d, dtor=2)", ctorOk);
        } else {
            LOGI("lsp: connection tracking disabled (ctor=%d, dtor=%d) - rewrite-only mode", ctorOk, dtorOk);
        }
    } while (false);
    }
    return 0;
}

int my_sendEvents(void* self, const uint8_t* buffer, uint64_t count, uint8_t* scratch,
                  const void* mapFlush) {
    const uint8_t* outBuf = buffer;
    uint64_t outCount = count;
    if (buffer != nullptr && count > 0) {
        // tick 身份：同 tick 的重复调用（不同连接、同一共享 buffer）直接跳过
        int64_t firstTs = 0;
        memcpy(&firstTs, buffer + OFF_TIMESTAMP, sizeof(firstTs));
        const void* buf = buffer;
        const uint64_t cnt = count;
        if (gTickBuf.load(std::memory_order_relaxed) == buf &&
            gTickCount.load(std::memory_order_relaxed) == cnt &&
            gTickFirstTs.load(std::memory_order_relaxed) == firstTs) {
            // 3.0.63：改写/过滤已在第一个连接上对本 tick 做完（值就地在 buffer 里改，
            // 被丢弃的检步事件在过滤副本里，buffer 本身不动，tick 身份仍然成立）。
            // 这里必须复用同一份「保留事件数 + 过滤副本」，否则被丢弃的检步事件会从
            // 第二个及之后的连接原样漏给 App。
            const uint64_t kept = gTickKeptCount.load(std::memory_order_relaxed);
            if (gTickFiltered.load(std::memory_order_relaxed) &&
                kept * SENSORS_EVENT_SIZE <= gTickFilteredBuf.size()) {
                return g_origSendEvents(self, gTickFilteredBuf.data(), kept, scratch, mapFlush);
            }
            return g_origSendEvents(self, buffer, cnt, scratch, mapFlush);
        }
        gTickBuf.store(buf, std::memory_order_relaxed);
        gTickCount.store(cnt, std::memory_order_relaxed);
        gTickFirstTs.store(firstTs, std::memory_order_relaxed);
        gTickKeptCount.store(count, std::memory_order_relaxed);
        gStatTicks.fetch_add(1, std::memory_order_relaxed);
        gStatEvents.fetch_add(count, std::memory_order_relaxed);

        const bool active = gConfig.active.load(std::memory_order_relaxed);
        if (active) {
            // 3.0.68：逐事件判定（含租约），下面 detector/accel 分支都用 walkingNowAt(ts)
            const double speed = gConfig.speedX1e6.load(std::memory_order_relaxed) / 1e6;
            static std::atomic<uint64_t> eventIdx{0};
            uint64_t dropCount = 0;
            for (uint64_t i = 0; i < count; ++i) {
                uint8_t* ev = const_cast<uint8_t*>(buffer + i * SENSORS_EVENT_SIZE);
                int32_t type = 0;
                memcpy(&type, ev + OFF_TYPE, sizeof(type));
                int64_t ts = 0;
                memcpy(&ts, ev + OFF_TIMESTAMP, sizeof(ts));
                countSeenType(type);
                bool dropEvent = false;

                if (type == TYPE_STEP_COUNTER) {
                    // B1 锚定（2026-10-25 审计修正）：先读真实原值，首次事件建立
                    // "真实计数器 ↔ 仿真值"基准；此后显示值 = 仿真值 + 偏移，从真实值继续
                    // 增长而非跳回 base——计数器倒退是一票识破的行为指纹，且会破坏系统步数
                    // 聚合链（healthservice / StepCounterManager）的差值逻辑。
                    uint64_t orig = 0;
                    memcpy(&orig, ev + OFF_VALUE, sizeof(orig));
                    const double sim = currentStepsAt(ts);
                    if (!gAnchorSet.load(std::memory_order_relaxed)) {
                        gAnchorOffsetX1e6.store(
                            static_cast<int64_t>((static_cast<double>(orig) - sim) * 1e6),
                            std::memory_order_relaxed);
                        gAnchorSet.store(true, std::memory_order_relaxed);
                    }
                    const double display =
                        sim + gAnchorOffsetX1e6.load(std::memory_order_relaxed) / 1e6;
                    const uint64_t v = static_cast<uint64_t>(std::floor(display));
                    memcpy(ev + OFF_VALUE, &v, sizeof(v));
                    gStatStepRe.fetch_add(1, std::memory_order_relaxed);
                } else if (type == TYPE_STEP_DETECTOR) {
                    // 3.0.63：按仿真步频节流。
                    //
                    // 旧行为把每个真实检步事件都改写成 1.0，于是「App 观测到的步频」= 设备自己
                    // 出检步事件的速率：真机静止时偏低，MuMu 这类虚拟机/模拟器的虚拟传感器
                    // 持续出事件时能到 300+ 步/分——就是「同一版本同一设置，手机 100 多、
                    // 虚拟机 300 多」的直接原因。
                    // 现在一个仿真步间隔内只放行一个 beat，其余写 0（检步语义是「这一步发生了吗」）。
                    // 80% 容差：仿真 beat 是按 tick 批量补发的，间隔本身有抖动。
                    gStatDetRe.fetch_add(1, std::memory_order_relaxed);
                    float det = 0.0f;
                    if (walkingNowAt(ts)) {
                        // 3.0.70：整数边界认领（不再用时间窗 + 80% 容差）。
                        // 3.0.63 的时间容差默许 1.25 倍超发（240 → 300），且随事件抖动累积偏差。
                        const double simNow = currentStepsAt(ts);
                        const int64_t idx = static_cast<int64_t>(std::floor(simNow));
                        const int64_t last = gLastBeatStepIdx.load(std::memory_order_relaxed);
                        if (last < 0 || idx > last) {
                            det = 1.0f;
                            gLastBeatStepIdx.store(idx, std::memory_order_relaxed);
                            gStatDetPass.fetch_add(1, std::memory_order_relaxed);
                        }
                    }
                    memcpy(ev + OFF_VALUE, &det, sizeof(det));
                    // 3.0.63：只写 0 治不住「只认事件出现、不读 value」的 App，
                    // 所以被节流的整条检步事件在这里丢弃（循环末尾统一前向压缩）。
                    dropEvent = (det == 0.0f);
                } else if (type == TYPE_ACCEL || type == TYPE_LINEAR) {
                    float a[3] = {0, 0, 0};
                    memcpy(a, ev + OFF_VALUE, sizeof(a));
                    if (type == TYPE_ACCEL) {
                        updateGravityEstimate(a);  // 只吃真实 ACCEL 样本（LINEAR 无重力）
                    }
                    if (walkingNowAt(ts)) {
                        const double phase = currentStepsAt(ts);  // φ 单位 = 步
                        const Vec3 osc =
                            gaitOscillation(phase, speed, eventIdx.fetch_add(1));
                        if (type == TYPE_LINEAR) {
                            memcpy(ev + OFF_VALUE, &osc, sizeof(osc));
                        } else {
                            Vec3 gv = gravityVec();
                            const float gl = len3(gv);
                            if (gl > 1.0f) {
                                const Vec3 up = scale3(gv, 1.0f / gl);
                                Vec3 helper = cross3(up, Vec3{0.f, 0.f, 1.f});
                                if (len3(helper) < 0.1f) helper = Vec3{1.f, 0.f, 0.f};
                                helper = scale3(helper, 1.0f / len3(helper));
                                const Vec3 fwd = scale3(cross3(up, helper), 1.0f);
                                Vec3 out = add3(gv, scale3(up, osc.z));
                                out = add3(out, scale3(helper, osc.y));
                                out = add3(out, scale3(fwd, osc.x));
                                memcpy(ev + OFF_VALUE, &out, sizeof(out));
                            }
                        }
                        gStatAccel.fetch_add(1, std::memory_order_relaxed);
                    }
                } else if (type == TYPE_PEDO_MINUTE) {
                    // 3.0.87：OPPO 私有「每分钟步数」。值 = 过去 60 秒走过的步数。
                    //
                    // 走的时候直接给当前步频（正确语义：一分钟按这个频率走过来就是这么多步）；
                    // 停下来之后按「最后一次在走」起算，60 秒内线性衰减到 0——真实传感器
                    // 也是这个行为（它维护的是 60 秒滑动窗口，不是说停就归零）。
                    // 若直接写 0，反而会露出破绽：上一秒还在走，下一秒每分钟步数归零。
                    const double cadence =
                        gConfig.cadenceX1e6.load(std::memory_order_relaxed) / 1e6;
                    // <0 = 不干预：会话没开、或已经停下超过 60 秒。这时设备自己的
                    // pedo_minute 就是正确值（静止时它本来也是 0 或低值），
                    // 硬写 0 反而会把「其实走了几步」的真实值抹掉，露出破绽。
                    double perMinute = -1.0;
                    if (walkingNowAt(ts)) {
                        perMinute = cadence;
                        gLastWalkNs.store(ts, std::memory_order_relaxed);
                    } else {
                        const int64_t lastWalk = gLastWalkNs.load(std::memory_order_relaxed);
                        if (lastWalk > 0 && ts > lastWalk) {
                            const double sinceSec =
                                static_cast<double>(ts - lastWalk) / 1e9;
                            const double remain = 1.0 - sinceSec / 60.0;
                            if (remain > 0.0) perMinute = cadence * remain;
                        }
                    }
                    if (perMinute >= 0.0) {
                        const float pv = static_cast<float>(perMinute);
                        memcpy(ev + OFF_VALUE, &pv, sizeof(pv));
                        gStatPedo.fetch_add(1, std::memory_order_relaxed);
                    }
                }

                // 3.0.63：这里只做标记，真正的「丢事件」在循环后统一构造过滤副本——
                // 就地压缩会改变首事件时间戳（tick 身份的一部分），必须保持原 buffer 不动。
                if (dropEvent) ++dropCount;
            }
            if (dropCount > 0) {
                // 第二遍：按「检步且值被写成 0」重建一份不含被节流事件的副本。
                // 副本放在 thread_local，同一 tick 的后续连接按 gTickKeptCount 复用它。
                gTickFilteredBuf.clear();
                gTickFilteredBuf.reserve(static_cast<size_t>(count) * SENSORS_EVENT_SIZE);
                uint64_t kept = 0;
                for (uint64_t i = 0; i < count; ++i) {
                    const uint8_t* ev = buffer + i * SENSORS_EVENT_SIZE;
                    int32_t type = 0;
                    memcpy(&type, ev + OFF_TYPE, sizeof(type));
                    bool drop = false;
                    if (type == TYPE_STEP_DETECTOR) {
                        float v = 1.0f;
                        memcpy(&v, ev + OFF_VALUE, sizeof(v));
                        drop = (v == 0.0f);
                    }
                    if (!drop) {
                        gTickFilteredBuf.insert(gTickFilteredBuf.end(), ev, ev + SENSORS_EVENT_SIZE);
                        ++kept;
                    }
                }
                gTickKeptCount.store(kept, std::memory_order_relaxed);
                gTickFiltered.store(true, std::memory_order_relaxed);
                outBuf = gTickFilteredBuf.data();
                outCount = kept;
            } else {
                gTickKeptCount.store(count, std::memory_order_relaxed);
                gTickFiltered.store(false, std::memory_order_relaxed);
            }
        } else {
            // 3.0.63：未激活时也统计「看到了哪些类型的事件」。
            // 诊断里 seen* 全 0 = 目标 App 根本没读传感器；other 涨 = 读了但不在改写范围。
            for (uint64_t i = 0; i < count; ++i) {
                const uint8_t* ev = buffer + i * SENSORS_EVENT_SIZE;
                int32_t type = 0;
                memcpy(&type, ev + OFF_TYPE, sizeof(type));
                countSeenType(type);
            }
        }
    }
    if (g_origSendEvents == nullptr) {
        LOGE("orig_sendEvents is NULL, dropping %llu events", (unsigned long long)outCount);
        return 0;
    }
    return g_origSendEvents(self, outBuf, outCount, scratch, mapFlush);
}

void onHooked(int errorNumber, const char* libName, const char* symName, void* symAddr,
              void* newAddr, void* origAddr, void* arg) {
    (void)arg; (void)libName; (void)newAddr;
    if (errorNumber == 0 && symAddr != nullptr && origAddr != nullptr) {
        g_origSendEvents = reinterpret_cast<SendEventsFn>(origAddr);
        LOGI("hook installed: sym_addr=%p orig=%p", symAddr, origAddr);
    } else {
        LOGE("hook completion error=%d sym=%s", errorNumber, symName ? symName : "?");
    }
}

std::string nativeInitImpl() {
    // 主引擎：LSPosed 官方 hook_func（native_init 由 LSPosed 在本库装载时回调）
    if (g_lspHook != nullptr) {
        if (g_hookInstalled.load(std::memory_order_acquire)) return "ok";
        const int rc = tryHookViaLsp();
        if (rc == 0) return "ok";
        if (rc == -1) return "lsp-pending-symbol";  // libsensorservice 未加载或符号未命中，等 onModuleLoaded/重试
        if (rc == -2) return "lsp-hook-failed";
        return "lsp-unavailable";
    }

    // 备用引擎：shadowhook（其它 ROM 上可能可用；ColorOS16 其 linker 模块初始化失败 errno=12）
    void* h = dlopen("libshadowhook.so", RTLD_NOW | RTLD_NOLOAD);
    if (h == nullptr) h = dlopen("libshadowhook.so", RTLD_NOW);
    if (h == nullptr) {
        LOGE("dlopen libshadowhook.so failed: %s", dlerror());
        return "shadowhook-load-failed";
    }
    auto initFn = reinterpret_cast<shadowhook_init_fn>(dlsym(h, "shadowhook_init"));
    auto hookFn = reinterpret_cast<shadowhook_hook_sym_name_callback_fn>(
        dlsym(h, "shadowhook_hook_sym_name_callback"));
    auto getErr = reinterpret_cast<shadowhook_get_errno_fn>(dlsym(h, "shadowhook_get_errno"));
    auto errMsg = reinterpret_cast<shadowhook_to_errmsg_fn>(dlsym(h, "shadowhook_to_errmsg"));
    if (initFn == nullptr || hookFn == nullptr || getErr == nullptr || errMsg == nullptr) {
        LOGE("shadowhook symbols missing: init=%p hook=%p", (void*)initFn, hookFn);
        return "shadowhook-symbols-missing";
    }
    const int rc = initFn(SHADOWHOOK_MODE_UNIQUE, false);
    if (rc != 0) {
        LOGE("shadowhook_init failed rc=%d", rc);
        return "shadowhook-init-failed(" + std::to_string(rc) + ")";
    }
    void* orig = nullptr;
    void* stub = hookFn(TARGET_LIB, SEND_EVENTS_MANGLED, reinterpret_cast<void*>(my_sendEvents),
                        &orig, onHooked, nullptr);
    if (stub == nullptr) {
        const int e = getErr();
        LOGE("hook_sym_name failed errno=%d (%s)", e, errMsg(e));
        return "hook-failed:errno=" + std::to_string(e) + ":" + errMsg(e);
    }
    const int e = getErr();
    if (e == SHADOWHOOK_ERRNO_PENDING) {
        LOGI("hook pending (libsensorservice.so not loaded yet)");
        return "ok-pending";
    }
    return "ok";
}

}  // namespace

// ---- LSPosed Native API 入口（文件作用域导出，装载本库时由 LSPosed 回调）----

static void on_lib_loaded(const char* name, void* handle) {
    (void)handle;
    if (name != nullptr && strstr(name, "libsensorservice.so") != nullptr) {
        LOGI("lsp: libsensorservice loaded, attempting hook");
        tryHookViaLsp();
    }
}

extern "C" __attribute__((visibility("default"))) __attribute__((used))
NativeOnModuleLoaded native_init(const NativeAPIEntries* entries) {
    pinSelf("native_init");
    if (entries != nullptr && entries->hook_func != nullptr) {
        g_lspHook = entries->hook_func;
        LOGI("native_init: LSPosed hook engine armed (version=%u)", entries->version);
        // libsensorservice 可能已加载（system_server 中途装载本库的场景），立即尝试
        tryHookViaLsp();
    } else {
        LOGE("native_init: invalid entries");
    }
    return &on_lib_loaded;
}

// ---- JNI（对应 Kotlin object StepNative 的 external fun）----

extern "C" JNIEXPORT jstring JNICALL
Java_com_vincenthzr_locationspoofer_xposed_hooks_SystemStepNativeHooker_nativeInit(JNIEnv* env, jobject /*thiz*/) {
    pinSelf("jni");
    static std::atomic<int> inited{0};
    int expected = 0;
    if (inited.compare_exchange_strong(expected, 1)) {
        const std::string s = nativeInitImpl();
        LOGI("nativeInit -> %s", s.c_str());
        if (s != "ok") inited.store(0, std::memory_order_release);  // 失败（含 lsp-pending）允许 30s 重试重跑
        return env->NewStringUTF(s.c_str());
    }
    return env->NewStringUTF(g_hookInstalled.load(std::memory_order_acquire) ? "ok" : "pending");
}

extern "C" JNIEXPORT void JNICALL
Java_com_vincenthzr_locationspoofer_xposed_hooks_SystemStepNativeHooker_nativePinSelf(JNIEnv* /*env*/, jobject /*thiz*/) {
    pinSelf("explicit");
}

extern "C" JNIEXPORT void JNICALL
Java_com_vincenthzr_locationspoofer_xposed_hooks_SystemStepNativeHooker_nativeSetStepHandle(JNIEnv* /*env*/, jobject /*thiz*/, jint handle) {
    if (handle > 0) {
        gStepHandle.store(handle, std::memory_order_relaxed);
        if (ENABLE_CONNECTION_INJECTION && !gInjectThreadStarted.exchange(true)) {
            std::thread(injectionLoop).detach();
            LOGI("injection thread started (step handle=%d)", handle);
        }
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_vincenthzr_locationspoofer_xposed_hooks_SystemStepNativeHooker_nativeConfigure(JNIEnv* /*env*/, jobject /*thiz*/,
                                                         jboolean active, jdouble baseSteps,
                                                         jlong startTimestampNs, jdouble cadenceSpm,
                                                         jdouble speedMs, jlong leaseDeadlineNs) {
    gConfig.active.store(active == JNI_TRUE, std::memory_order_relaxed);
    // 3.0.68：活动租约（CLOCK_BOOTTIME ns；0 = 不限制）。到期后 currentStepsAt 立刻转 holding，
    // 即使 Kotlin 侧再也不推送配置（App 被杀 / 模块热重载），步数也不会拿着旧 speed 继续涨。
    gLeaseUntilNs.store(leaseDeadlineNs, std::memory_order_relaxed);
    gConfig.baseStepsX1e6.store(static_cast<uint64_t>(baseSteps * 1e6), std::memory_order_relaxed);
    gConfig.startNs.store(startTimestampNs, std::memory_order_relaxed);
    gConfig.cadenceX1e6.store(static_cast<uint64_t>(cadenceSpm * 1e6), std::memory_order_relaxed);
    gConfig.speedX1e6.store(static_cast<uint64_t>(speedMs * 1e6), std::memory_order_relaxed);
    // 3.0.67：激活沿（false → true）要把冻结值对齐到 baseSteps，并复位锚点。
    // 否则引擎一进会话就以 gLastSteps=0 和真实计数器建锚（offset = 真实值 - 0），
    // 等真正走起来时显示值会整体跳高 baseSteps 步（微信步数突然 +2350）。
    // 现在：进会话先 holding 在 baseSteps 上，首事件锚出 offset = 真实值 - baseSteps，
    // 之后显示值 = 真实值 + (仿真增量)，连续且不跳。
    static std::atomic<bool> sPrevActive{false};
    const bool nowActive = (active == JNI_TRUE);
    if (nowActive && !sPrevActive.load(std::memory_order_relaxed)) {
        gLastStepsX1e6.store(static_cast<uint64_t>(baseSteps * 1e6), std::memory_order_relaxed);
        gAnchorSet.store(false, std::memory_order_relaxed);
        gAnchorOffsetX1e6.store(0, std::memory_order_relaxed);
        gLastBeatNs.store(-1, std::memory_order_relaxed);
        gLastBeatStepIdx.store(-1, std::memory_order_relaxed);
    }
    if (!nowActive) {
        gLastStepsX1e6.store(static_cast<uint64_t>(baseSteps * 1e6), std::memory_order_relaxed);
        // 会话结束：复位锚点，下次激活时用新的真实计数器值重新锚定
        gAnchorSet.store(false, std::memory_order_relaxed);
        gAnchorOffsetX1e6.store(0, std::memory_order_relaxed);
        // 3.0.63：检步节流闸门复位——下次激活时第一个检步事件立即放行
        gLastBeatNs.store(-1, std::memory_order_relaxed);
        gLastBeatStepIdx.store(-1, std::memory_order_relaxed);
    }
    sPrevActive.store(nowActive, std::memory_order_relaxed);
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_vincenthzr_locationspoofer_xposed_hooks_SystemStepNativeHooker_nativeDiagnostics(JNIEnv* env, jobject /*thiz*/) {
    jlong out[16] = {
        g_origSendEvents != nullptr ? 1 : 0,
        static_cast<jlong>(gStatEvents.load(std::memory_order_relaxed)),
        static_cast<jlong>(gStatStepRe.load(std::memory_order_relaxed)),
        static_cast<jlong>(gStatAccel.load(std::memory_order_relaxed)),
        static_cast<jlong>(gConfig.cadenceX1e6.load(std::memory_order_relaxed)),
        static_cast<jlong>(gConfig.speedX1e6.load(std::memory_order_relaxed)),
        static_cast<jlong>(currentStepsAt(bootNowNs()) * 1e6),
        static_cast<jlong>(gLastStepsX1e6.load(std::memory_order_relaxed)),
        static_cast<jlong>(gGravInit.load(std::memory_order_relaxed)),
        // 3.0.63 新增：detRe / detPass。设备侧检步事件远多于设定步频时，
        // 这两项会拉开差距——用来判断「步频偏高」是不是检步通道造成的。
        static_cast<jlong>(gStatDetRe.load(std::memory_order_relaxed)),
        static_cast<jlong>(gStatDetPass.load(std::memory_order_relaxed)),
        // 3.0.63 新增：seen* 按类型统计「看到过多少事件」（激活与否都计）。
        // 见全是 0 → 目标 App 那段时间根本没读传感器；
        // other 大 → 它在读别的类型（不在我们改写范围）；
        // counter/accel 有值但步数不动 → 改写后投递或 App 取值环节有问题。
        static_cast<jlong>(gSeenCounter.load(std::memory_order_relaxed)),
        static_cast<jlong>(gSeenAccel.load(std::memory_order_relaxed)),
        static_cast<jlong>(gSeenOther.load(std::memory_order_relaxed)),
        // 3.0.63 新增：sendEvents 被调用次数（tick 数），配合 events 看每 tick 平均几个事件
        static_cast<jlong>(gStatTicks.load(std::memory_order_relaxed)),
        // 3.0.87 新增：pedo_minute（OPPO 私有每分钟步数）被改写的次数。
        // >0 = 有 App 在读它，我们也确实改写了；=0 = 这段时间没人读。
        static_cast<jlong>(gStatPedo.load(std::memory_order_relaxed)),
    };
    jlongArray arr = env->NewLongArray(16);
    env->SetLongArrayRegion(arr, 0, 16, out);
    return arr;
}
