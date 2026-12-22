package studio.recap.android.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

@Serializable
data class AuthTokensResponse(
    @SerialName("access_token") val accessToken: String,
    @SerialName("refresh_token") val refreshToken: String,
    @SerialName("expires_in_seconds") val expiresInSeconds: Int,
    @SerialName("user_id") val userId: String,
    @SerialName("tenant_id") val tenantId: String,
)

@Serializable
data class InitUploadResponse(
    @SerialName("object_key") val objectKey: String,
    @SerialName("put_url") val putUrl: String,
    @SerialName("expires_in_seconds") val expiresInSeconds: Int,
)

/**
 * Lightweight zero-bloat Kotlin Coroutines HTTP client for RecapStudio Go Cloud Backend.
 */
class BackendApiClient(private val baseUrl: String) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun login(email: String, password: String, deviceId: String): AuthTokensResponse =
        withContext(Dispatchers.IO) {
            val payload = """{"email":"$email","password":"$password","device_id":"$deviceId","platform":"android"}"""
            val body = postJson("$baseUrl/v1/auth/login", payload, accessToken = null, idempotencyKey = null)
            json.decodeFromString(AuthTokensResponse.serializer(), body)
        }

    suspend fun initProxyUpload(accessToken: String, extension: String): InitUploadResponse =
        withContext(Dispatchers.IO) {
            val payload = """{"extension":"$extension"}"""
            val body = postJson("$baseUrl/v1/uploads/multipart/init", payload, accessToken, idempotencyKey = null)
            json.decodeFromString(InitUploadResponse.serializer(), body)
        }

    private fun postJson(
        endpoint: String,
        payload: String,
        accessToken: String?,
        idempotencyKey: String?,
    ): String {
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 30_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            if (accessToken != null) setRequestProperty("Authorization", "Bearer $accessToken")
            if (idempotencyKey != null) setRequestProperty("Idempotency-Key", idempotencyKey)
        }
        try {
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException("Backend HTTP $code: $text")
            }
            return text
        } finally {
            conn.disconnect()
        }
    }
}
