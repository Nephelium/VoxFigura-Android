package com.voxfigura.android.core.engine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.voxfigura.android.core.domain.ArticulatoryTrack50Hz
import com.voxfigura.android.core.domain.CoreSynthesisResult
import com.voxfigura.android.core.domain.IpaPhonetics32
import com.voxfigura.android.core.domain.M33Contract
import com.voxfigura.android.core.domain.PhoneSpan
import com.voxfigura.android.core.domain.SpeakerProfile
import com.voxfigura.android.core.domain.SynthesisStageTimings
import com.voxfigura.android.core.domain.SynthesisSyllableInput
import com.voxfigura.android.core.domain.VoqsPresetId
import com.voxfigura.android.core.nativedsp.NativeDspBridge
import com.voxfigura.android.core.nativedsp.V5NsfParamsNative
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

data class ProsodyTimelineEvent(
    val startSec: Double,
    val endSec: Double,
    val ipa: String,
    val sylText: String,
    val isSil: Boolean,
    val isClosure: Boolean,
    val isRelease: Boolean,
    val isAspiration: Boolean,
    val isVoiced: Boolean,
    val groupIdx: Int,
    val sylIdx: Int = -1,
    val f0Hz: Float = 165f,
)

data class ProsodyPredictionResult(
    val events: List<ProsodyTimelineEvent>,
    val f0Knots: List<Pair<Double, Float>>,
    val totalDurationSec: Double,
    val prosodyMs: Long,
    val jaAccentNative: Boolean = true,
)

object HighF0ModalGuard {
    const val START_HZ = 330f
    const val FULL_HZ = 390f
    const val CAP_HZ = 200.0
    const val TRACT_START_HZ = 330f
    const val TRACT_FULL_HZ = 420f
    const val TRACT_BRIDGE_MAX_FRAMES = 12

    fun weight(f0Hz: Float): Float {
        if (f0Hz <= START_HZ) return 0f
        val u = ((f0Hz - START_HZ) / (FULL_HZ - START_HZ)).coerceIn(0f, 1f)
        return 0.5f * (1f - cos(Math.PI * u).toFloat())
    }

    fun tractWeight(f0Hz: Float): Float {
        if (f0Hz <= TRACT_START_HZ) return 0f
        val u = ((f0Hz - TRACT_START_HZ) / max(1f, TRACT_FULL_HZ - TRACT_START_HZ)).coerceIn(0f, 1f)
        return 0.5f * (1f - cos(Math.PI * u).toFloat())
    }

    /**
     * Exact 1:1 mirror of upstream `keyframe_lite.py::_bridge_high_f0_for_tract_guard`.
     * Computes smooth local F0 (Hz) for supraglottal tract anchoring across short voiceless consonants
     * while treating explicitly VoQS/locked voiced frames as 0 Hz barriers.
     */
    fun bridgeHighF0ForTractGuard(
        f0Hz: FloatArray,
        voicedIn: FloatArray,
        unmarked: BooleanArray,
        maxBridgeFrames: Int = TRACT_BRIDGE_MAX_FRAMES,
    ): FloatArray {
        val n = min(f0Hz.size, min(voicedIn.size, unmarked.size))
        val f0Tract = FloatArray(n)
        if (n == 0) return f0Tract
        val voicedIdx = IntArray(n)
        var voicedCount = 0
        val f0VoicedVal = FloatArray(n)
        for (t in 0 until n) {
            val vVal = if (unmarked[t]) f0Hz[t] else 0f
            f0VoicedVal[t] = vVal
            if (voicedIn[t] > 0.5f) {
                voicedIdx[voicedCount++] = t
                f0Tract[t] = vVal
            }
        }
        if (voicedCount == 0) return f0Tract

        val maxSpan = 2 * maxBridgeFrames
        var rPtr = 0
        for (t in 0 until n) {
            if (voicedIn[t] > 0.5f) {
                while (rPtr < voicedCount && voicedIdx[rPtr] <= t) rPtr++
                continue
            }
            while (rPtr < voicedCount && voicedIdx[rPtr] < t) rPtr++
            val lPtr = rPtr - 1
            val hasL = lPtr >= 0
            val hasR = rPtr < voicedCount
            val lIdx = if (hasL) voicedIdx[lPtr] else -1
            val rIdx = if (hasR) voicedIdx[rPtr] else -1
            val dl = if (hasL) t - lIdx else maxBridgeFrames + 1
            val dr = if (hasR) rIdx - t else maxBridgeFrames + 1
            if (hasL && hasR && (rIdx - lIdx) <= maxSpan) {
                val alpha = (t - lIdx).toDouble() / (rIdx - lIdx).toDouble()
                f0Tract[t] = ((1.0 - alpha) * f0VoicedVal[lIdx].toDouble() + alpha * f0VoicedVal[rIdx].toDouble()).toFloat()
            } else if (hasL && dl <= maxBridgeFrames) {
                val plateau = min(8, maxBridgeFrames)
                val decay = if (dl <= plateau) {
                    1.0
                } else {
                    0.5 * (1.0 + cos(Math.PI * (dl - plateau).toDouble() / max(1, maxBridgeFrames - plateau).toDouble()))
                }
                f0Tract[t] = (f0VoicedVal[lIdx].toDouble() * decay).toFloat()
            } else if (hasR && dr <= maxBridgeFrames) {
                val plateau = min(8, maxBridgeFrames)
                val decay = if (dr <= plateau) {
                    1.0
                } else {
                    0.5 * (1.0 + cos(Math.PI * (dr - plateau).toDouble() / max(1, maxBridgeFrames - plateau).toDouble()))
                }
                f0Tract[t] = (f0VoicedVal[rIdx].toDouble() * decay).toFloat()
            }
        }
        return f0Tract
    }

    /**
     * Exact 1:1 mirror of upstream `keyframe_lite.py::_predict_ipa2tract_m33_modal_guarded` merge logic:
     * blends source dims (20..32) above 330..390 Hz and supraglottal tract geometry (0..19) above
     * 390..560 Hz using the shared 200 Hz modal-F0 pass while preserving explicit user tract / LH / VoQS locks.
     */
    fun mergeModalAndTractOutputs(
        outBaseNorm: FloatArray,
        outModalNorm: FloatArray,
        pinMask33: FloatArray,
        f0Hz: FloatArray,
        voicedIn: FloatArray,
        voLk50: FloatArray?,
        prLk50: FloatArray?,
        tractLk50Flat17: FloatArray?,
        anchor50: BooleanArray?,
        tCount: Int,
    ): FloatArray {
        val srcPinMax = FloatArray(tCount)
        val unmarked = BooleanArray(tCount)
        val tractEligible = BooleanArray(tCount)
        for (t in 0 until tCount) {
            val base = t * 33
            var maxSrcPin = 0f
            for (c in 21 until 33) {
                val p = pinMask33[base + c]
                if (p > maxSrcPin) maxSrcPin = p
            }
            srcPinMax[t] = maxSrcPin
            val freeVoAndAnchor = (voLk50 == null || voLk50[t] <= 1e-3f) &&
                (anchor50 == null || !anchor50[t])
            unmarked[t] = voicedIn[t] > 0.5f && maxSrcPin <= 0.05f && freeVoAndAnchor
            tractEligible[t] = !(voicedIn[t] > 0.5f && maxSrcPin > 0.05f) && freeVoAndAnchor
        }

        val merged = outBaseNorm.copyOf()
        for (t in 0 until tCount) {
            if (unmarked[t] && f0Hz[t] > START_HZ) {
                val wSrc = weight(f0Hz[t])
                val base = t * 33
                val prFree = pinMask33[base + 20] <= 0.05f && (prLk50 == null || prLk50[t] <= 1e-3f)
                val wPr = if (prFree) wSrc else 0f
                merged[base + 20] = (1f - wPr) * outBaseNorm[base + 20] + wPr * outModalNorm[base + 20]
                for (c in 21 until 33) {
                    merged[base + c] = (1f - wSrc) * outBaseNorm[base + c] + wSrc * outModalNorm[base + c]
                }
            }
        }

        val f0Tract = bridgeHighF0ForTractGuard(f0Hz, voicedIn, unmarked)
        val needTractGuard = (0 until tCount).any { t -> tractEligible[t] && f0Tract[t] > TRACT_START_HZ }
        if (needTractGuard) {
            for (t in 0 until tCount) {
                if (!tractEligible[t] || f0Tract[t] <= TRACT_START_HZ) continue
                val wTr = tractWeight(f0Tract[t])
                if (wTr <= 0f) continue
                val base = t * 33
                var lkMax = 0f
                if (tractLk50Flat17 != null) {
                    val lkOff = t * 17
                    for (c in 0 until 17) {
                        val lk = tractLk50Flat17[lkOff + c].coerceIn(0f, 1f)
                        if (lk > lkMax) lkMax = lk
                        val wDim = wTr * (1f - lk)
                        merged[base + c] = (1f - wDim) * outBaseNorm[base + c] + wDim * outModalNorm[base + c]
                    }
                } else {
                    for (c in 0 until 17) {
                        merged[base + c] = (1f - wTr) * outBaseNorm[base + c] + wTr * outModalNorm[base + c]
                    }
                }
                for (c in 17..18) {
                    val rootLocked = tractLk50Flat17 != null && pinMask33[base + c] > 0.05f && lkMax > 1e-3f
                    val freeRoot = if (rootLocked) 1f - lkMax else 1f
                    val wDim = wTr * freeRoot
                    merged[base + c] = (1f - wDim) * outBaseNorm[base + c] + wDim * outModalNorm[base + c]
                }
                if (pinMask33[base + 19] <= 0.05f) {
                    merged[base + 19] = (1f - wTr) * outBaseNorm[base + 19] + wTr * outModalNorm[base + 19]
                }
            }
        }
        return merged
    }
}

object AudioResampler2x {
    private val halfBandTaps: DoubleArray = buildHalfBandTaps()

    private fun besselI0(x: Double): Double {
        var sum = 1.0
        var term = 1.0
        val halfX = 0.5 * x
        for (k in 1..20) {
            term *= (halfX / k)
            sum += term * term
        }
        return sum
    }

    private fun buildHalfBandTaps(): DoubleArray {
        val halfLen = 16
        val beta = 5.5
        val denom = besselI0(beta)
        val taps = DoubleArray(halfLen * 2)
        var sum = 0.0
        for (idx in taps.indices) {
            val m = idx - halfLen
            val t = m + 0.5
            val sinc = sin(Math.PI * t) / (Math.PI * t)
            val normT = t / halfLen.toDouble()
            val arg = (1.0 - normT * normT).coerceAtLeast(0.0)
            val win = besselI0(beta * sqrt(arg)) / denom
            val w = sinc * win
            taps[idx] = w
            sum += w
        }
        for (idx in taps.indices) taps[idx] /= sum
        return taps
    }

    /**
     * Zero-phase 2x windowed-sinc upsampler from 24 kHz to 48 kHz with optional peak guard (<= 0.98).
     * Chunked/streaming pipelines pass `peakGuard = false` so per-chunk scaling never introduces
     * loudness steps across splice boundaries.
     */
    fun upsample24kTo48k(pcm24k: FloatArray, peakGuard: Boolean = true): FloatArray {
        if (pcm24k.isEmpty()) return FloatArray(0)
        val n = pcm24k.size
        val out = FloatArray(n * 2)
        val halfLen = halfBandTaps.size / 2
        var peak = 0f
        for (i in 0 until n) {
            val evenVal = pcm24k[i]
            out[2 * i] = evenVal
            if (peakGuard) peak = max(peak, abs(evenVal))

            var interp = 0.0
            for (k in halfBandTaps.indices) {
                val m = k - halfLen
                val srcIdx = (i - m).coerceIn(0, n - 1)
                interp += halfBandTaps[k] * pcm24k[srcIdx].toDouble()
            }
            val oddVal = interp.toFloat()
            out[2 * i + 1] = oddVal
            if (peakGuard) peak = max(peak, abs(oddVal))
        }
        if (peakGuard && peak > 0.98f) {
            val scale = 0.98f / peak
            for (i in out.indices) {
                out[i] *= scale
            }
        }
        return out
    }
}

data class StreamAudioChunk(
    val index: Int,
    val pcm48k: FloatArray,
    val startSample48k: Int,
    val coreStartSample48k: Int,
    val overlapLeftSamples: Int,
    val leftIsSilence: Boolean,
    val rightIsSilence: Boolean,
    val cutReason: String,
    val isFinal: Boolean,
)

/**
 * End-to-end on-device Core 1.0.0 M33 4-model synthesis pipeline:
 * Text2Prosody-Lite -> IPA2Tract-Lite (+ Tract2Area-Proxy + C++ qTA3 + VoQS Morph) ->
 * Tract2Vox-Lite (+ C++17 Float64 V5-TD-FIR / Wideband / LowCreak) -> VTL 2.4 25 fps Geometry.
 */
class CoreSynthesisPipeline(
    private val sessionManager: EngineSessionManager,
    private val poseBank: CanonicalM33PoseBank,
    private val vtlEngine: VtlGeometryEngine,
) {
    private val prosodyVocabLimitsCache = ConcurrentHashMap<String, Pair<Int, Int>>()

    private data class LogicalPhone(
        val ipa: String,
        val memberPhones: List<String>,
        val sylIdx: Int,
        val langId: Int,
        val toneId: Int,
        val isVowel: Boolean,
        val sylText: String,
        val isPunctBreakMinor: Boolean,
        val isPunctBreakMajor: Boolean,
        val sylPhonePos: Float,
        val swPos: Float,
        val phrasePos: Float,
        val uttPos: Float,
        val logUttSyls: Float,
        val logWordLen: Float,
        val punctCode: Int,
        val accentBreak: Boolean,
    )

    private data class TimelineEvent(
        val startSec: Double,
        val endSec: Double,
        val ipa: String,
        val sylText: String,
        val isSil: Boolean,
        val isClosure: Boolean,
        val isRelease: Boolean,
        val isAspiration: Boolean,
        val isVoiced: Boolean,
        val groupIdx: Int,
        val sylIdx: Int,
        val f0Hz: Float,
    )

    private data class ProsodyStageResult(
        val events: List<TimelineEvent>,
        val f0Knots: List<Pair<Double, Float>>,
        val totalDurationSec: Double,
        val prosodyMs: Long,
        val jaAccentNative: Boolean,
    )

    private data class DeferredPin(
        val startFrame: Int,
        val endFrame: Int,
        val target20: FloatArray,
        val pin20: FloatArray,
    )

    private data class DeferredSrcPin(
        val startFrame: Int,
        val endFrame: Int,
        val src13: FloatArray,
        val pin13: FloatArray,
    )

    private class ProsodyRawOutputs(
        val logDur: FloatArray,
        val f0St3: FloatArray,
        val voicedLogit: FloatArray,
        val pauseLogit: FloatArray,
        val logPauseDur: FloatArray,
    )

    private class VocoderRawOutputs(
        val lm: FloatArray,
        val dCos: FloatArray,
        val dSin: FloatArray,
        val fCos: FloatArray,
        val fSin: FloatArray,
        val nlm: FloatArray,
    )

    suspend fun synthesize(
        syllables: List<SynthesisSyllableInput>,
        speakerProfile: SpeakerProfile = SpeakerProfile.MALE_JD2,
        voqsPreset: VoqsPresetId = VoqsPresetId.MODAL,
        baseF0Hz: Float = speakerProfile.defaultBaseF0Hz,
        speedScale: Float = 1.0f,
        customSpeakerEmb: FloatArray? = null,
        onStage: ((String) -> Unit)? = null,
    ): CoreSynthesisResult = withContext(Dispatchers.Default) {
        require(NativeDspBridge.isAvailable) { "原生语音合成引擎库（Native DSP）未加载，请重新安装或重启应用" }
        require(syllables.isNotEmpty()) { "至少需要一个音节才可合成" }

        val tStart = System.currentTimeMillis()
        val prosodyModel = requireModelFile(MODEL_PROSODY)
        val ipa2TractModel = requireModelFile(MODEL_IPA2TRACT)
        val tract2AreaModel = requireModelFile(MODEL_TRACT2AREA)
        val tract2VoxModel = requireModelFile(MODEL_TRACT2VOX)

        onStage?.invoke("正在预测韵律与基频轮廓 (Text2Prosody)…")
        val prosody = runProsodyStage(
            modelFile = prosodyModel,
            syllables = syllables,
            baseF0Hz = baseF0Hz.coerceIn(55f, 450f),
            speedScale = speedScale.coerceIn(0.4f, 2.0f),
            pitchScale = 1.35f,
            toneSandhi = true,
            splitStopsForDirectSynth = true,
        )

        onStage?.invoke("正在求解协同构音与声门轨迹 (IPA2Tract + qTA3)…")
        val tArt0 = System.currentTimeMillis()
        val track50 = runArticulationStage(
            ipa2TractFile = ipa2TractModel,
            tract2AreaFile = tract2AreaModel,
            prosody = prosody,
            voqsPreset = voqsPreset,
        )
        val artMs = System.currentTimeMillis() - tArt0

        onStage?.invoke("正在神经声码器合成 24 kHz 语音 (Tract2Vox V5)…")
        val tVoc0 = System.currentTimeMillis()
        val pcm24k = WavCodec.applyAudioGain(
            runVocoderStage(
                tract2VoxFile = tract2VoxModel,
                track50 = track50,
                speakerProfile = speakerProfile,
                customSpeakerEmb = customSpeakerEmb,
            ),
            "peak",
        )
        val vocMs = System.currentTimeMillis() - tVoc0

        onStage?.invoke("正在重建 VTL 2.4 正中矢状面声道轨迹…")
        val tGeo0 = System.currentTimeMillis()
        val frames25fps = vtlEngine.evalTrack25fps(track50)
        val geoMs = System.currentTimeMillis() - tGeo0

        val totalMs = System.currentTimeMillis() - tStart
        CoreSynthesisResult(
            pcm24k = pcm24k,
            sampleRateHz = M33Contract.SAMPLE_RATE_24K,
            track50Hz = track50,
            tractFrames25fps = frames25fps,
            timings = SynthesisStageTimings(
                prosodyMs = prosody.prosodyMs,
                articulationMs = artMs,
                vocoderMs = vocMs,
                geometryMs = geoMs,
                totalMs = totalMs,
            ),
            usedNeuralModels = true,
        )
    }

    fun finishSynthesis48k(pcm24k: FloatArray): FloatArray = AudioResampler2x.upsample24kTo48k(pcm24k)

    suspend fun lookupIpaDefaultPoses(symbols: List<String>): Map<String, FloatArray> {
        val out = LinkedHashMap<String, FloatArray>(symbols.size)
        for (raw in symbols) {
            val sym = raw.trim()
            if (sym.isEmpty()) continue
            val norm = poseBank.lookupPoseNorm(sym)
            out[sym] = M33Contract.denormalizeM33(norm)
        }
        return out
    }

    @JvmName("lookupIpaDefaultPosesWithClosure")
    suspend fun lookupIpaDefaultPoses(phones: List<Pair<String, Boolean>>): Map<String, FloatArray> {
        val out = LinkedHashMap<String, FloatArray>(phones.size)
        for ((raw, isClosure) in phones) {
            val sym = raw.trim()
            if (sym.isEmpty()) continue
            val norm = poseBank.lookupPoseNorm(sym, isClosure = isClosure)
            val key = if (isClosure) "$sym#closure" else sym
            out[key] = M33Contract.denormalizeM33(norm)
        }
        return out
    }

    suspend fun predictProsodyApi(
        syllables: List<SynthesisSyllableInput>,
        baseF0Hz: Float = 165f,
        speedScale: Float = 1.0f,
        pitchScale: Float = 1.35f,
        toneSandhi: Boolean = true,
        uttPunctOverride: Int? = null,
        sourceText: String = "",
    ): ProsodyPredictionResult = withContext(Dispatchers.Default) {
        require(syllables.isNotEmpty()) { "至少需要一个音节才可预测韵律" }
        val prosodyModel = requireModelFile(MODEL_PROSODY)
        val stage = runProsodyStage(
            modelFile = prosodyModel,
            syllables = syllables,
            baseF0Hz = baseF0Hz.coerceIn(55f, 450f),
            speedScale = speedScale.coerceIn(0.4f, 2.0f),
            pitchScale = pitchScale.coerceIn(0.5f, 2.5f),
            toneSandhi = toneSandhi,
            splitStopsForDirectSynth = false,
            uttPunctOverride = uttPunctOverride,
            sourceText = sourceText,
        )
        ProsodyPredictionResult(
            events = stage.events.map { ev ->
                ProsodyTimelineEvent(
                    startSec = ev.startSec,
                    endSec = ev.endSec,
                    ipa = ev.ipa,
                    sylText = ev.sylText,
                    isSil = ev.isSil,
                    isClosure = ev.isClosure,
                    isRelease = ev.isRelease,
                    isAspiration = ev.isAspiration,
                    isVoiced = ev.isVoiced,
                    groupIdx = ev.groupIdx,
                    sylIdx = ev.sylIdx,
                    f0Hz = ev.f0Hz,
                )
            },
            f0Knots = stage.f0Knots,
            totalDurationSec = stage.totalDurationSec,
            prosodyMs = stage.prosodyMs,
            jaAccentNative = stage.jaAccentNative,
        )
    }

    /**
     * Faithfully ports upstream `apply_annotation_trajectory` (`keyframe_lite.py:650-2174`)
     * for `/api/vtl/synthesize` and `/api/vtl/synthesize-stream`: runs IPA2Tract-Lite on
     * annotated/arranged spans while strictly preserving caller F0 pitch contours, timing,
     * pressure, VoQS presets, and reference inpaint anchors.
     */
    suspend fun solveAnnotationTrajectory(
        req: AnnotationTrajectoryRequest,
    ): AnnotationTrajectoryResult = withContext(Dispatchers.Default) {
        val t0 = System.currentTimeMillis()
        val nIn = req.tractFrames19.size
        val maxFrames = 60 * req.stepHz
        if (nIn < 1) {
            throw IllegalArgumentException("协同构音控制轨为空（0 帧），请先编译有效文本或选择非空音段后重试")
        }
        if (nIn > maxFrames) {
            val durS = String.format(java.util.Locale.US, "%.1f", nIn.toDouble() / req.stepHz.toDouble())
            throw IllegalArgumentException(
                "单次协同构音请求超出 60 秒单窗上限（当前 $nIn 帧 @ ${req.stepHz} Hz，约 $durS 秒；上限 $maxFrames 帧）。请缩短片段、在时间轴框选 60 秒以内范围，或由工作台自动分段合成。",
            )
        }
        require(req.f0Hz.size == nIn && req.pressurePa.size == nIn) {
            "tract_frames / f0_hz / pressure_pa 长度必须一致 ($nIn, ${req.f0Hz.size}, ${req.pressurePa.size})"
        }
        val indices17 = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 16, 17, 18)

        // Non-neural general fallback (direct tract_frames / reference playback at arbitrary step_hz)
        if (!req.predictArticulation || req.spans.isEmpty()) {
            val activeTrills = if (req.trillModulated) emptyList() else resolveTrillSpansFromRequest(req)
            val tractEff = if (activeTrills.isNotEmpty() && req.stepHz >= 200) {
                TrillModulator.applyTrillToTract19(req.tractFrames19, activeTrills, req.stepHz.toDouble())
            } else {
                req.tractFrames19
            }
            val n50 = max(1, (req.sampleCount + 959) / 960)
            val sampleIdx50 = IntArray(n50)
            val rawM27Pa50 = FloatArray(n50 * 27)
            val manRoot50 = BooleanArray(n50)
            val rootTrx50 = FloatArray(n50)
            val rootTry50 = FloatArray(n50)
            val lh50 = FloatArray(n50)

            for (t50 in 0 until n50) {
                val srcPos = ((t50 + 0.5) / 50.0 * req.stepHz.toDouble() - 0.5).coerceIn(0.0, (nIn - 1).toDouble())
                sampleIdx50[t50] = srcPos.roundToInt().coerceIn(0, nIn - 1)
                val i0 = srcPos.toInt().coerceIn(0, nIn - 1)
                val i1 = min(nIn - 1, i0 + 1)
                val w = (srcPos - i0).toFloat()

                val tRow0 = tractEff[i0]
                val tRow1 = tractEff[i1]
                val mBase = t50 * 27
                for (k in 0 until 17) {
                    val col = indices17[k]
                    val v0 = tRow0.getOrElse(col) { M33Contract.REST_M33_PHYS[k] }
                    val v1 = tRow1.getOrElse(col) { v0 }
                    rawM27Pa50[mBase + k] = v0 + w * (v1 - v0)
                }
                rootTrx50[t50] = (tRow0.getOrElse(14) { -1.8f }) + w * ((tRow1.getOrElse(14) { -1.8f }) - (tRow0.getOrElse(14) { -1.8f }))
                rootTry50[t50] = (tRow0.getOrElse(15) { -2.4f }) + w * ((tRow1.getOrElse(15) { -2.4f }) - (tRow0.getOrElse(15) { -2.4f }))
                manRoot50[t50] = req.manualRootFrames?.getOrNull(i0) ?: false

                val lh0 = req.larynxHeightFrames?.getOrNull(i0) ?: 0f
                val lh1 = req.larynxHeightFrames?.getOrNull(i1) ?: lh0
                lh50[t50] = (lh0 + w * (lh1 - lh0)).coerceIn(-1f, 1f)

                val f0_0 = req.f0Hz[i0]
                val f0_1 = req.f0Hz[i1]
                rawM27Pa50[mBase + 17] = (f0_0 + w * (f0_1 - f0_0)).coerceIn(1e-3f, 3200f)

                val pr0 = req.pressurePa[i0]
                val pr1 = req.pressurePa[i1]
                val prPa = (pr0 + w * (pr1 - pr0)).coerceIn(0f, 1600f)
                rawM27Pa50[mBase + 18] = prPa

                val g0 = req.glottisFrames8.getOrNull(i0)
                val g1 = req.glottisFrames8.getOrNull(i1) ?: g0
                if (g0 != null && g0.size >= 7) {
                    for (c in 0 until 7) {
                        val gv0 = g0[c]
                        val gv1 = g1?.getOrNull(c) ?: gv0
                        rawM27Pa50[mBase + 19 + c] = gv0 + w * (gv1 - gv0)
                    }
                    val sh0 = if (g0.size >= 8) g0[7] else req.shimmer
                    val sh1 = if (g1 != null && g1.size >= 8) g1[7] else req.shimmer
                    rawM27Pa50[mBase + 26] = sh0 + w * (sh1 - sh0)
                } else {
                    rawM27Pa50[mBase + 21] = 0.02f
                    rawM27Pa50[mBase + 22] = 1.222f
                    rawM27Pa50[mBase + 24] = 0.15f
                    rawM27Pa50[mBase + 26] = req.shimmer
                }
                if (prPa > 0f) {
                    if (req.flutter > 0f) rawM27Pa50[mBase + 25] = max(rawM27Pa50[mBase + 25], req.flutter)
                    if (req.shimmer > 0f) rawM27Pa50[mBase + 26] = max(rawM27Pa50[mBase + 26], req.shimmer)
                }
            }

            val lifted = M33Contract.m27PaToM33PhysBatch(rawM27Pa50, n50)
            val m33Out = lifted.m33PhysFlat.copyOf()
            val f0Out = lifted.f0Hz.copyOf()
            val vOut = lifted.voiced.copyOf()

            val refArr = req.referenceM33Phys50hz
            if (refArr != null && refArr.size == n50 && !req.referenceInpaint) {
                for (t in 0 until n50) {
                    System.arraycopy(refArr[t], 0, m33Out, t * 33, 33)
                    req.referenceM33F0_50hz?.getOrNull(t)?.let { f0Out[t] = it }
                    req.referenceM33Voiced50hz?.getOrNull(t)?.let { vOut[t] = it.coerceIn(0f, 1f) }
                }
            } else {
                for (t in 0 until n50) {
                    val base = t * 33
                    if (manRoot50[t]) {
                        m33Out[base + 17] = rootTrx50[t]
                        m33Out[base + 18] = rootTry50[t]
                    }
                    if (abs(lh50[t]) > 1e-3f) m33Out[base + 19] = lh50[t]
                }
            }

            if (req.spans.isNotEmpty() && (req.hasSegmentEdits || !req.bellModulated)) {
                applyBellOverlaysTo50Hz(m33Out, f0Out, req.spans, nIn, sampleIdx50)
            }

            applyVoqsOverlays50hz(n50, m33Out, vOut, req.voqsSource14_50hz, req.voqsHyDelta50hz, null, req.shimmer, req.flutter)
            for (t in 0 until n50) {
                val base = t * 33
                if (rawM27Pa50[t * 27 + 18] <= 0f) {
                    m33Out[base + 20] = 0f
                    m33Out[base + 30] = 0f
                    vOut[t] = 0f
                }
                for (j in 0 until 33) m33Out[base + j] = m33Out[base + j].coerceIn(M33Contract.M33_MIN[j], M33Contract.M33_MAX[j])
            }
            return@withContext AnnotationTrajectoryResult(
                track50 = ArticulatoryTrack50Hz(n50, m33Out, f0Out, vOut),
                articulationMs = 0L,
                usedIpa2Tract = false,
                pressurePa200 = req.pressurePa.copyOf(),
            )
        }

        // Neural coarticulated trajectory via IPA2Tract-Lite (exact upstream keyframe_lite.py parity)
        require(req.stepHz == 200) { "协同构音需要 200 Hz 控制轨 (got ${req.stepHz})" }
        val ipa2TractFile = requireModelFile(MODEL_IPA2TRACT)
        val tract2AreaFile = sessionManager.resolvePackModelFile(MODEL_TRACT2AREA)
        val size = nIn
        val sample = IntArray((size + 3) / 4) { t -> min(t * 4 + 2, size - 1) }
        val n50 = sample.size
        val frameT50 = DoubleArray(n50) { t -> (t * 4 + 2).toDouble() / 200.0 }

        // Lift 50 Hz user/VoQS authored controls onto M33
        val rawM27Pa200 = FloatArray(size * 27)
        val manRoot200 = BooleanArray(size) { i -> req.manualRootFrames?.getOrNull(i) ?: false }
        val lh200 = FloatArray(size) { i -> (req.larynxHeightFrames?.getOrNull(i) ?: 0f).coerceIn(-1f, 1f) }
        for (i in 0 until size) {
            val tr = req.tractFrames19[i]
            val off = i * 27
            for (k in 0 until 17) rawM27Pa200[off + k] = tr[indices17[k]]
            rawM27Pa200[off + 17] = req.f0Hz[i].coerceIn(1e-3f, 3200f)
            rawM27Pa200[off + 18] = req.pressurePa[i].coerceIn(0f, 1600f)
            val g = req.glottisFrames8.getOrNull(i)
            if (g != null && g.size >= 7) {
                for (c in 0 until 7) rawM27Pa200[off + 19 + c] = g[c]
                rawM27Pa200[off + 26] = if (g.size >= 8) g[7] else req.shimmer
            } else {
                rawM27Pa200[off + 21] = 0.02f
                rawM27Pa200[off + 22] = 1.222f
                rawM27Pa200[off + 24] = 0.15f
                rawM27Pa200[off + 26] = req.shimmer
            }
            if (rawM27Pa200[off + 18] > 0f) {
                if (req.flutter > 0f) rawM27Pa200[off + 25] = max(rawM27Pa200[off + 25], req.flutter)
                if (req.shimmer > 0f) rawM27Pa200[off + 26] = max(rawM27Pa200[off + 26], req.shimmer)
            }
        }
        val rawM27Pa50 = FloatArray(n50 * 27)
        for (t in 0 until n50) {
            System.arraycopy(rawM27Pa200, sample[t] * 27, rawM27Pa50, t * 27, 27)
        }
        val lifted50 = M33Contract.m27PaToM33PhysBatch(rawM27Pa50, n50)
        val rawM33Phys50 = lifted50.m33PhysFlat
        val rawF0_50 = lifted50.f0Hz
        val rawV_50 = lifted50.voiced

        val voqsS14Mask50 = BooleanArray(n50)
        if (req.voqsSource14_50hz != null) {
            for (t in 0 until min(n50, req.voqsSource14_50hz.size)) {
                val s14 = req.voqsSource14_50hz[t] ?: continue
                if (s14.size < 14) continue
                voqsS14Mask50[t] = true
                for (c in 0 until 13) rawM33Phys50[t * 33 + 20 + c] = s14[c]
                rawM33Phys50[t * 33 + 19] = s14[13]
                val prS = s14[0]
                val raS = s14[5]
                rawV_50[t] = when {
                    prS <= 30f || raS <= 0f -> 0f
                    raS < 0.08f -> raS / 0.08f
                    else -> 1f
                }
            }
        }
        for (t in 0 until n50) {
            val s = sample[t]
            if (manRoot200[s]) {
                rawM33Phys50[t * 33 + 17] = req.tractFrames19[s][14]
                rawM33Phys50[t * 33 + 18] = req.tractFrames19[s][15]
            }
            if (abs(lh200[s]) > 1e-3f) {
                rawM33Phys50[t * 33 + 19] = lh200[s]
            }
        }
        val rawM33Norm50 = normalizeFlat(rawM33Phys50, n50)

        // Locks, masks, reference inpaint collar, bell overlays
        val locks200 = FloatArray(size * 27)
        val silenceMask200 = BooleanArray(size)
        val nasalMask200 = BooleanArray(size)
        val oralStopVelic200 = BooleanArray(size)
        val bellVoOverride200 = BooleanArray(size)
        val protectedWeights200 = FloatArray(size)
        val keepRef200: FloatArray? = if (req.referenceInpaint && req.inpaintSpans.isNotEmpty()) {
            FloatArray(size) { 1f }.also { arr ->
                val bufFrames = 10
                for ((iaRaw, ibRaw) in req.inpaintSpans) {
                    val ia = iaRaw.coerceIn(0, size)
                    val ib = ibRaw.coerceIn(ia, size)
                    if (ib <= ia) continue
                    for (k in ia until ib) arr[k] = 0f
                    val leftStart = max(0, ia - bufFrames)
                    val spanL = ia - leftStart
                    if (spanL > 0) {
                        for (k in 0 until spanL) {
                            val u = (spanL - k).toDouble() / (spanL + 1).toDouble()
                            arr[leftStart + k] = min(arr[leftStart + k], (0.5 * (1.0 - cos(PI * u))).toFloat())
                        }
                    }
                    val rightEnd = min(size, ib + bufFrames)
                    val spanR = rightEnd - ib
                    if (spanR > 0) {
                        for (k in 0 until spanR) {
                            val u = (k + 1).toDouble() / (spanR + 1).toDouble()
                            arr[ib + k] = min(arr[ib + k], (0.5 * (1.0 - cos(PI * u))).toFloat())
                        }
                    }
                }
            }
        } else {
            null
        }
        val useRefInpaint = keepRef200 != null && keepRef200.any { it < 0.99f }

        val trillSpans = ArrayList<TrillSpanInput>()
        val autoCollectTrills = !req.trillModulated && req.trillSpans.isEmpty()
        if (!req.trillModulated) {
            trillSpans.addAll(req.trillSpans)
        }
        val useCustomPose = req.poseSource in setOf("custom", "stored")
        val hasPoseTargets = req.spans.any { it.poseTarget19 != null }
        val customSpan200 = BooleanArray(size)
        val refCovered200 = BooleanArray(size)
        val visualAllowSpans = BooleanArray(req.spans.size)

        for ((spanIdx, span) in req.spans.withIndex()) {
            val a = span.startFrame.coerceIn(0, size)
            val b = span.endFrame.coerceIn(a, size)
            val role = span.phase
            val silent = role == "silence" || span.ipa == "sil"
            val isRefAnchorSpan = useRefInpaint && span.referenceAnchor
            if (span.referenceAnchor && a < b) {
                for (k in a until b) refCovered200[k] = true
            }
            val spanUsesCustom = useCustomPose && (span.poseTarget19 != null || !hasPoseTargets)
            if (spanUsesCustom && a < b) {
                for (k in a until b) customSpan200[k] = true
            }
            visualAllowSpans[spanIdx] = !silent && !spanUsesCustom && !span.locked && !span.poseProtected && !isRefAnchorSpan
            val canonSpanIpa = if (silent) "sil" else IpaPhonetics32.canonicalizeAffricateIpa(IpaPhonetics32.stripIpaToneMarks(span.ipa))
            val nfdSpanIpa = if (silent) "sil" else IpaPhonetics32.nfd(canonSpanIpa)
            val spanIgnored = if (silent) emptySet() else IpaPhonetics32.computeIgnoredDiacritics(nfdSpanIpa)
            if (autoCollectTrills && !silent && role !in setOf("closure", "aspiration")) {
                val rawTr = span.trill?.takeIf { it.isNotBlank() } ?: canonSpanIpa
                if (TrillModulator.resolveTrillPlace(rawTr) != null && b > a) {
                    trillSpans.add(TrillSpanInput(a.toDouble() / 200.0, b.toDouble() / 200.0, rawTr))
                }
            }
            val hasBellEdit = span.m27Target.isNotEmpty() || span.m27Delta.isNotEmpty() ||
                span.t19Target.isNotEmpty() || span.t19Delta.isNotEmpty()
            if (hasBellEdit && a < b && (7 in span.m27Target || 7 in span.m27Delta)) {
                for (k in a until b) bellVoOverride200[k] = true
            }
            if (span.poseProtected && !silent && a < b) {
                val pStart = span.protectedPhoneStartSmp ?: span.startSample
                val pEnd = span.protectedPhoneEndSmp ?: span.endSample
                val pRel = span.protectedPhoneReleaseSmp
                computeProtectionWeights(pStart, pEnd, a, b, 240, pRel, protectedWeights200)
            }
            val featRes = if (!silent) IpaPhonetics32.ipaToPhonFeatures32Checked(canonSpanIpa) else FloatArray(32) to false
            val feat = featRes.first
            val matched = featRes.second
            if (!silent && a < b) {
                val hasActiveTilde = nfdSpanIpa.contains('\u0303') && '\u0303' !in spanIgnored
                val hasActiveNasalRel = nfdSpanIpa.contains('ⁿ') && 'ⁿ' !in spanIgnored && !nfdSpanIpa.contains('\u031a') && role != "closure"
                if (hasActiveTilde || hasActiveNasalRel || (matched && feat[13] >= 0.5f)) {
                    for (k in a until b) nasalMask200[k] = true
                }
                val isOralStop = role in setOf("closure", "release", "aspiration") ||
                    (matched && (feat[10] >= 0.5f || feat[12] >= 0.5f))
                val isNasalOrLatRel = (role == "nasal_release") ||
                    hasActiveTilde ||
                    (nfdSpanIpa.contains('ⁿ') && role != "closure") ||
                    (matched && feat[13] >= 0.5f)
                if (isOralStop && !isNasalOrLatRel && !span.locked && !(useRefInpaint && span.referenceAnchor)) {
                    for (k in a until b) oralStopVelic200[k] = true
                }
            }
            if (a < b) {
                if (silent) {
                    for (k in a until b) silenceMask200[k] = true
                }
                if (span.locked && !span.poseProtected && !hasBellEdit) {
                    val segLen = b - a
                    val rampDenom = min(4, max(1, (segLen + 1) / 2)).toDouble()
                    for (k in 0 until segLen) {
                        val dist = min(k + 1, segLen - k).toDouble()
                        val w = sin(min(1.0, dist / rampDenom) * PI * 0.5).pow(2).toFloat()
                        val off = (a + k) * 27
                        for (c in 0 until 17) locks200[off + c] = max(locks200[off + c], w)
                    }
                }
                if (span.pressureLocked) {
                    for (k in a until b) locks200[k * 27 + 18] = 1f
                }
                if (span.phonationLocked) {
                    for (k in a until b) {
                        val off = k * 27
                        for (c in 19 until 27) locks200[off + c] = 1f
                    }
                }
            }
        }
        req.phonationLocks?.let { arr ->
            val f = featherBooleanLocks(arr, size)
            for (k in 0 until size) {
                val off = k * 27
                for (c in 19 until 27) locks200[off + c] = max(locks200[off + c], f[k])
            }
        }
        req.pressureLocks?.let { arr ->
            val f = featherBooleanLocks(arr, size)
            for (k in 0 until size) locks200[k * 27 + 18] = max(locks200[k * 27 + 18], f[k])
        }

        // Group consecutive stop/affricate micro-phases of same IPA
        val spanGroups = ProsodyLogicHelpers.groupAnnotationSpans(req.spans)

        val pf32 = FloatArray(n50 * 32)
        val pos4 = FloatArray(n50 * 4)
        val phase4 = FloatArray(n50 * 4)
        val rawBase33 = FloatArray(n50 * 33)
        val silPose = poseBank.silPoseNorm()
        for (t in 0 until n50) System.arraycopy(silPose, 0, rawBase33, t * 33, 33)

        val segVoiced50 = FloatArray(n50)
        val qtaClosure50 = ByteArray(n50)
        val creakDiac50 = BooleanArray(n50)
        val fvPostAspG50 = FloatArray(n50)
        val phase3LhBase50 = FloatArray(n50)
        val phase3LhDelta50 = FloatArray(n50)
        val phase3VowelJobs = ArrayList<Phase3VowelJob>()
        val phase3ConsAtrRtrJobs = ArrayList<Phase3ConsAtrRtrJob>()
        val voicedAspJobs = ArrayList<VoicedAspJob>()
        val singingUnvUnaspRel50 = BooleanArray(n50)
        val singingUnvQuietObstr50 = BooleanArray(n50)
        val isSingingReq = req.isSinging
        val voicedAspF0St50 = FloatArray(n50)
        val isExactCanonical = poseBank.canonicalChecker()
        val deferredPins = ArrayList<DeferredPin>()
        val deferredSrcPins = ArrayList<DeferredSrcPin>()
        val onsetNasalPins = ArrayList<OnsetNasalPin>()
        val groupBounds = HashMap<Int, Pair<Int, Int>>()
        val groupMetaList = ArrayList<Phase3GroupMeta>(spanGroups.size)
        val phoneSpans = ArrayList<PhoneSpan>(spanGroups.size)

        for ((gIdx, group) in spanGroups.withIndex()) {
            val gStartSec = group.first().startSample.toDouble() / 48_000.0
            val gEndSec = group.last().endSample.toDouble() / 48_000.0
            val (gS0, gS1) = frameSpanIndices(frameT50, gStartSec, gEndSec, n50)
            groupBounds[gIdx] = gS0 to gS1
            val rep = group.first()
            val repSilent = rep.phase == "silence" || rep.ipa == "sil"
            val gSpan = max(1, gS1 - gS0)
            phoneSpans.add(PhoneSpan(gS0, gS1, if (repSilent) "sil" else rep.ipa, rep.phase))

            for (idx in gS0 until gS1) {
                pos4[idx * 4] = if (gSpan > 1) (idx - gS0).toFloat() / (gSpan - 1).toFloat() else 0.5f
                pos4[idx * 4 + 1] = ln(max(1.0, gSpan * 20.0) / 80.0).toFloat().coerceIn(-2.0f, 2.5f)
            }
            pos4[gS0 * 4 + 2] = 1f
            pos4[(gS1 - 1) * 4 + 3] = 1f

            var p3GroupInfo: Phase3VowelJob? = null
            var p3ConsGroupInfo: Phase3ConsAtrRtrJob? = null
            val p3ConsClSpans = ArrayList<Pair<Int, Int>>()
            val p3ConsRelSpans = ArrayList<Pair<Int, Int>>()
            var vaGroupInfo: IpaPhonetics32.VoicedAspirationInfo? = null
            val vaClSpans = ArrayList<Pair<Int, Int>>()
            val vaRelSpans = ArrayList<Pair<Int, Int>>()
            val vaAspSpans = ArrayList<Pair<Int, Int>>()
            val p2RaOovEntries = ArrayList<P2RaOovEntry>()

            val feat32 = if (!repSilent) {
                val repLk = IpaPhonetics32.canonicalizeIpaLookup(rep.ipa)
                vaGroupInfo = IpaPhonetics32.classifyVoicedAspiration(repLk)
                var pf32Sym = alignSinologicalAlveoloPalatal(repLk)
                if (M33Phase3DiacriticRules.ENABLE_M33_VOWEL_DIACRITIC_DELTA &&
                    req.poseSource?.trim()?.lowercase() != "custom"
                ) {
                    var lkBlocked = false
                    for (t in gS0 until gS1) {
                        val s = sample[t]
                        val lOff = s * 27
                        if (customSpan200[s] ||
                            protectedWeights200[s] > 1e-3f ||
                            refCovered200[s] ||
                            (useRefInpaint && keepRef200[s] >= 0.99f) ||
                            manRoot200[s] ||
                            abs(lh200[s]) > 1e-3f ||
                            (0 until 17).any { locks200[lOff + it] > 1e-3f }
                        ) {
                            lkBlocked = true
                            break
                        }
                    }
                    if (!lkBlocked) {
                        val repIsClosure = rep.phase in setOf("closure", "nasal_release", "lateral_release")
                        if (group.size == 1 && !repIsClosure) {
                            val candP3 = M33Phase3DiacriticRules.resolvePhase3VowelDiacriticJob(pf32Sym, isExactCanonical)
                            if (candP3 != null) {
                                p3GroupInfo = candP3
                                pf32Sym = candP3.modelSym
                            }
                        }
                        if (p3GroupInfo == null && group.none { it.phase == "nasal_release" || it.phase == "lateral_release" }) {
                            val candC3 = M33Phase3DiacriticRules.resolvePhase3ConsAtrRtrJob(pf32Sym, isExactCanonical)
                            if (candC3 != null) {
                                p3ConsGroupInfo = candC3
                                pf32Sym = candC3.modelSym
                            }
                        }
                    }
                }
                IpaPhonetics32.ipaToPhonFeatures32(pf32Sym)
            } else {
                FloatArray(32)
            }
            if (!repSilent) {
                for (idx in gS0 until gS1) System.arraycopy(feat32, 0, pf32, idx * 32, 32)
            }
            val groupVoiced = !repSilent && group.any { sp ->
                sp.voiced ?: IpaPhonetics32.isIpaVoiced(IpaPhonetics32.canonicalizeIpaLookup(sp.ipa))
            }
            groupMetaList.add(
                Phase3GroupMeta(
                    singleSpan = group.size == 1,
                    isSil = repSilent,
                    isClosure = rep.phase in setOf("closure", "nasal_release", "lateral_release"),
                    isVoiced = groupVoiced,
                    ipa = rep.ipa,
                    s0 = gS0,
                    s1 = gS1,
                ),
            )
            for (idx in gS0 until gS1) {
                segVoiced50[idx] = if (groupVoiced) 1f else 0f
                phase4[idx * 4 + 3] = if (groupVoiced) 1f else 0f
            }

            var lastClEnd = gS0
            val hasSepRelAndAsp = group.any { it.phase == "release" } && group.any { it.phase == "aspiration" }
            for (seg in group) {
                val segSilent = seg.phase == "silence" || seg.ipa == "sil"
                val effIpaOrig = if (segSilent) "sil" else alignSinologicalAlveoloPalatal(IpaPhonetics32.canonicalizeIpaLookup(seg.ipa))
                val effIpa = when {
                    segSilent -> "sil"
                    p3GroupInfo != null -> p3GroupInfo.modelSym
                    p3ConsGroupInfo != null -> p3ConsGroupInfo.modelSym
                    else -> effIpaOrig
                }
                val segStartSec = seg.startSample.toDouble() / 48_000.0
                val segEndSec = seg.endSample.toDouble() / 48_000.0
                val isRel = seg.phase in setOf("release", "aspiration", "nasal_release", "lateral_release")
                val isCl = seg.phase in setOf("closure", "nasal_release", "lateral_release")
                val isStopOrAff = !segSilent && IpaPhonetics32.isIpaStopOrAffricate(effIpa)
                val isAsp = seg.phase == "aspiration" || (seg.phase == "release" && isStopOrAff && effIpa.contains('ʰ'))
                val segVoiced = !segSilent && (seg.voiced ?: IpaPhonetics32.isIpaVoiced(effIpaOrig))

                val subIndices = collectFramesInRange(frameT50, segStartSec, segEndSec)
                val s0: Int
                val s1: Int
                if (subIndices.isNotEmpty()) {
                    s0 = subIndices.first()
                    s1 = subIndices.last() + 1
                    for (idx in s0 until s1) {
                        if (!segSilent) {
                            segVoiced50[idx] = if (segVoiced) 1f else 0f
                            phase4[idx * 4 + 3] = if (segVoiced) 1f else 0f
                        }
                    }
                    when (seg.phase) {
                        "closure", "nasal_release", "lateral_release" -> {
                            for (idx in s0 until s1) {
                                phase4[idx * 4] = 1f
                                if (seg.phase != "closure") {
                                    phase4[(s1 - 1) * 4 + 1] = 1f
                                }
                                qtaClosure50[idx] = 1
                            }
                            lastClEnd = max(lastClEnd, s1)
                            val pose = poseBank.lookupPoseNorm(effIpa, isClosure = true)
                            for (idx in s0 until s1) System.arraycopy(pose, 0, rawBase33, idx * 33, 33)
                        }
                        "release" -> {
                            val relSpanLen = s1 - s0
                            val relPlan = ProsodyLogicHelpers.resolveReleaseAspPhase(
                                isRelease = true,
                                isAsp = isAsp,
                                hasSepRelAndAsp = hasSepRelAndAsp,
                                spanLen = relSpanLen,
                                groupHasReleaseBit = false,
                            )
                            for (idx in s0 until s1) {
                                phase4[idx * 4 + 1] = 1f
                                if (relPlan.setAspBit) phase4[idx * 4 + 2] = 1f
                            }
                            val pose = poseBank.lookupPoseNorm(effIpa, isClosure = false, isAspiration = relPlan.useAspPose)
                            for (idx in s0 until s1) System.arraycopy(pose, 0, rawBase33, idx * 33, 33)
                        }
                        "aspiration" -> {
                            val aspSpanLen = s1 - s0
                            val aspPlan = ProsodyLogicHelpers.resolveReleaseAspPhase(
                                isRelease = false,
                                isAsp = true,
                                hasSepRelAndAsp = hasSepRelAndAsp,
                                spanLen = aspSpanLen,
                                groupHasReleaseBit = (gS0 until gS1).any { phase4[it * 4 + 1] > 0.5f },
                            )
                            for (idx in s0 until s1) phase4[idx * 4 + 2] = 1f
                            if (aspPlan.setRelBit) phase4[s0 * 4 + 1] = 1f
                            val pose = poseBank.lookupPoseNorm(effIpa, isClosure = false, isAspiration = aspPlan.useAspPose)
                            for (idx in s0 until s1) System.arraycopy(pose, 0, rawBase33, idx * 33, 33)
                        }
                        else -> {
                            val pose = poseBank.lookupPoseNorm(if (segSilent) "sil" else effIpa, isClosure = false)
                            for (idx in s0 until s1) System.arraycopy(pose, 0, rawBase33, idx * 33, 33)
                        }
                    }
                } else {
                    when (seg.phase) {
                        "closure", "nasal_release", "lateral_release" -> {
                            s0 = gS0; s1 = min(n50, gS0 + 1)
                            phase4[s0 * 4] = 1f
                            if (seg.phase != "closure") phase4[s0 * 4 + 1] = 1f
                            qtaClosure50[s0] = 1
                            lastClEnd = max(lastClEnd, s1)
                            val pose = poseBank.lookupPoseNorm(effIpa, isClosure = true)
                            System.arraycopy(pose, 0, rawBase33, s0 * 33, 33)
                        }
                        "release" -> {
                            val relIdx = min(lastClEnd, gS1 - 1)
                            s0 = relIdx; s1 = relIdx + 1
                            val relPlan = ProsodyLogicHelpers.resolveReleaseAspPhase(
                                isRelease = true,
                                isAsp = isAsp,
                                hasSepRelAndAsp = hasSepRelAndAsp,
                                spanLen = 1,
                                groupHasReleaseBit = false,
                            )
                            phase4[relIdx * 4 + 1] = 1f
                            if (relPlan.setAspBit) phase4[relIdx * 4 + 2] = 1f
                            if (relIdx >= lastClEnd) {
                                val pose = poseBank.lookupPoseNorm(effIpa, isClosure = false, isAspiration = relPlan.useAspPose)
                                System.arraycopy(pose, 0, rawBase33, relIdx * 33, 33)
                            }
                        }
                        "aspiration" -> {
                            val aspIdx = gS1 - 1
                            s0 = aspIdx; s1 = aspIdx + 1
                            val aspPlan = ProsodyLogicHelpers.resolveReleaseAspPhase(
                                isRelease = false,
                                isAsp = true,
                                hasSepRelAndAsp = hasSepRelAndAsp,
                                spanLen = 1,
                                groupHasReleaseBit = (gS0 until gS1).any { phase4[it * 4 + 1] > 0.5f },
                            )
                            phase4[aspIdx * 4 + 2] = 1f
                            if (aspPlan.setRelBit) phase4[aspIdx * 4 + 1] = 1f
                            if (aspIdx >= lastClEnd) {
                                val pose = poseBank.lookupPoseNorm(effIpa, isClosure = false, isAspiration = aspPlan.useAspPose)
                                System.arraycopy(pose, 0, rawBase33, aspIdx * 33, 33)
                            }
                        }
                        else -> {
                            s0 = gS0; s1 = gS1
                            val pose = poseBank.lookupPoseNorm(if (segSilent) "sil" else effIpa, isClosure = false)
                            for (idx in s0 until s1) System.arraycopy(pose, 0, rawBase33, idx * 33, 33)
                        }
                    }
                }

                if (!segSilent) {
                    val spanLen = max(1, s1 - s0)
                    if (p3GroupInfo != null) {
                        val leftIsSil = gIdx == 0 || spanGroups[gIdx - 1].first().let { it.phase == "silence" || it.ipa == "sil" }
                        val rightIsSil = (gIdx + 1 >= spanGroups.size) || spanGroups[gIdx + 1].first().let { it.phase == "silence" || it.ipa == "sil" }
                        phase3VowelJobs.add(
                            p3GroupInfo.copy(
                                s0 = s0,
                                s1 = s1,
                                leftIsSil = leftIsSil,
                                rightIsSil = rightIsSil,
                            ),
                        )
                    } else if (p3ConsGroupInfo != null) {
                        if (seg.phase == "closure") {
                            p3ConsClSpans.add(s0 to s1)
                        } else {
                            p3ConsRelSpans.add(s0 to s1)
                        }
                    }
                    if (vaGroupInfo != null) {
                        when (seg.phase) {
                            "closure" -> {
                                vaClSpans.add(s0 to s1)
                                if (vaGroupInfo.isVoicelessMurmur) {
                                    for (idx in s0 until s1) {
                                        segVoiced50[idx] = 0f
                                        phase4[idx * 4 + 3] = 0f
                                    }
                                }
                            }
                            "aspiration" -> {
                                vaAspSpans.add(s0 to s1)
                                for (idx in s0 until s1) {
                                    segVoiced50[idx] = 1f
                                    phase4[idx * 4 + 3] = 1f
                                }
                            }
                            "release", "normal" -> {
                                vaRelSpans.add(s0 to s1)
                                if (vaGroupInfo.isTrueVoiced || !hasSepRelAndAsp) {
                                    for (idx in s0 until s1) {
                                        segVoiced50[idx] = 1f
                                        phase4[idx * 4 + 3] = 1f
                                    }
                                }
                            }
                        }
                    }
                    if (isSingingReq &&
                        !segVoiced &&
                        !segSilent &&
                        seg.phase != "closure" &&
                        !effIpaOrig.contains('\u031a') &&
                        (seg.phase == "release" || seg.phase == "aspiration" ||
                            pf32[s0 * 32 + 10] >= 0.5f || pf32[s0 * 32 + 11] >= 0.5f || pf32[s0 * 32 + 12] >= 0.5f)
                    ) {
                        for (idx in s0 until s1) {
                            singingUnvQuietObstr50[idx] = true
                            if (seg.phase == "release" && !isAsp) {
                                singingUnvUnaspRel50[idx] = true
                            }
                        }
                    }
                    appendSegmentArticulatoryPins(
                        effIpa = effIpa,
                        effIpaOrig = effIpaOrig,
                        role = seg.phase,
                        isCl = isCl,
                        isRel = isRel,
                        isAsp = isAsp,
                        segVoiced = segVoiced,
                        hasSepRelAndAsp = hasSepRelAndAsp,
                        s0 = s0,
                        s1 = s1,
                        spanLen = spanLen,
                        nFrames = n50,
                        pf32 = pf32,
                        rawBase33 = rawBase33,
                        tract2AreaFile = tract2AreaFile,
                        fvPostAspG50 = fvPostAspG50,
                        deferredPins = deferredPins,
                        deferredSrcPins = deferredSrcPins,
                        p3VowelJob = p3GroupInfo,
                        p2RaOovEntries = p2RaOovEntries,
                    )

                    // Pin custom authored pose targets when poseSource == "custom" (or modified "stored")
                    val isRefAnchor = useRefInpaint && seg.referenceAnchor
                    val hasBell = seg.m27Target.isNotEmpty() || seg.m27Delta.isNotEmpty() ||
                        seg.t19Target.isNotEmpty() || seg.t19Delta.isNotEmpty()
                    val t19Target = seg.poseTarget19
                    if (useCustomPose && !seg.locked && !hasBell && !isRefAnchor && t19Target != null && t19Target.size >= 19) {
                        val customPhys20 = M33Contract.REST_M33_PHYS.copyOfRange(0, 20)
                        for (k in 0 until 17) customPhys20[k] = t19Target[indices17[k]]
                        customPhys20[17] = t19Target[14]
                        customPhys20[18] = t19Target[15]
                        val customNorm20 = FloatArray(20) { j ->
                            val lo = M33Contract.M33_MIN[j]
                            val hi = M33Contract.M33_MAX[j]
                            (2f * (customPhys20[j].coerceIn(lo, hi) - lo) / (hi - lo) - 1f)
                        }
                        val matchesCanonical = if (req.poseSource == "stored") {
                            val defOpen = poseBank.lookupPoseNorm(seg.ipa, isClosure = false)
                            val defClosed = poseBank.lookupPoseNorm(seg.ipa, isClosure = true)
                            (0 until 17).all { j -> abs(customNorm20[j] - defOpen[j]) <= 2e-5f } ||
                                (0 until 17).all { j -> abs(customNorm20[j] - defClosed[j]) <= 2e-5f }
                        } else {
                            false
                        }
                        if (!matchesCanonical) {
                            val fCustom = IpaPhonetics32.ipaToPhonFeatures32(seg.ipa)
                            if (fCustom[2] >= 0.5f && fCustom[13] >= 0.5f && seg.phase == "normal") {
                                val nativeBase = rawBase33.copyOfRange(s0 * 33, s0 * 33 + 20)
                                val customVO = customNorm20[7]
                                val customVS = customNorm20[6]
                                for (k in 0 until 17) {
                                    customNorm20[k] = 0.25f * customNorm20[k] + 0.75f * nativeBase[k]
                                }
                                customNorm20[7] = max(customVO, nativeBase[7])
                                customNorm20[6] = 0.5f * (customVS + nativeBase[6])
                            }
                            val org20 = IpaPhonetics32.computeM33OrganMask20(seg.ipa)
                            val bell = bellEnv(spanLen, peak = 0.88f, edge = if (spanLen >= 3) 0.14f else 0.25f)
                            val customFlat = FloatArray(spanLen * 20)
                            val pinC = FloatArray(spanLen * 20)
                            for (r in 0 until spanLen) {
                                System.arraycopy(customNorm20, 0, customFlat, r * 20, 20)
                                for (c in 0 until 20) pinC[r * 20 + c] = bell[r] * org20[c]
                            }
                            deferredPins.add(DeferredPin(s0, s1, customFlat, pinC))
                        }
                    }

                    // Onset nasal oral closure verification via Tract2Area-Proxy.onnx
                    val featSeg = IpaPhonetics32.ipaToPhonFeatures32(seg.ipa)
                    if (seg.syllableOnset && seg.phase == "normal" && !seg.locked && !isRefAnchor && !hasBell &&
                        featSeg[2] >= 0.5f && featSeg[13] >= 0.5f
                    ) {
                        val nasalDimsAndZone = when {
                            featSeg[3] >= 0.5f || featSeg[4] >= 0.5f -> intArrayOf(3, 5) to 1
                            featSeg[5] >= 0.5f -> intArrayOf(3, 10, 11, 12, 13) to 2
                            featSeg[7] >= 0.5f || featSeg[8] >= 0.5f || featSeg[24] >= 0.5f -> intArrayOf(3, 8, 9, 12, 13) to 3
                            else -> null
                        }
                        if (nasalDimsAndZone != null && tract2AreaFile != null) {
                            val (dims, zone) = nasalDimsAndZone
                            val closedPose20 = rawBase33.copyOfRange(s0 * 33, s0 * 33 + 20)
                            val areaVal = runCatching { predictAreaZone(tract2AreaFile, closedPose20, zone) }.getOrDefault(0f)
                            val poseToPin = if (areaVal > 0.03f) {
                                val cand = poseBank.lookupPoseNorm(effIpa, isClosure = false).copyOfRange(0, 20)
                                val candArea = runCatching { predictAreaZone(tract2AreaFile, cand, zone) }.getOrDefault(areaVal)
                                if (candArea < areaVal) cand else closedPose20
                            } else {
                                closedPose20
                            }
                            for (idx in s0 until s1) qtaClosure50[idx] = 1
                            val bellN = if (spanLen > 1) {
                                FloatArray(spanLen) { k ->
                                    val u = (k + 0.5f) / spanLen.toFloat()
                                    (0.35f + 0.65f * sin(Math.PI * u).toFloat()).coerceIn(0f, 1f)
                                }
                            } else {
                                floatArrayOf(1f)
                            }
                            val orgN = FloatArray(20)
                            for (d in dims) orgN[d] = 1f
                            val closed20 = FloatArray(spanLen * 20)
                            val pinN = FloatArray(spanLen * 20)
                            for (r in 0 until spanLen) {
                                System.arraycopy(poseToPin, 0, closed20, r * 20, 20)
                                for (c in 0 until 20) pinN[r * 20 + c] = bellN[r] * orgN[c]
                            }
                            deferredPins.add(DeferredPin(s0, s1, closed20, pinN))
                            onsetNasalPins.add(OnsetNasalPin(s0, s1, dims, zone, poseToPin, bellN))
                        }
                    }

                    if (!isCl && IpaPhonetics32.hasPhonationDiacritics(effIpaOrig)) {
                        val bellS = bellEnv(spanLen, peak = 0.90f, edge = 0.25f)
                        val phonPoseN = if ((p3GroupInfo != null || p3ConsGroupInfo != null) && !IpaPhonetics32.hasPhonationDiacritics(effIpa)) {
                            poseBank.lookupPoseNorm(effIpaOrig, isClosure = false)
                        } else {
                            rawBase33.copyOfRange(s0 * 33, s0 * 33 + 33)
                        }
                        val srcPose = phonPoseN.copyOfRange(20, 33)
                        val effNfdPhon = IpaPhonetics32.nfd(IpaPhonetics32.canonicalizeAffricateIpa(effIpaOrig))
                        val effIgnPhon = IpaPhonetics32.computeIgnoredDiacritics(effNfdPhon)
                        if (!segVoiced && effNfdPhon.contains('\u0348') && '\u0348' !in effIgnPhon && isRel) {
                            val fPhys = M33Contract.denormalizeM33(phonPoseN)
                            fPhys[20] = max(fPhys[20], 920f)
                            fPhys[21] = max(fPhys[21], 0.085f)
                            fPhys[22] = max(fPhys[22], 0.085f)
                            fPhys[23] = max(fPhys[23], 0.024f)
                            fPhys[25] = min(fPhys[25], -0.06f)
                            if (pf32[s0 * 32 + 12] >= 0.5f) {
                                fPhys[30] = max(fPhys[30], 0.075f)
                            }
                            val fNorm = M33Contract.normalizeM33(fPhys)
                            System.arraycopy(fNorm, 20, srcPose, 0, 13)
                        }
                        val src13 = FloatArray(spanLen * 13)
                        val pin13 = FloatArray(spanLen * 13)
                        for (r in 0 until spanLen) {
                            System.arraycopy(srcPose, 0, src13, r * 13, 13)
                            for (c in 0 until 13) pin13[r * 13 + c] = bellS[r]
                        }
                        deferredSrcPins.add(DeferredSrcPin(s0, s1, src13, pin13))
                        if (segVoiced && IpaPhonetics32.hasActiveCreakyDiacritic(effIpaOrig)) {
                            for (idx in s0 until s1) creakDiac50[idx] = true
                        }
                    }

                    if (isAsp && !segVoiced && !isCl) {
                        val nextGroup = spanGroups.getOrNull(gIdx + 1)
                        val nextSeg = nextGroup?.firstOrNull()
                        val nextIsSil = nextSeg == null || nextSeg.phase == "silence" || nextSeg.ipa == "sil"
                        val nextIsVowel = nextSeg != null && !nextIsSil && IpaPhonetics32.isVowelOrSyllabic(nextSeg.ipa)
                        if (!nextIsVowel) {
                            val aspSrc = FloatArray(spanLen * 13)
                            val aspPin = FloatArray(spanLen * 13)
                            val isAspOnly = (s0 until s1).any { phase4[it * 4 + 2] > 0.5f } &&
                                (s0 until s1).none { phase4[it * 4 + 1] > 0.5f }
                            val poseAspGN = rawBase33[s0 * 33 + 30]
                            val gentleAspGN = min(-0.82f, max(poseAspGN, poseAspGN + 0.06f))
                            for (r in 0 until spanLen) {
                                System.arraycopy(rawBase33, s0 * 33 + 20, aspSrc, r * 13, 13)
                                if (!nextIsSil) {
                                    aspSrc[r * 13] = max(aspSrc[r * 13], 0.20f)
                                    aspSrc[r * 13 + 5] = min(aspSrc[r * 13 + 5], -0.04f)
                                    aspSrc[r * 13 + 10] = max(aspSrc[r * 13 + 10], -0.80f)
                                    aspPin[r * 13] = 0.72f
                                    aspPin[r * 13 + 5] = 0.85f
                                    aspPin[r * 13 + 10] = 0.65f
                                } else {
                                    aspSrc[r * 13 + 5] = min(aspSrc[r * 13 + 5], -0.04f)
                                    aspPin[r * 13 + 5] = 0.85f
                                    if (!isAspOnly) {
                                        aspSrc[r * 13] = max(aspSrc[r * 13], 0.15f)
                                        aspSrc[r * 13 + 10] = max(aspSrc[r * 13 + 10], gentleAspGN)
                                        aspPin[r * 13] = 0.65f
                                        aspPin[r * 13 + 10] = 0.45f
                                    }
                                }
                            }
                            deferredSrcPins.add(DeferredSrcPin(s0, s1, aspSrc, aspPin))
                        }
                    }
                }
            }

            if (p3ConsGroupInfo != null && (p3ConsClSpans.isNotEmpty() || p3ConsRelSpans.isNotEmpty())) {
                phase3ConsAtrRtrJobs.add(
                    p3ConsGroupInfo.copy(
                        groupIdx = gIdx,
                        clSpans = p3ConsClSpans.toList(),
                        relSpans = p3ConsRelSpans.toList(),
                    ),
                )
            }
            if (vaGroupInfo != null && (vaClSpans.isNotEmpty() || vaRelSpans.isNotEmpty() || vaAspSpans.isNotEmpty())) {
                voicedAspJobs.add(
                    VoicedAspJob(
                        groupIdx = gIdx,
                        clSpans = vaClSpans.toList(),
                        relSpans = vaRelSpans.toList(),
                        aspSpans = vaAspSpans.toList(),
                        isTrueVoiced = vaGroupInfo.isTrueVoiced,
                        isAffricate = vaGroupInfo.isAffricate,
                        hasSepRelAndAsp = hasSepRelAndAsp,
                    ),
                )
            }
            if (p2RaOovEntries.isNotEmpty()) {
                mergeP2RaOovEntries(p2RaOovEntries, pf32, gS0, deferredPins)
            }
        }

        // Short-pause coarticulation bridge (<= 145 ms)
        for (gi in 1 until spanGroups.size - 1) {
            val rep = spanGroups[gi].first()
            if (rep.phase != "silence" && rep.ipa != "sil") continue
            val gapSec = (spanGroups[gi].last().endSample - rep.startSample).toDouble() / 48_000.0
            if (gapSec <= 0.0 || gapSec > 0.145) continue
            val (s0, s1) = groupBounds[gi] ?: continue
            if (s0 <= 0 || s1 >= n50) continue
            val span = s1 - s0
            for (k in 0 until span) {
                val u = (k + 1).toDouble() / (span + 1).toDouble()
                val w = (0.5 * (1.0 - cos(PI * u))).toFloat()
                val dst = (s0 + k) * 33
                for (d in 0 until 20) {
                    val left = rawBase33[(s0 - 1) * 33 + d]
                    val right = rawBase33[s1 * 33 + d]
                    val glide = (1f - w) * left + w * right
                    rawBase33[dst + d] = if (gapSec <= 0.085) {
                        glide
                    } else {
                        val tAlpha = 2.0 * k.toDouble() / max(1, span - 1).toDouble()
                        val alpha = (0.20 * 0.5 * (1.0 - cos(PI * tAlpha))).toFloat()
                        (1f - alpha) * glide + alpha * rawBase33[dst + d]
                    }
                }
            }
        }

        val sealRaw200 = BooleanArray(size) { i ->
            oralStopVelic200[i] &&
                !bellVoOverride200[i] &&
                locks200[i * 27 + 7] <= 1e-3f &&
                (keepRef200 == null || keepRef200[i] < 0.99f)
        }
        val velicW200 = smoothVelicSealWeights(sealRaw200, nasalMask200)
        val velicW50 = FloatArray(n50) { t -> velicW200[sample[t]] }
        for (t in 0 until n50) {
            if (velicW50[t] > 1e-4f) {
                rawBase33[t * 33 + 7] += velicW50[t] * (-1.0f - rawBase33[t * 33 + 7])
            }
        }

        val xBase33 = NativeDspBridge.computeM33QtaBaseline50Hz(rawBase33, n50, qtaClosure50)
        val pinMask33 = FloatArray(n50 * 33)

        for (dp in deferredPins) {
            val span = dp.endFrame - dp.startFrame
            for (r in 0 until span) {
                val t = dp.startFrame + r
                val baseT = t * 33
                val srcT = r * 20
                for (c in 0 until 20) {
                    val w = dp.pin20[srcT + c].coerceIn(0f, 1f)
                    xBase33[baseT + c] = (1f - w) * xBase33[baseT + c] + w * dp.target20[srcT + c]
                    pinMask33[baseT + c] = max(pinMask33[baseT + c], w)
                }
            }
        }
        for (t in 0 until n50) {
            if (velicW50[t] > 1e-4f) {
                xBase33[t * 33 + 7] += velicW50[t] * (-1.0f - xBase33[t * 33 + 7])
                pinMask33[t * 33 + 7] = max(pinMask33[t * 33 + 7], velicW50[t] * 0.95f)
            }
        }

        val voLk50 = FloatArray(n50) { t ->
            val off = sample[t] * 27
            var mx = 0f
            for (c in 19 until 27) mx = max(mx, locks200[off + c])
            if (voqsS14Mask50[t]) mx = 1f
            mx
        }
        val prLk50 = FloatArray(n50) { t ->
            val v = locks200[sample[t] * 27 + 18]
            if (voqsS14Mask50[t]) max(v, 1f) else v
        }
        val singingObstrScaleMask50 = BooleanArray(n50)
        val singingQuietLiftMask50 = BooleanArray(n50)
        if (isSingingReq) {
            for (t in 0 until n50) {
                val s = sample[t]
                if (singingUnvUnaspRel50[t] && prLk50[t] > 1e-3f && voLk50[t] <= 1e-3f && !refCovered200[s] && !voqsS14Mask50[t]) {
                    singingObstrScaleMask50[t] = true
                    prLk50[t] = 0f
                }
            }
            for (t in 0 until n50) {
                val s = sample[t]
                val rawPa = req.pressurePa[s]
                if (singingUnvQuietObstr50[t] &&
                    !singingObstrScaleMask50[t] &&
                    prLk50[t] > 1e-3f &&
                    rawPa > 30f && rawPa < 780f &&
                    voLk50[t] <= 1e-3f &&
                    !refCovered200[s] &&
                    !voqsS14Mask50[t]
                ) {
                    singingQuietLiftMask50[t] = true
                    val liftedPa = (780f - 0.18f * (780f - rawPa)).coerceIn(740f, 780f)
                    rawM33Phys50[t * 33 + 20] = liftedPa
                    rawM33Norm50[t * 33 + 20] = 2f * (liftedPa - M33Contract.M33_MIN[20]) / (M33Contract.M33_MAX[20] - M33Contract.M33_MIN[20]) - 1f
                }
            }
        }

        for (dsp in deferredSrcPins) {
            val span = dsp.endFrame - dsp.startFrame
            for (r in 0 until span) {
                val t = dsp.startFrame + r
                if (voLk50[t] > 1e-3f) continue
                val baseT = t * 33 + 20
                val srcT = r * 13
                for (c in 0 until 13) {
                    val w = dsp.pin13[srcT + c].coerceIn(0f, 1f)
                    xBase33[baseT + c] = (1f - w) * xBase33[baseT + c] + w * dsp.src13[srcT + c]
                    pinMask33[baseT + c] = max(pinMask33[baseT + c], w)
                }
            }
        }

        for (t in 0 until n50) {
            val baseT = t * 33
            if (prLk50[t] > 1e-3f) {
                val w = prLk50[t]
                xBase33[baseT + 20] = (1f - w) * xBase33[baseT + 20] + w * rawM33Norm50[baseT + 20]
                pinMask33[baseT + 20] = max(pinMask33[baseT + 20], w)
            }
            if (voLk50[t] > 1e-3f) {
                val w = voLk50[t]
                for (c in 21 until 33) {
                    xBase33[baseT + c] = (1f - w) * xBase33[baseT + c] + w * rawM33Norm50[baseT + c]
                    pinMask33[baseT + c] = max(pinMask33[baseT + c], w)
                }
            }
            val lOff = sample[t] * 27
            var wTMax = 0f
            for (c in 0 until 17) {
                val w = locks200[lOff + c]
                if (w > 1e-3f) {
                    wTMax = max(wTMax, w)
                    xBase33[baseT + c] = (1f - w) * xBase33[baseT + c] + w * rawM33Norm50[baseT + c]
                    pinMask33[baseT + c] = max(pinMask33[baseT + c], w)
                }
            }
            if (wTMax > 1e-3f) {
                val s = sample[t]
                if (manRoot200[s]) {
                    for (c in 17..18) {
                        xBase33[baseT + c] = (1f - wTMax) * xBase33[baseT + c] + wTMax * rawM33Norm50[baseT + c]
                        pinMask33[baseT + c] = max(pinMask33[baseT + c], wTMax)
                    }
                }
                if (abs(lh200[s]) > 1e-3f) {
                    xBase33[baseT + 19] = (1f - wTMax) * xBase33[baseT + 19] + wTMax * rawM33Norm50[baseT + 19]
                    pinMask33[baseT + 19] = max(pinMask33[baseT + 19], wTMax)
                }
            }
        }

        val anchor50 = BooleanArray(n50)
        val refPhys50 = req.referenceM33Phys50hz
        if (keepRef200 != null && useRefInpaint) {
            for (t in 0 until n50) {
                if (keepRef200[sample[t]] >= 0.99f) {
                    anchor50[t] = true
                    if (refPhys50 != null && t < refPhys50.size) {
                        val rNorm = M33Contract.normalizeM33(refPhys50[t].copyOf().also { row ->
                            for (j in 0 until 33) row[j] = row[j].coerceIn(M33Contract.M33_MIN[j], M33Contract.M33_MAX[j])
                        })
                        System.arraycopy(rNorm, 0, xBase33, t * 33, 33)
                        req.referenceM33Voiced50hz?.getOrNull(t)?.let { rawV_50[t] = it.coerceIn(0f, 1f) }
                        req.referenceM33F0_50hz?.getOrNull(t)?.let { rawF0_50[t] = it }
                    } else {
                        System.arraycopy(rawM33Norm50, t * 33, xBase33, t * 33, 33)
                    }
                    for (c in 0 until 33) pinMask33[t * 33 + c] = 1f
                }
            }
        }

        val zeroSil50 = BooleanArray(n50) { t -> silenceMask200[sample[t]] || req.pressurePa[sample[t]] <= 0f }
        val useRawV = BooleanArray(n50) { t -> voLk50[t] > 0.5f || anchor50[t] }
        val m33UnvClean50 = BooleanArray(n50) { t -> !zeroSil50[t] && !useRawV[t] && segVoiced50[t] <= 0.5f }
        val voicedIn = FloatArray(n50) { t ->
            val v = if (useRawV[t]) rawV_50[t] > 0.5f else segVoiced50[t] > 0.5f
            if (!zeroSil50[t] && v) 1f else 0f
        }
        val f0NormIn = FloatArray(n50) { t ->
            if (voicedIn[t] > 0.5f) {
                ((ln(max(20.0, rawF0_50[t].toDouble()) / 150.0) / ln(2.0)) / 2.0).toFloat().coerceIn(-2f, 2f)
            } else {
                0f
            }
        }

        val cond108 = FloatArray(n50 * 108)
        for (t in 0 until n50) {
            val dst = t * 108
            System.arraycopy(pf32, t * 32, cond108, dst, 32)
            System.arraycopy(pos4, t * 4, cond108, dst + 32, 4)
            System.arraycopy(phase4, t * 4, cond108, dst + 36, 4)
            cond108[dst + 40] = f0NormIn[t]
            cond108[dst + 41] = voicedIn[t]
            System.arraycopy(xBase33, t * 33, cond108, dst + 42, 33)
            System.arraycopy(pinMask33, t * 33, cond108, dst + 75, 33)
        }

        val ipaAnchorPrefix = req.timbreAnchor?.let { TimbreAnchorSupport.buildIpa2TractAnchorPrefix(it) }
        val isolateSilFrames = if (useRefInpaint) 0 else SILENCE_ISOLATE_FRAMES
        val outBaseNorm = runIpa2TractChunked(
            modelFile = ipa2TractFile,
            cond108 = cond108,
            xBase33 = xBase33,
            pinMask33 = pinMask33,
            tCount = n50,
            anchorPrefix = ipaAnchorPrefix,
            spans = req.spans,
            stepHz = req.stepHz,
            isolateSilenceFrames = isolateSilFrames,
        )
        val tractLk50Flat17 = FloatArray(n50 * 17) { idx ->
            val t = idx / 17
            val c = idx % 17
            locks200[sample[t] * 27 + c]
        }
        val m33NormOut = runIpa2TractWithHighF0Guard(
            ipa2TractFile = ipa2TractFile,
            cond108 = cond108,
            xBase33 = xBase33,
            pinMask33 = pinMask33,
            outBaseNorm = outBaseNorm,
            f0Hz = rawF0_50,
            voicedIn = voicedIn,
            allowGuard = true,
            voLk50 = voLk50,
            prLk50 = prLk50,
            tractLk50Flat17 = tractLk50Flat17,
            anchor50 = anchor50,
            tCount = n50,
            anchorPrefix = ipaAnchorPrefix,
            spans = req.spans,
            stepHz = req.stepHz,
            isolateSilenceFrames = isolateSilFrames,
        )

        if (tract2AreaFile != null) {
            for (pin in onsetNasalPins) {
                val segLen = pin.endFrame - pin.startFrame
                if (segLen <= 0) continue
                val batchPoses = FloatArray(segLen * 20)
                for (r in 0 until segLen) {
                    val t = pin.startFrame + r
                    System.arraycopy(m33NormOut, t * 33, batchPoses, r * 20, 20)
                }
                val areas = runCatching {
                    predictAreaZoneBatch(tract2AreaFile, batchPoses, segLen, pin.zone)
                }.getOrElse { FloatArray(segLen) }
                for (r in 0 until segLen) {
                    val t = pin.startFrame + r
                    if (anchor50[t]) continue
                    val lOff = sample[t] * 27
                    if (pin.dims.any { d -> d < 17 && locks200[lOff + d] > 1e-3f }) continue
                    if (areas[r] > 0.03f) {
                        val w = pin.bell[r]
                        for (d in pin.dims) {
                            m33NormOut[t * 33 + d] = (1f - w) * m33NormOut[t * 33 + d] + w * pin.pose20[d]
                        }
                    }
                }
            }
        }

        val m33Final = FloatArray(n50 * 33)
        for (t in 0 until n50) {
            val base = t * 33
            for (j in 0 until 33) {
                val nVal = m33NormOut[base + j].coerceIn(-1f, 1f)
                m33Final[base + j] = 0.5f * (nVal + 1f) * (M33Contract.M33_MAX[j] - M33Contract.M33_MIN[j]) + M33Contract.M33_MIN[j]
            }
        }
        val voLockedAll50 = BooleanArray(n50) { t -> voLk50[t] > 1e-3f }
        val prLockedAll50 = BooleanArray(n50) { t -> prLk50[t] > 1e-3f }
        val refOrAnchorAll50 = BooleanArray(n50) { t -> refCovered200[sample[t]] || anchor50[t] }
        if (M33Phase3DiacriticRules.ENABLE_M33_VOWEL_DIACRITIC_DELTA &&
            (phase3VowelJobs.isNotEmpty() || phase3ConsAtrRtrJobs.isNotEmpty())
        ) {
            applyPhase3DiacriticJobs50hz(
                m33PhysFlat = m33Final,
                n50 = n50,
                tract2AreaFile = tract2AreaFile,
                phase3VowelJobs = phase3VowelJobs,
                phase3ConsAtrRtrJobs = phase3ConsAtrRtrJobs,
                groupMetaList = groupMetaList,
                rawF0_50 = rawF0_50,
                voicedIn50 = voicedIn,
                voqsS14Mask50 = voqsS14Mask50,
                voLockedAll50 = voLockedAll50,
                prLockedAll50 = prLockedAll50,
                phase3LhBase50 = phase3LhBase50,
                phase3LhDelta50 = phase3LhDelta50,
                isTailBlocked = { tv0, tv1 ->
                    var blocked = false
                    for (t in tv0 until tv1) {
                        val s = sample[t]
                        val lOff = s * 27
                        if (customSpan200[s] ||
                            protectedWeights200[s] > 1e-3f ||
                            refCovered200[s] ||
                            (useRefInpaint && keepRef200[s] >= 0.99f) ||
                            manRoot200[s] ||
                            abs(lh200[s]) > 1e-3f ||
                            (0 until 17).any { locks200[lOff + it] > 1e-3f }
                        ) {
                            blocked = true
                            break
                        }
                    }
                    blocked
                },
            )
        }
        if (voicedAspJobs.isNotEmpty()) {
            applyVoicedAspJobs50hz(
                m33PhysFlat = m33Final,
                n50 = n50,
                voicedAspJobs = voicedAspJobs,
                groupMetaList = groupMetaList,
                voLockedAll50 = voLockedAll50,
                prLockedAll50 = prLockedAll50,
                refOrAnchor50 = refOrAnchorAll50,
                lhActive50 = BooleanArray(n50) { t -> abs(lh200[sample[t]]) > 1e-3f },
                voqsS14Mask50 = voqsS14Mask50,
                phase3LhBase50 = phase3LhBase50,
                phase3LhDelta50 = phase3LhDelta50,
                allowF0Dip = !req.pitchAuthored && !req.isSinging,
                voicedAspF0St50 = voicedAspF0St50,
            )
        }
        if (isSingingReq) {
            for (t in 0 until n50) {
                val base = t * 33
                if (singingObstrScaleMask50[t] && !anchor50[t]) {
                    val dynR = (req.pressurePa[sample[t]] / 800f).coerceIn(0.96f, 1.12f)
                    val curPr = m33Final[base + 20]
                    val maxPr = min(M33Contract.M33_MAX[20], max(curPr, 1180f))
                    m33Final[base + 20] = (curPr * dynR).coerceIn(M33Contract.M33_MIN[20], maxPr)
                }
                if (singingQuietLiftMask50[t] && !anchor50[t]) {
                    m33Final[base + 20] = max(m33Final[base + 20], rawM33Phys50[base + 20])
                    singingObstrScaleMask50[t] = true
                }
            }
        }
        for (t in 0 until n50) {
            val base = t * 33
            if (fvPostAspG50[t] > 1e-3f && voLk50[t] <= 1e-3f && !anchor50[t]) {
                m33Final[base + 30] = max(m33Final[base + 30], fvPostAspG50[t])
                m33Final[base + 23] = max(m33Final[base + 23], 0.062f)
                m33Final[base + 5] = max(m33Final[base + 5], 0.36f)
            }
        }

        // Sync nasal_release / lateral_release modes + normal lateralized stops
        enforceReleaseModes50hz(m33Final, req.spans, frameT50, n50)

        // Post-inference velic seal
        for (t in 0 until n50) {
            if (velicW50[t] > 1e-4f) {
                val targetVo = min(m33Final[t * 33 + 7], -0.09f)
                m33Final[t * 33 + 7] += velicW50[t] * (targetVo - m33Final[t * 33 + 7])
            }
        }

        // Re-enforce unlocked non-reference nasal_release spans (VO >= 0.70, VS >= 0.85) & preceding closure seal
        for (idxS in req.spans.indices) {
            val sp = req.spans[idxS]
            if (sp.phase != "nasal_release") continue
            val nrIdxs = collectFramesInRange(frameT50, sp.startSample.toDouble() / 48_000.0, sp.endSample.toDouble() / 48_000.0)
            for (t in nrIdxs) {
                val s = sample[t]
                if (anchor50[t]) continue
                if (locks200[s * 27 + 7] <= 1e-3f) m33Final[t * 33 + 7] = max(m33Final[t * 33 + 7], 0.70f)
                if (locks200[s * 27 + 6] <= 1e-3f) m33Final[t * 33 + 6] = max(m33Final[t * 33 + 6], 0.85f)
            }
            val prev = req.spans.getOrNull(idxS - 1)
            if (prev != null && prev.phase == "closure") {
                val clIdxs = collectFramesInRange(frameT50, prev.startSample.toDouble() / 48_000.0, prev.endSample.toDouble() / 48_000.0)
                for (t in clIdxs) {
                    val s = sample[t]
                    if (!anchor50[t] && locks200[s * 27 + 7] <= 1e-3f) {
                        m33Final[t * 33 + 7] = min(m33Final[t * 33 + 7], -0.05f)
                    }
                }
            }
        }

        val f0Final = rawF0_50.copyOf()
        val voicedFinal = voicedIn.copyOf()
        val pr200Out = FloatArray(size) { req.pressurePa[it].coerceIn(0f, 1600f) }
        val ra200Out = FloatArray(size) { k ->
            req.glottisFrames8.getOrNull(k)?.getOrNull(4) ?: run {
                val pos = if (size > 1 && n50 > 1) k.toDouble() * (n50 - 1).toDouble() / (size - 1).toDouble() else 0.0
                val lo = pos.toInt().coerceIn(0, n50 - 1)
                val hi = min(n50 - 1, lo + 1)
                val frac = (pos - lo).toFloat()
                (1f - frac) * m33Final[lo * 33 + 25] + frac * m33Final[hi * 33 + 25]
            }
        }

        // Unreleased-stop smooth decay at 200 Hz (keep raw pr200Out un-ramped for 48 kHz post-processing & gate)
        var leadSilSec = 0.0
        for (sp in req.spans) {
            if (sp.phase == "silence" || sp.ipa == "sil") {
                leadSilSec += (sp.endSample - sp.startSample).toDouble() / 48_000.0
            } else {
                break
            }
        }
        val unrelMod200 = applyUnreleasedZeroPressureAndRa200hz(pr200Out, ra200Out, req.spans)

        // Sync 200 Hz locks, protected IPA tract weights, bell overlays, VoQS 50 Hz source14 & hy delta
        for (t in 0 until n50) {
            val s = sample[t]
            val lOff = s * 27
            val base = t * 33
            val rawBase = t * 33
            for (c in 0 until 17) {
                val w = max(locks200[lOff + c], protectedWeights200[s]).coerceIn(0f, 1f)
                if (w > 1e-4f) m33Final[base + c] = (1f - w) * m33Final[base + c] + w * rawM33Phys50[rawBase + c]
            }
            val prW = if (singingObstrScaleMask50[t]) 0f else locks200[lOff + 18]
            if (prW > 1e-4f) m33Final[base + 20] = (1f - prW) * m33Final[base + 20] + prW * rawM33Phys50[rawBase + 20]
            if (voLk50[t] > 1e-3f) {
                val vW = voLk50[t]
                for (c in 21 until 33) m33Final[base + c] = (1f - vW) * m33Final[base + c] + vW * rawM33Phys50[rawBase + c]
                if (voqsS14Mask50[t]) m33Final[base + 19] = (1f - vW) * m33Final[base + 19] + vW * rawM33Phys50[rawBase + 19]
                if (useRawV[t]) voicedFinal[t] = rawV_50[t]
            }
            if (creakDiac50[t] && m33Final[base + 27] > 0.08f && !zeroSil50[t] && voLk50[t] <= 1e-3f && prW <= 1e-3f) {
                val creakSrc13 = IpaPhonetics32.CALIBRATED_CREAKY_SOURCE13
                for (c in 1 until 13) {
                    m33Final[base + 20 + c] = creakSrc13[c]
                }
                m33Final[base + 20] = min(m33Final[base + 20], creakSrc13[0])
            }
            if (unrelMod200[s] && !zeroSil50[t]) {
                m33Final[base + 20] = pr200Out[s]
                m33Final[base + 25] = ra200Out[s]
            }
        }
        if (creakDiac50.any { it }) {
            val activeCreak = BooleanArray(n50) { t -> creakDiac50[t] && !zeroSil50[t] && voLk50[t] <= 1e-3f }
            applyCreakIrregularityToSynthesis50Hz(m33Final, f0Final, voicedFinal, activeCreak, n50)
        }

        // Smooth aerodynamic pause-edge tapering (including pre-pausal coda aspiration decay)
        val zeroPr200 = BooleanArray(size) { k -> silenceMask200[k] || req.pressurePa[k] <= 0f }
        applyPauseEdgeTapering(
            m33Final50 = m33Final,
            pr200Out = pr200Out,
            voicedFinal50 = voicedFinal,
            zeroSil50 = zeroSil50,
            zeroPr200 = zeroPr200,
            spans = req.spans,
            sampleIdx50 = sample,
            locks200 = locks200,
            keepRef200 = keepRef200,
            useRefInpaint = useRefInpaint,
        )

        // Exact 50 Hz unreleased coda glottal stop `ʔ` mask (matches upstream keyframe_lite.py).
        // Intentionally overrides syllable-level `pressure_locks` so dynamic envelopes never burst a glottal stop coda.
        val codaGlot50 = computeCodaGlottalMask50hz(req.spans, frameT50, n50, m33UnvClean50)
        for (t in 0 until n50) {
            if (!codaGlot50[t]) continue
            val s = sample[t]
            val lOff = s * 27
            val glottisLocked = (19 until 27).any { locks200[lOff + it] > 1e-3f }
            val refKept = useRefInpaint && keepRef200[s] > 1e-3f
            if (zeroSil50[t] || glottisLocked || anchor50[t] || refKept || voqsS14Mask50[t]) {
                codaGlot50[t] = false
            }
        }

        // Snapshot acoustic M33 before bell/VoQS/trill overlays for decoupled visual retargeting
        val m33PreVis50: FloatArray? = if (req.synthMode == "neural") m33Final.copyOf() else null

        // Raised-cosine bell overlays (tract, glottis, and caller F0 delta)
        if (req.hasSegmentEdits || !req.bellModulated) {
            applyBellOverlaysTo50Hz(m33Final, f0Final, req.spans, size, sample)
        }

        // Apply VoQS HY delta and flutter/shimmer floors
        applyVoqsOverlays50hz(n50, m33Final, voicedFinal, null, req.voqsHyDelta50hz, zeroSil50, req.shimmer, req.flutter)

        // Reference inpaint 50 ms collar blend preserving untouched human frames verbatim
        if (keepRef200 != null && useRefInpaint && refPhys50 != null) {
            for (t in 0 until min(n50, refPhys50.size)) {
                val wRef = keepRef200[sample[t]]
                if (wRef <= 1e-4f) continue
                val rRow = refPhys50[t]
                val base = t * 33
                for (j in 0 until 33) {
                    m33Final[base + j] = (1f - wRef) * m33Final[base + j] + wRef * rRow[j]
                }
                req.referenceM33Voiced50hz?.getOrNull(t)?.let { rv ->
                    voicedFinal[t] = (1f - wRef) * voicedFinal[t] + wRef * rv.coerceIn(0f, 1f)
                }
                req.referenceM33F0_50hz?.getOrNull(t)?.let { rf0 ->
                    f0Final[t] = (1f - wRef) * f0Final[t] + wRef * rf0
                }
            }
        }

        // Soft-onset pressure ramp on 50 Hz physical M33 track only when leading silence >= 20 ms
        if (leadSilSec >= 0.02 && size >= 2) {
            val rampSec = (leadSilSec * 0.70).coerceIn(0.020, 0.045)
            val nRamp = min(size, max(4, round(rampSec / 0.005).toInt()))
            for (t in 0 until n50) {
                val s = sample[t]
                if (s >= nRamp) break
                val u = if (nRamp > 1) s.toDouble() / (nRamp - 1).toDouble() else 1.0
                val gain = (0.5 * (1.0 - cos(PI * u))).toFloat()
                m33Final[t * 33 + 20] *= gain
            }
        }

        // Prevent cross-chunk IPA2Tract-Lite LH drift from accidentally crossing the +/-0.15 cm
        // VTLN formant-warping deadzone on unmarked singing frames when song-wide anchoring is active.
        if (req.timbreAnchor != null) {
            for (t in 0 until n50) {
                val s = sample[t]
                val lhActive = abs(lh200[s]) > 1e-3f
                val isKeepRef = useRefInpaint && keepRef200[s] > 1e-3f
                if (!lhActive && !voqsS14Mask50[t] && !isKeepRef) {
                    if (abs(phase3LhDelta50[t]) > 1e-6f) {
                        val clippedBaseLh = phase3LhBase50[t].coerceIn(-0.14f, 0.14f)
                        m33Final[t * 33 + 19] = (clippedBaseLh + phase3LhDelta50[t])
                            .coerceIn(M33Contract.M33_MIN[19], M33Contract.M33_MAX[19])
                    } else {
                        m33Final[t * 33 + 19] = m33Final[t * 33 + 19].coerceIn(-0.14f, 0.14f)
                    }
                }
            }
        }

        // Final silence gate & unvoiced consonant cleanup (prevents residual voicing/RA in aspirated stops!)
        for (t in 0 until n50) {
            val s = sample[t]
            val base = t * 33
            if (zeroSil50[t] || pr200Out[s] <= 0f) {
                m33Final[base + 20] = 0f
                m33Final[base + 30] = 0f
                voicedFinal[t] = 0f
            } else {
                if (unrelMod200[s] && m33Final[base + 20] <= 30f) {
                    m33Final[base + 30] = 0f
                    voicedFinal[t] = 0f
                }
                if (m33UnvClean50[t]) {
                    voicedFinal[t] = 0f
                    m33Final[base + 25] = min(m33Final[base + 25], -0.04f)
                }
            }
            if (codaGlot50[t]) {
                m33Final[base + 20] = 0f
                m33Final[base + 21] = min(m33Final[base + 21], 0.045f)
                m33Final[base + 22] = min(m33Final[base + 22], 0.045f)
                m33Final[base + 23] = min(m33Final[base + 23], 0.015f)
                m33Final[base + 25] = min(m33Final[base + 25], -0.04f)
                m33Final[base + 30] = 0f
                voicedFinal[t] = 0f
            }
            if (!zeroSil50[t] && voicedFinal[t] > 0.25f && abs(voicedAspF0St50[t]) > 1e-4f) {
                f0Final[t] = (f0Final[t] * 2.0.pow(voicedAspF0St50[t].toDouble() / 12.0).toFloat())
                    .coerceIn(20f, 3200f)
            }
            for (j in 0 until 33) {
                m33Final[base + j] = m33Final[base + j].coerceIn(M33Contract.M33_MIN[j], M33Contract.M33_MAX[j])
            }
        }
        // Mirror voiceless RA <= -0.04 clamp onto 200 Hz glottis track per segment, skipping
        // voiced-aspirated non-closure segments (e.g. Wu pʱ / b̥ʱ) to keep all three tracks aligned.
        val unvClean200 = computeUnvoicedClean200Mask(
            size = size,
            stepHz = req.stepHz,
            spans = req.spans,
            zeroPr200 = BooleanArray(size) { k -> zeroPr200[k] || pr200Out[k] <= 0f },
            locks200 = locks200,
            refCovered200 = refCovered200,
            keepRef200 = if (useRefInpaint) keepRef200 else null,
            voqsS14Mask50 = voqsS14Mask50,
        )
        for (k in 0 until size) {
            if (unvClean200[k]) {
                ra200Out[k] = min(ra200Out[k], -0.04f)
            }
        }
        val glottisFrames8Out: List<FloatArray>? = if (req.glottisFrames8.size == size) {
            List(size) { k ->
                val src = req.glottisFrames8[k]
                val copy = src.copyOf()
                if (unvClean200[k] && copy.size > 4) {
                    copy[4] = min(copy[4], -0.04f)
                }
                copy
            }
        } else {
            null
        }
        if (!req.trillModulated && trillSpans.isNotEmpty()) {
            TrillModulator.applyTrillToM3350Hz(m33Final, n50, trillSpans, stepHz = 50.0, modulateAerodynamics50Hz = true)
        }

        // Acoustic-visual decoupled anatomical retargeting for neural mode only.
        // Never mutates `m33Final`, `f0Final`, `voicedFinal`, or `pr200Out` sent to Tract2Vox-Lite.
        val visualOut: DecoupledVisualOutputs = if (req.synthMode == "neural" && m33PreVis50 != null) {
            runCatching {
                val visualPoseBank = VisualTractRetargeter.getOrLoadVisualPoseBank {
                    vtlEngine.readVisualPoseBankJson()
                }
                computeDecoupledVisualOutputs(
                    req = req,
                    m33PreBellVoqsTrill50 = m33PreVis50,
                    m33Final50 = m33Final,
                    sampleIdx50 = sample,
                    locks200 = locks200,
                    protectedWeights200 = protectedWeights200,
                    customSpan200 = customSpan200,
                    visualAllowSpans = visualAllowSpans,
                    keepRef200 = if (useRefInpaint) keepRef200 else null,
                    manRoot200 = manRoot200,
                    lh200 = lh200,
                    trillSpans = if (!req.trillModulated) trillSpans else emptyList(),
                    poseBank = visualPoseBank,
                )
            }.getOrElse { err ->
                java.util.logging.Logger.getLogger("CoreSynthesisPipeline").log(
                    java.util.logging.Level.WARNING,
                    "visual_tract_retarget failed; falling back to acoustic tract",
                    err,
                )
                DecoupledVisualOutputs(null, null, null, applied = false)
            }
        } else {
            DecoupledVisualOutputs(null, null, null, applied = false)
        }

        val artMs = System.currentTimeMillis() - t0
        return@withContext AnnotationTrajectoryResult(
            track50 = ArticulatoryTrack50Hz(n50, m33Final, f0Final, voicedFinal, phoneSpans),
            articulationMs = artMs,
            usedIpa2Tract = true,
            pressurePa200 = pr200Out,
            ra200 = ra200Out,
            glottisFrames8Out = glottisFrames8Out,
            visualTract19_50hz = visualOut.visualTract19_50hz,
            visualLarynxHeight50hz = visualOut.visualLarynxHeight50hz,
            visualManualRoot50hz = visualOut.visualManualRoot50hz,
            visualRetargetingApplied = visualOut.applied,
        )
    }

    private suspend fun runIpa2TractWithHighF0Guard(
        ipa2TractFile: File,
        cond108: FloatArray,
        xBase33: FloatArray,
        pinMask33: FloatArray,
        outBaseNorm: FloatArray,
        f0Hz: FloatArray,
        voicedIn: FloatArray,
        allowGuard: Boolean,
        voLk50: FloatArray?,
        prLk50: FloatArray? = null,
        tractLk50Flat17: FloatArray? = null,
        anchor50: BooleanArray?,
        tCount: Int,
        anchorPrefix: Ipa2TractAnchorPrefix? = null,
        spans: List<AnnotationSpanInput> = emptyList(),
        stepHz: Int = 200,
        isolateSilenceFrames: Int = SILENCE_ISOLATE_FRAMES,
    ): FloatArray {
        val guardNeeded = allowGuard && (0 until tCount).any { t ->
            val srcPinMax = (21 until 33).maxOf { pinMask33[t * 33 + it] }
            val unmarked = voicedIn[t] > 0.5f &&
                srcPinMax <= 0.05f &&
                (voLk50 == null || voLk50[t] <= 1e-3f) &&
                (anchor50 == null || !anchor50[t])
            unmarked && f0Hz[t] > M33Contract.HIGH_F0_ANCHOR_HZ.toFloat()
        }
        if (!guardNeeded) return outBaseNorm

        val condModal = cond108.copyOf()
        val capF0In = ((ln(HighF0ModalGuard.CAP_HZ / 150.0) / ln(2.0)) / 2.0).toFloat().coerceIn(-2f, 2f)
        for (t in 0 until tCount) {
            val srcPinMax = (21 until 33).maxOf { pinMask33[t * 33 + it] }
            val unmarked = voicedIn[t] > 0.5f &&
                srcPinMax <= 0.05f &&
                (voLk50 == null || voLk50[t] <= 1e-3f) &&
                (anchor50 == null || !anchor50[t])
            if (unmarked && f0Hz[t] > HighF0ModalGuard.CAP_HZ.toFloat()) {
                condModal[t * 108 + 40] = capF0In
            }
        }
        val modalAnchorPrefix = anchorPrefix?.let { TimbreAnchorSupport.capAnchorPrefixF0(it, capF0In) }
        val outModalNorm = runIpa2TractChunked(
            modelFile = ipa2TractFile,
            cond108 = condModal,
            xBase33 = xBase33,
            pinMask33 = pinMask33,
            tCount = tCount,
            anchorPrefix = modalAnchorPrefix,
            spans = spans,
            stepHz = stepHz,
            isolateSilenceFrames = isolateSilenceFrames,
        )
        return HighF0ModalGuard.mergeModalAndTractOutputs(
            outBaseNorm = outBaseNorm,
            outModalNorm = outModalNorm,
            pinMask33 = pinMask33,
            f0Hz = f0Hz,
            voicedIn = voicedIn,
            voLk50 = voLk50,
            prLk50 = prLk50,
            tractLk50Flat17 = tractLk50Flat17,
            anchor50 = anchor50,
            tCount = tCount,
        )
    }

    private fun computeProtectionWeights(
        phoneStartSmp: Int,
        phoneEndSmp: Int,
        a: Int,
        b: Int,
        stepSamples: Int,
        releaseSmp: Int?,
        dst200: FloatArray,
    ) {
        val dur = phoneEndSmp - phoneStartSmp
        if (dur <= 0) return
        val collar = min(max(stepSamples, (0.025 * 48_000).toInt()), dur / 2)
        for (f in a until b) {
            val mid = f * stepSamples + stepSamples / 2
            if (mid < phoneStartSmp || mid >= phoneEndSmp) continue
            var w = 1f
            if (collar > 0) {
                val dLeft = (mid - phoneStartSmp).toFloat() / collar.toFloat()
                val dRight = (phoneEndSmp - mid).toFloat() / collar.toFloat()
                w = min(w, min(dLeft, dRight).coerceIn(0f, 1f))
            }
            if (releaseSmp != null && releaseSmp in (phoneStartSmp + 1) until phoneEndSmp) {
                val dRel = abs(mid - releaseSmp).toFloat() / max(1, stepSamples).toFloat()
                if (dRel < 1f) w = max(w, 0.85f)
            }
            if (f in dst200.indices) dst200[f] = max(dst200[f], w)
        }
    }

    private fun featherBooleanLocks(mask: BooleanArray, size: Int, rampFrames: Int = 3): FloatArray {
        val out = FloatArray(size) { i -> if (i < mask.size && mask[i]) 1f else 0f }
        for (i in 0 until size) {
            if (out[i] <= 0.5f) continue
            for (d in 1..rampFrames) {
                val w = (0.5 * (1.0 + cos(PI * d.toDouble() / (rampFrames + 1).toDouble()))).toFloat()
                if (i - d >= 0) out[i - d] = max(out[i - d], w)
                if (i + d < size) out[i + d] = max(out[i + d], w)
            }
        }
        return out
    }

    private fun applySoftOnset200hz(pr200: FloatArray, leadingSilSec: Double) {
        val n = pr200.size
        if (n < 2) return
        val nRamp = if (leadingSilSec >= 0.02) {
            val rampSec = leadingSilSec * 0.70
            min(n, max(4, round(rampSec.coerceIn(0.020, 0.045) / 0.005).toInt()))
        } else {
            min(n, 4)
        }
        for (k in 0 until nRamp) {
            val u = if (nRamp > 1) k.toDouble() / (nRamp - 1).toDouble() else 1.0
            pr200[k] *= (0.5 * (1.0 - cos(PI * u))).toFloat()
        }
    }

    private fun resolveTrillSpansFromRequest(req: AnnotationTrajectoryRequest): List<TrillSpanInput> {
        if (req.trillSpans.isNotEmpty()) return req.trillSpans
        val out = ArrayList<TrillSpanInput>()
        val hz = req.stepHz.toDouble().coerceAtLeast(1.0)
        for (sp in req.spans) {
            if (sp.phase in setOf("silence", "closure", "aspiration") || sp.ipa == "sil") continue
            val rawTr = sp.trill?.takeIf { it.isNotBlank() } ?: sp.ipa
            if (TrillModulator.resolveTrillPlace(rawTr) != null && sp.endFrame > sp.startFrame) {
                out.add(TrillSpanInput(sp.startFrame / hz, sp.endFrame / hz, rawTr))
            }
        }
        return out
    }

    private data class P2RaOovEntry(
        val role: String,
        val s0: Int,
        val s1: Int,
        val pinIdx: Int,
        val pose20: FloatArray,
        val org20: FloatArray,
        val effIpa: String,
    )

    private data class Phase3GroupMeta(
        val singleSpan: Boolean,
        val isSil: Boolean,
        val isClosure: Boolean,
        val isVoiced: Boolean,
        val ipa: String,
        val s0: Int,
        val s1: Int,
    )

    private data class VoicedAspJob(
        val groupIdx: Int,
        val clSpans: List<Pair<Int, Int>>,
        val relSpans: List<Pair<Int, Int>>,
        val aspSpans: List<Pair<Int, Int>>,
        val isTrueVoiced: Boolean,
        val isAffricate: Boolean,
        val hasSepRelAndAsp: Boolean,
    )

    private fun applyVoicedAspJobs50hz(
        m33PhysFlat: FloatArray,
        n50: Int,
        voicedAspJobs: List<VoicedAspJob>,
        groupMetaList: List<Phase3GroupMeta>,
        voLockedAll50: BooleanArray?,
        prLockedAll50: BooleanArray?,
        refOrAnchor50: BooleanArray?,
        lhActive50: BooleanArray?,
        voqsS14Mask50: BooleanArray?,
        phase3LhBase50: FloatArray?,
        phase3LhDelta50: FloatArray?,
        allowF0Dip: Boolean,
        voicedAspF0St50: FloatArray?,
    ) {
        val vaSrc = IpaPhonetics32.CALIBRATED_VOICED_ASP_SOURCE13
        val vaAffRel = IpaPhonetics32.CALIBRATED_VOICED_ASP_AFFRIC_REL_SOURCE13
        val vaCarry = IpaPhonetics32.CALIBRATED_VOICED_ASP_CARRYOVER_SOURCE13
        val carrySonorants = setOf("j", "w", "ɥ", "l", "ɭ", "ʎ", "ɹ", "ɻ", "r", "ʋ", "ɰ")
        val carryEnv = floatArrayOf(0.76f, 0.44f, 0.18f)
        val dipEnv = floatArrayOf(0.85f, 0.45f, 0.15f)

        fun isOk(t: Int): Boolean {
            if (voLockedAll50 != null && voLockedAll50[t]) return false
            if (refOrAnchor50 != null && refOrAnchor50[t]) return false
            return true
        }
        fun isLhOk(t: Int): Boolean {
            if (!isOk(t)) return false
            if (lhActive50 != null && lhActive50[t]) return false
            if (voqsS14Mask50 != null && voqsS14Mask50[t]) return false
            return true
        }

        for (vajob in voicedAspJobs) {
            var consEndMax = 0
            // Phase 1: Clean closure bar
            for ((cs0Raw, cs1Raw) in vajob.clSpans) {
                val cs0 = cs0Raw.coerceIn(0, n50)
                val cs1 = cs1Raw.coerceIn(cs0, n50)
                if (cs1 <= cs0) continue
                consEndMax = max(consEndMax, cs1)
                for (t in cs0 until cs1) {
                    if (!isOk(t)) continue
                    val off = t * 33
                    if (vajob.isTrueVoiced) {
                        m33PhysFlat[off + 21] = min(m33PhysFlat[off + 21], 0.052f)
                        m33PhysFlat[off + 22] = min(m33PhysFlat[off + 22], 0.052f)
                        m33PhysFlat[off + 23] = min(m33PhysFlat[off + 23], 0.024f)
                        m33PhysFlat[off + 25] = max(m33PhysFlat[off + 25], 0.56f)
                        m33PhysFlat[off + 26] = min(m33PhysFlat[off + 26], 3.5f)
                        m33PhysFlat[off + 30] = min(m33PhysFlat[off + 30], 0.045f)
                        m33PhysFlat[off + 32] = min(m33PhysFlat[off + 32], 1.2f)
                    } else {
                        m33PhysFlat[off + 25] = min(m33PhysFlat[off + 25], -0.08f)
                        m33PhysFlat[off + 26] = min(m33PhysFlat[off + 26], 2.5f)
                        m33PhysFlat[off + 30] = min(m33PhysFlat[off + 30], 0.04f)
                        m33PhysFlat[off + 32] = min(m33PhysFlat[off + 32], 0.8f)
                    }
                }
            }

            // Phase 2: Calibrated breathy murmur on release & aspiration
            val clEndMax = vajob.clSpans.maxOfOrNull { it.second } ?: 0
            val phase2Specs = ArrayList<Triple<Int, Int, Pair<FloatArray, Float>>>()
            for ((rs0, rs1) in vajob.relSpans) {
                val rEff = if (vajob.clSpans.isNotEmpty() && rs1 > clEndMax) max(rs0, clEndMax) else rs0
                if (rs1 <= rEff) continue
                consEndMax = max(consEndMax, rs1)
                when {
                    vajob.isAffricate && vajob.hasSepRelAndAsp -> phase2Specs.add(Triple(rEff, rs1, vaAffRel to 0.82f))
                    vajob.isTrueVoiced || !vajob.hasSepRelAndAsp -> phase2Specs.add(Triple(rEff, rs1, vaSrc to 0.88f))
                }
            }
            for ((as0, as1) in vajob.aspSpans) {
                val aEff = if (vajob.clSpans.isNotEmpty() && as1 > clEndMax) max(as0, clEndMax) else as0
                if (as1 <= aEff) continue
                consEndMax = max(consEndMax, as1)
                phase2Specs.add(Triple(aEff, as1, vaSrc to 0.90f))
            }
            for ((ps0Raw, ps1Raw, tgtAndW) in phase2Specs) {
                val ps0 = ps0Raw.coerceIn(0, n50)
                val ps1 = ps1Raw.coerceIn(ps0, n50)
                val tgt13 = tgtAndW.first
                val w = tgtAndW.second
                for (t in ps0 until ps1) {
                    if (!isOk(t)) continue
                    val off = t * 33
                    for (c in 1 until 13) {
                        m33PhysFlat[off + 20 + c] = (1f - w) * m33PhysFlat[off + 20 + c] + w * tgt13[c]
                    }
                    if (prLockedAll50 == null || !prLockedAll50[t]) {
                        m33PhysFlat[off + 20] = max(m33PhysFlat[off + 20], tgt13[0])
                    }
                    if (isLhOk(t)) {
                        val preLh = m33PhysFlat[off + 19]
                        m33PhysFlat[off + 19] = (preLh - 0.10f).coerceIn(M33Contract.M33_MIN[19], M33Contract.M33_MAX[19])
                        if (phase3LhBase50 != null && phase3LhDelta50 != null) {
                            if (abs(phase3LhDelta50[t]) <= 1e-6f) phase3LhBase50[t] = preLh
                            phase3LhDelta50[t] -= 0.10f
                        }
                    }
                }
            }

            // Phase 3: Decaying breathy carryover (40-60 ms) into following unmarked vowel/sonorant
            val nxtIdx = vajob.groupIdx + 1
            if (nxtIdx !in groupMetaList.indices) continue
            val nxtMeta = groupMetaList[nxtIdx]
            if (!(nxtMeta.singleSpan && !nxtMeta.isSil && !nxtMeta.isClosure && nxtMeta.isVoiced)) continue
            val nxtLk = IpaPhonetics32.canonicalizeIpaLookup(nxtMeta.ipa)
            val nxtNfd = IpaPhonetics32.decomposePrecomposedIpa(IpaPhonetics32.canonicalizeAffricateIpa(nxtLk))
            if (nxtNfd.any { it in M33Phase3DiacriticRules.EXPLICIT_PHONATION_FOR_SRC_SKIP }) continue
            val (nxtBase, _) = IpaPhonetics32.validateIpaDiacriticsBase(nxtNfd)
            val nxtInfo = IpaPhonetics32.classifyIpaForDiacritics(nxtBase)
            val isCarryTarget = nxtInfo.kind == "vowel" || nxtBase in carrySonorants
            if (!isCarryTarget) continue
            val vFrames = max(1, nxtMeta.s1 - nxtMeta.s0)
            val nT = min(3, max(1, round(vFrames * 0.45).toInt()))
            val tv0 = max(0, max(nxtMeta.s0, consEndMax))
            val tv1 = min(n50, min(nxtMeta.s1, tv0 + nT))
            for (r in 0 until (tv1 - tv0).coerceAtLeast(0)) {
                val t = tv0 + r
                if (!isOk(t)) continue
                val off = t * 33
                val w = carryEnv[r]
                for (c in 1 until 13) {
                    m33PhysFlat[off + 20 + c] = (1f - w) * m33PhysFlat[off + 20 + c] + w * vaCarry[c]
                }
                if (prLockedAll50 == null || !prLockedAll50[t]) {
                    val prTgt = (1f - w) * m33PhysFlat[off + 20] + w * vaCarry[0]
                    m33PhysFlat[off + 20] = max(m33PhysFlat[off + 20], prTgt)
                }
                if (isLhOk(t)) {
                    val preLh = m33PhysFlat[off + 19]
                    val dLh = -0.08f * w
                    m33PhysFlat[off + 19] = (preLh + dLh).coerceIn(M33Contract.M33_MIN[19], M33Contract.M33_MAX[19])
                    if (phase3LhBase50 != null && phase3LhDelta50 != null) {
                        if (abs(phase3LhDelta50[t]) <= 1e-6f) phase3LhBase50[t] = preLh
                        phase3LhDelta50[t] += dLh
                    }
                }
                if (allowF0Dip && voicedAspF0St50 != null) {
                    voicedAspF0St50[t] = min(voicedAspF0St50[t], -0.95f * dipEnv[r])
                }
            }
        }
    }

    private fun mergeP2RaOovEntries(
        p2RaOovEntries: List<P2RaOovEntry>,
        pf32: FloatArray,
        gS0: Int,
        deferredPins: MutableList<DeferredPin>,
    ) {
        val relItems = p2RaOovEntries.filter { it.role == "release" }
        val aspItems = p2RaOovEntries.filter { it.role == "aspiration" }
        if (relItems.isEmpty() || aspItems.isEmpty()) return
        val repIpaP2 = relItems[0].effIpa
        val actDP2 = IpaPhonetics32.activeArticulatoryDiacritics(repIpaP2)
        val featRow = pf32.copyOfRange(gS0 * 32, gS0 * 32 + 32)
        val secDimsP2 = IpaPhonetics32.m33SecondaryDiacriticDims(actDP2, featRow)
        if (secDimsP2.isEmpty()) return
        val u0 = p2RaOovEntries.minOf { it.s0 }
        val u1 = p2RaOovEntries.maxOf { it.s1 }
        val spanRa = max(1, u1 - u0)
        for (entry in p2RaOovEntries) {
            val prev = deferredPins[entry.pinIdx]
            val newMask = prev.pin20.copyOf()
            val pSpan = prev.endFrame - prev.startFrame
            for (r in 0 until pSpan) {
                for (sd in secDimsP2) newMask[r * 20 + sd] = 0f
            }
            deferredPins[entry.pinIdx] = DeferredPin(prev.startFrame, prev.endFrame, prev.target20, newMask)
        }
        val secEnv = M33Phase3DiacriticRules.flatTopSecondaryEnv(spanRa, peak = 0.88f, edgeScale = 0.6f)
        val relPose20 = relItems[0].pose20
        val relOrg20 = relItems[0].org20
        val secTgt = FloatArray(spanRa * 20)
        val secMask = FloatArray(spanRa * 20)
        for (r in 0 until spanRa) {
            System.arraycopy(relPose20, 0, secTgt, r * 20, 20)
            for (sd in secDimsP2) {
                secMask[r * 20 + sd] = secEnv[r] * max(relOrg20[sd], 0.85f)
            }
        }
        deferredPins.add(DeferredPin(u0, u1, secTgt, secMask))
    }

    private suspend fun applyPhase3DiacriticJobs50hz(
        m33PhysFlat: FloatArray,
        n50: Int,
        tract2AreaFile: File?,
        phase3VowelJobs: List<Phase3VowelJob>,
        phase3ConsAtrRtrJobs: List<Phase3ConsAtrRtrJob>,
        groupMetaList: List<Phase3GroupMeta>,
        rawF0_50: FloatArray,
        voicedIn50: FloatArray,
        voqsS14Mask50: BooleanArray?,
        voLockedAll50: BooleanArray?,
        prLockedAll50: BooleanArray?,
        phase3LhBase50: FloatArray?,
        phase3LhDelta50: FloatArray?,
        isTailBlocked: (tv0: Int, tv1: Int) -> Boolean,
    ) {
        fun normalizeFlatTract20(phys33Flat: FloatArray, count: Int): FloatArray {
            val out = FloatArray(count * 20)
            for (r in 0 until count) {
                val srcOff = r * 33
                val dstOff = r * 20
                for (d in 0 until 20) {
                    val lo = M33Contract.M33_MIN[d]
                    val hi = M33Contract.M33_MAX[d]
                    out[dstOff + d] = (2f * (phys33Flat[srcOff + d].coerceIn(lo, hi) - lo) / (hi - lo) - 1f)
                }
            }
            return out
        }

        // 1. Phase 3 vowel quality diacritic delta + OptB vowel ATR/RTR
        for (job in phase3VowelJobs) {
            val js0 = job.s0.coerceIn(0, n50)
            val js1 = job.s1.coerceIn(js0, n50)
            val jspan = js1 - js0
            if (jspan <= 0) continue

            val mCore = M33Phase3DiacriticRules.computeVowelCoreM33(m33PhysFlat, js0, js1)
            val (delta20, delta33Src) = M33Phase3DiacriticRules.computePhase3VowelDeltas(mCore, job)
            val env = M33Phase3DiacriticRules.computePhase3VowelEnv(jspan, job.leftIsSil, job.rightIsSil)
            val preSeg = m33PhysFlat.copyOfRange(js0 * 33, js1 * 33)

            var guardScale = 1.0f
            if (tract2AreaFile != null) {
                runCatching {
                    val probeCount: Int
                    val probeBase33: FloatArray
                    val probeEnv: FloatArray
                    if (job.hasAtrRtr) {
                        probeCount = jspan
                        probeBase33 = preSeg
                        probeEnv = env
                    } else if (jspan >= 2) {
                        probeCount = 3
                        probeBase33 = FloatArray(3 * 33)
                        System.arraycopy(preSeg, 0, probeBase33, 0, 33)
                        System.arraycopy(mCore, 0, probeBase33, 33, 33)
                        System.arraycopy(preSeg, (jspan - 1) * 33, probeBase33, 66, 33)
                        probeEnv = floatArrayOf(env[0], 1.0f, env[jspan - 1])
                    } else {
                        probeCount = 1
                        probeBase33 = mCore.copyOf()
                        probeEnv = floatArrayOf(env[0])
                    }
                    val baseA6 = predictAreaBatch6(tract2AreaFile, normalizeFlatTract20(probeBase33, probeCount), probeCount)
                    val floorProbe = FloatArray(probeCount) { r ->
                        var mn = Float.POSITIVE_INFINITY
                        for (z in 0 until 5) mn = min(mn, baseA6[r * 6 + z])
                        min(0.20f, if (mn.isFinite()) mn else 0.20f)
                    }
                    suspend fun probesOk(scale: Float): Boolean {
                        val cand33 = probeBase33.copyOf()
                        M33Phase3DiacriticRules.applyPhase3Delta20ToFlat33(
                            baseFlat33 = probeBase33,
                            outFlat33 = cand33,
                            outOffsetFrames = 0,
                            frameCount = probeCount,
                            delta20 = delta20,
                            env = probeEnv,
                            scale = scale,
                        )
                        val candA6 = predictAreaBatch6(tract2AreaFile, normalizeFlatTract20(cand33, probeCount), probeCount)
                        for (r in 0 until probeCount) {
                            var mn = Float.POSITIVE_INFINITY
                            for (z in 0 until 5) mn = min(mn, candA6[r * 6 + z])
                            if (mn < floorProbe[r] - 1e-4f) return false
                        }
                        return true
                    }
                    if (!probesOk(1.0f)) {
                        var loS = 0.0f
                        var hiS = 1.0f
                        repeat(7) {
                            val midS = 0.5f * (loS + hiS)
                            if (probesOk(midS)) loS = midS else hiS = midS
                        }
                        guardScale = loS
                    }
                }
            }

            val preLh = FloatArray(jspan) { r -> preSeg[r * 33 + 19] }
            M33Phase3DiacriticRules.applyPhase3Delta20ToFlat33(
                baseFlat33 = preSeg,
                outFlat33 = m33PhysFlat,
                outOffsetFrames = js0,
                frameCount = jspan,
                delta20 = delta20,
                env = env,
                scale = guardScale,
            )
            if (voqsS14Mask50 != null) {
                for (r in 0 until jspan) {
                    if (voqsS14Mask50[js0 + r]) {
                        m33PhysFlat[(js0 + r) * 33 + 19] = preLh[r]
                    }
                }
            }
            if (delta33Src != null) {
                M33Phase3DiacriticRules.applyOptbSafeSourceDelta(
                    segBaseFlat = preSeg,
                    segOutFlat = m33PhysFlat,
                    outOffsetFrames = js0,
                    frameCount = jspan,
                    delta33 = delta33Src,
                    env = env,
                    scale = guardScale,
                    f0Seg = rawF0_50,
                    f0Offset = js0,
                    voSeg = voicedIn50,
                    voOffset = js0,
                    allowSource = !job.hasExplPhon,
                    voLockedSeg = voLockedAll50,
                    voLockedOffset = js0,
                    prLockedSeg = prLockedAll50,
                    prLockedOffset = js0,
                )
            }
            if (job.hasAtrRtr && phase3LhBase50 != null && phase3LhDelta50 != null) {
                for (r in 0 until jspan) {
                    val t = js0 + r
                    val isVoqs = voqsS14Mask50 != null && voqsS14Mask50[t]
                    phase3LhBase50[t] = preLh[r]
                    phase3LhDelta50[t] = if (isVoqs) 0f else (env[r] * guardScale * delta20[19])
                }
            }
        }

        // 2. OptB Consonant & unt Middle Chinese ATR/RTR layered delta + CV carryover tail
        for (cjob in phase3ConsAtrRtrJobs) {
            val clSpans = cjob.clSpans
            val relSpans = cjob.relSpans
            if (clSpans.isEmpty() && relSpans.isEmpty()) continue
            val refF = (if (relSpans.isNotEmpty()) relSpans[0].first else clSpans[0].first).coerceIn(0, max(0, n50 - 1))
            val refM33 = m33PhysFlat.copyOfRange(refF * 33, refF * 33 + 33)
            val deltas = M33Phase3DiacriticRules.computeOptbConsAtrRtrDeltas(refM33, cjob.base, cjob.isAtr)
            val dCl = deltas.dClosure
            val dRel = deltas.dRelease
            val dTail = deltas.dTail
            val tailW = deltas.tailWeights
            val isSon = deltas.isSonorant

            // 2a. Closure spans
            val clEndMax = clSpans.maxOfOrNull { it.second } ?: 0
            var consEndMax = clEndMax
            for ((cs0Raw, cs1Raw) in clSpans) {
                val cs0 = cs0Raw.coerceIn(0, n50)
                val cs1 = cs1Raw.coerceIn(cs0, n50)
                if (cs1 <= cs0) continue
                for (t in cs0 until cs1) {
                    val off = t * 33
                    val preLh = m33PhysFlat[off + 19]
                    val isVoqs = voqsS14Mask50 != null && voqsS14Mask50[t]
                    for (d in 0 until 20) {
                        if (d == 19 && isVoqs) continue
                        m33PhysFlat[off + d] = (m33PhysFlat[off + d] + dCl[d]).coerceIn(M33Contract.M33_MIN[d], M33Contract.M33_MAX[d])
                    }
                    if (phase3LhBase50 != null && phase3LhDelta50 != null) {
                        phase3LhBase50[t] = preLh
                        phase3LhDelta50[t] = if (isVoqs) 0f else dCl[19]
                    }
                }
            }

            // 2b. Release / aspiration / fricative / sonorant spans with dual pharynx/oral-slit area guard
            if (relSpans.isNotEmpty()) {
                var rs0 = relSpans.minOf { it.first }.coerceAtLeast(0)
                if (clSpans.isNotEmpty()) {
                    rs0 = max(rs0, clEndMax)
                }
                val rs1 = relSpans.maxOf { it.second }.coerceAtMost(n50)
                if (rs1 > rs0) {
                    consEndMax = max(consEndMax, rs1)
                    val rLen = rs1 - rs0
                    val preRel = m33PhysFlat.copyOfRange(rs0 * 33, rs1 * 33)
                    val envRel = FloatArray(rLen) { 1.0f }
                    var relScale = 1.0f
                    if (tract2AreaFile != null) {
                        runCatching {
                            val ba6R = predictAreaBatch6(tract2AreaFile, normalizeFlatTract20(preRel, rLen), rLen)
                            val z4Fl = FloatArray(rLen) { r -> min(0.20f, ba6R[r * 6 + 4]) }
                            val oralFl = FloatArray(rLen) { r ->
                                var ob = Float.POSITIVE_INFINITY
                                for (z in 0 until 4) ob = min(ob, ba6R[r * 6 + z])
                                if (ob < 0.20f) ob * 0.72f else 0.16f
                            }
                            suspend fun relOk(scale: Float): Boolean {
                                val cand33 = preRel.copyOf()
                                for (r in 0 until rLen) {
                                    val off = r * 33
                                    for (d in 0 until 20) {
                                        cand33[off + d] = (preRel[off + d] + scale * dRel[d])
                                            .coerceIn(M33Contract.M33_MIN[d], M33Contract.M33_MAX[d])
                                    }
                                }
                                val ca = predictAreaBatch6(tract2AreaFile, normalizeFlatTract20(cand33, rLen), rLen)
                                for (r in 0 until rLen) {
                                    if (ca[r * 6 + 4] < z4Fl[r] - 1e-4f) return false
                                    var ob = Float.POSITIVE_INFINITY
                                    for (z in 0 until 4) ob = min(ob, ca[r * 6 + z])
                                    if (ob < oralFl[r] - 1e-4f) return false
                                }
                                return true
                            }
                            if (!relOk(1.0f)) {
                                var loR = 0.0f
                                var hiR = 1.0f
                                repeat(7) {
                                    val midR = 0.5f * (loR + hiR)
                                    if (relOk(midR)) loR = midR else hiR = midR
                                }
                                relScale = loR
                            }
                        }
                    }

                    for (r in 0 until rLen) {
                        val t = rs0 + r
                        val off = t * 33
                        val bOff = r * 33
                        val preLh = preRel[bOff + 19]
                        val isVoqs = voqsS14Mask50 != null && voqsS14Mask50[t]
                        for (d in 0 until 20) {
                            if (d == 19 && isVoqs) {
                                m33PhysFlat[off + 19] = preLh
                            } else {
                                m33PhysFlat[off + d] = (preRel[bOff + d] + relScale * dRel[d])
                                    .coerceIn(M33Contract.M33_MIN[d], M33Contract.M33_MAX[d])
                            }
                        }
                        if (phase3LhBase50 != null && phase3LhDelta50 != null) {
                            phase3LhBase50[t] = preLh
                            phase3LhDelta50[t] = if (isVoqs) 0f else (relScale * dRel[19])
                        }
                    }
                    M33Phase3DiacriticRules.applyOptbSafeSourceDelta(
                        segBaseFlat = preRel,
                        segOutFlat = m33PhysFlat,
                        outOffsetFrames = rs0,
                        frameCount = rLen,
                        delta33 = dRel,
                        env = envRel,
                        scale = relScale,
                        f0Seg = rawF0_50,
                        f0Offset = rs0,
                        voSeg = voicedIn50,
                        voOffset = rs0,
                        allowSource = isSon && !cjob.hasExplPhon,
                        voLockedSeg = voLockedAll50,
                        voLockedOffset = rs0,
                        prLockedSeg = prLockedAll50,
                        prLockedOffset = rs0,
                    )
                }
            }

            // 2c. CV carryover tail into immediately following unmarked voiced vowel (<= 3 frames & <= 45% dur)
            val nxtIdx = cjob.groupIdx + 1
            if (nxtIdx in groupMetaList.indices) {
                val nxtMeta = groupMetaList[nxtIdx]
                if (nxtMeta.singleSpan && !nxtMeta.isSil && !nxtMeta.isClosure && nxtMeta.isVoiced) {
                    val nxtIpaLk = IpaPhonetics32.canonicalizeIpaLookup(nxtMeta.ipa)
                    val nxtNfd = IpaPhonetics32.decomposePrecomposedIpa(IpaPhonetics32.canonicalizeAffricateIpa(nxtIpaLk))
                    if (!nxtNfd.any { it in M33Phase3DiacriticRules.ATR_RTR_DIACRITICS }) {
                        val (nxtBase, _) = IpaPhonetics32.validateIpaDiacriticsBase(nxtNfd)
                        val nxtInfo = IpaPhonetics32.classifyIpaForDiacritics(nxtBase)
                        if (nxtInfo.kind == "vowel") {
                            val vFrames = max(1, nxtMeta.s1 - nxtMeta.s0)
                            val nT = min(tailW.size, max(1, (vFrames * 0.45).toInt()))
                            val tv0 = max(0, max(nxtMeta.s0, consEndMax))
                            val tv1 = min(n50, min(nxtMeta.s1, tv0 + nT))
                            if (tv1 > tv0 && !isTailBlocked(tv0, tv1)) {
                                val tLen = tv1 - tv0
                                val preTail = m33PhysFlat.copyOfRange(tv0 * 33, tv1 * 33)
                                val envT = FloatArray(tLen) { r -> tailW[r] }
                                var tScale = 1.0f
                                if (tract2AreaFile != null) {
                                    runCatching {
                                        val ba6T = predictAreaBatch6(tract2AreaFile, normalizeFlatTract20(preTail, tLen), tLen)
                                        val flT = FloatArray(tLen) { r ->
                                            var mn = Float.POSITIVE_INFINITY
                                            for (z in 0 until 5) mn = min(mn, ba6T[r * 6 + z])
                                            min(0.20f, if (mn.isFinite()) mn else 0.20f)
                                        }
                                        suspend fun tailOk(scale: Float): Boolean {
                                            val cand33 = preTail.copyOf()
                                            for (r in 0 until tLen) {
                                                val off = r * 33
                                                val w = envT[r] * scale
                                                for (d in 0 until 20) {
                                                    cand33[off + d] = (preTail[off + d] + w * dTail[d])
                                                        .coerceIn(M33Contract.M33_MIN[d], M33Contract.M33_MAX[d])
                                                }
                                            }
                                            val ca = predictAreaBatch6(tract2AreaFile, normalizeFlatTract20(cand33, tLen), tLen)
                                            for (r in 0 until tLen) {
                                                var mn = Float.POSITIVE_INFINITY
                                                for (z in 0 until 5) mn = min(mn, ca[r * 6 + z])
                                                if (mn < flT[r] - 1e-4f) return false
                                            }
                                            return true
                                        }
                                        if (!tailOk(1.0f)) {
                                            var loT = 0.0f
                                            var hiT = 1.0f
                                            repeat(7) {
                                                val midT = 0.5f * (loT + hiT)
                                                if (tailOk(midT)) loT = midT else hiT = midT
                                            }
                                            tScale = loT
                                        }
                                    }
                                }
                                for (r in 0 until tLen) {
                                    val t = tv0 + r
                                    val off = t * 33
                                    val bOff = r * 33
                                    val preLh = preTail[bOff + 19]
                                    val isVoqs = voqsS14Mask50 != null && voqsS14Mask50[t]
                                    val w = envT[r] * tScale
                                    for (d in 0 until 20) {
                                        if (d == 19 && isVoqs) {
                                            m33PhysFlat[off + 19] = preLh
                                        } else {
                                            m33PhysFlat[off + d] = (preTail[bOff + d] + w * dTail[d])
                                                .coerceIn(M33Contract.M33_MIN[d], M33Contract.M33_MAX[d])
                                        }
                                    }
                                    if (phase3LhBase50 != null && phase3LhDelta50 != null) {
                                        phase3LhBase50[t] = preLh
                                        phase3LhDelta50[t] = if (isVoqs) 0f else (w * dTail[19])
                                    }
                                }
                                val nxtHasExplPhon = nxtNfd.any { it in M33Phase3DiacriticRules.EXPLICIT_PHONATION_FOR_SRC_SKIP }
                                M33Phase3DiacriticRules.applyOptbSafeSourceDelta(
                                    segBaseFlat = preTail,
                                    segOutFlat = m33PhysFlat,
                                    outOffsetFrames = tv0,
                                    frameCount = tLen,
                                    delta33 = dTail,
                                    env = envT,
                                    scale = tScale,
                                    f0Seg = rawF0_50,
                                    f0Offset = tv0,
                                    voSeg = voicedIn50,
                                    voOffset = tv0,
                                    allowSource = !cjob.hasExplPhon && !nxtHasExplPhon,
                                    voLockedSeg = voLockedAll50,
                                    voLockedOffset = tv0,
                                    prLockedSeg = prLockedAll50,
                                    prLockedOffset = tv0,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun appendSegmentArticulatoryPins(
        effIpa: String,
        role: String,
        isCl: Boolean,
        isRel: Boolean,
        isAsp: Boolean,
        segVoiced: Boolean,
        hasSepRelAndAsp: Boolean,
        s0: Int,
        s1: Int,
        spanLen: Int,
        nFrames: Int,
        pf32: FloatArray,
        rawBase33: FloatArray,
        tract2AreaFile: File?,
        fvPostAspG50: FloatArray,
        deferredPins: MutableList<DeferredPin>,
        deferredSrcPins: MutableList<DeferredSrcPin>,
        effIpaOrig: String = effIpa,
        p3VowelJob: Phase3VowelJob? = null,
        p2RaOovEntries: MutableList<P2RaOovEntry>? = null,
    ) {
        val effNfd = IpaPhonetics32.nfd(IpaPhonetics32.canonicalizeAffricateIpa(effIpaOrig))
        val effIgnored = IpaPhonetics32.computeIgnoredDiacritics(effNfd)
        val recomposePin = !isCl && IpaPhonetics32.needsM33RecomposePin(effIpa)
        val exactInVocab = if (recomposePin) false else poseBank.isExactCanonicalSymbol(effIpa)
        val tmpl = if (recomposePin) null else poseBank.lookupDynamicTemplate(effIpa)
        var useDyn = tmpl != null && (
            tmpl.vocabId == null || !exactInVocab || tmpl.symbol in IpaPhonetics32.COLLISION_FORCE_REF_DYN
            )
        val useCanonPose = tmpl != null && tmpl.symbol in IpaPhonetics32.FORCE_REF_USE_CANONICAL_POSE
        if (useDyn && isCl && useCanonPose) {
            // Do NOT overwrite tight IPA2Tract-Lite + canonical closure with unclosed 2-take template (e.g. cʰ)
            useDyn = false
        }
        if (useDyn && tmpl != null) {
            val useCanonicalForSpan = !isCl && useCanonPose
            if (useCanonicalForSpan || tmpl.traj16x33Norm.size >= 33) {
                val pinEdge = if (useCanonicalForSpan) 0.45f else if (spanLen >= 3) 0.14f else 0.28f
                val dyn20 = FloatArray(spanLen * 20)
                val dynSrc13 = FloatArray(spanLen * 13)
                if (useCanonicalForSpan) {
                    val poseOff = s0 * 33
                    for (r in 0 until spanLen) {
                        System.arraycopy(rawBase33, poseOff, dyn20, r * 20, 20)
                        System.arraycopy(rawBase33, poseOff + 20, dynSrc13, r * 13, 13)
                    }
                } else {
                    val nPts = tmpl.traj16x33Norm.size / 33
                    val halfN = max(2, nPts / 2)
                    val rStart: Int
                    val rEnd: Int
                    when {
                        isCl && !isRel -> {
                            rStart = 0
                            rEnd = min(nPts, if (hasSepRelAndAsp) max(2, (nPts * 3) / 8) else halfN)
                        }
                        role == "release" && hasSepRelAndAsp -> {
                            val r0 = max(2, (nPts * 3) / 8).coerceAtMost(max(0, nPts - 1))
                            val r1 = max(r0 + 2, (nPts * 5) / 8).coerceAtMost(nPts)
                            rStart = r0
                            rEnd = r1
                        }
                        role == "aspiration" && hasSepRelAndAsp -> {
                            rStart = max(4, (nPts * 5) / 8).coerceAtMost(max(0, nPts - 1))
                            rEnd = nPts
                        }
                        isRel && !isCl -> {
                            rStart = max(0, nPts - halfN)
                            rEnd = nPts
                        }
                        else -> {
                            rStart = 0
                            rEnd = nPts
                        }
                    }
                    val resampled20 = resampleTemplateCols(tmpl.traj16x33Norm, rStart, rEnd, 0, 20, spanLen)
                    val resampled13 = resampleTemplateCols(tmpl.traj16x33Norm, rStart, rEnd, 20, 13, spanLen)
                    System.arraycopy(resampled20, 0, dyn20, 0, dyn20.size)
                    System.arraycopy(resampled13, 0, dynSrc13, 0, dynSrc13.size)
                }
                val bell = bellEnv(spanLen, peak = 0.95f, edge = pinEdge)
                val pin20 = FloatArray(spanLen * 20)
                for (r in 0 until spanLen) {
                    for (c in 0 until 20) pin20[r * 20 + c] = bell[r] * tmpl.organMask20[c]
                }
                deferredPins.add(DeferredPin(s0, s1, dyn20, pin20))

                if (!segVoiced) {
                    for (r in 0 until spanLen) {
                        dynSrc13[r * 13 + 5] = min(dynSrc13[r * 13 + 5], -0.04f)
                        if (!useCanonPose) {
                            dynSrc13[r * 13 + 0] = min(dynSrc13[r * 13 + 0], 0.475f)
                        }
                    }
                }
                if (!isCl && tmpl.symbol == "ʡ") {
                    for (r in 0 until spanLen) {
                        dynSrc13[r * 13 + 0] = max(dynSrc13[r * 13 + 0], 0.0625f)
                    }
                }
                val bellSrc = bellEnv(spanLen, peak = if (useCanonPose) 0.86f else 0.82f, edge = pinEdge)
                val pin13 = FloatArray(spanLen * 13)
                for (r in 0 until spanLen) {
                    for (c in intArrayOf(0, 1, 2, 3, 5, 10, 11)) pin13[r * 13 + c] = bellSrc[r]
                }
                deferredSrcPins.add(DeferredSrcPin(s0, s1, dynSrc13, pin13))
            }
        } else if (!exactInVocab && !isCl) {
            val org20 = IpaPhonetics32.computeM33OrganMask20(effIpa)
            val bell = bellEnv(spanLen, peak = 0.88f, edge = if (spanLen >= 3) 0.14f else 0.25f)
            val pose33 = rawBase33.copyOfRange(s0 * 33, s0 * 33 + 33)
            var pose20Target = pose33.copyOfRange(0, 20)
            val fvSeg = IpaPhonetics32.parseFricativizedVowel(effIpa)
            if (fvSeg != null) {
                val vPart = fvSeg.vowelPart
                val fPart = fvSeg.fricativePart
                val fw = fvSeg.fricWeight
                if (tract2AreaFile != null) {
                    runCatching {
                        val pVN = poseBank.lookupPoseNorm(vPart, isClosure = false, isAspiration = false)
                        val pFN = poseBank.lookupPoseNorm(fPart, isClosure = false, isAspiration = false)
                        val pv20 = M33Contract.denormalizeM33(pVN)
                        val pf20 = M33Contract.denormalizeM33(pFN)
                        val wf20 = IpaPhonetics32.computeM33OrganMask20(fPart)
                        val curA = predictOralMinArea4(tract2AreaFile, pose20Target)
                        if (curA < 0.06f || curA > 0.22f) {
                            var loA = 0.18f
                            var hiA = 0.88f
                            var bestP20 = pose20Target
                            var bestErr = abs(curA - 0.12f)
                            val basePhys33 = M33Contract.denormalizeM33(pose33)
                            for (step in 0 until 6) {
                                val midA = 0.5f * (loA + hiA)
                                val candFull = basePhys33.copyOf()
                                for (d in 0 until 20) {
                                    val aD = if (wf20[d] >= 0.70f) min(0.92f, midA + 0.10f) else midA * 0.75f
                                    candFull[d] = ((1f - aD) * pv20[d] + aD * pf20[d])
                                        .coerceIn(M33Contract.M33_MIN[d], M33Contract.M33_MAX[d])
                                }
                                val candN20 = M33Contract.normalizeM33(candFull).copyOfRange(0, 20)
                                val candA = predictOralMinArea4(tract2AreaFile, candN20)
                                val err = abs(candA - 0.12f)
                                if (err < bestErr) {
                                    bestErr = err
                                    bestP20 = candN20
                                }
                                if (candA > 0.12f) loA = midA else hiA = midA
                            }
                            pose20Target = bestP20
                        }
                    }
                }
                val fvSrc13 = FloatArray(spanLen * 13)
                val fvBell = bellEnv(spanLen, peak = if (fPart == "v" || fPart == "f") 0.86f else 0.76f, edge = 0.25f)
                val fvSrcMask = FloatArray(spanLen * 13)
                for (r in 0 until spanLen) {
                    System.arraycopy(pose33, 20, fvSrc13, r * 13, 13)
                    for (c in intArrayOf(0, 3, 5, 10, 11)) fvSrcMask[r * 13 + c] = fvBell[r]
                }
                deferredSrcPins.add(DeferredSrcPin(s0, s1, fvSrc13, fvSrcMask))
                if (fPart == "v" || fPart == "f") {
                    val postEnv = bellEnv(spanLen, peak = if (fw >= 0.45f) 0.58f else 0.52f, edge = 0.22f)
                    for (r in 0 until spanLen) {
                        val idx = s0 + r
                        if (idx in fvPostAspG50.indices) {
                            fvPostAspG50[idx] = max(fvPostAspG50[idx], postEnv[r])
                        }
                    }
                }
            }
            val static20 = FloatArray(spanLen * 20)
            val pin20 = FloatArray(spanLen * 20)
            for (r in 0 until spanLen) {
                System.arraycopy(pose20Target, 0, static20, r * 20, 20)
                for (c in 0 until 20) pin20[r * 20 + c] = bell[r] * org20[c]
            }
            if (spanLen == 2 && fvSeg == null && role != "nasal_release" && role != "lateral_release") {
                val actD2 = IpaPhonetics32.activeArticulatoryDiacritics(effIpa)
                val secDims2 = IpaPhonetics32.m33SecondaryDiacriticDims(actD2, pf32.copyOfRange(s0 * 32, s0 * 32 + 32))
                if (secDims2.isNotEmpty()) {
                    val secEnv2 = M33Phase3DiacriticRules.flatTopSecondaryEnv(2, peak = 0.88f, edgeScale = 0.6f)
                    for (r in 0 until 2) {
                        for (sd in secDims2) {
                            pin20[r * 20 + sd] = secEnv2[r] * org20[sd]
                        }
                    }
                }
            }
            val pinIdxAdded = deferredPins.size
            deferredPins.add(DeferredPin(s0, s1, static20, pin20))
            if (p2RaOovEntries != null && (role == "release" || role == "aspiration") && !isCl && fvSeg == null) {
                p2RaOovEntries.add(P2RaOovEntry(role, s0, s1, pinIdxAdded, pose20Target.copyOf(), org20.copyOf(), effIpa))
            }
        }

        // Pure velum opening (VO/VS), lateral release, voiceless nasal & weak fricative bell pins
        if (!isCl && effNfd.contains('\u0303') && '\u0303' !in effIgnored) {
            val velPoseN = if (p3VowelJob != null) {
                poseBank.lookupPoseNorm("${p3VowelJob.base}\u0303", isClosure = false)
            } else {
                rawBase33.copyOfRange(s0 * 33, s0 * 33 + 33)
            }
            val vel20 = FloatArray(spanLen * 20)
            val velMask = FloatArray(spanLen * 20)
            val bellVs = bellEnv(spanLen, peak = 0.88f, edge = 0.35f)
            val bellVo = bellEnv(spanLen, peak = 0.92f, edge = 0.35f)
            for (r in 0 until spanLen) {
                System.arraycopy(velPoseN, 0, vel20, r * 20, 20)
                velMask[r * 20 + 6] = bellVs[r]
                velMask[r * 20 + 7] = bellVo[r]
            }
            deferredPins.add(DeferredPin(s0, s1, vel20, velMask))
        } else if (role == "nasal_release" ||
            (!isCl && effNfd.contains('ⁿ') && 'ⁿ' !in effIgnored && !effNfd.contains('\u031a') && !effNfd.contains('ˡ'))
        ) {
            val targetVoPhys = if (role == "nasal_release") 0.70f else 0.55f
            val targetVoNorm = 2f * (targetVoPhys - M33Contract.M33_MIN[7]) / (M33Contract.M33_MAX[7] - M33Contract.M33_MIN[7]) - 1f
            val velRel20 = FloatArray(spanLen * 20)
            val velRelMask = FloatArray(spanLen * 20)
            val bellVs = bellEnv(spanLen, peak = 0.85f, edge = 0.40f)
            val bellVo = bellEnv(spanLen, peak = 0.95f, edge = 0.45f)
            for (r in 0 until spanLen) {
                System.arraycopy(rawBase33, s0 * 33, velRel20, r * 20, 20)
                velRel20[r * 20 + 7] = max(velRel20[r * 20 + 7], targetVoNorm)
                velRelMask[r * 20 + 6] = bellVs[r]
                velRelMask[r * 20 + 7] = bellVo[r]
            }
            deferredPins.add(DeferredPin(s0, s1, velRel20, velRelMask))
            if (role == "nasal_release" && !segVoiced) {
                val nrPhys = M33Contract.denormalizeM33(rawBase33.copyOfRange(s0 * 33, s0 * 33 + 33))
                nrPhys[20] = max(nrPhys[20], 880f)
                nrPhys[21] = max(nrPhys[21], 0.088f)
                nrPhys[22] = max(nrPhys[22], 0.088f)
                nrPhys[23] = max(nrPhys[23], 0.025f)
                nrPhys[25] = min(nrPhys[25], -0.05f)
                nrPhys[30] = max(nrPhys[30], 0.08f)
                val nrNorm = M33Contract.normalizeM33(nrPhys)
                val nrSrc = FloatArray(spanLen * 13)
                val nrMask = FloatArray(spanLen * 13)
                for (r in 0 until spanLen) {
                    System.arraycopy(nrNorm, 20, nrSrc, r * 13, 13)
                    for (c in intArrayOf(0, 1, 2, 3, 5, 10)) nrMask[r * 13 + c] = 0.78f
                }
                deferredSrcPins.add(DeferredSrcPin(s0, s1, nrSrc, nrMask))
            }
        } else if (role == "lateral_release" ||
            (!isCl && effNfd.contains('ˡ') && 'ˡ' !in effIgnored && !effNfd.contains('\u031a') && !effNfd.contains('ⁿ'))
        ) {
            val ts2Norm = 2f * (0.0f - M33Contract.M33_MIN[15]) / (M33Contract.M33_MAX[15] - M33Contract.M33_MIN[15]) - 1f
            val ts3Norm = 2f * (-0.90f - M33Contract.M33_MIN[16]) / (M33Contract.M33_MAX[16] - M33Contract.M33_MIN[16]) - 1f
            val latRel20 = FloatArray(spanLen * 20)
            val latRelMask = FloatArray(spanLen * 20)
            val bellTs2 = bellEnv(spanLen, peak = 0.90f, edge = 0.40f)
            val bellTs3 = bellEnv(spanLen, peak = 0.98f, edge = 0.55f)
            for (r in 0 until spanLen) {
                System.arraycopy(rawBase33, s0 * 33, latRel20, r * 20, 20)
                latRel20[r * 20 + 15] = min(latRel20[r * 20 + 15], ts2Norm)
                latRel20[r * 20 + 16] = min(latRel20[r * 20 + 16], ts3Norm)
                latRelMask[r * 20 + 15] = bellTs2[r]
                latRelMask[r * 20 + 16] = bellTs3[r]
            }
            deferredPins.add(DeferredPin(s0, s1, latRel20, latRelMask))
            if (role == "lateral_release" && !segVoiced) {
                val lrPhys = M33Contract.denormalizeM33(rawBase33.copyOfRange(s0 * 33, s0 * 33 + 33))
                lrPhys[20] = max(lrPhys[20], 880f)
                lrPhys[21] = max(lrPhys[21], 0.088f)
                lrPhys[22] = max(lrPhys[22], 0.088f)
                lrPhys[23] = max(lrPhys[23], 0.025f)
                lrPhys[25] = min(lrPhys[25], -0.05f)
                lrPhys[30] = max(lrPhys[30], 0.08f)
                val lrNorm = M33Contract.normalizeM33(lrPhys)
                val lrSrc = FloatArray(spanLen * 13)
                val lrMask = FloatArray(spanLen * 13)
                for (r in 0 until spanLen) {
                    System.arraycopy(lrNorm, 20, lrSrc, r * 13, 13)
                    for (c in intArrayOf(0, 1, 2, 3, 5, 10)) lrMask[r * 13 + c] = 0.78f
                }
                deferredSrcPins.add(DeferredSrcPin(s0, s1, lrSrc, lrMask))
            }
        } else if (!isCl && !segVoiced && pf32[s0 * 32 + 13] >= 0.5f) {
            val vnVsNorm = 2f * (0.82f - M33Contract.M33_MIN[6]) / (M33Contract.M33_MAX[6] - M33Contract.M33_MIN[6]) - 1f
            val vnVoNorm = 2f * (0.85f - M33Contract.M33_MIN[7]) / (M33Contract.M33_MAX[7] - M33Contract.M33_MIN[7]) - 1f
            val vn20 = FloatArray(spanLen * 20)
            val vnMask = FloatArray(spanLen * 20)
            val bellVs = bellEnv(spanLen, peak = 0.88f, edge = 0.40f)
            val bellVo = bellEnv(spanLen, peak = 0.95f, edge = 0.45f)
            for (r in 0 until spanLen) {
                System.arraycopy(rawBase33, s0 * 33, vn20, r * 20, 20)
                vn20[r * 20 + 6] = max(vn20[r * 20 + 6], vnVsNorm)
                vn20[r * 20 + 7] = max(vn20[r * 20 + 7], vnVoNorm)
                vnMask[r * 20 + 6] = bellVs[r]
                vnMask[r * 20 + 7] = bellVo[r]
            }
            deferredPins.add(DeferredPin(s0, s1, vn20, vnMask))
        } else if (!isCl && !segVoiced && (effIpa == "f" || effIpa == "θ")) {
            val wkSrc = FloatArray(spanLen * 13)
            val wkMask = FloatArray(spanLen * 13)
            val wkBell = bellEnv(spanLen, peak = 0.72f, edge = 0.25f)
            for (r in 0 until spanLen) {
                System.arraycopy(rawBase33, s0 * 33 + 20, wkSrc, r * 13, 13)
                for (c in intArrayOf(0, 5, 10)) wkMask[r * 13 + c] = wkBell[r]
            }
            deferredSrcPins.add(DeferredSrcPin(s0, s1, wkSrc, wkMask))
            if (effIpa == "f") {
                val ldFloor = 2f * (0.42f - M33Contract.M33_MIN[5]) / (M33Contract.M33_MAX[5] - M33Contract.M33_MIN[5]) - 1f
                val f20 = FloatArray(spanLen * 20)
                val fMask = FloatArray(spanLen * 20)
                val fBell = bellEnv(spanLen, peak = 0.75f, edge = 0.25f)
                for (r in 0 until spanLen) {
                    System.arraycopy(rawBase33, s0 * 33, f20, r * 20, 20)
                    f20[r * 20 + 5] = max(f20[r * 20 + 5], ldFloor)
                    fMask[r * 20 + 5] = fBell[r]
                }
                deferredPins.add(DeferredPin(s0, s1, f20, fMask))
            }
        }

        // Restore sibilant frication release on voiced affricates `dʑ` (also `ȡʑ`/`ʥ`) and `dz` (`ʣ`)
        if (!isCl && !isAsp && segVoiced && (role == "release" || role == "normal") && !IpaPhonetics32.hasPhonationDiacritics(effIpa)) {
            val affricClean = buildString {
                for (ch in IpaPhonetics32.canonicalizeAffricateIpa(IpaPhonetics32.canonicalizeIpaLookup(effIpa)).trim()) {
                    if (ch !in "ːˑˈˌ˘") append(ch)
                }
            }
            if (affricClean == "dʑ" || affricClean == "dz") {
                val sibPoseN: FloatArray?
                val sibPrMin: Float
                val sibRaTgt: Float
                val sibDims: Array<Pair<Int, Float>>
                val sibWt: Float
                val sibWs: Float
                if (affricClean == "dʑ") {
                    val tmplSib = poseBank.lookupDynamicTemplate("ʑ")
                    sibPoseN = if (tmplSib != null && tmplSib.traj16x33Norm.size >= 12 * 33) {
                        FloatArray(33) { c ->
                            var acc = 0f
                            for (r in 4 until 12) acc += tmplSib.traj16x33Norm[r * 33 + c]
                            acc / 8f
                        }
                    } else {
                        poseBank.lookupRawPoseNorm("ʑ")
                    }
                    sibPrMin = 1110f
                    sibRaTgt = 0.58f
                    sibDims = arrayOf(8 to 0.45f, 10 to 0.90f, 11 to 1.00f, 12 to 0.90f, 13 to 0.95f, 15 to 0.85f, 16 to 1.00f)
                    sibWt = 0.68f
                    sibWs = 0.45f
                } else {
                    sibPoseN = poseBank.lookupRawPoseNorm("z")
                    sibPrMin = 1150f
                    sibRaTgt = 0.54f
                    sibDims = arrayOf(10 to 0.95f, 11 to 1.00f, 12 to 0.85f, 13 to 0.85f, 15 to 0.85f, 16 to 1.00f)
                    sibWt = 0.72f
                    sibWs = 0.50f
                }
                if (sibPoseN != null) {
                    val sibEnv = when {
                        spanLen <= 1 -> floatArrayOf(1f)
                        role == "release" -> FloatArray(spanLen) { r -> 1.0f - (0.22f * r.toFloat() / (spanLen - 1).toFloat()) }
                        else -> bellEnv(spanLen, peak = 0.90f, edge = 0.30f)
                    }
                    val sib20 = FloatArray(spanLen * 20)
                    val sibMask20 = FloatArray(spanLen * 20)
                    for (r in 0 until spanLen) {
                        System.arraycopy(sibPoseN, 0, sib20, r * 20, 20)
                        for ((dimI, dimW) in sibDims) {
                            sibMask20[r * 20 + dimI] = sibEnv[r] * (sibWt * dimW)
                        }
                    }
                    deferredPins.add(DeferredPin(s0, s1, sib20, sibMask20))

                    val sibSrcPhys = M33Contract.denormalizeM33(sibPoseN)
                    sibSrcPhys[20] = max(sibSrcPhys[20], sibPrMin)
                    sibSrcPhys[25] = sibRaTgt
                    val sibSrcNorm = M33Contract.normalizeM33(sibSrcPhys)
                    val sibSrc13 = FloatArray(spanLen * 13)
                    val sibSrcMask = FloatArray(spanLen * 13)
                    for (r in 0 until spanLen) {
                        System.arraycopy(sibSrcNorm, 20, sibSrc13, r * 13, 13)
                        sibSrcMask[r * 13 + 0] = sibEnv[r] * sibWs
                        sibSrcMask[r * 13 + 5] = sibEnv[r] * sibWs
                    }
                    deferredSrcPins.add(DeferredSrcPin(s0, s1, sibSrc13, sibSrcMask))
                }
            }
        }
    }

    private data class OnsetNasalPin(
        val startFrame: Int,
        val endFrame: Int,
        val dims: IntArray,
        val zone: Int,
        val pose20: FloatArray,
        val bell: FloatArray,
    )

    suspend fun synthesizeFromControlTrack(
        track50: ArticulatoryTrack50Hz,
        speakerProfile: SpeakerProfile = SpeakerProfile.MALE_JD2,
        customSpeakerEmb: FloatArray? = null,
        voqsPreset: VoqsPresetId = VoqsPresetId.MODAL,
        timbreAnchor: TimbreAnchorSpec? = null,
        spans: List<AnnotationSpanInput> = emptyList(),
        stepHz: Int = 200,
    ): Pair<FloatArray, Int> {
        val (pcm24k, _) = synthesizeFromControlTrack24k(
            track50 = track50,
            speakerProfile = speakerProfile,
            customSpeakerEmb = customSpeakerEmb,
            voqsPreset = voqsPreset,
            timbreAnchor = timbreAnchor,
            spans = spans,
            stepHz = stepHz,
        )
        val pcm48k = AudioResampler2x.upsample24kTo48k(pcm24k, peakGuard = false)
        val hpf = AudioPostProcessor.StreamingHighPass26Hz(sampleRate = M33Contract.SAMPLE_RATE_48K)
        val filtered = hpf.process(pcm48k, pcm48k.size)
        val limited = AudioPostProcessor.softLimit(filtered, gain = 1.0, knee = 0.92, ceiling = 0.99)
        return limited to M33Contract.SAMPLE_RATE_48K
    }

    suspend fun synthesizeFromControlTrack24k(
        track50: ArticulatoryTrack50Hz,
        speakerProfile: SpeakerProfile = SpeakerProfile.MALE_JD2,
        customSpeakerEmb: FloatArray? = null,
        voqsPreset: VoqsPresetId = VoqsPresetId.MODAL,
        timbreAnchor: TimbreAnchorSpec? = null,
        spans: List<AnnotationSpanInput> = emptyList(),
        stepHz: Int = 200,
        chunkFrames50Hz: Int = DEFAULT_MAX_CHUNK_FRAMES,
    ): Pair<FloatArray, Int> = withContext(Dispatchers.Default) {
        require(NativeDspBridge.isAvailable) { "原生语音合成引擎库（Native DSP）未加载，请重新安装或重启应用" }
        require(track50.frames > 0) { "Control track must have > 0 frames" }
        val tract2VoxModel = requireModelFile(MODEL_TRACT2VOX)
        val morphedTrack = applyVoqsMorphIfNeeded(track50, voqsPreset)
        val anchorPack = timbreAnchor?.let { TimbreAnchorSupport.buildM33Anchor50Hz(it) }
        val totalFrames = morphedTrack.frames
        val maxF = chunkFrames50Hz.coerceAtLeast(50)
        val hardMaxF = max(maxF + 100, DEFAULT_HARD_MAX_FRAMES)
        val chunks = planControlChunks(
            track50 = morphedTrack,
            spans = spans,
            stepHz = stepHz,
            maxFrames = maxF,
            hardMaxFrames = hardMaxF,
            splitOnPauses = true,
        )
        if (chunks.size <= 1) {
            val pcm24k = runVocoderStage(
                tract2VoxFile = tract2VoxModel,
                track50 = morphedTrack,
                speakerProfile = speakerProfile,
                customSpeakerEmb = customSpeakerEmb,
                anchorPack = anchorPack,
            )
            return@withContext pcm24k to M33Contract.SAMPLE_RATE_24K
        }

        val overlap50 = 10
        val hop24k = 480
        val xfade24k = VOCODER_XFADE_SAMPLES_24K
        val parts = ArrayList<Triple<FloatArray, Boolean, Int>>(chunks.size)
        for ((chunkIdx, spec) in chunks.withIndex()) {
            val cursor = spec.startFrame.coerceIn(0, totalFrames)
            val coreEnd = spec.endFrame.coerceIn(cursor, totalFrames)
            if (coreEnd <= cursor) continue
            val isFinal = (chunkIdx == chunks.lastIndex) || (coreEnd >= totalFrames)
            val ctxL = min(overlap50, cursor)
            val ctxR = min(overlap50, totalFrames - coreEnd)
            val wStart = cursor - ctxL
            val wEnd = coreEnd + ctxR
            val subTrack = ArticulatoryTrack50Hz(
                frames = wEnd - wStart,
                m33PhysFlat = morphedTrack.m33PhysFlat.copyOfRange(wStart * 33, wEnd * 33),
                f0Hz = morphedTrack.f0Hz.copyOfRange(wStart, wEnd),
                voiced = morphedTrack.voiced.copyOfRange(wStart, wEnd),
            )
            val raw24k = runVocoderStage(tract2VoxModel, subTrack, speakerProfile, customSpeakerEmb, anchorPack)
            val coreStartSmp = ctxL * hop24k
            val coreLenSmp = (coreEnd - cursor) * hop24k
            val headOv = if (parts.isNotEmpty() && !spec.leftIsSilence) min(xfade24k, coreStartSmp) else 0
            val sliceStart = (coreStartSmp - headOv).coerceIn(0, raw24k.size)
            val sliceEnd = (coreStartSmp + coreLenSmp).coerceIn(sliceStart, raw24k.size)
            val seg = raw24k.copyOfRange(sliceStart, sliceEnd)
            parts.add(Triple(seg, spec.leftIsSilence, headOv))
        }
        val stitched24k = stitchChunks24kWithCosineXfade(
            chunks = parts.map { (seg, leftSil, headOv) -> Chunk24kSlice(seg, leftSil, headOv) },
            expectedSamples = totalFrames * hop24k,
            xfadeSamples = xfade24k,
        )
        stitched24k to M33Contract.SAMPLE_RATE_24K
    }

    suspend fun synthesizeFromControlTrackStreamWithOverlap(
        track50: ArticulatoryTrack50Hz,
        speakerProfile: SpeakerProfile = SpeakerProfile.MALE_JD2,
        customSpeakerEmb: FloatArray? = null,
        voqsPreset: VoqsPresetId = VoqsPresetId.MODAL,
        chunkFrames50Hz: Int = DEFAULT_MAX_CHUNK_FRAMES,
        timbreAnchor: TimbreAnchorSpec? = null,
        spans: List<AnnotationSpanInput> = emptyList(),
        stepHz: Int = 200,
        firstChunkMaxFrames: Int? = DEFAULT_FIRST_STREAM_FRAMES,
        plannedChunks: List<ControlChunkSpec>? = null,
        onChunk: suspend (StreamAudioChunk) -> Unit,
    ) = withContext(Dispatchers.Default) {
        require(NativeDspBridge.isAvailable) { "原生语音合成引擎库（Native DSP）未加载，请重新安装或重启应用" }
        require(track50.frames > 0) { "Control track must have > 0 frames" }
        val tract2VoxModel = requireModelFile(MODEL_TRACT2VOX)
        val fullTrack = applyVoqsMorphIfNeeded(track50, voqsPreset)
        val anchorPack = timbreAnchor?.let { TimbreAnchorSupport.buildM33Anchor50Hz(it) }
        val totalFrames = fullTrack.frames
        val chunks = if (!plannedChunks.isNullOrEmpty()) {
            plannedChunks
        } else {
            val maxF = chunkFrames50Hz.coerceAtLeast(50)
            val hardMaxF = max(maxF + 100, DEFAULT_HARD_MAX_FRAMES)
            planControlChunks(
                track50 = fullTrack,
                spans = spans,
                stepHz = stepHz,
                maxFrames = maxF,
                hardMaxFrames = hardMaxF,
                firstChunkMaxFrames = firstChunkMaxFrames,
                splitOnPauses = true,
            )
        }
        if (chunks.size <= 1) {
            val pcm24k = runVocoderStage(tract2VoxModel, fullTrack, speakerProfile, customSpeakerEmb, anchorPack)
            val pcm48k = AudioResampler2x.upsample24kTo48k(pcm24k, peakGuard = false)
            applyEdgeFade96(pcm48k, fadeIn = true, fadeOut = true)
            onChunk(
                StreamAudioChunk(
                    index = 0,
                    pcm48k = pcm48k,
                    startSample48k = 0,
                    coreStartSample48k = 0,
                    overlapLeftSamples = 0,
                    leftIsSilence = true,
                    rightIsSilence = true,
                    cutReason = chunks.firstOrNull()?.cutReason ?: "whole",
                    isFinal = true,
                ),
            )
            return@withContext
        }

        val overlap50 = 10
        val samplesPerFrame48k = 960
        for ((chunkIdx, spec) in chunks.withIndex()) {
            val cursor = spec.startFrame.coerceIn(0, totalFrames)
            val coreEnd = spec.endFrame.coerceIn(cursor, totalFrames)
            if (coreEnd <= cursor) continue
            val isFinal = (chunkIdx == chunks.lastIndex) || (coreEnd >= totalFrames)
            val wStart = max(0, cursor - overlap50)
            val wEnd = min(totalFrames, coreEnd + overlap50)
            val wFrames = wEnd - wStart
            if (wFrames <= 0) continue

            val subTrack = ArticulatoryTrack50Hz(
                frames = wFrames,
                m33PhysFlat = fullTrack.m33PhysFlat.copyOfRange(wStart * 33, wEnd * 33),
                f0Hz = fullTrack.f0Hz.copyOfRange(wStart, wEnd),
                voiced = fullTrack.voiced.copyOfRange(wStart, wEnd),
            )
            val sub24k = runVocoderStage(tract2VoxModel, subTrack, speakerProfile, customSpeakerEmb, anchorPack)
            val sub48k = AudioResampler2x.upsample24kTo48k(sub24k, peakGuard = false)

            val baseS0 = (cursor - wStart) * samplesPerFrame48k
            val coreStartSmp = cursor * samplesPerFrame48k
            val coreLenSmp = (coreEnd - cursor) * samplesPerFrame48k
            val overlapL = if (chunkIdx > 0 && !spec.leftIsSilence && baseS0 >= STREAM_OVERLAP_SAMPLES_48K) {
                min(STREAM_OVERLAP_SAMPLES_48K, coreStartSmp)
            } else {
                0
            }
            val sliceStart = (baseS0 - overlapL).coerceIn(0, sub48k.size)
            val sliceEnd = (baseS0 + coreLenSmp).coerceIn(sliceStart, sub48k.size)
            val seg = sub48k.copyOfRange(sliceStart, sliceEnd)
            applyEdgeFade96(seg, fadeIn = (chunkIdx == 0), fadeOut = isFinal)
            onChunk(
                StreamAudioChunk(
                    index = chunkIdx,
                    pcm48k = seg,
                    startSample48k = coreStartSmp - overlapL,
                    coreStartSample48k = coreStartSmp,
                    overlapLeftSamples = overlapL,
                    leftIsSilence = spec.leftIsSilence,
                    rightIsSilence = spec.rightIsSilence,
                    cutReason = spec.cutReason,
                    isFinal = isFinal,
                ),
            )
        }
    }

    suspend fun synthesizeFromControlTrackStream(
        track50: ArticulatoryTrack50Hz,
        speakerProfile: SpeakerProfile = SpeakerProfile.MALE_JD2,
        customSpeakerEmb: FloatArray? = null,
        voqsPreset: VoqsPresetId = VoqsPresetId.MODAL,
        chunkFrames50Hz: Int = DEFAULT_MAX_CHUNK_FRAMES,
        timbreAnchor: TimbreAnchorSpec? = null,
        spans: List<AnnotationSpanInput> = emptyList(),
        stepHz: Int = 200,
        firstChunkMaxFrames: Int? = DEFAULT_FIRST_STREAM_FRAMES,
        plannedChunks: List<ControlChunkSpec>? = null,
        onChunk: suspend (chunkIndex: Int, pcm48k: FloatArray, isFinal: Boolean) -> Unit,
    ) {
        var prevTail = FloatArray(0)
        synthesizeFromControlTrackStreamWithOverlap(
            track50 = track50,
            speakerProfile = speakerProfile,
            customSpeakerEmb = customSpeakerEmb,
            voqsPreset = voqsPreset,
            chunkFrames50Hz = chunkFrames50Hz,
            timbreAnchor = timbreAnchor,
            spans = spans,
            stepHz = stepHz,
            firstChunkMaxFrames = firstChunkMaxFrames,
            plannedChunks = plannedChunks,
        ) { chunk ->
            val ov = chunk.overlapLeftSamples.coerceIn(0, chunk.pcm48k.size)
            val core = chunk.pcm48k.copyOfRange(ov, chunk.pcm48k.size)
            if (ov > 0 && prevTail.size == ov) {
                for (k in 0 until ov) {
                    val w = 0.5 * (1.0 - cos(PI * (k + 0.5) / ov.toDouble()))
                    if (k < core.size) {
                        core[k] = ((1.0 - w) * prevTail[k].toDouble() + w * chunk.pcm48k[k].toDouble()).toFloat()
                    }
                }
            }
            prevTail = if (!chunk.isFinal && !chunk.rightIsSilence && core.size >= STREAM_OVERLAP_SAMPLES_48K) {
                core.copyOfRange(core.size - STREAM_OVERLAP_SAMPLES_48K, core.size)
            } else {
                FloatArray(0)
            }
            onChunk(chunk.index, core, chunk.isFinal)
        }
    }

    private suspend fun requireModelFile(id: String): File =
        sessionManager.resolvePackModelFile(id)
            ?: error("核心神经语音合成包模型未就绪: $id")

    private suspend fun detectProsodyVocabLimits(modelFile: File): Pair<Int, Int> {
        prosodyVocabLimitsCache[modelFile.absolutePath]?.let { return it }
        val limits = runCatching {
            sessionManager.withSession(modelFile, intraOpThreads = 1) { env, sess ->
                val pf = FloatArray(2 * 32)
                pf[1] = 1f
                pf[32 + 1] = 1f
                val ps = FloatArray(2 * 10)
                ps[1] = 1f
                ps[10 + 1] = 1f
                ps[10 + 2] = 1f
                ps[10 + 5] = 1f
                val lid = longArrayOf(LANG_JA.toLong(), LANG_JA.toLong())
                val pun = longArrayOf(0L, 2L)
                val role = longArrayOf(0L, 0L)
                var pfT: OnnxTensor? = null
                var psT: OnnxTensor? = null
                var lT: OnnxTensor? = null
                var puT: OnnxTensor? = null
                var rT: OnnxTensor? = null
                var hlT: OnnxTensor? = null
                var lhT: OnnxTensor? = null
                try {
                    pfT = OnnxTensor.createTensor(env, FloatBuffer.wrap(pf), longArrayOf(1, 2, 32))
                    psT = OnnxTensor.createTensor(env, FloatBuffer.wrap(ps), longArrayOf(1, 2, 10))
                    lT = OnnxTensor.createTensor(env, LongBuffer.wrap(lid), longArrayOf(1, 2))
                    puT = OnnxTensor.createTensor(env, LongBuffer.wrap(pun), longArrayOf(1, 2))
                    rT = OnnxTensor.createTensor(env, LongBuffer.wrap(role), longArrayOf(1, 2))
                    hlT = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(12L, 10L)), longArrayOf(1, 2))
                    lhT = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(10L, 11L)), longArrayOf(1, 2))
                    val base = mapOf(
                        "phon_feat" to pfT,
                        "pos_struct" to psT,
                        "lang_id" to lT,
                        "punct_id" to puT,
                        "role_id" to rT,
                    )
                    val outHl = sess.run(base + ("tone_stress_id" to hlT), setOf("f0_st3")).use { readFloatTensor(it, "f0_st3") }
                    val outLh = sess.run(base + ("tone_stress_id" to lhT), setOf("f0_st3")).use { readFloatTensor(it, "f0_st3") }
                    var maxDiff = 0f
                    val n = min(outHl.size, outLh.size)
                    for (k in 0 until n) maxDiff = max(maxDiff, abs(outHl[k] - outLh[k]))
                    if (maxDiff > 0.05f) 7 to 15 else 3 to 9
                } finally {
                    closeTensors(pfT, psT, lT, puT, rT, hlT, lhT)
                }
            }
        }.getOrDefault(7 to 15)
        prosodyVocabLimitsCache[modelFile.absolutePath] = limits
        return limits
    }

    private suspend fun runProsodyStage(
        modelFile: File,
        syllables: List<SynthesisSyllableInput>,
        baseF0Hz: Float,
        speedScale: Float,
        pitchScale: Float = 1.35f,
        toneSandhi: Boolean = true,
        splitStopsForDirectSynth: Boolean = true,
        uttPunctOverride: Int? = null,
        sourceText: String = "",
    ): ProsodyStageResult {
        val t0 = System.currentTimeMillis()
        val (maxLangId, maxToneId) = detectProsodyVocabLimits(modelFile)
        val jaAccentNative = maxLangId >= LANG_JA && maxToneId >= TONE_JA_FALL
        val nSyls = syllables.size
        val punctBySyl = IntArray(nSyls)
        val tidBySyl = IntArray(nSyls)
        val lidBySyl = IntArray(nSyls)
        val normalizedPhonesBySyl = ArrayList<List<String>>(nSyls)

        for (i in syllables.indices) {
            val item = syllables[i]
            val lStr = item.langHint.trim().lowercase()
            var lid = ProsodyLogicHelpers.mapLangHintToId(lStr)
            if (lid > maxLangId) lid = LANG_IPA
            lidBySyl[i] = lid
            var tid = ProsodyLogicHelpers.mapToneToId(item.tone, if (lStr == "cmn") "zh" else lStr, maxToneId)
            if (tid > maxToneId) tid = TONE_NONE
            tidBySyl[i] = tid
            punctBySyl[i] = when {
                item.isQuestion -> PUNCT_QUESTION
                item.pauseMs >= 300f -> PUNCT_PERIOD
                item.pauseMs >= 120f || item.phraseEnd -> PUNCT_COMMA
                else -> PUNCT_NONE
            }
            normalizedPhonesBySyl.add(item.phones.map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf("ə") })
        }
        val uttPunct = uttPunctOverride ?: if (nSyls > 0 && punctBySyl[nSyls - 1] != PUNCT_NONE) {
            punctBySyl[nSyls - 1]
        } else {
            PUNCT_PERIOD
        }
        if (nSyls > 0 && punctBySyl[nSyls - 1] == PUNCT_NONE) {
            punctBySyl[nSyls - 1] = uttPunct
        }

        if (toneSandhi) {
            ProsodyLogicHelpers.applyMandarinToneSandhi(
                texts = syllables.map { it.text },
                langIds = lidBySyl,
                toneIds = tidBySyl,
                punctBySyl = punctBySyl,
                explicitTones = BooleanArray(nSyls) { syllables[it].explicitTone },
            )
        }

        // Auto-assign Seoul Korean AP `THLH` (TONE_GEN_H=13 / TONE_GEN_L=15) when caller omits KO tones
        val koAccentBreaks = HashSet<Int>()
        for (i in 0 until nSyls) {
            if (syllables[i].accentPhraseEnd) koAccentBreaks.add(i)
        }
        if (maxToneId >= 15) {
            var koI = 0
            while (koI < nSyls) {
                if (lidBySyl[koI] != LANG_KO) {
                    koI++
                    continue
                }
                var koJ = koI
                while (koJ + 1 < nSyls &&
                    lidBySyl[koJ + 1] == LANG_KO &&
                    koJ !in koAccentBreaks &&
                    punctBySyl[koJ] == PUNCT_NONE
                ) {
                    koJ++
                }
                if ((koI..koJ).all { tidBySyl[it] == TONE_NONE }) {
                    val initHigh = ProsodyLogicHelpers.isKoApHighOnset(syllables[koI].text, normalizedPhonesBySyl[koI])
                    val seq = ProsodyLogicHelpers.assignKoApThlhIds(koJ - koI + 1, initHigh)
                    for (k in seq.indices) tidBySyl[koI + k] = seq[k]
                }
                koAccentBreaks.add(koJ)
                koI = koJ + 1
            }
        }

        // Phrase positions (include Japanese/Korean accentPhraseEnd breaks matching upstream prosody_timeline.py)
        val phraseGroups = ArrayList<MutableList<Int>>()
        phraseGroups.add(mutableListOf())
        for (i in 0 until nSyls) {
            phraseGroups.last().add(i)
            val hasBreak = punctBySyl[i] != PUNCT_NONE || i in koAccentBreaks
            if (hasBreak && i < nSyls - 1) {
                phraseGroups.add(mutableListOf())
            }
        }
        val sylPhrasePos = FloatArray(nSyls)
        for (grp in phraseGroups) {
            val denom = max(1, grp.size - 1)
            for (k in grp.indices) {
                sylPhrasePos[grp[k]] = if (grp.size > 1) k.toFloat() / denom.toFloat() else 1.0f
            }
        }

        // Build logical phone groups (merging ZH diphthongs and pairing JA yoon glides)
        val rawPhoneGroups = ArrayList<Pair<Int, List<String>>>()
        for (si in 0 until nSyls) {
            val phones = normalizedPhonesBySyl[si]
            if (lidBySyl[si] == LANG_JA) {
                for (grp in ProsodyLogicHelpers.pairJaYoonPhones(phones)) {
                    rawPhoneGroups.add(si to grp)
                }
                continue
            }
            var pi = 0
            while (pi < phones.size) {
                val ph = phones[pi]
                if (lidBySyl[si] == LANG_ZH && pi + 1 < phones.size) {
                    val merged = ProsodyLogicHelpers.mergeZhDiphthong(ph, phones[pi + 1])
                    if (merged != null) {
                        rawPhoneGroups.add(si to listOf(ph, phones[pi + 1]))
                        pi += 2
                        continue
                    }
                }
                rawPhoneGroups.add(si to listOf(ph))
                pi++
            }
        }

        val logUttSyls = (ln(max(1, nSyls).toDouble()) / ln(32.0)).toFloat().coerceIn(0f, 1f)
        val defaultLogW = if (nSyls > 1) (ln(2.0) / ln(8.0)).toFloat().coerceIn(0f, 1f) else 0f
        val sylWordPos = ProsodyLogicHelpers.computeZhEnWordPos(
            sylTexts = syllables.map { it.text },
            sylLangIds = lidBySyl,
            punctBySyl = punctBySyl,
            sourceText = sourceText,
            sylVowelCounts = IntArray(nSyls) { si ->
                rawPhoneGroups.count { (gSi, members) ->
                    gSi == si && IpaPhonetics32.isVowelOrSyllabic(members.firstOrNull().orEmpty())
                }
            },
        )
        val sylPhoneCounts = IntArray(nSyls)
        for ((si, _) in rawPhoneGroups) sylPhoneCounts[si]++
        val sylPhoneCursors = IntArray(nSyls)

        val logicalPhones = ArrayList<LogicalPhone>(rawPhoneGroups.size)
        for ((globalIdx, pair) in rawPhoneGroups.withIndex()) {
            val (si, members) = pair
            val modelIpa = if (lidBySyl[si] == LANG_ZH && members.size == 2) {
                ProsodyLogicHelpers.mergeZhDiphthong(members[0], members[1]) ?: members[0]
            } else {
                members[0]
            }
            val posInSyl = sylPhoneCursors[si]++
            val cntInSyl = sylPhoneCounts[si]
            val pPos = if (cntInSyl > 1) posInSyl.toFloat() / (cntInSyl - 1).toFloat() else 0.5f
            val uPos = if (nSyls > 1) si.toFloat() / (nSyls - 1).toFloat() else 0.5f
            val wp = sylWordPos[si]
            val swPos = wp?.first ?: if (nSyls > 1) (si % 2).toFloat() else 0.5f
            val logW = wp?.second ?: defaultLogW
            val isSylEnd = posInSyl == cntInSyl - 1
            val pCode = punctBySyl[si]
            val isLastTwo = (nSyls - 1 - si) <= 1
            val tokenPunct = when {
                isSylEnd && pCode != PUNCT_NONE -> pCode
                isLastTwo && (uttPunct == PUNCT_QUESTION || uttPunct == PUNCT_EXCLAIM) -> uttPunct
                globalIdx == rawPhoneGroups.lastIndex -> uttPunct
                else -> PUNCT_NONE
            }
            logicalPhones.add(
                LogicalPhone(
                    ipa = modelIpa,
                    memberPhones = members,
                    sylIdx = si,
                    langId = lidBySyl[si],
                    toneId = tidBySyl[si],
                    isVowel = IpaPhonetics32.isVowelOrSyllabic(modelIpa),
                    sylText = syllables[si].text.ifBlank { modelIpa },
                    isPunctBreakMinor = isSylEnd && pCode >= PUNCT_COMMA,
                    isPunctBreakMajor = isSylEnd && pCode in intArrayOf(PUNCT_PERIOD, PUNCT_QUESTION, PUNCT_EXCLAIM),
                    sylPhonePos = pPos,
                    swPos = swPos,
                    phrasePos = sylPhrasePos[si],
                    uttPos = uPos,
                    logUttSyls = logUttSyls,
                    logWordLen = logW,
                    punctCode = tokenPunct,
                    accentBreak = syllables[si].accentPhraseEnd,
                ),
            )
        }

        val pCount = logicalPhones.size
        val phonFeat = FloatArray(pCount * 32)
        val posStruct = FloatArray(pCount * 10)
        val langArr = LongArray(pCount)
        val toneArr = LongArray(pCount)
        val punctArr = LongArray(pCount)
        val roleArr = LongArray(pCount)

        for (i in 0 until pCount) {
            val lp = logicalPhones[i]
            val f32 = IpaPhonetics32.ipaToPhonFeatures32(lp.ipa)
            System.arraycopy(f32, 0, phonFeat, i * 32, 32)
            val isLongFlag = if (jaAccentNative && (lp.ipa.contains('\u02d0') || lp.ipa.contains('\u02d1'))) 1f else 0f
            val psOff = i * 10
            posStruct[psOff] = isLongFlag
            posStruct[psOff + 1] = if (lp.isVowel) 1f else 0f
            posStruct[psOff + 2] = lp.sylPhonePos
            posStruct[psOff + 3] = lp.swPos
            posStruct[psOff + 4] = lp.phrasePos
            posStruct[psOff + 5] = lp.uttPos
            posStruct[psOff + 6] = lp.logUttSyls
            posStruct[psOff + 7] = lp.logWordLen
            posStruct[psOff + 8] = if (lp.isPunctBreakMinor) 1f else 0f
            posStruct[psOff + 9] = if (lp.isPunctBreakMajor) 1f else 0f
            langArr[i] = lp.langId.toLong()
            toneArr[i] = lp.toneId.toLong()
            punctArr[i] = lp.punctCode.toLong()
            roleArr[i] = 0L
        }

        val rawProsody = sessionManager.withSession(modelFile, intraOpThreads = 2) { env, sess ->
            var pfT: OnnxTensor? = null
            var psT: OnnxTensor? = null
            var lT: OnnxTensor? = null
            var tT: OnnxTensor? = null
            var puT: OnnxTensor? = null
            var rT: OnnxTensor? = null
            try {
                pfT = OnnxTensor.createTensor(env, FloatBuffer.wrap(phonFeat), longArrayOf(1, pCount.toLong(), 32))
                psT = OnnxTensor.createTensor(env, FloatBuffer.wrap(posStruct), longArrayOf(1, pCount.toLong(), 10))
                lT = OnnxTensor.createTensor(env, LongBuffer.wrap(langArr), longArrayOf(1, pCount.toLong()))
                tT = OnnxTensor.createTensor(env, LongBuffer.wrap(toneArr), longArrayOf(1, pCount.toLong()))
                puT = OnnxTensor.createTensor(env, LongBuffer.wrap(punctArr), longArrayOf(1, pCount.toLong()))
                rT = OnnxTensor.createTensor(env, LongBuffer.wrap(roleArr), longArrayOf(1, pCount.toLong()))
                val inputs = mapOf(
                    "phon_feat" to pfT,
                    "pos_struct" to psT,
                    "lang_id" to lT,
                    "tone_stress_id" to tT,
                    "punct_id" to puT,
                    "role_id" to rT,
                )
                sess.run(inputs).use { res ->
                    ProsodyRawOutputs(
                        logDur = readFloatTensor(res, "log_dur"),
                        f0St3 = readFloatTensor(res, "f0_st3"),
                        voicedLogit = readFloatTensor(res, "voiced_logit"),
                        pauseLogit = readFloatTensor(res, "pause_logit"),
                        logPauseDur = readFloatTensor(res, "log_pause_dur"),
                    )
                }
            } finally {
                closeTensors(pfT, psT, lT, tT, puT, rT)
            }
        }
        val logDur = rawProsody.logDur
        val f0St3 = rawProsody.f0St3
        val voicedLogit = rawProsody.voicedLogit
        val pauseLogit = rawProsody.pauseLogit
        val logPauseDur = rawProsody.logPauseDur

        val hasNativeJa = jaAccentNative && logicalPhones.any { it.langId == LANG_JA }
        val effPitchScale = if (hasNativeJa && abs(pitchScale - 1.35f) < 1e-5f) 1.0f else pitchScale

        val events = ArrayList<TimelineEvent>(pCount * 2 + 4)
        val f0Knots = ArrayList<Pair<Double, Float>>(pCount * 3)
        var cursorSec = 0.060
        events.add(
            TimelineEvent(
                startSec = 0.0,
                endSec = cursorSec,
                ipa = "sil",
                sylText = "",
                isSil = true,
                isClosure = false,
                isRelease = false,
                isAspiration = false,
                isVoiced = false,
                groupIdx = 0,
                sylIdx = -1,
                f0Hz = baseF0Hz,
            ),
        )

        var groupId = 1
        var sylIdxCur = -1
        var phoneInSylIdx = 0
        for (i in 0 until pCount) {
            val lp = logicalPhones[i]
            if (lp.sylIdx != sylIdxCur) {
                sylIdxCur = lp.sylIdx
                phoneInSylIdx = 0
            } else {
                phoneInSylIdx++
            }
            val rawDurMs = (80.0 * exp(logDur[i].toDouble()) / max(0.4, speedScale.toDouble())).coerceIn(25.0, 750.0)
            val trillMs = ProsodyLogicHelpers.adjustTrillDurationMs(lp.ipa, rawDurMs, speedScale.toDouble())
            val totalMs = ProsodyLogicHelpers.adjustStrongAspirationDurationMs(lp.ipa, trillMs, speedScale.toDouble())
            val hz0 = semitoneToHz(f0St3[i * 3] * effPitchScale, baseF0Hz)
            val hz1 = semitoneToHz(f0St3[i * 3 + 1] * effPitchScale, baseF0Hz)
            val hz2 = semitoneToHz(f0St3[i * 3 + 2] * effPitchScale, baseF0Hz)
            val ipaVoiced = IpaPhonetics32.isIpaVoiced(lp.ipa)
            val predVoicedProb = sigmoid(voicedLogit[i])
            val isVoiced = ipaVoiced && (predVoicedProb >= 0.40f || lp.isVowel)

            val actualSec: Double
            if (!splitStopsForDirectSynth) {
                // API path: mirror prosody_timeline.py:886-935 so front-end preserves 50 Hz frame-safe stop/affricate phases.
                val gid = groupId++
                if (lp.memberPhones.size == 2) {
                    val isStopPair = IpaPhonetics32.isIpaStopOrAffricate(lp.ipa) &&
                        !ProsodyLogicHelpers.isUnreleasedStopPhone(lp.ipa)
                    val (d0Ms, d1Ms) = if (isStopPair) {
                        ProsodyLogicHelpers.computeApiStopPairDurationsMs(
                            ipa = lp.ipa,
                            totalMs = totalMs,
                            speedScale = speedScale.toDouble(),
                            isAspRole = ProsodyLogicHelpers.isAspiratedPhone(lp.ipa),
                        )
                    } else {
                        val ratio0 = if (lp.langId == LANG_JA) 0.68 else 0.50
                        val d0 = max(25.0, round(totalMs * ratio0))
                        val d1 = max(20.0, round(totalMs - d0))
                        d0 to d1
                    }
                    val t1 = cursorSec + d0Ms / 1000.0
                    val t2 = t1 + d1Ms / 1000.0
                    val f0_0 = if (lp.isVowel) hz0 else hz1
                    val f0_1 = if (lp.isVowel) hz2 else hz1
                    events.add(
                        TimelineEvent(
                            startSec = cursorSec,
                            endSec = t1,
                            ipa = lp.memberPhones[0],
                            sylText = lp.sylText,
                            isSil = false,
                            isClosure = false,
                            isRelease = false,
                            isAspiration = false,
                            isVoiced = isVoiced,
                            groupIdx = gid,
                            sylIdx = lp.sylIdx,
                            f0Hz = f0_0,
                        ),
                    )
                    events.add(
                        TimelineEvent(
                            startSec = t1,
                            endSec = t2,
                            ipa = lp.memberPhones[1],
                            sylText = lp.sylText,
                            isSil = false,
                            isClosure = false,
                            isRelease = false,
                            isAspiration = false,
                            isVoiced = isVoiced,
                            groupIdx = gid,
                            sylIdx = lp.sylIdx,
                            f0Hz = f0_1,
                        ),
                    )
                    actualSec = (d0Ms + d1Ms) / 1000.0
                } else {
                    val stopFloor = ProsodyLogicHelpers.computeApiSingleStopFloorMs(lp.ipa, speedScale.toDouble())
                    val d0Ms = round(max(totalMs, stopFloor)).coerceAtLeast(1.0)
                    val t1 = cursorSec + d0Ms / 1000.0
                    events.add(
                        TimelineEvent(
                            startSec = cursorSec,
                            endSec = t1,
                            ipa = lp.ipa,
                            sylText = lp.sylText,
                            isSil = false,
                            isClosure = false,
                            isRelease = false,
                            isAspiration = false,
                            isVoiced = isVoiced,
                            groupIdx = gid,
                            sylIdx = lp.sylIdx,
                            f0Hz = hz1,
                        ),
                    )
                    actualSec = d0Ms / 1000.0
                }
            } else {
                val totalSec = totalMs / 1000.0
                actualSec = totalSec
                val isStop = IpaPhonetics32.isIpaStopOrAffricate(lp.ipa)
                val isAsp = ProsodyLogicHelpers.isAspiratedPhone(lp.ipa)
                val isUnreleasedStop = isStop && ProsodyLogicHelpers.isUnreleasedStopPhone(lp.ipa)
                val hasVowelAfterInSyl = (i + 1 until pCount).any { j ->
                    logicalPhones[j].sylIdx == lp.sylIdx && logicalPhones[j].isVowel
                }
                val isCodaInSyl = !hasVowelAfterInSyl && phoneInSylIdx > 0
                val gid = groupId++
                if (isStop) {
                    val timing = ProsodyLogicHelpers.computeDirectSpeechStopTimingMs(
                        ipa = lp.ipa,
                        durationMs = totalMs,
                        unreleased = isUnreleasedStop,
                        isCoda = isCodaInSyl,
                    )
                    if (isUnreleasedStop) {
                        events.add(TimelineEvent(cursorSec, cursorSec + totalSec, lp.ipa, lp.sylText, false, true, false, false, isVoiced, gid, lp.sylIdx, hz1))
                    } else if (isAsp && timing.aspirationMs > 0.0) {
                        val t1 = cursorSec + timing.closureMs / 1000.0
                        val t2 = t1 + timing.releaseMs / 1000.0
                        val t3 = cursorSec + (timing.closureMs + timing.releaseMs + timing.aspirationMs) / 1000.0
                        val aspVoiced = isVoiced
                        events.add(TimelineEvent(cursorSec, t1, lp.ipa, lp.sylText, false, true, false, false, isVoiced, gid, lp.sylIdx, hz1))
                        events.add(TimelineEvent(t1, t2, lp.ipa, lp.sylText, false, false, true, true, aspVoiced, gid, lp.sylIdx, hz1))
                        events.add(TimelineEvent(t2, t3, lp.ipa, lp.sylText, false, false, false, true, aspVoiced, gid, lp.sylIdx, hz1))
                    } else {
                        val t1 = cursorSec + timing.closureMs / 1000.0
                        val t2 = cursorSec + (timing.closureMs + timing.releaseMs) / 1000.0
                        events.add(TimelineEvent(cursorSec, t1, lp.ipa, lp.sylText, false, true, false, false, isVoiced, gid, lp.sylIdx, hz1))
                        events.add(TimelineEvent(t1, t2, lp.ipa, lp.sylText, false, false, true, false, isVoiced, gid, lp.sylIdx, hz1))
                    }
                } else {
                    events.add(
                        TimelineEvent(
                            startSec = cursorSec,
                            endSec = cursorSec + totalSec,
                            ipa = lp.ipa,
                            sylText = lp.sylText,
                            isSil = false,
                            isClosure = false,
                            isRelease = false,
                            isAspiration = isAsp && !isVoiced,
                            isVoiced = isVoiced,
                            groupIdx = gid,
                            sylIdx = lp.sylIdx,
                            f0Hz = hz1,
                        ),
                    )
                }
            }

            val sylHasVowel = normalizedPhonesBySyl[lp.sylIdx].any { IpaPhonetics32.isVowelOrSyllabic(it) }
            val isOnsetCons = !lp.isVowel && phoneInSylIdx == 0 && sylHasVowel
            if (isVoiced && !isOnsetCons) {
                f0Knots.add((cursorSec + 0.12 * actualSec) to hz0)
                f0Knots.add((cursorSec + 0.50 * actualSec) to hz1)
                f0Knots.add((cursorSec + 0.88 * actualSec) to hz2)
            }
            cursorSec += actualSec

            val isSylEnd = (i == pCount - 1) || (logicalPhones[i + 1].sylIdx != lp.sylIdx)
            val predPauseProb = sigmoid(pauseLogit[i])
            if (i < pCount - 1 && isSylEnd && (punctBySyl[lp.sylIdx] != PUNCT_NONE || predPauseProb >= 0.88f)) {
                val rawPauseMs = (120.0 * exp(logPauseDur[i].toDouble()) / max(0.4, speedScale.toDouble())).coerceIn(55.0, 480.0)
                val pSec = (if (punctBySyl[lp.sylIdx] != PUNCT_NONE) max(110.0, rawPauseMs) else rawPauseMs) / 1000.0
                events.add(
                    TimelineEvent(
                        startSec = cursorSec,
                        endSec = cursorSec + pSec,
                        ipa = "sil",
                        sylText = "停",
                        isSil = true,
                        isClosure = false,
                        isRelease = false,
                        isAspiration = false,
                        isVoiced = false,
                        groupIdx = groupId++,
                        sylIdx = -1,
                        f0Hz = hz1,
                    ),
                )
                cursorSec += pSec
            }
        }

        val endTailSec = cursorSec + 0.080
        events.add(
            TimelineEvent(
                startSec = cursorSec,
                endSec = endTailSec,
                ipa = "sil",
                sylText = "",
                isSil = true,
                isClosure = false,
                isRelease = false,
                isAspiration = false,
                isVoiced = false,
                groupIdx = groupId,
                sylIdx = -1,
                f0Hz = baseF0Hz,
            ),
        )
        if (f0Knots.isEmpty()) {
            f0Knots.add((endTailSec * 0.5) to baseF0Hz)
        }
        return ProsodyStageResult(
            events = events,
            f0Knots = f0Knots.sortedBy { it.first },
            totalDurationSec = endTailSec,
            prosodyMs = System.currentTimeMillis() - t0,
            jaAccentNative = jaAccentNative,
        )
    }

    private suspend fun runArticulationStage(
        ipa2TractFile: File,
        tract2AreaFile: File,
        prosody: ProsodyStageResult,
        voqsPreset: VoqsPresetId,
    ): ArticulatoryTrack50Hz {
        val tCount = max(1, (prosody.totalDurationSec * M33Contract.CONTROL_FPS_50HZ).roundToInt())
        val frameTimes = DoubleArray(tCount) { i -> (i + 0.5) / M33Contract.CONTROL_FPS_50HZ }
        val f0Hz = interpolateF0Knots(frameTimes, prosody.f0Knots)

        val pf32 = FloatArray(tCount * 32)
        val pos4 = FloatArray(tCount * 4)
        val phase4 = FloatArray(tCount * 4)
        val rawBase33 = FloatArray(tCount * 33)
        val silPose = poseBank.silPoseNorm()
        for (t in 0 until tCount) {
            System.arraycopy(silPose, 0, rawBase33, t * 33, 33)
        }

        val segVoiced50 = FloatArray(tCount)
        val zeroSil50 = BooleanArray(tCount) { true }
        val qtaClosure50 = ByteArray(tCount)
        val oralStopVelic50 = BooleanArray(tCount)
        val nasalMask50 = BooleanArray(tCount)
        val silenceMask50 = BooleanArray(tCount) { true }
        val creakDiac50 = BooleanArray(tCount)
        val fvPostAspG50 = FloatArray(tCount)

        val phoneGroups = prosody.events.groupBy { it.groupIdx }.values.toList()
        val phoneSpans = ArrayList<PhoneSpan>(phoneGroups.size)
        val deferredPins = ArrayList<DeferredPin>()
        val deferredSrcPins = ArrayList<DeferredSrcPin>()
        val artTrillSpans = ArrayList<TrillSpanInput>()
        val onsetNasalArtPins = ArrayList<OnsetNasalPin>()
        val directSpans50 = ArrayList<AnnotationSpanInput>()
        val phase3VowelJobs = ArrayList<Phase3VowelJob>()
        val phase3ConsAtrRtrJobs = ArrayList<Phase3ConsAtrRtrJob>()
        val voicedAspJobs = ArrayList<VoicedAspJob>()
        val groupMetaList = ArrayList<Phase3GroupMeta>(phoneGroups.size)
        val voicedAspF0St50 = FloatArray(tCount)
        val isExactCanonical = poseBank.canonicalChecker()
        val firstNonSilGroupBySyl = HashMap<Int, Int>()
        for (grp in phoneGroups) {
            val firstEv = grp.firstOrNull() ?: continue
            if (!firstEv.isSil && firstEv.sylIdx >= 0 && firstEv.groupIdx !in firstNonSilGroupBySyl) {
                firstNonSilGroupBySyl.putIfAbsent(firstEv.sylIdx, firstEv.groupIdx)
            }
        }

        val groupBounds = HashMap<Int, Pair<Int, Int>>()

        for ((gIdx, group) in phoneGroups.withIndex()) {
            val gStart = group.first().startSec
            val gEnd = group.last().endSec
            val (gS0, gS1) = frameSpanIndices(frameTimes, gStart, gEnd, tCount)
            val rep = group.first()
            val repEffIpaOrig = if (rep.isSil) "sil" else alignSinologicalAlveoloPalatal(IpaPhonetics32.canonicalizeIpaLookup(rep.ipa))
            groupBounds[rep.groupIdx] = gS0 to gS1
            val gSpan = max(1, gS1 - gS0)
            val isOnsetGroup = rep.sylIdx >= 0 && firstNonSilGroupBySyl[rep.sylIdx] == rep.groupIdx

            phoneSpans.add(
                PhoneSpan(
                    startFrame50Hz = gS0,
                    endFrame50Hz = gS1,
                    ipa = rep.ipa,
                    phase = if (rep.isSil) "silence" else "segment",
                ),
            )

            for (idx in gS0 until gS1) {
                val pOff = idx * 4
                pos4[pOff] = if (gSpan > 1) (idx - gS0).toFloat() / (gSpan - 1).toFloat() else 0.5f
                pos4[pOff + 1] = ln(max(1.0, gSpan * 20.0) / 80.0).toFloat().coerceIn(-2.0f, 2.5f)
            }
            pos4[gS0 * 4 + 2] = 1f
            pos4[(gS1 - 1) * 4 + 3] = 1f

            var p3GroupInfo: Phase3VowelJob? = null
            var p3ConsGroupInfo: Phase3ConsAtrRtrJob? = null
            val p3ConsClSpans = ArrayList<Pair<Int, Int>>()
            val p3ConsRelSpans = ArrayList<Pair<Int, Int>>()
            var vaGroupInfo: IpaPhonetics32.VoicedAspirationInfo? = null
            val vaClSpans = ArrayList<Pair<Int, Int>>()
            val vaRelSpans = ArrayList<Pair<Int, Int>>()
            val vaAspSpans = ArrayList<Pair<Int, Int>>()
            val p2RaOovEntries = ArrayList<P2RaOovEntry>()
            var repEffIpa = repEffIpaOrig
            if (!rep.isSil) {
                val repLk = IpaPhonetics32.canonicalizeIpaLookup(rep.ipa)
                vaGroupInfo = IpaPhonetics32.classifyVoicedAspiration(repLk)
            }
            if (!rep.isSil && M33Phase3DiacriticRules.ENABLE_M33_VOWEL_DIACRITIC_DELTA) {
                if (group.size == 1 && !rep.isClosure) {
                    val candP3 = M33Phase3DiacriticRules.resolvePhase3VowelDiacriticJob(repEffIpa, isExactCanonical)
                    if (candP3 != null) {
                        p3GroupInfo = candP3
                        repEffIpa = candP3.modelSym
                    }
                }
                if (p3GroupInfo == null) {
                    val candC3 = M33Phase3DiacriticRules.resolvePhase3ConsAtrRtrJob(repEffIpa, isExactCanonical)
                    if (candC3 != null) {
                        p3ConsGroupInfo = candC3
                        repEffIpa = candC3.modelSym
                    }
                }
            }

            val feat32 = if (!rep.isSil) IpaPhonetics32.ipaToPhonFeatures32(repEffIpa) else FloatArray(32)
            if (!rep.isSil) {
                for (idx in gS0 until gS1) {
                    System.arraycopy(feat32, 0, pf32, idx * 32, 32)
                }
            }
            val gVoiced = !rep.isSil && group.any { it.isVoiced }
            groupMetaList.add(
                Phase3GroupMeta(
                    singleSpan = group.size == 1,
                    isSil = rep.isSil,
                    isClosure = rep.isClosure,
                    isVoiced = gVoiced,
                    ipa = rep.ipa,
                    s0 = gS0,
                    s1 = gS1,
                ),
            )
            for (idx in gS0 until gS1) {
                if (!rep.isSil) silenceMask50[idx] = false
                if (!rep.isSil) zeroSil50[idx] = false
                segVoiced50[idx] = if (gVoiced) 1f else 0f
                phase4[idx * 4 + 3] = if (gVoiced) 1f else 0f
            }

            if (!rep.isSil) {
                val repNfd = IpaPhonetics32.nfd(IpaPhonetics32.canonicalizeAffricateIpa(repEffIpaOrig))
                val repIgnored = IpaPhonetics32.computeIgnoredDiacritics(repNfd)
                val hasActiveTilde = repNfd.contains('\u0303') && '\u0303' !in repIgnored
                val hasAnyNasalRel = repNfd.contains('ⁿ') && 'ⁿ' !in repIgnored && !repNfd.contains('\u031a')
                if (hasActiveTilde || (feat32[2] >= 0.5f && feat32[13] >= 0.5f)) {
                    for (idx in gS0 until gS1) nasalMask50[idx] = true
                } else if (hasAnyNasalRel) {
                    for (seg in group) {
                        if (!seg.isClosure) {
                            val segIdxs = collectFramesInRange(frameTimes, seg.startSec, seg.endSec)
                            for (idx in segIdxs) nasalMask50[idx] = true
                        }
                    }
                }
            }

            var lastClEnd = gS0
            val hasSepRelAndAsp = group.any { it.isRelease } && group.any { it.isAspiration && !it.isRelease }
            for (seg in group) {
                val effIpaOrig = if (seg.isSil) "sil" else alignSinologicalAlveoloPalatal(IpaPhonetics32.canonicalizeIpaLookup(seg.ipa))
                val effIpa = when {
                    seg.isSil -> "sil"
                    p3GroupInfo != null -> p3GroupInfo.modelSym
                    p3ConsGroupInfo != null -> p3ConsGroupInfo.modelSym
                    else -> effIpaOrig
                }
                val segNfd = if (seg.isSil) "sil" else IpaPhonetics32.nfd(IpaPhonetics32.canonicalizeAffricateIpa(effIpaOrig))
                val segIgnored = if (seg.isSil) emptySet() else IpaPhonetics32.computeIgnoredDiacritics(segNfd)
                val segHasTilde = segNfd.contains('\u0303') && '\u0303' !in segIgnored
                val segHasNasalRel = segNfd.contains('ⁿ') && 'ⁿ' !in segIgnored && !segNfd.contains('\u031a')
                val segHasLatRel = segNfd.contains('ˡ') && 'ˡ' !in segIgnored && !segNfd.contains('\u031a') && !segHasNasalRel
                if (!seg.isSil && !seg.isAspiration && !seg.isClosure && TrillModulator.resolveTrillPlace(effIpa) != null && seg.endSec > seg.startSec) {
                    artTrillSpans.add(TrillSpanInput(seg.startSec, seg.endSec, effIpa))
                }
                val subIndices = collectFramesInRange(frameTimes, seg.startSec, seg.endSec)
                val s0: Int
                val s1: Int
                if (subIndices.isNotEmpty()) {
                    s0 = subIndices.first()
                    s1 = subIndices.last() + 1
                    for (idx in s0 until s1) {
                        if (!seg.isSil) {
                            segVoiced50[idx] = if (seg.isVoiced) 1f else 0f
                            phase4[idx * 4 + 3] = if (seg.isVoiced) 1f else 0f
                        }
                    }
                    when {
                        seg.isClosure -> {
                            for (idx in s0 until s1) {
                                phase4[idx * 4] = 1f
                                qtaClosure50[idx] = 1
                            }
                            lastClEnd = max(lastClEnd, s1)
                            val pose = poseBank.lookupPoseNorm(effIpa, isClosure = true)
                            for (idx in s0 until s1) System.arraycopy(pose, 0, rawBase33, idx * 33, 33)
                        }
                        seg.isRelease -> {
                            val relSpanLen = s1 - s0
                            val relPlan = ProsodyLogicHelpers.resolveReleaseAspPhase(
                                isRelease = true,
                                isAsp = seg.isAspiration,
                                hasSepRelAndAsp = hasSepRelAndAsp,
                                spanLen = relSpanLen,
                                groupHasReleaseBit = false,
                            )
                            for (idx in s0 until s1) {
                                phase4[idx * 4 + 1] = 1f
                                if (relPlan.setAspBit) phase4[idx * 4 + 2] = 1f
                            }
                            val pose = poseBank.lookupPoseNorm(effIpa, isClosure = false, isAspiration = relPlan.useAspPose)
                            for (idx in s0 until s1) System.arraycopy(pose, 0, rawBase33, idx * 33, 33)
                        }
                        seg.isAspiration -> {
                            val aspSpanLen = s1 - s0
                            val aspPlan = ProsodyLogicHelpers.resolveReleaseAspPhase(
                                isRelease = false,
                                isAsp = true,
                                hasSepRelAndAsp = hasSepRelAndAsp,
                                spanLen = aspSpanLen,
                                groupHasReleaseBit = (gS0 until gS1).any { phase4[it * 4 + 1] > 0.5f },
                            )
                            for (idx in s0 until s1) phase4[idx * 4 + 2] = 1f
                            if (aspPlan.setRelBit) {
                                phase4[s0 * 4 + 1] = 1f
                            }
                            val pose = poseBank.lookupPoseNorm(effIpa, isClosure = false, isAspiration = aspPlan.useAspPose)
                            for (idx in s0 until s1) System.arraycopy(pose, 0, rawBase33, idx * 33, 33)
                        }
                        else -> {
                            val pose = poseBank.lookupPoseNorm(if (seg.isSil) "sil" else effIpa, isClosure = seg.isClosure)
                            for (idx in s0 until s1) System.arraycopy(pose, 0, rawBase33, idx * 33, 33)
                        }
                    }
                } else {
                    when {
                        seg.isClosure -> {
                            s0 = gS0; s1 = min(tCount, gS0 + 1)
                            phase4[s0 * 4] = 1f
                            qtaClosure50[s0] = 1
                            lastClEnd = max(lastClEnd, s1)
                            val pose = poseBank.lookupPoseNorm(effIpa, isClosure = true)
                            System.arraycopy(pose, 0, rawBase33, s0 * 33, 33)
                        }
                        seg.isRelease -> {
                            val relIdx = min(lastClEnd, gS1 - 1)
                            s0 = relIdx; s1 = relIdx + 1
                            val relPlan = ProsodyLogicHelpers.resolveReleaseAspPhase(
                                isRelease = true,
                                isAsp = seg.isAspiration,
                                hasSepRelAndAsp = hasSepRelAndAsp,
                                spanLen = 1,
                                groupHasReleaseBit = false,
                            )
                            phase4[relIdx * 4 + 1] = 1f
                            if (relPlan.setAspBit) phase4[relIdx * 4 + 2] = 1f
                            if (relIdx >= lastClEnd) {
                                val pose = poseBank.lookupPoseNorm(effIpa, isClosure = false, isAspiration = relPlan.useAspPose)
                                System.arraycopy(pose, 0, rawBase33, relIdx * 33, 33)
                            }
                        }
                        seg.isAspiration -> {
                            val aspIdx = gS1 - 1
                            s0 = aspIdx; s1 = aspIdx + 1
                            val aspPlan = ProsodyLogicHelpers.resolveReleaseAspPhase(
                                isRelease = false,
                                isAsp = true,
                                hasSepRelAndAsp = hasSepRelAndAsp,
                                spanLen = 1,
                                groupHasReleaseBit = (gS0 until gS1).any { phase4[it * 4 + 1] > 0.5f },
                            )
                            phase4[aspIdx * 4 + 2] = 1f
                            if (aspPlan.setRelBit) phase4[aspIdx * 4 + 1] = 1f
                            if (aspIdx >= lastClEnd) {
                                val pose = poseBank.lookupPoseNorm(effIpa, isClosure = false, isAspiration = aspPlan.useAspPose)
                                System.arraycopy(pose, 0, rawBase33, aspIdx * 33, 33)
                            }
                        }
                        else -> {
                            s0 = gS0; s1 = gS1
                            val pose = poseBank.lookupPoseNorm(if (seg.isSil) "sil" else effIpa, isClosure = seg.isClosure)
                            for (idx in s0 until s1) System.arraycopy(pose, 0, rawBase33, idx * 33, 33)
                        }
                    }
                }

                if (seg.isSil) {
                    directSpans50.add(
                        AnnotationSpanInput(
                            startSample = (seg.startSec * 48_000.0).roundToInt(),
                            endSample = (seg.endSec * 48_000.0).roundToInt(),
                            startFrame = s0 * 4,
                            endFrame = s1 * 4,
                            ipa = "sil",
                            phase = "silence",
                        ),
                    )
                } else {
                    if ((feat32[10] >= 0.5f || feat32[12] >= 0.5f) &&
                        feat32[13] < 0.5f &&
                        !segHasTilde &&
                        !(segHasNasalRel && !seg.isClosure)
                    ) {
                        for (idx in s0 until s1) oralStopVelic50[idx] = true
                    }
                    val span = max(1, s1 - s0)
                    val roleName = when {
                        seg.isClosure -> "closure"
                        seg.isRelease && segHasNasalRel -> "nasal_release"
                        seg.isRelease && segHasLatRel -> "lateral_release"
                        seg.isRelease -> "release"
                        seg.isAspiration -> "aspiration"
                        else -> "normal"
                    }
                    directSpans50.add(
                        AnnotationSpanInput(
                            startSample = (seg.startSec * 48_000.0).roundToInt(),
                            endSample = (seg.endSec * 48_000.0).roundToInt(),
                            startFrame = s0 * 4,
                            endFrame = s1 * 4,
                            ipa = seg.ipa,
                            phase = roleName,
                        ),
                    )
                    if (p3GroupInfo != null) {
                        val leftIsSil = gIdx == 0 || phoneGroups[gIdx - 1].first().isSil
                        val rightIsSil = (gIdx + 1 >= phoneGroups.size) || phoneGroups[gIdx + 1].first().isSil
                        phase3VowelJobs.add(
                            p3GroupInfo.copy(
                                s0 = s0,
                                s1 = s1,
                                leftIsSil = leftIsSil,
                                rightIsSil = rightIsSil,
                            ),
                        )
                    } else if (p3ConsGroupInfo != null) {
                        if (seg.isClosure) {
                            p3ConsClSpans.add(s0 to s1)
                        } else {
                            p3ConsRelSpans.add(s0 to s1)
                        }
                    }
                    if (vaGroupInfo != null) {
                        when (roleName) {
                            "closure" -> {
                                vaClSpans.add(s0 to s1)
                                if (vaGroupInfo.isVoicelessMurmur) {
                                    for (idx in s0 until s1) {
                                        segVoiced50[idx] = 0f
                                        phase4[idx * 4 + 3] = 0f
                                    }
                                }
                            }
                            "aspiration" -> {
                                vaAspSpans.add(s0 to s1)
                                for (idx in s0 until s1) {
                                    segVoiced50[idx] = 1f
                                    phase4[idx * 4 + 3] = 1f
                                }
                            }
                            "release", "normal" -> {
                                vaRelSpans.add(s0 to s1)
                                if (vaGroupInfo.isTrueVoiced || !hasSepRelAndAsp) {
                                    for (idx in s0 until s1) {
                                        segVoiced50[idx] = 1f
                                        phase4[idx * 4 + 3] = 1f
                                    }
                                }
                            }
                        }
                    }
                    appendSegmentArticulatoryPins(
                        effIpa = effIpa,
                        effIpaOrig = effIpaOrig,
                        role = roleName,
                        isCl = seg.isClosure,
                        isRel = seg.isRelease,
                        isAsp = seg.isAspiration,
                        segVoiced = seg.isVoiced,
                        hasSepRelAndAsp = hasSepRelAndAsp,
                        s0 = s0,
                        s1 = s1,
                        spanLen = span,
                        nFrames = tCount,
                        pf32 = pf32,
                        rawBase33 = rawBase33,
                        tract2AreaFile = tract2AreaFile,
                        fvPostAspG50 = fvPostAspG50,
                        deferredPins = deferredPins,
                        deferredSrcPins = deferredSrcPins,
                        p3VowelJob = p3GroupInfo,
                        p2RaOovEntries = p2RaOovEntries,
                    )

                    // Onset nasal oral closure verification via Tract2Area-Proxy.onnx
                    if (isOnsetGroup && !seg.isClosure && !seg.isAspiration && feat32[2] >= 0.5f && feat32[13] >= 0.5f) {
                        val nasalDimsAndZone = when {
                            feat32[3] >= 0.5f || feat32[4] >= 0.5f -> intArrayOf(3, 5) to 1
                            feat32[5] >= 0.5f -> intArrayOf(3, 10, 11, 12, 13) to 2
                            feat32[7] >= 0.5f || feat32[8] >= 0.5f || feat32[24] >= 0.5f -> intArrayOf(3, 8, 9, 12, 13) to 3
                            else -> null
                        }
                        if (nasalDimsAndZone != null) {
                            val (dims, zone) = nasalDimsAndZone
                            val closedPose20 = rawBase33.copyOfRange(s0 * 33, s0 * 33 + 20)
                            val areaVal = runCatching {
                                predictAreaZone(tract2AreaFile, closedPose20, zone)
                            }.getOrDefault(0f)
                            val poseToPin = if (areaVal > 0.03f) {
                                val cand = poseBank.lookupPoseNorm(effIpa, isClosure = false).copyOfRange(0, 20)
                                val candArea = runCatching {
                                    predictAreaZone(tract2AreaFile, cand, zone)
                                }.getOrDefault(areaVal)
                                if (candArea < areaVal) cand else closedPose20
                            } else {
                                closedPose20
                            }
                            for (idx in s0 until s1) qtaClosure50[idx] = 1
                            val bellN = if (span > 1) {
                                FloatArray(span) { k ->
                                    val u = (k + 0.5f) / span.toFloat()
                                    (0.35f + 0.65f * sin(Math.PI * u).toFloat()).coerceIn(0f, 1f)
                                }
                            } else {
                                floatArrayOf(1f)
                            }
                            val orgN = FloatArray(20)
                            for (d in dims) orgN[d] = 1f
                            val closed20 = FloatArray(span * 20)
                            val pinN = FloatArray(span * 20)
                            for (r in 0 until span) {
                                System.arraycopy(poseToPin, 0, closed20, r * 20, 20)
                                for (c in 0 until 20) pinN[r * 20 + c] = bellN[r] * orgN[c]
                            }
                            deferredPins.add(DeferredPin(s0, s1, closed20, pinN))
                            onsetNasalArtPins.add(OnsetNasalPin(s0, s1, dims, zone, poseToPin, bellN))
                        }
                    }

                    if (!seg.isClosure && IpaPhonetics32.hasPhonationDiacritics(effIpaOrig)) {
                        val bellS = bellEnv(span, peak = 0.90f, edge = 0.25f)
                        val phonPoseN = if ((p3GroupInfo != null || p3ConsGroupInfo != null) && !IpaPhonetics32.hasPhonationDiacritics(effIpa)) {
                            poseBank.lookupPoseNorm(effIpaOrig, isClosure = false)
                        } else {
                            rawBase33.copyOfRange(s0 * 33, s0 * 33 + 33)
                        }
                        val srcPose = phonPoseN.copyOfRange(20, 33)
                        if (!seg.isVoiced && segNfd.contains('\u0348') && '\u0348' !in segIgnored && seg.isRelease) {
                            val fPhys = M33Contract.denormalizeM33(phonPoseN)
                            fPhys[20] = max(fPhys[20], 920f)
                            fPhys[21] = max(fPhys[21], 0.085f)
                            fPhys[22] = max(fPhys[22], 0.085f)
                            fPhys[23] = max(fPhys[23], 0.024f)
                            fPhys[25] = min(fPhys[25], -0.06f)
                            if (pf32[s0 * 32 + 12] >= 0.5f) {
                                fPhys[30] = max(fPhys[30], 0.075f)
                            }
                            val fNorm = M33Contract.normalizeM33(fPhys)
                            System.arraycopy(fNorm, 20, srcPose, 0, 13)
                        }
                        val src13 = FloatArray(span * 13)
                        val pin13 = FloatArray(span * 13)
                        for (r in 0 until span) {
                            System.arraycopy(srcPose, 0, src13, r * 13, 13)
                            for (c in 0 until 13) pin13[r * 13 + c] = bellS[r]
                        }
                        deferredSrcPins.add(DeferredSrcPin(s0, s1, src13, pin13))
                        if (seg.isVoiced && IpaPhonetics32.hasActiveCreakyDiacritic(effIpaOrig)) {
                            for (idx in s0 until s1) creakDiac50[idx] = true
                        }
                    }

                    if (seg.isAspiration && !seg.isVoiced && !seg.isClosure) {
                        val nextGroup = phoneGroups.getOrNull(gIdx + 1)
                        val nextSeg = nextGroup?.firstOrNull()
                        val nextIsSil = nextSeg == null || nextSeg.isSil
                        val nextIsVowel = nextSeg != null && !nextIsSil && IpaPhonetics32.isVowelOrSyllabic(nextSeg.ipa)
                        if (!nextIsVowel) {
                            val aspSrc = FloatArray(span * 13)
                            val aspPin = FloatArray(span * 13)
                            val isAspOnly = (s0 until s1).any { phase4[it * 4 + 2] > 0.5f } &&
                                (s0 until s1).none { phase4[it * 4 + 1] > 0.5f }
                            val poseAspGN = rawBase33[s0 * 33 + 30]
                            val gentleAspGN = min(-0.82f, max(poseAspGN, poseAspGN + 0.06f))
                            for (r in 0 until span) {
                                System.arraycopy(rawBase33, s0 * 33 + 20, aspSrc, r * 13, 13)
                                if (!nextIsSil) {
                                    aspSrc[r * 13] = max(aspSrc[r * 13], 0.20f)
                                    aspSrc[r * 13 + 5] = min(aspSrc[r * 13 + 5], -0.04f)
                                    aspSrc[r * 13 + 10] = max(aspSrc[r * 13 + 10], -0.80f)
                                    aspPin[r * 13] = 0.72f
                                    aspPin[r * 13 + 5] = 0.85f
                                    aspPin[r * 13 + 10] = 0.65f
                                } else {
                                    aspSrc[r * 13 + 5] = min(aspSrc[r * 13 + 5], -0.04f)
                                    aspPin[r * 13 + 5] = 0.85f
                                    if (!isAspOnly) {
                                        aspSrc[r * 13] = max(aspSrc[r * 13], 0.15f)
                                        aspSrc[r * 13 + 10] = max(aspSrc[r * 13 + 10], gentleAspGN)
                                        aspPin[r * 13] = 0.65f
                                        aspPin[r * 13 + 10] = 0.45f
                                    }
                                }
                            }
                            deferredSrcPins.add(DeferredSrcPin(s0, s1, aspSrc, aspPin))
                        }
                    }
                }
            }

            if (p3ConsGroupInfo != null && (p3ConsClSpans.isNotEmpty() || p3ConsRelSpans.isNotEmpty())) {
                phase3ConsAtrRtrJobs.add(
                    p3ConsGroupInfo.copy(
                        groupIdx = gIdx,
                        clSpans = p3ConsClSpans.toList(),
                        relSpans = p3ConsRelSpans.toList(),
                    ),
                )
            }
            if (vaGroupInfo != null && (vaClSpans.isNotEmpty() || vaRelSpans.isNotEmpty() || vaAspSpans.isNotEmpty())) {
                voicedAspJobs.add(
                    VoicedAspJob(
                        groupIdx = gIdx,
                        clSpans = vaClSpans.toList(),
                        relSpans = vaRelSpans.toList(),
                        aspSpans = vaAspSpans.toList(),
                        isTrueVoiced = vaGroupInfo.isTrueVoiced,
                        isAffricate = vaGroupInfo.isAffricate,
                        hasSepRelAndAsp = hasSepRelAndAsp,
                    ),
                )
            }
            if (p2RaOovEntries.isNotEmpty()) {
                mergeP2RaOovEntries(p2RaOovEntries, pf32, gS0, deferredPins)
            }
        }

        // Short-pause coarticulation bridge (<= 145 ms)
        for (gi in 1 until phoneGroups.size - 1) {
            val rep = phoneGroups[gi].first()
            if (!rep.isSil) continue
            val gapSec = phoneGroups[gi].last().endSec - rep.startSec
            if (gapSec <= 0.0 || gapSec > 0.145) continue
            val (s0, s1) = groupBounds[rep.groupIdx] ?: continue
            if (s0 <= 0 || s1 >= tCount) continue
            val span = s1 - s0
            for (k in 0 until span) {
                val u = (k + 1).toDouble() / (span + 1).toDouble()
                val w = (0.5 * (1.0 - cos(Math.PI * u))).toFloat()
                val dst = (s0 + k) * 33
                for (d in 0 until 20) {
                    val left = rawBase33[(s0 - 1) * 33 + d]
                    val right = rawBase33[s1 * 33 + d]
                    val glide = (1f - w) * left + w * right
                    rawBase33[dst + d] = if (gapSec <= 0.085) {
                        glide
                    } else {
                        val tAlpha = 2.0 * k.toDouble() / max(1, span - 1).toDouble()
                        val alpha = (0.20 * 0.5 * (1.0 - cos(Math.PI * tAlpha))).toFloat()
                        (1f - alpha) * glide + alpha * rawBase33[dst + d]
                    }
                }
            }
        }

        val velicW = smoothVelicSealWeights(oralStopVelic50, nasalMask50)
        for (t in 0 until tCount) {
            if (velicW[t] > 1e-4f) {
                rawBase33[t * 33 + 7] += velicW[t] * (-1.0f - rawBase33[t * 33 + 7])
            }
        }

        val xBase33 = NativeDspBridge.computeM33QtaBaseline50Hz(rawBase33, tCount, qtaClosure50)
        val pinMask33 = FloatArray(tCount * 33)

        for (dp in deferredPins) {
            val span = dp.endFrame - dp.startFrame
            for (r in 0 until span) {
                val t = dp.startFrame + r
                val baseT = t * 33
                val srcT = r * 20
                for (c in 0 until 20) {
                    val w = dp.pin20[srcT + c].coerceIn(0f, 1f)
                    xBase33[baseT + c] = (1f - w) * xBase33[baseT + c] + w * dp.target20[srcT + c]
                    pinMask33[baseT + c] = max(pinMask33[baseT + c], w)
                }
            }
        }
        for (t in 0 until tCount) {
            if (velicW[t] > 1e-4f) {
                xBase33[t * 33 + 7] += velicW[t] * (-1.0f - xBase33[t * 33 + 7])
                pinMask33[t * 33 + 7] = max(pinMask33[t * 33 + 7], velicW[t] * 0.95f)
            }
        }
        for (dsp in deferredSrcPins) {
            val span = dsp.endFrame - dsp.startFrame
            for (r in 0 until span) {
                val t = dsp.startFrame + r
                val baseT = t * 33 + 20
                val srcT = r * 13
                for (c in 0 until 13) {
                    val w = dsp.pin13[srcT + c].coerceIn(0f, 1f)
                    xBase33[baseT + c] = (1f - w) * xBase33[baseT + c] + w * dsp.src13[srcT + c]
                    pinMask33[baseT + c] = max(pinMask33[baseT + c], w)
                }
            }
        }

        val voicedIn = FloatArray(tCount) { t -> if (!zeroSil50[t] && segVoiced50[t] > 0.5f) 1f else 0f }
        val f0NormIn = FloatArray(tCount) { t ->
            if (voicedIn[t] > 0.5f) {
                ((ln(max(20.0, f0Hz[t].toDouble()) / 150.0) / ln(2.0)) / 2.0).toFloat().coerceIn(-2f, 2f)
            } else {
                0f
            }
        }

        val cond108 = FloatArray(tCount * 108)
        for (t in 0 until tCount) {
            val dst = t * 108
            System.arraycopy(pf32, t * 32, cond108, dst, 32)
            System.arraycopy(pos4, t * 4, cond108, dst + 32, 4)
            System.arraycopy(phase4, t * 4, cond108, dst + 36, 4)
            cond108[dst + 40] = f0NormIn[t]
            cond108[dst + 41] = voicedIn[t]
            System.arraycopy(xBase33, t * 33, cond108, dst + 42, 33)
            System.arraycopy(pinMask33, t * 33, cond108, dst + 75, 33)
        }

        val outBaseNorm = runIpa2TractChunked(
            modelFile = ipa2TractFile,
            cond108 = cond108,
            xBase33 = xBase33,
            pinMask33 = pinMask33,
            tCount = tCount,
            spans = directSpans50,
            stepHz = 200,
            isolateSilenceFrames = SILENCE_ISOLATE_FRAMES,
        )
        val m33NormOut = runIpa2TractWithHighF0Guard(
            ipa2TractFile = ipa2TractFile,
            cond108 = cond108,
            xBase33 = xBase33,
            pinMask33 = pinMask33,
            outBaseNorm = outBaseNorm,
            f0Hz = f0Hz,
            voicedIn = voicedIn,
            allowGuard = voqsPreset == VoqsPresetId.MODAL,
            voLk50 = null,
            anchor50 = null,
            tCount = tCount,
            spans = directSpans50,
            stepHz = 200,
            isolateSilenceFrames = SILENCE_ISOLATE_FRAMES,
        )

        // Batched post-inference onset-nasal area repair matching solveAnnotationTrajectory
        for (pin in onsetNasalArtPins) {
            val segLen = pin.endFrame - pin.startFrame
            if (segLen <= 0) continue
            val batchPoses = FloatArray(segLen * 20)
            for (r in 0 until segLen) {
                val t = pin.startFrame + r
                System.arraycopy(m33NormOut, t * 33, batchPoses, r * 20, 20)
            }
            val areas = runCatching {
                predictAreaZoneBatch(tract2AreaFile, batchPoses, segLen, pin.zone)
            }.getOrElse { FloatArray(segLen) }
            for (r in 0 until segLen) {
                val t = pin.startFrame + r
                if (areas[r] > 0.03f) {
                    val w = pin.bell[r]
                    for (d in pin.dims) {
                        m33NormOut[t * 33 + d] = (1f - w) * m33NormOut[t * 33 + d] + w * pin.pose20[d]
                    }
                }
            }
        }

        // Convert to physical M33 + post-inference cleanup + optional VoQS morph
        var physFlat = FloatArray(tCount * 33)
        for (t in 0 until tCount) {
            val base = t * 33
            for (j in 0 until 33) {
                val nVal = m33NormOut[base + j].coerceIn(-1f, 1f)
                physFlat[base + j] = 0.5f * (nVal + 1f) * (M33Contract.M33_MAX[j] - M33Contract.M33_MIN[j]) + M33Contract.M33_MIN[j]
            }
        }
        if (M33Phase3DiacriticRules.ENABLE_M33_VOWEL_DIACRITIC_DELTA &&
            (phase3VowelJobs.isNotEmpty() || phase3ConsAtrRtrJobs.isNotEmpty())
        ) {
            applyPhase3DiacriticJobs50hz(
                m33PhysFlat = physFlat,
                n50 = tCount,
                tract2AreaFile = tract2AreaFile,
                phase3VowelJobs = phase3VowelJobs,
                phase3ConsAtrRtrJobs = phase3ConsAtrRtrJobs,
                groupMetaList = groupMetaList,
                rawF0_50 = f0Hz,
                voicedIn50 = voicedIn,
                voqsS14Mask50 = null,
                voLockedAll50 = null,
                prLockedAll50 = null,
                phase3LhBase50 = null,
                phase3LhDelta50 = null,
                isTailBlocked = { _, _ -> false },
            )
        }
        if (voicedAspJobs.isNotEmpty()) {
            applyVoicedAspJobs50hz(
                m33PhysFlat = physFlat,
                n50 = tCount,
                voicedAspJobs = voicedAspJobs,
                groupMetaList = groupMetaList,
                voLockedAll50 = null,
                prLockedAll50 = null,
                refOrAnchor50 = null,
                lhActive50 = null,
                voqsS14Mask50 = null,
                phase3LhBase50 = null,
                phase3LhDelta50 = null,
                allowF0Dip = true,
                voicedAspF0St50 = voicedAspF0St50,
            )
        }
        for (t in 0 until tCount) {
            val base = t * 33
            if (fvPostAspG50[t] > 1e-3f) {
                physFlat[base + 30] = max(physFlat[base + 30], fvPostAspG50[t])
                physFlat[base + 23] = max(physFlat[base + 23], 0.062f)
                physFlat[base + 5] = max(physFlat[base + 5], 0.36f)
            }
            if (velicW[t] > 1e-4f) {
                val targetVo = min(physFlat[base + 7], -0.09f)
                physFlat[base + 7] += velicW[t] * (targetVo - physFlat[base + 7])
            }
            if (zeroSil50[t]) {
                physFlat[base + 20] = 0f
                physFlat[base + 30] = 0f
            }
        }
        enforceReleaseModes50hz(physFlat, directSpans50, frameTimes, tCount)
        var f0Final = f0Hz.copyOf()
        var voicedFinal = voicedIn.copyOf()
        for (t in 0 until tCount) {
            if (!zeroSil50[t] && voicedFinal[t] > 0.25f && abs(voicedAspF0St50[t]) > 1e-4f) {
                f0Final[t] = (f0Final[t] * 2.0.pow(voicedAspF0St50[t].toDouble() / 12.0).toFloat())
                    .coerceIn(50f, 3200f)
            }
        }

        val size200 = tCount * 4
        val pr200Out = FloatArray(size200) { k -> physFlat[(k / 4).coerceIn(0, tCount - 1) * 33 + 20] }
        val ra200Out = FloatArray(size200) { k -> physFlat[(k / 4).coerceIn(0, tCount - 1) * 33 + 25] }
        val unrelMod200 = applyUnreleasedZeroPressureAndRa200hz(pr200Out, ra200Out, directSpans50)
        val codaGlot50 = computeCodaGlottalMask50hz(directSpans50, frameTimes, tCount, null)

        if (voqsPreset != VoqsPresetId.MODAL) {
            val resolved = poseBank.resolveVoqsPreset(voqsPreset)
            val morphed = NativeDspBridge.applyM33PhonationMorph(
                m33Phys = physFlat,
                f0Hz = f0Final,
                voiced = voicedFinal,
                source14 = resolved.source14Pa,
                knots = listOf(0.0 to 1.0, 1.0 to 1.0),
                interpModeSmoothstep = true,
                enableVoicingGate = true,
                smoothMs = 25.0,
                enableF0Coupling = resolved.enableF0Coupling,
                f0ShiftSemitones = if (resolved.f0TargetHz == null) resolved.f0ShiftSemitones else null,
                f0TargetHz = resolved.f0TargetHz,
                f0MinLiftSemitones = resolved.f0MinLiftSemitones,
                prModulationRatio = resolved.prModulationRatio,
                larynxHyDeltaCm = resolved.larynxHyDeltaCm,
                isVoicelessTarget = resolved.isVoicelessTarget,
                supportsCreakIrregularity = resolved.supportsCreakIrregularity,
                creakIrregularity = resolved.creakIrregularity,
                f0JitterRatio = resolved.f0JitterRatio,
                prPulseRatio = resolved.prPulseRatio,
                fps = M33Contract.CONTROL_FPS_50HZ,
            )
            physFlat = morphed.m33Phys
            f0Final = morphed.f0Hz
            voicedFinal = morphed.voiced
        }

        // Enforce unvoiced segments stay clean when modal and preserve creak modulation without clobbering locks
        for (t in 0 until tCount) {
            val base = t * 33
            val s = t * 4
            if (zeroSil50[t]) {
                physFlat[base + 20] = 0f
                physFlat[base + 30] = 0f
                voicedFinal[t] = 0f
            } else {
                if (unrelMod200[s]) {
                    physFlat[base + 20] = min(physFlat[base + 20], pr200Out[s])
                    physFlat[base + 25] = min(physFlat[base + 25], ra200Out[s])
                    if (physFlat[base + 20] <= 30f) {
                        physFlat[base + 30] = 0f
                        voicedFinal[t] = 0f
                    }
                }
                if (voqsPreset == VoqsPresetId.MODAL && segVoiced50[t] <= 0.5f) {
                    voicedFinal[t] = 0f
                    physFlat[base + 25] = min(physFlat[base + 25], -0.04f)
                }
                if (voqsPreset == VoqsPresetId.MODAL && creakDiac50[t] && voicedFinal[t] > 0.5f && physFlat[base + 27] > 0.08f) {
                    val creakSrc13 = IpaPhonetics32.CALIBRATED_CREAKY_SOURCE13
                    for (k in 1 until 13) physFlat[base + 20 + k] = creakSrc13[k]
                    physFlat[base + 20] = min(physFlat[base + 20], creakSrc13[0])
                }
                if (voqsPreset == VoqsPresetId.MODAL && codaGlot50[t]) {
                    physFlat[base + 20] = 0f
                    physFlat[base + 21] = min(physFlat[base + 21], 0.045f)
                    physFlat[base + 22] = min(physFlat[base + 22], 0.045f)
                    physFlat[base + 23] = min(physFlat[base + 23], 0.015f)
                    physFlat[base + 25] = min(physFlat[base + 25], -0.04f)
                    physFlat[base + 30] = 0f
                    voicedFinal[t] = 0f
                }
            }
            for (j in 0 until 33) {
                physFlat[base + j] = physFlat[base + j].coerceIn(M33Contract.M33_MIN[j], M33Contract.M33_MAX[j])
            }
        }
        if (voqsPreset == VoqsPresetId.MODAL && creakDiac50.any { it }) {
            val activeCreak = BooleanArray(tCount) { t -> creakDiac50[t] && !zeroSil50[t] }
            applyCreakIrregularityToSynthesis50Hz(physFlat, f0Final, voicedFinal, activeCreak, tCount)
        }
        if (artTrillSpans.isNotEmpty()) {
            TrillModulator.applyTrillToM3350Hz(physFlat, tCount, artTrillSpans, stepHz = 50.0, modulateAerodynamics50Hz = true)
        }

        return ArticulatoryTrack50Hz(
            frames = tCount,
            m33PhysFlat = physFlat,
            f0Hz = f0Final,
            voiced = voicedFinal,
            phoneSpans = phoneSpans,
        )
    }

    private fun closeTensors(vararg tensors: OnnxTensor?) {
        for (t in tensors) {
            runCatching { t?.close() }
        }
    }

    private fun applyCreakIrregularityToSynthesis50Hz(
        m33Phys: FloatArray,
        f0Hz: FloatArray,
        voiced: FloatArray,
        creakMask50hz: BooleanArray,
        nFrames: Int,
        fps: Double = M33Contract.CONTROL_FPS_50HZ,
    ) {
        if (nFrames <= 0 || !creakMask50hz.any { it }) return
        var anyActive = false
        val active = BooleanArray(nFrames)
        for (t in 0 until nFrames) {
            val base = t * 33
            if (creakMask50hz[t] && m33Phys[base + 27] > 0.08f && m33Phys[base + 20] > 30f && voiced[t] > 0.25f && f0Hz[t] > 1f) {
                active[t] = true
                anyActive = true
            }
        }
        if (!anyActive) return
        val twoPi = 2.0 * PI
        for (t in 0 until nFrames) {
            if (!active[t]) continue
            val base = t * 33
            val dp = m33Phys[base + 27].toDouble()
            val reg = m33Phys[base + 29].toDouble()
            val aspG = m33Phys[base + 30].toDouble()
            val f0 = f0Hz[t].toDouble()
            val v = voiced[t].toDouble()
            val isFalsetto = reg > 0.35
            val isWhispery = !isFalsetto && aspG > 0.30
            val isDeep = !isFalsetto && !isWhispery && (f0 < 50.0 || dp >= 0.45)
            val f0JitRatio = when {
                isFalsetto -> 0.09
                isWhispery -> 0.09
                isDeep -> 0.12
                else -> 0.08
            }
            val prPlsRatio = when {
                isFalsetto -> 0.28
                isWhispery -> 0.16
                isDeep -> 0.28
                else -> 0.18
            }
            val refDp = when {
                isFalsetto -> 0.80
                isWhispery -> 0.56
                isDeep -> 0.52
                else -> 0.38
            }
            val creakW = (dp / max(refDp, 1e-3)).coerceIn(0.0, 1.0)
            val jGate = creakW * (v / 0.75).coerceIn(0.0, 1.0)
            val shimFloor = (0.8 + (10.5 - 0.8) * creakW).toFloat()
            m33Phys[base + 32] = max(m33Phys[base + 32], shimFloor)
            val tSec = t.toDouble() / fps
            val f0Wave = 0.50 * sin(twoPi * 17.3 * tSec + 0.4) +
                0.32 * sin(twoPi * 11.1 * tSec + 1.9) +
                0.18 * sin(twoPi * 5.7 * tSec + 3.1)
            val prWave = 0.55 * sin(twoPi * 13.7 * tSec + 1.1) +
                0.30 * sin(twoPi * 8.3 * tSec + 2.5) +
                0.15 * sin(twoPi * 4.9 * tSec + 0.2)
            val nextF0 = (f0 * exp(jGate * f0JitRatio * f0Wave))
                .coerceIn(M33Contract.F0_WIDE_MIN_HZ, M33Contract.F0_SYNTH_MAX_HZ)
            val nextPr = (m33Phys[base + 20].toDouble() * (1.0 + jGate * prPlsRatio * prWave).coerceIn(0.35, 1.35))
                .coerceIn(0.0, 1600.0)
            f0Hz[t] = nextF0.toFloat()
            m33Phys[base + 20] = nextPr.toFloat()
        }
    }

    private suspend fun predictOralMinArea4(tract2AreaFile: File, pose20Norm: FloatArray): Float {
        var minArea = 0f
        sessionManager.withSession(tract2AreaFile, intraOpThreads = 1) { env, sess ->
            val inT = OnnxTensor.createTensor(env, FloatBuffer.wrap(pose20Norm), longArrayOf(1, 1, 20))
            try {
                sess.run(mapOf("tract20_norm" to inT)).use { res ->
                    val arr = readFloatTensor(res, "area_cm2")
                    var cur = Float.POSITIVE_INFINITY
                    for (z in 0 until min(4, arr.size)) {
                        if (arr[z].isFinite()) cur = min(cur, arr[z])
                    }
                    minArea = if (cur.isFinite()) cur else 0f
                }
            } finally {
                inT.close()
            }
        }
        return minArea
    }

    private suspend fun predictAreaBatch6(
        tract2AreaFile: File,
        poses20Flat: FloatArray,
        frameCount: Int,
    ): FloatArray {
        if (frameCount <= 0) return FloatArray(0)
        var outAreas = FloatArray(frameCount * 6)
        sessionManager.withSession(tract2AreaFile, intraOpThreads = 1) { env, sess ->
            val inT = OnnxTensor.createTensor(env, FloatBuffer.wrap(poses20Flat), longArrayOf(1, frameCount.toLong(), 20))
            try {
                sess.run(mapOf("tract20_norm" to inT)).use { res ->
                    val arr = readFloatTensor(res, "area_cm2")
                    outAreas = FloatArray(frameCount * 6) { idx -> arr.getOrElse(idx) { 0f } }
                }
            } finally {
                inT.close()
            }
        }
        return outAreas
    }

    private suspend fun predictAreaZone(tract2AreaFile: File, pose20Norm: FloatArray, zone: Int): Float =
        predictAreaZoneBatch(tract2AreaFile, pose20Norm, 1, zone).getOrElse(0) { 0f }

    private suspend fun predictAreaZoneBatch(
        tract2AreaFile: File,
        poses20Flat: FloatArray,
        frameCount: Int,
        zone: Int,
    ): FloatArray {
        if (frameCount <= 0) return FloatArray(0)
        val outAreas = FloatArray(frameCount)
        sessionManager.withSession(tract2AreaFile, intraOpThreads = 1) { env, sess ->
            val inT = OnnxTensor.createTensor(env, FloatBuffer.wrap(poses20Flat), longArrayOf(1, frameCount.toLong(), 20))
            try {
                sess.run(mapOf("tract20_norm" to inT)).use { res ->
                    val arr = readFloatTensor(res, "area_cm2")
                    for (f in 0 until frameCount) {
                        outAreas[f] = arr.getOrElse(f * 6 + zone) { 0f }
                    }
                }
            } finally {
                inT.close()
            }
        }
        return outAreas
    }

    private suspend fun runIpa2TractChunked(
        modelFile: File,
        cond108: FloatArray,
        xBase33: FloatArray,
        pinMask33: FloatArray,
        tCount: Int,
        chunkFrames: Int = 240,
        overlap: Int = 20,
        anchorPrefix: Ipa2TractAnchorPrefix? = null,
        spans: List<AnnotationSpanInput> = emptyList(),
        stepHz: Int = 200,
        isolateSilenceFrames: Int = SILENCE_ISOLATE_FRAMES,
    ): FloatArray {
        val chunks = planIpa2TractChunks(
            nFrames = tCount,
            xBase33 = xBase33,
            spans = spans,
            stepHz = stepHz,
            maxFrames = chunkFrames,
            isolateSilenceFrames = isolateSilenceFrames,
        )
        if (chunks.size <= 1) {
            return runIpa2TractPass(modelFile, cond108, xBase33, pinMask33, tCount, anchorPrefix)
        }
        val out = FloatArray(tCount * 33)
        for (ch in chunks) {
            // Zero overlap across explicit silence boundaries eliminates cross-silence Conformer coarticulation leakage.
            val padL = if (ch.leftIsSilence) 0 else min(overlap, ch.startFrame)
            val padR = if (ch.rightIsSilence) 0 else min(overlap, tCount - ch.endFrame)
            val slA = ch.startFrame - padL
            val slB = ch.endFrame + padR
            val slLen = slB - slA
            if (slLen <= 0) continue
            val cCond = cond108.copyOfRange(slA * 108, slB * 108)
            val cBase = xBase33.copyOfRange(slA * 33, slB * 33)
            val cPin = pinMask33.copyOfRange(slA * 33, slB * 33)
            val chunkOut = runIpa2TractPass(modelFile, cCond, cBase, cPin, slLen, anchorPrefix)
            System.arraycopy(chunkOut, padL * 33, out, ch.startFrame * 33, ch.numFrames * 33)
        }
        return out
    }

    private suspend fun runIpa2TractPass(
        modelFile: File,
        cond108: FloatArray,
        xBase33: FloatArray,
        pinMask33: FloatArray,
        tCount: Int,
        anchorPrefix: Ipa2TractAnchorPrefix? = null,
    ): FloatArray {
        val ancFrames = anchorPrefix?.frames ?: 0
        val runFrames = ancFrames + tCount
        val runCond: FloatArray
        val runBase: FloatArray
        val runPin: FloatArray
        if (anchorPrefix != null && ancFrames > 0) {
            runCond = FloatArray(runFrames * 108)
            System.arraycopy(anchorPrefix.cond108, 0, runCond, 0, ancFrames * 108)
            System.arraycopy(cond108, 0, runCond, ancFrames * 108, tCount * 108)

            runBase = FloatArray(runFrames * 33)
            System.arraycopy(anchorPrefix.xBase33, 0, runBase, 0, ancFrames * 33)
            System.arraycopy(xBase33, 0, runBase, ancFrames * 33, tCount * 33)

            runPin = FloatArray(runFrames * 33)
            System.arraycopy(anchorPrefix.pinMask33, 0, runPin, 0, ancFrames * 33)
            System.arraycopy(pinMask33, 0, runPin, ancFrames * 33, tCount * 33)
        } else {
            runCond = cond108
            runBase = xBase33
            runPin = pinMask33
        }
        lateinit var out: FloatArray
        sessionManager.withSession(modelFile, intraOpThreads = 2) { env, sess ->
            var cT: OnnxTensor? = null
            var bT: OnnxTensor? = null
            var pT: OnnxTensor? = null
            try {
                cT = OnnxTensor.createTensor(env, FloatBuffer.wrap(runCond), longArrayOf(1, runFrames.toLong(), 108))
                bT = OnnxTensor.createTensor(env, FloatBuffer.wrap(runBase), longArrayOf(1, runFrames.toLong(), 33))
                pT = OnnxTensor.createTensor(env, FloatBuffer.wrap(runPin), longArrayOf(1, runFrames.toLong(), 33))
                sess.run(mapOf("cond_108" to cT, "x_base_33" to bT, "pin_mask_33" to pT)).use { res ->
                    val rawOut = readFloatTensor(res, "m33_norm")
                    out = if (ancFrames > 0) {
                        rawOut.copyOfRange(ancFrames * 33, runFrames * 33)
                    } else {
                        rawOut
                    }
                }
            } finally {
                closeTensors(cT, bT, pT)
            }
        }
        return out
    }

    private suspend fun runVocoderStage(
        tract2VoxFile: File,
        track50: ArticulatoryTrack50Hz,
        speakerProfile: SpeakerProfile,
        customSpeakerEmb: FloatArray? = null,
        anchorPack: TimbreAnchorM33Pack? = null,
    ): FloatArray {
        val nsfParams: V5NsfParamsNative = poseBank.getNsfParams()
        val rawSpk = if (customSpeakerEmb != null && customSpeakerEmb.size == 512 && customSpeakerEmb.all { it.isFinite() }) {
            customSpeakerEmb
        } else {
            poseBank.getSpeakerEmbedding(speakerProfile)
        }
        var spkSq = 0.0
        for (v in rawSpk) spkSq += v.toDouble() * v.toDouble()
        val spkNorm = sqrt(spkSq).coerceAtLeast(1e-8)
        val spkEmb = FloatArray(512) { (rawSpk[it] / spkNorm).toFloat() }
        val tCore = track50.frames
        require(tCore > 0) { "runVocoderStage requires track50.frames > 0" }
        val tPad = tCore + 2 * EDGE_FRAMES
        val m33PadPhys = FloatArray(tPad * 33)
        val f0Pad = FloatArray(tPad)
        val vPad = FloatArray(tPad)

        fun copyEdgePhys(srcRow: Int, dstRow: Int) {
            System.arraycopy(track50.m33PhysFlat, srcRow * 33, m33PadPhys, dstRow * 33, 33)
            m33PadPhys[dstRow * 33 + 20] = 0f
            m33PadPhys[dstRow * 33 + 30] = 0f
        }
        for (i in 0 until EDGE_FRAMES) {
            copyEdgePhys(0, i)
            f0Pad[i] = track50.f0Hz[0]
            copyEdgePhys(tCore - 1, EDGE_FRAMES + tCore + i)
            f0Pad[EDGE_FRAMES + tCore + i] = track50.f0Hz[tCore - 1]
        }
        System.arraycopy(track50.m33PhysFlat, 0, m33PadPhys, EDGE_FRAMES * 33, tCore * 33)
        System.arraycopy(track50.f0Hz, 0, f0Pad, EDGE_FRAMES, tCore)
        System.arraycopy(track50.voiced, 0, vPad, EDGE_FRAMES, tCore)

        val m33NormPad = normalizeFlat(m33PadPhys, tPad)

        // Optional song-wide timbre anchor with dead-silence trimming (matches upstream chunked_synthesis.py)
        var tSliceStart = 0
        var tSliceEnd = tPad
        var ancLen = 0
        val m33Run: FloatArray
        val f0Run: FloatArray
        val vRun: FloatArray
        val tRun: Int
        if (anchorPack != null && anchorPack.frames > 0) {
            var firstActive = -1
            var lastActive = -1
            for (t in 0 until tPad) {
                val active = (m33NormPad[t * 33 + 20] > TimbreAnchorSupport.M33_NORM_PR_SIL_THRESH) ||
                    (vPad[t] > 0.05f) ||
                    (m33NormPad[t * 33 + 30] > TimbreAnchorSupport.M33_NORM_ASPG_SIL_THRESH)
                if (active) {
                    if (firstActive < 0) firstActive = t
                    lastActive = t
                }
            }
            if (firstActive < 0) {
                return FloatArray(tCore * nsfParams.hopCtrl)
            }
            tSliceStart = max(0, firstActive - TimbreAnchorSupport.SILENCE_TRIM_PAD_FRAMES)
            tSliceEnd = min(tPad, lastActive + 1 + TimbreAnchorSupport.SILENCE_TRIM_PAD_FRAMES)
            val sliceLen = tSliceEnd - tSliceStart
            var lastAncActive = -1
            for (t in 0 until anchorPack.frames) {
                val active = (anchorPack.m33NormFlat[t * 33 + 20] > TimbreAnchorSupport.M33_NORM_PR_SIL_THRESH) ||
                    (anchorPack.voiced[t] > 0.05f) ||
                    (anchorPack.m33NormFlat[t * 33 + 30] > TimbreAnchorSupport.M33_NORM_ASPG_SIL_THRESH)
                if (active) lastAncActive = t
            }
            ancLen = if (lastAncActive >= 0) {
                min(anchorPack.frames, lastAncActive + 1 + TimbreAnchorSupport.MAX_TRAIL_SIL_FRAMES)
            } else {
                anchorPack.frames
            }
            tRun = ancLen + sliceLen
            m33Run = FloatArray(tRun * 33)
            System.arraycopy(anchorPack.m33NormFlat, 0, m33Run, 0, ancLen * 33)
            System.arraycopy(m33NormPad, tSliceStart * 33, m33Run, ancLen * 33, sliceLen * 33)
            f0Run = FloatArray(tRun)
            System.arraycopy(anchorPack.f0Hz, 0, f0Run, 0, ancLen)
            System.arraycopy(f0Pad, tSliceStart, f0Run, ancLen, sliceLen)
            vRun = FloatArray(tRun)
            System.arraycopy(anchorPack.voiced, 0, vRun, 0, ancLen)
            System.arraycopy(vPad, tSliceStart, vRun, ancLen, sliceLen)
        } else {
            tRun = tPad
            m33Run = m33NormPad
            f0Run = f0Pad
            vRun = vPad
        }

        val isWideband = (0 until tRun).any {
            vRun[it] > 0.15f && f0Run[it] > M33Contract.HIGH_F0_XOVER_LO_HZ.toFloat()
        }
        val hasLowCreak = (0 until tRun).any {
            vRun[it] > 0.15f && f0Run[it] > 1f && f0Run[it] < M33Contract.LOW_F0_TIMBRE_HI_HZ.toFloat()
        }

        val pre = NativeDspBridge.synthesizeV5Pre(
            m33Norm = m33Run,
            f0Hz = f0Run,
            voiced = vRun,
            params = nsfParams,
            seed = DEFAULT_VOCODER_SEED,
            wideband = isWideband,
        )
        val f0NnSafe = if (isWideband) {
            FloatArray(tRun) { idx ->
                val f = f0Run[idx]
                if (f > 690f) (690.0 + 60.0 * tanh((f - 690.0) / 160.0)).toFloat() else f
            }
        } else {
            f0Run
        }

        val rawVoc = sessionManager.withSession(tract2VoxFile, intraOpThreads = 2) { env, sess ->
            var mT: OnnxTensor? = null
            var fT: OnnxTensor? = null
            var vT: OnnxTensor? = null
            var sT: OnnxTensor? = null
            var eT: OnnxTensor? = null
            try {
                mT = OnnxTensor.createTensor(env, FloatBuffer.wrap(m33Run), longArrayOf(1, tRun.toLong(), 33))
                fT = OnnxTensor.createTensor(env, FloatBuffer.wrap(f0NnSafe), longArrayOf(1, tRun.toLong()))
                vT = OnnxTensor.createTensor(env, FloatBuffer.wrap(vRun), longArrayOf(1, tRun.toLong()))
                sT = OnnxTensor.createTensor(env, FloatBuffer.wrap(spkEmb), longArrayOf(1, 512))
                eT = OnnxTensor.createTensor(env, FloatBuffer.wrap(pre.excLogMag), longArrayOf(1, 513, pre.frames.toLong()))
                val feed = mapOf("m33_norm" to mT, "f0_hz" to fT, "voiced" to vT, "spk_emb" to sT, "exc_log_mag" to eT)
                sess.run(feed).use { res ->
                    VocoderRawOutputs(
                        lm = readFloatTensor(res, "log_mag"),
                        dCos = readFloatTensor(res, "delta_cos"),
                        dSin = readFloatTensor(res, "delta_sin"),
                        fCos = readFloatTensor(res, "free_cos"),
                        fSin = readFloatTensor(res, "free_sin"),
                        nlm = readFloatTensor(res, "noise_log_mag"),
                    )
                }
            } finally {
                closeTensors(mT, fT, vT, sT, eT)
            }
        }
        val lm = rawVoc.lm
        val dCos = rawVoc.dCos
        val dSin = rawVoc.dSin
        val fCos = rawVoc.fCos
        val fSin = rawVoc.fSin
        val nlm = rawVoc.nlm

        var lowCreakProbeLm: FloatArray? = null
        if (hasLowCreak) {
            val lp = NativeDspBridge.buildLowCreakProbe(m33Run, f0Run, vRun)
            val lpPre = NativeDspBridge.synthesizeV5Pre(lp.probeM33Norm, lp.probeF0, vRun, nsfParams, DEFAULT_VOCODER_SEED, wideband = false)
            lowCreakProbeLm = runVocoderLogMagOnly(tract2VoxFile, lp.probeM33Norm, lp.probeF0, vRun, spkEmb, lpPre.excLogMag, tRun, lpPre.frames)
        }

        val rawRunWav = if (!isWideband) {
            val lmAnchored = if (lowCreakProbeLm != null) {
                NativeDspBridge.applyLowF0Anchor(lm, lowCreakProbeLm, f0Run, vRun, pre.frames)
            } else {
                lm
            }
            NativeDspBridge.synthesizeV5Post(
                m33Norm = m33Run,
                f0Hz = f0Run,
                voiced = vRun,
                pre = pre,
                logMag = lmAnchored,
                deltaCos = dCos,
                deltaSin = dSin,
                freeCos = fCos,
                freeSin = fSin,
                noiseLogMag = nlm,
                params = nsfParams,
            )
        } else {
            val pNorm = NativeDspBridge.buildHighF0ModalProbe(m33Run, f0Run, vRun, nsfParams)
            val pF0 = FloatArray(tRun) { 240.0f }
            val pPre = NativeDspBridge.synthesizeV5Pre(pNorm, pF0, vRun, nsfParams, DEFAULT_VOCODER_SEED, wideband = false)
            val (pLm, pNlm) = runVocoderProbeBoth(tract2VoxFile, pNorm, pF0, vRun, spkEmb, pPre.excLogMag, tRun, pPre.frames)
            NativeDspBridge.synthesizeV5WidePost(
                m33Norm = m33Run,
                f0Hz = f0Run,
                voiced = vRun,
                pre = pre,
                logMag = lm,
                deltaCos = dCos,
                deltaSin = dSin,
                freeCos = fCos,
                freeSin = fSin,
                noiseLogMag = nlm,
                probeLm = pLm,
                probeElm = pPre.excLogMag,
                probeNlm = pNlm,
                params = nsfParams,
                lowCreakProbeLm = lowCreakProbeLm,
            )
        }

        val hop = nsfParams.hopCtrl
        val rawPaddedWav = if (ancLen > 0) {
            val sliceLen = tSliceEnd - tSliceStart
            val ancSamples = ancLen * hop
            val sliceSamples = sliceLen * hop
            if (tSliceStart == 0 && tSliceEnd == tPad) {
                FloatArray(tPad * hop) { idx -> rawRunWav.getOrElse(ancSamples + idx) { 0f } }
            } else {
                FloatArray(tPad * hop).also { full ->
                    val dstOff = tSliceStart * hop
                    val avail = min(sliceSamples, (rawRunWav.size - ancSamples).coerceAtLeast(0))
                    if (avail > 0) {
                        System.arraycopy(rawRunWav, ancSamples, full, dstOff, avail)
                    }
                }
            }
        } else {
            rawRunWav
        }

        val trim = EDGE_FRAMES * hop
        val targetLen = tCore * hop
        return FloatArray(targetLen) { idx ->
            rawPaddedWav.getOrElse(trim + idx) { 0f }
        }
    }

    private suspend fun runVocoderLogMagOnly(
        tract2VoxFile: File,
        m33Norm: FloatArray,
        f0Hz: FloatArray,
        voiced: FloatArray,
        spkEmb: FloatArray,
        excLogMag: FloatArray,
        tCount: Int,
        stftFrames: Int,
    ): FloatArray {
        lateinit var lm: FloatArray
        sessionManager.withSession(tract2VoxFile, intraOpThreads = 2) { env, sess ->
            var mT: OnnxTensor? = null
            var fT: OnnxTensor? = null
            var vT: OnnxTensor? = null
            var sT: OnnxTensor? = null
            var eT: OnnxTensor? = null
            try {
                mT = OnnxTensor.createTensor(env, FloatBuffer.wrap(m33Norm), longArrayOf(1, tCount.toLong(), 33))
                fT = OnnxTensor.createTensor(env, FloatBuffer.wrap(f0Hz), longArrayOf(1, tCount.toLong()))
                vT = OnnxTensor.createTensor(env, FloatBuffer.wrap(voiced), longArrayOf(1, tCount.toLong()))
                sT = OnnxTensor.createTensor(env, FloatBuffer.wrap(spkEmb), longArrayOf(1, 512))
                eT = OnnxTensor.createTensor(env, FloatBuffer.wrap(excLogMag), longArrayOf(1, 513, stftFrames.toLong()))
                val feed = mapOf("m33_norm" to mT, "f0_hz" to fT, "voiced" to vT, "spk_emb" to sT, "exc_log_mag" to eT)
                sess.run(feed, setOf("log_mag")).use { res ->
                    lm = readFloatTensor(res, "log_mag")
                }
            } finally {
                closeTensors(mT, fT, vT, sT, eT)
            }
        }
        return lm
    }

    private suspend fun runVocoderProbeBoth(
        tract2VoxFile: File,
        m33Norm: FloatArray,
        f0Hz: FloatArray,
        voiced: FloatArray,
        spkEmb: FloatArray,
        excLogMag: FloatArray,
        tCount: Int,
        stftFrames: Int,
    ): Pair<FloatArray, FloatArray> {
        lateinit var lm: FloatArray
        lateinit var nlm: FloatArray
        sessionManager.withSession(tract2VoxFile, intraOpThreads = 2) { env, sess ->
            var mT: OnnxTensor? = null
            var fT: OnnxTensor? = null
            var vT: OnnxTensor? = null
            var sT: OnnxTensor? = null
            var eT: OnnxTensor? = null
            try {
                mT = OnnxTensor.createTensor(env, FloatBuffer.wrap(m33Norm), longArrayOf(1, tCount.toLong(), 33))
                fT = OnnxTensor.createTensor(env, FloatBuffer.wrap(f0Hz), longArrayOf(1, tCount.toLong()))
                vT = OnnxTensor.createTensor(env, FloatBuffer.wrap(voiced), longArrayOf(1, tCount.toLong()))
                sT = OnnxTensor.createTensor(env, FloatBuffer.wrap(spkEmb), longArrayOf(1, 512))
                eT = OnnxTensor.createTensor(env, FloatBuffer.wrap(excLogMag), longArrayOf(1, 513, stftFrames.toLong()))
                val feed = mapOf("m33_norm" to mT, "f0_hz" to fT, "voiced" to vT, "spk_emb" to sT, "exc_log_mag" to eT)
                sess.run(feed, setOf("log_mag", "noise_log_mag")).use { res ->
                    lm = readFloatTensor(res, "log_mag")
                    nlm = readFloatTensor(res, "noise_log_mag")
                }
            } finally {
                closeTensors(mT, fT, vT, sT, eT)
            }
        }
        return lm to nlm
    }

    private suspend fun applyVoqsMorphIfNeeded(
        track50: ArticulatoryTrack50Hz,
        voqsPreset: VoqsPresetId,
    ): ArticulatoryTrack50Hz {
        if (voqsPreset == VoqsPresetId.MODAL) return track50
        val resolved = poseBank.resolveVoqsPreset(voqsPreset)
        val morphed = NativeDspBridge.applyM33PhonationMorph(
            m33Phys = track50.m33PhysFlat,
            f0Hz = track50.f0Hz,
            voiced = track50.voiced,
            source14 = resolved.source14Pa,
            knots = listOf(0.0 to 1.0, 1.0 to 1.0),
            interpModeSmoothstep = true,
            enableVoicingGate = true,
            smoothMs = 25.0,
            enableF0Coupling = resolved.enableF0Coupling,
            f0ShiftSemitones = if (resolved.f0TargetHz == null) resolved.f0ShiftSemitones else null,
            f0TargetHz = resolved.f0TargetHz,
            f0MinLiftSemitones = resolved.f0MinLiftSemitones,
            prModulationRatio = resolved.prModulationRatio,
            larynxHyDeltaCm = resolved.larynxHyDeltaCm,
            isVoicelessTarget = resolved.isVoicelessTarget,
            supportsCreakIrregularity = resolved.supportsCreakIrregularity,
            creakIrregularity = resolved.creakIrregularity,
            f0JitterRatio = resolved.f0JitterRatio,
            prPulseRatio = resolved.prPulseRatio,
            fps = M33Contract.CONTROL_FPS_50HZ,
        )
        return track50.copy(
            m33PhysFlat = morphed.m33Phys,
            f0Hz = morphed.f0Hz,
            voiced = morphed.voiced,
        )
    }

    private fun readFloatTensor(res: OrtSession.Result, name: String): FloatArray {
        val tensor = res.get(name).orElseThrow { IllegalStateException("Missing ONNX output: $name") } as OnnxTensor
        val buf = tensor.floatBuffer
        val out = FloatArray(buf.remaining())
        buf.get(out)
        return out
    }

    private fun applyEdgeFade96(samples: FloatArray, fadeIn: Boolean, fadeOut: Boolean) {
        if (samples.size < 96) return
        if (fadeIn) {
            for (i in 0 until 96) samples[i] *= (i.toFloat() / 95f)
        }
        if (fadeOut) {
            val base = samples.size - 96
            for (i in 0 until 96) samples[base + i] *= ((95 - i).toFloat() / 95f)
        }
    }

    private fun normalizeFlat(phys: FloatArray, frames: Int): FloatArray {
        val out = FloatArray(frames * 33)
        for (t in 0 until frames) {
            val base = t * 33
            for (j in 0 until 33) {
                val lo = M33Contract.M33_MIN[j]
                val hi = M33Contract.M33_MAX[j]
                val c = phys[base + j].coerceIn(lo, hi)
                out[base + j] = 2f * (c - lo) / (hi - lo) - 1f
            }
        }
        return out
    }

    private fun interpolateF0Knots(frameTimes: DoubleArray, knots: List<Pair<Double, Float>>): FloatArray {
        val out = FloatArray(frameTimes.size)
        var k = 0
        for (i in frameTimes.indices) {
            val t = frameTimes[i]
            while (k + 1 < knots.size && knots[k + 1].first < t) k++
            out[i] = when {
                k + 1 >= knots.size -> knots.last().second
                t <= knots[k].first -> knots[k].second
                else -> {
                    val t0 = knots[k].first
                    val t1 = knots[k + 1].first
                    val u = if (t1 > t0) ((t - t0) / (t1 - t0)).toFloat().coerceIn(0f, 1f) else 0f
                    knots[k].second * (1f - u) + knots[k + 1].second * u
                }
            }.coerceIn(40f, M33Contract.F0_SYNTH_MAX_HZ.toFloat())
        }
        return out
    }

    private fun smoothVelicSealWeights(mask: BooleanArray, nasalMask: BooleanArray): FloatArray {
        val n = mask.size
        val w = FloatArray(n) { if (mask[it]) 1f else 0f }
        var i = 0
        while (i < n) {
            if (!mask[i]) {
                i++
                continue
            }
            val a = i
            while (i < n && mask[i]) i++
            val b = i
            val span = b - a
            if (a > 0 && (max(0, a - 2) until a).any { nasalMask[it] }) {
                val pre = min(1, a)
                val post = min(1, max(1, span - 1))
                val lo = a - pre
                val hi = min(n, a + post)
                val len = hi - lo
                if (len >= 2) {
                    for (k in 0 until len) {
                        val u = (k + 1).toDouble() / (len + 1).toDouble()
                        w[lo + k] = (0.5 * (1.0 - cos(Math.PI * u))).toFloat()
                    }
                }
            }
        }
        return w
    }

    private fun frameSpanIndices(frameTimes: DoubleArray, startSec: Double, endSec: Double, tCount: Int): Pair<Int, Int> {
        val hit = collectFramesInRange(frameTimes, startSec, endSec)
        if (hit.isNotEmpty()) return hit.first() to (hit.last() + 1)
        val nearest = (0.5 * (startSec + endSec) * M33Contract.CONTROL_FPS_50HZ).toInt().coerceIn(0, tCount - 1)
        return nearest to (nearest + 1)
    }

    private fun resampleTemplateCols(
        flat33: FloatArray,
        rowStart: Int,
        rowEnd: Int,
        colOffset: Int,
        colCount: Int,
        dstRows: Int,
    ): FloatArray {
        val srcRows = max(1, rowEnd - rowStart)
        val out = FloatArray(dstRows * colCount)
        for (r in 0 until dstRows) {
            val pos = if (dstRows > 1) r.toFloat() * (srcRows - 1).toFloat() / (dstRows - 1).toFloat() else (srcRows - 1) * 0.5f
            val r0 = (rowStart + pos.toInt()).coerceIn(rowStart, rowEnd - 1)
            val r1 = min(rowEnd - 1, r0 + 1)
            val alpha = pos - pos.toInt()
            for (c in 0 until colCount) {
                val v0 = flat33[r0 * 33 + colOffset + c]
                val v1 = flat33[r1 * 33 + colOffset + c]
                out[r * colCount + c] = v0 * (1f - alpha) + v1 * alpha
            }
        }
        return out
    }

    private fun bellEnv(length: Int, peak: Float, edge: Float): FloatArray {
        if (length <= 1) return floatArrayOf(peak)
        return FloatArray(length) { idx ->
            val u = idx.toDouble() / (length - 1).toDouble()
            edge + (peak - edge) * sin(Math.PI * u).toFloat()
        }
    }

    private fun sigmoid(x: Float): Float = (1.0 / (1.0 + exp(-x.toDouble().coerceIn(-60.0, 60.0)))).toFloat()

    private fun semitoneToHz(st: Float, baseHz: Float): Float {
        val stC = st.toDouble().coerceIn(-14.0, 16.0)
        return max(1e-3, baseHz.toDouble() * 2.0.pow(stC / 12.0)).toFloat()
    }

    companion object {
        const val MODEL_PROSODY = "Text2Prosody-Lite.onnx"
        const val MODEL_IPA2TRACT = "IPA2Tract-Lite.onnx"
        const val MODEL_TRACT2AREA = "Tract2Area-Proxy.onnx"
        const val MODEL_TRACT2VOX = "Tract2Vox-Lite.onnx"

        const val EDGE_FRAMES = 4
        const val DEFAULT_VOCODER_SEED = 20261122
        const val VOCODER_XFADE_SAMPLES_24K = 480     // 20 ms @ 24 kHz crossfade on non-silence cuts
        const val STREAM_OVERLAP_SAMPLES_48K = 480    // 10 ms @ 48 kHz overlap for non-silence stream cuts

        internal data class Chunk24kSlice(
            val samples: FloatArray,
            val leftIsSilence: Boolean,
            val headOverlapSamples: Int,
        )

        internal fun stitchChunks24kWithCosineXfade(
            chunks: List<Chunk24kSlice>,
            expectedSamples: Int,
            xfadeSamples: Int = VOCODER_XFADE_SAMPLES_24K,
        ): FloatArray {
            if (expectedSamples <= 0 || chunks.isEmpty()) return FloatArray(0)
            val out = FloatArray(expectedSamples)
            var cursor = 0
            for ((idx, chunk) in chunks.withIndex()) {
                val seg = chunk.samples
                if (seg.isEmpty()) continue
                val ov = if (idx > 0 && !chunk.leftIsSilence) {
                    min(min(xfadeSamples, chunk.headOverlapSamples), min(seg.size, cursor))
                } else {
                    0
                }
                val start = cursor - ov
                for (k in 0 until ov) {
                    val dst = start + k
                    if (dst in 0 until expectedSamples) {
                        val w = 0.5 * (1.0 - cos(PI * (k + 0.5) / ov.toDouble()))
                        out[dst] = ((1.0 - w) * out[dst].toDouble() + w * seg[k].toDouble()).toFloat()
                    }
                }
                val copyLen = min(seg.size - ov, expectedSamples - (start + ov))
                if (copyLen > 0) {
                    System.arraycopy(seg, ov, out, start + ov, copyLen)
                }
                cursor = min(expectedSamples, start + seg.size)
            }
            return out
        }

        internal fun computeUnvoicedClean200Mask(
            size: Int,
            stepHz: Int,
            spans: List<AnnotationSpanInput>,
            zeroPr200: BooleanArray,
            locks200: FloatArray?,
            refCovered200: BooleanArray?,
            keepRef200: FloatArray?,
            voqsS14Mask50: BooleanArray?,
        ): BooleanArray {
            val mask = BooleanArray(size)
            if (size <= 0 || spans.isEmpty()) return mask
            val hz = max(1, stepHz).toDouble()
            for (seg in spans) {
                val isSil = seg.phase == "silence" || seg.ipa == "sil"
                if (isSil) continue
                val canon = IpaPhonetics32.canonicalizeIpaLookup(seg.ipa)
                val segVoiced = seg.voiced ?: IpaPhonetics32.isIpaVoiced(canon)
                if (segVoiced) continue
                val isClosure = seg.phase in setOf("closure", "nasal_release", "lateral_release")
                // Preserve voiced-aspirated non-closure murmurs (e.g. Wu voiceless-stop breathy murmur pʱ / b̥ʱ)
                if (!isClosure && IpaPhonetics32.classifyVoicedAspiration(canon) != null) continue
                val ua = round((seg.startSample.toDouble() / 48_000.0) * hz).toInt().coerceIn(0, size)
                val ub = round((seg.endSample.toDouble() / 48_000.0) * hz).toInt().coerceIn(ua, size)
                for (k in ua until ub) mask[k] = true
            }
            for (k in 0 until size) {
                if (!mask[k]) continue
                if (k < zeroPr200.size && zeroPr200[k]) {
                    mask[k] = false; continue
                }
                if (locks200 != null) {
                    val lOff = k * 27
                    if ((19 until 27).any { lOff + it < locks200.size && locks200[lOff + it] > 1e-3f }) {
                        mask[k] = false; continue
                    }
                }
                if (refCovered200 != null && k < refCovered200.size && refCovered200[k]) {
                    mask[k] = false; continue
                }
                if (keepRef200 != null && k < keepRef200.size && keepRef200[k] >= 0.99f) {
                    mask[k] = false; continue
                }
                if (voqsS14Mask50 != null) {
                    val t50 = (k / 4).coerceIn(0, voqsS14Mask50.lastIndex.coerceAtLeast(0))
                    if (t50 < voqsS14Mask50.size && voqsS14Mask50[t50]) {
                        mask[k] = false
                    }
                }
            }
            return mask
        }

        const val DEFAULT_MAX_CHUNK_FRAMES = 500      // 10.0 s soft limit @ 50 Hz
        const val DEFAULT_HARD_MAX_FRAMES = 600       // 12.0 s hard limit @ 50 Hz
        const val DEFAULT_MIN_CHUNK_FRAMES = 150      // 3.0 s minimum chunk unless total is shorter
        const val DEFAULT_FIRST_STREAM_FRAMES = 250   // 5.0 s target first chunk for low TTFA
        const val MIN_TAIL_FRAMES = 50                // 1.0 s minimum trailing chunk
        const val SILENCE_PR_PA_THRESHOLD = 1.5       // <= 1.5 Pa considered silence valley (15.0 dPa)
        const val MIN_SILENCE_RUN_FRAMES = 4          // >= 80 ms clean pause
        const val SILENCE_ISOLATE_FRAMES = 8          // >= 160 ms explicit pause isolates cross-silence coarticulation (keeps <=145 ms space bridge)

        internal fun alignSinologicalAlveoloPalatal(sym: String): String = when (sym) {
            "ȶ" -> "tʲ"
            "ȶʰ" -> "tʲʰ"
            "ȡ" -> "dʲ"
            "ȵ" -> "ɲ"
            else -> sym
        }

        /**
         * Returns 50 Hz midpoints of internal silence pauses >= [minSilFrames] to isolate cross-silence
         * coarticulation in `IPA2Tract-Lite` (1:1 parity with upstream `engine/chunked_synthesis.py`).
         */
        internal fun findIsolationSilenceSplits(
            nFrames: Int,
            xBase33: FloatArray,
            spans: List<AnnotationSpanInput> = emptyList(),
            stepHz: Int = 200,
            minSilFrames: Int = SILENCE_ISOLATE_FRAMES,
        ): List<Int> {
            if (minSilFrames <= 0 || nFrames < minSilFrames + 4) return emptyList()
            val silIntervals = ArrayList<Pair<Int, Int>>()
            val scale = 50.0 / max(1, stepHz).toDouble()
            for (sp in spans) {
                if (sp.endFrame <= sp.startFrame) continue
                val ph = sp.phase
                val ipaLow = sp.ipa.trim().lowercase()
                if (ph == "silence" || ipaLow in setOf("sil", "sp", "pau", "")) {
                    val a = round(sp.startFrame * scale).toInt().coerceIn(0, nFrames)
                    val b = round(sp.endFrame * scale).toInt().coerceIn(a, nFrames)
                    if (b > a) silIntervals.add(a to b)
                }
            }
            val silMask = BooleanArray(nFrames)
            if (silIntervals.isNotEmpty()) {
                for ((a, b) in silIntervals) {
                    for (t in a until b) silMask[t] = true
                }
            } else {
                for (t in 0 until nFrames) {
                    val prPa = ((xBase33.getOrElse(t * 33 + 20) { -1f } + 1f) * 800f).coerceIn(0f, 1600f)
                    silMask[t] = prPa <= SILENCE_PR_PA_THRESHOLD
                }
            }
            val splits = ArrayList<Int>()
            var idx = 0
            while (idx < nFrames) {
                if (silMask[idx]) {
                    var end = idx + 1
                    while (end < nFrames && silMask[end]) end++
                    if (idx > 0 && end < nFrames && (end - idx) >= minSilFrames) {
                        val mid = (idx + end) / 2
                        if (mid in 1 until nFrames) splits.add(mid)
                    }
                    idx = end
                } else {
                    idx++
                }
            }
            return splits
        }

        internal fun planIpa2TractChunks(
            nFrames: Int,
            xBase33: FloatArray,
            spans: List<AnnotationSpanInput> = emptyList(),
            stepHz: Int = 200,
            maxFrames: Int = 240,
            isolateSilenceFrames: Int = SILENCE_ISOLATE_FRAMES,
        ): List<ControlChunkSpec> {
            if (nFrames <= 0) return emptyList()
            val effMax = max(1, maxFrames)
            val isoSplits = findIsolationSilenceSplits(
                nFrames = nFrames,
                xBase33 = xBase33,
                spans = spans,
                stepHz = stepHz,
                minSilFrames = isolateSilenceFrames,
            )
            if (isoSplits.isEmpty()) {
                if (nFrames <= effMax) {
                    return listOf(ControlChunkSpec(0, 0, nFrames, leftIsSilence = true, rightIsSilence = true, cutReason = "whole"))
                }
                val chunks = ArrayList<ControlChunkSpec>()
                var pos = 0
                var cIdx = 0
                while (pos < nFrames) {
                    val end = min(nFrames, pos + effMax)
                    chunks.add(
                        ControlChunkSpec(
                            index = cIdx++,
                            startFrame = pos,
                            endFrame = end,
                            leftIsSilence = (pos == 0),
                            rightIsSilence = (end == nFrames),
                            cutReason = if (end < nFrames) "chunk_limit" else "end",
                        ),
                    )
                    pos = end
                }
                return chunks
            }
            val bounds = ArrayList<Int>(isoSplits.size + 2).apply {
                add(0)
                addAll(isoSplits)
                add(nFrames)
            }
            val chunks = ArrayList<ControlChunkSpec>()
            var cIdx = 0
            for (bi in 0 until bounds.size - 1) {
                val pStart = bounds[bi]
                val pEnd = bounds[bi + 1]
                val pLen = pEnd - pStart
                if (pLen <= 0) continue
                if (pLen <= effMax) {
                    chunks.add(
                        ControlChunkSpec(
                            index = cIdx++,
                            startFrame = pStart,
                            endFrame = pEnd,
                            leftIsSilence = (pStart > 0),
                            rightIsSilence = (pEnd < nFrames),
                            cutReason = if (pEnd < nFrames) "silence_isolate" else "end",
                        ),
                    )
                } else {
                    var subPos = pStart
                    while (subPos < pEnd) {
                        val subEnd = min(pEnd, subPos + effMax)
                        val isFirstSub = (subPos == pStart)
                        val isLastSub = (subEnd == pEnd)
                        chunks.add(
                            ControlChunkSpec(
                                index = cIdx++,
                                startFrame = subPos,
                                endFrame = subEnd,
                                leftIsSilence = if (isFirstSub) (pStart > 0) else false,
                                rightIsSilence = if (isLastSub) (pEnd < nFrames) else false,
                                cutReason = when {
                                    isLastSub && pEnd < nFrames -> "silence_isolate"
                                    isLastSub -> "end"
                                    else -> "chunk_limit"
                                },
                            ),
                        )
                        subPos = subEnd
                    }
                }
            }
            return chunks
        }

        internal data class DecoupledVisualOutputs(
            val visualTract19_50hz: Array<FloatArray>?,
            val visualLarynxHeight50hz: FloatArray?,
            val visualManualRoot50hz: BooleanArray?,
            val applied: Boolean,
        )

        private fun featherBooleanLocksStatic(mask: BooleanArray, size: Int, rampFrames: Int = 3): DoubleArray {
            val out = DoubleArray(size) { i -> if (i < mask.size && mask[i]) 1.0 else 0.0 }
            for (i in 0 until size) {
                if (out[i] <= 0.5) continue
                for (d in 1..rampFrames) {
                    val w = 0.5 * (1.0 + cos(PI * d.toDouble() / (rampFrames + 1).toDouble()))
                    if (i - d >= 0) out[i - d] = max(out[i - d], w)
                    if (i + d < size) out[i + d] = max(out[i + d], w)
                }
            }
            return out
        }

        internal fun computeDecoupledVisualOutputs(
            req: AnnotationTrajectoryRequest,
            m33PreBellVoqsTrill50: FloatArray,
            m33Final50: FloatArray,
            sampleIdx50: IntArray,
            locks200: FloatArray,
            protectedWeights200: FloatArray,
            customSpan200: BooleanArray,
            visualAllowSpans: BooleanArray,
            keepRef200: FloatArray?,
            manRoot200: BooleanArray,
            lh200: FloatArray,
            trillSpans: List<TrillSpanInput>,
            poseBank: Map<String, DoubleArray>,
        ): DecoupledVisualOutputs {
            if (req.synthMode != "neural" || poseBank.isEmpty()) {
                return DecoupledVisualOutputs(null, null, null, applied = false)
            }
            val size = req.tractFrames19.size
            val n50 = sampleIdx50.size
            if (size <= 0 || n50 <= 0) {
                return DecoupledVisualOutputs(null, null, null, applied = false)
            }
            val indices17 = VisualTractRetargeter.TRACT17_TO_19
            val refPhys50 = req.referenceM33Phys50hz
            val useRefInpaint = req.referenceInpaint && keepRef200 != null

            // Blend untouched reference-inpaint frames onto a private 50 Hz base copy (never touches acoustic m33Final50)
            val m33Base50 = m33PreBellVoqsTrill50.copyOf()
            if (useRefInpaint && refPhys50 != null) {
                for (t in 0 until min(n50, refPhys50.size)) {
                    val wRef = keepRef200!![sampleIdx50[t]].coerceIn(0f, 1f)
                    if (wRef <= 1e-4f) continue
                    val rRow = refPhys50[t]
                    val base = t * 33
                    for (c in 0 until 17) {
                        m33Base50[base + c] = (1f - wRef) * m33Base50[base + c] + wRef * rRow[c]
                    }
                }
            }

            // Reconstruct 200 Hz 19-dim visual base (pre-bell, pre-VoQS-HY, pre-trill) from 50 Hz acoustic trajectory
            val visBase200 = Array(size) { DoubleArray(19) }
            var tCur = 0
            for (i in 0 until size) {
                while (tCur + 1 < n50 && sampleIdx50[tCur + 1] <= i) tCur++
                val t0 = tCur.coerceIn(0, n50 - 1)
                val t1 = min(n50 - 1, t0 + 1)
                val s0 = sampleIdx50[t0]
                val s1 = sampleIdx50[t1]
                val frac = if (t1 > t0 && s1 > s0 && i > s0) {
                    ((i - s0).toDouble() / (s1 - s0).toDouble()).coerceIn(0.0, 1.0)
                } else {
                    0.0
                }
                val dst = visBase200[i]
                val rawRow = req.tractFrames19[i]
                val b0 = t0 * 33
                val b1 = t1 * 33
                val lockOff = i * 27
                val protW = protectedWeights200[i].coerceIn(0f, 1f).toDouble()
                for (k in 0 until 17) {
                    val t19Col = indices17[k]
                    val interpVal = (1.0 - frac) * m33Base50[b0 + k].toDouble() + frac * m33Base50[b1 + k].toDouble()
                    val lkW = max(locks200[lockOff + k].coerceIn(0f, 1f).toDouble(), protW)
                    val combined = if (lkW > 1e-4) {
                        (1.0 - lkW) * interpVal + lkW * rawRow[t19Col].toDouble()
                    } else {
                        interpVal
                    }
                    dst[t19Col] = combined.coerceIn(
                        VisualTractRetargeter.TRACT19_JD2_MIN[t19Col],
                        VisualTractRetargeter.TRACT19_JD2_MAX[t19Col],
                    )
                }
                dst[VisualTractRetargeter.IDX_TRX] = rawRow[14].toDouble().coerceIn(
                    VisualTractRetargeter.TRACT19_JD2_MIN[14],
                    VisualTractRetargeter.TRACT19_JD2_MAX[14],
                )
                dst[VisualTractRetargeter.IDX_TRY] = rawRow[15].toDouble().coerceIn(
                    VisualTractRetargeter.TRACT19_JD2_MIN[15],
                    VisualTractRetargeter.TRACT19_JD2_MAX[15],
                )
            }
            val visOrig200 = if (useRefInpaint) Array(size) { visBase200[it].copyOf() } else null

            val freeMask19 = Array(size) { DoubleArray(19) { 1.0 } }
            val hasProtected = protectedWeights200.any { it > 1e-6f }
            val customW = if (customSpan200.any { it }) featherBooleanLocksStatic(customSpan200, size, rampFrames = 3) else null
            for (i in 0 until size) {
                val fm = freeMask19[i]
                val lockOff = i * 27
                for (k in 0 until 17) {
                    val t19Col = indices17[k]
                    fm[t19Col] *= (1.0 - locks200[lockOff + k].coerceIn(0f, 1f).toDouble())
                }
                var scale = 1.0
                if (hasProtected) scale *= (1.0 - protectedWeights200[i].coerceIn(0f, 1f).toDouble())
                if (customW != null) scale *= (1.0 - customW[i].coerceIn(0.0, 1.0))
                if (useRefInpaint) scale *= (1.0 - keepRef200!![i].coerceIn(0f, 1f).toDouble())
                if (scale < 1.0) {
                    for (d in 0 until 19) fm[d] *= scale
                }
            }

            val bellOverlays = ArrayList<VisualBellOverlay>()
            val bellRoot200 = BooleanArray(size)
            if (req.hasSegmentEdits || !req.bellModulated) {
                for (sp in req.spans) {
                    val a = sp.startFrame.coerceIn(0, size)
                    val b = sp.endFrame.coerceIn(a, size)
                    if (b <= a) continue
                    val hasBell = sp.m27Target.isNotEmpty() || sp.m27Delta.isNotEmpty() ||
                        sp.t19Target.isNotEmpty() || sp.t19Delta.isNotEmpty()
                    if (!hasBell) continue
                    bellOverlays.add(
                        VisualBellOverlay(
                            startFrame = a,
                            endFrame = b,
                            targetU = sp.targetU.toDouble(),
                            m27Target = sp.m27Target,
                            m27Delta = sp.m27Delta,
                            t19Target = sp.t19Target,
                            t19Delta = sp.t19Delta,
                        ),
                    )
                    if (14 in sp.t19Target || 15 in sp.t19Target || 14 in sp.t19Delta || 15 in sp.t19Delta) {
                        for (k in a until b) bellRoot200[k] = true
                    }
                }
            }

            val voqsHy50 = req.voqsHyDelta50hz
            val voqsHy200: DoubleArray? = if (voqsHy50 != null && voqsHy50.any { abs(it) > 1e-4f }) {
                val lenV = min(n50, voqsHy50.size)
                var cur = 0
                DoubleArray(size) { i ->
                    if (req.pressurePa[i] <= 0f) {
                        0.0
                    } else {
                        while (cur + 1 < lenV && sampleIdx50[cur + 1] <= i) cur++
                        val t0 = cur.coerceIn(0, lenV - 1)
                        val t1 = min(lenV - 1, t0 + 1)
                        val s0 = sampleIdx50[t0]
                        val s1 = sampleIdx50[t1]
                        val frac = if (t1 > t0 && s1 > s0 && i > s0) {
                            ((i - s0).toDouble() / (s1 - s0).toDouble()).coerceIn(0.0, 1.0)
                        } else {
                            0.0
                        }
                        (1.0 - frac) * voqsHy50[t0].toDouble() + frac * voqsHy50[t1].toDouble()
                    }
                }
            } else {
                null
            }

            val retargeted = VisualTractRetargeter.retargetVisualTract200Hz(
                baseTract19_200 = visBase200,
                spans = req.spans,
                poseBank = poseBank,
                freeMask19_200 = freeMask19,
                allowSpanFlags = visualAllowSpans,
                bellOverlays = bellOverlays.ifEmpty { null },
                voqsHyDelta200 = voqsHy200,
                trillSpans = trillSpans.ifEmpty { null },
                stepHz = req.stepHz,
            )
            val vis200 = retargeted.visualTract19_200hz
            if (useRefInpaint && visOrig200 != null) {
                for (i in 0 until size) {
                    val wRef = keepRef200!![i].coerceIn(0f, 1f).toDouble()
                    if (wRef <= 1e-6) continue
                    val dst = vis200[i]
                    val orig = visOrig200[i]
                    for (d in 0 until 19) {
                        val refVal = if (d == VisualTractRetargeter.IDX_HY && voqsHy200 != null) {
                            (orig[d] + voqsHy200[i]).coerceIn(
                                VisualTractRetargeter.TRACT19_JD2_MIN[d],
                                VisualTractRetargeter.TRACT19_JD2_MAX[d],
                            )
                        } else {
                            orig[d]
                        }
                        dst[d] = dst[d] * (1.0 - wRef) + refVal * wRef
                    }
                }
            }

            val visT19_50 = VisualTractRetargeter.downsampleVisualTract200To50(vis200, sampleIdx50)
            val visLh50 = FloatArray(n50) { t ->
                val lhIn = lh200[sampleIdx50[t]].coerceIn(-1f, 1f)
                if (abs(lhIn) > 1e-3f) lhIn else m33Final50[t * 33 + 19]
            }
            val visMr50 = BooleanArray(n50) { t ->
                val s = sampleIdx50[t]
                manRoot200[s] || bellRoot200[s]
            }
            if (useRefInpaint && refPhys50 != null) {
                for (t in 0 until min(n50, refPhys50.size)) {
                    if (keepRef200!![sampleIdx50[t]] >= 1.0f - 1e-6f) {
                        visT19_50[t][14] = refPhys50[t][17].toDouble()
                            .coerceIn(VisualTractRetargeter.TRACT19_JD2_MIN[14], VisualTractRetargeter.TRACT19_JD2_MAX[14])
                            .toFloat()
                        visT19_50[t][15] = refPhys50[t][18].toDouble()
                            .coerceIn(VisualTractRetargeter.TRACT19_JD2_MIN[15], VisualTractRetargeter.TRACT19_JD2_MAX[15])
                            .toFloat()
                        visMr50[t] = true
                    }
                }
            }
            return DecoupledVisualOutputs(
                visualTract19_50hz = visT19_50,
                visualLarynxHeight50hz = visLh50,
                visualManualRoot50hz = visMr50,
                applied = retargeted.applied,
            )
        }

        /**
         * Acoustic-aware <=10s control-track chunk planner aligned 1:1 with upstream
         * `engine/chunked_synthesis.py::plan_control_chunks`.
         *
         * Priority cascade:
         *  1a. Explicit `sil` spans (`silence_span`)
         *  1b. Subglottal pressure silence valleys `PR <= 1.5 Pa` >= 80 ms (`pressure_silence`)
         *  2. Stop `closure` spans in `[winLo, winHi]`, falling back to `[wideLo, winLo)` (`stop_closure`)
         *  3. Phone/syllable boundaries in `[winLo, winHi]`, falling back to `[wideLo, winLo)` (`phone_boundary`)
         *  4. Lowest combined tract-velocity + pressure frame in `[winLo, winHi]` (`low_velocity`)
         */
        fun planControlChunks(
            track50: ArticulatoryTrack50Hz,
            spans: List<AnnotationSpanInput> = emptyList(),
            stepHz: Int = 200,
            maxFrames: Int = DEFAULT_MAX_CHUNK_FRAMES,
            hardMaxFrames: Int = DEFAULT_HARD_MAX_FRAMES,
            minFrames: Int = DEFAULT_MIN_CHUNK_FRAMES,
            firstChunkMaxFrames: Int? = null,
            splitOnPauses: Boolean = true,
        ): List<ControlChunkSpec> {
            val nFrames = track50.frames
            if (nFrames <= 0) return emptyList()

            val firstLimit = if (firstChunkMaxFrames != null && firstChunkMaxFrames > 0) {
                min(maxFrames, firstChunkMaxFrames)
            } else {
                maxFrames
            }
            if (nFrames <= minFrames || (!splitOnPauses && nFrames <= firstLimit)) {
                return listOf(ControlChunkSpec(0, 0, nFrames, leftIsSilence = true, rightIsSilence = true, cutReason = "whole"))
            }

            val m33 = track50.m33PhysFlat
            val prPa = DoubleArray(nFrames) { t -> m33[t * 33 + 20].toDouble() }
            val tractVel = DoubleArray(nFrames)
            if (nFrames > 1) {
                for (t in 1 until nFrames) {
                    var sumDiff = 0.0
                    val curOff = t * 33
                    val prevOff = (t - 1) * 33
                    for (d in 0 until 17) {
                        sumDiff += abs(m33[curOff + d].toDouble() - m33[prevOff + d].toDouble())
                    }
                    tractVel[t] = sumDiff / 17.0
                }
                tractVel[0] = tractVel[1]
            }
            val energyScore = DoubleArray(nFrames) { t ->
                val normPr = (prPa[t] / 800.0).coerceIn(0.0, 1.5)
                tractVel[t] + 0.35 * normPr
            }

            // Extract 50 Hz silence spans, stop closures, and phone boundaries
            val silSpans = ArrayList<Pair<Int, Int>>()
            val closureSpans = ArrayList<Pair<Int, Int>>()
            val boundarySet = HashSet<Int>()
            val scale = 50.0 / max(1, stepHz).toDouble()
            for (sp in spans) {
                if (sp.endFrame <= sp.startFrame) continue
                val a = round(sp.startFrame * scale).toInt().coerceIn(0, nFrames)
                val b = round(sp.endFrame * scale).toInt().coerceIn(a, nFrames)
                if (b <= a) continue
                val ph = sp.phase
                val ipaLow = sp.ipa.trim().lowercase()
                if (ph == "silence" || ipaLow in setOf("sil", "sp", "pau", "")) {
                    silSpans.add(a to b)
                } else if (ph == "closure") {
                    closureSpans.add(a to b)
                }
                boundarySet.add(a)
                boundarySet.add(b)
            }
            val boundaries = boundarySet.sorted()

            // Find pressure silence runs (PR <= 1.5 Pa for >= 4 frames / 80 ms)
            val prSilRuns = ArrayList<Pair<Int, Int>>()
            var runStart = -1
            for (t in 0..nFrames) {
                val isSil = t < nFrames && prPa[t] <= SILENCE_PR_PA_THRESHOLD
                if (isSil) {
                    if (runStart < 0) runStart = t
                } else if (runStart >= 0) {
                    if (t - runStart >= MIN_SILENCE_RUN_FRAMES) {
                        prSilRuns.add(runStart to t)
                    }
                    runStart = -1
                }
            }

            val chunks = ArrayList<ControlChunkSpec>()
            var pos = 0
            var prevIsSil = true

            while (pos < nFrames) {
                val rem = nFrames - pos
                val isFirst = chunks.isEmpty()
                val targetMax = if (isFirst) firstLimit else maxFrames
                val targetHard = if (isFirst && firstChunkMaxFrames != null && firstChunkMaxFrames > 0) {
                    min(hardMaxFrames, firstLimit + 50)
                } else {
                    hardMaxFrames
                }
                val targetMin = min(minFrames, max(50, targetMax / 2))

                if (rem <= targetMax) {
                    if (!splitOnPauses || rem < targetMin + MIN_TAIL_FRAMES) {
                        chunks.add(
                            ControlChunkSpec(
                                index = chunks.size,
                                startFrame = pos,
                                endFrame = nFrames,
                                leftIsSilence = prevIsSil,
                                rightIsSilence = true,
                                cutReason = if (chunks.isEmpty()) "whole" else "tail",
                            ),
                        )
                        break
                    }
                    val winLo = pos + targetMin
                    val winHi = nFrames - MIN_TAIL_FRAMES
                    var pauseCut: Pair<Int, String>? = null
                    var bestLen = 0
                    for ((a, b) in silSpans) {
                        val mid = (a + b) / 2
                        val len = b - a
                        if (mid in winLo..winHi && len >= MIN_SILENCE_RUN_FRAMES && len > bestLen) {
                            bestLen = len
                            pauseCut = mid to "silence_span"
                        }
                    }
                    if (pauseCut == null) {
                        for ((a, b) in prSilRuns) {
                            val mid = (a + b) / 2
                            val len = b - a
                            if (mid in winLo..winHi && len > bestLen) {
                                bestLen = len
                                pauseCut = mid to "pressure_silence"
                            }
                        }
                    }
                    if (pauseCut == null) {
                        chunks.add(
                            ControlChunkSpec(
                                index = chunks.size,
                                startFrame = pos,
                                endFrame = nFrames,
                                leftIsSilence = prevIsSil,
                                rightIsSilence = true,
                                cutReason = if (chunks.isEmpty()) "whole" else "tail",
                            ),
                        )
                        break
                    }
                    val (cut, reason) = pauseCut
                    chunks.add(ControlChunkSpec(chunks.size, pos, cut, prevIsSil, rightIsSilence = true, cutReason = reason))
                    pos = cut
                    prevIsSil = true
                    continue
                }

                var winLo = pos + max(targetMin, (targetMax * 0.60).toInt())
                var winHi = min(nFrames - MIN_TAIL_FRAMES, pos + targetMax)
                if (winHi <= winLo) {
                    winLo = pos + max(MIN_TAIL_FRAMES, targetMax / 2)
                    winHi = min(nFrames - MIN_TAIL_FRAMES, pos + targetMax)
                }
                if (winHi <= pos + MIN_TAIL_FRAMES) {
                    chunks.add(ControlChunkSpec(chunks.size, pos, nFrames, prevIsSil, rightIsSilence = true, cutReason = "tail"))
                    break
                }

                val pref = pos + (targetMax * 0.85).toInt()
                val wideLo = pos + targetMin
                var chosenCut: Int? = null
                var chosenSil = false
                var chosenReason = "hard_limit"

                // Priority 1a: explicit sil span inside [wideLo, winHi]
                var bestSilScore = Double.NEGATIVE_INFINITY
                for ((a, b) in silSpans) {
                    val mid = (a + b) / 2
                    val len = b - a
                    if (mid in wideLo..winHi && len >= 2) {
                        val score = len * 4.0 - abs(mid - pref) * 0.15
                        if (score > bestSilScore) {
                            bestSilScore = score
                            chosenCut = mid
                            chosenSil = true
                            chosenReason = "silence_span"
                        }
                    }
                }

                // Priority 1b: PR <= 1.5 Pa silence run inside [wideLo, winHi]
                if (chosenCut == null) {
                    var bestPrScore = Double.NEGATIVE_INFINITY
                    for ((a, b) in prSilRuns) {
                        val mid = (a + b) / 2
                        val len = b - a
                        if (mid in wideLo..winHi) {
                            val score = len * 4.0 - abs(mid - pref) * 0.15
                            if (score > bestPrScore) {
                                bestPrScore = score
                                chosenCut = mid
                                chosenSil = true
                                chosenReason = "pressure_silence"
                            }
                        }
                    }
                }

                // Absorb remaining if <= targetHard and no clean silence exists
                if (chosenCut == null && rem <= targetHard) {
                    chunks.add(ControlChunkSpec(chunks.size, pos, nFrames, prevIsSil, rightIsSilence = true, cutReason = "tail"))
                    break
                }

                // Priority 2: stop closure in [winLo, winHi], falling back to [wideLo, winLo)
                if (chosenCut == null) {
                    var bestCost = Double.POSITIVE_INFINITY
                    for ((a, b) in closureSpans) {
                        val mid = (a + b) / 2
                        if (mid in winLo..winHi) {
                            val cost = energyScore[mid] + abs(mid - pref) * 0.001
                            if (cost < bestCost) {
                                bestCost = cost
                                chosenCut = mid
                            }
                        }
                    }
                    if (chosenCut != null) {
                        chosenSil = prPa[chosenCut] <= SILENCE_PR_PA_THRESHOLD
                        chosenReason = "stop_closure"
                    } else {
                        var bestWideCost = Double.POSITIVE_INFINITY
                        for ((a, b) in closureSpans) {
                            val mid = (a + b) / 2
                            if (mid in wideLo until winLo) {
                                val cost = energyScore[mid] + (winLo - mid) * 0.002
                                if (cost < bestWideCost) {
                                    bestWideCost = cost
                                    chosenCut = mid
                                }
                            }
                        }
                        if (chosenCut != null) {
                            chosenSil = prPa[chosenCut] <= SILENCE_PR_PA_THRESHOLD
                            chosenReason = "stop_closure"
                        }
                    }
                }

                // Priority 3: phone/syllable boundary in [winLo, winHi], falling back to [wideLo, winLo)
                if (chosenCut == null) {
                    var bestCost = Double.POSITIVE_INFINITY
                    for (c in boundaries) {
                        if (c in winLo..winHi) {
                            val cost = energyScore[c] + abs(c - pref) * 0.001
                            if (cost < bestCost) {
                                bestCost = cost
                                chosenCut = c
                            }
                        }
                    }
                    if (chosenCut != null) {
                        chosenSil = prPa[chosenCut] <= SILENCE_PR_PA_THRESHOLD
                        chosenReason = "phone_boundary"
                    } else {
                        var bestWideCost = Double.POSITIVE_INFINITY
                        for (c in boundaries) {
                            if (c in wideLo until winLo) {
                                val cost = energyScore[c] + (winLo - c) * 0.002
                                if (cost < bestWideCost) {
                                    bestWideCost = cost
                                    chosenCut = c
                                }
                            }
                        }
                        if (chosenCut != null) {
                            chosenSil = prPa[chosenCut] <= SILENCE_PR_PA_THRESHOLD
                            chosenReason = "phone_boundary"
                        }
                    }
                }

                // Priority 4: lowest tract velocity + pressure frame in [winLo, winHi]
                if (chosenCut == null) {
                    var bestIdx = winLo
                    var bestScore = energyScore[winLo]
                    for (c in (winLo + 1)..winHi) {
                        if (energyScore[c] < bestScore) {
                            bestScore = energyScore[c]
                            bestIdx = c
                        }
                    }
                    chosenCut = bestIdx
                    chosenSil = prPa[chosenCut] <= SILENCE_PR_PA_THRESHOLD
                    chosenReason = "low_velocity"
                }

                chunks.add(ControlChunkSpec(chunks.size, pos, chosenCut, prevIsSil, chosenSil, chosenReason))
                pos = chosenCut
                prevIsSil = chosenSil
            }

            return chunks
        }

        const val LANG_ZH = 1
        const val LANG_EN = 2
        const val LANG_IPA = 3
        const val LANG_JA = 4
        const val LANG_KO = 5
        const val LANG_AR = 6
        const val LANG_FA = 7

        const val TONE_NONE = 0
        const val TONE_ZH_1 = 1
        const val TONE_ZH_2 = 2
        const val TONE_ZH_3 = 3
        const val TONE_ZH_4 = 4
        const val TONE_ZH_5 = 5
        const val TONE_JA_FALL = 12

        const val PUNCT_NONE = 0
        const val PUNCT_COMMA = 1
        const val PUNCT_PERIOD = 2
        const val PUNCT_QUESTION = 3
        const val PUNCT_EXCLAIM = 4

        val ZH_DIPHTHONG_MERGE: Map<Pair<String, String>, String> = mapOf(
            ("a" to "ɪ") to "aɪ",
            ("ɑ" to "ɪ") to "aɪ",
            ("a" to "ʊ") to "aʊ",
            ("ɑ" to "ʊ") to "aʊ",
            ("e" to "ɪ") to "eɪ",
            ("ɛ" to "ɪ") to "eɪ",
            ("o" to "ʊ") to "oʊ",
            ("ə" to "ʊ") to "oʊ",
            ("ɤ" to "ʊ") to "oʊ",
        )

        /** Applies 50 Hz VoQS source14, larynx HY delta, and shimmer/flutter floors onto an M33 trajectory. */
        fun applyVoqsOverlays50hz(
            n50: Int,
            m33Out: FloatArray,
            vOut: FloatArray,
            voqsSource14_50hz: Array<FloatArray?>?,
            voqsHyDelta50hz: FloatArray?,
            zeroSil50: BooleanArray?,
            shimmer: Float,
            flutter: Float,
        ) {
            if (voqsSource14_50hz != null) {
                for (t in 0 until min(n50, voqsSource14_50hz.size)) {
                    val s14 = voqsSource14_50hz[t] ?: continue
                    if (s14.size < 14) continue
                    for (c in 0 until 13) m33Out[t * 33 + 20 + c] = s14[c]
                    m33Out[t * 33 + 19] = s14[13]
                    val prS = s14[0]
                    val raS = s14[5]
                    vOut[t] = when {
                        prS <= 30f || raS <= 0f -> 0f
                        raS < 0.08f -> raS / 0.08f
                        else -> 1f
                    }
                }
            }
            if (voqsHyDelta50hz != null) {
                for (t in 0 until min(n50, voqsHyDelta50hz.size)) {
                    val dHy = voqsHyDelta50hz[t]
                    val active = (zeroSil50 == null || !zeroSil50[t]) && m33Out[t * 33 + 20] > 0f
                    if (active && abs(dHy) > 1e-4f) {
                        m33Out[t * 33 + 1] = (m33Out[t * 33 + 1] + dHy).coerceIn(M33Contract.M33_MIN[1], M33Contract.M33_MAX[1])
                    }
                }
            }
            for (t in 0 until n50) {
                val base = t * 33
                if (m33Out[base + 20] > 0f) {
                    if (flutter > 0f) m33Out[base + 26] = max(m33Out[base + 26], flutter)
                    if (shimmer > 0f) m33Out[base + 32] = max(m33Out[base + 32], shimmer)
                }
            }
        }

        internal fun raisedCosineBell200(length: Int, targetU: Float): FloatArray {
            if (length <= 0) return FloatArray(0)
            if (length == 1) return floatArrayOf(1f)
            if (length == 2) {
                val u0 = targetU.coerceIn(0f, 1f).toDouble()
                val w0 = 1.0 - 0.5 * u0
                val w1 = 0.5 + 0.5 * u0
                val mx = max(w0, w1).coerceAtLeast(1e-8)
                return floatArrayOf((w0 / mx).toFloat(), (w1 / mx).toFloat())
            }
            val eps = 0.5 / (length - 1).toDouble()
            val u0 = targetU.toDouble().coerceIn(eps, 1.0 - eps)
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
                targetU <= 1e-6f -> w[0] = 1.0
                targetU >= 1f - 1e-6f -> w[length - 1] = 1.0
                else -> {
                    val peakIdx = round(u0 * (length - 1)).toInt().coerceIn(1, length - 2)
                    val peakVal = w[peakIdx]
                    if (peakVal > 1e-8) {
                        for (i in w.indices) w[i] = min(1.0, w[i] / peakVal)
                    }
                    w[peakIdx] = 1.0
                }
            }
            return FloatArray(length) { i -> w[i].toFloat() }
        }

        internal fun applyBellOverlaysTo50Hz(
            m33Out: FloatArray,
            f0Out: FloatArray,
            spans: List<AnnotationSpanInput>,
            nIn: Int,
            sampleIdx50: IntArray,
        ) {
            val n50 = sampleIdx50.size
            if (n50 <= 0 || nIn <= 0) return
            val tol = 1e-3f
            for (span in spans) {
                val a = span.startFrame.coerceIn(0, nIn)
                val b = span.endFrame.coerceIn(a, nIn)
                if (b <= a) continue
                val hasBell = span.m27Target.isNotEmpty() || span.m27Delta.isNotEmpty() ||
                    span.t19Target.isNotEmpty() || span.t19Delta.isNotEmpty()
                if (!hasBell) continue
                val bell = raisedCosineBell200(b - a, span.targetU)
                var peakRel = 0
                for (k in 1 until bell.size) if (bell[k] > bell[peakRel]) peakRel = k
                val peakAbs = a + peakRel
                val peakT50 = (0 until n50).minByOrNull { abs(sampleIdx50[it] - peakAbs) } ?: 0

                val peakM33 = FloatArray(33) { j -> m33Out[peakT50 * 33 + j] }
                val (deltaM33, deltaF0) = ProsodyLogicHelpers.computeBellDeltaM33AndF0(
                    m33AtPeak = peakM33,
                    f0AtPeak = f0Out[peakT50],
                    m27Target = span.m27Target,
                    m27Delta = span.m27Delta,
                    t19Target = span.t19Target,
                    t19Delta = span.t19Delta,
                )
                for (j in 0 until 33) {
                    if (deltaM33[j] == 0f) continue
                    val peakVal = peakM33[j] + deltaM33[j]
                    val lo = M33Contract.M33_MIN[j]
                    val hi = M33Contract.M33_MAX[j]
                    require(peakVal >= lo - tol && peakVal <= hi + tol) {
                        "微调峰值帧 M33[$j] ($peakVal) 超出合法范围 [$lo, $hi]"
                    }
                }
                if (deltaF0 != 0f) {
                    val peakF0 = f0Out[peakT50] + deltaF0
                    val loF0 = M33Contract.F0_WIDE_MIN_HZ.toFloat()
                    val hiF0 = M33Contract.F0_SYNTH_MAX_HZ.toFloat()
                    require(peakF0 >= loF0 - tol && peakF0 <= hiF0 + tol) {
                        "微调峰值帧 F0 ($peakF0 Hz) 超出合法范围 [$loF0, $hiF0]"
                    }
                }
                for (t in 0 until n50) {
                    val s = sampleIdx50[t]
                    if (s < a || s >= b) continue
                    val bw = bell[s - a]
                    for (j in 0 until 33) {
                        m33Out[t * 33 + j] = (m33Out[t * 33 + j] + bw * deltaM33[j])
                            .coerceIn(M33Contract.M33_MIN[j], M33Contract.M33_MAX[j])
                    }
                    if (deltaF0 != 0f) {
                        f0Out[t] = (f0Out[t] + bw * deltaF0).coerceIn(20f, M33Contract.F0_SYNTH_MAX_HZ.toFloat())
                    }
                }
            }
        }

        internal fun collectFramesInRange(frameTimes: DoubleArray, startSec: Double, endSec: Double): List<Int> {
            val out = ArrayList<Int>()
            for (i in frameTimes.indices) {
                if (frameTimes[i] >= startSec && frameTimes[i] < endSec) out.add(i)
            }
            return out
        }

        /**
         * True for post-vocalic/coda glottal stop `ʔ` without an audible release phase.
         * Excludes syllable-initial hard-attack `ʔ` (preceded by start or silence), standalone `[ʔ]`,
         * and released intervocalic `ʔ` (followed by a `ʔ` release/aspiration span, or `normal` before
         * a non-silence phone). Matches upstream `engine/onnx_inference.py::is_unreleased_coda_glottal_stop`.
         */
        internal fun isUnreleasedCodaGlottalStop(
            spans: List<AnnotationSpanInput>,
            idxS: Int,
        ): Boolean {
            if (idxS <= 0 || idxS >= spans.size) return false
            val sp = spans[idxS]
            if (sp.phase == "silence" || sp.ipa == "sil") return false
            if (sp.phase !in setOf("closure", "hold", "normal")) return false
            val prev = spans[idxS - 1]
            if (prev.phase == "silence" || prev.ipa == "sil") return false
            val (base, _) = IpaPhonetics32.validateIpaDiacriticsBase(sp.ipa)
            if (base != "ʔ") return false
            if (IpaPhonetics32.nfd(sp.ipa).contains('\u031a')) return true
            val nxtIdx = idxS + 1
            if (sp.phase == "closure" || sp.phase == "hold") {
                if (nxtIdx < spans.size) {
                    val nxt = spans[nxtIdx]
                    if (nxt.phase != "silence" && nxt.ipa != "sil" &&
                        nxt.phase in setOf("release", "aspiration", "nasal_release", "lateral_release")
                    ) {
                        val (nxtBase, _) = IpaPhonetics32.validateIpaDiacriticsBase(nxt.ipa)
                        if (nxtBase == "ʔ") return false
                    }
                }
                return true
            }
            // `normal` role (e.g. TextGrid or multi-syllable token without stop subphases):
            // treat pre-pause, utterance-final, and pre-consonantal post-vocalic `ʔ` (`Vʔ#`, `VʔC`)
            // as unreleased coda, while keeping intervocalic `normal` `VʔV` released.
            if (nxtIdx >= spans.size || spans[nxtIdx].phase == "silence" || spans[nxtIdx].ipa == "sil") return true
            val (nxtBase, _) = IpaPhonetics32.validateIpaDiacriticsBase(spans[nxtIdx].ipa)
            val nxtInfo = IpaPhonetics32.classifyIpaForDiacritics(nxtBase)
            return nxtInfo.kind != "vowel"
        }

        internal fun computeCodaGlottalMask50hz(
            spans: List<AnnotationSpanInput>,
            frameT50: DoubleArray,
            n50: Int,
            unvClean50: BooleanArray? = null,
        ): BooleanArray {
            val mask = BooleanArray(n50)
            if (n50 <= 0) return mask
            for (idxS in spans.indices) {
                if (!isUnreleasedCodaGlottalStop(spans, idxS)) continue
                val sp = spans[idxS]
                val sSec = sp.startSample.toDouble() / 48_000.0
                val eSec = sp.endSample.toDouble() / 48_000.0
                val hits = collectFramesInRange(frameT50, sSec, eSec)
                if (hits.isNotEmpty()) {
                    for (t in hits) mask[t] = true
                } else {
                    val nearest = round(0.5 * (sSec + eSec) * 50.0 - 0.5).toInt().coerceIn(0, n50 - 1)
                    if (unvClean50 == null || unvClean50[nearest]) {
                        mask[nearest] = true
                    }
                }
            }
            return mask
        }

        /**
         * Smooth aerodynamic pause-edge tapering (matches upstream `engine/keyframe_lite.py:2220-2346`),
         * including smooth ~70% trailing decay on pre-pausal `aspiration` spans so coda aspirated stops
         * never suffer a brick-wall noise chop.
         */
        internal fun applyPauseEdgeTapering(
            m33Final50: FloatArray,
            pr200Out: FloatArray,
            voicedFinal50: FloatArray,
            zeroSil50: BooleanArray,
            zeroPr200: BooleanArray,
            spans: List<AnnotationSpanInput>,
            sampleIdx50: IntArray,
            locks200: FloatArray,
            keepRef200: FloatArray?,
            useRefInpaint: Boolean,
        ) {
            val size = pr200Out.size
            val n50 = sampleIdx50.size
            if (size <= 0 || n50 <= 0 || spans.isEmpty()) return
            val stopPhases = setOf("closure", "release", "nasal_release", "lateral_release")

            data class NonSilBound(val a: Int, val b: Int, val phase: String, val ipa: String, val voiced: Boolean)

            val nonSilBounds = ArrayList<NonSilBound>()
            for (sp in spans) {
                val sa = sp.startFrame.coerceIn(0, size)
                val sb = sp.endFrame.coerceIn(sa, size)
                if (sp.phase == "silence" || sp.ipa == "sil" || sb <= sa) continue
                val v = sp.voiced ?: IpaPhonetics32.isIpaVoiced(IpaPhonetics32.canonicalizeIpaLookup(sp.ipa))
                nonSilBounds.add(NonSilBound(sa, sb, sp.phase, sp.ipa, v))
            }
            if (nonSilBounds.isEmpty()) return

            fun findPrevSpan(silA: Int): NonSilBound? {
                var best: NonSilBound? = null
                for (item in nonSilBounds) {
                    if (item.b <= silA) {
                        best = item
                    } else if (silA in (item.a + 1) until item.b) {
                        return item
                    }
                }
                return best
            }

            fun findNextSpan(silB: Int): NonSilBound? {
                for (item in nonSilBounds) {
                    if (item.a >= silB) return item
                }
                return null
            }

            fun hasRefInRange(lo: Int, hi: Int): Boolean {
                if (!useRefInpaint || keepRef200 == null) return false
                for (k in lo.coerceAtLeast(0) until hi.coerceAtMost(size)) {
                    if (keepRef200[k] > 1e-3f) return true
                }
                return false
            }

            fun hasPrLockInRange(lo: Int, hi: Int): Boolean {
                for (k in lo.coerceAtLeast(0) until hi.coerceAtMost(size)) {
                    if (locks200[k * 27 + 18] > 0.5f) return true
                }
                return false
            }

            val silRuns = ArrayList<Pair<Int, Int>>()
            var curIdx = 0
            while (curIdx < size) {
                if (zeroPr200[curIdx]) {
                    var endIdx = curIdx + 1
                    while (endIdx < size && zeroPr200[endIdx]) endIdx++
                    silRuns.add(curIdx to endIdx)
                    curIdx = endIdx
                } else {
                    curIdx++
                }
            }

            for ((silA, silB) in silRuns) {
                val isShortInternal = (silA > 0) && (silB < size) && ((silB - silA) <= 29)
                if (silA > 0) {
                    val prevSp = findPrevSpan(silA)
                    if (prevSp != null &&
                        prevSp.phase !in stopPhases &&
                        !prevSp.ipa.contains('\u031a') &&
                        !hasPrLockInRange(silA - 8, silA) &&
                        !hasRefInRange(silA - 8, silA) &&
                        prevSp.b > prevSp.a
                    ) {
                        val prePr200 = pr200Out[silA - 1]
                        val preT50 = (0 until n50).lastOrNull { sampleIdx50[it] < silA }
                        val prePr50 = if (preT50 != null) m33Final50[preT50 * 33 + 20] else prePr200
                        if (prevSp.phase == "aspiration") {
                            val aspLen = max(1, silA - prevSp.a)
                            val fadeOut = min(aspLen, min(14, max(3, round(aspLen * 0.70).toInt())))
                            if (fadeOut >= 2 && silA - fadeOut >= 0 && (prePr200 > 3f || prePr50 > 3f)) {
                                val endFrac = 0.06
                                val fStart = silA - fadeOut
                                val curve = FloatArray(fadeOut) { k ->
                                    val u = k.toDouble() / (fadeOut - 1).toDouble()
                                    (1.0 - (1.0 - endFrac) * (0.5 * (1.0 - cos(PI * u)))).toFloat()
                                }
                                for (k in 0 until fadeOut) pr200Out[fStart + k] *= curve[k]
                                for (t in 0 until n50) {
                                    val s = sampleIdx50[t]
                                    if (s in fStart until silA && !zeroSil50[t]) {
                                        m33Final50[t * 33 + 20] *= curve[s - fStart]
                                    }
                                }
                                if ((silB - silA) >= 6 && !hasPrLockInRange(silA, silA + 2)) {
                                    val tailN = 2
                                    val tailCurve = FloatArray(tailN) { k ->
                                        val uTail = (k + 1).toDouble() / (tailN + 1).toDouble()
                                        (endFrac * 0.5 * (1.0 + cos(PI * uTail))).toFloat()
                                    }
                                    for (k in 0 until tailN) {
                                        pr200Out[silA + k] = prePr200 * tailCurve[k]
                                        zeroPr200[silA + k] = false
                                    }
                                    for (t in 0 until n50) {
                                        val s = sampleIdx50[t]
                                        if (s in silA until (silA + tailN)) {
                                            m33Final50[t * 33 + 20] = prePr50 * tailCurve[s - silA]
                                            zeroSil50[t] = false
                                        }
                                    }
                                }
                            }
                        } else {
                            val fadeOut = min(8, max(2, (silA - prevSp.a) / 2))
                            if (fadeOut >= 2 && silA - fadeOut >= 0 && (prePr200 > 5f || prePr50 > 5f)) {
                                val endFrac = if (isShortInternal) 0.26 else 0.18
                                val fStart = silA - fadeOut
                                val curve = FloatArray(fadeOut) { k ->
                                    val u = k.toDouble() / (fadeOut - 1).toDouble()
                                    (1.0 - (1.0 - endFrac) * (0.5 * (1.0 - cos(PI * u)))).toFloat()
                                }
                                for (k in 0 until fadeOut) pr200Out[fStart + k] *= curve[k]
                                for (t in 0 until n50) {
                                    val s = sampleIdx50[t]
                                    if (s in fStart until silA && !zeroSil50[t]) {
                                        m33Final50[t * 33 + 20] *= curve[s - fStart]
                                    }
                                }
                                if (isShortInternal && (silB - silA) >= 8 && !hasPrLockInRange(silA, silA + 4)) {
                                    val tailN = 4
                                    val tailCurve = FloatArray(tailN) { k ->
                                        val uTail = (k + 1).toDouble() / (tailN + 1).toDouble()
                                        (endFrac * 0.5 * (1.0 + cos(PI * uTail))).toFloat()
                                    }
                                    for (k in 0 until tailN) {
                                        pr200Out[silA + k] = prePr200 * tailCurve[k]
                                        zeroPr200[silA + k] = false
                                    }
                                    for (t in 0 until n50) {
                                        val s = sampleIdx50[t]
                                        if (s in silA until (silA + tailN)) {
                                            m33Final50[t * 33 + 20] = prePr50 * tailCurve[s - silA]
                                            zeroSil50[t] = false
                                            if (prevSp.voiced) {
                                                voicedFinal50[t] = 0.28f
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (silA > 0 && silB < size) {
                    val nextSp = findNextSpan(silB)
                    if (nextSp != null &&
                        nextSp.phase !in stopPhases &&
                        nextSp.voiced &&
                        !hasPrLockInRange(silB, silB + 5) &&
                        !hasRefInRange(silB, silB + 5) &&
                        nextSp.b > nextSp.a
                    ) {
                        val fadeIn = min(5, max(2, (nextSp.b - silB) / 2))
                        if (fadeIn >= 2 && silB + fadeIn <= size) {
                            val curveIn = FloatArray(fadeIn) { k ->
                                val u = k.toDouble() / (fadeIn - 1).toDouble()
                                (0.28 + 0.72 * (0.5 * (1.0 - cos(PI * u)))).toFloat()
                            }
                            for (k in 0 until fadeIn) pr200Out[silB + k] *= curveIn[k]
                            for (t in 0 until n50) {
                                val s = sampleIdx50[t]
                                if (s in silB until (silB + fadeIn) && !zeroSil50[t]) {
                                    m33Final50[t * 33 + 20] *= curveIn[s - silB]
                                }
                            }
                        }
                    }
                }
            }
        }

        internal fun applyUnreleasedZeroPressureAndRa200hz(
            pr200: FloatArray,
            ra200: FloatArray,
            spans: List<AnnotationSpanInput>,
            xb200: FloatArray? = null,
            xt200: FloatArray? = null,
            ca200: FloatArray? = null,
        ): BooleanArray {
            val n = pr200.size
            val modified = BooleanArray(n)
            if (n < 2) return modified
            val prBefore = pr200.copyOf()
            val raBefore = ra200.copyOf()
            for (idxS in spans.indices) {
                val sp = spans[idxS]
                val isCodaGlottal = isUnreleasedCodaGlottalStop(spans, idxS)
                if (!isCodaGlottal) {
                    if (sp.phase !in setOf("closure", "hold", "normal")) continue
                    val canon = IpaPhonetics32.canonicalizeAffricateIpa(sp.ipa)
                    val nfd = IpaPhonetics32.nfd(canon)
                    if (!nfd.contains('\u031a')) continue
                    if ('\u031a' in IpaPhonetics32.computeIgnoredDiacritics(nfd)) continue
                    val base = IpaPhonetics32.stripIpaDiacritics(nfd)
                    if (base in setOf("m", "ɱ", "n", "ɳ", "ɲ", "ŋ", "ɴ")) continue
                }
                val i0 = sp.startFrame.coerceIn(0, n)
                val i1 = max(i0 + 1, sp.endFrame).coerceIn(i0, n)
                if (isCodaGlottal) {
                    // Glottal stop coda has no oral seal: airflow stops at the glottis on entry (`i0`)
                    // with vocal folds staying adducted rather than abducting wide like oral voiceless stops.
                    for (k in i0 until i1) {
                        pr200[k] = 0f
                        ra200[k] = min(ra200[k], -0.04f)
                        if (xb200 != null && k < xb200.size) xb200[k] = min(xb200[k], 0.045f)
                        if (xt200 != null && k < xt200.size) xt200[k] = min(xt200[k], 0.045f)
                        if (ca200 != null && k < ca200.size) ca200[k] = min(ca200[k], 0.015f)
                    }
                } else {
                    val segLen = i1 - i0
                    val nDecay = max(4, round(segLen * 0.55).toInt())
                    val d0 = max(i0, i1 - nDecay)
                    val dSpan = i1 - d0
                    for (k in d0 until i1) {
                        val u = if (dSpan > 1) (k - d0).toDouble() / (dSpan - 1).toDouble() else 1.0
                        pr200[k] *= (0.5 * (1.0 + cos(PI * u))).toFloat()
                    }
                    val nRaDecay = max(3, round(segLen * 0.40).toInt())
                    val ra0 = max(i0, i1 - nRaDecay)
                    val raSpan = i1 - ra0
                    for (k in ra0 until i1) {
                        val uRa = if (raSpan > 1) (k - ra0).toDouble() / (raSpan - 1).toDouble() else 1.0
                        ra200[k] *= (0.5 * (1.0 + cos(PI * uRa))).toFloat()
                    }
                }
                val nxt = spans.getOrNull(idxS + 1)
                val nxtIsSil = nxt == null || nxt.phase == "silence" || nxt.ipa == "sil"
                if (nxtIsSil && i1 < n) {
                    if (nxt != null) {
                        val silEnd = nxt.endFrame.coerceIn(i1, n)
                        val hasMoreSpeech = (idxS + 2 until spans.size).any { j ->
                            val s2 = spans[j]
                            s2.phase != "silence" && s2.ipa != "sil"
                        }
                        if (hasMoreSpeech && (silEnd - i1) > 6) {
                            val rampK = min(5, (silEnd - i1) / 2)
                            for (k in i1 until silEnd - rampK) {
                                pr200[k] = 0f
                                ra200[k] = 0f
                            }
                            for (k in 0 until rampK) {
                                val uUp = if (rampK > 1) k.toDouble() / (rampK - 1).toDouble() else 1.0
                                pr200[silEnd - rampK + k] *= (0.5 * (1.0 - cos(PI * uUp))).toFloat()
                            }
                        } else {
                            for (k in i1 until silEnd) {
                                pr200[k] = 0f
                                ra200[k] = 0f
                            }
                        }
                    } else {
                        for (k in i1 until n) {
                            pr200[k] = 0f
                            ra200[k] = 0f
                        }
                    }
                }
            }
            for (k in 0 until n) {
                modified[k] = abs(pr200[k] - prBefore[k]) > 1e-3f || abs(ra200[k] - raBefore[k]) > 1e-3f
            }
            return modified
        }

        internal fun enforceReleaseModes50hz(
            m33Flat: FloatArray,
            spans: List<AnnotationSpanInput>,
            frameT50: DoubleArray,
            n50: Int,
        ) {
            for (idxS in spans.indices) {
                val sp = spans[idxS]
                val nfdIpa = IpaPhonetics32.nfd(IpaPhonetics32.canonicalizeAffricateIpa(sp.ipa))
                var isNormalLat = false
                if (sp.phase == "normal" && nfdIpa.contains('ˡ') && !nfdIpa.contains('\u031a') && !nfdIpa.contains('ⁿ')) {
                    isNormalLat = 'ˡ' !in IpaPhonetics32.computeIgnoredDiacritics(nfdIpa)
                }
                if (sp.phase != "nasal_release" && sp.phase != "lateral_release" && !isNormalLat) continue
                val sSec = sp.startSample.toDouble() / 48_000.0
                val eSec = sp.endSample.toDouble() / 48_000.0
                var idxs = collectFramesInRange(frameT50, sSec, eSec)
                if (idxs.isEmpty()) {
                    val nearest = (0.5 * (sSec + eSec) / 0.02).toInt().coerceIn(0, n50 - 1)
                    idxs = listOf(nearest)
                }
                if (sp.phase == "nasal_release") {
                    for (t in idxs) {
                        m33Flat[t * 33 + 7] = max(m33Flat[t * 33 + 7], 0.70f)
                        m33Flat[t * 33 + 6] = max(m33Flat[t * 33 + 6], 0.85f)
                    }
                    val prev = spans.getOrNull(idxS - 1)
                    if (prev != null && prev.phase == "closure") {
                        val pIdxs = collectFramesInRange(frameT50, prev.startSample.toDouble() / 48_000.0, prev.endSample.toDouble() / 48_000.0)
                        for (t in pIdxs) m33Flat[t * 33 + 7] = min(m33Flat[t * 33 + 7], -0.05f)
                    }
                } else {
                    val targetTs3 = if (sp.phase == "lateral_release") -0.90f else -0.85f
                    for (t in idxs) {
                        m33Flat[t * 33 + 16] = min(m33Flat[t * 33 + 16], targetTs3)
                        m33Flat[t * 33 + 15] = 0.0f
                    }
                    val prev = spans.getOrNull(idxS - 1)
                    if (sp.phase == "lateral_release" && prev != null && prev.phase == "closure") {
                        val pIdxs = collectFramesInRange(frameT50, prev.startSample.toDouble() / 48_000.0, prev.endSample.toDouble() / 48_000.0)
                        for (t in pIdxs) m33Flat[t * 33 + 16] = max(m33Flat[t * 33 + 16], 0.0f)
                    }
                }
            }
        }
    }
}

/**
 * Pure JVM rule helpers for prosody conditioning & stop-phase grouping,
 * aligned 1:1 with upstream `engine/prosody_timeline.py` and `engine/keyframe_lite.py`.
 */
internal object ProsodyLogicHelpers {
    private const val LANG_ZH = 1
    private const val LANG_EN = 2
    private const val LANG_IPA = 3
    private const val LANG_JA = 4
    private const val LANG_KO = 5
    private const val LANG_AR = 6
    private const val LANG_FA = 7

    private const val TONE_ZH_1 = 1
    private const val TONE_ZH_2 = 2
    private const val TONE_ZH_3 = 3
    private const val TONE_ZH_4 = 4
    private const val TONE_ZH_5 = 5

    private val STOP_PHASES = setOf("closure", "release", "aspiration", "nasal_release", "lateral_release")
    private val RELEASE_PHASES = setOf("release", "aspiration", "nasal_release", "lateral_release")

    fun isTrillPhone(ph: String): Boolean {
        val trimmed = ph.trim()
        if (trimmed.isEmpty() || trimmed == "sil" || trimmed == "sp" || trimmed == "pau") return false
        val nfd = Normalizer.normalize(trimmed, Normalizer.Form.NFD)
        if (nfd.isEmpty() || nfd.indexOf('\u0306') >= 0 || nfd.indexOf('\u031e') >= 0) return false
        val lead = nfd.trimStart('ˈ', 'ˌ')
        return lead.isNotEmpty() && (lead[0] == 'r' || lead[0] == 'ʀ' || lead[0] == 'ʙ')
    }

    fun adjustTrillDurationMs(ipa: String, rawDurMs: Double, speedScale: Double): Double {
        if (!isTrillPhone(ipa)) return rawDurMs
        val hasLong = ipa.indexOf('\u02d0') >= 0 || ipa.indexOf('\u02d1') >= 0
        val trillBaseMs = (if (hasLong) 185.0 else 140.0) / max(0.4, speedScale)
        return min(750.0, max(rawDurMs, trillBaseMs + max(0.0, rawDurMs - 45.0) * 0.4))
    }

    fun adjustStrongAspirationDurationMs(ipa: String, durMs: Double, speedScale: Double): Double {
        if (!ipa.contains("ʰʰ") && !ipa.contains("ʱʱ")) return durMs
        val asp2AddMs = 55.0 / max(0.4, speedScale)
        return min(750.0, max(durMs * 1.42, durMs + asp2AddMs))
    }

    fun mapLangHintToId(rawHint: String): Int = when (rawHint.trim().lowercase()) {
        "zh", "cmn" -> LANG_ZH
        "en" -> LANG_EN
        "ja" -> LANG_JA
        "ko" -> LANG_KO
        "ar" -> LANG_AR
        "fa" -> LANG_FA
        else -> LANG_IPA
    }

    private val KO_AP_HIGH_INITIAL_INDICES = setOf(1, 4, 8, 9, 10, 13, 14, 15, 16, 17, 18) // ㄲ ㄸ ㅃ ㅅ ㅆ ㅉ ㅊ ㅋ ㅌ ㅍ ㅎ
    private val KO_AP_HIGH_IPA_RE = Regex("^(?:p\u0348|t\u0348|k\u0348|s\u0348|ɕ\u0348|tɕ\u0348|pʰ|tʰ|kʰ|tɕʰ|s|ɕ|h|ç|ɦ)")
    private const val TONE_GEN_H = 13
    private const val TONE_GEN_M = 14
    private const val TONE_GEN_L = 15

    fun isKoApHighOnset(text: String, phones: List<String>): Boolean {
        for (ch in text.trim()) {
            val code = ch.code - 0xAC00
            if (code in 0..11171) {
                return (code / 588) in KO_AP_HIGH_INITIAL_INDICES
            }
        }
        val firstPhone = phones.firstOrNull()?.trim().orEmpty()
        return firstPhone.isNotEmpty() && KO_AP_HIGH_IPA_RE.containsMatchIn(firstPhone)
    }

    fun assignKoApThlhIds(nSyls: Int, initHigh: Boolean): IntArray {
        if (nSyls <= 0) return IntArray(0)
        val t0 = if (initHigh) TONE_GEN_H else TONE_GEN_L
        return when (nSyls) {
            1 -> intArrayOf(t0)
            2 -> intArrayOf(t0, TONE_GEN_H)
            3 -> if (initHigh) intArrayOf(TONE_GEN_H, TONE_GEN_L, TONE_GEN_H) else intArrayOf(TONE_GEN_L, TONE_GEN_H, TONE_GEN_H)
            4 -> intArrayOf(t0, TONE_GEN_H, TONE_GEN_L, TONE_GEN_H)
            else -> IntArray(nSyls) { i ->
                when (i) {
                    0 -> t0
                    1 -> TONE_GEN_H
                    nSyls - 1 -> TONE_GEN_H
                    else -> TONE_GEN_L
                }
            }
        }
    }

    internal data class ReleaseAspPhasePlan(
        val setRelBit: Boolean,
        val setAspBit: Boolean,
        val useAspPose: Boolean,
    )

    internal data class StopTimingMs(
        val closureMs: Double,
        val releaseMs: Double,
        val aspirationMs: Double,
    )

    /**
     * Unified 3-phase stop/affricate phase-bit & pose selector shared by both
     * `solveAnnotationTrajectory` and `runArticulationStage` (mirrors `keyframe_lite.py`).
     * Eliminates OOD dual-active `phase4 = [0,1,1,0]` and ensures all aspirated stops/affricates
     * (including `dʑʱ`) use clean burst/frication release poses whenever separate release and
     * aspiration spans exist.
     */
    internal fun resolveReleaseAspPhase(
        isRelease: Boolean,
        isAsp: Boolean,
        hasSepRelAndAsp: Boolean,
        spanLen: Int,
        groupHasReleaseBit: Boolean,
    ): ReleaseAspPhasePlan = if (isRelease) {
        val useRelAsp = isAsp && !hasSepRelAndAsp
        ReleaseAspPhasePlan(
            setRelBit = true,
            setAspBit = useRelAsp && spanLen == 1,
            useAspPose = useRelAsp,
        )
    } else {
        ReleaseAspPhasePlan(
            setRelBit = !hasSepRelAndAsp && spanLen == 1 && !groupHasReleaseBit,
            setAspBit = true,
            useAspPose = true,
        )
    }

    internal fun isAffricatePhone(ipa: String): Boolean =
        IpaPhonetics32.ipaToPhonFeatures32(IpaPhonetics32.canonicalizeAffricateIpa(ipa))[12] >= 0.5f

    internal fun isAspiratedPhone(ipa: String): Boolean =
        IpaPhonetics32.isIpaAspirated(ipa) || ipa.contains('ʰ') || ipa.contains('ʱ')

    internal fun aspirationLevel(ipa: String): Int = when {
        ipa.contains("ʰʰ") || ipa.contains("ʱʱ") -> 2
        isAspiratedPhone(ipa) -> 1
        else -> 0
    }

    internal fun isUnreleasedStopPhone(ipa: String): Boolean {
        val nfd = IpaPhonetics32.nfd(IpaPhonetics32.canonicalizeAffricateIpa(ipa))
        val ignored = IpaPhonetics32.computeIgnoredDiacritics(nfd)
        return nfd.contains('\u031a') && '\u031a' !in ignored
    }

    private fun assignWordGroup(groupSids: List<Int>, out: HashMap<Int, Pair<Float, Float>>) {
        val w = groupSids.size
        if (w <= 0) return
        val lw = (ln(min(8, max(1, w)).toDouble()) / ln(8.0)).toFloat().coerceIn(0f, 1f)
        for ((k, sid) in groupSids.withIndex()) {
            val sw = if (w > 1) k.toFloat() / (w - 1).toFloat() else 0.5f
            out[sid] = sw to lw
        }
    }

    /**
     * Ports upstream `engine/prosody_timeline.py::_compute_zh_en_word_pos` strictly for ZH & EN
     * syllables (keeping JA/KO/AR/FA/IPA on the Core 2.2 fallback distribution).
     */
    internal fun computeZhEnWordPos(
        sylTexts: List<String>,
        sylLangIds: IntArray,
        punctBySyl: IntArray,
        sourceText: String = "",
        sylVowelCounts: IntArray? = null,
        zhLexicon: Set<String>? = null,
        zhMaxWordLen: Int = 6,
    ): Map<Int, Pair<Float, Float>> {
        val n = sylTexts.size
        val out = HashMap<Int, Pair<Float, Float>>()
        if (n == 0) return out
        val enWords = Regex("[A-Za-z]+(?:'[A-Za-z]+)?")
            .findAll(sourceText)
            .map { it.value.lowercase().replace(Regex("[^a-z]"), "") }
            .filter { it.isNotEmpty() }
            .toList()
        var enWIdx = 0

        var i = 0
        while (i < n) {
            val lid0 = sylLangIds[i]
            if (lid0 != LANG_ZH && lid0 != LANG_EN) {
                i++
                continue
            }
            val run = ArrayList<Int>()
            var j = i
            while (j < n && sylLangIds[j] == lid0) {
                run.add(j)
                val hasPunct = j < punctBySyl.size && punctBySyl[j] != 0
                j++
                if (hasPunct) break
            }
            if (lid0 == LANG_EN) {
                var k = 0
                val m = run.size
                while (k < m) {
                    val st = sylTexts[run[k]].lowercase().replace(Regex("[^a-z]"), "")
                    var matched = false
                    if (st.isNotEmpty() && enWIdx < enWords.size) {
                        val probeHi = min(enWords.size, enWIdx + 3)
                        for (probe in enWIdx until probeHi) {
                            val target = enWords[probe]
                            if (target == st) {
                                enWIdx = probe + 1
                                val nVow = sylVowelCounts?.getOrNull(run[k]) ?: 1
                                val lw = (ln(min(6, max(1, nVow)).toDouble()) / ln(8.0)).toFloat().coerceIn(0f, 1f)
                                out[run[k]] = 0.5f to lw
                                k++
                                matched = true
                                break
                            }
                            if (target.startsWith(st)) {
                                var acc = st
                                var endK = k + 1
                                while (endK < m && acc.length < target.length) {
                                    val nxt = sylTexts[run[endK]].lowercase().replace(Regex("[^a-z]"), "")
                                    if (nxt.isEmpty() || !target.startsWith(acc + nxt)) break
                                    acc += nxt
                                    endK++
                                }
                                if (acc == target) {
                                    assignWordGroup(run.subList(k, endK), out)
                                    enWIdx = probe + 1
                                    k = endK
                                    matched = true
                                    break
                                }
                            }
                        }
                    }
                    if (!matched) {
                        assignWordGroup(listOf(run[k]), out)
                        k++
                    }
                }
            } else {
                var k = 0
                val m = run.size
                while (k < m) {
                    var bestLen = 1
                    val ch = sylTexts[run[k]].trim()
                    if (zhLexicon != null && zhLexicon.isNotEmpty() && ch.length == 1 && ch[0] in '\u4e00'..'\u9fff') {
                        val maxTry = min(max(2, zhMaxWordLen), m - k)
                        for (len in maxTry downTo 2) {
                            val cand = buildString(len) {
                                for (off in 0 until len) append(sylTexts[run[k + off]].trim())
                            }
                            if (cand.length == len && cand in zhLexicon) {
                                bestLen = len
                                break
                            }
                        }
                    } else {
                        val rem = m - k
                        bestLen = when {
                            rem == 3 -> 3
                            rem >= 2 -> 2
                            else -> 1
                        }
                    }
                    assignWordGroup(run.subList(k, k + bestLen), out)
                    k += bestLen
                }
            }
            i = j
        }
        return out
    }

    /**
     * Ports upstream `engine/prosody_timeline.py:886-925` 50 Hz frame-safe durations for
     * closure + release/aspiration 2-frame stop/affricate pairs.
     */
    internal fun computeApiStopPairDurationsMs(
        ipa: String,
        totalMs: Double,
        speedScale: Double,
        isAspRole: Boolean,
        ruleDur0Ms: Double = 50.0,
        ruleDur1Ms: Double = 50.0,
    ): Pair<Double, Double> {
        val invSpd = 1.0 / max(0.5, speedScale)
        val rSum = max(1.0, ruleDur0Ms + ruleDur1Ms)
        val isAff = isAffricatePhone(ipa)
        val isAsp = isAspRole || isAspiratedPhone(ipa)
        return when {
            isAsp && isAff -> {
                val minD0 = max(24.0, round(30.0 * invSpd * 10.0) / 10.0)
                val minD1 = max(72.0, round(82.0 * invSpd * 10.0) / 10.0)
                val ratio0 = (ruleDur0Ms / rSum).coerceIn(0.28, 0.42)
                val d0 = max(minD0, round(totalMs * ratio0 * 10.0) / 10.0)
                val d1 = max(minD1, round((totalMs - d0) * 10.0) / 10.0)
                d0 to d1
            }
            isAsp -> {
                val minD0 = max(22.0, round(28.0 * invSpd * 10.0) / 10.0)
                val minD1 = max(58.0, round(66.0 * invSpd * 10.0) / 10.0)
                val ratio0 = (ruleDur0Ms / rSum).coerceIn(0.30, 0.44)
                val d0 = max(minD0, round(totalMs * ratio0 * 10.0) / 10.0)
                val d1 = max(minD1, round((totalMs - d0) * 10.0) / 10.0)
                d0 to d1
            }
            isAff -> {
                val minD1 = max(38.0, round(42.0 * invSpd * 10.0) / 10.0)
                val ratio0 = (ruleDur0Ms / rSum).coerceIn(0.36, 0.44)
                val d1 = max(minD1, round(totalMs * (1.0 - ratio0) * 10.0) / 10.0)
                val d0 = max(22.0, round(max(totalMs - d1, totalMs * ratio0) * 10.0) / 10.0)
                d0 to d1
            }
            else -> {
                val ratio0 = (ruleDur0Ms / rSum).coerceIn(0.45, 0.62)
                val d1 = max(23.0, round(totalMs * (1.0 - ratio0) * 10.0) / 10.0)
                val d0 = max(22.0, round((totalMs - d1) * 10.0) / 10.0)
                d0 to d1
            }
        }
    }

    /**
     * Ports upstream `engine/prosody_timeline.py:926-935` single-frame stop/affricate safety floor.
     */
    internal fun computeApiSingleStopFloorMs(ipa: String, speedScale: Double): Double {
        if (!IpaPhonetics32.isIpaStopOrAffricate(ipa) || isUnreleasedStopPhone(ipa)) return 0.0
        val invSpd = 1.0 / max(0.5, speedScale)
        val isAff = isAffricatePhone(ipa)
        val isAsp = isAspiratedPhone(ipa)
        val base = if (isAsp) {
            if (isAff) 96.0 else 76.0
        } else {
            if (isAff) 62.0 else 44.0
        }
        return base * min(1.0, invSpd)
    }

    /**
     * Ports upstream `src/data/speech-timing.ts::speechStopTiming` for direct Compose synthesis
     * (no 58 ms cliff; >= 20 ms closure, >= 23 ms plosive / >= 36 ms asp-affricate / >= 40 ms unasp-affricate release).
     */
    internal fun computeDirectSpeechStopTimingMs(
        ipa: String,
        durationMs: Double,
        unreleased: Boolean = false,
        isCoda: Boolean = false,
    ): StopTimingMs {
        val effUnrel = unreleased || isUnreleasedStopPhone(ipa)
        val availableMs = max(11.0, round(durationMs))
        if (effUnrel) {
            val clo = max(10.0, availableMs - 1.0)
            return StopTimingMs(clo, 1.0, 0.0)
        }
        val affricate = isAffricatePhone(ipa)
        val aspirated = isAspiratedPhone(ipa)
        val isDouble = aspirationLevel(ipa) >= 2
        if (aspirated) {
            if (isCoda) {
                val minRel = if (affricate) {
                    min(40.0, max(23.0, round(availableMs * 0.28)))
                } else {
                    23.0
                }
                val targetClo = if (availableMs >= 100.0) {
                    max(54.0, round(availableMs * if (isDouble) 0.44 else 0.52))
                } else {
                    max(15.0, round(availableMs * 0.48))
                }
                val maxPost = max(1.0, availableMs - min(targetClo, max(10.0, availableMs - minRel - 12.0)))
                val relTarget = if (affricate) {
                    max(minRel, round(availableMs * 0.28))
                } else {
                    max(minRel, min(26.0, round(availableMs * 0.18)))
                }
                val rel = max(1.0, min(50.0, min(maxPost, relTarget)))
                val aspTarget = round(availableMs * if (isDouble) 0.40 else 0.30)
                val maxAsp = max(0.0, min(1000.0, availableMs - 10.0 - rel))
                val asp = max(min(maxAsp, if (isDouble) 48.0 else 30.0), min(maxAsp, min(maxPost - rel, aspTarget)))
                val clo = max(10.0, availableMs - rel - asp)
                return StopTimingMs(clo, rel, asp)
            }
            val minClo = when {
                availableMs >= 64.0 -> 20.0
                availableMs >= 40.0 -> max(10.0, round(10.0 + ((availableMs - 40.0) / 24.0) * 10.0))
                else -> 10.0
            }
            val aspFrac = if (affricate) (if (isDouble) 0.54 else 0.42) else (if (isDouble) 0.66 else 0.52)
            val relFrac = if (affricate) (if (isDouble) 0.26 else 0.36) else (if (isDouble) 0.15 else 0.22)
            val maxPost = max(1.0, availableMs - minClo)
            val minVotTarget = min(maxPost, 35.0)
            val fullMinRel = if (affricate) 36.0 else 23.0
            val minAspReserve = if (availableMs >= 64.0) {
                if (affricate) 26.0 else 22.0
            } else {
                max(0.0, round(maxPost * 0.50))
            }
            val maxRelForAsp = max(1.0, maxPost - minAspReserve)
            val minAspRelease = if (availableMs >= 40.0) {
                min(fullMinRel, maxRelForAsp)
            } else {
                min(max(1.0, round(maxPost * 0.40)), maxPost)
            }
            val rel = max(1.0, min(50.0, min(maxPost, max(minAspRelease, min(maxRelForAsp, round(availableMs * relFrac))))))
            val rawAsp = round(availableMs * aspFrac)
            val minAspForVot = max(0.0, minVotTarget - rel)
            val aspRaw = max(minAspForVot, min(1000.0, min(maxPost - rel, max(rawAsp, minAspForVot))))
            val clampedAsp = max(0.0, min(1000.0, min(availableMs - minClo - rel, aspRaw)))
            val clo = max(10.0, availableMs - rel - clampedAsp)
            return StopTimingMs(clo, rel, clampedAsp)
        }
        val targetMinClo = when {
            availableMs >= (if (affricate) 60.0 else 43.0) -> 20.0
            availableMs >= 32.0 -> max(10.0, round(availableMs * 0.42))
            else -> 10.0
        }
        val minReleaseMs = if (affricate) 40.0 else 23.0
        val maxReleaseMs = if (affricate) 48.0 else 28.0
        val preferredRel = round(availableMs * if (affricate) 0.58 else 0.42)
        val rel = max(1.0, min(maxReleaseMs, min(availableMs - targetMinClo, max(minReleaseMs, preferredRel))))
        val clo = max(10.0, availableMs - rel)
        return StopTimingMs(clo, rel, 0.0)
    }

    fun mapToneToId(tone: String, langHint: String, maxToneId: Int = 15): Int {
        val trimmedTone = tone.trim()
        val fromChaoHighGlyph = trimmedTone.any { it == '˥' || it == '꜒' || it == '⁵' }
        val raw = buildString(trimmedTone.length) {
            for (ch in trimmedTone) {
                append(
                    when (ch) {
                        '˥', '꜒', '⁵' -> '5'
                        '˦', '꜓', '⁴' -> '4'
                        '˧', '꜔', '³' -> '3'
                        '˨', '꜕', '²' -> '2'
                        '˩', '꜖', '¹' -> '1'
                        '⁰' -> '0'
                        else -> ch
                    },
                )
            }
        }
        val low = raw.lowercase()
        val l = langHint.trim().lowercase()
        if (l == "en") {
            val tid = when {
                'ˈ' in raw || '\'' in raw || '1' in low || '主' in raw || "primary" in low -> 7
                'ˌ' in raw || '2' in low || '次' in raw || "secondary" in low -> 8
                else -> 9
            }
            return if (tid <= maxToneId) tid else 0
        }
        if (l == "ja") {
            if (raw.isEmpty()) return 0
            val tid = when {
                "↘" in raw || "↓" in raw || "\\" in raw || "＼" in raw || "ꜜ" in raw || low in setOf("fall", "h_fall", "drop", "kernel") -> 12
                "H" in raw || "h" in low || "高" in raw || "↗" in raw -> 11
                else -> 10
            }
            return if (tid <= maxToneId) tid else 0
        }
        if (l in setOf("ko", "ipa", "ar", "fa")) {
            when {
                raw in setOf("H", "h", "高", "↗") || low == "high" -> return if (TONE_GEN_H <= maxToneId) TONE_GEN_H else 0
                raw in setOf("M", "m", "中") || low == "mid" -> return if (TONE_GEN_M <= maxToneId) TONE_GEN_M else 0
                raw in setOf("L", "l", "低", "↘") || low == "low" -> return if (TONE_GEN_L <= maxToneId) TONE_GEN_L else 0
            }
            if (l == "ko") return 0
        }
        val digits = raw.filter { it in "012345" }
        if (digits.isEmpty()) return 0
        val isIpaLikeTone = fromChaoHighGlyph || l in setOf("ipa", "auto", "auto_ipa")
        return when (digits) {
            "0", "00" -> TONE_ZH_5
            "5" -> if (isIpaLikeTone) TONE_ZH_1 else TONE_ZH_5
            "55", "1" -> TONE_ZH_1
            "35", "25", "34", "24", "45", "2" -> TONE_ZH_2
            "214", "213", "21", "312", "211", "113", "212", "3" -> TONE_ZH_3
            "51", "53", "52", "41", "42", "54", "4" -> TONE_ZH_4
            else -> if (l != "zh" && l != "cmn") 0 else {
                val first = digits.first() - '0'
                val last = digits.last() - '0'
                when {
                    last - first >= 1 -> TONE_ZH_2
                    first - last >= 2 -> TONE_ZH_4
                    first <= 2 && last <= 2 -> TONE_ZH_3
                    else -> TONE_ZH_1
                }
            }
        }
    }

    fun applyMandarinToneSandhi(
        texts: List<String>,
        langIds: IntArray,
        toneIds: IntArray,
        punctBySyl: IntArray,
        explicitTones: BooleanArray,
    ) {
        val n = toneIds.size
        for (i in 0 until n - 1) {
            if (punctBySyl[i] != 0 || explicitTones.getOrElse(i) { false }) continue
            if (langIds[i] != LANG_ZH || langIds[i + 1] != LANG_ZH) continue
            val txt = texts[i].trim()
            if (toneIds[i] == TONE_ZH_3 && toneIds[i + 1] == TONE_ZH_3) {
                toneIds[i] = TONE_ZH_2
            } else if (txt == "不" && toneIds[i] == TONE_ZH_4 && toneIds[i + 1] == TONE_ZH_4) {
                toneIds[i] = TONE_ZH_2
            } else if (txt == "一" && toneIds[i] == TONE_ZH_1) {
                val nxt = toneIds[i + 1]
                if (nxt == TONE_ZH_4) {
                    toneIds[i] = TONE_ZH_2
                } else if (nxt == TONE_ZH_1 || nxt == TONE_ZH_2 || nxt == TONE_ZH_3) {
                    toneIds[i] = TONE_ZH_4
                }
            }
        }
    }

    fun pairJaYoonPhones(phones: List<String>): List<List<String>> {
        val groups = ArrayList<List<String>>(phones.size)
        var i = 0
        val n = phones.size
        while (i < n) {
            val ph = phones[i]
            val nxt = if (i + 1 < n) phones[i + 1] else ""
            if (nxt == "j" && (ph.contains('\u02b2') || ph == "ɲ" || ph == "ç")) {
                groups.add(listOf(ph, nxt))
                i += 2
                continue
            }
            if ((nxt == "ɰᵝ" || nxt == "ɰ") && ph.contains('\u02b7')) {
                groups.add(listOf(ph, nxt))
                i += 2
                continue
            }
            groups.add(listOf(ph))
            i += 1
        }
        return groups
    }

    fun computeBellDeltaM33AndF0(
        m33AtPeak: FloatArray,
        f0AtPeak: Float,
        m27Target: Map<Int, Float>,
        m27Delta: Map<Int, Float>,
        t19Target: Map<Int, Float>,
        t19Delta: Map<Int, Float>,
    ): Pair<FloatArray, Float> {
        val deltaM33 = FloatArray(33)
        var deltaF0 = 0f
        for ((mCol, valUi) in m27Target) {
            when (mCol) {
                in 0..16 -> deltaM33[mCol] = valUi - m33AtPeak[mCol]
                17 -> deltaF0 = valUi - f0AtPeak
                18 -> deltaM33[20] = valUi - m33AtPeak[20]
                in 19..23 -> deltaM33[mCol + 2] = valUi - m33AtPeak[mCol + 2]
                24 -> deltaM33[28] = valUi - m33AtPeak[28]
                25 -> deltaM33[26] = valUi - m33AtPeak[26]
                26 -> deltaM33[32] = valUi - m33AtPeak[32]
            }
        }
        // Only TRX (tCol=14 -> M33[17]) and TRY (tCol=15 -> M33[18]) do not overlap M27[0..16].
        for ((tCol, valT19) in t19Target) {
            if (tCol != 14 && tCol != 15) continue
            val m33Col = M33Contract.M33_TO_VTL19.getOrNull(tCol) ?: continue
            deltaM33[m33Col] = valT19 - m33AtPeak[m33Col]
        }
        for ((mCol, dUi) in m27Delta) {
            when (mCol) {
                in 0..16 -> deltaM33[mCol] += dUi
                17 -> deltaF0 += dUi
                18 -> deltaM33[20] += dUi
                in 19..23 -> deltaM33[mCol + 2] += dUi
                24 -> deltaM33[28] += dUi
                25 -> deltaM33[26] += dUi
                26 -> deltaM33[32] += dUi
            }
        }
        for ((tCol, dT19) in t19Delta) {
            if (tCol != 14 && tCol != 15) continue
            val m33Col = M33Contract.M33_TO_VTL19.getOrNull(tCol) ?: continue
            deltaM33[m33Col] += dT19
        }
        return deltaM33 to deltaF0
    }

    private val ZH_DIACRITIC_STRIP_RE = Regex("[\u0306\u0308\u0311\u031c-\u0320\u0329\u032f\u0339\u0351\u0357˖˗˔˕ːˑ]")

    fun mergeZhDiphthong(first: String, second: String): String? {
        CoreSynthesisPipeline.ZH_DIPHTHONG_MERGE[first to second]?.let { return it }
        val fClean = ZH_DIACRITIC_STRIP_RE.replace(first, "")
        val sClean = ZH_DIACRITIC_STRIP_RE.replace(second, "")
        return CoreSynthesisPipeline.ZH_DIPHTHONG_MERGE[fClean to sClean]
    }

    fun groupAnnotationSpans(spans: List<AnnotationSpanInput>): List<List<AnnotationSpanInput>> {
        val groups = ArrayList<MutableList<AnnotationSpanInput>>()
        for (sp in spans) {
            val prevGroup = groups.lastOrNull()
            val prev = prevGroup?.lastOrNull()
            val prevSil = prev == null || prev.phase == "silence" || prev.ipa == "sil"
            val curSil = sp.phase == "silence" || sp.ipa == "sil"
            val sameStopPhone = !prevSil && !curSil &&
                IpaPhonetics32.canonicalizeIpaLookup(prev!!.ipa) == IpaPhonetics32.canonicalizeIpaLookup(sp.ipa) &&
                prev.phase in STOP_PHASES && sp.phase in STOP_PHASES &&
                !(prev.phase in RELEASE_PHASES && sp.phase == "closure")
            if (sameStopPhone) {
                prevGroup!!.add(sp)
            } else {
                groups.add(mutableListOf(sp))
            }
        }
        return groups
    }
}
