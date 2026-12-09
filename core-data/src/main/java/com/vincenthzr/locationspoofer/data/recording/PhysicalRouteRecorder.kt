package com.vincenthzr.locationspoofer.data.recording

import android.app.Application
import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.vincenthzr.locationspoofer.data.model.RoutePoint
import com.vincenthzr.locationspoofer.utils.CoordinateUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.java.KoinJavaComponent
import java.util.UUID

/**
 * 实际路线录制状态机（唯一实例，由 DI 以单例持有）。
 *
 * 数据流：
 * ```
 * LocationManager("gps") ──► PhysicalRouteFix ──► sample()  ──┐
 * 服务 1s 循环 ───────────────────────────────► tick()    ──┼─► PhysicalRouteTrack ──► 草稿(5s 原子落盘)
 * 服务/provider/权限事件 ─────────────────────► signal()  ──┘
 * ```
 *
 * 线程模型：所有状态变更都在 [mutex] 内完成，公开的挂起方法自己加锁，避免服务与界面并发
 * 改状态。落盘/写库等阻塞操作放在 [Dispatchers.IO] 上执行，不阻塞主线程。
 *
 * 坐标系：内部一律 WGS-84（真实 GPS）。旧版 App 全链路使用 GCJ-02，因此 [save] 在写库前
 * 统一转换，转换由 DI 传入的 [saveRecordedRoute] 之外在这里完成（见 [save]）。
 */
class PhysicalRouteRecorder(
    private val storage: PhysicalRouteDraftStorage,
    /**
     * 保存回调：`name` 是用户输入的名称，`pointsGcj02` 是**已转换**为 GCJ-02 的轨迹点。
     * 由 DI 负责写 Room / 内存收藏列表；抛异常表示保存失败（草稿会保留）。
     */
    private val saveRecordedRoute: suspend (name: String, pointsGcj02: List<RoutePoint>) -> Unit,
    /** 模拟（SpoofingState）是否正在运行；用于双向互斥 */
    private val simulation: () -> Boolean,
    /** 单调时钟（毫秒），默认 [SystemClock.elapsedRealtime] */
    private val millis: () -> Long,
    /** 单调时钟（纳秒），默认 [SystemClock.elapsedRealtimeNanos] */
    private val nanos: () -> Long,
    private val scope: CoroutineScope,
    /**
     * 可选：下发 [PhysicalRouteCommand] 的通道（通常是
     * `PhysicalRouteServiceController#send` 的绑定）。未注入时 [request] 无副作用，
     * 调用方应改用 [request] 的三参重载。
     */
    private val sendCommand: ((PhysicalRouteCommand) -> Unit)? = null,
) {

    /** 生产用构造器：Android 时钟 + 主线程作用域 + 默认草稿文件。 */
    constructor(
        context: Context,
        saveRecordedRoute: suspend (name: String, pointsGcj02: List<RoutePoint>) -> Unit,
        simulation: () -> Boolean,
        sendCommand: ((PhysicalRouteCommand) -> Unit)? = null,
    ) : this(
        storage = AtomicPhysicalRouteDraftStorage(context.applicationContext),
        saveRecordedRoute = saveRecordedRoute,
        simulation = simulation,
        millis = SystemClock::elapsedRealtime,
        nanos = SystemClock::elapsedRealtimeNanos,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        sendCommand = sendCommand,
    )

    private val mutex = Mutex()

    private val _state = MutableStateFlow(PhysicalRouteRecordingState())

    /** 对外状态流（只读） */
    val state: StateFlow<PhysicalRouteRecordingState> = _state.asStateFlow()

    private var track: PhysicalRouteTrack = PhysicalRouteTrack()

    /** 本段录制开始前已累计的时长（暂停/恢复时滚动累计） */
    private var elapsedBeforeSegment: Long = 0L

    /** 当前录制段的起点（毫秒）；`null` = 不在计时 */
    private var segmentStarted: Long? = null

    /** 当前录制段的起点（纳秒），用于丢弃"早于本段开始"的缓存定位 */
    private var segmentStartedNanos: Long = 0L

    /** 最近一次被接受定位的毫秒时间戳，用于判定 WAITING */
    private var lastGoodFixAt: Long = 0L

    /** 最近一次成功落盘的毫秒时间戳，用于限制落盘频率 */
    private var lastCheckpoint: Long = 0L

    /** 当前占用录制会话的持有者（服务实例身份令牌），用于丢弃过期服务的 serviceLost */
    private var serviceOwner: Any? = null

    init {
        // 构造即恢复草稿：恢复完成前 ready=false，所有命令都会被拒绝
        scope.launch { restoreDraft() }
    }

    // ------------------------------------------------------------------ 查询

    /** 模拟是否正在运行 */
    fun simulationActive(): Boolean = simulation()

    /** 模拟正在启动（startSpoofing 执行中），此时不允许开始/继续录制 */
    @Volatile
    private var simulationStarting: Boolean = false

    /** 是否还有未完成的落盘（供退出前等待） */
    suspend fun awaitCheckpoint() {
        mutex.withLock { /* 仅等待持锁中的 checkpoint 结束 */ }
    }

    // ------------------------------------------------------------------ 命令下发

    /**
     * 下发命令到前台服务（非挂起，失败时把状态标成 [PhysicalRouteIssue.PERMISSION]，
     * 因为最常见的失败原因是缺少前台服务/定位权限）。
     *
     * 命令通道优先用构造器注入的 [sendCommand]；未注入时回退到从 Koin 解析
     * [PhysicalRouteServiceController]（实现类在 `:service` 模块，core-data 不能直接引用）。
     */
    fun request(command: PhysicalRouteCommand) {
        val sender = sendCommand ?: fallbackCommandSender
        if (sender == null) {
            Log.w(TAG, "no command channel available for $command")
            _state.update { it.copy(issue = PhysicalRouteIssue.PERMISSION) }
            return
        }
        try {
            sender(command)
        } catch (t: Throwable) {
            Log.w(TAG, "failed to dispatch $command", t)
            _state.update { it.copy(issue = PhysicalRouteIssue.PERMISSION) }
        }
    }

    /** 直接经控制器下发命令的重载（不依赖 Koin / 构造器注入）。 */
    fun request(
        controller: PhysicalRouteServiceController,
        context: Context,
        command: PhysicalRouteCommand,
    ) {
        try {
            controller.send(context.applicationContext, command)
        } catch (t: Throwable) {
            Log.w(TAG, "failed to dispatch $command", t)
            _state.update { it.copy(issue = PhysicalRouteIssue.PERMISSION) }
        }
    }

    /**
     * 未显式注入 [sendCommand] 时的兜底：从全局 Koin 取控制器与 Context。
     *
     * 这是"能跑起来"的保险，不是推荐写法——DI 里显式传
     * `sendCommand = { controller.send(androidContext(), it) }` 更好（可测试、无全局状态）。
     */
    private val fallbackCommandSender: ((PhysicalRouteCommand) -> Unit)? by lazy {
        runCatching {
            val controller = KoinJavaComponent.get<PhysicalRouteServiceController>(
                PhysicalRouteServiceController::class.java
            )
            // Koin Android 把 Application 注册为 Context，两种键都试一下更稳
            val context: Context = runCatching {
                KoinJavaComponent.get<Context>(Context::class.java)
            }.getOrElse {
                KoinJavaComponent.get<Application>(Application::class.java)
            }
            ({ command: PhysicalRouteCommand -> controller.send(context, command) })
        }.onFailure {
            Log.w(TAG, "cannot resolve PhysicalRouteServiceController from Koin", it)
        }.getOrNull()
    }

    // ------------------------------------------------------------------ 生命周期命令

    /**
     * 开始（或[resume] 为 true 时继续）录制。
     *
     * @return `true` 表示状态机已进入 `RECORDING`；`false` 表示被拒绝
     *   （草稿未恢复 / 正在保存 / 存储异常 / 模拟中 / 有草稿却想开新录制 / 相位不匹配）。
     */
    suspend fun begin(resume: Boolean = false, owner: Any? = null): Boolean {
        awaitReady()
        return mutex.withLock {
            val current = _state.value
            if (!current.ready || current.saving || current.issue == PhysicalRouteIssue.STORAGE) {
                return@withLock false
            }
            if (simulationActive() || simulationStarting) {
                _state.update { it.copy(issue = PhysicalRouteIssue.SIMULATION_ACTIVE) }
                return@withLock false
            }
            if (resume) {
                if (current.phase != PhysicalRoutePhase.PAUSED) return@withLock false
            } else {
                // 有草稿时禁止开新会话：必须先 RESUME / SAVE / DISCARD，否则草稿会被覆盖
                if (current.hasDraft) return@withLock false
            }

            if (!resume) {
                track = PhysicalRouteTrack()
                elapsedBeforeSegment = 0L
            }
            track.resume()

            val now = millis()
            segmentStarted = now
            segmentStartedNanos = nanos()
            lastGoodFixAt = now
            serviceOwner = owner

            val id = if (resume) current.id ?: return@withLock false else UUID.randomUUID().toString()
            _state.value = current.copy(
                id = id,
                phase = PhysicalRoutePhase.RECORDING,
                points = track.businessPoints(),
                distanceM = track.distanceM,
                durationMillis = elapsedBeforeSegment,
                issue = PhysicalRouteIssue.WAITING,
                saving = false,
            )
            checkpointLocked()
            true
        }
    }

    /** 暂停录制（默认无异常）并立刻落盘。 */
    suspend fun pause(issue: PhysicalRouteIssue = PhysicalRouteIssue.NONE) {
        awaitReady()
        mutex.withLock { pauseLocked(issue) }
    }

    /** 结束录制：保留草稿、相位置 FINISHED，等待命名保存或丢弃。 */
    suspend fun finish() {
        awaitReady()
        mutex.withLock {
            val current = _state.value
            if (!current.hasDraft || current.saving) return@withLock
            elapsedBeforeSegment = elapsed()
            segmentStarted = null
            _state.update {
                it.copy(
                    phase = PhysicalRoutePhase.FINISHED,
                    durationMillis = elapsedBeforeSegment,
                )
            }
            checkpointLocked()
        }
    }

    /**
     * 丢弃草稿并回到 IDLE。
     *
     * @return `true` 表示草稿已删除（或本来就没有）。
     */
    suspend fun discard(): Boolean {
        awaitReady()
        return mutex.withLock {
            val current = _state.value
            if (current.recording || current.saving) return@withLock false
            try {
                withContext(Dispatchers.IO) { storage.clear() }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (t: Throwable) {
                _state.update { it.copy(issue = PhysicalRouteIssue.STORAGE) }
                return@withLock false
            }
            resetToIdle()
            true
        }
    }

    /**
     * 保存录制结果。
     *
     * 草稿点是 WGS-84，这里统一转换成 GCJ-02（旧版 App 全链路坐标系）后再交给
     * [saveRecordedRoute] 写库；成功后删除草稿、状态回 IDLE。
     *
     * @return `true` 表示已写入数据库；`false` 表示被拒绝或写库失败（草稿保留，可重试）。
     */
    suspend fun save(name: String): Boolean {
        awaitReady()
        return mutex.withLock {
            val current = _state.value
            val points = track.businessPoints()
            if (current.recording || current.saving || current.id == null) return@withLock false
            if (points.size < MIN_SAVE_POINTS) return@withLock false
            val trimmed = name.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_NAME_LENGTH) return@withLock false

            _state.value = current.copy(saving = true)
            try {
                withContext(Dispatchers.IO) {
                    val gcj02Points = points.map { point ->
                        val converted = CoordinateUtils.wgs84ToGcj02(point.lat, point.lng)
                        RoutePoint(converted.lat, converted.lng, point.waitSec)
                    }
                    saveRecordedRoute(trimmed, gcj02Points)
                    storage.clear()
                }
            } catch (cancellation: CancellationException) {
                _state.update { it.copy(saving = false) }
                throw cancellation
            } catch (t: Throwable) {
                // 写库/删草稿失败：保留草稿并置 STORAGE，用户可重试保存或丢弃
                _state.update { it.copy(saving = false, issue = PhysicalRouteIssue.STORAGE) }
                return@withLock false
            }
            resetToIdle()
            true
        }
    }

    // ------------------------------------------------------------------ 采样 / 心跳 / 事件

    /** 处理一个定位样本（服务 onLocationChanged 调用）。 */
    suspend fun sample(fix: PhysicalRouteFix) {
        mutex.withLock {
            if (!_state.value.recording) return@withLock
            if (simulationActive()) {
                pauseLocked(PhysicalRouteIssue.SIMULATION_ACTIVE)
                return@withLock
            }
            // 早于本段开始的缓存定位直接丢弃，避免把暂停前的点算到本段
            if (fix.elapsedNanos < segmentStartedNanos) {
                _state.update { it.copy(issue = PhysicalRouteIssue.STALE) }
                return@withLock
            }

            val issue = track.append(fix, nanos())
            if (issue == PhysicalRouteIssue.GAP || issue == PhysicalRouteIssue.LIMIT) {
                // 断档/超限：保留已有点，自动暂停等用户决定
                pauseLocked(issue)
                return@withLock
            }
            if (issue == PhysicalRouteIssue.NONE) lastGoodFixAt = millis()

            _state.update {
                it.copy(
                    points = track.businessPoints(),
                    distanceM = track.distanceM,
                    accuracyM = if (issue == PhysicalRouteIssue.NONE) fix.accuracyM else it.accuracyM,
                    durationMillis = elapsed(),
                )
            }
            maybeCheckpoint()
        }
    }

    /** 服务 1s 心跳：刷新时长、判定"等不到定位"、周期落盘。 */
    suspend fun tick() {
        mutex.withLock {
            if (!_state.value.recording) return@withLock
            if (simulationActive()) {
                pauseLocked(PhysicalRouteIssue.SIMULATION_ACTIVE)
                return@withLock
            }
            _state.update {
                val waiting = it.issue == PhysicalRouteIssue.NONE &&
                    millis() - lastGoodFixAt > WAITING_TIMEOUT_MILLIS
                it.copy(
                    issue = if (waiting) PhysicalRouteIssue.WAITING else it.issue,
                    durationMillis = elapsed(),
                )
            }
            maybeCheckpoint()
        }
    }

    /**
     * 上报外部事件（GPS 开关、权限丢失等）。
     *
     * 录制中只接受 [PhysicalRouteIssue.PERMISSION]：采样类 issue 由 [sample]/[tick] 自己维护，
     * 服务侧事件不该覆盖它们；空闲时任何 issue 都可以显示在入口卡片上。
     */
    suspend fun signal(issue: PhysicalRouteIssue) {
        mutex.withLock {
            if (_state.value.recording && issue != PhysicalRouteIssue.PERMISSION) return@withLock
            _state.update { it.copy(issue = issue) }
        }
    }

    /**
     * 服务被杀时由服务自己调用（[owner] 是服务实例身份令牌）。
     * 只有"当前会话 id 匹配 + 同一个服务实例"才把录制降级为暂停，避免旧服务误伤新会话。
     */
    fun serviceLost(id: String?, owner: Any? = null) {
        if (id == null) return
        scope.launch {
            mutex.withLock {
                if (_state.value.id == id && serviceOwner === owner) {
                    pauseLocked(PhysicalRouteIssue.INTERRUPTED)
                }
            }
        }
    }

    // ------------------------------------------------------------------ 与模拟的互斥

    /**
     * 在"没有实际路线录制"的前提下执行 [block]（启动模拟的整个流程都包在这里）。
     *
     * 录制中调用会抛 [IllegalStateException]（message =
     * `physical_route_recording_active`），调用方据此提示"请先结束实际路线录制"。
     */
    /**
     * 与"开始模拟"互斥：只在入口加锁做检查 + 置"模拟启动中"标记，**不**在整个启动过程中
     * 长期持有 mutex（旧实现会让录制命令/落盘在这几秒内排队，真机上表现为卡顿甚至超时）。
     */
    suspend fun <T> withSimulationStart(block: suspend () -> T): T {
        mutex.withLock {
            check(!_state.value.recording) { RECORDING_ACTIVE_MESSAGE }
            check(!simulationStarting) { RECORDING_ACTIVE_MESSAGE }
            simulationStarting = true
        }
        try {
            return block()
        } finally {
            simulationStarting = false
        }
    }

    // ------------------------------------------------------------------ 内部实现

    /** 等待草稿恢复完成（限时），避免"刚启动就点开始"被静默拒绝。 */
    private suspend fun awaitReady() {
        if (_state.value.ready) return
        withTimeoutOrNull(READY_TIMEOUT_MILLIS) { state.first { it.ready } }
    }

    private suspend fun pauseLocked(issue: PhysicalRouteIssue) {
        if (!_state.value.recording) return
        elapsedBeforeSegment = elapsed()
        segmentStarted = null
        _state.update {
            it.copy(
                phase = PhysicalRoutePhase.PAUSED,
                durationMillis = elapsedBeforeSegment,
                issue = issue,
            )
        }
        checkpointLocked()
    }

    /** 距上次落盘超过 [CHECKPOINT_INTERVAL_MILLIS] 才写，减少 IO。 */
    private suspend fun maybeCheckpoint() {
        if (millis() - lastCheckpoint >= CHECKPOINT_INTERVAL_MILLIS) checkpointLocked()
    }

    /**
     * 把当前轨迹写成草稿（调用方必须已持有 [mutex]）。
     *
     * @return `true` 表示没有草稿可写（`id == null`），否则 `false`（无论成功或失败）。
     */
    private suspend fun checkpointLocked(): Boolean {
        val current = _state.value
        val id = current.id ?: return true
        val draft = PhysicalRouteDraft(
            id = id,
            pointsWgs84 = track.points(),
            durationMillis = elapsed(),
            finished = current.phase == PhysicalRoutePhase.FINISHED,
        )
        try {
            withContext(Dispatchers.IO) { storage.save(draft) }
            lastCheckpoint = millis()
            return false
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (t: Throwable) {
            // 落盘失败：保留内存轨迹，降级为暂停并提示存储异常，用户可继续/保存重试
            elapsedBeforeSegment = elapsed()
            segmentStarted = null
            _state.update {
                it.copy(
                    phase = PhysicalRoutePhase.PAUSED,
                    durationMillis = elapsedBeforeSegment,
                    issue = PhysicalRouteIssue.STORAGE,
                )
            }
            return false
        }
    }

    /** 清空内存会话并回到 IDLE（草稿文件由调用方负责删除）。 */
    private fun resetToIdle() {
        track = PhysicalRouteTrack()
        segmentStarted = null
        segmentStartedNanos = 0L
        elapsedBeforeSegment = 0L
        lastGoodFixAt = 0L
        lastCheckpoint = 0L
        serviceOwner = null
        _state.value = PhysicalRouteRecordingState(ready = true)
    }

    /** 当前累计录制时长（毫秒），上限 7 天。 */
    private fun elapsed(): Long {
        val currentSegment = segmentStarted?.let { millis() - it } ?: 0L
        return (elapsedBeforeSegment + currentSegment).coerceIn(0L, PhysicalRouteDraft.MAX_DURATION_MILLIS)
    }

    /** 构造时恢复上次被杀留下的草稿。 */
    private suspend fun restoreDraft() {
        mutex.withLock {
            try {
                val draft = withContext(Dispatchers.IO) { storage.load() }
                if (draft != null) {
                    track = PhysicalRouteTrack(draft.pointsWgs84)
                    elapsedBeforeSegment = draft.durationMillis
                    _state.value = PhysicalRouteRecordingState(
                        ready = true,
                        id = draft.id,
                        phase = if (draft.finished) {
                            PhysicalRoutePhase.FINISHED
                        } else {
                            PhysicalRoutePhase.PAUSED
                        },
                        points = track.businessPoints(),
                        distanceM = track.distanceM,
                        durationMillis = draft.durationMillis,
                        issue = if (draft.finished) {
                            PhysicalRouteIssue.NONE
                        } else {
                            PhysicalRouteIssue.INTERRUPTED
                        },
                    )
                } else {
                    _state.value = PhysicalRouteRecordingState(ready = true)
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (t: Throwable) {
                // 草稿损坏/读失败：依然置 ready，但标 STORAGE，界面可引导用户丢弃草稿
                _state.value = PhysicalRouteRecordingState(
                    ready = true,
                    issue = PhysicalRouteIssue.STORAGE,
                )
            }
        }
    }

    companion object {
        private const val TAG = "PhysicalRouteRecorder"

        /** 录制中尝试启动模拟时抛出的 message（界面据此提示） */
        const val RECORDING_ACTIVE_MESSAGE: String = "physical_route_recording_active"

        /** 周期落盘间隔 */
        const val CHECKPOINT_INTERVAL_MILLIS: Long = 5_000L

        /** 超过该时长没有任何有效定位就提示"等待 GPS" */
        const val WAITING_TIMEOUT_MILLIS: Long = 10_000L

        /** 至少两个点才允许保存成路线 */
        const val MIN_SAVE_POINTS: Int = 2

        /** 路线名最大长度 */
        const val MAX_NAME_LENGTH: Int = 100

        /** 等待草稿恢复的最长时间 */
        private const val READY_TIMEOUT_MILLIS = 3_000L
    }
}
