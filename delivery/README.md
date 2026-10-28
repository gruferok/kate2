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
*Note: This package has been anonymized. No private keys or sensitive credentials are included.*
