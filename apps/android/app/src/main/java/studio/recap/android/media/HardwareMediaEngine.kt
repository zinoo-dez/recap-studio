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
     * applying copyright-safe horizontal flip, subtle zoom, aspect ratio framing, and audio muting.
     */
    fun buildLocalRecapComposition(
        sourceUri: Uri,
        plan: RenderPlan,
        aspectRatio: AspectRatio,
        quality: ExportQuality = ExportQuality.P720,
    ): Composition {
        val (targetWidth, targetHeight) = aspectRatio.dimensions(quality)
        val videoItems = plan.renderClips.map { clip ->
            buildEditedClip(sourceUri, clip, targetWidth, targetHeight)
        }
        val videoSequence = EditedMediaItemSequence.Builder(videoItems).build()
        return Composition.Builder(listOf(videoSequence)).build()
    }

    private fun buildEditedClip(
        sourceUri: Uri,
        clip: RenderClip,
        targetWidth: Int,
        targetHeight: Int,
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

        val videoEffects: List<Effect> = listOf(
            ScaleAndRotateTransformation.Builder()
                .setScale(scaleX, scaleY)
                .build(),
            Presentation.createForWidthAndHeight(
                targetWidth,
                targetHeight,
                Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP,
            ),
        )

        return EditedMediaItem.Builder(item)
            .setRemoveAudio(clip.sourceAudioGainDb <= -90.0)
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
