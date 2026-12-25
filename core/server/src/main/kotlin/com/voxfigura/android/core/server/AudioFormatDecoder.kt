package com.voxfigura.android.core.server

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import com.voxfigura.android.core.engine.DecodedWav
import com.voxfigura.android.core.engine.WavCodec
import java.io.File
import java.nio.ByteOrder

/**
 * Raised when an input audio clip exceeds the configured duration ceiling.
 */
class AudioDurationExceededException(message: String) : IllegalArgumentException(message)

/**
 * Pluggable compressed-audio fallback decoder (e.g. MP3, M4A/AAC, OGG/Opus, FLAC) used when
 * input bytes are not a RIFF/WAVE container. Keeps pure-JVM routes unit-testable without Robolectric.
 */
fun interface CompressedAudioDecoder {
    fun decodeToMonoFloat(bytes: ByteArray, hintFilename: String?): DecodedWav

    fun decodeToMonoFloat(bytes: ByteArray, hintFilename: String?, maxDurationSec: Double): DecodedWav =
        decodeToMonoFloat(bytes, hintFilename)
}

internal object AudioFormatDecoder {
    const val DEFAULT_MAX_DURATION_SEC: Double = 65.0
    const val MAX_DECODE_DURATION_SEC: Double = 600.0

    private val ALLOWED_EXTS = setOf(
        "mp3", "m4a", "aac", "ogg", "oga", "opus", "flac", "wav", "webm",
        "mp4", "mkv", "mka", "amr", "3gp", "aif", "aiff", "mp2",
    )

    private val BLOCKED_PLAYLIST_PREFIXES = listOf(
        "ffconcat", "#extm3u", "#ext-x-", "[playlist]", "<asx", "<smil",
        "#!", "<?xml", "<html", "<!doctype",
    )
    private val BLOCKED_PLAYLIST_SUBSTRINGS = listOf(
        "ffconcat", "#extm3u", "#ext-x-", "[playlist]", "<asx", "<smil",
    )

    fun formatDurationExceeded(actualSec: Double, maxSec: Double): String {
        var actualTxt = String.format(java.util.Locale.US, "%.1f", actualSec)
        val maxTxt = String.format(java.util.Locale.US, "%.1f", maxSec)
        if (actualTxt == maxTxt) {
            actualTxt = String.format(java.util.Locale.US, "%.2f", actualSec)
        }
        return "音频时长 ${actualTxt}s 超过上限 ${maxTxt}s"
    }

    fun validateHeaderSafe(bytes: ByteArray, hintFilename: String? = null) {
        if (bytes.isEmpty()) throw IllegalArgumentException("输入音频内容为空")
        val headLen = minOf(bytes.size, 4096)
        val isAmr = headLen >= 5 &&
            bytes[0] == '#'.code.toByte() &&
            bytes[1] == '!'.code.toByte() &&
            bytes[2] == 'A'.code.toByte() &&
            bytes[3] == 'M'.code.toByte() &&
            bytes[4] == 'R'.code.toByte()
        var start = 0
        if (headLen >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            start = 3
        }
        while (start < headLen && bytes[start].toInt().let { it == 0x20 || it == 0x09 || it == 0x0A || it == 0x0D }) {
            start++
        }
        val headStr = String(bytes, start, headLen - start, Charsets.ISO_8859_1).lowercase(java.util.Locale.US)
        val label = hintFilename?.takeIf { it.isNotBlank() } ?: "audio"
        for (bad in BLOCKED_PLAYLIST_PREFIXES) {
            if (bad == "#!" && isAmr) continue
            if (headStr.startsWith(bad) || (bad in BLOCKED_PLAYLIST_SUBSTRINGS && bad in headStr)) {
                throw IllegalArgumentException("拒绝解码播放列表或脚本文件 ($label)")
            }
        }
    }

    fun isRiffWaveBytes(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        return bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'A'.code.toByte() &&
            bytes[10] == 'V'.code.toByte() &&
            bytes[11] == 'E'.code.toByte()
    }

    fun decodeAudioBytesToMonoFloat(
        bytes: ByteArray,
        hintFilename: String? = null,
        fallback: CompressedAudioDecoder? = null,
        maxDurationSec: Double? = null,
    ): DecodedWav {
        validateHeaderSafe(bytes, hintFilename)
        val decoded = if (isRiffWaveBytes(bytes)) {
            WavCodec.decodeWavToMonoFloat(bytes)
        } else {
            val dec = fallback ?: throw IllegalArgumentException("Not a RIFF/WAVE file")
            if (maxDurationSec != null) {
                dec.decodeToMonoFloat(bytes, hintFilename, maxDurationSec)
            } else {
                dec.decodeToMonoFloat(bytes, hintFilename)
            }
        }
        if (maxDurationSec != null && decoded.sampleRateHz > 0) {
            val maxSamples = kotlin.math.round(maxDurationSec * decoded.sampleRateHz.toDouble()).toLong()
            if (decoded.samples.size.toLong() > maxSamples) {
                val actualSec = decoded.samples.size.toDouble() / decoded.sampleRateHz.toDouble()
                throw AudioDurationExceededException(formatDurationExceeded(actualSec, maxDurationSec))
            }
        }
        return decoded
    }

    fun ensureRiffWavBytes(
        bytes: ByteArray,
        hintFilename: String? = null,
        fallback: CompressedAudioDecoder? = null,
        maxDurationSec: Double? = null,
    ): ByteArray {
        validateHeaderSafe(bytes, hintFilename)
        if (isRiffWaveBytes(bytes)) {
            if (maxDurationSec != null) {
                decodeAudioBytesToMonoFloat(bytes, hintFilename, fallback, maxDurationSec)
            }
            return bytes
        }
        val decoded = decodeAudioBytesToMonoFloat(bytes, hintFilename, fallback, maxDurationSec)
        return WavCodec.encodePcm16Wav(decoded.samples, decoded.sampleRateHz)
    }

    fun transcodeToWavBytes(
        bytes: ByteArray,
        hintFilename: String? = null,
        fallback: CompressedAudioDecoder? = null,
        maxDurationSec: Double = MAX_DECODE_DURATION_SEC,
    ): ByteArray {
        val decoded = decodeAudioBytesToMonoFloat(bytes, hintFilename, fallback, maxDurationSec)
        return WavCodec.encodePcm16Wav(decoded.samples, decoded.sampleRateHz)
    }

    internal fun safeTempSuffix(hintFilename: String?): String {
        val ext = hintFilename
            ?.substringAfterLast('.', "")
            ?.trim()
            ?.lowercase()
            .orEmpty()
        return if (ext in ALLOWED_EXTS) ".$ext" else ".bin"
    }
}

/**
 * Android hardware/platform [MediaExtractor] + [MediaCodec] decoder converting compressed audio
 * containers (MP3, M4A/AAC, OGG/Opus, FLAC, WebM) into mono Float32 PCM matching [WavCodec.DecodedWav].
 */
class AndroidMediaAudioDecoder(
    private val cacheDir: File,
) : CompressedAudioDecoder {
    override fun decodeToMonoFloat(bytes: ByteArray, hintFilename: String?): DecodedWav =
        decodeToMonoFloat(bytes, hintFilename, AudioFormatDecoder.DEFAULT_MAX_DURATION_SEC)

    override fun decodeToMonoFloat(
        bytes: ByteArray,
        hintFilename: String?,
        maxDurationSec: Double,
    ): DecodedWav {
        require(bytes.size >= 12) { "音频数据过短，无法解码" }
        val limitSec = maxDurationSec.coerceIn(0.05, AudioFormatDecoder.MAX_DECODE_DURATION_SEC)
        cacheDir.mkdirs()
        val tmpFile = File.createTempFile("vf_dec_", AudioFormatDecoder.safeTempSuffix(hintFilename), cacheDir)
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            tmpFile.writeBytes(bytes)
            extractor.setDataSource(tmpFile.absolutePath)

            var audioTrackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    trackFormat = fmt
                    break
                }
            }
            require(audioTrackIndex >= 0 && trackFormat != null) { "未找到有效音频轨道" }
            extractor.selectTrack(audioTrackIndex)

            val mime = trackFormat.getString(MediaFormat.KEY_MIME).orEmpty()
            var sampleRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceIn(8000, 192000)
            } else {
                48000
            }
            var channelCount = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            } else {
                1
            }
            var pcmEncoding = if (trackFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                trackFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }

            val dec = MediaCodec.createDecoderByType(mime)
            codec = dec
            dec.configure(trackFormat, null, null, 0)
            dec.start()

            val info = MediaCodec.BufferInfo()
            val monoChunks = ArrayList<FloatArray>(32)
            var totalMonoSamples = 0
            var maxMonoSamples = kotlin.math.ceil(limitSec * sampleRate.toDouble()).toInt().coerceAtLeast(1)

            var inputDone = false
            var outputDone = false
            var emptyPollsAfterEos = 0
            var noProgressPolls = 0
            val deadlineMs = System.currentTimeMillis() + (if (limitSec > 90.0) 60_000L else 20_000L)

            while (!outputDone) {
                var madeProgress = false
                if (!inputDone) {
                    val inIdx = dec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        madeProgress = true
                        val inBuf = dec.getInputBuffer(inIdx)
                        val sampleSize = if (inBuf != null) extractor.readSampleData(inBuf, 0) else -1
                        if (sampleSize < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            dec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime.coerceAtLeast(0L), 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = dec.dequeueOutputBuffer(info, 10_000L)
                when {
                    outIdx >= 0 -> {
                        madeProgress = true
                        emptyPollsAfterEos = 0
                        if (info.size > 0) {
                            val outBuf = dec.getOutputBuffer(outIdx)
                            if (outBuf != null) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                val mono = extractMonoChunk(outBuf, info.size, channelCount, pcmEncoding)
                                if (mono.isNotEmpty()) {
                                    if (totalMonoSamples + mono.size > maxMonoSamples) {
                                        dec.releaseOutputBuffer(outIdx, false)
                                        val actualSec = (totalMonoSamples + mono.size).toDouble() / sampleRate.toDouble()
                                        throw AudioDurationExceededException(
                                            AudioFormatDecoder.formatDurationExceeded(actualSec, limitSec),
                                        )
                                    }
                                    monoChunks.add(mono)
                                    totalMonoSamples += mono.size
                                }
                            }
                        }
                        dec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        madeProgress = true
                        val outFmt = dec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceIn(8000, 192000)
                            maxMonoSamples = kotlin.math.ceil(limitSec * sampleRate.toDouble()).toInt().coerceAtLeast(1)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channelCount = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            pcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                    }
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (inputDone && ++emptyPollsAfterEos > 500) {
                            outputDone = true
                        }
                    }
                }
                if (madeProgress) {
                    noProgressPolls = 0
                } else if (++noProgressPolls > 2000 || System.currentTimeMillis() > deadlineMs) {
                    if (inputDone && totalMonoSamples > 0) {
                        outputDone = true
                    } else {
                        throw IllegalArgumentException("音频解码超时或无解码输出")
                    }
                }
            }

            require(totalMonoSamples > 0) { "音频解码输出为空" }
            val merged = FloatArray(totalMonoSamples)
            var cursor = 0
            for (chunk in monoChunks) {
                System.arraycopy(chunk, 0, merged, cursor, chunk.size)
                cursor += chunk.size
            }
            return DecodedWav(samples = merged, sampleRateHz = sampleRate)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
            runCatching { tmpFile.delete() }
        }
    }

    private fun extractMonoChunk(
        buf: java.nio.ByteBuffer,
        byteLen: Int,
        channels: Int,
        pcmEncoding: Int,
    ): FloatArray {
        val ch = channels.coerceAtLeast(1)
        return when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val totalFloats = byteLen / 4
                val frames = totalFloats / ch
                val out = FloatArray(frames)
                val fb = buf.slice().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                for (i in 0 until frames) {
                    var sum = 0f
                    for (c in 0 until ch) {
                        val v = fb.get()
                        sum += if (v.isFinite()) v else 0f
                    }
                    out[i] = (sum / ch).coerceIn(-1f, 1f)
                }
                out
            }
            AudioFormat.ENCODING_PCM_8BIT -> {
                val frames = byteLen / ch
                val out = FloatArray(frames)
                for (i in 0 until frames) {
                    var sum = 0f
                    for (c in 0 until ch) {
                        val u = buf.get().toInt() and 0xFF
                        sum += (u - 128) / 128f
                    }
                    out[i] = (sum / ch).coerceIn(-1f, 1f)
                }
                out
            }
            AudioFormat.ENCODING_PCM_16BIT -> {
                val totalShorts = byteLen / 2
                val frames = totalShorts / ch
                val out = FloatArray(frames)
                val sb = buf.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                for (i in 0 until frames) {
                    var sum = 0f
                    for (c in 0 until ch) {
                        sum += sb.get().toFloat() / 32768f
                    }
                    out[i] = (sum / ch).coerceIn(-1f, 1f)
                }
                out
            }
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                val frameBytes = 3 * ch
                val frames = byteLen / frameBytes
                val out = FloatArray(frames)
                val slice = buf.slice()
                for (i in 0 until frames) {
                    var sum = 0f
                    for (c in 0 until ch) {
                        val b0 = slice.get().toInt() and 0xFF
                        val b1 = slice.get().toInt() and 0xFF
                        val b2 = slice.get().toInt()
                        val sample = b0 or (b1 shl 8) or (b2 shl 16)
                        sum += sample / 8_388_608f
                    }
                    out[i] = (sum / ch).coerceIn(-1f, 1f)
                }
                out
            }
            AudioFormat.ENCODING_PCM_32BIT -> {
                val totalInts = byteLen / 4
                val frames = totalInts / ch
                val out = FloatArray(frames)
                val ib = buf.slice().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
                for (i in 0 until frames) {
                    var sum = 0.0
                    for (c in 0 until ch) {
                        sum += ib.get().toDouble() / 2_147_483_648.0
                    }
                    out[i] = (sum / ch).coerceIn(-1.0, 1.0).toFloat()
                }
                out
            }
            else -> throw IllegalArgumentException("不支持的 PCM 编码格式: $pcmEncoding")
        }
    }
}
