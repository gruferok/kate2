# EMO - Kate2 Project Delivery

This package contains the standalone Android client and the Windows desktop client for the Kate2 project.

## Package Contents

- **mobile/**: Android music client (`kate2-mobile.apk`).
- **pc/**: Windows desktop client (C# .NET 8 WPF).
- **INFO.md**: Project summary, architecture, and usage instructions.

## Project Summary

EMO is an open-source music client for VK. It communicates directly with `api.vk.com` without a backend.

### Key Features
- **Android Client**: Kotlin + Compose + Media3 + Room. Handles playback, offline caching, and library management.
- **Windows Client**: C# .NET 8 WPF. Provides desktop playback and LAN sync capabilities.
- **Offline First**: Remuxes HLS streams to `.m4a` for local playback and external storage access.
- **LAN Sync**: Synchronizes playback and discovery between PC and Mobile.

## Usage Instructions

### Mobile (Android)
1. Transfer `kate2-mobile.apk` to your device.
2. Install the APK.
3. On first launch, login with your VK credentials.
4. To enable external storage, go to Settings -> "Расширенное хранилище" -> "Разрешить".

### PC (Windows)
1. Run `EMO.exe` from the `pc/` folder.
2. Follow the on-screen instructions for login and syncing.

---

## Known limitations of this build

Verified against the shipped bytes during the review round (2026-10-28); see
`rev/report/consensus.md` for the full record.

* **Debug build type (K-41).** `mobile/kate2-mobile.apk` carries
  `android:debuggable="true"` (`versionCode=1`, `versionName=1.0`). On a device
  that installed it, `adb shell run-as com.vkontakte.music` can read the app's
  private prefs — including `app_settings.xml` (the bootstrap blob, once fetched)
  and `user_session.xml`. A JDWP debugger can also attach. **Do not distribute
  this file as a release**; build `:app:assembleRelease` instead.
* **Not anonymised (K-01).** The bootstrap pointer is embedded as a string in
  `classes8.dex`, `classes11.dex` and `classes15.dex`. The *contents* of the
  referenced file (Drive client secret + refresh token) are fetched at runtime and
  are **not** part of the APK — but the pointer itself is present and points at
  live credentials, so it has to be rotated rather than merely deleted from text.
* **Not reproducible from this tree (K-01b, K-24).** `EMO_BOOTSTRAP_URL` comes
  from `~/.gradle/gradle.properties`, and the release type is signed with a local
  debug keystore. Rebuilding this exact APK from a clean checkout is not possible.
* **VK client secret is in the APK (K-36).** The Kate Mobile `client_id`/secret
  pair is a source literal and ships in the dex. That is a separate, deliberate
  design decision (the client impersonates Kate Mobile to reach the unofficial
  API) and is recorded, not hidden, here.
