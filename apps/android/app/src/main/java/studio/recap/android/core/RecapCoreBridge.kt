package studio.recap.android.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
enum class AspectRatio(val width: Int, val height: Int) {
    @SerialName("16:9")
    LANDSCAPE_16X9(1920, 1080),

    @SerialName("9:16")
    PORTRAIT_9X16(1080, 1920),
}

@Serializable
enum class IngestMode {
    @SerialName("srt_audio")
    SRT_AUDIO,

    @SerialName("visual_proxy")
    VISUAL_PROXY,
}

@Serializable
data class RenderClip(
    @SerialName("clip_id") val clipId: String,
    @SerialName("segment_sequence_index") val segmentSequenceIndex: Int,
    @SerialName("sub_cut_index") val subCutIndex: Int,
    @SerialName("source_start_ms") val sourceStartMs: Long,
    @SerialName("source_end_ms") val sourceEndMs: Long,
    @SerialName("output_start_ms") val outputStartMs: Long,
    @SerialName("output_end_ms") val outputEndMs: Long,
    @SerialName("playback_speed") val playbackSpeed: Double,
    @SerialName("horizontal_flip") val horizontalFlip: Boolean,
    @SerialName("zoom_factor") val zoomFactor: Double,
    @SerialName("brightness_shift") val brightnessShift: Double,
    @SerialName("source_audio_gain_db") val sourceAudioGainDb: Double,
)

@Serializable
data class AlignedSegment(
    @SerialName("sequence_index") val sequenceIndex: Int,
    @SerialName("source_start_ms") val sourceStartMs: Long,
    @SerialName("source_end_ms") val sourceEndMs: Long,
    @SerialName("output_start_ms") val outputStartMs: Long,
    @SerialName("output_end_ms") val outputEndMs: Long,
    @SerialName("tts_duration_ms") val ttsDurationMs: Long,
    @SerialName("audio_ref") val audioRef: String,
    @SerialName("narration_text") val narrationText: String,
)

@Serializable
data class AlignedTimeline(
    val title: String,
    val language: String,
    @SerialName("total_source_duration_ms") val totalSourceDurationMs: Long,
    @SerialName("total_output_duration_ms") val totalOutputDurationMs: Long,
    val segments: List<AlignedSegment>,
)

@Serializable
data class RenderPlan(
    val timeline: AlignedTimeline,
    @SerialName("render_clips") val renderClips: List<RenderClip>,
    @SerialName("subtitle_content") val subtitleContent: String,
)

/**
 * Kotlin boundary matching `crates/recap-core` UniFFI / JSON contract.
 */
object RecapCoreBridge {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun decodeRenderPlan(planJson: String): RenderPlan =
        json.decodeFromString(RenderPlan.serializer(), planJson)

    fun estimateCredits(mode: IngestMode, sourceDurationMs: Long): Long {
        require(sourceDurationMs > 0L) { "sourceDurationMs must be > 0" }
        val mins = (sourceDurationMs + 59_999L) / 60_000L
        return when (mode) {
            IngestMode.SRT_AUDIO -> maxOf(5L, (mins + 4L) / 5L)
            IngestMode.VISUAL_PROXY -> maxOf(10L, (mins + 1L) / 2L)
        }
    }
}
