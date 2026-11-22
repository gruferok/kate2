# STATUS — состояние реестра K-01…K-44

Обновлено: 2026-11-22, ветка `arena/a4af7974-kate2` (Этап 3: закрыты K-13b, K-16, K-35; F-A5 и UTF-8-trim починены).
Ранее: 2026-11-12, ветка `arena/7d6ea878-kate2` (Пачка 3, финальная доводка v1).
Реестр и формулировки: `rev/report/consensus.md`. Закрытие фиксируется по коду
в `main` (Пачки 1–2: `1c2aba63`, `a5a6b06`) и в текущей ветке (Пачка 3).

Обозначения: **закрыт** — код в ветке/`main`; **закрыт (решение)** — сознательное
продуктовое решение, код не менялся; **владелец** — требует действий/решений
владельца (ключи, легальные вопросы, публикация); **открыт** — не входил в ТЗ
Пачек 1–3.

| K | Пункт | Статус | Где |
|---|---|---|---|
| K-01 | Bootstrap-креды в APK/`delivery/` | **владелец** (ротация Drive-кредов; литералы замаскированы — см. K-40; `EMO_BOOTSTRAP_URL` вынесен в `~/.gradle/gradle.properties`) | Пачка 1, K-40 |
| K-02a | `data_extraction_rules.xml` (API 31+) + `backup_rules.xml` (API < 31), репоинт манифеста | **закрыт** | Пачка 1 |
| K-02b | Охват бэкапа: `lan_sync.xml`, `music_db` и пр. исключены | **закрыт** | Пачка 1 |
| K-03 | Deeplink `katplus-auth://` без `state` | **закрыт** — обработчик и intent-filter удалены (K-03c: OAuth-страницу приложение не открывает) | Пачка 1 |
| K-03b | Фиксация сессии: `exported=true`, подстановка `access_token` | **закрыт** — `setTokens` чистит `exchange_token`/`userId` (K-05), чужой токен отбрасывается | Пачка 1 |
| K-04 | `access_token`/`sig` в query-строке | **закрыт** — запросы уходят в POST-тело (`VkApiRequest`) | Пачка 1 |
| K-05 | `setTokens` не чистит `exchange_token`/`userId` | **закрыт** | Пачка 1 |
| K-06 | `portHlsTrack`: усечение поверх живого `.ts`, неатомарность | **закрыт** — `.part` → fsync → rename, `hasLiveFile` во всех вызовах, commit-then-swap | Пачка 1 |
| K-07 | `rescueMislabeledMp3Once`: удаление `.m4a` до валидации | **закрыт** — promote-then-delete, `remaining == 0` проверяется | Пачка 1 |
| K-08 | `migrateToNamedLayoutOnce` шаг 4 сносит пул | **закрыт** — миграция по файлам, не по строкам БД | Пачка 1 |
| K-09a | `movePoolFile`: нет проверки непрерывности спанов, `removeSpan` до валидации | **закрыт** (Пачка 3) — `SpanValidator.validateSpans` ДО склейки и ДО `removeSpan`, в `CacheRecovery`/`DownloadManager`/`StorageMigration` (heal) | Пачка 3 |
| K-09b | `readCacheKeyBytes`: усечённый сегмент не-null | **закрыт** | Пачка 1 |
| K-09c | Пороги валидации спанов (64/256 KiB) | **закрыт** (Пачка 3) — `SpanValidator` (офсет 0, смежность, `file.length()==length`, сумма==`knownLength`); запись в `.staging` + rename; `isCached` только после `validatePlayable` (тест «остров» 300 KiB в 5 MiB) | Пачка 3 |
| K-10 | `convertLibraryToMp3Once`: флаг при `failed == 0` | **закрыт** | Пачка 1 |
| K-11 | Go-модуль не компилируется; 23 МБ спуфера = 51% APK | **закрыт** — `-PincludeTlsSpoof` (по умолчанию `.so` не пакуются; `NativeVkClient`/`native/vk_tls_spoof` сохранены) | Пачка 1 |
| K-12 | `hasPermission()` = true на API < 30 | **закрыт** — runtime-запрос для 24–29, «Все файлы» для 30+ | Пачка 2 |
| K-13 | Токены/секреты в логах | **закрыт** — redact в `AppLogger`/upload-пути | Пачка 1 |
| K-13b | Логи: остаточные пути утечки (Low) | **закрыт** (Этап 3) — desktop `Redactor` расширен до полного чек-листа (`refresh_token`, `sig`, `vk1.a.*`, `Bearer`, JSON `client_secret`/`receipt`) + xUnit; Android: crash-хендлер `App.kt`, дампы исключений `AppLogger` (redact собранной строки со стеком) и экспорт баг-репортов (`shipReport` → `UploadWorker.redact`) проверены — утечек не осталось | Этап 3 |
| K-14 | `lockApp` fail-open офлайн | **закрыт (решение)** — fail-open сохранён сознательно (офлайн не блокирует плеер); формат защищён после K-30 (подпись через `roomIdentityHash`) | решение |
| K-15 | `removeFromQueue` играющего слота пропускает следующий | **закрыт** (Пачка 3) — Android + `desktop/Emo.Core` (`MainViewModel.RemoveFromQueue`, `PlayQueue.RemoveAt`), unit-тесты | Пачка 3 |
| K-16 | `playTrack(track, queue)` без `targetIndex` → `indexOfFirst` на дубликатах | **закрыт** (Этап 3) — `QueueIndexResolver` (pure + 9 тестов): явный слот всегда побеждает id-резолюцию; `targetIndex` передаётся из всех экранов со списками (Library/Liked/Playlist/Cached — `itemsIndexed`) | Этап 3 |
| K-17 | Эхо `onRepeatModeChanged` затирает внешний ALL/ONE | **закрыт** (Пачка 3) — `RepeatMirror` (анти-эхо окно, Инв.1/2), 5 тестов | Пачка 3 |
| K-18 | `persistPlaybackState`: очередь без текущего трека, позиция чужого item | **закрыт** (Пачка 3) — очередь пишется всегда; позиция только для своего `mediaId` (R2-09/R2-10) | Пачка 3 |
| K-19 | `performNativeRequest` глотает `VkApiError` → 14/15 недостижимы | **закрыт** (Пачка 3) — `VkRetryPolicy`: фатальные (5, 14, 15, 100…) не ретраятся | Пачка 3 |
| K-20 | Слепой retry ×3 на неидемпотентных методах | **закрыт** (Пачка 3) — ретраи только транзиентных сетевых/IO/5xx и только идемпотентных (`get*`/`search*`/`getById`/`getCatalog`/`getSection`/`getRecommendations`), 7 тестов | Пачка 3 |
| K-21 | `SimpleCache` + `NoOpCacheEvictor` без лимита | **закрыт (решение)** — `NoOpCacheEvictor` сохранён (Инв.№7); ручная очистка кэша есть в Настройках | решение |
| K-22 | `POST_NOTIFICATIONS` не запрашивается | **закрыт** (Пачка 3) — однократный мягкий runtime-запрос на 33+ (`RequestNotificationPermissionOnce`), отказ ничего не блокирует | Пачка 3 |
| K-23 | Мёртвые `DownloadWorker`/`SyncWorker` | **закрыт** (Пачка 3) — удалены (0 ссылок, отдельные grep по `.kt`/`.xml`) | Пачка 3 |
| K-24 | Release на debug-ключе (keystore) | **закрыт кодом** (Пачка 3) — `EMO_RELEASE_STORE_FILE`/`_STORE_PASSWORD`/`_KEY_ALIAS`/`_KEY_PASSWORD` (gradle.properties\|env) → release-подпись; без них debug-фолбэк (обновление через `adb install -r` не ломается). **Механизм переноса**: экспорт/восстановление `v1-export.json` (Настройки → «Резервная копия и перенос»), см. `docs/v2/01-architecture.md` §9. **владелец**: создать keystore, см. `docs/RELEASE_SIGNING.md` | Пачка 3 |
| K-25 | `EMO.exe` без Authenticode | **владелец** (подписать либо не называть «готовым продуктом») | — |
| K-26 | PIN: PBKDF2 × 100 000, офлайн-перебор | **закрыт** — PBKDF2-HMAC-SHA256 × 200 000, 8×Base32 (10^8), TTL 300 000 ms, burn при провале | Пачка 2 |
| K-27 | LAN: bind 0.0.0.0, `hello` до аутентификации, поддельный beacon | **закрыт** (Пачка 3, код) — clamp сида часов ±5 с до аутентификации; auto-connect только на `SyncProtocol.TCP_PORT`; SAS: `SyncCrypto.pairFingerprint` (6 цифр, вектор `716679`) с показом в `DevicesScreen` и toast в C#; протокол `v:1`/`pv:2` не менялся. **Остаточный риск**: bind 0.0.0.0 сохранён — митигации: `MAX_PREAUTH_PER_HOST/TOTAL`, pre-auth 180 с, версия-гейт, `not_paired` без авто-rename | Пачка 3 |
| K-28 | Гонки холодного старта (CacheRecovery/CacheJanitor/мьютекс) | **закрыт** (Пачка 3) — единая последовательная цепочка `runOnce().join()` в `App.kt` до STAGE 0; `migrationAttemptInFlight` — `@Volatile` | Пачка 3 |
| K-29 | `su`-чтение prefs без таймаута + `chmod 666` | **закрыт** (Пачка 3) — `waitFor` с таймаутом (15 с) + `destroyForcibly()`, чтение stdout в side-thread, temp-файл `chmod 600` | Пачка 3 |
| K-30 | Room без `exportSchema`/схем | **закрыт** — схемы экспортируются (`app/schemas/…/14.json`), CI-гейт «байт-в-байт» | Пачка 2 |
| K-31 | Дрейф документации | **закрыт** (Пачка 3) — `ARCHITECTURE.md` обновлён, этот файл создан; подпроект переноса — `docs/v2/01-architecture.md` §9/§10 | Пачка 3 |
| K-32 | ~105 МБ бинарников в git (jniLibs, APK) | **открыт** (не в ТЗ Пачек 1–3; `.so` оставлены свитчем `-PincludeTlsSpoof`) | — |
| K-33 | Хардкод путей сборки, Go без CI | **частично закрыт** — CI (`ci.yml`: Go + Android + Windows) появился в Пачках 1–2; хардкоды пути в Go-сборке остались | Пачки 1–2 |
| K-34 | `UserSession`: два пути создания | **закрыт** (Пачка 3) — мёртвый `provideUserSession` удалён (`@Inject constructor` — единственный путь); `provideContext` оставлен (нужен квалификатор) | Пачка 3 |
| K-35 | Пауза загрузок: гоночное окно жжёт попытку | **закрыт** (Этап 3) — `DownloadFailurePolicy.classify` (pure + 7 тестов): `stopping` (пауза/рестарт пула) → пере-постановка в очередь БЕЗ сжигания попытки и без backoff; desktop: дефекта нет (Cancel → `Canceled`, счётчика попыток нет) — верифицировано | Этап 3 |
| K-36 | `applicationId = com.vkontakte.music` + чужой OAuth-`client_id`/секрет | **владелец** (правовая квалификация — вне статического анализа) | — |
| K-36b | Google check-in ради FCM-квитанции | **владелец** (то же) | — |
| K-37 | Мёртвые остатки flat-file эры (`AUDIO_CACHE_DIR` и пр.) | **закрыт** (Пачка 3) — `AUDIO_CACHE_DIR` удалён из `CacheJanitor`/`DownloadManager`; мёртвый `*.bin`-sweep удалён | Пачка 3 |
| K-38 | `advanceQueue`: нет верхней границы | **закрыт** — clamp | Пачка 2 |
| K-39 | Мёртвый код-хвост (janitor sweep) | **закрыт** (Пачка 3) — вместе с K-37 | Пачка 3 |
| K-40 | Секретные литералы в документах | **закрыт** — литералы замаскированы (`rev/1.md`, `rev/report/1_V2.md`); `4_V*.md` изъяты из репо — для владельца | Пачки 1–2 |
| K-41 | `debuggable=true` в поставляемом APK | **закрыт** — `release`-тип с `isDebuggable = false` (K-41-комментарий в `build.gradle.kts`) | Пачка 2 |
| K-42 | Dev-остатки (`10.0.2.2` в dex и пр.) | **закрыт** — `BASE_URL` удалён | Пачка 2 |
| K-43 | `sanitize("..") == ".."` → `playlistDir` = корень `EMO` | **закрыт** (Пачка 3) — точки не проходят санитайзер (`LibraryLayout.sanitize`: all-dots → `_`, trimEnd `.`/пробел), единый хелпер `safeSegment`, 3 unit-теста | Пачка 3 |
| K-44 | `playback_state.xml` в Android-бэкапе | **закрыт** — исключён в `backup_rules.xml`/`data_extraction_rules.xml` (Пачка 1); в `v1-export.json` очередь сохраняется намеренно (продуктовое решение: переносим) | Пачки 1/3 |

## Примечания

- **K-24 / Android Keystore**: экспорт `v1-export.json` намеренно **не**
  шифруется ключом Android Keystore — ключ гибнет при `adb uninstall`/смене
  подписи и недоступен из `app.emo.player` (v2). Секреты (`user_session`,
  `vk_auth_cache`, `lan_sync`) в файл не попадают никогда; без пароля не
  пишутся вовсе. Опциональный пароль (PBKDF2-HMAC-SHA256 200 000 + соль 16 Б
  + AES-256-GCM IV 12 Б) — если будет реализован, только opt-in.
- **K-27 / bind 0.0.0.0**: слушать на всех интерфейсах — принятый риск
  (иначе LAN-sync не работает в принципе). Митигации: лимиты pre-auth
  подключений, таймаут 180 с, версия-гейт протокола, SAS-сверка кода,
  `not_paired` без авто-rename.
- **Ручные проверки на живом устройстве** (Lenovo, тест-план #16/#18/#19/#20):
  остаются за владельцем — в песочнице нет устройства.
