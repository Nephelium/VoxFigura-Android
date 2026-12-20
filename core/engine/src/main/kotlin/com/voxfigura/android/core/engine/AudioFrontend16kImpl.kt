package com.voxfigura.android.core.engine

import com.voxfigura.android.core.domain.M33Contract
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure Kotlin/Float64 acoustic frontend matching upstream `browser-analysis-frontends.ts`
 * and `engine/onnx_frontends.py` for Mirror inversion (`Vox2Tract-Lite` / `Vox2Align-Lite`)
 * and Speaker Encoding (`Vox2Spk-Lite`).
 */
object AudioFrontend16kImpl {

    const val SAMPLE_RATE_16K = 16_000
    const val SAMPLE_RATE_24K = 24_000
    const val SAMPLE_RATE_48K = 48_000
    const val HOP_SAMPLES_16K = 320
    const val MAX_SPEAKER_REF_DURATION_SEC = 30.0

    /**
     * Center-crops a 16 kHz speaker reference waveform to at most [maxDurationSec] seconds,
     * matching upstream `onnx_frontends.load_audio_16k(..., allow_truncate=True)`.
     */
    fun trimCenteredMaxDuration16k(
        pcm16k: FloatArray,
        maxDurationSec: Double = MAX_SPEAKER_REF_DURATION_SEC,
    ): FloatArray {
        if (!maxDurationSec.isFinite() || maxDurationSec <= 0.0) return pcm16k
        val maxSamples = (maxDurationSec * SAMPLE_RATE_16K).roundToInt()
        if (maxSamples <= 0 || pcm16k.size <= maxSamples) return pcm16k
        val start = (pcm16k.size - maxSamples) / 2
        return pcm16k.copyOfRange(start, start + maxSamples)
    }
    private const val FFT_SIZE = 1024
    private const val WINDOW_LENGTH = 640
    private const val SPECTRUM_BINS = FFT_SIZE / 2 + 1
    private const val MEL_BANDS = 80
    const val VTLN_DEFAULT_BREAK_HZ = 1800.0
    const val VTLN_ALPHA_PHARYNX_MIN = 0.75
    const val VTLN_ALPHA_PHARYNX_MAX = 1.25
    const val VTLN_ALPHA_ORAL_MIN = 0.80
    const val VTLN_ALPHA_ORAL_MAX = 1.25
    const val VTLN_BREAK_HZ_MIN = 1000.0
    const val VTLN_BREAK_HZ_MAX = 3000.0
    val VTLN_MODES: Set<String> = setOf("off", "auto", "female", "female_low", "male")

    private val LOG_F0_MIN = ln(40.0)
    private val LOG_F0_MAX = ln(600.0)
    private val MEL_LOG_STEP = ln(6.4) / 27.0

    data class VtlnParams(
        val alphaPharynx: Double,
        val alphaOral: Double,
        val fBreakHz: Double,
        val f0P60Hz: Double?,
        val active: Boolean,
        val mode: String = "auto",
    )

    private data class BandRange(val start: Int, val end: Int, val count: Int)

    private class MelWeightRow(val start: Int, val weights: FloatArray)

    private class M33AcousticTables(
        val melWeights: Array<MelWeightRow>,
        val low: BandRange,
        val mid: BandRange,
        val sng: BandRange,
        val hi: BandRange,
    )

    private val M33_HANN_640 = FloatArray(WINDOW_LENGTH) { i ->
        (0.5 - 0.5 * cos((2.0 * PI * i) / (WINDOW_LENGTH - 1))).toFloat()
    }

    private val PERIODIC_HANN_640 = FloatArray(WINDOW_LENGTH) { i ->
        (0.5 - 0.5 * cos((2.0 * PI * i) / WINDOW_LENGTH)).toFloat()
    }

    private val M33_HTK_BASE_EDGES = DoubleArray(MEL_BANDS + 2) { i ->
        val mLo = 2595.0 * log10(1.0 + 40.0 / 700.0)
        val mHi = 2595.0 * log10(1.0 + 7600.0 / 700.0)
        val mel = mLo + ((mHi - mLo) * i) / (MEL_BANDS + 1)
        700.0 * (10.0.pow(mel / 2595.0) - 1.0)
    }

    private val SLANEY_MEL_WEIGHTS: Array<MelWeightRow> by lazy {
        val minMel = 40.0 * 3.0 / 200.0
        val maxMel = 15.0 + ln(7600.0 / 1000.0) / MEL_LOG_STEP
        val edges = DoubleArray(MEL_BANDS + 2) { i ->
            val mel = minMel + (maxMel - minMel) * i / (MEL_BANDS + 1)
            if (mel < 15.0) (200.0 / 3.0) * mel else 1000.0 * kotlin.math.exp(MEL_LOG_STEP * (mel - 15.0))
        }
        val binHz = SAMPLE_RATE_16K.toDouble() / FFT_SIZE.toDouble()
        Array(MEL_BANDS) { i ->
            val left = edges[i]
            val center = edges[i + 1]
            val right = edges[i + 2]
            val start = max(0, ceil(left / binHz).toInt())
            val end = min(SPECTRUM_BINS - 1, floor(right / binHz).toInt())
            val weights = if (end >= start) {
                FloatArray(end - start + 1) { j ->
                    val hz = (start + j) * binHz
                    val v = min((hz - left) / max(1e-9, center - left), (right - hz) / max(1e-9, right - center))
                    (max(0.0, v) * 2.0 / max(1e-9, right - left)).toFloat()
                }
            } else {
                FloatArray(0)
            }
            MelWeightRow(start, weights)
        }
    }

    /**
     * Float64 in-place Cooley-Tukey radix-2 FFT. `re.size` and `im.size` must be matching powers of 2.
     */
    fun fftRadix2(re: DoubleArray, im: DoubleArray, inverse: Boolean = false) {
        val n = re.size
        require(n == im.size && n > 0 && (n and (n - 1)) == 0) {
            "FFT arrays must match power-of-2 length, got ${re.size} and ${im.size}"
        }
        var j = 0
        for (i in 1 until n) {
            var bit = n ushr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit ushr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        val dir = if (inverse) 1.0 else -1.0
        var len = 2
        while (len <= n) {
            val half = len ushr 1
            val theta = dir * (2.0 * PI / len)
            val wStepRe = cos(theta)
            val wStepIm = sin(theta)
            var base = 0
            while (base < n) {
                var wRe = 1.0
                var wIm = 0.0
                for (k in 0 until half) {
                    val i0 = base + k
                    val i1 = i0 + half
                    val tRe = wRe * re[i1] - wIm * im[i1]
                    val tIm = wRe * im[i1] + wIm * re[i1]
                    re[i1] = re[i0] - tRe
                    im[i1] = im[i0] - tIm
                    re[i0] = re[i0] + tRe
                    im[i0] = im[i0] + tIm
                    val nextRe = wRe * wStepRe - wIm * wStepIm
                    wIm = wRe * wStepIm + wIm * wStepRe
                    wRe = nextRe
                }
                base += len
            }
            len = len shl 1
        }
        if (inverse) {
            val invN = 1.0 / n.toDouble()
            for (i in 0 until n) {
                re[i] *= invN
                im[i] *= invN
            }
        }
    }

    /**
     * Windowed-sinc anti-aliased mono resampler.
     */
    fun resampleMono(pcm: FloatArray, srcSr: Int, dstSr: Int): FloatArray {
        require(srcSr > 0 && dstSr > 0) { "Invalid sample rates $srcSr -> $dstSr" }
        if (pcm.isEmpty()) return FloatArray(0)
        if (srcSr == dstSr) return pcm.copyOf()

        val dstLen = max(1, ((pcm.size.toLong() * dstSr.toDouble()) / srcSr.toDouble()).roundToInt())
        val ratio = dstSr.toDouble() / srcSr.toDouble()
        val cutoff = min(1.0, ratio) * 0.92
        val halfTaps = if (ratio < 1.0) max(12, ceil(12.0 / ratio).toInt().coerceAtMost(48)) else 12
        val out = FloatArray(dstLen)
        val invSrc = srcSr.toDouble() / dstSr.toDouble()

        for (i in 0 until dstLen) {
            val center = i * invSrc
            val cInt = floor(center).toInt()
            val lo = cInt - halfTaps + 1
            val hi = cInt + halfTaps
            var acc = 0.0
            var wSum = 0.0
            for (n in lo..hi) {
                if (n < 0 || n >= pcm.size) continue
                val d = center - n
                val sinc = if (abs(d) < 1e-8) {
                    cutoff
                } else {
                    val x = PI * d * cutoff
                    sin(x) / (PI * d)
                }
                val u = d / (halfTaps + 1.0)
                val win = if (abs(u) >= 1.0) 0.0 else 0.54 + 0.46 * cos(PI * u)
                val w = sinc * win
                acc += pcm[n].toDouble() * w
                wSum += w
            }
            val sample = if (wSum > 1e-9) acc / wSum else pcm[cInt.coerceIn(0, pcm.lastIndex)].toDouble()
            out[i] = sample.toFloat()
        }
        return out
    }

    /**
     * Parses uncompressed RIFF/WAVE bytes (PCM 16-bit LE, PCM 24-bit LE, IEEE Float32 LE),
     * downmixing multi-channel audio to mono Float32 in [-1, 1].
     */
    fun decodeWavBytes(bytes: ByteArray): Pair<FloatArray, Int> {
        require(bytes.size >= 44) { "WAV 文件过小 (${bytes.size} bytes)" }
        fun readFourCc(off: Int): String =
            String(byteArrayOf(bytes[off], bytes[off + 1], bytes[off + 2], bytes[off + 3]), Charsets.US_ASCII)
        fun u16(off: Int): Int =
            (bytes[off].toInt() and 0xFF) or ((bytes[off + 1].toInt() and 0xFF) shl 8)
        fun u32(off: Int): Long =
            (bytes[off].toLong() and 0xFFL) or
                ((bytes[off + 1].toLong() and 0xFFL) shl 8) or
                ((bytes[off + 2].toLong() and 0xFFL) shl 16) or
                ((bytes[off + 3].toLong() and 0xFFL) shl 24)

        require(readFourCc(0) == "RIFF" && readFourCc(8) == "WAVE") {
            "仅支持标准 RIFF/WAVE 音频格式"
        }

        var audioFormat = -1
        var channels = 0
        var sampleRate = 0
        var bitsPerSample = 0
        var dataOffset = -1
        var dataSize = 0

        var cursor = 12
        while (cursor + 8 <= bytes.size) {
            val id = readFourCc(cursor)
            val chunkSize = u32(cursor + 4).toInt()
            val payloadStart = cursor + 8
            if (chunkSize < 0 || payloadStart + chunkSize > bytes.size) break
            when (id) {
                "fmt " -> {
                    require(chunkSize >= 16) { "WAV fmt 块不完整" }
                    audioFormat = u16(payloadStart)
                    channels = u16(payloadStart + 2)
                    sampleRate = u32(payloadStart + 4).toInt()
                    bitsPerSample = u16(payloadStart + 14)
                }
                "data" -> {
                    dataOffset = payloadStart
                    dataSize = chunkSize
                    break
                }
            }
            cursor = payloadStart + chunkSize + (chunkSize and 1)
        }

        require(audioFormat in setOf(1, 3)) { "仅支持未压缩 PCM 或 IEEE Float32 WAV (format=$audioFormat)" }
        require(channels >= 1 && sampleRate in 8000..192000) {
            "不支持的声道或采样率 (${channels}ch @ $sampleRate Hz)"
        }
        require(dataOffset >= 0 && dataSize > 0) { "WAV 缺少有效音频 data 块" }

        val bytesPerSample = bitsPerSample / 8
        require(
            (audioFormat == 1 && (bitsPerSample == 16 || bitsPerSample == 24)) ||
                (audioFormat == 3 && bitsPerSample == 32),
        ) {
            "不支持的位深: format=$audioFormat, bits=$bitsPerSample"
        }
        val frameBytes = channels * bytesPerSample
        val frameCount = dataSize / frameBytes
        require(frameCount > 0) { "WAV 音频帧数为 0" }

        val out = FloatArray(frameCount)
        val invCh = 1.0f / channels.toFloat()
        var pos = dataOffset
        for (i in 0 until frameCount) {
            var acc = 0.0f
            for (ch in 0 until channels) {
                val sample = when {
                    audioFormat == 1 && bitsPerSample == 16 -> {
                        val s = ((bytes[pos].toInt() and 0xFF) or (bytes[pos + 1].toInt() shl 8)).toShort()
                        s.toFloat() / 32768.0f
                    }
                    audioFormat == 1 && bitsPerSample == 24 -> {
                        val raw = (bytes[pos].toInt() and 0xFF) or
                            ((bytes[pos + 1].toInt() and 0xFF) shl 8) or
                            (bytes[pos + 2].toInt() shl 16)
                        raw.toFloat() / 8388608.0f
                    }
                    else -> {
                        val bits = (bytes[pos].toInt() and 0xFF) or
                            ((bytes[pos + 1].toInt() and 0xFF) shl 8) or
                            ((bytes[pos + 2].toInt() and 0xFF) shl 16) or
                            ((bytes[pos + 3].toInt() and 0xFF) shl 24)
                        java.lang.Float.intBitsToFloat(bits)
                    }
                }
                acc += if (sample.isFinite()) sample else 0f
                pos += bytesPerSample
            }
            out[i] = (acc * invCh).coerceIn(-1.0f, 1.0f)
        }
        return out to sampleRate
    }

    /**
     * Exact Kotlin counterpart of `estimate_fitch_giedd_vtln_np`.
     */
    fun estimateFitchGieddVtln(
        f0Hz: FloatArray,
        voiced: FloatArray,
        mode: String = "auto",
        alphaPharynx: Double? = null,
        alphaOral: Double? = null,
        fBreakHz: Double = VTLN_DEFAULT_BREAK_HZ,
    ): VtlnParams {
        val n = min(f0Hz.size, voiced.size)
        val valid = ArrayList<Double>(n)
        for (i in 0 until n) {
            val f = f0Hz[i].toDouble()
            if (voiced[i] > 0.5f && f.isFinite() && f in 65.0..500.0) {
                valid.add(f)
            }
        }
        val f0P60: Double? = if (valid.size >= 4) {
            valid.sort()
            percentileSorted(valid, 0.6)
        } else {
            null
        }
        val ap: Double
        val ao: Double
        val modeEff: String
        if (alphaPharynx != null || alphaOral != null) {
            ap = alphaPharynx ?: 1.0
            ao = alphaOral ?: 1.0
            modeEff = "custom"
        } else {
            val modeNorm = mode.trim().lowercase().ifEmpty { "auto" }
            require(modeNorm in VTLN_MODES) { "Unsupported vtln mode: $mode" }
            modeEff = modeNorm
            when (modeNorm) {
                "off", "male" -> {
                    ap = 1.0
                    ao = 1.0
                }
                "female" -> {
                    ap = 0.86
                    ao = 0.94
                }
                "female_low" -> {
                    ap = 0.91
                    ao = 0.96
                }
                else -> {
                    if (f0P60 == null || f0P60 <= 150.0) {
                        ap = 1.0
                        ao = 1.0
                    } else if (f0P60 <= 215.0) {
                        val u = (f0P60 - 150.0) / 65.0
                        val s = u * u * (3.0 - 2.0 * u)
                        ap = floor((1.0 - 0.14 * s) * 1e4 + 0.5) / 1e4
                        ao = floor((1.0 - 0.06 * s) * 1e4 + 0.5) / 1e4
                    } else {
                        val extra = min(1.0, (f0P60 - 215.0) / 55.0)
                        ap = floor((0.86 - 0.04 * extra) * 1e4 + 0.5) / 1e4
                        ao = floor((0.94 - 0.03 * extra) * 1e4 + 0.5) / 1e4
                    }
                }
            }
        }
        val active = abs(ap - 1.0) >= 1e-4 || abs(ao - 1.0) >= 1e-4
        return VtlnParams(
            alphaPharynx = ap,
            alphaOral = ao,
            fBreakHz = fBreakHz,
            f0P60Hz = f0P60?.let { floor(it * 10.0 + 0.5) / 10.0 },
            active = active,
            mode = modeEff,
        )
    }

    /**
     * Exact Kotlin counterpart of `extractM33Acoustic165` returning `(frames, FloatArray(frames * 165))`.
     */
    fun extractM33Acoustic165(
        samples16k: FloatArray,
        alphaPharynx: Double = 1.0,
        alphaOral: Double = 1.0,
        fBreakHz: Double = VTLN_DEFAULT_BREAK_HZ,
    ): Pair<Int, FloatArray> {
        val frames = samples16k.size / HOP_SAMPLES_16K
        if (frames <= 0) return 0 to FloatArray(0)
        val wavLen = frames * HOP_SAMPLES_16K
        val pad = 320
        val padRight = pad + 160
        val useReflect = wavLen > padRight
        val rawPadLen = wavLen + pad + padRight
        val endIdx = 160 + (frames - 1) * HOP_SAMPLES_16K + WINDOW_LENGTH
        val paddedLen = max(rawPadLen, endIdx)
        val padded = FloatArray(paddedLen)
        for (i in 0 until pad) {
            padded[i] = if (useReflect) samples16k[pad - i] else samples16k[0]
        }
        System.arraycopy(samples16k, 0, padded, pad, wavLen)
        for (i in 0 until padRight) {
            padded[pad + wavLen + i] = if (useReflect) samples16k[wavLen - 2 - i] else samples16k[wavLen - 1]
        }
        for (i in rawPadLen until paddedLen) {
            padded[i] = padded[rawPadLen - 1]
        }

        val tables = buildM33AcousticTables(alphaPharynx, alphaOral, fBreakHz)
        val logMel = FloatArray(frames * MEL_BANDS)
        val energy = FloatArray(frames)
        val specCues = FloatArray(frames * 4)
        val re = DoubleArray(FFT_SIZE)
        val im = DoubleArray(FFT_SIZE)
        val power = DoubleArray(SPECTRUM_BINS)

        fun bandLog(r: BandRange): Float {
            var s = 0.0
            for (k in r.start..r.end) s += power[k]
            return (ln(s / r.count.toDouble() + 1e-10) / 4.0).toFloat()
        }

        for (f in 0 until frames) {
            val start = 160 + f * HOP_SAMPLES_16K
            re.fill(0.0)
            im.fill(0.0)
            var sqSum = 0.0
            for (i in 0 until WINDOW_LENGTH) {
                val wv = padded[start + i].toDouble() * M33_HANN_640[i].toDouble()
                re[i] = wv
                sqSum += wv * wv
            }
            energy[f] = (ln(sqSum / WINDOW_LENGTH.toDouble() + 1e-10) / 4.0).toFloat()
            fftRadix2(re, im, inverse = false)
            for (k in 0 until SPECTRUM_BINS) {
                power[k] = re[k] * re[k] + im[k] * im[k]
            }
            val melBase = f * MEL_BANDS
            for (m in 0 until MEL_BANDS) {
                val row = tables.melWeights[m]
                var acc = 0.0
                for (j in row.weights.indices) {
                    acc += power[row.start + j] * row.weights[j].toDouble()
                }
                logMel[melBase + m] = ((ln(max(acc, 1e-10)) + 8.0) / 4.0).toFloat()
            }
            val bLow = bandLog(tables.low)
            val bMid = bandLog(tables.mid)
            val bSng = bandLog(tables.sng)
            val bHi = bandLog(tables.hi)
            val cBase = f * 4
            specCues[cBase] = bMid - bLow
            specCues[cBase + 1] = bSng - bLow
            specCues[cBase + 2] = bHi - bLow
            specCues[cBase + 3] = bHi - bMid
        }

        val bandMean = DoubleArray(MEL_BANDS)
        for (f in 0 until frames) {
            val melBase = f * MEL_BANDS
            for (m in 0 until MEL_BANDS) {
                bandMean[m] += logMel[melBase + m].toDouble()
            }
        }
        for (m in 0 until MEL_BANDS) bandMean[m] /= frames.toDouble()

        val eRef = quantileFloat(energy, 0.95)
        val acoustic165 = FloatArray(frames * 165)
        for (f in 0 until frames) {
            val outBase = f * 165
            val melBase = f * MEL_BANDS
            val prevBase = max(0, f - 1) * MEL_BANDS
            val nextBase = min(frames - 1, f + 1) * MEL_BANDS
            for (m in 0 until MEL_BANDS) {
                acoustic165[outBase + m] = (logMel[melBase + m] - bandMean[m]).toFloat()
                acoustic165[outBase + 80 + m] = when {
                    frames <= 1 -> 0f
                    f == 0 -> logMel[nextBase + m] - logMel[melBase + m]
                    f == frames - 1 -> logMel[melBase + m] - logMel[prevBase + m]
                    else -> 0.5f * (logMel[nextBase + m] - logMel[prevBase + m])
                }
            }
            acoustic165[outBase + 160] = energy[f] - eRef
            val cBase = f * 4
            acoustic165[outBase + 161] = specCues[cBase]
            acoustic165[outBase + 162] = specCues[cBase + 1]
            acoustic165[outBase + 163] = specCues[cBase + 2]
            acoustic165[outBase + 164] = specCues[cBase + 3]
        }
        return frames to acoustic165
    }

    /**
     * Exact Kotlin counterpart of `computeM33PitchCues`, returning `FloatArray(frames * 4)`:
     * `[log_f0_norm, voiced, ac1, ac2]`.
     */
    fun computeM33PitchCues(
        samples16k: FloatArray,
        f0PulseHz: FloatArray,
        voiced: FloatArray,
    ): FloatArray {
        val tCount = min(f0PulseHz.size, voiced.size)
        if (tCount <= 0) return FloatArray(0)
        val maxLag = 960
        val win = 480
        val halfWin = win / 2
        val padL = maxLag + halfWin
        val padR = maxLag + halfWin + HOP_SAMPLES_16K
        val baseLen = max(samples16k.size, tCount * HOP_SAMPLES_16K)
        val wPad = FloatArray(baseLen + padL + padR)
        System.arraycopy(samples16k, 0, wPad, padL, samples16k.size)

        val cues = FloatArray(tCount * 4)
        val x0 = DoubleArray(win)
        val x1 = DoubleArray(win)

        fun corrAt(centre: Int, lag: Int, n0: Double): Double {
            val start = centre + lag - halfWin
            var mean1 = 0.0
            for (i in 0 until win) {
                val v = wPad[start + i].toDouble()
                x1[i] = v
                mean1 += v
            }
            mean1 /= win.toDouble()
            var dot = 0.0
            var sq1 = 0.0
            for (i in 0 until win) {
                val c1 = x1[i] - mean1
                dot += x0[i] * c1
                sq1 += c1 * c1
            }
            val n1 = max(sqrt(sq1), 1e-7)
            return (dot / (n0 * n1)).coerceIn(-1.0, 1.0)
        }

        for (t in 0 until tCount) {
            val vBool = voiced[t] > 0.5f
            val rawF0 = f0PulseHz[t].toDouble()
            val f0Eff = (if (vBool && rawF0 > 1.0) rawF0 else 125.0)
                .coerceIn(M33Contract.F0_WIDE_MIN_HZ, M33Contract.F0_WIDE_MAX_HZ)
            val logF0 = if (vBool) {
                2.0 * (ln(f0Eff) - LOG_F0_MIN) / (LOG_F0_MAX - LOG_F0_MIN) - 1.0
            } else {
                0.0
            }

            var ac1 = 0.0
            var ac2 = 0.0
            if (vBool) {
                val centre = t * HOP_SAMPLES_16K + (HOP_SAMPLES_16K / 2) + padL
                val start0 = centre - halfWin
                var mean0 = 0.0
                for (i in 0 until win) {
                    val v = wPad[start0 + i].toDouble()
                    x0[i] = v
                    mean0 += v
                }
                mean0 /= win.toDouble()
                var sq0 = 0.0
                for (i in 0 until win) {
                    x0[i] -= mean0
                    sq0 += x0[i] * x0[i]
                }
                val n0 = max(sqrt(sq0), 1e-7)
                val lag1Raw = SAMPLE_RATE_16K.toDouble() / f0Eff
                val lag1Floor = floor(lag1Raw).toInt()
                val lag1Rounded = if (lag1Raw - lag1Floor == 0.5 && (lag1Floor and 1) == 0) {
                    lag1Floor
                } else {
                    lag1Raw.roundToInt()
                }
                val lag1 = lag1Rounded.coerceIn(13, maxLag)
                ac1 = corrAt(centre, lag1, n0)
                ac2 = if (lag1 * 2 <= maxLag) corrAt(centre, lag1 * 2, n0) else ac1
            }

            val base = t * 4
            cues[base] = logF0.toFloat()
            cues[base + 1] = if (vBool) 1.0f else 0.0f
            cues[base + 2] = ac1.toFloat()
            cues[base + 3] = ac2.toFloat()
        }
        return cues
    }

    /**
     * Exact Kotlin counterpart of `extract_cmn_logmel_spk` / `speakerLogMel50Hz`
     * returning `(frames, FloatArray(80 * frames))` in `[1, 80, frames]` layout for `Vox2Spk-Lite.onnx`.
     */
    fun extractSpeakerLogMel50Hz(samples16k: FloatArray): Pair<Int, FloatArray> {
        require(samples16k.isNotEmpty()) { "Audio samples must not be empty" }
        var sum = 0.0
        for (v in samples16k) sum += v.toDouble()
        val mean = (sum / samples16k.size.toDouble()).toFloat()
        var varAcc = 0.0
        val centered = FloatArray(samples16k.size) { i ->
            val d = samples16k[i] - mean
            varAcc += d * d
            d
        }
        val scale = sqrt((varAcc / samples16k.size.toDouble()) + 1e-7).toFloat()
        val source = if (scale > 1e-4f) FloatArray(centered.size) { centered[it] / scale } else centered

        val frames = max(1, source.size / HOP_SAMPLES_16K)
        val centerPad = (FFT_SIZE - HOP_SAMPLES_16K) / 2
        val windowStart = (FFT_SIZE - WINDOW_LENGTH) / 2
        val reflect = source.size > centerPad
        val re = DoubleArray(FFT_SIZE)
        val im = DoubleArray(FFT_SIZE)
        val power = DoubleArray(SPECTRUM_BINS)
        val logMel = FloatArray(MEL_BANDS * frames)

        for (frame in 0 until frames) {
            re.fill(0.0)
            im.fill(0.0)
            val offset = frame * HOP_SAMPLES_16K - centerPad + windowStart
            for (i in 0 until WINDOW_LENGTH) {
                var idx = offset + i
                if (reflect && idx < 0) idx = -idx
                if (reflect && idx >= source.size) idx = 2 * source.size - 2 - idx
                val s = if (idx in source.indices) source[idx] else 0f
                re[windowStart + i] = (s * PERIODIC_HANN_640[i]).toDouble()
            }
            fftRadix2(re, im, inverse = false)
            for (k in 0 until SPECTRUM_BINS) {
                power[k] = re[k] * re[k] + im[k] * im[k]
            }
            for (m in 0 until MEL_BANDS) {
                val row = SLANEY_MEL_WEIGHTS[m]
                var v = 0.0
                for (j in row.weights.indices) {
                    v += row.weights[j].toDouble() * power[row.start + j]
                }
                logMel[m * frames + frame] = ln(max(v, 1e-6)).toFloat()
            }
        }
        // Per-band cepstral mean normalization
        for (m in 0 until MEL_BANDS) {
            val base = m * frames
            var bandSum = 0.0
            for (f in 0 until frames) bandSum += logMel[base + f].toDouble()
            val bandMean = (bandSum / frames.toDouble()).toFloat()
            for (f in 0 until frames) logMel[base + f] -= bandMean
        }
        return frames to logMel
    }

    private fun warpVtlnFreqHz(freqHz: Double, alphaPharynx: Double, alphaOral: Double, fBreakHz: Double): Double {
        if (abs(alphaPharynx - 1.0) < 1e-4 && abs(alphaOral - 1.0) < 1e-4) return freqHz
        val sP = 1.0 / alphaPharynx
        val sO = 1.0 / alphaOral
        val yB = fBreakHz * sP
        val fHi = min(6500.0, fBreakHz + max(500.0, (7750.0 - yB) / max(sO, 0.5)))
        val yHi = yB + (fHi - fBreakHz) * sO
        val tailSlope = (7950.0 - yHi) / max(1.0, 7950.0 - fHi)
        val out = when {
            freqHz <= fBreakHz -> freqHz * sP
            freqHz <= fHi -> yB + (freqHz - fBreakHz) * sO
            else -> yHi + (freqHz - fHi) * tailSlope
        }
        return out.coerceIn(0.0, 7990.0)
    }

    private fun buildM33AcousticTables(
        alphaPharynx: Double,
        alphaOral: Double,
        fBreakHz: Double,
    ): M33AcousticTables {
        val isIdentity = abs(alphaPharynx - 1.0) < 1e-4 && abs(alphaOral - 1.0) < 1e-4
        val binHz = SAMPLE_RATE_16K.toDouble() / FFT_SIZE.toDouble()
        val edges = if (isIdentity) {
            M33_HTK_BASE_EDGES
        } else {
            DoubleArray(M33_HTK_BASE_EDGES.size) { warpVtlnFreqHz(M33_HTK_BASE_EDGES[it], alphaPharynx, alphaOral, fBreakHz) }
        }
        val mWeights = Array(MEL_BANDS) { i ->
            val lo = edges[i]
            val mid = edges[i + 1]
            val hi = edges[i + 2]
            val start = max(0, floor(lo / binHz).toInt())
            val end = min(SPECTRUM_BINS - 1, ceil(hi / binHz).toInt())
            val areaScale = 2.0 / max(hi - lo, 1e-6)
            val weights = FloatArray(max(0, end - start + 1)) { j ->
                val hz = (start + j) * binHz
                val up = (hz - lo) / max(mid - lo, 1e-6)
                val dn = (hi - hz) / max(hi - mid, 1e-6)
                (max(0.0, min(up, dn)) * areaScale).toFloat()
            }
            MelWeightRow(start, weights)
        }
        fun makeRange(loHz: Double, hiHz: Double): BandRange {
            var start = SPECTRUM_BINS
            var end = -1
            for (k in 0 until SPECTRUM_BINS) {
                val hz = k * binHz
                if (hz in loHz..hiHz) {
                    if (k < start) start = k
                    end = k
                }
            }
            return if (end < start) BandRange(0, -1, 1) else BandRange(start, end, max(1, end - start + 1))
        }
        val b1 = if (isIdentity) 40.0 else warpVtlnFreqHz(40.0, alphaPharynx, alphaOral, fBreakHz)
        val b2 = if (isIdentity) 400.0 else warpVtlnFreqHz(400.0, alphaPharynx, alphaOral, fBreakHz)
        val b3 = if (isIdentity) 2000.0 else warpVtlnFreqHz(2000.0, alphaPharynx, alphaOral, fBreakHz)
        val b4 = if (isIdentity) 4000.0 else warpVtlnFreqHz(4000.0, alphaPharynx, alphaOral, fBreakHz)
        val b5 = if (isIdentity) 7600.0 else warpVtlnFreqHz(7600.0, alphaPharynx, alphaOral, fBreakHz)
        return M33AcousticTables(
            melWeights = mWeights,
            low = makeRange(b1, b2),
            mid = makeRange(b2, b3),
            sng = makeRange(b3, b4),
            hi = makeRange(b4, b5),
        )
    }

    private fun percentileSorted(sorted: List<Double>, q: Double): Double {
        val pos = q * (sorted.size - 1)
        val lo = floor(pos).toInt()
        val hi = ceil(pos).toInt()
        return sorted[lo] + (sorted[hi] - sorted[lo]) * (pos - lo)
    }

    private fun quantileFloat(values: FloatArray, q: Double): Float {
        if (values.isEmpty()) return 0f
        val sorted = values.copyOf().also { it.sort() }
        val pos = q * (sorted.size - 1)
        val lo = floor(pos).toInt()
        val hi = ceil(pos).toInt()
        return (sorted[lo] + (sorted[hi] - sorted[lo]) * (pos - lo)).toFloat()
    }
}
