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
        val decoded = AudioFormatDecoder.decodeAudioBytesToMonoFloat(
            wav,
            "clip.wav",
            fallback = { _, _ ->
                fallbackCalled = true
                error("fallback should not be invoked for valid WAV")
            },
        )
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
        assertEquals(".aiff", AudioFormatDecoder.safeTempSuffix("sample.AIFF"))
        assertEquals(".amr", AudioFormatDecoder.safeTempSuffix("voice.amr"))
        assertEquals(".bin", AudioFormatDecoder.safeTempSuffix("unknown.exe"))
        assertEquals(".bin", AudioFormatDecoder.safeTempSuffix(null))
    }

    @Test
    fun `validateHeaderSafe blocks playlist and script payloads while allowing AMR`() {
        val m3u = "#EXTM3U\n#EXTINF:10,song\nhttp://evil.invalid/a.mp3\n".toByteArray(Charsets.UTF_8)
        try {
            AudioFormatDecoder.decodeAudioBytesToMonoFloat(m3u, "list.m3u", null)
            fail("Expected playlist payload to be rejected")
        } catch (err: IllegalArgumentException) {
            assertTrue(err.message.orEmpty().contains("拒绝解码"))
        }

        val amr = "#!AMR\n0123456789abcdef".toByteArray(Charsets.US_ASCII)
        AudioFormatDecoder.validateHeaderSafe(amr, "clip.amr")
    }

    @Test
    fun `transcodeToWavBytes enforces maxDurationSec with AudioDurationExceededException`() {
        val wav1s = WavCodec.encodePcm16Wav(FloatArray(16000) { 0.1f }, 16000)
        val okOut = AudioFormatDecoder.transcodeToWavBytes(wav1s, "clip.wav", null, maxDurationSec = 1.5)
        assertTrue(AudioFormatDecoder.isRiffWaveBytes(okOut))

        try {
            AudioFormatDecoder.transcodeToWavBytes(wav1s, "clip.wav", null, maxDurationSec = 0.5)
            fail("Expected AudioDurationExceededException when WAV exceeds maxDurationSec")
        } catch (err: AudioDurationExceededException) {
            assertTrue(err.message.orEmpty().contains("超过上限"))
        }
    }
}
