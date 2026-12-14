package com.voxfigura.android.core.server

import com.voxfigura.android.core.engine.DecodedWav
import com.voxfigura.android.core.engine.WavCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AudioFormatDecoderTest {
    @Test
    fun `isRiffWaveBytes distinguishes RIFF WAVE from ID3 or short payloads`() {
        val wav = WavCodec.encodePcm16Wav(floatArrayOf(0f, 0.25f, -0.25f), 24000)
        assertTrue(AudioFormatDecoder.isRiffWaveBytes(wav))

        val id3 = "ID3\u0003\u0000\u0000\u0000\u0000\u0000\u0000abcdefgh".toByteArray(Charsets.US_ASCII)
        assertFalse(AudioFormatDecoder.isRiffWaveBytes(id3))
        assertFalse(AudioFormatDecoder.isRiffWaveBytes(ByteArray(4)))
    }

    @Test
    fun `decodeAudioBytesToMonoFloat takes RIFF fast path without calling fallback`() {
        val wav = WavCodec.encodePcm16Wav(floatArrayOf(0f, 0.5f, -0.5f), 16000)
        var fallbackCalled = false
        val decoded = AudioFormatDecoder.decodeAudioBytesToMonoFloat(wav, "clip.wav") { _, _ ->
            fallbackCalled = true
            error("fallback should not be invoked for valid WAV")
        }
        assertFalse(fallbackCalled)
        assertEquals(16000, decoded.sampleRateHz)
        assertEquals(3, decoded.samples.size)
        assertArrayEquals(floatArrayOf(0f, 0.5f, -0.5f), decoded.samples, 1e-3f)
    }

    @Test
    fun `decodeAudioBytesToMonoFloat routes compressed audio to fallback and ensures RIFF WAV`() {
        val fakeMp3 = byteArrayOf(0x49, 0x44, 0x33, 3, 0, 0, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7)
        val stubFallback = CompressedAudioDecoder { bytes, hint ->
            assertEquals("suan_mandarin.mp3", hint)
            assertEquals(fakeMp3.size, bytes.size)
            DecodedWav(floatArrayOf(0.1f, -0.1f, 0.2f), 44100)
        }
        val wavOut = AudioFormatDecoder.ensureRiffWavBytes(fakeMp3, "suan_mandarin.mp3", stubFallback)
        assertTrue(AudioFormatDecoder.isRiffWaveBytes(wavOut))
        val redecoded = WavCodec.decodeWavToMonoFloat(wavOut)
        assertEquals(44100, redecoded.sampleRateHz)
        assertArrayEquals(floatArrayOf(0.1f, -0.1f, 0.2f), redecoded.samples, 1e-3f)
    }

    @Test
    fun `decodeAudioBytesToMonoFloat throws clear error when compressed fallback missing`() {
        val fakeMp3 = byteArrayOf(0x49, 0x44, 0x33, 3, 0, 0, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7)
        try {
            AudioFormatDecoder.decodeAudioBytesToMonoFloat(fakeMp3, "suan.mp3", null)
            fail("Expected IllegalArgumentException for non-RIFF payload without fallback")
        } catch (err: IllegalArgumentException) {
            assertEquals("Not a RIFF/WAVE file", err.message)
        }
    }

    @Test
    fun `safeTempSuffix sanitizes extensions against path traversal`() {
        assertEquals(".mp3", AudioFormatDecoder.safeTempSuffix("suan_mandarin.MP3"))
        assertEquals(".m4a", AudioFormatDecoder.safeTempSuffix("../../evil.m4a"))
        assertEquals(".bin", AudioFormatDecoder.safeTempSuffix("unknown.exe"))
        assertEquals(".bin", AudioFormatDecoder.safeTempSuffix(null))
    }
}
