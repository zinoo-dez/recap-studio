package studio.recap.android.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

@Serializable
data class LoginRequest(
    val email: String,
    val password: String,
    @SerialName("device_id") val deviceId: String,
    val platform: String = "android",
)

@Serializable
data class RefreshRequest(
    @SerialName("refresh_token") val refreshToken: String,
)

@Serializable
data class InitUploadRequest(
    val extension: String,
)

@Serializable
data class CreateProjectRequest(
    val title: String,
    @SerialName("source_duration_ms") val sourceDurationMs: Long,
    @SerialName("aspect_ratio") val aspectRatio: String,
)

@Serializable
data class CreateJobRequest(
    @SerialName("project_id") val projectId: String,
    @SerialName("ingest_mode") val ingestMode: String,
    @SerialName("proxy_object_key") val proxyObjectKey: String,
    val language: String = "my",
    @SerialName("style_preset") val stylePreset: String = "storyteller",
)

@Serializable
data class AssistantChatRequest(
    val message: String,
)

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

@Serializable
data class ProjectResponse(
    val id: String,
    val title: String,
)

@Serializable
data class JobResponse(
    val id: String,
    val status: String,
)

@Serializable
data class AssistantChatResponse(
    val tier: String,
    val message: String,
    val domain: String,
)

data class JobStreamEvent(
    val eventType: String,
    val data: String,
)

/**
 * Zero-bloat Kotlin Coroutines HTTP + SSE client for RecapStudio Go Cloud Backend.
 * Uses strict Kotlinx Serialization (zero JSON string interpolation) and enforces HTTPS
 * for all non-loopback hosts.
 */
class BackendApiClient(rawBaseUrl: String) {
    val baseUrl: String = validateBaseUrl(rawBaseUrl)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    internal fun serializeLoginPayload(email: String, password: String, deviceId: String): String =
        json.encodeToString(LoginRequest.serializer(), LoginRequest(email, password, deviceId, "android"))

    internal fun serializeInitUploadPayload(extension: String): String {
        val cleanExt = extension.trim().lowercase().removePrefix(".")
        require(cleanExt.matches(Regex("^[a-z0-9]{2,6}$"))) { "Invalid media extension: $extension" }
        return json.encodeToString(InitUploadRequest.serializer(), InitUploadRequest(cleanExt))
    }

    internal fun serializeCreateJobPayload(
        projectId: String,
        ingestMode: String,
        proxyObjectKey: String,
    ): String = json.encodeToString(
        CreateJobRequest.serializer(),
        CreateJobRequest(projectId, ingestMode, proxyObjectKey),
    )

    suspend fun login(email: String, password: String, deviceId: String): AuthTokensResponse =
        withContext(Dispatchers.IO) {
            val payload = serializeLoginPayload(email, password, deviceId)
            val body = postJson("$baseUrl/v1/auth/login", payload, accessToken = null, idempotencyKey = null)
            json.decodeFromString(AuthTokensResponse.serializer(), body)
        }

    suspend fun refreshToken(refreshToken: String): AuthTokensResponse =
        withContext(Dispatchers.IO) {
            val payload = json.encodeToString(RefreshRequest.serializer(), RefreshRequest(refreshToken))
            val body = postJson("$baseUrl/v1/auth/refresh", payload, accessToken = null, idempotencyKey = null)
            json.decodeFromString(AuthTokensResponse.serializer(), body)
        }

    suspend fun initProxyUpload(accessToken: String, extension: String): InitUploadResponse =
        withContext(Dispatchers.IO) {
            val payload = serializeInitUploadPayload(extension)
            val body = postJson("$baseUrl/v1/uploads/multipart/init", payload, accessToken, idempotencyKey = null)
            json.decodeFromString(InitUploadResponse.serializer(), body)
        }

    suspend fun createProject(
        accessToken: String,
        title: String,
        sourceDurationMs: Long,
        aspectRatio: String,
    ): ProjectResponse = withContext(Dispatchers.IO) {
        val payload = json.encodeToString(
            CreateProjectRequest.serializer(),
            CreateProjectRequest(title, sourceDurationMs, aspectRatio),
        )
        val body = postJson("$baseUrl/v1/projects", payload, accessToken, idempotencyKey = null)
        json.decodeFromString(ProjectResponse.serializer(), body)
    }

    suspend fun createJob(
        accessToken: String,
        projectId: String,
        ingestMode: String,
        proxyObjectKey: String,
        idempotencyKey: String,
    ): JobResponse = withContext(Dispatchers.IO) {
        require(idempotencyKey.isNotBlank()) { "Idempotency-Key is required for job creation" }
        val payload = serializeCreateJobPayload(projectId, ingestMode, proxyObjectKey)
        val body = postJson("$baseUrl/v1/jobs", payload, accessToken, idempotencyKey)
        json.decodeFromString(JobResponse.serializer(), body)
    }

    suspend fun askAssistant(accessToken: String, message: String): AssistantChatResponse =
        withContext(Dispatchers.IO) {
            val payload = json.encodeToString(AssistantChatRequest.serializer(), AssistantChatRequest(message))
            val body = postJson("$baseUrl/v1/assistant/chat", payload, accessToken, idempotencyKey = null)
            json.decodeFromString(AssistantChatResponse.serializer(), body)
        }

    fun streamJobEvents(accessToken: String, jobId: String): Flow<JobStreamEvent> = flow {
        val conn = (URL("$baseUrl/v1/jobs/$jobId/stream").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 0 // SSE streaming
            setRequestProperty("Accept", "text/event-stream")
            setRequestProperty("Authorization", "Bearer $accessToken")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("SSE stream HTTP $code")
            }
            var currentEvent = "message"
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    when {
                        line.startsWith("event:") -> currentEvent = line.removePrefix("event:").trim()
                        line.startsWith("data:") -> emit(JobStreamEvent(currentEvent, line.removePrefix("data:").trim()))
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }.flowOn(Dispatchers.IO)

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

    companion object {
        private val LOCAL_DEV_HOSTS = setOf("127.0.0.1", "localhost", "10.0.2.2")

        fun validateBaseUrl(rawBaseUrl: String): String {
            val trimmed = rawBaseUrl.trim().trimEnd('/')
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase()
            val host = uri.host?.lowercase()
                ?: throw IllegalArgumentException("Backend base URL must contain a host")
            val isLocalDev = host in LOCAL_DEV_HOSTS
            if (scheme != "https" && !(scheme == "http" && isLocalDev)) {
                throw IllegalArgumentException("Cleartext HTTP is forbidden for non-local backend hosts")
            }
            return trimmed
        }
    }
}
