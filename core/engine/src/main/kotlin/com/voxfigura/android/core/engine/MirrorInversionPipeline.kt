package com.voxfigura.android.core.engine

import ai.onnxruntime.OnnxTensor
import com.voxfigura.android.core.assets.PackManager
import com.voxfigura.android.core.domain.ArticulatoryTrack50Hz
import com.voxfigura.android.core.domain.M33Contract
import com.voxfigura.android.core.domain.MirrorAnalysisResult
import com.voxfigura.android.core.domain.PhoneSpan
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

data class AlignmentOnlyResult(
    val spans: List<PhoneSpan>,
    val durationSec: Double,
    val textGrid: String,
    val alignScore: Double,
)

data class RealtimeMeshTopo(
    val name: String,
    val nv: Int,
    val ribs: Int,
    val points: Int,
    val trianglesU16: ByteArray,
)

data class RealtimeStepResult(
    val silent: Boolean,
    val emitFrames: Int,
    val m33PhysFlat: FloatArray,
    val f0Hz: FloatArray,
    val voiced: FloatArray,
    val animFrames: List<M27AnimV3Frame>,
    val tract3dVerticesF32: ByteArray?,
    val tract3dTopology: List<RealtimeMeshTopo>?,
    val lastSnapshot: VtlPoseSnapshot?,
    val pcm24k: FloatArray?,
    val overlapLeftSamples: Int,
    val computeMs: Double,
)

/**
 * End-to-end acoustic-to-articulatory Mirror inversion pipeline:
 * Optional 48 kHz `DPDFNet` -> `SwiftF0` 50 Hz -> Fitch-Giedd VTLN ->
 * chunked `Vox2Tract-Lite` + `Vox2Align-Lite` -> M33 speech masking -> VTL 2.4 25 fps contours.
 */
class MirrorInversionPipeline(
    private val packManager: PackManager,
    private val sessionManager: EngineSessionManager,
    private val swiftF0Tracker: SwiftF0Tracker,
    private val dpdfNetDenoiser: DpdfNetDenoiser,
    private val vtlEngine: VtlGeometryEngine,
) {
    @Serializable
    private data class AlignVocabJson(
        val vocab: List<String> = emptyList(),
        val lang_names: List<String> = emptyList(),
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val rtSessions = ConcurrentHashMap<String, FloatArray>()

    @Volatile
    private var cachedVocab: List<String>? = null

    private suspend fun alignVocab(): List<String> {
        cachedVocab?.let { return it }
        val bytes = packManager.readBundledAssetBytes("acoustic/vox2align-m33-vocab.json")
        val parsed = json.decodeFromString<AlignVocabJson>(bytes.toString(Charsets.UTF_8))
        return parsed.vocab.also { cachedVocab = it }
    }

    suspend fun analyze(
        pcm: FloatArray,
        sampleRateHz: Int,
        enableDenoise: Boolean = false,
        langCode: String = "auto",
        vtlnMode: String = "off",
        vtlnAlphaPharynx: Double? = null,
        vtlnAlphaOral: Double? = null,
        vtlnFBreakHz: Double = AudioFrontend16kImpl.VTLN_DEFAULT_BREAK_HZ,
        onStage: ((String) -> Unit)? = null,
    ): MirrorAnalysisResult = withContext(Dispatchers.Default) {
        require(pcm.isNotEmpty()) { "输入音频不能为空" }
        val tractModel = sessionManager.resolvePackModelFile(MODEL_VOX2TRACT)
            ?: error("声道重建包未安装 ($MODEL_VOX2TRACT)")
        val alignModel = sessionManager.resolvePackModelFile(MODEL_VOX2ALIGN)
            ?: error("声道重建与音素对齐包未安装 ($MODEL_VOX2ALIGN)")

        val tStart = System.currentTimeMillis()
        val canDenoise = enableDenoise && dpdfNetDenoiser.isAvailable()
        var workingPcm = pcm
        var workingSr = sampleRateHz
        if (canDenoise) {
            onStage?.invoke("正在执行 48 kHz 擦音保护降噪 (DPDFNet)…")
            val pcm48 = if (workingSr == AudioFrontend16kImpl.SAMPLE_RATE_48K) {
                workingPcm
            } else {
                AudioFrontend16kImpl.resampleMono(workingPcm, workingSr, AudioFrontend16kImpl.SAMPLE_RATE_48K)
            }
            workingPcm = dpdfNetDenoiser.denoise48k(pcm48)
            workingSr = AudioFrontend16kImpl.SAMPLE_RATE_48K
        }

        val pcm16k = AudioFrontend16kImpl.resampleMono(workingPcm, workingSr, AudioFrontend16kImpl.SAMPLE_RATE_16K)
        val pcm24k = AudioFrontend16kImpl.resampleMono(workingPcm, workingSr, AudioFrontend16kImpl.SAMPLE_RATE_24K)

        onStage?.invoke("正在提取 SwiftF0 宽域基频曲线…")
        val pitch50 = swiftF0Tracker.estimatePitch50Hz(pcm16k)
        val frames = pitch50.frames
        val m33F0 = FloatArray(frames) { idx ->
            if (pitch50.voicedMask[idx] > 0.5f && pitch50.rawF0Hz[idx] > 1f) {
                pitch50.rawF0Hz[idx]
            } else {
                pitch50.interpolatedF0Hz[idx]
            }
        }
        val m33Voiced = pitch50.voicedMask.copyOf()

        val vtln = AudioFrontend16kImpl.estimateFitchGieddVtln(
            f0Hz = m33F0,
            voiced = m33Voiced,
            mode = vtlnMode,
            alphaPharynx = vtlnAlphaPharynx,
            alphaOral = vtlnAlphaOral,
            fBreakHz = vtlnFBreakHz,
        )
        val (_, alignAc165) = AudioFrontend16kImpl.extractM33Acoustic165(pcm16k)
        val (_, tractAc165) = if (vtln.active) {
            AudioFrontend16kImpl.extractM33Acoustic165(
                samples16k = pcm16k,
                alphaPharynx = vtln.alphaPharynx,
                alphaOral = vtln.alphaOral,
                fBreakHz = vtln.fBreakHz,
            )
        } else {
            frames to alignAc165
        }
        val effectiveFrames = min(frames, alignAc165.size / 165)
        require(effectiveFrames > 0) { "音频过短，无法提取 50 Hz 声学帧" }

        val pitch4 = AudioFrontend16kImpl.computeM33PitchCues(
            samples16k = pcm16k,
            f0PulseHz = m33F0.copyOf(effectiveFrames),
            voiced = m33Voiced.copyOf(effectiveFrames),
        )

        onStage?.invoke("正在反演 33 维连续声道参数 (Vox2Tract-Lite)…")
        val m33NormFull = runChunkedVox2Tract(tractModel, tractAc165, pitch4, effectiveFrames)

        onStage?.invoke("正在执行帧级音素边界对齐 (Vox2Align-Lite)…")
        val vocab = alignVocab()
        val langId = ALIGN_LANG_ID[langCode.trim().lowercase()] ?: 0L
        val (phoneFrameLogits, speechLogits) = runChunkedVox2Align(
            modelFile = alignModel,
            acoustic165 = alignAc165,
            pitch4 = pitch4,
            frames = effectiveFrames,
            langId = langId,
            vocabSize = vocab.size.coerceAtLeast(1),
        )

        // Denormalize and apply smoothed speech gating matching browser-vox2tract.ts
        val m33PhysFlat = FloatArray(effectiveFrames * M33Contract.M33_WIDTH)
        for (t in 0 until effectiveFrames) {
            val base = t * M33Contract.M33_WIDTH
            for (j in 0 until M33Contract.M33_WIDTH) {
                val nVal = m33NormFull[base + j].coerceIn(-1f, 1f)
                m33PhysFlat[base + j] = 0.5f * (nVal + 1f) * (M33Contract.M33_MAX[j] - M33Contract.M33_MIN[j]) + M33Contract.M33_MIN[j]
            }
        }

        val rawSpeechProb = FloatArray(effectiveFrames) { i ->
            val z = speechLogits[i].toDouble().coerceIn(-60.0, 60.0)
            (1.0 / (1.0 + exp(-z))).toFloat()
        }
        val speechProb = rescueLowEnergySpeechProb(
            pcm16k = pcm16k,
            speechProb = rawSpeechProb,
            m33PhysFlat = m33PhysFlat,
            voicedMask = m33Voiced,
            frames = effectiveFrames,
        )
        val soft = FloatArray(effectiveFrames) { i ->
            ((speechProb[i] - 0.22f) / 0.28f).coerceIn(0f, 1f)
        }
        val weights = floatArrayOf(1f / 12f, 1f / 4f, 1f / 3f, 1f / 4f, 1f / 12f)
        val voicedOut = m33Voiced.copyOf(effectiveFrames)
        for (i in 0 until effectiveFrames) {
            var smoothed = 0f
            for (k in 0 until 5) {
                val idx = (i + k - 2).coerceIn(0, effectiveFrames - 1)
                smoothed += soft[idx] * weights[k]
            }
            val mask = smoothed * if (speechProb[i] < 0.15f) 0.25f else 1.0f
            val base = i * M33Contract.M33_WIDTH
            for (ch in 0 until M33Contract.M33_WIDTH) {
                m33PhysFlat[base + ch] = mask * m33PhysFlat[base + ch] + (1f - mask) * M33Contract.REST_M33_PHYS[ch]
            }
            if (mask < 0.1f) voicedOut[i] = 0f
        }

        val spans = decodePhoneSpans(phoneFrameLogits, speechProb, effectiveFrames, vocab)
        val f0Final = m33F0.copyOf(effectiveFrames)
        val track50 = ArticulatoryTrack50Hz(
            frames = effectiveFrames,
            m33PhysFlat = m33PhysFlat,
            f0Hz = f0Final,
            voiced = voicedOut,
            phoneSpans = spans,
        )

        onStage?.invoke("正在求解 VTL 2.4 正中矢状面 25 fps 轨迹…")
        val tract25 = vtlEngine.evalTrack25fps(track50)

        val validF0 = ArrayList<Float>()
        for (t in 0 until effectiveFrames) {
            if (voicedOut[t] > 0.5f && f0Final[t] > 1f) validF0.add(f0Final[t])
        }
        validF0.sort()
        val medianF0 = if (validF0.isNotEmpty()) validF0[validF0.size / 2] else 0f

        MirrorAnalysisResult(
            pcm16k = pcm16k,
            pcmPlayback24k = pcm24k,
            durationSec = pcm16k.size.toDouble() / AudioFrontend16kImpl.SAMPLE_RATE_16K.toDouble(),
            usedDenoise = canDenoise,
            track50Hz = track50,
            tractFrames25fps = tract25,
            alignedPhones = spans,
            medianF0Hz = medianF0,
            vtlnAlphaPharynx = vtln.alphaPharynx.toFloat(),
            vtlnAlphaOral = vtln.alphaOral.toFloat(),
            totalMs = System.currentTimeMillis() - tStart,
            vtlnMode = vtln.mode,
            vtlnFBreakHz = vtln.fBreakHz.toFloat(),
            vtlnF0P60Hz = vtln.f0P60Hz?.toFloat(),
            vtlnActive = vtln.active,
        )
    }

    private suspend fun runChunkedVox2Tract(
        modelFile: java.io.File,
        acoustic165: FloatArray,
        pitch4: FloatArray,
        frames: Int,
    ): FloatArray {
        val out = FloatArray(frames * M33Contract.M33_WIDTH)
        sessionManager.withSession(modelFile, intraOpThreads = 2) { env, sess ->
            if (frames <= TRACT_CHUNK_FRAMES) {
                val acSlice = acoustic165.copyOfRange(0, frames * ACOUSTIC_WIDTH)
                val pSlice = pitch4.copyOfRange(0, frames * 4)
                var acT: OnnxTensor? = null
                var pT: OnnxTensor? = null
                try {
                    acT = OnnxTensor.createTensor(env, FloatBuffer.wrap(acSlice), longArrayOf(1L, frames.toLong(), ACOUSTIC_WIDTH.toLong()))
                    pT = OnnxTensor.createTensor(env, FloatBuffer.wrap(pSlice), longArrayOf(1L, frames.toLong(), 4L))
                    sess.run(mapOf("acoustic_165" to acT, "pitch_4" to pT)).use { res ->
                        val t = res.get("m33_norm").orElse(null) as? OnnxTensor
                            ?: error("Vox2Tract-Lite 缺少输出 m33_norm")
                        t.floatBuffer.get(out, 0, frames * M33Contract.M33_WIDTH)
                    }
                } finally {
                    runCatching { pT?.close() }
                    runCatching { acT?.close() }
                }
                return@withSession
            }
            val wSum = FloatArray(frames)
            val spans = buildSymmetricChunkSpans(frames, TRACT_CHUNK_FRAMES, TRACT_MIN_TAIL_FRAMES)
            val fade = min(TRACT_FADE_FRAMES, max(4, TRACT_CHUNK_FRAMES / 4))
            val halfFade = fade / 2
            val width = M33Contract.M33_WIDTH
            for (sIdx in spans.indices) {
                val (sStart, sEnd) = spans[sIdx]
                val isFirst = sIdx == 0
                val isLast = sIdx == spans.lastIndex
                val k0 = if (isFirst) 0 else max(0, sStart - halfFade)
                val k1 = if (isLast) frames else min(frames, sEnd + halfFade)
                val c0 = max(0, k0 - TRACT_CTX_FRAMES)
                val c1 = min(frames, k1 + TRACT_CTX_FRAMES)
                val cLen = c1 - c0
                val acSlice = acoustic165.copyOfRange(c0 * ACOUSTIC_WIDTH, c1 * ACOUSTIC_WIDTH)
                val pSlice = pitch4.copyOfRange(c0 * 4, c1 * 4)
                var acT: OnnxTensor? = null
                var pT: OnnxTensor? = null
                try {
                    acT = OnnxTensor.createTensor(env, FloatBuffer.wrap(acSlice), longArrayOf(1L, cLen.toLong(), ACOUSTIC_WIDTH.toLong()))
                    pT = OnnxTensor.createTensor(env, FloatBuffer.wrap(pSlice), longArrayOf(1L, cLen.toLong(), 4L))
                    sess.run(mapOf("acoustic_165" to acT, "pitch_4" to pT)).use { res ->
                        val t = res.get("m33_norm").orElse(null) as? OnnxTensor
                            ?: error("Vox2Tract-Lite 缺少输出 m33_norm")
                        val buf = t.floatBuffer
                        val subOff = k0 - c0
                        val subLen = k1 - k0
                        val sub = FloatArray(subLen * width)
                        buf.position(subOff * width)
                        buf.get(sub, 0, subLen * width)
                        val weights = chunkBlendWeights(k0, k1, fade, isFirst, isLast)
                        for (i in 0 until subLen) {
                            val w = weights[i]
                            val dstFrame = k0 + i
                            wSum[dstFrame] += w
                            val srcBase = i * width
                            val dstBase = dstFrame * width
                            for (c in 0 until width) {
                                out[dstBase + c] += sub[srcBase + c] * w
                            }
                        }
                    }
                } finally {
                    runCatching { pT?.close() }
                    runCatching { acT?.close() }
                }
            }
            for (t in 0 until frames) {
                val invW = 1f / max(wSum[t], 1e-6f)
                val dstBase = t * width
                for (c in 0 until width) out[dstBase + c] *= invW
            }
        }
        return out
    }

    private suspend fun runChunkedVox2Align(
        modelFile: java.io.File,
        acoustic165: FloatArray,
        pitch4: FloatArray,
        frames: Int,
        langId: Long,
        vocabSize: Int,
    ): Pair<FloatArray, FloatArray> {
        val frameLogits = FloatArray(frames * vocabSize)
        val speechLogits = FloatArray(frames)
        val langArr = longArrayOf(langId)

        sessionManager.withSession(modelFile, intraOpThreads = 2) { env, sess ->
            if (frames <= ALIGN_CHUNK_FRAMES) {
                val acSlice = acoustic165.copyOfRange(0, frames * ACOUSTIC_WIDTH)
                val pSlice = pitch4.copyOfRange(0, frames * 4)
                var acT: OnnxTensor? = null
                var pT: OnnxTensor? = null
                var lT: OnnxTensor? = null
                try {
                    acT = OnnxTensor.createTensor(env, FloatBuffer.wrap(acSlice), longArrayOf(1L, frames.toLong(), ACOUSTIC_WIDTH.toLong()))
                    pT = OnnxTensor.createTensor(env, FloatBuffer.wrap(pSlice), longArrayOf(1L, frames.toLong(), 4L))
                    lT = OnnxTensor.createTensor(env, LongBuffer.wrap(langArr), longArrayOf(1L))
                    sess.run(mapOf("acoustic_165" to acT, "pitch_4" to pT, "lang_id" to lT)).use { res ->
                        val pf = res.get("phone_frame_logits").orElse(null) as? OnnxTensor
                            ?: error("Vox2Align-Lite 缺少输出 phone_frame_logits")
                        val sp = res.get("speech_logit").orElse(null) as? OnnxTensor
                            ?: error("Vox2Align-Lite 缺少输出 speech_logit")
                        pf.floatBuffer.get(frameLogits, 0, frames * vocabSize)
                        sp.floatBuffer.get(speechLogits, 0, frames)
                    }
                } finally {
                    runCatching { lT?.close() }
                    runCatching { pT?.close() }
                    runCatching { acT?.close() }
                }
                return@withSession
            }

            val wSum = FloatArray(frames)
            val spans = buildSymmetricChunkSpans(
                frames = frames,
                chunkFrames = ALIGN_CHUNK_FRAMES,
                minTailFrames = ALIGN_MIN_TAIL_FRAMES,
                acoustic165 = acoustic165,
                searchBack = min(ALIGN_SIL_SEARCH_BACK, ALIGN_CHUNK_FRAMES / 4),
                searchFwd = min(ALIGN_SIL_SEARCH_FWD, ALIGN_CHUNK_FRAMES / 4),
            )
            val fade = min(ALIGN_FADE_FRAMES, max(4, ALIGN_CHUNK_FRAMES / 4))
            val halfFade = fade / 2
            for (sIdx in spans.indices) {
                val (sStart, sEnd) = spans[sIdx]
                val isFirst = sIdx == 0
                val isLast = sIdx == spans.lastIndex
                val k0 = if (isFirst) 0 else max(0, sStart - halfFade)
                val k1 = if (isLast) frames else min(frames, sEnd + halfFade)
                val c0 = max(0, k0 - ALIGN_CTX_FRAMES)
                val c1 = min(frames, k1 + ALIGN_CTX_FRAMES)
                val cLen = c1 - c0
                val acSlice = acoustic165.copyOfRange(c0 * ACOUSTIC_WIDTH, c1 * ACOUSTIC_WIDTH)
                val pSlice = pitch4.copyOfRange(c0 * 4, c1 * 4)
                var acT: OnnxTensor? = null
                var pT: OnnxTensor? = null
                var lT: OnnxTensor? = null
                try {
                    acT = OnnxTensor.createTensor(env, FloatBuffer.wrap(acSlice), longArrayOf(1L, cLen.toLong(), ACOUSTIC_WIDTH.toLong()))
                    pT = OnnxTensor.createTensor(env, FloatBuffer.wrap(pSlice), longArrayOf(1L, cLen.toLong(), 4L))
                    lT = OnnxTensor.createTensor(env, LongBuffer.wrap(langArr), longArrayOf(1L))
                    sess.run(mapOf("acoustic_165" to acT, "pitch_4" to pT, "lang_id" to lT)).use { res ->
                        val pf = res.get("phone_frame_logits").orElse(null) as? OnnxTensor
                            ?: error("Vox2Align-Lite 缺少输出 phone_frame_logits")
                        val sp = res.get("speech_logit").orElse(null) as? OnnxTensor
                            ?: error("Vox2Align-Lite 缺少输出 speech_logit")
                        val subOff = k0 - c0
                        val subLen = k1 - k0
                        val pfSub = FloatArray(subLen * vocabSize)
                        val pfBuf = pf.floatBuffer
                        pfBuf.position(subOff * vocabSize)
                        pfBuf.get(pfSub, 0, subLen * vocabSize)
                        val spSub = FloatArray(subLen)
                        val spBuf = sp.floatBuffer
                        spBuf.position(subOff)
                        spBuf.get(spSub, 0, subLen)
                        val weights = chunkBlendWeights(k0, k1, fade, isFirst, isLast)
                        for (i in 0 until subLen) {
                            val w = weights[i]
                            val dstFrame = k0 + i
                            wSum[dstFrame] += w
                            speechLogits[dstFrame] += spSub[i] * w
                            val srcBase = i * vocabSize
                            val dstBase = dstFrame * vocabSize
                            for (k in 0 until vocabSize) {
                                frameLogits[dstBase + k] += pfSub[srcBase + k] * w
                            }
                        }
                    }
                } finally {
                    runCatching { lT?.close() }
                    runCatching { pT?.close() }
                    runCatching { acT?.close() }
                }
            }
            for (t in 0 until frames) {
                val invW = 1f / max(wSum[t], 1e-6f)
                speechLogits[t] *= invW
                val dstBase = t * vocabSize
                for (k in 0 until vocabSize) frameLogits[dstBase + k] *= invW
            }
        }
        return frameLogits to speechLogits
    }

    suspend fun alignOnly(
        pcm: FloatArray,
        sampleRateHz: Int,
        langCode: String = "auto",
    ): AlignmentOnlyResult = withContext(Dispatchers.Default) {
        require(pcm.isNotEmpty()) { "输入音频不能为空" }
        val alignModel = sessionManager.resolvePackModelFile(MODEL_VOX2ALIGN)
            ?: error("声道重建与音素对齐包未安装 ($MODEL_VOX2ALIGN)")
        val pcm16k = AudioFrontend16kImpl.resampleMono(pcm, sampleRateHz, AudioFrontend16kImpl.SAMPLE_RATE_16K)
        val pitch50 = swiftF0Tracker.estimatePitch50Hz(pcm16k)
        val frames = pitch50.frames
        val m33F0 = FloatArray(frames) { idx ->
            if (pitch50.voicedMask[idx] > 0.5f && pitch50.rawF0Hz[idx] > 1f) pitch50.rawF0Hz[idx] else pitch50.interpolatedF0Hz[idx]
        }
        val (_, alignAc165) = AudioFrontend16kImpl.extractM33Acoustic165(pcm16k)
        val effectiveFrames = min(frames, alignAc165.size / 165)
        require(effectiveFrames > 0) { "音频过短，无法提取 50 Hz 声学帧" }
        val pitch4 = AudioFrontend16kImpl.computeM33PitchCues(pcm16k, m33F0.copyOf(effectiveFrames), pitch50.voicedMask.copyOf(effectiveFrames))
        val vocab = alignVocab()
        val langId = ALIGN_LANG_ID[langCode.trim().lowercase()] ?: 0L
        val (phoneFrameLogits, speechLogits) = runChunkedVox2Align(alignModel, alignAc165, pitch4, effectiveFrames, langId, vocab.size.coerceAtLeast(1))
        val speechProb = FloatArray(effectiveFrames) { i ->
            (1.0 / (1.0 + exp(-speechLogits[i].toDouble().coerceIn(-60.0, 60.0)))).toFloat()
        }
        val spans = decodePhoneSpans(phoneFrameLogits, speechProb, effectiveFrames, vocab)
        val durationSec = pcm16k.size.toDouble() / AudioFrontend16kImpl.SAMPLE_RATE_16K.toDouble()
        AlignmentOnlyResult(
            spans = spans,
            durationSec = durationSec,
            textGrid = buildTextGrid(spans, durationSec),
            alignScore = 0.85,
        )
    }

    suspend fun realtimeStep(
        sessionId: String,
        pcm16k: FloatArray,
        emitFrames: Int,
        includeTractGeometry: Boolean,
        includeTract3d: Boolean,
        includeTopology: Boolean,
        fps: Int = 25,
        resetSession: Boolean = false,
    ): RealtimeStepResult = withContext(Dispatchers.Default) {
        val t0 = System.nanoTime()
        if (resetSession) rtSessions.remove(sessionId)

        var rmsSq = 0.0
        for (v in pcm16k) rmsSq += v.toDouble() * v.toDouble()
        val isSilent = pcm16k.isEmpty() || kotlin.math.sqrt(rmsSq / max(1, pcm16k.size)) < 1.5e-3

        val tractModel = sessionManager.resolvePackModelFile(MODEL_VOX2TRACT)
        if (isSilent || tractModel == null || pcm16k.size < 320) {
            val nOut = emitFrames.coerceIn(1, 64)
            val m33Flat = FloatArray(nOut * 33) { c -> M33Contract.REST_M33_PHYS[c % 33] }
            val track = ArticulatoryTrack50Hz(nOut, m33Flat, FloatArray(nOut) { 120f }, FloatArray(nOut))
            val anim = if (includeTractGeometry) vtlEngine.extractM27AnimV3("JD2", track, fps) else emptyList()
            val ms = (System.nanoTime() - t0) / 1_000_000.0
            return@withContext RealtimeStepResult(
                silent = true,
                emitFrames = nOut,
                m33PhysFlat = m33Flat,
                f0Hz = FloatArray(nOut) { 120f },
                voiced = FloatArray(nOut),
                animFrames = anim,
                tract3dVerticesF32 = null,
                tract3dTopology = null,
                lastSnapshot = null,
                pcm24k = null,
                overlapLeftSamples = 0,
                computeMs = ms,
            )
        }

        val pitch50 = swiftF0Tracker.estimatePitch50Hz(pcm16k)
        val nFrames = pitch50.frames
        val (_, ac165) = AudioFrontend16kImpl.extractM33Acoustic165(pcm16k)
        val effFrames = min(nFrames, ac165.size / 165).coerceAtLeast(1)
        val f0 = FloatArray(effFrames) { i -> if (pitch50.voicedMask[i] > 0.5f && pitch50.rawF0Hz[i] > 1f) pitch50.rawF0Hz[i] else pitch50.interpolatedF0Hz[i] }
        val voiced = pitch50.voicedMask.copyOf(effFrames)
        val pitch4 = AudioFrontend16kImpl.computeM33PitchCues(pcm16k, f0, voiced)
        val m33Norm = runChunkedVox2Tract(tractModel, ac165, pitch4, effFrames)

        val emitCount = emitFrames.coerceIn(1, 64)
        val outPhys = FloatArray(emitCount * 33)
        val outF0 = FloatArray(emitCount)
        val outV = FloatArray(emitCount)
        val startIdx = max(0, effFrames - emitCount)
        for (k in 0 until emitCount) {
            val src = min(effFrames - 1, startIdx + k)
            val sOff = src * 33
            val dOff = k * 33
            for (j in 0 until 33) {
                val nVal = m33Norm[sOff + j].coerceIn(-1f, 1f)
                outPhys[dOff + j] = 0.5f * (nVal + 1f) * (M33Contract.M33_MAX[j] - M33Contract.M33_MIN[j]) + M33Contract.M33_MIN[j]
            }
            outF0[k] = f0[src]
            outV[k] = voiced[src]
        }

        val track = ArticulatoryTrack50Hz(emitCount, outPhys, outF0, outV)
        val anim = if (includeTractGeometry) vtlEngine.extractM27AnimV3("JD2", track, fps) else emptyList()

        var snap3d: VtlPoseSnapshot? = null
        var vertsF32: ByteArray? = null
        var topo: List<RealtimeMeshTopo>? = null
        if (includeTract3d) {
            val lastOff = (emitCount - 1) * 33
            val p19 = DoubleArray(19) { k ->
                val idx = M33Contract.M33_TO_VTL19[k]
                outPhys[lastOff + idx].coerceIn(M33Contract.M33_MIN[idx], M33Contract.M33_MAX[idx]).toDouble()
            }
            snap3d = vtlEngine.evalFullPoseSnapshot(
                speaker = "JD2",
                params19 = p19,
                sections = 65,
                sectionIndex = 32,
                includeMeshes = true,
                includeAllProfiles = false,
            )
            val totalFloats = snap3d.meshes.sumOf { it.vertices.size }
            val flatF = FloatArray(totalFloats)
            var cur = 0
            for (m in snap3d.meshes) {
                for (d in m.vertices) flatF[cur++] = d.toFloat()
            }
            vertsF32 = WavCodec.encodeFloat32LeBytes(flatF)
            if (includeTopology) {
                topo = snap3d.meshes.map { m ->
                    RealtimeMeshTopo(
                        name = m.name,
                        nv = m.vertices.size / 3,
                        ribs = m.ribs,
                        points = m.points,
                        trianglesU16 = WavCodec.encodeUInt16LeBytes(m.triangles),
                    )
                }
            }
        }

        val ms = (System.nanoTime() - t0) / 1_000_000.0
        RealtimeStepResult(
            silent = false,
            emitFrames = emitCount,
            m33PhysFlat = outPhys,
            f0Hz = outF0,
            voiced = outV,
            animFrames = anim,
            tract3dVerticesF32 = vertsF32,
            tract3dTopology = topo,
            lastSnapshot = snap3d,
            pcm24k = null,
            overlapLeftSamples = 0,
            computeMs = ms,
        )
    }

    fun buildTextGrid(spans: List<PhoneSpan>, durationSec: Double): String =
        Companion.buildTextGrid(spans, durationSec)

    private fun decodePhoneSpans(
        frameLogits: FloatArray,
        speechProb: FloatArray,
        frames: Int,
        vocab: List<String>,
    ): List<PhoneSpan> {
        if (frames == 0 || vocab.isEmpty()) return emptyList()
        val vSize = vocab.size
        val labels = Array(frames) { t ->
            if (speechProb[t] < 0.28f) {
                "sil"
            } else {
                val base = t * vSize
                var bestIdx = 0
                var bestScore = Float.NEGATIVE_INFINITY
                for (k in 0 until vSize) {
                    val v = frameLogits[base + k]
                    if (v > bestScore) {
                        bestScore = v
                        bestIdx = k
                    }
                }
                val sym = vocab.getOrElse(bestIdx) { "sil" }
                if (sym == "<blank>") "sil" else sym
            }
        }

        val spans = ArrayList<PhoneSpan>()
        var start = 0
        while (start < frames) {
            val cur = labels[start]
            var end = start + 1
            while (end < frames && labels[end] == cur) end++
            if (cur != "sil" && (end - start >= 2 || frames < 8)) {
                spans.add(PhoneSpan(startFrame50Hz = start, endFrame50Hz = end, ipa = cur, phase = "aligned"))
            }
            start = end
        }
        return spans
    }

    private fun rescueLowEnergySpeechProb(
        pcm16k: FloatArray,
        speechProb: FloatArray,
        m33PhysFlat: FloatArray,
        voicedMask: FloatArray,
        frames: Int,
    ): FloatArray {
        if (frames <= 0) return speechProb
        val out = speechProb.copyOf()
        val hop16k = 320
        val rms = FloatArray(frames)
        for (i in 0 until frames) {
            val s0 = i * hop16k
            val s1 = min(pcm16k.size, s0 + hop16k)
            if (s1 > s0) {
                var sq = 1e-12
                for (k in s0 until s1) {
                    val v = pcm16k[k].toDouble()
                    sq += v * v
                }
                rms[i] = kotlin.math.sqrt(sq / hop16k.toDouble()).toFloat()
            }
        }
        val sortedRms = rms.sortedArray()
        val rmsP95 = if (frames >= 5) sortedRms[((frames - 1) * 0.95).toInt()] else (sortedRms.maxOrNull() ?: 0f)
        if (rmsP95 <= 1e-4f) return out
        val rmsFloor = if (frames >= 10) sortedRms[((frames - 1) * 0.15).toInt()] else 0f
        val loThr = max(1.2e-3f, max(rmsFloor * 2.2f, rmsP95 * 0.020f))
        val hiThr = max(loThr * 2.2f, rmsP95 * 0.055f)
        val den = max(hiThr - loThr, 1e-5f)
        val energySoft = FloatArray(frames) { i -> ((rms[i] - loThr) / den).coerceIn(0f, 1f) }
        val energyBridged = if (frames >= 5) {
            FloatArray(frames) { i ->
                var mx = 0f
                for (d in -2..2) {
                    mx = max(mx, energySoft[(i + d).coerceIn(0, frames - 1)])
                }
                mx
            }
        } else {
            energySoft
        }
        for (i in 0 until frames) {
            val rawPr = m33PhysFlat[i * M33Contract.M33_WIDTH + 20]
            val prEvidence = ((rawPr - 140f) / 260f).coerceIn(0f, 1f)
            val vEvidence = voicedMask.getOrElse(i) { 0f }.coerceIn(0f, 1f)
            val evidence = max(prEvidence, vEvidence)
            val rescue = 0.94f * energyBridged[i] * evidence
            if (rescue > out[i]) out[i] = rescue
        }
        return out
    }

    companion object {
        private const val MODEL_VOX2TRACT = "Vox2Tract-Lite.onnx"
        private const val MODEL_VOX2ALIGN = "Vox2Align-Lite.onnx"
        private const val TRACT_CHUNK_FRAMES = 200
        private const val TRACT_CTX_FRAMES = 24
        private const val TRACT_FADE_FRAMES = 16
        private const val TRACT_MIN_TAIL_FRAMES = 64
        private const val ALIGN_CHUNK_FRAMES = 480
        private const val ALIGN_CTX_FRAMES = 32
        private const val ALIGN_FADE_FRAMES = 20
        private const val ALIGN_MIN_TAIL_FRAMES = 96
        private const val ALIGN_SIL_SEARCH_BACK = 60
        private const val ALIGN_SIL_SEARCH_FWD = 40
        private const val ACOUSTIC_WIDTH = 165
        private const val ACOUSTIC_ENERGY_COL = 160

        internal fun buildSymmetricChunkSpans(
            frames: Int,
            chunkFrames: Int,
            minTailFrames: Int,
            acoustic165: FloatArray? = null,
            searchBack: Int = 0,
            searchFwd: Int = 0,
        ): List<Pair<Int, Int>> {
            if (frames <= 0) return emptyList()
            if (frames <= chunkFrames + minTailFrames) return listOf(0 to frames)
            val spans = ArrayList<Pair<Int, Int>>()
            var pos = 0
            while (pos < frames) {
                if (frames - pos <= chunkFrames + minTailFrames) {
                    spans.add(pos to frames)
                    break
                }
                var split = pos + chunkFrames
                if (acoustic165 != null && (searchBack > 0 || searchFwd > 0)) {
                    val lo = max(pos + minTailFrames, split - searchBack)
                    val hi = min(frames - minTailFrames, split + searchFwd)
                    if (lo <= hi) {
                        var bestIdx = split
                        var bestEnergy = Double.POSITIVE_INFINITY
                        for (t in lo..hi) {
                            val s0 = max(0, t - 2)
                            val s1 = min(frames - 1, t + 2)
                            var sum = 0.0
                            var cnt = 0
                            for (k in s0..s1) {
                                sum += acoustic165[k * ACOUSTIC_WIDTH + ACOUSTIC_ENERGY_COL].toDouble()
                                cnt++
                            }
                            val avg = sum / max(1, cnt)
                            if (avg < bestEnergy) {
                                bestEnergy = avg
                                bestIdx = t
                            }
                        }
                        split = bestIdx
                    }
                }
                spans.add(pos to split)
                pos = split
            }
            return spans
        }

        internal fun chunkBlendWeights(
            k0: Int,
            k1: Int,
            fade: Int,
            isFirst: Boolean,
            isLast: Boolean,
        ): FloatArray {
            val length = (k1 - k0).coerceAtLeast(0)
            val w = FloatArray(length) { 1f }
            if (!isFirst && fade > 0) {
                val nL = min(fade, length)
                for (i in 0 until nL) {
                    w[i] *= (0.5 * (1.0 - cos(Math.PI * (i + 0.5) / fade.toDouble()))).toFloat()
                }
            }
            if (!isLast && fade > 0) {
                val nR = min(fade, length)
                for (i in 0 until nR) {
                    w[length - nR + i] *= (0.5 * (1.0 + cos(Math.PI * (i + 0.5) / fade.toDouble()))).toFloat()
                }
            }
            return w
        }

        private val ALIGN_LANG_ID: Map<String, Long> = mapOf(
            "auto" to 0L, "auto_ipa" to 0L, "ipa" to 0L,
            "zh" to 1L, "en" to 2L, "ja" to 3L, "ko" to 4L,
            "fa" to 5L, "ar" to 6L, "world" to 7L,
            "singing_zh" to 8L, "singing_en" to 9L,
        )

        fun buildTextGrid(spans: List<PhoneSpan>, durationSec: Double): String {
            val dur = max(0.02, round(durationSec * 1_000_000.0) / 1_000_000.0)
            val intervals = ArrayList<Triple<Double, Double, String>>()
            var cursor = 0.0
            for (sp in spans) {
                val s0 = (sp.startFrame50Hz * 0.02).coerceIn(cursor, dur)
                val s1 = (sp.endFrame50Hz * 0.02).coerceIn(s0, dur)
                if (s0 > cursor + 1e-4) {
                    intervals.add(Triple(cursor, s0, ""))
                }
                if (s1 > s0 + 1e-4) {
                    intervals.add(Triple(s0, s1, sp.ipa))
                    cursor = s1
                }
            }
            if (dur > cursor + 1e-4 || intervals.isEmpty()) {
                intervals.add(Triple(cursor, dur, ""))
            }
            return buildString {
                appendLine("File type = \"ooTextFile\"")
                appendLine("Object class = \"TextGrid\"")
                appendLine()
                appendLine("xmin = 0")
                appendLine("xmax = $dur")
                appendLine("tiers? <exists>")
                appendLine("size = 1")
                appendLine("item []:")
                appendLine("    item [1]:")
                appendLine("        class = \"IntervalTier\"")
                appendLine("        name = \"phones\"")
                appendLine("        xmin = 0")
                appendLine("        xmax = $dur")
                appendLine("        intervals: size = ${intervals.size}")
                intervals.forEachIndexed { i, (a, b, label) ->
                    appendLine("        intervals [${i + 1}]:")
                    appendLine("            xmin = $a")
                    appendLine("            xmax = $b")
                    appendLine("            text = \"${label.replace("\"", "\"\"")}\"")
                }
            }
        }
    }
}
