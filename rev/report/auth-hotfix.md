# Хотфикс авторизации/сессии — отчёт (PR #6, `bff65fb`)

Дата: 2026-11-12. Ветка: `arena/1b232b28-kate2` от `ec652482` (Пачки 1–3).

## Симптом
Со старым валидным файлом сессии старая версия сразу входила в аккаунт; новая
(после K-04/K-05/K-19/K-20) видела сессию и тут же выкидывала на логин.

## Причины и исправления (Android `app/` + десктоп `desktop/Emo.Core`, зеркально)

1. **Затирание ротатора.** `UserSession.setTokens` стирал `vk_exchange_token`,
   когда рефреш приносил только `access_token` (пустой `exchangeToken`). Все
   дальнейшие рефрешы падали в FCM-путь и заканчивались логином при живой
   сессии. Теперь пустой входящий ротатор НИКОГДА не затирает сохранённый;
   удаление только при `clear()`/выходе или входе другого `userId`.
   Таблица решений вынесена в `SessionTokens` (чистый, тестируемый класс).

2. **Нет single-flight и нет различения fatal/transient при коде 5.**
   Параллельные стартовые запросы (`users.get` + библиотека) получали код 5 и
   по очереди запускали рефреш; ПРОВАЛ рефреша — включая сетевой таймаут —
   вызывал `AuthRequired` и переход на логин.
   - Android: `SilentRefreshCoordinator` — одиночный рефреш под мьютексом на
     весь пул; исход первого запросчика переиспользуется остальными (ротация
     распознаётся по идентичности токена). Память вердиктов: AuthRejected —
     бессрочно для того же токена, Transient — окно 5 с.
   - Desktop: `ITokenRefresher.RefreshAsync` → `RefreshResult
     {Success, TransientFailure, AuthRejected}`; `VkTokenRefresher`
     классифицирует (транспорт vs отказ VK); `VkApiClient` кидает `IOException`
     при Transient (TryCallAsync → null, кэш остаётся) и ТОЛЬКО при
     AuthRejected зовёт `AuthRequired`; `_lastFailedToken` хранит вердикт
     (fatal — бессрочно, transient — окно).
   - Итог: на экран логина — ТОЛЬКО подтверждённый отказ авторизации; сетевой
     сбой сохраняет сессию и повторяется позже.

3. **Порядок FormBody.** `VkApiRequest.formParams` (и десктоп
   `BuildSignedParams`) отдают параметры в том же отсортированном порядке, по
   которому считан `sig` — тело едет ровно как подписано.

4. **Десктоп-логин** (`VkAuthClient`) при том же `userId` не затирает
   `ExchangeToken`, если сервер не прислал новый (зеркало `SessionTokens`).

## Тесты
- JVM-харнесс: **141/141 PASS** (база 130 + 11 новых; gson self-test PASS).
  Сценарий задачи: `SilentRefreshCoordinatorTest.parallelStartupRequests_
  singleFlightRefresh_keepsExchange_andStaysLoggedIn` — 5 параллельных →
  ровно 1 рефреш → `exchange_token` не затёрт → пользователь в аккаунте.
  Также: transient ≠ fatal (+TTL), fail-fast AuthRejected, ротация при
  конкуренте, `SessionTokensTest`, тест порядка FormBody (MD5-векторы не тронуты).
- Desktop xUnit: существующие сюиты переведены на `RefreshResult`; новые
  `AuthSessionHotfixTests`: параллельный бёрст → 1 рефреш → ротатор жив;
  transient не кидает на логин; fatal — единственный путь на логин; форма
  в подписанном сортированном порядке; round-trip файла сессии сохраняет
  `ExchangeToken`.
- CI: **заблокировано на уровне аккаунта GitHub** — «recent account payments
  have failed or your spending limit needs to be increased. Please check the
  'Billing & plans' section in your settings». Джобы не стартуют ни на одном
  ране (43581099250, 43581353225). Нужно: GitHub → Settings → Billing & plans
  → исправить оплату/лимит, затем Re-run всех джоб PR #6.

## Файлы
- Новые: `app/src/main/java/com/katplus/app/data/session/SessionTokens.kt`,
  `SilentRefreshCoordinator.kt`; `app/src/test/.../session/SessionTokensTest.kt`,
  `SilentRefreshCoordinatorTest.kt`; `desktop/tests/Emo.Core.Tests/AuthSessionHotfixTests.cs`.
- Изменены: `UserSession.kt`, `MusicRepositoryImpl.kt` (single-flight +
  классификация, оба catch TokenInvalid), `VkApiRequest.kt` (sorted form),
  `desktop/.../VkApiClient.cs`, `VkTokenRefresher.cs`, тесты
  `VkApiRequestTest.kt`, `VkClientTests.cs`, `VkFixesTests.cs`,
  `rev/tools/jvm/run-jvm-tests.sh`.
- Не тронуты: `VkAuthRefreshClient.kt`, MD5-векторы, `vk_tls_spoof`,
  `RemoteLogShipper`, `portHlsTrack`, `fun playTrack`, логика main.go.
