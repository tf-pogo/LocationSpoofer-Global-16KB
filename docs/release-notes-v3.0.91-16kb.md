# v3.0.91-16kb — Global arm64 test build

Unofficial **16 KB page-size compatible global build** of LocationSpoofer 3.0.91.

This is a community port, not an official LocationSpoofer release. It is not a GitHub fork and is not affiliated with the upstream author, AMap, Baidu, Google, KernelSU, or LSPosed.

## Asset

- File: `LocationSpoofer-3.0.91-globalDebug-arm64-v8a.apk`
- Size: 72,554,073 bytes (69.19 MiB)
- SHA-256: `D8AC2C4A74E7A0D5BD8B4851281674235DEFBEC096605F5A9C92FBACF002A16F`
- Version: `3.0.91` (versionCode `30091`)
- ABI: `arm64-v8a`
- Min Android: API 26
- Signing: **Android Debug** (`CN=Android Debug`), for testing only

## What changed

- Removed Baidu Map/Location/Search SDKs
- Replaced separate AMap `3dmap` + `search` with the combined `3dmap-location-search` package
- Removed the in-app updater UI, startup update check, update dialog, and update screen entry
- Replaced hardcoded AMap/Baidu API keys with placeholders
- Verified 16 KB page-size compatibility for the global arm64 build

## 16 KB verification

All six arm64 native libraries have `PT_LOAD p_align = 0x4000`:

- `libAMapSDK_MAP_v11_3_100.so`
- `libapssdk.so`
- `libstep_global.so`
- `libshadowhook.so`
- `libshadowhook_nothing.so`
- `libandroidx.graphics.path.so`

`zipalign -c -P 16 -v 4` passes.

## Install

1. This APK uses a debug certificate. Uninstall any existing LocationSpoofer build signed with a different certificate; app data will be lost.
2. Install with `adb install` or a file manager.
3. Enable **LocationSpoofer** in LSPosed.
4. For global mode, select scope **System Framework / Phone / Bluetooth**.
5. Reboot.
6. Open the app, grant Root and permissions, and configure a location.

AMap map/search requires your own AMap Android key bound to package `com.vincenthzr.locationspoofer` and your signing certificate's SHA-1. Enter it under **Settings → Map Engine → AMap API Key**.

## Upstream and license

- Original project: [HuangZhuoRui/LocationSpoofer](https://github.com/HuangZhuoRui/LocationSpoofer)
- 3.0.91 baseline: SuseOAA and contributors
- Upstream lineage: HuangZhuoRui and contributors
- License: GNU GPL-3.0 — see the repository `LICENSE` and `NOTICE.md`
- Full provenance: [UPSTREAM.md](https://github.com/tf-pogo/LocationSpoofer-Global-16KB/blob/main/UPSTREAM.md)

The complete corresponding source for this build is the public repository:

<https://github.com/tf-pogo/LocationSpoofer-Global-16KB>

## Contact and takedown

Maintainer contact: **zzhe0220@gmail.com**

If you believe this release or its contents infringe your rights, please email the address above with the release URL, the specific material, and a short explanation. The relevant content will be reviewed and removed promptly where appropriate.

## 中文说明

这是 LocationSpoofer `3.0.91` 的社区 16 KB 兼容移植版，**global / arm64 / debug 签名**，仅供测试。

- 已移除百度 SDK，改用高德 `3dmap-location-search` 合并包
- 已移除 App 内版本更新入口和启动更新检查
- 高德/百度 Key 已移除，需要自行申请高德 Key 并在设置中填写
- 6 个 arm64 `.so` 均已按 16 KB 对齐

安装前请卸载签名不同的旧版；需要 Root + LSPosed，并准备好 bootloop 回滚方案。

**联系方式 / 侵权处理**：`zzhe0220@gmail.com`。如认为本项目或 Release 侵犯了你的权益，请邮件联系并提供具体链接与说明，核实后会尽快删除相关侵权内容。

许可证：GPL-3.0。
