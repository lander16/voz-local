package dev.sebastian.vozlocal.polish

import java.util.Locale

/**
 * Deterministic, deletion-only repair for spoken self-corrections
 * (e.g., "Nos vemos el martes, perdón, miércoles" -> "Nos vemos el miércoles",
 * "Meet me on Tuesday, sorry, Wednesday" -> "Meet me on Wednesday").
 */
internal object SelfCorrectionCleaner {
    private const val OPEN_MARKS = "¿¡\"“«(„"
    private const val CLOSE_MARKS = ",.;:!?…\"”»)"

    private fun phrases(spec: String): List<List<String>> =
        spec.split('|').filter(String::isNotEmpty).map { it.split(' ') }.sortedByDescending { it.size }

    private class Rules(
        val allowNames: Boolean,
        markerSpec: String,
        plainSpec: String,
        kindSpecs: List<String>,
        explicitSpec: String = "",
    ) {
        val markers: List<List<String>> = phrases(markerSpec)
        val plain: Set<List<String>> = phrases(plainSpec).toSet()
        val explicit: Set<List<String>> = phrases(explicitSpec).toSet()
        private val kinds: List<Set<String>> = kindSpecs.map { it.split(' ').toSet() }

        fun kind(word: String): Int =
            if (word.any(Char::isDigit)) kinds.size else kinds.indexOfFirst { word in it }
    }

    private val spanishRules = Rules(
        allowNames = true,
        markerSpec = "mejor dicho|no mejor|no espera|perdón|perdon|digo|no",
        plainSpec = "mejor dicho|no mejor",
        kindSpecs = listOf(
            "cero uno dos tres cuatro cinco seis siete ocho nueve diez once doce",
            "lunes martes miércoles miercoles jueves viernes sábado sabado domingo",
            "enero febrero marzo abril mayo junio julio agosto septiembre setiembre octubre noviembre diciembre",
            "hoy mañana ayer anoche",
        ),
        explicitSpec = "mejor dicho|no mejor|no espera",
    )

    private val englishRules = Rules(
        allowNames = true,
        markerSpec = "no wait|wait no|i mean|i meant|or rather|or actually|actually no|scratch that|make that|correction|no sorry|oh sorry|actually|rather|wait|sorry|no",
        plainSpec = "i mean|i meant|or rather|scratch that|make that|no wait|wait no",
        kindSpecs = listOf(
            "zero one two three four five six seven eight nine ten eleven twelve",
            "monday tuesday wednesday thursday friday saturday sunday",
            "january february march april may june july august september october november december",
            "today tomorrow yesterday tonight",
            "black white red yellow green blue purple orange gray grey brown",
            "first second third fourth fifth sixth seventh eighth ninth tenth",
        ),
        explicitSpec = "i mean|i meant|or rather|or actually|actually no|scratch that|make that|correction|no sorry|oh sorry|actually|rather|wait|no wait|wait no",
    )

    private val protectedNegations = (
        "not no never none nothing nobody nowhere neither nor cannot cant dont doesnt didnt " +
            "wont wouldnt shouldnt couldnt isnt arent wasnt werent hasnt havent hadnt mustnt neednt aint " +
            "nunca jamás jamas tampoco ni"
        ).split(' ').toSet()

    private fun isNegation(word: String): Boolean {
        val b = bare(word).replace('’', '\'')
        return b in protectedNegations || b.endsWith("n't")
    }

    private fun bare(s: String): String =
        s.trimStart { it in OPEN_MARKS }.trimEnd { it in CLOSE_MARKS }.lowercase(Locale.ROOT)

    private fun isSentenceEnd(s: String): Boolean =
        s.trimEnd { it in "\"”»)" }.lastOrNull() in listOf('.', '!', '?', '…')

    private fun isPause(s: String): Boolean =
        s.lastOrNull() in listOf(',', ';', ':')

    private fun matchesPhrase(words: List<String>, index: Int, phrase: List<String>): Boolean =
        index + phrase.size <= words.size &&
            phrase.indices.all { n ->
                bare(words[index + n]) == phrase[n] &&
                    (n == phrase.lastIndex || words[index + n].last() !in CLOSE_MARKS || words[index + n].endsWith(','))
            }

    fun clean(text: String, language: String): String {
        if (text.isBlank()) return text
        val codes = when (val normalized = language.trim().lowercase(Locale.ROOT)) {
            "auto", "" -> listOf("es", "en")
            else -> normalized.split(',')
                .map { it.trim().substringBefore('-').substringBefore('_') }
                .filter { it.isNotEmpty() }
                .distinct()
        }
        var current = text
        for (code in codes) {
            val rules = when (code) {
                "es" -> spanishRules
                "en" -> englishRules
                else -> null
            } ?: continue
            current = cleanWithRules(current, rules, english = (code == "en"))
        }
        return current
    }

    private fun cleanWithRules(text: String, rules: Rules, english: Boolean): String {
        val input = text.split(Regex("\\s+")).filter(String::isNotBlank)
        if (input.size < 3) return text
        val words = input.toMutableList()

        fun clauseRange(i: Int): IntRange {
            var low = i - 1
            while (low > 0 && i - low < 8 && !isSentenceEnd(words[low - 1])) low--
            return low..(i - 1)
        }

        fun isNamePair(a: Int, b: Int): Boolean {
            if (!rules.allowNames || b >= words.size) return false
            if (a > 0 && isSentenceEnd(words[a - 1])) return false
            val firstA = words[a].dropWhile { it in OPEN_MARKS }.firstOrNull() ?: return false
            val firstB = words[b].dropWhile { it in OPEN_MARKS }.firstOrNull() ?: return false
            if (!firstA.isUpperCase() || !firstB.isUpperCase()) return false
            val bareB = bare(words[b])
            if (bareB == "i" || bareB.startsWith("i'") || bareB.startsWith("i’")) return false
            return rules.kind(bare(words[a])) < 0 && rules.kind(bareB) < 0
        }

        var i = 1
        while (i < words.size) {
            val marker = rules.markers.firstOrNull { phrase ->
                if (!matchesPhrase(words, i, phrase) || i + phrase.size >= words.size || words[i].first() in OPEN_MARKS) {
                    false
                } else {
                    val before = words[i - 1]
                    val last = words[i + phrase.lastIndex]
                    ((isPause(before) || isSentenceEnd(before)) && last.endsWith(',')) ||
                        (phrase in rules.plain && !isSentenceEnd(last) && (english || (!isSentenceEnd(before) && !isPause(last)))) ||
                        (isPause(before) && !isSentenceEnd(last) &&
                            (phrase in rules.explicit || rules.kind(bare(words[i + phrase.size])) >= 0 || isNamePair(i - 1, i + phrase.size)))
                }
            }
            if (marker == null) {
                i++
                continue
            }

            val repair = i + marker.size
            val first = bare(words[repair])
            val kind = rules.kind(first)
            val range = clauseRange(i)
            val candidates = range.reversed()
            val sameKind = candidates.firstOrNull { kind >= 0 && rules.kind(bare(words[it])) == kind }
            val nameAnchor = (i - 1).takeIf {
                isPause(words[it]) && (it > range.first || it == 0 || marker == listOf("i", "mean")) && isNamePair(it, repair)
            }
            val repeated = candidates.firstOrNull { bare(words[it]) == first }
            val anchor = repeated ?: sameKind ?: nameAnchor
            if (anchor == null || words.subList(anchor, i).any(::isNegation)) {
                i++
                continue
            }

            var said = repair
            while (said < words.size - 1 && !isSentenceEnd(words[said])) said++
            if (repeated == null && said - repair + 1 < i - anchor) {
                i++
                continue
            }

            val source = words[anchor]
            val marks = source.takeWhile { it in OPEN_MARKS }
            var target = words[repair]
            if (marks.isNotEmpty() && target.first() !in OPEN_MARKS) target = marks + target
            val letterIndex = target.indexOfFirst(Char::isLetter)
            val fromChar = source.drop(marks.length).firstOrNull()
            if (letterIndex >= 0 && fromChar != null && fromChar.isLetter() && !target.drop(letterIndex + 1).any(Char::isUpperCase)) {
                val c = target[letterIndex]
                target = target.replaceRange(
                    letterIndex,
                    letterIndex + 1,
                    if (fromChar.isUpperCase()) c.uppercase() else c.lowercase()
                )
            }
            words[repair] = target
            words.subList(anchor, repair).clear()
            i = anchor + 1
        }

        return if (words == input) text else words.joinToString(" ")
    }
}
