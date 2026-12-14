package com.voxfigura.android.core.engine

import com.voxfigura.android.core.domain.M33Contract
import com.voxfigura.android.core.domain.PhoneSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class WavCodecAndTextGridTest {

    @Test
    fun `encode and decode PCM16 mono WAV preserves samples and sample rate`() {
        val sr = 48_000
        val input = FloatArray(480) { i -> 0.5f * sin(2.0 * PI * 440.0 * i / sr).toFloat() }
        val wav = WavCodec.encodePcm16Wav(input, sr)
        assertEquals(44 + 480 * 2, wav.size)

        val decoded = WavCodec.decodeWavToMonoFloat(wav)
        assertEquals(sr, decoded.sampleRateHz)
        assertEquals(input.size, decoded.samples.size)
        for (i in input.indices) {
            assertEquals(input[i], decoded.samples[i], 1e-4f)
        }
    }

    @Test
    fun `decode IEEE float32 stereo WAV mixes down to mono cleanly`() {
        val sr = 16_000
        val frames = 100
        val dataBytes = frames * 2 * 4
        val bb = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray())
        bb.putInt(36 + dataBytes)
        bb.put("WAVEfmt ".toByteArray())
        bb.putInt(16)
        bb.putShort(3.toShort()) // IEEE float
        bb.putShort(2.toShort()) // stereo
        bb.putInt(sr)
        bb.putInt(sr * 8)
        bb.putShort(8.toShort())
        bb.putShort(32.toShort())
        bb.put("data".toByteArray())
        bb.putInt(dataBytes)
        for (i in 0 until frames) {
            bb.putFloat(0.6f)
            bb.putFloat(-0.2f)
        }
        val decoded = WavCodec.decodeWavToMonoFloat(bb.array())
        assertEquals(sr, decoded.sampleRateHz)
        assertEquals(frames, decoded.samples.size)
        for (v in decoded.samples) {
            assertEquals(0.2f, v, 1e-5f)
        }
    }

    @Test
    fun `applyAudioGain peak normalizes to 0_891 and rejects invalid mode`() {
        val gained = WavCodec.applyAudioGain(floatArrayOf(0.2f, -0.4f), "peak")
        assertEquals(0.891f, gained.maxOf { abs(it) }, 1e-3f)

        val orig = WavCodec.applyAudioGain(floatArrayOf(0.2f, -1.5f), "original")
        assertEquals(0.2f, orig[0], 1e-6f)
        assertEquals(-0.98f, orig[1], 1e-6f)

        assertThrows(IllegalArgumentException::class.java) {
            WavCodec.applyAudioGain(floatArrayOf(0.1f), "loud")
        }
    }

    @Test
    fun `buildTextGrid and M27-M33 conversions produce valid contracts`() {
        val tg = MirrorInversionPipeline.buildTextGrid(
            spans = listOf(PhoneSpan(5, 12, "pʰ"), PhoneSpan(12, 25, "a")),
            durationSec = 0.6,
        )
        assertTrue(tg.contains("File type = \"ooTextFile\""))
        assertTrue(tg.contains("text = \"pʰ\""))
        assertTrue(tg.contains("text = \"a\""))

        val src = FloatArray(33) { M33Contract.REST_M33_PHYS[it] }
        src[10] = 5.2f // TTX
        src[20] = 950f // PR Pa
        src[28] = 0.22f // SKEW -> PS
        val m27 = M33Contract.m33PhysToM27Pa(src, f0Hz = 185f)
        assertEquals(27, m27.size)
        assertEquals(185f, m27[17], 1e-4f)
        assertEquals(950f, m27[18], 1e-4f)

        val (back33, f0) = M33Contract.m27PaToM33Phys(m27)
        assertEquals(185f, f0, 1e-4f)
        assertEquals(5.2f, back33[10], 1e-4f)
        assertEquals(950f, back33[20], 1e-4f)
        assertEquals(0.22f, back33[28], 1e-4f)
    }
}
