# Architecture

Module-by-module breakdown of `app/src/main/java/com/katplus/app/`.
Read [`README.md`](./README.md) for the high-level pitch and
[`STYLE_GUIDE.md`](./STYLE_GUIDE.md) for UI conventions.

This document tracks the **current** state of the codebase — schema
version, package layout, integrations. Update it when you add a module,
bump Room, or change a cross-cutting invariant.

---

## Top level

- `App.kt` — `@HiltAndroidApp`. On `onCreate`:
  - Installs a default uncaught-exception handler that routes crashes into `app_log.txt`.
  - Bootstraps GDrive auth (best-effort, wrapped in try/catch so an expired refresh token doesn't kill the app).
  - Registers a `ProcessLifecycleOwner` observer that drives the 60-s GDrive remote-config poll and retries the storage migration when the user grants `MANAGE_EXTERNAL_STORAGE`.
  - Runs the cold-start migration chain (single coroutine, serialised):
    1. `cacheRecovery.runOnce()` — backfills Room rows from SimpleCache keys after a destructive DB migration.
    2. `cacheJanitor.runOnce()` — sweeps orphan files and stale `isCached=1` rows.
    3. `storageMigration.repairCorruptionOnce()` — one-shot DB repair (resets phantom `isCached` flags, removes url-id orphans).
    4. `storageMigration.healMistakenlyUncachedOnce()` — restores `isCached` for tracks whose bytes still live in SimpleCache.
    5. `storageMigration.migrateHlsOnce()` — ports HLS bytes from SimpleCache to `/sdcard/EMO/_audio/<id>.m4a` via MediaMuxer remux.
    6. `storageMigration.validateCachedFlagsOnce()` — drops `isCached` for rows whose bytes are no longer reachable.
    7. `storageMigration.migrateOnce()` + folder layout creation.
- `MainActivity.kt` — single-activity host. NavHost routes between `login / library / search / liked / playlists / friends / player / equalizer / logs`. It does **not** handle the `katplus-auth://` deep link any more (K-03: the handler trusted an `access_token` from the URL fragment, and an explicit intent bypasses intent filters — see the comment in `onCreate`).

## `data/` — non-UI everything

### `data/session/`
| Class | Role |
|---|---|
| `UserSession` | Token + userId in `user_session.xml`. |
| `AppSettings` | User preferences (`use root fallback`, `gdrive auto-ship`) in `app_settings.xml`. |
| `PlaybackStateStore` | Last-played track + position + queue + `repeatMode` + `shuffleEnabled` for cold-start restore. |
| `VkAuthLoginClient` | OAuth direct grant. 2FA + captcha state machine. POSTs as form-body. |
| `VkAuthRefreshClient` | Google checkin → GCM register3 → `auth.refreshToken`. Receipt cached 14 d. |
| `VkTokenRefresher` | Optional root fallback — reads VK app prefs via `su -mm`. |
| `VkUserAgentProvider`, `VkDeviceIdProvider` | Kate Mobile UA + device-id derivation. |

### `data/repository/`
- `MusicRepository` (interface) and `MusicRepositoryImpl` — single source of truth for VK API calls. All `audio.*` methods route through `performNativeRequest` which signs with MD5 + Kate secret, catches `TokenInvalid` once, attempts `authRefreshClient.refresh()` then optional root fallback.
- Notable methods beyond the basics: `reorderLibrary` (local + `audio.reorder` mirror with throttle), `addTrackToPlaylist` (`audio.add_to_playlist`), `followOrCopyPlaylist`, `deletePlaylist`, `getFriends` / `getFriendPlaylists`, `getRecommendations`.
- `MockMusicRepository` — used in `@Preview`; stub for every interface method.

### `data/local/`
- `AppDatabase` — Room **schema v14** (identityHash `53c3532f…846cc`, exported at `app/schemas/com.katplus.app.data.local.AppDatabase/14.json`, byte-verified in CI). Tables: `tracks / download_queue / sync_playlists / playlist_tracks / library_tracks / liked_tracks / playlists / eq_profiles / track_eq_overrides / pending_upload / pending_playlist_ops / search_history`. Explicit migrations (`MIGRATION_6_7` … `MIGRATION_13_14`); never destructive. Versions 1–5 are pre-release.
- DAOs in `dao/`. Notable: `PlaylistTrackEntity` has explicit `Index("trackId")` for join performance; junction tables expose `removeUrlIdRows()` for the corruption-repair pass.

### `data/backup/` — K-24 export / restore (v1 → v2 transfer)
- `BackupSpec` — the contract: exportFormatVersion=1, dbSchemaVersion, `roomIdentityHash` gate; whitelisted tables (no `download_queue`/`pending_upload`) and non-secret pref files. Secrets (`user_session`, `vk_auth_cache`, `lan_sync`) are never written — and never encrypted with Android Keystore (the key dies with the app UID/signature; see `docs/v2/01-architecture.md` §9).
- `LibraryExportSerializer` — pure Gson JSON round-trip with typed pref markers and a `{"$hex": …}` BLOB marker. Unit-tested including the no-token-leak guarantee.
- `LibraryExportManager` — Cursor dump → `/sdcard/EMO/.emo/export/v1-export.json` via `.part` → fsync → rename; restore validates the version/hash gate then swaps all tables in one `withTransaction` (FKs parked around it), restores prefs, runs `reconcileCacheWithDisk()` + `rebuildCategoryLinks()`. UI: Настройки → «Резервная копия и перенос».

### `data/cache/`
- `MusicCacheManager` — singleton `SimpleCache` at `cache/media3_cache/` with `NoOpCacheEvictor` (unbounded — explicit downloads must never disappear silently). Exposes a `CacheDataSource.Factory` that fans out file/asset/content/http upstreams.
- `DownloadManager` — concurrency-1 queue with retry+backoff. Auto-resumes on cold start (init block kicks `startProcessing()` if `pending > 0`) and on network restoration. After each successful download calls `storageMigration.migrateOneTrack(trackId)` so HLS bytes immediately get remuxed to `.m4a`.
- `NetworkAvailability` — `ConnectivityManager` callback wrapped in `StateFlow<Boolean>`.
- `CacheJanitor` — startup sweep of orphan files and stale `isCached=1` rows. Idempotent. Runs as a sequenced `runOnce().join()` in the App cold-start chain (K-28: no concurrent first-touch with `CacheRecovery`).
- `CacheRecovery` — startup rebuild of Room rows from SimpleCache keys. Filters non-VK-shaped keys (URL segments) so it doesn't pollute the DB. Same sequenced chain (K-28).
- `SpanValidator` (K-09c) — the single source of truth for "is this span set a complete, contiguous object?": zero offset, adjacency, `span.file.length() == span.length`, sum == `knownLength`. Called before any span gluing/`removeSpan` (CacheRecovery, DownloadManager, StorageMigration heal).

### `data/storage/` — external visible storage (`/sdcard/EMO/`)
- `ExternalStorageManager` — owns the `/sdcard/EMO/{_audio, My Music, Liked, Playlists}` tree. Builds symlinks via `Files.createSymbolicLink` with a `.m3u8` fallback when FUSE rejects them. Requires `MANAGE_EXTERNAL_STORAGE` (Android 11+).
- `StorageMigration` — the entire HLS-to-m4a pipeline plus all repair routines. Each step has its own SharedPreferences guard (`KEY_*_DONE`) so re-runs are no-ops. Key public methods:
  - `repairCorruptionOnce()` — DB repair (phantom `isCached`, url-id orphans).
  - `healMistakenlyUncachedOnce()` — restore `isCached` for tracks whose bytes live in SimpleCache.
  - `migrateHlsOnce()` — bulk port: SimpleCache → `_audio/<id>.m4a`.
  - `migrateOneTrack(trackId)` — per-track variant called from `DownloadManager` completion.
  - `portHlsTrack()` — manifest resolution → AES-128 decrypt (when needed) → segment concat → MediaMuxer remux.
- `LocalTrackImporter` — SAF picker pipeline. Copies bytes to `_audio/local_<uuid>.<ext>`, extracts metadata + embedded cover via `MediaMetadataRetriever`, inserts a `TrackEntity` with id `local:<uuid>` (the prefix is the contract that lets VK-API paths short-circuit).

### `data/eq/`
- `EqualizerEngine` — `DynamicsProcessing`-backed parametric EQ. Re-attaches on `onAudioSessionIdChanged` (BT connect, sample-rate switch).
- `EqRepository` — Room-backed profiles + per-track overrides. `ensureDefaultProfile()` seeds a flat 10-band profile on first launch.

### `data/gdrive/` — remote-control channel
- `GDriveAuth` — OAuth via bootstrap URL → `client_id/secret/refresh_token`. Lock-free fast path for cached access token.
- `GDriveClient` — REST v3: multipart upload, files.list, permissions. Used for reports + telemetry uploads only.
- `RemoteConfigPoller` — polls a per-device `config.json` once per minute when the app is foregrounded. Drives `LockState` (kill-switch UX).
- `RemoteNotificationDispatcher` — surfaces remote `notification` field as in-app banner.
- `DeviceIdProvider` — random UUID per install for the per-device folder name.

### `data/log/`
- `AppLogger` — `@Singleton` file logger. Channel-buffered writer on a single IO coroutine. 1 MiB cap with head-truncation.
- `RemoteLogShipper` — uploads to GDrive via persistent queue. Auto-ship hook fires on W/E logs (debounced 30 s) when `gdriveAutoShipEnabled`.
- `UploadWorker` — drains the persistent queue with exponential backoff (1m → 2m → 5m → 10m → 30m → 1h → 6h → dead-letter after 8 attempts).

### `data/remote/`
- `NativeVkClient` — thin OkHttp wrapper. Lets us swap to native TLS spoofing later without touching repository code.

## `service/`
- `MusicPlaybackService` — `MediaSessionService`. Builds the single `ExoPlayer` (with `WAKE_MODE_NETWORK`, `setHandleAudioBecomingNoisy(true)`), wraps it in a `ForwardingPlayer` that forces `COMMAND_SEEK_TO_NEXT/PREVIOUS` available, intercepts BT/Auto skip commands via `MediaSession.Callback` → routes them to the VM's queue via `MediaCommandBus`. Custom layout adds a repeat-cycle button (off/all/one) to the notification. `OngoingMediaNotificationProvider` adds `FLAG_ONGOING_EVENT` so OEMs don't swipe-dismiss it. `onUpdateNotification` forces foreground while `mediaItemCount > 0`.
- `MediaCommandBus` — bidirectional channel between Service and VM. `commands` (Next/Previous/CycleRepeat, replay=0) and `repeatState` (StateFlow back from VM so notification icon stays in sync).
- `PlaybackErrorManager` — bubbles errors out of the service to the VM without coupling Compose to Media3.
- `MusicDownloadService` / `MusicDownloadManagerHelper` — Media3 download scaffolding (mostly unused, kept for future explicit-download flows).

## `ui/` — Compose

### `ui/music/`
- `MusicViewModel` — the only ViewModel. Hilt-scoped to `MainActivity`. Owns the `MediaController`, the play queue (`_playQueue`, `queueIndex`), library/liked/recommendations/playlists/friends flows, download state, login state machine, EQ state, lock state, GDrive shipping, repeat mode (decoupled from `Player.repeatMode` — Player is always `REPEAT_MODE_OFF`, we drive advancement via `_repeatMode`), and the snackbar-style status flows for cache/import/report/playlist actions.
- `MusicPlayerScreen.kt` — full-screen player. Wrapped in `ModalNavigationDrawer` whose drawer is the queue panel. Queue rows support drag-reorder (long-press anywhere on the row) via `sh.calvin.reorderable`.
- `screens/`:
  - `LibraryScreen` — VK library. Multi-select bulk-delete, drag-reorder (local + VK `audio.reorder` mirror), local-import button, settings dialog (with "extended storage" + report-compose).
  - `LikedScreen` — drag-reorder (local), "add to playlist" sheet via 3-dot menu.
  - `PlaylistScreen` — playlists list + per-playlist tracks. Drag-reorder, import-into-playlist button, bulk-delete, follow/copy.
  - `SearchScreen` — VK audio search.
  - `FriendsScreen` — friends list + friend playlists. Resolves `original.owner_id` so followed-playlist tracks fetch correctly.
  - `EqualizerScreen` — parametric EQ UI with mirrored slider fills.
  - `LogViewerScreen` — in-app `app_log.txt` viewer.
- `components/MusicComponents.kt` — `TrackCard` (the workhorse — supports drag handle, reorderable-mode 3-dot menu, add-to-playlist sub-sheet, cache toggle, like, remove-from-library, multi-select trigger). `MiniPlayer`, `ScreenHeader`, `DynamicBackground` (Coil + Palette).

### `ui/auth/`
- `LoginScreen` — phone+password form, SMS form, captcha form, and collapsible "Расширенно" panel with paste-token and root-import fallbacks.

### `ui/lock/`
- `LockOverlay` — full-screen kill-switch UI driven by `RemoteConfigPoller.lockState`.

### `ui/settings/`
- `ReportComposeDialog` — user bug-report form. Wraps `RemoteLogShipper.shipReport`.

### `ui/theme/`
- `Color.kt`, `Type.kt`, `Theme.kt` — Material 3 dark-only theme. Tokens documented in `STYLE_GUIDE.md`.

## `di/AppModule.kt`

Hilt `@Module` with `@Singleton` providers. Most classes use `@Inject constructor`. Explicit migrations only — `fallbackToDestructiveMigrationFrom(1, 2, 3, 4, 5)` covers pre-release versions; from v6 onward we keep data.

## `worker/`
Hilt-wired `WorkManager` workers (currently mostly empty — `UploadWorker` lives in `data/log/` and isn't a Worker, despite the name).

## `utils/`
Small helpers (date formatting, etc.). Avoid growing this.

## Cross-cutting invariants

1. **Tokens never appear in URL query strings.** All sensitive POSTs use `FormBody`.
2. **Logger never echoes raw VK response bodies.** Code + description only.
3. **Room migrations are additive.** Never drop tables, never destructive.
4. **Room is the cache; SimpleCache + `/sdcard/EMO/` are the bytes.** `CacheRecovery` and `StorageMigration.repairCorruptionOnce()` are the bridges.
5. **Local tracks short-circuit VK API calls** — any id starting with `local:` never calls `audio.add` / `audio.delete` / `audio.add_to_playlist`. They live entirely in Room + filesystem.
6. **Player is always `REPEAT_MODE_OFF`.** Our `_repeatMode` flow drives `advanceQueue` semantics; setting Player's mode would loop the single MediaItem we hold.
7. **VK-shaped track ids only.** `<owner>_<audio>` digits (owner can be negative). Anything that doesn't match is garbage from old code paths and gets scrubbed by `repairCorruptionOnce`.

## Where to add things

- **New VK method** → `MusicRepositoryImpl.performNativeRequest` + DTOs in `data/remote/model/` + interface method on `MusicRepository` + Mock stub.
- **New persistent state** → new `@Entity` + DAO + Hilt provider in `AppModule` + a migration in `AppDatabase.companion`. Bump `version`.
- **New screen** → composable file under `ui/music/screens/` + a route in `MainActivity.NavHost`.
- **New setting** → field in `AppSettings` + row in `LibraryScreen.SettingsDialog`.
- **New migration / repair routine** → method on `StorageMigration` guarded by a new `KEY_*_DONE` constant + entry in the App.onCreate chain.
