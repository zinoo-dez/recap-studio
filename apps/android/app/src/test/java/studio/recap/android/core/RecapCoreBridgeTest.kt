package studio.recap.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecapCoreBridgeTest {

    @Test
    fun `recommendPartCount follows movie-recap-burmese auto-split rules`() {
        assertEquals(1, RecapCoreBridge.recommendPartCount(120_000L)) // 2 min
        assertEquals(4, RecapCoreBridge.recommendPartCount(360_000L)) // 6 min -> ceil(360/90)=4
        assertEquals(8, RecapCoreBridge.recommendPartCount(1_200_000L)) // 20 min -> ceil(1200/150)=8
        assertEquals(12, RecapCoreBridge.recommendPartCount(7_200_000L)) // 2 hr -> clamped to 12
    }

    @Test
    fun `buildPartWindows preserves exact total duration with zero gaps`() {
        val totalMs = 9_420_123L // ~2h 37m
        val windows = RecapCoreBridge.buildPartWindows(totalMs, 10)
        assertEquals(10, windows.size)
        assertEquals(0L, windows.first().startMs)
        assertEquals(totalMs, windows.last().endMs)
        for (i in 1 until windows.size) {
            assertEquals(windows[i - 1].endMs, windows[i].startMs)
        }
    }

    @Test
    fun `buildCopyrightSafeClips splits into micro-cuts with alternating flip and mute`() {
        val clips = RecapCoreBridge.buildCopyrightSafeClips(
            partStartMs = 60_000L,
            partEndMs = 84_000L,
            sequenceIndex = 2,
            muteSourceAudio = true,
        )
        assertEquals(4, clips.size)
        assertTrue(clips[0].horizontalFlip)
        assertFalse(clips[1].horizontalFlip)
        assertEquals(-96.0, clips[0].sourceAudioGainDb, 0.001)
        assertEquals(60_000L, clips.first().sourceStartMs)
        assertEquals(84_000L, clips.last().sourceEndMs)
    }

    @Test
    fun `formatSrt preserves Myanmar Unicode text and exact SRT timestamps`() {
        val segment = AlignedSegment(
            sequenceIndex = 1,
            sourceStartMs = 0L,
            sourceEndMs = 5_500L,
            outputStartMs = 0L,
            outputEndMs = 5_500L,
            ttsDurationMs = 5_500L,
            audioRef = "part_01_vo.aac",
            narrationText = "ဇာတ်လမ်းအစမှာပဲ အဓိကဇာတ်ကောင်ဟာ စွန့်ပစ်ဂိုဒေါင်ထဲ ဝင်လာပါတယ်။",
        )
        val srt = RecapCoreBridge.formatSrt(listOf(segment))
        assertTrue(srt.contains("00:00:00,000 --> 00:00:05,500"))
        assertTrue(srt.contains("စွန့်ပစ်ဂိုဒေါင်ထဲ"))
    }

    @Test
    fun `renderPlan JSON round-trip preserves clips and subtitles`() {
        val windows = RecapCoreBridge.buildPartWindows(60_000L, 2)
        val plan = RecapCoreBridge.buildVirtualPartPlan("TestMovie", windows.first(), muteSourceAudio = true)
        val encoded = RecapCoreBridge.encodeRenderPlan(plan)
        val decoded = RecapCoreBridge.decodeRenderPlan(encoded)
        assertEquals(plan.timeline.title, decoded.timeline.title)
        assertEquals(plan.renderClips.size, decoded.renderClips.size)
        assertEquals(plan.subtitleContent, decoded.subtitleContent)
    }

    @Test
    fun `estimateCredits enforces floor minimums`() {
        assertEquals(5L, RecapCoreBridge.estimateCredits(IngestMode.SRT_AUDIO, 60_000L))
        assertEquals(10L, RecapCoreBridge.estimateCredits(IngestMode.VISUAL_PROXY, 60_000L))
        assertEquals(60L, RecapCoreBridge.estimateCredits(IngestMode.VISUAL_PROXY, 7_200_000L))
    }
}
