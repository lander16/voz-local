package dev.sebastian.vozlocal.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioSilenceTrimmerTest {
    @Test
    fun trim_removesLeadingAndTrailingSilenceWithPadding() {
        val samples = FloatArray(SAMPLE_RATE * 3)
        val speechStart = SAMPLE_RATE
        val speechEnd = SAMPLE_RATE * 2
        for (i in speechStart until speechEnd) samples[i] = if (i % 2 == 0) 0.04f else -0.04f

        val trimmed = AudioSilenceTrimmer.trim(samples)

        assertTrue(trimmed.size < samples.size)
        assertTrue("keeps padding before/after speech", trimmed.size > SAMPLE_RATE)
        assertTrue("does not clip start of speech", trimmed.any { kotlin.math.abs(it) > 0.03f })
    }

    @Test
    fun trim_keepsQuietSpeechAboveLowNoiseFloor() {
        val samples = FloatArray(SAMPLE_RATE * 2) { 0.0005f }
        for (i in SAMPLE_RATE / 2 until SAMPLE_RATE + SAMPLE_RATE / 2) {
            samples[i] = if (i % 2 == 0) 0.006f else -0.006f
        }

        val trimmed = AudioSilenceTrimmer.trim(samples)

        assertTrue(trimmed.size >= SAMPLE_RATE)
        assertTrue(trimmed.any { kotlin.math.abs(it) >= 0.006f })
    }

    @Test
    fun trim_shortClipIsUnchanged() {
        val samples = FloatArray(SAMPLE_RATE / 2) { 0f }

        assertEquals(samples.size, AudioSilenceTrimmer.trim(samples).size)
    }

    @Test
    fun trim_preservesTrailingSpeechWhenRecordingStopsRightAfterSpeech() {
        val samples = FloatArray(SAMPLE_RATE * 3)
        val speechStart = (SAMPLE_RATE * 0.8).toInt()
        val speechEnd = (SAMPLE_RATE * 2.8).toInt()
        for (i in speechStart until speechEnd) {
            samples[i] = if (i % 2 == 0) 0.04f else -0.04f
        }

        val trimmed = AudioSilenceTrimmer.trim(samples)
        val remainingSpeechSamples = trimmed.count { kotlin.math.abs(it) > 0.03f }
        val originalSpeechSamples = samples.count { kotlin.math.abs(it) > 0.03f }
        assertEquals("all speech samples must be retained", originalSpeechSamples, remainingSpeechSamples)
    }

    @Test
    fun trimWithMetrics_reportsLowAmbientNoiseForQuietSpeechWithBriefPauses() {
        // Immediate speech across most of the clip with 25% quiet pauses in a quiet room
        val samples = FloatArray(SAMPLE_RATE * 2) { i ->
            if (i < (SAMPLE_RATE * 1.5).toInt()) {
                if (i % 2 == 0) 0.05f else -0.05f
            } else {
                0.0004f
            }
        }

        val result = AudioSilenceTrimmer.trimWithMetrics(samples)

        assertTrue(
            "Quiet pauses should keep p15 ambient noise below high-noise threshold: ${result.ambientNoiseRms}",
            result.ambientNoiseRms < VadPolicy.HIGH_AMBIENT_NOISE_RMS
        )
    }

    @Test
    fun trimWithMetrics_reportsHighAmbientNoiseForNoisyEnvironment() {
        // Steady loud background noise (~0.025 RMS) across the entire clip
        val samples = FloatArray(SAMPLE_RATE * 2) { i -> if (i % 2 == 0) 0.025f else -0.025f }

        val result = AudioSilenceTrimmer.trimWithMetrics(samples)

        assertTrue(
            "Steady noisy audio should exceed high-noise threshold: ${result.ambientNoiseRms}",
            result.ambientNoiseRms >= VadPolicy.HIGH_AMBIENT_NOISE_RMS
        )
    }
}
