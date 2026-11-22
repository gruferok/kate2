# Рабочие находки Этапа 2 (scratch — переносится в android-review.md)

## Priority-0 desktop (готово)
- Сценарий 1 (проактивный рефреш): на десктопе НЕТ проактивного рефреша (grep: RefreshAsync только из error-5). TokenRefreshWindow — только префлайт внутри реактивного пути; при TokenCreatedAtMs==0 пропускается. ✓
- Сценарий 2 (частичный error 5): БАГ ПОДТВЕРЖДЁН — любой метод с error 5 + провал рефреша → AuthRequired → кик, хотя базовые методы живы. FIX: `TokenIsReallyDeadAsync` (probe users.get) в VkApiClient перед AuthRequired; method-scoped → rethrow VkTokenInvalidException, без кика. Тесты ScopedError5Tests (5 шт).
- Сценарий 3 (запросы): git diff 3aefa03..HEAD — VkSigner/VkConstants/EmoHttp/VkMusicService НЕ ИЗМЕНЯЛИСЬ; UA, v=5.131, device_id, sig — нетронуты. Изменились только auth-пути (RefreshResult, порядок sorted form — нейтрально). ✓
- Сценарий 4 (OnSessionExpired): Clear() ТОЛЬКО в Logout() (MainViewModel:393); OnSessionExpired — только UI. ✓
- Сценарий 5 (DPAPI/путь): AppPaths/DpapiProtector не менялись (%LOCALAPPDATA%\EMO, энтропия та же); Persist пишет полный Clone → поля не теряются; legacy extras сеются в settings до первого Update. ✓

## Блок 1 — data/session (findings)
- **F-A1 [СРЕДНИЙ] VkAuthLoginClient.kt:144-154** — `userId = ... ?: 0L` → `setTokens(userId="0")`: при отсутствии user_id в ответе логина пишется "0" → `isAccountChanged(stored,"0")=true` → затирание ротатора + яд "0" (зеркало десктопного бага #1). FIX: `if (userId > 0) userId.toString() else null`.
- **F-A2 [СРЕДНИЙ] VkTokenRefresher.kt:67** (root-путь) — `userId = snapshot.userId.toString()` при userId=0 → та же проблема. FIX: тот же.
- **F-A3 [СРЕДНИЙ] SessionTokens.kt:26-27** — `isAccountChanged` трактует "0" как известный id (blank-правило его не покрывает); десктоп трактует "0" как unknown. FIX: "0" == unknown (VK id начинается с 1), + тест.
- **F-A4 [НИЗКИЙ] VkAuthLoginClient.kt:186-195** — нет ветки otp/code (неверный 2FA-код попадает в Blocked вместо WrongCredentials); десктоп ветку имеет. FIX: добавить.
- **F-A5 [INFO, НЕ ТРОГАТЬ] VkAuthRefreshClient.kt parseCheckinResponse case 2** (~:530): `pos = np + len.toInt()` — int-обрезка длинного len может увести pos назад (бесконечный цикл на мусоре); зеркальный guard стоит на десктопе (Stage 1). Файл под защитой "не трогать" — только записка, правка не вносится.
- Чисто: UserSession (K-05 таблица), SessionTokens (кроме "0"), RefreshHttpStatus, SilentRefreshCoordinator (single-flight + verdict), VkAuthRefreshClient (решения хотфикса + "0" уже починено в doRefreshTokens:~183), VkTokenRefresher root (кроме "0").

## Блок 1 — итоги (36 файлов прочитаны все)
- **Priority-0 Android (зеркало)**: проактивного рефреша НЕТ (`isTokenStale` не вызывается ниоткуда); `silentRefresh`/`refreshOnce` — ТОЛЬКО из catch VkApiError.TokenInvalid (реальный error 5) ✓; single-flight ✓ (SilentRefreshCoordinator + VkAuthRefreshClient.mutex); **кика на логин НЕТ ВООБЩЕ** (userSession.clear() нигде не вызывается; startDestination решается один раз по наличию токена) → правило «никогда не кидать/не стирать» соблюдено тривиально. ВОЗКЕСЬ: AuthRejected → просто null + лог.
- **F-A6 [СРЕДНИЙ] MusicRepositoryImpl.kt (~:135,:186)** — при `usedToken` пустом/сессии очищенной `silentRefresh` идёт в root-fallback (VkTokenRefresher) и `setTokens` ВОСКРЕШАЕТ/СОЗДАЁТ сессию без действия пользователя (на десктопе эквивалент закрыт guard'ом TryStoreRefreshed). FIX: не запускать refreshOnce вовсе, если usedToken пустой (оба catch-блока); в silentRefresh не ходить в root при пустом currentToken.
- **F-A7 [НИЗКИЙ] MusicRepositoryImpl.kt doNativeRequestWithRetry** — комментарий «600ms, 1.4s» ≠ фактические 800/1200мс (косметика).
- Прочитано чисто: VkApiError, VkRetryPolicy (K-19/20), VkApiRequest (sig=md5 sorted — зеркало VkSigner), PageCursor, LibraryMerge, Discovery, NativeVkClient (K-11), VkCatalogParser, MusicRepository, MockMusicRepository, UserSession/SessionTokens/RefreshHttpStatus/SilentRefreshCoordinator/VkAuthLoginClient/VkAuthRefreshClient/VkDeviceIdProvider/VkUserAgentProvider/AppSettings/PlaybackStateStore, gdrive×5, log×4 (LogRedactor K-13), backup×3 (K-24, без Keystore, whitelist).
- INFO: UploadWorker.trimPayload режет UTF-8 посередине мульти-байта (зам. символ на границе) — косметика.

## Блок 2 — итоги (37 файлов: data/local 23, data/cache 8, data/storage 6)
- ВСЕ прочитаны полностью. Находок НЕТ (кроме INFO UploadWorker из блока 1).
- Инварианты проверены: K-08 (migrateToNamedLayoutOnce: удаление pool-файлов ТОЛЬКО при доказанно сохранённой копии, KEY_NAMED_LAYOUT_DONE не бампается), K-06 (везде .part→rename, нет O_TRUNC по живому файлу), K-07 (short-read → оригинал цел), K-09a/b/c (SpanValidator: полнота спанов от offset 0, file.length==span.length), правило 34 (sweepStaleTempFiles 6ч), правило 35 (syncBestEffort — барьер, не gate). fd/MediaExtractor/MediaMuxer — везде use/finally, muxer.stop() как часть успеха (FIX-04). local: импорты никогда не трогаются. CacheRecovery/CacheJanitor не разрушают /sdcard/EMO (только флаги/ссылки).
- data/local: миграции 6→14 аддитивны, identity hash в BackupSpec, DAO транзакционны (replaceLibrary/mergeLibraryFromVk/reorderInPlaylist).
- data/cache: DownloadManager — claim-mutex + stopping-flag + NonCancellable сбросы; clearAllCache удаляет файлы ДО markAllUncached и пропускает local:; NetworkAvailability VALIDATED.
- data/storage: LibraryLayout (K-43 — «..», trailing dots, safeSegment), ExternalStorageManager (guard от чужого home-файла в linkOrFallback/removeCategoryLink), LocalTrackImporter (freeFileName, retriever в finally), Mp3Encoder/Mp3Transcoder (finally-release, .part→rename, swap-fallback), StorageMigration (2422 — все ревью-фиксы K-06/07/08/09/FIX-01..06 на месте).

## Блок 3 — итоги (23 файла: data/eq 3, service 7, sync 10, di 1, utils 1, App 1)
- ВСЕ прочитаны. Находок НЕТ. Инварианты: DynamicsProcessing API 28+ guard (EqualizerEngine.isSupported + fallback no-op); LanSyncManager — closeConn/stopAll закрывают сокеты, CoroutineExceptionHandler ловит Error, scope SupervisorJob; MediaCommandBus anti-echo (vmHandlesCommands счётчик); HeadlessQueueLogic K-38 (bounded shuffle); K-27 (HELLO_SEED_CLAMP, fingerprint, только TCP_PORT для авто-коннекта); PairingResponder TTL/lockout/burn; PeerConnection outbox+grace-flush; SyncProtocol jsonDepthExceeds (защита от StackOverflow); App.kt K-28 (recovery→janitor→migrations строго по порядку), migrationAttemptInFlight. AppModule: fallbackToDestructiveMigrationFrom(1..5) осознанно (pre-release), миграции 6..14 явные. RootUtils K-29 (timeout 15с, chmod 600).
