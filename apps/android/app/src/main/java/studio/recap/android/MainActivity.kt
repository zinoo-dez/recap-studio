package studio.recap.android

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.util.UnstableApi
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import studio.recap.android.data.YouTubeDownloader
import studio.recap.android.media.HardwareMediaEngine
import studio.recap.android.media.RecapExportWorker
import studio.recap.android.media.ThermalMonitor
import studio.recap.android.security.AndroidKeystoreSecretStore
import studio.recap.android.ui.ExportUiState
import studio.recap.android.ui.RecapStudioScreen
import studio.recap.android.ui.RecapStudioTheme
import studio.recap.android.ui.RecapViewModel

@UnstableApi
class MainActivity : ComponentActivity() {

    private lateinit var mediaEngine: HardwareMediaEngine
    private lateinit var thermalMonitor: ThermalMonitor
    private val youTubeDownloader = YouTubeDownloader()
    private var youTubeJob: Job? = null

    private val viewModel: RecapViewModel by viewModels {
        RecapViewModel.Factory(AndroidKeystoreSecretStore(applicationContext))
    }

    private val openMovieLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            inspectSelectedMovie(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        mediaEngine = HardwareMediaEngine(applicationContext)
        thermalMonitor = ThermalMonitor(applicationContext)

        observeThermalStatus()
        observeExportProgress()

        setContent {
            val state by viewModel.uiState.collectAsStateWithLifecycle()
            SideEffect {
                val style = if (state.isDarkTheme) {
                    SystemBarStyle.dark(Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                }
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
            }
            RecapStudioTheme(darkTheme = state.isDarkTheme) {
                RecapStudioScreen(
                    state = state,
                    onPickLocalMovie = { openMovieLauncher.launch(arrayOf("video/*")) },
                    onYouTubeInputChange = viewModel::onYouTubeInputChange,
                    onValidateYouTube = ::loadYouTubeVideo,
                    onCancelYouTube = ::cancelYouTubeDownload,
                    onSelectPartCount = viewModel::setPartCount,
                    onSelectAspectRatio = viewModel::setAspectRatio,
                    onSelectQuality = viewModel::setQuality,
                    onSelectRecapMode = viewModel::setRecapMode,
                    onToggleAiNarration = viewModel::setAiNarrationEnabled,
                    onSelectVoice = viewModel::setBurmeseVoice,
                    onTogglePartBadge = viewModel::setPartBadgeEnabled,
                    onSaveApiKey = viewModel::saveGeminiApiKey,
                    onClearApiKey = viewModel::clearGeminiApiKey,
                    onToggleTheme = viewModel::toggleTheme,
                    onStartExport = ::enqueueLocalVirtualExport,
                    onCancelExport = ::cancelLocalExport,
                )
            }
        }
    }

    private fun inspectSelectedMovie(uri: Uri) {
        viewModel.setInspectingVideo(true)
        lifecycleScope.launch {
            runCatching { mediaEngine.inspectVideoMetadata(uri) }
                .onSuccess { viewModel.onVideoSelected(it) }
                .onFailure { viewModel.onVideoInspectFailed(it.message ?: "unreadable media") }
        }
    }

    private fun loadYouTubeVideo() {
        val validated = viewModel.validateYouTubeLink() ?: return
        youTubeJob?.cancel()
        viewModel.onYouTubeDownloadStarted()
        youTubeJob = lifecycleScope.launch {
            val result = youTubeDownloader.downloadVideo(
                context = applicationContext,
                validated = validated,
                onMetadataLoaded = { info ->
                    viewModel.onYouTubeMetadataLoaded(info.title, info.authorName)
                },
                onProgress = { pct ->
                    viewModel.onYouTubeDownloadProgress(pct)
                },
            )
            result.fold(
                onSuccess = { downloaded ->
                    runCatching { mediaEngine.inspectVideoMetadata(downloaded.fileUri) }
                        .onSuccess { meta ->
                            viewModel.onVideoSelected(
                                meta.copy(
                                    displayName = downloaded.title,
                                    fileSizeBytes = downloaded.fileSizeBytes.coerceAtLeast(meta.fileSizeBytes),
                                ),
                            )
                        }
                        .onFailure { err ->
                            viewModel.onYouTubeDownloadFailed(err.message ?: "Failed to inspect downloaded MP4")
                        }
                },
                onFailure = { err ->
                    viewModel.onYouTubeDownloadFailed(err.message ?: "YouTube download failed")
                },
            )
        }
    }

    private fun cancelYouTubeDownload() {
        youTubeJob?.cancel()
        youTubeJob = null
        viewModel.onYouTubeDownloadCancelled()
    }

    private fun observeThermalStatus() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                thermalMonitor.observeThermalState().collect { thermal ->
                    viewModel.updateThermalState(thermal)
                }
            }
        }
    }

    private fun observeExportProgress() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                WorkManager.getInstance(applicationContext)
                    .getWorkInfosForUniqueWorkFlow(RecapExportWorker.UNIQUE_WORK_NAME)
                    .collect { infos ->
                        val info = infos.firstOrNull() ?: return@collect
                        when (info.state) {
                            WorkInfo.State.ENQUEUED,
                            WorkInfo.State.RUNNING -> {
                                val pct = info.progress.getInt(RecapExportWorker.KEY_PROGRESS_PERCENT, 0)
                                val part = info.progress.getInt(RecapExportWorker.KEY_CURRENT_PART, 1)
                                val total = info.progress.getInt(
                                    RecapExportWorker.KEY_TOTAL_PARTS,
                                    viewModel.uiState.value.partCount,
                                )
                                viewModel.updateExportState(ExportUiState.Running(pct, part, total))
                            }

                            WorkInfo.State.SUCCEEDED -> {
                                val dir = info.outputData.getString(RecapExportWorker.KEY_OUTPUT_DIR).orEmpty()
                                val total = info.outputData.getInt(
                                    RecapExportWorker.KEY_TOTAL_PARTS,
                                    viewModel.uiState.value.partCount,
                                )
                                viewModel.updateExportState(ExportUiState.Succeeded(dir, total))
                            }

                            WorkInfo.State.FAILED -> {
                                val err = info.outputData.getString(RecapExportWorker.KEY_ERROR)
                                    ?: "Export failed"
                                viewModel.updateExportState(ExportUiState.Failed(err))
                            }

                            WorkInfo.State.CANCELLED -> {
                                viewModel.updateExportState(ExportUiState.Idle)
                            }

                            WorkInfo.State.BLOCKED -> Unit
                        }
                    }
            }
        }
    }

    private fun enqueueLocalVirtualExport() {
        val state = viewModel.uiState.value
        val video = state.selectedVideo ?: return

        val constraints = Constraints.Builder()
            .setRequiresBatteryNotLow(true)
            .build()

        val request = OneTimeWorkRequestBuilder<RecapExportWorker>()
            .setConstraints(constraints)
            .setInputData(
                workDataOf(
                    RecapExportWorker.KEY_SOURCE_URI to video.uriString,
                    RecapExportWorker.KEY_MOVIE_TITLE to video.displayName.substringBeforeLast('.'),
                    RecapExportWorker.KEY_DURATION_MS to video.durationMs,
                    RecapExportWorker.KEY_PART_COUNT to state.partCount,
                    RecapExportWorker.KEY_ASPECT_RATIO to state.aspectRatio.name,
                    RecapExportWorker.KEY_QUALITY to state.quality.name,
                    RecapExportWorker.KEY_MUTE_SOURCE_AUDIO to state.aiNarrationEnabled,
                ),
            )
            .build()

        WorkManager.getInstance(applicationContext)
            .enqueueUniqueWork(
                RecapExportWorker.UNIQUE_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request,
            )
    }

    private fun cancelLocalExport() {
        WorkManager.getInstance(applicationContext)
            .cancelUniqueWork(RecapExportWorker.UNIQUE_WORK_NAME)
        viewModel.updateExportState(ExportUiState.Idle)
    }
}
