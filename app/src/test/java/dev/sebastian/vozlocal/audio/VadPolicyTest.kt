package dev.sebastian.vozlocal.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VadPolicyTest {

    @Test
    fun vadModeParse_migratesLegacyUseVadFlagAndRejectsUnknown() {
        assertEquals(VadMode.AUTO, VadMode.parse(null, legacyUseVad = true))
        assertEquals(VadMode.OFF, VadMode.parse(null, legacyUseVad = false))
        assertEquals(VadMode.ALWAYS, VadMode.parse("ALWAYS", legacyUseVad = false))
        assertEquals(VadMode.OFF, VadMode.parse("OFF", legacyUseVad = true))
        assertEquals(VadMode.AUTO, VadMode.parse("unknown", legacyUseVad = true))
        assertEquals(VadMode.OFF, VadMode.parse("unknown", legacyUseVad = false))
    }

    @Test
    fun shouldUseVad_respectsOffAndAlwaysModes() {
        assertFalse(VadPolicy.shouldUseVad(VadMode.OFF, 30 * SAMPLE_RATE, sharedFile = true, ambientNoiseRms = 0.05f))
        assertTrue(VadPolicy.shouldUseVad(VadMode.ALWAYS, 2 * SAMPLE_RATE, sharedFile = false, ambientNoiseRms = 0f))
    }

    @Test
    fun shouldUseVad_autoModeTriggersOnLongClipsSharedFilesAndHighAmbientNoise() {
        // Short clean live dictation skips Silero VAD
        assertFalse(VadPolicy.shouldUseVad(VadMode.AUTO, 5 * SAMPLE_RATE, sharedFile = false, ambientNoiseRms = 0.002f))
        assertFalse(VadPolicy.shouldUseVad(VadMode.AUTO, 15 * SAMPLE_RATE - 1, sharedFile = false, ambientNoiseRms = 0.0119f))

        // 15s+ live dictation engages Silero VAD
        assertTrue(VadPolicy.shouldUseVad(VadMode.AUTO, 15 * SAMPLE_RATE, sharedFile = false, ambientNoiseRms = 0f))

        // Shared files always engage Silero VAD regardless of length
        assertTrue(VadPolicy.shouldUseVad(VadMode.AUTO, 3 * SAMPLE_RATE, sharedFile = true, ambientNoiseRms = 0f))

        // Short noisy live dictation engages Silero VAD
        assertTrue(VadPolicy.shouldUseVad(VadMode.AUTO, 3 * SAMPLE_RATE, sharedFile = false, ambientNoiseRms = VadPolicy.HIGH_AMBIENT_NOISE_RMS))
    }
}
