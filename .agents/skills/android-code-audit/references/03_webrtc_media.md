# ЭТАП 03 — WebRTC, звонки и медиаресурсы

## Контекст и обязательные правила
Репозиторий: https://github.com/janickiy/meet-space-android
Проект: нативный Android-клиент MeetSpace (Kotlin, Jetpack Compose, Material 3). По README имеются модули `app`, `core:data`, `core:designsystem`, `core:media`, `core:model`, `core:ssh`, а также `installer`, `testing`, `docs`. Поддерживаются телефоны и планшеты, видеозвонки, чаты, встречи, записи, демонстрация экрана и мастер подключения/установки сервера через SSH. **Проверь реальную реализацию в текущем коммите: README не заменяет аудит кода.**

Перед изменениями зафиксируй `git rev-parse HEAD`, состояние рабочего дерева, версии Kotlin/AGP/Gradle/JDK, minSdk/targetSdk, зависимости, тестовую инфраструктуру. Не перезаписывай чужие незакоммиченные изменения. Проведи инвентаризацию, составь список подтверждённых проблем с `файл:строка`, сценарием воспроизведения, серьёзностью P0/P1/P2/P3. **Не ограничивайся рекомендациями — исправляй подтверждённые дефекты, добавляй регрессионные тесты и запускай доступные проверки.** Не меняй backend, публичные REST/WebSocket-контракты, форматы серверной установки и безопасность SSH без доказанной необходимости. Не удаляй функциональность и не добавляй заглушки.

Порядок приоритетов: P0 — краши, потеря данных, критическая безопасность/ресурсы; P1 — серьёзные утечки, гонки, деградация связи; P2 — производительность, дублирование, архитектура; P3 — косметика, подтверждённый мёртвый код. Не заявляй о проверке на физическом устройстве, если её не было. После этапа сохрани отчёт в `audit/android/` с проблемами, исправлениями, командами и результатами, измерениями и оставшимися рисками.

## Задачи этапа
Аудируй `core:media` и связанные слои: Pion SFU сигнализацию, SDP offer/answer, ICE candidates, renegotiation, ICE restart, WebSocket events, track ownership, mute/camera toggle, camera switching, screen share MediaProjection, Android foreground service, audio focus, AudioManager, Bluetooth/headset, permission revocation, сетевые переключения Wi-Fi/LTE, входящие системные звонки. Проверь отсутствие дублирующихся PeerConnection, публикаций треков, рендереров и повторных reconnect-loop; корректное прекращение capture и уведомлений. Для 1, 2, 5+ участников проверь уникальность плиток, подписки и поведение планшета; изменение сетки не должно разрывать соединение. Профилируй FPS, CPU, память, потери кадров и battery в доступной среде; долгие звонки 30/60/120 минут на реальном устройстве — если недоступно, запиши как непроверенное. Добавь unit/integration тесты state machine с fake media engine, не утверждай что mocks подтверждают реальный WebRTC. Итог: `audit/android/03_webrtc_media.md`.

## Обязательный формат завершения
1. Список находок P0–P3 с подтверждением.
2. Что исправлено, `файл:строка`, почему.
3. Новые/обновлённые тесты и результаты команд.
4. Метрики до/после (только измеренные).
5. Что не удалось проверить и почему.
6. Оставшиеся риски и рекомендации следующему этапу.


---

## Применение в MeetSpace Android

Исходный файл архива — `CODEX_PROMPT_03_03_WEBRTC_MEDIA.md`.

- Сравни конференцию через `MeetingCallHost` и `CallEngine.prepare/connect` с личным звонком через `PersonalCallHost`, `DirectCallViewModel` и `EngineDirectCallMedia` → `prepareDirectPreview/joinDirect`. Установи, какой вызов владеет очередью команд, треками и завершением при одновременном входящем звонке и выходе из встречи.
- В `CallEngine.kt` проследи `open` → `CallRepository.openCall/openDirectCall` → `DefaultFoundationRepository.openScopedCall` → `ScopedCallSignaling`. Сверь `process`, `createPeer`, `negotiate`, `addIce`, `syncVideos` и `reconnect` с `CallProtocol.kt`, `SdpOperations.kt` и `RemoteSdpTracks.kt`. При смене сетки сравни активные соединения и идентификаторы подписок до и после.
- Для звука свяжи `CallAudio.kt`, `CallDeviceSettings.kt`, `MicrophoneGainProcessor` и `RemoteMicrophoneMeter` с настройками и индикацией. Для экрана проверь `ScreenShareService`, `startScreen`, `ScreenShareVideoPolicy` и `stopScreenInternal`. Измеряй прирост `outbound-rtp.framesEncoded` за интервал на одном потоке после изменения размера, перезапуска и переподключения.
- Для автомата личных звонков расширяй `DirectCallViewModelTest.FakeMedia`. Для конференций используй отдельные проверки переходов, включая `CallProtocolTest`, `CallLifecyclePriorityTest`, `CallPermissionLifecycleTest` и `ScreenShareLifecycleTest`. Различай искусственный источник `ScreenShareFrameRateTest`, локальный MediaProjection в `ScreenShareProjectionTest` и Pion в `LiveCallTest`. Последний использует `LiveCallBackend`, поэтому рабочую реализацию `ScopedCallSignaling` проверь отдельно.
- Для 1, 2 и 5+ участников приложи результаты по каждой конфигурации. Запиши отдельную строку для каждого физического прогона на 30, 60 и 120 минут, включая фактическую длительность или конкретную причину отсутствия результата.
