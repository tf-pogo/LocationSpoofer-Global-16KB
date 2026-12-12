# Location Spoofer MD3

基于 [LocationSpoofer 3.0.91](https://github.com/HuangZhuoRui/LocationSpoofer) 的**非官方 Material Design 3 Expressive & 16 KB page size 兼容全局版**，适用于已 Root、使用 LSPosed 的 arm64 Android 设备。

本仓库只存放**源码**。APK、签名密钥、API Key 和第三方 SDK 二进制文件不提交到仓库；测试 APK 仅作为 GitHub Release 附件提供。

> 本项目是独立的社区移植版，不是 LocationSpoofer 官方发布。
> 它不是 GitHub fork，与上游作者、高德、百度、Google、KernelSU、LSPosed 均无隶属关系。

## 上游项目

本仓库是 **LocationSpoofer 3.0.91** 的修改版源码快照，不是原项目。

- **原项目：** [HuangZhuoRui/LocationSpoofer](https://github.com/HuangZhuoRui/LocationSpoofer)
- **上游血统：** HuangZhuoRui 及贡献者
- **3.0.91 基线：** SuseOAA 及贡献者
- **许可证：** GPL-3.0（保留；见 [LICENSE](LICENSE) 和 [NOTICE.md](NOTICE.md)）
- **完整来源与修改清单：** [UPSTREAM.md](UPSTREAM.md)

## 开发目标与进度

本节持续跟踪本仓库的功能目标、工程基建与发布进度。

### 已完成

- [x] **3.0.91 全局版 16 KB 移植基线**：移除百度 SDK 与旧 4 KB 对齐依赖，切换至高德 `3dmap-location-search` 合并包，确认全部 arm64-v8a 原生库 `PT_LOAD p_align = 0x4000` 与 `zipalign -P 16` 通过（`v3.0.91-16kb`）
- [x] **仓库合规与维护信息完善**：移除 App 内更新器与硬编码 API Key，保留 GPL-3.0 与上游署名，在 App 信息页展示维护者 GitHub 与联系邮箱（`v3.0.91-16kb-r2`）
- [x] **自动化 CI 构建与 16 KB 校验**：新增 `tools/verify_16kb.sh` 与 GitHub Actions 工作流（`.github/workflows/ci-build.yml`），在推送源码/PR 时自动编译 `globalDebug` arm64-v8a、校验 16 KB 对齐与仓库合规性，并上传测试产物
- [x] **自动化 Release 发布流程**：新增 `.github/workflows/release.yml`，支持推送 `v*` Tag 或在 GitHub Actions 手动触发，自动完成构建、16 KB 门禁校验、生成 SHA-256 与变更日志并发布 GitHub Release
- [x] **App 图标重构与 Android 动态取色适配**：在保留原版经典 GPS 十字准心图标（`ic_menu_mylocation`）造型的基础上重构为高清矢量自适应图标（`@mipmap/ic_launcher` / `@mipmap/ic_launcher_round`），同时适配 Android 12+ 壁纸动态取色（`values-v31` / `values-night-v31` 明暗双色）与 Android 13+ Material You 桌面单色主题图标（`<monochrome>`），并同步更新全分辨率兜底图与通知栏小图标
- [x] **修复双指拖动选点误触发地图缩小**：新增多指触控隔离层（`MapTouchGuardLayout` / `MapOverlayTouchBlocker`），在拖拽地图未松手的同时点击「添加起点 / 添加第 N 个点」等悬浮控件时，自动过滤落入悬浮控件区域的触点，避免底层高德/Google/开放地图误判为双指单击或双指捏合缩小，同时完整保留地图空白区域的正常双指缩放；同步优化开放地图 `TileMapCanvasView` 捏合切回单指拖动时的防跳动与死区处理
- [x] **全应用 Material Design 3 Expressive UI 重构与可选悬浮底栏样式**：全量切换至 Material Design 3 Expressive 主题体系（Android 12+ Monet 动态取色、Expressive 圆角与排版层级、分段设置卡片组、全胶囊主按钮、统一深色图标徽章与色调悬浮控件），全面迁移原有 `MiuixCard` 至 `ExpressiveCard`；在「信息 → 悬浮底栏样式」中支持实时切换**原版液态玻璃悬浮底栏**与参考 FlClash（`prism_ui` `NavigationDock`）设计的**纯 MD3 Expressive 弹性悬浮胶囊底栏**（支持横向拖滑、按下微胀抬升、果冻滑块形变、越界橡皮筋回弹、轻扫预测与触觉反馈）（`v3.0.91-16kb-r3`）

### 下一阶段目标

- [ ] **持续功能演进与问题修复**：围绕 16 KB 全局版稳定性、系统/ROM 适配与功能增强持续迭代，每完成阶段性里程碑自动同步源码并触发 Release 构建
- [ ] **可选独立 Release 签名支持**：后续如配置签名密钥 Secrets（`KEYSTORE_BASE64` / `KEYSTORE_PASSWORD` / `KEY_ALIAS` / `KEY_PASSWORD`），可直接通过同一 Release 工作流构建正式签名版

## 开发与 GitHub 同步

> **任何代码变更都必须 commit 并 push 到本 GitHub 仓库。**

这个公开仓库是 16 KB 移植版的正式源码来源。不要把项目改动只留在本地，也不要把私有开发历史直接推到公开仓库。

### GitHub Actions 自动构建与发版

本仓库已配置两套 GitHub Actions 工作流：

- **CI 自动构建与 16 KB 校验**（[`.github/workflows/ci-build.yml`](.github/workflows/ci-build.yml)）：
  - 触发条件：推送代码或构建配置到 `main`、发起指向 `main` 的 PR、或在 Actions 页面手动触发（`workflow_dispatch`）。
  - 执行内容：检查仓库未混入 APK/密钥/真实 API Key → 安装 JDK 21 / Android SDK 37 / Build-Tools 36.0.0 / NDK r28c / CMake 3.31.6 → 构建 `:app:assembleGlobalDebug` → 运行 `bash tools/verify_16kb.sh` 验证 16 KB 对齐 → 上传 APK 与 `.sha256` 作为 Artifact（保留 14 天）。
- **自动构建并发布 Release**（[`.github/workflows/release.yml`](.github/workflows/release.yml)）：
  - 触发条件：推送以 `v` 开头的版本 Tag（例如 `git tag v3.0.91-16kb-r3 && git push origin v3.0.91-16kb-r3`），或在 Actions 页面手动点击 **Run workflow** 并填写目标 Tag。
  - 执行内容：自动编译 arm64-v8a APK（默认 `debug` 测试签名；若已配置 keystore Secrets 并选择 `release` 则使用正式签名）→ 强制通过 `tools/verify_16kb.sh` 16 KB 门禁校验 → 自动生成提交变更日志、SHA-256 与 16 KB 校验表 → 自动发布 GitHub Release 并附带 APK 与 `.sha256`。

### 维护者检查清单

1. 在分支或 `main` 上完成修改，并同步更新 `README.md` 中的**开发目标与进度**。
2. 本地构建（`./gradlew :app:assembleGlobalDebug`）或提交后等待 CI 自动构建验证。
3. 运行 16 KB 检查（`bash tools/verify_16kb.sh <apk>`，含 `zipalign -P 16`、`Stored` 校验与 ELF `PT_LOAD p_align` 验证）。
4. 确认暂存区没有 API Key、keystore、APK、日志或 `archive/` 内容。
5. 提交并 push 到 `main`；达到阶段性里程碑时推送 `v*` Tag（或手动触发 Release 工作流）自动发布新版本。
6. 确认 GitHub Actions 运行通过且 Release 附件完整。

如果同时在私有开发树中工作，只把源码变更复制到净化后的公开快照；不要发布私有历史、凭据、签名材料或构建产物。不要改写已经公开的历史，用新 commit 追加。

## 当前状态

- 基线：LocationSpoofer `3.0.91`（versionCode `30091`）
- 构建变体：仅 **global**
- ABI：仅 **arm64-v8a**
- 最低 Android：API 26（Android 8.0）
- targetSdk：37
- 已验证构建环境：JDK 21、Android SDK 37、NDK r28c、CMake 3.31.6
- 16 KB 验证：6 个 arm64 native 库均为 `PT_LOAD p_align = 0x4000`
- APK ZIP 对齐：`zipalign -P 16` 通过
- 签名：默认仅使用 **debug 签名**

## 下载

见 [Releases 页面](https://github.com/tf-pogo/Location-Spoofer-MD3/releases)。

最新版本是 [`v3.0.91-16kb-r3`](https://github.com/tf-pogo/Location-Spoofer-MD3/releases/tag/v3.0.91-16kb-r3)，包含：

- `LocationSpoofer-3.0.91-globalDebug-arm64-v8a.apk`
- Debug 签名，由 GitHub Actions 自动构建并通过 16 KB 页面对齐检查，仅供测试
- 大小：72,598,080 字节
- SHA-256：`5016F8338A0EA5C092F8081441BB7BCBCCA29355292F26BC51325D534ECEDF3F`

本版本包含全应用 Material Design 3 Expressive 重构、可切换的液态玻璃 / FlClash 风格 MD3 弹性悬浮底栏、保留原版 GPS 十字准心与中心圆点的动态取色自适应图标、多指拖拽选点误触发缩小修复，以及 GitHub Actions 自动化构建与发版流程。

安装前请阅读 Release 说明和下面的安装/回滚部分。

## 相对 3.0.91 的改动

- 移除百度地图/定位/搜索 SDK
- 把分离的高德 `3dmap` + `search` 依赖替换为 `3dmap-location-search` 合并包
- 移除 App 内更新入口、启动更新检查、更新弹窗和更新页面入口
- 移除硬编码的高德/百度 API Key，改为占位符
- 保留原有 LSPosed Hook、全局作用域、定位/路线逻辑和传感器模拟代码

移除百度后，也一并移除了旧的 4 KB 对齐库：`libBaiduMapSDK_*`、`liblocSDK8b`、`libtiny_magic`，以及百度带入的 `libc++_shared`。

## 环境要求

### 设备

- arm64 Android 设备
- 已通过 KernelSU、APatch 或 Magisk 获取 Root
- 已安装 LSPosed（或兼容的 libxposed 实现）
- 具备 bootloop 回滚能力（安全模式 / Recovery / ADB）

### 构建主机

- JDK **21**
- Android SDK Platform **37**
- Android SDK Build-Tools **36.0.0** 或更新
- Android NDK **28.2.13676358**（r28c）或更新
- CMake **3.31.6**
- Gradle wrapper **9.6.1**（已包含）

## 构建

```bash
export JAVA_HOME=/path/to/jdk-21
export ANDROID_HOME=/path/to/android-sdk
export ANDROID_SDK_ROOT="$ANDROID_HOME"

./gradlew :app:assembleGlobalDebug
```

Windows：

```powershell
$env:JAVA_HOME = 'C:\path\to\jdk-21'
$env:ANDROID_HOME = 'C:\path\to\android-sdk'
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME

.\gradlew.bat :app:assembleGlobalDebug
```

产物路径：

```text
app/build/outputs/apk/global/debug/LocationSpoofer-<version>-globalDebug-arm64-v8a.apk
```

默认使用 debug 签名；如果要使用自己的 release keystore，可通过 `keystore.properties` 或 `app/build.gradle.kts` 中说明的环境变量提供。

## 高德 API Key

Manifest 中的 Key 是占位符 `YOUR_AMAP_API_KEY`，不是可用 Key。

要使用高德地图/搜索：

1. 在 <https://console.amap.com/dev/key/app> 创建 Android Key。
2. 绑定包名 `com.vincenthzr.locationspoofer`。
3. 绑定你用于签名的证书 SHA-1。默认 debug keystore 可以用以下命令查看：

   ```bash
   keytool -list -v -keystore ~/.android/debug.keystore \
     -alias androiddebugkey -storepass android -keypass android
   ```

4. 在 App 内进入 **设置 → 地图引擎 → 高德地图 API Key**，填入 Key。
5. 强制停止 App 后重新打开。

没有有效 Key 时，高德地图瓦片或 POI 搜索可能不可用。请不要把自己的 Key 提交到仓库。

## 安装

1. 先备份需要的数据。覆盖安装不同签名的版本必须先卸载。
2. 卸载已有的、签名不同的 LocationSpoofer。
3. 安装 debug APK：

   ```bash
   adb install app/build/outputs/apk/global/debug/LocationSpoofer-*-globalDebug-arm64-v8a.apk
   ```

4. 打开 LSPosed，启用 **LocationSpoofer**，作用域选择 **系统框架、电话、蓝牙**。
5. 重启手机。
6. 打开 App，授予 Root 和所需权限，然后配置位置。

Global 模式会 Hook 系统进程。启用前请确保准备好回滚方案。

## 16 KB 验证

已验证构建只包含以下 arm64 native 库：

| 库                             | `p_align` |
| ------------------------------ | --------- |
| `libAMapSDK_MAP_v11_3_100.so`  | `0x4000`  |
| `libapssdk.so`                 | `0x4000`  |
| `libstep_global.so`            | `0x4000`  |
| `libshadowhook.so`             | `0x4000`  |
| `libshadowhook_nothing.so`     | `0x4000`  |
| `libandroidx.graphics.path.so` | `0x4000`  |

检查 APK（一键执行 `zipalign -P 16`、原生库未压缩 `Stored` 校验以及全部 `PT_LOAD p_align >= 0x4000` 检查）：

```bash
bash tools/verify_16kb.sh app/build/outputs/apk/global/debug/LocationSpoofer-*-globalDebug-arm64-v8a.apk
```

也可以单独运行 `zipalign`：

```bash
zipalign -c -P 16 -v 4 your.apk
```

`libstep_global.so` 由本仓库构建；其他库来自 Gradle 依赖。修改依赖版本后需要重新检查。

## 限制

- 仅提供 global 变体；不包含 `scoped` 变体。
- 仅支持 arm64-v8a。
- 已移除百度地图渲染和百度 POI 搜索。
- 已移除 App 内更新检查。
- Release APK 为 debug 签名，仅供测试，不要当作官方或稳定版发布。
- 不保证能绕过第三方检测或反作弊系统。
- 不提供任何担保，使用风险自负。

## 联系方式与侵权处理

维护者邮箱：**zzhe0220@gmail.com**

GitHub：<https://github.com/tf-pogo>

App 信息页也显示同样的两个入口：`github.com/tf-pogo` 和 `mailto:zzhe0220@gmail.com`。

如认为本仓库、某个 Release 或其中内容侵犯了你的权益，请发送邮件至上述地址，并提供：

- 仓库或 Release 的具体链接
- 涉及的具体内容
- 你的权利说明和希望采取的处理方式

核实后会尽快删除相关侵权内容。

## 许可证

本项目采用 **GNU General Public License v3.0**。见 [LICENSE](LICENSE) 和 [NOTICE.md](NOTICE.md)。

原项目和本移植版都是自由软件；再分发和修改必须遵守 GPL-3.0，包括保留版权与许可证声明，并提供对应源码。

## 致谢

- LocationSpoofer 上游血统：HuangZhuoRui 及贡献者
- 3.0.91 基线：SuseOAA 及贡献者
- 16 KB 全局移植：tf-pogo 贡献者
- 高德 SDK、LSPosed API、AndroidX、shadowhook 等依赖归各自所有者
