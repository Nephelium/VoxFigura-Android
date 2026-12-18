package com.voxfigura.android.core.server

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32

class StudioMediaRoutesTest {

    private lateinit var tempDir: File
    private lateinit var server: LocalEngineServer
    private lateinit var info: StartedServerInfo
    private lateinit var fakeBackend: FakeStudioEncoderBackend
    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("vf-studio-media-test").toFile()
        fakeBackend = FakeStudioEncoderBackend()
        val assetsRoot = File(tempDir, "fake-assets").apply {
            File(this, "web").mkdirs()
            File(this, "web/index.html").writeText("<html><head></head><body>ok</body></html>", Charsets.UTF_8)
        }
        server = LocalEngineServer(
            LocalEngineServices(
                assetSource = FilesystemAssetSource(assetsRoot),
                cacheDir = tempDir,
                appVersionName = "1.1.7-test",
                mediaEncoderBackend = fakeBackend,
            ),
        )
        info = server.ensureStarted()
    }

    @After
    fun tearDown() {
        server.stop()
        tempDir.deleteRecursively()
    }

    // -------------------------------------------------------------------------
    // 1. Pure binary parsers & MP4 Fast-Start relocator unit tests
    // -------------------------------------------------------------------------

    @Test
    fun `parseConcatenatedJpegs splits multi-frame batch with FF00 escape and restart marker`() {
        val f1 = buildMinimalJpeg(1920, 1080, byteArrayOf(0x12, 0xFF.toByte(), 0x00, 0x34, 0xFF.toByte(), 0xD0.toByte(), 0x56))
        val f2 = buildMinimalJpeg(1920, 1080, byteArrayOf(0x78, 0x9A.toByte()))
        val combined = f1 + f2

        val ranges = MediaContainerParsers.parseConcatenatedJpegs(combined)
        assertNotNull(ranges)
        assertEquals(2, ranges!!.size)
        assertEquals(0 until f1.size, ranges[0])
        assertEquals(f1.size until combined.size, ranges[1])

        // Corrupted tail rejects cleanly
        assertNull(MediaContainerParsers.parseConcatenatedJpegs(combined.copyOf(combined.size - 1)))
        // Zero dimension rejects cleanly
        assertNull(MediaContainerParsers.parseConcatenatedJpegs(buildMinimalJpeg(0, 1080, byteArrayOf(0x01))))
    }

    @Test
    fun `parseConcatenatedPngs validates dimensions, even requirement, and batch consistency`() {
        val p1 = buildMinimalPng(720, 720)
        val p2 = buildMinimalPng(720, 720)
        val batch = MediaContainerParsers.parseConcatenatedPngs(p1 + p2, maxFrames = 10, requireEvenDims = true)
        assertNotNull(batch)
        assertEquals(2, batch!!.frames.size)
        assertEquals(720, batch.width)
        assertEquals(720, batch.height)

        // Odd dimensions rejected for MP4
        assertNull(MediaContainerParsers.parseConcatenatedPngs(buildMinimalPng(721, 720), maxFrames = 10, requireEvenDims = true))
        // Dimension mismatch against previous batch rejected
        assertNull(MediaContainerParsers.parseConcatenatedPngs(p1, maxFrames = 10, requireEvenDims = true, expectedWidth = 1080, expectedHeight = 1080))
        // Exceeding maxFrames rejected
        assertNull(MediaContainerParsers.parseConcatenatedPngs(p1 + p2, maxFrames = 1, requireEvenDims = true))
    }

    @Test
    fun `parseWavPcmHeader preserves stereo PCM16 and Float32 with extra JUNK chunks`() {
        val pcmFile = File(tempDir, "stereo16.wav").apply {
            writeBytes(buildStereoPcm16Wav(48000, frames = 480, extraJunk = true))
        }
        val pcmInfo = MediaContainerParsers.parseWavPcmHeader(pcmFile, requireExactRiffSize = true)
        assertNotNull(pcmInfo)
        assertEquals(1, pcmInfo!!.audioFormat)
        assertEquals(2, pcmInfo.channels)
        assertEquals(48000, pcmInfo.sampleRateHz)
        assertEquals(16, pcmInfo.bitsPerSample)
        assertEquals(480L, pcmInfo.totalFrames)

        val fltFile = File(tempDir, "stereo32f.wav").apply {
            writeBytes(buildStereoFloat32Wav(48000, frames = 120))
        }
        val fltInfo = MediaContainerParsers.parseWavPcmHeader(fltFile, requireExactRiffSize = true)
        assertNotNull(fltInfo)
        assertEquals(3, fltInfo!!.audioFormat)
        assertEquals(2, fltInfo.channels)
        assertEquals(32, fltInfo.bitsPerSample)
        assertEquals(120L, fltInfo.totalFrames)
    }

    @Test
    fun `Mp4FastStartRelocator moves moov before mdat and shifts stco and co64 offsets`() {
        val ftyp = mp4Box("ftyp", "isom\u0000\u0000\u0002\u0000isom".toByteArray(Charsets.US_ASCII))
        val mdat = mp4Box("mdat", ByteArray(64) { (it and 0xFF).toByte() })
        val origMdatDataOffset = ftyp.size + 8L

        val stcoBody = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(0) // version + flags
            putInt(2) // 2 entries
            putInt(origMdatDataOffset.toInt())
            putInt((origMdatDataOffset + 32L).toInt())
        }.array()
        val co64Body = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(0)
            putInt(1)
            putLong(origMdatDataOffset + 16L)
        }.array()
        val moov = mp4Box("moov", mp4Box("trak", mp4Box("mdia", mp4Box("minf", mp4Box("stbl", mp4Box("stco", stcoBody) + mp4Box("co64", co64Body))))))

        val rawFile = File(tempDir, "raw.mp4").apply { writeBytes(ftyp + mdat + moov) }
        val fastFile = File(tempDir, "fast.mp4")

        assertTrue(Mp4FastStartRelocator.relocateMoovToFront(rawFile, fastFile))
        val out = fastFile.readBytes()
        assertEquals(rawFile.length().toInt(), out.size)

        // Verify top-level box order is ftyp -> moov -> mdat
        assertEquals("ftyp", String(out, 4, 4, Charsets.US_ASCII))
        val secondType = String(out, ftyp.size + 4, 4, Charsets.US_ASCII)
        assertEquals("moov", secondType)
        val thirdType = String(out, ftyp.size + moov.size + 4, 4, Charsets.US_ASCII)
        assertEquals("mdat", thirdType)

        // Verify stco and co64 chunk offsets shifted by +moov.size
        val stcoIdx = findAscii(out, "stco")
        assertTrue(stcoIdx > 0)
        val bbStco = ByteBuffer.wrap(out, stcoIdx + 12, 8).order(ByteOrder.BIG_ENDIAN)
        assertEquals((origMdatDataOffset + moov.size).toInt(), bbStco.int)
        assertEquals((origMdatDataOffset + 32L + moov.size).toInt(), bbStco.int)

        val co64Idx = findAscii(out, "co64")
        assertTrue(co64Idx > 0)
        val bbCo64 = ByteBuffer.wrap(out, co64Idx + 12, 8).order(ByteOrder.BIG_ENDIAN)
        assertEquals(origMdatDataOffset + 16L + moov.size, bbCo64.long)

        // Re-running on an already fast-start file returns false cleanly
        val fastAgain = File(tempDir, "fast-again.mp4")
        assertFalse(Mp4FastStartRelocator.relocateMoovToFront(fastFile, fastAgain))
    }

    // -------------------------------------------------------------------------
    // 2. HTTP Ktor E2E protocol tests for Stage MP4, Card MP4, and M4A audio
    // -------------------------------------------------------------------------

    @Test
    fun `studio encoder probe validates fps and returns native hardware label`() {
        val okResp = request("GET", "/api/studio/encoder?fps=60")
        assertEquals(200, okResp.status)
        val obj = json.parseToJsonElement(okResp.text()).jsonObject
        assertEquals("fake-android-avc", obj["encoder"]?.jsonPrimitive?.content)
        assertEquals("Android 硬件 · H.264", obj["encoderLabel"]?.jsonPrimitive?.content)

        val badResp = request("GET", "/api/studio/encoder?fps=45")
        assertEquals(400, badResp.status)
    }

    @Test
    fun `studio movie full lifecycle supports batch upload, idempotent retry, audio mux, and cleanup`() {
        val createResp = request("POST", "/api/studio/movie?fps=60")
        assertEquals(201, createResp.status)
        val createObj = json.parseToJsonElement(createResp.text()).jsonObject
        val jobId = createObj["id"]!!.jsonPrimitive.content
        assertEquals("Android 硬件 · H.264", createObj["encoderLabel"]?.jsonPrimitive?.content)

        // Second concurrent movie job rejected with 429
        val busyResp = request("POST", "/api/studio/movie?fps=30")
        assertEquals(429, busyResp.status)

        // Upload 2-frame JPEG batch
        val batchBytes = buildMinimalJpeg(1920, 1080, byteArrayOf(0x11)) + buildMinimalJpeg(1920, 1080, byteArrayOf(0x22))
        val batchDigest = MediaContainerParsers.sha256Hex(batchBytes)
        val frameResp = request("POST", "/api/studio/movie/$jobId/frames?first=0&count=2&sha256=$batchDigest", batchBytes)
        assertEquals(200, frameResp.status)
        assertEquals(2, json.parseToJsonElement(frameResp.text()).jsonObject["next"]?.jsonPrimitive?.int)
        assertEquals(2, fakeBackend.lastSession!!.appendedFrames.size)

        // Idempotent retry of batch 0 succeeds without appending duplicate frames
        val retryResp = request("POST", "/api/studio/movie/$jobId/frames?first=0&count=2&sha256=$batchDigest", batchBytes)
        assertEquals(200, retryResp.status)
        assertEquals(2, fakeBackend.lastSession!!.appendedFrames.size)

        // Mismatched sha256 fails with 422
        val badSha = "0".repeat(64)
        val corruptResp = request("POST", "/api/studio/movie/$jobId/frames?first=2&count=2&sha256=$badSha", batchBytes)
        assertEquals(422, corruptResp.status)

        // Out-of-order batch fails with 409
        val oooResp = request("POST", "/api/studio/movie/$jobId/frames?first=5&count=2&sha256=$batchDigest", batchBytes)
        assertEquals(409, oooResp.status)

        // Finish with stereo 48kHz WAV audio
        val wavBytes = buildStereoPcm16Wav(48000, frames = 960)
        val wavDigest = MediaContainerParsers.sha256Hex(wavBytes)
        val finishResp = request(
            "POST",
            "/api/studio/movie/$jobId/finish?frames=2&sound=1&sha256=$wavDigest",
            wavBytes,
            contentType = "audio/wav",
        )
        assertEquals(200, finishResp.status)
        assertTrue(finishResp.contentType.startsWith("video/mp4"))
        assertArrayEquals(FakeStudioEncoderBackend.FAKE_MP4_BYTES, finishResp.body)
        assertEquals(1, fakeBackend.lastSession!!.finishCalls.get())
        assertEquals(256_000, fakeBackend.lastSession!!.lastAudioBitrate)
        assertEquals(false, fakeBackend.lastSession!!.lastTrimAudio)
        assertTrue(fakeBackend.lastSession!!.lastHadAudio)

        // Idempotent download retry returns cached MP4 without re-running finishToMp4
        val finishRetry = request(
            "POST",
            "/api/studio/movie/$jobId/finish?frames=2&sound=1&sha256=$wavDigest",
            wavBytes,
            contentType = "audio/wav",
        )
        assertEquals(200, finishRetry.status)
        assertArrayEquals(FakeStudioEncoderBackend.FAKE_MP4_BYTES, finishRetry.body)
        assertEquals(1, fakeBackend.lastSession!!.finishCalls.get())

        // Different audio digest after finish returns 409
        val mismatchRetry = request(
            "POST",
            "/api/studio/movie/$jobId/finish?frames=2&sound=1&sha256=${"a".repeat(64)}",
            wavBytes,
            contentType = "audio/wav",
        )
        assertEquals(409, mismatchRetry.status)

        // DELETE disposes job and releases concurrency slot
        val delResp = request("DELETE", "/api/studio/movie/$jobId")
        assertEquals(200, delResp.status)
        assertTrue(fakeBackend.lastSession!!.aborted)

        val goneResp = request("DELETE", "/api/studio/movie/$jobId")
        assertEquals(404, goneResp.status)
    }

    @Test
    fun `card job supports MP4 export with audio trimming and rejects GIF with clear 501`() {
        val gifResp = request("POST", "/api/explore/card-job?format=gif&fps=15")
        assertEquals(501, gifResp.status)
        assertTrue(gifResp.text().contains("MP4"))

        val initResp = request("POST", "/api/explore/card-job?format=mp4&fps=24")
        assertEquals(201, initResp.status)
        val initObj = json.parseToJsonElement(initResp.text()).jsonObject
        assertEquals(true, initObj["ok"]?.jsonPrimitive?.boolean)
        val cardId = initObj["id"]!!.jsonPrimitive.content
        assertEquals(24, initObj["fps"]?.jsonPrimitive?.int)

        // Odd PNG width rejected with 400
        val oddResp = request("POST", "/api/explore/card-job/$cardId/frames", buildMinimalPng(721, 720))
        assertEquals(400, oddResp.status)

        // Upload 2 valid PNG frames
        val pngBatch = buildMinimalPng(1080, 1080) + buildMinimalPng(1080, 1080)
        val framesResp = request("POST", "/api/explore/card-job/$cardId/frames", pngBatch)
        assertEquals(200, framesResp.status)
        assertEquals(2, json.parseToJsonElement(framesResp.text()).jsonObject["frames"]?.jsonPrimitive?.int)

        // Finish with WAV audio
        val wavBytes = buildStereoPcm16Wav(48000, frames = 480)
        val finishResp = request("POST", "/api/explore/card-job/$cardId/finish?sound=1", wavBytes, contentType = "audio/wav")
        assertEquals(200, finishResp.status)
        assertTrue(finishResp.contentType.startsWith("video/mp4"))
        assertArrayEquals(FakeStudioEncoderBackend.FAKE_MP4_BYTES, finishResp.body)
        assertEquals(192_000, fakeBackend.lastSession!!.lastAudioBitrate)
        assertEquals(true, fakeBackend.lastSession!!.lastTrimAudio)

        // Card job auto-disposes after finish
        val afterFinish = request("DELETE", "/api/explore/card-job/$cardId")
        assertEquals(404, afterFinish.status)
    }

    @Test
    fun `studio audio supports M4A transcode and returns 501 for FLAC`() {
        val wavBytes = buildStereoPcm16Wav(48000, frames = 480)
        val m4aResp = request("POST", "/api/studio/audio?format=m4a", wavBytes, contentType = "audio/wav")
        assertEquals(200, m4aResp.status)
        assertTrue(m4aResp.contentType.startsWith("audio/mp4"))
        assertArrayEquals(FakeStudioEncoderBackend.FAKE_M4A_BYTES, m4aResp.body)

        val flacResp = request("POST", "/api/studio/audio?format=flac", wavBytes, contentType = "audio/wav")
        assertEquals(501, flacResp.status)
        assertTrue(flacResp.text().contains("M4A"))
    }

    // -------------------------------------------------------------------------
    // Helpers & Fake Backend
    // -------------------------------------------------------------------------

    private data class HttpResult(val status: Int, val body: ByteArray, val contentType: String) {
        fun text(): String = body.toString(Charsets.UTF_8)
    }

    private fun request(
        method: String,
        path: String,
        body: ByteArray? = null,
        contentType: String = "application/octet-stream",
    ): HttpResult {
        val conn = URL("${info.baseUrl}$path").openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.setRequestProperty("Cookie", "${ServerSecurityGuard.SESSION_COOKIE_NAME}=${info.sessionToken}")
        conn.setRequestProperty("Origin", info.baseUrl)
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", contentType)
            conn.outputStream.use { it.write(body) }
        }
        val status = conn.responseCode
        val stream = if (status in 200..299) conn.inputStream else conn.errorStream
        val respBytes = stream?.use { it.readBytes() } ?: ByteArray(0)
        val ct = conn.contentType.orEmpty()
        conn.disconnect()
        return HttpResult(status, respBytes, ct)
    }

    private class FakeStudioEncoderBackend : StudioMediaEncoderBackend {
        companion object {
            val FAKE_MP4_BYTES = "ftypisom-fake-mp4-payload".toByteArray(Charsets.US_ASCII)
            val FAKE_M4A_BYTES = "ftypM4A -fake-m4a-payload".toByteArray(Charsets.US_ASCII)
        }

        @Volatile var lastSession: FakeSession? = null

        override fun probeEncoder(fps: Int): EncoderProbeResult =
            EncoderProbeResult("fake-android-avc", "Android 硬件 · H.264")

        override fun openMp4Session(workDir: File, fps: Int, videoBitrateBps: Int?): VideoFrameMp4Session {
            return FakeSession().also { lastSession = it }
        }

        override fun transcodeWavToM4a(wavFile: File, outputFile: File, bitrateBps: Int) {
            assertNotNull(MediaContainerParsers.parseWavPcmHeader(wavFile, requireExactRiffSize = false))
            outputFile.writeBytes(FAKE_M4A_BYTES)
        }

        class FakeSession : VideoFrameMp4Session {
            val appendedFrames = ArrayList<ByteArray>()
            val finishCalls = AtomicInteger(0)
            @Volatile var lastHadAudio = false
            @Volatile var lastAudioBitrate = 0
            @Volatile var lastTrimAudio = false
            @Volatile var aborted = false

            override fun appendEncodedImageFrame(bytes: ByteArray, offset: Int, length: Int) {
                appendedFrames.add(bytes.copyOfRange(offset, offset + length))
            }

            override fun finishToMp4(
                audioWavFile: File?,
                audioBitrateBps: Int,
                trimAudioToVideoDuration: Boolean,
                outputFile: File,
            ) {
                finishCalls.incrementAndGet()
                lastHadAudio = audioWavFile != null && audioWavFile.isFile
                lastAudioBitrate = audioBitrateBps
                lastTrimAudio = trimAudioToVideoDuration
                outputFile.writeBytes(FAKE_MP4_BYTES)
            }

            override fun abort() {
                aborted = true
            }
        }
    }

    private fun buildMinimalJpeg(width: Int, height: Int, entropyBytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        // SOI
        out.write(0xFF); out.write(0xD8)
        // SOF0 (length = 11: 2 len + 1 prec + 2 h + 2 w + 1 comp + 3 compSpec)
        out.write(0xFF); out.write(0xC0)
        out.write(0x00); out.write(0x0B)
        out.write(8) // precision
        out.write((height ushr 8) and 0xFF); out.write(height and 0xFF)
        out.write((width ushr 8) and 0xFF); out.write(width and 0xFF)
        out.write(1) // 1 component
        out.write(1); out.write(0x11); out.write(0)
        // SOS (length = 8: 2 len + 1 ns + 2 comp + 3 spectral)
        out.write(0xFF); out.write(0xDA)
        out.write(0x00); out.write(0x08)
        out.write(1); out.write(1); out.write(0x00)
        out.write(0); out.write(63); out.write(0)
        // Entropy data
        out.write(entropyBytes)
        // EOI
        out.write(0xFF); out.write(0xD9)
        return out.toByteArray()
    }

    private fun buildMinimalPng(width: Int, height: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(width)
            putInt(height)
            put(8) // bit depth
            put(2) // RGB
            put(0); put(0); put(0)
        }.array()
        writePngChunk(out, "IHDR", ihdr)
        writePngChunk(out, "IDAT", byteArrayOf(0x78, 0x9C.toByte(), 0x03, 0x00, 0x00, 0x00, 0x00, 0x01))
        writePngChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun writePngChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        val lenBuf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(data.size).array()
        out.write(lenBuf)
        out.write(typeBytes)
        out.write(data)
        val crc = CRC32().apply {
            update(typeBytes)
            update(data)
        }.value
        out.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(crc.toInt()).array())
    }

    private fun buildStereoPcm16Wav(sampleRate: Int, frames: Int, extraJunk: Boolean = false): ByteArray {
        val dataSize = frames * 4
        val junkChunk = if (extraJunk) {
            ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("JUNK".toByteArray(Charsets.US_ASCII))
                putInt(4)
                putInt(0)
            }.array()
        } else {
            ByteArray(0)
        }
        val riffSize = 4 + 24 + junkChunk.size + 8 + dataSize
        return ByteBuffer.allocate(riffSize + 8).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(riffSize)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1) // PCM
            putShort(2) // stereo
            putInt(sampleRate)
            putInt(sampleRate * 4)
            putShort(4)
            putShort(16)
            if (junkChunk.isNotEmpty()) put(junkChunk)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataSize)
            repeat(frames) {
                putShort(1000)
                putShort(-1000)
            }
        }.array()
    }

    private fun buildStereoFloat32Wav(sampleRate: Int, frames: Int): ByteArray {
        val dataSize = frames * 8
        val riffSize = 4 + 24 + 8 + dataSize
        return ByteBuffer.allocate(riffSize + 8).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(riffSize)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(3) // IEEE float
            putShort(2)
            putInt(sampleRate)
            putInt(sampleRate * 8)
            putShort(8)
            putShort(32)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataSize)
            repeat(frames) {
                putFloat(0.25f)
                putFloat(-0.25f)
            }
        }.array()
    }

    private fun mp4Box(type: String, payload: ByteArray): ByteArray {
        val total = 8 + payload.size
        return ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(total)
            put(type.toByteArray(Charsets.US_ASCII))
            put(payload)
        }.array()
    }

    private fun findAscii(haystack: ByteArray, needle: String): Int {
        val n = needle.toByteArray(Charsets.US_ASCII)
        outer@ for (i in 0..haystack.size - n.size) {
            for (j in n.indices) {
                if (haystack[i + j] != n[j]) continue@outer
            }
            return i
        }
        return -1
    }
}
