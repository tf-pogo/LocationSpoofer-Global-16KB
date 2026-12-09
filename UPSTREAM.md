# Upstream attribution

This repository is an **unofficial, modified source snapshot**. It is **not** a GitHub fork and is not the original LocationSpoofer project.

## Upstream project

- **Project:** LocationSpoofer
- **Original repository:** <https://github.com/HuangZhuoRui/LocationSpoofer>
- **Upstream lineage:** HuangZhuoRui and contributors
- **Baseline used by this port:** LocationSpoofer `3.0.91` (versionCode `30091`)
- **Baseline source credit:** SuseOAA and contributors
- **Upstream commit in the 3.0.91 snapshot:** `abb98ef` (`3.0.91: expand diagnostics detail for multi-app location issues`)
- **License:** GNU General Public License v3.0

The upstream code and this modified version are distributed under GPL-3.0. The copyright notice for the 3.0.91 baseline is retained in [`NOTICE.md`](NOTICE.md); the full license text is in [`LICENSE`](LICENSE).

## What this repository changes

- Removes the Baidu Map/Location/Search SDKs
- Replaces separate AMap `3dmap` + `search` dependencies with the combined `3dmap-location-search` package
- Removes the in-app updater UI, startup update check, update dialog, and update screen entry
- Replaces hardcoded AMap/Baidu API keys with placeholders
- Documents and verifies 16 KB page-size alignment for the global arm64 build

The complete corresponding source for these modifications is this repository. No proprietary AMap/Baidu SDK binaries are intentionally redistributed here; Gradle resolves those dependencies from their respective repositories.

## Not affiliated

This port is not affiliated with, endorsed by, or maintained by:

- the original LocationSpoofer author or contributors
- AMap / Gaode
- Baidu
- Google
- KernelSU, Magisk, APatch, or LSPosed

Third-party names and trademarks belong to their respective owners.

## License and redistribution

If you redistribute this port or a modified APK, you must comply with GPL-3.0, including providing the corresponding source and preserving the copyright and license notices. You are also responsible for complying with the separate terms of any proprietary SDK (including AMap) used to build an APK.
