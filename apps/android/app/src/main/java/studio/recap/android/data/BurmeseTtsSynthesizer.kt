package studio.recap.android.data

import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import studio.recap.android.core.BurmeseVoice
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference

/**
 * Synthesizes spoken-style Burmese voiceover audio using Gemini TTS (`responseModalities: ["AUDIO"]`),
 * converting raw 16-bit PCM (24kHz mono) into a valid RIFF/WAVE file for direct Media3 muxing.
 */
class BurmeseTtsSynthesizer(
    private val baseUrl: String = "https://generativelanguage.googleapis.com/v1beta/models",
    private val models: List<String> = DEFAULT_TTS_MODELS,
) {
    private val activeConnection = AtomicReference<HttpURLConnection?>(null)

    fun cancelActiveRequest() {
        val conn = activeConnection.getAndSet(null)
        if (conn != null) {
            Thread { runCatching { conn.disconnect() } }.start()
        }
    }

    suspend fun synthesizeToWav(
        apiKey: String,
        narrationText: String,
        voice: BurmeseVoice,
        outFile: File,
    ): Result<File> = withContext(Dispatchers.IO) {
        val keyCheck = GeminiRecapClient.validateApiKey(apiKey)
        if (keyCheck.isFailure) return@withContext Result.failure(keyCheck.exceptionOrNull()!!)

        val cleanText = narrationText.trim()
        if (cleanText.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Narration text is empty"))
        }

        val voiceName = mapVoiceName(voice)
        val payload = buildTtsPayload(cleanText, voiceName)
        var lastError: Throwable = IOException("No Gemini TTS model succeeded")

        val handle = currentCoroutineContext().job.invokeOnCompletion { cause ->
            if (cause != null) cancelActiveRequest()
        }
        try {
            for (model in models) {
                currentCoroutineContext().ensureActive()
                val endpoint = "${baseUrl.trimEnd('/')}/$model:generateContent"
                val pcmResult = executeTtsCall(endpoint, apiKey.trim(), payload)
                currentCoroutineContext().ensureActive()
                if (pcmResult.isSuccess) {
                    val (pcmBytes, sampleRate) = pcmResult.getOrThrow()
                    val wavBytes = wrapPcmAsWavBytes(pcmBytes, sampleRate = sampleRate, channels = 1)
                    outFile.parentFile?.mkdirs()
                    outFile.writeBytes(wavBytes)
                    if (outFile.length() > 44L) {
                        return@withContext Result.success(outFile)
                    }
                    lastError = IOException("Generated WAV file was empty")
                    continue
                }
                val err = pcmResult.exceptionOrNull() ?: continue
                if (err is CancellationException) throw err
                lastError = err
                if (!GeminiRecapClient.isRetryableError(err)) {
                    return@withContext Result.failure(err)
                }
            }
            Result.failure(lastError)
        } finally {
            handle.dispose()
        }
    }

    private fun executeTtsCall(
        endpoint: String,
        apiKey: String,
        payload: String,
    ): Result<Pair<ByteArray, Int>> {
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 45_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("x-goog-api-key", apiKey)
        }
        activeConnection.set(conn)
        return try {
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                return Result.failure(IOException("Gemini TTS HTTP $code: ${text.take(200)}"))
            }
            val root = json.parseToJsonElement(text).jsonObject
            val parts = root["candidates"]?.jsonArray?.firstOrNull()
                ?.jsonObject?.get("content")?.jsonObject?.get("parts")?.jsonArray
                ?: return Result.failure(IOException("Gemini TTS returned no audio parts"))

            val inlineData = parts.firstNotNullOfOrNull { it.jsonObject["inlineData"]?.jsonObject }
                ?: return Result.failure(IOException("Gemini TTS response missing inlineData"))

            val mimeType = inlineData["mimeType"]?.jsonPrimitive?.content.orEmpty()
            val b64Data = inlineData["data"]?.jsonPrimitive?.content
                ?: return Result.failure(IOException("Gemini TTS inlineData missing base64 payload"))

            val pcm = Base64.decode(b64Data, Base64.DEFAULT)
            if (pcm.isEmpty()) {
                return Result.failure(IOException("Gemini TTS decoded empty PCM audio"))
            }
            val sampleRate = parseSampleRateFromMime(mimeType)
            Result.success(pcm to sampleRate)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            activeConnection.compareAndSet(conn, null)
            runCatching { conn.disconnect() }
        }
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private val RE_RATE = Regex("rate=(\\d+)")

        val DEFAULT_TTS_MODELS = listOf(
            "gemini-2.5-flash-preview-tts",
            "gemini-3.8-flash-tts",
        )

        fun mapVoiceName(voice: BurmeseVoice): String = when (voice) {
            BurmeseVoice.NILAR -> "Kore"
            BurmeseVoice.THIHA -> "Puck"
        }

        internal fun buildTtsPayload(text: String, voiceName: String): String {
            val instructed = "Read this movie recap narration naturally in Burmese (my-MM):\n$text"
            return """{"contents":[{"parts":[{"text":${JsonPrimitive(instructed)}}]}],"generationConfig":{"responseModalities":["AUDIO"],"speechConfig":{"voiceConfig":{"prebuiltVoiceConfig":{"voiceName":${JsonPrimitive(voiceName)}}}}}}"""
        }

        internal fun parseSampleRateFromMime(mimeType: String): Int =
            RE_RATE.find(mimeType)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it in 8_000..96_000 } ?: 24_000

        /**
         * Wraps raw little-endian 16-bit signed PCM samples in a spec-compliant 44-byte RIFF/WAVE header.
         */
        fun wrapPcmAsWavBytes(
            pcmData: ByteArray,
            sampleRate: Int = 24_000,
            channels: Int = 1,
            bitsPerSample: Int = 16,
        ): ByteArray {
            val byteRate = sampleRate * channels * (bitsPerSample / 8)
            val blockAlign = channels * (bitsPerSample / 8)
            val dataSize = pcmData.size
            val chunkSize = 36 + dataSize

            val out = ByteArrayOutputStream(44 + dataSize)
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray(Charsets.US_ASCII))
            header.putInt(chunkSize)
            header.put("WAVE".toByteArray(Charsets.US_ASCII))
            header.put("fmt ".toByteArray(Charsets.US_ASCII))
            header.putInt(16) // PCM subchunk1Size
            header.putShort(1.toShort()) // AudioFormat = 1 (PCM)
            header.putShort(channels.toShort())
            header.putInt(sampleRate)
            header.putInt(byteRate)
            header.putShort(blockAlign.toShort())
            header.putShort(bitsPerSample.toShort())
            header.put("data".toByteArray(Charsets.US_ASCII))
            header.putInt(dataSize)

            out.write(header.array())
            out.write(pcmData)
            return out.toByteArray()
        }
    }
}
