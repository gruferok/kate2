# Контрольная проверка фиксов (control check)

## Сводка

- Всего проверок: 20.
- Подтверждено полностью (fixed_correctly): 19.
- Требуют внимания (partial/regression/new_bug/not_found): 1 (одна — partial).
- Самая важная оставшаяся проблема: FIX E (обложки) — при замене существующей обложки `saveCustomCover` удаляет старый файл ДО записи нового, поэтому сбой записи в Room оставляет строку, указывающую на уже удалённый старый путь (битый тайл каждый кадр).

## Требуют внимания

### FIX E (Low#16) — порядок/откат при установке кастомной обложки

- Файл: `C:\WORKS\kate2\app\src\main\java\com\katplus\app\data\repository\MusicRepositoryImpl.kt:887-907` (взаимодействует с `C:\WORKS\kate2\app\src\main\java\com\katplus\app\data\storage\ExternalStorageManager.kt:162-182`, особенно строка 171).
- Статус: partial.
- Обоснование: заявленный фикс присутствует и корректен в своих рамках. `setCustomCover` (887-907): сохраняет файл, затем в `try{}` делает `insertIfAbsent` + `setCustomCover(path)`; `catch` удаляет только что сохранённый файл через `esm.deleteCustomCover(trackId)` (904) и возвращает false. `clearCustomCover` (909-918): `trackDao.setCustomCover(trackId, null)` (914) ДО `esm.deleteCustomCover` (915) — порядок верный. ОДНАКО остаётся брешь из-за взаимодействия с FIX A: `saveCustomCover` удаляет ВСЕ прежние версии заранее (строка 171) ещё до записи нового файла. Если запись в DAO затем падает, а у трека РАНЕЕ была обложка, откат удаляет только новый файл (904) — старый уже стёрт — но UPDATE в Room не прошёл, и строка по-прежнему ссылается на удалённый СТАРЫЙ путь. Получается ровно тот режим отказа (битый тайл каждый кадр), который порядок операций и должен был исключить.
- Что сделать: в `saveCustomCover` отложить удаление прежних версий до ПОСЛЕ успешной записи нового файла и вернуть новый путь; в репозитории сначала выполнить `insertIfAbsent` + `setCustomCover(path)`, и только при успехе DAO вызвать отдельный `esm.pruneOldCoversExcept(trackId, newPath)`. Тогда сбой DAO оставит прежнюю обложку (файл + путь в Room) нетронутой. Альтернатива: захватить прежний `customCoverPath` до сохранения и при откате восстановить его в Room (либо вообще не удалять старое заранее, а чистить орфаны лениво).

## Подтверждённые (fixed_correctly)

Очередь (queue):
- FIX A (Critical#1) — `playTrack(targetIndex)` и все next/prev/jump передают точный индекс слота; `indexOfFirst` остался только как фолбэк для тапов вне очереди (Library/Liked), все вызовы проверены, off-by-one нет. (`MusicViewModel.kt:867-902, 858, 1057, 1090, 1752`)
- FIX B (High#7) — `_playQueueSlotIds` ведётся параллельно `_playQueue` в lockstep на всех операциях; `reorderQueue` восстанавливает указатель воспроизведения по slot id (не по track id); `QueuePanel` ключуется по slotIds. (`MusicViewModel.kt:705-789, 1525`; `MusicPlayerScreen.kt:59, 125, 300-303`)

Загрузки (downloads):
- FIX A (инвариант #9) — цикл очистки в `migrateHlsOnce` пропускает прогрессивные `.mp3` (guard `endsWith(".ts")/".m4a"` через `lowercase()` ДО `File()`/`delete()`); братские удаления только по расширениям .ts/.m4a. Косметика: лог на строке 607 всё ещё «v8» при guard `KEY_HLS_DONE_V9` — на поведение не влияет. (`StorageMigration.kt:617-639`)
- FIX B — `AppSettings.resumeDownloadsOnStartup` (по умолчанию true) гейтит авто-resume на cold-start (`DownloadManager.kt:150-153`) и network-restore (`177`); ранний return до запуска обработки.
- FIX C — `activeDownloader` поднят в `@Volatile`-поле, присваивается через `onCreated` до блокирующего `download()`, обнуляется в `finally`; `cancelAll()`/`dispose()` отменяют его. (`DownloadManager.kt:128, 460, 464, 295-296, 314-315, 529, 543`)
- FIX D — `resetStuckDownloading()` вызывается ДО `getPendingDownloads` внутри resume-ветки; порядок load-bearing, UPDATE идемпотентен, гонка с CacheJanitor безвредна. (`DownloadManager.kt:158-159`)
- FIX E — передача в `migrateOneTrack` обёрнута в `withContext(NonCancellable)`; защищает только пост-завершающий remux, пути отмены не задеты, дедлоков нет. (`DownloadManager.kt:694-704`)

Обложки (covers):
- FIX A (High#4) — версионированное имя `id-epochMs.jpg`, delete-old-first, префиксный glob по `safeId+"-"`; префикс id не даёт ложного совпадения. (`ExternalStorageManager.kt:136-189`)
- FIX B (High#5) — `setCustomCover`/`clearCustomCover` вызывают `applyCoverChangeLocally`, патчат `_currentTrack` и `_playQueue` без regen slotIds, обновляют артворк уведомления через runCatching. (`MusicViewModel.kt:1871-1979`)
- FIX C (Medium#10) — `enrichWithCustomCovers` накладывает кастомные пути на search/recs/friend, порядок сохранён; upsert сети не трогает `customCoverPath`. (`MusicRepositoryImpl.kt:938-952, 296, 317, 1102`)
- FIX D (Medium#9) — `setCustomCover` рано выходит с понятным сообщением при отсутствии разрешения; defense-in-depth в `saveCustomCover`. (`MusicViewModel.kt:1876-1879`)

Плейлисты (playlist):
- FIX A (High#6) — `resetForeignPlaylistFromVk` возвращает `Ok/EmptyFromVk/Failure`; деструктивный delete+insert только после guard на пустоту; VM показывает разные сообщения; кнопка reset вызывает `resetForeignPlaylist`. (`MusicRepositoryImpl.kt:619-647`; `MusicViewModel.kt:1897-1917`; `PlaylistScreen.kt:350`)
- FIX B (Low#17) — `refreshPlaylistTracks` неразрушающий: свои плейлисты сохраняют локальный порядок survivors / убирают удалённые в VK / добавляют новые; чужие — только append; пустой ответ возвращается рано. (`MusicRepositoryImpl.kt:556-617`)
- FIX C (Medium#11) — `addTrackToPlaylist` гейтит VK-вызов за `isOwn`, чужие получают локальный mirror, симметрично `removeTrackFromPlaylist`. (`MusicRepositoryImpl.kt:768-885`)
- FIX D (Medium#12) — `UserSession.userIdFlow` обновляется в `setTokens` и `clear`; VM экспонирует `currentUserIdFlow`; `PlaylistScreen` собирает его для `isForeign`. (`UserSession.kt:27-28, 70, 75`; `MusicViewModel.kt:1852`; `PlaylistScreen.kt:63, 325`)

Конкурентность (concurrency):
- `categoryLinkMutex` добавлен; `rebuildCategoryLinks` и `linkSingleTrackEverywhere` оборачивают тело в `withLock`, ранний возврат внутри rebuild — `return@withLock`; взаимной рекурсии под локом нет, дедлоков нет. (`StorageMigration.kt:62, 408-462, 419, 754-773`)

## Вывод

Батч в целом безопасен к выпуску. 19 из 20 фиксов подтверждены полностью, без регрессий, новых дефектов или дедлоков; ключевые инварианты (#7 `removeResource`, #9 «HLS-очистка не трогает прогрессивные .mp3») сохранены. Единственный остаток — FIX E (обложки), и это не блокер: дефект проявляется лишь в редком окне (сбой записи в Room именно при ЗАМЕНЕ уже существующей обложки) и оставляет максимум битый тайл одного трека, без потери аудио или повреждения очереди/БД. Рекомендуется доработать порядок в `saveCustomCover` (отложенное удаление старых версий + `pruneOldCoversExcept` только после успеха DAO) в следующем мелком патче, но релиз можно отгружать и без этого.
