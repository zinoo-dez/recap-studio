package studio.recap.android.media

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.OpenableColumns
import androidx.compose.runtime.Immutable
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import studio.recap.android.core.AspectRatio
import studio.recap.android.core.ExportQuality
import studio.recap.android.core.IngestMode
import studio.recap.android.core.RenderClip
import studio.recap.android.core.RenderPlan
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class ThermalState {
    NOMINAL,
    MODERATE,
    THROTTLE_REQUIRED,
}

@Immutable
data class VideoMetadata(
    val uriString: String,
    val displayName: String,
    val durationMs: Long,
    val fileSizeBytes: Long,
    val width: Int,
    val height: Int,
) {
    val fileSizeDisplay: String
        get() {
            val gb = fileSizeBytes / (1024.0 * 1024.0 * 1024.0)
            return if (gb >= 1.0) "%.2f GB".format(gb)
            else "%.1f MB".format(fileSizeBytes / (1024.0 * 1024.0))
        }
}

/**
 * Hardware-accelerated local Media3 Transformer (`MediaCodec`) engine for 2-5h 4K (7-12GB) files.
 * Never loads raw 4K files into heap memory; operates strictly via ContentResolver URI streams.
 */
@UnstableApi
class HardwareMediaEngine(context: Context) {
    private val appContext = context.applicationContext

    fun checkThermalState(): ThermalState {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return ThermalState.NOMINAL
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return ThermalState.NOMINAL
        return ThermalMonitor.mapStatus(pm.currentThermalStatus)
    }

    /**
     * Inspects local 4K video metadata off the Main thread using MediaMetadataRetriever + SAF OpenableColumns.
     */
    suspend fun inspectVideoMetadata(sourceUri: Uri): VideoMetadata = withContext(Dispatchers.IO) {
        var displayName = sourceUri.lastPathSegment?.substringAfterLast('/') ?: "movie.mp4"
        var sizeBytes = 0L

        appContext.contentResolver.query(
            sourceUri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) {
                    cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { displayName = it }
                }
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    sizeBytes = cursor.getLong(sizeIdx)
                }
            }
        }

        if (sizeBytes <= 0L) {
            sizeBytes = when (sourceUri.scheme?.lowercase()) {
                "file" -> sourceUri.path?.let { runCatching { File(it).length() }.getOrDefault(0L) } ?: 0L
                else -> runCatching {
                    appContext.contentResolver.openFileDescriptor(sourceUri, "r")?.use { it.statSize }
                }.getOrNull()?.coerceAtLeast(0L) ?: 0L
            }
        }

        val retriever = MediaMetadataRetriever()
        var durationMs = 0L
        var width = 1920
        var height = 1080
        try {
            retriever.setDataSource(appContext, sourceUri)
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 1920
            height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 1080
        } finally {
            runCatching { retriever.release() }
        }

        VideoMetadata(
            uriString = sourceUri.toString(),
            displayName = displayName,
            durationMs = durationMs.coerceAtLeast(1_000L),
            fileSizeBytes = sizeBytes,
            width = width,
            height = height,
        )
    }

    /**
     * Stage 1: Extracts a lightweight proxy (Audio-only ~20MB or 360p visual proxy ~60MB)
     * from a local 8GB 4K file using MediaCodec hardware decoding.
     */
    fun buildProxyEditedItem(sourceUri: Uri, mode: IngestMode): EditedMediaItem {
        val mediaItem = MediaItem.fromUri(sourceUri)
        return when (mode) {
            IngestMode.SRT_AUDIO -> EditedMediaItem.Builder(mediaItem)
                .setRemoveVideo(true)
                .build()

            IngestMode.VISUAL_PROXY -> EditedMediaItem.Builder(mediaItem)
                .setEffects(
                    Effects(
                        emptyList(),
                        listOf(Presentation.createForHeight(360)),
                    ),
                )
                .build()
        }
    }

    /**
     * Stage 3: Builds a hardware-accelerated Media3 Composition from `recap-core` RenderClips
     * applying copyright-safe horizontal flip, subtle zoom, aspect ratio framing, optional
     * burned-in Myanmar subtitle/badge OverlayEffects, and optional Burmese voiceover audio muxing.
     *
     * Never outputs a silent MP4 when no voiceover WAV is available: falls back to preserving source audio.
     */
    fun buildLocalRecapComposition(
        sourceUri: Uri,
        plan: RenderPlan,
        aspectRatio: AspectRatio,
        quality: ExportQuality = ExportQuality.P720,
        voiceoverAudioPath: String? = null,
        overlayEffects: List<Effect> = emptyList(),
    ): Composition {
        val (targetWidth, targetHeight) = aspectRatio.dimensions(quality)
        val wavFile = voiceoverAudioPath?.let(::File)?.takeIf { it.exists() && it.length() > 44L }
        val replaceWithVoiceover = wavFile != null

        val videoItems = plan.renderClips.map { clip ->
            buildEditedClip(
                sourceUri = sourceUri,
                clip = clip,
                targetWidth = targetWidth,
                targetHeight = targetHeight,
                removeOriginalAudio = replaceWithVoiceover,
                overlayEffects = overlayEffects,
            )
        }
        val videoSequence = EditedMediaItemSequence.Builder(videoItems).build()

        if (wavFile != null) {
            val wavUri = Uri.fromFile(wavFile)
            val maxDurationMs = plan.timeline.totalOutputDurationMs.coerceAtLeast(1_000L)
            val clipping = MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(0L)
                .setEndPositionMs(maxDurationMs)
                .build()
            val audioMediaItem = MediaItem.Builder()
                .setUri(wavUri)
                .setClippingConfiguration(clipping)
                .build()
            val editedAudio = EditedMediaItem.Builder(audioMediaItem)
                .setRemoveVideo(true)
                .build()
            val audioSequence = EditedMediaItemSequence.Builder(listOf(editedAudio)).build()
            return Composition.Builder(listOf(videoSequence, audioSequence)).build()
        }

        return Composition.Builder(listOf(videoSequence)).build()
    }

    private fun buildEditedClip(
        sourceUri: Uri,
        clip: RenderClip,
        targetWidth: Int,
        targetHeight: Int,
        removeOriginalAudio: Boolean,
        overlayEffects: List<Effect>,
    ): EditedMediaItem {
        val clipping = MediaItem.ClippingConfiguration.Builder()
            .setStartPositionMs(clip.sourceStartMs)
            .setEndPositionMs(clip.sourceEndMs)
            .build()

        val item = MediaItem.Builder()
            .setUri(sourceUri)
            .setClippingConfiguration(clipping)
            .build()

        val scaleX = if (clip.horizontalFlip) -clip.zoomFactor.toFloat() else clip.zoomFactor.toFloat()
        val scaleY = clip.zoomFactor.toFloat()

        val videoEffects: List<Effect> = buildList {
            add(
                ScaleAndRotateTransformation.Builder()
                    .setScale(scaleX, scaleY)
                    .build(),
            )
            add(
                Presentation.createForWidthAndHeight(
                    targetWidth,
                    targetHeight,
                    Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP,
                ),
            )
            addAll(overlayEffects)
        }

        return EditedMediaItem.Builder(item)
            .setRemoveAudio(removeOriginalAudio)
            .setEffects(Effects(emptyList(), videoEffects))
            .build()
    }

    /**
     * Runs a Media3 Transformer export on the Main looper (required by Media3) while suspending
     * the caller cleanly and supporting instant cancellation.
     */
    suspend fun exportComposition(
        composition: Composition,
        outputPath: String,
    ): ExportResult = withContext(Dispatchers.Main.immediate) {
        suspendCancellableCoroutine { cont ->
            val listener = object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    if (cont.isActive) cont.resume(exportResult)
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException,
                ) {
                    if (cont.isActive) cont.resumeWithException(exportException)
                }
            }

            val transformer = Transformer.Builder(appContext)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .addListener(listener)
                .build()

            cont.invokeOnCancellation {
                transformer.cancel()
            }

            transformer.start(composition, outputPath)
        }
    }
}
