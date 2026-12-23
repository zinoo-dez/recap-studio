package studio.recap.android.ui

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import studio.recap.android.core.AspectRatio
import studio.recap.android.core.BurmeseVoice
import studio.recap.android.core.ExportQuality
import studio.recap.android.core.PartWindow
import studio.recap.android.core.RecapCoreBridge
import studio.recap.android.core.RecapMode
import studio.recap.android.core.ValidatedYouTubeUrl
import studio.recap.android.core.YouTubeUrlValidator
import studio.recap.android.data.YouTubeRecapPart
import studio.recap.android.media.ThermalState
import studio.recap.android.media.VideoMetadata
import studio.recap.android.security.SecretStore

@Immutable
sealed interface ExportUiState {
    data object Idle : ExportUiState
    data class Running(
        val percent: Int,
        val currentPart: Int,
        val totalParts: Int,
        val stageLabel: String = "",
        val elapsedSeconds: Int = 0,
    ) : ExportUiState

    data class Succeeded(
        val outputDir: String,
        val totalParts: Int,
    ) : ExportUiState

    data class Failed(val message: String) : ExportUiState
}

@Immutable
data class RecapUiState(
    val isDarkTheme: Boolean = true,
    val isInspectingVideo: Boolean = false,
    val selectedVideo: VideoMetadata? = null,
    val youtubeInput: String = "",
    val validatedYouTube: ValidatedYouTubeUrl? = null,
    val youtubeTitle: String? = null,
    val youtubeAuthor: String? = null,
    val isDownloadingYouTube: Boolean = false,
    val isAnalyzingYouTube: Boolean = false,
    val youtubeDownloadPercent: Int = 0,
    val youtubeRecapParts: List<YouTubeRecapPart> = emptyList(),
    val youtubeError: String? = null,
    val partCount: Int = 5,
    val recommendedPartCount: Int = 5,
    val aspectRatio: AspectRatio = AspectRatio.PORTRAIT_9X16,
    val quality: ExportQuality = ExportQuality.P720,
    val recapMode: RecapMode = RecapMode.FULL_PART,
    val aiNarrationEnabled: Boolean = true,
    val burmeseVoice: BurmeseVoice = BurmeseVoice.NILAR,
    val partBadgeEnabled: Boolean = true,
    val hasSavedGeminiKey: Boolean = false,
    val thermalState: ThermalState = ThermalState.NOMINAL,
    val exportState: ExportUiState = ExportUiState.Idle,
    val statusBanner: String? = null,
) {
    val activeDurationMs: Long
        get() = selectedVideo?.durationMs ?: 0L

    val partWindows: List<PartWindow>
        get() = if (activeDurationMs > 0L) {
            RecapCoreBridge.buildPartWindows(activeDurationMs, partCount)
        } else {
            emptyList()
        }

    val perPartDurationMs: Long
        get() = if (activeDurationMs > 0L) activeDurationMs / partCount.coerceAtLeast(1) else 0L

    val canStartExport: Boolean
        get() = (selectedVideo != null || validatedYouTube != null) &&
            thermalState != ThermalState.THROTTLE_REQUIRED &&
            exportState !is ExportUiState.Running &&
            !isDownloadingYouTube &&
            !isAnalyzingYouTube
}

class RecapViewModel(
    private val secretStore: SecretStore,
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        RecapUiState(hasSavedGeminiKey = secretStore.hasGeminiApiKey()),
    )
    val uiState: StateFlow<RecapUiState> = _uiState.asStateFlow()

    fun toggleTheme() {
        _uiState.update { it.copy(isDarkTheme = !it.isDarkTheme) }
    }

    fun setInspectingVideo(inspecting: Boolean) {
        _uiState.update { it.copy(isInspectingVideo = inspecting) }
    }

    fun onVideoSelected(metadata: VideoMetadata) {
        val recommended = RecapCoreBridge.recommendPartCount(metadata.durationMs)
        _uiState.update {
            it.copy(
                isInspectingVideo = false,
                selectedVideo = metadata,
                recommendedPartCount = recommended,
                partCount = recommended,
                exportState = ExportUiState.Idle,
                statusBanner = null,
            )
        }
    }

    fun onVideoInspectFailed(reason: String) {
        _uiState.update {
            it.copy(
                isInspectingVideo = false,
                statusBanner = "Video inspect failed: $reason",
            )
        }
    }

    fun onYouTubeInputChange(value: String) {
        _uiState.update { current ->
            val nextExport = if (current.exportState is ExportUiState.Failed) ExportUiState.Idle else current.exportState
            current.copy(
                youtubeInput = value,
                youtubeError = null,
                exportState = nextExport,
            )
        }
    }

    fun validateYouTubeLink(): ValidatedYouTubeUrl? {
        val raw = _uiState.value.youtubeInput
        val result = YouTubeUrlValidator.validate(raw)
        return result.fold(
            onSuccess = { valid ->
                _uiState.update {
                    it.copy(
                        validatedYouTube = valid,
                        youtubeError = null,
                        youtubeTitle = null,
                        youtubeAuthor = null,
                    )
                }
                valid
            },
            onFailure = { err ->
                _uiState.update {
                    it.copy(
                        validatedYouTube = null,
                        isDownloadingYouTube = false,
                        youtubeError = err.message ?: "Invalid YouTube URL",
                    )
                }
                null
            },
        )
    }

    fun onYouTubeDownloadStarted() {
        _uiState.update {
            it.copy(
                isDownloadingYouTube = true,
                youtubeDownloadPercent = 0,
                youtubeError = null,
                statusBanner = "YouTube ဗီဒီယို အချက်အလက် ဆွဲယူနေပါသည်...",
            )
        }
    }

    fun onYouTubeMetadataLoaded(title: String, author: String) {
        _uiState.update {
            it.copy(
                isDownloadingYouTube = false,
                youtubeTitle = title.ifBlank { null },
                youtubeAuthor = author.ifBlank { null },
                youtubeError = null,
                statusBanner = "YouTube ready (Gemini Native Mode • Sign-in မလိုပါ)",
            )
        }
    }

    fun onYouTubeAnalysisStarted(partCount: Int) {
        _uiState.update {
            it.copy(
                isDownloadingYouTube = false,
                isAnalyzingYouTube = true,
                youtubeError = null,
                statusBanner = null,
                exportState = ExportUiState.Running(
                    percent = -1,
                    currentPart = 1,
                    totalParts = partCount,
                    stageLabel = "Gemini AI ချိတ်ဆက်နေပါသည်...",
                    elapsedSeconds = 0,
                ),
            )
        }
    }

    fun onYouTubeAnalysisAttempt(model: String, partCount: Int) {
        _uiState.update { current ->
            val elapsed = (current.exportState as? ExportUiState.Running)?.elapsedSeconds ?: 0
            current.copy(
                isAnalyzingYouTube = true,
                exportState = ExportUiState.Running(
                    percent = -1,
                    currentPart = 1,
                    totalParts = partCount,
                    stageLabel = "Gemini ($model) ကြည့်ရှုနေသည်...",
                    elapsedSeconds = elapsed,
                ),
            )
        }
    }

    fun onYouTubeAnalysisTick(elapsedSeconds: Int) {
        _uiState.update { current ->
            val running = current.exportState as? ExportUiState.Running ?: return@update current
            if (running.percent >= 0) return@update current
            current.copy(exportState = running.copy(elapsedSeconds = elapsedSeconds))
        }
    }

    fun onYouTubeAnalysisFailed(errorMessage: String) {
        _uiState.update {
            it.copy(
                isDownloadingYouTube = false,
                isAnalyzingYouTube = false,
                youtubeDownloadPercent = 0,
                youtubeError = errorMessage,
                exportState = ExportUiState.Failed(errorMessage),
                statusBanner = null,
            )
        }
    }

    fun onYouTubeAnalysisCancelled() {
        _uiState.update {
            it.copy(
                isDownloadingYouTube = false,
                isAnalyzingYouTube = false,
                youtubeDownloadPercent = 0,
                exportState = ExportUiState.Idle,
                statusBanner = "YouTube AI analysis stopped",
            )
        }
    }

    fun onYouTubeRecapGenerated(parts: List<YouTubeRecapPart>, outputDir: String) {
        _uiState.update {
            it.copy(
                isDownloadingYouTube = false,
                isAnalyzingYouTube = false,
                youtubeRecapParts = parts,
                youtubeError = null,
                exportState = ExportUiState.Succeeded(outputDir, parts.size),
                statusBanner = null,
            )
        }
    }

    fun onYouTubeDownloadProgress(percent: Int) {
        _uiState.update {
            it.copy(
                youtubeDownloadPercent = percent.coerceIn(0, 100),
                statusBanner = "YouTube ဗီဒီယို ဒေါင်းလုဒ်ဆွဲနေပါသည် ($percent%)...",
            )
        }
    }

    fun onYouTubeDownloadFailed(errorMessage: String) {
        _uiState.update {
            it.copy(
                isDownloadingYouTube = false,
                youtubeDownloadPercent = 0,
                youtubeError = errorMessage,
                statusBanner = null,
            )
        }
    }

    fun onYouTubeDownloadCancelled() {
        _uiState.update {
            it.copy(
                isDownloadingYouTube = false,
                youtubeDownloadPercent = 0,
                statusBanner = "YouTube download cancelled",
            )
        }
    }

    fun setPartCount(count: Int) {
        val clamped = count.coerceIn(1, 50)
        _uiState.update { it.copy(partCount = clamped) }
    }

    fun setAspectRatio(ratio: AspectRatio) {
        _uiState.update { it.copy(aspectRatio = ratio) }
    }

    fun setQuality(quality: ExportQuality) {
        _uiState.update { it.copy(quality = quality) }
    }

    fun setRecapMode(mode: RecapMode) {
        _uiState.update { it.copy(recapMode = mode) }
    }

    fun setAiNarrationEnabled(enabled: Boolean) {
        _uiState.update { it.copy(aiNarrationEnabled = enabled) }
    }

    fun setBurmeseVoice(voice: BurmeseVoice) {
        _uiState.update { it.copy(burmeseVoice = voice) }
    }

    fun setPartBadgeEnabled(enabled: Boolean) {
        _uiState.update { it.copy(partBadgeEnabled = enabled) }
    }

    fun saveGeminiApiKey(rawKey: String) {
        val trimmed = rawKey.trim()
        if (trimmed.length < 16) {
            _uiState.update { it.copy(statusBanner = "API key looks too short (min 16 chars)") }
            return
        }
        secretStore.saveGeminiApiKey(trimmed)
        _uiState.update {
            it.copy(
                hasSavedGeminiKey = true,
                statusBanner = "Gemini API key encrypted in Android Keystore",
            )
        }
    }

    fun clearGeminiApiKey() {
        secretStore.clearGeminiApiKey()
        _uiState.update {
            it.copy(
                hasSavedGeminiKey = false,
                statusBanner = "Gemini API key removed from Keystore",
            )
        }
    }

    fun updateThermalState(state: ThermalState) {
        _uiState.update { it.copy(thermalState = state) }
    }

    fun updateExportState(state: ExportUiState) {
        _uiState.update { it.copy(exportState = state) }
    }

    class Factory(private val secretStore: SecretStore) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return RecapViewModel(secretStore) as T
        }
    }
}
