# LocationSpoofer Global 16 KB

An unofficial **16 KB page-size compatible global build** of [LocationSpoofer 3.0.91](https://github.com/HuangZhuoRui/LocationSpoofer), for rooted arm64 Android devices using LSPosed.

This repository contains **source code only**. No APK, signing key, API key, or proprietary SDK binary is committed. A debug-signed test APK is provided as a GitHub Release asset, not as a repository file.

> This is an independent community port, not an official LocationSpoofer release.
> It is not a GitHub fork and is not affiliated with the upstream author, AMap, Baidu, Google, KernelSU, or LSPosed.

## Upstream

This repository is a modified source snapshot of **LocationSpoofer 3.0.91**, not the original project.

- **Original project:** [HuangZhuoRui/LocationSpoofer](https://github.com/HuangZhuoRui/LocationSpoofer)
- **Upstream lineage:** HuangZhuoRui and contributors
- **3.0.91 baseline:** SuseOAA and contributors
- **License:** GPL-3.0 (retained; see [LICENSE](LICENSE) and [NOTICE.md](NOTICE.md))
- **Full provenance and modification list:** [UPSTREAM.md](UPSTREAM.md)

## Development and GitHub sync

> **Every code change must be committed and pushed to this GitHub repository.**

This public repository is the canonical source for the 16 KB port. Do not keep project changes only on a local machine, and do not push a private development history directly.

Maintainer checklist:

1. Make the change on a branch.
2. Build it locally (`./gradlew :app:assembleGlobalDebug`).
3. Run the 16 KB checks (`zipalign -P 16` and ELF `p_align` verification).
4. Confirm no API key, keystore, APK, log, or `archive/` content is staged.
5. Commit and push to `main` (or open a pull request).
6. Verify the GitHub commit reflects the change.

If you maintain a separate private tree, copy only the source changes into the sanitized public snapshot; never publish private history, credentials, signing material, or build artifacts. Do not rewrite already published history; add new commits instead.

There is currently no GitHub Actions workflow in this repository, so the build and 16 KB verification are manual.

## Status

- Base: LocationSpoofer `3.0.91` (versionCode `30091`)
- Flavor: **global** only
- ABI: **arm64-v8a** only
- Minimum Android: API 26 (Android 8.0)
- Target SDK: 37
- Build verified with JDK 21, Android SDK 37, NDK r28c, CMake 3.31.6
- 16 KB verification: all six arm64 native libraries have `PT_LOAD p_align = 0x4000`
- APK ZIP alignment: `zipalign -P 16` passes
- Signing in this repository: **debug signing only** by default

## Download

See the [Releases page](https://github.com/tf-pogo/LocationSpoofer-Global-16KB/releases).

The latest release is [`v3.0.91-16kb-r2`](https://github.com/tf-pogo/LocationSpoofer-Global-16KB/releases/tag/v3.0.91-16kb-r2), containing:

- `LocationSpoofer-3.0.91-globalDebug-arm64-v8a.apk`
- Debug-signed, for testing only
- Size: 73,814,429 bytes
- SHA-256: `C67CB5F8831AF4C874AF75FD1E35EF43DA29595011930F4A96567EC8F4AA5C52`

This build also updates the in-app Info page: it links to the maintainer's GitHub (`github.com/tf-pogo`) and contact email (`zzhe0220@gmail.com`).

Read the release notes and the install/rollback section below before installing.

## What changed from 3.0.91

- Removed the Baidu Map/Location/Search SDKs
- Replaced separate AMap `3dmap` + `search` artifacts with the combined `3dmap-location-search` package
- Removed the in-app updater UI, startup update check, update dialog, and update screen entry point
- Replaced hardcoded AMap/Baidu API keys with placeholders
- Kept the existing LSPosed hooks, global scope, location/route logic, and sensor simulation code

The removal of Baidu also removes the old 4 KB-aligned libraries (`libBaiduMapSDK_*`, `liblocSDK8b`, `libtiny_magic`, and the `libc++_shared` bundled by Baidu).

## Requirements

### Device

- arm64 Android device
- Root via KernelSU, APatch, or Magisk
- LSPosed (or a compatible libxposed implementation)
- Ability to recover from a bootloop (safe mode / recovery / ADB)

### Build host

- JDK **21**
- Android SDK Platform **37**
- Android SDK Build-Tools **36.0.0** or newer
- Android NDK **28.2.13676358** (r28c) or newer
- CMake **3.31.6**
- Gradle wrapper **9.6.1** (included)

## Build

```bash
export JAVA_HOME=/path/to/jdk-21
export ANDROID_HOME=/path/to/android-sdk
export ANDROID_SDK_ROOT="$ANDROID_HOME"

./gradlew :app:assembleGlobalDebug
```

On Windows:

```powershell
$env:JAVA_HOME = 'C:\path\to\jdk-21'
$env:ANDROID_HOME = 'C:\path\to\android-sdk'
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME

.\gradlew.bat :app:assembleGlobalDebug
```

Output:

```text
app/build/outputs/apk/global/debug/LocationSpoofer-<version>-globalDebug-arm64-v8a.apk
```

The build is debug-signed unless you provide your own release keystore through `keystore.properties` or the environment variables documented in `app/build.gradle.kts`.

## AMap API key

The manifest contains the placeholder `YOUR_AMAP_API_KEY`. It is intentionally not a working key.

To use AMap map/search:

1. Create an Android key at <https://console.amap.com/dev/key/app>.
2. Bind it to package name `com.vincenthzr.locationspoofer`.
3. Bind the SHA-1 of the certificate used to sign your build. For the default debug keystore you can print it with:

   ```bash
   keytool -list -v -keystore ~/.android/debug.keystore \
     -alias androiddebugkey -storepass android -keypass android
   ```

4. Enter the key in the app under **Settings → Map Engine → AMap API Key**.
5. Force-stop and reopen the app.

Without a valid key, AMap map tiles or POI search may not work. Do not commit your personal key.

## Install

1. Back up anything you need. Installing over a differently signed build requires uninstalling it.
2. Uninstall any existing LocationSpoofer build with a different signature.
3. Install the debug APK:

   ```bash
   adb install app/build/outputs/apk/global/debug/LocationSpoofer-*-globalDebug-arm64-v8a.apk
   ```

4. Open LSPosed, enable **LocationSpoofer**, and select the global scope: **System Framework**, **Phone**, **Bluetooth**.
5. Reboot.
6. Open the app, grant Root and the requested permissions, then configure a location.

The global mode hooks system processes. Make sure you have a rollback plan before enabling it.

## 16 KB verification

The verified build contains only these arm64 native libraries:

| Library                        | `p_align` |
| ------------------------------ | --------- |
| `libAMapSDK_MAP_v11_3_100.so`  | `0x4000`  |
| `libapssdk.so`                 | `0x4000`  |
| `libstep_global.so`            | `0x4000`  |
| `libshadowhook.so`             | `0x4000`  |
| `libshadowhook_nothing.so`     | `0x4000`  |
| `libandroidx.graphics.path.so` | `0x4000`  |

Check an APK with:

```bash
zipalign -c -P 16 -v 4 your.apk
```

`libstep_global.so` is built from this repository. The other libraries come from Gradle dependencies; check them again after changing dependency versions.

## Limitations

- Global flavor only; the `scoped` flavor is not part of this port.
- arm64-v8a only.
- Baidu map rendering and Baidu POI search were removed.
- The in-app update checker was removed.
- The release APK is debug-signed and intended for testing only; do not present it as an official or stable build.
- No guarantee against third-party detection or anti-cheat systems.
- No warranty; use at your own risk.

## Contact and takedown

Maintainer contact: **zzhe0220@gmail.com**

GitHub: <https://github.com/tf-pogo>

The app's Info page contains the same two links: `github.com/tf-pogo` and `mailto:zzhe0220@gmail.com`.

If you believe this repository, a release, or any included material infringes your rights, please email the address above with:

- the repository or release URL
- the specific material concerned
- a short explanation of your rights and the requested action

I will review the request and remove the relevant content promptly where appropriate.

中文：如认为本项目或 Release 侵犯了你的权益，请发送邮件至 **zzhe0220@gmail.com**，附上具体链接、涉及内容及权利说明；核实后会尽快删除相关侵权内容。

## License

This project is licensed under the **GNU General Public License v3.0**. See [LICENSE](LICENSE) and [NOTICE.md](NOTICE.md).

The original project and this port are free software; redistribution and modification must comply with GPL-3.0, including preserving copyright and license notices and providing the corresponding source.

## Credits

- LocationSpoofer upstream lineage: HuangZhuoRui and contributors
- 3.0.91 baseline: SuseOAA and contributors
- 16 KB global port: tf-pogo contributors
- AMap SDK, LSPosed API, AndroidX, shadowhook, and other dependencies belong to their respective owners

## 中文说明

这是 LocationSpoofer `3.0.91` 的社区 16 KB 兼容移植版，仅包含 **global / arm64** 构建：

- 已移除百度 SDK，改用高德 `3dmap-location-search` 合并包
- 已移除 App 内版本更新入口和启动更新检查
- 已移除硬编码的高德/百度 Key，需要自行申请高德 Key 并在设置中填写
- 已验证 6 个 arm64 `.so` 全部按 16 KB 对齐
- 默认 debug 签名，只适合自用测试

使用前请确认已 Root、已安装 LSPosed，并准备好 bootloop 回滚方案。许可证为 GPL-3.0。
