package com.voxfigura.android.core.engine

import com.voxfigura.android.core.domain.IpaPhonetics32
import com.voxfigura.android.core.domain.M33Contract
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

data class VisualBellOverlay(
    val startFrame: Int,
    val endFrame: Int,
    val targetU: Double,
    val m27Target: Map<Int, Float> = emptyMap(),
    val m27Delta: Map<Int, Float> = emptyMap(),
    val t19Target: Map<Int, Float> = emptyMap(),
    val t19Delta: Map<Int, Float> = emptyMap(),
)

data class VisualRetargetResult(
    val visualTract19_200hz: Array<DoubleArray>,
    val applied: Boolean,
)

/**
 * Decoupled anatomical visual vocal-tract retargeting and jerk-free kinematic steering.
 *
 * Mirrors upstream `engine/visual_tract_retarget.py` in full Float64 (`Double`) precision:
 *  - Acoustic M33 trajectories sent to `Tract2Vox-Lite` remain bit-identical.
 *  - Visual 19-dim JD2 display tracks (`tract_control_50hz`) are steered toward audited
 *    anatomical IPA targets strictly on each phone's primary Recasens (1997) DAC articulators.
 *  - All 200 Hz filtering (asymmetric 2+2-order critically damped IIR, state-continuous
 *    time-varying-stiffness 3rd-order RK4 ODE, physiological acceleration guard, C² soft wall,
 *    and quintic-enveloped trill modulation) executes in `Double`.
 */
object VisualTractRetargeter {
    private val json = Json { ignoreUnknownKeys = true }
    private val bankMutex = Mutex()

    @Volatile
    private var cachedVisualBank: Map<String, DoubleArray>? = null

    private data class Qta2ZohCoeffs(
        val b0: Double,
        val b1: Double,
        val b2: Double,
        val a1: Double,
        val a2: Double,
        val zi0: Double,
        val zi1: Double,
    )

    private val qta2ZohCache = ConcurrentHashMap<Pair<Long, Long>, Qta2ZohCoeffs>()

    // 19-dim JD2 VTL tract layout:
    //  0:HX  1:HY  2:JX  3:JA  4:LP  5:LD  6:VS  7:VO
    //  8:TCX 9:TCY 10:TTX 11:TTY 12:TBX 13:TBY 14:TRX 15:TRY 16:TS1 17:TS2 18:TS3
    val TRACT17_TO_19: IntArray = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 16, 17, 18)

    const val IDX_HX = 0
    const val IDX_HY = 1
    const val IDX_JX = 2
    const val IDX_JA = 3
    const val IDX_LP = 4
    const val IDX_LD = 5
    const val IDX_VS = 6
    const val IDX_VO = 7
    const val IDX_TCX = 8
    const val IDX_TCY = 9
    const val IDX_TTX = 10
    const val IDX_TTY = 11
    const val IDX_TBX = 12
    const val IDX_TBY = 13
    const val IDX_TRX = 14
    const val IDX_TRY = 15
    const val IDX_TS1 = 16
    const val IDX_TS2 = 17
    const val IDX_TS3 = 18

    val TRACT19_JD2_MIN: DoubleArray = doubleArrayOf(
        0.0, -6.0, -0.5, -7.0, -1.0, -2.0, 0.0, -0.1,
        -3.0, -3.0, 1.5, -3.0, -3.0, -3.0, -4.0, -6.0, 0.0, 0.0, -1.0,
    )

    val TRACT19_JD2_MAX: DoubleArray = doubleArrayOf(
        1.0, -3.5, 0.0, 0.0, 1.0, 4.0, 1.0, 1.5,
        4.0, 1.0, 7.5, 2.5, 6.5, 5.0, 2.0, 0.0, 1.0, 1.0, 1.0,
    )

    private val T19_SPAN: DoubleArray = DoubleArray(19) { d -> TRACT19_JD2_MAX[d] - TRACT19_JD2_MIN[d] }

    // Organ-specific asymmetric 2+2-order critically damped time constants (seconds)
    private val TAU_ANT_19: DoubleArray = doubleArrayOf(
        0.015, 0.015, 0.014, 0.014,  // HX, HY, JX, JA
        0.020, 0.009, 0.012, 0.015,  // LP, LD, VS, VO
        0.015, 0.015,                // TCX, TCY
        0.009, 0.009, 0.010, 0.010,  // TTX, TTY, TBX, TBY
        0.015, 0.015,                // TRX, TRY
        0.011, 0.011, 0.011,         // TS1, TS2, TS3
    )

    private val TAU_CAR_19: DoubleArray = doubleArrayOf(
        0.016, 0.016, 0.015, 0.015,  // HX, HY, JX, JA
        0.013, 0.009, 0.012, 0.011,  // LP, LD, VS, VO
        0.014, 0.014,                // TCX, TCY
        0.009, 0.009, 0.010, 0.010,  // TTX, TTY, TBX, TBY
        0.014, 0.014,                // TRX, TRY
        0.011, 0.011, 0.011,         // TS1, TS2, TS3
    )

    // High-stiffness ballistic closure time constants (seconds)
    private val TAU_CLOSURE_19: DoubleArray = doubleArrayOf(
        0.012, 0.012, 0.011, 0.009,   // HX, HY, JX, JA
        0.012, 0.006, 0.010, 0.0085,  // LP, LD, VS, VO
        0.0085, 0.0085,               // TCX, TCY
        0.0065, 0.0065, 0.0075, 0.0075,  // TTX, TTY, TBX, TBY
        0.012, 0.012,                 // TRX, TRY
        0.0085, 0.0085, 0.0085,       // TS1, TS2, TS3
    )

    // Lindblom (1963) duration-adaptive reach time constants (seconds)
    private val TAU_REACH_19: DoubleArray = doubleArrayOf(
        0.045, 0.045, 0.040, 0.042,  // HX, HY, JX, JA
        0.032, 0.020, 0.030, 0.032,  // LP, LD, VS, VO
        0.042, 0.042,                // TCX, TCY
        0.020, 0.020, 0.024, 0.024,  // TTX, TTY, TBX, TBY
        0.042, 0.042,                // TRX, TRY
        0.028, 0.028, 0.026,         // TS1, TS2, TS3
    )

    // C² physiological deadzones
    private val DEADZONE_19: DoubleArray = doubleArrayOf(
        0.025, 0.040, 0.015, 0.140,  // HX, HY, JX, JA
        0.025, 0.035, 0.025, 0.020,  // LP, LD, VS, VO
        0.040, 0.040,                // TCX, TCY
        0.040, 0.040, 0.040, 0.040,  // TTX, TTY, TBX, TBY
        0.040, 0.040,                // TRX, TRY
        0.025, 0.025, 0.025,         // TS1, TS2, TS3
    )

    // Physiological maximum acceleration limits (units / s^2) for non-trill frames
    private val ACCEL_MAX_19: DoubleArray = doubleArrayOf(
        180.0, 120.0, 120.0, 260.0,  // HX, HY, JX, JA
        180.0, 220.0, 180.0, 180.0,  // LP, LD, VS, VO
        140.0, 140.0,                // TCX, TCY
        260.0, 260.0, 240.0, 240.0,  // TTX, TTY, TBX, TBY
        140.0, 140.0,                // TRX, TRY
        180.0, 180.0, 180.0,         // TS1, TS2, TS3
    )

    private val AFFRICATE_SPLIT: Map<String, Pair<String, String>> = listOf(
        "ts" to ("t" to "s"),
        "dz" to ("d" to "z"),
        "tʃ" to ("t̠" to "ʃ"),
        "dʒ" to ("d̠" to "ʒ"),
        "tʂ" to ("ʈ" to "ʂ"),
        "ʈʂ" to ("ʈ" to "ʂ"),
        "dʐ" to ("ɖ" to "ʐ"),
        "ɖʐ" to ("ɖ" to "ʐ"),
        "tɕ" to ("ȶ" to "ɕ"),
        "ȶɕ" to ("ȶ" to "ɕ"),
        "dʑ" to ("ȡ" to "ʑ"),
        "ȡʑ" to ("ȡ" to "ʑ"),
        "pf" to ("p̪" to "f"),
        "p̪f" to ("p̪" to "f"),
        "bv" to ("b̪" to "v"),
        "b̪v" to ("b̪" to "v"),
        "pɸ" to ("p" to "ɸ"),
        "bβ" to ("b" to "β"),
        "p͆f͆" to ("p͆" to "f͆"),
        "b͆v͆" to ("b͆" to "v͆"),
        "t̪s̪" to ("t̪" to "s̪"),
        "d̪z̪" to ("d̪" to "z̪"),
        "t̪θ" to ("t̪" to "θ"),
        "d̪ð" to ("d̪" to "ð"),
        "t̠s̠" to ("t̠" to "s̠"),
        "d̠z̠" to ("d̠" to "z̠"),
        "t̼θ̼" to ("t̼" to "θ̼"),
        "d̼ð̼" to ("d̼" to "ð̼"),
        "tɬ" to ("t" to "ɬ"),
        "dɮ" to ("d" to "ɮ"),
        "cç" to ("c" to "ç"),
        "ɟʝ" to ("ɟ" to "ʝ"),
        "kx" to ("k" to "x"),
        "ɡɣ" to ("ɡ" to "ɣ"),
        "qχ" to ("q" to "χ"),
        "ɢʁ" to ("ɢ" to "ʁ"),
        "ʡħ" to ("ʡ" to "ħ"),
        "ʡʕ" to ("ʡ" to "ʕ"),
    ).associate { (k, v) -> normalizeLookupKey(k) to (normalizeLookupKey(v.first) to normalizeLookupKey(v.second)) }

    private val SIBILANT_BASES: Set<String> = setOf(
        "s", "z", "ʃ", "ʒ", "ʂ", "ʐ", "ɕ", "ʑ", "s̪", "z̪", "s̠", "z̠",
    ).map(::normalizeLookupKey).toSet()

    private val SIBILANT_AFFRICATES: Set<String> = setOf(
        "ts", "dz", "tʃ", "dʒ", "tʂ", "ʈʂ", "dʐ", "ɖʐ", "tɕ", "ȶɕ", "dʑ", "ȡʑ", "t̪s̪", "d̪z̪", "t̠s̠", "d̠z̠",
    ).map(::normalizeLookupKey).toSet()

    private val POSE_KEY_ALIASES: Map<String, String> = listOf(
        "g" to "ɡ",
        "tʂ" to "ʈʂ",
        "tʂʰ" to "ʈʂʰ",
        "dʐ" to "ɖʐ",
        "tɕ" to "ȶɕ",
        "ȶɕʰ" to "tɕʰ",
        "dʑ" to "ȡʑ",
        "pf" to "p̪f",
        "pfʰ" to "p̪fʰ",
        "bv" to "b̪v",
        "ä" to "ᴀ",
        "a\u0308" to "ᴀ",
        "m̥" to "m̊",
        "n̥" to "n̊",
        "ŋ̥" to "ŋ̊",
        "ɳ̥" to "ɳ̊",
        "ɲ̥" to "ɲ̊",
        "l̥" to "l̊",
        "ɹ̩" to "ɿ",
        "ɹ̍" to "ɿ",
        "z̩" to "ɿ",
        "ɻ̩" to "ʅ",
        "ɻ̍" to "ʅ",
        "ɹ̠̩" to "ʅ",
        "ɹ̩̠" to "ʅ",
        "ɹ̠̍" to "ʅ",
        "ʐ̩" to "ʅ",
        "ɓ" to "b",
        "ɗ" to "d",
        "ᶑ" to "ɖ",
        "ʄ" to "ɟ",
        "ɠ" to "ɡ",
        "ʛ" to "ɢ",
    ).associate { (k, v) -> normalizeLookupKey(k) to normalizeLookupKey(v) }

    private val DOUBLE_ARTIC_BASES: Map<String, Pair<String, String>> = mapOf(
        "kp" to ("k" to "p"),
        "ɡb" to ("ɡ" to "b"),
        "ŋm" to ("ŋ" to "m"),
    )

    private val SILENT_LABELS: Set<String> = setOf("", "sil", "sp", "pau", "<blank>")

    fun normalizeLookupKey(sym: String): String {
        val s = Normalizer.normalize(sym.trim(), Normalizer.Form.NFC)
        return s.replace("͡", "").replace("͜", "").replace('g', 'ɡ')
    }

    private fun clamp19InPlace(arr: DoubleArray): DoubleArray {
        for (d in 0 until 19) {
            arr[d] = arr[d].coerceIn(TRACT19_JD2_MIN[d], TRACT19_JD2_MAX[d])
        }
        return arr
    }

    /**
     * Load and cache the cleaned 19-dim visual anatomical pose bank from `acoustic/ipa-recorded-poses.json`.
     */
    suspend fun getOrLoadVisualPoseBank(readJsonText: suspend () -> String): Map<String, DoubleArray> {
        cachedVisualBank?.let { return it }
        return bankMutex.withLock {
            cachedVisualBank?.let { return@withLock it }
            val text = readJsonText()
            parseAndCleanPoseBankJson(text).also { cachedVisualBank = it }
        }
    }

    /**
     * Parse raw `ipa-recorded-poses.json` content and apply all audited in-memory anatomical cleanups
     * and missing core IPA symbol synthesis.
     */
    fun parseAndCleanPoseBankJson(jsonText: String): Map<String, DoubleArray> {
        val elem = json.parseToJsonElement(jsonText)
        val rawMap = LinkedHashMap<String, DoubleArray>(256)
        if (elem is JsonArray) {
            for (item in elem) {
                val obj = item as? JsonObject ?: continue
                val sym = obj["symbol"]?.jsonPrimitive?.content ?: continue
                val paramsArr = obj["params"] as? JsonArray ?: continue
                if (paramsArr.size != 19) continue
                val arr = DoubleArray(19)
                var valid = true
                for (d in 0 until 19) {
                    val v = paramsArr[d].jsonPrimitive.doubleOrNull
                    if (v == null || !v.isFinite()) {
                        valid = false
                        break
                    }
                    arr[d] = v
                }
                if (valid) {
                    rawMap[normalizeLookupKey(sym)] = arr
                }
            }
        }
        return cleanReferencePoseTable(rawMap)
    }

    /**
     * Apply audited anatomical cleanups and synthesize missing core IPA symbols in memory.
     * Mirrors upstream `_clean_reference_pose_table` in `engine/visual_tract_retarget.py`.
     */
    fun cleanReferencePoseTable(rawMap: Map<String, DoubleArray>): Map<String, DoubleArray> {
        val out = LinkedHashMap<String, DoubleArray>(rawMap.size + 16)
        for ((k, v) in rawMap) {
            val copy = DoubleArray(19) { d -> v[d].coerceIn(TRACT19_JD2_MIN[d], TRACT19_JD2_MAX[d]) }
            out[normalizeLookupKey(k)] = copy
        }

        // 1. Labiodental fricatives f/v: widen from complete seal to authentic ~0.14 cm² slit
        for (sym in arrayOf("f", "v")) {
            val k = normalizeLookupKey(sym)
            out[k]?.let { cur ->
                val p = cur.copyOf()
                p[IDX_LP] = -0.30
                p[IDX_LD] = 0.68
                out[k] = p
            }
        }

        // 2. Velar stops/nasals/lateral (k, kʰ, ɡ, ŋ, ŋ̊, ʟ): pull extreme TBX to +0.25..+0.30
        val velarFixes = arrayOf(
            Triple("k", 0.25, 0.55),
            Triple("kʰ", 0.25, 0.55),
            Triple("ɡ", 0.25, 0.55),
            Triple("ŋ", 0.30, 0.42),
            Triple("ŋ̊", 0.30, 0.42),
            Triple("ʟ", 0.25, 0.55),
        )
        for ((sym, tbxVal, tbyVal) in velarFixes) {
            val k = normalizeLookupKey(sym)
            out[k]?.let { cur ->
                val p = cur.copyOf()
                p[IDX_TBX] = tbxVal
                p[IDX_TBY] = tbyVal
                out[k] = p
            }
        }

        // 3. Dentolabial stops/nasals (p͆, b͆, m͆, m̥͆): tighten LD to genuine closure
        val mDentKeys = setOf(normalizeLookupKey("m͆"), normalizeLookupKey("m̥͆"))
        for (sym in arrayOf("p͆", "b͆", "m͆", "m̥͆")) {
            val k = normalizeLookupKey(sym)
            out[k]?.let { cur ->
                val p = cur.copyOf()
                p[IDX_LD] = 0.05
                p[IDX_LP] = -0.22
                if (k in mDentKeys) {
                    p[IDX_VO] = 0.50
                }
                out[k] = p
            }
        }

        // 4. Mis-placed t͇s͇ʰ: restore alveolar sibilant target from `s`
        out[normalizeLookupKey("s")]?.let { sPose ->
            out[normalizeLookupKey("t͇s͇ʰ")] = sPose.copyOf()
        }

        // 5. Moderate extreme non-primary HX / VS outliers on isolated entries
        for (sym in arrayOf("t̪s̪", "t̪s̪ʰ", "d̪z̪", "t̪θ", "t̪θʰ", "d̪ð", "tɬ", "dɮ")) {
            val k = normalizeLookupKey(sym)
            out[k]?.let { cur ->
                val p = cur.copyOf()
                p[IDX_HX] = min(p[IDX_HX], 0.65)
                out[k] = p
            }
        }
        val lDentalKey = normalizeLookupKey("l̪")
        out[lDentalKey]?.let { cur ->
            val p = cur.copyOf()
            p[IDX_HX] = 0.45
            p[IDX_VS] = 0.50
            p[IDX_TCY] = -2.10
            out[lDentalKey] = p
        }

        // 6. Synthesize missing core IPA symbols directly from audited reference anchors
        // 6a. Alveolar trill `r` (and voiceless `r̥` / `r̊`) from alveolar tap `ɾ`
        val rKey = normalizeLookupKey("r")
        val tapKey = normalizeLookupKey("ɾ")
        if (rKey !in out && tapKey in out) {
            val pR = out.getValue(tapKey).copyOf()
            pR[IDX_TTY] = 0.48
            out[rKey] = pR
            out[normalizeLookupKey("r̥")] = pR.copyOf()
            out[normalizeLookupKey("r̊")] = pR.copyOf()
        }

        // 6b. Velarized alveolar lateral `ɫ` (dark L)
        val darkLKey = normalizeLookupKey("ɫ")
        val lKey = normalizeLookupKey("l")
        if (darkLKey !in out && lKey in out) {
            val pDl = out.getValue(lKey).copyOf()
            pDl[IDX_TCX] = -0.15
            pDl[IDX_TCY] = -1.15
            pDl[IDX_TBY] = -0.50
            pDl[IDX_TS3] = -0.80
            out[darkLKey] = pDl
        }

        // 6c. Apical vowels `ɿ`, `ʮ`, `ʅ`, `ʯ`
        val ap1Key = normalizeLookupKey("ɿ")
        val sKey = normalizeLookupKey("s")
        if (ap1Key !in out && sKey in out) {
            val pAp1 = out.getValue(sKey).copyOf()
            pAp1[IDX_JA] = -2.35
            pAp1[IDX_TCX] = 0.65
            pAp1[IDX_TCY] = -1.55
            pAp1[IDX_TTX] = 4.22
            pAp1[IDX_TTY] = -0.26
            pAp1[IDX_TS3] = 0.14
            out[ap1Key] = pAp1
            val pAp1r = pAp1.copyOf()
            pAp1r[IDX_LP] = 0.78
            pAp1r[IDX_LD] = 0.30
            out[normalizeLookupKey("ʮ")] = pAp1r
        }

        val ap2Key = normalizeLookupKey("ʅ")
        val shKey = normalizeLookupKey("ʂ")
        if (ap2Key !in out && shKey in out) {
            val pAp2 = out.getValue(shKey).copyOf()
            pAp2[IDX_JA] = -2.35
            pAp2[IDX_TCX] = 0.40
            pAp2[IDX_TCY] = -1.65
            pAp2[IDX_TTX] = 3.20
            pAp2[IDX_TTY] = 0.92
            pAp2[IDX_TBX] = 3.80
            pAp2[IDX_TBY] = -0.25
            pAp2[IDX_TS3] = 0.12
            out[ap2Key] = pAp2
            val pAp2r = pAp2.copyOf()
            pAp2r[IDX_LP] = 0.78
            pAp2r[IDX_LD] = 0.30
            out[normalizeLookupKey("ʯ")] = pAp2r
        }

        // 6d. Rhotic central vowels `ɚ`, `ɝ`
        for ((sym, baseV) in arrayOf("ɚ" to "ə", "ɝ" to "ɜ")) {
            val k = normalizeLookupKey(sym)
            val bk = normalizeLookupKey(baseV)
            if (k !in out && bk in out) {
                val pRh = out.getValue(bk).copyOf()
                pRh[IDX_TTX] = 3.35
                pRh[IDX_TTY] = 0.55
                pRh[IDX_TBX] = 3.45
                pRh[IDX_TBY] = -0.35
                pRh[IDX_LP] = max(pRh[IDX_LP], 0.22)
                out[k] = pRh
            }
        }

        // 6e. Alveolopalatal affricate stop bases `ȶ`, `ȡ` if absent
        val tpKey = normalizeLookupKey("ȶ")
        val tcKey = normalizeLookupKey("ȶɕ")
        if (tpKey !in out && tcKey in out) {
            val pTp = out.getValue(tcKey).copyOf()
            pTp[IDX_TBY] = 2.18
            pTp[IDX_TCY] = -0.35
            pTp[IDX_TS3] = 0.0
            out[tpKey] = pTp
        }
        val dpKey = normalizeLookupKey("ȡ")
        if (dpKey !in out && tpKey in out) {
            out[dpKey] = out.getValue(tpKey).copyOf()
        }

        // Clamp all entries strictly inside JD2 bounds
        for ((k, v) in out) {
            clamp19InPlace(v)
            out[k] = v
        }
        return out
    }

    private fun lookupRawCleaned(bank: Map<String, DoubleArray>, key: String): DoubleArray? {
        val k = normalizeLookupKey(key)
        if (k.isEmpty()) return null
        bank[k]?.let { return it.copyOf() }
        POSE_KEY_ALIASES[k]?.let { aliased ->
            bank[aliased]?.let { return it.copyOf() }
        }
        val noLen = k.replace("ː", "").replace("ˑ", "")
        bank[noLen]?.let { return it.copyOf() }
        POSE_KEY_ALIASES[noLen]?.let { aliasedNl ->
            bank[aliasedNl]?.let { return it.copyOf() }
        }
        return null
    }

    private fun applyDiacriticsToTract19(base19: DoubleArray, fullSymbol: String): DoubleArray {
        val phys33 = M33Contract.M33_NEUTRAL.copyOf()
        for (i in 0 until 14) phys33[i] = base19[i].toFloat()
        phys33[14] = base19[16].toFloat()
        phys33[15] = base19[17].toFloat()
        phys33[16] = base19[18].toFloat()
        phys33[17] = base19[14].toFloat()
        phys33[18] = base19[15].toFloat()
        val mod33 = IpaPhonetics32.applyDiacriticsToPhys33(phys33, fullSymbol)
        val out19 = base19.copyOf()
        for (i in 0 until 14) out19[i] = mod33[i].toDouble()
        out19[14] = mod33[17].toDouble()
        out19[15] = mod33[18].toDouble()
        out19[16] = mod33[14].toDouble()
        out19[17] = mod33[15].toDouble()
        out19[18] = mod33[16].toDouble()
        return clamp19InPlace(out19)
    }

    private fun relaxStopForRelease(
        pose19: DoubleArray,
        baseInfo: IpaPhonetics32.IpaClassInfo,
        isAspiration: Boolean,
    ): DoubleArray {
        val out = pose19.copyOf()
        val scale = if (isAspiration) 1.15 else 0.85
        when (baseInfo.primaryPlace) {
            "bilabial", "labiodental" -> {
                out[IDX_LD] = max(out[IDX_LD], 0.32 * scale)
            }
            "coronal", "retroflex" -> {
                out[IDX_TTY] -= 0.55 * scale
            }
            "alveolopalatal", "palatal" -> {
                out[IDX_TBY] -= 0.50 * scale
                out[IDX_TCY] -= 0.25 * scale
            }
            "velar", "uvular" -> {
                out[IDX_TCY] -= 0.45 * scale
                out[IDX_TBY] -= 0.25 * scale
            }
        }
        return clamp19InPlace(out)
    }

    /**
     * Return 19-dim Recasens (1997) visual DAC articulator weights in [0, 1].
     * Mirrors upstream `compute_visual_dac_mask_19`.
     */
    fun computeVisualDacMask19(
        symbol: String,
        role: String = "normal",
        isClosure: Boolean = false,
        isRelease: Boolean = false,
        isAspiration: Boolean = false,
        prevIsNasal: Boolean = false,
        nextIsNasal: Boolean = false,
        isSilent: Boolean = false,
    ): DoubleArray {
        val w = DoubleArray(19)
        if (isSilent) return w
        val sRaw = IpaPhonetics32.canonicalizeIpaLookup(symbol.trim())
        if (sRaw.isEmpty() || sRaw.lowercase() in SILENT_LABELS) return w

        // Fricativized vowels (e.g. iᶨ, uᵛ)
        val fv = IpaPhonetics32.parseFricativizedVowel(sRaw)
        if (fv != null) {
            val wV = computeVisualDacMask19(
                symbol = fv.vowelPart,
                role = role,
                isClosure = isClosure,
                isRelease = isRelease,
                isAspiration = isAspiration,
                prevIsNasal = prevIsNasal,
                nextIsNasal = nextIsNasal,
            )
            val wF = computeVisualDacMask19(
                symbol = fv.fricativePart,
                role = "normal",
                isClosure = false,
                isRelease = false,
                isAspiration = false,
            )
            return DoubleArray(19) { d -> max(wV[d], 0.88 * wF[d]).coerceIn(0.0, 1.0) }
        }

        // Double-articulated consonants (k͡p, ɡ͡b, ŋ͡m) & non-affricate tie-bars
        val baseRaw = normalizeLookupKey(IpaPhonetics32.stripIpaDiacritics(sRaw))
        DOUBLE_ARTIC_BASES[baseRaw]?.let { (l1, l2) ->
            val w1 = computeVisualDacMask19(l1, role, isClosure, isRelease, isAspiration)
            val w2 = computeVisualDacMask19(l2, role, isClosure, isRelease, isAspiration)
            return DoubleArray(19) { d -> max(w1[d], w2[d]).coerceIn(0.0, 1.0) }
        }
        if ((sRaw.contains('͡') || sRaw.contains('͜')) && baseRaw !in AFFRICATE_SPLIT) {
            val limbs = sRaw.replace('͜', '͡').split('͡').map { it.trim() }.filter { it.isNotEmpty() }
            if (limbs.size == 2) {
                val w1 = computeVisualDacMask19(limbs[0], role, isClosure, isRelease, isAspiration)
                val w2 = computeVisualDacMask19(limbs[1], role, isClosure, isRelease, isAspiration)
                return DoubleArray(19) { d -> max(w1[d], w2[d]).coerceIn(0.0, 1.0) }
            }
        }

        val (base, ignored) = IpaPhonetics32.validateIpaDiacriticsBase(sRaw)
        val baseNorm = normalizeLookupKey(base)
        val info = IpaPhonetics32.classifyIpaForDiacritics(base)
        val sNfd = IpaPhonetics32.canonicalizeIpaInput(IpaPhonetics32.canonicalizeAffricateIpa(sRaw))

        fun act(ch: Char): Boolean = sNfd.contains(ch) && ch !in ignored
        fun set(value: Double, vararg indices: Int) {
            for (idx in indices) {
                if (value > w[idx]) w[idx] = value
            }
        }

        val kind = info.kind
        val place = info.primaryPlace
        val manner = info.manner
        val isNasal = info.isNasal
        val isLateral = info.isLateral
        val isAffric = manner == "affricate" || baseNorm in AFFRICATE_SPLIT
        val isStop = manner == "plosive" || manner == "implosive" || isClosure
        val isFric = manner == "fricative" || manner == "lateral_fric"
        val isTap = manner == "tap_trill"
        val isSibilant = (baseNorm in SIBILANT_BASES) || (baseNorm in SIBILANT_AFFRICATES)

        if (kind == "vowel") {
            set(0.78, IDX_TCX, IDX_TCY)
            set(0.88, IDX_LP)
            set(0.72, IDX_LD)
            set(0.68, IDX_JA)
            set(0.30, IDX_HX, IDX_HY)
            set(0.28, IDX_TBX, IDX_TBY)
            if (baseNorm in setOf("ɿ", "ʅ", "ʮ", "ʯ", "ɚ", "ɝ")) {
                set(0.92, IDX_TTX, IDX_TTY, IDX_TBX, IDX_TBY)
                set(0.55, IDX_TS3)
            }
            when {
                act('\u0303') -> {
                    set(0.95, IDX_VO)
                    set(0.85, IDX_VS)
                }
                prevIsNasal && nextIsNasal -> set(0.12, IDX_VO)
                prevIsNasal || nextIsNasal -> set(0.40, IDX_VO)
                else -> set(0.88, IDX_VO)
            }
        } else if (baseNorm == "w" || baseNorm == "ɥ" || baseNorm == "ʍ") {
            set(0.92, IDX_LP)
            set(0.88, IDX_LD)
            set(0.85, IDX_TCX, IDX_TCY)
            if (baseNorm == "ɥ") set(0.82, IDX_TBX, IDX_TBY)
            set(0.45, IDX_JA)
            set(0.92, IDX_VO)
        } else if (baseNorm == "j" || baseNorm == "ɰ") {
            set(0.88, IDX_TCX, IDX_TCY)
            if (baseNorm == "j") set(0.92, IDX_TBX, IDX_TBY) else set(0.50, IDX_TBX, IDX_TBY)
            set(0.92, IDX_VO)
        } else {
            if (place == "glottal") {
                // [h, ɦ, ʔ]: oral tract completely free to bridge neighboring vowels
                if (!(prevIsNasal || nextIsNasal)) {
                    set(0.65, IDX_VO)
                }
                return w
            }

            set(if (isNasal || isStop || isFric || isAffric) 0.96 else 0.88, IDX_VO)
            if (isNasal) set(0.85, IDX_VS)

            when (place) {
                "bilabial" -> {
                    set(1.00, IDX_LD)
                    if (isFric || isTap) {
                        set(0.35, IDX_JA)
                        set(0.15, IDX_LP)
                    }
                }
                "labiodental" -> {
                    set(0.85, IDX_JX)
                    set(0.88, IDX_LP)
                    set(0.94, IDX_LD)
                    set(if (manner != "approximant") 0.45 else 0.25, IDX_JA)
                }
                "coronal" -> {
                    set(1.00, IDX_TTX, IDX_TTY)
                    set(if (isSibilant || isFric || isAffric) 0.78 else 0.58, IDX_TBX, IDX_TBY)
                    when {
                        isSibilant -> {
                            set(0.85, IDX_JA)
                            set(0.92, IDX_TS3)
                            set(0.65, IDX_TS2)
                            if (baseNorm in setOf("ʃ", "ʒ", "tʃ", "dʒ") && !act('\u033a')) {
                                set(0.48, IDX_LP)
                                set(0.40, IDX_TCX)
                                set(0.50, IDX_TCY)
                            }
                        }
                        isFric -> {
                            set(0.48, IDX_JA)
                            set(0.55, IDX_TS3)
                        }
                        isStop || isNasal || isTap -> {
                            set(0.20, IDX_JA)
                        }
                    }
                }
                "retroflex" -> {
                    set(1.00, IDX_TTX, IDX_TTY)
                    set(0.95, IDX_TBX)
                    set(0.85, IDX_TBY)
                    set(0.30, IDX_TCX)
                    set(0.35, IDX_TCY)
                    if (isSibilant || isFric || isAffric) {
                        set(0.82, IDX_JA)
                        set(0.88, IDX_TS3)
                    } else {
                        set(0.30, IDX_JA)
                    }
                }
                "alveolopalatal" -> {
                    set(1.00, IDX_TBX, IDX_TBY)
                    set(0.88, IDX_TCX)
                    set(0.95, IDX_TCY)
                    set(0.82, IDX_TTX, IDX_TTY)
                    if (isSibilant || isFric || isAffric) {
                        set(0.82, IDX_JA)
                        set(0.82, IDX_TS2)
                        set(0.88, IDX_TS3)
                    }
                }
                "palatal" -> {
                    set(0.92, IDX_TCX)
                    set(1.00, IDX_TCY)
                    set(0.96, IDX_TBX, IDX_TBY)
                    set(0.65, IDX_TS1, IDX_TS2)
                    if (isFric || isAffric) {
                        set(0.62, IDX_JA)
                        set(0.25, IDX_TTY)
                    }
                }
                "velar" -> {
                    set(0.88, IDX_TCX)
                    set(1.00, IDX_TCY)
                    set(0.72, IDX_VS)
                    set(0.82, IDX_TBX)
                    set(0.72, IDX_TBY)
                    set(0.58, IDX_TTX, IDX_TTY)
                    set(0.45, IDX_TS1)
                }
                "uvular" -> {
                    set(0.95, IDX_TCX)
                    set(1.00, IDX_TCY)
                    set(0.95, IDX_VS)
                    set(0.45, IDX_HX)
                    set(0.40, IDX_HY)
                    set(0.50, IDX_TBX, IDX_TBY)
                }
                "pharyngeal" -> {
                    set(0.92, IDX_HX)
                    set(0.88, IDX_HY)
                    set(0.92, IDX_TCX)
                    set(0.88, IDX_TCY)
                    set(0.45, IDX_TBX, IDX_TBY)
                    set(0.35, IDX_JA)
                }
            }

            if (isLateral) {
                set(0.95, IDX_TS3)
                set(0.72, IDX_TS2)
                if (baseNorm == "ɫ") {
                    set(0.80, IDX_TCX, IDX_TCY)
                    set(0.55, IDX_TBY)
                }
            }

            // Phase modulation for plain stops & affricates
            if (isAffric && isClosure && !isRelease) {
                if (isSibilant) set(0.75, IDX_JA)
            } else if (!isAffric && isAspiration && !isClosure) {
                for (d in 0 until 19) w[d] *= 0.20
                w[IDX_VO] = 0.90
            } else if (!isAffric && isRelease && !isClosure) {
                for (d in 0 until 19) w[d] *= 0.45
                w[IDX_VO] = 0.92
            }

            if (role == "nasal_release") {
                set(0.98, IDX_VO)
                set(0.88, IDX_VS)
            } else if (role == "lateral_release") {
                set(0.95, IDX_TS3)
                set(0.85, IDX_TS2)
            }
        }

        // Secondary diacritics (orthogonal Recasens DAC pinning)
        if (act('ʷ') || act('ꟹ') || act('ᵝ') || act('\u0339') || act('\u031c')) {
            set(0.94, IDX_LP)
            if (kind == "vowel" || (place != "bilabial" && place != "labiodental")) {
                set(0.86, IDX_LD)
            }
        }
        if (act('ʲ') || act('ᶨ') || act('ᶤ')) {
            set(0.85, IDX_TCX, IDX_TCY, IDX_TBX, IDX_TBY)
        }
        if (act('ˠ') || act('\u0334') || act('ᵚ')) {
            set(0.85, IDX_TCX, IDX_TCY)
            if (act('\u0334')) set(0.65, IDX_HX)
        }
        if (act('ˤ') || act('ˁ') || act('ʶ') || act('\u0318') || act('\u0319')) {
            set(0.85, IDX_HX, IDX_HY)
            if (place != "velar" && place != "palatal") {
                set(0.82, IDX_TCX, IDX_TCY)
            }
        }
        if (act('\u0303') || (act('ⁿ') && !isClosure)) {
            set(0.95, IDX_VO)
            set(0.85, IDX_VS)
        }
        if (act('ˡ') && !isClosure) {
            set(0.95, IDX_TS3)
            set(0.82, IDX_TS2)
        }
        if (act('\u032a') || act('\u033a') || act('\u033b') || act('˞')) {
            if (place == "coronal" || place == "retroflex" || kind == "vowel") {
                set(0.92, IDX_TTX, IDX_TTY, IDX_TBX, IDX_TBY)
            } else if (place == "bilabial" && act('\u032a')) {
                set(0.88, IDX_JX, IDX_LP, IDX_LD)
            }
        }

        // Never pin auto-root TRX/TRY in visual retargeting
        w[IDX_TRX] = 0.0
        w[IDX_TRY] = 0.0
        for (d in 0 until 19) w[d] = w[d].coerceIn(0.0, 1.0)
        return w
    }

    /**
     * Resolve the cleaned 19-dim JD2 anatomical visual target for any IPA symbol.
     * Mirrors upstream `resolve_visual_anatomical_pose_19`.
     */
    fun resolveVisualAnatomicalPose19(
        symbol: String,
        bank: Map<String, DoubleArray>,
        role: String = "normal",
        isClosure: Boolean = false,
        isRelease: Boolean = false,
        isAspiration: Boolean = false,
    ): DoubleArray? {
        if (bank.isEmpty()) return null
        val sRaw = IpaPhonetics32.canonicalizeIpaLookup(symbol.trim())
        if (sRaw.isEmpty() || sRaw.lowercase() in SILENT_LABELS) return null

        // 1. Fricativized vowels (e.g. iᶨ, uᵛ)
        val fv = IpaPhonetics32.parseFricativizedVowel(sRaw)
        if (fv != null) {
            val pv = resolveVisualAnatomicalPose19(fv.vowelPart, bank)
            val pf = resolveVisualAnatomicalPose19(fv.fricativePart, bank)
            if (pv != null && pf != null) {
                val wf = computeVisualDacMask19(fv.fricativePart)
                val fw = fv.fricWeight.toDouble()
                val out = DoubleArray(19) { d ->
                    val alpha = if (wf[d] >= 0.70) min(0.85, fw + 0.15) else fw * 0.55
                    (1.0 - alpha) * pv[d] + alpha * pf[d]
                }
                return clamp19InPlace(out)
            }
            return pv ?: pf
        }

        val (base, _) = IpaPhonetics32.validateIpaDiacriticsBase(sRaw)
        val sClean = normalizeLookupKey(sRaw)
        val baseClean = normalizeLookupKey(base)

        // 2. Double-articulated consonants (k͡p, ɡ͡b, ŋ͡m)
        DOUBLE_ARTIC_BASES[baseClean]?.let { (l1, l2) ->
            val p1 = resolveVisualAnatomicalPose19(l1, bank, role, isClosure, isRelease, isAspiration)
            val p2 = resolveVisualAnatomicalPose19(l2, bank, role, isClosure, isRelease, isAspiration)
            if (p1 != null && p2 != null) {
                val w1 = computeVisualDacMask19(l1, role, isClosure, isRelease, isAspiration)
                val w2 = computeVisualDacMask19(l2, role, isClosure, isRelease, isAspiration)
                var merged = DoubleArray(19) { d ->
                    val denom = w1[d] + w2[d]
                    if (denom > 1e-4) (w1[d] * p1[d] + w2[d] * p2[d]) / denom else 0.5 * (p1[d] + p2[d])
                }
                if (sClean != baseClean) {
                    merged = applyDiacriticsToTract19(merged, sRaw)
                }
                return clamp19InPlace(merged)
            }
        }

        // 3. Affricate explicit two-phase split
        AFFRICATE_SPLIT[baseClean]?.let { (stopSym, fricSym) ->
            if (isClosure && !isRelease) {
                val pStop = lookupRawCleaned(bank, stopSym)
                val pFric = lookupRawCleaned(bank, fricSym)
                if (pStop != null) {
                    var pose = pStop.copyOf()
                    if (baseClean in SIBILANT_AFFRICATES && pFric != null) {
                        pose[IDX_JA] = pFric[IDX_JA] - 0.25
                    }
                    if (sClean != baseClean) {
                        pose = applyDiacriticsToTract19(pose, sRaw)
                    }
                    return clamp19InPlace(pose)
                }
            } else {
                val pFric = lookupRawCleaned(bank, fricSym)
                if (pFric != null) {
                    var pose = pFric.copyOf()
                    if (sClean != baseClean) {
                        pose = applyDiacriticsToTract19(pose, sRaw)
                    }
                    if (isAspiration) {
                        val infoF = IpaPhonetics32.classifyIpaForDiacritics(fricSym)
                        pose = relaxStopForRelease(pose, infoF, isAspiration = true)
                    }
                    return clamp19InPlace(pose)
                }
            }
        }

        // 4. Exact cleaned bank hit or base + compositional diacritics
        var pose = lookupRawCleaned(bank, sClean)
        if (pose == null) {
            val basePose = lookupRawCleaned(bank, baseClean) ?: return null
            pose = if (sClean != baseClean) applyDiacriticsToTract19(basePose, sRaw) else basePose
        }

        val info = IpaPhonetics32.classifyIpaForDiacritics(base)
        when {
            role == "nasal_release" -> {
                pose[IDX_VO] = max(pose[IDX_VO], 0.65)
                pose[IDX_VS] = max(pose[IDX_VS], 0.85)
            }
            role == "lateral_release" -> {
                pose[IDX_TS3] = min(pose[IDX_TS3], -0.80)
                pose[IDX_TS2] = min(pose[IDX_TS2], 0.05)
            }
            (isRelease || isAspiration) && !isClosure && info.isStop -> {
                pose = relaxStopForRelease(pose, info, isAspiration = isAspiration)
            }
        }
        return clamp19InPlace(pose)
    }

    private fun getQta2ZohCoeffs(dt: Double, tau: Double): Qta2ZohCoeffs {
        val dtKey = round(dt * 1e7).toLong()
        val tauKey = round(tau * 1e7).toLong()
        val key = dtKey to tauKey
        qta2ZohCache[key]?.let { return it }

        val tauSafe = max(1e-4, tau)
        val beta = dt / tauSafe
        val e = exp(-beta)
        val a1 = -2.0 * e
        val a2 = e * e
        var b1 = 1.0 - (1.0 + beta) * e
        var b2 = e * (e - 1.0 + beta)
        val dc = (b1 + b2) / (1.0 + a1 + a2)
        if (dc > 0.0) {
            b1 /= dc
            b2 /= dc
        }
        val b0 = 0.0
        // Exact DF2T steady-state initial condition (matches scipy.signal.lfilter_zi for unit DC gain):
        // y = b0*x + z1 => z1 = 1 - b0; z2 = b2*x - a2*y = b2 - a2
        val coeffs = Qta2ZohCoeffs(
            b0 = b0,
            b1 = b1,
            b2 = b2,
            a1 = a1,
            a2 = a2,
            zi0 = 1.0 - b0,
            zi1 = b2 - a2,
        )
        qta2ZohCache[key] = coeffs
        return coeffs
    }

    internal fun qta2_1d(col: DoubleArray, dt: Double, tau: Double): DoubleArray {
        val n = col.size
        if (n <= 1 || tau <= 1e-4) return col.copyOf()
        val c = getQta2ZohCoeffs(dt, tau)
        val y = DoubleArray(n)
        var z1 = c.zi0 * col[0]
        var z2 = c.zi1 * col[0]
        val b0 = c.b0
        val b1 = c.b1
        val b2 = c.b2
        val a1 = c.a1
        val a2 = c.a2
        for (i in 0 until n) {
            val xi = col[i]
            val yi = b0 * xi + z1
            z1 = b1 * xi - a1 * yi + z2
            z2 = b2 * xi - a2 * yi
            y[i] = yi
        }
        return y
    }

    internal fun asym2Plus2CritDamped1d(
        col: DoubleArray,
        dt: Double,
        tauAnt: Double,
        tauCar: Double,
    ): DoubleArray {
        val n = col.size
        if (n <= 2) return col.copyOf()
        val pad = min(n - 1, max(8, round(4.0 * max(tauAnt, tauCar) / dt).toInt()))
        val m = n + 2 * pad
        var xp = DoubleArray(m) { idx ->
            when {
                idx < pad -> col[0]
                idx >= pad + n -> col[n - 1]
                else -> col[idx - pad]
            }
        }
        // Anti-causal pass (anticipatory)
        if (tauAnt > 1e-4) {
            val rev = DoubleArray(m) { i -> xp[m - 1 - i] }
            val filt = qta2_1d(rev, dt, tauAnt)
            xp = DoubleArray(m) { i -> filt[m - 1 - i] }
        }
        // Causal pass (carryover)
        if (tauCar > 1e-4) {
            xp = qta2_1d(xp, dt, tauCar)
        }
        return xp.copyOfRange(pad, pad + n)
    }

    internal fun quinticSmoothstep(u: Double): Double {
        val uc = u.coerceIn(0.0, 1.0)
        return uc * uc * uc * (uc * (6.0 * uc - 15.0) + 10.0)
    }

    internal fun varStiffnessQta3Ode1d(
        target: DoubleArray,
        tauSeries: DoubleArray,
        dt: Double,
    ): DoubleArray {
        val n = target.size
        if (n <= 2) return target.copyOf()
        val tau = DoubleArray(n) { i -> max(1e-3, tauSeries[i]) }

        // Exact sub-frame lookahead at 50% step-midpoint lag (2.674 * tau(t))
        val uLead = DoubleArray(n) { i ->
            val lead = (i.toDouble() + (2.674 * tau[i]) / dt).coerceIn(0.0, (n - 1).toDouble())
            val lo = lead.toInt().coerceIn(0, n - 1)
            val hi = min(n - 1, lo + 1)
            val frac = lead - lo.toDouble()
            target[lo] + frac * (target[hi] - target[lo])
        }

        // RK4 integration with 2 substeps (2.5 ms) for stability down to tau=5 ms
        val subN = 2
        val h = dt / subN.toDouble()
        var y = uLead[0]
        var v = 0.0
        var a = 0.0
        val out = DoubleArray(n)
        out[0] = y
        for (i in 0 until n - 1) {
            val u0 = uLead[i]
            val u1 = uLead[i + 1]
            val t0 = tau[i]
            val t1 = tau[i + 1]
            for (s in 0 until subN) {
                val f0 = s.toDouble() / subN.toDouble()
                val f5 = (s + 0.5) / subN.toDouble()
                val f1 = (s + 1.0) / subN.toDouble()
                val ua = u0 + (u1 - u0) * f0
                val um = u0 + (u1 - u0) * f5
                val ub = u0 + (u1 - u0) * f1
                val la = 1.0 / (t0 + (t1 - t0) * f0)
                val lm = 1.0 / (t0 + (t1 - t0) * f5)
                val lb = 1.0 / (t0 + (t1 - t0) * f1)

                val k1y = v
                val k1v = a
                val k1a = -(la * la * la) * (y - ua) - 3.0 * (la * la) * v - 3.0 * la * a

                val y2 = y + 0.5 * h * k1y
                val v2 = v + 0.5 * h * k1v
                val a2 = a + 0.5 * h * k1a
                val k2y = v2
                val k2v = a2
                val k2a = -(lm * lm * lm) * (y2 - um) - 3.0 * (lm * lm) * v2 - 3.0 * lm * a2

                val y3 = y + 0.5 * h * k2y
                val v3 = v + 0.5 * h * k2v
                val a3 = a + 0.5 * h * k2a
                val k3y = v3
                val k3v = a3
                val k3a = -(lm * lm * lm) * (y3 - um) - 3.0 * (lm * lm) * v3 - 3.0 * lm * a3

                val y4 = y + h * k3y
                val v4 = v + h * k3v
                val a4 = a + h * k3a
                val k4y = v4
                val k4v = a4
                val k4a = -(lb * lb * lb) * (y4 - ub) - 3.0 * (lb * lb) * v4 - 3.0 * lb * a4

                y += (h / 6.0) * (k1y + 2.0 * k2y + 2.0 * k3y + k4y)
                v += (h / 6.0) * (k1v + 2.0 * k2v + 2.0 * k3v + k4v)
                a += (h / 6.0) * (k1a + 2.0 * k2a + 2.0 * k3a + k4a)
            }
            out[i + 1] = y
        }
        return out
    }

    private fun softWallClipVal(x: Double, dim: Int, marginFrac: Double = 0.035): Double {
        val lo = TRACT19_JD2_MIN[dim]
        val hi = TRACT19_JD2_MAX[dim]
        val w = max(1e-6, marginFrac * T19_SPAN[dim])
        val hiKnee = hi - w
        val loKnee = lo + w
        val out = when {
            x > hiKnee -> hiKnee + w * tanh((x - hiKnee) / w)
            x < loKnee -> loKnee - w * tanh((loKnee - x) / w)
            else -> x
        }
        return out.coerceIn(lo, hi)
    }

    private fun softWallClip19(arr19: Array<DoubleArray>, marginFrac: Double = 0.035): Array<DoubleArray> =
        Array(arr19.size) { i ->
            val src = arr19[i]
            DoubleArray(19) { d -> softWallClipVal(src[d], d, marginFrac) }
        }

    private fun convolveEdgeValid(signal: DoubleArray, kernel: DoubleArray): DoubleArray {
        val n = signal.size
        val kLen = kernel.size
        val half = kLen / 2
        val out = DoubleArray(n)
        for (i in 0 until n) {
            var acc = 0.0
            for (k in 0 until kLen) {
                val srcIdx = (i + half - k).coerceIn(0, n - 1)
                acc += signal[srcIdx] * kernel[k]
            }
            out[i] = acc
        }
        return out
    }

    private fun applyAccelGuard1d(
        col: DoubleArray,
        dt: Double,
        aMax: Double,
        protectMask: BooleanArray?,
    ): DoubleArray {
        var x = col.copyOf()
        val n = x.size
        if (n < 5 || aMax <= 0.0) return x
        val invDt2 = 1.0 / (dt * dt)
        val dilateKern = doubleArrayOf(0.1, 0.2, 0.35, 0.5, 0.7, 0.5, 0.35, 0.2, 0.1)
        for (iter in 0 until 2) {
            var peak = 0.0
            var anyOver = false
            val mRaw = DoubleArray(n)
            for (i in 1 until n - 1) {
                if (protectMask != null && protectMask[i]) continue
                val acc = abs(x[i - 1] - 2.0 * x[i] + x[i + 1]) * invDt2
                if (acc > peak) peak = acc
                if (acc > aMax) {
                    anyOver = true
                    mRaw[i] = 1.0
                }
            }
            if (peak <= aMax * 1.15 || !anyOver) break
            val m = convolveEdgeValid(mRaw, dilateKern)
            for (i in 0 until n) {
                m[i] = if (protectMask != null && protectMask[i]) 0.0 else m[i].coerceIn(0.0, 1.0)
            }
            val scale = min(2.2, sqrt(peak / aMax))
            val tauFix = 0.008 * scale
            val sm = asym2Plus2CritDamped1d(x, dt, tauFix, tauFix)
            val next = DoubleArray(n) { i -> (1.0 - m[i]) * x[i] + m[i] * sm[i] }
            x = next
        }
        return x
    }

    private fun applyC2VisualTrill200Hz(
        tract19_200: Array<DoubleArray>,
        trillSpans: List<TrillSpanInput>,
        hz: Double = 200.0,
    ): Array<DoubleArray> {
        val n = tract19_200.size
        if (trillSpans.isEmpty() || n < 4) return tract19_200
        val out = Array(n) { i -> tract19_200[i].copyOf() }
        val rampSec = 0.018
        for (sp in trillSpans) {
            val place = TrillModulator.resolveTrillPlace(sp.rawIpaOrPlace) ?: continue
            val startS = sp.startSec
            val endS = sp.endSec
            if (endS <= startS) continue
            val dur = endS - startS
            val effRamp = min(rampSec, 0.45 * dur)
            val rampSafe = max(1e-4, effRamp)
            var countInSpan = 0
            for (i in 0 until n) {
                val t = (i + 0.5) / hz
                if (t >= startS && t < endS) countInSpan++
            }
            if (countInSpan < 2) continue
            for (i in 0 until n) {
                val t = (i + 0.5) / hz
                if (t < startS || t >= endS) continue
                val local = t - startS
                val rem = endS - t
                val env = quinticSmoothstep(local / rampSafe) * quinticSmoothstep(rem / rampSafe)
                val osc = 0.5 * (1.0 - cos(2.0 * PI * TrillModulator.TRILL_RATE_HZ * local))
                val mod = env * osc
                val row = out[i]
                when (place) {
                    "bilabial" -> row[IDX_LD] -= 0.45 * mod
                    "uvular" -> {
                        row[IDX_VS] += 0.20 * mod
                        row[IDX_TCY] += 0.16 * mod
                    }
                    else -> {
                        row[IDX_TTY] += 0.34 * mod
                        row[IDX_TBY] -= 0.10 * mod
                    }
                }
            }
        }
        return softWallClip19(out)
    }

    internal fun raisedCosineBellDouble(length: Int, targetU: Double): DoubleArray {
        if (length <= 0) return DoubleArray(0)
        if (length == 1) return doubleArrayOf(1.0)
        if (length == 2) {
            val u0 = targetU.coerceIn(0.0, 1.0)
            val w0 = 1.0 - 0.5 * u0
            val w1 = 0.5 + 0.5 * u0
            val mx = max(w0, w1).coerceAtLeast(1e-8)
            return doubleArrayOf(w0 / mx, w1 / mx)
        }
        val eps = 0.5 / (length - 1).toDouble()
        val u0 = targetU.coerceIn(eps, 1.0 - eps)
        val w = DoubleArray(length) { idx ->
            val u = idx.toDouble() / (length - 1).toDouble()
            if (u <= u0) {
                0.5 * (1.0 - cos(PI * (u / u0)))
            } else {
                0.5 * (1.0 - cos(PI * ((1.0 - u) / (1.0 - u0))))
            }
        }
        w[0] = 0.0
        w[length - 1] = 0.0
        when {
            targetU <= 1e-6 -> w[0] = 1.0
            targetU >= 1.0 - 1e-6 -> w[length - 1] = 1.0
            else -> {
                val peakIdx = round(u0 * (length - 1)).toInt().coerceIn(1, length - 2)
                val peakVal = w[peakIdx]
                if (peakVal > 1e-8) {
                    for (i in w.indices) w[i] = min(1.0, w[i] / peakVal)
                }
                w[peakIdx] = 1.0
            }
        }
        return w
    }

    /**
     * Steer a 200 Hz 19-dim visual vocal-tract trajectory toward cleaned anatomical IPA targets.
     * Mirrors upstream `retarget_visual_tract_200hz`.
     */
    fun retargetVisualTract200Hz(
        baseTract19_200: Array<DoubleArray>,
        spans: List<AnnotationSpanInput>,
        poseBank: Map<String, DoubleArray>,
        freeMask19_200: Array<DoubleArray>? = null,
        allowSpanFlags: BooleanArray? = null,
        bellOverlays: List<VisualBellOverlay>? = null,
        voqsHyDelta200: DoubleArray? = null,
        trillSpans: List<TrillSpanInput>? = null,
        stepHz: Int = 200,
    ): VisualRetargetResult {
        val n = baseTract19_200.size
        if (n == 0 || spans.isEmpty() || poseBank.isEmpty()) {
            return VisualRetargetResult(Array(n) { baseTract19_200[it].copyOf() }, applied = false)
        }

        val dt = 1.0 / stepHz.toDouble()

        fun isSpanNasal(idxS: Int): Boolean {
            if (idxS < 0 || idxS >= spans.size) return false
            val spS = spans[idxS]
            val phS = spS.phase
            val symS = spS.ipa.trim()
            if (phS == "silence" || symS.lowercase() in SILENT_LABELS) return false
            if (phS == "nasal_release") return true
            val sNfd = Normalizer.normalize(symS, Normalizer.Form.NFD)
            if (sNfd.contains('\u0303')) return true
            val (featS, okS) = IpaPhonetics32.ipaToPhonFeatures32Checked(IpaPhonetics32.canonicalizeIpaLookup(symS))
            return okS && featS[2] >= 0.5f && featS[13] >= 0.5f
        }

        val uNum = Array(n) { DoubleArray(19) }
        val uDen = Array(n) { DoubleArray(19) }
        val closureBallisticMask = Array(n) { DoubleArray(19) }
        var anyTarget = false

        for (idxS in spans.indices) {
            if (allowSpanFlags != null && (idxS >= allowSpanFlags.size || !allowSpanFlags[idxS])) continue
            val sp = spans[idxS]
            val a = sp.startFrame.coerceIn(0, n)
            val b = sp.endFrame.coerceIn(a, n)
            if (b <= a) continue
            val role = sp.phase
            val sym = sp.ipa.trim()
            val isSil = role == "silence" || sym.lowercase() in SILENT_LABELS
            if (isSil) continue

            val isClosure = role == "closure" || role == "nasal_release" || role == "lateral_release"
            val isRelease = role == "release" || role == "aspiration" || role == "nasal_release" || role == "lateral_release"
            val isAspiration = (role == "aspiration") || (role == "release" && sym.contains('ʰ'))

            val target19 = resolveVisualAnatomicalPose19(
                symbol = sym,
                bank = poseBank,
                role = role,
                isClosure = isClosure,
                isRelease = isRelease,
                isAspiration = isAspiration,
            ) ?: continue

            val prevNas = isSpanNasal(idxS - 1)
            val nextNas = isSpanNasal(idxS + 1)
            val w19 = computeVisualDacMask19(
                symbol = sym,
                role = role,
                isClosure = isClosure,
                isRelease = isRelease,
                isAspiration = isAspiration,
                prevIsNasal = prevNas,
                nextIsNasal = nextNas,
                isSilent = false,
            )
            var maxW = 0.0
            for (d in 0 until 19) if (w19[d] > maxW) maxW = w19[d]
            if (maxW <= 1e-5) continue

            val spanLen = b - a
            val durSec = spanLen.toDouble() * dt

            // Core-weighted mean (sin^2 window)
            val phi = DoubleArray(spanLen)
            var phiSum = 0.0
            if (spanLen == 1) {
                phi[0] = 1.0
                phiSum = 1.0
            } else {
                for (k in 0 until spanLen) {
                    val uLoc = (k + 0.5) / spanLen.toDouble()
                    val s = sin(PI * uLoc)
                    val p = s * s
                    phi[k] = p
                    phiSum += p
                }
                if (phiSum <= 1e-8) {
                    phiSum = spanLen.toDouble()
                    for (k in 0 until spanLen) phi[k] = 1.0
                }
            }
            val coreMean = DoubleArray(19)
            val invPhiSum = 1.0 / max(1e-8, phiSum)
            for (k in 0 until spanLen) {
                val pk = phi[k] * invPhiSum
                val row = baseTract19_200[a + k]
                for (d in 0 until 19) coreMean[d] += pk * row[d]
            }

            // Raw error + C² physiological deadzone
            val errDz = DoubleArray(19) { d ->
                val e = target19[d] - coreMean[d]
                val dz = DEADZONE_19[d]
                e * (e * e) / (e * e + dz * dz)
            }

            // Manner-dependent variance damping rho
            val baseClean = normalizeLookupKey(IpaPhonetics32.stripIpaDiacritics(IpaPhonetics32.canonicalizeIpaLookup(sym)))
            val info = IpaPhonetics32.classifyIpaForDiacritics(baseClean)
            val manner = info.manner
            val kind = info.kind

            val isBallisticContact = isClosure || manner == "plosive" || manner == "implosive" || manner == "nasal" || manner == "tap_trill"
            val isFricManner = manner == "fricative" || manner == "lateral_fric" || (manner == "affricate" && isRelease)

            val rho = DoubleArray(19) { d ->
                when {
                    isBallisticContact && w19[d] >= 0.80 -> 0.72
                    isFricManner && w19[d] >= 0.80 -> 0.30
                    else -> 0.0
                }
            }

            // Lindblom (1963) duration-adaptive undershoot scaling S_d(L_k)
            val sScale = DoubleArray(19) { d ->
                var s = 1.0 - exp(-(durSec / TAU_REACH_19[d]).pow(1.3))
                if (isBallisticContact && w19[d] >= 0.85) {
                    val contactS = min(1.0, 0.86 + 0.14 * (durSec / 0.030))
                    s = max(s, contactS)
                } else if (isFricManner && w19[d] >= 0.80) {
                    val fricS = min(1.0, 0.72 + 0.28 * (durSec / 0.045))
                    s = max(s, fricS)
                }
                s
            }

            val baseEffW = DoubleArray(19) { d -> w19[d] * sScale[d] }
            val softenVowelVo = kind == "vowel" && (prevNas != nextNas) && !Normalizer.normalize(sym, Normalizer.Form.NFD).contains('\u0303')

            for (k in 0 until spanLen) {
                val frameIdx = a + k
                val baseRow = baseTract19_200[frameIdx]
                val numRow = uNum[frameIdx]
                val denRow = uDen[frameIdx]
                val voWeight = if (softenVowelVo) {
                    val uT = (k + 0.5) / spanLen.toDouble()
                    val voEnv = if (nextNas) {
                        if (uT <= 0.55) 0.78 else 0.78 - 0.66 * quinticSmoothstep((uT - 0.55) / 0.45)
                    } else {
                        if (uT >= 0.35) 0.78 else 0.14 + 0.64 * quinticSmoothstep(uT / 0.35)
                    }
                    voEnv * sScale[IDX_VO]
                } else {
                    baseEffW[IDX_VO]
                }
                for (d in 0 until 19) {
                    val ew = if (d == IDX_VO) voWeight else baseEffW[d]
                    if (ew <= 0.0) continue
                    val rVal = errDz[d] - rho[d] * (baseRow[d] - coreMean[d])
                    numRow[d] += ew * rVal
                    denRow[d] += ew
                }
            }

            // Ballistic closure primary articulators + fast oral obstruent velic seal
            if (isClosure && !isRelease) {
                for (d in 0 until 19) {
                    if (w19[d] >= 0.85) {
                        for (i in a until b) closureBallisticMask[i][d] = 1.0
                    }
                }
            } else if ((isFricManner || manner == "plosive" || manner == "affricate") && manner != "nasal" && w19[IDX_VO] >= 0.90) {
                for (i in a until b) {
                    closureBallisticMask[i][IDX_VO] = 1.0
                    if (w19[IDX_JA] >= 0.80) closureBallisticMask[i][IDX_JA] = 1.0
                }
            }
            anyTarget = true
        }

        if (!anyTarget) {
            var outUnchanged = Array(n) { baseTract19_200[it].copyOf() }
            if (voqsHyDelta200 != null && voqsHyDelta200.size == n) {
                for (i in 0 until n) {
                    outUnchanged[i][IDX_HY] = (outUnchanged[i][IDX_HY] + voqsHyDelta200[i])
                        .coerceIn(TRACT19_JD2_MIN[IDX_HY], TRACT19_JD2_MAX[IDX_HY])
                }
            }
            if (!trillSpans.isNullOrEmpty()) {
                outUnchanged = applyC2VisualTrill200Hz(outUnchanged, trillSpans, stepHz.toDouble())
            }
            return VisualRetargetResult(outUnchanged, applied = false)
        }

        val uDrive = Array(n) { i ->
            DoubleArray(19) { d -> uNum[i][d] / max(1.0, uDen[i][d]) }
        }

        // Zero-overshoot C² smoothing per organ channel
        val deltaSmooth = Array(n) { DoubleArray(19) }
        val rawStiffVals = doubleArrayOf(0.2, 0.5, 0.8, 1.0, 0.8, 0.5, 0.2)
        val stiffKern = DoubleArray(rawStiffVals.size) { quinticSmoothstep(rawStiffVals[it]) }
        val stiffSum = stiffKern.sum()
        for (i in stiffKern.indices) stiffKern[i] /= stiffSum

        for (d in TRACT17_TO_19) {
            val colU = DoubleArray(n) { i -> uDrive[i][d] }
            var maxAbs = 0.0
            for (v in colU) {
                val av = abs(v)
                if (av > maxAbs) maxAbs = av
            }
            if (maxAbs <= 1e-6) continue

            var hasClosure = false
            for (i in 0 until n) {
                if (closureBallisticMask[i][d] > 0.5) {
                    hasClosure = true
                    break
                }
            }
            val smCol = if (hasClosure) {
                val clRaw = DoubleArray(n) { i -> closureBallisticMask[i][d] }
                val clConv = convolveEdgeValid(clRaw, stiffKern)
                val tauBase = 0.5 * (TAU_ANT_19[d] + TAU_CAR_19[d])
                val tauCl = TAU_CLOSURE_19[d]
                val tauT = DoubleArray(n) { i ->
                    val clSm = max(clRaw[i], clConv[i]).coerceIn(0.0, 1.0)
                    (1.0 - clSm) * tauBase + clSm * tauCl
                }
                varStiffnessQta3Ode1d(colU, tauT, dt)
            } else {
                asym2Plus2CritDamped1d(colU, dt, TAU_ANT_19[d], TAU_CAR_19[d])
            }
            for (i in 0 until n) deltaSmooth[i][d] = smCol[i]
        }

        // Gate delta cleanly against user locks / custom poses / reference frames
        val gate = if (freeMask19_200 != null && freeMask19_200.size == n) {
            Array(n) { i -> DoubleArray(19) { d -> freeMask19_200[i][d].coerceIn(0.0, 1.0) } }
        } else {
            Array(n) { DoubleArray(19) { 1.0 } }
        }
        for (i in 0 until n) {
            gate[i][IDX_TRX] = 0.0
            gate[i][IDX_TRY] = 0.0
        }

        // Yield specifically on bell_overlays `target_params` columns so absolute user targets stay WYSIWYG
        val bellProtectMask = Array(n) { BooleanArray(19) }
        if (!bellOverlays.isNullOrEmpty()) {
            for (ov in bellOverlays) {
                val aC = ov.startFrame.coerceIn(0, n)
                val bC = ov.endFrame.coerceIn(aC, n)
                if (bC <= aC) continue
                val bell = raisedCosineBellDouble(bC - aC, ov.targetU)
                for (mCol in ov.m27Target.keys) {
                    if (mCol in 0 until 17) {
                        val t19Col = TRACT17_TO_19[mCol]
                        for (k in 0 until (bC - aC)) {
                            gate[aC + k][t19Col] *= (1.0 - bell[k])
                            bellProtectMask[aC + k][t19Col] = true
                        }
                    }
                }
                for (mCol in ov.m27Delta.keys) {
                    if (mCol in 0 until 17) {
                        val t19Col = TRACT17_TO_19[mCol]
                        for (k in 0 until (bC - aC)) {
                            bellProtectMask[aC + k][t19Col] = true
                        }
                    }
                }
            }
        }

        var visual = Array(n) { i ->
            DoubleArray(19) { d -> baseTract19_200[i][d] + gate[i][d] * deltaSmooth[i][d] }
        }

        // Re-apply bell_overlays sequentially onto calibrated visual track so overlapping m27_target edits override cleanly
        if (!bellOverlays.isNullOrEmpty()) {
            for (ov in bellOverlays) {
                val aC = ov.startFrame.coerceIn(0, n)
                val bC = ov.endFrame.coerceIn(aC, n)
                if (bC <= aC) continue
                val bell = raisedCosineBellDouble(bC - aC, ov.targetU)
                var peakRel = 0
                for (k in 1 until bell.size) if (bell[k] > bell[peakRel]) peakRel = k
                val peakAbs = aC + peakRel
                val d19 = DoubleArray(19)
                for ((mCol, valPa) in ov.m27Target) {
                    if (mCol in 0 until 17) {
                        val t19Col = TRACT17_TO_19[mCol]
                        d19[t19Col] = valPa.toDouble() - visual[peakAbs][t19Col]
                    }
                }
                for ((mCol, dvalPa) in ov.m27Delta) {
                    if (mCol in 0 until 17) {
                        val t19Col = TRACT17_TO_19[mCol]
                        d19[t19Col] += dvalPa.toDouble()
                    }
                }
                for (rCol in intArrayOf(IDX_TRX, IDX_TRY)) {
                    ov.t19Target[rCol]?.let { v -> d19[rCol] = v.toDouble() - visual[peakAbs][rCol] }
                    ov.t19Delta[rCol]?.let { dv -> d19[rCol] += dv.toDouble() }
                }
                for (k in 0 until (bC - aC)) {
                    val bw = bell[k]
                    val dst = visual[aC + k]
                    for (d in 0 until 19) {
                        dst[d] = (dst[d] + bw * d19[d]).coerceIn(TRACT19_JD2_MIN[d], TRACT19_JD2_MAX[d])
                    }
                }
            }
        }

        // Preserve VoQS {L̝/L̞} hyoid delta after retargeting
        if (voqsHyDelta200 != null && voqsHyDelta200.size == n) {
            for (i in 0 until n) {
                visual[i][IDX_HY] += voqsHyDelta200[i]
            }
        }

        // Physiological acceleration guard (skip ballistic closure frames so tight stop snaps stay crisp)
        for (d in TRACT17_TO_19) {
            var maxDelta = 0.0
            for (i in 0 until n) {
                val av = abs(deltaSmooth[i][d])
                if (av > maxDelta) maxDelta = av
            }
            if (maxDelta <= 1e-6) continue
            val col = DoubleArray(n) { i -> visual[i][d] }
            val prot = BooleanArray(n) { i -> closureBallisticMask[i][d] > 0.5 || bellProtectMask[i][d] }
            val guarded = applyAccelGuard1d(col, dt, ACCEL_MAX_19[d], prot)
            for (i in 0 until n) visual[i][d] = guarded[i]
        }

        // Apply soft-wall compression ONLY where retargeting actually moved a coordinate
        val softVisual = softWallClip19(visual)
        for (i in 0 until n) {
            val vRow = visual[i]
            val bRow = baseTract19_200[i]
            val sRow = softVisual[i]
            for (d in 0 until 19) {
                val spanRef = max(0.01 * T19_SPAN[d], 1e-6)
                val softAct = (abs(vRow[d] - bRow[d]) / spanRef).coerceIn(0.0, 1.0)
                vRow[d] = (vRow[d] + softAct * (sRow[d] - vRow[d])).coerceIn(TRACT19_JD2_MIN[d], TRACT19_JD2_MAX[d])
            }
        }

        // Apply C² physiological trill modulation on top of calibrated baseline
        if (!trillSpans.isNullOrEmpty()) {
            visual = applyC2VisualTrill200Hz(visual, trillSpans, stepHz.toDouble())
        }

        return VisualRetargetResult(visual, applied = true)
    }

    /**
     * Anti-aliased 200 Hz -> 50 Hz visual tract downsampling preserving stop closure centers.
     * Uses symmetric zero-phase kernel `[0.15, 0.35, 0.35, 0.15]` centered around each 50 Hz bin.
     */
    fun downsampleVisualTract200To50(
        visual200: Array<DoubleArray>,
        sampleIndices: IntArray,
    ): Array<FloatArray> {
        val n = visual200.size
        val m = sampleIndices.size
        if (n == 0 || m == 0) return emptyArray()
        if (n < 4) {
            return Array(m) { t ->
                val src = visual200[sampleIndices[t].coerceIn(0, n - 1)]
                FloatArray(19) { d -> src[d].coerceIn(TRACT19_JD2_MIN[d], TRACT19_JD2_MAX[d]).toFloat() }
            }
        }
        return Array(m) { t ->
            val idx = sampleIndices[t]
            val r0 = visual200[(idx - 1).coerceIn(0, n - 1)]
            val r1 = visual200[idx.coerceIn(0, n - 1)]
            val r2 = visual200[(idx + 1).coerceIn(0, n - 1)]
            val r3 = visual200[(idx + 2).coerceIn(0, n - 1)]
            FloatArray(19) { d ->
                val v = 0.15 * r0[d] + 0.35 * r1[d] + 0.35 * r2[d] + 0.15 * r3[d]
                v.coerceIn(TRACT19_JD2_MIN[d], TRACT19_JD2_MAX[d]).toFloat()
            }
        }
    }
}
