# ЭТАП 07 — Безопасность, приватность и зависимости

## Контекст и обязательные правила
Репозиторий: https://github.com/janickiy/meet-space-android
Проект: нативный Android-клиент MeetSpace (Kotlin, Jetpack Compose, Material 3). По README имеются модули `app`, `core:data`, `core:designsystem`, `core:media`, `core:model`, `core:ssh`, а также `installer`, `testing`, `docs`. Поддерживаются телефоны и планшеты, видеозвонки, чаты, встречи, записи, демонстрация экрана и мастер подключения/установки сервера через SSH. **Проверь реальную реализацию в текущем коммите: README не заменяет аудит кода.**

Перед изменениями зафиксируй `git rev-parse HEAD`, состояние рабочего дерева, версии Kotlin/AGP/Gradle/JDK, minSdk/targetSdk, зависимости, тестовую инфраструктуру. Не перезаписывай чужие незакоммиченные изменения. Проведи инвентаризацию, составь список подтверждённых проблем с `файл:строка`, сценарием воспроизведения, серьёзностью P0/P1/P2/P3. **Не ограничивайся рекомендациями — исправляй подтверждённые дефекты, добавляй регрессионные тесты и запускай доступные проверки.** Не меняй backend, публичные REST/WebSocket-контракты, форматы серверной установки и безопасность SSH без доказанной необходимости. Не удаляй функциональность и не добавляй заглушки.

Порядок приоритетов: P0 — краши, потеря данных, критическая безопасность/ресурсы; P1 — серьёзные утечки, гонки, деградация связи; P2 — производительность, дублирование, архитектура; P3 — косметика, подтверждённый мёртвый код. Не заявляй о проверке на физическом устройстве, если её не было. После этапа сохрани отчёт в `audit/android/` с проблемами, исправлениями, командами и результатами, измерениями и оставшимися рисками.

## Задачи этапа
Проверь AndroidManifest exported components, intent/deep link validation, PendingIntent flags, WebView (если есть), network security config, cleartext traffic, TLS/certificate verification, SSH host-key pinning/TOFU, хранение OAuth/JWT/refresh/LDAP credentials, Android Keystore/Encrypted storage, логи и crash reports, clipboard, screenshots чувствительных экранов, резервное копирование, файлы и FileProvider, content URI permissions, MIME/size validation, permissions runtime, MediaProjection и foreground service policy. Проанализируй Gradle dependency vulnerabilities, secrets in repository, signing config, R8, debug flags в release. Не добавляй небезопасные обходы TLS/SSH, не раскрывай токены и не меняй API сервера. При выявлении серьёзной уязвимости сначала минимальное исправление и регрессионный тест. Итог: `audit/android/07_security_privacy.md` без публикации секретов.

## Обязательный формат завершения
1. Список находок P0–P3 с подтверждением.
2. Что исправлено, `файл:строка`, почему.
3. Новые/обновлённые тесты и результаты команд.
4. Метрики до/после (только измеренные).
5. Что не удалось проверить и почему.
6. Оставшиеся риски и рекомендации следующему этапу.


---

## Применение в MeetSpace Android

Исходный файл архива — `CODEX_PROMPT_07_07_SECURITY_PRIVACY.md`.

- Работай в рамках защитной проверки настроек клиента и существующих гарантий конфиденциальности. Используй синтетические данные в локальных тестах. Сведения о зависимостях сверяй с версиями в разрешённом графе Gradle и опубликованными уведомлениями поставщиков. Ограничь вывод сведениями, необходимыми для исправления и проверки защиты.
- Сопоставь `app/src/main/AndroidManifest.xml` и манифесты собранных вариантов с `res/xml/backup_rules.xml`, `res/xml/data_extraction_rules.xml`, `MainActivity.onNewIntent`, `MessagingNotifications`, `MeetSpaceMessagingService` и `ScreenShareService`. Для условных функций, включая FCM, укажи фактически собранный вариант. Проверяй наличие конкретного компонента до оценки его настроек.
- Раздели настройки профилей `AndroidProfileStore` и сессии `KeystoreCredentialStore` из `FoundationStores.kt`. Сверь очистку при выходе в `SessionCookieJar`, `EncryptedOutgoingMessageStore` и `PushController`. Для вложений и записей пройди `MessagingFiles.kt`, `RecordingFiles.kt` и `ScopedRecordingAccess`. Оцени разделение по серверу и аккаунту. Не выводи значения учётных данных и содержимое пользовательских файлов.
- Для штатных гарантий используй `ServerOriginTest`, `SessionCookieJarTest`, `OutgoingMessageStoreAndroidTest`, `MessagingFilesTest`, `SshTransportPolicyTest` и `InstallerHostKeyBindingTest`. Проверь вариант release через `app/build.gradle.kts`, правила R8 и `testing/stage09/verify_artifacts.py`. Укажи, проверялся ли подписанный пакет или только unsigned-сборка.
