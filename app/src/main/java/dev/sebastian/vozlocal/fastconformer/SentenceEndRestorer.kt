package dev.sebastian.vozlocal.fastconformer

import java.util.Locale
import kotlin.math.sqrt

/**
 * Restores missing sentence boundaries in FastConformer Spanish CTC output using
 * token timestamps and inter-word 20 ms frame RMS silence detection.
 */
object SentenceEndRestorer {

    private const val QUIET_RMS_THRESHOLD = 0.004
    private const val FRAME_DURATION_MS = 20
    private const val SHORT_PAUSE_MS = 100
    private const val LONG_PAUSE_MS = 550
    private const val DEFAULT_TOKEN_DURATION_SEC = 0.08f

    private val CLAUSE_OR_TERMINAL_ENDINGS = setOf('.', '!', '?', '…', ':', ',', ';')

    private val ABBREVIATIONS = setOf(
        "sr", "sra", "srta", "dr", "dra", "lic", "ing", "prof",
        "etc", "ej", "ud", "uds", "pág", "pag", "núm", "num",
        "am", "pm", "a.m", "p.m"
    )

    private val SPANISH_FUNCTION_WORDS = setOf(
        "y", "e", "o", "u", "de", "del", "en", "a", "al", "con", "por", "para",
        "que", "el", "la", "los", "las", "un", "una", "unos", "unas", "pero",
        "sin", "sobre", "entre", "hacia", "desde", "hasta", "ni", "si",
        "como", "cuando", "donde", "porque"
    )

    internal data class WordSpan(
        var text: String,
        val startSec: Float,
        var endSec: Float
    )

    fun restore(
        text: String,
        tokens: Array<String>,
        timestamps: FloatArray,
        durations: FloatArray,
        samples: FloatArray,
        sampleRate: Int = FastConformerModels.SAMPLE_RATE
    ): String {
        val normalizedText = text.trim().replace(Regex("\\s+"), " ")
        if (normalizedText.isEmpty() || tokens.isEmpty() || timestamps.size != tokens.size || samples.isEmpty() || sampleRate <= 0) {
            return text
        }

        val words = groupWords(tokens, timestamps, durations)
        if (words.size < 2) return text

        if (words.joinToString(" ") { it.text } != normalizedText) {
            return text
        }

        for (i in 0 until words.size - 1) {
            val prev = words[i]
            val next = words[i + 1]
            val action = classifyBoundary(prev, next, samples, sampleRate)
            when (action) {
                BoundaryAction.ADD_PERIOD -> prev.text += "."
                BoundaryAction.ADD_PERIOD_AND_CAPITALIZE -> {
                    prev.text += "."
                    next.text = capitalizeFirstLetter(next.text)
                }
                BoundaryAction.NONE -> Unit
            }
        }

        return words.joinToString(" ") { it.text }
    }

    private enum class BoundaryAction {
        NONE,
        ADD_PERIOD,
        ADD_PERIOD_AND_CAPITALIZE
    }

    private fun groupWords(
        tokens: Array<String>,
        timestamps: FloatArray,
        durations: FloatArray
    ): MutableList<WordSpan> {
        val words = mutableListOf<WordSpan>()
        for (i in tokens.indices) {
            val raw = tokens[i]
            if (raw.isEmpty()) continue
            val startsNewWord = raw.startsWith("\u2581") || raw[0].isWhitespace()
            val piece = raw.trimStart('\u2581').trim()
            if (piece.isEmpty()) continue

            val startSec = timestamps[i]
            val endSec = tokenEndSec(i, startSec, timestamps, durations)

            val isAttachedPunctuation = piece.length == 1 && piece[0] in CLAUSE_OR_TERMINAL_ENDINGS
            if (words.isEmpty() || (startsNewWord && !isAttachedPunctuation)) {
                words += WordSpan(piece, startSec, endSec)
            } else {
                val last = words.last()
                last.text += piece
                if (endSec > last.endSec) {
                    last.endSec = endSec
                }
            }
        }
        return words
    }

    private fun tokenEndSec(
        index: Int,
        startSec: Float,
        timestamps: FloatArray,
        durations: FloatArray
    ): Float {
        if (index < durations.size && durations[index] > 0f) {
            return startSec + durations[index]
        }
        if (index + 1 < timestamps.size && timestamps[index + 1] > startSec) {
            return timestamps[index + 1]
        }
        return startSec + DEFAULT_TOKEN_DURATION_SEC
    }

    private fun classifyBoundary(
        prev: WordSpan,
        next: WordSpan,
        samples: FloatArray,
        sampleRate: Int
    ): BoundaryAction {
        val prevText = prev.text
        if (prevText.isEmpty() || prevText.last() in CLAUSE_OR_TERMINAL_ENDINGS) {
            return BoundaryAction.NONE
        }
        val prevPlain = prevText.trimEnd { !it.isLetterOrDigit() && it != '.' }.lowercase(Locale.ROOT)
        if (prevPlain.isEmpty() || prevPlain in ABBREVIATIONS) {
            return BoundaryAction.NONE
        }
        if (prevPlain.length == 1 && prevPlain[0].isLetter()) {
            return BoundaryAction.NONE
        }

        val nextFirst = next.text.firstOrNull { it.isLetter() } ?: return BoundaryAction.NONE
        val quietMs = quietPauseMs(samples, sampleRate, prev.endSec, next.startSec)

        if (nextFirst.isUpperCase()) {
            val nextLetters = next.text.filter(Char::isLetter)
            val isAllCapsAcronym = nextLetters.length > 1 && nextLetters.all(Char::isUpperCase)
            if (!isAllCapsAcronym && quietMs >= SHORT_PAUSE_MS) {
                return BoundaryAction.ADD_PERIOD
            }
            return BoundaryAction.NONE
        }

        if (nextFirst.isLowerCase() && quietMs >= LONG_PAUSE_MS && prevPlain !in SPANISH_FUNCTION_WORDS) {
            return BoundaryAction.ADD_PERIOD_AND_CAPITALIZE
        }

        return BoundaryAction.NONE
    }

    internal fun quietPauseMs(
        samples: FloatArray,
        sampleRate: Int,
        fromSec: Float,
        toSec: Float
    ): Int {
        if (fromSec >= toSec || samples.isEmpty() || sampleRate <= 0) return 0
        val frameSamples = (sampleRate * FRAME_DURATION_MS) / 1000
        if (frameSamples <= 0) return 0

        val startSample = (fromSec.coerceAtLeast(0f) * sampleRate).toInt().coerceIn(0, samples.size)
        val endSample = (toSec * sampleRate).toInt().coerceIn(0, samples.size)
        if (endSample - startSample < frameSamples) return 0

        var bestMs = 0
        var runMs = 0
        var cursor = startSample
        while (cursor + frameSamples <= endSample) {
            var energy = 0.0
            for (i in cursor until cursor + frameSamples) {
                val s = samples[i].toDouble()
                energy += s * s
            }
            val rms = sqrt(energy / frameSamples)
            if (rms < QUIET_RMS_THRESHOLD) {
                runMs += FRAME_DURATION_MS
                if (runMs > bestMs) bestMs = runMs
            } else {
                runMs = 0
            }
            cursor += frameSamples
        }
        return bestMs
    }

    private fun capitalizeFirstLetter(word: String): String {
        val idx = word.indexOfFirst { it.isLetter() }
        if (idx < 0) return word
        val ch = word[idx]
        if (!ch.isLowerCase()) return word
        return word.substring(0, idx) + ch.titlecase(Locale.forLanguageTag("es")) + word.substring(idx + 1)
    }
}
