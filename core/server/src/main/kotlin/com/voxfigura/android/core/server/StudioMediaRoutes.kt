package com.voxfigura.android.core.server

import com.voxfigura.android.core.engine.WavCodec
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private val UUID_PATTERN = Regex("^[a-f0-9-]{36}$")
private val SHA256_HEX_PATTERN = Regex("^[a-f0-9]{64}$")

/**
 * Pure-JVM stateful lifecycle manager for `/api/studio/movie` and `/api/explore/card-job` sessions.
 * Enforces mobile-safe concurrency, idempotency, SHA-256 verification, bounded temp storage, and
 * deterministic cleanup on cancellation, expiry, or server shutdown.
 */
internal class StudioMediaJobManager(
    private val cacheDir: File,
    private val backend: StudioMediaEncoderBackend?,
) {
    companion object {
        const val MAX_ACTIVE_MOVIE_JOBS = 1
        const val MAX_ACTIVE_CARD_JOBS = 1
        const val MAX_ACTIVE_AUDIO_JOBS = 2
        const val MAX_MOVIE_FRAMES = 54_000
        const val MAX_MOVIE_BATCH_BYTES = 48L * 1024L * 1024L
        const val MAX_MOVIE_TOTAL_BYTES = 2L * 1024L * 1024L * 1024L
        const val MAX_MOVIE_AUDIO_WAV_BYTES = 256L * 1024L * 1024L
        const val MAX_CARD_FRAMES = 450
        const val MAX_CARD_BATCH_BYTES = 64L * 1024L * 1024L
        const val MAX_CARD_TOTAL_BYTES = 256L * 1024L * 1024L
        const val MAX_CARD_OUTPUT_BYTES = 120L * 1024L * 1024L
        const val JOB_IDLE_TTL_MS = 300_000L
        const val JOB_MAX_LIFETIME_MS = 60L * 60L * 1000L
    }

    data class BatchReceipt(val count: Int, val digest: String)

    class MovieJob(
        val id: String,
        val dir: File,
        val fps: Int,
        val session: VideoFrameMp4Session,
        val createdAtMs: Long = System.currentTimeMillis(),
    ) {
        val busy = AtomicBoolean(false)
        val disposed = AtomicBoolean(false)
        @Volatile var lastTouchedMs: Long = createdAtMs
        @Volatile var frameCount: Int = 0
        @Volatile var totalBytes: Long = 0L
        @Volatile var finishKey: String? = null
        @Volatile var outputFile: File? = null
        val batches = HashMap<Int, BatchReceipt>()
    }

    class CardJob(
        val id: String,
        val dir: File,
        val fps: Int,
        val session: VideoFrameMp4Session,
        val createdAtMs: Long = System.currentTimeMillis(),
    ) {
        val busy = AtomicBoolean(false)
        val disposed = AtomicBoolean(false)
        @Volatile var lastTouchedMs: Long = createdAtMs
        @Volatile var frameCount: Int = 0
        @Volatile var totalBytes: Long = 0L
        @Volatile var width: Int = 0
        @Volatile var height: Int = 0
    }

    private val movieJobs = ConcurrentHashMap<String, MovieJob>()
    private val cardJobs = ConcurrentHashMap<String, CardJob>()
    private val activeAudioJobs = AtomicInteger(0)
    private val createLock = Any()

    init {
        cleanupOrphanedTempDirs()
    }

    fun hasBackend(): Boolean = backend != null

    fun probeEncoder(fps: Int): EncoderProbeResult {
        val impl = backend ?: return EncoderProbeResult("android-browser", "浏览器原生导出 (WebM / WAV)")
        return impl.probeEncoder(fps)
    }

    fun createMovieJob(fps: Int): Pair<MovieJob, EncoderProbeResult>? {
        val impl = backend ?: return null
        sweepExpiredJobs()
        synchronized(createLock) {
            if (movieJobs.size >= MAX_ACTIVE_MOVIE_JOBS) return null
            val probe = impl.probeEncoder(fps)
            val id = UUID.randomUUID().toString()
            val dir = File(File(cacheDir, "studio-movie-jobs"), id).apply { mkdirs() }
            val session = try {
                impl.openMp4Session(workDir = dir, fps = fps)
            } catch (err: Throwable) {
                runCatching { dir.deleteRecursively() }
                throw err
            }
            val job = MovieJob(id = id, dir = dir, fps = fps, session = session)
            movieJobs[id] = job
            return job to probe
        }
    }

    fun getMovieJob(id: String): MovieJob? {
        sweepExpiredJobs()
        return movieJobs[id]
    }

    fun disposeMovieJob(id: String): Boolean {
        val job = movieJobs.remove(id) ?: return false
        disposeMovieJobInternal(job)
        return true
    }

    private fun disposeMovieJobInternal(job: MovieJob) {
        if (!job.disposed.compareAndSet(false, true)) return
        movieJobs.remove(job.id, job)
        runCatching { job.session.abort() }
        runCatching { job.dir.deleteRecursively() }
    }

    fun createCardJob(fps: Int): CardJob? {
        val impl = backend ?: return null
        sweepExpiredJobs()
        synchronized(createLock) {
            if (cardJobs.size >= MAX_ACTIVE_CARD_JOBS) return null
            val id = UUID.randomUUID().toString()
            val dir = File(File(cacheDir, "studio-card-jobs"), id).apply { mkdirs() }
            val session = try {
                impl.openMp4Session(workDir = dir, fps = fps)
            } catch (err: Throwable) {
                runCatching { dir.deleteRecursively() }
                throw err
            }
            val job = CardJob(id = id, dir = dir, fps = fps, session = session)
            cardJobs[id] = job
            return job
        }
    }

    fun getCardJob(id: String): CardJob? {
        sweepExpiredJobs()
        return cardJobs[id]
    }

    fun disposeCardJob(id: String): Boolean {
        val job = cardJobs.remove(id) ?: return false
        disposeCardJobInternal(job)
        return true
    }

    fun disposeCardJobInternal(job: CardJob) {
        if (!job.disposed.compareAndSet(false, true)) return
        cardJobs.remove(job.id, job)
        runCatching { job.session.abort() }
        runCatching { job.dir.deleteRecursively() }
    }

    fun tryAcquireAudioSlot(): Boolean {
        while (true) {
            val cur = activeAudioJobs.get()
            if (cur >= MAX_ACTIVE_AUDIO_JOBS) return false
            if (activeAudioJobs.compareAndSet(cur, cur + 1)) return true
        }
    }

    fun releaseAudioSlot() {
        activeAudioJobs.decrementAndGet()
    }

    fun transcodeWavToM4a(wavFile: File, outFile: File, bitrateBps: Int = 256_000) {
        val impl = backend ?: throw UnsupportedOperationException("Android native audio encoder unavailable")
        impl.transcodeWavToM4a(wavFile, outFile, bitrateBps)
    }

    fun sweepExpiredJobs(nowMs: Long = System.currentTimeMillis()) {
        for (job in movieJobs.values.toList()) {
            val age = nowMs - job.createdAtMs
            val idle = nowMs - job.lastTouchedMs
            if (age >= JOB_MAX_LIFETIME_MS || (!job.busy.get() && idle >= JOB_IDLE_TTL_MS)) {
                disposeMovieJobInternal(job)
            }
        }
        for (job in cardJobs.values.toList()) {
            val age = nowMs - job.createdAtMs
            val idle = nowMs - job.lastTouchedMs
            if (age >= JOB_MAX_LIFETIME_MS || (!job.busy.get() && idle >= JOB_IDLE_TTL_MS)) {
                disposeCardJobInternal(job)
            }
        }
    }

    fun closeAll() {
        for (job in movieJobs.values.toList()) {
            disposeMovieJobInternal(job)
        }
        for (job in cardJobs.values.toList()) {
            disposeCardJobInternal(job)
        }
    }

    private fun cleanupOrphanedTempDirs() {
        val cutoff = System.currentTimeMillis() - 60_000L
        for (sub in listOf("studio-movie-jobs", "studio-card-jobs", "studio-audio-jobs")) {
            val root = File(cacheDir, sub)
            if (!root.isDirectory) continue
            root.listFiles()?.forEach { child ->
                if (child.lastModified() < cutoff) {
                    runCatching { child.deleteRecursively() }
                }
            }
        }
    }
}

private suspend fun respondStudioJsonError(
    call: ApplicationCall,
    status: HttpStatusCode,
    hint: String,
    retryable: Boolean = false,
    code: String? = null,
) {
    val resolvedCode = code ?: when (status) {
        HttpStatusCode.BadRequest -> "validation_error"
        HttpStatusCode.NotFound -> "not_found"
        HttpStatusCode.Conflict -> "ENCODING_BUSY"
        HttpStatusCode.TooManyRequests -> "ENCODING_BUSY"
        HttpStatusCode.PayloadTooLarge -> "payload_too_large"
        HttpStatusCode.RequestTimeout -> "request_timeout"
        HttpStatusCode.UnprocessableEntity -> "validation_error"
        else -> "ENCODING_FAILED"
    }
    val payload = buildJsonObject {
        put("ok", JsonPrimitive(false))
        put("code", JsonPrimitive(resolvedCode))
        put("hint", JsonPrimitive(hint))
        if (retryable) {
            put("retryable", JsonPrimitive(true))
        }
    }.toString()
    call.response.header(HttpHeaders.CacheControl, "no-store")
    call.respondText(payload, ContentType.Application.Json, status)
}

private suspend fun respondBinaryFileStream(
    call: ApplicationCall,
    file: File,
    contentType: ContentType,
) {
    call.response.header(HttpHeaders.CacheControl, "no-store")
    call.respondOutputStream(
        contentType = contentType,
        status = HttpStatusCode.OK,
        contentLength = file.length(),
    ) {
        val buf = ByteArray(65536)
        FileInputStream(file).use { fis ->
            while (true) {
                val read = fis.read(buf)
                if (read <= 0) break
                write(buf, 0, read)
            }
        }
        flush()
    }
}

/**
 * Stream HTTP request body into [destFile] while computing SHA-256 and enforcing [maxBytes].
 * Returns Pair(bytesWritten, sha256Hex), or null if the body exceeded [maxBytes] (error already responded).
 */
private suspend fun streamBodyToFileWithSha256(
    call: ApplicationCall,
    destFile: File,
    maxBytes: Long,
    oversizeHint: String,
): Pair<Long, String>? {
    val declared = call.request.header(HttpHeaders.ContentLength)?.toLongOrNull()
    if (declared != null && declared > maxBytes) {
        call.response.header(HttpHeaders.Connection, "close")
        respondStudioJsonError(call, HttpStatusCode.PayloadTooLarge, oversizeHint)
        return null
    }
    val channel = call.receiveChannel()
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(32768)
    var total = 0L
    FileOutputStream(destFile).use { fos ->
        while (!channel.isClosedForRead) {
            val read = channel.readAvailable(buf, 0, buf.size)
            if (read <= 0) break
            total += read
            if (total > maxBytes) {
                call.response.header(HttpHeaders.Connection, "close")
                respondStudioJsonError(call, HttpStatusCode.PayloadTooLarge, oversizeHint)
                return null
            }
            md.update(buf, 0, read)
            fos.write(buf, 0, read)
        }
    }
    return total to MediaContainerParsers.bytesToHex(md.digest())
}

private fun parseSafeCardFps(raw: String?, format: String): Int {
    val fallback = if (format == "mp4") 24 else 15
    val parsed = raw?.trim()?.toDoubleOrNull() ?: return fallback
    if (!parsed.isFinite()) return fallback
    return kotlin.math.round(parsed).toInt().coerceIn(8, 30)
}

internal fun Route.registerStudioMediaRoutes(
    cacheDir: File,
    jobManager: StudioMediaJobManager,
    compressedAudioDecoder: CompressedAudioDecoder?,
) {
    get("/api/studio/encoder") {
        val rawFps = call.request.queryParameters["fps"]?.trim()
        val fps = if (rawFps.isNullOrEmpty()) 60 else rawFps.toIntOrNull()
        if (fps != 30 && fps != 60) {
            respondStudioJsonError(call, HttpStatusCode.BadRequest, "请选择 30 或 60 fps")
            return@get
        }
        val probe = withContext(Dispatchers.IO) { jobManager.probeEncoder(fps) }
        val payload = buildJsonObject {
            put("encoder", JsonPrimitive(probe.encoder))
            put("encoderLabel", JsonPrimitive(probe.encoderLabel))
        }.toString()
        call.response.header(HttpHeaders.CacheControl, "no-store")
        ServerSecurityGuard.respondJsonString(call, payload)
    }

    post("/api/studio/movie") {
        if (!jobManager.hasBackend()) {
            ServerSecurityGuard.respondError(
                call,
                HttpStatusCode.NotImplemented,
                "unsupported_format",
                "Android 端视频编码后端未就绪，请切换 WebM 格式导出",
            )
            return@post
        }
        val fps = call.request.queryParameters["fps"]?.trim()?.toIntOrNull()
        if (fps != 30 && fps != 60) {
            respondStudioJsonError(call, HttpStatusCode.BadRequest, "请选择 30 或 60 fps")
            return@post
        }
        val created = try {
            withContext(Dispatchers.IO) { jobManager.createMovieJob(fps) }
        } catch (e: CancellationException) {
            throw e
        } catch (err: Exception) {
            respondStudioJsonError(call, HttpStatusCode.InternalServerError, err.message ?: "初始化本地 MP4 编码会话失败")
            return@post
        }
        if (created == null) {
            respondStudioJsonError(call, HttpStatusCode.TooManyRequests, "当前已有成片正在导出，请等待完成或取消后再试")
            return@post
        }
        val (job, probe) = created
        val payload = buildJsonObject {
            put("id", JsonPrimitive(job.id))
            put("encoder", JsonPrimitive(probe.encoder))
            put("encoderLabel", JsonPrimitive(probe.encoderLabel))
        }.toString()
        call.response.header(HttpHeaders.CacheControl, "no-store")
        ServerSecurityGuard.respondJsonString(call, payload, HttpStatusCode.Created)
    }

    delete("/api/studio/movie/{id}") {
        val id = call.parameters["id"].orEmpty()
        if (!UUID_PATTERN.matches(id)) {
            respondStudioJsonError(call, HttpStatusCode.NotFound, "导出任务不存在或已取消")
            return@delete
        }
        val removed = withContext(Dispatchers.IO) { jobManager.disposeMovieJob(id) }
        if (!removed) {
            respondStudioJsonError(call, HttpStatusCode.NotFound, "导出任务不存在或已取消")
            return@delete
        }
        call.response.header(HttpHeaders.CacheControl, "no-store")
        ServerSecurityGuard.respondJsonString(call, """{"ok":true}""")
    }

    post("/api/studio/movie/{id}/frames") {
        val id = call.parameters["id"].orEmpty()
        val job = if (UUID_PATTERN.matches(id)) jobManager.getMovieJob(id) else null
        if (job == null || job.disposed.get()) {
            respondStudioJsonError(call, HttpStatusCode.NotFound, "导出任务不存在或已取消")
            return@post
        }
        if (!job.busy.compareAndSet(false, true)) {
            respondStudioJsonError(call, HttpStatusCode.Conflict, "编码任务正在处理另一批帧", retryable = true)
            return@post
        }
        job.lastTouchedMs = System.currentTimeMillis()
        try {
            val firstRaw = call.request.queryParameters["first"]
            val countRaw = call.request.queryParameters["count"]
            val digest = call.request.queryParameters["sha256"].orEmpty()
            val first = firstRaw?.toIntOrNull()
            val count = countRaw?.toIntOrNull()
            if (first == null || first < 0 || count == null || count !in 1..30 || !SHA256_HEX_PATTERN.matches(digest)) {
                respondStudioJsonError(call, HttpStatusCode.BadRequest, "帧批次参数无效")
                return@post
            }
            val previous = job.batches[first]
            if (first != job.frameCount && (previous == null || previous.count != count || previous.digest != digest)) {
                respondStudioJsonError(call, HttpStatusCode.Conflict, "视频帧批次顺序错误")
                return@post
            }
            val bytes = ServerSecurityGuard.readLimitedBodyBytes(call, StudioMediaJobManager.MAX_MOVIE_BATCH_BYTES)
                ?: return@post
            if (bytes.isEmpty()) {
                respondStudioJsonError(call, HttpStatusCode.RequestTimeout, "帧批次传输不完整，可以重传")
                return@post
            }
            val actualDigest = MediaContainerParsers.sha256Hex(bytes)
            val ranges = MediaContainerParsers.parseConcatenatedJpegs(bytes)
            if (actualDigest != digest || ranges == null || ranges.size != count) {
                respondStudioJsonError(call, HttpStatusCode.UnprocessableEntity, "帧批次校验失败，未写入编码器")
                return@post
            }
            if (previous != null) {
                val payload = buildJsonObject { put("next", JsonPrimitive(first + count)) }.toString()
                call.response.header(HttpHeaders.CacheControl, "no-store")
                ServerSecurityGuard.respondJsonString(call, payload)
                return@post
            }
            if (
                job.frameCount + count > StudioMediaJobManager.MAX_MOVIE_FRAMES ||
                job.totalBytes + bytes.size.toLong() > StudioMediaJobManager.MAX_MOVIE_TOTAL_BYTES
            ) {
                call.response.header(HttpHeaders.Connection, "close")
                respondStudioJsonError(call, HttpStatusCode.PayloadTooLarge, "成片总帧数或体积超出上限，请缩短导出区间")
                return@post
            }
            if (job.finishKey != null || job.disposed.get()) {
                respondStudioJsonError(call, HttpStatusCode.Conflict, "视频编码器已封口，无法继续写入帧")
                return@post
            }
            withContext(Dispatchers.IO) {
                for (range in ranges) {
                    if (job.disposed.get()) throw IllegalStateException("导出任务已取消")
                    job.session.appendEncodedImageFrame(bytes, range.first, range.last - range.first + 1)
                }
            }
            job.batches[first] = StudioMediaJobManager.BatchReceipt(count, digest)
            job.frameCount += count
            job.totalBytes += bytes.size.toLong()
            val payload = buildJsonObject { put("next", JsonPrimitive(job.frameCount)) }.toString()
            call.response.header(HttpHeaders.CacheControl, "no-store")
            ServerSecurityGuard.respondJsonString(call, payload)
        } catch (e: CancellationException) {
            throw e
        } catch (err: Exception) {
            withContext(Dispatchers.IO) { jobManager.disposeMovieJob(id) }
            respondStudioJsonError(call, HttpStatusCode.InternalServerError, err.message ?: "视频帧编码失败")
        } finally {
            job.lastTouchedMs = System.currentTimeMillis()
            job.busy.set(false)
        }
    }

    post("/api/studio/movie/{id}/finish") {
        val id = call.parameters["id"].orEmpty()
        val job = if (UUID_PATTERN.matches(id)) jobManager.getMovieJob(id) else null
        if (job == null || job.disposed.get()) {
            respondStudioJsonError(call, HttpStatusCode.NotFound, "导出任务不存在或已取消")
            return@post
        }
        if (!job.busy.compareAndSet(false, true)) {
            respondStudioJsonError(call, HttpStatusCode.Conflict, "编码任务正在处理另一批帧", retryable = true)
            return@post
        }
        job.lastTouchedMs = System.currentTimeMillis()
        try {
            val expectedFrames = call.request.queryParameters["frames"]?.toIntOrNull()
            if (job.frameCount <= 0 || expectedFrames != job.frameCount) {
                respondStudioJsonError(call, HttpStatusCode.Conflict, "成片未收到全部画面")
                return@post
            }
            val withSound = call.request.queryParameters["sound"] == "1"
            val digest = call.request.queryParameters["sha256"].orEmpty()
            if (withSound && !SHA256_HEX_PATTERN.matches(digest)) {
                respondStudioJsonError(call, HttpStatusCode.BadRequest, "混音校验值无效")
                return@post
            }
            val key = if (withSound) digest else "silent"
            val existingOut = job.outputFile
            if (existingOut != null && existingOut.isFile) {
                if (job.finishKey != key) {
                    respondStudioJsonError(call, HttpStatusCode.Conflict, "成片混音与已封装版本不一致")
                    return@post
                }
                respondBinaryFileStream(call, existingOut, ContentType.Video.MP4)
                return@post
            }

            val wavFile = File(job.dir, "mix.wav")
            val outFile = File(job.dir, "movie.mp4")
            if (withSound) {
                val streamed = withContext(Dispatchers.IO) {
                    streamBodyToFileWithSha256(
                        call = call,
                        destFile = wavFile,
                        maxBytes = StudioMediaJobManager.MAX_MOVIE_AUDIO_WAV_BYTES,
                        oversizeHint = "混音文件超出 256 MiB 编码容量上限，请缩短导出区间",
                    )
                } ?: return@post
                val (bytesWritten, actualDigest) = streamed
                val wavInfo = withContext(Dispatchers.IO) {
                    MediaContainerParsers.parseWavPcmHeader(wavFile, requireExactRiffSize = true)
                }
                if (bytesWritten <= 0L || actualDigest != digest || wavInfo == null) {
                    runCatching { wavFile.delete() }
                    respondStudioJsonError(call, HttpStatusCode.UnprocessableEntity, "混音校验失败，未封装成片")
                    return@post
                }
            }
            if (job.disposed.get()) {
                respondStudioJsonError(call, HttpStatusCode.NotFound, "导出任务已取消")
                return@post
            }
            job.finishKey = key
            withContext(Dispatchers.IO) {
                job.session.finishToMp4(
                    audioWavFile = if (withSound) wavFile else null,
                    audioBitrateBps = 256_000,
                    trimAudioToVideoDuration = false,
                    outputFile = outFile,
                )
            }
            if (!outFile.isFile || outFile.length() <= 0L) {
                throw IllegalStateException("本地编码没有生成有效的 MP4 文件")
            }
            job.outputFile = outFile
            respondBinaryFileStream(call, outFile, ContentType.Video.MP4)
        } catch (e: CancellationException) {
            throw e
        } catch (err: Exception) {
            withContext(Dispatchers.IO) { jobManager.disposeMovieJob(id) }
            if (!call.response.isCommitted) {
                respondStudioJsonError(call, HttpStatusCode.InternalServerError, err.message ?: "成片导出失败")
            }
        } finally {
            job.lastTouchedMs = System.currentTimeMillis()
            job.busy.set(false)
        }
    }

    post("/api/studio/audio") {
        val fmt = call.request.queryParameters["format"]?.trim()?.lowercase() ?: "wav"
        when (fmt) {
            "wav" -> {
                val body = ServerSecurityGuard.readLimitedBodyBytes(call, ServerSecurityGuard.DEFAULT_MAX_BODY_BYTES)
                    ?: return@post
                val dec = try {
                    withContext(Dispatchers.IO) {
                        AudioFormatDecoder.decodeAudioBytesToMonoFloat(
                            body,
                            call.request.header("X-Filename"),
                            compressedAudioDecoder,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (err: Exception) {
                    ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "无效音频体: ${err.message}")
                    return@post
                }
                val encoded = WavCodec.encodePcm16Wav(dec.samples, dec.sampleRateHz)
                call.respondBytes(encoded, ContentType("audio", "wav"), HttpStatusCode.OK)
            }
            "m4a" -> {
                if (!jobManager.hasBackend()) {
                    ServerSecurityGuard.respondError(
                        call,
                        HttpStatusCode.NotImplemented,
                        "unsupported_format",
                        "Android 端请直接选择 WAV 无损导出；M4A / MP3 / FLAC 服务端转码暂不可用",
                    )
                    return@post
                }
                if (!jobManager.tryAcquireAudioSlot()) {
                    respondStudioJsonError(call, HttpStatusCode.TooManyRequests, "当前音频导出任务过多，请稍后再试")
                    return@post
                }
                val jobDir = File(File(cacheDir, "studio-audio-jobs"), UUID.randomUUID().toString()).apply { mkdirs() }
                try {
                    val wavFile = File(jobDir, "input.wav")
                    val outFile = File(jobDir, "output.m4a")
                    val streamed = withContext(Dispatchers.IO) {
                        streamBodyToFileWithSha256(
                            call = call,
                            destFile = wavFile,
                            maxBytes = StudioMediaJobManager.MAX_MOVIE_AUDIO_WAV_BYTES,
                            oversizeHint = "输入音频超出 256 MiB 编码容量上限",
                        )
                    } ?: return@post
                    if (streamed.first <= 0L || MediaContainerParsers.parseWavPcmHeader(wavFile, requireExactRiffSize = false) == null) {
                        respondStudioJsonError(call, HttpStatusCode.BadRequest, "无效 WAV 音频体，无法编码 M4A")
                        return@post
                    }
                    withContext(Dispatchers.IO) {
                        jobManager.transcodeWavToM4a(wavFile, outFile, bitrateBps = 256_000)
                    }
                    respondBinaryFileStream(call, outFile, ContentType("audio", "mp4"))
                } catch (e: CancellationException) {
                    throw e
                } catch (err: Exception) {
                    if (!call.response.isCommitted) {
                        respondStudioJsonError(call, HttpStatusCode.InternalServerError, err.message ?: "M4A 音频编码失败")
                    }
                } finally {
                    jobManager.releaseAudioSlot()
                    withContext(Dispatchers.IO) { runCatching { jobDir.deleteRecursively() } }
                }
            }
            else -> {
                ServerSecurityGuard.respondError(
                    call,
                    HttpStatusCode.NotImplemented,
                    "unsupported_format",
                    "Android 端支持 WAV 无损与 M4A (AAC) 导出；FLAC / MP3 音频转码请前往桌面 EXE 版使用",
                )
            }
        }
    }

    post("/api/explore/card-job") {
        val format = call.request.queryParameters["format"]?.trim()?.lowercase().orEmpty()
        when (format) {
            "gif" -> {
                ServerSecurityGuard.respondError(
                    call,
                    HttpStatusCode.NotImplemented,
                    "unsupported_format",
                    "Android 端发音卡已支持 PNG 静态图与 MP4 动态视频导出；GIF 动图编码可在网页版或桌面 EXE 版使用",
                )
                return@post
            }
            "mp4" -> {
                if (!jobManager.hasBackend()) {
                    ServerSecurityGuard.respondError(
                        call,
                        HttpStatusCode.NotImplemented,
                        "unsupported_format",
                        "Android 端动态视频编码后端未就绪，请先导出 PNG 静态图",
                    )
                    return@post
                }
                val fps = parseSafeCardFps(call.request.queryParameters["fps"], format)
                val job = try {
                    withContext(Dispatchers.IO) { jobManager.createCardJob(fps) }
                } catch (e: CancellationException) {
                    throw e
                } catch (err: Exception) {
                    respondStudioJsonError(call, HttpStatusCode.InternalServerError, err.message ?: "初始化动态发音卡编码失败")
                    return@post
                }
                if (job == null) {
                    respondStudioJsonError(call, HttpStatusCode.TooManyRequests, "当前已有动态卡片正在编码，请稍候重试。")
                    return@post
                }
                val payload = buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("id", JsonPrimitive(job.id))
                    put("fps", JsonPrimitive(job.fps))
                }.toString()
                call.response.header(HttpHeaders.CacheControl, "no-store")
                ServerSecurityGuard.respondJsonString(call, payload, HttpStatusCode.Created)
            }
            else -> {
                respondStudioJsonError(call, HttpStatusCode.BadRequest, "仅支持 mp4 或 gif 动态卡片任务。")
            }
        }
    }

    delete("/api/explore/card-job/{id}") {
        val id = call.parameters["id"].orEmpty()
        if (!UUID_PATTERN.matches(id)) {
            respondStudioJsonError(call, HttpStatusCode.NotFound, "卡片导出会话不存在或已过期。")
            return@delete
        }
        val removed = withContext(Dispatchers.IO) { jobManager.disposeCardJob(id) }
        if (!removed) {
            respondStudioJsonError(call, HttpStatusCode.NotFound, "卡片导出会话不存在或已过期。")
            return@delete
        }
        call.response.header(HttpHeaders.CacheControl, "no-store")
        ServerSecurityGuard.respondJsonString(call, """{"ok":true}""")
    }

    post("/api/explore/card-job/{id}/frames") {
        val id = call.parameters["id"].orEmpty()
        val job = if (UUID_PATTERN.matches(id)) jobManager.getCardJob(id) else null
        if (job == null || job.disposed.get()) {
            respondStudioJsonError(call, HttpStatusCode.NotFound, "卡片导出会话不存在或已过期。")
            return@post
        }
        if (!job.busy.compareAndSet(false, true)) {
            respondStudioJsonError(call, HttpStatusCode.Conflict, "当前卡片导出任务正在处理上一批数据。")
            return@post
        }
        job.lastTouchedMs = System.currentTimeMillis()
        try {
            val bytes = ServerSecurityGuard.readLimitedBodyBytes(call, StudioMediaJobManager.MAX_CARD_BATCH_BYTES)
                ?: return@post
            if (job.totalBytes + bytes.size.toLong() > StudioMediaJobManager.MAX_CARD_TOTAL_BYTES) {
                call.response.header(HttpHeaders.Connection, "close")
                respondStudioJsonError(call, HttpStatusCode.PayloadTooLarge, "动态卡片累计帧体积超过 256 MB 上限，请降低分辨率或缩短时长。")
                return@post
            }
            val remainingFrames = StudioMediaJobManager.MAX_CARD_FRAMES - job.frameCount
            val parsed = MediaContainerParsers.parseConcatenatedPngs(
                bytes = bytes,
                maxFrames = remainingFrames,
                requireEvenDims = true,
                expectedWidth = job.width,
                expectedHeight = job.height,
            )
            if (parsed == null) {
                respondStudioJsonError(call, HttpStatusCode.BadRequest, "PNG 帧校验未通过（MP4 需为偶数像素且帧尺寸一致）。")
                return@post
            }
            withContext(Dispatchers.IO) {
                for (range in parsed.frames) {
                    if (job.disposed.get()) throw IllegalStateException("动态卡片导出已取消")
                    job.session.appendEncodedImageFrame(bytes, range.first, range.last - range.first + 1)
                }
            }
            job.width = parsed.width
            job.height = parsed.height
            job.frameCount += parsed.frames.size
            job.totalBytes += bytes.size.toLong()
            val payload = buildJsonObject {
                put("ok", JsonPrimitive(true))
                put("frames", JsonPrimitive(job.frameCount))
            }.toString()
            call.response.header(HttpHeaders.CacheControl, "no-store")
            ServerSecurityGuard.respondJsonString(call, payload)
        } catch (e: CancellationException) {
            throw e
        } catch (err: Exception) {
            withContext(Dispatchers.IO) { jobManager.disposeCardJobInternal(job) }
            respondStudioJsonError(call, HttpStatusCode.ServiceUnavailable, err.message ?: "动态发音卡帧编码失败。")
        } finally {
            job.lastTouchedMs = System.currentTimeMillis()
            job.busy.set(false)
        }
    }

    post("/api/explore/card-job/{id}/finish") {
        val id = call.parameters["id"].orEmpty()
        val job = if (UUID_PATTERN.matches(id)) jobManager.getCardJob(id) else null
        if (job == null || job.disposed.get()) {
            respondStudioJsonError(call, HttpStatusCode.NotFound, "卡片导出会话不存在或已过期。")
            return@post
        }
        if (!job.busy.compareAndSet(false, true)) {
            respondStudioJsonError(call, HttpStatusCode.Conflict, "当前卡片导出任务正在处理上一批数据。")
            return@post
        }
        job.lastTouchedMs = System.currentTimeMillis()
        try {
            if (job.frameCount < 2) {
                withContext(Dispatchers.IO) { jobManager.disposeCardJobInternal(job) }
                respondStudioJsonError(call, HttpStatusCode.BadRequest, "动态卡片至少需要 2 帧画面。")
                return@post
            }
            val withSound = call.request.queryParameters["sound"] == "1"
            val wavFile = File(job.dir, "audio.wav")
            if (withSound) {
                val streamed = withContext(Dispatchers.IO) {
                    streamBodyToFileWithSha256(
                        call = call,
                        destFile = wavFile,
                        maxBytes = StudioMediaJobManager.MAX_CARD_BATCH_BYTES,
                        oversizeHint = "附带的发声音频超过 64 MB 上限。",
                    )
                }
                if (streamed == null) {
                    withContext(Dispatchers.IO) { jobManager.disposeCardJobInternal(job) }
                    return@post
                }
                val wavInfo = withContext(Dispatchers.IO) {
                    MediaContainerParsers.parseWavPcmHeader(wavFile, requireExactRiffSize = false)
                }
                if (streamed.first <= 44L || wavInfo == null) {
                    withContext(Dispatchers.IO) { jobManager.disposeCardJobInternal(job) }
                    respondStudioJsonError(call, HttpStatusCode.BadRequest, "附带的发声音频 WAV 格式无效。")
                    return@post
                }
            }
            val outFile = File(job.dir, "card.mp4")
            withContext(Dispatchers.IO) {
                job.session.finishToMp4(
                    audioWavFile = if (withSound) wavFile else null,
                    audioBitrateBps = 192_000,
                    trimAudioToVideoDuration = true,
                    outputFile = outFile,
                )
            }
            val size = outFile.length()
            if (!outFile.isFile || size <= 0L || size > StudioMediaJobManager.MAX_CARD_OUTPUT_BYTES) {
                withContext(Dispatchers.IO) { jobManager.disposeCardJobInternal(job) }
                respondStudioJsonError(
                    call,
                    if (size > StudioMediaJobManager.MAX_CARD_OUTPUT_BYTES) HttpStatusCode.PayloadTooLarge else HttpStatusCode.ServiceUnavailable,
                    if (size > StudioMediaJobManager.MAX_CARD_OUTPUT_BYTES) {
                        "生成的动态发音卡体积超过 120 MB 上限，请适当降低分辨率或缩短时长。"
                    } else {
                        "动态发音卡 MP4 编码未产出有效文件。"
                    },
                )
                return@post
            }
            respondBinaryFileStream(call, outFile, ContentType.Video.MP4)
            withContext(Dispatchers.IO) { jobManager.disposeCardJobInternal(job) }
        } catch (e: CancellationException) {
            withContext(Dispatchers.IO) { jobManager.disposeCardJobInternal(job) }
            throw e
        } catch (err: Exception) {
            withContext(Dispatchers.IO) { jobManager.disposeCardJobInternal(job) }
            if (!call.response.isCommitted) {
                respondStudioJsonError(call, HttpStatusCode.ServiceUnavailable, err.message ?: "动态发音卡编码未完成，请减小尺寸后重试。")
            }
        } finally {
            job.busy.set(false)
        }
    }
}
