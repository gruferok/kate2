# Agent Pointer Doc

A sharp navigation file for Claude / other AI agents working on this
repo. Skip the prose, jump to coordinates. For prose see
[`README.md`](./README.md), [`ARCHITECTURE.md`](./ARCHITECTURE.md),
[`blueprint.md`](./blueprint.md).

## What this app is

- Android music client. Talks directly to `api.vk.com`. No backend.
- Kotlin + Compose + Hilt + Media3 + Room (schema v14).
- `applicationId = com.vkontakte.music` (intentional — VK allowlists this id).
- Top-level dirs that matter: `app/`. Everything else is build infra or
  reverse-engineering reference (gitignored).

## Build / install

```bash
./gradlew :app:assembleDebug         # APK at app/build/outputs/apk/debug/app-debug.apk
```

`EMO_BOOTSTRAP_URL` (GDrive creds bootstrap) lives in
`~/.gradle/gradle.properties`, never in the repo. Without it the build still
works; GDrive remote-config / log shipping just stays off.

Device check (Windows):
```powershell
$adb = "C:\Users\Miia\AppData\Local\Android\Sdk\platform-tools\adb.exe"
& $adb devices
& $adb install -r app\build\outputs\apk\debug\app-debug.apk
& $adb shell am force-stop com.vkontakte.music
& $adb shell monkey -p com.vkontakte.music -c android.intent.category.LAUNCHER 1
```

When `adb` isn't on PATH (common here), always invoke via the full path
above. Don't rely on PATH lookups.

## Coordinates — "where do I touch X"

| Concern | File(s) |
|---|---|
| Cold-start sequencing | `app/.../App.kt onCreate` |
| Single VM, everything UI fans out from here | `app/.../ui/music/MusicViewModel.kt` |
| The track-row widget (drag, sheet, picker, icons) | `app/.../ui/music/components/MusicComponents.kt` |
| Library / Liked / Playlist / Search / Friends / EQ / Logs screens | `app/.../ui/music/screens/` |
| Full-screen player + queue panel | `app/.../ui/music/MusicPlayerScreen.kt` |
| Foreground playback service, notification, BT intercept | `app/.../service/MusicPlaybackService.kt` |
| BT/Auto skip command channel (Next/Previous/CycleRepeat) | `app/.../service/MediaCommandBus.kt` |
| Headless queue control after task swipe (VM dead, service alive) | `app/.../service/HeadlessQueueController.kt` — acts only while `MediaCommandBus.vmHandlesCommands == false`; its skip rules MUST mirror `MusicViewModel.advanceQueue` (unit-tested in `HeadlessQueueLogicTest`) |
| Stable artwork cache keys + offline notification covers | `app/.../data/cache/CoverCacheKey.kt`, `app/.../service/CoilBitmapLoader.kt` |
| VK API calls, signing, refresh-on-fail | `app/.../data/repository/MusicRepositoryImpl.kt` |
| Search tabs / artist page / similar (catalog.* on v5.199, tree parser) | `app/.../data/repository/{Discovery.kt,VkCatalogParser.kt}`, "Discovery" section of `MusicRepositoryImpl`, VM sections "Search"/"Artist page"/"Discovery lists", `ui/music/DiscoveryState.kt`, `ui/music/DiscoveryNav.kt`, `ui/music/screens/{SearchScreen,ArtistScreen,DiscoveryListScreen}.kt` |
| Track ⋮ menu extra actions (similar / go to artist) | `LocalTrackMenuActions` provided in `MainActivity.MainScreen`, consumed by `TrackCard` |
| LAN sync with the PC app (discovery, PIN pairing, remote, handoff, follow) | `app/.../sync/`, `ui/music/screens/DevicesScreen.kt`; wire contract `docs/lan-sync-protocol.md` (shared with `desktop/`) |
| Windows desktop client (C# .NET 8 WPF) | `desktop/` — see `desktop/README.md`, `desktop/VIEWS_CONTRACT.md` |
| Login state machine | `app/.../data/session/VkAuthLoginClient.kt` |
| Token refresh via FCM receipt | `app/.../data/session/VkAuthRefreshClient.kt` |
| Room schema + DAOs | `app/.../data/local/` (version field in `AppDatabase.kt`) |
| Track entity | `app/.../data/local/entity/TrackEntity.kt` |
| Streaming + download cache | `app/.../data/cache/MusicCacheManager.kt`, `DownloadManager.kt` |
| External visible `/sdcard/EMO/` storage layout | `app/.../data/storage/ExternalStorageManager.kt` |
| HLS → m4a remux + repair routines | `app/.../data/storage/StorageMigration.kt` |
| SAF picker → local import | `app/.../data/storage/LocalTrackImporter.kt` |
| EQ engine + profiles | `app/.../data/eq/` |
| GDrive remote-config / kill-switch / log shipping | `app/.../data/gdrive/`, `data/log/` |
| Hilt providers | `app/.../di/AppModule.kt` |
| Manifest | `app/src/main/AndroidManifest.xml` |
| Permissions | `INTERNET`, `WAKE_LOCK`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `POST_NOTIFICATIONS`, `MANAGE_EXTERNAL_STORAGE`, legacy `READ_/WRITE_EXTERNAL_STORAGE` (maxSdk 29) |

## Invariants — don't violate these

1. **Player is always `REPEAT_MODE_OFF`.** Our `_repeatMode` flow drives
   `advanceQueue`; setting Player's mode loops the single MediaItem we
   hold (the real queue lives in the VM).
2. **`Player.repeatMode` callback must not write back to `_repeatMode`
   in a way that fights the user.** See `onRepeatModeChanged` in
   `MusicViewModel`: external (BT) writes are mirrored into our flow
   AND forced back to OFF on the Player. Don't simplify this.
3. **Local tracks (`id` starts with `local:`) short-circuit VK API.**
   Any `audio.add` / `audio.delete` / `audio.add_to_playlist` call must
   early-return for `local:` ids and only update Room.
4. **VK track ids are `<owner>_<audio>`.** Owner can be negative.
   `CacheRecovery` filters via `^-?\d+_\d+$`. Anything else is garbage
   from old code paths and gets scrubbed by `repairCorruptionOnce`.
5. **Tokens never appear in URL query strings.** Sensitive POSTs use
   `FormBody`.
6. **Room migrations are additive.** Never drop tables. Never
   `fallbackToDestructiveMigration` for v6+ — that orphans downloaded
   bytes.
7. **`SimpleCache` uses `NoOpCacheEvictor` (unbounded).** Explicit
   downloads must never silently disappear. If you need to free space,
   use `cache.removeResource(key)` per id — never `releaseCache()` or
   `deleteRecursively()`, both of which leave `downloaderFactory`
   holding a poisoned reference.
8. **Migration / repair routines are guarded by `KEY_*_DONE`
   SharedPreferences flags.** Bump the version (e.g. `_V2`) when the
   semantics change so existing devices re-run.
9. **`migrateOneTrack` MUST NOT call `markUncached` on HLS port
   failure.** Doing so orphans freshly-downloaded MP3 files. Bail on
   any on-disk file, regardless of extension. The HLS path only runs
   when `streamUrl.contains(".m3u8")`.

## Common pitfalls (lessons paid for in blood)

- **VK signs HLS URLs with ~30 min expiry.** Don't preferentially use a
  stored streamUrl in `playTrack` — always call `repository.getStreamUrl`
  for a fresh one, except when playing from on-disk file.
- **Media3 HLS pipeline stores DECRYPTED bytes in SimpleCache.** The
  `#EXT-X-KEY:METHOD=AES-128` in the manifest is misleading — bytes in
  cache already start with the MPEG-TS sync byte `0x47`. Do NOT call
  `Cipher.doFinal` on them, you'll get garbage.
- **`MediaMuxer.addTrack` rejects formats without `KEY_AAC_PROFILE` +
  `KEY_MAX_INPUT_SIZE` + `KEY_BIT_RATE` + a synthesised `csd-0` on
  ZUI/Lenovo.** See `remuxTsToM4a`. Don't reuse `MediaExtractor`'s raw
  format; build a fresh one from scratch.
- **FUSE on `/sdcard/` rejects `Files.createSymbolicLink` on most
  ZUI/Xiaomi/Huawei devices.** `ExternalStorageManager.createCategoryLink`
  falls back to writing a single-line `.m3u8` playlist file. Both
  work; symlinks are nicer when supported.
- **`Application.onCreate` runs before any Activity.** Wrap GDrive
  bootstrap in try/catch — an expired refresh token throwing here
  crashes the whole process at startup.
- **`ProcessLifecycleOwner.onStart` fires after `onCreate`.** Use
  `migrationAttemptInFlight` guards so an onStart-driven migration
  doesn't race with the onCreate-driven one (especially for
  `rebuildCategoryLinks` which does `deleteRecursively + mkdirs`).
- **Every VK list endpoint is paged; a bare `count=N` silently truncates.**
  `audio.getPlaylists` caps `count` at 200 (see the official builder in
  `vk_decompiled/sources/xsna/cq4.java`), `audio.get` returns fewer items
  than requested whenever it filters some out. Page with `offset`, advance
  by the RECEIVED count (never by the requested page size), and stop on
  `PageCursor.shouldContinue` — a short page only means end-of-list when
  the response carries no total. Truncation is invisible on small accounts
  and permanent on large ones: `getPlaylists` writes via `replaceAll`, so
  a capped fetch also DELETES the tail from Room on every refresh.
- **VK signs cover URLs — the CDN shard/hash rotate per API refresh.** All
  Coil requests for VK artwork must set identity-based cache keys via
  `CoverCacheKey` (`vkart:<trackId>` / `vkpl:<playlistId>`), or covers vanish
  offline. `MediaMetadata.artworkUri` carries the track id as a `#emoid=<id>`
  fragment for `CoilBitmapLoader`; strip it with `CoverCacheKey.stripTag`
  before using the uri as a plain cover URL.
- **CacheRecovery used to seed `library_tracks` with cache keys.**
  Those keys included HLS segment URLs, which then orphaned via
  `INNER JOIN` after `deleteUrlIdRows`. Always check that junction
  tables aren't pointing at non-VK ids — `repairCorruptionOnce`
  cascades through `library_tracks / liked_tracks / playlist_tracks`.

## Where bugs hide

- `StorageMigration.kt` — large file, many tightly-coupled routines.
  Touch carefully; each routine has its own guard flag.
- `MusicViewModel.kt` — ~1500+ lines. Property initialisation order
  matters: any reference to `_repeatMode` from the first init block
  NPEs because the field's backing store is null until line ~257
  (Kotlin initialises properties in declaration order). That's why
  there's a second `init {}` block after the property declaration.
- `MusicPlaybackService.kt` — `ForwardingPlayer` overrides
  `hasNextMediaItem / hasPreviousMediaItem` so the notification's next
  button shows. Don't remove these.
- `DownloadManager.kt` — `enqueueTrack` skip-check is
  `isCached && on-disk-file-exists`, not just `isCached`. A phantom
  `isCached=true` row would otherwise block re-download forever.

## Style / conventions

- Russian copy in the UI (user is Russian-speaking).
- No emojis in code or comments (unless the user explicitly asks).
- Comments explain the **why**, not the **what**. Especially around
  workarounds, OEM quirks, or surprising orderings.
- Prefer adding to `MusicViewModel` over creating a new VM. The
  one-VM-per-MainActivity decision is load-bearing.
- Edit existing files. Don't create one-off planning / status `.md`
  files unless the user asks.

## When you make changes

- Compile-only check is `./gradlew :app:compileDebugKotlin` (faster
  than `assembleDebug`).
- After install, smoke-test: process alive (`ps -A | grep
  vkontakte`), no fresh `FATAL` in `adb logcat -d -b crash`.
- For migration / repair changes, watch for the guard log line
  (`migrateXOnce: ported=N skipped=M`) before assuming it ran.
