# Аудит EMO — отчёт по подтверждённым находкам

## Краткая сводка

Подтверждено 20 находок: 2 критических, 7 высоких, 5 средних, 6 низких. Самая срочная — повреждение очереди воспроизведения с дубликатами: каждый `playTrack` сворачивает индекс на первое вхождение `trackId`, что обнуляет всю логику «дубликаты в очереди обязаны работать», ради которой была переписана сессия. Самая неожиданная — `migrateHlsOnce` всё ещё удаляет любые файлы в `_audio/` по совпадению родительской директории, включая свежескачанные `.mp3`, прямо нарушая инвариант №9 из `CLAUDE.md`. Рекомендуемое следующее действие: исправить две критические находки в `MusicViewModel.playTrack` и `StorageMigration.migrateHlsOnce` до любых дальнейших правок, поскольку обе уже сейчас повреждают пользовательское состояние при штатной работе.

## Critical

### Очередь с дубликатами сломана: next/previous/play сваливаются на первое вхождение

**File:** app/src/main/java/com/katplus/app/ui/music/MusicViewModel.kt:845  **Dimension:** queue-and-ui  **Confidence:** high

`addToQueue` сознательно допускает дубликаты, а `MusicPlayerScreen` использует индексные ключи `q$idx:$id` именно ради этого. Однако каждый путь, восстанавливающий позицию в очереди, делает это через `indexOfFirst { it.id == trackId }`. Когда один и тот же `id` стоит на позициях 1 и 5, то тап по 5-й строке, штатное продвижение `advanceQueue` в неё и `previousTrack` от неё перезаписывают `queueIndex` на 1 — подсветка, арифметика next/prev и определение конца очереди разъезжаются.

> `MusicViewModel.kt:845`: `queueIndex = queue.indexOfFirst { it.id == trackId }.coerceAtLeast(0)`
> `MusicViewModel.kt:852`: `val idx = playQueueList.indexOfFirst { it.id == trackId }; if (idx >= 0) queueIndex = idx`
> `MusicViewModel.kt:1043` `advanceQueue` и `MusicViewModel.kt:1705` `previousTrack` вызывают `playTrack(playQueueList[nextIndex])` без передачи очереди, поэтому попадают в ветку else и теряют свежевычисленный `nextIndex`.

**Предлагаемый фикс:** Добавить параметр `targetIndex: Int? = null` в `playTrack` и, если он не null, выставлять `queueIndex = targetIndex` без `indexOfFirst`. `playFromQueue(idx)` должна звать `playTrack(q[idx], queue = q, targetIndex = idx)`; `advanceQueue` и `previousTrack` — передавать `nextIndex`/`targetIdx`. Откат на `indexOfFirst` оставить только для случая «тап по карточке из не-очередного списка» (Библиотека/Liked/Плейлист).

### `migrateHlsOnce` чистит пул и затирает свежескачанные MP3-файлы

**File:** app/src/main/java/com/katplus/app/data/storage/StorageMigration.kt:598  **Dimension:** invariants-and-data  **Confidence:** high

Чистящий проход в начале `migrateHlsOnce` (598–616) идёт по ВСЕМ кэшированным трекам и удаляет файл, если его родитель — `audioPoolDir`, после чего откатывает `localFilePath` на `streamUrl`. Никакой проверки «это именно HLS» нет — ни по `streamUrl.contains(".m3u8")`, ни по расширению `.ts`/`.m4a`. В результате прогрессивные MP3-файлы, написанные `downloadProgressiveToExternal` в `/sdcard/EMO/_audio/<id>.mp3`, удаляются. Это напрямую нарушает инвариант №9 «Bail on any on-disk file, regardless of extension». Срабатывает при каждом подъёме версии `KEY_HLS_DONE_V*` и на свежей установке поверх старых данных.

> `StorageMigration.kt:598-616`:
> ```
> val tracksAll = trackDao.getCachedTracksSync()
> for (t in tracksAll) {
>     if (t.id.startsWith("local:")) continue
>     val lp = t.localFilePath ?: continue
>     if (lp.startsWith("http") || lp.startsWith("cache://")) continue
>     val f = File(lp)
>     if (f.parentFile?.absolutePath == esm.audioPoolDir.absolutePath) {
>         runCatching { f.delete() }   // удаляет в т.ч. .mp3
>         ...
>         trackDao.updateTrack(t.copy(localFilePath = t.streamUrl))
>     }
> }
> ```

**Предлагаемый фикс:** Ограничить чистку только HLS-треками: добавить `if (t.streamUrl.isNullOrBlank() || !t.streamUrl.contains(".m3u8", ignoreCase = true)) continue` ИЛИ строго по расширению `if (!lp.endsWith(".ts") && !lp.endsWith(".m4a")) continue`. Любой из двух вариантов сохраняет исходное намерение «убрать устаревший v6 `.ts` и битый `.m4a`», но не трогает прогрессивные `.mp3`.

## High

### `DownloadManager.init` безусловно возобновляет очередь на холодном старте

**File:** app/src/main/java/com/katplus/app/data/cache/DownloadManager.kt:131  **Dimension:** downloads  **Confidence:** high

`DownloadManager` — `@Singleton`, инжектится в `App.onCreate`. Его `init` сразу читает `getPendingDownloads` и зовёт `startProcessing()`, не дожидаясь UI, прав `MANAGE_EXTERNAL_STORAGE`, состояния сети или согласия пользователя. Совместно с `CacheJanitor.resetStuckDownloading()` (CacheJanitor.kt:44) это превращает любой kill в немедленный перезапуск очереди. Именно так в этой сессии и произошёл инцидент «126 загрузок не глушатся».

> `DownloadManager.kt:131-146`: `scope.launch { ... val pending = downloadQueueDao.getPendingDownloads(...); if (pending.isNotEmpty()) startProcessing() }` — без гейтов.
> `App.kt:40`: `@Inject lateinit var downloadManager: DownloadManager` — инстанс материализуется в `onCreate`.
> `CacheJanitor.kt:44`: `downloadQueueDao.resetStuckDownloading()` поднимает «застрявшие» DOWNLOADING обратно в QUEUED.

**Предлагаемый фикс:** Закрыть авто-resume под флаг `AppSettings` (например `resumeDownloadsOnStartup`, дефолт true, но отключаемый). Лучше — переносить запуск процессора в `ProcessLifecycleOwner.onStart`, чтобы boot или service-wake не разгоняли сотню скачиваний. На запуске показывать нотификацию с числом ожидающих треков и действием «Отменить».

### Coil-кэш показывает старую обложку после смены `customCover` для того же `trackId`

**File:** app/src/main/java/com/katplus/app/ui/music/components/MusicComponents.kt:77  **Dimension:** custom-cover  **Confidence:** high

`saveCustomCover` всегда пишет по одному и тому же пути `EMO/_covers/<id>.jpg`. `coverModel`/`AsyncImage` строят cache-key из `data`-аргумента, а он не меняется. После замены обложки во всех `TrackCard`, мини-плеере, строке очереди и hero art в плеере продолжает отображаться старая картинка до перезапуска процесса или сброса Coil-кэша.

> `ExternalStorageManager.kt:135-138, 145-162`: фиксированный путь + перезапись того же файла.
> `MusicComponents.kt:52-58, 77-90`: `coverModel(coverUrl)` возвращает `File(path)`; `TrackCover` строит ImageRequest без `memoryCacheKey`/`diskCacheKey`/`diskCachePolicy`.
> `MusicPlayerScreen.kt:515-520`: hero art — та же схема без cache-bust.
> `App.kt:270-285`: дефолтный `newImageLoader` с дисковым 100 МБ и 25% памяти.

**Предлагаемый фикс:** Внутри `TrackCover` и всех мест, где `coverModel(...)` возвращает `File`, добавить `.memoryCacheKey("$path@${file.lastModified()}").diskCacheKey(...)`. Альтернативно — хранить обложку под именем `<id>-<epochMs>.jpg`, удаляя предыдущий вариант, чтобы путь в Room действительно менялся. Применить ту же правку в `MusicPlayerScreen` (hero) и `DynamicBackground`.

### `setCustomCover` не обновляет `_currentTrack`, нотификация и плеер остаются со старой картинкой

**File:** app/src/main/java/com/katplus/app/ui/music/MusicViewModel.kt:1821  **Dimension:** queue-and-ui / custom-cover  **Confidence:** high

`setCustomCover`/`clearCustomCover` пишут только в репозиторий. `_currentTrack` — это `StateFlow`, который заполняется лишь в `playTrack`/`prepareTrackPaused`/слушателе плеера и не подписан на Room-поток текущего трека. Поэтому изменение обложки текущего трека не обновляет MiniPlayer, hero art, `DynamicBackground` и обложку в MediaSession-нотификации — пока пользователь не переключит трек. Снэкбар «Обложка обновлена» при этом показывается.

> `MusicViewModel.kt:1821-1831` `setCustomCover` ничего не делает с `_currentTrack`; запись `_currentTrack` есть только в `playTrack` (L863, L949), `prepareTrackPaused` (L1529) и `onMediaItemTransition` (L1570, L1585, L1588).
> `MusicViewModel.kt:925-946 / 1512-1526`: `setMediaItem` строит MediaMetadata с `artworkUriFor(track)` единожды; после смены обложки нет ни `setMediaMetadata`, ни `mediaController.replaceMediaItem`.
> `MiniPlayer.kt:51`, `MusicPlayerScreen.kt:140, 497`: читают `track.customCoverPath` напрямую из `currentTrack`.

**Предлагаемый фикс:** После успеха `repository.setCustomCover`/`clearCustomCover` — если `track.id == _currentTrack.value?.id`, выставить `_currentTrack.value = _currentTrack.value!!.copy(customCoverPath = ...)` и собрать свежий MediaMetadata через `artworkUriFor(...)`, после чего вызвать `mediaController?.replaceMediaItem(currentIndex, newMediaItem)` с восстановлением позиции и play-state. Структурный вариант — собирать `_currentTrack` через `repository.observeTrack(id)`, тогда любая запись в Room сама пропагандируется в UI.

### «Сбросить к исходному» при пустом/упавшем ответе VK молча оставляет локальные правки

**File:** app/src/main/java/com/katplus/app/data/repository/MusicRepositoryImpl.kt:571  **Dimension:** foreign-playlist  **Confidence:** high

Кнопка сброса (PlaylistScreen.kt:344) вызывает `viewModel.loadPlaylistTracks(pl)`, который идёт в `refreshPlaylistTracks`. Если VK вернул пустой `items`, функция возвращает `true` без удаления строк; если HTTP упал — `false` с одним общим снэкбаром. В обоих случаях диалог явно обещал «Локальные изменения … будут отменены и плейлист загрузится заново из VK», но не отменяет ничего.

> `MusicRepositoryImpl.kt:571-574`: `if (items.isEmpty()) { Log.w(...); return true }` — сохраняет кэш.
> `MusicRepositoryImpl.kt:563`: `val responseBody = performNativeRequest(...) ?: return false` — на упавшем HTTP не удаляет и не вставляет.
> `PlaylistScreen.kt:344` (сброс) и `PlaylistScreen.kt:430` (pull-to-refresh) используют один и тот же путь, различить их нельзя.

**Предлагаемый фикс:** Завести отдельный метод репозитория, например `resetForeignPlaylistFromVk(playlist): ResetResult` со значениями `Ok`/`EmptyFromVk`/`Failure`. Удалять `playlist_tracks` + вставлять заново только в `Ok`. Кнопка должна показывать «Не удалось сбросить — VK не отвечает» на любых других результатах. `refreshPlaylistTracks` сохраняет старую «keep-on-empty» семантику для штатного pull-to-refresh.

### Index-key в очереди ломает `ReorderableItem` при каждом дропе

**File:** app/src/main/java/com/katplus/app/ui/music/MusicPlayerScreen.kt:300  **Dimension:** queue-and-ui  **Confidence:** high

Ключ `"q$idx:${t.id}"` зашивает позицию в идентификатор. После reorder каждая сдвинутая строка получает НОВЫЙ ключ — Compose трактует её как новый item, `ReorderableItem` теряет привязку к перетаскиваемой строке посреди жеста, drop-анимация и состояние разваливаются. Комментарий рядом сам сознаёт, что для дубликатов нужна глобальная уникальность, но решает это через позицию вместо стабильного per-slot идентификатора.

> `MusicPlayerScreen.kt:295-303`: `itemsIndexed(key = { idx, t -> "q$idx:${t.id ?: "noid"}" })`, `ReorderableItem(reorderableState, key = "q$idx:${track.id ?: "noid"}")`.
> Сравните с `PlaylistScreen.kt:438`, `LikedScreen.kt:127`, `LibraryScreen.kt:283` — там id-only ключи, поскольку Room PK гарантирует уникальность; очередь — единственный список, где дубликаты задуманы.

**Предлагаемый фикс:** Дать каждой записи очереди стабильный per-slot id на этапе `addToQueue` — обернуть `TrackObject` в `QueueEntry(slotId: Long, track: TrackObject)` или хранить параллельный `List<Long>` в `_playQueue`. LazyColumn/ReorderableItem ключевать по `slotId`. Индексные операции `removeFromQueue`/`reorderQueue` остаются без изменений; persist-сериализация продолжает писать только id треков.

### `cancelAll`/`dispose` не останавливает живой Media3 Downloader — байты продолжают писаться в SimpleCache

**File:** app/src/main/java/com/katplus/app/data/cache/DownloadManager.kt:281  **Dimension:** errors-and-resources  **Confidence:** high

`cancelAll()`/`dispose()` гасят `processorJob` и `currentCall` (OkHttp), но не вызывают `activeDownloader.cancel()`. Для HLS и legacy-прогрессивного путей `downloader.download(null)` — блокирующий вызов внутри `withContext(Dispatchers.IO)`, не уважает кооперативную отмену. Downloader продолжает работать на IO-пуле и писать байты в SimpleCache, пока не отработает сам. Это сводит на нет любую попытку остановить лавину 126 скачиваний — DB-строки удаляются, но трафик и частичные сегменты продолжают капать в кэш.

> `DownloadManager.kt:281-289` (`cancelAll`): нет обращения к активному Downloader.
> `DownloadManager.kt:520-535` (HLS) и `617-632` (progressive): `downloader.download(null)` синхронно внутри `withContext(Dispatchers.IO)`.
> `DownloadManager.kt:395, 429, 433`: `activeDownloader` — локальная переменная внутри `processOne`, недоступна снаружи. Только `catch (CancellationException)` в `processOne:494-501` зовёт `activeDownloader?.cancel()` — то есть уже после возврата из `download()`.

**Предлагаемый фикс:** Поднять `activeDownloader` до `@Volatile`-поля `DownloadManager` и звать его `cancel()` из `cancelAll()`/`dispose()` — той же схемой, что и для `currentCall`.

## Medium

### `Сменить обложку` показывается без проверки `MANAGE_EXTERNAL_STORAGE`, дальше — общий тост

**File:** app/src/main/java/com/katplus/app/ui/music/components/MusicComponents.kt:484  **Dimension:** custom-cover  **Confidence:** high

Пункт «Сменить обложку» в bottom-sheet рендерится только по `onSetCover != null`, и все call-sites передают его безусловно, не сверяясь с `viewModel.externalStorageReady`. На API 30+ без `MANAGE_EXTERNAL_STORAGE` пользователь может выбрать изображение, но `saveCustomCover` молча возвращает `null`, репозиторий — `false`, а VM показывает только «Не удалось задать обложку» — без запроса разрешения и без объяснения причины.

> `MusicComponents.kt:484-509`: `if (onSetCover != null)`.
> `SearchScreen.kt:95`, `PlaylistScreen.kt:275/464`, `LikedScreen.kt:143`, `LibraryScreen.kt:312`, `FriendsScreen.kt:231`: передают `onSetCover` без условия.
> `ExternalStorageManager.kt:145-148`: `if (!hasPermission()) return null` с `appLogger.w`.
> `MusicViewModel.kt:1829`: единственный путь — общий снэкбар.

**Предлагаемый фикс:** Либо (a) скрывать строку «Сменить обложку» при `externalStorageReady == false`, пробросив этот стейт в `TrackCard` и передавая `onSetCover = null` в call-sites; либо (b) в `MusicViewModel.setCustomCover` сначала проверять `externalStorage.hasPermission()` и эмитить one-shot UI-событие с `externalStorage.requestPermissionIntent()`, чтобы пользователь мог выдать разрешение.

### Поиск/рекомендации/чужие плейлисты теряют `customCoverPath` при сетевом маппинге

**File:** app/src/main/java/com/katplus/app/data/repository/MusicRepositoryImpl.kt:899  **Dimension:** custom-cover  **Confidence:** high

`VkAudioItem.toTrackObject()` строит `TrackObject` без `customCoverPath` (по умолчанию null). Этим маппером пользуются `searchTracks`, `getRecommendations`, `getFriendPlaylistTracks` — поэтому трек с собственной обложкой в этих экранах показывает VK-картинку, даже если `EMO/_covers/<id>.jpg` существует и Room знает путь.

> `MusicRepositoryImpl.kt:899-907`: сетевой маппер не выставляет `customCoverPath`. Entity-маппер `854-862` — выставляет.
> `MusicRepositoryImpl.kt:317` (search), `296` (recs), `1002` (friend playlist): `items.map { it.toTrackObject() }`.
> `MusicComponents.kt:178, 213`: `customCoverPath ?: coverUrl` — null уводит на VK-обложку.

**Предлагаемый фикс:** После маппинга сетевых элементов в `searchTracks`/`getRecommendations`/`getFriendPlaylistTracks` подмешать `customCoverPath` из Room — `trackDao.getTracksByIds(items.map{it.id}).associateBy{it.id}`, затем `obj.copy(customCoverPath = found[obj.id]?.customCoverPath)`. Альтернатива — после `upsertAllFromNetwork` перечитать из Room и эмитить `TrackEntity.toTrackObject()` (этот маппер уже корректен).

### `audio.addToPlaylist` без is-own-check: код 15 свопится как успех и пишет лишнюю строку в чужой плейлист

**File:** app/src/main/java/com/katplus/app/data/repository/MusicRepositoryImpl.kt:719  **Dimension:** foreign-playlist  **Confidence:** high

`addTrackToPlaylist` не проверяет `ownerId == currentUserId` (в отличие от `removeTrackFromPlaylist`). Всегда уходит запрос `audio.addToPlaylist`, который для чужого плейлиста возвращает `error_code=15`. Catch на L743 интерпретирует это как «уже в плейлисте» и оптимистично вставляет строку в Room. UI показывает «Добавлено в …», но на ближайшем `refreshPlaylistTracks` запись исчезает. Та же логика маскирует настоящий «нет прав».

> `MusicRepositoryImpl.kt:724-728`: параметры безусловно используют `playlist.ownerId`.
> `MusicRepositoryImpl.kt:739-748`: код 15 трактуется как «already in playlist».
> `MusicRepositoryImpl.kt:788` (`removeTrackFromPlaylist`): корректно проверяет `isOwn`.
> `MusicViewModel.kt:1797`: успешный тост вне зависимости от реальной операции VK.

**Предлагаемый фикс:** Скопировать проверку `isOwn` из `removeTrackFromPlaylist`: для чужих плейлистов либо отказывать со снэкбаром «Нельзя добавить в чужой плейлист», либо пометить операцию как локальное зеркало и связать с «Сбросить к исходному». Как минимум — отличать «уже в плейлисте» от «нет прав» и не вставлять в Room во втором случае.

### `currentUserId` — не Flow, поэтому `isForeign` не пересчитывается при логине/логауте

**File:** app/src/main/java/com/katplus/app/ui/music/MusicViewModel.kt:1802  **Dimension:** foreign-playlist  **Confidence:** medium

`currentUserId` — обычный геттер по `userSession.getUserId()` поверх SharedPreferences. `PlaylistScreen.kt:324` читает его в композиции (`val isForeign = pl.ownerId != viewModel.currentUserId`) без `collectAsState`. Если идентификатор пользователя изменится (логин или refresh с новым `user_id`), пока экран открыт, видимость «Сбросить к исходному» не пересчитается — и в обратную сторону тоже.

> `MusicViewModel.kt:1801-1802`: `val currentUserId: String? get() = userSession.getUserId()`.
> `UserSession.kt:17`: prefs-чтение без Flow.
> `PlaylistScreen.kt:324`: чтение как простого значения, без `LaunchedEffect`/`remember(key=…)`.

**Предлагаемый фикс:** Положить user id в `MutableStateFlow<String?>`, который `UserSession.setTokens`/`clear` обновляют; в `PlaylistScreen` использовать `collectAsStateWithLifecycle`. Альтернатива — публиковать на VM helper `isForeignPlaylist(playlist): StateFlow<Boolean>` со снапшотом.

### `rebuildCategoryLinks` гонится с `migrateOneTrack` из `DownloadManager.scope`

**File:** app/src/main/java/com/katplus/app/data/storage/StorageMigration.kt:392  **Dimension:** errors-and-resources  **Confidence:** medium

`rebuildCategoryLinks` (L392-446) `deleteRecursively`-ит подкаталоги «Моя музыка», «Liked», «Плейлисты» и заново их строит. Параллельно `DownloadManager.markTrackCached` запускает `migrateOneTrack` на собственном `DownloadManager.scope`, и тот пишет ссылки в те же папки через `linkSingleTrackEverywhere`. Никакой синхронизации между скоупами нет. Если загрузка завершилась во время холодного старта, свежесозданная ссылка может быть тут же стерта `deleteRecursively`, и до следующего cold-start пользователь видит «дырки» в категориях (`migrateOneTrack` идемпотентен и не перелинкует строку, у которой `localFilePath` уже правильный).

> `StorageMigration.kt:392-400`: `deleteRecursively` + `mkdirs`.
> `StorageMigration.kt:723-746`: `linkSingleTrackEverywhere` из `migrateOneTrack`.
> `DownloadManager.kt:659`: `scope.launch { storageMigration.migrateOneTrack(trackId) }` на `DownloadManager.scope`.
> `App.kt:142-152, 243-246`: `migrationAttemptInFlight` защищает только от собственных гонок `App`, не от `DownloadManager`.

**Предлагаемый фикс:** Сериализовать запись в дерево категорий общим `Mutex`, который удерживают и `rebuildCategoryLinks`, и `linkSingleTrackEverywhere`. Альтернатива — переписать `rebuildCategoryLinks` на идемпотентный обход: пройтись по существующим ссылкам и сверить с DB, удаляя только лишние.

## Low

### `markTrackCached` запускает `migrateOneTrack` на `DownloadManager.scope` — отмена оставляет частичные `.ts`/`.m4a`

**File:** app/src/main/java/com/katplus/app/data/cache/DownloadManager.kt:659  **Dimension:** downloads  **Confidence:** medium

`scope.launch { migrateOneTrack(trackId) }` живёт на `DownloadManager.scope`, который отменяется `dispose()` (только эмулятор). Если когда-нибудь произойдёт отмена этого скоупа, ремукс посреди записи в `_audio/<id>.ts` или последующей сборки `.m4a` оставит частичные файлы; `reconcileCacheWithDisk` затем линкует их как валидные, и плеер играет несколько секунд до EOF.

> `DownloadManager.kt:114`: `private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)`.
> `DownloadManager.kt:267-275`: `dispose()` → `scope.cancel()`.
> `DownloadManager.kt:659-662`: fire-and-forget `migrateOneTrack`.
> `StorageMigration.kt:817-902`: `portHlsTrack` пишет `.ts` и ремуксит в `.m4a`; отмена внутри `withContext(IO)` оставляет частичные файлы.
> `StorageMigration.kt:189-221`: `reconcileCacheWithDisk` относит к корректным любые `exists() && length() > 0`.

**Предлагаемый фикс:** Обернуть тело `migrateOneTrack`-launch в `NonCancellable` или ввести `finally`-блок, удаляющий частичные `.ts`/`.m4a` при отмене. Идеальный вариант — писать через `.part`-сосед и атомарно переименовывать в финал, как уже делает `downloadProgressiveToExternal:553-579`.

### `CacheJanitor.resetStuckDownloading` гонится с `DownloadManager.init` — застрявшие строки могут не подняться в этом холодном старте

**File:** app/src/main/java/com/katplus/app/data/cache/CacheJanitor.kt:37  **Dimension:** downloads  **Confidence:** high

`CacheJanitor.runOnce()` и `DownloadManager.init` запускаются на независимых IO-скоупах из `App.onCreate`. Janitor переводит DOWNLOADING→QUEUED, а `init` читает `getPendingDownloads` (`status='QUEUED'`). Если `init` выиграет гонку, оставшиеся DOWNLOADING-строки этого цикла не поднимутся — нужно UI-действие (`toggleCache`) или следующий cold-start.

> `App.kt:40` + `App.kt:164`: DI инжектит `DownloadManager` до `cacheJanitor.runOnce()`, но оба ставят корутины на разные пулы.
> `CacheJanitor.kt:37, 44`: собственный `scope` + `resetStuckDownloading()`.
> `DownloadManager.kt:131-146`: своя `scope.launch` + `getPendingDownloads`.
> `DownloadQueueDao.kt:40-44`: `WHERE status = 'QUEUED'`.

**Предлагаемый фикс:** Либо после `CacheJanitor.runOnce()` явно звать `downloadManager.startProcessing()`, либо включить статус DOWNLOADING в `getPendingDownloads` и сделать сброс DOWNLOADING→QUEUED прямо внутри `DownloadManager.init`.

### `clearCustomCover` сначала удаляет файл, потом обновляет Room и глотает обе ошибки

**File:** app/src/main/java/com/katplus/app/data/repository/MusicRepositoryImpl.kt:834  **Dimension:** custom-cover  **Confidence:** high

`clearCustomCover` зовёт `esm.deleteCustomCover` (тихо через `runCatching`) и затем `trackDao.setCustomCover(id, null)`. Если DAO-апдейт упадёт (cancellation, db lock), файл уже удалён, а Room продолжает хранить путь — каждый рендер этой строки попытается загрузить отсутствующий файл и упадёт на fallback. В обратную сторону `setCustomCover` пишет файл, потом DAO — без отката при падении DAO остаётся осиротевший файл в `_covers`.

> `MusicRepositoryImpl.kt:834-840`: порядок `delete → DAO update`.
> `ExternalStorageManager.kt:165-167`: `runCatching { ... delete() }` — даже `delete()==false` молча проглатывается.
> `MusicRepositoryImpl.kt:820-832`: `setCustomCover` пишет файл до DAO-апдейта без rollback.

**Предлагаемый фикс:** В `clearCustomCover` поменять порядок: сначала DAO (пользовательское состояние), потом удаление файла. В `setCustomCover` обернуть DAO-апдейт в try/catch и при падении удалять только что сохранённый файл. `deleteCustomCover` сделать возвращающим `Boolean`, чтобы репозиторий мог логировать неудачное удаление.

### Pull-to-refresh на чужом плейлисте безмолвно стирает локальный reorder

**File:** app/src/main/java/com/katplus/app/data/repository/MusicRepositoryImpl.kt:580  **Dimension:** foreign-playlist  **Confidence:** high

`refreshPlaylistTracks` безусловно делает `deleteTracksForPlaylist` + `insertAll` с позициями из VK. Это правильно для кнопки «Сбросить к исходному», но точно тот же путь дергает `PlaylistScreen.kt:430` при pull-to-refresh — без диалога и без предупреждения. Комментарий PlaylistScreen.kt:413-416 обещает пользователю, что reorder «переживает перезапуск», но переживёт только перезагрузку устройства, не свайп-обновление.

> `MusicRepositoryImpl.kt:580-581`: безусловный `delete + insertAll`.
> `PlaylistScreen.kt:430`: обработчик `PullToRefreshBox` зовёт ту же `loadPlaylistTracks(it)`.
> `PlaylistScreen.kt:413-416`: комментарий с обещанием, не выполняемым в этом сценарии.

**Предлагаемый фикс:** Разделить два намерения на уровне репозитория: `refreshPlaylistTracks` для штатного refresh — мерж (треки, которые пользователь оставил, остаются; добавляются новые из VK; локальный порядок для пересекающегося набора сохраняется), а `resetForeignPlaylistFromVk` — разрушительный путь под кнопкой сброса. Если мерж слишком много — на pull-to-refresh обновлять только метаданные через `upsertFromNetwork`, не трогая `playlist_tracks`.

### Устаревший комментарий про `.m4a`-проверку в `markTrackCached`

**File:** app/src/main/java/com/katplus/app/data/cache/DownloadManager.kt:654  **Dimension:** invariants-and-data  **Confidence:** high

Комментарий L654-657 утверждает, что `migrateOneTrack` «bails early since the extension isn't .m4a». На деле текущий код (`StorageMigration.kt:677-685`) выходит при ЛЮБОМ существующем оффлайн-файле, расширение не важно — это исправление прошлой версии аудита, как раз ради инварианта №9. Комментарий вводит будущего мейнтейнера в заблуждение и может спровоцировать возврат к старой логике.

> `DownloadManager.kt:654-657`: устаревшее объяснение.
> `StorageMigration.kt:677-685`: `if (f.exists() && f.length() > 0) { linkSingleTrackEverywhere(track); return@withContext }` — без проверки расширения.

**Предлагаемый фикс:** Переписать комментарий: «migrateOneTrack — no-op в этом случае: он выходит наверху, если `localFilePath` — это существующий не-http файл, и просто обновляет ссылки категорий. HLS-треки в этот момент имеют `localFilePath=<http manifest URL>`, поэтому пропускают ранний выход и идут в `portHlsTrack`».

### `saveCustomCover` делает синхронные I/O на Main

**File:** app/src/main/java/com/katplus/app/data/storage/ExternalStorageManager.kt:145  **Dimension:** errors-and-resources  **Confidence:** high

`saveCustomCover` — не `suspend`, копирует поток из `contentResolver` в `_covers/<id>.jpg`. Вызывается через `MusicRepositoryImpl.setCustomCover` из `MusicViewModel.setCustomCover` в `viewModelScope.launch`, без `withContext(Dispatchers.IO)`. `viewModelScope` живёт на `Dispatchers.Main.immediate`, так что выбор крупного изображения из галереи создаёт ощутимый jank UI-потока.

> `ExternalStorageManager.kt:145`: `fun saveCustomCover(...)` без `suspend`.
> `MusicViewModel.kt:1821-1831`: `viewModelScope.launch { repository.setCustomCover(...) }` без `withContext`.
> Grep по `Dispatchers.` в `MusicViewModel.kt` — пусто.

**Предлагаемый фикс:** Либо превратить `saveCustomCover` в `suspend`-функцию и обернуть тело в `withContext(Dispatchers.IO)`, либо обернуть вызов в `MusicRepositoryImpl.setCustomCover` (как уже сделано для других репо-методов L214, L377).

## Отклонённые кандидаты

- «Process-death cancellation: OkHttp IOException burns retries» — `cancelAll` сразу удаляет строки через `clearPendingAndInFlight`, поэтому `retryCount` не может накопиться.
- «Stale getStreamUrl падает в "Download incomplete" на HLS» — HLS-ветка проставляет `cachedBytes = -1L` и не идёт через `MIN_FILE_SIZE_BYTES`; "Download incomplete" в HLS не выбрасывается, а просроченный мастер-манифест ведёт к 4xx и постоянной ошибке, не к описанному циклу.
- «`enqueueTrack` молча проглатывает треки без `streamUrl`» — `searchTracks`/`getRecommendations` ещё на уровне репозитория фильтруют `url.isNullOrBlank()`, поэтому до `enqueueTrack` нулевой `streamUrl` не доходит.
- «`markTrackCached` с http-`localFilePath` подводит ExoPlayer к просроченной ссылке» — `playTrack` явно отбрасывает http-`cachedFile` (L893-894) и зовёт `repository.getStreamUrl`; инвариант защищён.
- «Logged-out window: свой плейлист считается чужим» — токен-рефреш всегда сохраняет `user_id`, явного logout-флоу в коде нет, попадание в состояние «токен есть, user_id null» недостижимо.
- «`addToQueue`-снэкбар срабатывает для полностью заблокированных треков» — `MusicComponents.kt:353` явно скрывает строку «Добавить в очередь» по `isUnavailable`; кэширование пути не нарушено.
- «MockMusicRepository всегда возвращает false для cover-методов» — `MockMusicRepository` нигде не связан Hilt-провайдером и не используется в тестах/preview.
- «`migrateOneTrack` всё ещё нарушает инвариант №9 буквально» — фактический код выходит на любом существующем файле и ограничивает HLS-путь `streamUrl.contains(".m3u8")`; оставшийся `markUncached` бьёт только по реальным HLS, рecovery-путь `getUncachedWithStreamUrlSync` чинит.
- «`validateCachedFlagsOnce` гонит фиксы со свежим скачиванием» — итератор смотрит только уже `isCached=true`, что у first-time-загрузки невозможно; даже коллизия само-чинится через `markTrackCached`.
- «OkHttp cancellation сжигает попытки до FAILED forever» — `clearPendingAndInFlight` удаляет строку, а повторный `enqueueTrack` идёт через `INSERT OR REPLACE`, обнуляя `retryCount`.
- «Гонка между `markTrackCached` и `dispose` теряет миграцию» — `dispose()` зовётся только на эмуляторе; даже при срабатывании `init` на следующем запуске возобновляет работу, миграция идемпотентна.
- «`runCatching { migrateOneTrack }` молча глотает CancellationException» — `onFailure` логирует, путь не приводит к user-visible поломке.

## Метод

Каждая находка из CONFIRMED_FINDINGS была независимо перепроверена чтением исходников по указанным координатам (`Read`/`Grep` без модификаций). Для отклонённых кандидатов разбирался конкретный путь исполнения, который опровергал заявленный симптом — обычно за счёт уже существующего guard'а, идемпотентности или удаления строки в очереди. Серьёзность калибровалась по правилам: critical — реальное повреждение данных или crash, наблюдавшийся в текущей сессии или с высокой вероятностью триггерящийся; high — корректностный баг в штатном пути, в том числе тихий; medium — крайний случай или UX-регресс; low — стиль, мёртвый код, незначительные нестыковки. Все находки сопровождаются файлом+строкой и цитатой кода как доказательной базой.
