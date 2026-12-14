package com.voxfigura.android.core.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

data class DecodedWav(
    val samples: FloatArray,
    val sampleRateHz: Int,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DecodedWav) return false
        return sampleRateHz == other.sampleRateHz && samples.contentEquals(other.samples)
    }

    override fun hashCode(): Int = 31 * samples.contentHashCode() + sampleRateHz
}

/**
 * Pure-JVM lossless RIFF/WAVE and raw PCM wire-format codec matching upstream Python/web contracts.
 */
object WavCodec {

    fun encodePcm16LeBytes(samples: FloatArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val clamped = samples[i].coerceIn(-1.0f, 1.0f)
            val s = (clamped * 32767.0f).roundToInt().coerceIn(-32768, 32767)
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }
        return out
    }

    fun decodePcm16LeBytes(bytes: ByteArray): FloatArray {
        require(bytes.size % 2 == 0) { "PCM16 byte length must be even, got ${bytes.size}" }
        val n = bytes.size / 2
        val out = FloatArray(n)
        for (i in 0 until n) {
            val lo = bytes[i * 2].toInt() and 0xFF
            val hi = bytes[i * 2 + 1].toInt()
            val signed = (hi shl 8) or lo
            out[i] = signed.toFloat() / 32768.0f
        }
        return out
    }

    fun encodeFloat32LeBytes(samples: FloatArray): ByteArray {
        val bb = ByteBuffer.allocate(samples.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (v in samples) bb.putFloat(v)
        return bb.array()
    }

    fun encodeUInt16LeBytes(indices: IntArray): ByteArray {
        val out = ByteArray(indices.size * 2)
        for (i in indices.indices) {
            val v = indices[i] and 0xFFFF
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        return out
    }

    fun encodePcm16Wav(samples: FloatArray, sampleRateHz: Int): ByteArray {
        require(sampleRateHz > 0) { "sampleRateHz must be > 0, got $sampleRateHz" }
        val pcmBytes = encodePcm16LeBytes(samples)
        val totalLen = 44 + pcmBytes.size
        val bb = ByteBuffer.allocate(totalLen).order(ByteOrder.LITTLE_ENDIAN)
        bb.put('R'.code.toByte()); bb.put('I'.code.toByte()); bb.put('F'.code.toByte()); bb.put('F'.code.toByte())
        bb.putInt(36 + pcmBytes.size)
        bb.put('W'.code.toByte()); bb.put('A'.code.toByte()); bb.put('V'.code.toByte()); bb.put('E'.code.toByte())
        bb.put('f'.code.toByte()); bb.put('m'.code.toByte()); bb.put('t'.code.toByte()); bb.put(' '.code.toByte())
        bb.putInt(16) // PCM fmt chunk size
        bb.putShort(1.toShort()) // audioFormat = PCM
        bb.putShort(1.toShort()) // numChannels = 1
        bb.putInt(sampleRateHz)
        bb.putInt(sampleRateHz * 2) // byteRate
        bb.putShort(2.toShort()) // blockAlign
        bb.putShort(16.toShort()) // bitsPerSample
        bb.put('d'.code.toByte()); bb.put('a'.code.toByte()); bb.put('t'.code.toByte()); bb.put('a'.code.toByte())
        bb.putInt(pcmBytes.size)
        bb.put(pcmBytes)
        return bb.array()
    }

    fun decodeWavToMonoFloat(wavBytes: ByteArray): DecodedWav {
        require(wavBytes.size >= 44) { "Invalid WAV header (< 44 bytes)" }
        val bb = ByteBuffer.wrap(wavBytes).order(ByteOrder.LITTLE_ENDIAN)
        fun tagAt(pos: Int): String = String(wavBytes, pos, 4, Charsets.US_ASCII)
        require(tagAt(0) == "RIFF" && tagAt(8) == "WAVE") { "Not a RIFF/WAVE file" }

        var audioFormat = 0
        var channels = 0
        var sampleRate = 0
        var bitsPerSample = 0
        var dataOffset = -1
        var dataSize = 0

        var cursor = 12
        while (cursor + 8 <= wavBytes.size) {
            val chunkId = tagAt(cursor)
            val chunkSize = bb.getInt(cursor + 4).toLong() and 0xFFFFFFFFL
            val payloadStart = cursor + 8
            val available = min(chunkSize, (wavBytes.size - payloadStart).toLong()).toInt().coerceAtLeast(0)
            if (chunkId == "fmt " && available >= 16) {
                audioFormat = bb.getShort(payloadStart).toInt() and 0xFFFF
                channels = bb.getShort(payloadStart + 2).toInt() and 0xFFFF
                sampleRate = bb.getInt(payloadStart + 4)
                bitsPerSample = bb.getShort(payloadStart + 14).toInt() and 0xFFFF
                if (audioFormat == 0xFFFE && available >= 40) {
                    // WAVE_FORMAT_EXTENSIBLE: subformat GUID first 2 bytes at offset 24
                    audioFormat = bb.getShort(payloadStart + 24).toInt() and 0xFFFF
                }
            } else if (chunkId == "data") {
                dataOffset = payloadStart
                dataSize = available
                break
            }
            val padded = chunkSize + (chunkSize and 1L)
            val nextCursor = payloadStart.toLong() + padded
            if (nextCursor <= cursor.toLong() || nextCursor > wavBytes.size.toLong()) break
            cursor = nextCursor.toInt()
        }

        require(channels >= 1 && sampleRate > 0 && dataOffset >= 0) {
            "Malformed WAV chunks (channels=$channels, sr=$sampleRate, dataOffset=$dataOffset)"
        }
        val bytesPerSample = bitsPerSample / 8
        require(bytesPerSample >= 1) { "Unsupported WAV bitsPerSample=$bitsPerSample" }
        val frameBytes = channels * bytesPerSample
        val frameCount = dataSize / frameBytes
        val out = FloatArray(frameCount)

        for (i in 0 until frameCount) {
            val framePos = dataOffset + i * frameBytes
            var sum = 0.0
            for (ch in 0 until channels) {
                val p = framePos + ch * bytesPerSample
                val v = when {
                    audioFormat == 3 && bitsPerSample == 32 -> bb.getFloat(p).toDouble()
                    audioFormat == 1 && bitsPerSample == 16 -> bb.getShort(p).toDouble() / 32768.0
                    audioFormat == 1 && bitsPerSample == 8 -> ((wavBytes[p].toInt() and 0xFF) - 128) / 128.0
                    audioFormat == 1 && bitsPerSample == 24 -> {
                        val b0 = wavBytes[p].toInt() and 0xFF
                        val b1 = wavBytes[p + 1].toInt() and 0xFF
                        val b2 = wavBytes[p + 2].toInt()
                        val raw = (b2 shl 16) or (b1 shl 8) or b0
                        raw.toDouble() / 8388608.0
                    }
                    audioFormat == 1 && bitsPerSample == 32 -> bb.getInt(p).toDouble() / 2147483648.0
                    else -> throw IllegalArgumentException(
                        "Unsupported WAV format=$audioFormat bits=$bitsPerSample",
                    )
                }
                sum += if (v.isFinite()) v else 0.0
            }
            out[i] = (sum / channels.toDouble()).toFloat()
        }
        return DecodedWav(samples = out, sampleRateHz = sampleRate)
    }

    fun applyAudioGain(samples: FloatArray, mode: String = "peak"): FloatArray {
        val normMode = mode.trim().lowercase()
        require(normMode == "peak" || normMode == "original") {
            "Unsupported audio_gain='$mode' (expected 'peak' or 'original')"
        }
        if (samples.isEmpty()) return FloatArray(0)
        if (normMode == "original") {
            return FloatArray(samples.size) { i -> samples[i].coerceIn(-0.98f, 0.98f) }
        }
        var peak = 0f
        for (v in samples) {
            val a = abs(v)
            if (a > peak) peak = a
        }
        if (peak <= 1e-4f) return FloatArray(samples.size) { i -> samples[i].coerceIn(-0.98f, 0.98f) }
        val scale = (0.891f / peak).coerceAtMost(12.0f)
        return FloatArray(samples.size) { i -> (samples[i] * scale).coerceIn(-0.98f, 0.98f) }
    }
}
