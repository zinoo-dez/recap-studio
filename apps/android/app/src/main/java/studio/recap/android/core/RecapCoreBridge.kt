package studio.recap.android.core

import androidx.compose.runtime.Immutable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.ceil

@Immutable
@Serializable
enum class AspectRatio(val label: String) {
    @SerialName("16:9")
    LANDSCAPE_16X9("16:9 YouTube"),

    @SerialName("9:16")
    PORTRAIT_9X16("9:16 TikTok / Reels");

    fun dimensions(quality: ExportQuality): Pair<Int, Int> = when (this) {
        LANDSCAPE_16X9 -> when (quality) {
            ExportQuality.P720 -> 1280 to 720
            ExportQuality.P1080 -> 1920 to 1080
        }
        PORTRAIT_9X16 -> when (quality) {
            ExportQuality.P720 -> 720 to 1280
            ExportQuality.P1080 -> 1080 to 1920
        }
    }
}

@Immutable
@Serializable
enum class ExportQuality(val label: String) {
    @SerialName("720p")
    P720("720p"),

    @SerialName("1080p")
    P1080("1080p"),
}

@Immutable
@Serializable
enum class RecapMode(val label: String) {
    @SerialName("full_part")
    FULL_PART("Full Part"),

    @SerialName("condensed_highlights")
    CONDENSED_HIGHLIGHTS("Viral Highlights"),
}

@Immutable
@Serializable
enum class BurmeseVoice(val voiceId: String, val label: String) {
    @SerialName("my-MM-NilarNeural")
    NILAR("my-MM-NilarNeural", "မိန်းကလေးအသံ (Nilar)"),

    @SerialName("my-MM-ThihaNeural")
    THIHA("my-MM-ThihaNeural", "ယောက်ျားလေးအသံ (Thiha)"),
}

@Immutable
@Serializable
enum class IngestMode {
    @SerialName("srt_audio")
    SRT_AUDIO,

    @SerialName("visual_proxy")
    VISUAL_PROXY,
}

@Immutable
@Serializable
data class PartWindow(
    val partNumber: Int,
    val totalParts: Int,
    val startMs: Long,
    val endMs: Long,
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
}

@Immutable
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

@Immutable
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

@Immutable
@Serializable
data class AlignedTimeline(
    val title: String,
    val language: String,
    @SerialName("total_source_duration_ms") val totalSourceDurationMs: Long,
    @SerialName("total_output_duration_ms") val totalOutputDurationMs: Long,
    val segments: List<AlignedSegment>,
)

@Immutable
@Serializable
data class RenderPlan(
    val timeline: AlignedTimeline,
    @SerialName("render_clips") val renderClips: List<RenderClip>,
    @SerialName("subtitle_content") val subtitleContent: String,
)

/**
 * Kotlin boundary matching `crates/recap-core` UniFFI / JSON contract.
 * Performs Virtual Splitting (zero storage waste), copyright-safe micro-cut planning,
 * Myanmar Unicode SRT generation, and Auto-Split part recommendations.
 */
object RecapCoreBridge {
    private const val MAX_MICRO_CUT_MS = 6_000L

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun decodeRenderPlan(planJson: String): RenderPlan =
        json.decodeFromString(RenderPlan.serializer(), planJson)

    fun encodeRenderPlan(plan: RenderPlan): String =
        json.encodeToString(RenderPlan.serializer(), plan)

    fun estimateCredits(mode: IngestMode, sourceDurationMs: Long): Long {
        require(sourceDurationMs > 0L) { "sourceDurationMs must be > 0" }
        val mins = (sourceDurationMs + 59_999L) / 60_000L
        return when (mode) {
            IngestMode.SRT_AUDIO -> maxOf(5L, (mins + 4L) / 5L)
            IngestMode.VISUAL_PROXY -> maxOf(10L, (mins + 1L) / 2L)
        }
    }

    /**
     * Auto-Split rule matching `movie-recap-burmese` skill & Desktop engine:
     * - Under 3 min: 1 part
     * - 3 to 15 min: ~60-120s per part (2..5 parts)
     * - 15 to 45 min: ~120-180s per part (4..12 parts)
     * - Over 45 min: ~180-300s per part (5..12 parts)
     */
    fun recommendPartCount(durationMs: Long): Int {
        if (durationMs <= 0L) return 1
        val totalSec = durationMs / 1000.0
        return when {
            totalSec < 180.0 -> 1
            totalSec < 900.0 -> ceil(totalSec / 90.0).toInt().coerceIn(2, 5)
            totalSec < 2700.0 -> ceil(totalSec / 150.0).toInt().coerceIn(4, 12)
            else -> ceil(totalSec / 240.0).toInt().coerceIn(5, 12)
        }
    }

    /**
     * Virtual Splitting: computes exact non-overlapping millisecond windows for each part
     * without copying or duplicating the underlying 4K movie file.
     */
    fun buildPartWindows(totalDurationMs: Long, partCount: Int): List<PartWindow> {
        require(totalDurationMs > 0L) { "totalDurationMs must be > 0" }
        val safeParts = partCount.coerceIn(1, 50)
        val baseSliceMs = totalDurationMs / safeParts
        return (0 until safeParts).map { idx ->
            val start = idx * baseSliceMs
            val end = if (idx == safeParts - 1) totalDurationMs else (idx + 1) * baseSliceMs
            PartWindow(
                partNumber = idx + 1,
                totalParts = safeParts,
                startMs = start,
                endMs = end,
            )
        }
    }

    /**
     * Splits a part window into copyright-safe micro-cuts (<= 6s each) with subtle zoom,
     * horizontal flip alternation, and source audio ducking/muting.
     */
    fun buildCopyrightSafeClips(
        partStartMs: Long,
        partEndMs: Long,
        sequenceIndex: Int = 1,
        muteSourceAudio: Boolean = false,
        maxClips: Int = 120,
    ): List<RenderClip> {
        require(partEndMs > partStartMs) { "partEndMs must be greater than partStartMs" }
        val totalMs = partEndMs - partStartMs
        val rawChunkCount = ceil(totalMs.toDouble() / MAX_MICRO_CUT_MS).toInt().coerceAtLeast(1)
        val chunkCount = rawChunkCount.coerceAtMost(maxClips.coerceAtLeast(1))
        val chunkMs = totalMs / chunkCount
        val gainDb = if (muteSourceAudio) -96.0 else -26.0

        var cursorOut = 0L
        return (0 until chunkCount).map { idx ->
            val srcStart = partStartMs + idx * chunkMs
            val srcEnd = if (idx == chunkCount - 1) partEndMs else srcStart + chunkMs
            val dur = (srcEnd - srcStart).coerceAtLeast(1L)
            val clip = RenderClip(
                clipId = "p${sequenceIndex}_c${idx + 1}",
                segmentSequenceIndex = sequenceIndex,
                subCutIndex = idx,
                sourceStartMs = srcStart,
                sourceEndMs = srcEnd,
                outputStartMs = cursorOut,
                outputEndMs = cursorOut + dur,
                playbackSpeed = 1.0,
                horizontalFlip = idx % 2 == 0,
                zoomFactor = 1.04,
                brightnessShift = 0.02,
                sourceAudioGainDb = gainDb,
            )
            cursorOut += dur
            clip
        }
    }

    /**
     * Builds a clean virtual RenderPlan for a single part ready for Media3 Transformer.
     */
    fun buildVirtualPartPlan(
        title: String,
        window: PartWindow,
        muteSourceAudio: Boolean,
        narrationText: String? = null,
    ): RenderPlan {
        val clips = buildCopyrightSafeClips(
            partStartMs = window.startMs,
            partEndMs = window.endMs,
            sequenceIndex = window.partNumber,
            muteSourceAudio = muteSourceAudio,
        )
        val caption = narrationText?.trim().takeUnless { it.isNullOrEmpty() }
            ?: "အပိုင်း (${window.partNumber}/${window.totalParts}) — ${title}"
        val segment = AlignedSegment(
            sequenceIndex = window.partNumber,
            sourceStartMs = window.startMs,
            sourceEndMs = window.endMs,
            outputStartMs = 0L,
            outputEndMs = window.durationMs,
            ttsDurationMs = window.durationMs,
            audioRef = "part_${window.partNumber.toString().padStart(2, '0')}_vo.aac",
            narrationText = caption,
        )
        val timeline = AlignedTimeline(
            title = title,
            language = "my-MM",
            totalSourceDurationMs = window.durationMs,
            totalOutputDurationMs = window.durationMs,
            segments = listOf(segment),
        )
        return RenderPlan(
            timeline = timeline,
            renderClips = clips,
            subtitleContent = formatSrt(listOf(segment)),
        )
    }

    /**
     * UTF-8 & Myanmar Unicode safe SRT subtitle generator (`HH:MM:SS,mmm`).
     */
    fun formatSrt(segments: List<AlignedSegment>): String {
        if (segments.isEmpty()) return ""
        val sb = StringBuilder()
        segments.forEachIndexed { index, seg ->
            val cleanText = seg.narrationText.trim()
            if (cleanText.isNotEmpty()) {
                sb.append(index + 1).append('\n')
                sb.append(formatSrtTimestamp(seg.outputStartMs))
                    .append(" --> ")
                    .append(formatSrtTimestamp(seg.outputEndMs))
                    .append('\n')
                sb.append(cleanText).append("\n\n")
            }
        }
        return sb.toString()
    }

    fun formatSrtTimestamp(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val hours = safe / 3_600_000L
        val minutes = (safe % 3_600_000L) / 60_000L
        val seconds = (safe % 60_000L) / 1_000L
        val millis = safe % 1_000L
        return "%02d:%02d:%02d,%03d".format(hours, minutes, seconds, millis)
    }

    fun formatDuration(durationMs: Long): String {
        val totalSec = (durationMs / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }
}
