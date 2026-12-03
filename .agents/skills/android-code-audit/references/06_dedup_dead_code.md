# ЭТАП 06 — Дублирование и мёртвый код

## Контекст и обязательные правила
Репозиторий: https://github.com/janickiy/meet-space-android
Проект: нативный Android-клиент MeetSpace (Kotlin, Jetpack Compose, Material 3). По README имеются модули `app`, `core:data`, `core:designsystem`, `core:media`, `core:model`, `core:ssh`, а также `installer`, `testing`, `docs`. Поддерживаются телефоны и планшеты, видеозвонки, чаты, встречи, записи, демонстрация экрана и мастер подключения/установки сервера через SSH. **Проверь реальную реализацию в текущем коммите: README не заменяет аудит кода.**

Перед изменениями зафиксируй `git rev-parse HEAD`, состояние рабочего дерева, версии Kotlin/AGP/Gradle/JDK, minSdk/targetSdk, зависимости, тестовую инфраструктуру. Не перезаписывай чужие незакоммиченные изменения. Проведи инвентаризацию, составь список подтверждённых проблем с `файл:строка`, сценарием воспроизведения, серьёзностью P0/P1/P2/P3. **Не ограничивайся рекомендациями — исправляй подтверждённые дефекты, добавляй регрессионные тесты и запускай доступные проверки.** Не меняй backend, публичные REST/WebSocket-контракты, форматы серверной установки и безопасность SSH без доказанной необходимости. Не удаляй функциональность и не добавляй заглушки.

Порядок приоритетов: P0 — краши, потеря данных, критическая безопасность/ресурсы; P1 — серьёзные утечки, гонки, деградация связи; P2 — производительность, дублирование, архитектура; P3 — косметика, подтверждённый мёртвый код. Не заявляй о проверке на физическом устройстве, если её не было. После этапа сохрани отчёт в `audit/android/` с проблемами, исправлениями, командами и результатами, измерениями и оставшимися рисками.

## Задачи этапа
Проведи инвентаризацию дублированных Composable, ViewModel, DTO/mappers, HTTP обёрток, обработчиков ошибок, use cases, navigation, design tokens и утилит. Удали только подтверждённо неиспользуемые классы, функции, resources, drawables, fonts, assets, зависимости и старые feature flags. Проверяй dynamic DI, serialization/reflection, Compose navigation routes, deep links, manifest components, R8/ProGuard, JNI, foreground services, permissions, WorkManager, тесты, product flavors и release-only usage. Используй Android Lint, Gradle dependency insight, IDE inspections, поиск references и проверку release build. Убирай дублирование без чрезмерной абстракции; минимальные понятные изменения с тестами. Зафиксируй удалённые файлы и подтверждение отсутствия ссылок. Итог: `audit/android/06_dedup_dead_code.md`.

## Обязательный формат завершения
1. Список находок P0–P3 с подтверждением.
2. Что исправлено, `файл:строка`, почему.
3. Новые/обновлённые тесты и результаты команд.
4. Метрики до/после (только измеренные).
5. Что не удалось проверить и почему.
6. Оставшиеся риски и рекомендации следующему этапу.


---

## Применение в MeetSpace Android

Исходный файл архива — `CODEX_PROMPT_06_06_DEDUP_DEAD_CODE.md`.

- Сопоставь пары `MessagingViewModel` и `CallDiscussionViewModel`, `MessagingApi` и `MeetingChatApi`, общие элементы `WorkspaceControls.kt` и `MeetSpaceTheme.kt`. Проверь различия прав, состояния и контрактов до объединения. Семь интерфейсов `DefaultFoundationRepository` могут иметь отдельных потребителей через приведения в `MeetSpaceApplication`.
- Сверь `app/build.gradle.kts`, `core/ssh/build.gradle.kts`, `InstallerBundle.names` и `InstallerBundles` в `InstallerProtocol.kt`. В `SshInstallerRepository.kt` прежние подписанные комплекты из `installer/legacy` выбираются при возобновлении заданий. Учитывай чтение по имени, тестовые входы Gradle и целостность комплекта. `InstallerFixtureFactory` расположен в `core/ssh/src/debug`.
- Проверь `app/proguard-rules.pro` и `core/media/consumer-rules.pro`, `core/ssh/consumer-rules.pro`. Сохрани вызовы WebRTC и `org.jni_zero` через JNI, загрузку классов JSch по имени, регистрацию `PushSyncWorker` и зависимости условного FCM. Сверь тестовый `MeetSpaceTestRunner` в `LiveCallBackend.kt`.
- Используй `./gradlew :app:dependencyInsight --configuration releaseRuntimeClasspath --dependency <имя>` для конкретной зависимости, `./gradlew lintDebug lintRelease :app:assembleRelease` и проверку JNI из workflow. Для каждой позиции запиши прямые и динамические потребители, проверенные варианты и решение. При неопределённости оставь позицию в проекте с указанием недостающего доказательства.
