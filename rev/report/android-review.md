# Этап 2 — построчное ревью Android (`app/`), 126 файлов

Дата: 2026-11-12. Ветка `arena/1b232b28-kate2`. Статус: **126/126 .kt + AndroidManifest.xml + res/xml/* прочитаны построчно**, находки исправлены (кроме защищённых), тесты зелёные (151/151).

## Состав ревью

| Блок | Пакеты | Файлов | Результат |
|---|---|---|---|
| 1 | `data/session`, `data/repository`, `data/remote/model`, `data/gdrive`, `data/log`, `data/backup`, `data/remote/NativeVkClient.kt`, `MainActivity.kt` | 38 | 6 находок (F-A1…F-A7, из них F-A5 — записка) |
| 2 | `data/local` (Room v1–v14), `data/cache`, `data/storage` | 37 | чисто |
| 3 | `data/eq`, `service`, `sync`, `di`, `utils`, `App.kt` | 23 | чисто |
| 4 | `ui/music/MusicViewModel.kt`, `ui/*`, AndroidManifest.xml, `res/xml/*` | 28 + manifest + 3 xml | чисто |

Плюс файл `data/session/LoginErrorRules.kt` (34 строки) — НОВЫЙ в этом ревью: чистый классификатор ошибки логина, вынесен из `VkAuthLoginClient` ради тестируемости F-A4.

## Защита сессии (Правило №0, Android-зеркало)

- **Проактивного рефреша НЕТ**: `UserSession.isTokenStale` — мёртвый код (не вызывается ниоткуда).
- `silentRefresh`/`refreshOnce` запускаются **только** из catch `VkApiError.TokenInvalid` (реальный error 5) — `MusicRepositoryImpl.performNativeRequest{,OrThrow}`.
- **Single-flight** ✓: `SilentRefreshCoordinator` + mutex внутри `VkAuthRefreshClient`.
- **Кика на логин нет вообще**: `userSession.clear()` не вызывается нигде (единственное упоминание — комментарий в MainActivity про снятый deep-link handler); `startDestination` решается один раз по наличию токена. OnSessionExpired-эквивалента нет; `AuthRejected` → просто `null` + лог. Правило «не стирать сессию» соблюдено тривиально; правило «не воскрешать сессию без действия пользователя» было нарушено (F-A6) — исправлено.

## Дефекты и статус

| ID | Серьёзность | Файл:строка (до фикса) | Суть | Статус |
|---|---|---|---|---|
| F-A1 | СРЕДНИЙ | `VkAuthLoginClient.kt:144-154` | Ответ логина без `user_id` → `setTokens(userId="0")`; "0" считался реальным id → `isAccountChanged` при следующем реальном id = смена аккаунта → затирание ротатора (K-05) | ИСПРАВЛЕНО: `SessionTokens.normalizeUserId()` (null вместо "0"), + тесты |
| F-A2 | СРЕДНИЙ | `VkTokenRefresher.kt:67` (root-путь) | То же "0" при `userId=0` из парса prefs VK | ИСПРАВЛЕНО: тот же `normalizeUserId`, + тесты |
| F-A3 | СРЕДНИЙ | `SessionTokens.kt:26-27` | `isAccountChanged` трактует "0" как известный id (blank-правило его не покрывает); десктоп трактует "0" как unknown | ИСПРАВЛЕНО: "0" == unknown (VK id ≥ 1), + 2 теста |
| F-A4 | НИЗКИЙ | `VkAuthLoginClient.kt:186-195` | Нет ветки otp/code: неверный 2FA-код (`otp_format_is_incorrect`) попадал в Blocked/«неверный пароль» вместо «неверный код подтверждения»; десктоп ветку имеет | ИСПРАВЛЕНО: `LoginErrorRules.classifyInvalidRequest` (порядок веток как в `VkAuthClient.cs:205`), + 4 теста |
| F-A5 | INFO | `VkAuthRefreshClient.kt` `parseCheckinResponse` case 2 (~:530) | `pos = np + len.toInt()` — int-обрезка длинного `len` может увести `pos` назад (потенциальный бесконечный цикл на мусоре); зеркальный guard есть на десктопе (Stage 1) | НЕ ТРОГАТЬ (файл под защитой) — только записка |
| F-A6 | СРЕДНИЙ | `MusicRepositoryImpl.kt` ~:135, ~:186, silentRefresh | При пустом `usedToken`/сессии `silentRefresh` уходил в root-fallback (`VkTokenRefresher`) и `setTokens` **воскрешал/создавал** сессию без действия пользователя (десктоп закрыт guard'ом TryStoreRefreshed) | ИСПРАВЛЕНО: (1) refreshOnce не запускается при пустом `usedToken` (оба catch-блока); (2) root-fallback требует непустой `currentToken` |
| F-A7 | НИЗКИЙ | `MusicRepositoryImpl.kt:275` | Комментарий «Backoff: 600ms, 1.4s» ≠ фактические 800/1200 мс (`400 + 200*(1 shl attempt)`) | ИСПРАВЛЕНО: комментарий приведён к математике |
| INFO | — | `UploadWorker.kt` (`trimPayload`) | Режет UTF-8 посередине мульти-байта (замена символа на границе) — косметика логов | Записка |

Зеркальная сверка с десктопом (Этап 1, `rev/report/desktop-review.md`): десктопный баг «method-scoped error 5 → кик» на Android **отсутствует по построению** (кика нет ни в одном кодовом пути); баг «"0" как id» был на обеих сторонах — десктоп уже закрыт хотфиксом, Android закрыт сейчас (F-A1…F-A3); ветка otp/code — десктоп имел, Android нет (F-A4 — закрыт).

## Инварианты (проверены построчно)

- **№1–2 (repeat)**: `MusicViewModel.onRepeatModeChanged` → `RepeatMirror` (K-17): внешнее значение зеркалируется, форс-OFF игрока, эхо отбрасывается; `advanceQueue` на STATE_ENDED; `nextTrackLocal` не зацикливается через `seekToNext` (анти-echo).
- **№3, 4, 6–9 (файлы/кэш)**: K-06 (`.part` → rename, нет O_TRUNC по живому файлу), K-07 (short-read → оригинал цел), K-08 (`migrateToNamedLayoutOnce` удаляет pool только при доказанно сохранённой копии), K-09a/b/c (`SpanValidator`); правило 34 (`sweepStaleTempFiles`, 6ч), правило 35 (`syncBestEffort` — барьер); fd/MediaExtractor/MediaMuxer — `use`/`finally`, `muxer.stop()` входит в успех (FIX-04); `local:` импорты не трогаются ни одним очистителем.
- **K-16** (`fun playTrack`) — прочитан без правок (валидация только по записанному пути, `length() >= 16KB`, offline-guard).
- **K-27 (LAN)**: clamp `hello.ts` (±5с), авто-коннект только на `TCP_PORT`, fingerprint короткой аутентификации на обоих экранах сопряжения, `PairingResponder` TTL/lockout/burn.
- **K-28** (`App.kt`): recovery → janitor → repair → migrations строго в одной корутине; `migrationAttemptInFlight`.
- **K-29** (`RootUtils`): таймаут su 15с, chmod 600 на temp-файле с токеном.
- **K-38**: bounded rejection sampling в `HeadlessQueueLogic` и `advanceQueue`.
- **DynamicsProcessing**: API 28+ guard (`EqualizerEngine.isSupported`), fallback no-op; API 24–29 storage — runtime-путь (K-12).
- **Сокеты/корутины LanSyncManager**: `closeConn`/`stopAll` (bye → close), `CoroutineExceptionHandler` (Error не убивает процесс), `SupervisorJob`, grace-period 30с.
- **AndroidManifest**: K-02a (два разных backup-документа), K-03/K-03b (deep-link handler снят), K-12 (`requestLegacyExternalStorage`), `exported=false` у сервиса; `file_provider_paths` — только лог.

## Ведомость файлов (126 .kt)

| № | Файл (от `com/katplus/app/`) | Строк | Итог |
|---|---|---|---|
| 1 | `App.kt` | 365 | OK |
| 2 | `MainActivity.kt` | 577 | OK |
| 3 | `data/backup/BackupSpec.kt` | 87 | OK |
| 4 | `data/backup/LibraryExportManager.kt` | 201 | OK |
| 5 | `data/backup/LibraryExportSerializer.kt` | 236 | OK |
| 6 | `data/cache/CacheJanitor.kt` | 76 | OK |
| 7 | `data/cache/CacheRecovery.kt` | 163 | OK |
| 8 | `data/cache/CacheSpans.kt` | 24 | OK |
| 9 | `data/cache/CoverCacheKey.kt` | 61 | OK |
| 10 | `data/cache/DownloadManager.kt` | 1137 | OK |
| 11 | `data/cache/MusicCacheManager.kt` | 80 | OK |
| 12 | `data/cache/NetworkAvailability.kt` | 60 | OK |
| 13 | `data/cache/SpanValidator.kt` | 56 | OK |
| 14 | `data/eq/EqBand.kt` | 45 | OK |
| 15 | `data/eq/EqRepository.kt` | 170 | OK |
| 16 | `data/eq/EqualizerEngine.kt` | 211 | OK |
| 17 | `data/gdrive/DeviceIdProvider.kt` | 23 | OK |
| 18 | `data/gdrive/GDriveAuth.kt` | 194 | OK |
| 19 | `data/gdrive/GDriveClient.kt` | 228 | OK |
| 20 | `data/gdrive/RemoteConfigPoller.kt` | 234 | OK |
| 21 | `data/gdrive/RemoteNotificationDispatcher.kt` | 71 | OK |
| 22 | `data/local/AppDatabase.kt` | 224 | OK |
| 23 | `data/local/dao/DownloadQueueDao.kt` | 122 | OK |
| 24 | `data/local/dao/EqProfileDao.kt` | 63 | OK |
| 25 | `data/local/dao/LibraryTrackDao.kt` | 97 | OK |
| 26 | `data/local/dao/LikedTrackDao.kt` | 79 | OK |
| 27 | `data/local/dao/PendingPlaylistOpDao.kt` | 30 | OK |
| 28 | `data/local/dao/PendingUploadDao.kt` | 44 | OK |
| 29 | `data/local/dao/PlaylistDao.kt` | 59 | OK |
| 30 | `data/local/dao/PlaylistTrackDao.kt` | 64 | OK |
| 31 | `data/local/dao/SearchHistoryDao.kt` | 100 | OK |
| 32 | `data/local/dao/SyncPlaylistDao.kt` | 20 | OK |
| 33 | `data/local/dao/TrackDao.kt` | 195 | OK |
| 34 | `data/local/entity/DownloadQueueEntity.kt` | 28 | OK |
| 35 | `data/local/entity/EqProfileEntity.kt` | 25 | OK |
| 36 | `data/local/entity/LibraryTrackEntity.kt` | 14 | OK |
| 37 | `data/local/entity/LikedTrackEntity.kt` | 16 | OK |
| 38 | `data/local/entity/PendingPlaylistOpEntity.kt` | 28 | OK |
| 39 | `data/local/entity/PendingUploadEntity.kt` | 23 | OK |
| 40 | `data/local/entity/PlaylistEntity.kt` | 24 | OK |
| 41 | `data/local/entity/PlaylistTrackEntity.kt` | 22 | OK |
| 42 | `data/local/entity/SearchHistoryEntity.kt` | 34 | OK |
| 43 | `data/local/entity/SyncPlaylistEntity.kt` | 13 | OK |
| 44 | `data/local/entity/TrackEntity.kt` | 30 | OK |
| 45 | `data/local/entity/TrackEqOverrideEntity.kt` | 17 | OK |
| 46 | `data/log/AppLogger.kt` | 198 | OK |
| 47 | `data/log/LogRedactor.kt` | 50 | OK |
| 48 | `data/log/RemoteLogShipper.kt` | 116 | OK |
| 49 | `data/log/UploadWorker.kt` | 198 | INFO (trimPayload UTF-8) |
| 50 | `data/remote/NativeVkClient.kt` | 85 | OK |
| 51 | `data/remote/model/Friend.kt` | 8 | OK |
| 52 | `data/remote/model/TrackObject.kt` | 20 | OK |
| 53 | `data/repository/Discovery.kt` | 85 | OK |
| 54 | `data/repository/LibraryMerge.kt` | 33 | OK |
| 55 | `data/repository/MockMusicRepository.kt` | 122 | OK |
| 56 | `data/repository/MusicRepository.kt` | 307 | OK |
| 57 | `data/repository/MusicRepositoryImpl.kt` | 2029 | F-A6+F-A7 — ИСПРАВЛЕНО |
| 58 | `data/repository/PageCursor.kt` | 61 | OK |
| 59 | `data/repository/VkApiError.kt` | 10 | OK |
| 60 | `data/repository/VkApiRequest.kt` | 84 | OK |
| 61 | `data/repository/VkCatalogParser.kt` | 267 | OK |
| 62 | `data/repository/VkRetryPolicy.kt` | 62 | OK |
| 63 | `data/session/AppSettings.kt` | 162 | OK |
| 64 | `data/session/PlaybackStateStore.kt` | 84 | OK |
| 65 | `data/session/RefreshHttpStatus.kt` | 21 | OK |
| 66 | `data/session/SessionTokens.kt` | 73 | F-A3 — ИСПРАВЛЕНО |
| 67 | `data/session/SilentRefreshCoordinator.kt` | 100 | OK |
| 68 | `data/session/UserSession.kt` | 92 | OK |
| 69 | `data/session/VkAuthLoginClient.kt` | 225 | F-A1+F-A4 — ИСПРАВЛЕНО |
| 70 | `data/session/VkAuthRefreshClient.kt` | 625 | F-A5 (INFO, под защитой — не трогать) |
| 71 | `data/session/VkDeviceIdProvider.kt` | 73 | OK |
| 72 | `data/session/VkTokenRefresher.kt` | 181 | F-A2 — ИСПРАВЛЕНО |
| 73 | `data/session/VkUserAgentProvider.kt` | 70 | OK |
| 74 | `data/storage/ExternalStorageManager.kt` | 333 | OK |
| 75 | `data/storage/LibraryLayout.kt` | 112 | OK |
| 76 | `data/storage/LocalTrackImporter.kt` | 254 | OK |
| 77 | `data/storage/Mp3Encoder.kt` | 189 | OK |
| 78 | `data/storage/Mp3Transcoder.kt` | 312 | OK |
| 79 | `data/storage/StorageMigration.kt` | 2422 | OK |
| 80 | `di/AppModule.kt` | 191 | OK |
| 81 | `service/CoilBitmapLoader.kt` | 78 | OK |
| 82 | `service/HeadlessQueueController.kt` | 369 | OK |
| 83 | `service/MediaCommandBus.kt` | 88 | OK |
| 84 | `service/MusicDownloadManagerHelper.kt` | 43 | OK |
| 85 | `service/MusicDownloadService.kt` | 4 | OK |
| 86 | `service/MusicPlaybackService.kt` | 555 | OK |
| 87 | `service/PlaybackErrorManager.kt` | 16 | OK |
| 88 | `sync/ClockSync.kt` | 50 | OK |
| 89 | `sync/FollowSync.kt` | 227 | OK |
| 90 | `sync/LanDiscovery.kt` | 161 | OK |
| 91 | `sync/LanSyncManager.kt` | 1424 | OK |
| 92 | `sync/PairedDeviceStore.kt` | 97 | OK |
| 93 | `sync/PairingResponder.kt` | 87 | OK |
| 94 | `sync/PeerConnection.kt` | 156 | OK |
| 95 | `sync/SyncCrypto.kt` | 206 | OK |
| 96 | `sync/SyncPlayerBridge.kt` | 56 | OK |
| 97 | `sync/SyncProtocol.kt` | 317 | OK |
| 98 | `ui/auth/LoginScreen.kt` | 403 | OK |
| 99 | `ui/lock/LockOverlay.kt` | 85 | OK |
| 100 | `ui/music/DiscoveryNav.kt` | 127 | OK |
| 101 | `ui/music/DiscoveryState.kt` | 71 | OK |
| 102 | `ui/music/MusicPlayerScreen.kt` | 822 | OK |
| 103 | `ui/music/MusicViewModel.kt` | 3327 | OK |
| 104 | `ui/music/RepeatMirror.kt` | 51 | OK |
| 105 | `ui/music/components/DiscoveryComponents.kt` | 603 | OK |
| 106 | `ui/music/components/MiniPlayer.kt` | 100 | OK |
| 107 | `ui/music/components/MusicComponents.kt` | 900 | OK |
| 108 | `ui/music/components/PullToRefresh.kt` | 67 | OK |
| 109 | `ui/music/components/ScreenHeader.kt` | 63 | OK |
| 110 | `ui/music/components/SearchSuggestions.kt` | 203 | OK |
| 111 | `ui/music/screens/ArtistScreen.kt` | 261 | OK |
| 112 | `ui/music/screens/CachedAudioScreen.kt` | 193 | OK |
| 113 | `ui/music/screens/DevicesScreen.kt` | 582 | OK |
| 114 | `ui/music/screens/DiscoveryListScreen.kt` | 217 | OK |
| 115 | `ui/music/screens/DownloadsScreen.kt` | 319 | OK |
| 116 | `ui/music/screens/EqualizerScreen.kt` | 607 | OK |
| 117 | `ui/music/screens/FriendsScreen.kt` | 534 | OK |
| 118 | `ui/music/screens/LibraryScreen.kt` | 1210 | OK |
| 119 | `ui/music/screens/LikedScreen.kt` | 185 | OK |
| 120 | `ui/music/screens/LogViewerScreen.kt` | 203 | OK |
| 121 | `ui/music/screens/PlaylistScreen.kt` | 896 | OK |
| 122 | `ui/music/screens/SearchScreen.kt` | 333 | OK |
| 123 | `ui/settings/ReportComposeDialog.kt` | 96 | OK |
| 124 | `ui/theme/Color.kt` | 24 | OK |
| 125 | `ui/theme/Theme.kt` | 172 | OK |
| 126 | `utils/RootUtils.kt` | 107 | OK |

`AndroidManifest.xml` (112 строк) — OK (K-02a/K-03/K-12, см. выше).
`res/xml/backup_rules.xml` (42) — OK (K-02a/K-44, список исключений совпадает снизу).
`res/xml/data_extraction_rules.xml` (53) — OK (K-02a, `cloud-backup` и `device-transfer` несут одинаковые 12 пар).
`res/xml/file_provider_paths.xml` (7) — OK (только `app_log.txt`).

## Тесты и прогоны

- Новые/изменённые тесты: `app/src/test/.../SessionTokensTest.kt` (+2 кейса «0»), `app/src/test/.../LoginErrorRulesTest.kt` (новый, 4 кейса). Десктопные №0 — `desktop/tests/Emo.Core.Tests/ScopedError5Tests.cs` (5 кейсов, Этап «Приоритет №0»).
- `rev/tools/jvm/run-jvm-tests.sh`: **151/151 PASS** (было 145) — `rev/report/jvm-tests.log`.

---

# Этап 3 (2026-11-22, ветка `arena/a4af7974-kate2`): добитие хвостов + adversarial pass

## Исправления

| ID | Файл:строка | Что | Фикс |
|---|---|---|---|
| F-A5 | `data/session/VkAuthRefreshClient.kt` (`parseCheckinResponse`, case 2) | `pos = np + len.toInt()` без проверки границ: мусорный varint-`len` после `toInt()` уходил в минус → `pos` шагал НАЗАД → бесконечный цикл на тех же байтах (или `AIOOBE` на отрицательном индексе) | Guard `if (len < 0L \|\| len > (data.size - np).toLong()) return null` (зеркало C# `VkTokenRefresher.parseCheckinResponse`); case 5 — проверка `data.size - pos < 4` до шага. Плюс `internal`-видимость для теста. Тесты: `VkAuthRefreshClientHarnessTest` +6 (мусорный len-варинт, обрезанные len/fixed32, регрессия валидного payload, sweep 300 случайных массивов) |
| trimPayload | `data/log/UploadWorker.kt` (`trimPayload`) | Обрезка лог-пейлоада шла по сырому байтовому сдвигу: многобайтовый символ (кириллица 2 байта, эмодзи 4 байта = суррогатная пара) на границе лимита резался пополам → U+FFFD-мусор в выгрузке | Логика вынесена в `data/log/LogPayloads.kt` (pure): точка реза сдвигается вперёд за continuation-байты (0b10xxxxxx) — символ либо целиком остаётся, либо целиком отбрасывается. `UploadWorker.trimPayload` делегирует (API не менялся; `RemoteLogShipper` не тронут). Тесты: `LogPayloadsTest` (7, включая кириллицу/эмодзи на границе) |
| K-16 | `ui/music/MusicViewModel.kt` (`playTrack`) + экраны | Дубликаты id в очереди схлопывались на первое вхождение: экраны вызывали `playTrack(track, list)` без слота, ветка `else` тоже шла через `indexOfFirst` | `ui/music/QueueIndexResolver.kt` (pure, 9 тестов): явный `targetIndex` всегда побеждает; `itemsIndexed` + `targetIndex = index` во всех экранах со списками (`LibraryScreen`, `LikedScreen`, `PlaylistScreen`, `CachedAudioScreen`) |
| Гонка переключения | `ui/music/MusicViewModel.kt` (`playTrack`, catch вокруг `getStreamUrl`) | `catch (e: Exception)` вокруг suspend-вызова ГЛОТАЛ `CancellationException`: протухший `playJob` переживал `playJob?.cancel()` и, дойдя до фолбэка на сохранённый URL, дорастал до `setMediaItem`/`prepare` — затирая трек, на который только что переключился пользователь («играет предыдущий») | Явный `catch (e: CancellationException) { throw e }` перед фолбэком (на desktop-стороне фильтр `e is not OperationCanceledException` + guard `_playSeq` уже стояли — зеркало восстановлено) |
| K-35 | `data/cache/DownloadManager.kt` (`handleFailure`) | Гоночное окно паузы: `stopAllTransfers()` рвёт in-flight-запросы обычными `IOException("Canceled"/"stream closed")` ДО того, как воркер увидит свой `CancellationException` → `handleFailure` шёл в burn-путь: попытка сжигалась + backoff 2–32 мин вместо мгновенного resume | Вывод классифицирует `data/cache/DownloadFailurePolicy.classify` (pure, 7 тестов): `stopping` (пауза/`applyConcurrencyChange`) → `REQUEUE_IMMEDIATE` (попытка цела, `nextAttemptAt = null`). Остальные вердикты сохранены (unavailable/4xx → FAILED; офлайн/сеть → requeue без burn; прочее → burn) |
| K-13b (Android) | `App.kt`, `AppLogger.kt`, `RemoteLogShipper.kt` | Проверены остаточные пути утечек: crash-хендлер пишет через `AppLogger` (redact собранной строки со стеком), дампы исключений (`printStackTrace` в `StringWriter`) попадают под `LogRedactor.redact`, экспорт баг-репортов (`shipReport`/`ship`) редактирует и текст, и вложенный лог | Действий не потребовалось — верифицировано |

## Adversarial pass (блок 4) — вердикты

- **LanSyncManager/PeerConnection**: утечек корутин/сокетов нет — liveness-свип `maintenance()` (`READY_IDLE_TIMEOUT_MS`/`UNAUTH_TIMEOUT_MS`/`HELLO_TIMEOUT_MS` + ping 10–20 с), `readLineLimited` ограничен `MAX_LINE_BYTES`, гонка `seq` закрыта `synchronized(sign + enqueue)` в `sendSigned`, `conns` = `CopyOnWriteArrayList`, `closeConn` чистит `nextPingAt`/pairing/follow. Дефектов не найдено.
- **MusicPlaybackService/EqualizerEngine**: `onDestroy` релизит engine/player/session; `DynamicsProcessing` за API 28 guard'ом; audio focus — через ExoPlayer `handleAudioFocus=true`. OK.
- **DownloadManager (прочее)**: отмена/пауза (NonCancellable-сбросы строк), конкурентный `claimMutex`, byte-count-верификация до `markCached` — OK. **INFO**: pre-flight проверки свободного места нет; при полном диске попытки сжигаются с backoff и строка корректно уходит в FAILED с понятной ошибкой, атомарные `.part`→rename не дают порчи — осознанно оставлено как есть (не сжигать попытки здесь = вечный spin воркеров).
- **StorageMigration** (`reconcileCacheWithDisk`, `portHlsToFile`, `remuxTsToM4a`, `convertLibraryToMp3Once`, `repairCorruptionOnce`): паттерны K-06/K-07 соблюдены (`.part`→fsync→rename, delete-last, promote-then-delete, `hasLiveFile`), `csd-0`!! под `containsKey`. OK.
- **MusicViewModel (прочее)**: `playJob?.cancel()` + `catch CancellationException → rethrow` (после фикса), `sessionEpoch`-guard, `persistPlaybackState` K-18 — OK.

## Прогоны
- `rev/tools/jvm/run-jvm-tests.sh` → **180/180 PASS** (было 151; +29: F-A5 ×6, LogPayloads ×7, QueueIndexResolver ×9, DownloadFailurePolicy ×7) — `rev/report/jvm-tests.log`.
- `kt_balance.py` — all balanced (все затронутые `.kt`).
- `dotnet build`/`dotnet test` в песочнице невозможны (см. раздел 1 отчёта Этапа 3 в чате) — новые xUnit-тесты (`RedactorTests.cs`, `SessionDataTests.cs`) и правки `Log.cs`/`Session.cs` требуют одного прогона на машине с .NET.
- `rev/tools/kt_balance.py` по всем 7 затронутым .kt: «all files balanced».
- Сборки Android/.NET/Go — только CI (локально .NET/Android SDK нет).
