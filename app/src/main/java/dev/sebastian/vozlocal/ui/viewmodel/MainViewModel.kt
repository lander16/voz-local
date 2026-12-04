package dev.sebastian.vozlocal.ui.viewmodel

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.core.content.FileProvider
import dev.sebastian.vozlocal.BuildConfig
import dev.sebastian.vozlocal.R
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.sebastian.vozlocal.audio.AudioRecorder
import dev.sebastian.vozlocal.audio.VadMode
import dev.sebastian.vozlocal.data.model.DictationModel
import dev.sebastian.vozlocal.data.model.DictationStat
import dev.sebastian.vozlocal.data.model.DictionaryWord
import dev.sebastian.vozlocal.data.model.TranscriptionHistory
import dev.sebastian.vozlocal.data.repository.DictationRepository
import dev.sebastian.vozlocal.performance.StopToTextTrace
import dev.sebastian.vozlocal.data.repository.SensitiveApp
import dev.sebastian.vozlocal.data.repository.VadDownloadStatus
import dev.sebastian.vozlocal.polish.TextPolishEngine
import dev.sebastian.vozlocal.polish.TextPolishEngine.CleanupMode
import dev.sebastian.vozlocal.ui.formatShortDateTime
import dev.sebastian.vozlocal.whisper.CpuBackendManager
import dev.sebastian.vozlocal.whisper.CpuBackendMode
import dev.sebastian.vozlocal.moonshine.MoonshineModels
import dev.sebastian.vozlocal.fastconformer.FastConformerModels
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File
import java.util.ArrayList
import java.util.Locale
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.pow
import kotlin.time.Duration.Companion.seconds
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "MainViewModel"
private const val WAVEFORM_THROTTLE_MS = 33L

private data class DictationSettingsSnapshot(
    val smartPunctuation: Boolean,
    val autoCapitalize: Boolean,
    val applyDictionary: Boolean,
    val useAiPolisher: Boolean,
    val cleanupMode: CleanupMode
)

private data class MainDictationSession(
    val id: Long,
    val model: DictationModel,
    val startedAtMs: Long,
    val settings: DictationSettingsSnapshot
)

private data class SharedTranscriptionSession(
    val id: Long,
    val uri: Uri,
    val fileName: String,
    val model: DictationModel,
    val settings: DictationSettingsSnapshot
)

data class ModelDownloadUiState(
    val progress: Float = 0f,
    val downloadedMb: Float = 0f,
    val totalMb: Float = 0f,
    val etaSeconds: Int? = null,
    val verificationLabel: String = "Unverified",
    val statusLabel: String = "Preparing"
)

data class VadDownloadUiState(
    val progress: Float = 0f,
    val status: VadDownloadStatus = VadDownloadStatus.NOT_DOWNLOADED,
    val statusLabel: String = "Not downloaded",
    val statusMessage: String = "Silero VAD model is not downloaded.",
    val sizeBytes: Long? = null,
    val isReady: Boolean = false,
    val isDownloading: Boolean = false,
    val isError: Boolean = false,
    val path: String? = null
)

class MainViewModel(
    private val repository: DictationRepository,
    private val audioRecorder: AudioRecorder
) : ViewModel() {

    private var nextSessionId = 0L
    private var activeDictationSession: MainDictationSession? = null
    private var dictationJob: Job? = null
    private var activeSharedSession: SharedTranscriptionSession? = null

    private fun newSessionId(): Long = ++nextSessionId

    private fun settingsSnapshot() = DictationSettingsSnapshot(
        smartPunctuation = smartPunctuation.value,
        autoCapitalize = autoCapitalization.value,
        applyDictionary = applyDictionary.value,
        useAiPolisher = useAiPolisher.value,
        cleanupMode = cleanupMode.value
    )

    private fun isCurrentDictation(session: MainDictationSession): Boolean =
        activeDictationSession?.id == session.id

    private fun isCurrentShared(session: SharedTranscriptionSession): Boolean =
        activeSharedSession?.id == session.id

    // Models & Data Flows
    val modelsList: StateFlow<List<DictationModel>> = repository.allModels
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val selectedModel: StateFlow<DictationModel?> = repository.allModels
        .map { list ->
            list.find { it.isSelected && it.isDownloaded }
                ?: list.firstOrNull { it.isDownloaded && FastConformerModels.isWhisperModel(it.id) }
                ?: list.find { it.isSelected }
                ?: list.firstOrNull()
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val transcriptionHistory: StateFlow<List<TranscriptionHistory>> = repository.pagedHistory()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val historyCount: StateFlow<Int> = repository.historyCount
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val dictionaryWords: StateFlow<List<DictionaryWord>> = repository.allWords
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val dictationStats: StateFlow<List<DictationStat>> = repository.allStats
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Main App Record State
    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _recordDurationSec = MutableStateFlow(0)
    val recordDurationSec: StateFlow<Int> = _recordDurationSec.asStateFlow()

    private val _liveWaveform = MutableStateFlow<List<Float>>(emptyList())
    val liveWaveform: StateFlow<List<Float>> = _liveWaveform.asStateFlow()

    // Zero-allocation ring buffer for live waveform (size 32); snapshot list created per emission.
    private val waveformBuffer = FloatArray(32) { 0.05f }
    private var waveformSize = 25
    private var waveformWrite = 0

    private val _currentLiveTranscription = MutableStateFlow("")
    val currentLiveTranscription: StateFlow<String> = _currentLiveTranscription.asStateFlow()

    // Shared File Transcription State
    private val _sharedAudioUri = MutableStateFlow<Uri?>(null)
    val sharedAudioUri: StateFlow<Uri?> = _sharedAudioUri.asStateFlow()

    private val _sharedAudioName = MutableStateFlow("")
    val sharedAudioName: StateFlow<String> = _sharedAudioName.asStateFlow()

    private val _sharedAudioSize = MutableStateFlow("")
    val sharedAudioSize: StateFlow<String> = _sharedAudioSize.asStateFlow()

    private val _isSharedTranscribing = MutableStateFlow(false)
    val isSharedTranscribing: StateFlow<Boolean> = _isSharedTranscribing.asStateFlow()

    private val _sharedProgress = MutableStateFlow(0f)
    val sharedProgress: StateFlow<Float> = _sharedProgress.asStateFlow()

    private val _sharedStatusText = MutableStateFlow("")
    val sharedStatusText: StateFlow<String> = _sharedStatusText.asStateFlow()

    private val _sharedResultText = MutableStateFlow("")
    val sharedResultText: StateFlow<String> = _sharedResultText.asStateFlow()

    // In-memory map of per-model download progress, exposed to the UI via downloadProgressFor().
    private val _downloadProgressMap = MutableStateFlow<Map<String, Float>>(emptyMap())
    private val _downloadUiStateMap = MutableStateFlow<Map<String, ModelDownloadUiState>>(emptyMap())
    private val downloadStartedAtMs = ConcurrentHashMap<String, Long>()
    private val downloadJobs = ConcurrentHashMap<String, Job>()

    val downloadProgressMap: StateFlow<Map<String, Float>> = _downloadProgressMap.asStateFlow()
    val downloadUiStateMap: StateFlow<Map<String, ModelDownloadUiState>> = _downloadUiStateMap.asStateFlow()

    private val downloadProgressFlows = ConcurrentHashMap<String, StateFlow<Float>>()
    private val downloadStatusFlows = ConcurrentHashMap<String, StateFlow<ModelDownloadUiState?>>()

    fun downloadProgressFor(modelId: String): StateFlow<Float> =
        downloadProgressFlows.computeIfAbsent(modelId) { id ->
            _downloadProgressMap
                .map { it[id] ?: 0f }
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0f)
        }

    fun downloadStatusFor(modelId: String): StateFlow<ModelDownloadUiState?> =
        downloadStatusFlows.computeIfAbsent(modelId) { id ->
            _downloadUiStateMap
                .map { it[id] }
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
        }

    // Settings State
    val smartPunctuation = MutableStateFlow(repository.getSmartPunctuation())
    val autoCapitalization = MutableStateFlow(repository.getAutoCapitalization())
    val applyDictionary = MutableStateFlow(repository.getApplyDictionary())
    val themeMode = MutableStateFlow(repository.getThemeMode())
    val historyLimit = MutableStateFlow(repository.getHistoryLimit())
    val saveHistory = MutableStateFlow(repository.getSaveHistory())
    val whisperLanguage = MutableStateFlow(repository.getLanguage())
    val cpuBackendMode = MutableStateFlow(repository.getCpuBackendMode())
    val cpuBackendDiagnostics = CpuBackendManager.diagnostics
    val cpuCalibrationProgress = MutableStateFlow<String?>(null)
    val cpuCalibrationRunning = MutableStateFlow(false)
    private var cpuCalibrationJob: Job? = null

    fun calibrateCpu(context: Context, uri: Uri) {
        if (cpuCalibrationJob?.isActive == true || _isRecording.value || dictationJob?.isActive == true ||
            sharedTranscriptionJob?.isActive == true) return
        val appContext = context.applicationContext
        cpuCalibrationRunning.value = true
        cpuCalibrationJob = viewModelScope.launch {
            try {
                val selectedId = selectedModel.value?.id.orEmpty()
                check(FastConformerModels.isWhisperModel(selectedId)) {
                    appContext.getString(if (MoonshineModels.isMoonshine(selectedId)) dev.sebastian.vozlocal.R.string.moonshine_calibration_error else dev.sebastian.vozlocal.R.string.fastconformer_calibration_error)
                }
                cpuCalibrationProgress.value = appContext.getString(dev.sebastian.vozlocal.R.string.cpu_calibration_loading)
                val samples = dev.sebastian.vozlocal.audio.AudioDecoder(appContext).decodeToPcm16k(uri)
                val threads = repository.calibrateCpu(samples) { done, total ->
                    cpuCalibrationProgress.value = "$done / $total"
                }
                cpuCalibrationProgress.value = appContext.getString(dev.sebastian.vozlocal.R.string.cpu_calibration_saved, threads)
            } catch (e: kotlinx.coroutines.CancellationException) {
                cpuCalibrationProgress.value = appContext.getString(dev.sebastian.vozlocal.R.string.cpu_calibration_cancelled)
                throw e
            } catch (e: Exception) {
                cpuCalibrationProgress.value = appContext.getString(dev.sebastian.vozlocal.R.string.cpu_calibration_failed, e.message ?: "")
            } finally {
                cpuCalibrationRunning.value = false
            }
        }
    }

    fun cancelCpuCalibration() { cpuCalibrationJob?.cancel() }
    val useAiPolisher = MutableStateFlow(repository.getUseAiPolisher())
    val cleanupMode = MutableStateFlow(CleanupMode.valueOf(repository.getCleanupMode().name))

    // AI Engine Settings (whisper_full_params surface)
    val noSpeechThold = MutableStateFlow(repository.getNoSpeechThold())
    val logprobThold = MutableStateFlow(repository.getLogprobThold())
    val entropyThold = MutableStateFlow(repository.getEntropyThold())
    val initialPrompt = MutableStateFlow(repository.getInitialPrompt() ?: "")
    val vadMode = MutableStateFlow(repository.getVadMode())
    val useVad = MutableStateFlow(repository.getUseVad())
    val spokenPunctuationCommands = MutableStateFlow(repository.getSpokenPunctuationCommands())
    val deniedPackages = MutableStateFlow(repository.getDeniedPackages())
    private val _launchableApps = MutableStateFlow<List<SensitiveApp>>(emptyList())
    val launchableApps: StateFlow<List<SensitiveApp>> = _launchableApps.asStateFlow()

    // Silero VAD + model-loading state (updated by the app-start background work)
    val isVadModelReady: StateFlow<Boolean> = repository.isVadModelReady
    val vadModelPath: StateFlow<String?> = repository.vadModelPath
    val vadDownloadProgress: StateFlow<Float> = repository.vadDownloadProgress
    val vadDownloadStatus: StateFlow<VadDownloadStatus> = repository.vadDownloadStatus
    val vadStatusLabel: StateFlow<String> = repository.vadStatusLabel
    val vadStatusMessage: StateFlow<String> = repository.vadStatusMessage
    val vadModelSizeBytes: StateFlow<Long?> = repository.vadModelSizeBytes
    val vadDownloadUiState: StateFlow<VadDownloadUiState> = combine(
        listOf(
            repository.vadDownloadProgress.map { it as Any? },
            repository.vadDownloadStatus.map { it as Any? },
            repository.vadStatusLabel.map { it as Any? },
            repository.vadStatusMessage.map { it as Any? },
            repository.vadModelSizeBytes.map { it as Any? },
            repository.isVadModelReady.map { it as Any? },
            repository.vadModelPath.map { it as Any? }
        )
    ) { values ->
        val status = values[1] as VadDownloadStatus
        VadDownloadUiState(
            progress = values[0] as Float,
            status = status,
            statusLabel = values[2] as String,
            statusMessage = values[3] as String,
            sizeBytes = values[4] as Long?,
            isReady = values[5] as Boolean,
            isDownloading = status == VadDownloadStatus.DOWNLOADING,
            isError = status == VadDownloadStatus.ERROR,
            path = values[6] as String?
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), VadDownloadUiState())

    // Live model-loading and residency state backed by DictationRepository.
    val isModelLoading: StateFlow<Boolean> = repository.isModelLoading
    val loadedModelId: StateFlow<String?> = repository.loadedModelId
    val modelLoadError: StateFlow<String?> = repository.modelLoadError

    companion object {
        private val REGEX_WORD_SPLIT = Regex("\\s+")

        // Supported whisper.cpp language codes for the selector
        val LANGUAGE_OPTIONS = listOf(
            "es" to "🇲🇽 Español",
            "en" to "🇺🇸 English",
            "es,en" to "🇲🇽/🇺🇸 Español + English (fast)",
            "fr" to "🇫🇷 Français",
            "de" to "🇩🇪 Deutsch",
            "pt" to "🇧🇷 Português",
            "it" to "🇮🇹 Italiano",
            "auto" to "🌐 Auto-detect (slower)"
        )
    }

    fun setSmartPunctuation(value: Boolean) {
        repository.saveSmartPunctuation(value)
        smartPunctuation.value = value
    }

    fun setAutoCapitalization(value: Boolean) {
        repository.saveAutoCapitalization(value)
        autoCapitalization.value = value
    }

    fun setApplyDictionary(value: Boolean) {
        repository.saveApplyDictionary(value)
        applyDictionary.value = value
    }

    fun setThemeMode(value: String) {
        repository.saveThemeMode(value)
        themeMode.value = value
    }

    fun setLanguage(language: String) {
        repository.saveLanguage(language)
        whisperLanguage.value = language
    }

    fun setCpuBackendMode(mode: CpuBackendMode) {
        repository.saveCpuBackendMode(mode)
        cpuBackendMode.value = mode
    }

    fun setUseAiPolisher(value: Boolean) {
        repository.saveUseAiPolisher(value)
        useAiPolisher.value = value
    }

    fun setCleanupMode(value: CleanupMode) {
        repository.saveCleanupMode(value)
        cleanupMode.value = value
    }

    fun setNoSpeechThold(value: Float) {
        repository.saveNoSpeechThold(value)
        noSpeechThold.value = value
    }

    fun setLogprobThold(value: Float) {
        repository.saveLogprobThold(value)
        logprobThold.value = value
    }

    fun setEntropyThold(value: Float) {
        repository.saveEntropyThold(value)
        entropyThold.value = value
    }

    fun setInitialPrompt(value: String) {
        repository.saveInitialPrompt(value)
        initialPrompt.value = value
    }

    fun setVadMode(mode: VadMode) {
        repository.saveVadMode(mode)
        vadMode.value = mode
        useVad.value = mode != VadMode.OFF
    }

    fun setUseVad(value: Boolean) {
        setVadMode(if (value) VadMode.AUTO else VadMode.OFF)
    }

    fun setSpokenPunctuationCommands(value: Boolean) {
        repository.saveSpokenPunctuationCommands(value)
        spokenPunctuationCommands.value = value
    }

    fun loadLaunchableApps() {
        if (_launchableApps.value.isNotEmpty()) return
        viewModelScope.launch(Dispatchers.Default) {
            _launchableApps.value = repository.getLaunchableApps()
        }
    }

    fun setPackageDenied(packageName: String, denied: Boolean) {
        val next = deniedPackages.value.toMutableSet().apply {
            if (denied) add(packageName) else remove(packageName)
        }
        repository.saveDeniedPackages(next)
        deniedPackages.value = next
    }

    fun downloadVadModel() {
        viewModelScope.launch(Dispatchers.IO) {
            repository.ensureVadModel()
        }
    }

    fun retryVadDownload() = downloadVadModel()

    fun deleteVadModel() {
        viewModelScope.launch(Dispatchers.IO) {
            repository.deleteVadModel()
        }
    }

    fun setSaveHistory(value: Boolean) {
        repository.saveSaveHistory(value)
        saveHistory.value = value
    }

    fun setHistoryLimit(limit: Int) {
        repository.saveHistoryLimit(limit)
        historyLimit.value = limit
        viewModelScope.launch {
            repository.pruneHistory(limit)
        }
    }

    fun clearStats() {
        viewModelScope.launch {
            repository.clearStats()
        }
    }

    private var timerJob: Job? = null
    private var ownsRecorderSession = false

    // Dictionary Operations
    fun addWord(word: String, replacement: String) {
        viewModelScope.launch {
            repository.insertWord(DictionaryWord(word = word.trim(), replacement = replacement.trim()))
        }
    }

    fun deleteWord(id: Int) {
        viewModelScope.launch {
            repository.deleteWordById(id)
        }
    }

    // Models Operations
    fun selectModel(modelId: String) {
        viewModelScope.launch {
            repository.selectModel(modelId)
        }
    }

    fun downloadModel(modelId: String) {
        launchModelDownload(modelId, replaceExisting = false)
    }

    fun deleteModel(modelId: String) {
        viewModelScope.launch {
            repository.deleteDownloadedModel(modelId)
        }
    }

    fun redownloadModel(modelId: String) {
        // Replacement is staged and verified before it supersedes the old
        // model; never delete a usable model merely to retry a download.
        launchModelDownload(modelId, replaceExisting = true)
    }

    fun cancelModelDownload(modelId: String) {
        downloadJobs.remove(modelId)?.cancel()
        clearDownloadUiState(modelId)
    }

    private fun launchModelDownload(modelId: String, replaceExisting: Boolean) {
        val model = modelsList.value.find { it.id == modelId } ?: return
        downloadJobs.remove(modelId)?.cancel()
        beginDownloadState(modelId, model.sizeMb)
        val job = repository.startModelDownload(
            modelId = modelId,
            scope = viewModelScope,
            replaceExisting = replaceExisting,
            onCompleted = { ok ->
                downloadJobs.remove(modelId)
                if (!ok) clearDownloadUiState(modelId)
            },
            onCancelled = {
                clearDownloadUiState(modelId)
            },
            onProgress = { progress ->
                updateDownloadState(modelId, model.sizeMb, progress, "Downloading")
                _downloadProgressMap.update { it + (modelId to progress) }
            }
        )
        downloadJobs[modelId] = job
    }

    private fun clearDownloadUiState(modelId: String) {
        downloadJobs.remove(modelId)
        downloadStartedAtMs.remove(modelId)
        _downloadProgressMap.update { it - modelId }
        _downloadUiStateMap.update { it - modelId }
    }

    private fun beginDownloadState(modelId: String, totalMb: Float) {
        downloadStartedAtMs[modelId] = System.currentTimeMillis()
        _downloadUiStateMap.update {
            it + (modelId to ModelDownloadUiState(
                progress = 0.01f,
                downloadedMb = totalMb * 0.01f,
                totalMb = totalMb,
                etaSeconds = null,
                verificationLabel = "Pending verification",
                statusLabel = "Starting"
            ))
        }
    }

    private fun updateDownloadState(modelId: String, totalMb: Float, progress: Float, statusLabel: String) {
        val clamped = progress.coerceIn(0f, 1f)
        val startedAt = downloadStartedAtMs[modelId] ?: System.currentTimeMillis()
        val etaSeconds = when {
            clamped <= 0.02f || clamped >= 1f -> null
            else -> {
                val elapsedSec = ((System.currentTimeMillis() - startedAt).coerceAtLeast(1L)) / 1000f
                val estimatedTotalSec = elapsedSec / clamped
                (estimatedTotalSec - elapsedSec).roundToInt().coerceAtLeast(0)
            }
        }
        val verification = if (clamped >= 1f) {
            repository.modelDownloader.verificationLabel(modelId)
        } else {
            "Pending verification"
        }
        _downloadUiStateMap.update {
            it + (modelId to ModelDownloadUiState(
                progress = clamped,
                downloadedMb = totalMb * clamped,
                totalMb = totalMb,
                etaSeconds = etaSeconds,
                verificationLabel = verification,
                statusLabel = statusLabel
            ))
        }
        if (clamped >= 1f) {
            downloadStartedAtMs.remove(modelId)
        }
    }

    // History Operations
    fun deleteHistoryItem(id: Int) {
        viewModelScope.launch {
            repository.deleteHistoryById(id)
        }
    }

    fun clearHistory() {
        viewModelScope.launch {
            repository.clearHistory()
        }
    }

    // Real Audio Recording & Local Whisper Inference
    fun toggleRecording() {
        if (_isRecording.value) {
            stopRecordingAndTranscribe()
        } else {
            startRecording()
        }
    }

    private suspend fun getActiveDownloadedModel(): DictationModel? {
        val selected = selectedModel.value
        if (selected != null && selected.isDownloaded) return selected
        val list = repository.allModels.first()
        return list.find { it.isSelected && it.isDownloaded }
            ?: list.firstOrNull { it.isDownloaded && FastConformerModels.isWhisperModel(it.id) }
    }

    private fun startRecording() {
        cancelCpuCalibration()
        viewModelScope.launch {
            if (dictationJob?.isActive == true || activeDictationSession != null) {
                _currentLiveTranscription.value = repository.getString(R.string.dictation_busy_wait)
                return@launch
            }
            val model = getActiveDownloadedModel()
            if (model == null) {
                _currentLiveTranscription.value = repository.getString(R.string.dictation_model_missing_prompt)
                return@launch
            }
            repository.liveModelError(model.id)?.let { error ->
                _currentLiveTranscription.value = error
                return@launch
            }

            val session = MainDictationSession(
                id = newSessionId(),
                model = model,
                startedAtMs = System.currentTimeMillis(),
                settings = settingsSnapshot()
            )
            activeDictationSession = session

            _isRecording.value = true
            _recordDurationSec.value = 0
            _currentLiveTranscription.value = repository.getString(R.string.dictation_listening_prompt)
            resetWaveform()

            launch(Dispatchers.IO) { repository.preloadModel(model.id) }

            // Start duration timer
            timerJob?.cancel()
            timerJob = launch {
                while (isActive && _isRecording.value) {
                    delay(1.seconds)
                    _recordDurationSec.value += 1
                }
            }

            try {
                // Mark ownership before starting the reader: an immediate hardware/read failure
                // may otherwise notify us before startRecording returns.
                ownsRecorderSession = true
                val started = audioRecorder.startRecording(
                    scope = viewModelScope,
                    onRmsChanged = { amplitude -> pushWaveform(amplitude) },
                    onRecordingError = { error ->
                        viewModelScope.launch {
                            if (ownsRecorderSession && isCurrentDictation(session)) {
                                ownsRecorderSession = false
                                timerJob?.cancel()
                                timerJob = null
                                _isRecording.value = false
                                _currentLiveTranscription.value = error.message ?: repository.getString(R.string.dictation_mic_failed)
                                _liveWaveform.value = emptyList()
                                activeDictationSession = null
                            }
                        }
                    }
                )
                if (!started) {
                    ownsRecorderSession = false
                    timerJob?.cancel()
                    timerJob = null
                    _isRecording.value = false
                    _currentLiveTranscription.value = repository.getString(R.string.dictation_mic_unavailable)
                    _liveWaveform.value = emptyList()
                    if (isCurrentDictation(session)) activeDictationSession = null
                    return@launch
                }
            } catch (e: SecurityException) {
                ownsRecorderSession = false
                timerJob?.cancel()
                timerJob = null
                _isRecording.value = false
                _currentLiveTranscription.value = e.message ?: repository.getString(R.string.dictation_mic_denied)
                _liveWaveform.value = emptyList()
                if (isCurrentDictation(session)) activeDictationSession = null
            }
        }
    }

    private fun stopRecordingAndTranscribe() {
        if (!_isRecording.value) return

        val session = activeDictationSession ?: return
        val trace = if (BuildConfig.STOP_TO_TEXT_TRACE_ENABLED) StopToTextTrace.start("in_app") else null
        trace?.point("stop_received")

        timerJob?.cancel()
        timerJob = null
        _isRecording.value = false
        pushFinalWaveformSnapshot()

        viewModelScope.launch {
            val recorderStop = trace?.begin("recorder_stop_total")
            val samples = if (ownsRecorderSession) audioRecorder.stopRecording(trace) else FloatArray(0)
            trace?.end(recorderStop)
            ownsRecorderSession = false
            val finalDuration = ((System.currentTimeMillis() - session.startedAtMs) / 1000)
                .toInt().coerceAtLeast(1)

            if (samples.isEmpty()) {
                if (isCurrentDictation(session)) {
                    _currentLiveTranscription.value = repository.getString(R.string.dictation_no_audio_captured)
                    _liveWaveform.value = emptyList()
                    activeDictationSession = null
                }
                trace?.finish(session.model.id, "empty_capture")
                return@launch
            }

            repository.liveModelError(session.model.id, samples.size)?.let { error ->
                if (isCurrentDictation(session)) {
                    _currentLiveTranscription.value = error
                    _liveWaveform.value = emptyList()
                    activeDictationSession = null
                }
                trace?.finish(session.model.id, "request_rejected")
                return@launch
            }

            _currentLiveTranscription.value = repository.inferenceRunningLabel()

            dictationJob = launch(Dispatchers.Default) {
            var traceOutcome = "failed"
            try {
            if (!isCurrentDictation(session)) return@launch
            val model = session.model
            if (!model.isDownloaded) {
                withContext(Dispatchers.Main) {
                    if (isCurrentDictation(session)) {
                        _currentLiveTranscription.value = repository.getString(R.string.dictation_model_unavailable)
                        _liveWaveform.value = emptyList()
                        activeDictationSession = null
                    }
                }
                traceOutcome = "model_unavailable"
                return@launch
            }

            val rawOutput = repository.transcribeAudio(samples, model.id, trace)
            trace?.point("transcript_available")

            if (!isCurrentDictation(session)) return@launch

            if (rawOutput.isEmpty()) {
                withContext(Dispatchers.Main) {
                    if (isCurrentDictation(session)) {
                        _currentLiveTranscription.value = repository.getString(R.string.dictation_no_speech_detected)
                        _liveWaveform.value = emptyList()
                        activeDictationSession = null
                    }
                }
                traceOutcome = "empty_transcript"
                return@launch
            }

            val postProcess = trace?.begin("text_postprocess")
            val processedText = try {
                repository.postProcessText(
                    text = rawOutput,
                    smartPunctuation = session.settings.smartPunctuation,
                    autoCapitalize = session.settings.autoCapitalize,
                    applyDict = session.settings.applyDictionary,
                    useAiPolisher = session.settings.useAiPolisher,
                    cleanupMode = session.settings.cleanupMode,
                    modelId = model.id
                )
            } finally {
                trace?.end(postProcess)
            }
            trace?.point("processed_text_ready")

            if (!isCurrentDictation(session)) return@launch

            val wordCount = processedText.split(REGEX_WORD_SPLIT).count { it.isNotBlank() }
            val calcDuration = if (finalDuration > 0) finalDuration else 1
            val calculatedWpm = (wordCount.toFloat() / (calcDuration.toFloat() / 60f))

            val persistence = trace?.begin("history_and_stats_persistence")
            try {
                repository.insertStat(
                    DictationStat(
                        wordCount = wordCount,
                        durationSec = finalDuration,
                        wpm = calculatedWpm
                    )
                )

                repository.insertHistory(
                    TranscriptionHistory(
                        text = processedText,
                        durationSec = finalDuration,
                        modelUsed = model.name,
                        type = "dictation"
                    )
                )
            } finally {
                trace?.end(persistence)
            }

            withContext(Dispatchers.Main) {
                if (isCurrentDictation(session)) {
                    _currentLiveTranscription.value = processedText
                    trace?.point("in_app_result_state_published")
                    _liveWaveform.value = emptyList()
                    activeDictationSession = null
                }
            }
            traceOutcome = "app_result_published"
            } catch (e: CancellationException) {
                // A cancelled session is intentionally silent: a newer session owns the UI.
                traceOutcome = "cancelled"
            } catch (e: Exception) {
                traceOutcome = "error"
                Log.e(TAG, "Dictation failed", e)
                withContext(Dispatchers.Main) {
                    if (isCurrentDictation(session)) {
                        _currentLiveTranscription.value = e.message ?: "Transcription failed. Please try again."
                        _liveWaveform.value = emptyList()
                        activeDictationSession = null
                    }
                }
            } finally {
                trace?.recordPcmIdentity(samples)
                trace?.finish(session.model.id, traceOutcome)
            }
            }
        }
    }

    private val sharedMetadataRequestId = AtomicLong(0L)
    private var sharedMetadataJob: Job? = null

    // Shared Audio Intake & Asynchronous Local Transcription
    fun setSharedAudio(context: Context, uri: Uri) {
        // A newly shared file invalidates all callbacks from the prior file.
        stopSharedTranscription()
        sharedMetadataJob?.cancel()
        val requestId = sharedMetadataRequestId.incrementAndGet()
        val defaultName = repository.getString(R.string.shared_audio_default_name)
        val unknownSize = repository.getString(R.string.shared_audio_unknown_size)
        _sharedAudioUri.value = uri
        _sharedAudioName.value = defaultName
        _sharedAudioSize.value = unknownSize
        _sharedResultText.value = ""
        _sharedProgress.value = 0f
        _sharedStatusText.value = repository.getString(R.string.shared_audio_loaded)

        val appContext = context.applicationContext
        sharedMetadataJob = viewModelScope.launch(Dispatchers.IO) {
            var resolvedName = defaultName
            var resolvedSize = unknownSize
            var permissionExpired = false
            try {
                appContext.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                            cursor.getString(nameIndex)?.takeIf { it.isNotBlank() }?.let {
                                resolvedName = it
                            }
                        }
                        if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                            val sizeBytes = cursor.getLong(sizeIndex)
                            if (sizeBytes > 0L) {
                                resolvedSize = formatFileSize(sizeBytes)
                            }
                        }
                    }
                }
            } catch (_: SecurityException) {
                permissionExpired = true
            } catch (e: Exception) {
                Log.w(TAG, "Failed to query shared audio metadata for $uri", e)
            }
            withContext(Dispatchers.Main.immediate) {
                if (sharedMetadataRequestId.get() != requestId || _sharedAudioUri.value != uri) {
                    return@withContext
                }
                _sharedAudioName.value = resolvedName
                _sharedAudioSize.value = resolvedSize
                if (permissionExpired) {
                    _sharedStatusText.value = repository.getString(R.string.shared_audio_permission_expired)
                }
            }
        }
    }

    private var sharedTranscriptionJob: Job? = null

    fun startSharedTranscription() {
        cancelCpuCalibration()
        val uri = _sharedAudioUri.value ?: return
        val model = selectedModel.value ?: return
        if (!model.isDownloaded) return
        val session = SharedTranscriptionSession(
            id = newSessionId(),
            uri = uri,
            fileName = _sharedAudioName.value,
            model = model,
            settings = settingsSnapshot()
        )

        _isSharedTranscribing.value = true
        _sharedProgress.value = 0.05f
        _sharedResultText.value = ""
        _sharedStatusText.value = repository.getString(R.string.shared_audio_preparing)

        sharedTranscriptionJob?.cancel()
        activeSharedSession = session
        sharedTranscriptionJob = viewModelScope.launch(Dispatchers.Default) {
            try {
                val result = repository.transcribeSharedFile(session.uri, session.model.id) { prog, status ->
                    if (isCurrentShared(session)) {
                        _sharedProgress.value = prog.coerceIn(0f, 1f)
                        _sharedStatusText.value = status
                    }
                }

                if (!isCurrentShared(session)) return@launch

                if (result.startsWith("Error:")) {
                    withContext(Dispatchers.Main) {
                        if (isCurrentShared(session)) {
                            _sharedProgress.value = 0f
                            _sharedStatusText.value = result
                            _sharedResultText.value = result
                            _isSharedTranscribing.value = false
                            activeSharedSession = null
                        }
                    }
                    return@launch
                }

                val processedResult = repository.postProcessText(
                    text = result,
                    smartPunctuation = session.settings.smartPunctuation,
                    autoCapitalize = session.settings.autoCapitalize,
                    applyDict = session.settings.applyDictionary,
                    useAiPolisher = session.settings.useAiPolisher,
                    cleanupMode = session.settings.cleanupMode
                )

                if (!isCurrentShared(session)) return@launch

                repository.insertHistory(
                    TranscriptionHistory(
                        text = processedResult,
                        durationSec = 0,
                        modelUsed = session.model.name,
                        type = "shared_file",
                        fileName = session.fileName
                    )
                )

                withContext(Dispatchers.Main) {
                    if (isCurrentShared(session)) {
                        _sharedProgress.value = 1.0f
                        _sharedStatusText.value = repository.getString(R.string.shared_audio_completed)
                        _sharedResultText.value = processedResult
                        _isSharedTranscribing.value = false
                        activeSharedSession = null
                    }
                }
            } catch (e: CancellationException) {
                withContext(Dispatchers.Main) {
                    if (isCurrentShared(session)) {
                        _isSharedTranscribing.value = false
                        _sharedProgress.value = 0f
                        _sharedStatusText.value = repository.getString(R.string.shared_audio_stopped)
                        activeSharedSession = null
                    }
                }
            } catch (e: SecurityException) {
                Log.w(TAG, "Shared URI permission expired during transcription", e)
                withContext(Dispatchers.Main) {
                    if (isCurrentShared(session)) {
                        _isSharedTranscribing.value = false
                        _sharedProgress.value = 0f
                        _sharedStatusText.value = repository.getString(R.string.shared_audio_permission_expired)
                        activeSharedSession = null
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Shared transcription failed", e)
                withContext(Dispatchers.Main) {
                    if (isCurrentShared(session)) {
                        _isSharedTranscribing.value = false
                        _sharedProgress.value = 0f
                        _sharedStatusText.value = repository.getString(R.string.shared_audio_failed)
                        activeSharedSession = null
                    }
                }
            }
        }
    }

    fun stopSharedTranscription() {
        activeSharedSession = null
        sharedTranscriptionJob?.cancel()
        sharedTranscriptionJob = null
        _isSharedTranscribing.value = false
        _sharedProgress.value = 0f
        _sharedStatusText.value = repository.getString(R.string.shared_audio_stopped)
    }

    fun clearSharedFile() {
        stopSharedTranscription()
        _sharedAudioUri.value = null
        _sharedAudioName.value = ""
        _sharedAudioSize.value = ""
        _sharedStatusText.value = ""
        _sharedResultText.value = ""
        _sharedProgress.value = 0f
    }

    fun loadHistoryDraft(text: String) {
        _currentLiveTranscription.value = text
    }

    fun clearLiveTranscription() {
        _currentLiveTranscription.value = ""
    }

    suspend fun exportHistoryToFile(context: Context): Uri? = withContext(Dispatchers.IO) {
        val history = repository.getAllHistoryForExport()
        if (history.isEmpty()) return@withContext null
        val nowMs = System.currentTimeMillis()
        val exportText = buildTranscriptionHistoryExport(history, nowMs)
        val exportsDir = File(context.cacheDir, "exports").apply { mkdirs() }
        // Prune stale export files older than 24 hours so cache stays bounded
        val cutoffMs = nowMs - 86_400_000L
        exportsDir.listFiles()?.forEach { stale ->
            if (stale.isFile && stale.lastModified() < cutoffMs) stale.delete()
        }
        val exportFile = File(exportsDir, "vozlocal-history-$nowMs.md")
        exportFile.writeText(exportText, Charsets.UTF_8)
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", exportFile)
    }

    private fun formatFileSize(bytes: Long): String {
        if (bytes <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB")
        val digitGroups = (log10(bytes.toDouble()) / log10(1024.0)).toInt()
        return String.format(Locale.US, "%.1f %s", bytes / 1024.0.pow(digitGroups.toDouble()), units[digitGroups])
    }

    private var lastWaveformEmitTimeMs = 0L

    internal fun resetWaveform(currentTimeMs: Long = System.currentTimeMillis()) {
        synchronized(waveformBuffer) {
            waveformBuffer.fill(0.05f)
            waveformSize = 25
            waveformWrite = 0
            lastWaveformEmitTimeMs = currentTimeMs
            _liveWaveform.value = snapshotWaveform()
        }
    }

    internal fun pushWaveform(amplitude: Float, currentTimeMs: Long = System.currentTimeMillis()) {
        synchronized(waveformBuffer) {
            waveformBuffer[waveformWrite] = amplitude
            waveformWrite = (waveformWrite + 1) % waveformBuffer.size
            if (waveformSize < waveformBuffer.size) waveformSize++
            if (currentTimeMs - lastWaveformEmitTimeMs >= WAVEFORM_THROTTLE_MS) {
                lastWaveformEmitTimeMs = currentTimeMs
                _liveWaveform.value = snapshotWaveform()
            }
        }
    }

    internal fun pushFinalWaveformSnapshot(currentTimeMs: Long = System.currentTimeMillis()) {
        synchronized(waveformBuffer) {
            lastWaveformEmitTimeMs = currentTimeMs
            _liveWaveform.value = snapshotWaveform()
        }
    }

    private fun snapshotWaveform(): List<Float> {
        val snapshot = ArrayList<Float>(waveformSize)
        var idx = if (waveformSize < waveformBuffer.size) 0 else waveformWrite
        repeat(waveformSize) {
            snapshot.add(waveformBuffer[idx])
            idx = (idx + 1) % waveformBuffer.size
        }
        return snapshot
    }

    override fun onCleared() {
        if (ownsRecorderSession) {
            viewModelScope.launch(NonCancellable) { audioRecorder.discardRecording() }
            ownsRecorderSession = false
        }
        super.onCleared()
    }
}

internal fun buildTranscriptionHistoryExport(
    history: List<TranscriptionHistory>,
    nowMs: Long = System.currentTimeMillis()
): String {
    val sb = StringBuilder()
    sb.append("# VozLocal Transcription History\n\n")
    sb.append("Exported on ${formatShortDateTime(nowMs)}\n\n")
    sb.append("Total items: ${history.size}\n\n")
    sb.append("---\n\n")
    for (item in history) {
        val date = formatShortDateTime(item.timestamp)
        val typeLabel = if (item.type == "shared_file") "Shared File" else "Live Dictation"
        sb.append("## $date · $typeLabel\n\n")
        if (!item.fileName.isNullOrBlank()) {
            sb.append("- **File:** ${item.fileName}\n")
        }
        sb.append("- **Model:** ${item.modelUsed}\n")
        if (item.durationSec > 0) {
            sb.append("- **Duration:** ${item.durationSec}s\n")
        }
        sb.append("\n${item.text.trim()}\n\n")
        sb.append("---\n\n")
    }
    return sb.toString()
}
