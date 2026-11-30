package org.chuvash.ktume.ime

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.math.max
import org.chuvash.ktume.BuildConfig
import org.chuvash.ktume.data.EnterKeyAction
import org.chuvash.ktume.data.KeyboardLang
import org.chuvash.ktume.data.KeyboardLayouts
import org.chuvash.ktume.data.KeyboardPreferences
import org.chuvash.ktume.data.PreferencesRepository
import org.chuvash.ktume.ui.theme.KesjePalettes

/**
 * МОДУЛЬ: KeyboardScreen.kt — корневой экран клавиатуры.
 * Единственный экземпляр UI, общий для системного IME (`KesjeImeService`) и превью настроек.
 *
 * Держит состояние (язык, регистр `Shift`/`autoShiftArmed` из `ShiftStateMachine.kt`, режим, оверлеи)
 * и собирает экран из модулей:
 * - `KeyboardRows.kt` — цифровой ряд, 3 ряда букв/символов, нижний ряд и меню раскладок `🌐`;
 * - `Keys.kt`, `FunctionalKeys.kt` — клавиши и их жесты без мёртвых зазоров;
 * - `HoneycombHexGrid.kt` — 4-рядные паркетные соты (только Debug-сборка);
 * - `Toolbar.kt` — однорядная верхняя полоса (`36 dp`);
 * - `EmojiPickerPage.kt`, `NumpadGridView.kt` — страницы смайликов и телефонной сетки `3 × 4`.
 */

@Composable
fun KeyboardScreen(
    prefs: KeyboardPreferences,
    shouldAutoCapitalize: Boolean = false,
    isCapCharacters: Boolean = false,
    inputSessionId: Int = 0,
    editorContextVersion: Int = 0,
    externalSelectionVersion: Int = 0,
    enterKeyAction: EnterKeyAction = EnterKeyAction.NEWLINE,
    preferNumericMode: Boolean = false,
    isPasswordField: Boolean = false,
    activeLang: KeyboardLang? = null,
    isPreview: Boolean = false,
    onLangChange: (KeyboardLang) -> Unit = {},
    onCommitText: (String) -> Unit,
    onBackspace: () -> Unit,
    onBackspaceRepeat: () -> Unit = onBackspace,
    onDeleteWord: () -> Unit,
    onReplaceSpaceWithComma: () -> Boolean = {
        onBackspace()
        onCommitText(", ")
        true
    },
    onEnter: () -> Unit = { onCommitText("\n") },
    onMoveCursor: (Int) -> Unit,
    onGestureTick: () -> Unit = {},
    onShowImePicker: (() -> Unit)? = null,
    onOpenSettings: () -> Unit
) {
    val context = LocalContext.current
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val latestOnLangChange by rememberUpdatedState(onLangChange)
    val latestOnCommitText by rememberUpdatedState(onCommitText)
    val latestOnBackspace by rememberUpdatedState(onBackspace)
    val latestOnBackspaceRepeat by rememberUpdatedState(onBackspaceRepeat)
    val latestOnDeleteWord by rememberUpdatedState(onDeleteWord)
    val latestOnReplaceSpaceWithComma by rememberUpdatedState(onReplaceSpaceWithComma)
    val latestOnEnter by rememberUpdatedState(onEnter)
    val latestOnMoveCursor by rememberUpdatedState(onMoveCursor)
    val latestOnGestureTick by rememberUpdatedState(onGestureTick)
    val latestOnOpenSettings by rememberUpdatedState(onOpenSettings)

    val geo = remember(prefs, isLandscape) {
        KeyboardLayouts.resolveEffectiveGeometry(prefs, isLandscape)
    }
    // Эффективные размеры для отрисовки (при повороте экрана не перезаписывают пользовательские настройки в DataStore)
    val renderPrefs = remember(prefs, geo, isPreview) {
        prefs.copy(
            keyHeightDp = geo.keyHeightDp,
            keyGapHDp = geo.keyGapHDp,
            keyGapVDp = geo.keyGapVDp,
            fontSizeSp = geo.fontSizeSp,
            bottomInsetDp = if (isPreview) 6f else geo.bottomInsetDp
        )
    }

    val palette = remember(prefs.paletteId) { KesjePalettes.byId(prefs.paletteId) }

    val enabledLangs = remember(prefs.enabledLayouts) {
        KeyboardLang.entries.filter { prefs.enabledLayouts.contains(it.code) }
            .ifEmpty { listOf(KeyboardLang.CHUVASH) }
    }
    var currentLang by remember {
        mutableStateOf(activeLang?.takeIf { it in enabledLangs } ?: enabledLangs.first())
    }
    // Раскладка, выбранная извне: системный подтип IME или восстановление после пересоздания клавиатуры,
    // а также откат на первую включённую раскладку, если текущую выключили в настройках.
    LaunchedEffect(activeLang, enabledLangs) {
        when {
            activeLang != null && activeLang in enabledLangs -> currentLang = activeLang
            currentLang !in enabledLangs -> {
                val fallback = enabledLangs.first()
                currentLang = fallback
                latestOnLangChange(fallback)
            }
        }
    }

    fun selectLang(lang: KeyboardLang) {
        currentLang = lang
        latestOnLangChange(lang)
    }

    var shiftState by remember {
        mutableStateOf(if (prefs.autoCapitalize && shouldAutoCapitalize) ShiftState.ONCE else ShiftState.OFF)
    }
    var autoShiftArmed by remember { mutableStateOf(prefs.autoCapitalize && shouldAutoCapitalize) }
    var lastSeenSessionId by remember { mutableIntStateOf(inputSessionId) }
    var lastShiftTapMs by remember { mutableLongStateOf(0L) }
    var lastSpaceTapMs by remember { mutableLongStateOf(0L) }
    var lastCommittedWasSpace by remember { mutableStateOf(false) }
    var keyboardMode by remember {
        mutableStateOf(if (preferNumericMode) KeyboardMode.NUMPAD else KeyboardMode.LETTERS)
    }
    var toolbarOverlay by remember { mutableStateOf(ToolbarOverlay.NONE) }
    var showLangMenuPopup by remember { mutableStateOf(false) }
    var emojiCategoryIdx by remember { mutableIntStateOf(if (prefs.recentEmojis.isNotEmpty()) 0 else 1) }
    var emojiScrollResetSignal by remember { mutableIntStateOf(0) }
    var frozenRecentEmojis by remember { mutableStateOf(prefs.recentEmojis) }
    LaunchedEffect(prefs.recentEmojis, keyboardMode, emojiCategoryIdx) {
        if (keyboardMode != KeyboardMode.EMOJI_PAGE || emojiCategoryIdx != 0) {
            frozenRecentEmojis = prefs.recentEmojis
        }
    }
    val emojiCategories = remember(frozenRecentEmojis) {
        KeyboardLayouts.resolveEmojiCategories(frozenRecentEmojis)
    }

    LaunchedEffect(externalSelectionVersion) {
        if (externalSelectionVersion > 0) {
            lastCommittedWasSpace = false
        }
    }

    // При переключении в новое поле ввода сбрасываем залипшие режимы, включаем Numpad для чисел/телефонов
    // и на каждое обновление контекста редактора синхронизируем автозаглавную.
    LaunchedEffect(shouldAutoCapitalize, prefs.autoCapitalize, inputSessionId, editorContextVersion, preferNumericMode) {
        val sessionChanged = inputSessionId != lastSeenSessionId
        lastSeenSessionId = inputSessionId
        if (sessionChanged) {
            keyboardMode = if (preferNumericMode) KeyboardMode.NUMPAD else KeyboardMode.LETTERS
            toolbarOverlay = ToolbarOverlay.NONE
            showLangMenuPopup = false
            lastCommittedWasSpace = false
            shiftState = ShiftState.OFF
            autoShiftArmed = false
        }
        val synced = resolveAutoShift(
            current = AutoShift(shiftState, autoShiftArmed),
            autoCapitalizeEnabled = prefs.autoCapitalize,
            shouldAutoCapitalize = shouldAutoCapitalize
        )
        shiftState = synced.shiftState
        autoShiftArmed = synced.armed
    }

    val isShifted = shiftState != ShiftState.OFF
    val enterIconType = remember(enterKeyAction) { enterKeyAction.toIconType() }
    val isHexEnabled = BuildConfig.DEBUG && renderPrefs.hexagonalGrid
    val baseLangRows = prefs.rowsFor(currentLang)

    val activeRows: List<List<String>> = when (keyboardMode) {
        KeyboardMode.LETTERS -> if (isHexEnabled) KeyboardLayouts.getHex4RowLayout(baseLangRows) else baseLangRows
        KeyboardMode.SYMBOLS_1 -> KeyboardLayouts.symbolsLayer1
        KeyboardMode.SYMBOLS_2 -> KeyboardLayouts.symbolsLayer2
        KeyboardMode.NUMPAD -> KeyboardLayouts.numpadRows
        KeyboardMode.EMOJI_PAGE -> emptyList()
    }

    val maxCols = remember(activeRows, prefs.showNumberRow, keyboardMode, isHexEnabled) {
        when {
            keyboardMode == KeyboardMode.NUMPAD -> 4
            isHexEnabled && keyboardMode == KeyboardMode.LETTERS -> {
                activeRows.mapIndexed { idx, r ->
                    if (idx == activeRows.lastIndex) r.size + 2 else r.size
                }.maxOrNull()?.coerceAtLeast(7) ?: 7
            }
            else -> {
                var cols = 9
                activeRows.forEachIndexed { idx, r ->
                    val needed = if (idx == activeRows.lastIndex) r.size + 2 else r.size
                    cols = max(cols, needed)
                }
                if (prefs.showNumberRow) {
                    cols = max(cols, 10)
                }
                cols
            }
        }
    }

    fun handleToggleShift() {
        showLangMenuPopup = false
        val now = System.currentTimeMillis()
        shiftState = nextShiftStateOnTap(shiftState, now, lastShiftTapMs)
        lastShiftTapMs = now
        autoShiftArmed = false
    }

    fun commitTrackedText(text: String) {
        showLangMenuPopup = false
        latestOnCommitText(text)
        lastCommittedWasSpace = (text == " ")
    }

    fun commitCharacterAndConsumeOnceShift(committed: String) {
        commitTrackedText(committed)
        if (shiftState == ShiftState.ONCE && !(prefs.autoCapitalize && isCapCharacters)) {
            shiftState = ShiftState.OFF
            autoShiftArmed = false
        }
    }

    fun handleBackspaceTap() {
        showLangMenuPopup = false
        latestOnBackspace()
        lastCommittedWasSpace = false
    }

    fun handleBackspaceRepeat() {
        showLangMenuPopup = false
        latestOnBackspaceRepeat()
        lastCommittedWasSpace = false
    }

    fun handleDeleteWordSwipe() {
        showLangMenuPopup = false
        latestOnDeleteWord()
        lastCommittedWasSpace = false
    }

    fun handleCommitSpace() {
        showLangMenuPopup = false
        val now = System.currentTimeMillis()
        val replaced = if (renderPrefs.doubleSpaceComma && lastCommittedWasSpace && (now - lastSpaceTapMs) < DOUBLE_TAP_WINDOW_MS) {
            latestOnReplaceSpaceWithComma()
        } else {
            false
        }
        if (replaced) {
            lastCommittedWasSpace = false
            lastSpaceTapMs = 0L
        } else {
            commitTrackedText(" ")
            lastSpaceTapMs = now
        }
    }

    fun handleEnterKey() {
        showLangMenuPopup = false
        latestOnEnter()
        lastCommittedWasSpace = false
    }

    fun handleMoveCursor(delta: Int) {
        showLangMenuPopup = false
        lastCommittedWasSpace = false
        latestOnMoveCursor(delta)
    }

    val boardBodyHeightDp = remember(renderPrefs, baseLangRows.size) {
        KeyboardLayouts.computeKeyboardBodyHeightDp(renderPrefs, baseLangRows.size)
    }

    val sidePad = (if (isPreview) 2f else geo.sidePaddingDp).dp
    val baseDensity = LocalDensity.current
    val keyboardDensity = remember(baseDensity.density, baseDensity.fontScale) {
        Density(baseDensity.density, baseDensity.fontScale.coerceAtMost(1.15f))
    }
    val navBarBottomDp = if (isPreview) {
        0.dp
    } else {
        WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    }
    val effectiveBottomDp = navBarBottomDp + renderPrefs.bottomInsetDp.dp

    CompositionLocalProvider(LocalDensity provides keyboardDensity) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .background(palette.boardBg)
                .padding(
                    start = sidePad,
                    end = sidePad,
                    top = 4.dp,
                    bottom = effectiveBottomDp
                )
        ) {
        val boardMaxWidth = maxWidth
        val hGap = renderPrefs.keyGapHDp.dp
        val vGap = renderPrefs.keyGapVDp.dp
        val hPad = hGap / 2
        val vPad = vGap / 2
        val uniformKeyPitch = boardMaxWidth / maxCols

        Column(modifier = Modifier.fillMaxWidth()) {
            TopToolbarStrip(
                context = context,
                palette = palette,
                isEmojiPage = keyboardMode == KeyboardMode.EMOJI_PAGE,
                isPasswordField = isPasswordField,
                showCursorArrows = renderPrefs.showCursorArrows,
                emojiCategories = emojiCategories,
                selectedEmojiCategoryIdx = emojiCategoryIdx,
                toolbarOverlay = toolbarOverlay,
                onToggleClipboard = {
                    showLangMenuPopup = false
                    toolbarOverlay = if (toolbarOverlay == ToolbarOverlay.CLIPBOARD) {
                        ToolbarOverlay.NONE
                    } else {
                        ToolbarOverlay.CLIPBOARD
                    }
                },
                onToggleEmojiPage = {
                    showLangMenuPopup = false
                    if (keyboardMode == KeyboardMode.EMOJI_PAGE) {
                        keyboardMode = KeyboardMode.LETTERS
                    } else {
                        frozenRecentEmojis = prefs.recentEmojis
                        keyboardMode = KeyboardMode.EMOJI_PAGE
                    }
                    toolbarOverlay = ToolbarOverlay.NONE
                },
                onSelectEmojiCategory = { idx ->
                    showLangMenuPopup = false
                    if (idx == emojiCategoryIdx) {
                        if (idx == 0) {
                            frozenRecentEmojis = prefs.recentEmojis
                        }
                        emojiScrollResetSignal++
                    } else {
                        if (idx == 0) {
                            frozenRecentEmojis = prefs.recentEmojis
                        }
                        emojiCategoryIdx = idx
                    }
                },
                onMoveCursor = ::handleMoveCursor,
                onPasteText = { text ->
                    commitTrackedText(text)
                    toolbarOverlay = ToolbarOverlay.NONE
                },
                onOpenSettings = {
                    showLangMenuPopup = false
                    latestOnOpenSettings()
                },
                onGestureTick = { latestOnGestureTick() }
            )

            Spacer(modifier = Modifier.height(2.dp))

            when (keyboardMode) {
                KeyboardMode.EMOJI_PAGE -> {
                    EmojiPickerPage(
                        categories = emojiCategories,
                        selectedCategoryIdx = emojiCategoryIdx,
                        scrollResetSignal = emojiScrollResetSignal,
                        boardBodyHeightDp = boardBodyHeightDp,
                        currentLang = currentLang,
                        enterIconType = enterIconType,
                        prefs = renderPrefs,
                        palette = palette,
                        onGestureTick = { latestOnGestureTick() },
                        onSelectCategoryIdx = { idx ->
                            if (idx == 0 && emojiCategoryIdx != 0) {
                                frozenRecentEmojis = prefs.recentEmojis
                            }
                            emojiCategoryIdx = idx
                        },
                        onCommitEmoji = { emoji ->
                            commitTrackedText(emoji)
                            PreferencesRepository.recordRecentEmoji(context, emoji)
                        },
                        onCommitSpace = ::handleCommitSpace,
                        onMoveCursor = ::handleMoveCursor,
                        onBackspace = ::handleBackspaceTap,
                        onBackspaceRepeat = ::handleBackspaceRepeat,
                        onDeleteWord = ::handleDeleteWordSwipe,
                        onEnter = ::handleEnterKey,
                        onBackToLetters = { keyboardMode = KeyboardMode.LETTERS }
                    )
                }

                KeyboardMode.NUMPAD -> {
                    NumpadGridView(
                        prefs = renderPrefs,
                        palette = palette,
                        hGap = hGap,
                        vGap = vGap,
                        boardBodyHeightDp = boardBodyHeightDp,
                        enterIconType = enterIconType,
                        onCommit = ::commitTrackedText,
                        onBackspace = ::handleBackspaceTap,
                        onDeleteWord = ::handleDeleteWordSwipe,
                        onEnter = ::handleEnterKey,
                        onBackToLetters = { keyboardMode = KeyboardMode.LETTERS },
                        onBackToSymbols = { keyboardMode = KeyboardMode.SYMBOLS_1 },
                        onBackspaceRepeat = ::handleBackspaceRepeat
                    )
                }

                else -> {
                    val isHexLetters = isHexEnabled && keyboardMode == KeyboardMode.LETTERS
                    if (isHexLetters) {
                        HoneycombHexGrid(
                            rows = activeRows,
                            currentLang = currentLang,
                            isShifted = isShifted,
                            shiftState = shiftState,
                            prefs = renderPrefs,
                            palette = palette,
                            maxWidth = boardMaxWidth,
                            onToggleShift = ::handleToggleShift,
                            onGestureTick = { latestOnGestureTick() },
                            onCommit = ::commitCharacterAndConsumeOnceShift,
                            onBackspace = ::handleBackspaceTap,
                            onDeleteWord = ::handleDeleteWordSwipe,
                            onBackspaceRepeat = ::handleBackspaceRepeat
                        )
                    } else {
                        if (renderPrefs.showNumberRow) {
                            NumberRowStrip(
                                currentLang = currentLang,
                                prefs = renderPrefs,
                                palette = palette,
                                hPad = hPad,
                                vPad = vPad,
                                onGestureTick = { latestOnGestureTick() },
                                onCommit = ::commitTrackedText
                            )
                        }

                        AlphaSymbolRows(
                            activeRows = activeRows,
                            currentLang = currentLang,
                            keyboardMode = keyboardMode,
                            shiftState = shiftState,
                            isShifted = isShifted,
                            uniformKeyPitch = uniformKeyPitch,
                            prefs = renderPrefs,
                            palette = palette,
                            hPad = hPad,
                            vPad = vPad,
                            onToggleShift = ::handleToggleShift,
                            onToggleSymbolSubpage = {
                                showLangMenuPopup = false
                                keyboardMode = if (keyboardMode == KeyboardMode.SYMBOLS_1) {
                                    KeyboardMode.SYMBOLS_2
                                } else {
                                    KeyboardMode.SYMBOLS_1
                                }
                            },
                            onGestureTick = { latestOnGestureTick() },
                            onCommitChar = ::commitCharacterAndConsumeOnceShift,
                            onBackspace = ::handleBackspaceTap,
                            onDeleteWord = ::handleDeleteWordSwipe,
                            onBackspaceRepeat = ::handleBackspaceRepeat
                        )
                    }

                    KeyboardBottomBar(
                        keyboardMode = keyboardMode,
                        enabledLangs = enabledLangs,
                        currentLang = currentLang,
                        showLangMenuPopup = showLangMenuPopup,
                        enterIconType = enterIconType,
                        prefs = renderPrefs,
                        palette = palette,
                        padH = hPad,
                        padV = if (isHexLetters) 0.dp else vPad,
                        onToggleSymbolsMode = {
                            showLangMenuPopup = false
                            keyboardMode = if (keyboardMode == KeyboardMode.LETTERS) {
                                KeyboardMode.SYMBOLS_1
                            } else {
                                KeyboardMode.LETTERS
                            }
                        },
                        onOpenNumpad = {
                            showLangMenuPopup = false
                            keyboardMode = KeyboardMode.NUMPAD
                        },
                        onGlobeClick = {
                            if (!showLangMenuPopup) {
                                val idx = enabledLangs.indexOf(currentLang)
                                selectLang(enabledLangs[(idx + 1) % enabledLangs.size])
                                lastCommittedWasSpace = false
                            }
                            showLangMenuPopup = false
                        },
                        onGlobeLongClick = {
                            latestOnGestureTick()
                            showLangMenuPopup = !showLangMenuPopup
                        },
                        onSelectLang = { chosen ->
                            selectLang(chosen)
                            lastCommittedWasSpace = false
                            showLangMenuPopup = false
                        },
                        onDismissLangMenu = { showLangMenuPopup = false },
                        onShowImePicker = onShowImePicker?.let { picker ->
                            {
                                showLangMenuPopup = false
                                picker()
                            }
                        },
                        onGestureTick = { latestOnGestureTick() },
                        onCommitSpace = ::handleCommitSpace,
                        onMoveCursor = ::handleMoveCursor,
                        onCommitText = ::commitTrackedText,
                        onEnter = ::handleEnterKey
                    )
                }
            }
        }
        }
    }
}
