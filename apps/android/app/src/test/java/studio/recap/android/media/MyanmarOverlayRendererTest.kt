package studio.recap.android.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MyanmarOverlayRendererTest {

    @Test
    fun `converts Arabic digits to Myanmar numerals and formats badge`() {
        assertEquals("၁", MyanmarOverlayRenderer.toMyanmarDigits(1))
        assertEquals("၁၂", MyanmarOverlayRenderer.toMyanmarDigits(12))
        assertEquals("အပိုင်း (၁/၅)", MyanmarOverlayRenderer.formatPartBadgeText(1, 5))
        assertEquals("အပိုင်း (၁၀/၂၀)", MyanmarOverlayRenderer.formatPartBadgeText(10, 20))
    }

    @Test
    fun `uses TikTok-safe bottom margin on 9x16 portrait and tighter margin on 16x9`() {
        assertTrue(MyanmarOverlayRenderer.bottomSafeMarginFraction(720, 1280) >= 0.15f)
        assertTrue(MyanmarOverlayRenderer.bottomSafeMarginFraction(1280, 720) <= 0.10f)
    }

    @Test
    fun `sanitizes and truncates long subtitle strings cleanly`() {
        val cleaned = MyanmarOverlayRenderer.sanitizeSubtitleText("  မင်္ဂလာပါ\n\n   ဗျာ  ")
        assertEquals("မင်္ဂလာပါ ဗျာ", cleaned)
        val long = "က".repeat(220)
        assertTrue(MyanmarOverlayRenderer.sanitizeSubtitleText(long, maxChars = 100).length == 100)
    }

    @Test
    fun `MediaStorePublisher sanitizes filenames and preserves mp4 extension`() {
        assertEquals("My_Movie_4K", MediaStorePublisher.sanitizeSegment("My Movie / 4K!"))
        assertEquals("part_01.mp4", MediaStorePublisher.sanitizeFileName("part 01"))
        assertEquals("part_02.mp4", MediaStorePublisher.sanitizeFileName("part_02.mp4"))
    }
}
