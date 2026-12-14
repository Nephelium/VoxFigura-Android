package com.voxfigura.android.core.engine

import ai.onnxruntime.OnnxTensor
import android.content.Context
import com.voxfigura.android.core.domain.CustomSpeakerProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.sqrt

/**
 * Extracts and persists a 512-dim normalized speaker embedding using `Vox2Spk-Lite.onnx`
 * after explicit informed user consent.
 */
class Vox2SpkEncoder(
    private val context: Context,
    private val sessionManager: EngineSessionManager,
) {
    private val embFile: File by lazy {
        File(context.noBackupFilesDir, "voxfigura_custom_speaker.f32")
    }

    private val _customSpeaker = MutableStateFlow(loadPersistedOrNull())
    val customSpeaker: StateFlow<CustomSpeakerProfile?> = _customSpeaker.asStateFlow()

    suspend fun extractEmbedding(pcm16k: FloatArray): FloatArray = withContext(Dispatchers.Default) {
        require(pcm16k.size >= AudioFrontend16kImpl.SAMPLE_RATE_16K / 2) {
            "音频至少需要 0.5 秒才可提取 512 维音色特征"
        }
        val modelFile = sessionManager.resolvePackModelFile(MODEL_ID)
            ?: error("音色声纹扩展包未安装 ($MODEL_ID)")

        val (frames, logMelFlat) = AudioFrontend16kImpl.extractSpeakerLogMel50Hz(pcm16k)
        val rawEmb = sessionManager.withSession(modelFile, intraOpThreads = 2) { env, sess ->
            val t = OnnxTensor.createTensor(
                env,
                FloatBuffer.wrap(logMelFlat),
                longArrayOf(1L, 80L, frames.toLong()),
            )
            try {
                sess.run(mapOf("log_mel" to t)).use { res ->
                    val outTensor = res.get("spk_emb").orElse(null) as? OnnxTensor
                        ?: error("Vox2Spk-Lite 缺少输出 spk_emb")
                    val arr = FloatArray(EMB_DIM)
                    outTensor.floatBuffer.get(arr)
                    arr
                }
            } finally {
                t.close()
            }
        }

        var sq = 0.0
        for (v in rawEmb) {
            require(v.isFinite()) { "Vox2Spk-Lite 输出包含非有限值" }
            sq += v.toDouble() * v.toDouble()
        }
        val norm = sqrt(sq).coerceAtLeast(1e-8)
        FloatArray(EMB_DIM) { (rawEmb[it] / norm).toFloat() }
    }

    suspend fun extractAndSave(
        pcm16k: FloatArray,
        labelZh: String = "自定义音色",
    ): CustomSpeakerProfile = withContext(Dispatchers.Default) {
        val normalized = extractEmbedding(pcm16k)

        withContext(Dispatchers.IO) {
            val bb = ByteBuffer.allocate(EMB_DIM * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (v in normalized) bb.putFloat(v)
            embFile.parentFile?.mkdirs()
            embFile.writeBytes(bb.array())
        }

        val profile = CustomSpeakerProfile(
            id = "custom-spk",
            labelZh = labelZh,
            embedding512 = normalized,
        )
        _customSpeaker.value = profile
        profile
    }

    fun clearCustomSpeaker() {
        runCatching {
            if (embFile.isFile) embFile.delete()
        }
        _customSpeaker.value = null
    }

    private fun loadPersistedOrNull(): CustomSpeakerProfile? {
        return runCatching {
            if (!embFile.isFile || embFile.length() != (EMB_DIM * 4).toLong()) return null
            val bytes = embFile.readBytes()
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val arr = FloatArray(EMB_DIM) { bb.getFloat() }
            if (!arr.all { it.isFinite() }) return null
            CustomSpeakerProfile(
                id = "custom-spk",
                labelZh = "自定义音色",
                embedding512 = arr,
            )
        }.getOrNull()
    }

    private companion object {
        const val MODEL_ID = "Vox2Spk-Lite.onnx"
        const val EMB_DIM = 512
    }
}
