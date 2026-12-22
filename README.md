<p align="center"><img src="docs/hero.jpg" alt="Щит AI: VPN, который сам находит рабочий сервер. Главный экран и настройки приложения" width="100%"></p>

<p align="center">
  <img src="https://img.shields.io/badge/Android-10%2B-34D399?logo=android&logoColor=white&labelColor=0D1117" alt="Android 10+">
  <img src="https://img.shields.io/badge/ядро-Rust-34D399?logo=rust&logoColor=white&labelColor=0D1117" alt="Ядро на Rust">
  <img src="https://img.shields.io/badge/интерфейс-Compose-34D399?logo=jetpackcompose&logoColor=white&labelColor=0D1117" alt="Интерфейс на Compose">
  <a href="LICENSE"><img src="https://img.shields.io/badge/лицензия-MIT-34D399?labelColor=0D1117" alt="Лицензия MIT"></a>
</p>

<p align="center">
  Форк <a href="https://github.com/gtx225/AvtoShield">АвтоЩита</a> от <a href="https://github.com/gtx225">gtx225</a>.<br>
  Ставится рядом с оригиналом, удачное предлагается обратно.
</p>

## Чем отличается

| Возможность | Что это даёт |
|---|---|
| 🔁 **Замена сервера на лету** | Сервер замолчал — тот же запрос уходит через запасной. Приложение видит одно соединение. |
| 🔎 **Поиск среди сотен серверов** | Учитываются оператор, белые списки и мосты. Самый быстрый выбирается сам. |
| 🇷🇺 **Российское — напрямую** | Сайты и приложения из РФ идут мимо VPN. Если сайт напрямую молчит, только он уходит через сервер. |
| 👻 **Прозрачный режим** | С root Android не видит VPN: ни значка, ни предупреждений в приложениях. |
| 📱 **Виджет** | Кнопка, сервер, время, скорость и трафик. Одиннадцать раскладок под любой размер. |
| 📶 **Подбор диапазона LTE** | На MediaTek с root приложение пробует все диапазоны модема и оставляет самый быстрый. |
| 👨‍👩‍👧 **Подписки без головной боли** | Добавление через «Поделиться», понятные ответы провайдера, закончившаяся подписка не мешает остальным. |

## Новое ядро на Rust

Прежнее ядро на Go переписано поверх [xray-rust](https://github.com/aimalygin/xray-rust): маршруты, замена серверов, DNS, обход DPI и раздача VPN.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/bench-dark.svg">
  <img src="docs/bench-light.svg" alt="Go против Rust: 120 МБ — 6,7 и 4,0 с процессора; 40 страниц — 1,6 и 1,0 с; память в покое — 37 и 17 МБ; память при падающих серверах — 60 и 20 МБ" width="760">
</picture>

Скорость загрузки, время открытия сайтов и скорость замены сервера у ядер одинаковые: выигрыш в процессоре и памяти, то есть в батарее.

<details>
<summary>Как измерялось</summary>

Один телефон (TECNO Pova 4, Helio G99, Android 16), один сервер VLESS Reality Vision в локальной сети, ядра по очереди, каждое в отдельном процессе без интерфейса приложения. Процессор — время ядра и системы на процесс, память — `VmRSS`. Первые три строки — среднее двух прогонов, последняя — замер после серии отказов из таблицы ниже.

</details>

## Когда серверы падают

Проверено на телефоне: рабочие серверы нарочно останавливались посреди работы.

| Что случилось | Что почувствует приложение |
|---|---|
| Сервер замолчал | первые две страницы за 1–3 с, дальше обычные 50 мс |
| Сервер отказывает в соединении | ничего: замена сразу |
| Молчат два сервера из трёх, полминуты подряд | открылись все соединения до единого, половина — быстрее 0,5 с |
| Молчат все серверы | ошибка через 12 с, а не вечное ожидание; после оживления всё открывается сразу |
| Сервер замер на 4 с посреди загрузки 60 МБ | загрузка доходит до конца |
| Wi‑Fi сменился на мобильную сеть | старые соединения закрываются сразу, новые открываются через несколько секунд |

Ещё 49 видов серверов проверены загрузкой файла и UDP против настоящего Xray: VLESS, VMess, Trojan, Shadowsocks поверх TCP, WebSocket, gRPC, XHTTP, HTTPUpgrade, с TLS и Reality.

## Как это работает

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/flow-dark.svg">
  <img src="docs/flow-light.svg" alt="Соединения приложений приходят в ядро. Российское идёт напрямую, YouTube и Discord через обход DPI, остальное через сервер. Замолчавший сервер заменяется запасным, а сайт, который не отвечает напрямую, открывается через сервер." width="760">
</picture>

## Сборка

Нужны JDK 17+, Android SDK, NDK r26d и Rust с целью `aarch64-linux-android`.

```bash
# Ядро: скачает xray-rust, наложит наши изменения и соберёт библиотеки
core-rs/build_android.sh

# Тесты ядра: серверы молчат, отказывают и оживают
(cd core-rs && RUSTFLAGS="--cap-lints warn" cargo test)

# Тесты приложения и APK
./gradlew testDebugUnitTest assembleRelease -PpersonalApp
adb install -r app/build/outputs/apk/release/app-release.apk
```

APK подписывается отладочным ключом того компьютера, где собран. С `-PpersonalApp` приложение называется «Щит AI» (`ru.avtoshield.vpn.plus`) и не трогает оригинал.

<details>
<summary><b>Подробно: возможности</b></summary>

1. **Индивидуальный маршрут и сервер для каждого приложения**
   - Одно ядро на **xray-rust** с множеством загруженных серверов + userspace-стек TCP/IP (`TUN`).
   - Определение владельца каждого TCP/UDP-соединения через `ConnectivityManager.getConnectionOwnerUid` + извлечение TLS SNI / HTTP Host и кеш DNS IP→домен.
   - Двумерная матрица самообучения `(packageName, routeId) -> ScoreRecord` (отдельные баллы, задержки, кулдауны и статистика для каждого приложения).
   - Лестница выбора маршрута:
     1. Ручное правило пользователя (`Авто` / `Всегда DIRECT` / `TLS-тюнинг` / `Авто-VPN` / `Свой сервер` / `Блокировать`).
     2. Исключения LAN (`10/8`, `172.16/12`, `192.168/16`) и Tailscale (`100.64/10`) — всегда `DIRECT`.
     3. Локальные сервисы и домены (VK, MAX, Госуслуги, банки, `.ru/.рф`) — сначала `DIRECT`.
     4. Сервисы с чувствительностью к TLS (YouTube, Discord) — `TLS-тюнинг` в обычной сети.
     5. Регионально-чувствительные сервисы (Gemini, ChatGPT, Claude) — сразу `VPN` с проверкой ответа на геоблок.
     6. Остальные приложения — пробуем `DIRECT` → `TLS-тюнинг` → лучший `VPN`-сервер.

2. **Режим WL (БС)**
   - Автодетект по матрице проб с гистерезисом: локальные узлы доступны + обычные зарубежные/DNS недоступны → переход в `WL`.
   - Во время WL:
     - Встроенная TLS-адаптация и root `nfqws` **автоматически ставятся на паузу**.
     - Локальные приложения остаются `DIRECT`.
     - Остальные переключаются на WL-проверенные серверы (приоритет по тегам `WL`/`БС`).
     - Зарубежный DNS уходит строго через WL-туннель.
   - При возвращении обычной сети (или переходе на Wi-Fi) приложение автоматически возвращается в `NORMAL`.
   - Ручной переключатель на главном экране: `Авто` / `Обычный` / `WL`.

3. **Встроенная TLS-адаптация (per-domain)**
   - **Без root (по умолчанию):** userspace multi-strategy engine в ядре (`tlsrec-sni`, `split-sni`, `split-midsld`, `tlsrec-1`, `tlsrec-5`, `combo-tlsrec-split-sni`, `oob-1`, `oob-midsld`, `fake-ttl2/3-split`, `disorder-sni`) + подавление QUIC (`UDP 443`) для YouTube.
   - **Автоподбор стратегии отдельно для `(сеть, домен)`** — свои стратегии для Wi-Fi и мобильной сети, отдельно для YouTube, `googlevideo.com`, Discord и произвольных доменов.
   - **С root (`su`):** опциональный `RootNfqwsManager` запускает внешний бинарник `nfqws` (TCP 443 + настраиваемые UDP-порты) и ставит его на паузу во время WL.

4. **Универсальные подписки**
   - Happ / Xray JSON массивы (`[{outbounds, remarks}]`) — полная совместимость с VLESS Reality / XHTTP / Vision / VMess / Trojan / Shadowsocks.
   - Base64 и plaintext-списки (`vless://`, `vmess://`, `trojan://`, `ss://`, `hy2://` — Hysteria2 парсится с пометкой под будущий адаптер `sing-box`/`hysteria2`).
   - Несколько подписок одновременно, настраиваемая отправка `x-hwid` (`SHA-256` от `ANDROID_ID`), fallback-загрузка подписки через рабочий VPN-outbound.
   - **Никаких зашитых ссылок/ключей в APK** — подписка добавляется или импортируется пользователем при первом запуске.

5. **Архитектура движков**
   - Интерфейс `ProxyEngineBackend` (Kotlin) позволяет подключить `sing-box` / `hysteria2` рядом с `xray-core` без переписывания «Мозга» или UI.

</details>

<details>
<summary><b>Подробно: устройство проекта</b></summary>

```
Shield-AI/
├── core-rs/                          # Нативное ядро на Rust -> libavtoshield.so
│   ├── src/lib.rs                    # Команды и три C-функции, которые вызывает приложение
│   ├── src/stack.rs                  # Соединения из TUN: кто открыл, куда, каким путём
│   ├── src/failover.rs               # Замена замолчавшего сервера, сайты без ответа — через сервер
│   ├── src/dns.rs                    # DNS: кеш, повторы, запасной сервер
│   ├── src/dpi.rs, sniff.rs          # Обход DPI по доменам и чтение имени сайта
│   ├── src/engine.rs                 # Загруженные серверы
│   ├── src/probe.rs, share.rs        # Проверки серверов; раздача VPN (прокси и WireGuard)
│   ├── src/tests.rs                  # Серверы молчат, отказывают, оживают
│   ├── fetch_engine.sh               # Скачивает xray-rust v0.12.0 и накладывает xray-rust.patch
│   └── build_android.sh              # Сборка arm64-v8a (NDK r26d, 16KB page alignment)
└── app/                              # Android-приложение (Kotlin + Jetpack Compose + Material 3 Dark)
    ├── src/main/jni/jni_bridge.c     # Лёгкий C JNI-мост -> libavtoshield_jni.so
    ├── src/main/java/ru/avtoshield/vpn/
    │   ├── brain/                    # SeedRules, ScoreMatrix, WhitelistDetector, TelemetryEvaluator, RoutePlanner, BrainController
    │   ├── subscription/             # SubscriptionParser, SubscriptionFetcher (x-hwid)
    │   ├── engine/                   # ProxyEngineBackend, GoCoreNative, RootNfqwsManager
    │   ├── vpn/                      # AvtoShieldVpnService, TileService, BootReceiver
    │   ├── data/                     # JsonStore (атомарное хранение в filesDir)
    │   └── ui/                       # HomeScreen, AppsScreen, ServersScreen, SettingsLogScreen
    └── src/test/                     # JVM юнит-тесты (JUnit 5)
```

</details>

## Лицензии

Собственный код **АвтоЩит (AvtoShield)** распространяется по лицензии **[MIT](LICENSE)**.

В проекте используются открытые зависимости:
- **[aimalygin/xray-rust](https://github.com/aimalygin/xray-rust)** (`v0.12.0`) — **MPL-2.0**; наши изменения его файлов целиком лежат в `core-rs/xray-rust.patch` под той же лицензией
- **GotaTun** (WireGuard, в составе xray-rust) — **MPL-2.0**, части Cloudflare — **BSD-3-Clause**
- **Tokio, rustls, smoltcp, quinn** и другие библиотеки из `core-rs/Cargo.lock` — **MIT** / **Apache-2.0** / **0BSD**
- **AndroidX / Jetpack Compose / Kotlinx Coroutines & Serialization** — **Apache-2.0**
- **JUnit 5** (только для тестов) — **EPL-2.0**

Опциональный внешний бинарник **`nfqws`** **не входит** в состав APK и не распространяется с проектом — используется только если пользователь самостоятельно разместил его на устройстве и включил root-режим.
