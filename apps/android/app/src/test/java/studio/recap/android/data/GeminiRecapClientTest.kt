package studio.recap.android.data

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import studio.recap.android.core.PartWindow
import org.junit.Test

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
}
