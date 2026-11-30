# Книга граблей (`PITFALLS.md`) — «Кӗсье Тӳме / кТӳме»

Короткие рецепты по неочевидным ловушкам сборки, Jetpack Compose, DataStore и Android `InputMethodService`, на которые уже наступали в проекте.

---

## Сборка, Gradle и подпись (Windows / JDK)

- **Пробелы в путях Windows и Kotlin Daemon:** в `src/gradle.properties` установлен `kotlin.incremental=false` → не удалять, он предотвращает `java.rmi.UnmarshalException` в Kotlin-демоне.
- **Файл `src/gradle/gradle-daemon-jvm.properties` удалён намеренно:** он задавал `toolchainVersion=25`, из-за чего `lintDebug` падал на `> 25.0.3` в `JavaVersion.parse`, игнорируя `org.gradle.java.home` → никогда не создавать его заново (в том числе через `updateDaemonJvm`); JDK 21 задаётся в пользовательском `~/.gradle/gradle.properties`.
- **Ключ релиза `ktume-release.jks` и Obtainium:** SHA-256 отпечаток сертификата опубликован в `README.md` и жёстко сверяется Obtainium при обновлениях → всегда хранить резервную копию `.jks` и паролей **вне** рабочей папки проекта.
- **Словари `src/app/src/main/assets/dict/cv.tsv` и `ru.tsv`:** не править вручную → пересобирать только скриптом `tools/dictionaries/build_dictionaries.py` (в шапке — источники и контрольные суммы; `ru.tsv` под CC BY-SA 4.0 отражён в `docs/THIRD_PARTY_NOTICES.md`).
- **Сборка в `git worktree` и `ANDROID_HOME`:** файл `src/local.properties` добавлен в `.gitignore` и не переносится в новые worktree → при запуске Gradle из worktree задавать `$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"`.

## Хранение настроек (Jetpack DataStore)

- **Смена значения по умолчанию уже существующей настройки:** если ключ уже записан на телефоне пользователя, новый дефолт в `KeyboardPreferences()` не применится сам → обязательно поднимать суффикс версии ключа в `PreferencesRepository` (например, `_v5` → `_v6`, при необходимости с fallback-чтением старого ключа).
- **Гонка при старте экрана настроек:** без гейта загрузки стартовый снимок дефолтов перезатирает пользовательские настройки и кастомные раскладки → `SettingsActivity` ждёт `PreferencesRepository.loaded == true` (выставляется в `finally`), а ранние изменения защищены флагом `hasPendingUserUpdate`.
- **Личный словарь (`personal_words_v1`) и активный язык (`active_lang_v1`):** хранятся отдельными ключами от основного `update` настроек → «Сбросить все настройки» не должен стирать личный словарь пользователя, а в полях с `IME_FLAG_NO_PERSONALIZED_LEARNING` (инкогнито) словарь не пополняется.
- **Отказ от записи дефолтных `customRowsByLang`:** `PreferencesRepository.update` сохраняет `custom_rows_v3_*` только когда ряды отличаются от эталонных (`shouldPersistCustomRows`), а при совпадении удаляет ключ из DataStore, чтобы будущие обновления стандартных раскладок доходили до пользователей.
- **Запрет облачного бэкапа и D2D-переноса на Android 12+:** одного `android:allowBackup="false"` недостаточно для блокировки Device-to-Device переноса → в `AndroidManifest.xml` также подключены `android:fullBackupContent="false"` и `res/xml/data_extraction_rules.xml`.

## Compose UI, жесты и геометрия клавиатуры

- **Соты (`HoneycombHexGrid.kt`) и смещённые попадания:** ряды сот рисуются с вертикальным шагом `0.8 × keyHeight` и перекрываются → каждый `Row` обязан иметь `.height(rowHitHeight).clipToBounds()` (обрезает и отрисовку, и hit-test, иначе тап по низу клавиши печатает букву из ряда ниже).
- **Устаревший API кривых в `Canvas` (`KesjeIcons.kt`):** в современном Compose `Path` использовать `quadraticTo(...)`, а не депрекейтнутый `quadraticBezierTo(...)` (даёт предупреждения компилятора).
- **Замыкания внутри `pointerInput`, `BoxWithConstraints` и локальные `::functionRef` (`Toolbar.kt`, `Keys.kt`, `KeyboardScreen.kt`, `SettingsPreviewBench.kt`):** долгоживущие жестовые корутины и сабкомпозиция `BoxWithConstraints` в связке со ссылками на локальные функции Kotlin (`::commitTrackedText`, где `FunctionReference.equals` игнорирует захваченные локальные переменные) удерживают старые коллбэки первой композиции → все коллбэки и срез `TextFieldValue` оборачивать в `rememberUpdatedState`.
- **Альбомная геометрия (`compactLandscape`):** сжатие высоты в ландшафте считается чистой функцией `resolveEffectiveGeometry` (`renderPrefs`) во время рендера → никогда не мутировать сохранённые портретные настройки пользователя при повороте экрана.
- **Системный `fontScale` на сетке клавиатуры и ступенях высоты (`KeyboardScreen.kt`, `SettingsComponents.kt`):** при крупном системном масштабе шрифта (`1.5–2.0x`) подписи в фиксированных ячейках клавиатуры и карточках `KeyboardHeightPresetSelector` обрезаются → ограничивать `LocalDensity` по `fontScale.coerceAtMost(1.15f)`.
- **Edge-to-Edge в `SettingsActivity`:** на API 26–37 использовать `enableEdgeToEdge(...)` в `onCreate` и `DisposableEffect(activePalette.isDark)` с `SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)` / `SystemBarStyle.dark(AndroidColor.TRANSPARENT)`, а не устаревшие API вроде `window.statusBarColor`.
- **Адаптивный `LongPressVariantsPopup` (`Keys.kt`, `KeyboardLayouts.kt`):** при 6–7 вариантах на узком экране фиксированный шаг вылезал за границу экрана или сдвигал `v0` мимо пальца → рассчитывать размеры ячеек и шага через `computeLongPressCellLayout`, сохраняя `v0` строго над нажатой клавишей.
- **Баннер активации IME (`SettingsActivity.kt`):** `showInputMethodPicker()` открывает системный диалог поверх Activity без вызова `onPause`/`onResume` → обновлять статус (`readImeActivationStatus`, 0 разрешений) не только в `onResume`, но и в `onWindowFocusChanged(hasFocus)`.
- **WCAG 2.1 контраст и TalkBack (`ThemePalettes.kt`, `Keys.kt`):** проверять все пары текста и фона (включая `hintText/keyBg`, `hintText/specialKeyBg` и `accentText/accentBg`) на контраст `>= 4.5:1`, а в `BALANCED_26` пробрасывать варианты Long-Press и свайпа влево в `customActions`.

## Android IME, `InputConnection` и Unicode

- **`Backspace` и `Enter` в пустых полях, SMS-ячейках и терминалах (`TYPE_NULL`):** `deleteSurroundingText` там игнорируется → в пустом поле и в `TYPE_NULL` отправлять нажатия клавиш `KEYCODE_DEL` / `KEYCODE_ENTER` через `sendDownUpKeyEvents`.
- **Удаление символов и свайп-удаление слов:** никогда не резать строку по `Char` (`length - 1`) → использовать `BreakIterator` (`computeLastGraphemeLength`, `computeDeleteWordLength`), чтобы не рвать суррогатные пары и ZWJ-эмодзи на границе окна и не пробивать `\n`.
- **Составные правки (`", "`, автозамена, автозаглавные имена):** оборачивать в `beginBatchEdit()` / `endBatchEdit()`, иначе редакторы дёргают курсор и ломают историю Undo.
- **«Ложная латиница» (`ăĕçÿ → ӑӗҫӳ`) при вставке из буфера:** предварительно приводить текст из NFD к NFC (`Normalizer.Form.NFC`, как и в `build_dictionaries.py`), исправлять **только** в словах, где уже есть кириллица, и **никогда** в полях паролей (`isPasswordInputType`), чтобы не портить пароли и настоящий латинский/французский/чувашско-латинский текст (`garçon`, `Çăvaş`).
- **Поля `CAP_CHARACTERS` (ввод капсом подряд):** синхронизировать автозаглавную на каждый инкремент `editorContextVersion`, а не только при смене `Boolean` `false → true`, иначе заглавной окажется только первая буква.
- **`ViewTree*Owner` в `InputMethodService`:** в `KesjeImeService` привязывать `LifecycleOwner`, `ViewModelStoreOwner` и `SavedStateRegistryOwner` и к `window.window.decorView`, и к самому `ComposeView`. При переключении подтипа IME фильтровать промежуточные коллбэки системы через `pendingSubtypeLang`.
- **Нижний отступ и `NavigationBarFrame` в IME на Android 15–17 (`KeyboardScreen.kt`, `KesjeImeService.kt`):** при `mImeDrawsImeNavBar=true` системная панель IME (кнопки `⌄` и `🌐`) занимает `48 dp`, тогда как `WindowInsets.navigationBars` отдаёт лишь `24 dp` → в `KeyboardScreen` использовать сумму `navBarBottomDp + renderPrefs.bottomInsetDp.dp`, а в `KesjeImeService` синхронизировать `WindowCompat.getInsetsController(imeWindow, imeWindow.decorView).isAppearanceLightNavigationBars = !palette.isDark` (и `navigationBarColor = palette.boardBg.toArgb()` на API `< 35`), чтобы системные кнопки `⌄` и `🌐` оставались контрастными в светлых темах.
