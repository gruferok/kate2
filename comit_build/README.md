# EMO

Standalone Android client for VK's audio API. Plays, downloads, and
caches your VK music without depending on the official VK app and
without proxying through any backend of ours.

## Status

Working. Current features:

- **Auth** — phone + password login (2FA SMS / authenticator codes and
  captcha handled inline). Refreshes its own access token via Google FCM
  receipts; optional root fallback that reads the official VK app's
  prefs.
- **Playback** — Media3 / ExoPlayer with HLS support. EQ
  (`DynamicsProcessing`) with per-track overrides. Drag-reorder for the
  play queue. Repeat-cycle button in the notification.
- **Library + offline** — Room cache for library / liked / playlists /
  friends. Drag-reorder (with VK mirror via `audio.reorder` for the
  library). Bulk-delete with multi-select. "Add to playlist" via the
  3-dot menu on any track row.
- **External visible storage** — `/sdcard/EMO/{_audio, My Music, Liked,
  Playlists}/`. HLS streams are downloaded, AES-128 decrypted (when
  needed), concatenated and remuxed to `.m4a` so the files show up in
  any file manager. Category folders contain symlinks (or `.m3u8`
  fallback when FUSE rejects symlinks) into the single `_audio/` pool.
- **Local import** — pick audio files from device storage via SAF;
  imported tracks are first-class (can be added to playlists, liked,
  etc.) and live entirely on device.
- **Remote control** — GDrive-backed config + report channel. Each
  install gets its own per-device folder; a kill-switch flag in
  `config.json` shows a lock overlay. Bug reports + auto-shipped logs.
- **Bluetooth / Auto** — AVRCP next/prev/play/pause intercepted at the
  MediaSession layer and routed through the in-VM queue.

If you want a tour of the codebase, read [`ARCHITECTURE.md`](./ARCHITECTURE.md).
For UI conventions, read [`STYLE_GUIDE.md`](./STYLE_GUIDE.md).
For agent-style context (sharp pointers, "where do I touch X"), read
[`CLAUDE.md`](./CLAUDE.md).

## Build

Requires JDK 21 (the build targets Java 21), Android SDK (compileSdk 34)
with `platform-tools`, NDK 30.0.14904198 and CMake 3.22.1 (for the
libmp3lame JNI).

```bash
# Bash / Git Bash
./gradlew :app:assembleDebug

# PowerShell
.\gradlew.bat :app:assembleDebug
```

`build_apk.bat` wraps the same call. Output APK lives at
`app/build/outputs/apk/debug/app-debug.apk`.

## Install + run

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
adb shell am start -n com.vkontakte.music/com.katplus.app.MainActivity
```

`applicationId` is intentionally `com.vkontakte.music` — that's what
gets VK's audio API to allowlist us.

## Configuration

No API keys to set. VK's allowlisted Kate Mobile `client_id` is
hardcoded in `VkAuthLoginClient.kt`. First launch shows the
phone+password screen.

To enable visible `/sdcard/EMO/` storage: open Settings (gear icon, top
right of Library) → "Расширенное хранилище" → "Разрешить", and grant
`MANAGE_EXTERNAL_STORAGE` in the system settings page that opens.
Migration runs automatically when you return to the app.

To enable GDrive remote-control: set `EMO_BOOTSTRAP_URL` in
`~/.gradle/gradle.properties` (user-level, outside the repo) to a public
Drive URL serving the bootstrap JSON (`{client_id, client_secret,
refresh_token}`). Never put it in the project's tracked
`gradle.properties`: anyone holding the URL gets the Drive credentials.

## Repo layout

```
app/                     Android module — the actual product
docs/archive/            Old implementation plans, kept for reference
build_apk.bat            Convenience wrapper for assembleDebug
gradle/, gradle.properties  Standard Gradle build infra
ARCHITECTURE.md          Module breakdown + invariants
STYLE_GUIDE.md           UI tokens / typography / motion
CLAUDE.md                Pointer doc for AI agents
```

Reverse-engineering scratch (gitignored): `jadx/`, `jadx.zip`,
`vk_apk_extracted/`, `vk_decompiled/`. Used for reference only — the
shipping app does not depend on them.

## Troubleshooting

**Login fails with "Картинка не поддерживается" in the captcha frame.**
The Coil request must include the Kate Mobile User-Agent — without it,
VK's `captcha.php` serves a Russian placeholder PNG. The fix is in
`LoginScreen.CaptchaForm`; if you see this, you're on an older build.

**Library shows "Recovered offline" placeholders.** That's
`CacheRecovery` doing its job — Room metadata was rebuilt from cached
audio bytes after a schema upgrade. Real titles populate the next time
`audio.getById` succeeds.

**`auth.refreshToken` keeps returning error_code=5.** Token age check
in `VkAuthRefreshClient` skips the call if the local token is older
than 3h 45m (VK refuses past that). If even fresh tokens are rejected,
the account needs a full re-auth — open the app and use phone+password.

**Tracks show as cached but play 1–2 sec then stop.** Phantom
`isCached=true` rows with `localFilePath = http://…` (left by an older
broken migration). `StorageMigration.repairCorruptionOnce()` runs once
at cold start and resets them — install the latest build and relaunch.

**`/sdcard/EMO/` is empty even though tracks play.** You haven't
granted `MANAGE_EXTERNAL_STORAGE` yet. Open Settings → "Расширенное
хранилище" → "Разрешить".
