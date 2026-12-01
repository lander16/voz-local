package dev.sebastian.vozlocal.audio

enum class VadMode {
    AUTO,
    ALWAYS,
    OFF;

    companion object {
        fun parse(value: String?, legacyUseVad: Boolean = true): VadMode = when (value) {
            null -> if (legacyUseVad) AUTO else OFF
            else -> values().firstOrNull { it.name == value } ?: if (legacyUseVad) AUTO else OFF
        }
    }
}

object VadPolicy {
    const val MIN_LIVE_VAD_SAMPLES = 15 * SAMPLE_RATE // 15 seconds at 16 kHz
    const val HIGH_AMBIENT_NOISE_RMS = 0.012f         // ~ -38 dBFS steady background noise

    fun shouldUseVad(
        mode: VadMode,
        sampleCount: Int,
        sharedFile: Boolean,
        ambientNoiseRms: Float = 0f,
    ): Boolean = when (mode) {
        VadMode.OFF -> false
        VadMode.ALWAYS -> true
        VadMode.AUTO -> sharedFile ||
            sampleCount >= MIN_LIVE_VAD_SAMPLES ||
            ambientNoiseRms >= HIGH_AMBIENT_NOISE_RMS
    }
}
