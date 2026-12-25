package com.voxfigura.android.core.engine

import com.voxfigura.android.core.domain.IpaPhonetics32
import com.voxfigura.android.core.domain.M33Contract
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

internal data class Phase3VowelJob(
    val base: String,
    val activeQ: List<Char>,
    val modelSym: String,
    val qualSym: String,
    val hasAtrRtr: Boolean,
    val isAtr: Boolean,
    val hasExplPhon: Boolean,
    val origIpa: String,
    val s0: Int = 0,
    val s1: Int = 0,
    val leftIsSil: Boolean = false,
    val rightIsSil: Boolean = false,
)

internal data class Phase3ConsAtrRtrJob(
    val base: String,
    val modelSym: String,
    val isAtr: Boolean,
    val hasExplPhon: Boolean,
    val origIpa: String,
    val groupIdx: Int = 0,
    val clSpans: List<Pair<Int, Int>> = emptyList(),
    val relSpans: List<Pair<Int, Int>> = emptyList(),
)

internal data class OptbConsDeltas(
    val dClosure: FloatArray,
    val dRelease: FloatArray,
    val dTail: FloatArray,
    val tailWeights: FloatArray,
    val isSonorant: Boolean,
)

/**
 * Pure JVM implementation of upstream VoxFigura v1.1.10 Phase 1/2/3 M33 strict diacritic rules
 * and approved `OptB` ATR (`U+0318`) / RTR (`U+0319`) vowel, consonant & unt Middle Chinese deltas
 * (mirroring `engine/keyframe_lite.py`).
 */
internal object M33Phase3DiacriticRules {
    const val ENABLE_M33_VOWEL_DIACRITIC_DELTA: Boolean = true

    val VOWEL_QUAL_DIACRITICS: Set<Char> = setOf(
        '\u031d', '\u031e', '\u031f', '\u0320', '\u0308', '\u033d', '\u0318', '\u0319', '\u0339', '\u031c',
    )
    val VOWEL_TONGUE_DIACRITICS: Set<Char> = setOf(
        '\u031d', '\u031e', '\u031f', '\u0320', '\u0308', '\u033d',
    )
    val ATR_RTR_DIACRITICS: Set<Char> = setOf('\u0318', '\u0319')
    val EXPLICIT_PHONATION_FOR_SRC_SKIP: Set<Char> = setOf(
        '\u0324', '\u0330', '\u0325', '\u030a', '\u0348', '\u02c0',
    )
    val CONS_ATR_RTR_FORBIDDEN: Set<Char> = setOf('ˤ', 'ˁ', 'ʶ', '\u0334', 'ⁿ', 'ˡ')
    val VOWEL_DELTA_ALLOWED_OTHER: Set<Char> = setOf(
        '\u0303', '\u0330', '\u0324', '\u0325', '\u030a', '\u0306', 'ː', 'ˑ', 'ˈ', 'ˌ', '˘',
    )
    val VOWEL_DELTA_FORBIDDEN: Set<Char> = setOf(
        '˞', 'ʴ', 'ᵝ', 'ʷ', 'ᶣ', 'ʲ', 'ˠ', 'ˤ', 'ˁ', 'ʶ', '\u0334', 'ᵚ', 'ᶤ', 'ꟹ', 'ᶨ',
    )

    private val OPTB_VOWEL_ATR_SRC: Map<Int, Float> = mapOf(
        20 to -40.0f,
        21 to 0.004f,
        22 to 0.004f,
        24 to -0.07f,
    )
    private val OPTB_VOWEL_RTR_SRC: Map<Int, Float> = mapOf(
        20 to 75.0f,
        21 to -0.002f,
        22 to -0.002f,
        23 to -0.005f,
        24 to 0.03f,
    )
    private val OPTB_CONS_ATR_SRC: Map<Int, Float> = mapOf(
        20 to -30.0f,
        21 to 0.003f,
        22 to 0.003f,
        24 to -0.05f,
    )
    private val OPTB_CONS_RTR_SRC: Map<Int, Float> = mapOf(
        20 to 60.0f,
        21 to -0.0015f,
        22 to -0.0015f,
        23 to -0.004f,
        24 to 0.025f,
    )
    private val OPTB_CONS_ATR_TAIL_W = floatArrayOf(0.65f, 0.35f, 0.12f)
    private val OPTB_CONS_RTR_TAIL_W = floatArrayOf(0.72f, 0.40f, 0.14f)

    val OPTB_SRC_MODAL_CLAMPS: Map<Int, Pair<Float, Float>> = mapOf(
        20 to (540.0f to 1120.0f),
        21 to (0.032f to 0.054f),
        22 to (0.032f to 0.054f),
        23 to (0.004f to 0.030f),
        24 to (1.12f to 1.48f),
    )

    /**
     * Single-arch flat-top envelope for orthogonal secondary diacritic dims with center-sampled 2-frame peak.
     */
    fun flatTopSecondaryEnv(length: Int, peak: Float = 0.88f, edgeScale: Float = 0.6f): FloatArray {
        if (length <= 1) return floatArrayOf(peak)
        if (length == 2) {
            return FloatArray(2) { i ->
                val u = (i + 0.5) / 2.0
                (peak * (edgeScale + (1.0 - edgeScale) * sin(PI * u))).toFloat()
            }
        }
        val out = FloatArray(length) { peak }
        out[0] = peak * edgeScale
        out[length - 1] = peak * edgeScale
        return out
    }

    /**
     * Raised-cosine high-F0 taper for OptB modal glottal coupling: 1.0 <= 330 Hz, 0.0 >= 390 Hz.
     */
    fun optbHighF0Taper(f0Hz: Float): Float {
        val u = ((f0Hz - 330.0f) / 60.0f).coerceIn(0.0f, 1.0f)
        return (0.5 * (1.0 + cos(PI * u.toDouble()))).toFloat()
    }

    /**
     * Compute OptB manifold-aligned 33D ATR/RTR delta on a vowel steady-state `mCore`.
     */
    fun computeOptbVowelAtrRtrDelta33(mCore: FloatArray, isAtr: Boolean): FloatArray {
        val d33 = FloatArray(33)
        val hx0 = mCore[0].toDouble()
        val hy0 = mCore[1].toDouble()
        val tcx0 = mCore[8].toDouble()
        val tcy0 = mCore[9].toDouble()
        val trx0 = mCore[17].toDouble()

        val dHx: Double
        val dHy: Double
        val dTcx: Double
        val dTcy: Double
        val dTrx: Double
        val dTry: Double
        val dTbx: Double
        val dTby: Double
        val dLh: Double
        val srcMap: Map<Int, Float>

        if (isAtr) {
            val hxRoom = ((0.94 - hx0) / 0.24).coerceIn(0.25, 1.0)
            val hyRoom = ((hy0 - (-5.85)) / 0.55).coerceIn(0.55, 1.0)
            val tcxRoom = ((2.45 - tcx0) / 0.55).coerceIn(0.0, 1.0)
            val tcyRoom = ((-0.80 - tcy0) / 0.65).coerceIn(0.0, 1.0)
            dHx = 0.13 * hxRoom
            dHy = -0.40 * hyRoom
            dTcx = 0.18 * tcxRoom
            dTcy = 0.15 * tcyRoom
            dTrx = -0.747 * dHy + 0.226 * dTcx + 0.738 * dTcy + 0.06
            dTry = -0.072 * dHy + 0.799 * dTcx + 0.02
            dTbx = 0.526 * dTcx - 0.200 * dTcy
            dTby = 0.328 * dTcx + 0.639 * dTcy
            dLh = -0.24
            srcMap = OPTB_VOWEL_ATR_SRC
        } else {
            val hr = ((trx0 - (-2.75)) / 1.15).coerceIn(0.42, 1.0)
            val tcyHr = ((tcy0 - (-2.35)) / 0.65).coerceIn(0.30, 1.0)
            val hxHr = ((hx0 - 0.06) / 0.22).coerceIn(0.25, 1.0)
            val hyHr = ((-3.80 - hy0) / 0.65).coerceIn(0.35, 1.0)
            dHx = -0.18 * min(hr, hxHr)
            dHy = 0.36 * min(0.65 + 0.35 * hr, hyHr)
            dTcx = -0.22 * hr
            dTcy = -0.16 * min(hr, tcyHr)
            dTrx = -0.747 * dHy + 0.226 * dTcx + 0.738 * dTcy + (-0.10) * hr
            dTry = -0.072 * dHy + 0.799 * dTcx + (-0.02) * hr
            dTbx = 0.526 * dTcx - 0.200 * dTcy
            dTby = 0.328 * dTcx + 0.639 * dTcy
            dLh = 0.20 * (0.65 + 0.35 * hr)
            srcMap = OPTB_VOWEL_RTR_SRC
        }

        d33[0] = dHx.toFloat()
        d33[1] = dHy.toFloat()
        d33[8] = dTcx.toFloat()
        d33[9] = dTcy.toFloat()
        d33[12] = dTbx.toFloat()
        d33[13] = dTby.toFloat()
        d33[17] = dTrx.toFloat()
        d33[18] = dTry.toFloat()
        d33[19] = dLh.toFloat()
        for ((dimI, dv) in srcMap) {
            d33[dimI] = dv
        }
        return d33
    }

    /**
     * Compute OptB layered consonant ATR/RTR deltas (closure, release/continuant, CV carryover tail).
     */
    fun computeOptbConsAtrRtrDeltas(
        refM33: FloatArray,
        baseC: String,
        isAtr: Boolean,
    ): OptbConsDeltas {
        val info = IpaPhonetics32.classifyIpaForDiacritics(baseC)
        val place = info.primaryPlace
        val isObs = info.isObstruent
        val isSon = info.isSonorant

        val cDHx = if (isAtr) 0.13 else -0.18
        val cDHy = if (isAtr) -0.36 else 0.34
        val cDTcx = if (isAtr) 0.18 else -0.26
        val cDTcy = if (isAtr) 0.14 else -0.15
        val cDTrxExtra = if (isAtr) 0.06 else -0.12
        val cDLh = if (isAtr) -0.20 else 0.18
        val srcMap = if (isAtr) OPTB_CONS_ATR_SRC else OPTB_CONS_RTR_SRC
        val tailW = if (isAtr) OPTB_CONS_ATR_TAIL_W else OPTB_CONS_RTR_TAIL_W

        val trx0 = refM33[17].toDouble()
        val hr = if (isAtr) 1.0 else ((trx0 - (-2.75)) / 1.15).coerceIn(0.48, 1.0)
        val hyLhS = if (isAtr) 1.0 else (0.70 + 0.30 * hr)

        val isLabial = place in setOf("bilabial", "labiodental")
        val isGlottal = place == "glottal"
        val isCoronal = place in setOf("coronal", "retroflex", "alveolopalatal")
        val isDorsal = place in setOf("velar", "uvular", "palatal")

        // 1. Closure delta: orthogonal pharyngeal/larynx only for coronal/dorsal stops;
        //    glottal keeps d_tcy=0 with restrained d_tcx so pharyngeal area z4 contracts cleanly under RTR.
        val dCl = FloatArray(33)
        val dHx = cDHx * hr
        val dHy = cDHy * hyLhS
        val dTcxCl: Double
        val dTcyCl: Double
        val dTbxCl: Double
        val dTbyCl: Double
        when {
            isLabial -> {
                dTcxCl = cDTcx * hr
                dTcyCl = cDTcy * hr
                dTbxCl = 0.526 * dTcxCl - 0.200 * dTcyCl
                dTbyCl = 0.328 * dTcxCl + 0.639 * dTcyCl
            }
            isGlottal -> {
                dTcxCl = cDTcx * hr * 0.55
                dTcyCl = 0.0
                dTbxCl = 0.0
                dTbyCl = 0.0
            }
            else -> {
                dTcxCl = 0.0
                dTcyCl = 0.0
                dTbxCl = 0.0
                dTbyCl = 0.0
            }
        }
        val dTrxCl = -0.747 * dHy + 0.226 * dTcxCl + 0.738 * dTcyCl + cDTrxExtra * hr
        val dTryCl = -0.072 * dHy + 0.799 * dTcxCl
        dCl[0] = dHx.toFloat()
        dCl[1] = dHy.toFloat()
        dCl[8] = dTcxCl.toFloat()
        dCl[9] = dTcyCl.toFloat()
        dCl[12] = dTbxCl.toFloat()
        dCl[13] = dTbyCl.toFloat()
        dCl[17] = dTrxCl.toFloat()
        dCl[18] = dTryCl.toFloat()
        dCl[19] = (cDLh * hyLhS).toFloat()

        // 2. Release / aspiration / fricative / sonorant delta.
        val dRel = FloatArray(33)
        val tcxS: Double
        val tcyS: Double
        val tbS: Double
        when {
            isLabial -> { tcxS = 1.00; tcyS = 0.90; tbS = 0.85 }
            isGlottal -> { tcxS = 0.55; tcyS = 0.00; tbS = 0.00 }
            isCoronal -> if (isObs) { tcxS = 0.85; tcyS = 0.65; tbS = 0.00 } else { tcxS = 0.95; tcyS = 0.75; tbS = 0.30 }
            isDorsal -> { tcxS = 0.55; tcyS = 0.00; tbS = 0.00 }
            else -> { tcxS = 0.70; tcyS = 0.50; tbS = 0.00 }
        }
        val dTcxR = cDTcx * hr * tcxS
        val dTcyR = cDTcy * hr * tcyS
        val dTbxR = (0.526 * dTcxR - 0.200 * dTcyR) * tbS
        val dTbyR = (0.328 * dTcxR + 0.639 * dTcyR) * tbS
        val dTrxR = -0.747 * dHy + 0.226 * dTcxR + 0.738 * dTcyR + cDTrxExtra * hr
        val dTryR = -0.072 * dHy + 0.799 * dTcxR
        dRel[0] = dHx.toFloat()
        dRel[1] = dHy.toFloat()
        dRel[8] = dTcxR.toFloat()
        dRel[9] = dTcyR.toFloat()
        dRel[12] = dTbxR.toFloat()
        dRel[13] = dTbyR.toFloat()
        dRel[17] = dTrxR.toFloat()
        dRel[18] = dTryR.toFloat()
        dRel[19] = (cDLh * hyLhS).toFloat()
        if (isSon) {
            for ((dimI, dv) in srcMap) dRel[dimI] = dv
        }

        // 3. CV carryover tail delta into immediately following unmarked voiced vowel.
        val dTail = FloatArray(33)
        val dTcxT = cDTcx * 0.85
        val dTcyT = cDTcy * 0.75
        val dHxT = (cDHx * 0.90).toFloat()
        val dHyT = (cDHy * 0.95).toFloat()
        dTail[0] = dHxT
        dTail[1] = dHyT
        dTail[8] = dTcxT.toFloat()
        dTail[9] = dTcyT.toFloat()
        dTail[12] = (0.526 * dTcxT - 0.200 * dTcyT).toFloat()
        dTail[13] = (0.328 * dTcxT + 0.639 * dTcyT).toFloat()
        dTail[17] = (-0.747 * dHyT.toDouble() + 0.226 * dTcxT + 0.738 * dTcyT + cDTrxExtra * 0.85).toFloat()
        dTail[18] = (-0.072 * dHyT.toDouble() + 0.799 * dTcxT).toFloat()
        dTail[19] = (cDLh * 0.90).toFloat()
        for ((dimI, dv) in srcMap) {
            dTail[dimI] = dv * 0.75f
        }

        return OptbConsDeltas(dCl, dRel, dTail, tailW.copyOf(), isSon)
    }

    /**
     * Apply OptB restrained modal glottal coupling (PR/XB/XT/CA/LAG only; never touches RA/DP/SKEW/REG/ASP_G).
     */
    fun applyOptbSafeSourceDelta(
        segBaseFlat: FloatArray,
        segOutFlat: FloatArray,
        outOffsetFrames: Int,
        frameCount: Int,
        delta33: FloatArray,
        env: FloatArray,
        scale: Float,
        f0Seg: FloatArray,
        f0Offset: Int,
        voSeg: FloatArray,
        voOffset: Int,
        allowSource: Boolean,
        voLockedSeg: BooleanArray? = null,
        voLockedOffset: Int = 0,
        prLockedSeg: BooleanArray? = null,
        prLockedOffset: Int = 0,
    ) {
        if (!allowSource || frameCount <= 0) return
        val hasSrcDelta = (20 until 25).any { abs(delta33[it]) > 1e-6f }
        if (!hasSrcDelta) return

        for (r in 0 until frameCount) {
            val baseOff = r * 33
            val isVoLocked = voLockedSeg != null && voLockedSeg[voLockedOffset + r]
            val modalOk = !isVoLocked &&
                voSeg[voOffset + r] > 0.5f &&
                segBaseFlat[baseOff + 25] > 0.25f &&
                segBaseFlat[baseOff + 30] <= 0.20f &&
                segBaseFlat[baseOff + 27] <= 0.15f
            if (!modalOk) continue
            val taper = optbHighF0Taper(f0Seg[f0Offset + r])
            val wSrc = env[r] * scale * taper
            if (wSrc <= 0f) continue
            val outOff = (outOffsetFrames + r) * 33
            val isPrLocked = prLockedSeg != null && prLockedSeg[prLockedOffset + r]
            for ((dimI, bounds) in OPTB_SRC_MODAL_CLAMPS) {
                val dv = delta33[dimI]
                if (abs(dv) <= 1e-9f) continue
                if (dimI == 20 && isPrLocked) continue
                val baseVal = segBaseFlat[baseOff + dimI]
                val loEff = min(baseVal, bounds.first)
                val hiEff = max(baseVal, bounds.second)
                val cand = (baseVal + wSrc * dv).coerceIn(loEff, hiEff)
                segOutFlat[outOff + dimI] = cand.coerceIn(M33Contract.M33_MIN[dimI], M33Contract.M33_MAX[dimI])
            }
        }
    }

    /**
     * Whitelist gate for M33 single-pass state-conditioned vowel quality diacritic delta.
     */
    fun resolvePhase3VowelDiacriticJob(
        effIpa: String,
        isExactCanonical: (String) -> Boolean,
    ): Phase3VowelJob? {
        if (IpaPhonetics32.parseFricativizedVowel(effIpa) != null) return null
        val effNfd = IpaPhonetics32.decomposePrecomposedIpa(IpaPhonetics32.canonicalizeAffricateIpa(effIpa))
        if (effNfd.any { it in VOWEL_DELTA_FORBIDDEN }) return null
        val (base, ignored) = IpaPhonetics32.validateIpaDiacriticsBase(effNfd)
        val info = IpaPhonetics32.classifyIpaForDiacritics(base)
        if (info.kind != "vowel") return null
        val activeAll = IpaPhonetics32.extractDiacriticList(effNfd).filter { it !in ignored }
        val activeQ = activeAll.filter { it in VOWEL_QUAL_DIACRITICS }
        if (activeQ.isEmpty()) return null
        // Preserve exact trained in-vocab non-recompose vowels (e.g. [ä], [e̝]) untouched.
        if (isExactCanonical(effIpa) && !IpaPhonetics32.needsM33RecomposePin(effIpa)) return null
        val otherActive = activeAll.filter { it !in VOWEL_QUAL_DIACRITICS }
        if (otherActive.any { it !in VOWEL_DELTA_ALLOWED_OTHER }) return null

        val strippedQ = IpaPhonetics32.nfc(buildString(effNfd.length) {
            for (ch in effNfd) {
                if (ch !in VOWEL_QUAL_DIACRITICS) append(ch)
            }
        })
        val modelSym = when {
            isExactCanonical(strippedQ) && !IpaPhonetics32.needsM33RecomposePin(strippedQ) -> strippedQ
            isExactCanonical(base) && !IpaPhonetics32.needsM33RecomposePin(base) -> base
            else -> return null
        }
        val qualSym = IpaPhonetics32.nfc(base + activeQ.joinToString(""))
        return Phase3VowelJob(
            base = base,
            activeQ = activeQ,
            modelSym = modelSym,
            qualSym = qualSym,
            hasAtrRtr = ('\u0318' in activeQ) || ('\u0319' in activeQ),
            isAtr = ('\u0318' in activeQ) && ('\u0319' !in activeQ),
            hasExplPhon = effNfd.any { it in EXPLICIT_PHONATION_FOR_SRC_SKIP },
            origIpa = effIpa,
        )
    }

    /**
     * Whitelist gate for OptB single-pass state-conditioned consonant ATR/RTR (incl. unt Middle Chinese).
     */
    fun resolvePhase3ConsAtrRtrJob(
        effIpa: String,
        isExactCanonical: (String) -> Boolean,
    ): Phase3ConsAtrRtrJob? {
        val effNfd = IpaPhonetics32.decomposePrecomposedIpa(IpaPhonetics32.canonicalizeAffricateIpa(effIpa))
        if (!effNfd.any { it in ATR_RTR_DIACRITICS }) return null
        if (effNfd.any { it in CONS_ATR_RTR_FORBIDDEN }) return null
        val (base, ignored) = IpaPhonetics32.validateIpaDiacriticsBase(effNfd)
        val info = IpaPhonetics32.classifyIpaForDiacritics(base)
        if (info.kind == "vowel") return null
        if (info.primaryPlace == "pharyngeal") return null
        val activeTr = IpaPhonetics32.extractDiacriticList(effNfd).filter { it in ATR_RTR_DIACRITICS && it !in ignored }
        if (activeTr.isEmpty()) return null
        if (isExactCanonical(effIpa) && !IpaPhonetics32.needsM33RecomposePin(effIpa)) return null
        val strippedTr = IpaPhonetics32.nfc(buildString(effNfd.length) {
            for (ch in effNfd) {
                if (ch !in ATR_RTR_DIACRITICS) append(ch)
            }
        })
        if (!isExactCanonical(strippedTr) || IpaPhonetics32.needsM33RecomposePin(strippedTr)) return null
        return Phase3ConsAtrRtrJob(
            base = base,
            modelSym = strippedTr,
            isAtr = ('\u0318' in activeTr) && ('\u0319' !in activeTr),
            hasExplPhon = effNfd.any { it in EXPLICIT_PHONATION_FOR_SRC_SKIP },
            origIpa = effIpa,
        )
    }

    /**
     * Compute combined Phase 3 vowel tract delta20 + optional OptB source delta33 on `mCore`.
     */
    fun computePhase3VowelDeltas(mCore: FloatArray, job: Phase3VowelJob): Pair<FloatArray, FloatArray?> {
        val actQSet = job.activeQ.toSet()
        val nonTrQ = job.activeQ.filter { it !in ATR_RTR_DIACRITICS }
        val delta20 = FloatArray(20)
        var delta33Src: FloatArray? = null

        if (nonTrQ.isNotEmpty()) {
            val nonTrSym = IpaPhonetics32.nfc(job.base + nonTrQ.joinToString(""))
            val mMod = IpaPhonetics32.applyDiacriticsToPhys33(mCore, nonTrSym)
            for (d in 0 until 20) delta20[d] = mMod[d] - mCore[d]

            // P3+HX+TBY anatomical coupling + extreme high-front retraction palatal-dome clearance.
            val actTongue = nonTrQ.filter { it in VOWEL_TONGUE_DIACRITICS }
            if (actTongue.isNotEmpty()) {
                val tongueSym = IpaPhonetics32.nfc(job.base + actTongue.joinToString(""))
                val mTmod = if (tongueSym == nonTrSym) mMod else IpaPhonetics32.applyDiacriticsToPhys33(mCore, tongueSym)
                val dTcx = (mTmod[8] - mCore[8]).toDouble()
                val dTcyBase = (mTmod[9] - mCore[9]).toDouble()
                val isPalateDip = ('\u031f' in actQSet) &&
                    ('\u031d' !in actQSet && '\u031e' !in actQSet && '\u033d' !in actQSet) &&
                    (dTcyBase < -1e-4)
                val dTcyNoDip = if (isPalateDip) 0.0 else dTcyBase
                var dTcyClear = 0.0
                if ('\u0320' in actQSet) {
                    val wx = ((mCore[8].toDouble() - 2.15) / 0.15).coerceIn(0.0, 1.0)
                    val wy = ((mCore[9].toDouble() - (-0.85)) / 0.15).coerceIn(0.0, 1.0)
                    dTcyClear = -0.25 * wx * wy
                    if (abs(dTcyClear) > 1e-6) {
                        delta20[9] += dTcyClear.toFloat()
                    }
                }
                val dTcyRoot = dTcyNoDip + dTcyClear
                val dTcyHx = dTcyNoDip
                delta20[17] += (1.09 * dTcyRoot).toFloat()
                delta20[18] += (0.75 * dTcx + 0.11 * dTcyRoot).toFloat()
                if (!job.hasAtrRtr) {
                    delta20[0] += (0.36 * dTcyHx).toFloat()
                }
                delta20[13] += (0.26 * dTcx).toFloat()
            }
        }

        if (job.hasAtrRtr) {
            val d33Optb = computeOptbVowelAtrRtrDelta33(mCore, job.isAtr)
            for (d in 0 until 20) delta20[d] += d33Optb[d]
            delta33Src = d33Optb
        }

        return delta20 to delta33Src
    }

    /**
     * Adaptive cosine trapezoid envelope: ramp = min(40 ms, 0.35 * dur), 1.0 on silence edges.
     */
    fun computePhase3VowelEnv(jspan: Int, leftIsSil: Boolean, rightIsSil: Boolean): FloatArray {
        if (jspan <= 0) return FloatArray(0)
        val durMs = jspan * 20.0
        val rampMs = min(40.0, 0.35 * durMs)
        return FloatArray(jspan) { r ->
            val tRel = (r + 0.5) * 20.0
            val envL = if (leftIsSil || rampMs <= 1e-3) {
                1.0
            } else {
                0.5 * (1.0 - cos(PI * (tRel / rampMs).coerceIn(0.0, 1.0)))
            }
            val envR = if (rightIsSil || rampMs <= 1e-3) {
                1.0
            } else {
                0.5 * (1.0 - cos(PI * ((durMs - tRel) / rampMs).coerceIn(0.0, 1.0)))
            }
            (envL * envR).toFloat()
        }
    }

    /**
     * Apply Phase 3 vowel tract delta20 to a flat physical buffer (stride 33) with per-frame LD floor.
     */
    fun applyPhase3Delta20ToFlat33(
        baseFlat33: FloatArray,
        outFlat33: FloatArray,
        outOffsetFrames: Int,
        frameCount: Int,
        delta20: FloatArray,
        env: FloatArray,
        scale: Float,
    ) {
        val hasNegLd = delta20[5] < -1e-6f
        for (r in 0 until frameCount) {
            val bOff = r * 33
            val oOff = (outOffsetFrames + r) * 33
            val w = env[r] * scale
            for (d in 0 until 20) {
                var v = baseFlat33[bOff + d] + w * delta20[d]
                if (d == 5 && hasNegLd) {
                    val ldFloor = min(baseFlat33[bOff + 5], 0.23f)
                    v = max(v, ldFloor)
                }
                outFlat33[oOff + d] = v.coerceIn(M33Contract.M33_MIN[d], M33Contract.M33_MAX[d])
            }
        }
    }

    /**
     * Compute sin²-weighted steady-state core frame from a flat 33D physical segment.
     */
    fun computeVowelCoreM33(m33Flat: FloatArray, s0: Int, s1: Int): FloatArray {
        val jspan = max(1, s1 - s0)
        if (jspan == 1) {
            return m33Flat.copyOfRange(s0 * 33, s0 * 33 + 33)
        }
        if (jspan == 2) {
            val o0 = s0 * 33
            val o1 = (s0 + 1) * 33
            return FloatArray(33) { c -> 0.5f * (m33Flat[o0 + c] + m33Flat[o1 + c]) }
        }
        val acc = DoubleArray(33)
        var wSum = 0.0
        for (r in 0 until jspan) {
            val s = sin(PI * (r + 0.5) / jspan.toDouble())
            val w = s * s
            wSum += w
            val off = (s0 + r) * 33
            for (c in 0 until 33) acc[c] += w * m33Flat[off + c].toDouble()
        }
        val inv = 1.0 / max(wSum, 1e-6)
        return FloatArray(33) { c -> (acc[c] * inv).toFloat() }
    }
}
