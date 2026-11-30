package org.chuvash.ktume.data.autocorrect

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.chuvash.ktume.data.KeyboardLang
import org.chuvash.ktume.data.KeyboardPreferences
import org.chuvash.ktume.data.PreferencesState

/**
 * МОДУЛЬ: AutocorrectEngine.kt — загрузка словарей автозамены из `assets/dict/<язык>.tsv`
 * и общий [Autocorrector] для сервиса клавиатуры и тестового поля настроек.
 *
 * Словари грузятся в фоне только когда автозамена включена, и выгружаются при её выключении
 * или снятии языка — память занимают только реально нужные словари. Пока словарь не готов,
 * автозамена просто не срабатывает.
 */
object AutocorrectEngine {
    private const val TAG = "KesjeAutocorrect"

    /** Языки, для которых есть словари (порядок — порядок приоритета при равных оценках). */
    val SUPPORTED_LANGS: List<String> = listOf(KeyboardLang.CHUVASH.code, KeyboardLang.RUSSIAN.code)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    @Volatile
    private var wanted: Set<String> = emptySet()
    private var loaded: Map<String, WordTrie> = emptyMap()
    private val failed = HashSet<String>()
    private var loadJob: Job? = null

    /** Текущий корректор или `null`, если автозамена выключена или словари ещё грузятся. */
    @Volatile
    var corrector: Autocorrector? = null
        private set

    private const val MAX_COST_CACHE_SIZE = 4
    private val costCache = LinkedHashMap<List<List<String>>, TypoCostModel>()

    /** Приводит набор загруженных словарей к настройкам: догружает нужные по одному, выгружает лишние. */
    fun sync(context: Context, prefs: KeyboardPreferences) {
        val target = if (prefs.autocorrectEnabled) {
            SUPPORTED_LANGS.filter { it in prefs.autocorrectLangs }.toSet()
        } else {
            emptySet()
        }
        val appCtx = context.applicationContext
        synchronized(lock) {
            if (target != wanted) {
                failed.clear()
            }
            val effectiveMissing = target - loaded.keys - failed
            if (target == wanted && (effectiveMissing.isEmpty() || loadJob?.isActive == true)) return
            wanted = target
            if (!loaded.keys.all { it in target }) {
                loaded = loaded.filterKeys { it in target }
                rebuildLocked()
            }
            if (effectiveMissing.isNotEmpty() && loadJob?.isActive != true) {
                loadJob = scope.launch { loadMissingSequentially(appCtx) }
            }
        }
    }

    private fun loadMissingSequentially(context: Context) {
        while (true) {
            val nextLang = synchronized(lock) {
                val missing = wanted - loaded.keys - failed
                if (missing.isEmpty()) {
                    loadJob = null
                    null
                } else {
                    val activeCode = PreferencesState.activeLang.value?.code
                    if (activeCode != null && activeCode in missing) {
                        activeCode
                    } else {
                        SUPPORTED_LANGS.firstOrNull { it in missing } ?: missing.first()
                    }
                }
            } ?: return

            val trie = loadTrie(context, nextLang)
            synchronized(lock) {
                if (trie != null && nextLang in wanted) {
                    loaded = loaded + (nextLang to trie)
                    rebuildLocked()
                } else if (trie == null) {
                    failed += nextLang
                }
            }
        }
    }

    private fun loadTrie(context: Context, lang: String): WordTrie? = try {
        val started = System.nanoTime()
        context.assets.open("dict/$lang.tsv").bufferedReader().useLines { WordTrie.fromTsv(it) }.also {
            Log.i(TAG, "Словарь $lang: ${it.size} слов за ${(System.nanoTime() - started) / 1_000_000} мс")
        }
    } catch (e: Exception) {
        Log.w(TAG, "Не удалось загрузить словарь $lang", e)
        null
    }

    private fun rebuildLocked() {
        val dicts = SUPPORTED_LANGS.mapNotNull { lang -> loaded[lang]?.let { Autocorrector.LanguageDictionary(lang, it) } }
        corrector = if (dicts.isEmpty()) null else Autocorrector(dicts)
    }

    /** Активная раскладка так же, как её выбирает `KeyboardScreen`: сохранённая или первая включённая. */
    fun resolveActiveLang(prefs: KeyboardPreferences): KeyboardLang {
        val enabled = KeyboardLang.entries.filter { it.code in prefs.enabledLayouts }.ifEmpty { listOf(KeyboardLang.CHUVASH) }
        return PreferencesState.activeLang.value?.takeIf { it in enabled } ?: enabled.first()
    }

    /** Цены правок по рядам раскладок (кэшируются в [LinkedHashMap] до 4 записей). */
    fun costsFor(prefs: KeyboardPreferences, lang: KeyboardLang): TypoCostModel {
        val rows = prefs.rowsFor(lang)
        synchronized(lock) {
            costCache[rows]?.let { return it }
            val computed = TypoCostModel.fromRows(rows)
            if (costCache.size >= MAX_COST_CACHE_SIZE) {
                val oldestKey = costCache.keys.firstOrNull()
                if (oldestKey != null) costCache.remove(oldestKey)
            }
            costCache[rows] = computed
            return computed
        }
    }

    /** Возвращает [currentCorrector], только если раскладка [lang] поддерживается и включена в настройках. */
    internal fun resolveCorrectorForLang(
        prefs: KeyboardPreferences,
        lang: KeyboardLang,
        currentCorrector: Autocorrector?
    ): Autocorrector? =
        if (lang.code in SUPPORTED_LANGS && lang.code in prefs.autocorrectLangs) currentCorrector else null

    /**
     * Исправление слова перед курсором для [session] — единая точка для сервиса и тестового поля.
     * Раскладки без словаря (латиница, греческий) автозамену не включают.
     */
    fun findCorrection(
        session: AutocorrectSession,
        prefs: KeyboardPreferences,
        beforeCursor: String,
        separator: String,
        langOverride: KeyboardLang? = null
    ): Autocorrector.Correction? {
        if (!prefs.autocorrectEnabled) {
            session.cancelPending()
            return null
        }
        val lang = langOverride ?: resolveActiveLang(prefs)
        val activeCorrector = resolveCorrectorForLang(prefs, lang, corrector)
        return session.correctionBeforeSeparator(
            beforeCursor = beforeCursor,
            separator = separator,
            corrector = activeCorrector,
            activeLang = lang.code,
            personalWords = PreferencesState.personalWords.value,
            costs = costsFor(prefs, lang)
        )
    }
}
