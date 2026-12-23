package studio.recap.android.media

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import androidx.core.app.NotificationCompat
import androidx.media3.common.util.UnstableApi
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import studio.recap.android.core.AspectRatio
import studio.recap.android.core.ExportQuality
import studio.recap.android.core.RecapCoreBridge
import studio.recap.android.data.GeminiRecapClient
import studio.recap.android.security.AndroidKeystoreSecretStore
import java.io.File

/**
 * Durable background WorkManager worker for local 4K Virtual Splitting export via Media3 Transformer.
 * - Promotes to Android 14+ Foreground Service (`FOREGROUND_SERVICE_TYPE_DATA_SYNC`) for Doze resilience.
 * - Automatically yields/retries (`Result.retry()`) if the device enters severe thermal throttling.
 * - Writes MP4 parts + Myanmar Unicode `.srt` sidecars into app-scoped `Movies/RecapStudio/`.
 */
@UnstableApi
class RecapExportWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val engine = HardwareMediaEngine(applicationContext)
        if (engine.checkThermalState() == ThermalState.THROTTLE_REQUIRED) {
            return Result.retry()
        }

        val sourceUriStr = inputData.getString(KEY_SOURCE_URI) ?: return Result.failure(
            workDataOf(KEY_ERROR to "Missing source video URI"),
        )
        val title = inputData.getString(KEY_MOVIE_TITLE) ?: "recap_movie"
        val durationMs = inputData.getLong(KEY_DURATION_MS, 0L)
        val partCount = inputData.getInt(KEY_PART_COUNT, 1).coerceIn(1, 50)
        val aspectName = inputData.getString(KEY_ASPECT_RATIO) ?: AspectRatio.PORTRAIT_9X16.name
        val qualityName = inputData.getString(KEY_QUALITY) ?: ExportQuality.P720.name
        val muteAudio = inputData.getBoolean(KEY_MUTE_SOURCE_AUDIO, false)

        val aspect = runCatching { AspectRatio.valueOf(aspectName) }.getOrDefault(AspectRatio.PORTRAIT_9X16)
        val quality = runCatching { ExportQuality.valueOf(qualityName) }.getOrDefault(ExportQuality.P720)
        val sourceUri = Uri.parse(sourceUriStr)

        val resolvedDurationMs = if (durationMs > 0L) {
            durationMs
        } else {
            runCatching { engine.inspectVideoMetadata(sourceUri).durationMs }.getOrDefault(60_000L)
        }

        val outputDir = resolveOutputDirectory(title)
        val windows = RecapCoreBridge.buildPartWindows(resolvedDurationMs, partCount)
        val geminiApiKey = if (muteAudio) {
            runCatching { AndroidKeystoreSecretStore(applicationContext).loadGeminiApiKey() }.getOrNull()
        } else {
            null
        }
        val geminiClient = GeminiRecapClient()
        var rollingSummary = ""
        val masterScript = StringBuilder("# $title — Burmese Movie Recap Script\n\n")

        runCatching { setForeground(createForegroundInfo(0, windows.size)) }

        for ((idx, window) in windows.withIndex()) {
            if (isStopped) return Result.failure(workDataOf(KEY_ERROR to "Export cancelled"))
            if (engine.checkThermalState() == ThermalState.THROTTLE_REQUIRED) {
                return Result.retry()
            }

            val progressPct = ((idx * 100) / windows.size).coerceIn(0, 99)
            setProgress(
                workDataOf(
                    KEY_PROGRESS_PERCENT to progressPct,
                    KEY_CURRENT_PART to window.partNumber,
                    KEY_TOTAL_PARTS to windows.size,
                ),
            )
            runCatching { setForeground(createForegroundInfo(window.partNumber, windows.size)) }

            val generatedNarration = if (!geminiApiKey.isNullOrBlank()) {
                geminiClient.generateBurmesePartScript(
                    apiKey = geminiApiKey,
                    movieTitle = title,
                    window = window,
                    previousSummary = rollingSummary,
                ).getOrNull()?.also { partScript ->
                    if (partScript.storySummary.isNotBlank()) {
                        rollingSummary = partScript.storySummary
                    }
                }?.let { partScript ->
                    listOf(partScript.hook, partScript.narration)
                        .filter { it.isNotBlank() }
                        .joinToString("\n")
                }
            } else {
                null
            }

            val plan = RecapCoreBridge.buildVirtualPartPlan(
                title = title,
                window = window,
                muteSourceAudio = muteAudio,
                narrationText = generatedNarration,
            )
            val partTag = window.partNumber.toString().padStart(2, '0')
            val mp4File = File(outputDir, "recap_part_$partTag.mp4")
            val srtFile = File(outputDir, "recap_part_$partTag.srt")

            val composition = engine.buildLocalRecapComposition(
                sourceUri = sourceUri,
                plan = plan,
                aspectRatio = aspect,
                quality = quality,
            )

            try {
                engine.exportComposition(composition, mp4File.absolutePath)
                srtFile.writeText(plan.subtitleContent, Charsets.UTF_8)
                masterScript.append("## Part ${window.partNumber}/${windows.size} (${RecapCoreBridge.formatDuration(window.startMs)} - ${RecapCoreBridge.formatDuration(window.endMs)})\n")
                masterScript.append(plan.timeline.segments.firstOrNull()?.narrationText.orEmpty()).append("\n\n")
            } catch (e: Exception) {
                return Result.failure(
                    workDataOf(KEY_ERROR to "Part ${window.partNumber} failed: ${e.message ?: "unknown"}"),
                )
            }
        }

        runCatching {
            File(outputDir, "recap_script_full.md").writeText(masterScript.toString(), Charsets.UTF_8)
        }

        setProgress(
            workDataOf(
                KEY_PROGRESS_PERCENT to 100,
                KEY_CURRENT_PART to windows.size,
                KEY_TOTAL_PARTS to windows.size,
            ),
        )

        return Result.success(
            workDataOf(
                KEY_OUTPUT_DIR to outputDir.absolutePath,
                KEY_TOTAL_PARTS to windows.size,
            ),
        )
    }

    private fun resolveOutputDirectory(title: String): File {
        val baseDir = applicationContext.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
            ?: applicationContext.filesDir
        val safeTitle = title
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .take(48)
            .ifBlank { "recap_export" }
        return File(File(baseDir, "RecapStudio"), safeTitle).apply { mkdirs() }
    }

    private fun createForegroundInfo(currentPart: Int, totalParts: Int): ForegroundInfo {
        ensureNotificationChannel()
        val statusText = if (currentPart == 0) {
            "Preparing 4K Virtual Splitting..."
        } else {
            "Exporting Part $currentPart / $totalParts (Hardware MediaCodec)"
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setContentTitle("RecapStudio Export")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(totalParts, currentPart, currentPart == 0)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "RecapStudio Video Export",
                NotificationManager.IMPORTANCE_LOW,
            )
            nm.createNotificationChannel(channel)
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "recap_local_virtual_export"
        const val KEY_SOURCE_URI = "source_uri"
        const val KEY_MOVIE_TITLE = "movie_title"
        const val KEY_DURATION_MS = "duration_ms"
        const val KEY_PART_COUNT = "part_count"
        const val KEY_ASPECT_RATIO = "aspect_ratio"
        const val KEY_QUALITY = "quality"
        const val KEY_MUTE_SOURCE_AUDIO = "mute_source_audio"
        const val KEY_PROGRESS_PERCENT = "progress_percent"
        const val KEY_CURRENT_PART = "current_part"
        const val KEY_TOTAL_PARTS = "total_parts"
        const val KEY_OUTPUT_DIR = "output_dir"
        const val KEY_ERROR = "error"

        private const val CHANNEL_ID = "recap_export_channel"
        private const val NOTIFICATION_ID = 4107
    }
}
