package dev.sebastian.vozlocal.polish

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Local rule-based text polisher. Strips filler words, collapses
 * repeated tokens, applies light smart-punctuation, capitalization, and
 * restores Spanish orthography/accents. Pure Kotlin — zero latency, no model file required.
 *
 * The polisher is intentionally conservative: it only removes pure
 * vocalizations (um, uh, hm, …) that are never words in the target
 * language. Discourse markers and common short words are NOT removed
 * because they are ambiguous — removing "este", "bueno", "so" or
 * "well" destroys legitimate text ("este libro" must stay "este libro").
 */
typealias QwenEngine = TextPolishEngine

class TextPolishEngine {
    enum class CleanupMode { MINIMAL, BALANCED, AGGRESSIVE }

    // Only never-legitimate vocalizations per language. Everything else from
    // the original list (este, bueno, vamos, claro, so, well, like, …) was
    // dropped because those are real words in normal prose.
    private val fillersByLang: Map<String, List<String>> = mapOf(
        "es" to listOf("eh", "ehm"),
        "en" to listOf("um", "uh", "er", "uhm", "hmm", "mm"),
        "fr" to listOf("euh", "euhm"),
        "de" to listOf("ähm", "äh", "hm", "hmm"),
        "pt" to listOf("ah", "hm", "hmm"),
        "it" to listOf("ehm", "hm", "hmm"),
        "auto" to listOf("um", "uh", "er", "hm", "hmm", "mm")
    )

    private val fillerRegexCache: MutableMap<String, List<Regex>> = ConcurrentHashMap()
    private val aggressiveFillerRegexCache: MutableMap<String, List<Regex>> = ConcurrentHashMap()
    private val repeatWordRegex = Regex("\\b(\\w+)(?:\\s+\\1\\b)+", RegexOption.IGNORE_CASE)
    private val aggressiveRepeatWordRegex = Regex("\\b([\\p{L}\\p{N}_+#.-]{2,})(?:\\s+\\1\\b)+", RegexOption.IGNORE_CASE)
    private val horizontalSpaceRegex = Regex("[ \\t]+")
    private val cleanNewlineRegex = Regex("[ \\t]*\\r?\\n[ \\t]*")
    private val collapseNewlineRegex = Regex("\\n{3,}")
    private val capitalizeAfterSentenceRegex = Regex("([.!?¿¡\\n]\\s*)([a-zñáéíóúàâçèêëîïôùûüäöß])")

    private fun resolveFillers(language: String, table: Map<String, List<String>>): Pair<String, List<String>> {
        if (!language.contains(',')) {
            val resolved = if (table.containsKey(language)) language else "auto"
            return resolved to table.getValue(resolved)
        }
        val tokens = language.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val combined = tokens.flatMap { code -> table[code].orEmpty() }.distinct()
        return if (combined.isNotEmpty()) {
            tokens.joinToString(",") to combined
        } else {
            "auto" to table.getValue("auto")
        }
    }

    private fun fillerRegexesFor(language: String): List<Regex> {
        val (key, fillers) = resolveFillers(language, fillersByLang)
        return fillerRegexCache.getOrPut(key) {
            fillers.map { filler ->
                Regex("\\b${Regex.escape(filler)}\\b", RegexOption.IGNORE_CASE)
            }
        }
    }

    private val aggressiveFillersByLang: Map<String, List<String>> = mapOf(
        "es" to listOf("eh", "ehm", "em", "mmm"),
        "en" to listOf("um", "uh", "er", "uhm", "hmm", "mm", "erm"),
        "fr" to listOf("euh", "euhm", "hum"),
        "de" to listOf("ähm", "äh", "hm", "hmm", "ähhh"),
        "pt" to listOf("ah", "hã", "hum", "hm", "hmm"),
        "it" to listOf("ehm", "em", "hm", "hmm"),
        "auto" to listOf("um", "uh", "er", "uhm", "hmm", "mm", "erm")
    )

    private fun aggressiveFillerRegexesFor(language: String): List<Regex> {
        val (key, fillers) = resolveFillers(language, aggressiveFillersByLang)
        return aggressiveFillerRegexCache.getOrPut(key) {
            fillers.map { filler ->
                Regex("(?<![\\p{L}\\p{N}_])${Regex.escape(filler)}(?![\\p{L}\\p{N}_])", RegexOption.IGNORE_CASE)
            }
        }
    }

    suspend fun polish(
        text: String,
        language: String = "auto",
        cleanupMode: CleanupMode = CleanupMode.BALANCED
    ): String = withContext(Dispatchers.Default) {
        if (text.isBlank()) return@withContext text
        var result = text

        if (cleanupMode != CleanupMode.MINIMAL) {
            result = SelfCorrectionCleaner.clean(result, language)

            val fillers = if (cleanupMode == CleanupMode.AGGRESSIVE) aggressiveFillerRegexesFor(language) else fillerRegexesFor(language)
            for (re in fillers) {
                result = re.replace(result, " ")
            }

            // Collapse accidental stutters. Balanced preserves the original conservative behavior;
            // aggressive uses Unicode/code-token aware repeats but still only removes exact repeats.
            result = if (cleanupMode == CleanupMode.AGGRESSIVE) {
                aggressiveRepeatWordRegex.replace(result) { it.groupValues[1] }
            } else {
                repeatWordRegex.replace(result) { it.groupValues[1] }
            }
        }

        // 3. Trim repeated horizontal whitespace while preserving line/paragraph breaks.
        result = result
            .replace(cleanNewlineRegex, "\n")
            .replace(collapseNewlineRegex, "\n\n")
            .replace(horizontalSpaceRegex, " ")
            .trim()

        // 4. Capitalize after sentence end or newline.
        result = capitalizeAfterSentenceRegex.replace(result) { match ->
            match.groupValues[1] + match.groupValues[2].uppercase(Locale.getDefault())
        }

        // 5. Capitalize first character.
        if (result.isNotEmpty()) {
            result = result.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }
        }

        // 5.5. Spanish orthography & missing accent restoration
        val hasSpanish = language == "auto" || language.split(',').any { it.trim() == "es" }
        if (hasSpanish) {
            result = SpanishOrthographyHelper.fixAccents(result)
        }

        // 6. Ensure terminal punctuation.
        val last = result.lastOrNull()
        if (last != null && last !in ".!?") result += "."

        // 7. Smart paragraph segmentation for readable layout on long text.
        result = SmartParagraphFormatter.format(result)

        result
    }

    suspend fun polishText(
        text: String,
        language: String = "auto",
        cleanupMode: CleanupMode = CleanupMode.BALANCED
    ): String = polish(text, language, cleanupMode)

    companion object {
        private val defaultInstance by lazy { TextPolishEngine() }

        suspend fun polishText(
            text: String,
            language: String = "auto",
            cleanupMode: CleanupMode = CleanupMode.BALANCED
        ): String = defaultInstance.polish(text, language, cleanupMode)
    }
}
