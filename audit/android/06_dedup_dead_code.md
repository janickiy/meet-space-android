# Этап 06. Дублирование, мёртвый код и ресурсы

3 декабря 2026 · MeetSpace Android 0.6.21 (66) · `main` · `49a677c651e9087f0ef31918fac0e12960ce1a28`.

Все пять предыдущих отчётов доступны и относятся к тому же HEAD. Перед началом сохранены снимок исходников, состояние дерева, статистика и контрольная сумма изменений. Было 70 изменённых отслеживаемых файлов и 12 новых, индекс пуст. SHA-256 исходного `git diff` — `d1837f57fdcb0fb0397ef964a83ef6647649936299a1d6f5f79d460fa6bf3ec2`. Сравнение снимка с индексом по исходникам дало тот же результат. Исходная release-сборка, анализ R8 и Lint выполнялись в отдельной копии. Строки первого раздела приведены для снимка, второго — после исправлений.

Сверены настройки и сборочные файлы шести модулей, каталог версий, Wrapper и Android quality. macOS arm64, Temurin 17.0.20.1+1, Gradle 8.13, AGP 8.13.2, Kotlin 2.2.21, Compose BOM 2025.10.01, Android SDK 26/36/36 (min/target/compile), Build Tools 35.0.0. Coroutines 1.10.2, Serialization 1.9.0, OkHttp 4.12.0, JSch 2.28.8, WebRTC 144.7559.15. Тесты используют JUnit 4, MockWebServer, Compose и штатный MeetSpaceTestRunner. Локальный AVD Android 16 / API 36 arm64.

Из этапов 01–05 сохранены разделение черновиков и отправки, область аккаунта, владение bitmap и видеоресурсами, жизненный цикл вызова, раздельные курсоры, одноразовые тела HTTP-запросов и восстановление установки. Нативные утечки, пропуски кадров и поведение на физическом устройстве остаются отдельными предметами измерения.

## 1. Список находок P0–P3 с подтверждением

| Приоритет | До правок | Подтверждение |
|---|---|---|
| P2 | `MessagingViewModel.kt:334,340,369–370`, `CallDiscussionViewModel.kt:181,186,209–210` | Две вложенные сверки сообщений и четыре одинаковых обновления признаков неудачной отправки. На непересекающихся списках 100 × 100 исходная реализация проверяла автора 10 000 раз. |
| P2 | `MeetSpaceApi.kt:254,278,304,401`, `MeetingsApi.kt:195` | Три OkHttp Callback повторяли присоединение отмены и закрытие Response, два декодера одинаково преобразовывали ошибки DTO. Проверены разные ограничения JSON, JPEG и файлов. |
| P2 | `DefaultFoundationRepository.kt:63,222,331`, `DirectCallsApi.kt:20`, `MeetingChatApi.kt:33–34,47,120` | Два экземпляра MessagingApi без собственного состояния, две реализации запроса и тела ChatMessageInput. Встреча дважды разбирала один входной курсор. Тесты на исходной версии подтвердили одинаковые правила отправки при разных маршрутах. |
| P2 | `AvatarCropBitmap.kt:40–58`, `AvatarImages.kt:230–283`, `ChatMediaLoader.kt:187–203` | Три одинаковых таблицы поворота и отражения по EXIF. Старый нормализатор с другими ограничениями на изображение проверялся только в AvatarImagesTest. В рабочем редакторе используются decodeAvatarCropSource и exportAvatarCrop. |
| P2 | `SettingsUi.kt:111`, `RecordingsUi.kt:140`, `CallIcons.kt:54`, `ChatMessageIcons.kt:47`, `MeetingIcons.kt:35`, `OnboardingIcons.kt:18`, `RecordingIcons.kt:17`, `WorkspaceHeaderIcons.kt:26` | Две одинаковые карточки и шесть сборщиков контурных значков. Различия у значков включали префикс имени, толщину контура, зеркалирование и отдельную заливку микрофона. |
| P3 | `CallUi.kt:1037`, `FoundationUi.kt:883,901,923,1035`, `ProfileWorkspace.kt:526` | У ParticipantPanel, ServerInfo, CapabilityInfo, локальной initials и AccountToggle нет потребителей. Detail вызывается только из удаляемой пары информационных блоков. Сверены Kotlin PSI, все варианты исходников, маршруты и отчёт R8 об удалённом коде. |
| P3 | `MessagingViewModel.kt:787–788`, `MeetSpaceTheme.kt:23–29` | У обёрток changeRole и transferOwnership нет вызовов в действиях интерфейса, тестах или через имена. Пять токенов не читались, а значение BrandBlue было вручную скопировано в трёх ролях темы. |
| P3 | `app/build.gradle.kts:68`, `gradle/libs.versions.toml:26`, `app/src/main/res/mipmap-anydpi-v26/` | В releaseRuntimeClasspath попал ui-tooling-preview без использования Preview. Lint ObsoleteSdkInt указал на лишний квалификатор API 26 при минимальном API 26. |

Подтверждённых P0/P1 по критериям этого этапа нет. Одинаковые сигнатуры параметров MeetingDetailsDialog и содержимого окна, совпадения имён DTO и функций из разных пакетов не доказывают дублирования. Их оставили. Внешние программные потребители отдельных библиотек проекта в Gradle не заявлены.

## 2. Что исправлено, файл:строка, почему

| Где | Решение |
|---|---|
| app · `OutgoingReconciliation.kt:4–18`, `MessagingViewModel.kt:334,340,369`, `CallDiscussionViewModel.kt:181,186,209` | Серверные ID собственных отправок собираются в множество один раз. Сначала формируется снимок совпавших строк текущего диалога, затем каждая ViewModel отменяет свои задачи и удаляет подтверждённые сообщения. Повторная ошибка не воссоздаёт удалённую строку. Удалены две недостижимые обёртки управления группой. Методы репозитория сохранены в `DefaultFoundationRepository.kt:176,180` для API и CurrentApiMutationTest. |
| data · `MeetSpaceApi.kt:85,176,254,276–320` | Единый awaitBody выполняет отмену и закрытие ответа, а awaitBinaryBody учитывает диапазон или точный размер. Недоставленные байты очищаются. JSON сохраняет проверку статуса, тип и лимит. Общий decode обслуживает типизированные DTO. Потоковый экспорт ScopedRecordingAccess оставлен отдельно. |
| data · `DefaultFoundationRepository.kt:48–50,207,312`, `DirectCallsApi.kt:19`, `MeetingChatApi.kt:30–47`, `MessagingApi.kt:12,206–212` | Переиспользуются один экземпляр MessagingApi, один метод запроса и одна проверка ChatMessageInput. Права, автор ответа, маршруты conversations/conferences, форматы страниц и проверки файлов по-прежнему разделены. |
| app · `BitmapOrientation.kt:7–33`, `AvatarCropBitmap.kt:11,34`, `ChatMediaLoader.kt:184`, `AvatarImages.kt:224–238` | Вместо старого normalizeAvatarImage тесты проходят через рабочий редактор. Обе ветки используют единое преобразование EXIF. При отсутствии преобразования возвращается исходный bitmap, при замене освобождается прежний. У загрузки и декодирования аватара общий предел 8 МиБ. Отдельные ограничения миниатюр и чата сохранены. |
| app · `WorkspaceControls.kt:69`, `WorkspaceHeaderIcons.kt:30` | WorkspaceCard используется в восьми местах настроек и записей. Общий outlineIcon сохраняет геометрию, 1,75/1,8 единицы толщины, RTL стрелки и отдельный MicFill. Удалены шесть неиспользуемых функций UI и ненужные импорты. Действующие MeetingRoomPanel и NotificationSwitch сохранены. |
| designsystem · `MeetSpaceTheme.kt:21–31,94` | Удалены FormWidth, ContentWidth, PagePadding, BrandViolet и BrandCyan после сверки ссылок и R8. Для трёх ролей применён существующий BrandBlue. Цвета, CardShape, MinimumTouchTarget и шрифты сохранены. |
| Сборка и ресурсы | Удалены прямая зависимость ui-tooling-preview и её псевдоним. Debug-инструменты Compose и манифест для тестов сохранены. Файл `app/src/main/res/mipmap-anydpi-v26/ic_meetspace_launcher.xml` перенесён в `app/src/main/res/mipmap-anydpi/ic_meetspace_launcher.xml` с тем же именем ресурса и теми же байтами. Это единственный исчезнувший путь. Файлов без замены не удаляли. |
| CI · `.github/workflows/android-quality.yml:171` | В список автономных тестов добавлены AvatarCropBitmapTest, WorkspaceIconsTest и OutgoingMessageStoreAndroidTest. Обновлённый AvatarImagesTest уже входил в список. |

## 3. Новые/обновлённые тесты и результаты команд

### Инвентаризация и динамические вызовы

| Пункт | Результат и решение |
|---|---|
| Ссылки, IDE и R8 | PASS · локальная инспекция Kotlin PSI из kotlin-compiler-embeddable 2.2.21. KtPsiFactory и PsiTreeUtil проверили объявления, ссылки KtNameReferenceExpression и ошибки синтаксиса в 271 исходном и 275 итоговых Kotlin-файлах, включая тесты. Ошибок разбора нет. Дополнительно выполнен поиск по строкам, XML, Gradle и скриптам. Сверены `usage.txt` исходного R8 и реальные вызовы. Совпадение имён проверялось вручную. Полная IDE-инспекция указана в разделе 5. |
| Архитектура, навигация, варианты | PASS · девять ViewModel, фабрики и ручная сборка в `MeetSpaceApplication.kt:23–48`, `MainActivity.kt:139–363`. Семь интерфейсов репозитория используются через приведения, оставлены. Отдельный слой классов UseCase и граф NavHost не обнаружены. Сверены FoundationScreen, WorkspaceTab, адресаты уведомлений, события Intent и манифест. Входящего VIEW-фильтра ссылок в основном манифесте нет. В Gradle нет productFlavors. Проверены main, debug, test, androidTest, release с R8. |
| Сериализация и косвенные обращения | PASS · оставлены аннотированные DTO, сериализаторы Kotlin, потребители API и разные модели выдачи. Правила `app/proguard-rules.pro`, `core/media/consumer-rules.pro`, `core/ssh/consumer-rules.pro` и правила зависимостей сохранены. Учтены обращения WebRTC/JNI Zero к именам и динамическая загрузка реализаций JSch. |
| Флаги и компоненты | PASS · проверены launcher, MeetSpaceApplication, MainActivity, ScreenShareService с mediaProjection, разрешения камеры, микрофона, Bluetooth, сети, уведомлений и foreground service. FCM_CONFIGURED и сервис зависят от google-services.json, PushSyncWorker ставится в очередь из `PushController.kt:197`. WorkManager, Firebase, opt-in LeakCanary, флаги стендов и `MeetSpaceTestRunner` из `LiveCallBackend.kt:26` сохранены. Подтверждённых устаревших флагов нет. |
| Ресурсы и зависимости | PASS · app_name, Theme.MeetSpace и два XML резервного копирования читаются из манифеста. Launcher ссылается на ic_meetspace. Inter Regular и SemiBold читаются в `MeetSpaceTheme.kt:104–108`. Лицензии оставлены в поставке. Файл chat-preview-sample.mp4 используется в MessagingUiTest. Adaptive и window-core используются в FoundationUi, Espresso и UiAutomator в androidTest. Lint не выявил UnusedResources. |
| Установщик | PASS · `app/build.gradle.kts:26` подключает v1 и legacy, `core/ssh/build.gradle.kts` объявляет тестовые входы. `InstallerProtocol.kt:164–180` задаёт пять имён и выбор комплекта. `SshInstallerRepository.kt:36–43,61,78,86,102` читает текущий комплект и четыре исторических, включая восстановление pending. Все оставлены. InstallerFixtureFactory из src/debug нужен InstallerLiveTest. |

### Проверки и команды

В исходной копии отдельно выполнены release, оба варианта Lint и dependencyInsight. В финальной сборке флаги MEETSPACE_STAGE05_LIVE…MEETSPACE_STAGE08_LIVE выключены. Ни ключ подписи, ни настройки реальных аккаунтов для этого этапа не использовались.

```sh
./gradlew --offline :app:dependencyInsight --configuration releaseRuntimeClasspath --dependency ui-tooling-preview
./gradlew --offline :app:dependencies --configuration releaseRuntimeClasspath
./gradlew --offline --max-workers=3 --continue :app:assembleDebug :app:assembleDebugAndroidTest \
  testDebugUnitTest :core:model:test lintDebug lintRelease :app:assembleRelease :app:bundleRelease
python3 -m unittest discover -s installer/tests -p 'test_*.py' -v
python3 -m unittest discover -s testing/stage09 -p 'test_*.py' -v
.audit/tools/actionlint-1.7.12/actionlint .github/workflows/android-quality.yml
adb shell am instrument -w -r -e class "$classes" -e auditOffline true \
  com.meetspace.app.test/com.meetspace.app.MeetSpaceTestRunner
apk=app/build/outputs/apk/release/app-release-unsigned.apk
analyzer="$ANDROID_HOME/cmdline-tools/latest/bin/apkanalyzer"
"$analyzer" dex code --class org.jni_zero.JniInit --method 'init()[Ljava/lang/Object;' "$apk"
"$analyzer" dex code --class org.jni_zero.JniUtil "$apk"
python3 testing/stage09/verify_artifacts.py --bundletool .audit/tools/bundletool/bundletool-all-1.18.3.jar \
  --version 0.6.21 --version-code 66 --report "$D/artifacts.json"
git diff --check
git diff --cached --check
```

D — приватный временный каталог прогона. В classes передавалась выборка автономных тестов.

- PASS · JVM. В XML 736 тестов, 718 прошли, 18 SKIP, 0 ошибок. Включены три новых OutgoingReconciliationTest по автору, назначению, сложности, повторной ошибке и удалению строки. Два новых теста MockWebServer в `AvatarRepositoryTest.kt:122` и `MessagingRepositoryTest.kt:114` проверили границы порционного ответа, точный размер файла, запросы обоих видов чата и отклонение невалидных данных до отправки. Эти два теста прошли и на исходном коде.
- PASS · Python. Установщик 173/173, проверки инструментов сборки 16/16. Actionlint прошёл.
- PASS · Android, планшет 2560 × 1600 px при 320 dpi. 83/83 за 190,44 с. Пройдены WorkspaceIconsTest, AvatarImagesTest, AvatarCropBitmapTest, AvatarCropEditorUiTest, OutgoingMessageStoreAndroidTest, NativeLibrariesSmokeTest, SettingsUiTest, ParticipantManagementTest, AccountNotificationSettingsTest, RecordingsUiTest, NavigationAvatarUiTest, ProfileAvatarUiTest и FoundationUiTest. В CallUiTest, MeetingsUiTest и MessagingUiTest выбраны 9 сценариев по предвходу, списку участников, действиям встречи, фильтрам, постраничной загрузке, повторной отправке, меню и просмотру медиа.
- PASS · в `AvatarImagesTest.kt:57,89,98` проверяются рабочее кадрирование и удаление метаданных, граница чтения 8 МиБ, порядок пикселей и освобождение bitmap для всех восьми вариантов EXIF. В `WorkspaceIconsTest.kt:13,37` проверяются размеры, стили, зеркалирование и отдельная заливка микрофона. Отдельно сравнены исходные определения 72 значков во всех шести файлах.
- PASS · Android, телефон 780 × 1688 px при 320 dpi. 24/24 за 46,731 с. Повторены проверки значков, аватаров, настроек, навигации, нативных библиотек, списка участников, фильтров, меню чатов и медиа. Эта выборка пересекается с планшетной.
- PASS · Gradle dependencyInsight показал ui-tooling-preview 1.9.4 на входе и отсутствие совпадений на выходе для releaseRuntimeClasspath. В итоговом графе остались Firebase Messaging 25.0.1, WorkManager 2.10.5, WebRTC и JSch.
- PASS · сравнение упакованных манифестов до и после с помощью apkanalyzer. Одинаковые 14 uses-permission, 2 activity, 9 service, 11 receiver и 2 provider с учётом манифестов библиотек. Сверены имена классов компонентов, JSch, WebRTC и JNI Zero в mapping.txt. Оба файла Inter найдены в release APK с исходным содержимым.
- PASS · debug APK, тестовый APK, минифицированный неподписанный release APK и AAB. Оба запроса apkanalyzer из workflow подтвердили JniInit.init и JniUtil. В каждом из трёх пакетов приложения побайтно сверены все 25 файлов установщика и 5 файлов лицензий. Тестовый ролик в основные артефакты не попал.
- PASS · основные статические проверки упаковки. Итоговое состояние инструмента — `STATIC_PACKAGING_CHECKS_PASSED_WITH_RELRO_FINDINGS`. Все проверенные 64-битные сегменты LOAD совместимы с 16 КиБ. Отдельная проверка выравнивания концов GNU RELRO дала замечания для libandroidx.graphics.path.so (arm64-v8a и x86_64) и libjingle_peerconnection_so.so (x86_64). Все 12 нативных библиотек release APK побайтно совпадают с исходной сборкой. Запуск на системе со страницами 16 КиБ в этот этап не входил. Эти замечания не доказывают сбой загрузки.
- PASS · Lint Debug и Release без ошибок, по одной подсказке. Число предупреждений уменьшилось на шесть в каждом варианте. Новых категорий замечаний нет. Обе проверки git diff --check, отдельное сравнение со снимком, контроль новых файлов и прежних отчётов прошли.

## 4. Метрики до/после (только измеренные)

| Показатель | До | После |
|---|---:|---:|
| Строки Kotlin в main шести модулей по splitlines, включая пустые | 30 060 | 29 752 |
| Kotlin-файлы в main | 146 | 148 |
| Строки в шести затронутых файлах core:data | 2 257 | 2 184 |
| Callback для ограниченных HTTP-ответов | 3 | 1 |
| Сборщики тела отправки сообщения | 2 | 1 |
| Проверки автора при 100 исходящих × 100 серверных сообщениях | 10 000 | 100 |
| Чтения selfId в том же сценарии | 10 000 | 1 |
| Таблицы поворота EXIF | 3 | 1 |
| Реализации карточки настроек и записей | 2 | 1 |
| Реализации отрисовки контуров | 6 | 1 |
| Определения значков | 72 | 72 |
| Подписанные комплекты установщика | 5 | 5 |
| Размер неподписанного release APK, байты | 53 425 312 | 53 425 119 |
| Суммарный размер DEX в release APK без сжатия, байты | 7 873 900 | 7 871 816 |
| Предупреждения Lint Debug | 57 | 51 |
| Предупреждения Lint Release | 56 | 50 |
| ui-tooling-preview в releaseRuntimeClasspath | 1.9.4 | отсутствует |

Для подсчёта сверки старое выражение извлечено из снимка MessagingViewModel. Обе реализации скомпилированы Kotlin 2.2.21 и запущены на непересекающихся ID одной комнаты. У обеих пустой результат. Новая реализация дополнительно выполняет 100 проверок в множестве. Измерялись обращения, а не длительность. Два новых файла в main содержат общие операции с фото и исходящими сообщениями. Размер APK изменился всего на 193 байта. R8 уже исключал значительную часть недостижимой логики. Разница строк не служит оценкой быстродействия.

## 5. Что не удалось проверить и почему

- SKIP · по условиям JUnit не запускались CurrentApiMutationTest (4), LiveApiCompatibilityTest (1), LiveMeetingsRepositoryTest (2), LiveMessagingRepositoryTest (3), LiveNotificationPreferencesTest (1), LiveRecordingsBackendTest (4), LiveRegistrationDirectCallsTest (3). Требуются отдельные включаемые стенды. Сценарии прошлого этапа не засчитаны как новый прогон.
- BLOCKED · в среде отсутствуют Android Studio, IDEA и inspect.sh. Выполнены проверка PSI, Android Lint, компиляция, поиск косвенных ссылок и сравнение R8. Полная инспекция IDE с разрешением типов не запускалась.
- SKIP · нет физического телефона или планшета и конфигурации Firebase. Для сборки с выключенным FCM R8 удаляет PushSyncWorker и до, и после правок. Вариант с включённым FCM не проверен. На VPS установка не запускалась.
- SKIP · удалённый GitHub Actions, подписание и публикация не запрашивались. Проверки JNI в минифицированном APK статические. Запуск нативных библиотек проверялся на эмуляторе в debug.

## 6. Оставшиеся риски и рекомендации следующему этапу

- В итоговой проверке выполнить запуск с размером страницы 16 КиБ на arm64-v8a и x86_64. Сравнить фактическую загрузку библиотек с предупреждениями статического анализатора.

- При проверке варианта с Firebase на изолированном стенде включить отдельный тест доставки через Worker после перезапуска приложения. Сохранить зависимости и регистрацию по имени даже при отсутствии ссылок в выключенном варианте.
- Для дальнейшего сопровождения сохранить проверку доступности всех файлов старых заданий после упаковки, разделение полномочий и форматов ответов двух чатов. Удаление исторических комплектов требует подтверждения окончания их поддержки.
- На финальной проверке повторить сценарии с физическими устройствами, медленной сетью, большими вложениями и сменой аккаунта. Измерения PSS, RTP и пропусков декодера из предыдущих отчётов здесь не повторялись.
