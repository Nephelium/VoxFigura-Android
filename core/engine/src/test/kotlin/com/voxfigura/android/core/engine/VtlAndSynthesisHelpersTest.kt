package com.voxfigura.android.core.engine

import com.voxfigura.android.core.domain.IpaPhonetics32
import com.voxfigura.android.core.domain.M33Contract
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin

class VtlAndSynthesisHelpersTest {

    @Test
    fun `findResonances and findAntiformants match VTL transfer spectrum behavior`() {
        val bins = 1115
        val df = 48000.0 / 4096.0
        val targets = listOf(550.0 to 16.0, 1520.0 to 13.0, 2680.0 to 10.0)
        val valley = 1950.0 to 12.0

        val db = FloatArray(bins) { k ->
            val f = k * df
            var v = -10.0
            for ((f0, amp) in targets) {
                v += amp * exp(-((f - f0) / 80.0).pow(2))
            }
            v -= valley.second * exp(-((f - valley.first) / 70.0).pow(2))
            v.toFloat()
        }

        val resonances = VtlTransferAnalyzer.findResonances(db, full = true)
        assertTrue("Expected at least 3 resonances, got $resonances", resonances.size >= 3)
        assertEquals(550.0, resonances[0], 12.0)
        assertEquals(1520.0, resonances[1], 12.0)
        assertEquals(2680.0, resonances[2], 15.0)

        val (uncoupled, emptyAf) = VtlTransferAnalyzer.findAntiformants(db, portArea = 0.02, ts3 = 0.0)
        assertFalse(uncoupled)
        assertTrue(emptyAf.isEmpty())

        val (coupled, afs) = VtlTransferAnalyzer.findAntiformants(db, portArea = 0.14, ts3 = 0.0)
        assertTrue(coupled)
        assertTrue("Expected antiformant near 1950 Hz, got $afs", afs.isNotEmpty())
        assertTrue(
            "Expected antiformant near 1950 Hz, got $afs",
            afs.any { abs(it.fHz - 1950.0) < 15.0 },
        )

        val (unvoicedCoupled, ts3Afs) = VtlTransferAnalyzer.findAntiformants(db, portArea = 0.0, ts3 = -0.50)
        assertFalse(unvoicedCoupled)
        assertTrue(ts3Afs.isNotEmpty())
    }

    @Test
    fun `upsample24kTo48k doubles length preserves DC and obeys peak guard`() {
        assertEquals(0, AudioResampler2x.upsample24kTo48k(FloatArray(0)).size)

        val dc = FloatArray(64) { 0.4f }
        val dcUp = AudioResampler2x.upsample24kTo48k(dc)
        assertEquals(128, dcUp.size)
        for (v in dcUp) {
            assertEquals(0.4f, v, 1e-4f)
        }

        val sine24k = FloatArray(480) { i -> 0.5f * sin(2.0 * PI * 1000.0 * i / 24000.0).toFloat() }
        val sine48k = AudioResampler2x.upsample24kTo48k(sine24k)
        assertEquals(960, sine48k.size)
        var maxErr = 0.0
        for (i in 40 until 920) {
            val expected = 0.5 * sin(2.0 * PI * 1000.0 * i / 48000.0)
            maxErr = maxOf(maxErr, abs(sine48k[i].toDouble() - expected))
        }
        assertTrue("1 kHz interpolation maxErr=$maxErr", maxErr < 1e-3)

        val hot = FloatArray(32) { 1.5f }
        val guarded = AudioResampler2x.upsample24kTo48k(hot)
        assertTrue(guarded.all { abs(it) <= 0.9801f })
    }

    @Test
    fun `HighF0ModalGuard follows 330 to 390 Hz source ramp and 330 to 420 Hz bridged tract guard`() {
        assertEquals(0.0f, HighF0ModalGuard.weight(200f), 1e-6f)
        assertEquals(0.0f, HighF0ModalGuard.weight(330f), 1e-6f)
        assertEquals(0.5f, HighF0ModalGuard.weight(360f), 1e-5f)
        assertEquals(1.0f, HighF0ModalGuard.weight(390f), 1e-6f)
        assertEquals(1.0f, HighF0ModalGuard.weight(520f), 1e-6f)

        assertEquals(0.0f, HighF0ModalGuard.tractWeight(330f), 1e-6f)
        assertEquals(0.5f, HighF0ModalGuard.tractWeight(375f), 1e-5f)
        assertEquals(1.0f, HighF0ModalGuard.tractWeight(420f), 1e-6f)
        assertEquals(1.0f, HighF0ModalGuard.tractWeight(1175f), 1e-6f)

        // Short voiceless consonant gap between 880 Hz vowels bridges smoothly to 880 Hz;
        // leading unvoiced consonant holds a flat 8-frame plateau before decaying; VoQS-locked voiced frame acts as a 0 Hz barrier.
        val tBridge = 24
        val f0Bridge = FloatArray(tBridge) { 880f }
        val vBridge = FloatArray(tBridge) { 1f }
        val unmBridge = BooleanArray(tBridge) { true }
        // Frames 0..3 leading voiceless, 4..9 voiced 880 Hz, 10..13 medial voiceless, 14..18 voiced 880 Hz, 19..23 VoQS-locked
        for (t in 0..3) vBridge[t] = 0f
        for (t in 10..13) vBridge[t] = 0f
        for (t in 19..23) unmBridge[t] = false
        val bridged = HighF0ModalGuard.bridgeHighF0ForTractGuard(f0Bridge, vBridge, unmBridge)
        assertEquals(880f, bridged[0], 1e-4f)
        assertEquals(880f, bridged[3], 1e-4f)
        assertEquals(880f, bridged[11], 1e-4f)
        assertEquals(880f, bridged[12], 1e-4f)
        assertEquals(0f, bridged[20], 1e-6f)

        // mergeModalAndTractOutputs respects explicit LH pin (dim 19) & tractLk50 while anchoring unmarked tract dims 0..18
        val tCnt = 12
        val baseOut = FloatArray(tCnt * 33) { idx -> -0.3f + 0.6f * (idx.toFloat() / (tCnt * 33 - 1).toFloat()) }
        val modalOut = FloatArray(tCnt * 33) { 0f }
        val pinLh = FloatArray(tCnt * 33)
        for (t in 0 until tCnt) pinLh[t * 33 + 19] = 1f
        val tractLk = FloatArray(tCnt * 17)
        tractLk[2 * 17 + 5] = 1f // lock LD (dim 5) on frame 2
        val merged = HighF0ModalGuard.mergeModalAndTractOutputs(
            outBaseNorm = baseOut,
            outModalNorm = modalOut,
            pinMask33 = pinLh,
            f0Hz = FloatArray(tCnt) { 880f },
            voicedIn = FloatArray(tCnt) { if (it in 4..6) 0f else 1f },
            voLk50 = null,
            prLk50 = null,
            tractLk50Flat17 = tractLk,
            anchor50 = null,
            tCount = tCnt,
        )
        for (t in 0 until tCnt) {
            assertEquals("Explicit LH pin dim 19 must stay at baseOut on frame $t", baseOut[t * 33 + 19], merged[t * 33 + 19], 1e-6f)
        }
        assertEquals("Locked tract dim 5 on frame 2 must stay at baseOut", baseOut[2 * 33 + 5], merged[2 * 33 + 5], 1e-6f)
        // Bridged unvoiced consonant frame 5 anchors unmarked tract dims 0..18 to modalOut (0f)
        for (c in 0 until 19) {
            assertEquals("Bridged voiceless frame 5 dim $c should anchor to modalOut", 0f, merged[5 * 33 + c], 1e-6f)
        }
        // Unmarked voiced frame 8 anchors both tract 0..18 and source 20..32 to modalOut (0f)
        for (c in 0 until 19) assertEquals(0f, merged[8 * 33 + c], 1e-6f)
        for (c in 20 until 33) assertEquals(0f, merged[8 * 33 + c], 1e-6f)
    }

    @Test
    fun `VtlSpeakerMetaBuilder overlays M01 speaker XML cleanly onto JD2 schema`() {
        val candidates = listOf(File("."), File("../.."))
        val root = candidates.firstOrNull { File(it, "app/src/main/assets/voxfigura/anatomy/M01.speaker").isFile }
        assumeTrue("Staged voxfigura assets required for VtlSpeakerMetaBuilder test", root != null)

        val jd2MetaFile = File(root, "app/src/main/assets/voxfigura/anatomy/meta_JD2.json")
        val m01SpkFile = File(root, "app/src/main/assets/voxfigura/anatomy/M01.speaker")
        val built = VtlSpeakerMetaBuilder.buildM01MetaJson(
            jd2MetaFile.readText(Charsets.UTF_8),
            m01SpkFile.readBytes(),
        )
        val obj = Json.parseToJsonElement(built).jsonObject
        assertEquals("M01", obj["speaker"]?.jsonPrimitive?.content)
        assertEquals(19, obj["parameters"]?.jsonArray?.size)
        assertEquals(9, obj["glottis_neutral"]?.jsonArray?.size)
        assertEquals(0, obj["starter_poses"]?.jsonObject?.size)
        assertTrue((obj["presets"]?.jsonObject?.size ?: 0) >= 10)
        assertEquals(64, obj["speaker_sha256"]?.jsonPrimitive?.content?.length)
    }

    @Test
    fun `AudioPostProcessor finishSynthesis48k removes DC zeroes silence gates edges and keeps sampleCount`() {
        val stepSamples = 240
        val prFrames = 220 // ~1.1 s
        val pressurePa = FloatArray(prFrames) { idx ->
            when {
                idx < 40 -> 0f
                idx < 160 -> 800f
                else -> 0f
            }
        }
        val exactSampleCount = 49123
        val raw = FloatArray(exactSampleCount + 800) { idx ->
            0.35f + 0.30f * sin(2.0 * PI * 220.0 * idx / 48000.0).toFloat()
        }

        val cleaned = AudioPostProcessor.finishSynthesis48k(raw, pressurePa, stepSamples, exactSampleCount)
        assertEquals(exactSampleCount, cleaned.size)
        // Silent prefix and tail must be zeroed
        for (i in 0 until 40 * stepSamples) {
            assertEquals("Expected zero in silent prefix at $i", 0f, cleaned[i], 1e-6f)
        }
        for (i in 160 * stepSamples until exactSampleCount) {
            assertEquals("Expected zero in silent tail at $i", 0f, cleaned[i], 1e-6f)
        }
        // Active onset sample at begin has fade gain ~0
        assertEquals(0f, cleaned[40 * stepSamples], 1e-5f)
        // Steady-state region mean should be near 0 (26 Hz HPF removes 0.35 DC bias)
        var sumSteady = 0.0
        val sLo = 90 * stepSamples
        val sHi = 140 * stepSamples
        for (i in sLo until sHi) sumSteady += cleaned[i].toDouble()
        val dcResidual = abs(sumSteady / (sHi - sLo))
        assertTrue("Expected DC bias removed near 0, got $dcResidual", dcResidual < 0.03)
    }

    @Test
    fun `AudioPostProcessor buildPressureGate48k and softLimit bound signals cleanly`() {
        val pr = floatArrayOf(0f, 0f, 600f, 600f, 0f, 0f)
        val gate = AudioPostProcessor.buildPressureGate48k(pr, stepSamples = 240, sampleCount = 1440)
        assertEquals(1440, gate.size)
        assertEquals(0f, gate[100], 1e-5f)
        assertEquals(1f, gate[720], 1e-4f)
        assertEquals(0f, gate[1350], 1e-5f)

        val loud = floatArrayOf(0f, 0.4f, -0.4f, 1.5f, -1.0f, -3.0f)
        val limited = AudioPostProcessor.softLimit(loud, gain = 1.0, knee = 0.85, ceiling = 0.96)
        assertEquals(0.4f, limited[1], 1e-6f)
        assertEquals(-0.4f, limited[2], 1e-6f)
        assertTrue(limited[3] > 0.85f && limited[3] < 0.96f)
        assertTrue(limited[4] < -0.85f && limited[4] > -0.96f)
        assertTrue(limited[5] < -0.85f && limited[5] >= -0.96001f)
    }

    @Test
    fun `ProsodyLogicHelpers covers language tones sandhi yoon and stop span grouping`() {
        assertEquals(1, ProsodyLogicHelpers.mapLangHintToId("cmn"))
        assertEquals(4, ProsodyLogicHelpers.mapLangHintToId("JA"))
        assertEquals(5, ProsodyLogicHelpers.mapToneToId("0", "zh"))
        assertEquals(5, ProsodyLogicHelpers.mapToneToId("5", "cmn"))
        assertEquals(1, ProsodyLogicHelpers.mapToneToId("55", "zh"))
        assertEquals(3, ProsodyLogicHelpers.mapToneToId("214", "zh"))
        assertEquals(12, ProsodyLogicHelpers.mapToneToId("H↘", "ja"))

        // Mandarin sandhi: 3+3 -> 2+3; 不 4+4 -> 2+4; 一 1+4 -> 2+4; 一 1+1 -> 4+1; neutral 5 skipped; explicit skipped
        val texts = listOf("你", "好", "不", "去", "一", "样", "一", "天", "一", "个", "好", "好")
        val langs = IntArray(texts.size) { 1 }
        val tones = intArrayOf(3, 3, 4, 4, 1, 4, 1, 1, 1, 5, 3, 3)
        val punct = IntArray(texts.size)
        val explicit = BooleanArray(texts.size) { it == 10 }
        ProsodyLogicHelpers.applyMandarinToneSandhi(texts, langs, tones, punct, explicit)
        assertEquals(2, tones[0]) // 3+3 -> 2
        assertEquals(3, tones[1])
        assertEquals(2, tones[2]) // 不+4 -> 2
        assertEquals(2, tones[4]) // 一+4 -> 2
        assertEquals(4, tones[6]) // 一+1 -> 4
        assertEquals(1, tones[8]) // 一+5 (neutral) stays 1
        assertEquals(3, tones[10]) // explicitTone stays 3

        val yoon = ProsodyLogicHelpers.pairJaYoonPhones(listOf("kʲ", "j", "a", "k"))
        assertEquals(listOf(listOf("kʲ", "j"), listOf("a"), listOf("k")), yoon)

        // groupAnnotationSpans merges closure+release+aspiration of same stop IPA, splits release->closure
        val spans = listOf(
            AnnotationSpanInput(0, 4, 0, 960, "pʰ", "closure"),
            AnnotationSpanInput(4, 6, 960, 1440, "pʰ", "release"),
            AnnotationSpanInput(6, 12, 1440, 2880, "pʰ", "aspiration"),
            AnnotationSpanInput(12, 16, 2880, 3840, "pʰ", "closure"),
            AnnotationSpanInput(16, 30, 3840, 7200, "a", "normal"),
        )
        val grouped = ProsodyLogicHelpers.groupAnnotationSpans(spans)
        assertEquals(3, grouped.size)
        assertEquals(3, grouped[0].size)
        assertEquals("closure", grouped[1].single().phase)
        assertEquals("a", grouped[2].single().ipa)
    }

    @Test
    fun `ProsodyLogicHelpers avoids double pose_delta and merges diacritic ZH diphthongs`() {
        val m33AtPeak = FloatArray(33) { 0f }
        // Simulate VtlRequestParser writing VO (mCol=7, tCol=7) to BOTH m27Delta and t19Delta,
        // and TRY (tCol=15 -> M33[18]) only to t19Delta.
        val (dNoDup, dF0NoDup) = ProsodyLogicHelpers.computeBellDeltaM33AndF0(
            m33AtPeak = m33AtPeak,
            f0AtPeak = 150f,
            m27Target = emptyMap(),
            m27Delta = mapOf(7 to 0.2f),
            t19Target = emptyMap(),
            t19Delta = mapOf(7 to 0.2f, 15 to -0.5f),
        )
        assertEquals(0.2f, dNoDup[7], 1e-6f)
        assertEquals(-0.5f, dNoDup[18], 1e-6f)
        assertEquals(0f, dF0NoDup, 1e-6f)

        // Combined target_params + pose_delta on VO and TRX (tCol=14 -> M33[17])
        val (dCombo, _) = ProsodyLogicHelpers.computeBellDeltaM33AndF0(
            m33AtPeak = m33AtPeak,
            f0AtPeak = 150f,
            m27Target = mapOf(7 to 0.3f),
            m27Delta = mapOf(7 to 0.1f),
            t19Target = mapOf(7 to 0.3f, 14 to -0.4f),
            t19Delta = mapOf(7 to 0.1f, 14 to 0.05f),
        )
        assertEquals(0.4f, dCombo[7], 1e-6f)
        assertEquals(-0.35f, dCombo[17], 1e-6f)

        assertEquals("aʊ", ProsodyLogicHelpers.mergeZhDiphthong("a̝", "ʊ"))
        assertEquals("eɪ", ProsodyLogicHelpers.mergeZhDiphthong("e̞", "ɪ"))
        assertEquals(null, ProsodyLogicHelpers.mergeZhDiphthong("a", "n"))
    }

    @Test
    fun `release modes unreleased stops and 21_5Hz trills match upstream behavior`() {
        val n50 = 20
        val frameT50 = DoubleArray(n50) { (it + 0.5) * 0.02 }
        val m33 = FloatArray(n50 * 33) { 0f }
        for (t in 0 until n50) {
            m33[t * 33 + 7] = 0.25f // VO
            m33[t * 33 + 6] = 0.2f // VS
            m33[t * 33 + 15] = -0.3f // TS2
            m33[t * 33 + 16] = 0.2f // TS3
        }
        val spans = listOf(
            AnnotationSpanInput(0, 8, 0, 1920, "dⁿ", "closure"),
            AnnotationSpanInput(8, 16, 1920, 3840, "dⁿ", "nasal_release"),
            AnnotationSpanInput(16, 24, 3840, 5760, "dˡ", "closure"),
            AnnotationSpanInput(24, 32, 5760, 7680, "dˡ", "lateral_release"),
            AnnotationSpanInput(32, 48, 7680, 11520, "tˡ", "normal"),
            AnnotationSpanInput(48, 64, 11520, 15360, "sˡ", "normal"),
        )
        for (t in 4 until 6) m33[t * 33 + 16] = -0.4f
        CoreSynthesisPipeline.enforceReleaseModes50hz(m33, spans, frameT50, n50)
        // dⁿ closure frames [0..1] sealed to VO <= -0.05; nasal_release frames [2..3]: VO >= 0.70, VS >= 0.85
        assertTrue("Expected VO <= -0.05 on dⁿ closure, got ${m33[0 * 33 + 7]}", m33[0 * 33 + 7] <= -0.05f)
        assertTrue("Expected VO >= 0.70 on nasal_release, got ${m33[2 * 33 + 7]}", m33[2 * 33 + 7] >= 0.70f)
        assertTrue("Expected VS >= 0.85 on nasal_release, got ${m33[2 * 33 + 6]}", m33[2 * 33 + 6] >= 0.85f)
        // dˡ closure frames [4..5] reset TS3 >= 0.0; lateral_release frames [6..7]: TS3 <= -0.90, TS2 >= 0.0
        assertTrue("Expected TS3 >= 0.0 on dˡ closure, got ${m33[4 * 33 + 16]}", m33[4 * 33 + 16] >= 0.0f)
        assertTrue("Expected TS3 <= -0.90 on lateral_release, got ${m33[6 * 33 + 16]}", m33[6 * 33 + 16] <= -0.90f)
        assertTrue("Expected TS2 >= 0.0 on lateral_release, got ${m33[6 * 33 + 15]}", m33[6 * 33 + 15] >= 0.0f)
        // normal valid plosive tˡ frames [8..11]: TS3 <= -0.85, TS2 >= 0.0
        assertTrue("Expected TS3 <= -0.85 on normal tˡ, got ${m33[9 * 33 + 16]}", m33[9 * 33 + 16] <= -0.85f)
        assertTrue("Expected TS2 >= 0.0 on normal tˡ, got ${m33[9 * 33 + 15]}", m33[9 * 33 + 15] >= 0.0f)
        // fricative sˡ frames [12..15]: invalid lateral release is ignored by validator
        assertEquals(0.2f, m33[13 * 33 + 16], 1e-6f)

        // applyUnreleasedZeroPressureAndRa200hz drives trailing silence PR & RA to 0
        val pr200 = FloatArray(40) { 600f }
        val ra200 = FloatArray(40) { 0.25f }
        val unrelSpans = listOf(
            AnnotationSpanInput(0, 20, 0, 4800, "p̚", "hold"),
            AnnotationSpanInput(20, 40, 4800, 9600, "sil", "silence"),
        )
        val mod = CoreSynthesisPipeline.applyUnreleasedZeroPressureAndRa200hz(pr200, ra200, unrelSpans)
        assertTrue(mod[19])
        assertTrue(mod[30])
        assertTrue(pr200[19] < 50f)
        assertEquals(0f, pr200[30], 1e-6f)
        assertEquals(0f, ra200[30], 1e-6f)

        // TrillModulator voiced r vs voiceless r̥
        assertEquals("alveolar", TrillModulator.resolveTrillPlace("r"))
        assertEquals("alveolar", TrillModulator.resolveTrillPlace("r̥"))
        assertFalse(TrillModulator.isVoicelessTrill("r"))
        assertTrue(TrillModulator.isVoicelessTrill("r̥"))

        val mVoiced = FloatArray(15 * 33) { 0f }.apply {
            for (t in 0 until 15) this[t * 33 + 20] = 500f
        }
        val mVoiceless = mVoiced.copyOf()
        TrillModulator.applyTrillToM3350Hz(mVoiced, 15, listOf(TrillSpanInput(0.02, 0.28, "r")))
        TrillModulator.applyTrillToM3350Hz(mVoiceless, 15, listOf(TrillSpanInput(0.02, 0.28, "r̥")))
        val ttyVoiced = (2..12).map { mVoiced[it * 33 + 11] }
        val ttyVoiceless = (2..12).map { mVoiceless[it * 33 + 11] }
        assertTrue("Expected 21.5 Hz TTY oscillation > 0.3", (ttyVoiced.max() - ttyVoiced.min()) > 0.3f)
        assertTrue("Expected distinct voiceless calibration curve", (0..10).any { abs(ttyVoiced[it] - ttyVoiceless[it]) > 0.05f })

        val tract19 = List(40) { FloatArray(19) { 0f } }
        val mod19 = TrillModulator.applyTrillToTract19(tract19, listOf(TrillSpanInput(0.01, 0.18, "r")), stepHz = 200.0)
        val t19Tty = (4..34).map { mod19[it][11] }
        assertTrue("Expected 200 Hz tract19 trill oscillation > 0.4", (t19Tty.max() - t19Tty.min()) > 0.4f)
    }

    @Test
    fun `OOV aspirated stops with secondary diacritics preserve aspiration and voiced breathy keeps RA`() {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        var bankFile: File? = null
        while (dir != null) {
            val cand = File(dir, "app/src/main/assets/voxfigura/acoustic/canonical-m33-poses-narrow.json")
            if (cand.isFile) {
                bankFile = cand
                break
            }
            dir = dir.parentFile
        }
        assumeTrue("Staged canonical-m33-poses-narrow.json required for unit test", bankFile != null)
        val bank = CanonicalM33PoseBank.loadPoseBankFromJson(bankFile!!.readText(Charsets.UTF_8))

        val pPlain = M33Contract.denormalizeM33(CanonicalM33PoseBank.lookupPoseNormSync(bank, "pʰ", isAspiration = true))
        for (sym in listOf("pʰʷ", "kʰʷ", "pʲʰ", "t̪ʰ", "ts̪ʰ")) {
            val pAsp = M33Contract.denormalizeM33(CanonicalM33PoseBank.lookupPoseNormSync(bank, sym, isAspiration = true))
            // Core 2.3 (v2.3_purified_252_fortis_alias) purified aspirated stop pressure to ~1005 Pa (closure ~800 Pa).
            assertTrue("Expected PR >= 1000 for $sym aspiration, got ${pAsp[20]}", pAsp[20] >= 1000f)
            assertTrue("Expected RA <= -0.02 for $sym aspiration, got ${pAsp[25]}", pAsp[25] <= -0.02f)
            assertTrue("Expected ASP_G >= 0.07 for $sym aspiration, got ${pAsp[30]}", pAsp[30] >= 0.07f)

            val pCls = M33Contract.denormalizeM33(CanonicalM33PoseBank.lookupPoseNormSync(bank, sym, isClosure = true))
            assertTrue("Expected PR >= 790 for $sym closure, got ${pCls[20]}", pCls[20] >= 790f)
        }

        val pw = M33Contract.denormalizeM33(CanonicalM33PoseBank.lookupPoseNormSync(bank, "pʰʷ", isAspiration = true))
        assertTrue("Expected pʰʷ LP > pʰ LP + 0.35, got ${pw[4]} vs ${pPlain[4]}", pw[4] > pPlain[4] + 0.35f)
        val pj = M33Contract.denormalizeM33(CanonicalM33PoseBank.lookupPoseNormSync(bank, "pʲʰ", isAspiration = true))
        assertTrue("Expected pʲʰ TCX > pʰ TCX + 0.25, got ${pj[8]} vs ${pPlain[8]}", pj[8] > pPlain[8] + 0.25f)

        val bhw = M33Contract.denormalizeM33(CanonicalM33PoseBank.lookupPoseNormSync(bank, "bʰʷ", isAspiration = true))
        assertTrue("Expected voiced aspirated bʰʷ ASP_G >= 0.45, got ${bhw[30]}", bhw[30] >= 0.45f)
        assertTrue("Expected voiced aspirated bʰʷ RA > 0, got ${bhw[25]}", bhw[25] > 0f)

        // Defect #1: M33_RECOMPOSE_FROM_VOICED must not double-apply supraglottal diacritics
        for ((devoicedSym, voicedSym) in listOf("ɹ̠̊ꟹ" to "ɹ̠ꟹ", "ɯ̟̥ᵝ" to "ɯ̟ᵝ", "ɯ̥̈ᵝ" to "ɯ̈ᵝ")) {
            val dPhys = M33Contract.denormalizeM33(CanonicalM33PoseBank.lookupPoseNormSync(bank, devoicedSym))
            val vPhys = M33Contract.denormalizeM33(CanonicalM33PoseBank.lookupPoseNormSync(bank, voicedSym))
            for (col in intArrayOf(4, 5, 8, 9, 10, 11)) {
                assertEquals("Supraglottal dim $col double-applied on $devoicedSym vs $voicedSym", vPhys[col], dPhys[col], 1e-4f)
            }
            assertTrue("Expected devoiced RA <= -0.35 on $devoicedSym, got ${dPhys[25]}", dPhys[25] <= -0.35f)
        }

        // Defect #2: U+1DA8 palatal modifier ᶨ matches OOV ʲ (fᶨ vs fʲ) and palatalizes tᶨ vs t
        val pFSuper = CanonicalM33PoseBank.lookupPoseNormSync(bank, "fᶨ")
        val pFStd = CanonicalM33PoseBank.lookupPoseNormSync(bank, "fʲ")
        for (i in 0 until 20) {
            assertEquals("Supraglottal dim $i mismatch between fᶨ and fʲ", pFStd[i], pFSuper[i], 1e-4f)
        }
        val pTSuper = M33Contract.denormalizeM33(CanonicalM33PoseBank.lookupPoseNormSync(bank, "tᶨ"))
        val pTPlain = M33Contract.denormalizeM33(CanonicalM33PoseBank.lookupPoseNormSync(bank, "t"))
        assertTrue("Expected tᶨ TCX > t TCX + 0.30, got ${pTSuper[8]} vs ${pTPlain[8]}", pTSuper[8] > pTPlain[8] + 0.30f)

        // Defect #5: isClosure=true must prefer base closurePosesNorm before falling back to open posesNorm
        for ((sym, baseSym) in listOf("ɡʷ" to "ɡ", "pʷ" to "p")) {
            val clsDerived = M33Contract.denormalizeM33(CanonicalM33PoseBank.lookupPoseNormSync(bank, sym, isClosure = true))
            val openPose = M33Contract.denormalizeM33(CanonicalM33PoseBank.lookupPoseNormSync(bank, sym, isClosure = false))
            val baseCls = M33Contract.denormalizeM33(bank.closurePosesNorm[baseSym]!!)
            assertTrue("Expected $sym closure LP > base closure LP", clsDerived[4] > baseCls[4] + 0.1f)
            val diffOpen = (0 until 17).maxOf { kotlin.math.abs(clsDerived[it] - openPose[it]) }
            assertTrue("Expected $sym closure to differ from open pose, max diff=$diffOpen", diffOpen > 0.15f)
        }

        // Upstream 7726d5a parity: combining/suprasegmental tone marks must match base vowel pose, never schwa
        val poseA = CanonicalM33PoseBank.lookupPoseNormSync(bank, "a")
        val poseI = CanonicalM33PoseBank.lookupPoseNormSync(bank, "i")
        val poseSchwa = CanonicalM33PoseBank.lookupPoseNormSync(bank, "ə")
        for ((marked, basePose, label) in listOf(
            Triple("a\u1dc4", poseA, "a+U+1DC4"),
            Triple("a\u0301", poseA, "a+U+0301"),
            Triple("a˥", poseA, "a+˥"),
            Triple("i\u1dc8", poseI, "i+U+1DC8"),
            Triple("i˧˥", poseI, "i+˧˥"),
        )) {
            val cleanKey = com.voxfigura.android.core.domain.IpaPhonetics32.cleanM33LookupKey(
                com.voxfigura.android.core.domain.IpaPhonetics32.canonicalizeIpaLookup(marked),
            )
            assertTrue("Expected canonical key '$cleanKey' for $label in bank.posesNorm", cleanKey in bank.posesNorm)
            val got = CanonicalM33PoseBank.lookupPoseNormSync(bank, marked)
            val maxDiffBase = (0 until 17).maxOf { kotlin.math.abs(got[it] - basePose[it]) }
            val maxDiffSchwa = (0 until 17).maxOf { kotlin.math.abs(got[it] - poseSchwa[it]) }
            assertTrue("Expected $label to match base pose (maxDiffBase=$maxDiffBase)", maxDiffBase < 1e-4f)
            assertTrue("Expected $label not to collapse to schwa (maxDiffSchwa=$maxDiffSchwa)", maxDiffSchwa > 0.1f)
        }
    }

    @Test
    fun `ProsodyLogicHelpers lengthens true trills matching upstream without affecting taps or lowered r`() {
        for (sym in listOf("r", "r̥", "ˈr", "ʀ", "ʙ", "rː")) {
            assertTrue("Expected $sym to be classified as trill", ProsodyLogicHelpers.isTrillPhone(sym))
        }
        for (sym in listOf("r̆", "r̞", "ɾ", "ɹ", "a", "sil", "sp", "pau", "")) {
            assertTrue("Did not expect $sym to be classified as trill", !ProsodyLogicHelpers.isTrillPhone(sym))
        }

        assertEquals(182.4, ProsodyLogicHelpers.adjustTrillDurationMs("r", 151.0, 1.0), 1e-6)
        assertEquals(227.4, ProsodyLogicHelpers.adjustTrillDurationMs("rː", 151.0, 1.0), 1e-6)
        assertEquals(146.0, ProsodyLogicHelpers.adjustTrillDurationMs("r", 60.0, 1.0), 1e-6)
        assertEquals(76.0, ProsodyLogicHelpers.adjustTrillDurationMs("r", 60.0, 2.0), 1e-6)
        assertEquals(740.5, ProsodyLogicHelpers.adjustTrillDurationMs("rː", 740.0, 0.4), 1e-6)
        assertEquals(750.0, ProsodyLogicHelpers.adjustTrillDurationMs("r", 760.0, 1.0), 1e-6)
        assertEquals(60.0, ProsodyLogicHelpers.adjustTrillDurationMs("ɾ", 60.0, 1.0), 1e-6)
        assertEquals(60.0, ProsodyLogicHelpers.adjustTrillDurationMs("r̞", 60.0, 1.0), 1e-6)
    }

    @Test
    fun `raisedCosineBell200 and applyBellOverlaysTo50Hz match bell_overlay specification and bounds`() {
        val bell2Mid = CoreSynthesisPipeline.raisedCosineBell200(2, 0.5f)
        assertEquals(2, bell2Mid.size)
        assertEquals(1.0f, maxOf(bell2Mid[0], bell2Mid[1]), 1e-6f)
        assertTrue("Expected both frames of len=2 bell to be > 0.5, got ${bell2Mid.toList()}", bell2Mid[0] > 0.5f && bell2Mid[1] > 0.5f)

        val bell2Left = CoreSynthesisPipeline.raisedCosineBell200(2, 0.0f)
        assertEquals(1.0f, bell2Left[0], 1e-6f)
        assertEquals(0.5f, bell2Left[1], 1e-6f)

        val bell2Right = CoreSynthesisPipeline.raisedCosineBell200(2, 1.0f)
        assertEquals(0.5f, bell2Right[0], 1e-6f)
        assertEquals(1.0f, bell2Right[1], 1e-6f)

        val bell5 = CoreSynthesisPipeline.raisedCosineBell200(5, 0.5f)
        assertEquals(5, bell5.size)
        assertEquals(0.0f, bell5[0], 1e-6f)
        assertEquals(1.0f, bell5[2], 1e-6f)
        assertEquals(0.0f, bell5[4], 1e-6f)

        val n50 = 6
        val sampleIdx50 = IntArray(n50) { it * 4 } // 0, 4, 8, 12, 16, 20 in 200 Hz
        val m33Out = FloatArray(n50 * 33) { idx -> M33Contract.M33_NEUTRAL[idx % 33] }
        val f0Out = FloatArray(n50) { 150f }
        val baseVo = m33Out[2 * 33 + 7]
        val validSpan = AnnotationSpanInput(
            startFrame = 4,
            endFrame = 17,
            startSample = 960,
            endSample = 4080,
            ipa = "a",
            phase = "normal",
            targetU = 0.5f,
            m27Target = mapOf(17 to 220f),
            m27Delta = mapOf(7 to 0.25f),
        )
        CoreSynthesisPipeline.applyBellOverlaysTo50Hz(m33Out, f0Out, listOf(validSpan), nIn = 24, sampleIdx50 = sampleIdx50)
        assertEquals(baseVo, m33Out[0 * 33 + 7], 1e-6f)
        assertEquals(baseVo, m33Out[5 * 33 + 7], 1e-6f)
        assertTrue("Expected VO bell uplift near peak, got ${m33Out[2 * 33 + 7]} vs $baseVo", m33Out[2 * 33 + 7] > baseVo + 0.18f)
        assertTrue("Expected F0 bell uplift near 220 Hz, got ${f0Out[2]}", f0Out[2] > 200f)

        var threwM33 = false
        try {
            val badM33 = AnnotationSpanInput(0, 12, 0, 2880, "a", "normal", m27Target = mapOf(7 to 99f))
            CoreSynthesisPipeline.applyBellOverlaysTo50Hz(m33Out.copyOf(), f0Out.copyOf(), listOf(badM33), nIn = 24, sampleIdx50 = sampleIdx50)
        } catch (_: IllegalArgumentException) {
            threwM33 = true
        }
        assertTrue("Expected out-of-range M33 peak to throw IllegalArgumentException", threwM33)

        var threwF0 = false
        try {
            val badF0 = AnnotationSpanInput(0, 12, 0, 2880, "a", "normal", m27Target = mapOf(17 to 4000f))
            CoreSynthesisPipeline.applyBellOverlaysTo50Hz(m33Out.copyOf(), f0Out.copyOf(), listOf(badF0), nIn = 24, sampleIdx50 = sampleIdx50)
        } catch (_: IllegalArgumentException) {
            threwF0 = true
        }
        assertTrue("Expected out-of-range F0 peak (> 3200 Hz) to throw IllegalArgumentException", threwF0)
    }

    @Test
    fun `CanonicalM33PoseBank synthesizes fricativized vowels and Recasens DAC tie-bar consonants`() {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        var bankFile: File? = null
        while (dir != null) {
            val cand = File(dir, "app/src/main/assets/voxfigura/acoustic/canonical-m33-poses-narrow.json")
            if (cand.isFile) {
                bankFile = cand
                break
            }
            dir = dir.parentFile
        }
        assumeTrue("Staged canonical-m33-poses-narrow.json required for unit test", bankFile != null)
        val bank = CanonicalM33PoseBank.loadPoseBankFromJson(bankFile!!.readText(Charsets.UTF_8))

        val iz = M33Contract.denormalizeM33(CanonicalM33PoseBank.lookupPoseNormSync(bank, "iᶽ"))
        assertTrue("Expected voiced fricativized iᶽ RA >= 0.65, got ${iz[25]}", iz[25] >= 0.65f)
        assertTrue("Expected voiced fricativized iᶽ ASP_G >= 0.099, got ${iz[30]}", iz[30] >= 0.099f)

        val izTie = M33Contract.denormalizeM33(CanonicalM33PoseBank.lookupPoseNormSync(bank, "i\u0361ʑ"))
        assertTrue("Expected tie-bar fricativized i͡ʑ ASP_G >= 0.139, got ${izTie[30]}", izTie[30] >= 0.139f)

        val uv = M33Contract.denormalizeM33(CanonicalM33PoseBank.lookupPoseNormSync(bank, "uᵛ"))
        assertTrue("Expected labiodental fricativized uᵛ LD <= 0.40, got ${uv[5]}", uv[5] <= 0.40f)
        assertTrue("Expected labiodental fricativized uᵛ CA >= 0.06, got ${uv[23]}", uv[23] >= 0.06f)
        assertTrue("Expected labiodental fricativized uᵛ ASP_G >= 0.50, got ${uv[30]}", uv[30] >= 0.50f)

        // Exercise OOV tie-bar synthesis path ("k͡b" is not in canonical pose bank)
        assertFalse("k\u0361b" in bank.posesNorm)
        val bPose = CanonicalM33PoseBank.lookupPoseNormSync(bank, "b")
        val kPose = CanonicalM33PoseBank.lookupPoseNormSync(bank, "k")
        val kbPose = CanonicalM33PoseBank.lookupPoseNormSync(bank, "k\u0361b")
        val midLd = 0.5f * (bPose[5] + kPose[5])
        assertTrue(
            "Expected OOV k͡b LD (${kbPose[5]}) strictly closer to labial b (${bPose[5]}) than midpoint ($midLd)",
            abs(kbPose[5] - bPose[5]) < abs(midLd - bPose[5]),
        )
        val midTcy = 0.5f * (bPose[9] + kPose[9])
        assertTrue(
            "Expected OOV k͡b TCY (${kbPose[9]}) strictly closer to velar k (${kPose[9]}) than midpoint ($midTcy)",
            abs(kbPose[9] - kPose[9]) < abs(midTcy - kPose[9]),
        )
        // Voiceless limb 'k' dominates source13 over voiced 'b'
        assertEquals(kPose[25], kbPose[25], 1e-6f)

        // Representative extended IPA tokens resolve to finite poses (and ɜ˨˩̰ matches ɜ, not creaky)
        val extendedTokens = listOf(
            "t\u0361ɕˢ", "t\u0361ɕˢʰ", "ɕˢ", "ɲ˖", "t\u0361ʃ˞", "t\u0361ʃ˞ʰ", "ʃ˞", "ɹ̠˞",
            "ɘʴ", "ɘ̻˞", "ɵ̻˞", "ȋ̞", "ɹ̩̃", "ɰ̃", "n̻̍ʲ", "ʌ˞", "ɵ̯˞", "ʋ", "q", "qʰ", "χ",
        )
        for (tok in extendedTokens) {
            val p = CanonicalM33PoseBank.lookupPoseNormSync(bank, tok)
            assertEquals("Expected 33D pose for extended IPA token $tok", 33, p.size)
            assertTrue("Expected finite pose values for extended IPA token $tok", p.all { it.isFinite() })
        }
        val poseMidOpen = CanonicalM33PoseBank.lookupPoseNormSync(bank, "ɜ")
        val poseToneCreaky = CanonicalM33PoseBank.lookupPoseNormSync(bank, "ɜ˨˩\u0330")
        for (j in 0 until 33) {
            assertEquals("ɜ˨˩̰ dim[$j] must match plain ɜ after tone stripping", poseMidOpen[j], poseToneCreaky[j], 1e-5f)
        }
    }

    @Test
    fun `TimbreAnchorSupport validates bounds and expands 175-frame zero-LH anchor and IPA2Tract prefix`() {
        val spec = TimbreAnchorSupport.validate(
            version = 1,
            f0QuantilesHz = doubleArrayOf(180.0, 220.0, 260.0, 310.0, 380.0, 460.0),
            pressureQuantilesPa = doubleArrayOf(700.0, 800.0, 880.0, 960.0, 1050.0, 1180.0),
            framesPerStep = 25,
            silenceFrames = 25,
        )
        val pack = TimbreAnchorSupport.buildM33Anchor50Hz(spec)
        assertEquals(175, pack.frames)
        assertEquals(175 * 33, pack.m33NormFlat.size)
        for (t in 0 until pack.frames) {
            val rowPhys = M33Contract.denormalizeM33(pack.m33NormFlat.copyOfRange(t * 33, (t + 1) * 33))
            assertEquals("Anchor LH must stay 0.0 cm on frame $t", 0.0f, rowPhys[19], 1e-4f)
            if (t < 150) {
                val step = t / 25
                assertEquals(spec.pressureQuantilesPa[step], rowPhys[20], 0.5f)
                assertTrue("Expected RA >= 0.88 on frame $t, got ${rowPhys[25]}", rowPhys[25] >= 0.88f - 1e-3f)
                assertEquals(0.0f, rowPhys[27], 1e-3f)
                assertTrue("Expected ASP_G <= 0.04 on frame $t, got ${rowPhys[30]}", rowPhys[30] <= 0.04f + 1e-3f)
                assertEquals(1.0f, pack.voiced[t], 1e-6f)
                assertEquals(spec.f0QuantilesHz[step], pack.f0Hz[t], 1e-4f)
            } else {
                assertEquals(0.0f, pack.voiced[t], 1e-6f)
                assertEquals(spec.f0QuantilesHz[3], pack.f0Hz[t], 1e-4f)
            }
        }

        val prefix = TimbreAnchorSupport.buildIpa2TractAnchorPrefix(spec)
        assertEquals(175, prefix.frames)
        assertEquals(175 * 108, prefix.cond108.size)
        assertTrue(prefix.pinMask33.all { it == 0.0f })
        val capF0Norm = 0.2f
        val capped = TimbreAnchorSupport.capAnchorPrefixF0(prefix, capF0Norm)
        for (t in 0 until 150) {
            assertTrue("Voiced anchor F0 must be capped <= $capF0Norm", capped.cond108[t * 108 + 40] <= capF0Norm + 1e-6f)
        }
        for (t in 150 until 175) {
            assertEquals(0.0f, capped.cond108[t * 108 + 40], 1e-6f)
            assertEquals(0.0f, capped.cond108[t * 108 + 41], 1e-6f)
        }

        // Strict rejection without silent clamping
        val badCases = listOf(
            { TimbreAnchorSupport.validate(2, doubleArrayOf(150.0, 200.0), doubleArrayOf(800.0, 900.0)) },
            { TimbreAnchorSupport.validate(1, doubleArrayOf(150.0), doubleArrayOf(800.0)) },
            { TimbreAnchorSupport.validate(1, doubleArrayOf(150.0, 200.0), doubleArrayOf(800.0)) },
            { TimbreAnchorSupport.validate(1, doubleArrayOf(35.0, 200.0), doubleArrayOf(800.0, 900.0)) },
            { TimbreAnchorSupport.validate(1, doubleArrayOf(150.0, 620.0), doubleArrayOf(800.0, 900.0)) },
            { TimbreAnchorSupport.validate(1, doubleArrayOf(150.0, 200.0), doubleArrayOf(-1.0, 900.0)) },
            { TimbreAnchorSupport.validate(1, doubleArrayOf(150.0, 200.0), doubleArrayOf(800.0, 1700.0)) },
            { TimbreAnchorSupport.validate(1, doubleArrayOf(150.0, 200.0), doubleArrayOf(800.0, 900.0), framesPerStep = 9) },
            { TimbreAnchorSupport.validate(1, doubleArrayOf(150.0, 200.0), doubleArrayOf(800.0, 900.0), silenceFrames = 55) },
        )
        for ((idx, fn) in badCases.withIndex()) {
            var threw = false
            try {
                fn()
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Expected bad TimbreAnchor case #$idx to throw IllegalArgumentException", threw)
        }
    }

    @Test
    fun `StreamingHighPass26Hz matches continuous filtering across sequential and overlapping chunks`() {
        val sr = 48_000
        val total = 12_000
        val signal = FloatArray(total) { i ->
            val t = i.toDouble() / sr.toDouble()
            (0.35 + 0.4 * kotlin.math.sin(2.0 * Math.PI * 220.0 * t)).toFloat()
        }

        val singleShot = AudioPostProcessor.StreamingHighPass26Hz(sr).process(signal)

        // Sequential chunks must match single-shot output sample-for-sample
        val seqHpf = AudioPostProcessor.StreamingHighPass26Hz(sr)
        val seqOut = FloatArray(total)
        var pos = 0
        val step = 1920
        while (pos < total) {
            val end = minOf(total, pos + step)
            val filtered = seqHpf.process(signal.copyOfRange(pos, end))
            System.arraycopy(filtered, 0, seqOut, pos, filtered.size)
            pos = end
        }
        for (i in 0 until total) {
            assertEquals("Sequential HPF mismatch at sample $i", singleShot[i], seqOut[i], 1e-6f)
        }

        // Overlap-aware chunks must match single-shot output on BOTH overlap and core regions
        val ov = 480
        val ovHpf = AudioPostProcessor.StreamingHighPass26Hz(sr)
        val c0 = ovHpf.processChunk(signal.copyOfRange(0, 4000), startSample = 0, overlapLeftSamples = 0, overlapWindowSamples = ov)
        val c1 = ovHpf.processChunk(signal.copyOfRange(4000 - ov, 8000), startSample = 4000 - ov, overlapLeftSamples = ov, overlapWindowSamples = ov)
        val c2 = ovHpf.processChunk(signal.copyOfRange(8000 - ov, total), startSample = 8000 - ov, overlapLeftSamples = ov, overlapWindowSamples = ov)
        for (i in 0 until 4000) assertEquals(singleShot[i], c0[i], 1e-6f)
        for (i in c1.indices) assertEquals("Overlap chunk 1 mismatch at $i", singleShot[4000 - ov + i], c1[i], 1e-6f)
        for (i in c2.indices) assertEquals("Overlap chunk 2 mismatch at $i", singleShot[8000 - ov + i], c2[i], 1e-6f)

        // DC component should decay close to 0 by the tail
        var tailMean = 0.0
        for (i in (total - 2400) until total) tailMean += singleShot[i].toDouble()
        tailMean /= 2400.0
        assertTrue("Expected DC offset suppressed near 0, got $tailMean", abs(tailMean) < 0.02)
    }

    @Test
    fun `planControlChunks respects pauses stop closures phone boundaries wide fallback and caps`() {
        fun makeTrack(nFrames: Int, pauseRanges: List<IntRange> = emptyList()): com.voxfigura.android.core.domain.ArticulatoryTrack50Hz {
            val flat = FloatArray(nFrames * 33)
            val f0 = FloatArray(nFrames) { 150f }
            val voiced = FloatArray(nFrames) { 1f }
            for (t in 0 until nFrames) {
                val base = t * 33
                System.arraycopy(M33Contract.M33_NEUTRAL, 0, flat, base, 33)
                flat[base + 20] = 750f // 750 Pa
                flat[base + 25] = 0.85f // RA
            }
            for (r in pauseRanges) {
                for (t in r) {
                    if (t in 0 until nFrames) {
                        flat[t * 33 + 20] = 0f
                        flat[t * 33 + 25] = 0f
                        voiced[t] = 0f
                    }
                }
            }
            return com.voxfigura.android.core.domain.ArticulatoryTrack50Hz(nFrames, flat, f0, voiced)
        }

        // Case A: 14s utterance with 300 ms pressure silence pause at frames 300..314
        val chunksA = CoreSynthesisPipeline.planControlChunks(
            track50 = makeTrack(700, pauseRanges = listOf(300 until 315)),
            maxFrames = 500,
        )
        assertEquals(2, chunksA.size)
        assertEquals("pressure_silence", chunksA[0].cutReason)
        assertTrue("Expected cut in 300..315, got ${chunksA[0].endFrame}", chunksA[0].endFrame in 300..315)
        assertTrue(chunksA[0].rightIsSilence)
        assertTrue(chunksA[1].leftIsSilence)
        assertEquals(700, chunksA.last().endFrame)

        // Case B: 22s continuous utterance with stop closure around frame 420 (200 Hz: 1660..1700)
        val spansB = listOf(
            AnnotationSpanInput(0, 1660, 0, 1660 * 240, "a", "normal"),
            AnnotationSpanInput(1660, 1700, 1660 * 240, 1700 * 240, "p", "closure"),
            AnnotationSpanInput(1700, 4400, 1700 * 240, 4400 * 240, "a", "normal"),
        )
        val chunksB = CoreSynthesisPipeline.planControlChunks(
            track50 = makeTrack(1100),
            spans = spansB,
            stepHz = 200,
            maxFrames = 500,
        )
        assertTrue("Expected >= 3 chunks, got ${chunksB.size}", chunksB.size >= 3)
        assertEquals("stop_closure", chunksB[0].cutReason)
        assertTrue("Expected cut near 420, got ${chunksB[0].endFrame}", chunksB[0].endFrame in 415..425)
        for (ch in chunksB) assertTrue("Chunk exceeded hard cap 600: ${ch.numFrames}", ch.numFrames <= 600)
        assertEquals(1100, chunksB.last().endFrame)

        // Case C: Streaming mode caps first chunk <= 5s (250 frames)
        val chunksStream = CoreSynthesisPipeline.planControlChunks(
            track50 = makeTrack(1100),
            maxFrames = 500,
            firstChunkMaxFrames = 250,
        )
        assertTrue("First streaming chunk too long: ${chunksStream[0].numFrames}", chunksStream[0].numFrames <= 260)

        // Case D: 13s singing phrase ending with an 8s sustained final vowel after stop closure at 4.8s (frame 240)
        // Must fall back to [wideLo=150, winLo=300) and split cleanly at stop closure rather than mid-vowel low_velocity.
        val spansD = listOf(
            AnnotationSpanInput(0, 944, 0, 944 * 240, "a", "normal"),
            AnnotationSpanInput(944, 976, 944 * 240, 976 * 240, "q", "closure"),
            AnnotationSpanInput(976, 2600, 976 * 240, 2600 * 240, "ɑ", "normal"),
        )
        val chunksD = CoreSynthesisPipeline.planControlChunks(
            track50 = makeTrack(650),
            spans = spansD,
            stepHz = 200,
            maxFrames = 500,
        )
        assertEquals(2, chunksD.size)
        assertEquals("stop_closure", chunksD[0].cutReason)
        assertTrue("Expected fallback cut in 236..244, got ${chunksD[0].endFrame}", chunksD[0].endFrame in 236..244)
        assertEquals(650, chunksD.last().endFrame)

        // Case E: Priority 3 phone_boundary [wideLo, winLo) fallback avoids slicing sustained vowel mid-note
        val spansE = listOf(
            AnnotationSpanInput(0, 960, 0, 960 * 240, "m", "normal"),
            AnnotationSpanInput(960, 2600, 960 * 240, 2600 * 240, "ɑ", "normal"),
        )
        val chunksE = CoreSynthesisPipeline.planControlChunks(
            track50 = makeTrack(650),
            spans = spansE,
            stepHz = 200,
            maxFrames = 500,
        )
        assertEquals(2, chunksE.size)
        assertEquals("phone_boundary", chunksE[0].cutReason)
        assertEquals(240, chunksE[0].endFrame)
    }

    @Test
    fun `v1_1_9 coda glottal stop sealing silence isolation sinological alignment aspiration taper and double aspiration`() {
        // 1. isUnreleasedCodaGlottalStop strictly separates coda `ʔ` from onset / standalone / released intervocalic `ʔ`
        val onsetSpans = listOf(
            AnnotationSpanInput(0, 12, 0, 2880, "sil", "silence"),
            AnnotationSpanInput(12, 18, 2880, 4320, "ʔ", "closure"),
            AnnotationSpanInput(18, 20, 4320, 4800, "ʔ", "release"),
            AnnotationSpanInput(20, 52, 4800, 12480, "a", "normal"),
        )
        assertFalse(CoreSynthesisPipeline.isUnreleasedCodaGlottalStop(onsetSpans, 1))

        val intervSpans = listOf(
            AnnotationSpanInput(0, 32, 0, 7680, "a", "normal"),
            AnnotationSpanInput(32, 40, 7680, 9600, "ʔ", "closure"),
            AnnotationSpanInput(40, 42, 9600, 10080, "ʔ", "release"),
            AnnotationSpanInput(42, 74, 10080, 17760, "a", "normal"),
        )
        assertFalse(CoreSynthesisPipeline.isUnreleasedCodaGlottalStop(intervSpans, 1))

        val codaSilClosure = listOf(
            AnnotationSpanInput(0, 32, 0, 7680, "ə", "normal"),
            AnnotationSpanInput(32, 40, 7680, 9600, "ʔ", "closure"),
            AnnotationSpanInput(40, 64, 9600, 15360, "sil", "silence"),
        )
        assertTrue(CoreSynthesisPipeline.isUnreleasedCodaGlottalStop(codaSilClosure, 1))

        val codaSilNormal = listOf(
            AnnotationSpanInput(0, 32, 0, 7680, "ə", "normal"),
            AnnotationSpanInput(32, 40, 7680, 9600, "ʔ", "normal"),
            AnnotationSpanInput(40, 64, 9600, 15360, "sil", "silence"),
        )
        assertTrue(CoreSynthesisPipeline.isUnreleasedCodaGlottalStop(codaSilNormal, 1))

        val codaConnClosure = listOf(
            AnnotationSpanInput(0, 32, 0, 7680, "ə", "normal"),
            AnnotationSpanInput(32, 40, 7680, 9600, "ʔ", "closure"),
            AnnotationSpanInput(40, 72, 9600, 17280, "ə", "normal"),
        )
        assertTrue(CoreSynthesisPipeline.isUnreleasedCodaGlottalStop(codaConnClosure, 1))

        val codaConnNormal = listOf(
            AnnotationSpanInput(0, 32, 0, 7680, "ə", "normal"),
            AnnotationSpanInput(32, 40, 7680, 9600, "ʔ", "normal"),
            AnnotationSpanInput(40, 72, 9600, 17280, "ə", "normal"),
        )
        assertFalse(CoreSynthesisPipeline.isUnreleasedCodaGlottalStop(codaConnNormal, 1))

        // 2. 200 Hz zero-pressure helper zeroes PR and adducts glottis on coda `ʔ` without touching vowel
        val pr200 = FloatArray(64) { 950f }
        val ra200 = FloatArray(64) { 0.2f }
        val xb200 = FloatArray(64) { 0.12f }
        val xt200 = FloatArray(64) { 0.12f }
        val ca200 = FloatArray(64) { 0.06f }
        val mod = CoreSynthesisPipeline.applyUnreleasedZeroPressureAndRa200hz(pr200, ra200, codaSilClosure, xb200, xt200, ca200)
        assertTrue(mod[32])
        for (k in 32 until 40) {
            assertEquals(0f, pr200[k], 1e-6f)
            assertTrue(xb200[k] <= 0.045f + 1e-6f)
            assertTrue(xt200[k] <= 0.045f + 1e-6f)
            assertTrue(ca200[k] <= 0.015f + 1e-6f)
            assertTrue(ra200[k] <= -0.04f + 1e-6f)
        }
        assertEquals(950f, pr200[10], 1e-6f)

        val frameT50 = DoubleArray(16) { (it * 4 + 2).toDouble() / 200.0 }
        val codaMask = CoreSynthesisPipeline.computeCodaGlottalMask50hz(codaSilClosure, frameT50, 16)
        assertTrue(codaMask[8] && codaMask[9])
        assertFalse(codaMask[5])

        // 3. Sinological alveolo-palatal alignment
        assertEquals("tʲ", CoreSynthesisPipeline.alignSinologicalAlveoloPalatal("ȶ"))
        assertEquals("tʲʰ", CoreSynthesisPipeline.alignSinologicalAlveoloPalatal("ȶʰ"))
        assertEquals("dʲ", CoreSynthesisPipeline.alignSinologicalAlveoloPalatal("ȡ"))
        assertEquals("ɲ", CoreSynthesisPipeline.alignSinologicalAlveoloPalatal("ȵ"))
        assertEquals("tɕʰ", CoreSynthesisPipeline.alignSinologicalAlveoloPalatal("tɕʰ"))

        // 4. Cross-silence isolation (>= 160 ms gap splits with zero-overlap silence boundaries; <= 145 ms space stays bridged)
        val xBase54 = FloatArray(54 * 33) { 0f } // neutral PR (~800 Pa)
        val longGapSpans = listOf(
            AnnotationSpanInput(0, 20, 0, 4800, "sil", "silence"),
            AnnotationSpanInput(20, 95, 4800, 22800, "ɑ", "normal"),
            AnnotationSpanInput(95, 131, 22800, 31440, "sil", "silence"), // 180 ms -> 9 frames @ 50 Hz
            AnnotationSpanInput(131, 195, 31440, 46800, "n", "normal"),
            AnnotationSpanInput(195, 216, 46800, 51840, "sil", "silence"),
        )
        val chunksLong = CoreSynthesisPipeline.planIpa2TractChunks(54, xBase54, longGapSpans, stepHz = 200)
        assertEquals(2, chunksLong.size)
        assertEquals("silence_isolate", chunksLong[0].cutReason)
        assertTrue(chunksLong[0].rightIsSilence)
        assertTrue(chunksLong[1].leftIsSilence)
        assertEquals(chunksLong[0].endFrame, chunksLong[1].startFrame)
        assertTrue(chunksLong[0].endFrame in 25..31)

        // Short inter-word pause (120 ms = 6 frames @ 50 Hz < 8) must NOT split
        val shortGapSpans = listOf(
            AnnotationSpanInput(0, 20, 0, 4800, "sil", "silence"),
            AnnotationSpanInput(20, 95, 4800, 22800, "ɑ", "normal"),
            AnnotationSpanInput(95, 119, 22800, 28560, "sil", "silence"), // 120 ms -> 6 frames @ 50 Hz
            AnnotationSpanInput(119, 195, 28560, 46800, "n", "normal"),
            AnnotationSpanInput(195, 216, 46800, 51840, "sil", "silence"),
        )
        val chunksShort = CoreSynthesisPipeline.planIpa2TractChunks(54, xBase54, shortGapSpans, stepHz = 200)
        assertEquals(1, chunksShort.size)

        // Disabled when isolateSilenceFrames == 0 (e.g. referenceInpaint mode)
        val chunksDisabled = CoreSynthesisPipeline.planIpa2TractChunks(54, xBase54, longGapSpans, stepHz = 200, isolateSilenceFrames = 0)
        assertEquals(1, chunksDisabled.size)

        // 5. Pre-pausal coda aspiration smooth aerodynamic pressure decay on [ɑːʈʰ]
        val size200 = 135
        val sampleIdx = IntArray((size200 + 3) / 4) { t -> minOf(t * 4 + 2, size200 - 1) }
        val n50Taper = sampleIdx.size
        val m33Taper = FloatArray(n50Taper * 33) { idx -> if (idx % 33 == 20) 900f else M33Contract.M33_NEUTRAL[idx % 33] }
        val prTaper200 = FloatArray(size200) { k -> if (k in 20 until 95) 900f else 0f }
        val vTaper = FloatArray(n50Taper) { t -> if (sampleIdx[t] in 20 until 68) 1f else 0f }
        val zeroSilTaper = BooleanArray(n50Taper) { t -> sampleIdx[t] < 20 || sampleIdx[t] >= 95 }
        val zeroPrTaper = BooleanArray(size200) { k -> k < 20 || k >= 95 }
        val locksEmpty = FloatArray(size200 * 27)
        val soloSpans = listOf(
            AnnotationSpanInput(0, 20, 0, 4800, "sil", "silence", voiced = false),
            AnnotationSpanInput(20, 68, 4800, 16320, "ɑ", "normal", voiced = true),
            AnnotationSpanInput(68, 80, 16320, 19200, "ʈʰ", "closure", voiced = false),
            AnnotationSpanInput(80, 85, 19200, 20400, "ʈʰ", "release", voiced = false),
            AnnotationSpanInput(85, 95, 20400, 22800, "ʈʰ", "aspiration", voiced = false),
            AnnotationSpanInput(95, 135, 22800, 32400, "sil", "silence", voiced = false),
        )
        CoreSynthesisPipeline.applyPauseEdgeTapering(
            m33Final50 = m33Taper,
            pr200Out = prTaper200,
            voicedFinal50 = vTaper,
            zeroSil50 = zeroSilTaper,
            zeroPr200 = zeroPrTaper,
            spans = soloSpans,
            sampleIdx50 = sampleIdx,
            locks200 = locksEmpty,
            keepRef200 = null,
            useRefInpaint = false,
        )
        val prRel = m33Taper[20 * 33 + 20] // center 82 (release)
        val prAspTail = m33Taper[23 * 33 + 20] // center 94 (aspiration tail)
        assertEquals(900f, prRel, 1e-4f)
        assertTrue("Expected pre-pausal aspiration tail decay < 0.25 * rel, got $prAspTail vs $prRel", prAspTail < prRel * 0.25f)
        assertTrue("Expected soft whisper tail on frame 95 > 0", prTaper200[95] > 0f && prTaper200[95] < 100f)

        // 6. Double aspiration `ʰʰ` / `ʱʱ` lengthening over single `ʰ` / `ʱ`
        val dSingle = ProsodyLogicHelpers.adjustStrongAspirationDurationMs("tʰ", 80.0, 1.0)
        val dDouble = ProsodyLogicHelpers.adjustStrongAspirationDurationMs("tʰʰ", 80.0, 1.0)
        val dBreathyDouble = ProsodyLogicHelpers.adjustStrongAspirationDurationMs("bʱʱ", 150.0, 1.0)
        assertEquals(80.0, dSingle, 1e-6)
        assertEquals(135.0, dDouble, 1e-6) // max(80*1.42=113.6, 80+55=135)
        assertEquals(213.0, dBreathyDouble, 1e-6) // max(150*1.42=213, 150+55=205)
        assertEquals(750.0, ProsodyLogicHelpers.adjustStrongAspirationDurationMs("tʰʰ", 650.0, 1.0), 1e-6)
    }

    @Test
    fun `v1_1_10 M33 Phase 1-3 and OptB ATR RTR rules match upstream contracts`() {
        // 1. Canonical closure recomposition for corrupted kʷ / qʷ closures
        val kClPhys = M33Contract.M33_NEUTRAL.copyOf().apply {
            this[4] = -0.10f // unrounded LP
            this[8] = -0.30f // velar TCX
            this[9] = 0.65f  // dorsal closure TCY
            this[25] = 0.05f // purposely loose RA to verify <= -0.15 clamp
        }
        val kwBadClPhys = M33Contract.M33_NEUTRAL.copyOf().apply {
            this[4] = 0.70f
            this[8] = 1.50f // corrupted open dorsal
            this[9] = -1.50f
        }
        val kClNorm = M33Contract.normalizeM33(kClPhys)
        val kwBadNorm = M33Contract.normalizeM33(kwBadClPhys)
        val fakeBankJson = buildString {
            append("""{"poses_norm":{"k":""")
            append(kClNorm.joinToString(",", "[", "]"))
            append(""","e":""")
            append(M33Contract.normalizeM33(M33Contract.M33_NEUTRAL).joinToString(",", "[", "]"))
            append(""","p":""")
            append(kClNorm.joinToString(",", "[", "]"))
            append(""","l":""")
            append(kClNorm.joinToString(",", "[", "]"))
            append("""},"closure_poses_norm":{"k":""")
            append(kClNorm.joinToString(",", "[", "]"))
            append(""","kʷ":""")
            append(kwBadNorm.joinToString(",", "[", "]"))
            append("""},"aspiration_poses_norm":{}}""")
        }
        val loaded = CanonicalM33PoseBank.loadPoseBankFromJson(fakeBankJson)
        val kwClOut = M33Contract.denormalizeM33(
            CanonicalM33PoseBank.lookupPoseNormSync(loaded, "kʷ", isClosure = true),
        )
        assertTrue("Recomposed kʷ closure must keep dorsal closure TCY >= 0.5, got ${kwClOut[9]}", kwClOut[9] >= 0.5f)
        assertTrue("Recomposed kʷ closure must apply lip protrusion LP >= 0.5, got ${kwClOut[4]}", kwClOut[4] >= 0.5f)
        assertTrue("Recomposed kʷ closure must enforce voiceless glottal RA <= -0.15, got ${kwClOut[25]}", kwClOut[25] <= -0.15f + 1e-3f)

        // 2. Phase 2 flat-top envelope & secondary diacritic dims (incl. native TRX/TRY/LH)
        val env2 = M33Phase3DiacriticRules.flatTopSecondaryEnv(2, peak = 0.88f, edgeScale = 0.6f)
        assertEquals(2, env2.size)
        assertTrue("2-frame center-sampled peak must exceed edge value", env2[0] > 0.75f && env2[1] > 0.75f)
        val env4 = M33Phase3DiacriticRules.flatTopSecondaryEnv(4, peak = 0.88f, edgeScale = 0.6f)
        assertEquals(0.88f * 0.6f, env4[0], 1e-5f)
        assertEquals(0.88f, env4[1], 1e-5f)
        assertEquals(0.88f, env4[2], 1e-5f)
        assertEquals(0.88f * 0.6f, env4[3], 1e-5f)

        val kPharDims = IpaPhonetics32.m33SecondaryDiacriticDims(
            IpaPhonetics32.activeArticulatoryDiacritics("kˤ"),
            IpaPhonetics32.ipaToPhonFeatures32("k"),
        )
        assertTrue("kˤ must include native TRX/TRY/LH dims 17..19", 17 in kPharDims && 18 in kPharDims && 19 in kPharDims)

        // 3. Phase 3 vowel & OptB consonant job gating
        val inVocab: (String) -> Boolean = { CanonicalM33PoseBank.isExactCanonicalSymbolSync(loaded, it) }
        val vJobAtr = M33Phase3DiacriticRules.resolvePhase3VowelDiacriticJob("e\u0318", inVocab)
        assertNotNull(vJobAtr)
        assertEquals("e", vJobAtr!!.modelSym)
        assertTrue(vJobAtr.hasAtrRtr && vJobAtr.isAtr)
        val vJobRtr = M33Phase3DiacriticRules.resolvePhase3VowelDiacriticJob("e\u0319", inVocab)
        assertNotNull(vJobRtr)
        assertTrue(vJobRtr!!.hasAtrRtr && !vJobRtr.isAtr)
        assertNull(M33Phase3DiacriticRules.resolvePhase3VowelDiacriticJob("e", inVocab))
        assertNull(M33Phase3DiacriticRules.resolvePhase3VowelDiacriticJob("e\u0318ʷ", inVocab))

        val cJobLab = M33Phase3DiacriticRules.resolvePhase3ConsAtrRtrJob("p\u0319", inVocab)
        assertNotNull(cJobLab)
        assertEquals("p", cJobLab!!.modelSym)
        assertFalse(cJobLab.isAtr)
        assertNull(M33Phase3DiacriticRules.resolvePhase3ConsAtrRtrJob("ħ\u0319", inVocab))
        assertNull(M33Phase3DiacriticRules.resolvePhase3ConsAtrRtrJob("kˤ\u0319", inVocab))

        // 4. OptB vowel ATR vs RTR direction & high-F0 taper
        val midVowel = M33Contract.M33_NEUTRAL.copyOf().apply {
            this[0] = 0.55f; this[1] = -4.90f; this[8] = 1.10f; this[9] = -1.60f; this[17] = -1.80f
        }
        val dAtr = M33Phase3DiacriticRules.computeOptbVowelAtrRtrDelta33(midVowel, isAtr = true)
        val dRtr = M33Phase3DiacriticRules.computeOptbVowelAtrRtrDelta33(midVowel, isAtr = false)
        assertTrue("ATR lowers larynx (LH < 0), got ${dAtr[19]}", dAtr[19] < -0.15f)
        assertTrue("RTR raises larynx (LH > 0), got ${dRtr[19]}", dRtr[19] > 0.10f)
        assertTrue("ATR advances TRX > 0, got ${dAtr[17]}", dAtr[17] > 0f)
        assertTrue("RTR retracts TRX < 0, got ${dRtr[17]}", dRtr[17] < 0f)
        assertEquals(1.0f, M33Phase3DiacriticRules.optbHighF0Taper(220f), 1e-5f)
        assertEquals(1.0f, M33Phase3DiacriticRules.optbHighF0Taper(330f), 1e-5f)
        assertEquals(0.5f, M33Phase3DiacriticRules.optbHighF0Taper(360f), 1e-5f)
        assertEquals(0.0f, M33Phase3DiacriticRules.optbHighF0Taper(390f), 1e-5f)
        assertEquals(0.0f, M33Phase3DiacriticRules.optbHighF0Taper(500f), 1e-5f)

        // 5. OptB consonant closure seal preservation & sonorant vs obstruent source gating
        val kDeltas = M33Phase3DiacriticRules.computeOptbConsAtrRtrDeltas(midVowel, "k", isAtr = false)
        assertEquals(0f, kDeltas.dClosure[8], 1e-6f)
        assertEquals(0f, kDeltas.dClosure[9], 1e-6f)
        assertFalse(kDeltas.isSonorant)
        assertEquals(0f, kDeltas.dRelease[20], 1e-6f)
        val lDeltas = M33Phase3DiacriticRules.computeOptbConsAtrRtrDeltas(midVowel, "l", isAtr = false)
        assertTrue(lDeltas.isSonorant)
        assertTrue(lDeltas.dRelease[20] > 0f)

        // 6. OptB safe modal source delta clamps, high-F0 zeroing, and lock immunity
        val base2 = FloatArray(2 * 33) { idx ->
            when (idx % 33) {
                20 -> 800f; 21 -> 0.042f; 22 -> 0.042f; 23 -> 0.015f; 24 -> 1.25f
                25 -> 0.65f; 27 -> 0.05f; 30 -> 0.05f
                else -> M33Contract.M33_NEUTRAL[idx % 33]
            }
        }
        val out2 = base2.copyOf()
        M33Phase3DiacriticRules.applyOptbSafeSourceDelta(
            segBaseFlat = base2,
            segOutFlat = out2,
            outOffsetFrames = 0,
            frameCount = 2,
            delta33 = dRtr,
            env = floatArrayOf(1f, 1f),
            scale = 1f,
            f0Seg = floatArrayOf(180f, 420f),
            f0Offset = 0,
            voSeg = floatArrayOf(1f, 1f),
            voOffset = 0,
            allowSource = true,
        )
        assertEquals(875f, out2[20], 1e-3f) // frame 0 @ 180 Hz gets +75 Pa
        assertEquals(800f, out2[33 + 20], 1e-3f) // frame 1 @ 420 Hz tapered to 0
        assertEquals(base2[25], out2[25], 1e-6f) // RA never touched
        assertEquals(base2[30], out2[30], 1e-6f) // ASP_G never touched

        // 7. High-front retraction palatal-dome clearance & LD floor protection
        val highI = M33Contract.M33_NEUTRAL.copyOf().apply {
            this[8] = 2.45f; this[9] = -0.65f; this[5] = 0.28f
        }
        val iRetJob = M33Phase3DiacriticRules.resolvePhase3VowelDiacriticJob("i\u0320", { it == "i" })!!
        val (d20Ret, d33Ret) = M33Phase3DiacriticRules.computePhase3VowelDeltas(highI, iRetJob)
        assertNull(d33Ret)
        assertTrue("High-front [i̠] must add palatal-dome TCY clearance < -0.20, got ${d20Ret[9]}", d20Ret[9] < -0.20f)
    }

    @Test
    fun `Core 2_3 runtime switches, symmetric overlap chunking, voiced aspiration, glottal RTR and KO AP THLH`() {
        // 1. Core 2.3 tract2vox-m33-nsf-params.json sidecar switches
        val nsfFile = listOf(
            File("../app/src/main/assets/voxfigura/acoustic/tract2vox-m33-nsf-params.json"),
            File("../../app/src/main/assets/voxfigura/acoustic/tract2vox-m33-nsf-params.json"),
            File("app/src/main/assets/voxfigura/acoustic/tract2vox-m33-nsf-params.json"),
        ).firstOrNull { it.isFile }
        if (nsfFile != null) {
            val obj = Json.parseToJsonElement(nsfFile.readText(Charsets.UTF_8)).jsonObject
            assertEquals("false", obj["asp_tilt_in_harm"]?.jsonPrimitive?.content)
            assertEquals(0.45, obj["valley_guard_scale"]?.jsonPrimitive?.content?.toDouble() ?: -1.0, 1e-6)
            assertEquals(0.25, obj["runtime_lh_vtln_scale"]?.jsonPrimitive?.content?.toDouble() ?: -1.0, 1e-6)
        }

        // 2. Dynamic anchor silence-trimming constants
        assertEquals(3, TimbreAnchorSupport.SILENCE_TRIM_PAD_FRAMES)
        assertEquals(6, TimbreAnchorSupport.MAX_TRAIL_SIL_FRAMES)

        // 3. Mirror symmetric overlap chunk spans & raised-cosine weights
        val spans = MirrorInversionPipeline.buildSymmetricChunkSpans(520, chunkFrames = 200, minTailFrames = 64)
        assertTrue("Expected multi-chunk spans for 520 frames, got $spans", spans.size >= 2)
        assertEquals(0, spans.first().first)
        assertEquals(520, spans.last().second)
        for (i in 0 until spans.lastIndex) {
            assertEquals(spans[i].second, spans[i + 1].first)
        }
        val wMid = MirrorInversionPipeline.chunkBlendWeights(0, 40, fade = 16, isFirst = false, isLast = false)
        assertEquals(40, wMid.size)
        assertTrue(wMid[0] < 0.05f && wMid[39] < 0.05f)
        assertEquals(1.0f, wMid[20], 1e-5f)

        // 4. Voiced/murmured aspiration classification & calibrated V5 source
        val bMur = IpaPhonetics32.classifyVoicedAspiration("b\u02b1")
        assertNotNull(bMur)
        assertTrue(bMur!!.isTrueVoiced && bMur.isStopOrAff && !bMur.isAffricate)
        val dzMur = IpaPhonetics32.classifyVoicedAspiration("d\u0361ʑ\u02b1")
        assertNotNull(dzMur)
        assertTrue(dzMur!!.isTrueVoiced && dzMur.isAffricate)
        val pMur = IpaPhonetics32.classifyVoicedAspiration("p\u02b1")
        assertNotNull(pMur)
        assertTrue(pMur!!.isVoicelessMurmur)
        assertNull(IpaPhonetics32.classifyVoicedAspiration("pʰ"))
        assertEquals(1040f, IpaPhonetics32.CALIBRATED_VOICED_ASP_SOURCE13[0], 1e-4f)
        assertEquals(0.78f, IpaPhonetics32.CALIBRATED_VOICED_ASP_SOURCE13[10], 1e-4f)

        // 5. OptB glottal RTR keeps tcy=0 / tb=0 with restrained tcx=0.55x so pharyngeal area z4 contracts
        val neutral = M33Contract.M33_NEUTRAL.copyOf()
        val glotRtr = M33Phase3DiacriticRules.computeOptbConsAtrRtrDeltas(neutral, "ʔ", isAtr = false)
        assertEquals(0f, glotRtr.dClosure[9], 1e-6f)
        assertEquals(0f, glotRtr.dClosure[12], 1e-6f)
        assertEquals(0f, glotRtr.dRelease[9], 1e-6f)
        assertEquals(0f, glotRtr.dRelease[12], 1e-6f)
        assertTrue("Glottal RTR must retract TCX < 0, got ${glotRtr.dRelease[8]}", glotRtr.dRelease[8] < -0.05f)
        assertTrue("Glottal RTR must retract TRX < 0, got ${glotRtr.dRelease[17]}", glotRtr.dRelease[17] < -0.05f)

        // 6. [i̠] palatal-dome clearance trigger ramp starts at TCX = 2.15 (positive trigger at 2.25)
        val midHighI = M33Contract.M33_NEUTRAL.copyOf().apply {
            this[8] = 2.25f; this[9] = -0.70f; this[5] = 0.28f
        }
        val iRetJob = M33Phase3DiacriticRules.resolvePhase3VowelDiacriticJob("i\u0320", { it == "i" })!!
        val (d20Ramp, _) = M33Phase3DiacriticRules.computePhase3VowelDeltas(midHighI, iRetJob)
        assertTrue("Expected [i̠] dome clearance active at TCX=2.25 (ramp 2.15), got dTCY=${d20Ramp[9]}", d20Ramp[9] < -0.10f)

        // 7. Unreleased pre-consonantal normal-role coda glottal stop (VʔC -> true; VʔV -> false)
        val vGlotC = listOf(
            AnnotationSpanInput(0, 32, 0, 7680, "ə", "normal"),
            AnnotationSpanInput(32, 40, 7680, 9600, "ʔ", "normal"),
            AnnotationSpanInput(40, 72, 9600, 17280, "k", "closure"),
        )
        assertTrue(CoreSynthesisPipeline.isUnreleasedCodaGlottalStop(vGlotC, 1))

        // 8. Korean AP THLH prosody & H/M/L tone mapping
        assertTrue(ProsodyLogicHelpers.isKoApHighOnset("카", listOf("kʰ", "a")))
        assertFalse(ProsodyLogicHelpers.isKoApHighOnset("가", listOf("k", "a")))
        assertTrue(ProsodyLogicHelpers.assignKoApThlhIds(4, initHigh = true).contentEquals(intArrayOf(13, 13, 15, 13)))
        assertTrue(ProsodyLogicHelpers.assignKoApThlhIds(4, initHigh = false).contentEquals(intArrayOf(15, 13, 15, 13)))
        assertEquals(13, ProsodyLogicHelpers.mapToneToId("H", "ko"))
        assertEquals(14, ProsodyLogicHelpers.mapToneToId("M", "ko"))
        assertEquals(15, ProsodyLogicHelpers.mapToneToId("L", "ko"))

        // 9. SwiftF0 high-F0 octave-doubling guard (550 Hz sine erroneously reported as 1100 Hz snaps back to ~550 Hz)
        val sr = 16000
        val pcm550 = FloatArray(4096) { n ->
            (0.6 * sin(2.0 * PI * 550.0 * n / sr) + 0.4 * sin(2.0 * PI * 1100.0 * n / sr)).toFloat()
        }
        val hzTest = FloatArray(4096 / 256) { 1100f }
        SwiftF0Tracker.correctHighOctaveDoubling(pcm550, hzTest, minHz = 46.875f)
        assertEquals(550f, hzTest[8], 10f)
    }

    @Test
    fun `v1_2_1 three-phase stop rules, unvoiced 200Hz RA mask without hurting Wu murmur, and v4_2 pose bank check`() {
        // 1. Unified 3-phase release/aspiration bits & pose selection (eliminates OOD [0,1,1,0] & includes dʑʱ)
        val sepRel = ProsodyLogicHelpers.resolveReleaseAspPhase(
            isRelease = true,
            isAsp = true,
            hasSepRelAndAsp = true,
            spanLen = 1,
            groupHasReleaseBit = false,
        )
        assertTrue(sepRel.setRelBit)
        assertFalse("Separate release+aspiration must NOT set OOD dual bit", sepRel.setAspBit)
        assertFalse("Separate release+aspiration must load clean release pose (incl. dʑʱ)", sepRel.useAspPose)

        val sepAsp = ProsodyLogicHelpers.resolveReleaseAspPhase(
            isRelease = false,
            isAsp = true,
            hasSepRelAndAsp = true,
            spanLen = 1,
            groupHasReleaseBit = false,
        )
        assertFalse("Separate aspiration span must NOT backfill BIT_RELEASE", sepAsp.setRelBit)
        assertTrue(sepAsp.setAspBit)
        assertTrue(sepAsp.useAspPose)

        val mergedRel = ProsodyLogicHelpers.resolveReleaseAspPhase(
            isRelease = true,
            isAsp = true,
            hasSepRelAndAsp = false,
            spanLen = 1,
            groupHasReleaseBit = false,
        )
        assertTrue(mergedRel.setRelBit && mergedRel.setAspBit && mergedRel.useAspPose)

        val mergedMultiFrameRel = ProsodyLogicHelpers.resolveReleaseAspPhase(
            isRelease = true,
            isAsp = true,
            hasSepRelAndAsp = false,
            spanLen = 2,
            groupHasReleaseBit = false,
        )
        assertTrue(mergedMultiFrameRel.setRelBit && mergedMultiFrameRel.useAspPose)
        assertFalse("Multi-frame merged release must stay mutually exclusive in phase4", mergedMultiFrameRel.setAspBit)

        // 2. Per-segment 200 Hz voiceless RA <= -0.04 mask protects Wu pʱ / b̥ʱ non-closure murmur
        //    and avoids coarse repeat(m33UnvClean50, 4) leakage across non-20ms boundaries.
        val spans = listOf(
            AnnotationSpanInput(0, 6, 0, 1440, "pʰ", "release", voiced = false),
            AnnotationSpanInput(6, 12, 1440, 2880, "p\u02b1", "closure", voiced = false),
            AnnotationSpanInput(12, 20, 2880, 4800, "p\u02b1", "aspiration", voiced = false),
            AnnotationSpanInput(20, 28, 4800, 6720, "b\u0325\u02b1", "release", voiced = false),
            AnnotationSpanInput(28, 36, 6720, 8640, "a", "normal", voiced = true),
        )
        val unv200 = CoreSynthesisPipeline.computeUnvoicedClean200Mask(
            size = 36,
            stepHz = 200,
            spans = spans,
            zeroPr200 = BooleanArray(36),
            locks200 = null,
            refCovered200 = null,
            keepRef200 = null,
            voqsS14Mask50 = null,
        )
        for (k in 0 until 12) assertTrue("Voiceless pʰ release and pʱ closure frame $k must be cleaned", unv200[k])
        for (k in 12 until 20) assertFalse("Wu pʱ aspiration murmur frame $k must NOT be clamped", unv200[k])
        for (k in 20 until 28) assertFalse("Wu b̥ʱ release murmur frame $k must NOT be clamped", unv200[k])
        for (k in 28 until 36) assertFalse("Voiced vowel frame $k must NOT be clamped", unv200[k])

        // 3. Canonical pose bank v4.2 sanity check (natural PR restored for aspirated & affricate releases)
        val poseFile = listOf(
            File("../app/src/main/assets/voxfigura/acoustic/canonical-m33-poses-narrow.json"),
            File("../../app/src/main/assets/voxfigura/acoustic/canonical-m33-poses-narrow.json"),
            File("app/src/main/assets/voxfigura/acoustic/canonical-m33-poses-narrow.json"),
        ).firstOrNull { it.isFile }
        if (poseFile != null) {
            val bytes = poseFile.readBytes()
            assertEquals("Expected v4.2 canonical-m33-poses-narrow.json size", 108_451, bytes.size)
            val root = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            val posesNorm = root["poses_norm"]!!.jsonObject
            val aspNorm = root["aspiration_poses_norm"]!!.jsonObject
            fun normToPrPa(norm: Float): Float =
                0.5f * (norm + 1f) * (M33Contract.M33_MAX[20] - M33Contract.M33_MIN[20]) + M33Contract.M33_MIN[20]
            for (sym in listOf("tɕ", "tʂ", "ts")) {
                val prPa = normToPrPa(posesNorm[sym]!!.jsonArray[20].jsonPrimitive.content.toFloat())
                assertTrue("Expected $sym release PR >= 1010 Pa in v4.2 bank, got $prPa", prPa >= 1010f)
            }
            for (sym in listOf("pʰ", "tʰ", "kʰ", "tsʰ", "tʂʰ", "tɕʰ")) {
                val prPa = normToPrPa(aspNorm[sym]!!.jsonArray[20].jsonPrimitive.content.toFloat())
                assertTrue("Expected $sym aspiration PR >= 1010 Pa in v4.2 bank, got $prPa", prPa >= 1010f)
            }
        }
    }

    @Test
    fun `v1_2_1 zh en word positions and api plus direct stop timing floors`() {
        // 1. ZH greedy longest-word match + default 2/3-char prosodic foot fallback
        val zhTexts = listOf("北", "京", "欢", "迎", "你")
        val zhLangs = IntArray(5) { 1 }
        val zhPunct = IntArray(5)
        val zhPosLex = ProsodyLogicHelpers.computeZhEnWordPos(
            sylTexts = zhTexts,
            sylLangIds = zhLangs,
            punctBySyl = zhPunct,
            zhLexicon = setOf("北京", "欢迎"),
        )
        assertEquals(0.0f, zhPosLex[0]!!.first, 1e-5f)
        assertEquals(1.0f, zhPosLex[1]!!.first, 1e-5f)
        assertEquals((ln(2.0) / ln(8.0)).toFloat(), zhPosLex[0]!!.second, 1e-5f)
        assertEquals(0.5f, zhPosLex[4]!!.first, 1e-5f)
        assertEquals(0.0f, zhPosLex[4]!!.second, 1e-5f)

        val zhPosFallback = ProsodyLogicHelpers.computeZhEnWordPos(
            sylTexts = listOf("趴", "他", "咖"),
            sylLangIds = intArrayOf(1, 1, 1),
            punctBySyl = IntArray(3),
        )
        assertEquals(0.0f, zhPosFallback[0]!!.first, 1e-5f)
        assertEquals(0.5f, zhPosFallback[1]!!.first, 1e-5f)
        assertEquals(1.0f, zhPosFallback[2]!!.first, 1e-5f)
        assertEquals((ln(3.0) / ln(8.0)).toFloat(), zhPosFallback[0]!!.second, 1e-5f)

        // 2. EN multi-syllable word position + JA/KO/IPA untouched (absent from map)
        val enPos = ProsodyLogicHelpers.computeZhEnWordPos(
            sylTexts = listOf("pho", "ne", "tics", "か"),
            sylLangIds = intArrayOf(2, 2, 2, 4),
            punctBySyl = IntArray(4),
            sourceText = "phonetics か",
        )
        assertEquals(0.0f, enPos[0]!!.first, 1e-5f)
        assertEquals(0.5f, enPos[1]!!.first, 1e-5f)
        assertEquals(1.0f, enPos[2]!!.first, 1e-5f)
        assertEquals((ln(3.0) / ln(8.0)).toFloat(), enPos[0]!!.second, 1e-5f)
        assertNull("Non-ZH/EN syllable must fall back to Core 2.2 distribution", enPos[3])

        // 3. API 50 Hz frame-safe stop/affricate floors (prosody_timeline.py:886-935)
        val (aspAffD0, aspAffD1) = ProsodyLogicHelpers.computeApiStopPairDurationsMs("tɕʰ", totalMs = 70.0, speedScale = 1.0, isAspRole = true)
        assertTrue("tɕʰ closure >= 24 ms, got $aspAffD0", aspAffD0 >= 24.0)
        assertTrue("tɕʰ release+asp >= 72 ms, got $aspAffD1", aspAffD1 >= 72.0)

        val (aspPloD0, aspPloD1) = ProsodyLogicHelpers.computeApiStopPairDurationsMs("pʰ", totalMs = 55.0, speedScale = 1.0, isAspRole = true)
        assertTrue("pʰ closure >= 22 ms, got $aspPloD0", aspPloD0 >= 22.0)
        assertTrue("pʰ release+asp >= 58 ms, got $aspPloD1", aspPloD1 >= 58.0)

        val (unaspAffD0, unaspAffD1) = ProsodyLogicHelpers.computeApiStopPairDurationsMs("tɕ", totalMs = 60.0, speedScale = 1.0, isAspRole = false)
        assertTrue("tɕ closure >= 22 ms, got $unaspAffD0", unaspAffD0 >= 22.0)
        assertTrue("tɕ release >= 38 ms, got $unaspAffD1", unaspAffD1 >= 38.0)

        assertEquals(96.0, ProsodyLogicHelpers.computeApiSingleStopFloorMs("tɕʰ", 1.0), 1e-5)
        assertEquals(76.0, ProsodyLogicHelpers.computeApiSingleStopFloorMs("pʰ", 1.0), 1e-5)
        assertEquals(62.0, ProsodyLogicHelpers.computeApiSingleStopFloorMs("tɕ", 1.0), 1e-5)
        assertEquals(44.0, ProsodyLogicHelpers.computeApiSingleStopFloorMs("p", 1.0), 1e-5)
        assertEquals(0.0, ProsodyLogicHelpers.computeApiSingleStopFloorMs("p̚", 1.0), 1e-5)

        // 4. Direct Compose speechStopTiming floors (no 58 ms cliff)
        val directAspPlo = ProsodyLogicHelpers.computeDirectSpeechStopTimingMs("pʰ", durationMs = 75.0)
        assertTrue("Direct pʰ closure >= 20 ms, got ${directAspPlo.closureMs}", directAspPlo.closureMs >= 20.0)
        assertTrue("Direct pʰ release >= 23 ms, got ${directAspPlo.releaseMs}", directAspPlo.releaseMs >= 23.0)
        val directAspAff = ProsodyLogicHelpers.computeDirectSpeechStopTimingMs("tɕʰ", durationMs = 95.0)
        assertTrue("Direct tɕʰ closure >= 20 ms, got ${directAspAff.closureMs}", directAspAff.closureMs >= 20.0)
        assertTrue("Direct tɕʰ release >= 36 ms, got ${directAspAff.releaseMs}", directAspAff.releaseMs >= 36.0)
        val directUnaspAff = ProsodyLogicHelpers.computeDirectSpeechStopTimingMs("tɕ", durationMs = 62.0)
        assertTrue("Direct tɕ closure >= 20 ms, got ${directUnaspAff.closureMs}", directUnaspAff.closureMs >= 20.0)
        assertTrue("Direct tɕ release >= 40 ms, got ${directUnaspAff.releaseMs}", directUnaspAff.releaseMs >= 40.0)
        val direct57 = ProsodyLogicHelpers.computeDirectSpeechStopTimingMs("pʰ", durationMs = 57.0)
        val direct58 = ProsodyLogicHelpers.computeDirectSpeechStopTimingMs("pʰ", durationMs = 58.0)
        assertTrue(
            "Expected smooth transition across 57->58 ms with no cliff (got ${direct57.closureMs} vs ${direct58.closureMs})",
            abs(direct58.closureMs - direct57.closureMs) <= 3.0,
        )
    }

    @Test
    fun `v1_2_1 mapToneToId distinguishes IPA single Chao 5 from Mandarin neutral tone 5`() {
        assertEquals(1, ProsodyLogicHelpers.mapToneToId("5", "ipa"))
        assertEquals(1, ProsodyLogicHelpers.mapToneToId("5", "auto"))
        assertEquals(1, ProsodyLogicHelpers.mapToneToId("5", "auto_ipa"))
        assertEquals(1, ProsodyLogicHelpers.mapToneToId("˥", "zh"))
        assertEquals(1, ProsodyLogicHelpers.mapToneToId("˥", "ipa"))
        assertEquals(5, ProsodyLogicHelpers.mapToneToId("5", "zh"))
        assertEquals(5, ProsodyLogicHelpers.mapToneToId("5", "cmn"))
        assertEquals(5, ProsodyLogicHelpers.mapToneToId("0", "zh"))
        assertEquals(1, ProsodyLogicHelpers.mapToneToId("55", "zh"))
    }

    @Test
    fun `v1_2_1 chunked 24k cosine crossfade and streaming HPF processChunk are click-free`() {
        // 1. 24 kHz 480-sample cosine crossfade over identical sine chunks stays smooth with zero step
        val sr24 = 24_000
        val total24 = 4800
        val fullSine24 = FloatArray(total24) { i -> (0.5 * sin(2.0 * PI * 440.0 * i / sr24)).toFloat() }
        val split = 2400
        val ov24 = CoreSynthesisPipeline.VOCODER_XFADE_SAMPLES_24K
        val c0 = fullSine24.copyOfRange(0, split)
        val c1 = fullSine24.copyOfRange(split - ov24, total24)
        val stitched = CoreSynthesisPipeline.stitchChunks24kWithCosineXfade(
            chunks = listOf(
                CoreSynthesisPipeline.Companion.Chunk24kSlice(c0, leftIsSilence = true, headOverlapSamples = 0),
                CoreSynthesisPipeline.Companion.Chunk24kSlice(c1, leftIsSilence = false, headOverlapSamples = ov24),
            ),
            expectedSamples = total24,
            xfadeSamples = ov24,
        )
        var maxDiff24 = 0.0
        for (i in 0 until total24) {
            maxDiff24 = maxOf(maxDiff24, abs(stitched[i].toDouble() - fullSine24[i].toDouble()))
        }
        assertTrue("24 kHz cosine crossfade max error=$maxDiff24", maxDiff24 < 1e-5)

        // 2. StreamingHighPass26Hz.processChunk() with 480-sample overlap matches single-pass HPF continuously
        val sr48 = 48_000
        val n48 = 9600
        val dcPlusSine = FloatArray(n48) { i -> (0.25 + 0.4 * sin(2.0 * PI * 220.0 * i / sr48)).toFloat() }
        val refOut = AudioPostProcessor.StreamingHighPass26Hz(sr48).process(dcPlusSine, n48)

        val streamHpf = AudioPostProcessor.StreamingHighPass26Hz(sr48)
        val ov48 = CoreSynthesisPipeline.STREAM_OVERLAP_SAMPLES_48K
        val cut1 = 3840
        val cut2 = 6720
        val out0 = streamHpf.processChunk(dcPlusSine.copyOfRange(0, cut1), startSample = 0, overlapLeftSamples = 0, overlapWindowSamples = ov48)
        val out1 = streamHpf.processChunk(dcPlusSine.copyOfRange(cut1 - ov48, cut2), startSample = cut1 - ov48, overlapLeftSamples = ov48, overlapWindowSamples = ov48)
        val out2 = streamHpf.processChunk(dcPlusSine.copyOfRange(cut2 - ov48, n48), startSample = cut2 - ov48, overlapLeftSamples = ov48, overlapWindowSamples = ov48)
        val reassembled = FloatArray(n48)
        System.arraycopy(out0, 0, reassembled, 0, out0.size)
        for (k in 0 until ov48) {
            val w = 0.5 * (1.0 - cos(PI * (k + 0.5) / ov48.toDouble()))
            reassembled[cut1 - ov48 + k] = ((1.0 - w) * reassembled[cut1 - ov48 + k] + w * out1[k]).toFloat()
        }
        System.arraycopy(out1, ov48, reassembled, cut1, out1.size - ov48)
        for (k in 0 until ov48) {
            val w = 0.5 * (1.0 - cos(PI * (k + 0.5) / ov48.toDouble()))
            reassembled[cut2 - ov48 + k] = ((1.0 - w) * reassembled[cut2 - ov48 + k] + w * out2[k]).toFloat()
        }
        System.arraycopy(out2, ov48, reassembled, cut2, out2.size - ov48)

        var maxStreamDiff = 0.0
        for (i in 0 until n48) {
            maxStreamDiff = maxOf(maxStreamDiff, abs(reassembled[i].toDouble() - refOut[i].toDouble()))
        }
        assertTrue("Streaming HPF overlap continuity maxDiff=$maxStreamDiff", maxStreamDiff < 1e-5)
    }
}
