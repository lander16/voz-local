package dev.sebastian.vozlocal.fastconformer

import java.text.BreakIterator
import java.util.Locale

/**
 * Deterministic Spanish inverse text normalization (ITN) for spoken numbers in
 * FastConformer Spanish dictation output.
 */
object SpanishSpokenNumbers {

    private val SPANISH_LOCALE = Locale.forLanguageTag("es")

    fun normalize(text: String, protectedTerms: List<String> = emptyList()): String {
        if (text.isEmpty()) return text
        val tokens = protect(tokenize(text), protectedTerms)
        if (tokens.none { isNumberish(it) || it.word == "primero" || it.word == "mil" }) return text

        val edits = mutableListOf<Change>()
        var index = 0
        while (index < tokens.size) {
            when (val outcome = match(tokens, index)) {
                is Outcome.Edit -> {
                    edits += Change(tokens[outcome.first].start, tokens[outcome.last].end, outcome.text)
                    index = outcome.last + 1
                }
                is Outcome.Skip -> index = maxOf(outcome.last, index) + 1
                Outcome.None -> index++
            }
        }
        if (edits.isEmpty()) return text
        val result = StringBuilder(text.length)
        var cursor = 0
        for (edit in edits) {
            result.append(text, cursor, edit.start).append(edit.text)
            cursor = edit.end
        }
        return result.append(text, cursor, text.length).toString()
    }

    private class Change(val start: Int, val end: Int, val text: String)

    private class Token(
        val start: Int,
        val end: Int,
        val lead: String,
        val core: String,
        val trail: String,
        val hasDigit: Boolean,
        val startsSentence: Boolean
    ) {
        var protected: Boolean = false
        val word: String = core.lowercase(SPANISH_LOCALE)
        val open: Boolean get() = trail.isEmpty()
        val capital: Boolean get() = core.isNotEmpty() && Character.isUpperCase(core.codePointAt(0))
    }

    private fun characters(text: String): IntArray {
        val bounds = BreakIterator.getCharacterInstance(SPANISH_LOCALE)
        bounds.setText(text)
        val starts = mutableListOf<Int>()
        var at = bounds.first()
        while (at != BreakIterator.DONE) {
            starts += at
            at = bounds.next()
        }
        return starts.toIntArray()
    }

    private val sentenceEnds = setOf(".", "!", "?", "…", ":")
    private fun isSpace(c: Int) = Character.isWhitespace(c) || c == 0xA0 || c == 0x202F
    private fun isLineBreak(c: Int) = c in 0x0A..0x0D || c == 0x85 || c == 0x2028 || c == 0x2029
    private fun isNumeral(c: Int) = Character.isDigit(c)
    private fun isWordCharacter(c: Int) = Character.isLetter(c) || isNumeral(c)

    private fun tokenize(text: String): List<Token> {
        val at = characters(text)
        fun first(c: Int) = text.codePointAt(at[c])
        val tokens = mutableListOf<Token>()
        var previousEnd = 0
        var c = 0
        while (c < at.size - 1) {
            if (isSpace(first(c))) {
                c++
                continue
            }
            var end = c
            while (end < at.size - 1 && !isSpace(first(end))) end++
            var coreStart = c
            while (coreStart < end && !isWordCharacter(first(coreStart))) coreStart++
            var coreEnd = end
            while (coreEnd > coreStart && !isWordCharacter(first(coreEnd - 1))) coreEnd--
            val previous = tokens.lastOrNull()
            val startsSentence = previous == null ||
                (previousEnd until c).any { isLineBreak(first(it)) } ||
                (previous.trail.isNotEmpty() && text.substring(at[previousEnd - 1], at[previousEnd]) in sentenceEnds)
            tokens += Token(
                start = at[c],
                end = at[end],
                lead = text.substring(at[c], at[coreStart]),
                core = text.substring(at[coreStart], at[coreEnd]),
                trail = text.substring(at[coreEnd], at[end]),
                hasDigit = (c until end).any { isNumeral(first(it)) },
                startsSentence = startsSentence
            )
            previousEnd = end
            c = end
        }
        return tokens
    }

    private fun protect(tokens: List<Token>, terms: List<String>): List<Token> {
        if (terms.isEmpty()) return tokens
        fun words(s: String): List<String> {
            val lower = s.lowercase(SPANISH_LOCALE)
            val at = characters(lower)
            val list = mutableListOf<String>()
            var start = -1
            for (c in 0 until at.size - 1) {
                val inWord = isWordCharacter(lower.codePointAt(at[c]))
                if (inWord && start < 0) start = c
                if (!inWord && start >= 0) {
                    list += lower.substring(at[start], at[c])
                    start = -1
                }
            }
            if (start >= 0) list += lower.substring(at[start])
            return list
        }

        val flat = tokens.flatMapIndexed { index, token -> words(token.core).map { it to index } }
        for (term in terms) {
            val wanted = words(term)
            if (wanted.isEmpty() || wanted.size > flat.size) continue
            for (start in 0..flat.size - wanted.size) {
                if (wanted.indices.all { flat[start + it].first == wanted[it] }) {
                    for (offset in wanted.indices) {
                        tokens[flat[start + offset].second].protected = true
                    }
                }
            }
        }
        return tokens
    }

    private sealed interface Outcome {
        class Edit(val first: Int, val last: Int, val text: String) : Outcome
        class Skip(val last: Int) : Outcome
        object None : Outcome
    }

    private sealed class Kind(val value: Long) {
        class UnitDigit(value: Long) : Kind(value)
        class TeenOrTwenties(value: Long) : Kind(value)
        class Tens(value: Long) : Kind(value)
        class Hundred(value: Long) : Kind(value)
        object Thousand : Kind(1_000L)
        class Million(value: Long, val singular: Boolean) : Kind(value)
    }

    private val unitWords = mapOf(
        "cero" to 0L,
        "un" to 1L, "uno" to 1L, "una" to 1L,
        "dos" to 2L,
        "tres" to 3L,
        "cuatro" to 4L,
        "cinco" to 5L,
        "seis" to 6L,
        "siete" to 7L,
        "ocho" to 8L,
        "nueve" to 9L
    )

    private val teenAndTwentiesWords = mapOf(
        "diez" to 10L, "once" to 11L, "doce" to 12L, "trece" to 13L, "catorce" to 14L, "quince" to 15L,
        "dieciséis" to 16L, "dieciseis" to 16L, "diecisiete" to 17L, "dieciocho" to 18L, "diecinueve" to 19L,
        "veinte" to 20L,
        "veintiuno" to 21L, "veintiún" to 21L, "veintiun" to 21L, "veintiuna" to 21L,
        "veintidós" to 22L, "veintidos" to 22L,
        "veintitrés" to 23L, "veintitres" to 23L,
        "veinticuatro" to 24L,
        "veinticinco" to 25L,
        "veintiséis" to 26L, "veintiseis" to 26L,
        "veintisiete" to 27L,
        "veintiocho" to 28L,
        "veintinueve" to 29L
    )

    private val tensWords = mapOf(
        "treinta" to 30L,
        "cuarenta" to 40L,
        "cincuenta" to 50L,
        "sesenta" to 60L,
        "setenta" to 70L,
        "ochenta" to 80L,
        "noventa" to 90L
    )

    private val hundredWords = mapOf(
        "cien" to 100L, "ciento" to 100L,
        "doscientos" to 200L, "doscientas" to 200L,
        "trescientos" to 300L, "trescientas" to 300L,
        "cuatrocientos" to 400L, "cuatrocientas" to 400L,
        "quinientos" to 500L, "quinientas" to 500L,
        "seiscientos" to 600L, "seiscientas" to 600L,
        "setecientos" to 700L, "setecientas" to 700L,
        "ochocientos" to 800L, "ochocientas" to 800L,
        "novecientos" to 900L, "novecientas" to 900L
    )

    private val months = setOf(
        "enero", "febrero", "marzo", "abril", "mayo", "junio",
        "julio", "agosto", "septiembre", "setiembre", "octubre", "noviembre", "diciembre"
    )

    private val explicitUnits = setOf(
        "kilómetro", "kilometro", "kilómetros", "kilometros",
        "metro", "metros",
        "centímetro", "centimetro", "centímetros", "centimetros",
        "milímetro", "milimetro", "milímetros", "milimetros",
        "kilo", "kilos",
        "kilogramo", "kilogramos",
        "gramo", "gramos",
        "litro", "litros",
        "mililitro", "mililitros",
        "grado", "grados",
        "minuto", "minutos",
        "segundo", "segundos",
        "hora", "horas",
        "km", "kg", "cm", "mm", "ml", "gb", "mb", "tb", "kb", "m", "l"
    )

    private val smallCountNouns = explicitUnits + setOf(
        "día", "días", "dia", "dias",
        "semana", "semanas",
        "mes", "meses",
        "año", "años", "ano", "anos",
        "vez", "veces",
        "persona", "personas",
        "punto", "puntos",
        "paso", "pasos",
        "opción", "opciones", "opcion",
        "dólar", "dólares", "dolar", "dolares",
        "peso", "pesos",
        "euro", "euros"
    )

    private val oneUnits = setOf(
        "kilómetro", "kilometro", "metro", "centímetro", "centimetro", "milímetro", "milimetro",
        "kilo", "kilogramo", "gramo", "litro", "mililitro", "grado",
        "minuto", "segundo", "km", "kg", "cm", "mm", "ml", "gb", "mb", "tb", "kb"
    )

    private val currencySymbols = mapOf(
        "dólar" to "$", "dolar" to "$", "dólares" to "$", "dolares" to "$",
        "peso" to "$", "pesos" to "$",
        "euro" to "€", "euros" to "€"
    )

    private val centWords = setOf("centavo", "centavos", "céntimo", "céntimos", "centimo", "centimos")

    private fun kind(word: String): Kind? {
        unitWords[word]?.let { return Kind.UnitDigit(it) }
        teenAndTwentiesWords[word]?.let { return Kind.TeenOrTwenties(it) }
        tensWords[word]?.let { return Kind.Tens(it) }
        hundredWords[word]?.let { return Kind.Hundred(it) }
        if (word == "mil") return Kind.Thousand
        if (word == "millón" || word == "millon") return Kind.Million(1_000_000L, singular = true)
        if (word == "millones") return Kind.Million(1_000_000L, singular = false)
        return null
    }

    private fun isNumberish(token: Token): Boolean = !token.hasDigit && !token.protected && kind(token.word) != null

    private fun spokenDigit(token: Token): Long? {
        if (token.hasDigit || token.protected) return null
        return unitWords[token.word]?.takeIf { token.word !in setOf("un", "una") }
    }

    private fun match(t: List<Token>, i: Int): Outcome {
        val token = t[i]
        if (token.hasDigit || token.protected) return Outcome.None

        // "el primero de mayo", "el quince de marzo"
        dateDay(t, i)?.let { return it }

        // "menos cinco" (not preceded by a number word or digit like "diez menos cinco")
        if (token.word == "menos" && token.open && !followsNumber(t, i)) {
            val after = number(t, i + 1, forced = true)
            if (after is Outcome.Edit && after.first == i + 1) {
                return Outcome.Edit(i, after.last, token.lead + "-" + after.text)
            }
            return Outcome.None
        }

        clockTime(t, i)?.let { return it }
        digitRun(t, i)?.let { return it }
        return number(t, i, forced = false)
    }

    private fun followsNumber(t: List<Token>, i: Int): Boolean =
        i > 0 && t[i - 1].open && (t[i - 1].hasDigit || isNumberish(t[i - 1]))

    private fun dateDay(t: List<Token>, i: Int): Outcome? {
        if (t[i].word == "primero" && t[i].open && i + 2 < t.size && t[i + 1].word == "de" &&
            t[i + 1].open && t[i + 2].word in months && !t[i + 2].protected
        ) {
            return Outcome.Edit(i, i, t[i].lead + "1")
        }
        val parsed = cardinal(t, i) ?: return null
        if (parsed.ambiguous || parsed.value !in 1L..31L || !t[parsed.end].open) return null
        val deIdx = parsed.end + 1
        if (deIdx + 1 >= t.size || t[deIdx].word != "de" || !t[deIdx].open) return null
        if (t[deIdx + 1].word in months && !t[deIdx + 1].protected) {
            return Outcome.Edit(i, parsed.end, t[i].lead + parsed.value.toString())
        }
        return null
    }

    private fun clockTime(t: List<Token>, i: Int): Outcome? {
        val hourParsed = hourWord(t, i) ?: return null
        val hour = hourParsed.first
        val endHour = hourParsed.second
        if (!t[endHour].open || endHour + 1 >= t.size) return null

        val next = t[endHour + 1]
        // "las tres y media", "las siete y cuarto"
        if (next.word == "y" && next.open && endHour + 2 < t.size) {
            val minWord = t[endHour + 2].word
            val mins = when (minWord) {
                "media" -> 30L
                "cuarto" -> 15L
                else -> null
            }
            if (mins != null) {
                val hasTimeContext = hasTimeArticleBefore(t, i) || hasDayPartAfter(t, endHour + 2)
                if (hasTimeContext) {
                    val mStr = if (mins < 10) "0$mins" else mins.toString()
                    return Outcome.Edit(i, endHour + 2, t[i].lead + "$hour:$mStr" + t[endHour + 2].trail)
                }
            }
        }

        // "siete quince pm", "siete quince de la tarde", "nueve con veinte de la mañana"
        var minIdx = endHour + 1
        if (t[minIdx].word == "con" && t[minIdx].open && minIdx + 1 < t.size) {
            minIdx++
        }
        if (minIdx < t.size && !t[minIdx].hasDigit && !t[minIdx].protected) {
            val mins = minutesTwoDigits(t, minIdx)
            if (mins != null && mins.first in 0L..59L) {
                val minEnd = mins.second
                if (t[minEnd].open && (hasDayPartAfter(t, minEnd) || isMeridiemAfter(t, minEnd))) {
                    val mStr = if (mins.first < 10) "0${mins.first}" else mins.first.toString()
                    return Outcome.Edit(i, minEnd, t[i].lead + "$hour:$mStr")
                }
            }
        }
        return null
    }

    private fun hourWord(t: List<Token>, i: Int): Pair<Long, Int>? {
        val tok = t[i]
        if (tok.hasDigit || tok.protected) return null
        if (tok.word == "una" || tok.word == "un") {
            return if (hasTimeArticleBefore(t, i) || hasDayPartAfter(t, i)) 1L to i else null
        }
        return when (val k = kind(tok.word)) {
            is Kind.UnitDigit -> if (k.value in 2L..9L) k.value to i else null
            is Kind.TeenOrTwenties -> if (k.value in 10L..12L) k.value to i else null
            else -> null
        }
    }

    private fun hasTimeArticleBefore(t: List<Token>, i: Int): Boolean =
        i > 0 && t[i - 1].open && t[i - 1].word in setOf("la", "las")

    private fun hasDayPartAfter(t: List<Token>, endIdx: Int): Boolean {
        if (!t[endIdx].open || endIdx + 3 >= t.size) return false
        return t[endIdx + 1].word == "de" && t[endIdx + 1].open &&
            t[endIdx + 2].word == "la" && t[endIdx + 2].open &&
            t[endIdx + 3].word in setOf("mañana", "tarde", "noche", "madrugada")
    }

    private fun isMeridiemAfter(t: List<Token>, endIdx: Int): Boolean {
        if (!t[endIdx].open || endIdx + 1 >= t.size) return false
        val w = t[endIdx + 1].word
        if (w == "am" || w == "pm" || w == "a.m" || w == "p.m") return true
        return w == "a" && t[endIdx + 1].open && endIdx + 2 < t.size && t[endIdx + 2].word == "m" ||
            w == "p" && t[endIdx + 1].open && endIdx + 2 < t.size && t[endIdx + 2].word == "m"
    }

    private fun minutesTwoDigits(t: List<Token>, k: Int): Pair<Long, Int>? {
        val w = t[k].word
        if (w == "en" && t[k].open && k + 1 < t.size && t[k + 1].word == "punto") {
            return 0L to (k + 1)
        }
        return when (val found = kind(w)) {
            is Kind.TeenOrTwenties -> found.value to k
            is Kind.Tens -> {
                if (t[k].open && k + 2 < t.size && t[k + 1].word == "y" && t[k + 1].open && !t[k + 2].hasDigit) {
                    val u = kind(t[k + 2].word)
                    if (u is Kind.UnitDigit && u.value in 1L..9L) {
                        return (found.value + u.value) to (k + 2)
                    }
                }
                found.value to k
            }
            is Kind.UnitDigit -> {
                if (found.value == 0L && t[k].open && k + 1 < t.size && !t[k + 1].hasDigit) {
                    val u = kind(t[k + 1].word)
                    if (u is Kind.UnitDigit && u.value in 1L..9L) {
                        return u.value to (k + 1)
                    }
                }
                null
            }
            else -> null
        }
    }

    private fun digitRun(t: List<Token>, i: Int): Outcome? {
        val first = spokenDigit(t[i]) ?: return null
        if (followsNumber(t, i)) return null
        val digits = mutableListOf(first)
        var end = i
        while (end + 1 < t.size && t[end].open) {
            val next = spokenDigit(t[end + 1]) ?: break
            digits += next
            end++
        }
        if (digits.size < 3) return null
        if (t[end].open && end + 1 < t.size && (isNumberish(t[end + 1]) || t[end + 1].hasDigit)) {
            return Outcome.Skip(end)
        }
        return Outcome.Edit(i, end, t[i].lead + digits.joinToString("") + t[end].trail)
    }

    private enum class Last { None, Units, Tens, TensY, Hundred, Thousand, Million }

    private class Cardinal(
        val value: Long,
        val end: Int,
        val words: Int,
        val hasScale: Boolean,
        val millionWord: String? = null,
        val millionFactor: Long? = null,
        val singleWord: String? = null
    ) {
        var ambiguous: Boolean = false
    }

    private fun cardinal(t: List<Token>, i: Int): Cardinal? {
        if (i >= t.size || !isNumberish(t[i])) return null
        var total = 0L
        var current = 0L
        var last = Last.None
        var words = 0
        var end = i
        var j = i
        var hasScale = false
        var ambiguous = false
        var zero = false
        var millionWord: String? = null
        var millionFactor: Long? = null

        scan@ while (j < t.size) {
            val token = t[j]
            if (token.hasDigit || token.protected) break

            if (token.word == "y" && last == Last.Tens && token.open && j + 1 < t.size && !t[j + 1].hasDigit && !t[j + 1].protected) {
                val afterY = kind(t[j + 1].word)
                if (afterY is Kind.UnitDigit && afterY.value in 1L..9L) {
                    last = Last.TensY
                    j++
                    continue
                }
            }

            when (val found = kind(token.word) ?: break@scan) {
                is Kind.UnitDigit -> {
                    if (found.value == 0L) {
                        if (words != 0) {
                            ambiguous = true
                            break@scan
                        }
                        zero = true
                    } else {
                        if (last !in setOf(Last.None, Last.TensY, Last.Hundred, Last.Thousand, Last.Million)) {
                            ambiguous = true
                            break@scan
                        }
                        current += found.value
                    }
                    last = Last.Units
                }
                is Kind.TeenOrTwenties -> {
                    if (last !in setOf(Last.None, Last.Hundred, Last.Thousand, Last.Million)) {
                        ambiguous = true
                        break@scan
                    }
                    current += found.value
                    last = Last.Units
                }
                is Kind.Tens -> {
                    if (last !in setOf(Last.None, Last.Hundred, Last.Thousand, Last.Million)) {
                        ambiguous = true
                        break@scan
                    }
                    current += found.value
                    last = Last.Tens
                }
                is Kind.Hundred -> {
                    if (last !in setOf(Last.None, Last.Thousand, Last.Million)) {
                        ambiguous = true
                        break@scan
                    }
                    current += found.value
                    last = Last.Hundred
                    hasScale = true
                }
                Kind.Thousand -> {
                    if (last == Last.Million || (last == Last.Thousand)) {
                        ambiguous = true
                        break@scan
                    }
                    if (current == 0L && words > 0) {
                        ambiguous = true
                        break@scan
                    }
                    val mult = if (current == 0L) 1L else current
                    total += mult * 1_000L
                    current = 0L
                    last = Last.Thousand
                    hasScale = true
                }
                is Kind.Million -> {
                    if (last == Last.Million || current <= 0L) {
                        ambiguous = words > 0
                        break@scan
                    }
                    total += current * found.value
                    current = 0L
                    last = Last.Million
                    hasScale = true
                    millionWord = token.word
                    millionFactor = found.value
                }
            }
            words++
            end = j
            j++
            if (zero || !token.open) break
        }

        if (words == 0) return null
        val value = total + current
        val result = Cardinal(
            value = value,
            end = end,
            words = words,
            hasScale = hasScale,
            millionWord = if (last == Last.Million && total == value) millionWord else null,
            millionFactor = if (last == Last.Million && total == value) millionFactor else null,
            singleWord = if (words == 1) t[i].word else null
        )
        result.ambiguous = ambiguous
        if (t[end].open && end + 1 < t.size && isNumberish(t[end + 1])) {
            result.ambiguous = true
        }
        if (followsNumber(t, i) && !t[i - 1].hasDigit) {
            result.ambiguous = true
        }
        return result
    }

    private fun written(number: Cardinal): String {
        val mWord = number.millionWord
        val mFactor = number.millionFactor
        if (mWord != null && mFactor != null && number.value % mFactor == 0L) {
            return "${number.value / mFactor} $mWord"
        }
        return grouped(number.value)
    }

    private fun grouped(value: Long): String {
        val plain = value.toString()
        if (value < 10_000L) return plain
        return plain.reversed().chunked(3).joinToString(",").reversed()
    }

    private class Written(val text: String, val end: Int, val ambiguous: Boolean = false)

    private fun decimal(t: List<Token>, number: Cardinal): Written? {
        if (number.millionWord != null || !t[number.end].open || number.end + 2 >= t.size) return null
        val sep = t[number.end + 1]
        if ((sep.word != "punto" && sep.word != "coma") || !sep.open || sep.hasDigit || sep.protected) return null

        var text = number.value.toString()
        var end = number.end
        var points = 0
        var j = number.end + 1
        while (j + 1 < t.size && t[end].open && (t[j].word == "punto" || t[j].word == "coma") && t[j].open && !t[j].hasDigit) {
            var digits = ""
            var k = j + 1
            val two = twoDigitsAfterPoint(t, k)
            if (two != null) {
                digits = two.text
                end = two.end
                k = two.end + 1
            } else {
                while (k < t.size) {
                    val d = spokenDigit(t[k]) ?: break
                    digits += d.toString()
                    end = k
                    k++
                    if (!t[end].open) break
                }
            }
            if (digits.isEmpty()) break
            text += ".$digits"
            points++
            j = k
        }
        if (points == 0) return null
        if (points == 1 && t[end].open && end + 1 < t.size && t[end + 1].word in setOf("millón", "millon", "millones") &&
            !t[end + 1].hasDigit && !t[end + 1].protected
        ) {
            text += " " + t[end + 1].word
            end++
        }
        return Written(text, end, t[end].open && end + 1 < t.size && isNumberish(t[end + 1]))
    }

    private fun twoDigitsAfterPoint(t: List<Token>, k: Int): Written? {
        if (k >= t.size || t[k].hasDigit || t[k].protected) return null
        return when (val found = kind(t[k].word)) {
            is Kind.TeenOrTwenties -> Written(found.value.toString(), k)
            is Kind.Tens -> {
                if (t[k].open && k + 2 < t.size && t[k + 1].word == "y" && t[k + 1].open && !t[k + 2].hasDigit) {
                    val u = kind(t[k + 2].word)
                    if (u is Kind.UnitDigit && u.value in 1L..9L) {
                        return Written((found.value + u.value).toString(), k + 2)
                    }
                }
                Written(found.value.toString(), k)
            }
            else -> null
        }
    }

    private fun isName(t: List<Token>, i: Int, end: Int): Boolean {
        fun capitalised(token: Token) = token.capital && token.core != token.core.uppercase(SPANISH_LOCALE)
        if (!t[i].capital || end + 1 >= t.size || !t[end + 1].capital) return false
        if (t[i].startsSentence && !(i < end && (i + 1..end).any { capitalised(t[it]) })) return false
        return true
    }

    private fun clusterEnd(t: List<Token>, i: Int): Int {
        var j = i
        while (j + 1 < t.size && t[j].open && (isNumberish(t[j + 1]) || t[j + 1].word in setOf("y", "punto", "coma"))) j++
        return j
    }

    private fun number(t: List<Token>, i: Int, forced: Boolean): Outcome {
        if (i >= t.size || !isNumberish(t[i])) return Outcome.None
        val parsed = cardinal(t, i) ?: return Outcome.None
        if (parsed.ambiguous) return Outcome.Skip(clusterEnd(t, i))

        var text = written(parsed)
        var end = parsed.end
        var isDecimal = false
        val dec = decimal(t, parsed)
        if (dec != null) {
            if (dec.ambiguous) return Outcome.Skip(clusterEnd(t, dec.end))
            text = dec.text
            end = dec.end
            isDecimal = true
        }

        val lead = t[i].lead
        val next = end + 1
        val open = t[end].open && next < t.size

        if (open && t[next].hasDigit) return Outcome.Skip(end)
        if (i > 0 && t[i - 1].open && t[i - 1].hasDigit) return Outcome.Skip(end)
        if (!forced && isName(t, i, end)) return Outcome.Skip(end)

        val plain = !isDecimal && !parsed.hasScale

        // Percentage: "<num> por ciento" (must run before arithmetic "por" check since "ciento" is numberish)
        if (open) {
            val w = t[next].word
            if (w == "por" && t[next].open && next + 1 < t.size && t[next + 1].word == "ciento") {
                return Outcome.Edit(i, next + 1, lead + text + "%" + t[next + 1].trail)
            }
        }

        // Arithmetic stays as words ("diez menos cinco", "cinco por cuatro")
        if (open && !forced && t[next].word in setOf("menos", "más", "mas", "entre", "por") &&
            t[next].open && next + 1 < t.size && isNumberish(t[next + 1])
        ) {
            return Outcome.Skip(clusterEnd(t, next + 1))
        }

        if (open) {
            val w = t[next].word

            // Currency: "<num> dólares/pesos/euros [con <cents> centavos]"
            val symbol = currencySymbols[w]
            if (symbol != null && parsed.millionWord == null) {
                return currency(t, i, lead, symbol, text, isDecimal, next)
            }

            // Small numbers before units / countable nouns
            if (plain && parsed.value in 0L..9L) {
                if (w in smallCountNouns) {
                    val word0 = parsed.singleWord
                    if (parsed.value in 2L..9L) {
                        return Outcome.Edit(i, end, lead + text)
                    }
                    if (parsed.value == 1L && word0 in setOf("un", "uno") && w in oneUnits) {
                        return Outcome.Edit(i, end, lead + "1")
                    }
                    if (parsed.value == 0L && w in explicitUnits) {
                        return Outcome.Edit(i, end, lead + "0")
                    }
                }
                return Outcome.Skip(end)
            }
        }

        if (forced || !plain || parsed.value >= 10L) {
            return Outcome.Edit(i, end, lead + text + t[end].trail)
        }
        return Outcome.Skip(end)
    }

    private fun currency(
        t: List<Token>,
        i: Int,
        lead: String,
        symbol: String,
        text: String,
        isDecimal: Boolean,
        currencyIdx: Int
    ): Outcome {
        if (!isDecimal && t[currencyIdx].open && currencyIdx + 3 < t.size &&
            t[currencyIdx + 1].word in setOf("con", "y") && t[currencyIdx + 1].open && !t[currencyIdx + 2].hasDigit
        ) {
            val cents = cardinal(t, currencyIdx + 2)
            if (cents != null && !cents.ambiguous && !cents.hasScale && cents.value in 0L..99L &&
                t[cents.end].open && cents.end + 1 < t.size && t[cents.end + 1].word in centWords
            ) {
                val centsStr = if (cents.value < 10L) "0${cents.value}" else cents.value.toString()
                return Outcome.Edit(
                    i,
                    cents.end + 1,
                    "$lead$symbol$text.$centsStr${t[cents.end + 1].trail}"
                )
            }
        }
        return Outcome.Edit(i, currencyIdx, "$lead$symbol$text${t[currencyIdx].trail}")
    }
}
