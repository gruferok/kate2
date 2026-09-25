# Повторная проверка (вторая, состязательная)

## Вердикт

Найдено реальных багов/регрессий: 1 (потеря данных при очистке V9 в `migrateHlsOnce`).
Найдено рисков: 4 (один из них среднего уровня — деструктивный re-port HLS; три низкого).
Самый срочный пункт: `migrateHlsOnce` V9 удаляет легитимные прогрессивные загрузки `.m4a` из общего пула `_audio/`, после чего `reconcileCacheWithDisk` помечает трек как некэшированный — реальная потеря скачанного файла на КАЖДОМ устройстве, так как `KEY_HLS_DONE_V9` — новый флаг.
Все 10 целевых фиксов (download-loop blank-skip / immediate-FAIL, cover-rollback) подтверждены как корректные.

## Найденные проблемы

### Очистка V9 в migrateHlsOnce удаляет легитимные прогрессивные загрузки .m4a → потеря данных + повторное скачивание

**File:** app/src/main/java/com/katplus/app/data/storage/StorageMigration.kt:617-639
**Статус/Серьёзность:** bug / high

Подтверждено по коду. Единственный дискриминатор «это устаревший HLS-артефакт» в цикле очистки V9 — расширение файла: строка 627 `if (!lpLower.endsWith(".ts") && !lpLower.endsWith(".m4a")) continue`. Но прогрессивные (не-HLS) загрузки тоже пишутся как `<id>.m4a` в тот же самый пул: `DownloadManager.downloadProgressiveToExternal` строка 594 `val ext = if (url.contains(".m4a", ...)) "m4a" else "mp3"`, файл кладётся через `externalStorage.audioFile(trackId, ext)` (строка 595) в `audioPoolDir` (`ExternalStorageManager.kt:45,128-130`), а его абсолютный путь сохраняется в `localFilePath` через `markTrackCached`. Такая строка проходит все условия очистки: не `local:` (618), `localFilePath` не http/cache (620), оканчивается на `.m4a` (627), родитель == `audioPoolDir` (629). Цикл удаляет файл (630), удаляет оба соседних `.ts`/`.m4a` (634-635) и сбрасывает строку в `localFilePath = t.streamUrl` (636).

Дальше цикл повторного портирования (645-667) вызывает `portHlsTrack` на прогрессивном (не-m3u8) URL; `resolveMediaPlaylist` читает байты по ключу, не находит `#EXTM3U` (строка 1209) → возвращает null → `skipped`, оставляя `isCached=true` с http `localFilePath` и без файла на диске. Прогрессивные внешние загрузки пишутся OkHttp напрямую на диск и НЕ попадают в SimpleCache, поэтому резервной копии нет. Затем `reconcileCacheWithDisk` (запускается ПОСЛЕ в `App.onCreate`: строка 202 `migrateHlsOnce`, строка 218 `reconcileCacheWithDisk`) пробует `_audio/<id>.<ext>` (StorageMigration.kt:219-221), файла нет (удалён) и вызывает `markUncached` (226) → подлинная потеря данных. Так как `KEY_HLS_DONE_V9` — новый флаг (`prefs.getBoolean(KEY_HLS_DONE_V9, false)` на 602), это пройдёт на каждом существующем устройстве. Это ровно тот класс ошибки «треки скачиваются и пропадают» / нарушение инварианта #9, который V9 заявлен исправить для `.mp3`, но переоткрытый для прогрессивных `.m4a`. Inline-комментарий на 622-623 («Progressive downloads land as .mp3») фактически неверен — прогрессивные могут быть и `.m4a`.

**Фикс:** Отличать HLS-артефакты от прогрессивных `.m4a` до удаления. Минимально корректно — ограничить очистку строками, чей streamUrl реально содержит `.m3u8` (добавить gate `t.streamUrl?.contains(".m3u8", true) == true` перед удалением), как уже сделано для порта в `migrateOneTrack:717`. Это оставляет прогрессивные `.m4a` нетронутыми.

### Повторный порт V9 может навсегда раскэшировать корректно портированные HLS-треки при несовпадении ключа кэша/манифеста

**File:** app/src/main/java/com/katplus/app/data/storage/StorageMigration.kt:636-667
**Статус/Серьёзность:** risk / medium

Подтверждено по коду. Очистка V9 безусловно удаляет каждый корректно портированный HLS `.m4a`/`.ts` файл и сбрасывает строку в `localFilePath = t.streamUrl`, затем пытается `portHlsTrack(t.id, t.streamUrl, cache)`. `portHlsTrack` → `resolveMediaPlaylist` → `readCacheKeyBytes(cache, url)` ищет манифест в SimpleCache строго по сохранённой строке streamUrl: строка 1283 `cache.getCachedSpans(key)` — точное совпадение ключа. VK переподписывает HLS-манифесты при каждом `getStreamUrl` (~30 мин жизни, см. CLAUDE.md), а поле streamUrl в Room перезаписывается `upsertFromNetwork`/обновлением метаданных, поэтому сохранённый streamUrl часто НЕ совпадает со строкой URL-манифеста, под которой трек изначально кэшировался. При несовпадении манифест не находится → `resolveMediaPlaylist` возвращает null (строка 1207) ДО любой попытки fetchSegmentBytes → `portHlsTrack` возвращает null → только что удалённый файл потерян, строка остаётся `isCached=true` с http URL без файла на диске. Сетевой fallback `fetchSegmentBytes` не помогает — `resolveMediaPlaylist` падает раньше любого fetch сегментов, а подписанные сегментные URL всё равно протухли (404). Затем `reconcileCacheWithDisk` пометит трек некэшированным. Полностью рабочий офлайн-HLS-трек может быть разрушен повторным прогоном V9. В лучшем случае (манифест+сегменты ещё в кэше под совпадающим ключом) переписывается идентичный `.m4a` — бесполезная нагрузка. Re-port частично задуман (повторный remux для исправления прежнего бага), но безусловное удаление-до-проверки делает его деструктивным при любом провале re-port.

**Фикс:** Не удалять файл на диске до того, как re-port создал новый валидный файл. Портировать во временный/соседний путь и только при успехе подменять и удалять старый артефакт; при провале оставлять исходный `.m4a`/`.ts` (он ещё проигрывается). Либо полностью пропускать очистку для строк, чей файл существует и играет, и портировать только строки без пригодного файла на диске.

### Устаревшая (не пустая) строка заблокированного трека прокручивает FAILED→QUEUED→FAILED при каждом явном повторном кэшировании (ограничено, не бесконечно)

**File:** app/src/main/java/com/katplus/app/data/cache/DownloadManager.kt:192
**Статус/Серьёзность:** risk / low

Подтверждено по коду. Когда Room-библиотека ещё не обновлена, но VK только что начал блокировать трек, строка хранит устаревший http streamUrl. blank-skip в `enqueueTrack` проходит (url непустой http, строка 222). Условие на 192 `existing != null && existing.status != FAILED` означает, что ранее упавшая (FAILED) строка ПЕРЕВСТАВЛЯЕТСЯ как QUEUED: `insert` использует `OnConflictStrategy.REPLACE` (`DownloadQueueDao.kt:20`), что пересоздаёт строку с retryCount=0. `processOne` получает свежий url → для заблокированного трека VK отдаёт `url=""` (`VkAudioItem.url` непустая строка → `getStreamUrl` возвращает "", не бросает) → `TrackUnavailableException` (DownloadManager.kt:450-451) → `handleFailure` ставит FAILED немедленно (729-739). В рамках одного прогона `processQueue` это один фейл (`getPendingDownloads` выбирает только QUEUED: `DownloadQueueDao.kt:40`), бесконечного цикла нет. Но каждый явный тап «кэшировать всё» (`cacheEverything`/`cacheLibrary`/`cachePlaylists` в MusicViewModel:1298/1219/1339) перевставит+перевалит её ещё раз, пока обновление библиотеки не запишет streamUrl="" в Room. Ограничено действием пользователя (нет таймера, перезапускающего `cacheEverything`; `autoQueueIncompleteOnce` одноразовый, вызывается раз в init на 137) — это мелкая неэффективность, а не churn-баг. Приемлемо, но стоит отметить, что фикс полагается на то, что Room-строка в итоге получит streamUrl="" через swipe-refresh.

**Фикс:** Опциональное упрочнение: в `enqueueTrack` при `existing.status == FAILED` и errorMessage «недоступен» оставлять строку FAILED, если входящий `track.streamUrl` не отличается от сохранённого. Или в `processOne` при `TrackUnavailableException` также записывать streamUrl="" обратно в строку tracks, чтобы следующий enqueue blank-skip сработал без полного обновления библиотеки.

### local: треки не короткозамыкают getStreamUrl; local-строка с удалённым файлом один раз дёрнет VK API перед немедленным FAIL

**File:** app/src/main/java/com/katplus/app/data/repository/MusicRepositoryImpl.kt:328
**Статус/Серьёзность:** risk / low

Подтверждено по коду. `getStreamUrl` (328-336) НЕ имеет раннего возврата для id, начинающихся с `local:` — он сразу вызывает `performNativeRequest("audio.getById", ...)`. `enqueueTrack` также не имеет `local:`-guard (его имеет только `toggleCache`, MusicViewModel:1196). Обычные локальные треки отфильтровываются раньше проверкой `isCached + onDisk` (DownloadManager.kt:197-214), но если `local:`-строка имеет `isCached=true`, а файл удалён извне, проверка onDisk не проходит, `streamUrl="file://..."` проходит blank-skip, строка ставится в QUEUED. `processOne` вызывает `getStreamUrl("local:uuid")` → `audio.getById` с `local:`-параметром в `audios` → бросает → fallback на `queueEntry.url="file://..."` (441) → не http → `TrackUnavailableException` (450) → немедленный FAIL. Ограничено (один фейл, нет цикла) и никогда не портит VK-состояние, но один лишний вызов `audio.getById` для local-id всё же происходит, слегка нарушая инвариант «local: короткозамыкает VK API» на этом пути.

**Фикс:** Добавить ранний guard в `getStreamUrl` (и/или `enqueueTrack`) для id, начинающихся с `local:`, возвращающий сохранённый `file://` streamUrl / короткозамыкающий, чтобы local-id никогда не достигали `audio.getById`.

### Мёртвый DownloadWorker — латентный второй загрузчик, который неправильно обработал бы недоступные треки, если бы был подключён

**File:** app/src/main/java/com/katplus/app/worker/DownloadWorker.kt:27
**Статус/Серьёзность:** risk / low

Подтверждено по коду. `DownloadWorker.doWork` итерирует `getAllDownloads`, обрабатывает QUEUED-строки по УСТАРЕВШЕМУ `download.url` (строка 37, без обновления через `getStreamUrl`) и при любом провале ставит FAILED (55) без обработки `TrackUnavailableException`, без обновления url и без backoff. Пишет в `getExternalFilesDir(null)` как `<trackId>.mp3` (43-44) — не в SimpleCache/EMO-раскладку, которую ожидает остальное приложение. В настоящий момент он нигде не планируется — grep по `WorkManager.enqueue`/`*WorkRequest`/`DownloadWorker` находит ноль ссылок на постановку в очередь, поэтому сегодня он не запускается и не может крутить/воскрешать строки. Но это параллельный путь, обходящий весь фикс `DownloadManager`; если будущее изменение его подключит, заблокированные треки будут ретраиться по мёртвым url, расходясь с инвариантами очереди.

**Фикс:** Удалить `DownloadWorker.kt` (он дублирует `DownloadManager` с худшей логикой) или, если оставлять, маршрутизировать через `DownloadManager.processOne`, чтобы обработка недоступных треков и обновление url были общими.

## Подтверждено (целевые фиксы прошли проверку)

- enqueueTrack blank-skip корректно останавливает типовой цикл по недоступным трекам (DownloadManager.kt:222).
- processOne TrackUnavailableException + handleFailure немедленный FAIL корректен и ограничен (DownloadManager.kt:450, 729-739).
- getStreamUrl возвращает пустую строку (не исключение) для заблокированных треков — VK отдаёт `url=""`, поле `VkAudioItem.url` непустое, `?: throw` не срабатывает (MusicRepositoryImpl.kt:328-336, VkAudioItem 1001).
- Local и HLS треки не отбрасываются и не мис-фейлятся blank-skip'ом (DownloadManager.kt:197-216).
- REPLACE-rollback при провале DAO-записи оставляет старую обложку + путь в Room нетронутыми (MusicRepositoryImpl.kt:887-911).
- pruneOldCoversExcept по имени не может удалить новый файл на set-пути (ExternalStorageManager.kt:188-193).
- customCoverFiles префикс-glob с разделителем `-` надёжно различает id-префиксы (ExternalStorageManager.kt:147-152).
- applyCoverChangeLocally выполняется строго после завершения записи репозитория и только при успехе (MusicViewModel.kt:1880-1888).
- Отсутствие явного Coil cacheKey не ломает инвалидацию по пути — каждый save даёт новое имя с таймстампом (ExternalStorageManager.kt:171).
- clearCustomCover обновляет Room до удаления файла (нет окна «битой плитки») (MusicRepositoryImpl.kt:914-923).

## Вывод

Исправлять до выпуска. Целевые фиксы (download-loop и cover-rollback) корректны и подтверждены, но партия внесла новый high-баг: очистка V9 в `migrateHlsOnce` различает артефакты только по расширению `.m4a`, тогда как прогрессивные внешние загрузки тоже сохраняются как `.m4a` в общем пуле `_audio/`. В связке с последующим `reconcileCacheWithDisk` это удаляет легитимные скачанные файлы и помечает их некэшированными на каждом устройстве (флаг `KEY_HLS_DONE_V9` новый) — ровно тот класс «скачалось и пропало» / нарушения инварианта #9, который V9 заявлен закрывать. Минимальный фикс — гейтить очистку на `streamUrl.contains(".m3u8")` (как в `migrateOneTrack:717`) и не удалять файл до успешного re-port (риск среднего уровня про деструктивный re-port). Без этого выпускать нельзя.
