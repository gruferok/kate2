# Аудит редизайна управления загрузками

## Вердикт

**Худшая проблема: bug (medium) — кнопка массового кэширования "Скачать лайкнутое" обходит предупреждение о доступе к хранилищу.**

Багов/регрессий: 1 (medium). Рисков: 2 (low). Подтверждено корректным: 19 пунктов.

Параллельная архитектура воркеров, машина состояний pause/resume, новые
DAO-действия (clearFailed / requeueAllFailed / getNextPending /
countDownloading / countFailed), маршрутизация назначения файлов и защитный
`parentFile?.mkdirs()` — проверены и корректны. Единственный реальный дефект —
пробел в покрытии исправления о доступе к хранилищу: один из путей массового
кэширования проходит мимо `checkStorageForCaching()`.

---

## Найденные проблемы

### 1. Массовая кнопка "Скачать лайкнутое" обходит предупреждение о доступе к хранилищу

- **Файл:** `app/src/main/java/com/katplus/app/ui/music/screens/LikedScreen.kt:56`
  (корень — `app/src/main/java/com/katplus/app/ui/music/MusicViewModel.kt:1277`)
- **Статус / Серьёзность:** bug / medium
- **Группа:** storage-permission

**Детали.** Кнопка в шапке экрана Liked вызывает массовое кэширование через
`tracks.forEach { viewModel.cacheTrack(it) }` (LikedScreen.kt:56). Метод
`cacheTrack` (MusicViewModel.kt:1277-1282) только ставит трек в очередь и
запускает процессор, но НЕ вызывает `checkStorageForCaching()`:

```kotlin
fun cacheTrack(track: TrackObject) {
    viewModelScope.launch {
        downloadManager.enqueueTrack(track)
        downloadManager.startProcessing()
    }
}
```

Проверено, что все пять задокументированных точек входа кэширования вызывают
`checkStorageForCaching()`:
- `toggleCache` — MusicViewModel.kt:1269;
- `cacheLibrary` — MusicViewModel.kt:1286;
- `cachePlaylist` — MusicViewModel.kt:1314;
- `cacheEverything` — MusicViewModel.kt:1386;
- `cachePlaylists` — MusicViewModel.kt:1429.

`cacheTrack` в этом списке отсутствует. При этом реальная точка входа массового
кэширования (LikedScreen.kt:56) маршрутизируется именно через `cacheTrack`.

Сценарий воспроизведения совпадает с исходным отчётом по Samsung S10e (API 31,
`MANAGE_EXTERNAL_STORAGE` не выдан): пользователь нажимает "Скачать лайкнутое",
папка EMO не создаётся, треки молча уходят во внутренний невидимый SimpleCache,
и НИ предупреждение (`_infoMessage`), НИ диалог (`_storagePermissionPrompt`) не
показываются. Покаждое кэширование на том же экране (иконка в строке трека через
`toggleCache`, LikedScreen.kt:141) предупреждение показывает корректно — то есть
дефект именно в массовой кнопке.

Это пробел в предупреждении, а не потеря данных: восстановление при выдаче
разрешения (`refreshStoragePermission` → `migrateOnce`, MusicViewModel.kt:285-298)
позже перенесёт эти треки в EMO. Класс проблемы — "молчаливый невидимый кэш",
тот же, что в исходном отчёте.

**Фикс.** Добавить вызов `checkStorageForCaching()` в `cacheTrack`
(MusicViewModel.kt:1277), либо заменить LikedScreen.kt:56 на отдельный массовый
метод во ViewModel, который один раз вызывает `checkStorageForCaching()` ПЕРЕД
циклом `forEach` (один вызов, а не на каждый трек, чтобы избежать N-кратного
показа snackbar/диалога).

---

### 2. Узкое окно остановки: загрузчик, зарегистрированный между stopAllTransfers и cancelAndJoin, может заблокировать cancelAndJoin на одну полную загрузку трека

- **Файл:** `app/src/main/java/com/katplus/app/data/cache/DownloadManager.kt:713`
  (то же окно: 751/754 и 828/830)
- **Статус / Серьёзность:** risk / low
- **Группа:** concurrency-core

**Детали.** `stopAllTransfers()` (DownloadManager.kt:374-381) делает снимок
`activeCalls` / `activeDownloaders` и отменяет только то, что находится в наборе
в этот момент; затем `cancelAndJoin()` вызывается отдельно ПОСЛЕ возврата из
`stopAllTransfers` (см. вызывающие: applyConcurrencyChange 350/354, cancelAll
402/403, pauseDownloads 416/419). Воркер в `downloadHls`, оказавшийся между
`createDownloader` и `activeDownloaders.add(downloader)` (712-713) в момент
снимка, НЕ будет отменён `stopAllTransfers`.

Защита `ensureActive()` на строке 718 бросает исключение только если корутина
УЖЕ отменена. Но `cancelAndJoin` (который отменяет job) выполняется позже. Если
воркер достигает `ensureActive()` в промежутке между возвратом из
`stopAllTransfers` и вступлением `cancelAndJoin` в силу, проверка проходит (job
ещё не отменён), воркер входит в блокирующий `download()` (719), а этот
загрузчик не попал в отменённый снимок. Media3 `download()` не уважает отмену
корутины, поэтому `cancelAndJoin` блокируется, пока этот единственный HLS-трек
не докачает все сегменты (секунды-минуты) или не упадёт сам.

То же окно применимо к `downloadProgressiveToExternal` (751/754) и
`downloadProgressive` (828/830).

Влияние ограничено: только ОДИН незавершённый перенос при редкой
интерливинговке, без повреждения данных, без ANR на UI-потоке (вызывающие
работают на `viewModelScope` через `suspend`, `cancelAndJoin` приостанавливает,
а не блокирует поток). Но pause/cancel/смена concurrency будут выглядеть как
"не сработавшие" (и `_infoMessage` "Загрузка на паузе" задержится), пока этот
трек не дренируется. Вероятность низкая (микросекундное окно, конкретная фаза
воркера).

**Фикс.** Закрыть окно детерминированно: завести в `stopAllTransfers`
@Volatile-флаг `stopping` (или отменять `processorJob` ДО снимка), а в
`downloadHls`/`downloadProgressive(ToExternal)` сразу после `add()`
перепроверять флаг и повторно отменять только что добавленный загрузчик/вызов:
`activeDownloaders.add(d); if (stopping) { d.cancel(); throw CancellationException() } else ensureActive()`.
Альтернатива — сначала `cancelAndJoin`, затем `stopAllTransfers` в цикле, пока
оба набора не опустеют.

---

### 3. ensureActive после activeDownloaders.add закрывает окно отмены лишь частично

- **Файл:** `app/src/main/java/com/katplus/app/data/cache/DownloadManager.kt:718`
  (то же: 754, 830)
- **Статус / Серьёзность:** risk / low
- **Группа:** concurrency-core

**Детали.** `ensureActive()` на 718 (и 754, 830) корректно прерывает работу
перед блокирующим `download()`/`execute()`, когда корутина воркера УЖЕ отменена —
например, обычная отмена `processorJob`, успевшая распространиться до того, как
воркер зарегистрировал свой загрузчик. Но она НЕ покрывает интерливинг
"stopAllTransfers, затем cancelAndJoin": `stopAllTransfers` отменяет лишь
загрузчики, присутствующие в наборе на момент снимка, и не отменяет корутину,
поэтому загрузчик, добавленный сразу после снимка, пропускается, А `ensureActive`
видит ещё не отменённую корутину (`cancelAndJoin` выполняется позже). Это тот же
low-severity застой, что описан в находке DownloadManager.kt:713; один лишь
`ensureActive` его закрыть не может.

Функциональная корректность не страдает: воркер всё равно удаляет загрузчик в
`finally` (721), а строка остаётся в статусе DOWNLOADING до следующего
`resetStuckDownloading` — нет двойной записи и нет осиротевшей строки.

**Фикс.** Сочетать `ensureActive` с явной перепроверкой флага `stopping` сразу
после `add()` (см. фикс к DownloadManager.kt:713), чтобы перенос,
зарегистрированный во время остановки, отменялся детерминированно, а не зависел
от тайминга отмены корутины.

---

## Подтверждено

### concurrency-core

- `claimNext` помечает строку DOWNLOADING под `claimMutex` до освобождения
  блокировки — двойного захвата строки нет (DownloadManager.kt:486).
- Порядок `cancelAndJoin` корректен; блоки `NonCancellable` не стопорят join
  (DownloadManager.kt:397, 403).
- `applyConcurrencyChange` не может запустить старый и новый пулы одновременно —
  `cancelAndJoin` ждёт полного завершения старого пула перед стартом нового
  (DownloadManager.kt:348-358).
- Флаг `_isProcessing` сходится к корректному финальному значению при
  cancel-затем-restart: `invokeOnCompletion` ставит false, `startProcessing`
  ставит true внутри `synchronized(this)` (DownloadManager.kt:330-333).
- Старт/возобновление никогда не удаляет QUEUED-строки; pause сохраняет строки
  (`resetStuckDownloading`, без DELETE) (DownloadManager.kt:166-199, 415-426).
- Выход воркера против параллельного requeue безопасен: idle-воркер проверяет
  `getNextQueuedAttemptAt` и `activeDownloads.get() > 0`, прежде чем выйти, —
  пул не дренируется, пока возможен requeue от другого воркера
  (DownloadManager.kt:509-526).

### actions-ui

- `retryAllFailedDownloads` корректно перезапускает все FAILED-строки;
  недоступные треки падают быстро (`TrackUnavailableException`), что приемлемо
  (MusicViewModel.kt:1568; DAO `requeueAllFailed` DownloadQueueDao.kt:47).
- `clearFailedDownloads` удаляет только FAILED-строки (MusicViewModel.kt:1559;
  DAO `clearFailed` DownloadQueueDao.kt:40).
- Машина состояний pause/resume корректна для всех состояний очереди: гейтинг по
  `hasPending` и `isRunning` (DownloadsScreen.kt:81-100).
- Управление загрузками убрано из шапок Library/Liked/Playlist; пути enqueue
  подключены корректно (LibraryScreen.kt:187 `cacheLibrary`, :815
  `cacheEverything`; PlaylistScreen.kt:172 `cachePlaylists`, :366 `cachePlaylist`).
- `CacheActionButton` — мёртвый код (определён, не вызывается), безвреден
  (LibraryScreen.kt:884).
- Метод VM `cancelDownloads()` теперь мёртв (используется `clearDownloadQueue`),
  безвреден (MusicViewModel.kt:1467).
- `clearDownloadQueue` (`cancelAll`) защищён диалогом подтверждения — не может
  сработать случайно (DownloadsScreen.kt:97-99, 134-157).
- Видимость второго ряда действий (retry/clear errors / clear completed)
  гейтится корректно по `hasCompleted`/`hasFailed` (DownloadsScreen.kt:104-132).
- Compose-состояние: сбор через lifecycle, ключевание и рекомпозиция корректны
  (DownloadsScreen.kt:52-53).

### storage-permission

- `checkStorageForCaching()` подключён во все ПЯТЬ задокументированных точек
  входа кэширования; кэширование всё равно продолжается (enqueue) после
  предупреждения, как и задумано (MusicViewModel.kt:270, 1269, 1286, 1314, 1386,
  1429). См. находку №1 — `cacheTrack` в этот список НЕ входит.
- Диалог доступа к хранилищу в LibraryScreen: нет цикла, нет краша, корректное
  использование `LocalContext` (LibraryScreen.kt:245).
- Защитный `parentFile?.mkdirs()` присутствует и корректно упорядочен перед
  всеми тремя записями аудио (DownloadManager.kt:745 для
  `downloadProgressiveToExternal`; аналогично перед записями в HLS-порте и
  перемещении pool-файла).
- Маршрутизация назначения корректна: с разрешением →
  `EMO/_audio/<id>.mp3`; без разрешения → внутренний SimpleCache; HLS всегда
  через SimpleCache с последующей миграцией (DownloadManager.kt:588, 596-609).
- Регрессий в `checkStorageForCaching` нет: не блокирует кэширование, не
  срабатывает дважды, не ломает fallback-воспроизведение без разрешения
  (MusicViewModel.kt:270-279).

---

## Вывод

**Fix-first (один medium-баг).** Архитектура параллельных загрузок,
машина pause/resume, новые DAO-действия и маршрутизация хранилища — корректны и
готовы к выпуску. Перед релизом следует закрыть пробел в предупреждении о доступе
к хранилищу: подключить `checkStorageForCaching()` к массовому пути "Скачать
лайкнутое" (находка №1), чтобы пользователь без `MANAGE_EXTERNAL_STORAGE` не
получал молчаливый невидимый кэш.

Два low-риска в concurrency-core (узкое окно остановки) повреждения данных не
вызывают и UI не блокируют (suspend, не блокировка потока); их можно устранить
позже флагом `stopping`, закрывающим окно регистрации загрузчика детерминированно.
