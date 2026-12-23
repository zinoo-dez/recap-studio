package studio.recap.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class YouTubeDownloaderTest {

    @Test
    fun `parses official YouTube oEmbed metadata JSON cleanly`() {
        val downloader = YouTubeDownloader()
        val info = downloader.parseOEmbedJson(
            """{"title":"Sample Movie Recap","author_name":"Recap Channel","thumbnail_url":"https://i.ytimg.com/vi/Ym0WvTtf8yY/hqdefault.jpg"}""",
        )
        assertEquals("Sample Movie Recap", info.title)
        assertEquals("Recap Channel", info.authorName)
    }

    @Test
    fun `detects LOGIN_REQUIRED anti-bot gate and blocks non-googlevideo SSRF hosts`() {
        val downloader = YouTubeDownloader()
        val gated = downloader.extractProgressiveMp4Url(
            """{"playabilityStatus":{"status":"LOGIN_REQUIRED","reason":"Sign in to confirm you're not a bot"}}""",
        )
        assertTrue(gated.isFailure)
        assertTrue(gated.exceptionOrNull()?.message.orEmpty().contains("LOGIN_REQUIRED"))

        val ssrf = downloader.extractProgressiveMp4Url(
            """{"playabilityStatus":{"status":"OK"},"streamingData":{"formats":[{"mimeType":"video/mp4","url":"https://127.0.0.1/evil.mp4"}]}}""",
        )
        assertTrue(ssrf.isFailure)
        assertTrue(ssrf.exceptionOrNull() is SecurityException)

        val valid = downloader.extractProgressiveMp4Url(
            """{"playabilityStatus":{"status":"OK"},"streamingData":{"formats":[{"mimeType":"video/mp4; codecs=\"avc1\"","url":"https://rr1---sn-test.googlevideo.com/videoplayback?id=1"}]}}""",
        )
        assertTrue(valid.isSuccess)
    }
}
