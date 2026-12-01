package dev.sebastian.vozlocal.fastconformer

import org.junit.Assert.assertEquals
import org.junit.Test

class SentenceEndRestorerTest {

    private val sr = 16_000

    private fun audioWithPause(
        totalSeconds: Float,
        speechIntervals: List<ClosedFloatingPointRange<Float>>
    ): FloatArray {
        val samples = FloatArray((totalSeconds * sr).toInt()) { 0.0005f } // quiet floor (< 0.004 RMS)
        for (range in speechIntervals) {
            val start = (range.start * sr).toInt().coerceIn(0, samples.size)
            val end = (range.endInclusive * sr).toInt().coerceIn(0, samples.size)
            for (i in start until end) {
                samples[i] = if (i % 2 == 0) 0.25f else -0.25f
            }
        }
        return samples
    }

    @Test
    fun uppercaseNextWordWith100msQuietPauseInsertsPeriod() {
        val samples = audioWithPause(
            totalSeconds = 2.0f,
            speechIntervals = listOf(0.10f..0.40f, 0.56f..0.90f) // 160ms quiet gap
        )
        val out = SentenceEndRestorer.restore(
            text = "llegamos temprano Deberíamos empezar",
            tokens = arrayOf("▁llegamos", "▁temprano", "▁Deberíamos", "▁empezar"),
            timestamps = floatArrayOf(0.10f, 0.25f, 0.56f, 0.75f),
            durations = floatArrayOf(0.15f, 0.15f, 0.18f, 0.15f),
            samples = samples
        )
        assertEquals("llegamos temprano. Deberíamos empezar", out)
    }

    @Test
    fun uppercaseMidSentenceProperNounWithoutPauseDoesNotSplit() {
        // Continuous voiced audio between "a" and "Madrid" (no quiet frames)
        val samples = audioWithPause(
            totalSeconds = 1.5f,
            speechIntervals = listOf(0.10f..1.20f)
        )
        val out = SentenceEndRestorer.restore(
            text = "fui a Madrid ayer",
            tokens = arrayOf("▁fui", "▁a", "▁Madrid", "▁ayer"),
            timestamps = floatArrayOf(0.10f, 0.28f, 0.45f, 0.80f),
            durations = floatArrayOf(0.15f, 0.10f, 0.30f, 0.25f),
            samples = samples
        )
        assertEquals("fui a Madrid ayer", out)
    }

    @Test
    fun allCapsAcronymAfterPauseDoesNotSplit() {
        val samples = audioWithPause(
            totalSeconds = 1.5f,
            speechIntervals = listOf(0.10f..0.40f, 0.65f..1.00f)
        )
        val out = SentenceEndRestorer.restore(
            text = "trabaja en NASA ahora",
            tokens = arrayOf("▁trabaja", "▁en", "▁NASA", "▁ahora"),
            timestamps = floatArrayOf(0.10f, 0.25f, 0.65f, 0.85f),
            durations = floatArrayOf(0.14f, 0.12f, 0.18f, 0.15f),
            samples = samples
        )
        assertEquals("trabaja en NASA ahora", out)
    }

    @Test
    fun abbreviationsAndExistingPunctuationRemainUntouched() {
        val samples = audioWithPause(
            totalSeconds = 2.0f,
            speechIntervals = listOf(0.10f..0.45f, 0.70f..1.20f)
        )
        val abbrev = SentenceEndRestorer.restore(
            text = "hablé con el Dr Pérez",
            tokens = arrayOf("▁hablé", "▁con", "▁el", "▁Dr", "▁Pérez"),
            timestamps = floatArrayOf(0.10f, 0.20f, 0.30f, 0.36f, 0.70f),
            durations = floatArrayOf(0.09f, 0.08f, 0.05f, 0.09f, 0.25f),
            samples = samples
        )
        assertEquals("hablé con el Dr Pérez", abbrev)

        val existing = SentenceEndRestorer.restore(
            text = "hola, Buenos días",
            tokens = arrayOf("▁hola", ",", "▁Buenos", "▁días"),
            timestamps = floatArrayOf(0.10f, 0.35f, 0.70f, 0.90f),
            durations = floatArrayOf(0.20f, 0.05f, 0.18f, 0.20f),
            samples = samples
        )
        assertEquals("hola, Buenos días", existing)
    }

    @Test
    fun lowercaseNextWordSplitsOnlyOnLongPauseAndSkipsFunctionWords() {
        val samples = audioWithPause(
            totalSeconds = 2.5f,
            speechIntervals = listOf(0.10f..0.50f, 1.20f..1.80f) // 700ms quiet pause
        )
        val split = SentenceEndRestorer.restore(
            text = "terminé el informe luego salgo",
            tokens = arrayOf("▁terminé", "▁el", "▁in", "forme", "▁luego", "▁salgo"),
            timestamps = floatArrayOf(0.10f, 0.22f, 0.30f, 0.38f, 1.20f, 1.50f),
            durations = floatArrayOf(0.10f, 0.07f, 0.07f, 0.12f, 0.25f, 0.25f),
            samples = samples
        )
        assertEquals("terminé el informe. Luego salgo", split)

        val noSplitAfterConjunction = SentenceEndRestorer.restore(
            text = "fui al mercado y luego volví",
            tokens = arrayOf("▁fui", "▁al", "▁mercado", "▁y", "▁luego", "▁volví"),
            timestamps = floatArrayOf(0.10f, 0.20f, 0.28f, 0.42f, 1.20f, 1.50f),
            durations = floatArrayOf(0.09f, 0.07f, 0.12f, 0.08f, 0.25f, 0.25f),
            samples = samples
        )
        assertEquals("fui al mercado y luego volví", noSplitAfterConjunction)
    }

    @Test
    fun emptyOrMismatchedTokensReturnOriginalText() {
        val samples = FloatArray(sr)
        assertEquals(
            "hola mundo",
            SentenceEndRestorer.restore("hola mundo", emptyArray(), floatArrayOf(), floatArrayOf(), samples)
        )
        assertEquals(
            "hola mundo",
            SentenceEndRestorer.restore("hola mundo", arrayOf("▁hola"), floatArrayOf(0.1f, 0.2f), floatArrayOf(), samples)
        )
    }
}
