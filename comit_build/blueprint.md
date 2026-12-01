# EMO — Blueprint

High-level intent and the decisions that shaped the codebase. Read
[`README.md`](./README.md) for "what is this" and
[`ARCHITECTURE.md`](./ARCHITECTURE.md) for "where is the code".

---

## 1. Goal

A first-class Android music player that:

- Reads, plays, and downloads VK audio via the same `audio.*` methods
  Kate Mobile uses.
- Survives offline — Room cache for the library tables, SimpleCache for
  streamed bytes, `/sdcard/EMO/` for explicit downloads (visible to the
  user in any file manager).
- Refreshes its access token without depending on the official VK app
  being installed (Google FCM receipt + `auth.refreshToken`).
- Lets the user log in directly with phone + password, with full 2FA
  and captcha handling.

## 2. Non-goals

- No HLS-segment ad stripping. VK's `audio.get` carries an `is_ad`
  field; we filter client-side.
- No proxy server, no Python, no FastAPI. The app is the whole stack.
- No iOS, no web.

## 3. Stack

| Layer       | Choice                                          |
|-------------|-------------------------------------------------|
| Language    | Kotlin 1.9+                                     |
| UI          | Jetpack Compose, Material 3                     |
| DI          | Hilt                                            |
| Async       | Kotlin Coroutines + Flow                        |
| Player      | Media3 (ExoPlayer + MediaSession + SimpleCache) |
| Persistence | Room (`music_db`, schema v10)                   |
| Network     | OkHttp 4 + Gson                                 |
| Images      | Coil 2.5                                        |
| Reorder UI  | `sh.calvin.reorderable` 2.2.0                   |

## 4. VK client identity

We emulate **Kate Mobile** because its `client_id` is one of the few
VK still allowlists for `audio.*`:

- `client_id` = `2274003`
- `client_secret` = `hHbZxrka2uZ6jB1inYsH`
- UA = `KateMobileAndroid/56 lite-460 (Android 4.4.2; SDK 19; x86; …)`
- Signing: `MD5("/method/<m>?<sorted&joined>" + client_secret)` → `sig`

If VK ever blocks Kate's `client_id`, we'll swap to genuine VK Android
values; `vk_decompiled/` has the in-progress reverse for that.

## 5. Auth flow

### 5.1 Login

`VkAuthLoginClient` → `POST oauth.vk.com/token` with grant_type=password.
Form body only — password must not appear in URL. Outcomes drive
`LoginUiState`: `Success / NeedSms / NeedCaptcha / WrongCredentials /
Blocked / IoFailure`.

### 5.2 Refresh

`VkAuthRefreshClient` runs three steps on first use:

1. Google Android Checkin → `(AID, security_token)` cached forever.
2. GCM register3 with VK sender id `54740537194` → `receipt`, cached
   14 d then re-issued.
3. `POST api.vk.com/method/auth.refreshToken` with `(access_token,
   receipt)` → new `vk1.a.*` token.

On error_code 5/15/100 the receipt cache is wiped and we retry once.
If the local access_token is older than 3h 45m we skip step 3 entirely
(VK refuses anyway) and fall through to the root fallback.

### 5.3 Root fallback (optional)

`VkTokenRefresher.refreshFromOfficialApp` reads the official VK app's
SharedPreferences via `su -mm`. Off by default; user toggle in Settings.

## 6. Caching strategy

| Item              | Where                              | TTL        | Notes                                          |
|-------------------|------------------------------------|------------|------------------------------------------------|
| Library list      | Room `library_tracks` + `tracks`   | none       | Replaced atomically on `audio.get`             |
| Liked list        | Room `liked_tracks`                | none       | Same shape as library                          |
| Playlist metadata | Room `playlists`                   | none       | Replaced on `audio.getPlaylists`               |
| Playlist tracks   | Room `playlist_tracks`             | none       | Replaced per-playlist on refresh               |
| Streaming bytes   | SimpleCache `cache/media3_cache`   | unbounded  | Survives cold start; rehydrates Room           |
| Downloaded tracks | `/sdcard/EMO/_audio/<id>.m4a`      | none       | User-visible in file manager. AES-128 decrypted, remuxed via MediaMuxer |
| Category views    | `/sdcard/EMO/{My Music,Liked,...}/` | none       | Symlinks (or `.m3u8` fallback) into `_audio/`  |
| FCM receipt       | `vk_auth_cache.xml`                | 14 d       | Re-issued on TTL or refresh failure            |
| EQ profiles       | Room `eq_profiles`                 | none       | Per-app, plus per-track overrides              |
| Logs              | `files/app_log.txt`                | 1 MiB ring | UI viewer in Settings; ships to GDrive on error |

`SimpleCache` uses `NoOpCacheEvictor` (unbounded). A 15 GB library at
~7 MB/track is ~2100 tracks — we'd rather grow disk than have explicit
downloads silently disappear under LRU pressure.

## 7. Where the boundaries are

- **Room** is the cache index. **SimpleCache + `/sdcard/EMO/`** are the
  bytes. They drift only under destructive migration or a bug;
  `CacheRecovery` + `StorageMigration.repairCorruptionOnce` are the
  bridges that fix drift.
- **`MusicViewModel`** is the only ViewModel. Everything UI-facing fans
  out from there. Keeping the count at one means screens don't have to
  coordinate; the cost is a fat VM file. Acceptable trade.
- **`MediaCommandBus`** is the seam between the playback Service and
  the VM for Bluetooth / Auto / notification skip-track / repeat-cycle
  commands. ExoPlayer only ever holds the current `MediaItem`; the
  real queue lives in the VM. The bus is how AVRCP taps reach the
  queue logic.

## 8. Repo layout (logical)

- `app/` — the Android project. The only thing that ships.
- `docs/archive/` — old implementation plans we kept around for context.
- `jadx/`, `vk_decompiled/`, `vk_apk_extracted/` — reference material
  for reverse-engineering, gitignored.

Everything else (`gradle/`, `build_apk.bat`, etc.) is standard Gradle
plumbing.
