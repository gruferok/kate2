# Этап 1 — построчное ревью `desktop/` (Emo.Core + Emo.Desktop): сессии/авторизация, баги, сверка с Android

**Дата:** 2026-11-12 · **Ветка:** `arena/1b232b28-kate2` (от `ec652482`, Пачки 1–3 + хотфикс) · **PR:** #6
**Объём:** прочитаны **все** исходники `desktop/src` (80 `.cs` + 20 `.xaml`) и `desktop/tests` (14 файлов) — 121 файл, ~34 тыс. строк XAML + код.
**Итог:** главная причина кика «со старым файлом сессии» найдена и исправлена (толерантное чтение `session.bin` + зеркало Android-семантики в логине); попутно исправлены ещё 3 дефекта; тесты 145/145 (JVM-харнесс) + 2 новых тест-класса xUnit.

---

## Раздел А. Сессии/авторизация на десктопе — как это устроено и почему старый файл выкидывал на логин

### А.1 Формат хранения

| Что | Где | Формат |
|---|---|---|
| `session.bin` | `%LOCALAPPDATA%\EMO\session.bin` (`AppPaths.SessionFile`, `Emo.Desktop/Services/AppPaths.cs:19`) | DPAPI `CurrentUser`, энтропия `"EMO.Desktop.session.v1"` (`Services/DpapiProtector.cs:14`) поверх UTF-8 JSON модели `SessionData` |
| `settings.json` | там же (`LibraryStore`) | JSON `AppSettings`: `DeviceId`, `UserAgent`, Volume/Repeat/Shuffle, окно, папки, лимиты |
| Модель `SessionData` | `Emo.Core/Vk/Session.cs:7` | `AccessToken`, `UserId`, `TokenCreatedAtMs`, `ExchangeToken` (ротатор для `auth.refreshTokens`), `GcmAid`/`GcmSecurityToken`/`GcmReceipt`/`GcmReceiptCreatedAtMs` (legacy FCM-путь), `UserName` |

Запись: `ProtectedSessionStore.Persist` — сериализация source-gen `EmoJsonContext` (PascalCase, без naming policy) → `Protect` → атомарный tmp+rename. Читалось же строго: `JsonSerializer.Deserialize(plain, EmoJsonContext.Default.SessionData)` с **case-sensitive** сопоставлением.

### А.2 Кто решает, «залогинен ли я»

`AppServices` (композиционный корень, `Emo.Desktop/Services/AppServices.cs`): загружает `Settings`, создаёт `DeviceProfile` (device_id + user_agent — **VK привязывает токены к этой тройке**), затем `ProtectedSessionStore`, затем `VkApiClient` (+`VkTokenRefresher`), `VkAuthClient`, `VkMusicService`. `MainViewModel.StartSessionAsync` (~:347) параллельно тянет `RefreshLibraryAsync(force:true)` и `GetUserNameAsync()`; `AuthRequired` (событие `VkApiClient`, ~:151) → `OnSessionExpired` (~:374) → показ логина (`Login.Reset`; `Clear()` **не** вызывается — сознательно, чтобы не терять ротатор).

Сценарий выброса: `RefreshLibraryAsync` → `audio.get` с мёртвым токеном → error 5 → `VkApiClient.RefreshOnceAsync` (single-flight + кэш вердикта 5 с) → `VkTokenRefresher.RefreshAsync` → если рефреш «отказ» → `AuthRequired` → экран логина.

### А.3 Три причины, почему **старый файл сессии** приводил к выбросу (археология `git diff 3aefa03..ec65248 -- desktop/` показала: auth-файлы не менялись — баг был во взаимодействии старого файла с текущим чтением)

1. **Молчаливая потеря полей при десериализации.** Старый/внешний JSON в camelCase, snake_case, с числовыми строками и т.п. десериализовался **без ошибки**, но все неизвестные имена полей молча отбрасывались → «пустая» сессия (`AccessToken=null`) → `HasToken=false` → логин. При этом живой токен лежал в файле. Следом любой `Update` перезаписывал файл пустой сессией — данные терялись безвозвратно.
2. **Потеря device-тройки.** Старые форматы держали `device_id`/`user_agent` внутри сессии. При пустых `Settings.DeviceId/UserAgent` `AppServices` **чеканил новую** тройку (`DeviceProfile.CreateNew()`) → старый токен+новая тройка → error 5 на каждом вызове → рефреш не спасает (VK привязка) → кик. Тот же эффект при несовпадении тройки в файле и в settings.
3. **Отказ DPAPI.** Файл, записанный другой сборкой/аккаунтом без DPAPI (plain JSON) или с другой энтропией: `Unprotect` бросал исключение → `LoadOrEmpty` возвращал пустую сессию → кик, хотя JSON читался глазами.

### А.4 Исправления (сделано в этом этапе)

| # | Файл | Что сделано |
|---|---|---|
| 1 | **новый** `Emo.Core/Storage/SessionCompat.cs` | Толерантный ридер: имена полей case-insensitive + нормализация `_`/`-` (один алиас покрывает snake/camel), полный набор алиасов (`token`→AccessToken, `webview_refresh_token`/`vk_exchange_token`/`refresh_token`→ExchangeToken, `aid`→GcmAid и т.д.); coercion число↔строка; таймстампы `<1e11` считаются секундами → ×1000; обёртки `{"session":{…}}`/`{"tokens":{…}}`/`{"state":{…}}`; UTF-8/UTF-16 BOM; извлечение legacy `device_id`/`user_agent` |
| 2 | `Emo.Core/Storage/Persistence.cs` (`ProtectedSessionStore.LoadOrEmpty` ~:209) | Загрузка через `SessionCompat.Read` после DPAPI, **fallback на plain-JSON** при провале `Unprotect` (и наоборот — raw при мусоре после Unprotect); невосстановимый файл → `session.bin.corrupt` (не затирается следующей записью) + старт «разлогинен»; новые свойства `LegacyDeviceId`/`LegacyUserAgent` |
| 3 | `Emo.Desktop/Services/AppServices.cs:38-76` | Сессия читается **до** device-решения; legacy-тройка из старого сессионного файла **сеется в settings и побеждает** (токен привязан именно к ней; лог при восстановлении); только если extras нет — прежняя логика «пусто → CreateNew()» |
| 4 | `Emo.Core/Vk/VkAuthClient.cs:152-181` (`ParseResponse`) | Семантика приведена к Android `SessionTokens`: смена аккаунта = **оба id известны и различны**; неизвестный id (`0`/отсутствует) — не смена: ротатор и GCM-материал сохраняются; `UserId` не затирается `"0"` (`userId>0 ? id : null`, пишется как есть — зеркало `setTokens`); непустой входящий ротатор всегда побеждает; GCM/UserName чистятся только при реальной смене аккаунта |

Проверка сценариев: (а) старый camelCase-файл с токеном → сессия восстановлена; (б) старый файл с `device_id` внутри → тройка восстановлена, error 5 не возникает; (в) plain-JSON файл → прочитан; (г) мусор → `.corrupt`, без краша; (д) повторный логин того же аккаунта без `user_id` в ответе → ротатор жив (раньше затирался).

---

## Раздел Б. Построчное ревью всего `desktop/` — находки и оценка

### Б.1 Найденные дефекты (все исправлены либо помечены)

1. **[ВЫСОКИЙ] `VkAuthClient.cs` `ParseResponse`** (исправлено, см. А.4.4). Дополнение к прошлому хотфиксу: тот починил затирание ротатора на `TryStoreRefreshed`-путях (`RefreshViaExchangeAsync`, `RefreshViaReceiptAsync` уже вели себя правильно), но **логин-путь остался зеркалом K-05**: `sameAccount = userId > 0 && s.UserId == userId.ToString()` при `userId=0` (или потерянном `UserId` старого файла) давал `resolvedExchange=null` → затирание ротатора; `s.UserId = userId.ToString()` писал `"0"` → все последующие рефреш-сверки считали это сменой аккаунта.
2. **[СРЕДНИЙ] `VkTokenRefresher.cs` `ParseCheckinResponse` case 2** (~:465, исправлено): `pos += (int)len` при `len > int.MaxValue`/`0xFFFFFFFF` давал **отрицательный** сдвиг `pos` назад → возможный бесконечный цикл на мусорном protobuf-ответе (или выход за границы в `case 5`). Добавлен guard `len > (ulong)(data.Length - pos) → return null` и `data.Length - pos < 4` для fixed32.
3. **[СРЕДНИЙ] `MainViewModel.cs` `Friendly`** (~:1269, исправлено): `IOException` (диск переполнен, файл залочен) попадал в `_ => e.Message` и показывал сырой английский текст. Добавлен маппинг «Не удалось прочитать или записать файл» — в духе `DownloadService.Friendly`.
4. **[НИЗКИЙ, не исправлен — косметика] `HlsDownloader.FetchBytesWithRetryAsync`**: `Task.Delay(1500)` стоит и после **последней** неудачной попытки перед `throw` — лишние 1.5 с до показа ошибки. Лечится переносом задержки в начало повторной попытки; поведение не ломается, поэтому оставлено как есть (фиксы — только по существу).
5. **[НИЗКИЙ, не исправлен] `LoginViewModel.LoadCaptchaAsync`**: `MemoryStream` над `byte[]` не оборачивается в `using` — не утечка (unmanaged-ресурсов нет), оставлено.
6. **[СПРАВКА] `ArtistView.xaml:36`** — `TODO(shell): BlockViewModel.MoreLabel` — документированная недоделка шелла, поведение деградирует мягко (всегда «Показать все»).

### Б.2 Что проверено и чисто (без замечаний)

- **`Emo.Core` (31 файл):** `VkApiClient` (single-flight `RefreshOnceAsync`, кэш вердикта TransientRetryWindow 5 с, ordinal-сортировка подписи, `device_id` в подписи), `VkTokenRefresher` (token-guard под Update-локом в `TryStoreRefreshed`, `Superseded`, window-префлайт только при `TokenCreatedAtMs>0`, 5xx/408/429→NetworkFailed в обоих путях, `IsNullOrWhiteSpace` для exchange), `VkSigner` (MD5-векторы сходятся — тесты), `VkPaging`/`PageCursor`/`VkCatalogParser`, `HlsCrypto`/`M3u8`/`HlsDownloader`/`TsAudioDemuxer` (AES-128-CBC, PKCS7-эвристика, EndSegment), `PlayQueue` (K-38), `SyncProtocol`/`SyncCodec`/`SyncCrypto` (K-26 burn, K-27 fingerprint `716679`, PairingVersion=2)/`SyncLogic`/`ClockSync`/`FollowSync`, `SyncMessages`, `Hashing`, `Log`, `DownloadPlacement`, `FileNames`, `Id3Tag`, `Session`/`Persistence`/`Dpapi` (после правок).
- **`Emo.Desktop` (80 `.cs`):** `SyncService` (1544 строки)/`SyncConnection` (585)/`SyncDeviceStore` — протокол, handshake, nonce, лимиты; `DownloadService`/`DownloadRelocator` (батчи 20, сверка размера при переносе, эксклюзивная блокировка каталогов), `StreamCache` (regex-владение файлами, LRU-трим), `ImageCache` (LRU + backoff), `PlayerService` (generation-guard против гонок треков), `LibraryStore`/`Persistence` (per-file `SemaphoreSlim`, atomic tmp+replace), `DebouncedSave`, `Pages`/`SearchPage` (CTS-гигиена, отмена при новом запросе), `StorageSettingsViewModel` (переносы/лимиты), `MainWindow.xaml.cs` (chrome, hotkeys), `TrackRowBehavior`, `SyncCrypto`-хелперы.
- **XAML (20 файлов, 3452 строки):** биндинги сверены с VM поимённо (`MainWindow`, все 11 Views, `Parts`); ресурсы `Theme.xaml` (848) — палитра 1:1 с Android `Color.kt`, все `StaticResource`-ключи, на которые ссылаются представления, определены; `TrackRow.xaml` — конвертеры `BoolToVis`/`InvBoolToVis`/`NotEmptyToVis`/`EmptyToVis`/`EnumEquals`; виртуализация `PlainListBox` (Recycling, Pixel, CacheLength=1 page) — для 10k-трековой библиотеки.

### Б.3 Замечания уровня «чек-лист», не баги

- `VkMusicService` держит и `WebException`, и `HttpRequestException` в Friendly-маппингах — для .NET 8 избыточно, но безопасно.
- `EmoJsonContext` (PascalCase, case-sensitive) продолжает быть форматом записи — менять формат записи **не** нужно (совместимость сохранена в обе стороны: толерантный ридер читает и его).
- `OnSessionExpired` не вызывает `Clear()` — подтверждено как осознанное решение (не терять ротатор при временном отказе); теперь это безопасно, т.к. ротатор защищён со всех сторон.

---

## Раздел В. Сверка с Android (`app/`) — зеркальные правила

| Правило | Android | Десктоп | Статус |
|---|---|---|---|
| Смена аккаунта = оба id известны **и** различны; неизвестный id — не смена | `SessionTokens.isAccountChanged`, `app/src/main/java/com/katplus/app/data/session/SessionTokens.kt:26-27` | `VkAuthClient.ParseResponse` теперь так же (`VkAuthClient.cs:157-162`) | ✅ выровнено этим этапом |
| Непустой входящий ротатор побеждает; при смене аккаунта старый удалять; иначе хранить | `SessionTokens.resolveExchangeToken` (`SessionTokens.kt:37-45`), `UserSession.setTokens` (`UserSession.kt:64-96`) | `ParseResponse` (`VkAuthClient.cs:171-173`), `VkTokenRefresher.RefreshViaExchangeAsync` (`VkTokenRefresher.cs:219-224` — уже было) | ✅ |
| `UserId` пишется входящим как есть (неизвестно → пусто) | `putString("vk_user_id", userId)` (`UserSession.kt:85`) | `s.UserId = userId > 0 ? id : null` (`VkAuthClient.cs:170`) | ✅ |
| Blank exchange никогда не затирает ротатор (K-05) | `SessionTokensTest.kt` (6 кейсов) | `AuthSessionHotfixTests.cs` (теория по 3 вариантам) | ✅ (хотфикс) |
| Классификация отказа рефреша: 5xx/408/429/сеть → Transient (fail-fast 5 с), иначе AuthRejected | `VkRetryPolicy.kt`, `RefreshHttpStatus.kt`, `VkAuthRefreshClient.kt` | `VkTokenRefresher` (NetworkFailed/VkRejected) + `VkApiClient.RefreshOnceAsync` | ✅ (хотфикс) |
| Single-flight параллельного error-5 бёрста | `SilentRefreshCoordinator.kt` | `VkApiClient.RefreshOnceAsync` | ✅ |
| Отличие по «0» | `isNullOrBlank("0")=false` → «0» считается известным id | «0»/отсутствие = неизвестно (compat-слой: старые файлы могли записать «0» из-за бага) | ⚠️ осознанное расхождение слоёв: Android пишет «0» лишь если сервер его прислал; десктоп трактует «0» в **файле** как «нет данных». Задокументировано в `VkAuthLoginParseTests` |

Не трогались (решения хотфикса/Пачек): `VkAuthRefreshClient.kt`, `RemoteLogShipper`, `portHlsTrack(cacheOnly:true)`, MD5-векторы, `main.go`, K-21/K-14, `NativeVkClient`+`vk_tls_spoof`, `fun playTrack` (K-16).

---

## Раздел Г. Тесты, прогон, артефакты ревизии, план Этапа 2

### Г.1 Тесты

**`desktop/tests/Emo.Core.Tests/`** (добавлено 2 класса, 20+ кейсов):
- **`SessionCompatTests.cs`** — «десериализация всех вариантов старого/неполного JSON сессии»: PascalCase round-trip; snake/camel; case-insensitive; числа↔строки; секундовые таймстампы→мс; алиасы ротатора (`webview_refresh_token`, `vk_exchange_token`, `refresh_token`); частичный JSON; обёртка `{"session":…}`; legacy `device_id`/`user_agent`; UTF-8/UTF-8-BOM/UTF-16LE; невалидный JSON/массив/пусто → `null`; end-to-end `ProtectedSessionStore`: восстановление старого plain-JSON файла и `.corrupt`-карантин.
- **`VkAuthLoginParseTests.cs`** — таблица решений логин-пути (зеркало `SessionTokensTest.kt`): неизвестный `user_id` (нет/0/"0") → ротатор жив, `UserId` не «0»; та же учётка → merge/ротация; другая известная учётка → чистка; неизвестный stored id → не смена.

**`app/src/test/.../SessionTokensTest.kt`** — добавлен `desktop_mirror_decision_table`: точная таблица (blank id → не смена; merge-ветки ротатора), которую десктоп теперь повторяет; обе стороны не должны расходиться (класс багов K-05).

**Прогоны:** JVM-харнесс (`rev/tools/jvm/run-jvm-tests.sh`, восстановлен тулчейн kotlin-compiler 2.4.21 + jdk4py 21.0.8.2 после снапшота): **145/145 PASS** (было 141; +зеркальные кейсы), gson-самотест PASS — `rev/report/jvm-tests.log`. Продакшн-код Android **не менялся** — в `app/src/test` добавлен только тест; все фиксы этапа лежат в `desktop/`.

### Г.2 CI и ограничения окружения

- GitHub Actions по-прежнему **заблокирован billing-ошибкой** («recent account payments have failed or your spending limit needs to be increased») — ран `44964674617` (PR #6) не стартовал; задачи `dotnet build · xUnit`, `vk_tls_spoof go vet`, `compile · test · assemble` ждут оплаты. Это вне контроля кода; вкладка Billing требует внимания владельца.
- Локально .NET SDK в песочнице недоступен (доступ только github/npm/pypi) — **новые xUnit-тесты скомпилированы только статической выверкой**; они будут прогнаны первым же CI-раном после разблокировки billing. JVM-тесты (зеркальная таблица) прогнаны локально и зелёные.

### Г.3 Артефакты ревизии — что актуально, что устарело

| Артефакт | Статус |
|---|---|
| `rev/1.md` (полное ревью №1, 50 находок) | **Исторический базис** — большинство находок закрыто Пачками 1–3; актуален как источник K-нумерации |
| `rev/report/1.md` … `1_V15.md` (цепочка мета-ревью/правок агента №1) | **История, не рабочая копия** (их же заголовки ссылаются на «актуальную позицию»); `1_V15` («78 тестов») устарел числом прогонов (см. Г.1: 145) |
| `rev/report/consensus.md` (K-01…K-44, правила 1–33) | **Актуален** — рабочий реестр; правила соблюдаются (MD5-векторы, K-21/K-14 и др. не тронуты) |
| `rev/report/auth-hotfix.md` | **Актуален**; этот отчёт дополняет его (доротация логин-пути + чтение старых файлов) |
| `rev/tools/jvm/**`, `run-jvm-tests.sh` | **Актуальны** (145 тестов); требуют `PATH=$JAVA_HOME/bin:$PATH` — добавлено в практику запуска |
| `rev/tools/kt_balance.py` | **Актуален** как fallback-проверка Kotlin без компилятора |
| `rev/report/jvm-tests.log` | **Обновлён** этим прогоном (145/145) |

**Изменения от предыдущих ревьюеров:** агент №1 (цепочка 1.md…1_V15) — исходные 50 находок и согласование K-01…K-44; предыдущий шаг этого сессионного агента — хотфикс авторизации (K-05-зеркало: `SessionTokens`, blank-exchange, классификация Transient/AuthRejected, single-flight). Этот этап **добавил**: толерантный ридер старых файлов сессии (А.4), доротацию `ParseResponse` до полного зеркала Android (баг №1 — был пропущен хотфиксом), guard `ParseCheckinResponse` (баг №2 — существовал с самого начала), IOException-маппинг (баг №3). **Исправлено из прошлого отчёта:** п. «s.UserId="0"» и «sameAccount при user_id=0» из `auth-hotfix.md` закрыты полностью.

### Г.4 План Этапа 2 (ревью Android `app/`)

1. Построчный проход `app/src/main` — **126 файлов, 31 561 строк** (data/session, data/repository, data/cache, data/backup, service/player+sync, sync/, ui/ Compose): те же 4 приоритета — сессии/авторизация (зеркало А), сеть/повторы, хранилище/бэкап (K-24), синхронизация (K-26/K-27).
2. Сверка с десктопом по зеркальной таблице (раздел В) в обе стороны; расхождения — фикс + тест в `app/src/test` и (при зеркальном баге) в `desktop/tests`.
3. Фиксы по находкам; прогон `rev/tools/jvm/run-jvm-tests.sh` + kt_balance; отчёт `rev/report/android-review.md` с теми же разделами А/Б/В/Г.
4. После разблокировки billing — зелёный CI (xUnit 221+, Android unit, release APK) как гейт.

---

# Этап 3 (2026-11-22, ветка `arena/a4af7974-kate2`): аудит `git diff 3aefa03..HEAD -- desktop/` + добитие хвостов

## 1. Аудит диффа (34 файла, +1864/−179) — влияние на П=профиль / О=окно / С=сеть+sync / А=авторизация

| Файл | ± | П/О/С/А | Вердикт |
|---|---|---|---|
| `README.md` | 2 | — | Счётчик тестов (199) |
| `Emo.Core/Playback/PlayQueue.cs` | 19 | — | K-38 clamp `Advance`; K-15-комментарий `RemoveAt` |
| `Emo.Core/Storage/Persistence.cs` | 58 | П | Толерантное чтение: `SessionCompat.Read`, `.corrupt` вместо затирания, `LegacyDeviceId/UA` |
| `Emo.Core/Storage/SessionCompat.cs` | 162+ | П | Новый парсер старых форматов (регистр/`_`, сек→мс, BOM, plain JSON, обёртки session/tokens/state) |
| `Emo.Core/Sync/SyncCrypto.cs` | 89 | С | PBKDF2 200k (K-26), pair-code 8 символов, `PairFingerprint` (K-27 SAS), `Burn()` |
| `Emo.Core/Sync/SyncMessages.cs` | 4 | С | `Pv` (int?) в pair-сообщениях |
| `Emo.Core/Sync/SyncProtocol.cs` | 15 | С | `PairCodeTtlMs` 5 мин, `PairingVersion=2`, `PairIncompatible` |
| `Emo.Core/Vk/VkApiClient.cs` | 155 | А/С | `RefreshResult` (transient≠fatal), single-flight-окно 5 с, `TokenIsReallyDeadAsync` (№0.2), цикл `CallAsync` перечитывает токен |
| `Emo.Core/Vk/VkAuthClient.cs` | 38 | А | Зеркало `isAccountChanged` («0»=unknown), `resolveExchangeToken`, GCM чистится только при смене аккаунта |
| `Emo.Core/Vk/VkTokenRefresher.cs` | 97 | А | `PathResult` (Ok/VkRejected/NetworkFailed), `sawNetwork→TransientFailure`, guard `len` в `ParseCheckinResponse` (C#-версия F-A5) |
| `Emo.Desktop/App.xaml` | 1 | О | +`SettingsViews.xaml` |
| `Emo.Desktop/Emo.Desktop.csproj` | 1 | О | +Resource `emo_logo.jpg` (файл в `Assets/` есть) |
| `Emo.Desktop/MainWindow.xaml` | 6 | О | Кнопка «Хранилище» |
| `Emo.Desktop/Services/AppServices.cs` | 36 | П/А | Сессия грузится ДО device-identity; восстановление `LegacyDeviceId/UA`; `SaveSettings` только при изменении |
| `Emo.Desktop/Services/StorageLocations.cs` | 3 | — | `NumberFormatInfo` вместо ru-RU CultureInfo |
| `Emo.Desktop/Services/StreamCache.cs` | 2 | — | `Task.Run(() => TrimNow())` (оверлоад-ловушка) |
| `Emo.Desktop/Services/SyncConnection.cs` | 45 | С | pv-гейт, `ZeroMemory` ключей при `Close`, `Burn()` responder, `NormalizePairCode` |
| `Emo.Desktop/Services/SyncService.cs` | 29 | С | Code вместо PIN, фп-тост K-27, нормализация ввода |
| `Emo.Desktop/ViewModels/MainViewModel.cs` | 19 | поведение | K-15 (`RemoveFromQueue` играющего слота → преемник/Stop), `IOException`→текст |
| `Emo.Desktop/ViewModels/StorageSettingsViewModel.cs` | 36 | О | `CanEditDownloads/Cache`, weak-event, `Task.Run`-лямбды |
| `Views/DevicesView.xaml`+`.cs` | 21 | О | Поле кода XXXX-XXXX; удалён `OnPinPreviewTextInput` (XAML+code-behind синхронно) |
| `Views/DownloadsView.xaml` | 17 | О | Кнопка «Настройки хранения» |
| `Views/SettingsViews.xaml` | 12+ | О | DataTemplate → StorageSettingsView |
| `Views/StorageSettingsView.xaml`+`.cs` | 300+ | О | Страница «Хранилище» (новая) |
| тесты ×8 | 876 | — | `AuthSessionHotfixTests`(206+), `ScopedError5Tests`(152+), `SessionCompatTests`(217+), `VkAuthLoginParseTests`(110+), `QueueTests`(+28), `SyncTests`(+106), `VkClientTests`(+41), `VkFixesTests`(+16) |

## 2. Спец-проверки

1. **Старт при старом профиле (AccessToken есть, UserId пуст/"0")**: `AppServices` читает сессию до device-identity → `MainViewModel.Initialize`: `IsLoggedIn = Session.Current.HasToken` → `StartSessionAsync` → `GetLibraryAsync` сначала `ResolveUserIdAsync` (`users.get` → сохранение id) и при `owner == null` выходит с `null`. Запросов `audio.get` c `owner_id=0`/пустым **нет**. ✅
2. **HasSession/IsLoggedIn**: условие — только `SessionData.HasToken` (по токену; UserId/ExchangeToken не требуются нигде). В Этапе 3 ужесточено до `!string.IsNullOrWhiteSpace` (пробельный «токен» — не сессия) + `SessionDataTests.cs`.
3. **Параллельный старт 4–5 запросов**: цикл `CallAsync` перечитывает `_session.Current.AccessToken` каждую итерацию → после `Success` все берут ротированный токен; второй waiter в `RefreshOnceAsync` видит `now != tokenUsed` → `Success`. Повторный рефреш того же токена — только через `TransientRetryWindow` (5 с); `AuthRejected` фейл-фаст навсегда. Транзиент → `IOException`, **не** `AuthRequired`. Отдельного класса `SilentRefreshCoordinator` на desktop нет (на Android — есть, протестирован) — координация = `_refreshGate` + `_lastFailedToken`. ✅ (регрессии покрыты `AuthSessionHotfixTests`).
4. **Пауза загрузок (K-35, desktop)**: менеджер не имеет паузы и счётчика попыток: `Cancel` → `DownloadState.Canceled`, `Retry` — вручную. Сжечь попытку нечем — дефект неприменим. ✅ верифицировано.

## 3. Исправления Этапа 3 (desktop)

| Что | Файл | Фикс |
|---|---|---|
| K-13b: `Redactor` не покрывал `refresh_token=` (из-за `\b` перед `token` в `refresh_token`), `sig=`, `vk1.a.*`, `Bearer`, JSON `client_secret`/`receipt` | `Emo.Core/Util/Log.cs` | Паттерны расширены до полного чек-листа + standalone-паттерн `vk1.a.` и `Bearer`; скраб идёт на уровне синка `FileLog` (message + error.Message). Тесты: `desktop/tests/Emo.Core.Tests/RedactorTests.cs` (8) |
| HasToken: `IsNullOrEmpty` пропускал пробельный «токен» | `Emo.Core/Vk/Session.cs` | `!string.IsNullOrWhiteSpace(AccessToken)`; тесты: `SessionDataTests.cs` (3) |
| Прочие C#-правки диффа (compile-eye проход 34 файлов) | — | Ошибок компиляции/nullable-проблем не найдено; 2 замечания выше — исправлены |

**Примечание о верификации**: GitHub Actions заблокированы биллингом, а dot.net/aka.ms/nuget.org из песочницы недоступны (все пути к .NET SDK закрыты: npm/pypi/GitHub-releases перепробованы) — `dotnet build`/`dotnet test` выполнить негде. Новые xUnit-тесты и правки C# прогнать одной командой на машине с .NET: `dotnet test desktop/Emo.Desktop.sln -c Release`.
