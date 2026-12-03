# ЭТАП 05 — Корутины, REST, WebSocket и SSH-установщик

## Контекст и обязательные правила
Репозиторий: https://github.com/janickiy/meet-space-android
Проект: нативный Android-клиент MeetSpace (Kotlin, Jetpack Compose, Material 3). По README имеются модули `app`, `core:data`, `core:designsystem`, `core:media`, `core:model`, `core:ssh`, а также `installer`, `testing`, `docs`. Поддерживаются телефоны и планшеты, видеозвонки, чаты, встречи, записи, демонстрация экрана и мастер подключения/установки сервера через SSH. **Проверь реальную реализацию в текущем коммите: README не заменяет аудит кода.**

Перед изменениями зафиксируй `git rev-parse HEAD`, состояние рабочего дерева, версии Kotlin/AGP/Gradle/JDK, minSdk/targetSdk, зависимости, тестовую инфраструктуру. Не перезаписывай чужие незакоммиченные изменения. Проведи инвентаризацию, составь список подтверждённых проблем с `файл:строка`, сценарием воспроизведения, серьёзностью P0/P1/P2/P3. **Не ограничивайся рекомендациями — исправляй подтверждённые дефекты, добавляй регрессионные тесты и запускай доступные проверки.** Не меняй backend, публичные REST/WebSocket-контракты, форматы серверной установки и безопасность SSH без доказанной необходимости. Не удаляй функциональность и не добавляй заглушки.

Порядок приоритетов: P0 — краши, потеря данных, критическая безопасность/ресурсы; P1 — серьёзные утечки, гонки, деградация связи; P2 — производительность, дублирование, архитектура; P3 — косметика, подтверждённый мёртвый код. Не заявляй о проверке на физическом устройстве, если её не было. После этапа сохрани отчёт в `audit/android/` с проблемами, исправлениями, командами и результатами, измерениями и оставшимися рисками.

## Задачи этапа
Проверь structured concurrency, Dispatchers, SupervisorJob, отмену, exception handlers, Flow/StateFlow/SharedFlow, backpressure, race conditions, Mutex/atomic, бесконечные loops и `GlobalScope`. Аудируй `core:data`: HTTP клиент, авторизация, обновление токенов, idempotency, 401/403/429, timeouts, retry/backoff+jitter, pagination, downloads/uploads, WebSocket Ping/Pong, single reconnect owner, закрытие сессий. Отдельно `core:ssh` и `installer`: host-key SHA-256-хеш и проверка доверия до входа, защита от MITM, пароли/ключи в памяти, таймауты, cancellation, повторное выполнение идемпотентных шагов, корректное закрытие SSH/SFTP, маскирование логов, обработка частично выполненной установки Docker. Никогда не отключай host-key verification для удобства. Добавь тесты на разрывы, отмену, повторный запуск и отказ сервера. Итог: `audit/android/05_concurrency_network_ssh.md`.

## Обязательный формат завершения
1. Список находок P0–P3 с подтверждением.
2. Что исправлено, `файл:строка`, почему.
3. Новые/обновлённые тесты и результаты команд.
4. Метрики до/после (только измеренные).
5. Что не удалось проверить и почему.
6. Оставшиеся риски и рекомендации следующему этапу.


---

## Применение в MeetSpace Android

Исходный файл архива — `CODEX_PROMPT_05_05_COROUTINES_NETWORK_SSH.md`.

- В `DefaultFoundationRepository` сопоставь `Mutex`, `AuthContext` и `meetingOperation` с жизненным циклом сессии. Проверь `MeetSpaceApi`, `SessionCookieJar`, профильные `*Api.kt` и потоки загрузки `ScopedRecordingAccess`. Раздели безопасные повторы чтения и мутации с `clientRequestId`. После отмены или смены профиля проверь, куда придёт поздний результат.
- Проверь два независимых канала. `MessagingViewModel.startEvents/stopEvents` управляет пользовательскими событиями через `openUserEvents` и `ScopedUserEvents`. `CallEngine` управляет сигнализацией встречи и личного звонка через `ScopedCallSignaling`. Для каждого проследи закрытие, владельца повторного подключения и обработку событий старой сессии.
- Сверь `SshWizardViewModel` → `DefaultSshPreflightRepository` → `HostPinStore` и `JschSshTransport`. Проверь передачу проверенного доступа через `VerifiedInstallationAccess` в `InstallerViewModel`. В `SshInstallerRepository.kt` проследи `plan`, `apply`, `control` и `pending`, привязку плана к заданию и восстановление через `InstallerProtocol.kt`. Проверь фактически используемые типы каналов. Учитывай варианты готовых образов и сборки на сервере.
- Для отказа, разрыва, отмены и повтора добавляй случаи в подходящие наборы `FoundationRepositoryTest`, `MessagingRepositoryTest`, `SshWizardViewModelTest`, `VerifiedInstallationAccessTest`, `InstallerViewModelTest`, `InstallerHostKeyBindingTest` и `InstallerProtocolTest`. Используй локальный MockWebServer и тестовый транспорт. Проверь также `installer/tests` на фикстурах. Различай прекращение наблюдения и отмену уже запущенной установки.
