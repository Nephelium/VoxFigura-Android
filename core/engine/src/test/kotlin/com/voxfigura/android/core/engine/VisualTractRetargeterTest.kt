package com.voxfigura.android.core.engine

import com.voxfigura.android.core.domain.IpaPhonetics32
import com.voxfigura.android.core.domain.M33Contract
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class VisualTractRetargeterTest {

    private fun loadBundledVisualPoseBank(): Map<String, DoubleArray> {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        var poseFile: File? = null
        while (dir != null) {
            val cand = File(dir, "app/src/main/assets/voxfigura/acoustic/ipa-recorded-poses.json")
            if (cand.isFile) {
                poseFile = cand
                break
            }
            dir = dir.parentFile
        }
        assumeTrue("Staged acoustic/ipa-recorded-poses.json required for visual pose bank test", poseFile != null)
        return VisualTractRetargeter.parseAndCleanPoseBankJson(poseFile!!.readText(Charsets.UTF_8))
    }

    private fun neutralTract19Double(): DoubleArray = doubleArrayOf(
        0.51, -4.699, -0.119, -4.507, -0.013, 0.875, 0.35, -0.1,
        0.098, -1.73, 3.37, -0.96, 1.38, -0.62, 0.0, 0.0, 0.0, 0.0, 0.0,
    )

    private fun neutralTract19Float(): FloatArray = FloatArray(19) { neutralTract19Double()[it].toFloat() }

    private fun buildSpans(segments: List<Triple<String, Int, String>>): Pair<Int, List<AnnotationSpanInput>> {
        var cursor = 0
        val spans = ArrayList<AnnotationSpanInput>(segments.size)
        for ((ipa, dur, phase) in segments) {
            spans.add(
                AnnotationSpanInput(
                    startFrame = cursor,
                    endFrame = cursor + dur,
                    startSample = cursor * 240,
                    endSample = (cursor + dur) * 240,
                    ipa = ipa,
                    phase = phase,
                ),
            )
            cursor += dur
        }
        return cursor to spans
    }

    private fun buildSyntheticM33FromTract19(n50: Int, baseTract19: FloatArray): FloatArray {
        val m33 = FloatArray(n50 * 33)
        val indices17 = VisualTractRetargeter.TRACT17_TO_19
        for (t in 0 until n50) {
            val off = t * 33
            System.arraycopy(M33Contract.REST_M33_PHYS, 0, m33, off, 33)
            for (k in 0 until 17) m33[off + k] = baseTract19[indices17[k]]
            m33[off + 17] = baseTract19[14]
            m33[off + 18] = baseTract19[15]
            m33[off + 19] = 0.0f
            m33[off + 20] = 680.0f
        }
        return m33
    }

    @Test
    fun `pose bank cleaning fixes audited entries and synthesizes missing core IPA symbols`() {
        val bank = loadBundledVisualPoseBank()
        assertTrue("Expected >= 210 cleaned poses, got ${bank.size}", bank.size >= 210)

        // 1. Labiodental f/v widened slit
        for (sym in listOf("f", "v")) {
            val p = bank[sym]
            assertNotNull("Expected $sym in pose bank", p)
            assertEquals(-0.30, p!![VisualTractRetargeter.IDX_LP], 1e-6)
            assertEquals(0.68, p[VisualTractRetargeter.IDX_LD], 1e-6)
        }

        // 2. Velar TBX/TBY fix
        for (sym in listOf("k", "kʰ", "ɡ", "ʟ")) {
            val p = bank[VisualTractRetargeter.normalizeLookupKey(sym)]
            assertNotNull("Expected $sym in pose bank", p)
            assertEquals(0.25, p!![VisualTractRetargeter.IDX_TBX], 1e-6)
            assertEquals(0.55, p[VisualTractRetargeter.IDX_TBY], 1e-6)
        }
        for (sym in listOf("ŋ", "ŋ̊")) {
            val p = bank[VisualTractRetargeter.normalizeLookupKey(sym)]
            assertNotNull("Expected $sym in pose bank", p)
            assertEquals(0.30, p!![VisualTractRetargeter.IDX_TBX], 1e-6)
            assertEquals(0.42, p[VisualTractRetargeter.IDX_TBY], 1e-6)
        }

        // 3. Dentolabial stops/nasals
        val pDent = bank[VisualTractRetargeter.normalizeLookupKey("p͆")]
        assertNotNull(pDent)
        assertEquals(0.05, pDent!![VisualTractRetargeter.IDX_LD], 1e-6)
        assertEquals(-0.22, pDent[VisualTractRetargeter.IDX_LP], 1e-6)
        val mDent = bank[VisualTractRetargeter.normalizeLookupKey("m͆")]
        assertNotNull(mDent)
        assertEquals(0.50, mDent!![VisualTractRetargeter.IDX_VO], 1e-6)

        // 4. t͇s͇ʰ restored to s
        val sPose = bank["s"]!!
        val tsAlv = bank[VisualTractRetargeter.normalizeLookupKey("t͇s͇ʰ")]
        assertNotNull(tsAlv)
        assertArrayEquals(sPose, tsAlv!!, 1e-9)

        // 5. HX cap & l̪ fix
        val td = bank[VisualTractRetargeter.normalizeLookupKey("t̪s̪")]!!
        assertTrue(td[VisualTractRetargeter.IDX_HX] <= 0.65 + 1e-9)
        val ld = bank[VisualTractRetargeter.normalizeLookupKey("l̪")]!!
        assertEquals(0.45, ld[VisualTractRetargeter.IDX_HX], 1e-6)
        assertEquals(0.50, ld[VisualTractRetargeter.IDX_VS], 1e-6)
        assertEquals(-2.10, ld[VisualTractRetargeter.IDX_TCY], 1e-6)

        // 6. Synthesized missing symbols
        for (sym in listOf("r", "r̥", "r̊", "ɫ", "ɿ", "ʮ", "ʅ", "ʯ", "ɚ", "ɝ", "ȶ", "ȡ")) {
            val p = bank[VisualTractRetargeter.normalizeLookupKey(sym)]
            assertNotNull("Expected synthesized symbol $sym", p)
            for (d in 0 until 19) {
                assertTrue(
                    "Out of JD2 bounds for $sym[$d]=${p!![d]}",
                    p[d] in VisualTractRetargeter.TRACT19_JD2_MIN[d]..VisualTractRetargeter.TRACT19_JD2_MAX[d],
                )
            }
        }
        assertEquals(0.48, bank["r"]!![VisualTractRetargeter.IDX_TTY], 1e-6)
        assertEquals(-0.80, bank["ɫ"]!![VisualTractRetargeter.IDX_TS3], 1e-6)
        assertEquals(0.78, bank["ʮ"]!![VisualTractRetargeter.IDX_LP], 1e-6)
        assertEquals(3.35, bank["ɚ"]!![VisualTractRetargeter.IDX_TTX], 1e-6)
    }

    @Test
    fun `Recasens DAC mask honors primary articulators glottal freedom and nasal VO context`() {
        // Glottal stop /ʔ/ keeps all oral articulators strictly 0.0
        val wGlottal = VisualTractRetargeter.computeVisualDacMask19("ʔ")
        val oralDims = intArrayOf(0, 1, 2, 3, 4, 5, 6, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18)
        for (d in oralDims) {
            assertEquals("Expected glottal oral dim $d == 0.0", 0.0, wGlottal[d], 1e-9)
        }
        assertEquals(0.65, wGlottal[VisualTractRetargeter.IDX_VO], 1e-6)
        val wGlottalNearNasal = VisualTractRetargeter.computeVisualDacMask19("h", nextIsNasal = true)
        assertEquals(0.0, wGlottalNearNasal[VisualTractRetargeter.IDX_VO], 1e-9)

        // Bilabial stop/nasal leaves LP free (0.0) while pinning LD=1.0
        val wM = VisualTractRetargeter.computeVisualDacMask19("m")
        assertEquals(1.0, wM[VisualTractRetargeter.IDX_LD], 1e-6)
        assertEquals(0.0, wM[VisualTractRetargeter.IDX_LP], 1e-6)
        assertEquals(0.96, wM[VisualTractRetargeter.IDX_VO], 1e-6)

        // Non-coronal laterals ʎ / ʟ constrain TS3/TS2
        for (lat in listOf("ʎ", "ʟ")) {
            val wLat = VisualTractRetargeter.computeVisualDacMask19(lat)
            assertEquals(0.95, wLat[VisualTractRetargeter.IDX_TS3], 1e-6)
            assertEquals(0.72, wLat[VisualTractRetargeter.IDX_TS2], 1e-6)
        }

        // Pharyngeal ħ constrains HX/HY/TCX/TCY
        val wPhar = VisualTractRetargeter.computeVisualDacMask19("ħ")
        assertEquals(0.92, wPhar[VisualTractRetargeter.IDX_HX], 1e-6)
        assertEquals(0.88, wPhar[VisualTractRetargeter.IDX_HY], 1e-6)
        assertEquals(0.92, wPhar[VisualTractRetargeter.IDX_TCX], 1e-6)

        // Sibilant s elevates JA to 0.85 and TS3 to 0.92
        val wS = VisualTractRetargeter.computeVisualDacMask19("s")
        assertEquals(0.85, wS[VisualTractRetargeter.IDX_JA], 1e-6)
        assertEquals(0.92, wS[VisualTractRetargeter.IDX_TS3], 1e-6)

        // Palatal glide j keeps LP/LD free for rounding anticipation
        val wJ = VisualTractRetargeter.computeVisualDacMask19("j")
        assertEquals(0.0, wJ[VisualTractRetargeter.IDX_LP], 1e-6)
        assertEquals(0.0, wJ[VisualTractRetargeter.IDX_LD], 1e-6)

        // Vowel VO context softening
        assertEquals(0.88, VisualTractRetargeter.computeVisualDacMask19("a")[VisualTractRetargeter.IDX_VO], 1e-6)
        assertEquals(0.40, VisualTractRetargeter.computeVisualDacMask19("a", nextIsNasal = true)[VisualTractRetargeter.IDX_VO], 1e-6)
        assertEquals(0.12, VisualTractRetargeter.computeVisualDacMask19("a", prevIsNasal = true, nextIsNasal = true)[VisualTractRetargeter.IDX_VO], 1e-6)
        assertEquals(0.95, VisualTractRetargeter.computeVisualDacMask19("ã", nextIsNasal = true)[VisualTractRetargeter.IDX_VO], 1e-6)

        // Auto-root TRX/TRY are never pinned
        val wVel = VisualTractRetargeter.computeVisualDacMask19("kʷ")
        assertEquals(0.0, wVel[VisualTractRetargeter.IDX_TRX], 1e-9)
        assertEquals(0.0, wVel[VisualTractRetargeter.IDX_TRY], 1e-9)
        assertEquals(0.94, wVel[VisualTractRetargeter.IDX_LP], 1e-6)

        // Public IpaPhonetics32 classification helper sanity
        val infoPh = IpaPhonetics32.classifyIpaForDiacritics("ħ")
        assertEquals("pharyngeal", infoPh.primaryPlace)
        assertEquals("fricative", infoPh.manner)
    }

    @Test
    fun `2+2 IIR and variable-stiffness 3rd-order RK4 ODE preserve DC and avoid overshoot`() {
        val dt = 0.005
        val n = 120
        val dc = DoubleArray(n) { 1.25 }

        // Exact unit DC gain & zero startup transient on constant input
        val qta2Dc = VisualTractRetargeter.qta2_1d(dc, dt, 0.015)
        val asymDc = VisualTractRetargeter.asym2Plus2CritDamped1d(dc, dt, 0.020, 0.013)
        val tauVar = DoubleArray(n) { i -> if (i in 40..70) 0.006 else 0.015 }
        val odeDc = VisualTractRetargeter.varStiffnessQta3Ode1d(dc, tauVar, dt)
        for (i in 0 until n) {
            assertEquals("qta2 DC mismatch at $i", 1.25, qta2Dc[i], 1e-12)
            assertEquals("asym2+2 DC mismatch at $i", 1.25, asymDc[i], 1e-12)
            assertEquals("varStiffness ODE DC mismatch at $i", 1.25, odeDc[i], 1e-12)
        }

        // Step response must stay strictly inside [0, 1] (zero overshoot) and reach target cleanly
        val step = DoubleArray(n) { i -> if (i >= 50) 1.0 else 0.0 }
        val asymStep = VisualTractRetargeter.asym2Plus2CritDamped1d(step, dt, 0.015, 0.014)
        for (i in 0 until n) {
            assertTrue("2+2 IIR undershoot at $i: ${asymStep[i]}", asymStep[i] >= -1e-9)
            assertTrue("2+2 IIR overshoot at $i: ${asymStep[i]}", asymStep[i] <= 1.0 + 1e-9)
        }
        assertTrue("2+2 IIR should start near 0", asymStep[0] < 0.01)
        assertTrue("2+2 IIR should converge near 1", asymStep[n - 1] > 0.99)

        // Ballistic closure pulse with smooth quintic-collared stiffness transition (0.013 -> 0.0085 s)
        val pulse = DoubleArray(n) { i -> if (i in 45..65) 1.0 else 0.0 }
        val rawStiff = doubleArrayOf(0.2, 0.5, 0.8, 1.0, 0.8, 0.5, 0.2)
        val kern = DoubleArray(rawStiff.size) { VisualTractRetargeter.quinticSmoothstep(rawStiff[it]) }
        val kernSum = kern.sum()
        for (i in kern.indices) kern[i] /= kernSum
        val smoothTau = DoubleArray(n) { i ->
            var conv = 0.0
            for (k in kern.indices) {
                val src = (i + 3 - k).coerceIn(0, n - 1)
                conv += pulse[src] * kern[k]
            }
            val clSm = max(pulse[i], conv).coerceIn(0.0, 1.0)
            (1.0 - clSm) * 0.013 + clSm * 0.0085
        }
        val odePulse = VisualTractRetargeter.varStiffnessQta3Ode1d(pulse, smoothTau, dt)
        assertTrue(odePulse.all { it.isFinite() })
        assertTrue("ODE pulse should reach > 0.95 inside closure, got ${odePulse[55]}", odePulse[55] > 0.95)
        assertTrue("ODE pulse must not overshoot > 1.005, got ${odePulse.max()}", odePulse.max() <= 1.005)
        assertTrue("ODE pulse must not undershoot < -0.005, got ${odePulse.min()}", odePulse.min() >= -0.005)

        // Extreme abrupt stiffness step down to tau=5 ms remains unconditionally stable and finite
        val abruptTau = DoubleArray(n) { i -> if (i in 45..65) 0.005 else 0.015 }
        val odeAbrupt = VisualTractRetargeter.varStiffnessQta3Ode1d(pulse, abruptTau, dt)
        assertTrue(odeAbrupt.all { it.isFinite() })
        assertTrue("Abrupt stiffness ODE should reach > 0.95 inside closure", odeAbrupt[55] > 0.95)
    }

    @Test
    fun `anatomical pose resolution splits affricates and retargeting steers full phonetic matrix`() {
        val bank = loadBundledVisualPoseBank()

        // Affricate two-phase split
        val tcClo = VisualTractRetargeter.resolveVisualAnatomicalPose19("tɕ", bank, role = "closure", isClosure = true)
        val tcRel = VisualTractRetargeter.resolveVisualAnatomicalPose19("tɕ", bank, role = "release", isRelease = true)
        assertNotNull(tcClo)
        assertNotNull(tcRel)
        var diffSq = 0.0
        for (d in 0 until 19) diffSq += (tcClo!![d] - tcRel!![d]) * (tcClo[d] - tcRel[d])
        assertTrue("Affricate closure & release targets must differ", sqrt(diffSq) > 0.15)

        // Full phrase covering [m i ŋ], [ʂ a ɕ i l a f a ħ a r a tɕ i]
        val (total200, spans) = buildSpans(
            listOf(
                Triple("sil", 16, "silence"),
                Triple("m", 24, "normal"),
                Triple("i", 36, "normal"),
                Triple("ŋ", 44, "normal"),
                Triple("ʂ", 32, "normal"),
                Triple("a", 28, "normal"),
                Triple("ɕ", 32, "normal"),
                Triple("l", 32, "normal"),
                Triple("f", 32, "normal"),
                Triple("ħ", 32, "normal"),
                Triple("r", 36, "normal"),
                Triple("tɕ", 20, "closure"),
                Triple("tɕ", 24, "release"),
                Triple("sil", 16, "silence"),
            ),
        )
        val base200 = Array(total200) { neutralTract19Double() }
        val rSpan = spans[10]
        val trills = listOf(TrillSpanInput(rSpan.startFrame / 200.0, rSpan.endFrame / 200.0, "r"))
        val res = VisualTractRetargeter.retargetVisualTract200Hz(
            baseTract19_200 = base200,
            spans = spans,
            poseBank = bank,
            trillSpans = trills,
            stepHz = 200,
        )
        assertTrue(res.applied)
        val sample50 = IntArray((total200 + 3) / 4) { t -> min(t * 4 + 2, total200 - 1) }
        val vis50 = VisualTractRetargeter.downsampleVisualTract200To50(res.visualTract19_200hz, sample50)
        assertEquals(sample50.size, vis50.size)

        // All frames finite and strictly within JD2 bounds
        for (t in vis50.indices) {
            for (d in 0 until 19) {
                val v = vis50[t][d].toDouble()
                assertTrue("Non-finite at [$t][$d]", v.isFinite())
                assertTrue(
                    "Out of bounds at [$t][$d]=$v",
                    v >= VisualTractRetargeter.TRACT19_JD2_MIN[d] - 1e-5 &&
                        v <= VisualTractRetargeter.TRACT19_JD2_MAX[d] + 1e-5,
                )
            }
        }

        fun midPose50(spanIdx: Int): FloatArray {
            val sp = spans[spanIdx]
            val mid200 = (sp.startFrame + sp.endFrame) / 2
            return vis50[min(vis50.lastIndex, mid200 / 4)]
        }

        val ngPose = midPose50(3)
        val shPose = midPose50(4)
        val cjPose = midPose50(6)
        val lPose = midPose50(7)
        val fPose = midPose50(8)
        val hPose = midPose50(9)
        assertTrue("Expected open velum for [ŋ], got VO=${ngPose[7]}", ngPose[7] >= 0.35f)
        assertTrue("Expected tongue tip clear of teeth for [ŋ], got TTX=${ngPose[10]}", ngPose[10] <= 3.90f)
        assertTrue("Expected raised curled tip for [ʂ], got TTY=${shPose[11]}", shPose[11] > 0.45f)
        assertTrue("Expected raised blade for [ɕ], got TBY=${cjPose[13]}", cjPose[13] > 0.90f)
        assertTrue("Expected lateral side drop for [l], got TS3=${lPose[18]}", lPose[18] < -0.45f)
        assertTrue("Expected retracted lip for [f], got LP=${fPose[4]}", fPose[4] < -0.10f)
        assertTrue("Expected pharyngeal retraction for [ħ], got TCX=${hPose[8]}", hPose[8] < -0.25f)

        // Trill [r] has dynamic TTY oscillation across its span
        val rStart50 = rSpan.startFrame / 4
        val rEnd50 = min(vis50.size, rSpan.endFrame / 4)
        var rMin = Float.POSITIVE_INFINITY
        var rMax = Float.NEGATIVE_INFINITY
        for (t in rStart50 until rEnd50) {
            rMin = min(rMin, vis50[t][11])
            rMax = max(rMax, vis50[t][11])
        }
        assertTrue("Expected visible trill oscillation on [r], ptp=${rMax - rMin}", (rMax - rMin) > 0.08f)

        // Zero spillover on unconstrained glottal span
        val flat200 = Array(100) { neutralTract19Double() }
        val hSpans = listOf(AnnotationSpanInput(20, 80, 4800, 19200, "h", "normal"))
        val hRes = VisualTractRetargeter.retargetVisualTract200Hz(flat200, hSpans, bank)
        assertTrue(hRes.applied)
        for (i in 0 until 100) {
            for (d in 0 until 19) {
                assertEquals("Glottal spillover at [$i][$d]", flat200[i][d], hRes.visualTract19_200hz[i][d], 1e-6)
            }
        }
    }

    @Test
    fun `decoupled pipeline gates physical mode honors locks custom bell VoQS HY and keeps acoustic track untouched`() {
        val bank = loadBundledVisualPoseBank()
        val (size, spans) = buildSpans(
            listOf(
                Triple("i", 24, "normal"),
                Triple("ŋ", 36, "normal"),
                Triple("a", 40, "normal"),
            ),
        )
        val sample = IntArray((size + 3) / 4) { t -> min(t * 4 + 2, size - 1) }
        val n50 = sample.size
        val baseTract = neutralTract19Float()
        val m33Pre = buildSyntheticM33FromTract19(n50, baseTract)
        val m33Final = m33Pre.copyOf()
        val m33FinalSnapshot = m33Final.copyOf()

        fun makeReq(
            synthMode: String = "neural",
            poseSource: String? = "model",
            spanOverride: List<AnnotationSpanInput> = spans,
            voqsHyDelta50: FloatArray? = null,
            lhFrames: FloatArray? = null,
            manualRootFrames: BooleanArray? = null,
        ): AnnotationTrajectoryRequest = AnnotationTrajectoryRequest(
            stepHz = 200,
            sampleCount = size * 240,
            tractFrames19 = List(size) { baseTract.copyOf() },
            f0Hz = FloatArray(size) { 145f },
            pressurePa = FloatArray(size) { 680f },
            larynxHeightFrames = lhFrames,
            manualRootFrames = manualRootFrames,
            predictArticulation = true,
            poseSource = poseSource,
            spans = spanOverride,
            voqsHyDelta50hz = voqsHyDelta50,
            synthMode = synthMode,
        )

        // 1. Physical mode must NOT run visual retargeting
        val physOut = CoreSynthesisPipeline.computeDecoupledVisualOutputs(
            req = makeReq(synthMode = "physical"),
            m33PreBellVoqsTrill50 = m33Pre,
            m33Final50 = m33Final,
            sampleIdx50 = sample,
            locks200 = FloatArray(size * 27),
            protectedWeights200 = FloatArray(size),
            customSpan200 = BooleanArray(size),
            visualAllowSpans = BooleanArray(spans.size) { true },
            keepRef200 = null,
            manRoot200 = BooleanArray(size),
            lh200 = FloatArray(size),
            trillSpans = emptyList(),
            poseBank = bank,
        )
        assertFalse(physOut.applied)
        assertNull(physOut.visualTract19_50hz)

        // 2. Neural mode retargets [ŋ] VO > 0.35 without mutating m33Final50
        val neuralOut = CoreSynthesisPipeline.computeDecoupledVisualOutputs(
            req = makeReq(
                synthMode = "neural",
                voqsHyDelta50 = FloatArray(n50) { 0.35f },
                lhFrames = FloatArray(size) { 0.42f },
            ),
            m33PreBellVoqsTrill50 = m33Pre,
            m33Final50 = m33Final,
            sampleIdx50 = sample,
            locks200 = FloatArray(size * 27),
            protectedWeights200 = FloatArray(size),
            customSpan200 = BooleanArray(size),
            visualAllowSpans = BooleanArray(spans.size) { true },
            keepRef200 = null,
            manRoot200 = BooleanArray(size),
            lh200 = FloatArray(size) { 0.42f },
            trillSpans = emptyList(),
            poseBank = bank,
        )
        assertTrue(neuralOut.applied)
        assertNotNull(neuralOut.visualTract19_50hz)
        assertArrayEquals("Acoustic m33Final50 must remain bit-identical", m33FinalSnapshot, m33Final, 0f)
        val ngMid50 = 10 // frame 42 @ 200 Hz -> frame 10 @ 50 Hz
        assertTrue("Expected retargeted [ŋ] VO > 0.35, got ${neuralOut.visualTract19_50hz!![ngMid50][7]}", neuralOut.visualTract19_50hz!![ngMid50][7] > 0.35f)
        // Larynx height preserved
        assertEquals(0.42f, neuralOut.visualLarynxHeight50hz!![ngMid50], 1e-4f)

        // Verify VoQS HY delta shifts visual HY upward relative to zero-delta baseline
        val neuralNoHy = CoreSynthesisPipeline.computeDecoupledVisualOutputs(
            req = makeReq(synthMode = "neural"),
            m33PreBellVoqsTrill50 = m33Pre,
            m33Final50 = m33Final,
            sampleIdx50 = sample,
            locks200 = FloatArray(size * 27),
            protectedWeights200 = FloatArray(size),
            customSpan200 = BooleanArray(size),
            visualAllowSpans = BooleanArray(spans.size) { true },
            keepRef200 = null,
            manRoot200 = BooleanArray(size),
            lh200 = FloatArray(size),
            trillSpans = emptyList(),
            poseBank = bank,
        )
        val hyShift = neuralOut.visualTract19_50hz!![20][1] - neuralNoHy.visualTract19_50hz!![20][1]
        assertTrue("Expected VoQS HY delta ~+0.35 on [a], got $hyShift", hyShift > 0.28f)

        // 3. Locked / custom [ŋ] yields cleanly to user coordinates (VO stays near -0.10, not retargeted to +0.50)
        val locks = FloatArray(size * 27)
        for (i in spans[1].startFrame until spans[1].endFrame) {
            for (c in 0 until 17) locks[i * 27 + c] = 1f
        }
        val lockedOut = CoreSynthesisPipeline.computeDecoupledVisualOutputs(
            req = makeReq(synthMode = "neural"),
            m33PreBellVoqsTrill50 = m33Pre,
            m33Final50 = m33Final,
            sampleIdx50 = sample,
            locks200 = locks,
            protectedWeights200 = FloatArray(size),
            customSpan200 = BooleanArray(size),
            visualAllowSpans = booleanArrayOf(true, false, true),
            keepRef200 = null,
            manRoot200 = BooleanArray(size),
            lh200 = FloatArray(size),
            trillSpans = emptyList(),
            poseBank = bank,
        )
        assertTrue(
            "Locked [ŋ] VO must stay near base (-0.10), got ${lockedOut.visualTract19_50hz!![ngMid50][7]}",
            abs(lockedOut.visualTract19_50hz!![ngMid50][7] - (-0.10f)) < 0.03f,
        )

        val customMask = BooleanArray(size) { i -> i in spans[1].startFrame until spans[1].endFrame }
        val customOut = CoreSynthesisPipeline.computeDecoupledVisualOutputs(
            req = makeReq(synthMode = "neural", poseSource = "custom"),
            m33PreBellVoqsTrill50 = m33Pre,
            m33Final50 = m33Final,
            sampleIdx50 = sample,
            locks200 = FloatArray(size * 27),
            protectedWeights200 = FloatArray(size),
            customSpan200 = customMask,
            visualAllowSpans = booleanArrayOf(true, false, true),
            keepRef200 = null,
            manRoot200 = BooleanArray(size),
            lh200 = FloatArray(size),
            trillSpans = emptyList(),
            poseBank = bank,
        )
        assertTrue(
            "Custom [ŋ] VO must stay near base (-0.10), got ${customOut.visualTract19_50hz!![ngMid50][7]}",
            abs(customOut.visualTract19_50hz!![ngMid50][7] - (-0.10f)) < 0.03f,
        )

        // 4. Bell overlays (`pose_delta` and `target_params` + manual root TRX)
        val bellDeltaSpans = listOf(
            spans[0],
            spans[1],
            spans[2].copy(m27Delta = mapOf(7 to 0.45f), t19Delta = mapOf(14 to -0.50f)),
        )
        val bellDeltaOut = CoreSynthesisPipeline.computeDecoupledVisualOutputs(
            req = makeReq(synthMode = "neural", spanOverride = bellDeltaSpans),
            m33PreBellVoqsTrill50 = m33Pre,
            m33Final50 = m33Final,
            sampleIdx50 = sample,
            locks200 = FloatArray(size * 27),
            protectedWeights200 = FloatArray(size),
            customSpan200 = BooleanArray(size),
            visualAllowSpans = BooleanArray(spans.size) { true },
            keepRef200 = null,
            manRoot200 = BooleanArray(size),
            lh200 = FloatArray(size),
            trillSpans = emptyList(),
            poseBank = bank,
        )
        val aMid50 = 20 // frame 80 @ 200 Hz -> frame 20 @ 50 Hz
        val dVo = bellDeltaOut.visualTract19_50hz!![aMid50][7] - neuralNoHy.visualTract19_50hz!![aMid50][7]
        assertTrue("Expected bell pose_delta VO lift > 0.30, got $dVo", dVo > 0.30f)
        assertTrue("Expected manual_root=true during TRX bell edit", bellDeltaOut.visualManualRoot50hz!![aMid50])

        val bellTargetSpans = listOf(
            spans[0],
            spans[1],
            spans[2].copy(m27Target = mapOf(7 to 0.90f)),
        )
        val bellTargetOut = CoreSynthesisPipeline.computeDecoupledVisualOutputs(
            req = makeReq(synthMode = "neural", spanOverride = bellTargetSpans),
            m33PreBellVoqsTrill50 = m33Pre,
            m33Final50 = m33Final,
            sampleIdx50 = sample,
            locks200 = FloatArray(size * 27),
            protectedWeights200 = FloatArray(size),
            customSpan200 = BooleanArray(size),
            visualAllowSpans = BooleanArray(spans.size) { true },
            keepRef200 = null,
            manRoot200 = BooleanArray(size),
            lh200 = FloatArray(size),
            trillSpans = emptyList(),
            poseBank = bank,
        )
        // With bell_protect_mask shielding user bell targets from accel-guard attenuation, [a] reaches ~0.90 WYSIWYG.
        assertEquals(0.90f, bellTargetOut.visualTract19_50hz!![aMid50][7], 0.08f)

        // Upstream parity case (`test_visual_tract_retarget.py:295`): 300 ms [a] with target_params={"VO": 0.90}
        val nSingle = 60
        val sampleSingle = IntArray((nSingle + 3) / 4) { t -> min(t * 4 + 2, nSingle - 1) }
        val singleSpan = listOf(
            AnnotationSpanInput(0, nSingle, 0, nSingle * 240, "a", "normal", m27Target = mapOf(7 to 0.90f)),
        )
        val singleM33 = buildSyntheticM33FromTract19(sampleSingle.size, baseTract)
        val singleReq = AnnotationTrajectoryRequest(
            stepHz = 200,
            sampleCount = nSingle * 240,
            tractFrames19 = List(nSingle) { baseTract.copyOf() },
            f0Hz = FloatArray(nSingle) { 135f },
            pressurePa = FloatArray(nSingle) { 680f },
            predictArticulation = true,
            poseSource = "model",
            spans = singleSpan,
            synthMode = "neural",
        )
        val singleTargetOut = CoreSynthesisPipeline.computeDecoupledVisualOutputs(
            req = singleReq,
            m33PreBellVoqsTrill50 = singleM33,
            m33Final50 = singleM33.copyOf(),
            sampleIdx50 = sampleSingle,
            locks200 = FloatArray(nSingle * 27),
            protectedWeights200 = FloatArray(nSingle),
            customSpan200 = BooleanArray(nSingle),
            visualAllowSpans = booleanArrayOf(true),
            keepRef200 = null,
            manRoot200 = BooleanArray(nSingle),
            lh200 = FloatArray(nSingle),
            trillSpans = emptyList(),
            poseBank = bank,
        )
        assertTrue(
            "Expected bell target_params VO > 0.78 at peak, got ${singleTargetOut.visualTract19_50hz!![7][7]}",
            singleTargetOut.visualTract19_50hz!![7][7] > 0.78f,
        )
    }

    @Test
    fun `overlapping bell targets override without double offset and locked ref frames keep VoQS HY`() {
        val bank = loadBundledVisualPoseBank()
        val base200 = Array(80) { neutralTract19Double() }
        val spans = listOf(AnnotationSpanInput(0, 80, 0, 80 * 240, "a", "normal"))
        val overlays = listOf(
            VisualBellOverlay(10, 70, 0.5, m27Target = mapOf(7 to 0.25f)),
            VisualBellOverlay(10, 70, 0.5, m27Target = mapOf(7 to 0.85f)),
        )
        val res = VisualTractRetargeter.retargetVisualTract200Hz(base200, spans, bank, bellOverlays = overlays)
        assertTrue(res.applied)
        assertEquals(0.85, res.visualTract19_200hz[40][7], 0.05)

        // Overlapping delta pushing past VO max (1.5) followed by target computes against clamped value
        val clampedOverlays = listOf(
            VisualBellOverlay(10, 70, 0.5, m27Delta = mapOf(7 to 2.5f)),
            VisualBellOverlay(10, 70, 0.5, m27Target = mapOf(7 to 0.70f)),
        )
        val resClamped = VisualTractRetargeter.retargetVisualTract200Hz(base200, spans, bank, bellOverlays = clampedOverlays)
        assertTrue(resClamped.applied)
        assertEquals(0.70, resClamped.visualTract19_200hz[40][7], 0.05)

        // Locked reference inpaint frames preserve verbatim reference VO under bell overlay AND keep VoQS HY delta
        val size = 66
        val sample = IntArray((size + 3) / 4) { t -> min(t * 4 + 2, size - 1) }
        val n50 = sample.size
        val baseTract = neutralTract19Float()
        val refPhys50 = Array(n50) {
            M33Contract.REST_M33_PHYS.copyOf().also { row ->
                for (k in 0 until 17) row[k] = baseTract[VisualTractRetargeter.TRACT17_TO_19[k]]
                row[7] = -0.10f
                row[1] = -4.50f
            }
        }
        val m33Pre = buildSyntheticM33FromTract19(n50, baseTract)
        val keepRef200 = FloatArray(size) { i -> if (i in 20 until 46) 1.0f else 0.0f }
        val refSpans = listOf(
            AnnotationSpanInput(0, 20, 0, 20 * 240, "a", "normal"),
            AnnotationSpanInput(20, 46, 20 * 240, 46 * 240, "ɸ", "normal", m27Delta = mapOf(7 to 0.40f)),
            AnnotationSpanInput(46, 66, 46 * 240, 66 * 240, "a", "normal"),
        )
        val req = AnnotationTrajectoryRequest(
            stepHz = 200,
            sampleCount = size * 240,
            tractFrames19 = List(size) { baseTract.copyOf() },
            f0Hz = FloatArray(size) { 145f },
            pressurePa = FloatArray(size) { 680f },
            predictArticulation = true,
            poseSource = "model",
            spans = refSpans,
            referenceInpaint = true,
            inpaintSpans = listOf(0 to 20, 46 to 66),
            referenceM33Phys50hz = refPhys50,
            voqsHyDelta50hz = FloatArray(n50) { 0.40f },
            synthMode = "neural",
        )
        val refOut = CoreSynthesisPipeline.computeDecoupledVisualOutputs(
            req = req,
            m33PreBellVoqsTrill50 = m33Pre,
            m33Final50 = m33Pre.copyOf(),
            sampleIdx50 = sample,
            locks200 = FloatArray(size * 27),
            protectedWeights200 = FloatArray(size),
            customSpan200 = BooleanArray(size),
            visualAllowSpans = booleanArrayOf(true, false, true),
            keepRef200 = keepRef200,
            manRoot200 = BooleanArray(size),
            lh200 = FloatArray(size),
            trillSpans = emptyList(),
            poseBank = bank,
        )
        assertTrue(refOut.applied)
        val vis50 = refOut.visualTract19_50hz!!
        val coreIdx = (0 until n50).filter { sample[it] in 28..38 }
        assertTrue(coreIdx.isNotEmpty())
        for (t in coreIdx) {
            assertEquals("Locked reference VO altered at t=$t", -0.10f, vis50[t][7], 0.03f)
            assertTrue("Expected VoQS HY delta preserved on locked reference frame at t=$t, got ${vis50[t][1]}", vis50[t][1] > -4.25f)
        }
    }

    @Test
    fun `downsampleVisualTract200To50 applies exact zero-phase anti-aliasing kernel`() {
        val n = 20
        val vis200 = Array(n) { i ->
            DoubleArray(19) { d ->
                val lo = VisualTractRetargeter.TRACT19_JD2_MIN[d]
                val hi = VisualTractRetargeter.TRACT19_JD2_MAX[d]
                lo + (hi - lo) * (0.2 + 0.6 * i / (n - 1).toDouble())
            }
        }
        val idx = intArrayOf(2, 6, 10, 14, 18)
        val out = VisualTractRetargeter.downsampleVisualTract200To50(vis200, idx)
        assertEquals(5, out.size)
        for (t in idx.indices) {
            val c = idx[t]
            val i0 = (c - 1).coerceIn(0, n - 1)
            val i1 = c.coerceIn(0, n - 1)
            val i2 = (c + 1).coerceIn(0, n - 1)
            val i3 = (c + 2).coerceIn(0, n - 1)
            for (d in 0 until 19) {
                val expected = (0.15 * vis200[i0][d] + 0.35 * vis200[i1][d] + 0.35 * vis200[i2][d] + 0.15 * vis200[i3][d]).toFloat()
                assertEquals("Kernel mismatch at [$t][$d]", expected, out[t][d], 1e-5f)
            }
        }
    }
}
