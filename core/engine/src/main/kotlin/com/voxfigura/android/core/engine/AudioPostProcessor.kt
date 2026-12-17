package com.voxfigura.android.core.engine

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.tanh

/**
 * 48 kHz post-processing utilities matching upstream `engine/audio_transitions.py`
 * and `engine/m27_bridge.py` (click-free pressure boundaries, 26 Hz DC high-pass,
 * and soft knee limiter).
 */
object AudioPostProcessor {

    /**
     * Continuous Float64 26 Hz 2nd-order Butterworth high-pass filter matching upstream
     * `engine/m27_bridge.py:1320-1370` & `src/data/browser-vocoder-audio.ts:95-134`.
     * Supports both sequential chunk processing and overlap-aware state bookmarking.
     */
    class StreamingHighPass26Hz(sampleRate: Int = 48_000, cutoffHz: Double = 26.0) {
        private val b0: Double
        private val b1: Double
        private val b2: Double
        private val a1: Double
        private val a2: Double

        private var z1: Double = 0.0
        private var z2: Double = 0.0
        private var hasTailBookmark: Boolean = false
        private var tailStartSample: Int = -1
        private var tailZ1: Double = 0.0
        private var tailZ2: Double = 0.0

        init {
            require(sampleRate > 0) { "sampleRate must be > 0" }
            val w0 = 2.0 * PI * cutoffHz / sampleRate.toDouble()
            val cosW0 = cos(w0)
            val alpha = sin(w0) / kotlin.math.sqrt(2.0)
            val a0 = 1.0 + alpha
            b0 = (1.0 + cosW0) * 0.5 / a0
            b1 = -(1.0 + cosW0) / a0
            b2 = b0
            a1 = (-2.0 * cosW0) / a0
            a2 = (1.0 - alpha) / a0
        }

        /**
         * Filters sequential non-overlapping samples `[0, count)` in Float64 and updates filter state.
         */
        fun process(samples: FloatArray, count: Int = samples.size): FloatArray {
            val n = min(count, samples.size).coerceAtLeast(0)
            if (n == 0) return FloatArray(0)
            val out = FloatArray(n)
            var s1 = z1
            var s2 = z2
            for (i in 0 until n) {
                val raw = samples[i].toDouble()
                val x = if (raw.isFinite()) raw else 0.0
                val y = b0 * x + s1
                s1 = b1 * x - a1 * y + s2
                s2 = b2 * x - a2 * y
                out[i] = if (y.isFinite()) y.toFloat() else 0f
            }
            z1 = s1
            z2 = s2
            hasTailBookmark = false
            tailStartSample = -1
            return out
        }

        /**
         * Overlap-aware streaming filter matching upstream `m27_bridge.py`:
         * filters `[0, overlapLeftSamples)` using the bookmarked tail state from the previous chunk
         * (without advancing main state), then filters `[overlapLeftSamples, count)` continuously
         * while bookmarking state `overlapWindowSamples` before the chunk end for the next chunk.
         */
        fun processChunk(
            samples: FloatArray,
            startSample: Int,
            overlapLeftSamples: Int = 0,
            overlapWindowSamples: Int = 480,
            count: Int = samples.size,
        ): FloatArray {
            val n = min(count, samples.size).coerceAtLeast(0)
            if (n == 0) return FloatArray(0)
            val overlapEff = overlapLeftSamples.coerceIn(0, n)
            val out = FloatArray(n)

            if (overlapEff > 0) {
                var ov1 = if (hasTailBookmark && tailStartSample == startSample) tailZ1 else z1
                var ov2 = if (hasTailBookmark && tailStartSample == startSample) tailZ2 else z2
                for (i in 0 until overlapEff) {
                    val raw = samples[i].toDouble()
                    val x = if (raw.isFinite()) raw else 0.0
                    val y = b0 * x + ov1
                    ov1 = b1 * x - a1 * y + ov2
                    ov2 = b2 * x - a2 * y
                    out[i] = if (y.isFinite()) y.toFloat() else 0f
                }
            }

            val coreN = n - overlapEff
            val coreStartAbs = startSample + overlapEff
            var s1 = z1
            var s2 = z2
            if (coreN >= overlapWindowSamples && overlapWindowSamples > 0) {
                val splitAt = coreN - overlapWindowSamples
                for (i in 0 until splitAt) {
                    val raw = samples[overlapEff + i].toDouble()
                    val x = if (raw.isFinite()) raw else 0.0
                    val y = b0 * x + s1
                    s1 = b1 * x - a1 * y + s2
                    s2 = b2 * x - a2 * y
                    out[overlapEff + i] = if (y.isFinite()) y.toFloat() else 0f
                }
                hasTailBookmark = true
                tailStartSample = coreStartAbs + splitAt
                tailZ1 = s1
                tailZ2 = s2
                for (i in splitAt until coreN) {
                    val raw = samples[overlapEff + i].toDouble()
                    val x = if (raw.isFinite()) raw else 0.0
                    val y = b0 * x + s1
                    s1 = b1 * x - a1 * y + s2
                    s2 = b2 * x - a2 * y
                    out[overlapEff + i] = if (y.isFinite()) y.toFloat() else 0f
                }
            } else if (coreN > 0) {
                hasTailBookmark = false
                tailStartSample = -1
                for (i in 0 until coreN) {
                    val raw = samples[overlapEff + i].toDouble()
                    val x = if (raw.isFinite()) raw else 0.0
                    val y = b0 * x + s1
                    s1 = b1 * x - a1 * y + s2
                    s2 = b2 * x - a2 * y
                    out[overlapEff + i] = if (y.isFinite()) y.toFloat() else 0f
                }
            }
            z1 = s1
            z2 = s2
            return out
        }
    }

    /**
     * Ports upstream `finish_synthesis`: applies a 26 Hz 2nd-order Butterworth high-pass
     * filter in Float64, zeroes samples where `pressurePa <= 0`, and applies 5 ms sin²
     * ramps on active pressure edges while preserving exact `sampleCount`.
     */
    fun finishSynthesis48k(
        pcm48k: FloatArray,
        pressurePa: FloatArray,
        stepSamples: Int,
        sampleCount: Int,
        sampleRate: Int = 48_000,
    ): FloatArray {
        require(sampleCount >= 0) { "sampleCount must be >= 0" }
        if (sampleCount == 0) return FloatArray(0)

        val signal = DoubleArray(sampleCount) { i ->
            val v = if (i < pcm48k.size) pcm48k[i].toDouble() else 0.0
            if (v.isFinite()) v else 0.0
        }

        // 2nd-order Butterworth high-pass at 26 Hz via bilinear transform
        val fc = 26.0
        val w0 = 2.0 * PI * fc / sampleRate.toDouble()
        val cosW0 = cos(w0)
        val alpha = sin(w0) / kotlin.math.sqrt(2.0)
        val a0 = 1.0 + alpha
        val b0 = (1.0 + cosW0) * 0.5 / a0
        val b1 = -(1.0 + cosW0) / a0
        val b2 = b0
        val a1 = (-2.0 * cosW0) / a0
        val a2 = (1.0 - alpha) / a0

        var z1 = 0.0
        var z2 = 0.0
        for (i in 0 until sampleCount) {
            val x = signal[i]
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            signal[i] = y
        }

        val runs = ArrayList<Pair<Int, Int>>()
        var i = 0
        val nPr = pressurePa.size
        while (i < nPr) {
            if (pressurePa[i] > 0f) {
                val start = i
                while (i < nPr && pressurePa[i] > 0f) i++
                runs.add((start * stepSamples) to (i * stepSamples))
            } else {
                i++
            }
        }

        val maxFade = round(sampleRate * 0.005).toInt()
        var lastEnd = 0
        for ((rawStart, rawEnd) in runs) {
            val begin = min(rawStart, sampleCount)
            val end = min(rawEnd, sampleCount)
            if (end <= begin) continue
            for (k in lastEnd until begin) signal[k] = 0.0
            val width = min(maxFade, (end - begin) / 4)
            if (width > 0) {
                for (w in 0 until width) {
                    val u = if (width > 1) w.toDouble() / (width - 1).toDouble() else 0.0
                    val s = sin(u * PI * 0.5)
                    val g = s * s
                    signal[begin + w] *= g
                    signal[end - 1 - w] *= g
                }
            }
            lastEnd = end
        }
        for (k in lastEnd until sampleCount) signal[k] = 0.0

        return FloatArray(sampleCount) { idx ->
            val v = signal[idx]
            if (v.isFinite()) v.toFloat() else 0f
        }
    }

    /**
     * Ports upstream `m27_bridge.py:1257-1264`: per-sample silence gate from `pressurePa`
     * smoothed with a 192-sample (4 ms @ 48 kHz) moving average.
     */
    fun buildPressureGate48k(
        pressurePa: FloatArray,
        stepSamples: Int,
        sampleCount: Int,
    ): FloatArray {
        if (sampleCount <= 0) return FloatArray(0)
        if (pressurePa.isEmpty()) return FloatArray(sampleCount) { 1f }
        val raw = FloatArray(sampleCount) { idx ->
            val frameIdx = (idx / stepSamples).coerceIn(0, pressurePa.lastIndex)
            ((pressurePa[frameIdx] - 2.0f) / 18.0f).coerceIn(0f, 1f)
        }
        if (sampleCount < 192) return raw

        val win = 192
        val halfLeft = (win - 1) / 2 // 95, matches np.convolve(..., mode='same')
        val prefix = DoubleArray(sampleCount + 1)
        for (k in 0 until sampleCount) {
            prefix[k + 1] = prefix[k] + raw[k].toDouble()
        }
        return FloatArray(sampleCount) { k ->
            val lo = (k - (win - 1 - halfLeft)).coerceAtLeast(0)
            val hi = (k + halfLeft).coerceAtMost(sampleCount - 1)
            val sum = prefix[hi + 1] - prefix[lo]
            (sum / win.toDouble()).toFloat().coerceIn(0f, 1f)
        }
    }

    /**
     * Ports upstream `_soft_limit_audio`: applies uniform gain and smooth tanh knee limiting
     * above `knee` up to `ceiling`.
     */
    fun softLimit(
        samples: FloatArray,
        gain: Double = 1.0,
        knee: Double = 0.85,
        ceiling: Double = 0.96,
    ): FloatArray {
        if (samples.isEmpty()) return samples
        val headroom = (ceiling - knee).coerceAtLeast(1e-4)
        return FloatArray(samples.size) { idx ->
            val raw = samples[idx].toDouble()
            val x = if (raw.isFinite()) raw * gain else 0.0
            val ax = abs(x)
            if (ax <= knee) {
                x.toFloat()
            } else {
                val excess = (ax - knee) / headroom
                val mag = knee + headroom * tanh(excess)
                (if (x >= 0.0) mag else -mag).toFloat()
            }
        }
    }
}
