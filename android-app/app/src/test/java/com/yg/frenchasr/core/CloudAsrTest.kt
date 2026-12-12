package com.yg.frenchasr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CloudAsrTest {

    @Test
    fun encodeWavPcm16WritesValidHeaderAndClampedSamples() {
        val samples = floatArrayOf(0f, 0.5f, -0.5f, 1.5f, -2.0f, Float.NaN)
        val wav = CloudAsr.encodeWavPcm16(samples, 16000)

        assertEquals(44 + samples.size * 2, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))

        val bb = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + samples.size * 2, bb.getInt(4))
        assertEquals(16, bb.getInt(16))
        assertEquals(1.toShort(), bb.getShort(20)) // PCM
        assertEquals(1.toShort(), bb.getShort(22)) // mono
        assertEquals(16000, bb.getInt(24)) // sample rate
        assertEquals(16.toShort(), bb.getShort(34)) // bits per sample
        assertEquals(samples.size * 2, bb.getInt(40)) // data chunk bytes

        assertEquals(0.toShort(), bb.getShort(44))
        assertEquals(16384.toShort(), bb.getShort(46))
        assertEquals((-16383).toShort(), bb.getShort(48))
        assertEquals(32767.toShort(), bb.getShort(50)) // clamped +1.5f
        assertEquals((-32767).toShort(), bb.getShort(52)) // clamped -2.0f
        assertEquals(0.toShort(), bb.getShort(54)) // NaN -> 0
    }

    @Test
    fun base64EncodeMatchesRfc4648Vectors() {
        assertEquals("", CloudAsr.base64Encode(ByteArray(0)))
        assertEquals("Zg==", CloudAsr.base64Encode("f".toByteArray()))
        assertEquals("Zm8=", CloudAsr.base64Encode("fo".toByteArray()))
        assertEquals("Zm9v", CloudAsr.base64Encode("foo".toByteArray()))
        assertEquals("Zm9vYg==", CloudAsr.base64Encode("foob".toByteArray()))
        assertEquals("Zm9vYmE=", CloudAsr.base64Encode("fooba".toByteArray()))
        assertEquals("Zm9vYmFy", CloudAsr.base64Encode("foobar".toByteArray()))
    }

    @Test
    fun requestBodyContainsInlineAudioAndSchema() {
        val wav = CloudAsr.encodeWavPcm16(floatArrayOf(0.1f, -0.1f))
        val body = CloudAsr.requestBody(
            wavBytes = wav,
            bilingualConfig = BilingualConfig(enabled = true, langA = "zh", langB = "fr"),
            contextPrompt = "Clermont-Ferrand"
        )
        assertTrue(body.contains("\"mimeType\":\"audio/wav\""))
        assertTrue(body.contains(CloudAsr.base64Encode(wav)))
        assertTrue(body.contains("Clermont-Ferrand"))
        assertTrue(body.contains("简体中文"))
        assertTrue(body.contains("français"))
        assertTrue(body.contains("\"responseMimeType\":\"application/json\""))
    }

    @Test
    fun parseResponseHandlesJsonFencesAndPlainFallback() {
        val clean = CloudAsr.parseResponse("""{"text":"Bonjour tout le monde !","lang":"fr-FR"}""")
        assertEquals("Bonjour tout le monde !", clean.text)
        assertEquals("fr", clean.detectedLang)

        val fenced = CloudAsr.parseResponse("```json\n{\"text\":\"你好，请问会议室在哪？\",\"lang\":\"Chinese\"}\n```")
        assertEquals("你好，请问会议室在哪？", fenced.text)
        assertEquals("zh", fenced.detectedLang)

        val silent = CloudAsr.parseResponse("""{"text":"","lang":""}""")
        assertEquals("", silent.text)
        assertEquals("", silent.detectedLang)

        val plain = CloudAsr.parseResponse("Plain fallback text")
        assertEquals("Plain fallback text", plain.text)
        assertEquals("", plain.detectedLang)
    }
}
