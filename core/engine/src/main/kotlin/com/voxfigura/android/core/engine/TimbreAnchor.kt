package com.voxfigura.android.core.engine

import com.voxfigura.android.core.domain.IpaPhonetics32
import com.voxfigura.android.core.domain.M33Contract
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Validated song-wide quantile timbre anchor (`version = 1`), matching upstream
 * `engine/validation.py:validate_timbre_anchor` and `src/data/timbre-anchor.ts`.
 */
data class TimbreAnchorSpec(
    val version: Int = 1,
    val f0QuantilesHz: FloatArray,
    val pressureQuantilesPa: FloatArray,
    val framesPerStep: Int = 25,
    val silenceFrames: Int = 25,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TimbreAnchorSpec) return false
        return version == other.version &&
            f0QuantilesHz.contentEquals(other.f0QuantilesHz) &&
            pressureQuantilesPa.contentEquals(other.pressureQuantilesPa) &&
            framesPerStep == other.framesPerStep &&
            silenceFrames == other.silenceFrames
    }

    override fun hashCode(): Int {
        var result = version
        result = 31 * result + f0QuantilesHz.contentHashCode()
        result = 31 * result + pressureQuantilesPa.contentHashCode()
        result = 31 * result + framesPerStep
        result = 31 * result + silenceFrames
        return result
    }
}

data class TimbreAnchorM33Pack(
    val m33NormFlat: FloatArray,
    val f0Hz: FloatArray,
    val voiced: FloatArray,
    val frames: Int,
)

data class Ipa2TractAnchorPrefix(
    val cond108: FloatArray,
    val xBase33: FloatArray,
    val pinMask33: FloatArray,
    val frames: Int,
)

/**
 * Song-wide timbre anchor validator & 50 Hz expansion utilities ported verbatim from upstream
 * `engine/m33_onnx_runtime.py`, `engine/keyframe_lite.py`, and `engine/chunked_synthesis.py`.
 */
object TimbreAnchorSupport {
    const val CONTROL_TOL = 1e-6
    const val SILENCE_TRIM_PAD_FRAMES = 3 // 60 ms @ 50 Hz
    const val MAX_TRAIL_SIL_FRAMES = 6 // 120 ms cap on anchor trailing silence so GroupNorm stats stay clean
    val M33_NORM_PR_SIL_THRESH: Float = (2.0 * 1.5 / 1600.0 - 1.0).toFloat() // PR <= 1.5 Pa in [-1, 1]
    val M33_NORM_ASPG_SIL_THRESH: Float = (2.0 * 0.05 - 1.0).toFloat() // ASP_G <= 0.05 in [-1, 1]

    val TIMBRE_ANCHOR_VOWELS: Array<String> = arrayOf("a", "i", "u", "e", "o", "ə")

    // Exact 33-D physical poses for the 6 canonical vowels from canonical_m33_poses_narrow.json
    // with LH (index 19) zeroed so the discarded global anchor never triggers VTLN formant warp.
    val CANONICAL_ANCHOR_VOWEL_M33_PHYS: Array<FloatArray> = arrayOf(
        floatArrayOf(
            0.24805f, -4.40212f, -0.08887f, -5.7967f, -0.1855f, 1.6387f, 0.40185f, -0.08f,
            0.49055f, -2.0938f, 3.5448f, -1.23835f, 2.51997f, -0.7108f, 0.2344f, 0.10255f, 0.1484f,
            -2.3536f, -2.6748f, 0.0f,
            901.2f, 0.044f, 0.044f, 0.0174f, 1.3223f, 0.8828f, 9.18f, 0.0137f, 0.189f, 0.0293f, 0.0293f, 0.0017f, 2.54f,
        ),
        floatArrayOf(
            0.8467f, -4.90687f, -0.1162f, -3.40095f, -0.0464f, 1.0498f, 0.5624f, -0.08f,
            2.4278f, -0.6602f, 4.5318f, -0.92677f, 3.62388f, 0.8752f, 0.23045f, 0.0547f, 0.1348f,
            -0.6163f, -1.0548f, 0.0f,
            835.76f, 0.046f, 0.0478f, 0.0151f, 1.2685f, 0.9062f, 9.18f, 0.0117f, 0.1895f, 0.0371f, 0.0293f, -0.0138f, 1.955f,
        ),
        floatArrayOf(
            0.5703f, -5.2065f, -0.05175f, -4.29975f, 0.5664f, 0.2413f, 0.5453f, -0.08f,
            -0.2931f, -1.289f, 3.126f, -0.99662f, 1.7747f, -0.2228f, 0.18555f, 0.084f, 0.0862f,
            -1.3954f, -3.2358f, 0.0f,
            941.44f, 0.0481f, 0.0481f, 0.0176f, 1.2456f, 0.832f, 9.96f, 0.0195f, 0.1665f, 0.0664f, 0.0391f, -0.0301f, 3.32f,
        ),
        floatArrayOf(
            0.49195f, -4.58887f, -0.1162f, -4.97315f, -0.2324f, 1.3384f, 0.464f, -0.05624f,
            1.79885f, -1.4454f, 3.9888f, -1.0233f, 2.82635f, -0.0508f, 0.17285f, 0.1172f, 0.1699f,
            -1.4425f, -1.6992f, 0.0f,
            871.84f, 0.0409f, 0.0416f, 0.0135f, 1.313f, 0.9141f, 9.765f, 0.0137f, 0.2021f, 0.043f, 0.0254f, -0.0247f, 3.71f,
        ),
        floatArrayOf(
            0.3965f, -5.0185f, -0.09863f, -4.85345f, 0.3516f, 0.622f, 0.58275f, -0.05936f,
            -0.51185f, -1.7734f, 3.4893f, -1.09315f, 1.9286f, -0.9064f, 0.1836f, 0.0879f, 0.1013f,
            -1.9786f, -3.3939f, 0.0f,
            860.96f, 0.0433f, 0.044f, 0.0137f, 1.2924f, 0.8867f, 9.67f, 0.0195f, 0.1944f, 0.0469f, 0.0234f, -0.0645f, 2.735f,
        ),
        floatArrayOf(
            0.40675f, -4.913f, -0.11132f, -4.9287f, 0.0361f, 0.9544f, 0.5525f, -0.08f,
            0.09855f, -1.9376f, 3.7794f, -0.72273f, 2.32048f, -0.6328f, 0.1953f, 0.0957f, 0.1348f,
            -1.9813f, -2.9247f, 0.0f,
            903.52f, 0.0426f, 0.0437f, 0.0137f, 1.3039f, 0.8906f, 9.765f, 0.0166f, 0.1885f, 0.0527f, 0.0293f, -0.0441f, 4.005f,
        ),
    )

    /**
     * Strictly validates a timbre anchor specification without silent out-of-range clamping.
     */
    fun validate(
        version: Int,
        f0QuantilesHz: DoubleArray,
        pressureQuantilesPa: DoubleArray,
        framesPerStep: Int = 25,
        silenceFrames: Int = 25,
    ): TimbreAnchorSpec {
        require(version == 1) { "timbre_anchor.version 仅支持 1" }
        require(f0QuantilesHz.size in 2..8 && f0QuantilesHz.size == pressureQuantilesPa.size) {
            "timbre_anchor 须包含 2–8 个等长的 f0_quantiles_hz 与 pressure_quantiles_pa"
        }
        val f0Out = FloatArray(f0QuantilesHz.size)
        val prOut = FloatArray(pressureQuantilesPa.size)
        for (i in f0QuantilesHz.indices) {
            val f0 = f0QuantilesHz[i]
            require(f0.isFinite() && f0 >= 40.0 - CONTROL_TOL && f0 <= 600.0 + CONTROL_TOL) {
                "timbre_anchor.f0_quantiles_hz[$i] ($f0) 必须在 [40.0, 600.0] Hz 范围内"
            }
            val pr = pressureQuantilesPa[i]
            require(pr.isFinite() && pr >= 0.0 - CONTROL_TOL && pr <= 1600.0 + CONTROL_TOL) {
                "timbre_anchor.pressure_quantiles_pa[$i] ($pr) 必须在 [0.0, 1600.0] Pa 范围内"
            }
            f0Out[i] = f0.coerceIn(40.0, 600.0).toFloat()
            prOut[i] = pr.coerceIn(0.0, 1600.0).toFloat()
        }
        require(framesPerStep in 10..40) {
            "timbre_anchor.frames_per_step ($framesPerStep) 必须在 [10, 40] frames 范围内"
        }
        require(silenceFrames in 10..50) {
            "timbre_anchor.silence_frames ($silenceFrames) 必须在 [10, 50] frames 范围内"
        }
        return TimbreAnchorSpec(
            version = 1,
            f0QuantilesHz = f0Out,
            pressureQuantilesPa = prOut,
            framesPerStep = framesPerStep,
            silenceFrames = silenceFrames,
        )
    }

    /**
     * Expands a validated [TimbreAnchorSpec] into `(m33NormFlat[A*33], f0Hz[A], voiced[A])` @ 50 Hz.
     */
    fun buildM33Anchor50Hz(spec: TimbreAnchorSpec): TimbreAnchorM33Pack {
        val nSteps = spec.f0QuantilesHz.size
        val fps = spec.framesPerStep
        val silN = spec.silenceFrames
        val total = nSteps * fps + silN

        val m33NormFlat = FloatArray(total * 33)
        val f0Arr = FloatArray(total)
        val vArr = FloatArray(total)

        var cursor = 0
        for (i in 0 until nSteps) {
            val row = CANONICAL_ANCHOR_VOWEL_M33_PHYS[i % CANONICAL_ANCHOR_VOWEL_M33_PHYS.size].copyOf()
            row[19] = 0.0f
            row[20] = spec.pressureQuantilesPa[i].coerceIn(M33Contract.M33_MIN[20], M33Contract.M33_MAX[20])
            row[25] = max(row[25], 0.88f)
            row[27] = 0.0f
            row[30] = min(row[30], 0.04f)
            for (j in 0 until 33) {
                row[j] = row[j].coerceIn(M33Contract.M33_MIN[j], M33Contract.M33_MAX[j])
            }
            val normRow = M33Contract.normalizeM33(row)
            val voicedStep = if (row[20] > 30.0f) 1.0f else 0.0f
            val f0Step = spec.f0QuantilesHz[i]
            for (k in 0 until fps) {
                System.arraycopy(normRow, 0, m33NormFlat, (cursor + k) * 33, 33)
                f0Arr[cursor + k] = f0Step
                vArr[cursor + k] = voicedStep
            }
            cursor += fps
        }

        val rest = M33Contract.REST_M33_PHYS.copyOf()
        rest[19] = 0.0f
        val restNorm = M33Contract.normalizeM33(rest)
        val midF0 = spec.f0QuantilesHz[nSteps / 2]
        for (k in cursor until total) {
            System.arraycopy(restNorm, 0, m33NormFlat, k * 33, 33)
            f0Arr[k] = midF0
            vArr[k] = 0.0f
        }
        return TimbreAnchorM33Pack(m33NormFlat, f0Arr, vArr, total)
    }

    /**
     * Builds `(cond108, xBase33, pinMask33)` @ 50 Hz so every IPA2Tract-Lite chunk shares song-wide stats.
     */
    fun buildIpa2TractAnchorPrefix(spec: TimbreAnchorSpec): Ipa2TractAnchorPrefix {
        val pack = buildM33Anchor50Hz(spec)
        val nAnc = pack.frames
        val nSteps = spec.f0QuantilesHz.size
        val fps = spec.framesPerStep
        val silN = spec.silenceFrames

        val pf32 = FloatArray(nAnc * 32)
        val pos4 = FloatArray(nAnc * 4)
        val phase4 = FloatArray(nAnc * 4)

        var cursor = 0
        val logDurV = ln((fps * 20.0) / 80.0).coerceIn(-2.0, 2.0).toFloat()
        for (i in 0 until nSteps) {
            val sym = TIMBRE_ANCHOR_VOWELS[i % TIMBRE_ANCHOR_VOWELS.size]
            val (feat, _) = IpaPhonetics32.ipaToPhonFeatures32Checked(sym)
            val featLen = min(32, feat.size)
            for (k in 0 until fps) {
                val frame = cursor + k
                System.arraycopy(feat, 0, pf32, frame * 32, featLen)
                pos4[frame * 4] = if (fps > 1) k.toFloat() / (fps - 1).toFloat() else 0.5f
                pos4[frame * 4 + 1] = logDurV
            }
            pos4[cursor * 4 + 2] = 1.0f
            pos4[(cursor + fps - 1) * 4 + 3] = 1.0f
            cursor += fps
        }
        if (silN > 0) {
            val logDurS = ln((silN * 20.0) / 80.0).coerceIn(-2.0, 2.0).toFloat()
            for (k in 0 until silN) {
                val frame = cursor + k
                pos4[frame * 4] = if (silN > 1) k.toFloat() / (silN - 1).toFloat() else 0.5f
                pos4[frame * 4 + 1] = logDurS
            }
            pos4[cursor * 4 + 2] = 1.0f
            pos4[(nAnc - 1) * 4 + 3] = 1.0f
        }

        val pinZeros = FloatArray(nAnc * 33)
        val cond108 = FloatArray(nAnc * 108)
        for (t in 0 until nAnc) {
            val v = pack.voiced[t]
            phase4[t * 4 + 3] = v
            val f0Norm = if (v > 0.5f) {
                ((ln(max(20.0, pack.f0Hz[t].toDouble()) / 150.0) / ln(2.0)) / 2.0)
                    .coerceIn(-2.0, 2.0)
                    .toFloat()
            } else {
                0.0f
            }
            val dst = t * 108
            System.arraycopy(pf32, t * 32, cond108, dst, 32)
            System.arraycopy(pos4, t * 4, cond108, dst + 32, 4)
            System.arraycopy(phase4, t * 4, cond108, dst + 36, 4)
            cond108[dst + 40] = f0Norm
            cond108[dst + 41] = v
            System.arraycopy(pack.m33NormFlat, t * 33, cond108, dst + 42, 33)
            // dst + 75 ..< dst + 108 remain 0f (pin_mask = 0)
        }
        return Ipa2TractAnchorPrefix(
            cond108 = cond108,
            xBase33 = pack.m33NormFlat,
            pinMask33 = pinZeros,
            frames = nAnc,
        )
    }

    /**
     * Returns a copy of [prefix] whose voiced anchor F0 values are capped to [capF0Norm],
     * matching upstream `engine/keyframe_lite.py:466-470` for the high-F0 modal guard pass.
     */
    fun capAnchorPrefixF0(prefix: Ipa2TractAnchorPrefix, capF0Norm: Float): Ipa2TractAnchorPrefix {
        val condMod = prefix.cond108.copyOf()
        for (t in 0 until prefix.frames) {
            val off = t * 108
            if (condMod[off + 41] > 0.5f && condMod[off + 40] > capF0Norm) {
                condMod[off + 40] = capF0Norm
            }
        }
        return Ipa2TractAnchorPrefix(
            cond108 = condMod,
            xBase33 = prefix.xBase33,
            pinMask33 = prefix.pinMask33,
            frames = prefix.frames,
        )
    }
}
