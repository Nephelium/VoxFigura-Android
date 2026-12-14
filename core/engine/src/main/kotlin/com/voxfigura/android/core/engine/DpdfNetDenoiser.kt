package com.voxfigura.android.core.engine

import ai.onnxruntime.OnnxTensor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * 48 kHz DPDFNet2 fricative-preserving speech enhancement matching upstream `browser-dpdfnet.ts`.
 * Uses an exact 960-point DFT decomposed into 15 interleaved 64-point radix-2 FFTs.
 */
class DpdfNetDenoiser(
    private val sessionManager: EngineSessionManager,
) {
    private val cosine960: DoubleArray by lazy {
        DoubleArray(WINDOW) { i -> cos(2.0 * PI * i.toDouble() / WINDOW.toDouble()) }
    }
    private val sine960: DoubleArray by lazy {
        DoubleArray(WINDOW) { i -> -sin(2.0 * PI * i.toDouble() / WINDOW.toDouble()) }
    }
    private val vorbisWindow: FloatArray by lazy {
        FloatArray(WINDOW) { i ->
            val inner = sin(PI * (i + 0.5) / WINDOW.toDouble())
            sin(0.5 * PI * inner * inner).toFloat()
        }
    }
    private val windowPower: DoubleArray by lazy {
        DoubleArray(WINDOW) { i ->
            val w = vorbisWindow[i].toDouble()
            w * w
        }
    }

    suspend fun isAvailable(): Boolean = sessionManager.resolvePackModelFile(MODEL_ID) != null

    suspend fun denoise48k(samples48k: FloatArray): FloatArray = withContext(Dispatchers.Default) {
        require(samples48k.isNotEmpty() && samples48k.all { it.isFinite() }) {
            "DPDFNet 需要非空且有限的 48 kHz 单声道音频"
        }
        val modelFile = sessionManager.resolvePackModelFile(MODEL_ID)
            ?: error("48 kHz 降噪包未安装 ($MODEL_ID)")

        sessionManager.withSession(modelFile, intraOpThreads = 2) { env, sess ->
            val md = sess.metadata.customMetadata
            val stateSize = md["state_size"]?.toIntOrNull() ?: error("DPDFNet 缺少 state_size 元数据")
            val erbInit = md["erb_norm_init"]?.split(',')?.mapNotNull { it.trim().toFloatOrNull() }
                ?: error("DPDFNet 缺少 erb_norm_init 元数据")
            val specInit = md["spec_norm_init"]?.split(',')?.mapNotNull { it.trim().toFloatOrNull() }
                ?: error("DPDFNet 缺少 spec_norm_init 元数据")
            require(stateSize > 0 && erbInit.size + specInit.size <= stateSize) {
                "DPDFNet 初始状态维度异常 ($stateSize)"
            }

            var stateArr = FloatArray(stateSize)
            for (i in erbInit.indices) stateArr[i] = erbInit[i]
            for (i in specInit.indices) stateArr[erbInit.size + i] = specInit[i]

            val frames = 1 + (samples48k.size + WINDOW) / HOP
            val size = (frames - 1) * HOP + WINDOW
            val output = DoubleArray(size)
            val norm = DoubleArray(size)
            val re = DoubleArray(WINDOW)
            val im = DoubleArray(WINDOW)
            val interRe = DoubleArray(WINDOW)
            val interIm = DoubleArray(WINDOW)
            val subRe = DoubleArray(SUB_FFT)
            val subIm = DoubleArray(SUB_FFT)
            val features = FloatArray(BINS * 2)

            fun dft960(inverse: Boolean) {
                for (r in 0 until RADIX) {
                    for (i in 0 until SUB_FFT) {
                        val idx = i * RADIX + r
                        subRe[i] = re[idx]
                        subIm[i] = if (inverse) -im[idx] else im[idx]
                    }
                    AudioFrontend16kImpl.fftRadix2(subRe, subIm, inverse = false)
                    System.arraycopy(subRe, 0, interRe, r * SUB_FFT, SUB_FFT)
                    System.arraycopy(subIm, 0, interIm, r * SUB_FFT, SUB_FFT)
                }
                val bins = if (inverse) WINDOW else BINS
                for (k in 0 until bins) {
                    val blockBin = k % SUB_FFT
                    var outRe = 0.0
                    var outIm = 0.0
                    for (r in 0 until RADIX) {
                        val phase = (k * r) % WINDOW
                        val index = r * SUB_FFT + blockBin
                        val c = cosine960[phase]
                        val s = sine960[phase]
                        outRe += interRe[index] * c - interIm[index] * s
                        outIm += interRe[index] * s + interIm[index] * c
                    }
                    re[k] = if (inverse) outRe / WINDOW.toDouble() else outRe
                    im[k] = if (inverse) -outIm / WINDOW.toDouble() else outIm
                }
            }

            val specShape = longArrayOf(1L, 1L, BINS.toLong(), 2L)
            val stateShape = longArrayOf(stateSize.toLong())

            for (frame in 0 until frames) {
                if (frame % 25 == 0) {
                    currentCoroutineContext().ensureActive()
                }
                val start = frame * HOP
                im.fill(0.0)
                for (i in 0 until WINDOW) {
                    val index = abs(start + i - HOP)
                    val sample = if (index < samples48k.size) samples48k[index] else 0f
                    val clamped = sample.coerceIn(-1.0f, 1.0f)
                    val pcm16 = kotlin.math.round(clamped * if (sample < 0f) 32768f else 32767f)
                    re[i] = (pcm16 / 32768f) * vorbisWindow[i].toDouble()
                }
                dft960(inverse = false)
                for (k in 0 until BINS) {
                    features[2 * k] = re[k].toFloat()
                    features[2 * k + 1] = im[k].toFloat()
                }

                var specT: OnnxTensor? = null
                var stateT: OnnxTensor? = null
                try {
                    specT = OnnxTensor.createTensor(env, FloatBuffer.wrap(features), specShape)
                    stateT = OnnxTensor.createTensor(env, FloatBuffer.wrap(stateArr), stateShape)
                    sess.run(mapOf("spec" to specT, "state_in" to stateT)).use { res ->
                        val specEVal = res.get("spec_e").orElse(null) as? OnnxTensor
                            ?: error("DPDFNet 缺少输出 spec_e")
                        val stateOutVal = res.get("state_out").orElse(null) as? OnnxTensor
                            ?: error("DPDFNet 缺少输出 state_out")

                        val specBuf = specEVal.floatBuffer
                        for (k in 0 until BINS) {
                            re[k] = specBuf.get(2 * k).toDouble()
                            im[k] = specBuf.get(2 * k + 1).toDouble()
                        }
                        stateOutVal.floatBuffer.get(stateArr)
                    }
                } finally {
                    runCatching { stateT?.close() }
                    runCatching { specT?.close() }
                }

                im[0] = 0.0
                im[HOP] = 0.0
                for (k in 1 until HOP) {
                    re[WINDOW - k] = re[k]
                    im[WINDOW - k] = -im[k]
                }
                dft960(inverse = true)
                for (i in 0 until WINDOW) {
                    output[start + i] += re[i] * vorbisWindow[i].toDouble()
                    norm[start + i] += windowPower[i]
                }
            }

            val cleanLen = min(samples48k.size, size - 2 * HOP - LATENCY_SAMPLES)
            val clean = FloatArray(samples48k.size)
            for (i in 0 until cleanLen) {
                val at = HOP + LATENCY_SAMPLES + i
                val d = norm[at]
                val v = if (d > 1e-12) (output[at] / d).toFloat() else 0f
                clean[i] = if (v.isFinite()) v.coerceIn(-1f, 1f) else 0f
            }
            clean
        }
    }

    private companion object {
        const val MODEL_ID = "DPDFNet.onnx"
        const val WINDOW = 960
        const val HOP = 480
        const val BINS = HOP + 1
        const val LATENCY_SAMPLES = 2 * WINDOW
        const val RADIX = 15
        const val SUB_FFT = WINDOW / RADIX
    }
}
