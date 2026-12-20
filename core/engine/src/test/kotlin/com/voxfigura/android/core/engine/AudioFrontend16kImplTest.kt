package com.voxfigura.android.core.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sin

class AudioFrontend16kImplTest {

    @Test
    fun fftRadix2_detectsExactSinusoidBinAndParsevalEnergy() {
        val n = 64
        val re = DoubleArray(n) { k -> sin(2.0 * PI * 7.0 * k / n.toDouble()) }
        val im = DoubleArray(n)
        val timeEnergy = re.sumOf { it * it }

        AudioFrontend16kImpl.fftRadix2(re, im, inverse = false)

        val mags = DoubleArray(n / 2) { k -> hypot(re[k], im[k]) }
        val peakBin = mags.indices.maxByOrNull { mags[it] } ?: -1
        assertEquals(7, peakBin)
        assertTrue("Expected magnitude ~32 at bin 7, got ${mags[7]}", abs(mags[7] - 32.0) < 1e-6)

        val freqEnergy = (0 until n).sumOf { k -> re[k] * re[k] + im[k] * im[k] } / n.toDouble()
        assertTrue("Parseval energy mismatch: $timeEnergy vs $freqEnergy", abs(timeEnergy - freqEnergy) < 1e-6)

        AudioFrontend16kImpl.fftRadix2(re, im, inverse = true)
        for (k in 0 until n) {
            val expected = sin(2.0 * PI * 7.0 * k / n.toDouble())
            assertTrue("IFFT mismatch at $k", abs(re[k] - expected) < 1e-6)
        }
    }

    @Test
    fun decodeWavBytes_parsesPcm16MonoAndStereoAndRejectsMalformed() {
        val monoBytes = buildPcm16Wav(sampleRate = 16_000, channels = 1, samples = shortArrayOf(0, 16384, -16384, 32767))
        val (monoPcm, monoSr) = AudioFrontend16kImpl.decodeWavBytes(monoBytes)
        assertEquals(16_000, monoSr)
        assertEquals(4, monoPcm.size)
        assertTrue(abs(monoPcm[1] - 0.5f) < 1e-4f)
        assertTrue(abs(monoPcm[2] + 0.5f) < 1e-4f)

        // Stereo (L = +16384, R = 0) averages to +0.25
        val stereoBytes = buildPcm16Wav(sampleRate = 48_000, channels = 2, samples = shortArrayOf(16384, 0, -16384, 16384))
        val (stereoPcm, stereoSr) = AudioFrontend16kImpl.decodeWavBytes(stereoBytes)
        assertEquals(48_000, stereoSr)
        assertEquals(2, stereoPcm.size)
        assertTrue(abs(stereoPcm[0] - 0.25f) < 1e-4f)
        assertTrue(abs(stereoPcm[1]) < 1e-4f)

        assertThrows(IllegalArgumentException::class.java) {
            AudioFrontend16kImpl.decodeWavBytes("NOTAWAV_HEADER_BYTES_LONG_ENOUGH_1234567890".toByteArray())
        }
    }

    @Test
    fun estimateFitchGieddVtln_matchesReferenceThresholds() {
        val voiced = FloatArray(10) { 1f }

        val male = AudioFrontend16kImpl.estimateFitchGieddVtln(FloatArray(10) { 120f }, voiced)
        assertFalse(male.active)
        assertEquals(1.0, male.alphaPharynx, 1e-4)
        assertEquals(1.0, male.alphaOral, 1e-4)

        val mid = AudioFrontend16kImpl.estimateFitchGieddVtln(FloatArray(10) { 185f }, voiced)
        assertTrue(mid.active)
        assertTrue("Expected alphaPharynx < 1.0, got ${mid.alphaPharynx}", mid.alphaPharynx in 0.86..0.99)
        assertTrue("Expected alphaOral < 1.0, got ${mid.alphaOral}", mid.alphaOral in 0.94..0.995)

        val high = AudioFrontend16kImpl.estimateFitchGieddVtln(FloatArray(10) { 250f }, voiced)
        assertTrue(high.active)
        assertTrue("Expected high-F0 alphaPharynx <= 0.86, got ${high.alphaPharynx}", high.alphaPharynx <= 0.86)
        assertTrue("Expected high-F0 alphaOral <= 0.94, got ${high.alphaOral}", high.alphaOral <= 0.94)
    }

    @Test
    fun m33Frontends_produceExactShapesAndFiniteValuesOnOneSecondSine() {
        val sr = 16_000
        val pcm16k = FloatArray(sr) { i ->
            (0.4 * sin(2.0 * PI * 220.0 * i.toDouble() / sr.toDouble())).toFloat()
        }

        val (acFrames, ac165) = AudioFrontend16kImpl.extractM33Acoustic165(pcm16k)
        assertEquals(50, acFrames)
        assertEquals(50 * 165, ac165.size)
        assertTrue(ac165.all { it.isFinite() })

        val f0 = FloatArray(50) { 220f }
        val voiced = FloatArray(50) { 1f }
        val pitch4 = AudioFrontend16kImpl.computeM33PitchCues(pcm16k, f0, voiced)
        assertEquals(50 * 4, pitch4.size)
        assertTrue(pitch4.all { it.isFinite() })
        // Pure 220 Hz periodic sine wave must show high lag-1 autocorrelation AC1 > 0.9
        assertTrue("Expected AC1 > 0.90, got ${pitch4[25 * 4 + 2]}", pitch4[25 * 4 + 2] > 0.90f)

        val (spkFrames, spkMel) = AudioFrontend16kImpl.extractSpeakerLogMel50Hz(pcm16k)
        assertEquals(50, spkFrames)
        assertEquals(80 * 50, spkMel.size)
        assertTrue(spkMel.all { it.isFinite() })

        val resampled24k = AudioFrontend16kImpl.resampleMono(pcm16k, 16_000, 24_000)
        assertEquals(24_000, resampled24k.size)
        assertTrue(resampled24k.all { it.isFinite() })
    }

    @Test
    fun trimCenteredMaxDuration16k_keepsCentered30sWindow() {
        val sr = 16_000
        val total = (39.2 * sr).toInt()
        val maxLen = 30 * sr
        val start = (total - maxLen) / 2
        val wav = FloatArray(total) { i ->
            if (i in start until (start + maxLen)) 0.25f else 0.02f
        }
        val trimmed = AudioFrontend16kImpl.trimCenteredMaxDuration16k(wav, 30.0)
        assertEquals(maxLen, trimmed.size)
        assertEquals(0.25f, trimmed.first(), 1e-6f)
        assertEquals(0.25f, trimmed.last(), 1e-6f)

        val shortWav = FloatArray(sr) { 0.1f }
        assertTrue(AudioFrontend16kImpl.trimCenteredMaxDuration16k(shortWav, 30.0) === shortWav)
    }

    private fun buildPcm16Wav(sampleRate: Int, channels: Int, samples: ShortArray): ByteArray {
        val dataBytes = samples.size * 2
        val baos = ByteArrayOutputStream(44 + dataBytes)
        val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        hdr.put("RIFF".toByteArray(Charsets.US_ASCII))
        hdr.putInt(36 + dataBytes)
        hdr.put("WAVE".toByteArray(Charsets.US_ASCII))
        hdr.put("fmt ".toByteArray(Charsets.US_ASCII))
        hdr.putInt(16)
        hdr.putShort(1)
        hdr.putShort(channels.toShort())
        hdr.putInt(sampleRate)
        hdr.putInt(sampleRate * channels * 2)
        hdr.putShort((channels * 2).toShort())
        hdr.putShort(16)
        hdr.put("data".toByteArray(Charsets.US_ASCII))
        hdr.putInt(dataBytes)
        baos.write(hdr.array())
        val body = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) body.putShort(s)
        baos.write(body.array())
        return baos.toByteArray()
    }
}
