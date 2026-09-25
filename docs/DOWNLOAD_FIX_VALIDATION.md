# Валидация фиксов загрузки (S1 / S2 / S3)

Прим.: финальный синтез-агент дважды упал на ВРЕМЕННОМ серверном rate-limit
(не наш лимит). Первый прогон валидации успел отработать (вердикт:
0 багов/регрессий, 22 correct, 2 risk). Эта валидация доведена прямым
ревью кода (file:line указаны), а 2 risk разобраны и один из них уже закрыт.

## Вердикт

**Все 4 фикса подтверждены. Багов и регрессий нет.** Из двух риск-замечаний
одно (mass-uncache в `repairCorruptionOnce`) ЗАКРЫТО в этом же изменении,
второе — низкое и не блокирующее.

---

## Подтверждено

### S1 — очередь возобновляется и переживает backoff
- `DownloadQueueDao.getNextQueuedAttemptAt(nowMs)` — `SELECT MIN(nextAttemptAt)
  WHERE status='QUEUED' AND nextAttemptAt IS NOT NULL AND nextAttemptAt > :nowMs`.
  Корректно: возвращает null, когда будущих ретраев нет. (`DownloadQueueDao.kt`)
- `processQueue`: на пустом `getPendingDownloads(now)` больше НЕ `break`, а берёт
  `getNextQueuedAttemptAt`; если есть — `delay((soonest-now).coerceIn(1000,60000))`
  и `continue`; `break` только когда будущих QUEUED-строк нет. Нет busy-spin
  (нижняя граница 1000мс), `delay` отменяем (`cancelAll` рвёт `processorJob`),
  по истечении backoff строка снова попадает в `getPendingDownloads` и качается.
  (`DownloadManager.kt` processQueue)
- `init`: возобновляет при `countByStatus(QUEUED) > 0` (а не «готовых сейчас»),
  по-прежнему за `resumeDownloadsOnStartup` и после `resetStuckDownloading`.
  Мультиплейлистовая очередь в backoff теперь возобновляется на след. сессии.

### S2 — разделение кнопок
- `MusicViewModel.resumeDownloads()`: `pendingQueueCount()`; при `<=0` —
  «Очередь загрузки пуста» и выход; иначе `startProcessing()` + хинт. Ничего НЕ
  добавляет в очередь. (`MusicViewModel.kt`)
- `DownloadManager.pendingQueueCount()` = `countByStatus(QUEUED)`.
- Library-шапка: отдельная кнопка (`LibraryAddCheck`) → `cacheLibrary()`
  («Скачать мою музыку»); `CacheActionButton` с `idleIcon=PlayArrow`,
  `onCacheAll=resumeDownloads`, `onCancel=cancelDownloads`. Resume НЕ чистит
  очередь; во время загрузки кнопка = отмена. Дефолты `idleIcon/idleDescription`
  не ломают вызовы на Playlist/Liked. (`LibraryScreen.kt`)

### S3 — треки больше не пропадают
- **S3-A**: `reconcileCacheWithDisk` перед `markUncached` пропускает строки с
  `localFilePath` http/cache:// (байты в SimpleCache, проба диска их не видит) —
  зеркало `CacheJanitor`. Валидный HLS-трек больше НЕ раскэшивается каждый старт.
  Реальный файловый трек с пропавшим файлом всё ещё корректно `markUncached`.
  Forward-scan (pass 2) не конфликтует. (`StorageMigration.kt` reconcileCacheWithDisk)
- **S3-B**: `migrateOneTrack` на `portHlsTrack==null` больше НЕ делает
  `markUncached` — логирует и выходит, оставляя `isCached=true`. Свежескачанный
  HLS с не-сброшенными сегментами не сбрасывается; играет онлайн и переедет в
  `_audio/` при следующем проигрывании/кэшировании. Прогрессив early-return'ит
  выше. (`StorageMigration.kt` migrateOneTrack)

---

## Риски

### R1 — ЗАКРЫТО: `repairCorruptionOnce` массово раскэшивал HLS на upgrade
`repairCorruptionOnce` звал `resetPhantomCacheFlags()`
(`UPDATE tracks SET isCached=0 WHERE isCached=1 AND localFilePath LIKE 'http%'`),
который раскэшивал ВСЕ http-строки — включая валидные HLS (байты в SimpleCache).
One-shot (`KEY_REPAIR_V1_DONE`), но на свежем обновлении со старой версии это
разовое массовое «все треки пропали и надо перекачивать» — та же причина, что
S3-A. **Исправлено**: вызов `resetPhantomCacheFlags()` удалён; junction-чистка
(`deleteUrlIdRows` + три `removeUrlIdRows`) оставлена. Phantom-проигрывание «2
сек» не воспроизводится — `playTrack` всегда резолвит свежий stream URL, а не
устаревший сохранённый. (`StorageMigration.kt` repairCorruptionOnce)

### R2 — низкий, не блокирующий: уже-повреждённые устройства
Если устройство уже прогнало старую `repairCorruptionOnce` (флаг выставлен) и
раскэшировало HLS-треки, мои фиксы не восстановят их ретроактивно (репар не
перезапускается, а forward-scan тянет только треки с файлом в `_audio/`).
Такие треки придётся один раз перекачать; ПОСЛЕ этого они больше не теряются.
Версионный heal-restore для HLS не делаем — он бы вернул фантом-риск. Это
разовая неэффективность на уже-затронутых устройствах, не потеря данных и не
блокер.

---

## Вывод

Готово к выпуску. Четыре целевых фикса корректны и без регрессий; дополнительно
закрыт upgrade-путь массового раскэширования HLS (`resetPhantomCacheFlags`). Все
известные пути, ошибочно снимавшие `isCached` с валидных HLS-треков
(reconcile, migrateOneTrack, repairCorruptionOnce), устранены; остаётся только
разовая перекачка на уже-повреждённых устройствах.
