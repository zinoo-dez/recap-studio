package studio.recap.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class YouTubeUrlValidatorTest {

    @Test
    fun `accepts standard watch, short, and youtu_be HTTPS URLs`() {
        val watch = YouTubeUrlValidator.validate("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=42s")
        assertTrue(watch.isSuccess)
        assertEquals("dQw4w9WgXcQ", watch.getOrThrow().videoId)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", watch.getOrThrow().canonicalUrl)

        val shortUrl = YouTubeUrlValidator.validate("https://youtu.be/abcDEF123_-")
        assertTrue(shortUrl.isSuccess)
        assertEquals("abcDEF123_-", shortUrl.getOrThrow().videoId)

        val shorts = YouTubeUrlValidator.validate("https://m.youtube.com/shorts/9bZkp7q19f0")
        assertTrue(shorts.isSuccess)
        assertEquals("9bZkp7q19f0", shorts.getOrThrow().videoId)
    }

    @Test
    fun `rejects SSRF, cleartext HTTP, lookalike hosts, and credential injection`() {
        val blocked = listOf(
            "http://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://127.0.0.1/watch?v=dQw4w9WgXcQ",
            "https://youtube.com.evil.com/watch?v=dQw4w9WgXcQ",
            "https://user:pass@youtube.com/watch?v=dQw4w9WgXcQ",
            "https://youtube.com:8443/watch?v=dQw4w9WgXcQ",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "https://www.youtube.com/watch?v=short",
            "",
        )
        blocked.forEach { bad ->
            assertTrue("Expected rejection for $bad", YouTubeUrlValidator.validate(bad).isFailure)
        }
    }
}
