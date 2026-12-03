# ЭТАП 02 — Утечки памяти и жизненный цикл ресурсов

## Контекст и обязательные правила
Репозиторий: https://github.com/janickiy/meet-space-android
Проект: нативный Android-клиент MeetSpace (Kotlin, Jetpack Compose, Material 3). По README имеются модули `app`, `core:data`, `core:designsystem`, `core:media`, `core:model`, `core:ssh`, а также `installer`, `testing`, `docs`. Поддерживаются телефоны и планшеты, видеозвонки, чаты, встречи, записи, демонстрация экрана и мастер подключения/установки сервера через SSH. **Проверь реальную реализацию в текущем коммите: README не заменяет аудит кода.**

Перед изменениями зафиксируй `git rev-parse HEAD`, состояние рабочего дерева, версии Kotlin/AGP/Gradle/JDK, minSdk/targetSdk, зависимости, тестовую инфраструктуру. Не перезаписывай чужие незакоммиченные изменения. Проведи инвентаризацию, составь список подтверждённых проблем с `файл:строка`, сценарием воспроизведения, серьёзностью P0/P1/P2/P3. **Не ограничивайся рекомендациями — исправляй подтверждённые дефекты, добавляй регрессионные тесты и запускай доступные проверки.** Не меняй backend, публичные REST/WebSocket-контракты, форматы серверной установки и безопасность SSH без доказанной необходимости. Не удаляй функциональность и не добавляй заглушки.

Порядок приоритетов: P0 — краши, потеря данных, критическая безопасность/ресурсы; P1 — серьёзные утечки, гонки, деградация связи; P2 — производительность, дублирование, архитектура; P3 — косметика, подтверждённый мёртвый код. Не заявляй о проверке на физическом устройстве, если её не было. После этапа сохрани отчёт в `audit/android/` с проблемами, исправлениями, командами и результатами, измерениями и оставшимися рисками.

## Задачи этапа
Проверь LeakCanary (если подключён; иначе добавь только при обоснованной пользе), Android Studio Memory Profiler, heap dump, allocations, `dumpsys meminfo`, StrictMode. Ищи удержание Activity/Context/View через singleton, ViewModel, Compose remember, Flow collectors, listeners, callbacks, BroadcastReceiver, ContentObserver, Handler/Runnable, Timer, CoroutineScope, WorkManager, изображения и Bitmap. Проверь отмену `repeatOnLifecycle`, `LaunchedEffect`, `DisposableEffect`, `viewModelScope`, `lifecycleScope`, `callbackFlow/awaitClose`, обработку конфигурационных изменений и process death. Для звонков освобождай renderer/EGL/Surface, audio/video tracks, capturer, camera, microphone, PeerConnection и MediaProjection согласно реальному ownership. Проведи циклы 50 входов/выходов из звонка, 100 открытий чатов, смены ориентации, фон/возврат; фиксируй память до/после и граф удержания. Не объявляй рост heap утечкой без проверки GC/retained objects. Итог: `audit/android/02_memory_leaks.md`.

## Обязательный формат завершения
1. Список находок P0–P3 с подтверждением.
2. Что исправлено, `файл:строка`, почему.
3. Новые/обновлённые тесты и результаты команд.
4. Метрики до/после (только измеренные).
5. Что не удалось проверить и почему.
6. Оставшиеся риски и рекомендации следующему этапу.


---

## Применение в MeetSpace Android

Исходный файл архива — `CODEX_PROMPT_02_02_MEMORY_LEAKS.md`.

- Раздели время жизни процесса, Activity, композиции и вызова. В `MeetSpaceApplication` один `CallEngine` на процесс. Проверь `MainActivity.onStop`, `pauseDevices`, `leaveInternal`, `disposeAll` и `closeNetwork` на разных путях выхода, включая частичный старт. В `ui/CallUi.kt` проследи `VideoContent`, привязку и отвязку `VideoFeed` и освобождение renderer.
- Сопоставь `MessagingHost` и `ChatMediaLoader.close`, `RecordingsHost` и `RecordingPreviewLoader.close`, `RecordingPlayer` и `ScopedRecordingAccess`, `AvatarImageLoader` и `DisposableEffect`. Проверь отмену `PushSyncWorker` из `MeetSpaceMessagingService.kt` и снятие слушателей при смене владельца.
- На отдельном пустом эмуляторе `AuditOfflineLifecycleTest` с `-e auditOffline true` измеряет 20 пересозданий Activity и 100 циклов нативных фабрик после прогрева. Для LeakCanary собери оба debug APK с `-PmeetspaceLeakCanary=true` и передай `-e auditLeakCanary true` для проверки Activity. У `QualityLifecycleTest` другой флаг `qualityLeakCanary` и отдельные условия. Сопоставимые базовые замеры делай без LeakCanary.
- Для 50 входов и выходов подготовь одноразовый локальный стенд из `testing/stage06` и `testing/stage09/README.md`. Запускай `QualityLifecycleTest#realCallJoinLeaveBatches` с `-e quality09 true -e qualityCallCycles 50` и тестовым `live-call.properties`. Считай завершённые переходы `PREJOIN → CONNECTED → IDLE` без прогрева. Этот тест оставляет камеру, микрофон и демонстрацию выключенными.
- Отдельно пройди 100 открытий диалогов через список, дождись загрузки каждого, вернись к списку. При отсутствии готового цикла добавь его в UI-тест при разрешённых правках. Снимай `adb -s "$ANDROID_SERIAL" shell dumpsys meminfo com.meetspace.app` до нагрузки, сериями и после стабилизации. Запиши Java, native, PSS, число удерживаемых владельцев и путь удержания после GC. Приведи фактические счётчики звонков и чатов раздельно.
