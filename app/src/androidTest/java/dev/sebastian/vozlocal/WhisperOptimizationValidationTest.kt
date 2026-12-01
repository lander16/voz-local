package dev.sebastian.vozlocal

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.whispercpp.whisper.WhisperContext
import com.whispercpp.whisper.WhisperCpuConfig
import dev.sebastian.vozlocal.data.repository.ModelDownloader
import dev.sebastian.vozlocal.data.repository.ModelUrls
import dev.sebastian.vozlocal.whisper.CpuBackendManager
import dev.sebastian.vozlocal.whisper.CpuBackendMode
import dev.sebastian.vozlocal.whisper.PromptMode
import dev.sebastian.vozlocal.whisper.WhisperParams
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.ceil

/**
 * Isolated Pixel validation tests for #22, #23, #24, #25, #26, and #28.
 * Never run against the production package; requires staged models/fixtures in
 * `files/validation/`.
 */
@RunWith(AndroidJUnit4::class)
class WhisperOptimizationValidationTest {

    private val prefsName = "vozlocal_prefs"

    private fun validationTarget(): Context {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(target.packageName.endsWith(".validation"))
        return target
    }

    private fun loadPcm(file: File): FloatArray {
        val bytes = file.readBytes()
        require(bytes.size % 4 == 0 && bytes.isNotEmpty()) { "Invalid PCM fixture: ${file.name}" }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(buf.remaining()).also { buf.get(it) }
    }

    private fun stageModel(target: Context, fixtures: File, fixtureName: String, modelId: String): File? {
        val src = File(fixtures, fixtureName)
        if (!src.isFile) return null
        val dst = ModelUrls.getModelFile(target, modelId)
        src.copyTo(dst, overwrite = true)
        check(ModelDownloader(target).verifiedModelFile(modelId) != null) {
            "Checksum verification failed for $modelId"
        }
        return dst
    }

    private fun checkEnvironment(target: Context): String {
        val power = target.getSystemService(PowerManager::class.java)
        check(!power.isPowerSaveMode) { "Battery Saver is enabled; disable before benchmarking" }
        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            power.currentThermalStatus
        } else {
            -1
        }
        check(thermal < PowerManager.THERMAL_STATUS_MODERATE) {
            "Thermal status too high ($thermal >= MODERATE); cool device before testing"
        }
        val batteryIntent = target.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val plugged = batteryIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        return "thermal=$thermal,battery_pct=$pct,plugged=$plugged,power_save=${power.isPowerSaveMode}"
    }

    private fun liveAudioCtxFor(sampleCount: Int, modelId: String): Int {
        if (sampleCount <= 0 || modelId.contains("tiny", ignoreCase = true)) return 0
        val speechFrames = ceil(sampleCount * 50.0 / 16_000.0).toInt()
        val frames = if (sampleCount <= 8 * 16_000) {
            minOf(512, ((speechFrames + 192 + 63) / 64) * 64)
        } else {
            ((speechFrames + 640 + 63) / 64) * 64
        }
        return if (frames < 1500) frames else 0
    }

    private fun liveMaxTokensFor(sampleCount: Int): Int {
        val windowSamples = minOf(sampleCount, 30 * 16_000)
        return minOf(220, ceil(windowSamples * 15.0 / 16_000.0).toInt() + 16)
    }

    @Test
    fun verifyAutomaticBackendDefault() {
        val target = validationTarget()
        val fixtures = File(target.filesDir, "validation").apply { mkdirs() }
        assertEquals(CpuBackendMode.AUTOMATIC, CpuBackendMode.parse(null))
        assertEquals(CpuBackendMode.COMPATIBILITY, CpuBackendMode.parse("BOGUS_MODE"))

        val diag = CpuBackendManager.ensureInitialized(target)
        CpuBackendManager.markWarmupSuccessful(target)
        val diagText = diag.toString()
        val report = buildString {
            appendLine("device=${Build.MODEL};os=${Build.VERSION.RELEASE};fingerprint=${Build.FINGERPRINT}")
            appendLine("diag=$diagText")
            appendLine("effective=${diag.effectiveMode};tier=${diag.tier};features=${diag.features.joinToString(",")}")
        }
        File(fixtures, "backend-default.txt").writeText(report)

        assertTrue("Backend must be ready: $diagText", diag.isReady)
        assertTrue("Expected requestedMode=AUTOMATIC in $diagText", diagText.contains("requestedMode=AUTOMATIC"))
        assertEquals(CpuBackendMode.AUTOMATIC, diag.effectiveMode)
        assertTrue("Expected optimized tier on Pixel 8 Pro, got ${diag.tier}", diag.tier != "baseline")
    }

    @Test
    fun armQuarantineProbeForNextProcess() {
        val target = validationTarget()
        val ok = target.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit()
            .putString("cpu_backend_mode", CpuBackendMode.AUTOMATIC.name)
            .putBoolean("cpu_backend_probe_pending", true)
            .putBoolean("cpu_backend_quarantined", false)
            .commit()
        assertTrue(ok)
    }

    @Test
    fun verifyQuarantineFallbackInFreshProcess() {
        val target = validationTarget()
        val fixtures = File(target.filesDir, "validation").apply { mkdirs() }
        val startupDiag = CpuBackendManager.diagnostics.value
        val initDiag = CpuBackendManager.ensureInitialized(target)
        val report = buildString {
            appendLine("startup_effective=${startupDiag.effectiveMode};startup_recovered=${startupDiag.recoveredFromInterruptedProbe}")
            appendLine("init_effective=${initDiag.effectiveMode};init_tier=${initDiag.tier};init_features=${initDiag.features.joinToString(",")}")
            appendLine("recovered=${initDiag.recoveredFromInterruptedProbe};fallback=${initDiag.fallbackReason}")
        }
        File(fixtures, "backend-quarantine.txt").writeText(report)

        assertEquals(CpuBackendMode.COMPATIBILITY, initDiag.effectiveMode)
        assertTrue("Expected quarantine recovery flag", initDiag.recoveredFromInterruptedProbe)
        assertEquals("baseline", initDiag.tier)

        // Reset back to AUTOMATIC for subsequent validation runs.
        CpuBackendManager.saveMode(target, CpuBackendMode.AUTOMATIC)
    }

    @Test
    fun verifyThreadpoolTopologyAndAudioCtxSpeedup() = runBlocking {
        val target = validationTarget()
        val fixtures = File(target.filesDir, "validation")
        val envBefore = checkEnvironment(target)
        val diag = CpuBackendManager.ensureInitialized(target)
        assertEquals("Expected AUTOMATIC backend in clean run: $diag", CpuBackendMode.AUTOMATIC, diag.effectiveMode)
        assertTrue("Expected non-baseline tier on Pixel 8 Pro, got ${diag.tier}", diag.tier != "baseline")

        val topology = WhisperCpuConfig.cpuInfoProvider.getCpuTopology()
        val capacities = WhisperCpuConfig.cpuInfoProvider.getCoreCapacities()
        val fastMask = WhisperCpuConfig.fastCoreMask()
        val adaptiveThreads = WhisperCpuConfig.adaptiveThreadCount()
        assertTrue("Expected non-zero fastCoreMask on Pixel 8 Pro", fastMask != 0L)

        val jfk4s = loadPcm(File(fixtures, "jfk_4s.f32"))
        val jfk11s = loadPcm(File(fixtures, "jfk_11s.f32"))
        val jfk35s = loadPcm(File(fixtures, "jfk_35s.f32"))

        val models = listOfNotNull(
            stageModel(target, fixtures, "small-q5_1.bin", "whisper_small_q5_1")?.let { "whisper_small_q5_1" to it },
            stageModel(target, fixtures, "small-q8_0.bin", "whisper_small")?.let { "whisper_small" to it },
        )
        require(models.isNotEmpty()) { "Stage at least one small model under $fixtures" }

        val sb = StringBuilder()
        sb.appendLine("device=${Build.MODEL};os=${Build.VERSION.RELEASE};fingerprint=${Build.FINGERPRINT}")
        sb.appendLine("backend=$diag")
        sb.appendLine("topology=$topology;capacities=$capacities;fast_mask=0x${fastMask.toString(16)};adaptive_threads=$adaptiveThreads")
        sb.appendLine("env_before=$envBefore")

        for ((modelId, modelFile) in models) {
            val sha = ModelDownloader.sha256(modelFile)
            val loadStartNs = System.nanoTime()
            val ctx = WhisperContext.createContextFromFile(modelFile.absolutePath)
            val loadMs = (System.nanoTime() - loadStartNs) / 1_000_000.0
            try {
                val threads = adaptiveThreads
                val warmupStartNs = System.nanoTime()
                assertTrue("Warmup failed for $modelId", ctx.warmup(threads))
                CpuBackendManager.markWarmupSuccessful(target)
                val warmupMs = (System.nanoTime() - warmupStartNs) / 1_000_000.0

                // Cold first real decode on 4s clip
                val coldOptParams = WhisperParams(
                    language = "en",
                    promptMode = PromptMode.OFF,
                    noContext = true,
                    modelIdHint = modelId,
                    threadCountOverride = threads,
                    noTimestamps = true,
                    temperature = -0.8f,
                    temperatureInc = 1.0f,
                    maxTokens = liveMaxTokensFor(jfk4s.size),
                    suppressNst = true,
                    audioCtx = liveAudioCtxFor(jfk4s.size, modelId),
                )
                val coldStartNs = System.nanoTime()
                val coldText = ctx.transcribeData(jfk4s, coldOptParams)
                val coldMs = (System.nanoTime() - coldStartNs) / 1_000_000.0
                val coldTimings = ctx.getNativeTimings()
                sb.appendLine(
                    String.format(
                        Locale.US,
                        "COLD|model=%s|sha256=%s|threads=%d|load_ms=%.1f|warmup_ms=%.1f|cold_4s_ms=%.1f|encode_ms=%.1f|decode_ms=%.1f|sample_ms=%.1f|text=%s",
                        modelId, sha, threads, loadMs, warmupMs, coldMs, coldTimings.encodeMs, coldTimings.decodeMs, coldTimings.sampleMs, coldText.trim()
                    )
                )
                assertTrue("Cold 4s transcript check failed: $coldText", coldText.contains("fellow", ignoreCase = true) || coldText.contains("americans", ignoreCase = true))

                suspend fun runAlternatingAB(clipName: String, samples: FloatArray, requiredWord: String) {
                    val dynCtx = liveAudioCtxFor(samples.size, modelId)
                    val optParams = WhisperParams(
                        language = "en",
                        promptMode = PromptMode.OFF,
                        noContext = true,
                        modelIdHint = modelId,
                        threadCountOverride = threads,
                        noTimestamps = samples.size <= 30 * 16_000,
                        temperature = -0.8f,
                        temperatureInc = 1.0f,
                        maxTokens = liveMaxTokensFor(samples.size),
                        suppressNst = true,
                        audioCtx = dynCtx,
                    )
                    val baseParams = WhisperParams(
                        language = "en",
                        promptMode = PromptMode.OFF,
                        noContext = true,
                        modelIdHint = modelId,
                        threadCountOverride = threads,
                        noTimestamps = false,
                        temperature = 0.0f,
                        temperatureInc = 0.2f,
                        maxTokens = 0,
                        suppressNst = false,
                        audioCtx = 0,
                    )
                    val optMsList = mutableListOf<Double>()
                    val baseMsList = mutableListOf<Double>()

                    for (round in 1..2) {
                        val order = if (round % 2 == 1) listOf("BASE", "OPT") else listOf("OPT", "BASE")
                        for (kind in order) {
                            checkEnvironment(target)
                            val p = if (kind == "OPT") optParams else baseParams
                            val t0 = System.nanoTime()
                            val out = ctx.transcribeData(samples, p)
                            val wallMs = (System.nanoTime() - t0) / 1_000_000.0
                            val st = ctx.getNativeTimings()
                            if (kind == "OPT") optMsList += wallMs else baseMsList += wallMs
                            sb.appendLine(
                                String.format(
                                    Locale.US,
                                    "AB|model=%s|clip=%s|round=%d|kind=%s|audio_ctx=%d|wall_ms=%.1f|encode_ms=%.1f|decode_ms=%.1f|sample_ms=%.1f|ok=%b|text=%s",
                                    modelId, clipName, round, kind, p.audioCtx, wallMs, st.encodeMs, st.decodeMs, st.sampleMs,
                                    out.contains(requiredWord, ignoreCase = true), out.trim()
                                )
                            )
                            assertTrue("$modelId $clipName $kind missed '$requiredWord': $out", out.contains(requiredWord, ignoreCase = true))
                        }
                    }
                    val optSorted = optMsList.sorted()
                    val baseSorted = baseMsList.sorted()
                    val optMedian = if (optSorted.size % 2 == 0) {
                        (optSorted[optSorted.size / 2 - 1] + optSorted[optSorted.size / 2]) / 2.0
                    } else {
                        optSorted[optSorted.size / 2]
                    }
                    val baseMedian = if (baseSorted.size % 2 == 0) {
                        (baseSorted[baseSorted.size / 2 - 1] + baseSorted[baseSorted.size / 2]) / 2.0
                    } else {
                        baseSorted[baseSorted.size / 2]
                    }
                    sb.appendLine(
                        String.format(
                            Locale.US,
                            "SUMMARY|model=%s|clip=%s|dyn_audio_ctx=%d|opt_median_ms=%.1f|base_median_ms=%.1f|speedup=%.2fx",
                            modelId, clipName, dynCtx, optMedian, baseMedian, baseMedian / optMedian
                        )
                    )
                    assertTrue(
                        "Expected optimized median ($optMedian ms) < baseline ($baseMedian ms) for $modelId $clipName",
                        optMedian < baseMedian
                    )
                }

                runAlternatingAB("jfk_4s", jfk4s, "americans")
                runAlternatingAB("jfk_11s", jfk11s, "country")

                // Verify >30s path (`audioCtx=0`, `noTimestamps=false`)
                checkEnvironment(target)
                val p35 = WhisperParams(
                    language = "en",
                    promptMode = PromptMode.OFF,
                    noContext = true,
                    modelIdHint = modelId,
                    threadCountOverride = threads,
                    noTimestamps = false,
                    temperature = -0.8f,
                    temperatureInc = 1.0f,
                    maxTokens = liveMaxTokensFor(jfk35s.size),
                    suppressNst = true,
                    audioCtx = liveAudioCtxFor(jfk35s.size, modelId),
                )
                assertEquals(0, p35.audioCtx)
                val t0_35 = System.nanoTime()
                val out35 = ctx.transcribeData(jfk35s, p35)
                val wall35 = (System.nanoTime() - t0_35) / 1_000_000.0
                val st35 = ctx.getNativeTimings()
                sb.appendLine(
                    String.format(
                        Locale.US,
                        "LONG35|model=%s|wall_ms=%.1f|encode_ms=%.1f|decode_ms=%.1f|sample_ms=%.1f|ok=%b|text=%s",
                        modelId, wall35, st35.encodeMs, st35.decodeMs, st35.sampleMs,
                        out35.contains("country", ignoreCase = true), out35.trim()
                    )
                )
                assertTrue("35s clip failed accuracy check: $out35", out35.contains("country", ignoreCase = true))
            } finally {
                ctx.release()
            }
            delay(5000)
        }
        sb.appendLine("env_after=${checkEnvironment(target)}")
        File(fixtures, "whisper-optimization-summary.txt").writeText(sb.toString())
    }

    @Test
    fun verifyBilingualCandidateDetectionAndPromptGuard() = runBlocking {
        val target = validationTarget()
        val fixtures = File(target.filesDir, "validation")
        checkEnvironment(target)
        val diag = CpuBackendManager.ensureInitialized(target)
        assertEquals(CpuBackendMode.AUTOMATIC, diag.effectiveMode)

        val modelFile = stageModel(target, fixtures, "small-q5_1.bin", "whisper_small_q5_1")
            ?: stageModel(target, fixtures, "small-q8_0.bin", "whisper_small")
            ?: error("No staged small Whisper model found under $fixtures")
        val modelId = if (modelFile.name.contains("q5_1")) "whisper_small_q5_1" else "whisper_small"
        val threads = WhisperCpuConfig.adaptiveThreadCount()

        val jfk4s = loadPcm(File(fixtures, "jfk_4s.f32"))
        val jfk11s = loadPcm(File(fixtures, "jfk_11s.f32"))
        val esFile = File(fixtures, "speech.f32")
        val esSamples = if (esFile.isFile) loadPcm(esFile) else null

        val ctx = WhisperContext.createContextFromFile(modelFile.absolutePath)
        val sb = StringBuilder()
        sb.appendLine("model=$modelId;backend=${diag.tier};env=${checkEnvironment(target)}")
        try {
            assertTrue(ctx.warmup(threads))
            CpuBackendManager.markWarmupSuccessful(target)

            fun liveParams(
                samples: FloatArray,
                lang: String,
                prompt: String? = null
            ) = WhisperParams(
                language = lang,
                initialPrompt = prompt,
                promptMode = if (prompt != null) PromptMode.CUSTOM else PromptMode.OFF,
                noContext = true,
                modelIdHint = modelId,
                threadCountOverride = threads,
                noTimestamps = samples.size <= 30 * 16_000,
                temperature = -0.8f,
                temperatureInc = 1.0f,
                maxTokens = liveMaxTokensFor(samples.size),
                suppressNst = true,
                audioCtx = liveAudioCtxFor(samples.size, modelId),
            )

            // 1) Bilingual single-step detection ("es,en")
            val tEn0 = System.nanoTime()
            val enOut = ctx.transcribeData(jfk11s, liveParams(jfk11s, "es,en"))
            val enMs = (System.nanoTime() - tEn0) / 1_000_000.0
            val enSt = ctx.getNativeTimings()
            sb.appendLine(String.format(Locale.US, "BILINGUAL_EN|ms=%.1f|encode_ms=%.1f|decode_ms=%.1f|ok=%b|text=%s", enMs, enSt.encodeMs, enSt.decodeMs, enOut.contains("country", ignoreCase = true), enOut.trim()))
            assertTrue("es,en missed English JFK: $enOut", enOut.contains("country", ignoreCase = true))

            if (esSamples != null) {
                val tEs0 = System.nanoTime()
                val esOut = ctx.transcribeData(esSamples, liveParams(esSamples, "es,en"))
                val esMs = (System.nanoTime() - tEs0) / 1_000_000.0
                val esSt = ctx.getNativeTimings()
                // Privacy: never write or log the Spanish transcript text.
                sb.appendLine(String.format(Locale.US, "BILINGUAL_ES|ms=%.1f|encode_ms=%.1f|decode_ms=%.1f|non_blank=%b|char_len=%d", esMs, esSt.encodeMs, esSt.decodeMs, esOut.isNotBlank(), esOut.length))
                assertTrue("es,en returned blank for Spanish fixture", esOut.isNotBlank())
            }

            // 2) Prompt guard verification (#28): normal prompted decode + adversarial repeated prompt
            val tNorm0 = System.nanoTime()
            val normOut = ctx.transcribeData(
                jfk11s,
                liveParams(
                    jfk11s,
                    "en",
                    "Hola, ¿cómo estás? Voy a dictar con correcta ortografía y puntuación."
                )
            )
            val normMs = (System.nanoTime() - tNorm0) / 1_000_000.0
            sb.appendLine(String.format(Locale.US, "PROMPT_NORMAL|ms=%.1f|ok=%b|text=%s", normMs, normOut.contains("country", ignoreCase = true), normOut.trim()))
            assertTrue("Normal prompted JFK failed: $normOut", normOut.contains("country", ignoreCase = true))

            val tEcho0 = System.nanoTime()
            val echoOut = ctx.transcribeData(
                jfk4s,
                liveParams(
                    jfk4s,
                    "en",
                    "And so my fellow Americans ask not what your country can do for you"
                )
            )
            val echoMs = (System.nanoTime() - tEcho0) / 1_000_000.0
            sb.appendLine(String.format(Locale.US, "PROMPT_CUSTOM_SHORT|ms=%.1f|non_blank=%b|text=%s", echoMs, echoOut.isNotBlank(), echoOut.trim()))
            assertTrue("Prompted 4s output was blank", echoOut.isNotBlank())
            assertFalse("Prompted 4s output should not explode in length", echoOut.length > 200)
        } finally {
            ctx.release()
        }
        File(fixtures, "bilingual-and-prompt-guard.txt").writeText(sb.toString())
    }
}
