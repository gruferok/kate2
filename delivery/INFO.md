# EMO (Kate2) Technical Information

## Project Architecture

### Android Client (`app/`)
- **UI**: Jetpack Compose with a single-ViewModel (`MusicViewModel`) architecture.
- **Playback**: Media3 / ExoPlayer. Custom `MediaSession` integration with HLS support.
- **Storage**: Room Database (Schema v14). `SimpleCache` for streaming, with a migration pipeline that remuxes HLS segments into standard `.m4a` files in `/sdcard/EMO/`.
- **API**: VK API integration via Kate Mobile `client_id`. Signs requests with MD5. Supports 2FA and captcha.
- **Sync**: Custom LAN sync protocol for communication with the desktop client.

### Windows Client (`desktop/`)
- **Framework**: .NET 8 WPF.
- **Core Logic**: `Emo.Core` (C#) handles VK API, HLS downloading/demuxing, and sync protocols.
- **UI**: XAML-based desktop interface mirroring the mobile experience.

## Key Technical Invariants
1. **Player Repeat Mode**: The low-level Player is always set to `REPEAT_MODE_OFF`. Repeat logic is handled in the ViewModel to manage the custom queue.
2. **Track IDs**: VK track IDs follow the `<owner>_<audio>` format. Local tracks use a `local:` prefix.
3. **Storage Migration**: The app performs one-shot migrations to ensure HLS cached bytes are recovered and ported to external storage safely.
4. **Token Security**: Tokens are never passed in URL query strings; `FormBody` POSTs are used for all sensitive data.

## External Dependencies
- **Android**: Media3, Hilt, Room, Coil, OkHttp, Reorderable.
- **Desktop**: .NET 8, WPF.

## Build Requirements
- **JDK 21**
- **Android SDK (compileSdk 34)**
- **NDK (for libmp3lame JNI)**
- **CMake**
- **.NET 8 SDK (for PC client)**
