# DEVICE.md — Справочник по физическому устройству (для разработки task-manager)

Документ описывает конкретный телефон, подключённый по ADB, на котором будет
разрабатываться и тестироваться приложение-«диспетчер задач» (монитор процессов /
ресурсов, Android-аналог Task Manager). Главный акцент — на ROOT-доступе, потому что
без root полноценный диспетчер задач на современном Android почти невозможен.

Все значения ниже сняты с **реального устройства** командами ADB (только чтение,
без изменения системы). Команды и имена свойств намеренно оставлены в оригинале.

---

## 0. Как вызывать adb (важный нюанс окружения)

`adb` **не лежит в PATH** на этой машине. Всегда вызывайте по полному пути.

PowerShell:
```powershell
$adb = "C:\Users\Miia\AppData\Local\Android\Sdk\platform-tools\adb.exe"
& $adb devices -l
& $adb shell <команда>
```

Подключённое устройство (вывод `adb devices -l`):
```
ZY22G2TWKM   device product:halo model:Lenovo_L71091 device:halo transport_id:9
```
Серийный номер устройства: `ZY22G2TWKM`. Если подключено несколько устройств,
адресуйте это явно: `& $adb -s ZY22G2TWKM shell ...`.

Замечания по PowerShell при работе с native exe (`adb.exe`):
- Не используйте `2>$null` / `2>&1` на native-командах — в Windows PowerShell 5.1
  это оборачивает stderr в ErrorRecord и портит вывод.
- Конвейер `& $adb shell ... | Select-Object -First N` часто завершает native-процесс
  раньше времени и даёт `Exit code 255`/`SIGPIPE`. Это **не ошибка устройства** —
  данные уже получены. Для надёжности фильтруйте на стороне устройства
  (`head`, `grep` внутри `adb shell`), а не в PowerShell.
- Для вложенных кавычек в `su -c 'magisk --sqlite "..."'` экранируйте через
  backtick: `& $adb shell "su -c 'magisk --sqlite \`"SELECT ...\`"'"`.

---

## 1. Идентификация устройства

| Свойство (`getprop`) | Значение |
|---|---|
| `ro.product.model` | `Lenovo L71091` |
| `ro.product.manufacturer` | `Lenovo` |
| `ro.product.device` | `halo` (кодовое имя) |
| `ro.product.brand` | `Lenovo` |
| `ro.build.version.release` | `12` (Android 12) |
| `ro.build.version.sdk` | `32` (API level 32, Android 12L) |
| `ro.build.display.id` | `L71091_CN_SECURE_USER_Q00041.0_S_ZUI_14.0.772_ST_230301` |
| `ro.com.zui.version` | `14.0` |
| `ro.build.type` | `user` |
| `ro.build.tags` | `release-keys` |
| `ro.product.cpu.abi` | `arm64-v8a` |
| ядер CPU (`nproc`) | `6` |
| RAM (`/proc/meminfo` MemTotal) | `15530272 kB` ≈ **15.5 ГБ** |

Это **Lenovo Legion** игровой телефон (`ro.zui.product.gamephone=true`,
`ro.lenovo.servicenum=t.me/legion_y70`). Прошивка китайская (`ro.lenovo.region=prc`),
оболочка **ZUI 14.0** поверх Android 12.

Сборка-fingerprint:
```
Lenovo/halo/halo:12/SKQ1.220519.001/14.0.772_230301:user/release-keys
```

ZUI/Lenovo-специфичные свойства, важные для диспетчера задач:
```
[persist.debug.lenovo_app_freeze]: [true]      <- Lenovo замораживает фоновые приложения
[ro.config.zuifreeform_enabled]: [true]        <- freeform-окна (мультиоконность ZUI)
[persist.vendor.camera.packagename]: [com.zui.uface]
[ro.config.zui.sfingerprint.type]: [gf_4]      <- сканер отпечатка
```

---

## 2. ROOT-статус (самое важное)

### Вывод: устройство **РУТОВАНО через Magisk**, несмотря на user-сборку.

Доказательства:
```
$adb shell su -c id
  -> uid=0(root) gid=0(root) groups=0(root) context=u:r:magisk:s0   (exit=0)

$adb shell which su
  -> /product/bin/su

$adb shell ls /data/adb/magisk
  -> Permission denied   (каталог существует, но недоступен shell-пользователю -> признак Magisk)
```

Версия Magisk:
```
$adb shell su -c 'magisk -V'   -> 30700
$adb shell su -c 'magisk -v'   -> 30.7:MAGISK:R
$adb shell su -c 'magisk --path' -> /debug_ramdisk   (современный tmpfs-монтаж)
```

Конфигурация Magisk (`magisk --sqlite "SELECT * FROM settings"`):
```
key=zygisk|value=1      <- Zygisk включён
key=denylist|value=1    <- DenyList включён (enforced)
key=bootloop|value=0
```
DenyList enforced подтверждается и через `magisk --denylist status` -> `Denylist is enforced`.

Приложение-менеджер Magisk **скрыто** (репакеджено под случайным package name —
в `pm list packages` нет ни `magisk`, ни `superuser`). Это штатная практика для
обхода детекта рута.

### Признаки production-сборки (root живёт «сверху»)

```
ro.debuggable = 0          <- НЕ debuggable-сборка
ro.secure = 1
ro.build.type = user
ro.build.tags = release-keys
getenforce -> Enforcing     <- SELinux в Enforcing, не Permissive
ro.boot.verifiedbootstate = green
ro.boot.flash.locked = 1    <- загрузчик ЗАблокирован (root через patched boot, не unlock)
```

### `adb root` НЕ работает

```
$adb root
  -> adbd cannot run as root in production builds
$adb shell id   (после)
  -> uid=2000(shell) ... context=u:r:shell:s0   (по-прежнему shell)
```
То есть **перезапустить adbd под root нельзя**. Root доступен ТОЛЬКО через бинарь
`su` (Magisk). Любая привилегированная команда оборачивается в `su -c '...'`.

### Как выдаётся root (политика грантов)

Magisk хранит политику в таблице `policies` (`magisk --sqlite "SELECT * FROM policies"`).
`policy=2` = **allow** (выдан), `policy=1` = **deny**. Фрагмент:
```
uid=2000|policy=2|until=0|logging=1|notification=1   <- shell (ADB) АВТО-РАЗРЕШЁН
uid=10099|policy=1 ...   <- этому приложению root запрещён
uid=10237|policy=2 ...   <- этому разрешён
... (множество app-uid с policy=2)
```
Ключевой момент: **uid=2000 (shell) имеет policy=2** — поэтому `su -c id` из ADB
отрабатывает без интерактивного запроса. Команды через `adb shell su -c '...'`
получают root молча.

### Как приложение запрашивает root неинтерактивно

Обычное приложение (не shell) при первом `Runtime.exec("su")` / `ProcessBuilder("su","-c",...)`
вызывает у Magisk **интерактивный диалог** выдачи root (если uid ещё не в `policies`).
После того как пользователь нажал «Grant», запись `uid=<app>|policy=2` сохраняется
в БД и последующие вызовы `su` молчат. Неинтерактивного способа «само-выдать» root
нет — первое разрешение всегда даёт пользователь через диалог Magisk. Практика для
task-manager:
1. На старте выполнить `su -c id` и проверить `uid=0` — это и есть проверка/запрос рута.
2. Держать один долгоживущий `su`-процесс и слать в его stdin команды (быстрее, чем
   спавнить `su` на каждую операцию).
3. Учитывать DenyList: если ваш пакет окажется в DenyList, `su` будет недоступен —
   не попадайте туда.

### Практический итог: что может task-manager С рутом и БЕЗ

| Возможность | Без root (обычное приложение) | С root (`su`) |
|---|---|---|
| Видеть список ВСЕХ процессов | **НЕТ** (Android 8+ `getRunningAppProcesses()` возвращает только себя) | **ДА** (читать `/proc`, `ps -A`) |
| Читать `/proc/<pid>/maps`, `/smaps_rollup`, `/fd` чужого процесса | НЕТ | **ДА** |
| Убить чужой процесс | НЕТ (только `killBackgroundProcesses` своего/ограниченно) | **ДА** (`kill <pid>`, `am force-stop <pkg>`) |
| `dumpsys`-данные | частично (нужны спец. разрешения / shell) | **ДА** полностью |
| Точная CPU/IO статистика по чужому pid | НЕТ | **ДА** |

Вывод: на ЭТОМ устройстве полноценный диспетчер задач **реализуем только через root**
(`su`). Без рута — это «список своего процесса + UsageStats», не более.

---

## 3. Инспекция процессов / задач (ядро диспетчера)

### `ps -A` — список процессов
Работает **из-под shell** (ADB shell входит в группу `readproc`, gid 3009 — см. ниже),
видит ВСЕ процессы. Всего на момент снятия: **739 строк**.

Формат колонок (toybox `ps` на этом ZUI):
```
USER   PID  PPID   VSZ   RSS  WCHAN  ADDR  S  NAME
root     1     0  ...   7864  0      0     S  init
system 2143  1154  ...  799400 ...        S  system_server
u0_a74 3232  1154  ...  391776 ...        S  com.android.systemui
u0_a51 5350  1154  ...  159856 ...        S  com.zui.uface
u0_a781 9074 1154  ...  265692 ...        S  com.vkontakte.music
```
Полезные варианты: `ps -A -o PID,USER,RSS,NAME`, `ps -A -o PID,PPID,RTPRIO,NAME`.
`PPID=1154` у app-процессов — это zygote.

ВАЖНО про идентичность shell-пользователя (`adb shell id`):
```
uid=2000(shell) gid=2000(shell) groups=2000(shell),1004(input),1007(log),1011(adb),
1015(sdcard_rw),1028(sdcard_r),1078(ext_data_rw),1079(ext_obb_rw),3001(net_bt_admin),
3002(net_bt),3003(inet),3006(net_bw_stats),3009(readproc),3011(uhid),3012(readtracefs)
context=u:r:shell:s0
```
`3009(readproc)` — поэтому из ADB shell видно базовое `/proc/<pid>`. **Но обычное
приложение в эту группу не входит** — отсюда и ограничения для не-root приложения.

### `dumpsys activity processes` — oom_adj / состояние процесса
Доступно, выдаёт богатую информацию по каждому процессу. Пример (фрагмент по YouTube):
```
*APP* UID 10532 ProcessRecord{... 26085:com.google.android.youtube/u0a532}
  oom adj: max=1001 curRaw=200 setRaw=200 cur=200 set=200
  mCurSchedGroup=2 setSchedGroup=2
  curProcState=4 mRepProcState=4 setProcState=4
  lastPss=560MB lastSwapPss=129MB lastRss=554MB  trimMemoryLevel=0
```
Отсюда берутся oom_adj (приоритет/важность), procState и PSS — то, что нужно
для классификации «передний план / сервис / кэш».

### `top` — CPU/память по процессам
Бинарь: `/system/bin/top` (toybox **0.8.4-android**). `busybox` НЕ установлен.
Рабочий вызов (топ-5 по CPU): `top -n 1 -m 5 -s 6`.
Колонки: `PID USER PR NI VIRT RES SHR S[%CPU] [%MEM] TIME+ ARGS`.

ВНИМАНИЕ: `top` выводит ANSI escape-последовательности (`[H[J[?25l...`) даже с `-q`.
Для парсинга в приложении **НЕ скрейпьте `top`** — читайте `/proc/<pid>/stat`
(поля utime/stime для CPU) напрямую и считайте дельту между замерами.

Пример живой выдачи (топ по RES):
```
2143 system     system_server   670M
7616 com.bybit  ...             552M
3232 com.android.systemui       391M
9074 com.vkontakte.music        ...
```

### Память
- `cat /proc/meminfo`:
  ```
  MemTotal: 15530272 kB   MemFree: 754732 kB   MemAvailable: 6121396 kB
  Cached: 5200356 kB   SwapCached: 11168 kB
  ```
- `dumpsys meminfo` — сводка «Total RSS by process» (работает из shell):
  ```
  771,712K: system (pid 2143)
  569,520K: com.google.android.youtube
  410,328K: com.android.systemui
  271,020K: com.vkontakte.music
  250,584K: com.zui.safecenter      <- ZUI «оптимизатор», см. §5
  ```
- `dumpsys meminfo <pkg>` — детальная разбивка PSS/heap по конкретному пакету.

### Батарея — `dumpsys battery` (работает из shell)
```
AC powered: false   USB powered: true   Wireless powered: false
status: 2 (charging)   health: 2 (good)   level: 55   scale: 100
voltage: 4013 (мВ)   temperature: 270 (= 27.0 °C)   technology: Li-ion
Max charging current: 900000   Charge counter: 2453472
```

### Per-app — `dumpsys package <pkg>`
Работает из shell. Пример полей для нашего приложения `com.vkontakte.music`:
```
userId=10781   primaryCpuAbi=arm64-v8a
versionCode=1 minSdk=24 targetSdk=34   versionName=1.0
flags=[ DEBUGGABLE HAS_CODE ALLOW_CLEAR_USER_DATA ALLOW_BACKUP ]
firstInstallTime=2026-05-22 17:23:12   lastUpdateTime=2026-05-24 01:11:54
```

### Доступ к `/proc/<pid>` — ГРАНИЦА root vs shell (критично)

Из-под **shell** (ADB) ЧИТАЕТСЯ для чужого процесса (на примере `com.zui.uface`, pid 5350):
```
/proc/5350/cmdline        -> com.zui.uface
/proc/5350/oom_score_adj  -> -800
/proc/5350/stat           -> 5350 (com.zui.uface) S 1154 1154 ... (utime/stime доступны)
/proc/5350/status         -> Name/State/Tgid/Uid/VmRSS и т.д.
```
Из-под **shell** ЗАПРЕЩЕНО (Permission denied), нужен **root**:
```
/proc/5350/maps           -> Permission denied  (root: читает)
/proc/5350/smaps_rollup   -> Permission denied  (root: читает — точная память)
/proc/5350/fd             -> Permission denied  (root: ls показывает дескрипторы)
```
Итог: базовая статистика (cmdline/stat/status/oom_score_adj) — без root (из shell).
Детальная память (smaps), карты памяти и открытые файлы чужого процесса — **только root**.

Напоминание: обычное **приложение** (не shell, не root) изолировано sandbox-ом и
видит в `/proc` фактически только себя. Поэтому таблица из §2 актуальна именно для
конечного приложения, а данные выше про shell показывают границу прав.

---

## 4. Ограничения API / разрешения для приложения-диспетчера

Android **12 / API 32**. Что это значит:

- **`ActivityManager.getRunningAppProcesses()` (Android 8+, API 26+)** возвращает
  ТОЛЬКО собственный процесс приложения. Перечислить чужие процессы штатным API
  нельзя. Это главное ограничение «честного» диспетчера задач.
- **`QUERY_ALL_PACKAGES`** (Android 11+, API 30+): без него `PackageManager` видит
  ограниченный набор пакетов (package visibility). Для диспетчера нужно объявить
  это разрешение (и быть готовым к политике Google Play, но здесь APK ставится
  напрямую/через ADB, не из Play — ограничение не страшно).
- **`PACKAGE_USAGE_STATS`** (`UsageStatsManager`): сервис `usagestats` на устройстве
  присутствует (`service check usagestats -> found`). Это appops-разрешение,
  выдаётся пользователем вручную в Настройках («Доступ к данным об использовании»)
  или через ADB: `appops set <pkg> GET_USAGE_STATS allow`. Даёт «недавно
  использованные приложения» и грубую активность — НЕ список процессов и НЕ CPU.
- **`killBackgroundProcesses(pkg)`** требует `KILL_BACKGROUND_PROCESSES`, но на
  практике лишь просит систему прибрать фон конкретного пакета — это НЕ
  принудительный kill и часто игнорируется. Полноценно убить чужой процесс штатно
  нельзя.

Что разблокирует ROOT (через `su`):
- Полный обход sandbox: чтение всего `/proc` (см. §3).
- Принудительная остановка: команды доступны (`cmd activity help`):
  ```
  force-stop [--user <USER_ID> | all | current] <PACKAGE>
  kill [--user <USER_ID> | all | current] <PACKAGE>
  kill-all
  ```
  Использование: `su -c 'am force-stop <pkg>'` или `su -c 'kill -9 <pid>'`.
- Доступ к `dumpsys`/`cmd` без отдельных permission-проверок.

Рекомендация: строить диспетчер вокруг root-пути (`su` → парсинг `/proc` →
`am force-stop`/`kill`), а UsageStats/PackageManager использовать как fallback и
для имён/иконок пакетов.

---

## 5. ZUI/Lenovo: агрессивное управление фоном (известные акторы)

Свойство `persist.debug.lenovo_app_freeze=true` подтверждает: Lenovo/ZUI **замораживает
фоновые приложения**. Это напрямую бьёт по фоновому сервису диспетчера задач —
его самого могут заморозить/убить.

Системные/вендорные пакеты, влияющие на фон (из `pm list packages`):
- **`com.zui.safecenter`** — «центр безопасности»/оптимизатор ZUI (на момент снятия
  жил с RSS ~250 МБ). Чистит/убивает фоновые процессы, управляет автозапуском.
- **`com.lenovo.hyperengine`** — игровой «движок» производительности; в game-режиме
  может душить фон ради FPS.
- **`com.zui.uface`** — Lenovo Face Unlock. По прошлому опыту отладки на этом
  устройстве **долбит camera HAL** (постоянно держит/дёргает камеру) — заметный
  фоновый актор, часто всплывает в логах и списке процессов (pid 5350, oom_score_adj=-800,
  т.е. высокий приоритет — система держит его живым).
- **`com.android.systemui`** — системный UI (pid 3232). Штатный, но крупный
  постоянный процесс; не путать с приложениями пользователя.
- Прочее ZUI: `com.lenovo.lsf` (Lenovo service framework), `com.zui.deviceidservice`,
  `com.lenovo.leos.cloud.sync` и т.д.

Практические следствия для разработки:
- Собственный foreground-сервис диспетчера нужно защищать от заморозки: запросить
  отключение оптимизации батареи, и/или добавить пакет в исключения ZUI вручную.
- При тестировании «убийства» процессов ZUI safecenter может конкурировать с вашим
  приложением, перезапуская/убивая процессы независимо — учитывайте шум в данных.

---

## 6. ADB-шпаргалка (только чтение, безопасные диагностические команды)

```powershell
$adb = "C:\Users\Miia\AppData\Local\Android\Sdk\platform-tools\adb.exe"

# --- устройство / идентификация ---
& $adb devices -l
& $adb shell getprop ro.build.version.sdk          # API level
& $adb shell getprop | Select-String -Pattern "zui|lenovo"   # ZUI-свойства

# --- root ---
& $adb shell su -c id                              # проверка рута (ждём uid=0)
& $adb shell which su                              # /product/bin/su
& $adb shell su -c 'magisk -V'                     # версия Magisk (30700)

# --- процессы ---
& $adb shell ps -A                                 # все процессы (739 шт.)
& $adb shell ps -A -o PID,USER,RSS,NAME
& $adb shell top -n 1 -m 10 -s 6                   # топ-10 по CPU (ANSI-мусор!)
& $adb shell dumpsys activity processes            # oom_adj / procState / PSS
& $adb shell cat /proc/<pid>/stat                  # CPU-тики (из shell — ок)
& $adb shell su -c 'cat /proc/<pid>/smaps_rollup'  # точная память (нужен root)

# --- память / батарея ---
& $adb shell cat /proc/meminfo
& $adb shell dumpsys meminfo                        # Total RSS by process
& $adb shell dumpsys meminfo <pkg>
& $adb shell dumpsys battery
& $adb shell getenforce                             # Enforcing

# --- пакеты ---
& $adb shell pm list packages
& $adb shell dumpsys package <pkg>

# --- скриншот / UI-автоматизация (см. §7 про масштаб 2x!) ---
& $adb shell wm size                                # 1080x2400
& $adb shell wm density                             # 480
& $adb shell screencap -p /sdcard/_s.png; & $adb pull /sdcard/_s.png .\shot.png; & $adb shell rm /sdcard/_s.png
& $adb shell input tap <X> <Y>                      # X,Y в РЕАЛЬНЫХ пикселях (1080x2400)
& $adb shell input swipe 540 1800 540 500 300       # свайп (ф線г-скролл)
& $adb shell input keyevent KEYCODE_BACK

# --- сборка/установка приложения EMO (этот репозиторий) ---
.\gradlew.bat assembleDebug                          # APK -> app\build\outputs\apk\debug\app-debug.apk
& $adb install -r app\build\outputs\apk\debug\app-debug.apk
& $adb shell am force-stop com.vkontakte.music
& $adb shell monkey -p com.vkontakte.music -c android.intent.category.LAUNCHER 1

# --- ИЗ-ПОД ROOT (изменяющие — только в реальном продукте, НЕ при разведке) ---
& $adb shell su -c 'am force-stop <pkg>'            # принудительный стоп
& $adb shell su -c 'kill -9 <pid>'                  # убить процесс
```

---

## 7. UI-автоматизация и скриншоты (нюансы тестирования)

При прогоне UI-тестов / отладке экранов через ADB на этом устройстве выявлены
важные практические особенности:

### МАСШТАБ КООРДИНАТ 2× — главный подвох

- Физическое разрешение экрана: **1080×2400** (`wm size`), density **480** (`wm density`).
- НО `screencap -p` отдаёт PNG в размере **540×1200** (ровно **половина**).
- Значит координаты, снятые «на глаз» с такого скриншота, нужно **умножать на 2**
  перед подачей в `input tap X Y`. `input` работает в РЕАЛЬНЫХ пикселях (1080×2400),
  а скриншот — в 540×1200.
- Пример: кнопка в правом верхнем углу видна на скриншоте в районе `x≈513, y≈106`
  → реальный тап `input tap 1026 212`. Тап по координатам скриншота (513,106)
  промахивается — это была повторяющаяся ошибка при автоматизации.
- Практика: либо тапайте по `2×` координатам скриншота, либо снимайте экран в
  реальном масштабе и считайте оттуда.

### Скриншот → чтение

```powershell
& $adb shell screencap -p /sdcard/_s.png
& $adb pull /sdcard/_s.png C:\WORKS\kate2\_shot.png
& $adb shell rm /sdcard/_s.png
```
`pull` может писать в stderr строку «1 file pulled» — в PowerShell 5.1 это даёт
`NativeCommandError`/ненулевой `$?`, но файл получен. Не считайте это сбоем.

### Нестабильность USB-подключения

- Устройство **часто отваливается от ADB** (`adb devices` пустеет) — особенно после
  перезагрузок, разблокировки экрана и долгих сессий. Это не баг приложения.
- Симптом при установке: `adb: no devices/emulators found` / `failed to run abb_exec: closed`.
- Всегда проверяйте `& $adb devices` ПЕРЕД install/тестом. Если пусто — переподключить
  кабель, проверить отладку по USB, при необходимости `& $adb kill-server; & $adb start-server`.
- Следствие: нельзя полагаться, что «собрал → установилось». После сборки сверяйтесь
  с `dumpsys package <pkg> | Select-String lastUpdateTime`, чтобы убедиться, что на
  устройстве именно ваш свежий APK, а не старый (частая путаница «фикс не виден»).

### Камера / фонарик (повторяющийся фоновой актор)

- `com.zui.uface` (Face Unlock) циклически дёргает camera HAL (DISCONNECT/CONNECT по
  10 раз в минуту при активном экране — видно в `dumpsys media.camera`). На ZUI camera
  и torch часто делят один HAL session, поэтому **фонарик в шторке SystemUI может
  «зависать»**, пока uface держит камеру. Лечится force-stop `com.zui.uface` или
  отключением Face Unlock. К нашему приложению отношения не имеет (EMO камеру не трогает).

---

## 8. Краткое резюме

- **Модель:** Lenovo L71091 (Legion, кодовое имя `halo`), оболочка ZUI 14.0.
- **Android / API:** Android 12, API level 32. arm64-v8a, 6 ядер, 15.5 ГБ RAM.
- **Root:** ДА — Magisk 30.7 (Zygisk + DenyList включены). user-сборка,
  загрузчик заблокирован, SELinux Enforcing — root живёт «сверху» через `su`.
  Shell-uid (2000) авто-разрешён (policy=2), `su -c '...'` из ADB работает молча.
- **`adb root`:** НЕ работает (`adbd cannot run as root in production builds`).
  Привилегии только через бинарь `su` (`/product/bin/su`).
- **Главное ограничение для task-manager:** без root приложение НЕ видит чужие
  процессы (`getRunningAppProcesses()` с Android 8+ отдаёт только себя) и не может
  их убивать. Полноценный диспетчер реализуем ТОЛЬКО через root — парсинг `/proc`
  под `su` + `am force-stop`/`kill`. Плюс ZUI (`com.zui.safecenter`,
  `lenovo_app_freeze`) агрессивно душит фон, что мешает и наблюдению, и работе
  самого сервиса.
- **UI-тесты (§7):** скриншот `screencap` в 540×1200, а экран 1080×2400 — координаты
  для `input tap` умножать на **2**. USB-подключение нестабильно: всегда проверять
  `adb devices` и `lastUpdateTime`, чтобы не тестировать старый APK.
- **Второе тестовое устройство:** Samsung **S10e** (Android 12) — упоминалось при
  отладке хранилища (`/sdcard/EMO/` не создавалась без `MANAGE_EXTERNAL_STORAGE`).
  Точные `getprop` с него не снимались; при работе с ним сверяйтесь по факту.
