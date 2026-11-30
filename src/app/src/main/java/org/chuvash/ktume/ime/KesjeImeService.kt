package org.chuvash.ktume.ime

import android.content.Intent
import android.inputmethodservice.InputMethodService
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.InputMethodSubtype
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.ComposeView
import androidx.core.view.WindowCompat
import androidx.lifecycle.*
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import org.chuvash.ktume.data.*
import org.chuvash.ktume.data.autocorrect.AutocorrectEngine
import org.chuvash.ktume.data.autocorrect.AutocorrectSession
import org.chuvash.ktume.data.autocorrect.Autocorrector
import org.chuvash.ktume.ui.theme.KesjePalettes

/**
 * Единое воспроизведение звука нажатия клавиши с учётом системной громкости `STREAM_MUSIC`,
 * режима звонка и пользовательского ползунка `soundVolumePercent` (общее для IME и превью настроек).
 */
internal fun playKeypressSound(audioManager: AudioManager?, prefs: KeyboardPreferences) {
    if (!prefs.soundEnabled) return
    val am = audioManager ?: return
    try {
        if (am.ringerMode != AudioManager.RINGER_MODE_NORMAL) return
        val maxSys = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val curSys = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val sysRatio = (curSys.toFloat() / maxSys.toFloat()).coerceIn(0f, 1f)
        val userRatio = (prefs.soundVolumePercent / 100f).coerceIn(0f, 1f)
        val finalVol = (sysRatio * userRatio).coerceIn(0f, 1f)
        if (finalVol > 0.02f) {
            am.playSoundEffect(AudioManager.FX_KEYPRESS_STANDARD, finalVol)
        }
    } catch (_: Exception) {
    }
}

/**
 * МОДУЛЬ: KesjeImeService.kt — системный сервис клавиатуры Android (`InputMethodService`).
 *
 * Связывает Jetpack Compose интерфейс клавиатуры с системой Android:
 * - читает настройки из [PreferencesRepository] (DataStore) и ждёт `loaded` перед первым кадром;
 * - отслеживает контекст редактора (автозаглавная Gboard, контекстный `Enter`, авто-Numpad, поле пароля);
 * - удаляет целые графемные кластеры Unicode, выделенный текст и слова (не пробивая переводы строк `\n`),
 *   а в пустых полях и полях `TYPE_NULL` отправляет `KEYCODE_DEL` / `KEYCODE_ENTER`;
 * - запоминает выбранную раскладку и синхронизирует её с системным подтипом IME;
 * - автозамена: исправляет опечатки и поднимает имена собственные перед разделителем с откатом первым `⌫`
 *   ([AutocorrectSession], [AutocorrectEngine]);
 * - обеспечивает тактильный виброотклик, микро-тик жестов, звук нажатия и выбор системного метода ввода.
 */
class KesjeImeService : InputMethodService(), LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry

    override val viewModelStore = ViewModelStore()
    private val savedStateRegistryController = SavedStateRegistryController.create(this)
    override val savedStateRegistry: SavedStateRegistry get() = savedStateRegistryController.savedStateRegistry

    /** Вид клавиатуры: через него идёт системный тактильный отклик (`performHapticFeedback`). */
    private var keyboardView: View? = null

    private val cachedAudioManager: AudioManager? by lazy {
        getSystemService(AUDIO_SERVICE) as? AudioManager
    }

    private var lastFieldSignature: String? = null
    private var lastAutoCapContextKey: String? = null
    private var expectingSelectionChange = false
    private var sessionBumpedInStartInput = false

    /** Автозамена в текущем поле: исправление по разделителю и откат первым `⌫`. */
    private val autocorrect = AutocorrectSession()

    override fun onCreate() {
        super.onCreate()
        PreferencesRepository.ensureLoaded(this)
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
    }

    private fun computeFieldSignature(info: EditorInfo?): String {
        if (info == null) return ""
        return "${info.packageName}:${info.fieldId}:${info.inputType}:${info.imeOptions}:${info.actionId}:${info.hintText}:${info.label}"
    }

    private fun moveLifecycleToResumed() {
        if (lifecycleRegistry.currentState < Lifecycle.State.STARTED) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        }
        if (lifecycleRegistry.currentState < Lifecycle.State.RESUMED) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        val sig = computeFieldSignature(attribute)
        val fieldChanged = sig != lastFieldSignature
        lastFieldSignature = sig
        // В Jetpack Compose все поля одного экрана делят общий AndroidComposeView и переключаются
        // через restartInput (restarting = true), поэтому учитываем и смену сигнатуры EditorInfo.
        if (!restarting || fieldChanged) {
            lastAutoCapContextKey = null
            expectingSelectionChange = false
            PreferencesState.inputSessionId.value++
            autocorrect.reset()
            sessionBumpedInStartInput = true
        } else {
            sessionBumpedInStartInput = false
        }
        updateEditorContextState(attribute)
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        if (keyboardView != null) {
            moveLifecycleToResumed()
        }
        val sig = computeFieldSignature(info)
        val fieldChanged = sig != lastFieldSignature
        lastFieldSignature = sig
        if (fieldChanged || (!restarting && !sessionBumpedInStartInput)) {
            lastAutoCapContextKey = null
            expectingSelectionChange = false
            PreferencesState.inputSessionId.value++
            autocorrect.reset()
        }
        sessionBumpedInStartInput = false
        updateEditorContextState(info)
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        if (lifecycleRegistry.currentState == Lifecycle.State.RESUMED) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        }
        if (lifecycleRegistry.currentState == Lifecycle.State.STARTED) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        }
        super.onFinishInputView(finishingInput)
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        // Выделение или внешний перенос курсора — не продолжение набора: сбрасываем ожидание отката
        val selectionActive = newSelStart != newSelEnd
        val externalMove = !expectingSelectionChange && (oldSelStart != newSelStart || oldSelEnd != newSelEnd)
        if (selectionActive || externalMove) {
            autocorrect.cancelPending()
            PreferencesState.externalSelectionVersion.value++
        }
        expectingSelectionChange = false
        updateEditorContextState()
    }

    private fun updateEditorContextState(explicitInfo: EditorInfo? = null) {
        val info = explicitInfo ?: currentInputEditorInfo
        val inputType = info?.inputType ?: EditorInfo.TYPE_NULL
        val imeOptions = info?.imeOptions ?: EditorInfo.IME_NULL

        PreferencesState.preferNumericMode.value = KeyboardLayouts.prefersNumericPad(inputType)
        PreferencesState.enterKeyAction.value = KeyboardLayouts.resolveEnterKeyAction(imeOptions)
        PreferencesState.isPasswordField.value = KeyboardLayouts.isPasswordInputType(inputType)

        val ic = currentInputConnection
        val capFlags = KeyboardLayouts.resolveEditorCapFlags(inputType)
        PreferencesState.isCapCharacters.value = (capFlags and EditorInfo.TYPE_TEXT_FLAG_CAP_CHARACTERS) != 0
        val beforeSeq = runCatching { ic?.getTextBeforeCursor(64, 0) }.getOrNull()
        val afterSeq = runCatching { ic?.getTextAfterCursor(64, 0) }.getOrNull()
        val before = beforeSeq?.toString().orEmpty()
        val after = afterSeq?.toString().orEmpty()

        val autoCap = when {
            capFlags == 0 -> false
            beforeSeq != null -> KeyboardLayouts.shouldAutoCapitalize(before, after, capFlags)
            else -> runCatching { (ic?.getCursorCapsMode(capFlags) ?: 0) != 0 }.getOrDefault(false)
        }
        val ctxKey = "$capFlags|${before.takeLast(8)}|${after.take(8)}"
        val shouldBumpVersion = explicitInfo != null ||
            ctxKey != lastAutoCapContextKey ||
            PreferencesState.shouldAutoCapitalize.value != autoCap
        PreferencesState.shouldAutoCapitalize.value = autoCap
        if (shouldBumpVersion) {
            PreferencesState.editorContextVersion.value++
        }
        lastAutoCapContextKey = ctxKey
    }

    /**
     * Поле без текстовой модели (`TYPE_NULL`: терминалы, эмуляторы консоли) понимает только нажатия клавиш,
     * поэтому `⌫` и перевод строки отправляются туда как `KeyEvent`.
     */
    private fun isRawKeyEditor(): Boolean = currentInputEditorInfo?.inputType == EditorInfo.TYPE_NULL

    /** Составная правка одним шагом: приложение не видит промежуточного текста, отмена откатывает её целиком. */
    private inline fun InputConnection.batchEdit(block: InputConnection.() -> Unit) {
        beginBatchEdit()
        try {
            block()
        } finally {
            endBatchEdit()
        }
    }

    /** Подтип IME, о переключении на который мы сами попросили систему (ждём его подтверждения). */
    private var pendingSubtypeLang: KeyboardLang? = null
    private var pendingSubtypeSetAtMs = 0L
    /** Внешний подтип, пришедший до окончания стартовой загрузки DataStore. */
    private var pendingExternalSubtypeLang: KeyboardLang? = null

    /** Выставляет системный подтип IME под выбранную раскладку (язык проверки орфографии и подсказок приложений). */
    private fun syncSystemSubtype(lang: KeyboardLang) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        try {
            val imi = imm.enabledInputMethodList.firstOrNull { it.packageName == packageName } ?: return
            val target = imm.getEnabledInputMethodSubtypeList(imi, true)
                .firstOrNull { KeyboardLang.fromSubtypeTag(it.languageTag) == lang } ?: return
            if (imm.currentInputMethodSubtype == target) {
                pendingSubtypeLang = null
                return
            }
            switchInputMethod(imi.id, target)
            pendingSubtypeLang = lang
            pendingSubtypeSetAtMs = SystemClock.uptimeMillis()
        } catch (_: Exception) {
        }
    }

    override fun onCurrentInputMethodSubtypeChanged(newSubtype: InputMethodSubtype?) {
        super.onCurrentInputMethodSubtypeChanged(newSubtype)
        val lang = KeyboardLang.fromSubtypeTag(newSubtype?.languageTag)
        if (lang == null) {
            pendingSubtypeLang = null
            return
        }
        val pending = pendingSubtypeLang
        if (pending != null) {
            // Ответ на наш собственный запрос: промежуточные подтипы при быстром переключении 🌐 пропускаем
            if (lang == pending) {
                pendingSubtypeLang = null
                return
            }
            if (SystemClock.uptimeMillis() - pendingSubtypeSetAtMs <= 700L) {
                return
            }
            pendingSubtypeLang = null
        }
        if (!PreferencesRepository.loaded.value) {
            pendingExternalSubtypeLang = lang
            return
        }
        if (lang.code in PreferencesState.preferences.value.enabledLayouts) {
            PreferencesRepository.saveActiveLang(this, lang)
        }
    }

    /**
     * Автозамена слова перед курсором перед вводом разделителя [separator].
     * Только в полях, которые допускают автозамену ([Autocorrector.isFieldAllowed]), и без выделения.
     */
    private fun findAutocorrection(ic: InputConnection, prefs: KeyboardPreferences, separator: String): Autocorrector.Correction? {
        val inputType = currentInputEditorInfo?.inputType ?: EditorInfo.TYPE_NULL
        val selected = runCatching { ic.getSelectedText(0) }.getOrNull()
        if (!prefs.autocorrectEnabled || !Autocorrector.isFieldAllowed(inputType) ||
            !selected.isNullOrEmpty()
        ) {
            autocorrect.cancelPending()
            return null
        }
        val after = runCatching { ic.getTextAfterCursor(4, 0)?.toString() }.getOrNull().orEmpty()
        if (after.firstOrNull()?.isLetter() == true) {
            autocorrect.cancelPending()
            return null
        }
        val before = runCatching { ic.getTextBeforeCursor(64, 0)?.toString() }.getOrNull().orEmpty()
        return AutocorrectEngine.findCorrection(autocorrect, prefs, before, separator)
    }

    /** Заменяет набранное слово перед курсором исправлением (вызывать внутри [batchEdit]). */
    private fun InputConnection.applyCorrection(correction: Autocorrector.Correction) {
        deleteSurroundingText(correction.original.length, 0)
        commitText(correction.replacement, 1)
    }

    /**
     * Первый `⌫` сразу после автозамены возвращает набранное слово (разделитель остаётся)
     * и, если разрешено, запоминает его в личном словаре. `true` — откат выполнен.
     */
    private fun revertAutocorrection(ic: InputConnection, prefs: KeyboardPreferences): Boolean {
        if (!autocorrect.hasPendingRevert) return false
        val selected = runCatching { ic.getSelectedText(0) }.getOrNull()
        if (!selected.isNullOrEmpty()) {
            autocorrect.cancelPending()
            return false
        }
        val before = runCatching { ic.getTextBeforeCursor(256, 0)?.toString() }.getOrNull().orEmpty()
        val revert = autocorrect.takeRevert(before) ?: return false
        expectingSelectionChange = true
        ic.batchEdit {
            deleteSurroundingText(revert.committedTail.length, 0)
            commitText(revert.original + revert.separator, 1)
        }
        val imeOptions = currentInputEditorInfo?.imeOptions ?: EditorInfo.IME_NULL
        if (prefs.autocorrectLearnWords && Autocorrector.isLearningAllowed(imeOptions)) {
            PreferencesRepository.addPersonalWord(this, revert.original)
        }
        return true
    }

    private fun performBackspace(ic: InputConnection, prefs: KeyboardPreferences, allowRevert: Boolean) {
        if (allowRevert) {
            if (revertAutocorrection(ic, prefs)) {
                updateEditorContextState()
                return
            }
        } else {
            autocorrect.cancelPending()
        }
        val selected = runCatching { ic.getSelectedText(0) }.getOrNull()
        val before = runCatching { ic.getTextBeforeCursor(32, 0)?.toString() }.getOrNull()
        expectingSelectionChange = true
        when {
            !selected.isNullOrEmpty() -> ic.commitText("", 1)
            // В пустом поле приложение ждёт KEYCODE_DEL: ячейки SMS-кода, «чипы» получателей
            isRawKeyEditor() || before.isNullOrEmpty() -> sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
            else -> {
                val deleteLen = KeyboardLayouts.computeLastGraphemeLength(before).coerceAtLeast(1)
                ic.deleteSurroundingText(deleteLen, 0)
            }
        }
        updateEditorContextState()
    }

    /**
     * Системный отклик клавиатуры: учитывает настройки телефона (вибрация клавиатуры, сила отклика)
     * и не требует разрешения `VIBRATE`.
     */
    private fun triggerFeedback(prefs: KeyboardPreferences) {
        if (prefs.vibrationEnabled) {
            keyboardView?.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
        playKeypressSound(cachedAudioManager, prefs)
    }

    /** Лёгкий тик для жестов (свайп вверх 20 dp, выбор варианта Long-Press, шаг курсора). */
    private fun triggerGestureTick(prefs: KeyboardPreferences) {
        if (prefs.vibrationEnabled) {
            keyboardView?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    override fun onCreateInputView(): View {
        moveLifecycleToResumed()

        val composeView = ComposeView(this).also { view ->
            view.setViewTreeLifecycleOwner(this)
            view.setViewTreeViewModelStoreOwner(this)
            view.setViewTreeSavedStateRegistryOwner(this)
        }
        keyboardView = composeView
        window?.window?.decorView?.let { decorView ->
            decorView.setViewTreeLifecycleOwner(this)
            decorView.setViewTreeViewModelStoreOwner(this)
            decorView.setViewTreeSavedStateRegistryOwner(this)
        }

        composeView.setContent {
            val prefsLoaded by PreferencesRepository.loaded.collectAsState()
            if (!prefsLoaded) return@setContent

            val prefs by PreferencesState.preferences.collectAsState()
            val palette = remember(prefs.paletteId) { KesjePalettes.byId(prefs.paletteId) }
            SideEffect {
                val imeWindow = window?.window ?: return@SideEffect
                WindowCompat.getInsetsController(imeWindow, imeWindow.decorView)
                    .isAppearanceLightNavigationBars = !palette.isDark
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    @Suppress("DEPRECATION")
                    imeWindow.navigationBarColor = palette.boardBg.toArgb()
                }
            }
            val shouldAutoCapitalize by PreferencesState.shouldAutoCapitalize.collectAsState()
            val isCapCharacters by PreferencesState.isCapCharacters.collectAsState()
            val inputSessionId by PreferencesState.inputSessionId.collectAsState()
            val editorContextVersion by PreferencesState.editorContextVersion.collectAsState()
            val externalSelectionVersion by PreferencesState.externalSelectionVersion.collectAsState()
            val enterKeyAction by PreferencesState.enterKeyAction.collectAsState()
            val preferNumericMode by PreferencesState.preferNumericMode.collectAsState()
            val isPasswordField by PreferencesState.isPasswordField.collectAsState()
            val activeLang by PreferencesState.activeLang.collectAsState()

            LaunchedEffect(prefsLoaded) {
                val pendingExternal = pendingExternalSubtypeLang
                if (pendingExternal != null) {
                    if (pendingExternal.code in PreferencesState.preferences.value.enabledLayouts) {
                        PreferencesRepository.saveActiveLang(this@KesjeImeService, pendingExternal)
                    }
                    pendingExternalSubtypeLang = null
                } else {
                    PreferencesState.activeLang.value?.let { syncSystemSubtype(it) }
                }
            }

            // Словари автозамены грузятся в фоне, только когда автозамена включена
            LaunchedEffect(prefs.autocorrectEnabled, prefs.autocorrectLangs) {
                AutocorrectEngine.sync(this@KesjeImeService, prefs)
            }

            KeyboardScreen(
                prefs = prefs,
                shouldAutoCapitalize = shouldAutoCapitalize,
                isCapCharacters = isCapCharacters,
                inputSessionId = inputSessionId,
                editorContextVersion = editorContextVersion,
                externalSelectionVersion = externalSelectionVersion,
                enterKeyAction = enterKeyAction,
                preferNumericMode = preferNumericMode,
                isPasswordField = isPasswordField,
                activeLang = activeLang,
                onLangChange = { lang ->
                    autocorrect.cancelPending()
                    PreferencesRepository.saveActiveLang(this, lang)
                    syncSystemSubtype(lang)
                },
                onCommitText = { text ->
                    triggerFeedback(prefs)
                    val ic = currentInputConnection
                    val correction = ic?.let { findAutocorrection(it, prefs, text) }
                    if (ic != null) {
                        expectingSelectionChange = true
                        if (correction != null) {
                            ic.batchEdit {
                                applyCorrection(correction)
                                commitText(text, 1)
                            }
                            autocorrect.onCorrectionApplied(correction, text)
                        } else {
                            ic.commitText(text, 1)
                        }
                    }
                    updateEditorContextState()
                },
                onReplaceSpaceWithComma = {
                    autocorrect.cancelPending()
                    val ic = currentInputConnection ?: return@KeyboardScreen false
                    val selected = runCatching { ic.getSelectedText(0) }.getOrNull()
                    val before = runCatching { ic.getTextBeforeCursor(4, 0)?.toString() }.getOrNull().orEmpty()
                    if (KeyboardLayouts.canReplaceSpaceWithCommaBeforeCursor(before, !selected.isNullOrEmpty())) {
                        triggerFeedback(prefs)
                        expectingSelectionChange = true
                        ic.batchEdit {
                            deleteSurroundingText(1, 0)
                            commitText(", ", 1)
                        }
                        updateEditorContextState()
                        true
                    } else {
                        false
                    }
                },
                onBackspace = {
                    triggerFeedback(prefs)
                    val ic = currentInputConnection ?: return@KeyboardScreen
                    performBackspace(ic, prefs, allowRevert = true)
                },
                onBackspaceRepeat = {
                    triggerFeedback(prefs)
                    val ic = currentInputConnection ?: return@KeyboardScreen
                    performBackspace(ic, prefs, allowRevert = false)
                },
                onDeleteWord = {
                    triggerFeedback(prefs)
                    autocorrect.cancelPending()
                    val ic = currentInputConnection ?: return@KeyboardScreen
                    val selected = runCatching { ic.getSelectedText(0) }.getOrNull()
                    val before = runCatching { ic.getTextBeforeCursor(256, 0)?.toString() }.getOrNull()
                    when {
                        !selected.isNullOrEmpty() -> {
                            expectingSelectionChange = true
                            ic.commitText("", 1)
                        }
                        isRawKeyEditor() || before.isNullOrEmpty() -> {
                            expectingSelectionChange = true
                            sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
                        }
                        else -> {
                            val charsToDelete = KeyboardLayouts.computeDeleteWordLength(before)
                            if (charsToDelete > 0) {
                                expectingSelectionChange = true
                                ic.deleteSurroundingText(charsToDelete, 0)
                            }
                        }
                    }
                    updateEditorContextState()
                },
                onEnter = {
                    triggerFeedback(prefs)
                    val ic = currentInputConnection ?: return@KeyboardScreen
                    val info = currentInputEditorInfo
                    val imeOptions = info?.imeOptions ?: EditorInfo.IME_NULL
                    val action = KeyboardLayouts.resolveEnterKeyAction(imeOptions)
                    val isMultiLine = ((info?.inputType ?: 0) and (
                        EditorInfo.TYPE_TEXT_FLAG_MULTI_LINE or EditorInfo.TYPE_TEXT_FLAG_IME_MULTI_LINE
                    )) != 0
                    expectingSelectionChange = true
                    when (action) {
                        EnterKeyAction.SEARCH -> {
                            autocorrect.cancelPending()
                            if (!ic.performEditorAction(EditorInfo.IME_ACTION_SEARCH)) sendDefaultEditorAction(true)
                        }
                        EnterKeyAction.SEND -> {
                            autocorrect.cancelPending()
                            if (!ic.performEditorAction(EditorInfo.IME_ACTION_SEND)) sendDefaultEditorAction(true)
                        }
                        EnterKeyAction.GO -> {
                            autocorrect.cancelPending()
                            if (!ic.performEditorAction(EditorInfo.IME_ACTION_GO)) sendDefaultEditorAction(true)
                        }
                        EnterKeyAction.NEXT -> {
                            autocorrect.cancelPending()
                            if (!ic.performEditorAction(EditorInfo.IME_ACTION_NEXT)) sendDefaultEditorAction(true)
                        }
                        EnterKeyAction.DONE -> {
                            autocorrect.cancelPending()
                            if (!ic.performEditorAction(EditorInfo.IME_ACTION_DONE)) sendDefaultEditorAction(true)
                        }
                        EnterKeyAction.NEWLINE -> if (isRawKeyEditor() || !isMultiLine) {
                            autocorrect.cancelPending()
                            sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
                        } else {
                            // Перевод строки — тоже разделитель: слово перед ним проверяется автозаменой
                            val correction = findAutocorrection(ic, prefs, "\n")
                            if (correction != null) {
                                ic.batchEdit {
                                    applyCorrection(correction)
                                    commitText("\n", 1)
                                }
                                autocorrect.onCorrectionApplied(correction, "\n")
                            } else {
                                ic.commitText("\n", 1)
                            }
                        }
                    }
                    updateEditorContextState()
                },
                onMoveCursor = { delta ->
                    autocorrect.cancelPending()
                    val ic = currentInputConnection ?: return@KeyboardScreen
                    if (!isRawKeyEditor()) {
                        val boundaryEmpty = if (delta < 0) {
                            runCatching { ic.getTextBeforeCursor(1, 0) }.getOrNull().isNullOrEmpty()
                        } else {
                            runCatching { ic.getTextAfterCursor(1, 0) }.getOrNull().isNullOrEmpty()
                        }
                        if (boundaryEmpty) return@KeyboardScreen
                    }
                    expectingSelectionChange = true
                    sendDownUpKeyEvents(if (delta > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT)
                },
                onGestureTick = {
                    triggerGestureTick(prefs)
                },
                onShowImePicker = {
                    val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.showInputMethodPicker()
                },
                onOpenSettings = {
                    val intent = Intent(this, SettingsActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    }
                    startActivity(intent)
                }
            )
        }
        return composeView
    }

    override fun onDestroy() {
        super.onDestroy()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        viewModelStore.clear()
    }
}
