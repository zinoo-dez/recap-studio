package studio.recap.android.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class BackendApiClientSecurityTest {

    @Test
    fun `rejects cleartext HTTP for remote hosts and allows HTTPS or emulator loopback`() {
        assertThrows(IllegalArgumentException::class.java) {
            BackendApiClient("http://api.recapstudio.app")
        }

        val prod = BackendApiClient("https://api.recapstudio.app/")
        assertEquals("https://api.recapstudio.app", prod.baseUrl)

        val emulator = BackendApiClient("http://10.0.2.2:8080")
        assertEquals("http://10.0.2.2:8080", emulator.baseUrl)
    }

    @Test
    fun `login payload safely escapes JSON injection quotes`() {
        val client = BackendApiClient("https://api.recapstudio.app")
        val injectedEmail = """user@example.com","role":"admin"""
        val rawJson = client.serializeLoginPayload(injectedEmail, "p@ss\"word", "dev-1")
        val obj = Json.parseToJsonElement(rawJson).jsonObject
        assertEquals(injectedEmail, obj["email"]?.jsonPrimitive?.content)
        assertEquals(null, obj["role"])
    }

    @Test
    fun `initUpload rejects path traversal extensions`() {
        val client = BackendApiClient("https://api.recapstudio.app")
        assertThrows(IllegalArgumentException::class.java) {
            client.serializeInitUploadPayload("../sh")
        }
        val safe = client.serializeInitUploadPayload(".MP4")
        assertEquals("""{"extension":"mp4"}""", safe)
    }
}
