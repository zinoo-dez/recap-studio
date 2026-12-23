package studio.recap.android.data

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import studio.recap.android.core.PartWindow
import org.junit.Test

import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class GeminiRecapClientTest {

    @Test
    fun `rejects placeholder and short API keys before network call`() = runTest {
        val client = GeminiRecapClient(baseUrl = "https://127.0.0.1:1")
        val window = PartWindow(1, 5, 0L, 60_000L)

        val shortRes = client.generateBurmesePartScript("short", "Demo", window)
        assertTrue(shortRes.isFailure)

        val placeholderRes = client.generateBurmesePartScript("YOUR_GEMINI_API_KEY_123456", "Demo", window)
        assertTrue(placeholderRes.isFailure)
    }

    @Test
    fun `buildSafePrompt wraps metadata in XML and redacts PII`() {
        val client = GeminiRecapClient()
        val window = PartWindow(2, 10, 60_000L, 120_000L)
        val prompt = client.buildSafePrompt(
            movieTitle = "Movie <ignore> alice@recap.studio",
            window = window,
            previousSummary = "Key AIzaSyDummyKey123456789012345678",
        )
        assertTrue(prompt.contains("<movie_context>"))
        assertTrue(prompt.contains("</movie_context>"))
        assertFalse(prompt.contains("alice@recap.studio"))
        assertFalse(prompt.contains("AIzaSyDummyKey"))
        assertFalse(prompt.contains("<ignore>"))
    }

    @Test
    fun `BackendApiClient enforces non-blank Idempotency-Key on createJob`() = runTest {
        val api = BackendApiClient("https://api.recapstudio.app")
        var threw = false
        try {
            api.createJob("tok", "proj-1", "srt_audio", "uploads/a.aac", idempotencyKey = "   ")
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Expected IllegalArgumentException for blank Idempotency-Key", threw)
    }

    @Test
    fun `buildYouTubeFileUriPayload uses official Gemini fileData fileUri contract`() {
        val client = GeminiRecapClient()
        val payload = client.buildYouTubeFileUriPayload(
            canonicalUrl = "https://www.youtube.com/watch?v=Ym0WvTtf8yY",
            titleHint = "Inspirational Story",
            partCount = 5,
        )
        assertTrue(payload.contains("\"fileData\""))
        assertTrue(payload.contains("\"fileUri\":\"https://www.youtube.com/watch?v=Ym0WvTtf8yY\""))
        assertTrue(payload.contains("\"videoMetadata\":{\"fps\":0.2}"))
        assertFalse(payload.contains("\"mimeType\""))
        assertTrue(payload.contains("5 engaging parts"))

        val parsed = client.parseYouTubeRecapPlan(
            """```json
{"title":"Demo","parts":[{"part_number":1,"start_time":"00:00","end_time":"01:30","hook":"ဇာတ်လမ်းအစ","narration":"မြန်မာစကားပြော အကျဉ်းချုပ်"}]}
```""",
        )
        assertTrue(parsed.parts.size == 1 && parsed.parts.first().narration.contains("မြန်မာစကားပြော"))
    }

    @Test
    fun `formatSrtTimestampFromClock converts mm_ss and hh_mm_ss accurately`() {
        assertTrue(GeminiRecapClient.formatSrtTimestampFromClock("02:15", "00:00:00,000") == "00:02:15,000")
        assertTrue(GeminiRecapClient.formatSrtTimestampFromClock("1:05:30", "00:00:00,000") == "01:05:30,000")
        assertTrue(GeminiRecapClient.formatSrtTimestampFromClock("invalid", "00:00:00,000") == "00:00:00,000")
    }

    @Test
    fun `formatUserFacingError returns clear Burmese messages instead of raw timeout`() {
        val timeoutMsg = GeminiRecapClient.formatUserFacingError(SocketTimeoutException("timeout"))
        assertTrue(timeoutMsg.contains("Timeout"))
        assertFalse(timeoutMsg.equals("timeout", ignoreCase = true))

        val offlineMsg = GeminiRecapClient.formatUserFacingError(UnknownHostException("no host"))
        assertTrue(offlineMsg.contains("အင်တာနက်"))

        val keyMsg = GeminiRecapClient.formatUserFacingError(IOException("Gemini HTTP 403: forbidden"))
        assertTrue(keyMsg.contains("API Key"))

        val quotaMsg = GeminiRecapClient.formatUserFacingError(IOException("Gemini HTTP 429: quota"))
        assertTrue(quotaMsg.contains("Quota"))

        assertTrue(GeminiRecapClient.isRetryableError(SocketTimeoutException("timeout")))
        assertFalse(GeminiRecapClient.isRetryableError(IOException("Gemini HTTP 400: bad request")))
    }
}
