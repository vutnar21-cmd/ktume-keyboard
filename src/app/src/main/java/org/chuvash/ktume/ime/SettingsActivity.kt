package org.chuvash.ktume.ime

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color as AndroidColor
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.chuvash.ktume.BuildConfig
import org.chuvash.ktume.data.KeyboardLang
import org.chuvash.ktume.data.KeyboardPreferences
import org.chuvash.ktume.data.PreferencesRepository
import org.chuvash.ktume.data.PreferencesState
import org.chuvash.ktume.ui.theme.KesjeFontFamily
import org.chuvash.ktume.ui.theme.KesjePalettes
import org.chuvash.ktume.ui.theme.KesjeTypography
import org.chuvash.ktume.ui.theme.KeyboardPalette

/**
 * МОДУЛЬ: SettingsActivity.kt — экран настроек и студия кастомизации клавиатуры «Кӗсье Тӳме» (кТӳме).
 *
 * Собирает экран из модулей:
 * - `SettingsSections.kt` — 5 вкладок («Раскладка», «Оформление», «Ввод», «Эксперименты», «Система»);
 * - `SettingsRowEditor.kt` — конструктор рядов раскладки;
 * - `SettingsPreviewBench.kt` — тестовое поле и единственный экземпляр `KeyboardScreen` снизу;
 * - `SettingsComponents.kt` — карточки секций, превью палитр, тумблеры и ползунки.
 */
class SettingsActivity : ComponentActivity() {

    private val imeStatusState = mutableStateOf(false to false)

    private fun readImeActivationStatus(): Pair<Boolean, Boolean> {
        val isEnabled = runCatching {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.enabledInputMethodList?.any { it.packageName == packageName } == true
        }.getOrDefault(false)
        val isSelected = runCatching {
            Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
                ?.startsWith("$packageName/") == true
        }.getOrDefault(false)
        return isEnabled to isSelected
    }

    override fun onResume() {
        super.onResume()
        imeStatusState.value = readImeActivationStatus()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            imeStatusState.value = readImeActivationStatus()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        PreferencesRepository.ensureLoaded(this)
        imeStatusState.value = readImeActivationStatus()

        setContent {
            val prefs by PreferencesState.preferences.collectAsState()
            val prefsLoaded by PreferencesRepository.loaded.collectAsState()
            val activePalette = remember(prefs.paletteId) { KesjePalettes.byId(prefs.paletteId) }
            val colorScheme = remember(activePalette) { activePalette.toColorScheme() }
            DisposableEffect(activePalette.isDark) {
                val barStyle = if (activePalette.isDark) {
                    SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                } else {
                    SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                }
                enableEdgeToEdge(
                    statusBarStyle = barStyle,
                    navigationBarStyle = barStyle
                )
                onDispose {}
            }
            val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

            var testFieldValue by rememberSaveable(stateSaver = TextFieldValue.Saver) {
                mutableStateOf(TextFieldValue(""))
            }
            var editingLang by rememberSaveable { mutableStateOf(KeyboardLang.CHUVASH) }
            var selectedCell by remember { mutableStateOf<Pair<Int, Int>?>(null) }
            var selectedTab by rememberSaveable { mutableStateOf(SettingsTab.LAYOUT) }
            var showLandscapePreview by rememberSaveable { mutableStateOf(false) }
            var showResetDialog by remember { mutableStateOf(false) }

            val savePrefs: (KeyboardPreferences) -> Unit = { updated ->
                PreferencesRepository.update(this@SettingsActivity, updated, debounceDisk = false)
            }
            val savePrefsDebounced: (KeyboardPreferences) -> Unit = { updated ->
                PreferencesRepository.update(this@SettingsActivity, updated, debounceDisk = true)
            }

            MaterialTheme(
                colorScheme = colorScheme,
                typography = KesjeTypography
            ) {
                Scaffold(
                    containerColor = activePalette.boardBg,
                    contentColor = activePalette.keyText
                ) { padding ->
                    if (!prefsLoaded) {
                        Box(
                            modifier = Modifier
                                .padding(padding)
                                .fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(color = activePalette.accentBg)
                        }
                        return@Scaffold
                    }

                    Column(
                        modifier = Modifier
                            .padding(padding)
                            .fillMaxSize()
                            .background(activePalette.boardBg)
                            .padding(horizontal = 14.dp, vertical = if (isLandscape) 4.dp else 10.dp),
                        verticalArrangement = Arrangement.spacedBy(if (isLandscape) 4.dp else 8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Кӗсье Тӳме (Kĕsje Tüme)",
                                    style = if (isLandscape) MaterialTheme.typography.titleMedium else MaterialTheme.typography.headlineSmall,
                                    color = activePalette.keyText
                                )
                                if (!isLandscape) {
                                    Text(
                                        text = "Чӑвашла • Русская • Latina • Ελληνικά",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = activePalette.hintText
                                    )
                                }
                            }

                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (isLandscape) {
                                    FilterChip(
                                        selected = showLandscapePreview,
                                        onClick = { showLandscapePreview = !showLandscapePreview },
                                        label = {
                                            Text(
                                                text = "⌨ Превью",
                                                fontFamily = KesjeFontFamily,
                                                fontSize = 12.sp
                                            )
                                        }
                                    )
                                }

                                FilterChip(
                                    selected = activePalette.isDark,
                                    onClick = {
                                        val nextPaletteId = if (activePalette.isDark) "sage" else "velvet_dark"
                                        savePrefs(prefs.copy(paletteId = nextPaletteId))
                                    },
                                    label = {
                                        Text(
                                            text = if (activePalette.isDark) "☀ Светлая" else "🌙 Тёмная",
                                            fontFamily = KesjeFontFamily,
                                            fontSize = 12.sp
                                        )
                                    }
                                )
                            }
                        }

                        val (isImeEnabled, isImeSelected) = imeStatusState.value
                        if (!isImeEnabled || !isImeSelected) {
                            ImeActivationBanner(
                                isImeEnabled = isImeEnabled,
                                palette = activePalette,
                                onActionClick = {
                                    if (!isImeEnabled) {
                                        startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
                                    } else {
                                        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
                                        imm?.showInputMethodPicker()
                                    }
                                }
                            )
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            SettingsTab.entries.forEach { tab ->
                                FilterChip(
                                    selected = selectedTab == tab,
                                    onClick = { selectedTab = tab },
                                    label = {
                                        Text(
                                            text = tab.title,
                                            fontFamily = KesjeFontFamily,
                                            fontSize = 12.sp
                                        )
                                    }
                                )
                            }
                        }

                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            SettingsTestFieldCard(
                                value = testFieldValue,
                                onValueChange = { testFieldValue = it },
                                palette = activePalette
                            )

                            when (selectedTab) {
                                SettingsTab.LAYOUT -> LayoutSettingsSection(
                                    prefs = prefs,
                                    palette = activePalette,
                                    savePrefs = savePrefs,
                                    onResetSelectedCell = { selectedCell = null }
                                )

                                SettingsTab.APPEARANCE -> AppearanceSettingsSection(
                                    prefs = prefs,
                                    palette = activePalette,
                                    savePrefs = savePrefs,
                                    savePrefsDebounced = savePrefsDebounced
                                )

                                SettingsTab.INPUT -> InputSettingsSection(
                                    prefs = prefs,
                                    palette = activePalette,
                                    savePrefs = savePrefs,
                                    savePrefsDebounced = savePrefsDebounced
                                )

                                SettingsTab.EXPERIMENTS -> ExperimentsSettingsSection(
                                    prefs = prefs,
                                    palette = activePalette,
                                    savePrefs = savePrefs,
                                    editingLang = editingLang,
                                    onEditingLangChange = { editingLang = it },
                                    selectedCell = selectedCell,
                                    onSelectedCellChange = { selectedCell = it }
                                )

                                SettingsTab.SYSTEM -> SystemSettingsSection(
                                    prefs = prefs,
                                    palette = activePalette,
                                    isImeEnabled = isImeEnabled,
                                    isImeSelected = isImeSelected,
                                    onOpenImeSettings = { startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) },
                                    onShowImePicker = {
                                        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
                                        imm?.showInputMethodPicker()
                                    },
                                    savePrefsDebounced = savePrefsDebounced,
                                    onRequestReset = { showResetDialog = true }
                                )
                            }
                        }

                        if (!isLandscape || showLandscapePreview) {
                            Spacer(modifier = Modifier.height(2.dp))
                            SettingsKeyboardPreview(
                                prefs = prefs,
                                palette = activePalette,
                                testFieldValue = testFieldValue,
                                onTestFieldChange = { testFieldValue = it },
                                requestedLang = if (selectedTab == SettingsTab.EXPERIMENTS) editingLang else null
                            )
                        }
                    }

                    if (showResetDialog) {
                        AlertDialog(
                            onDismissRequest = { showResetDialog = false },
                            title = {
                                Text(
                                    "Сбросить всё к эталону?",
                                    fontFamily = KesjeFontFamily
                                )
                            },
                            text = {
                                Text(
                                    text = if (BuildConfig.DEBUG) {
                                        "Будут сброшены пользовательские раскладки, выбранная палитра, " +
                                            "геометрия клавиш и параметры ввода. Личный словарь автозамены сохранится."
                                    } else {
                                        "Будут сброшены пользовательские раскладки, выбранная палитра, " +
                                            "высота клавиатуры и параметры ввода. Личный словарь автозамены сохранится."
                                    },
                                    fontFamily = KesjeFontFamily,
                                    fontSize = 13.sp
                                )
                            },
                            confirmButton = {
                                TextButton(
                                    onClick = {
                                        savePrefs(KeyboardPreferences())
                                        selectedCell = null
                                        showResetDialog = false
                                    }
                                ) {
                                    Text("Сбросить", fontFamily = KesjeFontFamily)
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = { showResetDialog = false }) {
                                    Text("Отмена", fontFamily = KesjeFontFamily)
                                }
                            },
                            containerColor = activePalette.keyBg,
                            titleContentColor = activePalette.keyText,
                            textContentColor = activePalette.hintText
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ImeActivationBanner(
    isImeEnabled: Boolean,
    palette: KeyboardPalette,
    onActionClick: () -> Unit
) {
    val stepText = if (!isImeEnabled) {
        "Шаг 1 из 2: включите «кТӳме» в настройках Android"
    } else {
        "Шаг 2 из 2: выберите «кТӳме» текущей клавиатурой"
    }
    val buttonLabel = if (!isImeEnabled) "Включить" else "Выбрать"
    Surface(
        color = palette.accentBg.copy(alpha = 0.14f),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, palette.accentBg.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stepText,
                color = palette.keyText,
                fontFamily = KesjeFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 12.sp,
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = onActionClick,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.accentBg,
                    contentColor = palette.accentText
                )
            ) {
                Text(
                    text = buttonLabel,
                    fontFamily = KesjeFontFamily,
                    fontSize = 12.sp,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}
