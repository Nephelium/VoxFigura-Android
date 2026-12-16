package com.voxfigura.android.core.server

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Build
import android.util.Log
import android.view.Surface
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Production Android hardware/platform MP4 encoder backend using `MediaCodec` (H.264 `COLOR_FormatSurface`
 * via headless EGL 1.4 / GLES 2.0 + AAC-LC `audio/mp4a-latm`) and `MediaMuxer`, followed by Fast-Start
 * `moov` relocation. Compatible with `minSdk = 26` and zero third-party native dependencies.
 */
class AndroidMediaCodecEncoderBackend(
    private val cacheDir: File,
) : StudioMediaEncoderBackend {

    private val probeCache = ConcurrentHashMap<Int, EncoderProbeResult>()

    override fun probeEncoder(fps: Int): EncoderProbeResult {
        return probeCache.computeIfAbsent(fps) { targetFps ->
            val candidates = discoverAvcEncoders(1920, 1080, targetFps)
            val primary = candidates.firstOrNull()
            when {
                primary != null && primary.hardware -> EncoderProbeResult(
                    encoder = primary.name,
                    encoderLabel = "Android 硬件 · H.264",
                )
                primary != null -> EncoderProbeResult(
                    encoder = primary.name,
                    encoderLabel = "Android 软件 · H.264",
                )
                else -> EncoderProbeResult(
                    encoder = "android-mediacodec-avc",
                    encoderLabel = "Android MediaCodec · H.264",
                )
            }
        }
    }

    override fun openMp4Session(
        workDir: File,
        fps: Int,
        videoBitrateBps: Int?,
    ): VideoFrameMp4Session {
        workDir.mkdirs()
        return AndroidMediaCodecMp4Session(
            workDir = workDir,
            fps = fps.coerceIn(8, 60),
            requestedVideoBitrateBps = videoBitrateBps,
        )
    }

    override fun transcodeWavToM4a(wavFile: File, outputFile: File, bitrateBps: Int) {
        val tempM4a = File(outputFile.parentFile ?: cacheDir, "${outputFile.name}.raw.m4a")
        try {
            encodeWavToAacM4a(
                wavFile = wavFile,
                outputM4a = tempM4a,
                bitrateBps = bitrateBps,
                maxDurationUs = null,
                aborted = AtomicBoolean(false),
            )
            finalizeFastStart(tempM4a, outputFile)
        } finally {
            runCatching { tempM4a.delete() }
        }
    }

    private data class AvcCandidate(
        val name: String,
        val hardware: Boolean,
        val supportsRate: Boolean,
    )

    companion object {
        private const val TAG = "VoxFiguraMp4"
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val MAX_DIM = 3840
        private const val DRAIN_EOS_DEADLINE_MS = 30_000L

        private fun isSoftwareCodec(info: MediaCodecInfo): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                if (info.isSoftwareOnly) return true
                if (info.isHardwareAccelerated) return false
            }
            val lower = info.name.lowercase()
            return lower.startsWith("omx.google.") ||
                lower.startsWith("c2.android.") ||
                lower.startsWith("omx.ffmpeg.") ||
                lower.contains(".sw.") ||
                lower.contains("software")
        }

        private fun discoverAvcEncoders(width: Int, height: Int, fps: Int): List<AvcCandidate> {
            val list = runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos }
                .getOrDefault(emptyArray())
            val out = ArrayList<AvcCandidate>()
            for (info in list) {
                if (!info.isEncoder) continue
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && info.isAlias) continue
                val caps = runCatching { info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC) }.getOrNull()
                    ?: continue
                val hasSurface = caps.colorFormats.any { it == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface }
                if (!hasSurface) continue
                val vCaps = caps.videoCapabilities ?: continue
                if (!vCaps.isSizeSupported(width, height)) continue
                val supportsRate = runCatching { vCaps.areSizeAndRateSupported(width, height, fps.toDouble()) }
                    .getOrDefault(true)
                out.add(
                    AvcCandidate(
                        name = info.name,
                        hardware = !isSoftwareCodec(info),
                        supportsRate = supportsRate,
                    ),
                )
            }
            // Prefer: hardware + rate-supported > hardware > software + rate-supported > software
            out.sortWith(
                compareByDescending<AvcCandidate> { it.hardware }
                    .thenByDescending { it.supportsRate }
                    .thenBy { it.name },
            )
            return out
        }

        private fun computeTargetVideoBitrate(width: Int, height: Int, fps: Int): Int {
            val pixels = width.toDouble() * height.toDouble()
            val refPixels = 1920.0 * 1080.0
            val base1080 = if (fps >= 50) 14_000_000.0 else 10_000_000.0
            val scaled = base1080 * (pixels / refPixels)
            return scaled.toInt().coerceIn(2_500_000, 18_000_000)
        }

        private fun finalizeFastStart(rawMp4: File, outputFile: File) {
            if (outputFile.exists()) outputFile.delete()
            val relocated = runCatching {
                Mp4FastStartRelocator.relocateMoovToFront(rawMp4, outputFile)
            }.getOrDefault(false)
            if (relocated && outputFile.isFile && outputFile.length() > 0L) {
                runCatching { rawMp4.delete() }
                return
            }
            runCatching { outputFile.delete() }
            if (!rawMp4.renameTo(outputFile)) {
                rawMp4.copyTo(outputFile, overwrite = true)
                runCatching { rawMp4.delete() }
            }
        }

        private fun encodeWavToAacM4a(
            wavFile: File,
            outputM4a: File,
            bitrateBps: Int,
            maxDurationUs: Long?,
            aborted: AtomicBoolean,
        ) {
            val wav = MediaContainerParsers.parseWavPcmHeader(wavFile, requireExactRiffSize = false)
                ?: throw IllegalArgumentException("无法解析混音 WAV 音频头")
            val sampleRate = wav.sampleRateHz
            val channels = wav.channels
            val maxFrames = if (maxDurationUs != null && maxDurationUs > 0L) {
                minOf(wav.totalFrames, (maxDurationUs * sampleRate.toLong() + 999_999L) / 1_000_000L)
            } else {
                wav.totalFrames
            }
            require(maxFrames > 0L) { "音频轨道为空" }

            var codec: MediaCodec? = null
            var muxer: MediaMuxer? = null
            var muxerStarted = false
            try {
                val aacCodec = configureAacEncoder(sampleRate, channels, bitrateBps)
                codec = aacCodec
                aacCodec.start()

                val audioMuxer = MediaMuxer(outputM4a.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                muxer = audioMuxer

                val info = MediaCodec.BufferInfo()
                var trackIndex = -1
                var lastPtsUs = -1L
                var inputDone = false
                var outputDone = false
                var framesRead = 0L
                val deadlineMs = System.currentTimeMillis() + 120_000L

                RandomAccessFile(wavFile, "r").use { raf ->
                    raf.seek(wav.dataOffset)
                    val readScratch = ByteArray(16384)
                    val pcm16Scratch = ByteArray(16384)

                    while (!outputDone) {
                        if (aborted.get()) throw IllegalStateException("成片导出已取消")
                        if (System.currentTimeMillis() > deadlineMs) {
                            throw IllegalStateException("AAC 音频编码超时")
                        }

                        if (!inputDone) {
                            val inIdx = aacCodec.dequeueInputBuffer(10_000L)
                            if (inIdx >= 0) {
                                val inBuf = aacCodec.getInputBuffer(inIdx)
                                val remainingFrames = maxFrames - framesRead
                                if (inBuf == null || remainingFrames <= 0L) {
                                    val eosPtsUs = (framesRead * 1_000_000L) / sampleRate.toLong()
                                    aacCodec.queueInputBuffer(inIdx, 0, 0, eosPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputDone = true
                                } else {
                                    val outFrameBytes = channels * 2
                                    val maxOutFrames = minOf(
                                        remainingFrames,
                                        (inBuf.capacity() / outFrameBytes).toLong(),
                                        (pcm16Scratch.size / outFrameBytes).toLong(),
                                        (readScratch.size / wav.blockAlign).toLong(),
                                    ).toInt().coerceAtLeast(1)
                                    val bytesToRead = maxOutFrames * wav.blockAlign
                                    val got = raf.read(readScratch, 0, bytesToRead)
                                    val gotFrames = if (got > 0) got / wav.blockAlign else 0
                                    if (gotFrames <= 0) {
                                        val eosPtsUs = (framesRead * 1_000_000L) / sampleRate.toLong()
                                        aacCodec.queueInputBuffer(inIdx, 0, 0, eosPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                        inputDone = true
                                    } else {
                                        val ptsUs = (framesRead * 1_000_000L) / sampleRate.toLong()
                                        inBuf.clear()
                                        val pcmBytesWritten: Int = if (wav.audioFormat == 1) {
                                            val byteCount = gotFrames * outFrameBytes
                                            inBuf.put(readScratch, 0, byteCount)
                                            byteCount
                                        } else {
                                            // Convert IEEE Float 32-bit LE -> Signed 16-bit LE
                                            val sampleCount = gotFrames * channels
                                            val fb = ByteBuffer.wrap(readScratch, 0, gotFrames * wav.blockAlign)
                                                .order(ByteOrder.LITTLE_ENDIAN)
                                            var outPos = 0
                                            for (s in 0 until sampleCount) {
                                                val f = fb.float
                                                val clamped = if (f.isNaN()) 0f else f.coerceIn(-1f, 1f)
                                                val v = kotlin.math.round(clamped * 32767f).toInt().coerceIn(-32768, 32767)
                                                pcm16Scratch[outPos++] = (v and 0xFF).toByte()
                                                pcm16Scratch[outPos++] = ((v ushr 8) and 0xFF).toByte()
                                            }
                                            inBuf.put(pcm16Scratch, 0, outPos)
                                            outPos
                                        }
                                        framesRead += gotFrames.toLong()
                                        aacCodec.queueInputBuffer(inIdx, 0, pcmBytesWritten, ptsUs, 0)
                                    }
                                }
                            }
                        }

                        var draining = true
                        while (draining) {
                            val outIdx = aacCodec.dequeueOutputBuffer(info, if (inputDone) 10_000L else 0L)
                            when {
                                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> draining = false
                                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                    if (!muxerStarted) {
                                        trackIndex = audioMuxer.addTrack(aacCodec.outputFormat)
                                        audioMuxer.start()
                                        muxerStarted = true
                                    }
                                }
                                outIdx >= 0 -> {
                                    val outBuf = aacCodec.getOutputBuffer(outIdx)
                                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                    if (!isConfig && info.size > 0 && outBuf != null && muxerStarted) {
                                        if (lastPtsUs >= 0L && info.presentationTimeUs <= lastPtsUs) {
                                            info.presentationTimeUs = lastPtsUs + 1L
                                        }
                                        lastPtsUs = info.presentationTimeUs
                                        outBuf.position(info.offset)
                                        outBuf.limit(info.offset + info.size)
                                        audioMuxer.writeSampleData(trackIndex, outBuf, info)
                                    }
                                    val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                                    aacCodec.releaseOutputBuffer(outIdx, false)
                                    if (isEos) {
                                        outputDone = true
                                        draining = false
                                    }
                                }
                            }
                        }
                    }
                }
                if (!muxerStarted) {
                    throw IllegalStateException("AAC 音频编码器未输出有效帧")
                }
            } finally {
                runCatching { codec?.stop() }
                runCatching { codec?.release() }
                if (muxerStarted) {
                    runCatching { muxer?.stop() }
                }
                runCatching { muxer?.release() }
            }
        }

        private fun configureAacEncoder(sampleRate: Int, channels: Int, bitrateBps: Int): MediaCodec {
            val candidates = listOf(bitrateBps, minOf(bitrateBps, 192_000), 128_000).distinct()
            var lastError: Exception? = null
            for (br in candidates) {
                var codec: MediaCodec? = null
                try {
                    codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                    val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
                        setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                        setInteger(MediaFormat.KEY_BIT_RATE, br)
                        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65536)
                    }
                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    return codec
                } catch (err: Exception) {
                    lastError = err
                    runCatching { codec?.release() }
                }
            }
            throw IllegalStateException("设备不支持 AAC 音频编码: ${lastError?.message}", lastError)
        }

        private fun remuxVideoAndAudio(
            videoMp4: File,
            audioM4a: File,
            muxedOut: File,
            aborted: AtomicBoolean,
        ) {
            val videoExtractor = MediaExtractor()
            val audioExtractor = MediaExtractor()
            var muxer: MediaMuxer? = null
            var muxerStarted = false
            try {
                videoExtractor.setDataSource(videoMp4.absolutePath)
                audioExtractor.setDataSource(audioM4a.absolutePath)

                val vSrcIdx = findTrackIndex(videoExtractor, "video/")
                val aSrcIdx = findTrackIndex(audioExtractor, "audio/")
                require(vSrcIdx >= 0) { "临时视频轨缺失" }
                require(aSrcIdx >= 0) { "临时音频轨缺失" }

                videoExtractor.selectTrack(vSrcIdx)
                audioExtractor.selectTrack(aSrcIdx)

                val outMuxer = MediaMuxer(muxedOut.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                muxer = outMuxer
                val vDstIdx = outMuxer.addTrack(videoExtractor.getTrackFormat(vSrcIdx))
                val aDstIdx = outMuxer.addTrack(audioExtractor.getTrackFormat(aSrcIdx))
                outMuxer.start()
                muxerStarted = true

                var buf = ByteBuffer.allocateDirect(2 * 1024 * 1024)
                val info = MediaCodec.BufferInfo()
                var vHas = videoExtractor.sampleTrackIndex >= 0
                var aHas = audioExtractor.sampleTrackIndex >= 0
                var lastVPts = -1L
                var lastAPts = -1L

                while (vHas || aHas) {
                    if (aborted.get()) throw IllegalStateException("成片混流已取消")
                    val pickVideo = vHas && (!aHas || videoExtractor.sampleTime <= audioExtractor.sampleTime)
                    val extractor = if (pickVideo) videoExtractor else audioExtractor
                    val dstTrack = if (pickVideo) vDstIdx else aDstIdx

                    var sampleSize: Int
                    while (true) {
                        buf.clear()
                        try {
                            sampleSize = extractor.readSampleData(buf, 0)
                            break
                        } catch (ex: IllegalArgumentException) {
                            if (buf.capacity() >= 16 * 1024 * 1024) throw ex
                            buf = ByteBuffer.allocateDirect(buf.capacity() * 2)
                        }
                    }

                    if (sampleSize < 0) {
                        if (pickVideo) vHas = false else aHas = false
                        continue
                    }

                    var ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                    if (pickVideo) {
                        if (lastVPts >= 0L && ptsUs <= lastVPts) ptsUs = lastVPts + 1L
                        lastVPts = ptsUs
                    } else {
                        if (lastAPts >= 0L && ptsUs <= lastAPts) ptsUs = lastAPts + 1L
                        lastAPts = ptsUs
                    }

                    val extFlags = extractor.sampleFlags
                    var codecFlags = 0
                    if ((extFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                    }
                    info.set(0, sampleSize, ptsUs, codecFlags)
                    buf.position(0)
                    buf.limit(sampleSize)
                    outMuxer.writeSampleData(dstTrack, buf, info)

                    val advanced = extractor.advance()
                    if (pickVideo) {
                        vHas = advanced && videoExtractor.sampleTrackIndex >= 0
                    } else {
                        aHas = advanced && audioExtractor.sampleTrackIndex >= 0
                    }
                }
            } finally {
                if (muxerStarted) {
                    runCatching { muxer?.stop() }
                }
                runCatching { muxer?.release() }
                runCatching { videoExtractor.release() }
                runCatching { audioExtractor.release() }
            }
        }

        private fun findTrackIndex(extractor: MediaExtractor, mimePrefix: String): Int {
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith(mimePrefix)) return i
            }
            return -1
        }
    }

    /**
     * Stateful single-session H.264 video encoder backed by one dedicated EGL thread, streaming
     * decoded JPEG/PNG frames directly into a GPU Surface + `MediaCodec` + temporary `video.mp4`.
     */
    private class AndroidMediaCodecMp4Session(
        private val workDir: File,
        private val fps: Int,
        private val requestedVideoBitrateBps: Int?,
    ) : VideoFrameMp4Session {

        private val aborted = AtomicBoolean(false)
        private val closed = AtomicBoolean(false)
        private val eglExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "vf-mp4-egl").apply { isDaemon = true }
        }

        private val videoOnlyFile = File(workDir, "video-track.mp4")

        // Owned strictly by eglExecutor thread
        private var initialized = false
        private var width = 0
        private var height = 0
        private var frameCount = 0
        private var videoCodec: MediaCodec? = null
        private var videoMuxer: MediaMuxer? = null
        private var videoMuxerStarted = false
        private var videoTrackIndex = -1
        private var lastVideoPtsUs = -1L
        private var blitter: EglSurfaceBlitter? = null
        private var reusableBitmap: Bitmap? = null
        private var videoFinalized = false

        override fun appendEncodedImageFrame(bytes: ByteArray, offset: Int, length: Int) {
            if (aborted.get()) throw IllegalStateException("成片导出已取消")
            runOnEglThread {
                if (aborted.get()) throw IllegalStateException("成片导出已取消")
                if (!initialized) {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, offset, length, bounds)
                    val w = bounds.outWidth
                    val h = bounds.outHeight
                    require(w in 2..MAX_DIM && h in 2..MAX_DIM && w % 2 == 0 && h % 2 == 0) {
                        "视频帧尺寸无效 (${w}x${h})，MP4 需要偶数宽高"
                    }
                    initVideoPipelineOnEglThread(w, h)
                }

                val bmp = decodeIntoReusableBitmap(bytes, offset, length)
                try {
                    val ptsNs = (frameCount.toLong() * 1_000_000_000L) / fps.toLong()
                    blitter!!.drawBitmapAndSwap(bmp, ptsNs)
                    frameCount++
                    drainVideoEncoderOnEglThread(endOfStream = false)
                } finally {
                    if (bmp !== reusableBitmap) {
                        bmp.recycle()
                    }
                }
            }
        }

        override fun finishToMp4(
            audioWavFile: File?,
            audioBitrateBps: Int,
            trimAudioToVideoDuration: Boolean,
            outputFile: File,
        ) {
            if (aborted.get()) throw IllegalStateException("成片导出已取消")
            val totalFrames = runOnEglThread {
                if (aborted.get()) throw IllegalStateException("成片导出已取消")
                require(initialized && frameCount > 0) { "未收到任何视频画面帧" }
                if (!videoFinalized) {
                    videoCodec?.signalEndOfInputStream()
                    drainVideoEncoderOnEglThread(endOfStream = true)
                    if (!videoMuxerStarted) {
                        throw IllegalStateException("视频编码器未产出有效 H.264 画面")
                    }
                    videoFinalized = true
                }
                releaseVideoResourcesOnEglThread()
                frameCount
            }
            shutdownEglExecutor()

            if (aborted.get()) throw IllegalStateException("成片导出已取消")
            if (audioWavFile == null) {
                finalizeFastStart(videoOnlyFile, outputFile)
                return
            }

            val audioM4a = File(workDir, "audio-track.m4a")
            val muxedTmp = File(workDir, "muxed-raw.mp4")
            try {
                val videoDurationUs = if (trimAudioToVideoDuration) {
                    (totalFrames.toLong() * 1_000_000L) / fps.toLong()
                } else {
                    null
                }
                encodeWavToAacM4a(
                    wavFile = audioWavFile,
                    outputM4a = audioM4a,
                    bitrateBps = audioBitrateBps,
                    maxDurationUs = videoDurationUs,
                    aborted = aborted,
                )
                remuxVideoAndAudio(
                    videoMp4 = videoOnlyFile,
                    audioM4a = audioM4a,
                    muxedOut = muxedTmp,
                    aborted = aborted,
                )
                finalizeFastStart(muxedTmp, outputFile)
            } finally {
                runCatching { videoOnlyFile.delete() }
                runCatching { audioM4a.delete() }
                runCatching { muxedTmp.delete() }
            }
        }

        override fun abort() {
            aborted.set(true)
            if (!closed.compareAndSet(false, true)) return
            if (!eglExecutor.isShutdown) {
                val fut = runCatching {
                    eglExecutor.submit {
                        releaseVideoResourcesOnEglThread()
                    }
                }.getOrNull()
                runCatching { fut?.get(3, TimeUnit.SECONDS) }
                shutdownEglExecutor()
            }
            runCatching { videoOnlyFile.delete() }
        }

        private fun <T> runOnEglThread(block: () -> T): T {
            try {
                return eglExecutor.submit(block).get()
            } catch (ex: ExecutionException) {
                val cause = ex.cause
                if (cause is RuntimeException) throw cause
                if (cause is Error) throw cause
                throw IllegalStateException(cause?.message ?: "视频编码线程执行失败", cause)
            } catch (ex: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IllegalStateException("视频编码被中断", ex)
            }
        }

        private fun shutdownEglExecutor() {
            eglExecutor.shutdown()
            runCatching {
                if (!eglExecutor.awaitTermination(3, TimeUnit.SECONDS)) {
                    eglExecutor.shutdownNow()
                }
            }
        }

        private fun initVideoPipelineOnEglThread(w: Int, h: Int) {
            val bitrate = requestedVideoBitrateBps ?: computeTargetVideoBitrate(w, h, fps)
            val (codec, inputSurface) = openAvcEncoderWithCascade(w, h, fps, bitrate)
            try {
                val surfaceBlitter = EglSurfaceBlitter(inputSurface, w, h)
                val muxer = MediaMuxer(videoOnlyFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                val reusable = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                width = w
                height = h
                videoCodec = codec
                videoMuxer = muxer
                blitter = surfaceBlitter
                reusableBitmap = reusable
                initialized = true
            } catch (err: Throwable) {
                runCatching { codec.stop() }
                runCatching { codec.release() }
                runCatching { inputSurface.release() }
                throw err
            }
        }

        private fun openAvcEncoderWithCascade(w: Int, h: Int, targetFps: Int, bitrate: Int): Pair<MediaCodec, Surface> {
            val candidates = discoverAvcEncoders(w, h, targetFps)
            val attempts = ArrayList<Pair<String?, Boolean>>()
            for (c in candidates) {
                attempts.add(c.name to true)
                attempts.add(c.name to false)
            }
            attempts.add(null to true)
            attempts.add(null to false)

            var lastErr: Exception? = null
            for ((codecName, richFormat) in attempts) {
                var codec: MediaCodec? = null
                var surface: Surface? = null
                try {
                    codec = if (codecName != null) {
                        MediaCodec.createByCodecName(codecName)
                    } else {
                        MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    }
                    val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                        setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                        setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
                        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                        if (richFormat) {
                            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                        }
                    }
                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    surface = codec.createInputSurface()
                    codec.start()
                    runCatching {
                        Log.i(TAG, "Opened AVC encoder=${codecName ?: "default"} ${w}x${h}@${targetFps}fps rich=$richFormat br=$bitrate")
                    }
                    return codec to surface
                } catch (err: Exception) {
                    lastErr = err
                    runCatching { surface?.release() }
                    runCatching { codec?.release() }
                }
            }
            throw IllegalStateException("设备无法初始化 H.264 视频编码器 (${w}x${h}@${targetFps}fps): ${lastErr?.message}", lastErr)
        }

        private fun decodeIntoReusableBitmap(bytes: ByteArray, offset: Int, length: Int): Bitmap {
            val reusable = reusableBitmap!!
            val reuseOpts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inMutable = true
                inBitmap = reusable
            }
            val decoded = try {
                BitmapFactory.decodeByteArray(bytes, offset, length, reuseOpts)
            } catch (_: IllegalArgumentException) {
                val fallbackOpts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                BitmapFactory.decodeByteArray(bytes, offset, length, fallbackOpts)
            } ?: throw IllegalArgumentException("无法解码视频帧图像")

            if (decoded.width != width || decoded.height != height) {
                if (decoded !== reusable) decoded.recycle()
                throw IllegalArgumentException("视频帧尺寸变化 (${decoded.width}x${decoded.height} != ${width}x${height})")
            }
            if (decoded.config != Bitmap.Config.ARGB_8888) {
                Canvas(reusable).drawBitmap(decoded, 0f, 0f, null)
                if (decoded !== reusable) decoded.recycle()
                return reusable
            }
            return decoded
        }

        private fun drainVideoEncoderOnEglThread(endOfStream: Boolean) {
            val codec = videoCodec ?: return
            val muxer = videoMuxer ?: return
            val info = MediaCodec.BufferInfo()
            val deadlineMs = System.currentTimeMillis() + DRAIN_EOS_DEADLINE_MS

            while (true) {
                if (aborted.get()) throw IllegalStateException("成片导出已取消")
                val outIdx = codec.dequeueOutputBuffer(info, if (endOfStream) 10_000L else 0L)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!endOfStream) return
                        if (System.currentTimeMillis() > deadlineMs) {
                            throw IllegalStateException("H.264 视频编码尾帧刷新超时")
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!videoMuxerStarted) {
                            videoTrackIndex = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            videoMuxerStarted = true
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (!isConfig && info.size > 0 && outBuf != null && videoMuxerStarted) {
                            if (lastVideoPtsUs >= 0L && info.presentationTimeUs <= lastVideoPtsUs) {
                                info.presentationTimeUs = lastVideoPtsUs + 1L
                            }
                            lastVideoPtsUs = info.presentationTimeUs
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            muxer.writeSampleData(videoTrackIndex, outBuf, info)
                        }
                        val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        codec.releaseOutputBuffer(outIdx, false)
                        if (isEos) return
                    }
                }
            }
        }

        private fun releaseVideoResourcesOnEglThread() {
            runCatching { blitter?.release() }
            blitter = null
            runCatching { videoCodec?.stop() }
            runCatching { videoCodec?.release() }
            videoCodec = null
            if (videoMuxerStarted) {
                runCatching { videoMuxer?.stop() }
                videoMuxerStarted = false
            }
            runCatching { videoMuxer?.release() }
            videoMuxer = null
            runCatching { reusableBitmap?.recycle() }
            reusableBitmap = null
        }
    }

    /**
     * Headless EGL 1.4 / OpenGL ES 2.0 renderer uploading ARGB_8888 Bitmaps to a `MediaCodec`
     * `COLOR_FormatSurface` with exact nanosecond timestamps via `eglPresentationTimeANDROID`.
     */
    private class EglSurfaceBlitter(
        private val inputSurface: Surface,
        private val width: Int,
        private val height: Int,
    ) {
        private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        private var programId = 0
        private var textureId = 0
        private var posLoc = -1
        private var uvLoc = -1
        private var texUniformLoc = -1
        private var textureAllocated = false

        // NDC (x, y) paired with UV (u, v) so Bitmap row 0 (top) lands at NDC y=+1 (video top)
        private val vertexBuffer: FloatBuffer = ByteBuffer.allocateDirect(4 * 4 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(
                    floatArrayOf(
                        -1f, -1f, 0f, 1f,
                        1f, -1f, 1f, 1f,
                        -1f, 1f, 0f, 0f,
                        1f, 1f, 1f, 0f,
                    ),
                )
                position(0)
            }

        init {
            try {
                eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "EGL display unavailable" }
                val versions = IntArray(2)
                check(EGL14.eglInitialize(eglDisplay, versions, 0, versions, 1)) { "eglInitialize failed" }

                val config = chooseRecordableConfig(eglDisplay)
                val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
                eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
                check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }

                val surfAttribs = intArrayOf(EGL14.EGL_NONE)
                eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, inputSurface, surfAttribs, 0)
                check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }
                check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) { "eglMakeCurrent failed" }

                programId = buildProgram()
                posLoc = GLES20.glGetAttribLocation(programId, "aPos")
                uvLoc = GLES20.glGetAttribLocation(programId, "aUv")
                texUniformLoc = GLES20.glGetUniformLocation(programId, "uTex")

                val textures = IntArray(1)
                GLES20.glGenTextures(1, textures, 0)
                textureId = textures[0]
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glViewport(0, 0, width, height)
            } catch (err: Throwable) {
                release()
                throw err
            }
        }

        fun drawBitmapAndSwap(bitmap: Bitmap, presentationTimeNs: Long) {
            GLES20.glViewport(0, 0, width, height)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
            if (!textureAllocated) {
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
                textureAllocated = true
            } else {
                GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmap)
            }

            GLES20.glUseProgram(programId)
            GLES20.glUniform1i(texUniformLoc, 0)

            vertexBuffer.position(0)
            GLES20.glEnableVertexAttribArray(posLoc)
            GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)

            vertexBuffer.position(2)
            GLES20.glEnableVertexAttribArray(uvLoc)
            GLES20.glVertexAttribPointer(uvLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            GLES20.glDisableVertexAttribArray(posLoc)
            GLES20.glDisableVertexAttribArray(uvLoc)

            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, presentationTimeNs)
            check(EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
                "eglSwapBuffers failed (0x${Integer.toHexString(EGL14.eglGetError())})"
            }
        }

        fun release() {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                if (textureId != 0) {
                    runCatching { GLES20.glDeleteTextures(1, intArrayOf(textureId), 0) }
                    textureId = 0
                }
                if (programId != 0) {
                    runCatching { GLES20.glDeleteProgram(programId) }
                    programId = 0
                }
                runCatching {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                }
                if (eglSurface != EGL14.EGL_NO_SURFACE) {
                    runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurface) }
                    eglSurface = EGL14.EGL_NO_SURFACE
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }
                    eglContext = EGL14.EGL_NO_CONTEXT
                }
                runCatching { EGL14.eglTerminate(eglDisplay) }
                eglDisplay = EGL14.EGL_NO_DISPLAY
            }
            runCatching { inputSurface.release() }
        }

        private fun chooseRecordableConfig(display: EGLDisplay): EGLConfig {
            val withRecordable = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE,
            )
            val fallback = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (EGL14.eglChooseConfig(display, withRecordable, 0, configs, 0, 1, numConfigs, 0) &&
                numConfigs[0] > 0 && configs[0] != null
            ) {
                return configs[0]!!
            }
            if (EGL14.eglChooseConfig(display, fallback, 0, configs, 0, 1, numConfigs, 0) &&
                numConfigs[0] > 0 && configs[0] != null
            ) {
                return configs[0]!!
            }
            throw IllegalStateException("No compatible EGL ES2 config found")
        }

        private fun buildProgram(): Int {
            val vsSrc = """
                attribute vec2 aPos;
                attribute vec2 aUv;
                varying vec2 vUv;
                void main() {
                  vUv = aUv;
                  gl_Position = vec4(aPos, 0.0, 1.0);
                }
            """.trimIndent()
            val fsSrc = """
                precision mediump float;
                varying vec2 vUv;
                uniform sampler2D uTex;
                void main() {
                  gl_FragColor = texture2D(uTex, vUv);
                }
            """.trimIndent()
            val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSrc)
            val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSrc)
            val prog = GLES20.glCreateProgram()
            GLES20.glAttachShader(prog, vs)
            GLES20.glAttachShader(prog, fs)
            GLES20.glLinkProgram(prog)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            val status = IntArray(1)
            GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
            if (status[0] == 0) {
                val log = GLES20.glGetProgramInfoLog(prog)
                GLES20.glDeleteProgram(prog)
                throw IllegalStateException("GLES program link failed: $log")
            }
            return prog
        }

        private fun compileShader(type: Int, src: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, src)
            GLES20.glCompileShader(shader)
            val status = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                val log = GLES20.glGetShaderInfoLog(shader)
                GLES20.glDeleteShader(shader)
                throw IllegalStateException("GLES shader compile failed: $log")
            }
            return shader
        }
    }
}
