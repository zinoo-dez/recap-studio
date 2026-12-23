package studio.recap.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.recap.android.core.BurmeseVoice
import java.nio.ByteBuffer
import java.nio.ByteOrder

class BurmeseTtsSynthesizerTest {

    @Test
    fun `maps Burmese voices to Gemini TTS prebuilt voices`() {
        assertEquals("Kore", BurmeseTtsSynthesizer.mapVoiceName(BurmeseVoice.NILAR))
        assertEquals("Puck", BurmeseTtsSynthesizer.mapVoiceName(BurmeseVoice.THIHA))
    }

    @Test
    fun `wrapPcmAsWavBytes produces spec-compliant 44-byte RIFF WAVE header`() {
        val pcm = ByteArray(1600) { (it % 127).toByte() }
        val wav = BurmeseTtsSynthesizer.wrapPcmAsWavBytes(pcm, sampleRate = 24_000, channels = 1, bitsPerSample = 16)
        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))

        val bb = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + pcm.size, bb.getInt(4))
        assertEquals(24_000, bb.getInt(24))
        assertEquals(pcm.size, bb.getInt(40))
    }

    @Test
    fun `parseSampleRateFromMime extracts valid rates and falls back to 24kHz`() {
        assertEquals(24_000, BurmeseTtsSynthesizer.parseSampleRateFromMime("audio/L16;codec=pcm;rate=24000"))
        assertEquals(16_000, BurmeseTtsSynthesizer.parseSampleRateFromMime("audio/pcm;rate=16000"))
        assertEquals(24_000, BurmeseTtsSynthesizer.parseSampleRateFromMime("audio/pcm"))
    }

    @Test
    fun `buildTtsPayload includes AUDIO modality and voiceName`() {
        val payload = BurmeseTtsSynthesizer.buildTtsPayload("မင်္ဂလာပါ", "Kore")
        assertTrue(payload.contains("\"responseModalities\":[\"AUDIO\"]"))
        assertTrue(payload.contains("\"voiceName\":\"Kore\""))
        assertTrue(payload.contains("မင်္ဂလာပါ"))
    }
}
