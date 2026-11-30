package org.chuvash.ktume.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Тесты чистой логики сериализации, валидации и миграции пользовательских раскладок в [PreferencesRepository]. */
class PreferencesRepositoryTest {

    private val fallback = KeyboardLayouts.getDefaultRows(KeyboardLang.CHUVASH, ChuvashLayoutPreset.BALANCED_26)

    @Test
    fun serializeAndDeserializeRows_roundTripsValid3And4RowLayouts() {
        val rows3 = KeyboardLayouts.getDefaultRows(KeyboardLang.CHUVASH, ChuvashLayoutPreset.RUSSIAN_35)
        assertEquals(rows3, PreferencesRepository.deserializeRows(PreferencesRepository.serializeRows(rows3), fallback))

        val rows4 = KeyboardLayouts.getDefaultRows(KeyboardLang.CHUVASH, ChuvashLayoutPreset.HEX_4ROW)
        assertEquals(rows4, PreferencesRepository.deserializeRows(PreferencesRepository.serializeRows(rows4), fallback))

        val boundaryMin = listOf(
            listOf("а", "б", "в", "г"),
            listOf("д", "е", "ж", "з"),
            listOf("и", "й", "к", "л")
        )
        assertEquals(
            boundaryMin,
            PreferencesRepository.deserializeRows(PreferencesRepository.serializeRows(boundaryMin), fallback)
        )
    }

    @Test
    fun deserializeRows_fallsBackOnBlankOrOutOfRangeRowsAndKeyCounts() {
        assertEquals(fallback, PreferencesRepository.deserializeRows(null, fallback))
        assertEquals(fallback, PreferencesRepository.deserializeRows("", fallback))
        assertEquals(fallback, PreferencesRepository.deserializeRows("   \n\t ", fallback))

        // Меньше 3 рядов
        val twoRows = "а\tб\tв\tг\nд\tе\tж\tз"
        assertEquals(fallback, PreferencesRepository.deserializeRows(twoRows, fallback))

        // Больше 4 рядов
        val fiveRows = List(5) { listOf("а", "б", "в", "г") }
        assertEquals(fallback, PreferencesRepository.deserializeRows(PreferencesRepository.serializeRows(fiveRows), fallback))

        // Ряд короче 4 клавиш
        val shortRow = listOf(
            listOf("а", "б", "в"),
            listOf("г", "д", "е", "ж"),
            listOf("з", "и", "й", "к")
        )
        assertEquals(fallback, PreferencesRepository.deserializeRows(PreferencesRepository.serializeRows(shortRow), fallback))

        // Ряд длиннее 12 клавиш
        val longRow = listOf(
            (1..13).map { "к" },
            listOf("г", "д", "е", "ж"),
            listOf("з", "и", "й", "к")
        )
        assertEquals(fallback, PreferencesRepository.deserializeRows(PreferencesRepository.serializeRows(longRow), fallback))
    }

    @Test
    fun resolveLoadedCustomRows_migratesLegacyFull28AndPreservesOtherCustomLayouts() {
        val oldFull28Rows = listOf(
            listOf("й", "ӑ", "у", "к", "е", "н", "ӗ", "ш", "х", "ӳ"),
            listOf("ф", "ы", "в", "а", "п", "р", "о", "л", "ҫ", "э"),
            listOf("я", "ч", "с", "м", "и", "т", "ь", "ю")
        )
        assertEquals(28, oldFull28Rows.flatten().size)

        val resolvedPreset = ChuvashLayoutPreset.resolve("full_28", isDebugBuild = false)
        assertEquals(ChuvashLayoutPreset.RUSSIAN_35, resolvedPreset)

        // Миграция старого "full_28" с 28 клавишами -> эталон RUSSIAN_35 (35 клавиш)
        val migrated = PreferencesRepository.resolveLoadedCustomRows(
            lang = KeyboardLang.CHUVASH,
            rawPresetId = "full_28",
            resolvedPreset = resolvedPreset,
            rawSavedRows = PreferencesRepository.serializeRows(oldFull28Rows)
        )
        val expected35 = KeyboardLayouts.getDefaultRows(KeyboardLang.CHUVASH, ChuvashLayoutPreset.RUSSIAN_35)
        assertEquals(expected35, migrated)
        assertEquals(35, migrated.flatten().size)

        // Пользовательская 3-рядная раскладка не из "full_28" (даже из 28 клавиш) сохраняется
        val preservedCv = PreferencesRepository.resolveLoadedCustomRows(
            lang = KeyboardLang.CHUVASH,
            rawPresetId = ChuvashLayoutPreset.BALANCED_26.id,
            resolvedPreset = ChuvashLayoutPreset.BALANCED_26,
            rawSavedRows = PreferencesRepository.serializeRows(oldFull28Rows)
        )
        assertEquals(oldFull28Rows, preservedCv)

        // Кастомная 3-рядная раскладка для другого языка также сохраняется при любом rawPresetId
        val customRu = listOf(
            listOf("й", "ц", "у", "к", "е", "н", "г", "ш", "щ", "з"),
            listOf("ф", "ы", "в", "а", "п", "р", "о", "л", "д"),
            listOf("я", "ч", "с", "м", "и", "т", "ь", "б", "ю")
        )
        val preservedRu = PreferencesRepository.resolveLoadedCustomRows(
            lang = KeyboardLang.RUSSIAN,
            rawPresetId = "full_28",
            resolvedPreset = resolvedPreset,
            rawSavedRows = PreferencesRepository.serializeRows(customRu)
        )
        assertEquals(customRu, preservedRu)
    }

    @Test
    fun shouldPersistCustomRows_falseForActivePresetDefaultsAndTrueWhenModified() {
        assertFalse(PreferencesRepository.shouldPersistCustomRows(KeyboardLang.CHUVASH, ChuvashLayoutPreset.BALANCED_26, null))

        val balancedDefaults = KeyboardLayouts.getDefaultRows(KeyboardLang.CHUVASH, ChuvashLayoutPreset.BALANCED_26)
        assertFalse(
            PreferencesRepository.shouldPersistCustomRows(
                KeyboardLang.CHUVASH,
                ChuvashLayoutPreset.BALANCED_26,
                balancedDefaults
            )
        )

        val russian35Defaults = KeyboardLayouts.getDefaultRows(KeyboardLang.CHUVASH, ChuvashLayoutPreset.RUSSIAN_35)
        assertFalse(
            PreferencesRepository.shouldPersistCustomRows(
                KeyboardLang.CHUVASH,
                ChuvashLayoutPreset.RUSSIAN_35,
                russian35Defaults
            )
        )

        val ruDefaults = KeyboardLayouts.getDefaultRows(KeyboardLang.RUSSIAN)
        assertFalse(
            PreferencesRepository.shouldPersistCustomRows(
                KeyboardLang.RUSSIAN,
                ChuvashLayoutPreset.BALANCED_26,
                ruDefaults
            )
        )

        val modifiedCv = balancedDefaults.toMutableList().apply {
            this[0] = this[0].toMutableList().apply { this[0] = "ц" }
        }
        assertTrue(
            PreferencesRepository.shouldPersistCustomRows(
                KeyboardLang.CHUVASH,
                ChuvashLayoutPreset.BALANCED_26,
                modifiedCv
            )
        )

        // Ряды другого пресета не совпадают с дефолтом активного пресета
        assertTrue(
            PreferencesRepository.shouldPersistCustomRows(
                KeyboardLang.CHUVASH,
                ChuvashLayoutPreset.BALANCED_26,
                russian35Defaults
            )
        )
    }
}
