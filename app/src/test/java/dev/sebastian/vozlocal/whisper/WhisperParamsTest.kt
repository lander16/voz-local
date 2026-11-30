package dev.sebastian.vozlocal.whisper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the WhisperParams defaults (from the research pass) and the Spanish
 * initial-prompt substitution logic used by WhisperEngine.transcribe.
 */
class WhisperParamsTest {

    @Test
    fun default_values_match_research() {
        val params = WhisperParams()
        assertEquals("es", params.language)
        assertNull(params.initialPrompt)
        assertFalse(params.singleSegment)
        assertFalse(params.printTimestamps)
        assertEquals(0.6f, params.noSpeechThold, 0.0001f)
        assertEquals(-1.0f, params.logprobThold, 0.0001f)
        assertEquals(2.4f, params.entropyThold, 0.0001f)
        assertNull(params.vadModelPath)
        assertEquals(0, params.beamSize)
        assertEquals(0.0f, params.temperature, 0.0001f)
        assertEquals(0.2f, params.temperatureInc, 0.0001f)
        assertEquals(0, params.maxTokens)
        assertTrue(params.suppressNst)
        assertFalse(params.noContext)
        assertFalse(params.noTimestamps)
        assertEquals(0, params.audioCtx)
        assertEquals(PromptMode.AUTOMATIC, params.promptMode)
    }

    @Test
    fun spanish_prompt_applies_when_language_is_es() {
        // Null prompt + Spanish => the default Spanish priming prompt is substituted.
        assertEquals(SPANISH_PROMPT, effectivePrompt("es", null))
        // Other languages get no default prompt (Whisper auto-prompts).
        assertNull(effectivePrompt("en", null))
        assertNull(effectivePrompt("fr", null))
        // Bilingual candidate lists must not force Spanish-only priming prompt.
        assertNull(effectivePrompt("es,en", null))
        // An explicitly-configured prompt always wins.
        assertEquals("custom", effectivePrompt("es", "custom"))
        assertEquals("custom", effectivePrompt("en", "custom"))
        assertEquals("custom", effectivePrompt("es,en", "custom"))
    }

    @Test
    fun live_audio_uses_duration_binned_audio_ctx_and_tight_decoding_caps() {
        val shortParams = WhisperParams(
            singleSegment = true,
            printTimestamps = true,
            noTimestamps = false,
            temperatureInc = 0.0f,
            audioCtx = 1500
        ).forLiveAudio(16_000 * 3, modelId = "whisper_small")

        assertFalse(shortParams.singleSegment)
        assertFalse(shortParams.printTimestamps)
        assertTrue(shortParams.noTimestamps)
        assertEquals(-0.8f, shortParams.temperature, 0.0001f)
        assertEquals(1.0f, shortParams.temperatureInc, 0.0001f)
        assertEquals(61, shortParams.maxTokens)
        assertTrue(shortParams.suppressNst)
        assertEquals(384, shortParams.audioCtx) // ceil(150+192=342 to 64) = 384

        val eightSecParams = WhisperParams().forLiveAudio(16_000 * 8, modelId = "whisper_small")
        assertTrue(eightSecParams.noTimestamps)
        assertEquals(512, eightSecParams.audioCtx)
        assertEquals(136, eightSecParams.maxTokens)

        val tenSecParams = WhisperParams().forLiveAudio(16_000 * 10, modelId = "whisper_small")
        assertTrue(tenSecParams.noTimestamps)
        assertEquals(1152, tenSecParams.audioCtx) // ceil(500+640=1140 to 64) = 1152
        assertEquals(166, tenSecParams.maxTokens)

        val seventeenSecParams = WhisperParams().forLiveAudio(16_000 * 17, modelId = "whisper_small")
        assertTrue(seventeenSecParams.noTimestamps)
        assertEquals(0, seventeenSecParams.audioCtx) // >= 1500 falls back to full context
        assertEquals(220, seventeenSecParams.maxTokens)

        val longParams = WhisperParams().forLiveAudio(16_000 * 35, modelId = "whisper_small")
        assertFalse(longParams.noTimestamps) // >30s needs timestamps for multi-window seeking
        assertEquals(0, longParams.audioCtx)
        assertEquals(220, longParams.maxTokens)

        val tinyParams = WhisperParams().forLiveAudio(16_000 * 5, modelId = "whisper_tiny")
        assertTrue(tinyParams.noTimestamps)
        assertEquals(0, tinyParams.audioCtx) // tiny retains full context to avoid repetitions
    }

    @Test
    fun independent_requests_reset_decoder_history() {
        assertTrue(WhisperParams(noContext = false).forIndependentRequest().noContext)
        assertTrue(WhisperParams(noContext = true).forIndependentRequest().noContext)
    }
}
