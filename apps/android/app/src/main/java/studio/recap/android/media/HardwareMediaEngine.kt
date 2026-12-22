package studio.recap.android.media

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.PowerManager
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
import androidx.media3.transformer.Transformer
import studio.recap.android.core.AspectRatio
import studio.recap.android.core.IngestMode
import studio.recap.android.core.RenderClip
import studio.recap.android.core.RenderPlan

enum class ThermalState {
    NOMINAL,
    MODERATE,
    THROTTLE_REQUIRED,
}

/**
 * Hardware-accelerated local Media3 Transformer (`MediaCodec`) engine for 2-5h 4K (7-12GB) files.
 * Never loads raw 4K files into heap memory; operates strictly via ContentResolver URI streams.
 */
@UnstableApi
class HardwareMediaEngine(private val context: Context) {

    fun checkThermalState(): ThermalState {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return ThermalState.NOMINAL
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return ThermalState.NOMINAL
        return when (pm.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_SEVERE,
            PowerManager.THERMAL_STATUS_CRITICAL,
            PowerManager.THERMAL_STATUS_EMERGENCY,
            PowerManager.THERMAL_STATUS_SHUTDOWN -> ThermalState.THROTTLE_REQUIRED
            PowerManager.THERMAL_STATUS_MODERATE -> ThermalState.MODERATE
            else -> ThermalState.NOMINAL
        }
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
    ): Composition {
        val videoItems = plan.renderClips.map { clip ->
            buildEditedClip(sourceUri, clip, aspectRatio)
        }
        val videoSequence = EditedMediaItemSequence.Builder(videoItems).build()
        return Composition.Builder(listOf(videoSequence)).build()
    }

    private fun buildEditedClip(
        sourceUri: Uri,
        clip: RenderClip,
        aspectRatio: AspectRatio,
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
                aspectRatio.width,
                aspectRatio.height,
                Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP,
            ),
        )

        return EditedMediaItem.Builder(item)
            .setRemoveAudio(clip.sourceAudioGainDb <= -90.0)
            .setEffects(Effects(emptyList(), videoEffects))
            .build()
    }

    fun createHardwareTransformer(listener: Transformer.Listener): Transformer =
        Transformer.Builder(context)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .addListener(listener)
            .build()
}
