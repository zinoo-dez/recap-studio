package studio.recap.android.data

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import studio.recap.android.core.ValidatedYouTubeUrl
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

@Serializable
data class YouTubeOEmbedInfo(
    val title: String = "",
    @SerialName("author_name") val authorName: String = "",
    @SerialName("thumbnail_url") val thumbnailUrl: String = "",
)

data class YouTubeDownloadResult(
    val fileUri: Uri,
    val title: String,
    val authorName: String,
    val fileSizeBytes: Long,
)

class YouTubeLoginRequiredException(
    val videoTitle: String,
    val authorName: String,
    message: String,
) : IOException(message)

/**
 * Android YouTube metadata + progressive MP4 downloader.
 * - Fetches official oEmbed metadata (title & channel name) cleanly.
 * - Resolves progressive MP4 stream when publicly available without login/bot gate.
 * - Surfaces a clear, actionable Burmese error when YouTube gates the IP with LOGIN_REQUIRED.
 */
class YouTubeDownloader(
    private val oEmbedBaseUrl: String = "https://www.youtube.com/oembed",
    private val playerApiUrl: String = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
) {
    private val json = Json { ignoreUnknownKeys = true }

    internal fun parseOEmbedJson(rawJson: String): YouTubeOEmbedInfo =
        json.decodeFromString(YouTubeOEmbedInfo.serializer(), rawJson)

    internal fun extractProgressiveMp4Url(playerJson: String): Result<String> {
        val root = runCatching { json.parseToJsonElement(playerJson).jsonObject }.getOrElse {
            return Result.failure(IOException("Invalid YouTube player response"))
        }
        val playability = root["playabilityStatus"]?.jsonObject
        val status = playability?.get("status")?.jsonPrimitive?.content.orEmpty()
        if (status.equals("LOGIN_REQUIRED", ignoreCase = true)) {
            return Result.failure(
                IOException("LOGIN_REQUIRED: YouTube requires sign-in / bot verification on this IP"),
            )
        }
        val formats = root["streamingData"]?.jsonObject?.get("formats")?.jsonArray
            ?: return Result.failure(IOException("No progressive MP4 stream available"))

        val mp4Url = formats.firstNotNullOfOrNull { el ->
            val obj = el.jsonObject
            val mime = obj["mimeType"]?.jsonPrimitive?.content.orEmpty()
            val url = obj["url"]?.jsonPrimitive?.content
            if (mime.contains("video/mp4", ignoreCase = true) && !url.isNullOrBlank()) url else null
        } ?: return Result.failure(IOException("No direct MP4 URL found in player response"))

        // SSRF guard: ensure stream URL is HTTPS googlevideo.com
        val uri = runCatching { URI(mp4Url) }.getOrNull()
        val host = uri?.host?.lowercase().orEmpty()
        if (uri?.scheme?.lowercase() != "https" || (!host.endsWith(".googlevideo.com") && host != "googlevideo.com")) {
            return Result.failure(SecurityException("Blocked non-YouTube media host: $host"))
        }
        return Result.success(mp4Url)
    }

    suspend fun fetchOEmbedMetadata(validated: ValidatedYouTubeUrl): Result<YouTubeOEmbedInfo> =
        withContext(Dispatchers.IO) {
            val endpoint = "$oEmbedBaseUrl?url=${validated.canonicalUrl}&format=json"
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 15_000
                setRequestProperty("Accept", "application/json")
            }
            try {
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    return@withContext Result.failure(IOException("YouTube oEmbed HTTP $code"))
                }
                Result.success(parseOEmbedJson(body))
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                conn.disconnect()
            }
        }

    suspend fun downloadVideo(
        context: Context,
        validated: ValidatedYouTubeUrl,
        onMetadataLoaded: (YouTubeOEmbedInfo) -> Unit = {},
        onProgress: (Int) -> Unit = {},
    ): Result<YouTubeDownloadResult> = withContext(Dispatchers.IO) {
        val meta = fetchOEmbedMetadata(validated).getOrDefault(
            YouTubeOEmbedInfo(title = "YouTube_${validated.videoId}", authorName = "YouTube"),
        )
        onMetadataLoaded(meta)
        currentCoroutineContext().ensureActive()

        val playerBody = """{"videoId":"${validated.videoId}","context":{"client":{"clientName":"ANDROID","clientVersion":"19.45.38","androidSdkVersion":34,"hl":"en","gl":"US"}}}"""
        val playerJson = postPlayerRequest(playerBody).getOrElse { err ->
            val msg = err.message.orEmpty()
            if (msg.contains("HTTP 400") || msg.contains("HTTP 403") || msg.contains("HTTP 429")) {
                return@withContext Result.failure(
                    YouTubeLoginRequiredException(
                        videoTitle = meta.title.ifBlank { validated.videoId },
                        authorName = meta.authorName,
                        message = "YouTube က Sign-in / Bot check တောင်းနေလို့ တိုက်ရိုက် MP4 download မရပါ။ ဗီဒီယိုကို ဖုန်းထဲသိမ်းပြီး 'ဖိုင်ရွေးမယ်' နဲ့ ရွေးပေးပါ။",
                    ),
                )
            }
            return@withContext Result.failure(err)
        }

        val streamUrl = extractProgressiveMp4Url(playerJson).getOrElse { err ->
            val msg = err.message.orEmpty()
            if (msg.contains("LOGIN_REQUIRED", ignoreCase = true) || msg.contains("No progressive MP4")) {
                return@withContext Result.failure(
                    YouTubeLoginRequiredException(
                        videoTitle = meta.title.ifBlank { validated.videoId },
                        authorName = meta.authorName,
                        message = "YouTube က Sign-in / Bot check တောင်းနေလို့ တိုက်ရိုက် download မရပါ (Title: ${meta.title.ifBlank { validated.videoId }})။ ဗီဒီယိုကို ဖုန်းထဲသိမ်းပြီး 'ဖိုင်ရွေးမယ်' နဲ့ ရွေးပေးပါ။",
                    ),
                )
            }
            return@withContext Result.failure(err)
        }

        val outDir = File(context.applicationContext.cacheDir, "youtube_ingest").apply { mkdirs() }
        val outFile = File(outDir, "${validated.videoId}.mp4")

        val conn = (URL(streamUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 30_000
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                return@withContext Result.failure(IOException("YouTube media download HTTP $code"))
            }
            val totalBytes = conn.contentLengthLong
            var downloaded = 0L
            val buf = ByteArray(32 * 1024)
            conn.inputStream.use { input ->
                FileOutputStream(outFile).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        downloaded += read
                        if (totalBytes > 0) {
                            onProgress(((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99))
                        }
                    }
                }
            }
            onProgress(100)
            Result.success(
                YouTubeDownloadResult(
                    fileUri = Uri.fromFile(outFile),
                    title = meta.title.ifBlank { validated.videoId },
                    authorName = meta.authorName,
                    fileSizeBytes = outFile.length(),
                ),
            )
        } catch (e: Exception) {
            outFile.delete()
            Result.failure(e)
        } finally {
            conn.disconnect()
        }
    }

    private fun postPlayerRequest(payload: String): Result<String> {
        val conn = (URL(playerApiUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 20_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("User-Agent", "com.google.android.youtube/19.45.38 (Linux; U; Android 14) gzip")
        }
        return try {
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                Result.failure(IOException("YouTube player HTTP $code"))
            } else {
                Result.success(body)
            }
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            conn.disconnect()
        }
    }
}
