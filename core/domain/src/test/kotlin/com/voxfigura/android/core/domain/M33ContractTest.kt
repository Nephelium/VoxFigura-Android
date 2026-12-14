package com.voxfigura.android.core.domain

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class M33ContractTest {

    @Test
    fun `specs match 33-dim frozen contract`() {
        assertEquals(33, M33Contract.SPECS.size)
        assertEquals("HX", M33Contract.SPECS.first().name)
        assertEquals("PR", M33Contract.SPECS[20].name)
        assertEquals("Pa", M33Contract.SPECS[20].unit)
        assertEquals("SHIM", M33Contract.SPECS.last().name)
        assertEquals(19, M33Contract.M33_TO_VTL19.size)
        assertEquals(14, M33Contract.SOURCE14_M33_INDICES.size)
    }

    @Test
    fun `normalize and denormalize round-trips neutral and rest rows`() {
        val normNeutral = M33Contract.normalizeM33(M33Contract.M33_NEUTRAL)
        val roundTrip = M33Contract.denormalizeM33(normNeutral)
        assertArrayEquals(M33Contract.M33_NEUTRAL, roundTrip, 1e-4f)

        val normRest = M33Contract.normalizeM33(M33Contract.REST_M33_PHYS)
        val roundRest = M33Contract.denormalizeM33(normRest)
        assertArrayEquals(M33Contract.REST_M33_PHYS, roundRest, 1e-4f)
    }

    @Test
    fun `out-of-range physics throws explicitly without silent clamping`() {
        val bad = M33Contract.M33_NEUTRAL.copyOf()
        bad[20] = 1700.0f // PR > 1600 Pa
        assertThrows(IllegalArgumentException::class.java) {
            M33Contract.normalizeM33(bad)
        }
        assertThrows(IllegalArgumentException::class.java) {
            M33Contract.requireValidF0Hz(0f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PressurePa(-1f)
        }
    }

    @Test
    fun `sample range enforces 48 kHz half-open invariant`() {
        val range = SampleRange.of(4800, 9600)
        assertEquals(4800, range.lengthSamples)
        assertEquals(0.1, range.durationSec(M33Contract.SAMPLE_RATE_48K), 1e-9)
        assertThrows(IllegalArgumentException::class.java) {
            SampleRange.of(100, 100)
        }
    }

    @Test
    fun `m27PaToM33PhysBatch derives aspiration creaky smoothing and soft voicing ramp`() {
        fun row(f0: Float, pr: Float, xb: Float, ca: Float, ra: Float, ps: Float = 0.25f, fl: Float = 10f, shim: Float = 5f): FloatArray {
            val r = FloatArray(M33Contract.M27_WIDTH)
            for (i in 0 until 17) r[i] = M33Contract.REST_M33_PHYS[i]
            r[17] = f0
            r[18] = pr
            r[19] = xb
            r[20] = 0.05f
            r[21] = ca
            r[22] = 1.222f
            r[23] = ra
            r[24] = ps
            r[25] = fl
            r[26] = shim
            return r
        }

        val r0 = row(150f, 600f, 0.02f, 0.18f, -0.50f) // whisper/aspirated
        val r1 = row(150f, 800f, 0.05f, 0.01f, 0.90f)  // modal (adjacent to whisper -> ASP_G smoothed > 0)
        val r2 = row(62f, 750f, 0.05f, 0.00f, 0.90f, ps = 0.55f, fl = 50f, shim = 40f) // creaky (low F0)
        val r3 = row(150f, 700f, 0.05f, 0.01f, 0.13f)  // soft voicing ramp: (0.13 - 0.06)/0.14 = 0.5

        val flat = FloatArray(4 * M33Contract.M27_WIDTH)
        System.arraycopy(r0, 0, flat, 0, M33Contract.M27_WIDTH)
        System.arraycopy(r1, 0, flat, M33Contract.M27_WIDTH, M33Contract.M27_WIDTH)
        System.arraycopy(r2, 0, flat, 2 * M33Contract.M27_WIDTH, M33Contract.M27_WIDTH)
        System.arraycopy(r3, 0, flat, 3 * M33Contract.M27_WIDTH, M33Contract.M27_WIDTH)

        val res = M33Contract.m27PaToM33PhysBatch(flat, 4)
        assertEquals(0.0f, res.voiced[0], 1e-6f)
        org.junit.Assert.assertTrue("Expected whisper ASP_G >= 0.50, got ${res.m33PhysFlat[30]}", res.m33PhysFlat[30] >= 0.50f)
        assertEquals(-0.10f, res.m33PhysFlat[31], 1e-5f)

        // Frame 1 gets smoothed ASP_G from frame 0, DP = 0, voiced = 1
        org.junit.Assert.assertTrue("Expected 3-frame smoothed ASP_G > 0.1, got ${res.m33PhysFlat[33 + 30]}", res.m33PhysFlat[33 + 30] > 0.1f)
        assertEquals(0.0f, res.m33PhysFlat[33 + 27], 1e-6f)
        assertEquals(1.0f, res.voiced[1], 1e-6f)

        // Frame 2 is creaky (DP > 0)
        org.junit.Assert.assertTrue("Expected creaky DP > 0.25, got ${res.m33PhysFlat[2 * 33 + 27]}", res.m33PhysFlat[2 * 33 + 27] > 0.25f)

        // Frame 3 soft voicing ramp ~0.5
        assertEquals(0.5f, res.voiced[3], 1e-4f)
    }
}
