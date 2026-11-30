package dev.sebastian.vozlocal.whisper

import kotlin.math.ceil

private const val SAMPLE_RATE_HZ = 16_000
private const val LIVE_SHORT_WINDOW_SAMPLES = 8 * SAMPLE_RATE_HZ
private const val LIVE_SINGLE_WINDOW_SAMPLES = 30 * SAMPLE_RATE_HZ
private const val FULL_AUDIO_CTX = 1500
private const val MAX_LIVE_TOKENS = 220

enum class PromptMode {
    AUTOMATIC, // Default: Spanish gets SPANISH_PROMPT, other languages get null
    OFF,       // No priming prompt is passed (null)
    CUSTOM     // Explicit user-defined prompt is passed
}

/**
 * Parameters for a single Whisper transcription pass, mirroring the
 * `whisper_full_params` surface exposed by the project-owned JNI shim
 * (`fullTranscribeWithParams`). Defaults are tuned for Spanish dictation
 * (see the research pass that produced the threshold values).
 *
 * @param language whisper.cpp language code, or "auto" for auto-detection.
 * @param initialPrompt optional text primed into the decoder before the audio.
 * @param promptMode how initialPrompt is interpreted (automatic, off, custom).
 * @param singleSegment true forces one segment output (live dictation).
 * @param printTimestamps true keeps per-segment timestamps (shared-file timeline).
 * @param noSpeechThold segment is skipped if no-speech probability is higher.
 * @param logprobThold segment is skipped if mean log-probability is lower.
 * @param entropyThold segment is skipped if mean entropy is higher.
 * @param vadModelPath absolute path to a Silero VAD ggml model; null disables VAD.
 * @param beamSize 0 = greedy sampling (default); >1 switches to beam search.
 * @param noTimestamps true asks whisper.cpp to skip timestamp token work.
 * @param temperature initial decoding temperature (<= 0 uses greedy decoding).
 * @param temperatureInc increment used when decoding needs a higher-temperature fallback.
 * @param maxTokens max tokens per segment/window (0 = unlimited).
 * @param suppressNst true asks whisper.cpp to suppress non-speech tokens.
 * @param noContext whether each Whisper window is decoded independently.
 * @param audioCtx overwrite the audio context size (0 = use default).
 */
data class WhisperParams(
    val language: String = "es",
    val initialPrompt: String? = null,
    val promptMode: PromptMode = PromptMode.AUTOMATIC,
    val singleSegment: Boolean = false,
    val printTimestamps: Boolean = false,
    val noSpeechThold: Float = 0.6f,
    val logprobThold: Float = -1.0f,
    val entropyThold: Float = 2.4f,
    val vadModelPath: String? = null,
    val beamSize: Int = 0, // 0 = greedy (default); >1 = beam search
    val noTimestamps: Boolean = false,
    val temperature: Float = 0.0f,
    val temperatureInc: Float = 0.2f,
    val maxTokens: Int = 0,
    val suppressNst: Boolean = true,
    val noContext: Boolean = false,
    val modelIdHint: String? = null,
    val audioCtx: Int = 0,
    /** Per-request override; never changes process-wide thread policy. */
    val threadCountOverride: Int? = null,
    val calibrationKey: String? = null,
)

internal fun computeLiveAudioCtx(sampleCount: Int, modelId: String?): Int {
    if (sampleCount <= 0) return 0
    if (modelId?.contains("tiny", ignoreCase = true) == true) return 0
    val speechFrames = ceil(sampleCount * 50.0 / SAMPLE_RATE_HZ).toInt()
    val frames = if (sampleCount <= LIVE_SHORT_WINDOW_SAMPLES) {
        minOf(512, ((speechFrames + 192 + 63) / 64) * 64)
    } else {
        ((speechFrames + 640 + 63) / 64) * 64
    }
    return if (frames < FULL_AUDIO_CTX) frames else 0
}

internal fun computeLiveMaxTokens(sampleCount: Int): Int {
    if (sampleCount <= 0) return 0
    val windowSamples = minOf(sampleCount, LIVE_SINGLE_WINDOW_SAMPLES)
    return minOf(MAX_LIVE_TOKENS, ceil(windowSamples * 15.0 / SAMPLE_RATE_HZ).toInt() + 16)
}

internal fun WhisperParams.forLiveAudio(
    sampleCount: Int,
    modelId: String? = modelIdHint
): WhisperParams {
    val effectiveModelId = modelId ?: modelIdHint
    return copy(
        singleSegment = false,
        printTimestamps = false,
        noTimestamps = sampleCount <= LIVE_SINGLE_WINDOW_SAMPLES,
        temperature = -0.8f,
        temperatureInc = 1.0f,
        maxTokens = computeLiveMaxTokens(sampleCount),
        suppressNst = true,
        audioCtx = computeLiveAudioCtx(sampleCount, effectiveModelId),
        noContext = false,
        modelIdHint = effectiveModelId
    )
}

/**
 * Starts an independent transcription session on a reused native context.
 * whisper.cpp retains decoder history unless this is enabled; a single
 * whisper_full invocation still keeps its own multi-window continuity.
 */
internal fun WhisperParams.forIndependentRequest(): WhisperParams = copy(noContext = true)
