# NOTICE

## Copyright

LocationSpoofer Global 16 KB Port

- Copyright (C) 2026 SuseOAA
- Copyright (C) 2026 tf-pogo contributors (16 KB global port modifications)

This program is free software: you can redistribute it and/or modify it under the terms of the GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.

This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License for more details.

The full license text is in `LICENSE`.

## LocationSpoofer

This repository is a modified community port of **LocationSpoofer 3.0.91**. It is not a GitHub fork and is not the original project.

- Original project: [HuangZhuoRui/LocationSpoofer](https://github.com/HuangZhuoRui/LocationSpoofer)
- Original project lineage: HuangZhuoRui and contributors
- 3.0.91 baseline: SuseOAA and contributors
- License: GNU General Public License v3.0 (see `LICENSE`)
- Provenance and modification list: `UPSTREAM.md`

The upstream project and its source are distributed under GPL-3.0. This repository retains that license and the copyright notice above.

## Modifications in this port

Changes made for the 16 KB global port include, but are not limited to:

- Removed Baidu Map, Baidu Location, and Baidu Search dependencies
- Replaced AMap `3dmap` + `search` with the combined AMap `3dmap-location-search` artifact
- Removed the in-app updater UI, startup update check, update dialog, and update screen entry
- Removed hardcoded AMap and Baidu API keys from the public source snapshot
- Added 16 KB page-size verification and documentation

These modifications are distributed under GPL-3.0 as well.

## Third-party components

The project depends on third-party libraries and SDKs, including but not limited to:

- AMap Android SDK (proprietary; fetched from Maven at build time)
- LSPosed / libxposed API
- AndroidX, Kotlin, Ktor/OkHttp, Room, Koin
- ByteDance shadowhook

No proprietary SDK binaries are intentionally redistributed in this source repository. Their licenses and terms remain in effect. You are responsible for complying with the AMap SDK license and any other third-party terms when building or distributing an APK.

## Trademarks

Android, Google Maps, AMap/Gaode, Baidu, KernelSU, Magisk, APatch, LSPosed, and other names are trademarks of their respective owners. This project is not affiliated with or endorsed by them.

## No warranty

This software is provided “as is”, without warranty of any kind. Rooting, LSPosed modules, and system-level hooks can cause data loss or bootloops. Use at your own risk.

## Contact and takedown

Maintainer contact: **zzhe0220@gmail.com**

If you believe any material in this repository or its releases infringes your rights, please contact the address above with the specific URL and details. The relevant content will be reviewed and removed promptly where appropriate.

中文：如认为本项目或 Release 侵犯了你的权益，请联系 **zzhe0220@gmail.com** 并提供具体链接与说明；核实后会尽快删除相关侵权内容。
