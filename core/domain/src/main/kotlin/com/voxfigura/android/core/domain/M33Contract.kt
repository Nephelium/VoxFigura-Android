package com.voxfigura.android.core.domain

import kotlin.math.max
import kotlin.math.min

/**
 * Frozen VoxFigura Core 1.0.0 M33 33-dimensional motor and phonation contract.
 * Mirrors upstream `engine/m33_onnx_runtime.py` and `src/data/browser-m33.ts`.
 */
object M33Contract {
    const val M33_WIDTH = 33
    const val M27_WIDTH = 27
    const val SAMPLE_RATE_48K = 48_000
    const val SAMPLE_RATE_24K = 24_000
    const val SAMPLE_RATE_16K = 16_000
    const val CONTROL_FPS_50HZ = 50.0

    // Wideband F0 guards (Hz)
    const val F0_WIDE_MIN_HZ = 20.0
    const val F0_WIDE_MAX_HZ = 1200.0
    const val F0_SYNTH_MAX_HZ = 3200.0
    const val HIGH_F0_XOVER_LO_HZ = 600.0
    const val HIGH_F0_XOVER_HI_HZ = 690.0
    const val LOW_F0_TIMBRE_HI_HZ = 80.0
    const val MID_HIGH_VALLEY_GUARD_LO_HZ = 360.0
    const val MID_HIGH_VALLEY_GUARD_HI_HZ = 430.0
    const val HIGH_F0_ANCHOR_HZ = 330.0

    enum class Group { TRACT20, SOURCE13 }

    data class DimSpec(
        val index: Int,
        val name: String,
        val group: Group,
        val unit: String,
        val minVal: Float,
        val maxVal: Float,
        val neutral: Float,
        val labelZh: String,
    )

    val SPECS: List<DimSpec> = listOf(
        DimSpec(0, "HX", Group.TRACT20, "ratio", 0.0f, 1.0f, 0.50f, "舌骨前后"),
        DimSpec(1, "HY", Group.TRACT20, "cm", -6.0f, -3.5f, -4.75f, "舌骨高低"),
        DimSpec(2, "JX", Group.TRACT20, "cm", -0.5f, 0.0f, -0.10f, "下颌前后"),
        DimSpec(3, "JA", Group.TRACT20, "deg", -7.0f, 0.0f, -2.50f, "下颌开口"),
        DimSpec(4, "LP", Group.TRACT20, "ratio", -1.0f, 1.0f, 0.00f, "唇前突"),
        DimSpec(5, "LD", Group.TRACT20, "cm", -2.0f, 4.0f, 0.90f, "唇开度"),
        DimSpec(6, "VS", Group.TRACT20, "ratio", 0.0f, 1.0f, 0.40f, "软腭形态"),
        DimSpec(7, "VO", Group.TRACT20, "ratio", -0.1f, 1.5f, -0.10f, "腭咽开口"),
        DimSpec(8, "TCX", Group.TRACT20, "cm", -3.0f, 4.0f, 0.10f, "舌体中心前后"),
        DimSpec(9, "TCY", Group.TRACT20, "cm", -3.0f, 1.0f, -1.40f, "舌体中心高低"),
        DimSpec(10, "TTX", Group.TRACT20, "cm", 1.5f, 7.5f, 4.20f, "舌尖前后"),
        DimSpec(11, "TTY", Group.TRACT20, "cm", -3.0f, 2.5f, -1.00f, "舌尖高低"),
        DimSpec(12, "TBX", Group.TRACT20, "cm", -3.0f, 6.5f, 2.20f, "舌叶前后"),
        DimSpec(13, "TBY", Group.TRACT20, "cm", -3.0f, 5.0f, 0.00f, "舌叶高低"),
        DimSpec(14, "TS1", Group.TRACT20, "ratio", 0.0f, 1.0f, 0.20f, "舌后侧缘"),
        DimSpec(15, "TS2", Group.TRACT20, "ratio", 0.0f, 1.0f, 0.00f, "舌中侧缘"),
        DimSpec(16, "TS3", Group.TRACT20, "ratio", -1.0f, 1.0f, 0.00f, "舌尖侧缘"),
        DimSpec(17, "TRX", Group.TRACT20, "cm", -4.0f, 2.0f, -1.80f, "舌根前后"),
        DimSpec(18, "TRY", Group.TRACT20, "cm", -6.0f, 0.0f, -2.40f, "舌根高低"),
        DimSpec(19, "LH", Group.TRACT20, "cm", -1.0f, 1.0f, 0.00f, "独立喉位高度"),
        DimSpec(20, "PR", Group.SOURCE13, "Pa", 0.0f, 1600.0f, 800.0f, "声门下压"),
        DimSpec(21, "XB", Group.SOURCE13, "cm", -0.05f, 0.30f, 0.05f, "声带下缘位移"),
        DimSpec(22, "XT", Group.SOURCE13, "cm", -0.05f, 0.30f, 0.05f, "声带上缘位移"),
        DimSpec(23, "CA", Group.SOURCE13, "cm²", -0.25f, 0.25f, 0.02f, "后声门裂面积"),
        DimSpec(24, "LAG", Group.SOURCE13, "rad", 0.0f, 3.1415f, 1.222f, "上下缘相位滞后"),
        DimSpec(25, "RA", Group.SOURCE13, "ratio", -1.0f, 1.0f, 1.00f, "周期振动振幅"),
        DimSpec(26, "FL", Group.SOURCE13, "%", 0.0f, 100.0f, 20.0f, "低频自然微颤"),
        DimSpec(27, "DP", Group.SOURCE13, "ratio", 0.0f, 1.0f, 0.00f, "规律双脉冲"),
        DimSpec(28, "SKEW", Group.SOURCE13, "ratio", -0.5f, 0.5f, 0.15f, "声门闭合偏度"),
        DimSpec(29, "REG", Group.SOURCE13, "ratio", 0.0f, 1.0f, 0.15f, "声带厚薄声区"),
        DimSpec(30, "ASP_G", Group.SOURCE13, "ratio", 0.0f, 1.0f, 0.00f, "气声湍流噪声"),
        DimSpec(31, "ASP_TILT", Group.SOURCE13, "ratio", -1.0f, 1.0f, 0.00f, "气声噪声明暗"),
        DimSpec(32, "SHIM", Group.SOURCE13, "%", 0.0f, 100.0f, 0.00f, "随机振幅微扰"),
    )

    val M33_MIN: FloatArray = FloatArray(M33_WIDTH) { SPECS[it].minVal }
    val M33_MAX: FloatArray = FloatArray(M33_WIDTH) { SPECS[it].maxVal }
    val M33_NEUTRAL: FloatArray = FloatArray(M33_WIDTH) { SPECS[it].neutral }

    val REST_M33_PHYS: FloatArray = floatArrayOf(
        0.2826f, -4.875404f, -0.0711f, -4.032121f, 0.204001f, 0.229023f, 0.5615f, -0.1f,
        0.076805f, -2.158131f, 4.170966f, -0.291514f, 2.079013f, -0.776175f, 0.1763f, 0.1265f, 0.0314f,
        -1.80f, -2.40f, 0.00f,
        0.0f, 0.0f, 0.0f, 0.12f, 0.0f, 0.0f, 0.0f, 0.0f, 0.15f, 0.15f, 0.0f, 0.0f, 0.0f,
    )

    val M33_TO_VTL19: IntArray = intArrayOf(
        0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 17, 18, 14, 15, 16,
    )

    val SOURCE14_M33_INDICES: IntArray = intArrayOf(
        20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 19,
    )

    val M33_NAMES: List<String> = SPECS.map { it.name }

    val M27_NAMES: List<String> = listOf(
        "HX", "HY", "JX", "JA", "LP", "LD", "VS", "VO",
        "TCX", "TCY", "TTX", "TTY", "TBX", "TBY", "TS1", "TS2", "TS3",
        "F0", "PR", "XB", "XT", "CA", "LAG", "RA", "PS", "FL", "SHIM",
    )

    fun m33PhysToM27Pa(m33PhysRow: FloatArray, offset: Int = 0, f0Hz: Float = 145f): FloatArray {
        require(offset >= 0 && offset + M33_WIDTH <= m33PhysRow.size) {
            "Expected M33 row at offset $offset within length ${m33PhysRow.size}"
        }
        val out = FloatArray(M27_WIDTH)
        for (i in 0 until 17) {
            out[i] = m33PhysRow[offset + i]
        }
        out[17] = f0Hz
        out[18] = m33PhysRow[offset + 20] // PR (Pa)
        out[19] = m33PhysRow[offset + 21] // XB
        out[20] = m33PhysRow[offset + 22] // XT
        out[21] = m33PhysRow[offset + 23] // CA
        out[22] = m33PhysRow[offset + 24] // LAG
        out[23] = m33PhysRow[offset + 25] // RA
        out[24] = m33PhysRow[offset + 28] // SKEW -> PS
        out[25] = m33PhysRow[offset + 26] // FL
        out[26] = m33PhysRow[offset + 32] // SHIM
        return out
    }

    fun m27PaToM33Phys(m27Row: FloatArray, offset: Int = 0): Pair<FloatArray, Float> {
        require(offset >= 0 && offset + M27_WIDTH <= m27Row.size) {
            "Expected M27 row at offset $offset within length ${m27Row.size}"
        }
        val phys = REST_M33_PHYS.copyOf()
        for (i in 0 until 17) {
            phys[i] = m27Row[offset + i]
        }
        val f0Hz = m27Row[offset + 17]
        phys[20] = m27Row[offset + 18] // PR (Pa)
        phys[21] = m27Row[offset + 19] // XB
        phys[22] = m27Row[offset + 20] // XT
        phys[23] = m27Row[offset + 21] // CA
        phys[24] = m27Row[offset + 22] // LAG
        phys[25] = m27Row[offset + 23] // RA
        phys[28] = m27Row[offset + 24] // PS -> SKEW
        phys[26] = m27Row[offset + 25] // FL
        phys[32] = m27Row[offset + 26] // SHIM
        for (j in 0 until M33_WIDTH) {
            phys[j] = phys[j].coerceIn(M33_MIN[j], M33_MAX[j])
        }
        return phys to f0Hz
    }

    data class M27ToM33BatchResult(
        val m33PhysFlat: FloatArray,
        val f0Hz: FloatArray,
        val voiced: FloatArray,
    )

    /**
     * Faithful batch port of upstream `m27_dpa_to_m33_phys` (`engine/m33_onnx_runtime.py:200-278`)
     * for M27 frames whose column 18 (`PR`) is already in Pa (`0..1600`).
     */
    fun m27PaToM33PhysBatch(
        m27PaFlat: FloatArray,
        frames: Int,
        voicedOverride: FloatArray? = null,
    ): M27ToM33BatchResult {
        require(frames >= 0 && m27PaFlat.size >= frames * M27_WIDTH) {
            "Expected at least ${frames * M27_WIDTH} M27 floats, got ${m27PaFlat.size}"
        }
        val out = FloatArray(frames * M33_WIDTH)
        val f0Out = FloatArray(frames)
        val voicedOut = FloatArray(frames)
        if (frames == 0) return M27ToM33BatchResult(out, f0Out, voicedOut)

        val isActiveArr = BooleanArray(frames)
        val isWhisperArr = BooleanArray(frames)
        val isBreathyArr = BooleanArray(frames)
        val aspGArr = FloatArray(frames)

        for (t in 0 until frames) {
            val mOff = t * M27_WIDTH
            val oOff = t * M33_WIDTH
            System.arraycopy(REST_M33_PHYS, 0, out, oOff, M33_WIDTH)
            for (i in 0 until 17) out[oOff + i] = m27PaFlat[mOff + i]

            val rawF0 = m27PaFlat[mOff + 17]
            val f0 = if (rawF0.isFinite() && rawF0 > 1e-3f) rawF0 else 1e-3f
            f0Out[t] = f0

            val prPa = m27PaFlat[mOff + 18].coerceIn(0f, 1600f)
            val xb = m27PaFlat[mOff + 19]
            val xt = m27PaFlat[mOff + 20]
            val ca = m27PaFlat[mOff + 21]
            val lag = m27PaFlat[mOff + 22]
            val ra = m27PaFlat[mOff + 23]
            val psRaw = m27PaFlat[mOff + 24].coerceIn(-1f, 1f)
            val fl = m27PaFlat[mOff + 25].coerceIn(0f, 100f)
            val shim = m27PaFlat[mOff + 26].coerceIn(0f, 100f)

            val isActive = prPa > 30f
            val isVoiced = if (voicedOverride != null) {
                voicedOverride[t] > 0.5f
            } else {
                ra > 0.12f && isActive
            }
            val isWhisper = isActive && !isVoiced && (ca > 0.04f || xb > 0.08f)
            val isCreaky = isVoiced && (f0 < 80f || (shim >= 35f && fl >= 45f))
            val isBreathy = isVoiced && !isCreaky && ca >= 0.06f && psRaw < 0f

            val dp = if (isCreaky) {
                val dpFromF0 = ((80f - f0) / 35f).coerceIn(0f, 1f) * 0.58f
                val dpFromPert = ((shim - 30f) / 50f).coerceIn(0f, 1f) *
                    ((fl - 40f) / 40f).coerceIn(0f, 1f) * 0.60f
                max(dpFromF0, dpFromPert)
            } else {
                0f
            }

            val raEff = if (isBreathy) min(ra, 0.45f) else ra
            val shimEff = if (isCreaky && shim > 35f) 35f + (shim - 35f) * 0.15f else shim

            out[oOff + 20] = prPa
            out[oOff + 21] = xb
            out[oOff + 22] = xt
            out[oOff + 23] = ca
            out[oOff + 24] = lag
            out[oOff + 25] = raEff
            out[oOff + 26] = fl
            out[oOff + 27] = dp
            out[oOff + 32] = shimEff

            val regLag = ((0.85f - lag) / 0.70f).coerceIn(0f, 1f)
            val isFalsetto = isVoiced && !isBreathy && !isCreaky &&
                (lag < 0.60f || (lag < 0.95f && f0 > 210f))
            var reg = if (isFalsetto) (0.25f + regLag * 0.65f).coerceIn(0.20f, 0.92f) else 0.05f
            if (xb < 0.025f && ca < 0.01f) reg = min(reg, 0.05f)
            if (isCreaky) reg = min(reg, 0.05f)

            var skew = 0.15f + (psRaw - 0.45f) * 0.38f
            skew -= ((ca - 0.04f) * 2.0f).coerceIn(0f, 0.40f)
            skew -= ((reg - 0.25f) * 0.35f).coerceIn(0f, 0.25f)
            skew += ((0.035f - xb) * 3.5f).coerceIn(0f, 0.22f)
            if (isCreaky) skew = max(skew, 0.28f)
            skew = skew.coerceIn(-0.5f, 0.5f)

            var aspG = ((ca - 0.035f) * 3.8f + max(0f, xb - 0.07f) * 2.2f).coerceIn(0f, 0.85f)
            if (isBreathy) aspG = max(aspG, 0.42f).coerceIn(0f, 0.85f)
            if (isWhisper) aspG = (0.58f + max(0f, ca) * 1.6f).coerceIn(0.50f, 0.95f)
            if (!isActive) aspG = 0f

            isActiveArr[t] = isActive
            isWhisperArr[t] = isWhisper
            isBreathyArr[t] = isBreathy
            aspGArr[t] = aspG

            out[oOff + 28] = skew
            out[oOff + 29] = reg

            voicedOut[t] = if (voicedOverride != null) {
                voicedOverride[t].coerceIn(0f, 1f)
            } else if (isActive) {
                ((ra - 0.06f) / 0.14f).coerceIn(0f, 1f)
            } else {
                0f
            }
        }

        // 3-frame smoothing on ASP_G across frames to avoid whisper/breathy boundary clicks
        val smoothedAsp = if (frames >= 3) {
            FloatArray(frames) { t ->
                val prev = aspGArr[max(0, t - 1)]
                val cur = aspGArr[t]
                val next = aspGArr[min(frames - 1, t + 1)]
                0.2f * prev + 0.6f * cur + 0.2f * next
            }
        } else {
            aspGArr
        }

        for (t in 0 until frames) {
            val oOff = t * M33_WIDTH
            val aspG = smoothedAsp[t]
            val aspTilt = when {
                isWhisperArr[t] -> -0.10f
                aspG > 0.15f -> -0.15f
                else -> 0f
            }
            out[oOff + 30] = aspG
            out[oOff + 31] = aspTilt
            for (j in 0 until M33_WIDTH) {
                out[oOff + j] = out[oOff + j].coerceIn(M33_MIN[j], M33_MAX[j])
            }
        }
        return M27ToM33BatchResult(out, f0Out, voicedOut)
    }

    fun requireValidM33Phys(phys: FloatArray) {
        require(phys.size == M33_WIDTH) {
            "Expected M33 row width $M33_WIDTH, got ${phys.size}"
        }
        for (i in 0 until M33_WIDTH) {
            val v = phys[i]
            val spec = SPECS[i]
            require(v.isFinite()) {
                "Non-finite value at M33[${spec.index}:${spec.name}] = $v"
            }
            require(v in spec.minVal..spec.maxVal) {
                "Out-of-range M33[${spec.index}:${spec.name}] = $v ${spec.unit} (expected [${spec.minVal}, ${spec.maxVal}])"
            }
        }
    }

    fun requireValidF0Hz(f0Hz: Float) {
        require(f0Hz.isFinite() && f0Hz > 0f && f0Hz <= F0_SYNTH_MAX_HZ.toFloat()) {
            "Invalid F0 = $f0Hz Hz (must be finite in (0, $F0_SYNTH_MAX_HZ])"
        }
    }

    fun normalizeM33(phys: FloatArray): FloatArray {
        requireValidM33Phys(phys)
        return FloatArray(M33_WIDTH) { j ->
            val lo = M33_MIN[j]
            val hi = M33_MAX[j]
            2.0f * (phys[j] - lo) / (hi - lo) - 1.0f
        }
    }

    fun denormalizeM33(norm: FloatArray): FloatArray {
        require(norm.size == M33_WIDTH) {
            "Expected M33 norm width $M33_WIDTH, got ${norm.size}"
        }
        return FloatArray(M33_WIDTH) { j ->
            val v = norm[j]
            require(v.isFinite() && v in -1.0f..1.0f) {
                "Out-of-range normalized M33[$j] = $v (expected [-1.0, 1.0])"
            }
            0.5f * (v + 1.0f) * (M33_MAX[j] - M33_MIN[j]) + M33_MIN[j]
        }
    }
}

/**
 * Canonical 48 kHz half-open sample interval [startInclusive, endExclusive).
 */
@JvmInline
value class SampleRange private constructor(private val packed: Long) {
    val startInclusive: Int get() = (packed ushr 32).toInt()
    val endExclusive: Int get() = packed.toInt()
    val lengthSamples: Int get() = endExclusive - startInclusive

    fun durationSec(sampleRateHz: Int = M33Contract.SAMPLE_RATE_48K): Double =
        lengthSamples.toDouble() / sampleRateHz.toDouble()

    companion object {
        fun of(startInclusive: Int, endExclusive: Int): SampleRange {
            require(startInclusive >= 0) { "startInclusive must be >= 0, got $startInclusive" }
            require(endExclusive > startInclusive) {
                "Half-open SampleRange must have endExclusive > startInclusive ($startInclusive, $endExclusive)"
            }
            val packed = (startInclusive.toLong() shl 32) or (endExclusive.toLong() and 0xFFFF_FFFFL)
            return SampleRange(packed)
        }
    }
}

@JvmInline
value class PressurePa(val value: Float) {
    init {
        require(value.isFinite() && value in 0.0f..1600.0f) {
            "Subglottal pressure PR must be finite in [0, 1600] Pa, got $value"
        }
    }
}
