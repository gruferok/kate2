# 01 — Архитектура EMO v2

Дата: 2026-09-12. См. `README.md` для контекста и решений.

## 1. Цели архитектуры

- Один код для Android и ПК везде, где это не упирается в платформу.
- Много источников музыки под одним интерфейсом, без специальных ветвлений в UI.
- Аудио-DSP (гейн, EQ, crossfade, лимитер, анализ) — чистый Kotlin над
  `FloatArray`, без зависимости от Media3, чтобы работать и на ПК.
- Все тяжёлые вещи (загрузка, анализ, синхронизация) — вне UI-потока и вне
  ViewModel, с персистентными очередями, переживающими перезапуск.

## 2. Структура репозитория (Gradle-модули)

```
emo2/
├── core/
│   ├── model/         KMP  Track, Playlist, SourceRef, MediaVariant, Peer, ... (чистые data-классы)
│   ├── db/            KMP  Room 2.7 (KMP): сущности, DAO, миграции, драйвер BundledSQLite
│   ├── sources/       KMP  интерфейс MediaSource + реализации (vk, youtube, yandex, soundcloud, spotify, local)
│   ├── extractors/    KMP  обёртки над NewPipeExtractor, Innertube-клиент, подписи Яндекса; версия + контрактные тесты
│   ├── download/      KMP  очередь загрузок, докачка по Range, пост-обработка (мукс, теги, анализ)
│   ├── audio-dsp/     KMP  Gain, Fade, BiquadEq, TruePeakLimiter, LoudnessMeter (R128), CrossfadeAnalyzer, Resampler
│   ├── audio-engine/  KMP  интерфейсы PlaybackEngine / Lane / AudioOutput / Decoder + общий Mixer (используется ПК, опционально Android)
│   ├── sync/          KMP  протокол пиринга: сообщения, синхронизация часов, машина состояний комнаты, TLS-пиннинг
│   ├── reco/          KMP  признаки, логистическая регрессия, калибровка, объяснения
│   ├── storage/       KMP  именованная раскладка, безопасные имена, ссылки; платформенные примитивы через expect/actual
│   └── remote/        KMP  GDrive remote-config, отчёты, правила экстракторов (перенос из v1)
├── platform/
│   ├── android/       Media3-адаптеры (AudioProcessor-цепочка, ExoPlayer-декодер для engine), AudioTrack-выход, NSD, BLE/RFCOMM, SAF, WebView для PO-token, MediaCodec-декодер для анализа
│   └── desktop/       ffmpeg-подпроцесс (декод), javax.sound-выход, JmDNS, VLCJ (видео), WatchService (папки), JS-рантайм для PO-token или yt-dlp-резерв
├── ui/
│   └── shared/        Compose Multiplatform: экраны, компоненты, тема (перенос v1 с адаптацией)
├── app/
│   ├── android/       MainActivity, MediaSessionService, уведомление, Auto/BT, WorkManager, Koin-старт
│   └── desktop/       окно, трей, горячие клавиши, jpackage-конфиг, Koin-старт
└── tools/
    └── extractor-ci/  ежедневные прогоны контрактных тестов экстракторов (GitHub Actions cron)
```

Правило зависимостей: `app → ui, platform, core`; `platform → core`;
`ui → core/model, core/*` через интерфейсы; `core/*` никогда не зависит от
`platform` и `ui`. Внутри `core` — `model ← db ← sources ← download`,
`audio-dsp ← audio-engine`, `sync` зависит только от `model` и `db`.

### 2.1 Путь от кода v1 к этой структуре

Форк — копия текущего репозитория в отдельной папке, в которой любые
изменения допустимы. Код v1 — основа, поэтому переход идёт снаружи внутрь,
без остановки работающего приложения:

1. Форк собирается как есть под новым applicationId (фаза 0).
2. Выносятся `core/model` (data-классы из `data/remote/model`, сущности) и
   `core/db` (Room KMP) — `app/` начинает зависеть от них; Room-миграция на
   префиксные id.
3. `MusicRepositoryImpl` оборачивается в `VkMediaSource`; появляются
   `core/sources` и `core/download` (перенос `DownloadManager`,
   `StorageMigration.portHlsTrack`, `Mp3Transcoder`).
4. `MusicViewModel` делится на сторы последним шагом фазы 1 (см.
   `08-roadmap.md` §2), сторы переезжают в `core`/`ui/shared` вместе с
   экранами (Compose-код почти не меняется).
5. Hilt остаётся в `app/android` и провайдит Koin-модули как зависимости,
   пока в `app/android` не останется только платформенное; тогда Hilt
   удаляется.
6. `app/desktop` подключается к тем же `core`/`ui/shared` в фазе 5.

Каждый шаг заканчивается рабочей сборкой на телефоне. Ничего не
переписывается «параллельно, а потом переключим».

## 3. Стек

| Слой | Выбор | Замечание |
|---|---|---|
| Язык | Kotlin 2.x | |
| UI | Compose Multiplatform (Android + Desktop JVM) | Material 3; тема v1 переносится (`STYLE_GUIDE.md`) |
| DI | Koin для общих модулей; Hilt остаётся в `app/android` до конца миграции | Hilt не мультиплатформенный; замена идёт модуль за модулем, а не разом |
| БД | Room 2.7+ KMP, BundledSQLiteDriver | Одна схема, одни миграции, оба таргета |
| Сеть | Ktor 3 client (OkHttp-движок на Android, CIO/Java на ПК) | NativeVkClient v1 → Ktor-плагин с подписью |
| Сериализация | kotlinx.serialization (JSON для API, CBOR для протокола пиринга) | |
| Изображения | Coil 3 (KMP) | Ключи кэша по идентичности, как в v1 (`CoverCacheKey`) |
| Плеер Android | Media3 1.5+ (ExoPlayer, MediaSession) | Обновление с 1.2.1; нужно для `PreloadMediaSource` и исправлений AudioSink |
| Плеер ПК | ffmpeg (декод) + собственный микшер + javax.sound; VLCJ для видео | см. `05-desktop.md` |
| Инференс | ONNX Runtime (Android AAR, JVM JAR) | одна модель, оба таргета |
| Логи | перенос `AppLogger`/`RemoteLogShipper` из v1 в `core/remote` | |
| Тесты | kotlin.test + JUnit5 на JVM; контрактные тесты экстракторов по cron | DSP тестируется синтетическими сигналами |

## 4. Модель данных

### 4.1 Идентификаторы

Глобальный id трека — строка `<source>:<native-id>`:

| Источник | Формат | Пример |
|---|---|---|
| VK | `vk:<owner>_<audio>` (owner может быть отрицательным) | `vk:-2001234_456` |
| YouTube / YouTube Music | `yt:<videoId>` (11 символов) | `yt:dQw4w9WgXcQ` |
| Spotify | `sp:<base62 id>` | `sp:4uLU6hMCjMI75M1A2tKUQC` |
| Яндекс Музыка | `ya:<trackId>` (число; альбом хранится отдельно) | `ya:12345678` |
| SoundCloud | `sc:<numericId>` | `sc:987654321` |
| Локальный файл | `local:<uuid>` | как в v1 |

Правила:
- Валидный id всегда матчит `^(vk|yt|sp|ya|sc|local):[A-Za-z0-9_\-]+$`. Это
  заменяет инвариант v1 №4 («только VK-формат»). Всё, что не матчит — мусор,
  чистится роутином починки.
- Локальные и «чужие» источники не вызывают API других источников. Инвариант v1
  №3 обобщается: операции «лайк / добавить в плейлист / удалить» выполняются
  адаптером того источника, которому принадлежит трек; для `local:` —
  только Room. Плейлист EMO может содержать треки любых источников; зеркалирование
  в источник (VK `audio.add_to_playlist`, YT Music `playlist/edit`, Яндекс
  `playlists/change`) — отдельная сущность `MirroredPlaylist` (см. 4.3).
- Один и тот же музыкальный трек, доступный в нескольких источниках, — это
  разные `Track` с общим `recordingKey` (см. 4.4). Для UI это «один трек с
  несколькими источниками».
- Миграция: `MIGRATION_10_11` в одной транзакции переписывает `tracks.id`
  (`<owner>_<audio>` → `vk:<owner>_<audio>`) и все junction-таблицы
  (`library_tracks`, `liked_tracks`, `playlist_tracks`, `download_queue`,
  `track_eq_overrides`); `local:` не трогает; всё, что не матчит ни один
  формат, удаляется с записью в лог (тот же мусор, что чистил
  `repairCorruptionOnce`).

### 4.2 Таблицы (схема продолжает v1)

Схема не строится с нуля: v2 стартует с Room v10 из v1 и добавляет таблицы и
колонки аддитивно (инвариант v1 №6). Ниже — целевой состав, не DDL. Все
таблицы получают `updated_at` (epoch ms) и, где нужна синхронизация между
устройствами, `deleted_at` (tombstone).

**tracks** — `id`, `source`, `title`, `artist`, `album`, `album_id`, `track_no`,
`disc_no`, `duration_ms`, `year`, `genre`, `isrc`, `recording_key`,
`cover_url`, `cover_local_path`, `explicit`, `has_video`, `pinned_variant_id`,
`version_status`, `version_checked_at` (защита от подмены,
`09-federated-library.md` §5), `source_meta` (JSON:
всё специфичное для источника — owner_id, access_key, channelId, …),
`added_at`, `updated_at`.

**media_variants** — одна строка на каждый вариант байтов трека:
`track_id`, `kind` (`audio` | `video` | `muxed`), `codec` (`aac`, `opus`,
`mp3`, `flac`, `h264`, `vp9`, `av1`), `container` (`m4a`, `webm`, `mp3`,
`mp4`, `mkv`), `bitrate_kbps`, `sample_rate`, `height` (для видео), `fps`,
`source_ref` (itag / codec-строка источника), `state` (`available` |
`queued` | `downloading` | `on_disk` | `failed`), `file_path`,
`size_bytes`, `sha256`, `downloaded_at`, `is_reference`, `fingerprint_blob`,
`fingerprint_algo`, `explicit` (эталон версии, `09-federated-library.md`
§5.3). Именно тут живёт «качество».
«Трек скачан» = существует хотя бы одна `audio`- или `muxed`-строка в
`on_disk` с реальным валидным файлом (правило «честного флага» из v1 остаётся).

**track_analysis** — результат аналитического прохода (см. `03-audio-engine.md`
§6): `track_id`, `variant_id`, `loudness_lufs`, `loudness_range_lu`,
`true_peak_dbtp`, `lead_in_ms`, `tail_start_ms`, `end_ms`, `ends_cold`,
`tempo_bpm`, `energy`, `spectral_centroid`, `waveform_blob` (256 точек RMS для
UI), `analyzed_at`, `analyzer_version`, `device_id` (где посчитано).

**track_embeddings** — `track_id`, `model_id`, `dim`, `vector_blob`
(float16), `computed_at`. Отдельно от анализа, потому что модели меняются.

**listen_events** — append-only журнал для рекомендателя:
`id`, `track_id`, `started_at`, `ended_at`, `played_ms`, `duration_ms`,
`completed`, `skipped`, `skip_at_ms`, `context` (`library`, `playlist:<id>`,
`search`, `radio`, `peer`), `device_id`, `output_route` (`speaker`, `wired`,
`bt:<name>`), `hour_of_day`, `day_of_week`.

**taste_model** — `model_version`, `weights_blob`, `feature_stats_blob`,
`calibration_blob`, `trained_at`, `n_positive`, `n_negative`, `holdout_auc`.

**library_tracks**, **liked_tracks**, **playlists**, **playlist_tracks** —
как в v1, но `track_id` — глобальный, и у `playlists` есть `source`
(`emo` для собственных, иначе — источник) плюс `mirror_state`.

**mirrored_playlists** — связь собственного плейлиста EMO с плейлистом в
источнике: `playlist_id`, `source`, `remote_id`, `last_pushed_at`,
`conflict_policy`.

**source_accounts** — `source`, `account_label`, `auth_blob` (шифруется
платформенным keystore), `capabilities_json`, `last_ok_at`, `last_error`.

**download_queue** — `track_id`, `variant_spec_json` (что хотим: kind, max
bitrate, max height, предпочтительный кодек), `priority`, `attempts`,
`next_attempt_at`, `state`, `error`. Переносится логика v1
(retry + backoff, автозапуск при старте).

**peers** — `device_id`, `name`, `platform`, `cert_fingerprint`, `paired_at`,
`last_seen_at`, `last_addr`, `capabilities_json`.

**sync_state** — курсоры последней синхронизации с каждым пиром по таблицам.

**track_locations**, **copy_policies**, **search_cache**, **version_events** —
общая база, распределённое хранение, общий поиск и защита от подмены; состав
в `09-federated-library.md` §7.

**label_events** — явная разметка пользователя для рекомендателя
(`06-recommender.md` §3.2).

**compute_jobs** — очередь заданий вычислительного контейнера
(`05-desktop.md` §10).

**eq_profiles**, **track_eq_overrides**, **search_history**, **settings_kv** —
перенос из v1.

### 4.3 Плейлисты и источники

Плейлист EMO — собственная сущность, живёт в Room, может смешивать источники.
Плейлист источника (VK/YT Music/Яндекс) при импорте становится плейлистом EMO
с `source=<src>` и связью в `mirrored_playlists`. Изменения:

- Локальные правки применяются к Room сразу.
- Если плейлист зеркалится и адаптер источника умеет писать, изменение ставится
  в `pending_playlist_ops` (перенос из v1) и уходит в источник с повтором.
- Треки чужого источника в зеркалимом плейлисте не отправляются в источник
  (VK не примет `yt:`), а помечаются в UI значком «только локально».

### 4.4 Один трек — несколько источников

`recording_key` вычисляется каскадом: ISRC (если известен) → нормализованная
пара `artist|title` + `duration ± 3 c` → (позже) акустический отпечаток
(Chromaprint). Два `Track` с одинаковым ключом группируются в UI как один с
переключателем источника; воспроизведение выбирает вариант по правилу:
скачанный → источник с активной сессией и лучшим качеством → остальные.
Это же используется движком сопоставления Spotify (см. `02-sources.md` §4).

## 5. Хранилище

### 5.1 Раскладка

Расширение именованной раскладки v1 (`docs/superpowers/specs/2026-06-30-named-storage-layout-design.md`):

```
/sdcard/EMO/                         (Android)      %USERPROFILE%\Music\EMO\  (ПК)
├── Моя музыка/                      реальные аудиофайлы, «дом» для большинства треков
├── Лайки/                           ссылки (symlink / hard-link с меткой) на дом
├── Плейлисты/<Название>/            ссылки
├── Видео/                           муксованные клипы: "Artist - Title [1080p].mp4|webm"
├── Импорт/                          локальные файлы, положенные пользователем (ПК: наблюдаемая папка)
└── .emo/                            служебное, скрыто
    ├── streams/<trackId>/           раздельные потоки YouTube (audio.webm, video.webm) + manifest.json
    ├── covers/                      обложки (кэш Coil по ключам идентичности)
    ├── analysis/                    большие артефакты анализа (полный waveform), если не в БД
    └── export/                      резервные копии БД и JSON-выгрузки
```

Имя файла = `<artist> - <title>` с санитизацией (перенос из
`ExternalStorageManager`), суффикс `[<качество>]` только для видео и для
второго аудиоварианта того же трека (`[320k]`).

### 5.2 Кэш потокового воспроизведения vs явные загрузки

В v1 всё шло через один `SimpleCache` с `NoOpCacheEvictor`. В v2:

- **Потоковый кэш** — `SimpleCache` (Android) / файловый кэш Ktor (ПК) с LRU
  ограничением (по умолчанию 2 ГБ, настраивается). Может вытесняться. Здесь
  только байты, полученные при обычном прослушивании без команды «скачать».
- **Явные загрузки** — файлы в раскладке 5.1, никогда не вытесняются
  автоматически. Загрузчик пишет напрямую в файл (докачка по Range), не через
  SimpleCache. HLS VK: сегменты → расшифровка → ремукс в один `.m4a` (перенос
  `portHlsTrack` из `StorageMigration`).
- Инвариант v1 №7 меняется формулировкой: «явные загрузки не исчезают
  молча»; потоковый кэш — расходник.

### 5.3 Права

Android: как в v1 — `MANAGE_EXTERNAL_STORAGE` запрашивается при включении
видимого хранилища, категории-папки содержат реальные ссылки (symlink или
hard-link с меткой). Режим SAF-дерева без спец-разрешения (`.m3u8` вместо
ссылок) остаётся запасным для устройств, где разрешение недоступно.

### 5.4 Формат файлов: MP3 по умолчанию

Требование пользователя: в видимом дереве нужны MP3, потому что не всё вокруг
понимает Opus/AAC/WebM.

- **Политика по умолчанию:** любой скачанный аудиовариант (VK m4a после
  ремукса, YouTube Opus/AAC, SoundCloud) → PCM → LAME 320 kbps CBR
  (Android: `Mp3Encoder` из v1; ПК: ffmpeg `libmp3lame`) → `.mp3` с ID3v2.4:
  название, артист, альбом, год, обложка, `REPLAYGAIN_TRACK_GAIN` / `_PEAK`
  из измерения, комментарий с глобальным id (`EMO_ID=vk:...`) — по нему файл
  узнаётся при повторном сканировании и импорте.
- Уже MP3 (Яндекс, часть VK) не перекодируется (проверка контейнера из
  `Mp3Transcoder.isAlreadyMp3`), только дописываются теги.
- **Оригинал:** удаляется после успешного транскода и проверки MP3
  (длительность ±100 мс, воспроизводимость); настройка «хранить оригинал»
  оставляет его в `.emo/streams/<id>/` как второй `media_variant`
  (и настройка «играть оригинал, отдавать MP3» выбирает его для
  воспроизведения). Для источников ниже 96 kbps оригинал хранится по
  умолчанию — второе lossy-кодирование там слышно.
- **Один проход:** декод для LAME одновременно питает аналитический проход
  (`03-audio-engine.md` §7) — громкость, точки crossfade, эмбеддинг
  считаются без второго чтения файла.
- Видео (`.mp4`/`.webm`) под политику не попадает.
- Стоимость на Lenovo: LAME 320 кодирует 4-минутный трек за 6–10 с на одном
  ядре; кодирование идёт в фоне после скачивания, не блокируя очередь.

## 6. Слой воспроизведения (обзор; детали в `03-audio-engine.md`)

```
UI ──► PlayerStore ──► PlaybackEngine (интерфейс, core/audio-engine)
                            │
              ┌─────────────┴──────────────┐
      Android: Media3PlaybackEngine    Desktop: MixerPlaybackEngine
      (2× ExoPlayer как декодеры →         (ffmpeg-декод → Lane → Mixer
       собственный AudioSink → общий        → javax.sound; тот же Mixer)
       Mixer → AudioTrack-выходы;
       промежуточно — AudioProcessor-
       цепочка в штатном sink;
       MediaSession, уведомление)
```

Общий `Mixer` даёт то, чего нельзя получить от штатного выхода ExoPlayer:
одновременный вывод на несколько устройств (BT + провод), PCM-дорожку для
приёма эфира, одну точку измерения позиции для синхронизации
(`03-audio-engine.md` §2, §11, §12).

`PlaybackEngine` отдаёт: `state: Flow<EngineState>` (позиция с меткой
монотонных часов, активные lane, громкость, маршрут вывода), команды
`load(lane, variant, positionMs, atMonotonicNs?)`, `fade(lane, curve,
durationMs, atMonotonicNs?)`, `setRate(lane, ratio)`, `setGain(lane, dB)`,
`setEq(...)`. Метка времени `atMonotonicNs` нужна для синхронного
воспроизведения: команда исполняется точно в указанный момент локальных
монотонных часов, а не «когда дойдёт».

Очередь, повтор, shuffle остаются в `PlayerStore` (наследник логики
`MusicViewModel.advanceQueue`). Инварианты v1 №1–2 (Player всегда
`REPEAT_MODE_OFF`, обработка BT-команд repeat) переносятся как есть.

## 7. Состояние и ViewModel

Принцип v1 «одна VM» сохраняется как «одна точка входа для UI»
(`AppStore`), но внутри — композиция независимых сторов с собственными
`StateFlow`: `PlayerStore`, `LibraryStore`, `SourcesStore`, `DownloadStore`,
`SyncStore`, `RecoStore`, `SettingsStore`. Причина: `MusicViewModel` v1 —
2400 строк на один источник; с шестью подсистемами это не масштабируется.
Экранам по-прежнему не нужно ничего координировать между собой.

Стор — обычный класс с `CoroutineScope`, живёт в Koin как singleton
(на Android — в `Application`-scope, а не Activity-scope, потому что сервис
воспроизведения и синхронизация должны работать без Activity; проблема
«VM умерла после свайпа, сервис жив», закрытая в v1 `HeadlessQueueController`,
исчезает по построению).

## 8. Фоновая работа

| Задача | Android | ПК |
|---|---|---|
| Загрузки | foreground-сервис загрузок (отдельный от плеера), WorkManager для отложенных | обычные корутины в процессе + трей |
| Анализ треков (громкость, crossfade-точки, эмбеддинги) | WorkManager: при зарядке + Wi-Fi, батчами по 20; вручную — сразу | сразу после загрузки, пул из N потоков |
| Синхронизация с пирами | сервис пиринга (foreground, пока есть комната) | всегда, пока приложение запущено |
| Обновление правил экстракторов | перенос `RemoteConfigPoller` v1 | то же |

## 9. Перенос данных из v1

Новый applicationId = новая приватная папка; Room v1 напрямую недоступна.
Импорт при первом запуске v2 («Импортировать из EMO»), три пути по убыванию
полноты:

1. **Root-копия** (на Lenovo есть root, `docs/DEVICE.md`). Через `su`
   копируются `databases/music_db*`, `shared_prefs/*.xml` (сессия VK,
   настройки, флаги миграций) и при желании `cache/media3_cache/` из
   `/data/data/com.vkontakte.music/` в приватную папку v2, права
   исправляются `chown`. Схема совпадает (v2 стартует с v10), дальше
   отрабатывают обычные миграции. Полный перенос без потерь, включая токен.
2. **Экспорт из v1.** Экран «Экспорт для v2» в v1 пишет
   `/sdcard/EMO/.emo/export/v1-export.json`: все таблицы, настройки, токен по
   согласию. Единственное изменение, вносимое в v1. Путь без root.
   **РЕАЛИЗОВАНО в Пачке 3 (K-24), с коррекцией секретов** — см. ниже.

> **Коррекция (Пачка 3, обязательна).**
>
> 1. **Android Keystore ЗАПРЕЩЁН** для шифрования `v1-export.json`. Ключ
>    Keystore гибнет при `adb uninstall` и при смене подписи и недоступен из
>    нового applicationId (`app.emo.player`) — копия превратилась бы в кирпич
>    ровно тогда, когда она нужна. Файл — обычный JSON без шифрования.
> 2. **Секреты по умолчанию не экспортируются**: `user_session` (токены VK),
>    `vk_auth_cache`, `lan_sync` (ключи сопряжения) никогда не попадают в
>    файл; пути 2 и 3 требуют одного входа в VK после переноса. Реализация:
>    белый список таблиц (`tracks, library_tracks, liked_tracks, playlists,
>    playlist_tracks, sync_playlists, eq_profiles, track_eq_overrides,
>    search_history`, `pending_playlist_ops`; `download_queue` и
>    `pending_upload` не переносятся) и файлов настроек (`app_settings`,
>    `playback_state`, `storage_migration`, `eq_prefs`) + фильтр имён ключей
>    (`token|secret|password|auth|…`) как последний рубеж.
> 3. Опциональный блок секретов (если когда-либо понадобится) — только с
>    паролем пользователя: PBKDF2-HMAC-SHA256 200 000 итераций, соль 16 Б,
>    AES-256-GCM, IV 12 Б. Без пароля секреты не пишутся вовсе.
> 4. Атомарность записи: `v1-export.json.part` → fsync → `rename`; «хвосты»
>    `.part` подчищает `sweepStaleTempFiles()`. Импорт валидирует
>    `exportFormatVersion=1`, `dbSchemaVersion=14` и `roomIdentityHash`
>    (`53c3532fd3c9659691ee054b77c846cc`), меняет все таблицы одной
>    транзакцией и завершается `reconcileCacheWithDisk` + `rebuildCategoryLinks`.
3. **Скан файлов.** Дерево `/sdcard/EMO/` общее; v2 читает теги и
   восстанавливает `tracks` + `media_variants(on_disk)`. VK-id в тегах v1 нет
   (v2 начнёт их писать, §5.4), поэтому лайки и плейлисты VK этим путём не
   восстанавливаются — их подтянет вход в VK.

После любого пути: id получают префиксы, каждый файл валидируется (перенос
`validateOnDisk`), битые ставятся в очередь; отчёт импорта с числами по
таблицам сравнивается с v1. v1 не удаляется автоматически; пока он
установлен, v2 не переименовывает и не удаляет его файлы
(`08-roadmap.md` §2).

## 10. Кросс-срезы

- **Логи.** `AppLogger` v1 без изменений; на ПК — тот же формат в
  `%LOCALAPPDATA%\EMO\logs`.
- **Remote-config.** GDrive-канал v1 + новый раздел `extractors` (см.
  `02-sources.md` §8). Kill-switch остаётся.
- **Секреты.** Токены источников — в `source_accounts.auth_blob`, шифрование:
  Android Keystore (AES-GCM), ПК — DPAPI (Windows) через JNA, иначе файл с
  правами 600. Инвариант v1 №5 (токены не в query-строке) действует для всех
  источников.
- **Ошибки.** Единая иерархия `SourceError` (`Auth`, `NotFound`, `RateLimited`,
  `Geo`, `Extractor` (сломался парсер), `Network`) — по ней UI решает, что
  показать, а `core/remote` — что отправить в отчёт.
- **Версии схемы.** Room v2 начинается с версии 1 в новом приложении;
  миграции только аддитивные (инвариант v1 №6 действует).

## 11. Что из v1 остаётся, а что перестраивается

| v1 | v2 | Изменения |
|---|---|---|
| `VkAuthLoginClient`, `VkAuthRefreshClient`, `VkUserAgentProvider` | `core/sources/vk` | OkHttp → Ktor; `PackageManager`-поиск версии VK-клиента через expect/actual (на ПК — константа) |
| `MusicRepositoryImpl` (VK API) | `VkMediaSource` | Реализует `MediaSource`; подпись запросов та же |
| `PageCursor` | как есть | |
| `StorageMigration.portHlsTrack`, ремукс, `Mp3Transcoder`/LAME | `core/download/postprocess` + `platform/android` | MediaMuxer только на Android; на ПК — ffmpeg |
| `ExternalStorageManager` (имена, ссылки) | `core/storage` | expect/actual для symlink/hard-link |
| `LocalTrackImporter` | `LocalMediaSource` | |
| `EqualizerScreen`, профили | `ui/shared`, `core/db` | движок EQ меняется (см. `03-audio-engine.md`) |
| `HeadlessQueueController`, `MediaCommandBus` | не нужны | стор живёт в процессе, а не в Activity |
| `CoverCacheKey`, `CoilBitmapLoader` | как есть | ключи по глобальному id |
| GDrive, логи, отчёты | `core/remote` | |

## 12. Требования к производительности

Требование пользователя: всё оптимизировано и корректно работает при любой
частоте экрана и длине сессии. Формализуется так и проверяется на выходе
фаз 1, 4, 6 (`08-roadmap.md` §5):

| Область | Требование | Как обеспечивается |
|---|---|---|
| Кадры UI | На 120 Гц (8.3 мс на кадр) при скролле библиотеки из 5000 треков janky-кадров < 1%; при активной загрузке и анализе — то же | strong skipping (уже в v1), стабильные параметры и `key` в `LazyColumn`, обложки через Coil с ограничением размера декода, прогресс загрузок — отдельный `StateFlow` на строку, а не общий список; тяжёлые вычисления вне главного потока всегда |
| Частота обновления | Ничего не привязано к 60 Гц: анимации по времени, не по кадрам; позиция плеера обновляется по таймеру 250 мс, не по кадру | правило ревью |
| Звук | Ноль `underrun` за 8 часов при экране выкл. и вкл., при скролле, при загрузке; микшер в потоке `URGENT_AUDIO` | бюджет DSP ≤ 3% ядра; буфер 3× минимального |
| Память | Рост RSS за 8 часов воспроизведения < 50 МБ; нет утечек дорожек, битмапов, корутин | LeakCanary в debug; дорожки переиспользуются; кэш обложек ограничен |
| Батарея | Воспроизведение из файла с обработкой ≤ 1.3× потребления v1; «экономия батареи» возвращает offload | замер `batterystats` на 2-часовом прогоне |
| Старт | Холодный старт до первого кадра < 1.5 с на Lenovo; миграционные цепочки после первого кадра | как в v1: `App.onCreate` минимален |
| Длинные сессии | Смена маршрута вывода, потеря сети, doze, сотни треков подряд без деградации; часы синхронизации не уплывают | 8-часовой прогон с логом; тест на 500 переходов |
| ПК | 144 Гц монитор без рывков; сутки в режиме хоста без роста памяти | те же правила; `-Xmx1g`, мониторинг heap в трее |

Замеры автоматизируются: Macrobenchmark для скролла, скрипт 8-часового
прогона по adb с логом `FrameMetrics`, `dumpsys meminfo`, `underrunCount`.
