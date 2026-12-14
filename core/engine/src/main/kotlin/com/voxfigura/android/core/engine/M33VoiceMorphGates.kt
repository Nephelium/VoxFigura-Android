package com.voxfigura.android.core.engine

import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Pure Float64 mirror of upstream `engine/m33_voice_morph.py`:
 * - `compute_audio_energy_gate_50hz`
 * - `_resample_gate_by_map`
 * - `compute_m33_gates` (with `ra_support` + acoustic `energy_gate`)
 */
object M33VoiceMorphGates {
    fun linearPercentile(values: FloatArray, qPercent: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = DoubleArray(values.size) { values[it].toDouble() }
        sorted.sort()
        val pos = ((sorted.size - 1) * (qPercent / 100.0)).coerceIn(0.0, (sorted.size - 1).toDouble())
        val lo = pos.toInt()
        val hi = min(sorted.size - 1, lo + 1)
        val frac = pos - lo
        return sorted[lo] + frac * (sorted[hi] - sorted[lo])
    }

    fun computeAudioEnergyGate50Hz(
        wav16k: FloatArray,
        nFrames: Int? = null,
        hopSamples: Int = 320,
    ): FloatArray {
        val n = (nFrames ?: (wav16k.size / hopSamples)).coerceAtLeast(0)
        if (n <= 0) return FloatArray(0)
        val need = n * hopSamples
        val rms = FloatArray(n)
        for (f in 0 until n) {
            val base = f * hopSamples
            var sumSq = 0.0
            for (k in 0 until hopSamples) {
                val idx = base + k
                val x = if (idx < wav16k.size && idx < need) wav16k[idx].toDouble() else 0.0
                sumSq += x * x
            }
            rms[f] = sqrt(sumSq / hopSamples.toDouble() + 1e-12).toFloat()
        }
        val rmsEff = if (n >= 3) {
            FloatArray(n) { i ->
                if (i == 0 || i == n - 1) rms[i]
                else max(rms[i], 0.85f * min(rms[i - 1], rms[i + 1]))
            }
        } else {
            rms
        }
        val rmsP95 = if (n >= 5) {
            linearPercentile(rmsEff, 95.0)
        } else {
            rmsEff.maxOrNull()?.toDouble() ?: 0.0
        }
        if (rmsP95 <= 1e-4) return FloatArray(n)

        val p15 = if (n >= 10) linearPercentile(rmsEff, 15.0) else 0.0
        val noiseFloor = if (p15 < 0.15 * rmsP95) p15 else 0.0
        val loThr = max(1.5e-3, max(noiseFloor * 2.0, rmsP95 * 0.032))
        val hiThr = max(loThr * 2.2, rmsP95 * 0.085)
        val span = max(hiThr - loThr, 1e-5)
        return FloatArray(n) { i ->
            ((rmsEff[i].toDouble() - loThr) / span).coerceIn(0.0, 1.0).toFloat()
        }
    }

    fun resampleGateByMap(gate: FloatArray?, frameMap: IntArray, origLen: Int): FloatArray? {
        if (gate == null || origLen <= 0 || gate.isEmpty()) return null
        return FloatArray(frameMap.size) { t ->
            val srcIdx = frameMap[t].coerceIn(0, origLen - 1)
            val arrIdx = srcIdx.coerceIn(0, gate.size - 1)
            gate[arrIdx].coerceIn(0f, 1f)
        }
    }

    fun smoothCurveAntiClick(values: DoubleArray, smoothMs: Double, fps: Double): FloatArray {
        val n = values.size
        if (n == 0) return FloatArray(0)
        if (n <= 2 || smoothMs <= 0.5) {
            return FloatArray(n) { i -> values[i].coerceIn(0.0, 1.0).toFloat() }
        }
        val sigmaFrames = max(0.35, (smoothMs / 1000.0) * fps * 0.5)
        val radius = min(max(1, n - 1), max(1, ceil(3.0 * sigmaFrames).toInt()))
        val kernel = DoubleArray(2 * radius + 1)
        var sum = 0.0
        for (k in -radius..radius) {
            val w = exp(-0.5 * (k.toDouble() / sigmaFrames).pow(2.0))
            kernel[k + radius] = w
            sum += w
        }
        for (i in kernel.indices) kernel[i] /= sum
        return FloatArray(n) { i ->
            var acc = 0.0
            for (k in -radius..radius) {
                val idx = (i + k).coerceIn(0, n - 1)
                acc += values[idx] * kernel[k + radius]
            }
            acc.coerceIn(0.0, 1.0).toFloat()
        }
    }

    fun computeM33Gates(
        m33PhysFlat: FloatArray,
        nFrames: Int,
        f0Voiced: FloatArray? = null,
        energyGate: FloatArray? = null,
        fps: Double = 50.0,
    ): Pair<FloatArray, FloatArray> {
        if (nFrames <= 0) return FloatArray(0) to FloatArray(0)
        val prGate = DoubleArray(nFrames)
        val vRaw = DoubleArray(nFrames)
        val hasEg = energyGate != null && energyGate.isNotEmpty()
        for (i in 0 until nFrames) {
            val base = i * 33
            var pg = ((m33PhysFlat[base + 20].toDouble() - 80.0) / 220.0).coerceIn(0.0, 1.0)
            if (hasEg) {
                val egIdx = min(i, energyGate!!.size - 1)
                pg *= energyGate[egIdx].toDouble().coerceIn(0.0, 1.0)
            }
            val ra = m33PhysFlat[base + 25].toDouble()
            val rg = ((ra - 0.12) / 0.30).coerceIn(0.0, 1.0)
            val raSupport = ((ra - 0.02) / 0.16).coerceIn(0.0, 1.0)
            prGate[i] = pg
            vRaw[i] = if (f0Voiced != null && i < f0Voiced.size) {
                val vf = f0Voiced[i].toDouble()
                (pg * (0.75 * vf * raSupport + 0.25 * rg)).coerceIn(0.0, 1.0)
            } else {
                (pg * rg).coerceIn(0.0, 1.0)
            }
        }
        return smoothCurveAntiClick(vRaw, 18.0, fps) to smoothCurveAntiClick(prGate, 18.0, fps)
    }
}
