package dev.sebastian.vozlocal.data.repository

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import dev.sebastian.vozlocal.R
import dev.sebastian.vozlocal.moonshine.MoonshineModels
import dev.sebastian.vozlocal.moonshine.MoonshineModelDownloader
import dev.sebastian.vozlocal.asr.MoonshineEngine
import dev.sebastian.vozlocal.asr.MoonshineBusyException
import dev.sebastian.vozlocal.asr.FastConformerEngine
import dev.sebastian.vozlocal.fastconformer.FastConformerModels
import dev.sebastian.vozlocal.fastconformer.FastConformerModelDownloader
import dev.sebastian.vozlocal.performance.StopToTextTrace
import dev.sebastian.vozlocal.audio.AudioDecoder
import dev.sebastian.vozlocal.audio.AudioSilenceTrimmer
import dev.sebastian.vozlocal.audio.VadMode
import dev.sebastian.vozlocal.audio.VadPolicy
import dev.sebastian.vozlocal.data.local.AppDatabase
import dev.sebastian.vozlocal.data.model.DictationModel
import dev.sebastian.vozlocal.data.model.DictationStat
import dev.sebastian.vozlocal.data.model.DictionaryWord
import dev.sebastian.vozlocal.data.model.TranscriptionHistory
import dev.sebastian.vozlocal.polish.TextPolishEngine
import dev.sebastian.vozlocal.polish.TextPolishEngine.CleanupMode
import dev.sebastian.vozlocal.whisper.PromptMode
import dev.sebastian.vozlocal.whisper.WhisperEngine
import dev.sebastian.vozlocal.whisper.WhisperParams
import dev.sebastian.vozlocal.whisper.CpuBackendManager
import dev.sebastian.vozlocal.whisper.CpuBackendMode
import dev.sebastian.vozlocal.whisper.forLiveAudio
import dev.sebastian.vozlocal.whisper.forIndependentRequest
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

import androidx.annotation.StringRes
import androidx.core.content.edit
import androidx.room.withTransaction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "DictationRepository"

enum class VadDownloadStatus {
    READY,
    DOWNLOADING,
    ERROR,
    NOT_DOWNLOADED
}

/** A launchable app that can be excluded from the floating accessibility overlay. */
data class SensitiveApp(
    val packageName: String,
    val label: String,
)

internal data class DictionaryReplacement(
    val pattern: Regex,
    val replacement: String,
    val order: Int,
)

internal data class DictionaryReplacementSnapshot(
    val replacements: List<DictionaryReplacement>,
) {
    companion object {
        val EMPTY = DictionaryReplacementSnapshot(emptyList())
    }
}

private data class DictionaryMatch(
    val start: Int,
    val endExclusive: Int,
    val replacement: String,
    val order: Int,
)

internal object DictionaryReplacementProcessor {
    /**
     * Dictionary replacement is deliberately non-cascading: every match is found in
     * the original text, so a canonical value cannot become input for another entry.
     * When entries overlap, the longest match wins; equal-length matches use the
     * deterministic dictionary order (canonical word, then database id).
     */
    fun buildSnapshot(words: List<DictionaryWord>): DictionaryReplacementSnapshot {
        val replacements = buildList {
            var order = 0
            words.sortedWith(
                compareBy<DictionaryWord>({ it.word.lowercase(Locale.ROOT) }, { it.word }, { it.id })
            ).forEach { dictionaryWord ->
                fun addPattern(source: String) {
                    add(
                        DictionaryReplacement(
                            pattern = Regex("\\b${Regex.escape(source)}\\b", RegexOption.IGNORE_CASE),
                            replacement = dictionaryWord.word,
                            order = order++
                        )
                    )
                }

                dictionaryWord.replacement
                    .split(",")
                    .map(String::trim)
                    .filter(String::isNotEmpty)
                    .forEach(::addPattern)
                addPattern(dictionaryWord.word)
            }
        }
        return DictionaryReplacementSnapshot(replacements)
    }

    fun replace(text: String, snapshot: DictionaryReplacementSnapshot): String {
        val matches = snapshot.replacements.flatMap { replacement ->
            replacement.pattern.findAll(text).map { match ->
                DictionaryMatch(
                    start = match.range.first,
                    endExclusive = match.range.last + 1,
                    replacement = replacement.replacement,
                    order = replacement.order
                )
            }.toList()
        }.sortedWith(
            compareBy<DictionaryMatch> { it.start }
                .thenByDescending { it.endExclusive - it.start }
                .thenBy { it.order }
        )

        if (matches.isEmpty()) return text

        val output = StringBuilder(text.length)
        var consumedUntil = 0
        for (match in matches) {
            if (match.start < consumedUntil) continue
            output.append(text, consumedUntil, match.start)
            output.append(match.replacement)
            consumedUntil = match.endExclusive
        }
        output.append(text, consumedUntil, text.length)
        return output.toString()
    }
}

class DictationRepository(
    private val context: Context,
    val whisperEngine: WhisperEngine = WhisperEngine(context),
    val modelDownloader: ModelDownloader = ModelDownloader(context),
    val audioDecoder: AudioDecoder = AudioDecoder(context),
    val textPolishEngine: TextPolishEngine = TextPolishEngine(),
    private val moonshineEngine: MoonshineEngine = MoonshineEngine(context),
    private val fastConformerEngine: FastConformerEngine = FastConformerEngine(context),
) {
    private val database = AppDatabase.getDatabase(context)
    private val modelDao = database.modelDao()
    private val historyDao = database.historyDao()
    private val dictionaryDao = database.dictionaryDao()
    private val statsDao = database.statsDao()

    // Catalog seeding, selection and each model's file lifecycle have explicit
    // ownership. This prevents startup races and stale Room entity snapshots.
    private val modelCatalogMutex = Mutex()
    private val modelCatalogReady = CompletableDeferred<Unit>()
    private val modelOperationLocks = ConcurrentHashMap<String, Mutex>()
    private val engineOperationMutex = Mutex()
    private val moonshineDownloader = MoonshineModelDownloader(context)
    private val fastConformerDownloader = FastConformerModelDownloader(context)

    private fun downloaded(modelId: String): Boolean = when {
        MoonshineModels.isMoonshine(modelId) -> MoonshineModels.isDownloaded(context, modelId)
        FastConformerModels.isFastConformer(modelId) -> fastConformerDownloader.verifiedDirectory(modelId) != null
        else -> ModelUrls.isModelDownloaded(context, modelId)
    }

    /** Experimental models require explicit selection and Spanish input. */
    fun liveModelError(modelId: String, sampleCount: Int = 0): String? = when {
        MoonshineModels.isMoonshine(modelId) && getLanguage() != "es" -> context.getString(R.string.moonshine_language_error)
        FastConformerModels.isFastConformer(modelId) && getLanguage() != "es" -> context.getString(R.string.fastconformer_language_error)
        MoonshineModels.isMoonshine(modelId) && moonshineEngine.isBusy() -> context.getString(R.string.moonshine_busy_error)
        FastConformerModels.isFastConformer(modelId) && fastConformerEngine.isBusy() -> context.getString(R.string.fastconformer_busy_error)
        else -> null
    }

    fun inferenceRunningLabel(): String = context.getString(R.string.inference_running_generic)

    private fun modelOperationLock(modelId: String): Mutex =
        modelOperationLocks.computeIfAbsent(modelId) { Mutex() }

    // Preload deduplication state
    private val noArgPreloadMutex = Mutex()
    private var inFlightNoArgPreload: CompletableDeferred<Unit>? = null

    private val selectedPreloadMutex = Mutex()
    private var inFlightSelectedPreload: CompletableDeferred<Boolean>? = null

    private val modelPreloadMutex = Mutex()
    private val inFlightModelPreloads = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    private val prefs = context.getSharedPreferences("vozlocal_prefs", Context.MODE_PRIVATE)

    val qwenEngine: TextPolishEngine get() = textPolishEngine

    /**
     * The complete dictionary replacement state is published in one atomic operation.
     * A transcription always uses exactly one immutable snapshot, even while the user
     * edits the dictionary on another coroutine.
     */
    private val dictionaryReplacementSnapshot = AtomicReference(DictionaryReplacementSnapshot.EMPTY)

    // Silero VAD model state: populated from disk or by an explicit user download.
    private val _vadModelReady = MutableStateFlow(false)
    val isVadModelReady: StateFlow<Boolean> = _vadModelReady.asStateFlow()

    private val _vadModelPath = MutableStateFlow<String?>(null)
    val vadModelPath: StateFlow<String?> = _vadModelPath.asStateFlow()

    private val _vadDownloadProgress = MutableStateFlow(0f)
    val vadDownloadProgress: StateFlow<Float> = _vadDownloadProgress.asStateFlow()

    private val _vadDownloadStatus = MutableStateFlow(VadDownloadStatus.NOT_DOWNLOADED)
    val vadDownloadStatus: StateFlow<VadDownloadStatus> = _vadDownloadStatus.asStateFlow()

    private val _vadStatusLabel = MutableStateFlow(context.getString(R.string.vad_status_not_downloaded))
    val vadStatusLabel: StateFlow<String> = _vadStatusLabel.asStateFlow()

    private val _vadStatusMessage = MutableStateFlow(context.getString(R.string.vad_message_not_downloaded))
    val vadStatusMessage: StateFlow<String> = _vadStatusMessage.asStateFlow()

    private val _vadModelSizeBytes = MutableStateFlow<Long?>(null)
    val vadModelSizeBytes: StateFlow<Long?> = _vadModelSizeBytes.asStateFlow()

    // True only while an ASR model is actually loaded in a native engine.
    private val _modelLoaded = MutableStateFlow(false)
    val modelLoaded: StateFlow<Boolean> = _modelLoaded.asStateFlow()

    private val activeModelLoads = AtomicInteger(0)
    private val _isModelLoading = MutableStateFlow(false)
    val isModelLoading: StateFlow<Boolean> = _isModelLoading.asStateFlow()

    private val _loadedModelId = MutableStateFlow<String?>(null)
    val loadedModelId: StateFlow<String?> = _loadedModelId.asStateFlow()

    private val _modelLoadError = MutableStateFlow<String?>(null)
    val modelLoadError: StateFlow<String?> = _modelLoadError.asStateFlow()

    fun getString(@StringRes resId: Int, vararg formatArgs: Any): String =
        context.getString(resId, *formatArgs)

    private fun setLoadedModel(modelId: String?) {
        _loadedModelId.value = modelId
        _modelLoaded.value = modelId != null
    }

    val allModels: Flow<List<DictationModel>> = modelDao.getAllModels().map { list ->
        list.sortedBy { model -> when (model.id) {
            "whisper_base" -> 1
            "whisper_tiny" -> 2
            "whisper_base_en" -> 3
            "whisper_small" -> 4
            "whisper_small_q5_1" -> 5
            "whisper_large_v3_turbo" -> 6
            "whisper_medium" -> 7
            "moonshine_tiny_es" -> 8
            "moonshine_small_es" -> 9
            FastConformerModels.ID -> 10
            else -> 11
        } }
    }
    val allHistory: Flow<List<TranscriptionHistory>> = historyDao.getAllHistory()
    val historyCount: Flow<Int> = historyDao.getHistoryCount()
    val allWords: Flow<List<DictionaryWord>> = dictionaryDao.getAllWords()
    val allStats: Flow<List<DictationStat>> = statsDao.getAllStats()

    fun pagedHistory(limit: Int = 200): Flow<List<TranscriptionHistory>> =
        historyDao.getHistoryPaged(limit)

    fun getHistoryLimit(): Int {
        return prefs.getInt("history_limit", -1)
    }

    fun saveHistoryLimit(limit: Int) {
        prefs.edit { putInt("history_limit", limit) }
    }

    fun getSaveHistory(): Boolean {
        return prefs.getBoolean("save_history", true)
    }

    fun saveSaveHistory(value: Boolean) {
        prefs.edit { putBoolean("save_history", value) }
    }

    fun getDeniedPackages(): Set<String> =
        prefs.getStringSet("denied_accessibility_packages", emptySet())?.toSet() ?: emptySet()

    fun saveDeniedPackages(packages: Set<String>) {
        prefs.edit { putStringSet("denied_accessibility_packages", packages.toSet()) }
    }

    @Suppress("DEPRECATION")
    fun getLaunchableApps(): List<SensitiveApp> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return context.packageManager.queryIntentActivities(intent, 0)
            .asSequence()
            .map { resolveInfo ->
                SensitiveApp(
                    packageName = resolveInfo.activityInfo.packageName,
                    label = resolveInfo.loadLabel(context.packageManager).toString()
                )
            }
            .filter { it.packageName != context.packageName }
            .distinctBy { it.packageName }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })
            .toList()
    }

    // Language preference — "es" by default, avoids expensive auto-detection (~200-500ms)
    fun getLanguage(): String {
        return prefs.getString("whisper_language", "es") ?: "es"
    }

    fun saveLanguage(language: String) {
        prefs.edit { putString("whisper_language", language) }
    }

    fun getCpuBackendMode(): CpuBackendMode = CpuBackendManager.getSavedMode(context)

    fun saveCpuBackendMode(mode: CpuBackendMode) {
        CpuBackendManager.saveMode(context, mode)
    }

    fun getUseAiPolisher(): Boolean {
        return prefs.getBoolean("use_ai_polisher", false)
    }

    fun saveUseAiPolisher(value: Boolean) {
        prefs.edit { putBoolean("use_ai_polisher", value) }
    }

    fun getCleanupMode(): CleanupMode {
        val raw = prefs.getString("cleanup_mode", CleanupMode.BALANCED.name) ?: CleanupMode.BALANCED.name
        return CleanupMode.values().firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: CleanupMode.BALANCED
    }

    fun saveCleanupMode(value: CleanupMode) {
        prefs.edit { putString("cleanup_mode", value.name) }
    }

    fun getSmartPunctuation(): Boolean {
        return prefs.getBoolean("smart_punctuation", true)
    }

    fun saveSmartPunctuation(value: Boolean) {
        prefs.edit { putBoolean("smart_punctuation", value) }
    }

    fun getAutoCapitalization(): Boolean {
        return prefs.getBoolean("auto_capitalization", true)
    }

    fun saveAutoCapitalization(value: Boolean) {
        prefs.edit { putBoolean("auto_capitalization", value) }
    }

    fun getApplyDictionary(): Boolean {
        return prefs.getBoolean("apply_dictionary", true)
    }

    fun saveApplyDictionary(value: Boolean) {
        prefs.edit { putBoolean("apply_dictionary", value) }
    }

    fun getThemeMode(): String {
        return prefs.getString("theme_mode", "dark") ?: "dark"
    }

    fun saveThemeMode(value: String) {
        prefs.edit { putString("theme_mode", value) }
    }

    fun getNoSpeechThold(): Float {
        return prefs.getFloat("no_speech_thold", 0.6f)
    }

    fun saveNoSpeechThold(value: Float) {
        prefs.edit { putFloat("no_speech_thold", value) }
    }

    fun getLogprobThold(): Float {
        return prefs.getFloat("logprob_thold", -1.0f)
    }

    fun saveLogprobThold(value: Float) {
        prefs.edit { putFloat("logprob_thold", value) }
    }

    fun getEntropyThold(): Float {
        return prefs.getFloat("entropy_thold", 2.4f)
    }

    fun saveEntropyThold(value: Float) {
        prefs.edit { putFloat("entropy_thold", value) }
    }

    fun getInitialPrompt(): String? {
        val value = prefs.getString("initial_prompt", null) ?: return null
        return value.ifBlank { null }
    }

    fun saveInitialPrompt(value: String?) {
        prefs.edit { putString("initial_prompt", value?.ifBlank { null }) }
    }

    fun getPromptMode(): PromptMode {
        val raw = prefs.getString("prompt_mode", PromptMode.AUTOMATIC.name) ?: PromptMode.AUTOMATIC.name
        return try {
            PromptMode.valueOf(raw)
        } catch (_: IllegalArgumentException) {
            PromptMode.AUTOMATIC
        }
    }

    fun savePromptMode(mode: PromptMode) {
        prefs.edit { putString("prompt_mode", mode.name) }
    }

    fun getVadMode(): VadMode = VadMode.parse(
        value = prefs.getString("vad_mode", null),
        legacyUseVad = prefs.getBoolean("use_vad", true)
    )

    fun saveVadMode(mode: VadMode) {
        prefs.edit {
            putString("vad_mode", mode.name)
            putBoolean("use_vad", mode != VadMode.OFF)
        }
    }

    fun getUseVad(): Boolean = getVadMode() != VadMode.OFF

    fun saveUseVad(value: Boolean) {
        saveVadMode(if (value) VadMode.AUTO else VadMode.OFF)
    }

    fun getSpokenPunctuationCommands(): Boolean = prefs.getBoolean("spoken_punctuation_commands", false)

    fun saveSpokenPunctuationCommands(value: Boolean) {
        prefs.edit { putBoolean("spoken_punctuation_commands", value) }
    }

    suspend fun shutdown() {
        engineOperationMutex.withLock {
            fastConformerEngine.release()
            moonshineEngine.release()
            whisperEngine.release()
        }
        setLoadedModel(null)
    }

    fun setModelLoaded(value: Boolean) {
        if (!value) setLoadedModel(null) else _modelLoaded.value = true
    }

    /**
     * Downloads the Silero VAD model if not already present and publishes its
     * absolute path + readiness. The VAD model is small (~2 MB), so this is
     * initiated explicitly from the UI and never automatically at app startup.
     */
    suspend fun ensureVadModel() {
        _vadDownloadStatus.value = VadDownloadStatus.DOWNLOADING
        _vadStatusLabel.value = context.getString(R.string.vad_status_downloading)
        _vadStatusMessage.value = context.getString(R.string.vad_message_downloading)
        _vadDownloadProgress.value = 0.01f
        val path = modelDownloader.downloadVadModel(
            onProgress = { progress -> _vadDownloadProgress.value = progress.coerceIn(0f, 1f) },
            onContentLength = { bytes -> _vadModelSizeBytes.value = bytes }
        )
        if (path != null) {
            _vadModelPath.value = path
            _vadModelReady.value = true
            _vadDownloadProgress.value = 1f
            _vadDownloadStatus.value = VadDownloadStatus.READY
            _vadStatusLabel.value = context.getString(R.string.vad_status_ready)
            _vadStatusMessage.value = context.getString(R.string.vad_message_ready)
            _vadModelSizeBytes.value = modelDownloader.vadModelFile().length().takeIf { it > 0L } ?: _vadModelSizeBytes.value
        } else {
            _vadModelReady.value = false
            _vadModelPath.value = null
            _vadDownloadProgress.value = 0f
            _vadDownloadStatus.value = VadDownloadStatus.ERROR
            _vadStatusLabel.value = context.getString(R.string.vad_status_failed)
            _vadStatusMessage.value = context.getString(R.string.vad_message_failed)
        }
    }

    suspend fun deleteVadModel() = withContext(Dispatchers.IO) {
        modelDownloader.deleteVadModel()
        _vadModelReady.value = false
        _vadModelPath.value = null
        _vadDownloadProgress.value = 0f
        _vadDownloadStatus.value = VadDownloadStatus.NOT_DOWNLOADED
        _vadStatusLabel.value = context.getString(R.string.vad_status_not_downloaded)
        _vadStatusMessage.value = context.getString(R.string.vad_message_not_downloaded)
        _vadModelSizeBytes.value = ModelUrls.minimumValidBytes("silero_vad")
    }

    /**
     * Waits until the model table has a selected model (initializeModels seeds it)
     * and preloads it into the engine so the first dictation has zero load latency.
     * Concurrent calls are deduplicated so only one startup preload executes.
     */
    suspend fun preloadModel() = withContext(Dispatchers.IO) {
        val deferredToWait: CompletableDeferred<Unit>?
        val myDeferred: CompletableDeferred<Unit>?
        noArgPreloadMutex.withLock {
            val existing = inFlightNoArgPreload
            if (existing != null && !existing.isCompleted) {
                deferredToWait = existing
                myDeferred = null
            } else {
                val created = CompletableDeferred<Unit>()
                inFlightNoArgPreload = created
                deferredToWait = null
                myDeferred = created
            }
        }

        if (deferredToWait != null) {
            deferredToWait.await()
            return@withContext
        }

        try {
            ensureModelCatalogInitialized()
            val models = modelDao.getModelsList()
            val candidates = models.filter { it.isDownloaded && it.isSelected } +
                models.filter { it.isDownloaded && !it.isSelected && FastConformerModels.isWhisperModel(it.id) }
            val loaded = candidates.firstOrNull { preloadModel(it.id) }
            val ok = loaded != null
            Log.i(TAG, "Preload of selected downloaded model '${loaded?.id}' -> loaded=$ok")
            if (loaded != null) setLoadedModel(loaded.id) else setLoadedModel(null)
            myDeferred?.complete(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Error preloading model", e)
            setLoadedModel(null)
            _modelLoadError.value = e.message
            myDeferred?.completeExceptionally(e)
        } finally {
            noArgPreloadMutex.withLock {
                if (inFlightNoArgPreload === myDeferred) {
                    inFlightNoArgPreload = null
                }
            }
        }
    }

    suspend fun preloadModel(modelId: String): Boolean = withContext(Dispatchers.IO) {
        // First experimental release loads Moonshine on demand, never on field focus.
        if (MoonshineModels.isMoonshine(modelId) || FastConformerModels.isFastConformer(modelId)) {
            ensureModelCatalogInitialized()
            return@withContext modelDao.getModelsList().any { it.id == modelId && it.isDownloaded }
        }
        val deferredToWait: CompletableDeferred<Boolean>?
        val myDeferred: CompletableDeferred<Boolean>?
        modelPreloadMutex.withLock {
            val existing = inFlightModelPreloads[modelId]
            if (existing != null && !existing.isCompleted) {
                deferredToWait = existing
                myDeferred = null
            } else {
                val created = CompletableDeferred<Boolean>()
                inFlightModelPreloads[modelId] = created
                deferredToWait = null
                myDeferred = created
            }
        }

        if (deferredToWait != null) {
            return@withContext deferredToWait.await()
        }

        _isModelLoading.value = activeModelLoads.incrementAndGet() > 0
        _modelLoadError.value = null
        try {
            val ok = modelOperationLock(modelId).withLock {
                // Do not create a native context from a path until this exact file
                // identity has passed validation and the pinned digest check.
                val verified = modelDownloader.verifiedModelFile(modelId)
                if (verified == null) {
                    Log.w(TAG, "Refusing to load unverified model $modelId")
                    false
                } else {
                    engineOperationMutex.withLock {
                        fastConformerEngine.release()
                        moonshineEngine.release()
                        whisperEngine.loadModel(verified.modelId)
                    }
                }
            }
            if (ok) {
                setLoadedModel(modelId)
            } else if (_loadedModelId.value == modelId) {
                setLoadedModel(null)
            }
            myDeferred?.complete(ok)
            ok
        } catch (e: Throwable) {
            _modelLoadError.value = e.message
            if (_loadedModelId.value == modelId) setLoadedModel(null)
            myDeferred?.completeExceptionally(e)
            throw e
        } finally {
            _isModelLoading.value = activeModelLoads.decrementAndGet() > 0
            modelPreloadMutex.withLock {
                if (inFlightModelPreloads[modelId] === myDeferred) {
                    inFlightModelPreloads.remove(modelId)
                }
            }
        }
    }

    fun updateModelLoadedState(loaded: Boolean) {
        if (!loaded) setLoadedModel(null) else _modelLoaded.value = true
    }

    fun isMoonshineBusy(): Boolean = moonshineEngine.isBusy()
    fun isFastConformerBusy(): Boolean = fastConformerEngine.isBusy()

    /** Release either resident engine under the same lock used by transcription. */
    suspend fun releaseIdleEnginesForMemoryPressure(): Boolean = engineOperationMutex.withLock {
        val fastConformerReleased = fastConformerEngine.releaseIfIdle()
        val moonshineReleased = moonshineEngine.releaseIfIdle()
        val whisperReleased = whisperEngine.releaseIfIdle()
        if (fastConformerReleased || moonshineReleased || whisperReleased) setLoadedModel(null)
        fastConformerReleased && moonshineReleased && whisperReleased
    }

    suspend fun preloadSelectedDownloadedModel(): Boolean = withContext(Dispatchers.IO) {
        val deferredToWait: CompletableDeferred<Boolean>?
        val myDeferred: CompletableDeferred<Boolean>?
        selectedPreloadMutex.withLock {
            val existing = inFlightSelectedPreload
            if (existing != null && !existing.isCompleted) {
                deferredToWait = existing
                myDeferred = null
            } else {
                val created = CompletableDeferred<Boolean>()
                inFlightSelectedPreload = created
                deferredToWait = null
                myDeferred = created
            }
        }

        if (deferredToWait != null) {
            return@withContext deferredToWait.await()
        }

        try {
            ensureModelCatalogInitialized()
            val models = modelDao.getModelsList()
            val selected = models.find { it.isSelected && it.isDownloaded }
                ?: models.firstOrNull { it.isDownloaded && FastConformerModels.isWhisperModel(it.id) }
            val result = selected?.let { preloadModel(it.id) } ?: false
            myDeferred?.complete(result)
            result
        } catch (e: Throwable) {
            myDeferred?.completeExceptionally(e)
            throw e
        } finally {
            selectedPreloadMutex.withLock {
                if (inFlightSelectedPreload === myDeferred) {
                    inFlightSelectedPreload = null
                }
            }
        }
    }

    suspend fun getAllHistoryForExport(): List<TranscriptionHistory> = withContext(Dispatchers.IO) {
        historyDao.getAllHistoryList()
    }

    suspend fun pruneHistory(limit: Int) = withContext(Dispatchers.IO) {
        if (limit > 0) {
            historyDao.pruneHistoryToLimit(limit)
        }
    }

    init {
        // If the VAD model is already on disk (e.g. from a previous run), publish it now.
        val vadFile = modelDownloader.vadModelFile()
        _vadModelSizeBytes.value = vadFile.length().takeIf { it > 0L } ?: ModelUrls.minimumValidBytes("silero_vad")
        if (ModelUrls.isVerifiedDownloadedFile(vadFile, "silero_vad")) {
            _vadModelPath.value = vadFile.absolutePath
            _vadModelReady.value = true
            _vadDownloadProgress.value = 1f
            _vadDownloadStatus.value = VadDownloadStatus.READY
            _vadStatusLabel.value = context.getString(R.string.vad_status_ready)
            _vadStatusMessage.value = context.getString(R.string.vad_message_ready)
        }

        // Model seeding/sync is owned by VozLocalApp.applicationScope so startup
        // does not duplicate database work from both the repository and app.
    }

    /**
     * Seeds the model table on first launch and reconciles the metadata + download
     * state on every launch. Suspends on Dispatchers.IO via the caller; safe to
     * invoke from a long-lived application scope.
     */
    suspend fun initializeModels() = withContext(Dispatchers.IO) {
        modelCatalogMutex.withLock {
            if (modelCatalogReady.isCompleted) return@withLock
            try {
            val defaultModels = listOf(
                DictationModel(
                    id = "whisper_base",
                    name = "Whisper Base q8_0",
                    sizeMb = 78f,  // q8_0 quantized
                    accuracySpanish = 0,
                    accuracyEnglish = 0,
                    speedMultiplier = 0f,
                    isDownloaded = ModelUrls.isModelDownloaded(context, "whisper_base"),
                    isSelected = true
                ),
                DictationModel(
                    id = "whisper_tiny",
                    name = "Whisper Tiny q8_0",
                    sizeMb = 42f,  // q8_0 quantized
                    accuracySpanish = 0,
                    accuracyEnglish = 0,
                    speedMultiplier = 0f,
                    isDownloaded = ModelUrls.isModelDownloaded(context, "whisper_tiny"),
                    isSelected = false
                ),
                DictationModel(
                    id = "whisper_base_en",
                    name = "Whisper Base English q8_0",
                    sizeMb = 78f,  // q8_0 quantized
                    accuracySpanish = 0,
                    accuracyEnglish = 0,
                    speedMultiplier = 0f,
                    isDownloaded = ModelUrls.isModelDownloaded(context, "whisper_base_en"),
                    isSelected = false
                ),
                DictationModel(
                    id = "whisper_small",
                    name = "Whisper Small q8_0",
                    sizeMb = 252f,  // q8_0 quantized
                    accuracySpanish = 0,
                    accuracyEnglish = 0,
                    speedMultiplier = 0f,
                    isDownloaded = ModelUrls.isModelDownloaded(context, "whisper_small"),
                    isSelected = false
                ),
                DictationModel(
                    id = "whisper_small_q5_1",
                    name = "Whisper Small q5_1",
                    sizeMb = 175f,  // q5_1 quantized
                    accuracySpanish = 0,
                    accuracyEnglish = 0,
                    speedMultiplier = 0f,
                    isDownloaded = ModelUrls.isModelDownloaded(context, "whisper_small_q5_1"),
                    isSelected = false
                ),
                DictationModel(
                    id = "whisper_large_v3_turbo",
                    name = "Whisper Large v3 Turbo q5_0",
                    sizeMb = 547f,  // q5_0 mobile optimized
                    accuracySpanish = 0,
                    accuracyEnglish = 0,
                    speedMultiplier = 0f,
                    isDownloaded = ModelUrls.isModelDownloaded(context, "whisper_large_v3_turbo"),
                    isSelected = false
                ),
                DictationModel(
                    id = "whisper_medium",
                    name = "Whisper Medium q8_0",
                    sizeMb = 823f,  // q8_0 quantized
                    accuracySpanish = 0,
                    accuracyEnglish = 0,
                    speedMultiplier = 0f,
                    isDownloaded = ModelUrls.isModelDownloaded(context, "whisper_medium"),
                    isSelected = false
                )
            ) + listOf(
                DictationModel(id = "moonshine_tiny_es", name = "Moonshine Tiny Spanish (Experimental)",
                    sizeMb = 32.3f, accuracySpanish = 0, accuracyEnglish = 0, speedMultiplier = 0f,
                    isDownloaded = downloaded("moonshine_tiny_es"), isSelected = false),
                DictationModel(id = "moonshine_small_es", name = "Moonshine Small Spanish (Experimental)",
                    sizeMb = 121.8f, accuracySpanish = 0, accuracyEnglish = 0, speedMultiplier = 0f,
                    isDownloaded = downloaded("moonshine_small_es"), isSelected = false),
                DictationModel(id = FastConformerModels.ID, name = "FastConformer Spanish (Experimental)",
                    sizeMb = FastConformerModels.spec.sizeBytes / 1_000_000f,
                    accuracySpanish = 0, accuracyEnglish = 0, speedMultiplier = 0f,
                    isDownloaded = downloaded(FastConformerModels.ID), isSelected = false)
            )

            val current = allModels.first()
            if (current.isEmpty()) {
                modelDao.insertModels(defaultModels)
            } else {
                // Prune any deprecated placeholder models (e.g. whisper_es_optimized) from SQLite
                val validIds = defaultModels.map { it.id }
                modelDao.pruneStaleModels(validIds)

                // Insert any newly added default models (e.g. whisper_large_v3_turbo, qwen2.5_0.5b)
                val currentIds = current.map { it.id }.toSet()
                val missingModels = defaultModels.filter { it.id !in currentIds }
                if (missingModels.isNotEmpty()) {
                    modelDao.insertModels(missingModels)
                }

                // Update metadata and download status for existing models in database
                val updatedList = allModels.first()
                for (model in updatedList) {
                    val downloaded = downloaded(model.id)
                    val defaultModel = defaultModels.find { it.id == model.id }
                    val targetSize = defaultModel?.sizeMb ?: model.sizeMb
                    val targetName = defaultModel?.name ?: model.name
                    val targetSpeed = defaultModel?.speedMultiplier ?: model.speedMultiplier
                    val targetSpanishAccuracy = defaultModel?.accuracySpanish ?: model.accuracySpanish
                    val targetEnglishAccuracy = defaultModel?.accuracyEnglish ?: model.accuracyEnglish

                    if (model.isDownloaded != downloaded || model.isDownloading || model.sizeMb != targetSize ||
                        model.name != targetName || model.speedMultiplier != targetSpeed ||
                        model.accuracySpanish != targetSpanishAccuracy || model.accuracyEnglish != targetEnglishAccuracy
                    ) {
                        modelDao.updateModel(model.copy(
                            name = targetName,
                            sizeMb = targetSize,
                            accuracySpanish = targetSpanishAccuracy,
                            accuracyEnglish = targetEnglishAccuracy,
                            speedMultiplier = targetSpeed,
                            isDownloaded = downloaded,
                            isDownloading = false,
                            downloadProgress = if (downloaded) 1.0f else 0.0f
                        ))
                    }
                }

                // Ensure a downloaded model is selected if one is available and current selection is not downloaded
                val finalList = allModels.first()
                val activeSelected = finalList.find { it.isSelected }
                if (activeSelected == null || !activeSelected.isDownloaded) {
                    finalList.find { it.isDownloaded && FastConformerModels.isWhisperModel(it.id) }?.let { modelDao.selectModel(it.id) }
                }
            }
            } catch (e: Exception) {
                Log.e(TAG, "Error initializing default models", e)
            } finally {
                refreshDictionarySnapshot()
                modelCatalogReady.complete(Unit)
            }
        }
    }

    suspend fun ensureModelCatalogInitialized() {
        if (!modelCatalogReady.isCompleted) initializeModels()
        modelCatalogReady.await()
    }

    // Models Operations
    suspend fun selectModel(modelId: String) = withContext(Dispatchers.IO) {
        ensureModelCatalogInitialized()
        val selected = modelOperationLock(modelId).withLock {
            engineOperationMutex.withLock {
                val currentModels = modelDao.getModelsList()
                val model = currentModels.find { it.id == modelId && it.isDownloaded }
                if (model == null) false else {
                    val previousId = currentModels.firstOrNull { it.isSelected }?.id
                    if (previousId != modelId) {
                        // Model selection drains all inactive native runtimes before
                        // publishing the new selection; retain no pair of large models.
                        fastConformerEngine.release()
                        moonshineEngine.release()
                        // Preserve established Whisper→Whisper selection behavior: that engine
                        // drains/changes its context after selection publishes. A switch to either
                        // experimental runtime still drains the Whisper context here.
                        if (!FastConformerModels.isWhisperModel(modelId)) whisperEngine.release()
                        setLoadedModel(null)
                    }
                    database.withTransaction {
                        val stillAvailable = modelDao.getModelsList().any { it.id == modelId && it.isDownloaded }
                        if (!stillAvailable) false else {
                            modelDao.selectModel(modelId)
                            true
                        }
                    }
                }
            }
        }
        if (selected) preloadModel(modelId)
    }

    @Suppress("unused")
    suspend fun updateModel(model: DictationModel) = withContext(Dispatchers.IO) {
        modelDao.updateModel(model)
    }

    fun startModelDownload(
        modelId: String,
        scope: CoroutineScope,
        replaceExisting: Boolean = false,
        onCompleted: (Boolean) -> Unit = {},
        onCancelled: () -> Unit = {},
        onProgress: (Float) -> Unit = {}
    ): Job = scope.launch(Dispatchers.IO) {
        var shouldPreload = false
        modelOperationLock(modelId).withLock {
            try {
                ensureModelCatalogInitialized()
                val model = modelDao.getModelsList().find { it.id == modelId } ?: run {
                    onCompleted(false)
                    return@withLock
                }
                if (model.isDownloading || (model.isDownloaded && !replaceExisting)) {
                    onCompleted(model.isDownloaded && !replaceExisting)
                    return@withLock
                }

                database.withTransaction {
                    modelDao.setDownloadState(modelId, downloaded = model.isDownloaded, downloading = true, progress = 0.01f)
                }
                onProgress(0.01f)

                val success = if (FastConformerModels.isFastConformer(modelId)) {
                    fastConformerDownloader.download(modelId, onProgress = onProgress,
                        beforePromote = { engineOperationMutex.withLock { fastConformerEngine.release() } })
                } else if (MoonshineModels.isMoonshine(modelId)) {
                    moonshineDownloader.download(modelId, onProgress = onProgress,
                        beforePromote = { engineOperationMutex.withLock { moonshineEngine.release() } })
                } else modelDownloader.downloadModel(
                    modelId = modelId,
                    onProgress = onProgress,
                    // Promotion is deliberately after verification and waits for
                    // the native context so it cannot retain a deleted/replaced file.
                    beforePromote = { whisperEngine.releaseModelIfLoaded(modelId) }
                )

                database.withTransaction {
                    val current = modelDao.getModelsList().find { it.id == modelId }
                    if (success) {
                        modelDao.setDownloadState(modelId, downloaded = true, downloading = false, progress = 1f)
                        val selected = modelDao.getModelsList().find { it.isSelected }
                        if ((selected == null || !selected.isDownloaded) && FastConformerModels.isWhisperModel(modelId)) modelDao.selectModel(modelId)
                    } else {
                        // A failed replacement retains its previously verified file
                        // and its downloaded/selected state.
                        modelDao.setDownloadState(
                            modelId,
                            downloaded = current?.isDownloaded == true,
                            downloading = false,
                            progress = if (current?.isDownloaded == true) 1f else 0f
                        )
                    }
                }
                if (success) {
                    onProgress(1.0f)
                }
                onCompleted(success)
                shouldPreload = success
            } catch (e: CancellationException) {
                // A cancelled download still needs to clear its persistent UI
                // state; ordinary suspending database work would be cancelled.
                withContext(NonCancellable) {
                    database.withTransaction {
                        val current = modelDao.getModelsList().find { it.id == modelId }
                        if (current != null) modelDao.setDownloadState(
                            modelId, current.isDownloaded, false,
                            if (current.isDownloaded) 1f else 0f
                        )
                    }
                    onCancelled()
                }
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Error downloading model $modelId", e)
                database.withTransaction {
                    val current = modelDao.getModelsList().find { it.id == modelId }
                    if (current != null) {
                        modelDao.setDownloadState(modelId, current.isDownloaded, downloading = false, progress = if (current.isDownloaded) 1f else 0f)
                    }
                }
                onProgress(0.0f)
                onCompleted(false)
            }
        }
        // The lifecycle lock is intentionally released before preloadModel
        // reacquires it for verification + native context creation.
        // Only preload if the downloaded model is currently selected so an
        // unselected download does not evict or replace the active model.
        val isSelected = modelDao.getModelsList().find { it.id == modelId }?.isSelected == true
        if (shouldPreload && isSelected) preloadModel(modelId)
    }

    suspend fun deleteDownloadedModel(modelId: String): Boolean = withContext(Dispatchers.IO) {
        modelOperationLock(modelId).withLock {
            ensureModelCatalogInitialized()
            val model = modelDao.getModelsList().find { it.id == modelId } ?: return@withLock false
            if (MoonshineModels.isMoonshine(modelId)) {
                val deleted = engineOperationMutex.withLock {
                    moonshineEngine.release()
                    moonshineDownloader.delete(modelId)
                }
                if (!deleted) return@withLock false
                database.withTransaction {
                    if (model.isSelected) {
                        val fallback = modelDao.getModelsList().firstOrNull {
                            it.id != modelId && it.isDownloaded && FastConformerModels.isWhisperModel(it.id)
                        }
                        if (fallback != null) modelDao.selectModel(fallback.id) else modelDao.clearSelection()
                    }
                    modelDao.setDownloadState(modelId, false, false, 0f)
                }
                setLoadedModel(null)
                return@withLock true
            }
            if (FastConformerModels.isFastConformer(modelId)) {
                val deleted = engineOperationMutex.withLock {
                    fastConformerEngine.release()
                    fastConformerDownloader.delete(modelId)
                }
                if (!deleted) return@withLock false
                database.withTransaction {
                    if (model.isSelected) {
                        val fallback = modelDao.getModelsList().firstOrNull {
                            it.id != modelId && it.isDownloaded && FastConformerModels.isWhisperModel(it.id)
                        }
                        if (fallback != null) modelDao.selectModel(fallback.id) else modelDao.clearSelection()
                    }
                    modelDao.setDownloadState(modelId, false, false, 0f)
                }
                setLoadedModel(null)
                return@withLock true
            }
            val file = ModelUrls.getModelFile(context, modelId)

            // Wait for active inference before unlinking a potentially mmap-backed model.
            whisperEngine.releaseModelIfLoaded(modelId)
            val deleted = !file.exists() || file.delete()
            if (!deleted) {
                Log.e(TAG, "Could not delete model file ${file.absolutePath}; keeping database state unchanged")
                return@withLock false
            }
            modelDownloader.invalidateVerificationRecord(file)

            database.withTransaction {
                if (modelDao.getModelsList().find { it.id == modelId }?.isSelected == true) {
                    val fallback = modelDao.getModelsList()
                        .firstOrNull { it.id != modelId && it.isDownloaded && FastConformerModels.isWhisperModel(it.id) }
                    if (fallback != null) modelDao.selectModel(fallback.id) else modelDao.clearSelection()
                }
                modelDao.setDownloadState(modelId, downloaded = false, downloading = false, progress = 0f)
            }
            setLoadedModel(null)
            true
        }
    }

    // Inference & Transcription Operations
    /** Explicit user action only. No background/startup calibration. */
    suspend fun calibrateCpu(samples: FloatArray, onProgress: (Int, Int) -> Unit): Int =
        kotlinx.coroutines.withTimeout(10 * 60 * 1000L) {
            require(samples.size in 3 * 16000..30 * 16000) { "Use a 3–30 second speech clip" }
            val selected = modelDao.getModelsList().find { it.isSelected && it.isDownloaded }
                ?: error("Select a downloaded model first")
            withBenchmarkModelLease(selected.id) { engine ->
                val power = context.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
                fun checkEnvironment() {
                    check(!power.isPowerSaveMode) { "Turn off battery saver before calibration" }
                    if (android.os.Build.VERSION.SDK_INT >= 29) {
                        check(power.currentThermalStatus < android.os.PowerManager.THERMAL_STATUS_MODERATE) {
                            "Phone is too warm; let it cool before calibration"
                        }
                    }
                }
                checkEnvironment()
                check(engine.loadModel(selected.id))
                val ambientNoiseRms = AudioSilenceTrimmer.trimWithMetrics(samples).ambientNoiseRms
                val base = currentWhisperParams().forLiveAudio(samples.size, modelId = selected.id).copy(
                    language = getLanguage(),
                    vadModelPath = vadPathFor(samples.size, sharedFile = false, ambientNoiseRms = ambientNoiseRms)
                )
                val effective = base.copy(initialPrompt = dev.sebastian.vozlocal.whisper.effectivePrompt(
                    base.language, base.initialPrompt, base.promptMode
                )).forIndependentRequest()
                val key = dev.sebastian.vozlocal.whisper.CpuCalibration.key(selected.id, effective, samples.size)
                    ?: error("Native backend identity unavailable")
                val cpu = com.whispercpp.whisper.WhisperCpuConfig
                val candidates = (1..minOf(6, cpu.cpuInfoProvider.getAvailableProcessors())).toList()
                val measurements = candidates.associateWith { mutableListOf<Long>() }
                val baseline = engine.benchmarkPass(selected.id, samples, base, false).text.trim()
                check(baseline.isNotBlank()) { "Calibration requires audible speech" }
                val eligible = candidates.toMutableSet()
                var completed = 0
                // Rotate candidate order to reduce systematic heating/order bias.
                repeat(3) { round ->
                    val order = candidates.drop(round) + candidates.take(round)
                    for (threads in order) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        checkEnvironment()
                        val pass = engine.benchmarkPass(selected.id, samples,
                            base.copy(threadCountOverride = threads), false)
                        if (pass.text.trim() != baseline) eligible.remove(threads)
                        measurements.getValue(threads).add(pass.inferenceNanos)
                        onProgress(++completed, candidates.size * 3)
                    }
                }
                checkEnvironment()
                val winner = eligible.minByOrNull { measurements.getValue(it).sorted()[1] }
                    ?: error("Candidate transcripts differed; no profile saved")
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                cpu.profileManager?.saveProfile(com.whispercpp.whisper.ThreadCalibrationProfile(
                    cpu.deviceId, key, winner, System.currentTimeMillis(),
                    dev.sebastian.vozlocal.whisper.CpuBackendManager.diagnostics.value.nativeBuildId
                )) ?: error("CPU profile storage unavailable")
                winner
            }
        }

    internal suspend fun <T> withBenchmarkModelLease(
        modelId: String, action: suspend (WhisperEngine) -> T
    ): T = modelOperationLock(modelId).withLock {
        check(FastConformerModels.isWhisperModel(modelId)) {
            context.getString(if (MoonshineModels.isMoonshine(modelId)) R.string.moonshine_calibration_error else R.string.fastconformer_calibration_error)
        }
        ensureModelCatalogInitialized()
        check(modelDownloader.verifiedModelFile(modelId) != null) { "Benchmark requires a verified model" }
        engineOperationMutex.withLock {
            fastConformerEngine.release()
            moonshineEngine.release()
            action(whisperEngine)
        }
    }

    suspend fun transcribeAudio(samples: FloatArray, modelId: String): String =
        transcribeAudio(samples, modelId, trace = null)

    internal suspend fun transcribeAudio(
        samples: FloatArray,
        modelId: String,
        trace: StopToTextTrace?,
    ): String = withContext(Dispatchers.Default) {
        liveModelError(modelId, samples.size)?.let { throw IllegalStateException(it) }
        if (samples.isEmpty()) return@withContext ""

        // Trim leading and trailing silence to avoid processing dead audio frames
        val trim = trace?.begin("audio_silence_trim")
        val trimResult = try { AudioSilenceTrimmer.trimWithMetrics(samples) } finally { trace?.end(trim) }
        val trimmed = trimResult.samples
        if (trimmed.isEmpty() && samples.isNotEmpty()) {
            Log.i(TAG, "Audio is complete silence; skipping Whisper inference.")
            return@withContext ""
        }
        val activeSamples = if (trimmed.isNotEmpty()) trimmed else samples

        val modelLockWait = trace?.begin("model_operation_lock_wait")
        modelOperationLock(modelId).withLock {
          trace?.end(modelLockWait)
          val engineLockWait = trace?.begin("engine_operation_lock_wait")
          engineOperationMutex.withLock inference@{
            trace?.end(engineLockWait)
            if (FastConformerModels.isFastConformer(modelId)) {
                val verify = trace?.begin("fastconformer_asset_verification")
                val directory = try {
                    fastConformerDownloader.verifiedDirectory(modelId)
                } finally {
                    trace?.end(verify)
                } ?: throw IllegalStateException(context.getString(R.string.fastconformer_model_missing))
                moonshineEngine.release()
                whisperEngine.release()
                setLoadedModel(null)
                val protectedTerms = dictionaryReplacementSnapshot.get().replacements
                    .map { it.replacement }
                    .distinct()
                val result = fastConformerEngine.transcribe(
                    directory = directory,
                    samples = activeSamples,
                    trace = trace,
                    protectedTerms = protectedTerms
                )
                setLoadedModel(modelId)
                return@inference result
            }
            if (MoonshineModels.isMoonshine(modelId)) {
                val verify = trace?.begin("moonshine_asset_verification")
                val directory = try {
                    moonshineDownloader.verifiedDirectory(modelId)
                } finally {
                    trace?.end(verify)
                } ?: throw IllegalStateException(context.getString(R.string.moonshine_model_missing))
                val releaseWhisper = trace?.begin("whisper_engine_release")
                try {
                    fastConformerEngine.release()
                    whisperEngine.release()
                } finally { trace?.end(releaseWhisper) }
                setLoadedModel(null)
                return@inference try {
                    val moonshineText = moonshineEngine.transcribe(directory, modelId, activeSamples, trace)
                    setLoadedModel(modelId)
                    moonshineText
                } catch (_: MoonshineBusyException) {
                    throw IllegalStateException(context.getString(R.string.moonshine_busy_error))
                }
            }
            fastConformerEngine.release()
            moonshineEngine.release()
            // Verification and native use share the file-lifecycle lock, so a
            // delete/replacement cannot slip in between the two operations.
            if (modelDownloader.verifiedModelFile(modelId) == null) {
                setLoadedModel(null)
                Log.e(TAG, "Could not load Whisper model $modelId for transcription")
                return@inference ""
            }
            setLoadedModel(modelId)
            whisperEngine.transcribeWithModel(
                modelId = modelId,
                audioSamples = activeSamples,
                language = getLanguage(),
                params = currentWhisperParams()
                    .forLiveAudio(activeSamples.size, modelId = modelId)
                    .copy(
                        vadModelPath = vadPathFor(
                            sampleCount = activeSamples.size,
                            sharedFile = false,
                            ambientNoiseRms = trimResult.ambientNoiseRms
                        )
                    )
                )
          }
        }
    }

    suspend fun transcribeSharedFile(
        uri: Uri,
        modelId: String,
        onProgress: (Float, String) -> Unit
    ): String = withContext(Dispatchers.Default) {
        check(FastConformerModels.isWhisperModel(modelId)) {
            context.getString(if (MoonshineModels.isMoonshine(modelId)) R.string.moonshine_file_error else R.string.fastconformer_file_error)
        }
        val decodingLabel = context.getString(R.string.shared_audio_decoding)
        onProgress(0.05f, decodingLabel)
        val decodedSamples = audioDecoder.decodeToPcm16k(uri) { prog ->
            onProgress(0.05f + prog * 0.23f, decodingLabel)
        }

        if (decodedSamples.isEmpty()) {
            return@withContext context.getString(R.string.shared_audio_decode_error)
        }

        val trimmedSamples = AudioSilenceTrimmer.trim(decodedSamples)
        if (trimmedSamples.isEmpty() && decodedSamples.isNotEmpty()) {
            Log.i(TAG, "Shared audio file is complete silence; skipping Whisper inference.")
            return@withContext ""
        }
        val samples = if (trimmedSamples.isNotEmpty()) trimmedSamples else decodedSamples
        val audioDurationSec = samples.size / 16000f

        onProgress(0.30f, context.getString(R.string.shared_audio_preparing_whisper))
        modelOperationLock(modelId).withLock {
        engineOperationMutex.withLock inference@{
        fastConformerEngine.release()
        moonshineEngine.release()
        if (modelDownloader.verifiedModelFile(modelId) == null) {
            setLoadedModel(null)
            return@inference context.getString(R.string.shared_audio_model_missing, modelId)
        }
        setLoadedModel(modelId)

        // Multi-segment sliding window decoding for shared audio:
        // - singleSegment = false allows full multi-chunk transcription
        // - noTimestamps = false is CRITICAL: whisper.cpp multi-segment decoding relies on timestamp
        //   tokens (<|0.00|>) to compute seek_delta and slide the 30-second window across the full audio!
        // - printTimestamps = true ensures segment boundaries and timing are maintained
        val transcriptionParams = currentWhisperParams().copy(
            singleSegment = false,
            printTimestamps = true,
            noTimestamps = false,
            temperatureInc = 0.2f,
            noContext = false,
            vadModelPath = vadPathFor(samples.size, sharedFile = true),
            modelIdHint = modelId
        )

        // Estimated inference speed multiplier per model on modern mobile CPUs
        val realtimeFactor = when {
            modelId.contains("tiny", ignoreCase = true) -> 0.18f
            modelId.contains("base", ignoreCase = true) -> 0.32f
            modelId.contains("small", ignoreCase = true) -> 0.70f
            else -> 1.05f
        }
        val estimatedTotalSec = (audioDurationSec * realtimeFactor).coerceAtLeast(3f)
        val inferenceStartMs = System.currentTimeMillis()

        // Active ticker job updating smooth progress and elapsed time
        val tickerJob = launch {
            while (isActive) {
                val elapsedSec = (System.currentTimeMillis() - inferenceStartMs) / 1000f
                val fraction = (elapsedSec / estimatedTotalSec).coerceIn(0f, 0.96f)
                val currentProgress = 0.35f + fraction * 0.58f
                val elapsedMin = (elapsedSec / 60).toInt()
                val elapsedS = (elapsedSec % 60).toInt()
                val estTotalMin = (estimatedTotalSec / 60).toInt()
                val estTotalS = (estimatedTotalSec % 60).toInt()

                val timeMsg = if (audioDurationSec > 30f) {
                    context.getString(
                        R.string.shared_audio_running_timed,
                        elapsedMin, elapsedS, estTotalMin, estTotalS
                    )
                } else {
                    context.getString(R.string.shared_audio_running)
                }
                onProgress(currentProgress, timeMsg)
                delay(350)
            }
        }

        val rawResult = try {
            whisperEngine.transcribeWithModel(
                modelId = modelId,
                audioSamples = samples,
                language = getLanguage(),
                params = transcriptionParams
            )
        } finally {
            tickerJob.cancel()
        }

        onProgress(0.95f, context.getString(R.string.shared_audio_post_processing))

        rawResult
        }
        }
    }

    /**
     * Builds the transcription params from the persisted AI-engine settings.
     * Live dictation keeps single_segment=true; the shared-file path overrides
     * that (multi-segment + timestamps) for the timeline UI.
     */
    private fun currentWhisperParams(): WhisperParams {
        return WhisperParams(
            language = getLanguage(),
            initialPrompt = getInitialPrompt(),
            promptMode = getPromptMode(),
            noSpeechThold = getNoSpeechThold(),
            logprobThold = getLogprobThold(),
            entropyThold = getEntropyThold()
        )
    }

    internal fun vadPathFor(
        sampleCount: Int,
        sharedFile: Boolean,
        ambientNoiseRms: Float = 0f,
    ): String? {
        if (!VadPolicy.shouldUseVad(getVadMode(), sampleCount, sharedFile, ambientNoiseRms)) {
            return null
        }
        return _vadModelPath.value
    }

    // History Operations
    suspend fun insertHistory(history: TranscriptionHistory) = withContext(Dispatchers.IO) {
        if (!getSaveHistory()) return@withContext
        val limit = getHistoryLimit()
        database.withTransaction {
            historyDao.insertHistory(history)
            if (limit > 0) {
                historyDao.pruneHistoryToLimit(limit)
            }
        }
    }

    suspend fun deleteHistoryById(id: Int) = withContext(Dispatchers.IO) {
        historyDao.deleteHistoryById(id)
    }

    suspend fun clearHistory() = withContext(Dispatchers.IO) {
        historyDao.clearHistory()
    }

    // Stats Operations
    suspend fun insertStat(stat: DictationStat) = withContext(Dispatchers.IO) {
        database.withTransaction {
            statsDao.insertStat(stat)
            statsDao.pruneStatsToLimit(MAX_STATS_ROWS)
        }
    }

    suspend fun clearStats() = withContext(Dispatchers.IO) {
        statsDao.clearStats()
    }

    // Dictionary Operations
    suspend fun insertWord(word: DictionaryWord) = withContext(Dispatchers.IO) {
        dictionaryDao.insertWord(word)
        refreshDictionarySnapshot()
    }

    suspend fun deleteWordById(id: Int) = withContext(Dispatchers.IO) {
        dictionaryDao.deleteWordById(id)
        refreshDictionarySnapshot()
    }

    suspend fun getWordsList(): List<DictionaryWord> = withContext(Dispatchers.IO) {
        dictionaryDao.getWordsList()
    }

    private suspend fun refreshDictionarySnapshot() {
        val words = dictionaryDao.getWordsList()
        dictionaryReplacementSnapshot.set(DictionaryReplacementProcessor.buildSnapshot(words))
    }

    // Advanced Local Post-Processing Pipeline
    suspend fun postProcessText(
        text: String,
        smartPunctuation: Boolean,
        autoCapitalize: Boolean,
        applyDict: Boolean,
        useAiPolisher: Boolean = false,
        cleanupMode: CleanupMode = getCleanupMode(),
        modelId: String? = null
    ): String = withContext(Dispatchers.Default) {
        var result = text

        // 1. Clean extra horizontal spaces while preserving line/paragraph breaks
        result = result
            .replace(REGEX_CLEAN_NEWLINES, "\n")
            .replace(REGEX_COLLAPSE_NEWLINES, "\n\n")
            .replace(REGEX_SPACES, " ")
            .trim()

        // 2. Dictionary Replacements & Misheard Vocabulary Biasing
        if (applyDict) {
            val snapshot = dictionaryReplacementSnapshot.get()
            result = DictionaryReplacementProcessor.replace(result, snapshot)
        }

        // 3. Smart Punctuation. Spoken punctuation commands are opt-in because
        // blanket word replacement can corrupt intended words (e.g. "coma").
        if (smartPunctuation) {
            if (getSpokenPunctuationCommands()) {
                result = applySpokenPunctuationCommands(result)
            }

            // Clean spaces BEFORE punctuation: "hola ," -> "hola,"
            result = result.replace(REGEX_SPACES_BEFORE_PUNCT, "$1")

            // Ensure single space AFTER punctuation if followed by a letter: "hola,mundo" -> "hola, mundo"
            result = result.replace(REGEX_SPACE_AFTER_PUNCT, "$1 $2")

            // Clean duplicate commas or periods
            result = result.replace(REGEX_DUP_COMMAS, ",")
            result = result.replace(REGEX_DUP_PERIODS_SPACED, ".")
            result = result.replace(REGEX_DUP_PERIODS_EXACT2, ".")
            result = result.replace(REGEX_DUP_PERIODS_4PLUS, "...")

            // 3.5. Grammatical Intent & Question Detection (gated by active language)
            val langTokens = getLanguage().split(',').map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }
            val allowSpanishQuestions = langTokens.isEmpty() || "auto" in langTokens || "es" in langTokens
            val allowEnglishQuestions = langTokens.isEmpty() || "auto" in langTokens || "en" in langTokens

            val lines = result.split("\n")
            val processedLines = lines.map { line ->
                val rawSentences = line.split(REGEX_SENTENCE_SPLIT).toMutableList()
                for (i in rawSentences.indices) {
                    val sentence = rawSentences[i].trim()
                    if (sentence.isEmpty() || sentence.endsWith("!")) continue
                    if (sentence.endsWith("?")) {
                        // The Spanish Moonshine/FastConformer models can emit only the closing mark.
                        // Repair an explicit question without guessing new boundaries.
                        if ((MoonshineModels.isMoonshine(modelId.orEmpty()) || FastConformerModels.isFastConformer(modelId.orEmpty())) &&
                            '¿' !in sentence
                        ) {
                            rawSentences[i] = "¿$sentence"
                        }
                        continue
                    }

                    // Check Spanish Question Intent
                    val isSpanishQuestion = allowSpanishQuestions && (
                        REGEX_ES_QUESTION_START.containsMatchIn(sentence) ||
                            REGEX_ES_QUESTION_END.containsMatchIn(sentence)
                        )

                    // Check English Question Intent
                    val isEnglishQuestion = allowEnglishQuestions && (
                        REGEX_EN_QUESTION_START.containsMatchIn(sentence) ||
                            REGEX_EN_QUESTION_END.containsMatchIn(sentence)
                        )

                    if (isSpanishQuestion || isEnglishQuestion) {
                        var formatted = sentence.removeSuffix(".")
                        if (isSpanishQuestion && !formatted.startsWith("¿")) {
                            formatted = "¿$formatted"
                        }
                        rawSentences[i] = "$formatted?"
                    }
                }
                rawSentences.joinToString(" ")
            }
            result = processedLines.joinToString("\n")
        }

        // 4. Auto-Capitalization
        if (autoCapitalize && result.isNotEmpty()) {
            // Capitalize start of string
            result = result.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }

            // Capitalize first letter after sentence ending punctuation (. ! ? ¿ ¡ " () or newlines
            result = REGEX_AUTO_CAPITALIZE.replace(result) { matchResult ->
                matchResult.groupValues[1] + matchResult.groupValues[2].uppercase()
            }
        }

        result = result.trim()

        // 5. Optional local rule-based "AI" polisher pass (filler removal, punctuation polish)
        if (useAiPolisher) {
            result = textPolishEngine.polish(result, getLanguage(), cleanupMode)
        }

        // Moonshine/FastConformer can end a declarative utterance without punctuation. Only add
        // the final period when the user enabled smart punctuation; do not guess
        // interior commas or change existing closing marks or Whisper output.
        if (smartPunctuation &&
            (MoonshineModels.isMoonshine(modelId.orEmpty()) || FastConformerModels.isFastConformer(modelId.orEmpty())) &&
            result.lastOrNull()?.isLetterOrDigit() == true
        ) {
            result += "."
        }

        result
    }

    internal fun applySpokenPunctuationCommands(text: String): String {
        var result = text
        for ((regex, replacement) in SPOKEN_PUNCTUATION_COMMANDS) {
            result = result.replace(regex, replacement)
        }
        return formatPunctuationSpacing(result)
    }

    internal fun formatPunctuationSpacing(text: String): String {
        var result = text

        // 1. Closing punctuation attaches to preceding word without leading space:
        // (',', '.', ';', ':', '?', '!', ')', '"', '...')
        result = result.replace(REGEX_SPACES_BEFORE_CLOSING_PUNCT, "$1")
        result = result.replace(REGEX_RAW_CLOSING_QUOTE_SPACE, "$1\"")

        // 2. Opening punctuation attaches to following word:
        // ('¿', '¡', '(', '"')
        result = result.replace(REGEX_SPACES_AFTER_OPENING_PUNCT, "$1")
        result = result.replace(REGEX_RAW_OPENING_QUOTE_SPACE, "\"$1")

        // 3. Opening punctuation has a space before if preceded by a letter/word character:
        result = result.replace(REGEX_SPACE_BEFORE_OPENING_PUNCT, "$1 $2")
        result = result.replace(REGEX_RAW_OPENING_QUOTE_LETTER_BEFORE, "$1 \"")

        // 4. Ensure single space after closing punctuation if followed by a letter:
        result = result.replace(REGEX_SPACE_AFTER_CLOSING_PUNCT, "$1 $2")
        result = result.replace(REGEX_RAW_CLOSING_QUOTE_LETTER_AFTER, "$1 $2")

        // 5. Ensure single space between closing punctuation and opening punctuation:
        result = result.replace(REGEX_SPACE_CLOSING_TO_OPENING, "$1 $2")

        // 6. Convert quote tokens to standard quote marks:
        result = result.replace(TOKEN_OPEN_QUOTE, "\"").replace(TOKEN_CLOSE_QUOTE, "\"")

        // 7. Clean duplicate commas or periods (protecting ellipsis ...)
        result = result.replace(REGEX_DUP_COMMAS, ",")
        result = result.replace(REGEX_DUP_PERIODS_SPACED, ".")
        result = result.replace(REGEX_DUP_PERIODS_EXACT2, ".")
        result = result.replace(REGEX_DUP_PERIODS_4PLUS, "...")

        // 8. Newline formatting: clean line breaks without trailing or leading stray spaces on the new line:
        result = result.replace(REGEX_CLEAN_NEWLINES, "\n")
        result = result.replace(REGEX_COLLAPSE_NEWLINES, "\n\n")

        // 9. Clean duplicate spaces on horizontal lines:
        result = result.replace(REGEX_CLEAN_HORIZONTAL_SPACES, " ")

        return result.trim()
    }

    companion object {
        internal const val MAX_STATS_ROWS = 5_000
        private val REGEX_SPACES = Regex("[ \\t]+")

        internal const val TOKEN_OPEN_QUOTE = "\uE000"
        internal const val TOKEN_CLOSE_QUOTE = "\uE001"

        private val REGEX_SPACES_BEFORE_CLOSING_PUNCT = Regex("[ \\t]+([,.?!:;)\\uE001]|\\.\\.\\.)")
        private val REGEX_RAW_CLOSING_QUOTE_SPACE = Regex("([\\wñáéíóúüàâçèêëîïôùûäöß])[ \\t]+\"")
        private val REGEX_SPACES_AFTER_OPENING_PUNCT = Regex("([¿¡(\\uE000])[ \\t]+")
        private val REGEX_RAW_OPENING_QUOTE_SPACE = Regex("\"[ \\t]+([\\wñáéíóúüàâçèêëîïôùûäöß])")
        private val REGEX_SPACE_BEFORE_OPENING_PUNCT = Regex("([\\wñáéíóúüàâçèêëîïôùûäöß])([¿¡(\\uE000])")
        private val REGEX_RAW_OPENING_QUOTE_LETTER_BEFORE = Regex("([\\wñáéíóúüàâçèêëîïôùûäöß])\"(?=[\\wñáéíóúüàâçèêëîïôùûäöß])")
        private val REGEX_SPACE_AFTER_CLOSING_PUNCT = Regex("([,.?!:;)\\uE001]|\\.\\.\\.)([a-zA-Zñáéíóúüàâçèêëîïôùûäöß])")
        private val REGEX_RAW_CLOSING_QUOTE_LETTER_AFTER = Regex("([\\wñáéíóúüàâçèêëîïôùûäöß]\")([a-zA-Zñáéíóúüàâçèêëîïôùûäöß])")
        private val REGEX_SPACE_CLOSING_TO_OPENING = Regex("([,.?!:;)\\uE001\"]|\\.\\.\\.)([¿¡(\\uE000])")

        private val REGEX_CLEAN_NEWLINES = Regex("[ \\t]*\\r?\\n[ \\t]*")
        private val REGEX_COLLAPSE_NEWLINES = Regex("\\n{3,}")
        private val REGEX_CLEAN_HORIZONTAL_SPACES = Regex("[ \\t]{2,}")

        private val REGEX_SPACES_BEFORE_PUNCT = Regex("[ \\t]+([,.?!:;)])")
        private val REGEX_SPACE_AFTER_PUNCT = Regex("([,.?!:;)])([^\\s\\d,.?!:;)])")
        private val REGEX_DUP_COMMAS = Regex(",(?:[ \\t]*,)+")
        private val REGEX_DUP_PERIODS_EXACT2 = Regex("(?<!\\.)\\.{2}(?!\\.)")
        private val REGEX_DUP_PERIODS_SPACED = Regex("(?<!\\.)\\.[ \\t]+\\.(?!\\.)")
        private val REGEX_DUP_PERIODS_4PLUS = Regex("\\.{4,}")
        private val REGEX_SENTENCE_SPLIT = Regex("(?<=[.!?])\\s+")

        private val REGEX_ES_QUESTION_START = Regex("(?i)^\\s*(?:¿|qu[eé]\\s+(?:tal|hora|horas|pasa|pas[oó]|haces|hacemos|dices|crees|piensas|es|son|fue|fueron|quieres|necesitas|te\\s+parece)|cu[aá]l(?:es)?|qui[eé]n(?:es)?|d[oó]nde|por\\s+qu[eé]|c[oó]mo\\s+(?:est[aá]s?|est[aá]n|te\\s+llamas|se\\s+llama|va|van|fue|funciona|se\\s+hace)|cu[aá]nt[oa]s?|sabes\\s+si|ser[aá]\\s+que|te\\s+parece|podr[ií]as|te\\s+gustar[ií]a)\\b")
        private val REGEX_ES_QUESTION_END = Regex("(?i)\\b(verdad|cierto|no\\s+crees|o\\s+no)\\s*[.]?$")
        private val REGEX_EN_QUESTION_START = Regex("(?i)^\\s*(?:(?:what|why|where|when|who|whom|whose|which|how)\\s+(?:do|does|did|is|are|was|were|can|could|will|would|shall|should|have|has|had|am)|(?:is|are|was|were|do|does|did|can|could|would|should|will|shall|have|has|had|am)\\s+(?:you|i|we|it|he|she|they|this|that|there))\\b")
        private val REGEX_EN_QUESTION_END = Regex("(?i)\\b(right|correct|is\\s+it|don't\\s+you|don't\\s+you\\s+think)\\s*[.]?$")
        private val REGEX_AUTO_CAPITALIZE = Regex("([.!?¿¡\\n\"(]\\s*)([a-zñáéíóúüàâçèêëîïôùûäöß])")

        internal val SPOKEN_PUNCTUATION_COMMANDS = listOf(
            // Spanish
            Regex("(?iu)\\bpuntos\\s+suspensivos\\b") to "...",
            Regex("(?iu)\\bpunto\\s+y\\s+coma\\b") to ";",
            Regex("(?iu)\\bdos\\s+puntos\\b") to ":",
            Regex("(?iu)\\bpunto\\s+(?:final|y\\s+seguido|y\\s+aparte)\\b") to ".",
            Regex("(?iu)\\babrir\\s+(?:signo\\s+de\\s+)?interrogaci[oó]n\\b") to "¿",
            Regex("(?iu)\\b(?:cerrar\\s+(?:signo\\s+de\\s+)?interrogaci[oó]n|signo\\s+de\\s+interrogaci[oó]n)\\b") to "?",
            Regex("(?iu)\\babrir\\s+(?:signo\\s+de\\s+)?(?:exclamaci[oó]n|admiraci[oó]n)\\b") to "¡",
            Regex("(?iu)\\b(?:cerrar\\s+(?:signo\\s+de\\s+)?(?:exclamaci[oó]n|admiraci[oó]n)|signo\\s+de\\s+(?:exclamaci[oó]n|admiraci[oó]n))\\b") to "!",
            Regex("(?iu)\\babrir\\s+comillas\\b") to TOKEN_OPEN_QUOTE,
            Regex("(?iu)\\bcerrar\\s+comillas\\b") to TOKEN_CLOSE_QUOTE,
            Regex("(?iu)\\babrir\\s+par[eé]ntesis\\b") to "(",
            Regex("(?iu)\\bcerrar\\s+par[eé]ntesis\\b") to ")",
            Regex("(?iu)\\bnuevo\\s+p[aá]rrafo\\b") to "\n\n",
            Regex("(?iu)\\bnueva\\s+l[ií]nea\\b") to "\n",
            Regex("(?iu)\\bpunto\\b") to ".",
            Regex("(?iu)\\bcoma\\b") to ",",
            Regex("(?iu)\\bgu[ií]?[oó]n\\b") to "-",

            // English
            Regex("(?iu)\\bdot\\s+dot\\s+dot\\b") to "...",
            Regex("(?iu)\\bellipsis\\b") to "...",
            Regex("(?iu)\\bquestion\\s+mark\\b") to "?",
            Regex("(?iu)\\bexclamation\\s+(?:mark|point)\\b") to "!",
            Regex("(?iu)\\bsemicolon\\b") to ";",
            Regex("(?iu)\\bcolon\\b") to ":",
            Regex("(?iu)\\bopen\\s+quot(?:ation\\s+mark|e)\\b") to TOKEN_OPEN_QUOTE,
            Regex("(?iu)\\bclose\\s+quot(?:ation\\s+mark|e)\\b") to TOKEN_CLOSE_QUOTE,
            Regex("(?iu)\\bopen\\s+paren(?:thesis)?\\b") to "(",
            Regex("(?iu)\\bclose\\s+paren(?:thesis)?\\b") to ")",
            Regex("(?iu)\\bnew\\s+paragraph\\b") to "\n\n",
            Regex("(?iu)\\bnew\\s+line\\b") to "\n",
            Regex("(?iu)\\bfull\\s+stop\\b") to ".",
            Regex("(?iu)\\bperiod\\b") to ".",
            Regex("(?iu)\\bcomma\\b") to ",",
            Regex("(?iu)\\b(?:hyphen|dash)\\b") to "-",
        )
    }
}
