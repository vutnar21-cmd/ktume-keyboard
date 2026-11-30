package org.chuvash.ktume.data.autocorrect

import org.chuvash.ktume.data.KeyboardLang
import org.chuvash.ktume.data.KeyboardPreferences
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** Тесты маршрутизации словарей автозамены по активной раскладке и настройкам. */
class AutocorrectEngineTest {

    private val dummyCorrector = Autocorrector(
        listOf(
            Autocorrector.LanguageDictionary(
                "cv",
                WordTrie.build(mapOf("ҫак" to 1000))
            )
        )
    )

    @Test
    fun resolveCorrectorForLang_returnsCorrectorWhenSupportedAndEnabled() {
        val prefs = KeyboardPreferences(autocorrectLangs = setOf("cv", "ru"))
        assertSame(
            dummyCorrector,
            AutocorrectEngine.resolveCorrectorForLang(prefs, KeyboardLang.CHUVASH, dummyCorrector)
        )
        assertSame(
            dummyCorrector,
            AutocorrectEngine.resolveCorrectorForLang(prefs, KeyboardLang.RUSSIAN, dummyCorrector)
        )
    }

    @Test
    fun resolveCorrectorForLang_returnsNullWhenLangDisabledInPrefs() {
        val onlyRu = KeyboardPreferences(autocorrectLangs = setOf("ru"))
        assertNull(AutocorrectEngine.resolveCorrectorForLang(onlyRu, KeyboardLang.CHUVASH, dummyCorrector))
        assertSame(
            dummyCorrector,
            AutocorrectEngine.resolveCorrectorForLang(onlyRu, KeyboardLang.RUSSIAN, dummyCorrector)
        )

        val onlyCv = KeyboardPreferences(autocorrectLangs = setOf("cv"))
        assertNull(AutocorrectEngine.resolveCorrectorForLang(onlyCv, KeyboardLang.RUSSIAN, dummyCorrector))
        assertSame(
            dummyCorrector,
            AutocorrectEngine.resolveCorrectorForLang(onlyCv, KeyboardLang.CHUVASH, dummyCorrector)
        )

        val none = KeyboardPreferences(autocorrectLangs = emptySet())
        assertNull(AutocorrectEngine.resolveCorrectorForLang(none, KeyboardLang.CHUVASH, dummyCorrector))
        assertNull(AutocorrectEngine.resolveCorrectorForLang(none, KeyboardLang.RUSSIAN, dummyCorrector))
    }

    @Test
    fun resolveCorrectorForLang_returnsNullForUnsupportedLangsEvenIfInPrefs() {
        val allInPrefs = KeyboardPreferences(autocorrectLangs = setOf("cv", "ru", "lat", "el"))
        assertNull(AutocorrectEngine.resolveCorrectorForLang(allInPrefs, KeyboardLang.LATINA, dummyCorrector))
        assertNull(AutocorrectEngine.resolveCorrectorForLang(allInPrefs, KeyboardLang.GREEK, dummyCorrector))
    }

    @Test
    fun resolveCorrectorForLang_propagatesNullCorrector() {
        val prefs = KeyboardPreferences(autocorrectLangs = setOf("cv", "ru"))
        assertNull(AutocorrectEngine.resolveCorrectorForLang(prefs, KeyboardLang.CHUVASH, null))
    }
}
