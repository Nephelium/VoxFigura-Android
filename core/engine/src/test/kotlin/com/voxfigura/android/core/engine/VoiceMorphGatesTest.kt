package com.voxfigura.android.core.engine

import com.voxfigura.android.core.domain.M33Contract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class VoiceMorphGatesTest {

    @Test
    fun `computeAudioEnergyGate50Hz suppresses silence and preserves speech`() {
        val sr = 16_000
        val hop = 320
        val frames = 30
        val wav = FloatArray(frames * hop)
        for (i in 0 until 15 * hop) {
            wav[i] = (0.25 * sin(2.0 * PI * 220.0 * i / sr)).toFloat()
        }
        // Frames 15..29 remain pure digital silence
        val gate = M33VoiceMorphGates.computeAudioEnergyGate50Hz(wav, nFrames = frames, hopSamples = hop)
        assertEquals(frames, gate.size)
        for (f in 0 until 13) {
            assertEquals("Active speech frame $f should be 1.0", 1.0f, gate[f], 1e-4f)
        }
        for (f in 18 until frames) {
            assertEquals("Silence frame $f should be 0.0", 0.0f, gate[f], 1e-4f)
        }

        // All-silence waveform yields all zeros
        val allZero = M33VoiceMorphGates.computeAudioEnergyGate50Hz(FloatArray(10 * hop), nFrames = 10, hopSamples = hop)
        assertEquals(10, allZero.size)
        assertTrue(allZero.all { it == 0f })
    }

    @Test
    fun `resampleGateByMap maps indices within bounds`() {
        assertNull(M33VoiceMorphGates.resampleGateByMap(null, intArrayOf(0, 1), 2))
        val gate = floatArrayOf(0.1f, 0.9f, 0.4f)
        val mapped = M33VoiceMorphGates.resampleGateByMap(gate, intArrayOf(-1, 0, 1, 2, 10), origLen = 3)
        assertNotNull(mapped)
        mapped!!
        assertEquals(5, mapped.size)
        assertEquals(0.1f, mapped[0], 1e-6f)
        assertEquals(0.1f, mapped[1], 1e-6f)
        assertEquals(0.9f, mapped[2], 1e-6f)
        assertEquals(0.4f, mapped[3], 1e-6f)
        assertEquals(0.4f, mapped[4], 1e-6f)
    }

    @Test
    fun `computeM33Gates applies energyGate and low-RA voiceless fricative suppression`() {
        val nFrames = 24
        val m33 = FloatArray(nFrames * M33Contract.M33_WIDTH) { idx ->
            M33Contract.REST_M33_PHYS[idx % M33Contract.M33_WIDTH]
        }
        val f0Voiced = FloatArray(nFrames) { 1f }
        val energyGate = FloatArray(nFrames) { 1f }

        // Frames 0..7: modal voiced speech (high PR, high RA)
        for (t in 0 until 8) {
            m33[t * 33 + 20] = 600f
            m33[t * 33 + 25] = 0.28f
        }
        // Frames 8..15: voiceless fricative with low RA even if f0Voiced=1
        for (t in 8 until 16) {
            m33[t * 33 + 20] = 600f
            m33[t * 33 + 25] = 0.01f
        }
        // Frames 16..23: high PR hallucination during silence (energyGate=0)
        for (t in 16 until 24) {
            m33[t * 33 + 20] = 600f
            m33[t * 33 + 25] = 0.28f
            energyGate[t] = 0f
        }

        val (vGate, prGate) = M33VoiceMorphGates.computeM33Gates(m33, nFrames, f0Voiced, energyGate)
        assertEquals(nFrames, vGate.size)
        assertEquals(nFrames, prGate.size)

        // Modal speech center frame keeps high voicing & PR gates
        assertTrue("Expected high vGate in modal region, got ${vGate[3]}", vGate[3] > 0.7f)
        assertTrue("Expected high prGate in modal region, got ${prGate[3]}", prGate[3] > 0.9f)

        // Low-RA fricative center frame suppresses voicing gate while keeping PR gate active
        assertTrue("Expected low-RA vGate < 0.12, got ${vGate[12]}", vGate[12] < 0.12f)
        assertTrue("Expected fricative prGate > 0.85, got ${prGate[12]}", prGate[12] > 0.85f)

        // Silence tail suppresses both PR gate and voicing gate
        assertTrue("Expected silence prGate < 0.05, got ${prGate[21]}", prGate[21] < 0.05f)
        assertTrue("Expected silence vGate < 0.05, got ${vGate[21]}", vGate[21] < 0.05f)

        // Empty energyGate array must not throw and preserves frame count
        val (vEmpty, prEmpty) = M33VoiceMorphGates.computeM33Gates(m33, nFrames, f0Voiced, FloatArray(0))
        assertEquals(nFrames, vEmpty.size)
        assertEquals(nFrames, prEmpty.size)
    }

    @Test
    fun `estimateFitchGieddVtln supports off auto male female modes and custom overrides`() {
        val f0High = FloatArray(10) { 235f }
        val f0Mid = FloatArray(10) { 182.5f }
        val f0Low = FloatArray(10) { 120f }
        val voiced = FloatArray(10) { 1f }

        val offRes = AudioFrontend16kImpl.estimateFitchGieddVtln(f0High, voiced, mode = "off")
        assertEquals("off", offRes.mode)
        assertFalse(offRes.active)
        assertEquals(1.0, offRes.alphaPharynx, 1e-6)
        assertEquals(1.0, offRes.alphaOral, 1e-6)

        val maleRes = AudioFrontend16kImpl.estimateFitchGieddVtln(f0High, voiced, mode = "male")
        assertEquals("male", maleRes.mode)
        assertFalse(maleRes.active)

        val femaleRes = AudioFrontend16kImpl.estimateFitchGieddVtln(f0Low, voiced, mode = "female")
        assertEquals("female", femaleRes.mode)
        assertTrue(femaleRes.active)
        assertEquals(0.86, femaleRes.alphaPharynx, 1e-4)
        assertEquals(0.94, femaleRes.alphaOral, 1e-4)

        val femaleLowRes = AudioFrontend16kImpl.estimateFitchGieddVtln(f0Low, voiced, mode = "female_low")
        assertEquals("female_low", femaleLowRes.mode)
        assertTrue(femaleLowRes.active)
        assertEquals(0.91, femaleLowRes.alphaPharynx, 1e-4)
        assertEquals(0.96, femaleLowRes.alphaOral, 1e-4)

        val autoLow = AudioFrontend16kImpl.estimateFitchGieddVtln(f0Low, voiced, mode = "auto")
        assertEquals("auto", autoLow.mode)
        assertFalse(autoLow.active)

        val autoMid = AudioFrontend16kImpl.estimateFitchGieddVtln(f0Mid, voiced, mode = "auto")
        assertEquals("auto", autoMid.mode)
        assertTrue(autoMid.active)
        assertEquals(0.93, autoMid.alphaPharynx, 1e-4)
        assertEquals(0.97, autoMid.alphaOral, 1e-4)

        val autoHigh = AudioFrontend16kImpl.estimateFitchGieddVtln(f0High, voiced, mode = "auto")
        assertTrue(autoHigh.active)
        assertTrue(autoHigh.alphaPharynx < 0.86)

        val custom = AudioFrontend16kImpl.estimateFitchGieddVtln(
            f0Low, voiced, mode = "off", alphaPharynx = 0.82, alphaOral = 0.91, fBreakHz = 2100.0,
        )
        assertEquals("custom", custom.mode)
        assertTrue(custom.active)
        assertEquals(0.82, custom.alphaPharynx, 1e-6)
        assertEquals(0.91, custom.alphaOral, 1e-6)
        assertEquals(2100.0, custom.fBreakHz, 1e-6)

        var threw = false
        try {
            AudioFrontend16kImpl.estimateFitchGieddVtln(f0Low, voiced, mode = "bogus")
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Invalid VTLN mode should throw IllegalArgumentException", threw)
    }
}
