# Финальная контрольная проверка (полный многоагентный свип)

## Вердикт

**Багов и регрессий не найдено.** 3 проверяющих агента (migration-chain,
downloads-queue, covers-playlists) отработали по фактическому коду всего диффа
сессии, включая два последних фикса (обратный диск-скан в
`reconcileCacheWithDisk` и bump `validate_v2_done`).

- **bug / regression: 0**
- **confirmed_ok: 24**
- **risk: 2** (оба low; один исправлен, второй — by-design, не потеря данных)

Примечание: агент-синтезатор отчёта дважды упал на временный rate-limit
сервера (не лимит аккаунта) — структурированные результаты от проверяющих
агентов при этом получены полностью; этот файл написан по ним вручную.

## Найденные риски

### R1 (low) — исправлено. Неатомарный copyTo-fallback мог оставить частичный .mp3

**File:** `app/src/main/java/com/katplus/app/data/cache/DownloadManager.kt`
(`downloadProgressiveToExternal`)

`downloadProgressiveToExternal` пишет в `<id>.<ext>.part`, затем атомарно
переименовывает в финал. Но прежний fallback `tmp.copyTo(dest, overwrite=true)`
при сбое `renameTo` подрывал атомарность: kill процесса посреди `copyTo`
оставил бы частичный файл под ФИНАЛЬНЫМ именем, который выглядит завершённым
(byte-check ловит только <10КБ).

**Фикс:** fallback заменён на `throw IOException` — финальный файл никогда не
пишется частично. `.part` остаётся, загрузка повторяется. `tmp` и `dest` лежат
в одной директории `_audio/`, поэтому `renameTo` — атомарная same-filesystem
операция и практически всегда успешна; throw-ветка почти недостижима.

### R2 (low) — by-design, оставлено. Обновление своего плейлиста чистит orphan junction-строки

**File:** `app/src/main/java/com/katplus/app/data/repository/MusicRepositoryImpl.kt`
(`refreshPlaylistTracks`, own-ветка)

`existing` строится из `getTracksForPlaylistSync` (INNER JOIN с `tracks`),
поэтому junction-строка без метаданных трека в него не попадает. Для СВОИХ
плейлистов VK авторитетен по составу: трек, который VK всё ещё возвращает,
переедобавляется через `appended` (он в `vkIds`); удаляются только настоящие
orphan'ы (нет ни метаданных, ни в ответе VK). Реальный трек не теряется —
в худшем случае трек с транзиентно-отсутствующими метаданными переедет в конец
плейлиста. Это корректное поведение «VK — источник истины», а не дефект.

## Подтверждено (24 пункта, по областям)

### Миграция / хранилище
- Обратный диск-скан в `reconcileCacheWithDisk`: восстанавливает `isCached`
  только для существующих строк с реальным непустым файлом аудио-расширения;
  исключает `.part`; пропускает не-VK-id (local: и мусор); не воскрешает
  phantom (нет файла) и удалённые (getTrackById=null) строки.
- pass 1 (row→file) и pass 2 (file→row) согласованы: один список расширений,
  одинаковый id↔filename маппинг — строка не «прыгает» cached/uncached.
- `validate_v2_done` — только UPDATE (markUncached), файлов/строк не удаляет;
  срабатывает лишь для реально нулевых треков; forward-scan восстановит файловые.
- `migrateHlsOnce` и `migrateOneTrack`: дисковая проба перед `portHlsTrack` —
  живой файл не усекается; прогрессивные файлы не трогаются (инвариант #9).
- `deleteUrlIdRows` + junction `removeUrlIdRows`: только http-id, реальные
  `<owner>_<audio>` треки не исчезают (историческая причина устранена).
- `categoryLinkMutex` не реентрантен — нет двойного захвата на одной корутине.

### Загрузки / очередь
- Недоступные треки: blank-skip + local:-skip в `enqueueTrack`,
  `TrackUnavailableException`→немедленный FAIL + `clearStreamUrl`,
  FAILED не воскрешается (`getPendingDownloads` берёт только QUEUED) — цикла нет.
- `cancelAll`/`dispose` отменяют активный Media3 Downloader (`@Volatile`).
- init-resume под `resumeDownloadsOnStartup`; `resetStuckDownloading` сам.
- `getStreamUrl` local-guard: file:// путь, без `audio.getById`.
- Queue slot-id: каждая мутация `_playQueue` парна с `_playQueueSlotIds`;
  `QueuePanel` ключуется по slot-id; reorder восстанавливает указатель по slot-id.
- `playTrack(targetIndex)`: дубликаты в очереди не схлопываются на первый.

### Обложки / плейлисты / Room
- Обложка: версионированное имя, prune старых только после успеха DAO, откат
  удаляет только новый файл; clear обновляет Room до удаления файла.
- `enrichWithCustomCovers`: порядок сохранён, IN(:ids) под лимитом + try/catch.
- Плейлисты: неразрушающий refresh (свои — мердж порядка, чужие — append-only),
  транзакционный `replaceTracksForPlaylist`, reset → Ok/Empty/Failure.
- Room v10→v11 аддитивен; деструктивного fallback для v6+ нет; новые DAO-запросы
  корректны по колонкам.

## Вывод

Готово к выпуску. Полный многоагентный свис не нашёл ни одного бага или
регрессии; единственный исправимый риск (частичный `.mp3` при сбое rename)
закрыт, второй — корректное by-design поведение. Все 23+ фикса сессии и
два последних hardening-изменения подтверждены прямым чтением исходников.
