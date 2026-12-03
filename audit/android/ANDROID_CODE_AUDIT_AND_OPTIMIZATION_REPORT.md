# Итоговый аудит MeetSpace Android

3 декабря 2026 · `main` · `49a677c651e9087f0ef31918fac0e12960ce1a28` · версия 0.6.21 (66).

Проверена рабочая копия со всеми последовательными правками. Один хеш HEAD описывает базу, а состав итогового дерева приведён в конце отчёта. Этапы 01–07 сверены по их локальным отчётам и повторным проверкам, этап 08 выполнен в этой сессии. Исторические замеры и текущие прогоны разделены. Подписание постоянным ключом, публикация, развёртывание и удалённый CI в задачу не входили.

## 1. Список находок P0–P3 с подтверждением

Ниже приведены 64 группы из отчётов 01–07, включая исправления тестов. В исходных группах 21 пометка P1, 37 пометок P2 и 6 пометок P3. Это классификация строк исходных отчётов. Один и тот же сценарий может подтверждать несколько правок. Количество уникальных ошибок по этой сумме не вычислялось. На этапе 08 исправлены ещё одна проблема P1 с восстановлением чата и четыре группы P3, из них две в интерфейсе и две в тестах. Подтверждённых P0 в этой серии нет.

| Этап | Содержание и измерения соответствующего этапа до → после |
|---|---|
| [01. Архитектура](01_architecture_bugs.md) | Выбор аккаунта, черновики, владельцы команд и файлов. 16 → 0 сбоев в целевом JVM-наборе. Запросы текущего звонка при задержке ответа 2 → 1. |
| [02. Память](02_memory_leaks.md) | Область жизни запросов, владельцев UI и медиаресурсов. PSS после стабилизации в серии 50 звонков 255 025 → 255 494 КиБ. Снижение потребления памяти по этой паре не установлено. |
| [03. WebRTC](03_webrtc_media.md) | Гонки при выходе, аудиофокус, камера и демонстрация. Сбои приоритетов жизненного цикла 3 из 14 → 0 из 15. Повторные heartbeat за интервал 5 → 1. |
| [04. Kotlin и Compose](04_compose_performance.md) | 24 изменения уровня звука вызывали 24 → 0 рекомпозиций корня при сохранённых отрисовках индикаторов. В дереве первого экрана 520 → 3 карточки. |
| [05. Корутины, сеть, SSH](05_concurrency_network_ssh.md) | Лишние запросы из очереди старой сессии 4 → 0. PATCH при 503 отправлялся 2 → 1 раз. Очистка незавершённых документов 1 из 2 → 2 из 2. |
| [06. Дублирование и ресурсы](06_dedup_dead_code.md) | Проверки при сопоставлении 100 исходящих и 100 серверных сообщений 10 000 → 100. Обработчики ограниченных HTTP-ответов 3 → 1. |
| [07. Защита данных](07_security_privacy.md) | Для операций копирования применена отметка конфиденциальности в 0 → 3 явных действиях и 0 → 4 областях выделения. Повтор этапа 08 ограничен проверками регрессий. |
| [08. Финальная проверка](08_final_qa.md) | При разрыве транспорта WSS дважды сохранялся устаревший статус дольше 35 с. После исправления проверены переход в автономный режим, сохранение истории, восстановление и выход. Исправлена высота строки переключателя и видимость подтверждения сохранения на коротком экране. Обновлены тесты системного уведомления и записей. |

## 2. Что исправлено, файл:строка, почему

Координаты производственного кода и исходных сбоев зафиксированы в разделах 1–2 каждого связанного отчёта. Строки в них относятся к состоянию на момент соответствующего этапа. Для повторной проверки ниже указаны актуальные строки тестов. Имена классов разрешаются по списку файлов в конце документа.

### Регрессии по исправлениям этапов 01–07

Строки соответствуют группам находок в исходных отчётах. Повтор одной проверки в нескольких строках не увеличивает число тестов. Числа со стрелкой относятся к исходному этапу. В последнем столбце указаны результаты этапа 08. Для тестов после двоеточия приведены строки с методами в соответствующем файле Kotlin. Проверки поведения не повторяют все исходные замеры и аппаратные условия. SKIP означает, что отдельный метод в этой серии не подтверждён.

| Этап и уровень | Что происходило до правки | Где и что изменили | Проверки этапа 08 |
|---|---|---|---|
| 01 P1 | Правка сообщения затирала черновик при отмене, сохранении и переходе в другой чат | MessagingViewModel, MessagingUi · раздельные состояния редактора и новой отправки | PASS JVM `MessagingViewModelTest:368,385,410` |
| 01 P1 | После отзыва сессии вход гостем останавливался до запроса | DefaultFoundationRepository · сброс связи профиля с отозванной сессией | PASS JVM `MeetingsRepositoryTest:526` |
| 01 P1 | Удаление записи закрывало другой открытый файл | DefaultFoundationRepository · отзыв по паре встреча/запись | PASS JVM `RecordingsRepositoryTest:99` |
| 01 P1 | Отложенная команда со старого экрана уходила в новый аккаунт | MeetingsViewModel, RecordingsViewModel · проверка владельца перед запуском | PASS JVM `MeetingsViewModelTest:275`, `RecordingsViewModelTest:133` |
| 01 P1 | Правка адреса сервера прерывала свёрнутую встречу | MainActivity · общий шлюз changeAccount для обоих путей подключения | PASS AVD `LiveAuthTest:81`<br>PASS · два обработчика changeAccount |
| 01 P2 | Лишний вход при обязательной проверке почты, 1 → 0 | Registration, MeetSpaceApi, DefaultFoundationRepository, FoundationViewModel · учёт флага и подсказка | PASS JVM `FoundationRepositoryTest:108,125`, `FoundationViewModelTest:71` |
| 01 P2 | Пропадали локальные комментарии при привязке звонка до старта UI | CallDiscussionViewModel · восстановление при обоих порядках запуска | PASS JVM `CallDiscussionViewModelTest:104` |
| 01 P2 | Повтор загрузки отправлял другой комментарий | CallDiscussionViewModel · повтор адресован незавершённому файлу | PASS JVM `CallDiscussionViewModelTest:417` |
| 01 P2 | Пустая карточка после удаления и закрытие более нового плеера | RecordingsViewModel · возврат в каталог и проверка открытой карточки | PASS JVM `RecordingsViewModelTest:83,104` |
| 01 P2 | Два начальных GET вместо одного, ошибка от чужого звонка | DirectCallViewModel · один опрос и проверка сессии медиа | PASS JVM `DirectCallViewModelTest:98,112` |
| 01 P2 | В портретном окне пара плиток вставала в один ряд | CallCameraLayouts, CallUi · учитывать ориентацию всего окна | PASS AVD `CallGalleryOrientationTest:32,68,104` |
| 01 P3 | Тест не допускал разницы в один пиксель при делении ширины | CallGalleryOrientationTest · допуск в физических пикселях | PASS AVD `CallGalleryOrientationTest:32` |
| 02 P1 | Частичная привязка удерживала renderer, первая ошибка мешала очистить остальные | CallState, CallUi · откат и независимое освобождение | PASS JVM `VideoFeedTest:34,45,57`<br>PASS AVD `VideoContentLifecycleTest:22` |
| 02 P1 | Повторный dispose камеры 2 → 1, пропуск очистки после сбоя публикации | CallEngine · сохранять владельца до публикации, освобождать ресурсы отдельно | PASS AVD `CallLifecyclePriorityTest:59` |
| 02 P1 | Старый файл оставался доступен при замене видео архивом | RecordingsViewModel · инвалидировать активный и запоздалый доступ, сохранять тот же файл | PASS JVM `RecordingsViewModelTest:43,60` |
| 02 P2 | Отменённый старт демонстрации не останавливал foreground-сервис, 0 → 1 вызов | CallEngine · проверка поколения и отклонения очереди | PASS AVD `CallLifecyclePriorityTest:34` |
| 02 P2 | Репозиторий удерживал последний закрытый сокет | DefaultFoundationRepository, ScopedUserEvents · отвязка по экземпляру | PASS JVM `MeetingsRepositoryTest:369,391`, `MessagingRepositoryTest:430` |
| 02 P2 | Эффекты чата удерживали старую историю, непустых MessagingLoad в дампе 11 → 5 | MessagingUi, MainActivity · захват отдельных значений и чтение актуального состояния | PASS AVD `QualityLifecycleTest:137` |
| 02 P2 | Оригиналы аватаров прежнего аккаунта оставались в кеше до 8 МиБ | AvatarEditorViewModel, MainActivity · сброс при смене владельца | PASS AVD `AvatarEditorViewModelTest:21` |
| 02 P2 | При смене LifecycleOwner закрывался используемый плеер, отмена оставляла неопубликованную обложку | RecordingPlayer, RecordingsHost, RecordingPreviewLoader · разделение наблюдения, владения и очистки | PASS AVD `RecordingInlinePlayerTest:173`, `RecordingPreviewTest:38,153` |
| 02 P2 | Отказ эффекта мешал очистке пробы, восстановление маршрута блокировало возврат фокуса | AccountMediaPanels, CallAudio · ранняя привязка и независимая очистка | PASS AVD `AccountMediaPanelsTest:106`<br>PASS JVM `CallAudioTest:9,39` |
| 03 P1 | Старый таймер срывал новую попытку в том же соединении | CallEngine · сверка задания и поколения при исполнении | PASS AVD `CallLifecyclePriorityTest:342` |
| 03 P1 | Окончательный отказ оставлял RECONNECTING вместо FAILED | CallEngine · отделить отмену и отказ от временной ошибки | PASS AVD `CallLifecyclePriorityTest:383`<br>PASS JVM `MeetingsRepositoryTest:356` |
| 03 P1 | Устаревшие действия затрагивали следующий вызов или камеру другой встречи | DirectCallViewModel, PersonalCallHost, CallEngine, CallUi · проверка звонка, аккаунта и видимости | PASS JVM `DirectCallViewModelTest:168,185,206,219,232,242,256` |
| 03 P1 | Цикл HEARTBEAT после GET, 5 → 1 за интервал, продление после 35 с | DirectCallViewModel · раздельный учёт попытки и успешного продления | PASS JVM `DirectCallViewModelTest:269,283` |
| 03 P1 | Старый listener останавливал устройства новой сессии, аудиорежим не восстанавливался при ошибке | CallAudio · персональный listener и откат старта | PASS JVM `CallAudioTest:9,39` |
| 03 P1 | Асинхронное отключение камеры оставляло публикацию активной | CallEngine · CameraEventsHandler снимает только собственную публикацию | PASS AVD `CallLifecyclePriorityTest:404` |
| 03 P2 | Поздняя ошибка смены камеры и повторная привязка трека, ложный откат при двух null | CallEngine, CallProtocol · проверять capturer, состояние и ожидающий offer | PASS AVD `CallLifecyclePriorityTest:361`<br>PASS JVM `CallProtocolTest:36` |
| 03 P2 | Повторный выбор SCO запускал его дважды, stop без владельца | CallAudio · учёт собственного запроса на API 26–30 | PASS JVM `CallAudioTest:26,39` |
| 03 P2 | Широкий экран с чатом давал высоту видео 152,5 вместо 313,59 dp | CallCameraLayouts · сохранить 16:9 и нижнюю полосу | PASS AVD `CallUiTest:204` |
| 03 P3 | Тест ожидал неверную ориентацию, подпись и видимость команды захвата | LiveCallTest, ScreenShareProjectionTest · прокрутка, возврат ориентации, системное согласие и ожидание окна статистики | PASS AVD `LiveCallTest:58,114`, `ScreenShareProjectionTest:70` |
| 04 P2 | 24 изменения уровня вызывали 24 рекомпозиции каждой из пяти плиток → 0 | CallEngine, CallState, MainActivity, CallUi, CallSpeaking · наблюдение уровня при отрисовке | PASS AVD `SpeakingIndicatorUiTest:99,158,204` |
| 04 P2 | Создавался весь каталог встреч, 520 → 3 карточки первого экрана | CallsDashboard · LazyColumn, стабильные ключи, расчёты по входам | PASS AVD `MeetingsUiTest:670` |
| 04 P2 | Поиск в истории из 200 сообщений не показывал history-110 | MessagingUi · учёт служебных строк, свой список для диалога, кеширование сортировки | PASS AVD `MessagingUiTest:202` |
| 04 P2 | Восемь потребителей одного ключа читали аватар, вложение и обложку по два раза → по одному | ThumbnailRequests, AvatarImages, ChatMediaLoader, RecordingPreviewLoader · совместное чтение в пределах владельца | PASS AVD `ThumbnailRequestsTest:32,40,49,81,98` |
| 04 P2 | Прогресс загрузки повторял сортировку каталога из 360 записей | RecordingsRefresh, RecordingsUi, RecordingsViewModel · вычисления привязаны к входным данным каталога | PASS AVD `RecordingsUiTest:204` |
| 04 P2 | Каждый час требовал нового прохода по встречам дня | CalendarDashboard · индексы дня и часа с учётом часового пояса | PASS AVD `MeetingsUiTest:289` |
| 04 P2 | Позиция плеера опрашивалась каждые 250 мс даже в паузе, обновлялся корень UI | RecordingPlayer, RecordingsHost, MainActivity · локальный таймер видимого плеера и подписки маршрута | PASS AVD `RecordingInlinePlayerTest:107` |
| 05 P1 | После ожидания Mutex четыре операции уходили в новую сессию → ноль | DefaultFoundationRepository · повторная проверка AuthContext после ожидания | PASS JVM `FoundationRepositoryTest:905,930` |
| 05 P1 | Отмена во время сохранения ротации оставляла старую cookie | DefaultFoundationRepository · завершать локальную фиксацию до отмены | PASS JVM `FoundationRepositoryTest:867,881` |
| 05 P1 | Ответ 503 повторно отправлял изменения, PATCH 2 → 1, регистрация и PUT 4 → 2 | MeetSpaceApi · одноразовые тела изменений | PASS JVM `FoundationRepositoryTest:945,954` |
| 05 P1 | Поздний finally снимал новую задачу, очищался один из двух документов → оба | MeetingsViewModel, RecordingsViewModel · проверка поколения и идентичности задания | PASS JVM `MeetingsViewModelTest:99`, `RecordingsViewModelTest:168` |
| 05 P1 | Отмена экспорта завершалась до окончания write | ScopedRecordingAccess · ждать запись и очистку дочерней задачи | PASS JVM `RecordingsRepositoryTest:254` |
| 05 P1 | Поздняя ошибка сокета затирала состояние нового подключения | MessagingViewModel · отсечь события завершённого владельца | PASS JVM `MessagingViewModelTest:800` |
| 05 P1 | Нечитаемое задание допускало новый план, поздний статус портил замену, повтор apply 2 → 1 | InstallerViewModel, SshWizardViewModel · проверка сохранённого задания, явный resume и защита активной установки | PASS JVM `InstallerViewModelTest:526,550,574,601`, `SshWizardViewModelTest:273` |
| 05 P2 | Двойное чтение pending, бессрочный доступ плана и чтение assets в вызывающем потоке | InstallerViewModel, SshInstallerRepository · однократное чтение, срок доступа, IO и очистка | PASS JVM `InstallerViewModelTest:510,615`, `InstallerProtocolTest:369` |
| 05 P2 | Дедлайн и неверный билет ошибочно считались сетевым сбоем, повтор готового PUT давал 409 | DefaultFoundationRepository, MessagingApi · различать TIMEOUT и INVALID_RESPONSE, повторно использовать только совпавший файл | PASS JVM `FoundationRepositoryTest:975,989`, `MessagingRepositoryTest:201,221` |
| 05 P2 | Избыточные повторы WS, три одинаковых события → одно, при 31 оповещении 32 чтения → 2, переполнение считалось окончательным | MessagingViewModel, ScopedUserEvents, ScopedCallSignaling · задержки по статусу, дедупликация и восстановление | PASS JVM `MessagingViewModelTest:738,816,831,852,866`, `MessagingRepositoryTest:386,400,416`, `MeetingsRepositoryTest:377` |
| 05 P2 | Цикл курсоров A → B → A пропускался в списках и истории | PageCursorHistory · отдельная история до 64 курсоров на ленту | PASS JVM `MeetingsViewModelTest:224`, `MessagingViewModelTest:496`, `CallDiscussionViewModelTest:287`, `RecordingsViewModelTest:316` |
| 06 P2 | Дубли сверки исходящих, 10 000 → 100 проверок автора на 100 × 100 | OutgoingReconciliation · единый индекс подтверждений в двух ViewModel | PASS JVM `OutgoingReconciliationTest:11,20,29` |
| 06 P2 | Повторялись отмена HTTP, закрытие и разбор, Callback 3 → 1 | MeetSpaceApi, MeetingsApi · общий awaitBody и decode с отдельными лимитами | PASS JVM `AvatarRepositoryTest:122` |
| 06 P2 | Два MessagingApi и два сборщика тела сообщения | DefaultFoundationRepository, DirectCallsApi, MeetingChatApi, MessagingApi · общий запрос при разных маршрутах | PASS JVM `MessagingRepositoryTest:114` |
| 06 P2 | Три таблицы преобразования EXIF → одна, тесты обходили рабочий редактор | BitmapOrientation, AvatarCropBitmap, AvatarImages, ChatMediaLoader · общий поворот и предел ввода | PASS AVD `AvatarImagesTest:57,89,98` |
| 06 P2 | Две карточки и шесть конструкторов значков | WorkspaceControls, WorkspaceHeaderIcons · общая карточка и outlineIcon, сохранены 72 значка | PASS AVD `WorkspaceIconsTest:14,37`, `RecordingsUiTest:49`, `SettingsUiTest:29` |
| 06 P3 | Шесть функций UI без потребителей | CallUi, FoundationUi, ProfileWorkspace · удалены недостижимые объявления | PASS AVD `CallUiTest:128`, `SettingsUiTest:29`<br>PASS · поиск удалённых функций |
| 06 P3 | Две неиспользуемые обёртки, пять токенов и три копии цвета | MessagingViewModel, MeetSpaceTheme · сохранены методы API, общий BrandBlue | PASS · поиск ссылок и ролей темы |
| 06 P3 | Лишний ui-tooling-preview в release и дублирующий minSdk квалификатор | app/build.gradle.kts, libs.versions.toml · удалить зависимость, перенести ic_meetspace_launcher.xml без изменения байтов | PASS · сравнение XML с HEAD и граф release |
| 07 P2 | Окна с учётными данными допускали захват | CredentialScreenPrivacy, MainActivity, ProfileWorkspace · защита окон и Recents с API 33 | PASS AVD `ProfileDesignTest:93,120`<br>PASS · флаги в исходниках |
| 07 P2 | Копирование без метки чувствительности | SensitiveClipboard · 3 действия и 4 области выделения с меткой | PASS AVD `ClipboardPrivacyTest:38,44,49`<br>PASS · подсчёт точек вызова |
| 07 P2 | Пароль оставался после отправки, описание хранения не учитывало неотправленные сообщения | ProfileWorkspace, SettingsUi · очистить поля и уточнить текст | PASS AVD `ProfileDesignTest:120`, `SettingsUiTest:53` |
| 07 P2 | Размер сессии проверялся после чтения | FoundationStores · проверка лимита 32 768 байт перед выделением | PASS JVM `SessionStoragePolicyTest:16,23` |
| 07 P2 | Не было повторной проверки origin и очистки временного jar, DTO выводили секретные поля | ServerOrigin, MeetSpaceApi, SessionCookieJar, DefaultFoundationRepository · проверка HTTPS, маскирование и finally | PASS JVM `ServerOriginTest:17`, `SessionStoragePolicyTest:34`, `FoundationRepositoryTest:62,503` |
| 07 P2 | Устаревшая транзитивная версия Guava | app/build.gradle.kts · ограничение 33.3.1 → 33.7.2-android, совпадений OSV на этапе 07 было 1 → 0 | PASS · граф release, без повтора OSV |
| 07 P3 | Имя приватного ключа отсутствовало в правилах исключения | .gitignore · добавлено точное имя | PASS · git check-ignore |

## 3. Новые/обновлённые тесты и результаты команд

Списки запуска, настройки эмуляторов и результаты приведены в [протоколе этапа 08](08_final_qa.md#3-новыеобновлённые-тесты-и-результаты-команд). Обязательный проход Gradle по data, ssh, media, app и lintDebug выполнен до и после правок. Проверены сборки debug, androidTest, release, AAB, releaseRuntimeClasspath, JNI, два набора Python и локальные проверки установщика. В базовом наборе после правок 726 успешных и 18 условно пропущенных JVM-методов. Все 18 прошли отдельно на изолированных стендах. Python 173 + 16 PASS. В XML последнего локального запуска по списку workflow 253 PASS, 4 SKIP и 0 FAIL. Все четыре съёмки экранов прошли отдельным запуском с явными флагами. На ARM64 с 16 КиБ проверены нативные библиотеки и видеоплеер в debug, обычный запуск APK из итогового AAB с временной подписью и совпадение 43 элементов пакета. Сохранились предупреждения о выравнивании GNU RELRO.

Матрица выше ссылается на 84 уникальных JVM-метода, 48 методов на эмуляторах и восемь узких проверок исходников, ресурсов и зависимостей. Все эти проверки прошли. Они входят в соответствующие серии и не прибавляются повторно. Статические проверки относятся только к названным свойствам. В частности, повтор проверки версии зависимости не обновляет базу результатов за этап 07.

## 4. Метрики до/после (только измеренные)

Для этапов 01–07 см. первую таблицу и разделы 4 исходных отчётов. Данные этапа 08, полученные в том числе на виртуальном Android с программным GPU, приведены в [таблице измерений](08_final_qa.md#4-метрики-допосле-только-измеренные). Результаты инструментированных запусков собраны отдельно от обычного старта приложения.

После всех исправлений прошли 50 циклов звонков и 100 переходов по чатам, в каждой серии дополнительно три прогревочных цикла. Число FD стабильно, 142 и 156 соответственно. PSS после прогрева и в конце серии звонков 248 069 → 252 713 КиБ, чатов 243 190 → 254 230 КиБ. На последнем замере в чатах не осталось состояний старше последнего посещения. В серии захвата экрана с поворотами максимальная измеренная частота на пяти интервалах — 14,91 кадра/с. Наблюдение ограничено виртуальным экраном.

На одном эмуляторе медиана холодного старта процесса после двух прогревов по семи замерам составила 749 → 750 мс. В Perfetto при пересоздании Activity пометку App Deadline Missed получили 86 из 137 → 79 из 140 кадров. В обоих прогонах после стабилизации доступны 0 из 276 отслеживаемых объектов. Данные не подтверждают ускорение на физических устройствах.

## 5. Что не удалось проверить и почему

Физический Android-телефон, планшет, реальные Bluetooth-гарнитуры, высокочастотный экран и мобильная сеть LTE недоступны. Не измерены расход заряда и нагрев. Нет доказательств устойчивости физических звонков 30, 60 и 120 мин. Локальные виртуальные камеры, программный GPU и смена виртуальных сетей эти условия не воспроизводят. Нет одноразового целевого сервера для сквозного provision. Для внешнего push не задан Firebase. Независимая проверка в GitHub Actions, работа x86_64 с 16 КиБ и выпуск подписанного релиза не выполнялись.

## 6. Оставшиеся риски и рекомендации следующему этапу

Перед выпуском воспроизвести профиль нагрузки на физических ARM64-устройствах, замерить пропуски кадров, температуру и батарею. Отдельно проверить виртуальные и физические аудиомаршруты и длительную запись, фоновый push и восстановление SSH-установки на одноразовом хосте. Проверить отмеченные в протоколе пакета сегменты GNU RELRO при обновлении нативных библиотек. Не переносить выводы одной архитектуры на другую.

### Исполненные этапы и границы изменений

Сводка охватывает 01–08. Серверные исходники, контракты API, конфигурация SSH, номер версии и постоянная подпись приложения в ходе этапа 08 не менялись.

### Состав рабочего дерева относительно HEAD

В списке 133 пути, включая отчёты и оба пути перенесённого XML. «Новый» означает отсутствие пути в индексе. В этом перечне присутствуют правки предыдущих этапов и файлы, уже изменённые на старте. Каталоги сборок и временные стенды исключены.

- `./` — `.gitignore` · изменён
- `.github/workflows/` — `android-quality.yml` · изменён
- `app/` — `build.gradle.kts` · изменён
- `app/src/androidTest/java/com/meetspace/app/` — `AccountMediaPanelsTest.kt` · изменён, `AccountNotificationSettingsTest.kt` · изменён, `AuditOfflineLifecycleTest.kt` · изменён, `AvatarEditorViewModelTest.kt` · изменён, `AvatarImagesTest.kt` · изменён, `CallGalleryOrientationTest.kt` · изменён, `CallLifecyclePriorityTest.kt` · изменён, `CallUiTest.kt` · изменён, `ClipboardPrivacyTest.kt` · новый, `LiveAuthTest.kt` · изменён, `LiveCallGalleryTest.kt` · новый, `LiveCallTest.kt` · изменён, `LiveRecordingsTest.kt` · изменён, `MeetingsUiTest.kt` · изменён, `MessagingUiTest.kt` · изменён, `ProfileDesignTest.kt` · изменён, `QualityLifecycleTest.kt` · изменён, `RecordingInlinePlayerTest.kt` · изменён, `RecordingPreviewTest.kt` · изменён, `RecordingsUiTest.kt` · изменён, `ScreenShareProjectionTest.kt` · изменён, `SettingsUiTest.kt` · изменён, `SpeakingIndicatorUiTest.kt` · изменён, `ThumbnailRequestsTest.kt` · новый, `VideoContentLifecycleTest.kt` · новый, `WorkspaceIconsTest.kt` · новый
- `app/src/main/java/com/meetspace/app/` — `AvatarCropBitmap.kt` · изменён, `AvatarEditorViewModel.kt` · изменён, `AvatarImages.kt` · изменён, `BitmapOrientation.kt` · новый, `CallDiscussionViewModel.kt` · изменён, `ChatMediaLoader.kt` · изменён, `CredentialScreenPrivacy.kt` · новый, `DirectCallViewModel.kt` · изменён, `FoundationViewModel.kt` · изменён, `InstallerViewModel.kt` · изменён, `MainActivity.kt` · изменён, `MeetingsViewModel.kt` · изменён, `MessagingHost.kt` · изменён, `MessagingViewModel.kt` · изменён, `OutgoingReconciliation.kt` · новый, `PageCursorHistory.kt` · новый, `PersonalCallHost.kt` · изменён, `RecordingPlayer.kt` · изменён, `RecordingPreviewLoader.kt` · изменён, `RecordingsHost.kt` · изменён, `RecordingsViewModel.kt` · изменён, `SshWizardViewModel.kt` · изменён, `ThumbnailRequests.kt` · новый
- `app/src/main/java/com/meetspace/app/ui/` — `AccountMediaPanels.kt` · изменён, `AccountMediaSettings.kt` · изменён, `AccountNotificationPanel.kt` · изменён, `CalendarDashboard.kt` · изменён, `CallCameraLayouts.kt` · изменён, `CallIcons.kt` · изменён, `CallShareUi.kt` · изменён, `CallSpeaking.kt` · изменён, `CallUi.kt` · изменён, `CallsDashboard.kt` · изменён, `ChatMessageIcons.kt` · изменён, `FoundationUi.kt` · изменён, `MeetingIcons.kt` · изменён, `MeetingInviteUi.kt` · изменён, `MeetingRoomUi.kt` · изменён, `MeetingsUi.kt` · изменён, `MessageActionsDialog.kt` · изменён, `MessagingUi.kt` · изменён, `OnboardingArtwork.kt` · изменён, `OnboardingIcons.kt` · изменён, `PersonalCallUi.kt` · изменён, `ProfileWorkspace.kt` · изменён, `RecordingIcons.kt` · изменён, `RecordingsRefresh.kt` · изменён, `RecordingsUi.kt` · изменён, `SensitiveClipboard.kt` · новый, `SettingsUi.kt` · изменён, `WorkspaceControls.kt` · изменён, `WorkspaceHeaderIcons.kt` · изменён
- `app/src/main/res/mipmap-anydpi/` — `ic_meetspace_launcher.xml` · новый
- `app/src/main/res/mipmap-anydpi-v26/` — `ic_meetspace_launcher.xml` · удалён
- `app/src/test/java/com/meetspace/app/` — `CallDiscussionViewModelTest.kt` · изменён, `DirectCallViewModelTest.kt` · изменён, `FoundationViewModelTest.kt` · изменён, `InstallerViewModelTest.kt` · изменён, `MeetingsViewModelTest.kt` · изменён, `MessagingViewModelTest.kt` · изменён, `OutgoingReconciliationTest.kt` · новый, `RecordingsViewModelTest.kt` · изменён, `SshWizardViewModelTest.kt` · изменён
- `audit/android/` — `01_architecture_bugs.md` · новый, `02_memory_leaks.md` · новый, `03_webrtc_media.md` · новый, `04_compose_performance.md` · новый, `05_concurrency_network_ssh.md` · новый, `06_dedup_dead_code.md` · новый, `07_security_privacy.md` · новый, `08_final_qa.md` · новый, `ANDROID_CODE_AUDIT_AND_OPTIMIZATION_REPORT.md` · новый
- `core/data/src/main/kotlin/com/meetspace/core/data/` — `DefaultFoundationRepository.kt` · изменён, `DirectCallsApi.kt` · изменён, `FoundationStores.kt` · изменён, `MeetSpaceApi.kt` · изменён, `MeetingChatApi.kt` · изменён, `MeetingsApi.kt` · изменён, `MessagingApi.kt` · изменён, `MessagingRepository.kt` · изменён, `ScopedCallSignaling.kt` · изменён, `ScopedRecordingAccess.kt` · изменён, `ScopedUserEvents.kt` · изменён, `ServerOrigin.kt` · изменён, `SessionCookieJar.kt` · изменён
- `core/data/src/test/kotlin/com/meetspace/core/data/` — `AvatarRepositoryTest.kt` · изменён, `FoundationRepositoryTest.kt` · изменён, `MeetingsRepositoryTest.kt` · изменён, `MessagingRepositoryTest.kt` · изменён, `RecordingsRepositoryTest.kt` · изменён, `ServerOriginTest.kt` · изменён, `SessionStoragePolicyTest.kt` · новый
- `core/designsystem/src/main/java/com/meetspace/core/designsystem/` — `MeetSpaceTheme.kt` · изменён
- `core/media/src/main/kotlin/com/meetspace/core/media/` — `CallAudio.kt` · изменён, `CallEngine.kt` · изменён, `CallProtocol.kt` · изменён, `CallState.kt` · изменён
- `core/media/src/test/kotlin/com/meetspace/core/media/` — `CallAudioTest.kt` · новый, `CallProtocolTest.kt` · изменён, `VideoFeedTest.kt` · новый
- `core/model/src/main/kotlin/com/meetspace/core/model/` — `Registration.kt` · изменён
- `core/ssh/src/main/kotlin/com/meetspace/core/ssh/` — `SshInstallerRepository.kt` · изменён
- `core/ssh/src/test/kotlin/com/meetspace/core/ssh/` — `InstallerProtocolTest.kt` · изменён
- `gradle/` — `libs.versions.toml` · изменён

### Изменения непосредственно за этап 08

Побайтовое сравнение с локальным снимком перед этапом, включая новые отчёты.

- `.github/workflows/android-quality.yml`
- `app/src/androidTest/java/com/meetspace/app/AccountNotificationSettingsTest.kt`
- `app/src/androidTest/java/com/meetspace/app/LiveCallTest.kt`
- `app/src/androidTest/java/com/meetspace/app/LiveRecordingsTest.kt`
- `app/src/main/java/com/meetspace/app/MainActivity.kt`
- `app/src/main/java/com/meetspace/app/MessagingViewModel.kt`
- `app/src/main/java/com/meetspace/app/ui/AccountNotificationPanel.kt`
- `app/src/test/java/com/meetspace/app/MessagingViewModelTest.kt`
- `audit/android/08_final_qa.md`
- `audit/android/ANDROID_CODE_AUDIT_AND_OPTIMIZATION_REPORT.md`
