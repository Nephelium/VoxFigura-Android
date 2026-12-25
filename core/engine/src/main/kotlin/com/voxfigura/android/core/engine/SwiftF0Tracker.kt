package com.voxfigura.android.core.engine

import ai.onnxruntime.OnnxTensor
import com.voxfigura.android.core.domain.M33Contract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.FloatBuffer
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class SwiftF0Result(
    val f0Hz: FloatArray,
    val confidence: FloatArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SwiftF0Result) return false
        return f0Hz.contentEquals(other.f0Hz) && confidence.contentEquals(other.confidence)
    }

    override fun hashCode(): Int = 31 * f0Hz.contentHashCode() + confidence.contentHashCode()
}

data class SwiftF050HzResult(
    val frames: Int,
    val rawF0Hz: FloatArray,
    val interpolatedF0Hz: FloatArray,
    val voicedMask: FloatArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SwiftF050HzResult) return false
        return frames == other.frames &&
            rawF0Hz.contentEquals(other.rawF0Hz) &&
            interpolatedF0Hz.contentEquals(other.interpolatedF0Hz) &&
            voicedMask.contentEquals(other.voicedMask)
    }

    override fun hashCode(): Int {
        var result = frames
        result = 31 * result + rawF0Hz.contentHashCode()
        result = 31 * result + interpolatedF0Hz.contentHashCode()
        result = 31 * result + voicedMask.contentHashCode()
        return result
    }
}

/**
 * Bundled 135 KB SwiftF0 tracker running via `EngineSessionManager`.
 * Ready for live pitch / 5-level Chao tone estimation in Mirror tab.
 */
class SwiftF0Tracker(private val sessionManager: EngineSessionManager) {

    suspend fun estimatePitch(
        pcm16k: FloatArray,
        fMinHz: Float = M33Contract.F0_WIDE_MIN_HZ.toFloat(),
        fMaxHz: Float = 900f,
    ): SwiftF0Result = withContext(Dispatchers.Default) {
        require(pcm16k.isNotEmpty()) { "pcm16k must not be empty" }
        require(fMinHz.isFinite() && fMaxHz.isFinite() && fMinHz > 0f && fMaxHz > fMinHz) {
            "Invalid fMinHz=$fMinHz / fMaxHz=$fMaxHz"
        }
        val modelFile = sessionManager.swiftF0ModelFile()
        sessionManager.withSession(modelFile, intraOpThreads = 1) { env, session ->
            OnnxTensor.createTensor(
                env,
                FloatBuffer.wrap(pcm16k),
                longArrayOf(1L, pcm16k.size.toLong()),
            ).use { a ->
                OnnxTensor.createTensor(
                    env,
                    FloatBuffer.wrap(floatArrayOf(fMinHz)),
                    longArrayOf(),
                ).use { lo ->
                    OnnxTensor.createTensor(
                        env,
                        FloatBuffer.wrap(floatArrayOf(fMaxHz)),
                        longArrayOf(),
                    ).use { hi ->
                        val feeds = mapOf(
                            "audio" to a,
                            "fmin" to lo,
                            "fmax" to hi,
                        )
                        session.run(feeds).use { outputs ->
                            @Suppress("UNCHECKED_CAST")
                            val pitchDouble = (outputs[0].value as Array<DoubleArray>)[0]
                            @Suppress("UNCHECKED_CAST")
                            val confFloat = (outputs[1].value as Array<FloatArray>)[0]
                            SwiftF0Result(
                                f0Hz = FloatArray(pitchDouble.size) { pitchDouble[it].toFloat() },
                                confidence = confFloat,
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * Resamples SwiftF0 (hop = 256 samples @ 16 kHz) onto 50 Hz frames (`(t + 0.5) * 0.020 s`),
     * applying ±10 ms local RMS silence gating and log-F0 linear gap interpolation matching `extract_swift_f0_50hz`.
     */
    suspend fun estimatePitch50Hz(
        pcm16k: FloatArray,
        fMinHz: Float = 46.875f,
        fMaxHz: Float = 2093.75f,
    ): SwiftF050HzResult = withContext(Dispatchers.Default) {
        val targetFrames = max(1, pcm16k.size / AudioFrontend16kImpl.HOP_SAMPLES_16K)
        val raw = estimatePitch(pcm16k, fMinHz, fMaxHz)
        val nSrc = raw.f0Hz.size
        if (nSrc == 0) {
            val fallback = FloatArray(targetFrames) { 145f }
            return@withContext SwiftF050HzResult(targetFrames, FloatArray(targetFrames), fallback, FloatArray(targetFrames))
        }

        // SwiftF0 model hop is 256 samples @ 16 kHz
        val srcTimes = DoubleArray(nSrc) { (it + 0.5) * 256.0 / AudioFrontend16kImpl.SAMPLE_RATE_16K.toDouble() }
        val hzCorrected = raw.f0Hz.copyOf()
        correctHighOctaveDoubling(pcm16k, hzCorrected, fMinHz)
        val valid = BooleanArray(nSrc) { idx ->
            val hz = hzCorrected[idx]
            val conf = raw.confidence.getOrElse(idx) { 0f }
            hz.isFinite() && hz in fMinHz..fMaxHz && conf >= 0.45f
        }

        if (pcm16k.size >= 160) {
            val halfWin = 160
            val frameRms = DoubleArray(nSrc)
            var peakRms = 0.0
            for (i in 0 until nSrc) {
                val c = (srcTimes[i] * AudioFrontend16kImpl.SAMPLE_RATE_16K).roundToInt()
                val lo = max(0, c - halfWin)
                val hi = min(pcm16k.size, c + halfWin)
                if (hi > lo) {
                    var sq = 0.0
                    for (k in lo until hi) {
                        val s = pcm16k[k].toDouble()
                        sq += s * s
                    }
                    val rms = sqrt(sq / (hi - lo).toDouble())
                    frameRms[i] = rms
                    if (rms > peakRms) peakRms = rms
                }
            }
            if (peakRms > 1e-4) {
                val floorRms = max(0.004, peakRms * 0.035)
                var anyGated = false
                for (i in 0 until nSrc) {
                    if (valid[i] && frameRms[i] >= floorRms) {
                        anyGated = true
                        break
                    }
                }
                if (anyGated) {
                    for (i in 0 until nSrc) {
                        if (valid[i] && frameRms[i] < floorRms) valid[i] = false
                    }
                }
            }
        }

        // Drop tiny 1-2 frame isolated extreme octave-jump glitches (matching onnx_inference.py:381-399)
        val validVals = ArrayList<Float>(nSrc)
        for (i in 0 until nSrc) {
            if (valid[i]) validVals.add(hzCorrected[i])
        }
        if (validVals.size >= 4) {
            validVals.sort()
            val medF0 = validVals[validVals.size / 2]
            val cleaned = valid.copyOf()
            var idx = 0
            while (idx < nSrc) {
                if (!valid[idx]) {
                    idx++
                    continue
                }
                var end = idx
                while (end < nSrc && valid[end]) end++
                if (end - idx <= 2) {
                    var allOutlier = true
                    for (k in idx until end) {
                        val v = hzCorrected[k]
                        if (v <= medF0 * 2.4f && v >= medF0 / 2.4f) {
                            allOutlier = false
                            break
                        }
                    }
                    if (allOutlier) {
                        for (k in idx until end) cleaned[k] = false
                    }
                }
                idx = end
            }
            if (cleaned.any { it }) {
                System.arraycopy(cleaned, 0, valid, 0, nSrc)
            }
        }

        val voicedTimes = ArrayList<Double>()
        val voicedLogF0 = ArrayList<Double>()
        for (i in 0 until nSrc) {
            if (valid[i] && hzCorrected[i] > 1f) {
                voicedTimes.add(srcTimes[i])
                voicedLogF0.add(ln(hzCorrected[i].toDouble()))
            }
        }
        if (voicedTimes.isEmpty()) {
            val fallback = FloatArray(targetFrames) { 145f }
            return@withContext SwiftF050HzResult(targetFrames, FloatArray(targetFrames), fallback, FloatArray(targetFrames))
        }

        val raw50 = FloatArray(targetFrames)
        val interp50 = FloatArray(targetFrames)
        val voiced50 = FloatArray(targetFrames)

        var srcPtr = 0
        var vk = 0
        for (t in 0 until targetFrames) {
            val timeSec = (t + 0.5) * 0.020
            while (srcPtr + 1 < nSrc && kotlin.math.abs(srcTimes[srcPtr + 1] - timeSec) <= kotlin.math.abs(srcTimes[srcPtr] - timeSec)) {
                srcPtr++
            }
            val nearestIdx = srcPtr
            val bestDist = kotlin.math.abs(srcTimes[nearestIdx] - timeSec)
            val isVoiced = valid[nearestIdx] && bestDist <= 0.022
            voiced50[t] = if (isVoiced) 1f else 0f
            raw50[t] = if (isVoiced) hzCorrected[nearestIdx] else 0f

            while (vk + 1 < voicedTimes.size && voicedTimes[vk + 1] < timeSec) vk++
            val logHz = when {
                timeSec <= voicedTimes.first() -> voicedLogF0.first()
                vk + 1 >= voicedTimes.size -> voicedLogF0.last()
                else -> {
                    val t0 = voicedTimes[vk]
                    val t1 = voicedTimes[vk + 1]
                    val u = if (t1 > t0) ((timeSec - t0) / (t1 - t0)).coerceIn(0.0, 1.0) else 0.0
                    voicedLogF0[vk] * (1.0 - u) + voicedLogF0[vk + 1] * u
                }
            }
            interp50[t] = exp(logHz).toFloat().coerceIn(20f, 1200f)
        }
        SwiftF050HzResult(targetFrames, raw50, interp50, voiced50)
    }

    companion object {
        private const val MODEL_HOP_SAMPLES = 256
        private const val SR_16K = AudioFrontend16kImpl.SAMPLE_RATE_16K.toDouble()

        private fun dftMagnitude(windowed: DoubleArray, freqHz: Double): Double {
            val omega = (2.0 * Math.PI * freqHz) / SR_16K
            var re = 0.0
            var im = 0.0
            for (n in windowed.indices) {
                val angle = omega * n
                val x = windowed[n]
                re += x * cos(angle)
                im -= x * sin(angle)
            }
            return hypot(re, im)
        }

        private fun normAutocorrLag(centered: DoubleArray, lag: Int): Double {
            if (lag <= 0 || lag >= centered.size - 4) return 0.0
            var num = 0.0
            var e1 = 0.0
            var e2 = 0.0
            val n = centered.size - lag
            for (i in 0 until n) {
                val a = centered[i]
                val b = centered[i + lag]
                num += a * b
                e1 += a * a
                e2 += b * b
            }
            val denom = sqrt(e1 * e2)
            return if (denom > 1e-12) num / denom else 0.0
        }

        /**
         * Guard against SwiftF0 2x..6x harmonic octave-doubling above 600 Hz (e.g. 550 Hz -> 1102 Hz),
         * mirroring upstream `browser-swift-pitch.worker.ts::correctHighOctaveDoubling`.
         */
        internal fun correctHighOctaveDoubling(samples: FloatArray, hz: FloatArray, minHz: Float) {
            val halfWin = 512
            for (i in hz.indices) {
                val f = hz[i].toDouble()
                if (!f.isFinite() || f <= 600.0) continue
                val center = i * MODEL_HOP_SAMPLES + (MODEL_HOP_SAMPLES ushr 1)
                val lo = max(0, center - halfWin)
                val hi = min(samples.size, center + halfWin)
                val len = hi - lo
                if (len < 512) continue

                var mean = 0.0
                for (n in 0 until len) mean += samples[lo + n].toDouble()
                mean /= len.toDouble()

                val centered = DoubleArray(len)
                val windowed = DoubleArray(len)
                var energy = 0.0
                val invDenom = 1.0 / (len - 1).toDouble()
                for (n in 0 until len) {
                    val v = samples[lo + n].toDouble() - mean
                    centered[n] = v
                    energy += v * v
                    windowed[n] = v * 0.5 * (1.0 - cos(2.0 * Math.PI * n * invDenom))
                }
                if (energy < 1e-7) continue

                val carrierMag = dftMagnitude(windowed, f)
                if (carrierMag <= 1e-8) continue
                val carrierLag = (SR_16K / f).roundToInt()
                val carrierAc = normAutocorrLag(centered, carrierLag)

                for (order in 6 downTo 2) {
                    val fSub = f / order.toDouble()
                    if (fSub < minHz.toDouble()) continue
                    val subMag = max(
                        dftMagnitude(windowed, fSub * 0.99),
                        max(dftMagnitude(windowed, fSub), dftMagnitude(windowed, fSub * 1.01)),
                    )
                    if (subMag < 0.14 * carrierMag) continue
                    val lag = (SR_16K / fSub).roundToInt()
                    val subAc = max(
                        normAutocorrLag(centered, lag - 1),
                        max(normAutocorrLag(centered, lag), normAutocorrLag(centered, lag + 1)),
                    )
                    if (subAc >= 0.62 && subAc >= carrierAc - 0.12) {
                        hz[i] = fSub.toFloat()
                        break
                    }
                }
            }
        }
    }
}
