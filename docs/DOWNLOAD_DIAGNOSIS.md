# Диагностика загрузок (S1 / S2 / S3)

Версия кода проверена по факту (чтение файлов + grep). Все ссылки `file:line`
ведут на актуальные строки в `C:\WORKS\kate2\app\src\main\...`.

---

## 1. Резюме (executive summary)

- **S1 — очередь "не сохраняется" / не возобновляется.** Очередь на самом
  деле ПЕРСИСТИТСЯ в Room (`download_queue`), её ничто не стирает при обычном
  закрытии приложения. Реальная причина: при транзиентных ошибках выжившие
  `QUEUED`-строки получают будущий `nextAttemptAt` (бэк-офф до 32 мин). Когда
  ВСЕ оставшиеся строки находятся в окне бэк-оффа, `processQueue()` делает
  `break` и воркер умирает, а `init` на следующем старте читает
  `getPendingDownloads(now)` (фильтр `nextAttemptAt <= now`), получает пустой
  список и не вызывает `startProcessing()`. Очередь паркуется навсегда. **Статус:
  proven.**
- **S2 — разделение кнопок.** Верхняя кнопка Library жёстко привязана к
  `viewModel.cacheLibrary()` (= ставит всю "Мою музыку" в очередь). Метода/кнопки
  "возобновить очередь" не существует вообще; возобновление сейчас только
  неявное (через `init`/восстановление сети). Это чисто проблема проводки/семантики.
  **Статус: proven.**
- **S3 — треки пропадают.** Главная причина: `reconcileCacheWithDisk()` выполняется
  БЕЗУСЛОВНО на каждом холодном старте и для валидных HLS/SimpleCache-треков
  (`localFilePath` = http-URL манифеста, байты в SimpleCache, а не в `_audio/`)
  не находит файл на диске и вызывает `markUncached()`. Трек "пропадает". Вторая
  причина — HLS-загрузка коммитит `isCached=true` ДО асинхронного промоушена в
  `_audio/`, и при провале порта `migrateOneTrack` тоже делает `markUncached`.
  **Статус: proven** (обе). Дополнительно — OS-purge `cacheDir` и гонка
  remove/download (**likely/hypothesis**).

---

## 2. S1 — очередь не возобновляется

### 2.1 Что персистится (это НЕ баг "не сохраняется")

- `download_queue` — это Room `@Entity` в `AppDatabase` v11. Строки
  вставляются со `status=QUEUED`, `nextAttemptAt=null` (дефолт сущности),
  через `OnConflictStrategy.REPLACE` (`DownloadQueueDao.kt:20`). Строки
  переживают смерть процесса.
- Миграции аддитивные, без `fallbackToDestructiveMigration` для v6+, так что
  таблица очереди не вайпается при апгрейде.
- Очередь стирают ТОЛЬКО два явных пути:
  1. `DownloadManager.cancelAll()` → `clearPendingAndInFlight()`
     (`DownloadManager.kt:320-333`, `DownloadQueueDao.kt:46-48`) — вызывается
     кнопкой "X/Отмена" на экранах Library/Playlist/Liked.
  2. `clearAllCache()`/`deleteAll()` ← "Очистить весь кэш" в настройках.
- `App.onCreate` НЕ вызывает `cancelAll`/`clearPendingAndInFlight`
  (проверено: `App.kt:83-235` запускает только cacheRecovery / cacheJanitor /
  storageMigration). `onTerminate()` (`App.kt:290-293`) на реальных устройствах
  не вызывается и всё равно не чистит очередь. `CacheJanitor.runOnce()` трогает
  только `resetStuckDownloading()` (DOWNLOADING→QUEUED) и `clearCompleted()`
  (`CacheJanitor.kt:44-47`) — `QUEUED` не трогает.

Итог: при обычном "закрыл приложение" `QUEUED`-строки сохраняются. Восприятие
"очередь не сохранилась" — это на самом деле "очередь сохранена, но НЕ
обрабатывается".

### 2.2 Корневая причина (proven)

Связка из трёх мест:

1. **`processQueue()` делает безусловный `break` на пустом "готовом" списке**
   (`DownloadManager.kt:391-395`):
   ```
   val pending = downloadQueueDao.getPendingDownloads(System.currentTimeMillis())
   if (pending.isEmpty()) { Log.d(...); break }
   ```
2. **`getPendingDownloads` отфильтровывает строки в бэк-оффе**
   (`DownloadQueueDao.kt:39-44`):
   ```
   WHERE status = 'QUEUED' AND (nextAttemptAt IS NULL OR nextAttemptAt <= :nowMs)
   ```
3. **`handleFailure` при ретрае оставляет `status=QUEUED`, но ставит будущий
   `nextAttemptAt`** (`DownloadManager.kt:788-802`):
   ```
   val backoffMs = (2.0.pow(newRetry) * 60 * 1000).coerceAtMost(32*60*1000)
   queueEntry.copy(status = QUEUED, nextAttemptAt = now + backoffMs, ...)
   ```
   Бэк-офф растёт 2^retry минут, до 32 минут.

Сценарий длинной мультиплейлистовой очереди при троттлинге VK: множество строк
накапливает будущий `nextAttemptAt`. В момент, когда ВСЕ оставшиеся `QUEUED`
строки в окне бэк-оффа, `getPendingDownloads(now)` возвращает пусто →
`processQueue` делает `break` → `processorJob` умирает. **Ничто не планирует
пробуждение к моменту истечения бэк-оффа.**

На следующем холодном старте `init` (`DownloadManager.kt:159-163`) читает тот
же `getPendingDownloads(System.currentTimeMillis())`; если строки всё ещё в
окне бэк-оффа (или пользователь перезапустил приложение раньше истечения),
список пуст → `startProcessing()` не вызывается. Очередь паркуется. Единственное,
что может её разбудить — это коллектор восстановления сети
(`DownloadManager.kt:172-181`), который требует РЕАЛЬНОГО перехода offline→online
(`online.drop(1).filter { it }`).

### 2.3 Видимость

Запаркованная очередь видна на `DownloadsScreen`
(`downloadQueueItems` ← `getAllDownloads()`, `MusicViewModel.kt:1389-1395`),
доступном по иконке Download в шапке Library (`LibraryScreen.kt:162-168`).
Но per-screen `DownloadProgressBar` рендерится только пока
`totalQueued>0 && (completed+failed)<totalQueued` (`LibraryScreen.kt:226`).
Поэтому пользователь видит "очередь как будто пропала".

### 2.4 План фикса S1

1. **Заставить воркер ждать бэк-офф, а не умирать.** В `processQueue`, когда
   `getPendingDownloads(now)` пуст, спросить ближайший будущий `nextAttemptAt`
   среди `QUEUED`-строк и `delay(...)` вместо `break`. Только при НУЛЕ
   `QUEUED`-строк делать `break`.
   - Новый DAO-метод:
     ```
     @Query("SELECT MIN(nextAttemptAt) FROM download_queue " +
            "WHERE status = 'QUEUED' AND nextAttemptAt > :nowMs")
     suspend fun getNextQueuedAttemptAt(nowMs: Long): Long?
     ```
   - Логика: `val soonest = getNextQueuedAttemptAt(now); if (soonest != null)
     { delay((soonest - now).coerceAtMost(60_000)); continue } else break`.
     Кап на 60 с, чтобы не висеть на 32-минутном `delay` без реакции на отмену.
2. **`init` должен возобновлять при ЛЮБОЙ оставшейся `QUEUED`-строке**, а не
   только "готовой сейчас". Заменить проверку `getPendingDownloads(now).isNotEmpty()`
   на `countByStatus(DownloadStatus.QUEUED) > 0` (метод уже существует —
   `DownloadQueueDao.kt:64`). Новый wait-логика воркера честно отработает бэк-офф.

Эти два изменения гарантируют, что сохранённая мультиплейлистовая очередь
всегда возобновляется на следующей сессии независимо от состояния бэк-оффа.

---

## 3. S2 — разделение кнопок

### 3.1 Текущая карта проводки (проверено)

**Верхняя кнопка Library** (`LibraryScreen.kt:179-185`): рендерится только при
`tracks.isNotEmpty()`. Это СТАТЕФУЛ-тоггл (`CacheActionButton`,
`LibraryScreen.kt:800-842`), управляемый `isDownloading = downloadProgress.current != null`:

- НЕ качает → иконка `CloudDownload`, `onClick = onCacheAll = viewModel.cacheLibrary()`.
- качает → спиннер + крестик, `onClick = onCancel = viewModel.cancelDownloads()`.

То есть во время активной загрузки эта же верхняя кнопка — это КНОПКА ОТМЕНЫ.
`cancelDownloads()` → `cancelAll()` → `clearPendingAndInFlight()` (удаляет ВСЕ
`QUEUED`+`DOWNLOADING`). Это единственный путь, сносящий частичную очередь, и он
требует явного тапа по крестику во время загрузки — НЕ срабатывает при тапе
"скачать всё".

**`viewModel.cacheLibrary()`** (`MusicViewModel.kt:1219-1224`) — ТОЛЬКО "Моя
музыка":
```
downloadManager.enqueueLibrary()  →  repository.getCachedLibrary()  →  enqueueTrack каждого
downloadManager.startProcessing()
```
НЕ чистит очередь, только ДОБАВЛЯет строки (дедуп в `enqueueTrack`,
`DownloadManager.kt:189-240`). Тап по ней не вайпает существующую частичную
очередь — он к ней дописывает. "Ожидаю возобновление, а оно качает Мою музыку" —
это рассинхрон семантики, не вайп.

**`viewModel.cacheEverything()`** (`MusicViewModel.kt:1298-1330`) = библиотека +
лайки + КАЖДЫЙ кэшированный плейлист (дедуп через `seen`-set). Это настоящее
"скачать всё", и оно УЖЕ привязано к отдельной кнопке: "Скачать всю библиотеку
в EMO (~100GB)" внутри SettingsDialog за confirm-диалогом
(`LibraryScreen.kt:711-741`).

**Механика resume.** Метода `resumeDownloads()` НЕ существует. Возобновление
сейчас только неявное: `downloadManager.startProcessing()`
(`DownloadManager.kt:283-292`) сливает существующие `QUEUED`-строки. Полностью
идемпотентно и безопасно вызывать с непустой очередью: `synchronized(this)`
возвращается рано, если `processorJob.isActive`.

**Playlist/Liked** используют ТОТ ЖЕ `CacheActionButton`
(`PlaylistScreen.kt:364-367`, и т. д.), `onCacheAll = cachePlaylist(...)`,
`onCancel = cancelDownloads()`.

### 3.2 Точный split (логика, без стилей)

1. **Новый VM-метод resume** (`MusicViewModel.kt`, рядом с `cacheLibrary`):
   ```
   /** Возобновить уже стоящую в очереди загрузку (ничего не добавляет). */
   fun resumeDownloads() {
       viewModelScope.launch {
           // Подобрать строки, застрявшие в DOWNLOADING после kill, и стартануть.
           downloadManager.startProcessing()
       }
   }
   ```
   (Опционально: показать `_infoMessage = "Очередь пуста"`, если
   `countByStatus(QUEUED)==0`, чтобы тап давал обратную связь.)
2. **Верхнюю кнопку шапки перепривязать на resume**: в `LibraryScreen.kt:182`
   заменить `onCacheAll = { viewModel.cacheLibrary() }` на
   `onCacheAll = { viewModel.resumeDownloads() }`. Поведение во время загрузки
   (спиннер → `onCancel`) оставить.
3. **Добавить ОТДЕЛЬНУЮ кнопку "Скачать Мою музыку"** в шапку
   (отдельный `IconButton` с другой иконкой, рядом с `LibraryScreen.kt:179-185`),
   `onClick = { viewModel.cacheLibrary() }` — это и есть прежний путь
   "вся Моя музыка в очередь".

Никаких новых механик загрузки не требуется — только перепривязка `onClick` к
двум разным VM-методам. `cacheLibrary` и `startProcessing` не чистят очередь,
поэтому split безопасен. Не путать с `cacheEverything()` (библиотека+лайки+
плейлисты) — она уже отдельно живёт за кнопкой настроек.

---

## 4. S3 — пропадают треки

### 4.1 Жизненный цикл флага `isCached`

`isCached=true` ставится только: `markTrackCached` (завершение загрузки),
forward-scan в `reconcileCacheWithDisk` (`StorageMigration.kt:255`), heal/migrate
routines, и обратно — `removeFromCache`. Для прогрессивного MP3 С разрешением
`MANAGE_EXTERNAL_STORAGE` файл пишется в `_audio/<id>.mp3` через `.part` +
атомарный rename (`DownloadManager.kt:591-628`) — надёжно, `localFilePath` =
реальный путь. Для HLS (всегда) и прогрессивного БЕЗ разрешения:
`finalLocalPath = freshUrl` (http), байты в SimpleCache, `isCached=true`
коммитится с http-`localFilePath`, затем асинхронный `migrateOneTrack`
(под `hasPermission()`) пытается промоутить HLS в `_audio/<id>.m4a`.

### 4.2 Корневая причина A (proven): `reconcileCacheWithDisk` уносит валидные HLS/SimpleCache-треки

`reconcileCacheWithDisk()` выполняется БЕЗУСЛОВНО на каждом холодном старте
(`App.kt:218`), без `KEY_*_DONE` guard'а (`StorageMigration.kt:197-201`). Для
каждой `isCached=true` строки, чей `localFilePath` — http/cache:// (или файл
пропал), routine пробует найти `_audio/<id>.<ext>`; если файла нет —
`trackDao.markUncached(id)` (`StorageMigration.kt:225-227`):
```
val onDisk = exts.map { File(pool, "$safeId.$ext") }.firstOrNull { it.exists() && it.length() > 0 }
if (onDisk != null) { ...fixed++ } else { trackDao.markUncached(t.id); dropped++ }
```

HLS-трек, успешно полностью скачанный, хранит `localFilePath` = http-URL
манифеста (`DownloadManager.kt:505-507`: `isHls -> { cachedBytes=-1; finalLocalPath=freshUrl }`),
потому что сегментные байты лежат в Media3 SimpleCache (ключ — URL сегмента),
а НЕ в `_audio/`. На следующем запуске (когда выдан `MANAGE_EXTERNAL_STORAGE`)
reconcile видит `localFilePath LIKE 'http'`, не находит ничего в `_audio/`, и
рас-кэширует исправный HLS-трек. Пользователь видит "не скачано" и качает заново.

`reconcileCacheWithDisk` НЕ проверяет `getCachedSpans(id)` — байты в SimpleCache
ему невидимы. Контраст: `CacheJanitor` корректно пропускает http/cache:// строки
(`CacheJanitor.kt:58-61`: `if (path.startsWith("http")...) { knownPaths += path; continue }`).

**План фикса A:** перед `markUncached` в обратном скане
`reconcileCacheWithDisk` НЕ рас-кэшировать строки, чей `localFilePath`
начинается с `http`/`cache://` (зеркалить whitelist `CacheJanitor`). Либо точнее:
для таких строк проверять `MusicCacheManager.getCache(context).getCachedSpans(track.id).sumOf { it.length } > 0`
(для HLS spans по id могут быть нулевыми, так что безопаснее именно whitelist по
префиксу). `markUncached` оставить ТОЛЬКО для строк с конкретным файловым путём,
которого больше нет.

### 4.3 Корневая причина B (proven): HLS коммитит cached до промоушена, провал порта рас-кэширует

Для HLS `processOne` НЕ делает byte-verification (`cachedBytes=-1`) и доверяет
чистому возврату `HlsDownloader`'а (`DownloadManager.kt:505-507`), коммитит
`isCached=true` с `localFilePath=<http манифест>` ДО того, как async
`migrateOneTrack` промоутит трек в `.m4a`. Но Media3 может отрапортовать
завершение HLS-загрузки до того, как все сегменты сброшены в SimpleCache —
это задокументировано в самом коде (`StorageMigration.kt:891-898`: "Media3's
HlsDownloader sometimes reports the download as completed before every segment
is actually written into SimpleCache"). Тогда `migrateOneTrack` →
`portHlsTrack` находит недостающий сегмент → удаляет `.ts` → `return null`
(`StorageMigration.kt:899-905`), и поскольку `localFilePath` всё ещё http,
`migrateOneTrack` делает `markUncached` (`StorageMigration.kt:762-779`):
```
if (track.localFilePath?.startsWith("http") == true) { trackDao.markUncached(track.id); ... }
```
Свежескачанный трек сбрасывается в "не закэширован".

Смягчающий фактор: `portHlsTrack` уже имеет network-fallback
`fetchSegmentBytes(segUrl)` (`StorageMigration.kt:899-900`), который дотягивает
недостающий сегмент по сети. Сбой происходит, только когда и кэш, и сеть не дали
сегмент.

**План фикса B:**
1. В `migrateOneTrack` НЕ делать `markUncached` при провале порта HLS, если в
   SimpleCache всё ещё есть пригодные байты под `streamUrl`/сегментами — оставить
   `isCached=true` (трек всё равно играет онлайн через свежий `getStreamUrl`),
   ЛИБО пере-поставить трек в очередь через `DownloadManager.enqueueTrack` вместо
   тихого сброса.
2. Лучший вариант: гейтить `markUncached` за проверкой "нет НИКАКИХ кэшированных
   байт под `streamUrl` / ключами сегментов", зеркалируя правило
   `validateCachedFlagsOnce` ("keep if any bytes").

### 4.4 Корневая причина C (likely): убит во время промоушена http→file

Есть реальное окно: `markTrackCached` уже закоммитил `isCached=true` с http
`localFilePath`, но async `migrateOneTrack` ещё не отработал
(`DownloadManager.kt:706-717`, `scope.launch { ... migrateOneTrack }`). Если
процесс умирает в этом окне — строка говорит cached, но файла нет и
`localFilePath` всё ещё http. На следующем старте `validateCachedFlagsOnce`
guard'нут УНВЕРСИОНИРОВАННЫМ `KEY_VALIDATE_DONE` (`StorageMigration.kt:581-583`),
то есть выполняется ровно ОДИН раз за всю жизнь установки — для прошедших его
пользователей не перезапустится. `CacheJanitor` пропускает http-строки и не
лечит их. Forward-scan `reconcile` находит трек только если есть
`_audio/<id>.<ext>`; для HLS-байтов в SimpleCache — нет, и backward-scan
рас-кэширует строку (`StorageMigration.kt:226`).

**План фикса C:** сделать промоушен http→file crash-safe/восстанавливаемым:
перед `markUncached` для http-строки пробовать `portHlsTrack` (промоушен) вместо
сброса; версионировать guard `validateCachedFlagsOnce` (например `_V2`), чтобы
"keep if any cached bytes" перезапускалось; либо завести durable
"pending-migration" маркер, который на следующем старте перезапускает
`migrateOneTrack` до любого `markUncached`.

### 4.5 Корневая причина D (likely): OS-purge SimpleCache для http-строк

Прогрессивные (без разрешения) и HLS-байты живут в SimpleCache по пути
`File(context.cacheDir, "media3_cache")` (`MusicCacheManager.kt:47-48`). Android
может вычистить `cacheDir` под давлением хранилища или по "очистить кэш". Хотя
`NoOpCacheEvictor` запрещает внутри-приложенческую эвикцию, OS-purge байты
снесёт, а Room продолжит говорить `isCached=true`. `CacheJanitor` пропускает
http-строки и не детектит потерю. Трек "пропадает" / падает офлайн.

**План фикса D:** для http/SimpleCache-строк добавить РЕГУЛЯРНУЮ (не one-shot)
валидацию `getCachedSpans(trackId).sumOf{length} > 0` и `markUncached` только
когда байт реально нет. Долгосрочно — перенести SimpleCache из `context.cacheDir`
в `context.filesDir`/`noBackupFilesDir`, чтобы OS-purge не сносил явно скачанные
байты.

### 4.6 Корневая причина E (hypothesis): гонка remove/download одного id

`toggleCache` решает enqueue-vs-remove по `cachedTrackIds` —
Room-flow `WhileSubscribed(5_000)`, который лагает (`MusicViewModel.kt:1191-1208`).
`removeFromCache` (`MusicRepositoryImpl.kt:375-403`) делает `cache.removeSpan` по
всем спанам и `markUncached`, не проверяя, что у DownloadManager идёт активная
загрузка того же id. Если remove и in-flight запись пересекаются, трек может
остаться `isCached=false` с частичными/нулевыми байтами.

**План фикса E:** перед мутацией в `removeFromCache` сверяться с
`DownloadManager.queuedTrackIdsFlow` (или добавить `isDownloading(id)`) и либо
отклонять remove, либо сначала отменять/дешедулить загрузку этого id. Минимум —
удалять `download_queue`-строку этого id в `removeFromCache`, чтобы конкурентная
ре-загрузка не воскресила полу-состояние.

---

## 5. План фиксов (приоритизированный чек-лист)

Отсортировано по влиянию. Каждый пункт — файл + изменение (логика, без стилей).

1. **[S1, высокий] Воркер не должен умирать в бэк-оффе.**
   - `DownloadQueueDao.kt`: добавить
     `@Query("SELECT MIN(nextAttemptAt) FROM download_queue WHERE status='QUEUED' AND nextAttemptAt > :nowMs") suspend fun getNextQueuedAttemptAt(nowMs: Long): Long?`.
   - `DownloadManager.kt:391-395` (`processQueue`): на пустом `getPendingDownloads`
     не `break`, а `val soonest = getNextQueuedAttemptAt(now); if (soonest != null)
     { delay((soonest-now).coerceAtMost(60_000)); continue } else break`.

2. **[S1, высокий] `init` возобновляет при любой `QUEUED`-строке.**
   - `DownloadManager.kt:159-163`: заменить
     `getPendingDownloads(now).isNotEmpty()` на
     `downloadQueueDao.countByStatus(DownloadStatus.QUEUED) > 0` перед
     `startProcessing()` (метод `countByStatus` уже есть, `DownloadQueueDao.kt:64`).

3. **[S3-A, высокий] `reconcileCacheWithDisk` не должен рас-кэшировать http-строки.**
   - `StorageMigration.kt:209-228`: в обратном скане, до `markUncached`,
     добавить `if (lp != null && (lp.startsWith("http") || lp.startsWith("cache://"))) continue`
     (зеркало `CacheJanitor.kt:58-61`). `markUncached` оставить только для строк с
     реальным файловым путём, которого нет.

4. **[S3-B, высокий] HLS-провал порта не должен молча терять трек.**
   - `StorageMigration.kt:762-779` (`migrateOneTrack`): не делать `markUncached`
     при провале `portHlsTrack`, если в SimpleCache есть байты под `streamUrl`/
     сегментами; вместо сброса — оставить `isCached=true` или
     `downloadManager.enqueueTrack(...)` для повторной загрузки. Гейтить
     `markUncached` правилом "keep if any cached bytes" (как
     `validateCachedFlagsOnce`).

5. **[S2, средний] Разделить верхнюю кнопку на resume + "скачать Мою музыку".**
   - `MusicViewModel.kt` (рядом с `cacheLibrary`, ~1219): добавить
     `fun resumeDownloads() { viewModelScope.launch { downloadManager.startProcessing() } }`.
   - `LibraryScreen.kt:182`: `onCacheAll = { viewModel.resumeDownloads() }`.
   - `LibraryScreen.kt:179-185`: добавить отдельный `IconButton`
     (другая иконка) с `onClick = { viewModel.cacheLibrary() }` для "Скачать Мою
     музыку". `onCancel` оставить на состоянии-спиннере.

6. **[S3-C, средний] Crash-safe промоушен http→file.**
   - Версионировать guard `validateCachedFlagsOnce`
     (`StorageMigration.kt:581-583`, например `KEY_VALIDATE_DONE_V2`), чтобы
     "keep if any cached bytes" перезапускалось после апдейта; либо durable
     pending-migration маркер, перезапускающий `migrateOneTrack` до любого
     `markUncached`.

7. **[S3-D, средний] Детект OS-purge SimpleCache.**
   - Добавить регулярную (не one-shot) проверку `getCachedSpans(id)>0` для
     http-строк перед `markUncached`. Долгосрочно — перенести SimpleCache из
     `context.cacheDir` в `context.filesDir`/`noBackupFilesDir`
     (`MusicCacheManager.kt:47-48`).

8. **[S3-E, низкий] Координация remove vs активная загрузка.**
   - `MusicRepositoryImpl.removeFromCache` (`:375-403`): перед мутацией свериться
     с `DownloadManager.queuedTrackIdsFlow`/`isDownloading(id)` или хотя бы
     удалить `download_queue`-строку этого id, чтобы избежать полу-состояния.
