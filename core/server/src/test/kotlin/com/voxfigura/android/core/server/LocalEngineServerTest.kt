package com.voxfigura.android.core.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.nio.file.Files

class LocalEngineServerTest {

    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var tempCacheDir: File
    private lateinit var server: LocalEngineServer
    private lateinit var info: StartedServerInfo

    private var hasStagedAssets = false

    private fun locateVoxfiguraAssetsRoot(): File? {
        val start = File(System.getProperty("user.dir") ?: ".").canonicalFile
        for (dir in generateSequence(start) { it.parentFile }) {
            val candidate = File(dir, "app/src/main/assets/voxfigura")
            if (candidate.isDirectory && File(candidate, "web/index.html").isFile) {
                return candidate
            }
        }
        return null
    }

    @Before
    fun setUp() {
        tempCacheDir = Files.createTempDirectory("vf-server-test-cache").toFile()
        val stagedRoot = locateVoxfiguraAssetsRoot()
        hasStagedAssets = stagedRoot != null
        val assetsRoot = stagedRoot ?: File(tempCacheDir, "fake-assets").apply {
            File(this, "web/examples").mkdirs()
            File(this, "web/index.html").writeText("<!doctype html><html><head></head><body></body></html>", Charsets.UTF_8)
            File(this, "web/examples/demo.vcproj").writeText("""{"version":1,"title":"demo"}""", Charsets.UTF_8)
        }
        server = LocalEngineServer(
            LocalEngineServices(
                assetSource = FilesystemAssetSource(assetsRoot),
                cacheDir = tempCacheDir,
                appVersionName = "1.1.0-test",
            ),
        )
        info = server.ensureStarted()
    }

    @After
    fun tearDown() {
        server.stop()
        tempCacheDir.deleteRecursively()
    }

    private data class HttpResp(
        val status: Int,
        val headers: Map<String, List<String>>,
        val body: ByteArray,
    ) {
        fun text(): String = body.toString(Charsets.UTF_8)
        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
    }

    private fun request(
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        includeCookie: Boolean = true,
        body: ByteArray? = null,
        contentType: String? = null,
        followRedirects: Boolean = false,
    ): HttpResp {
        val conn = (URL("${info.baseUrl}$path").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            instanceFollowRedirects = followRedirects
            connectTimeout = 5000
            readTimeout = 5000
            if (includeCookie) {
                setRequestProperty("Cookie", "${ServerSecurityGuard.SESSION_COOKIE_NAME}=${info.sessionToken}")
            }
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            if (body != null) {
                doOutput = true
                if (contentType != null) setRequestProperty("Content-Type", contentType)
                outputStream.use { it.write(body) }
            }
        }
        val code = conn.responseCode
        val stream = if (code in 200..399) conn.inputStream else conn.errorStream
        val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
        val hdrs = conn.headerFields.entries.mapNotNull { (k, v) -> if (k != null) k to v else null }.toMap()
        return HttpResp(code, hdrs, bytes)
    }

    private fun rawSocketStatusLine(requestText: String): String {
        Socket("127.0.0.1", info.port).use { sock ->
            sock.soTimeout = 5000
            sock.getOutputStream().write(requestText.toByteArray(Charsets.US_ASCII))
            sock.getOutputStream().flush()
            return BufferedReader(InputStreamReader(sock.getInputStream())).readLine().orEmpty()
        }
    }

    @Test
    fun `security guard blocks spoofed host cross site origin missing cookie and simple form content types`() {
        // 1. Spoofed Host header via raw socket (HttpURLConnection restricts Host / Origin / Sec-Fetch-* headers)
        val spoofHostStatus = rawSocketStatusLine(
            "GET /api/health HTTP/1.1\r\n" +
                "Host: evil.example:1234\r\n" +
                "Cookie: ${ServerSecurityGuard.SESSION_COOKIE_NAME}=${info.sessionToken}\r\n" +
                "Connection: close\r\n\r\n",
        )
        assertTrue("Expected 403 for spoofed Host, got: $spoofHostStatus", spoofHostStatus.contains(" 403 "))

        // 2. Sec-Fetch-Site: cross-site -> 403
        val crossSiteStatus = rawSocketStatusLine(
            "GET /api/health HTTP/1.1\r\n" +
                "Host: 127.0.0.1:${info.port}\r\n" +
                "Sec-Fetch-Site: cross-site\r\n" +
                "Cookie: ${ServerSecurityGuard.SESSION_COOKIE_NAME}=${info.sessionToken}\r\n" +
                "Connection: close\r\n\r\n",
        )
        assertTrue("Expected 403 for cross-site, got: $crossSiteStatus", crossSiteStatus.contains(" 403 "))

        // 3. Bad Origin -> 403
        val badOriginStatus = rawSocketStatusLine(
            "GET /api/health HTTP/1.1\r\n" +
                "Host: 127.0.0.1:${info.port}\r\n" +
                "Origin: http://evil.test\r\n" +
                "Cookie: ${ServerSecurityGuard.SESSION_COOKIE_NAME}=${info.sessionToken}\r\n" +
                "Connection: close\r\n\r\n",
        )
        assertTrue("Expected 403 for bad Origin, got: $badOriginStatus", badOriginStatus.contains(" 403 "))

        // 4. Missing session cookie -> 403
        val noCookie = request("GET", "/api/health", includeCookie = false)
        assertEquals(403, noCookie.status)

        // 5. POST with Content-Type: text/plain -> 415
        val badCt = request(
            method = "POST",
            path = "/api/models/local/load",
            body = "hello".toByteArray(Charsets.UTF_8),
            contentType = "text/plain",
        )
        assertEquals(415, badCt.status)
    }

    @Test
    fun `bootstrap nonce redirects and sets HttpOnly SameSite Strict session cookie`() {
        val resp = request(
            method = "GET",
            path = "/?boot=${info.bootNonce}",
            includeCookie = false,
            followRedirects = false,
        )
        assertEquals(302, resp.status)
        val setCookie = resp.header("Set-Cookie").orEmpty()
        assertTrue("Expected vf_session cookie, got $setCookie", setCookie.contains("${ServerSecurityGuard.SESSION_COOKIE_NAME}=${info.sessionToken}"))
        assertEquals("/", resp.header("Location"))
    }

    @Test
    fun `static html injection virtual assets and path traversal guards work`() {
        assumeTrue("Staged voxfigura assets required", hasStagedAssets)
        val indexResp = request("GET", "/")
        assertEquals(200, indexResp.status)
        val html = indexResp.text()
        assertTrue(html.contains("/__android/android-mobile-boot.js"))
        assertTrue(html.contains("/__android/android-mobile.css"))
        assertTrue(html.contains("/__android/android-mobile.js"))

        val cssOverlay = request("GET", "/__android/android-mobile.css")
        assertEquals(200, cssOverlay.status)

        val dictResp = request("GET", "/vocal-tract/assets/cmudict.dict")
        assertEquals(200, dictResp.status)
        assertTrue("Expected non-empty cmudict.dict", dictResp.body.size > 1000)

        val catalogResp = request("GET", "/data/ipa-plus-catalog.json")
        assertEquals(200, catalogResp.status)
        val parsedCat = json.parseToJsonElement(catalogResp.text())
        assertNotNull(parsedCat)

        val traversal = request("GET", "/../secrets")
        assertTrue("Expected 403 or 404 on path traversal, got ${traversal.status}", traversal.status == 403 || traversal.status == 404)
    }

    @Test
    fun `api health vtl meta local models ipa references range streaming and auxiliary routes succeed`() {
        assumeTrue("Staged voxfigura assets required", hasStagedAssets)
        // /api/health
        val health = request("GET", "/api/health")
        assertEquals(200, health.status)
        assertTrue(json.parseToJsonElement(health.text()).jsonObject["ok"]!!.jsonPrimitive.boolean)

        // /api/vtl/meta?speaker=JD2 and M01
        val jd2Meta = request("GET", "/api/vtl/meta?speaker=JD2")
        assertEquals(200, jd2Meta.status)
        val jd2Obj = json.parseToJsonElement(jd2Meta.text()).jsonObject
        assertEquals("JD2", jd2Obj["speaker"]?.jsonPrimitive?.content)
        assertEquals(19, jd2Obj["parameters"]?.jsonArray?.size)

        val m01Meta = request("GET", "/api/vtl/meta?speaker=M01")
        assertEquals(200, m01Meta.status)
        val m01Obj = json.parseToJsonElement(m01Meta.text()).jsonObject
        assertEquals("M01", m01Obj["speaker"]?.jsonPrimitive?.content)
        assertEquals(19, m01Obj["parameters"]?.jsonArray?.size)

        // /api/models/local
        val modelsLocal = request("GET", "/api/models/local")
        assertEquals(200, modelsLocal.status)
        val mlObj = json.parseToJsonElement(modelsLocal.text()).jsonObject
        assertEquals(9, mlObj["count"]?.jsonPrimitive?.int)
        assertNotNull(mlObj["available_count"]?.jsonPrimitive?.intOrNull)
        assertNotNull(mlObj["external_count"]?.jsonPrimitive?.intOrNull)
        assertNotNull(mlObj["total_bytes"]?.jsonPrimitive?.longOrNull)
        assertNotNull(mlObj["total_size_mb"]?.jsonPrimitive?.doubleOrNull)
        assertNotNull(mlObj["total_params_m"]?.jsonPrimitive?.doubleOrNull)
        assertNotNull(mlObj["cpu_cores"]?.jsonPrimitive?.intOrNull)
        assertEquals(2, mlObj["adaptive_threads_heavy"]?.jsonPrimitive?.intOrNull)
        assertFalse(mlObj["runtime_providers"]!!.jsonArray.isEmpty())
        val firstModel = mlObj["models"]!!.jsonArray.first().jsonObject
        assertNotNull(firstModel["size_mb"]?.jsonPrimitive?.doubleOrNull)
        assertNotNull(firstModel["params_m"]?.jsonPrimitive?.doubleOrNull)
        assertTrue(firstModel["file"]!!.jsonPrimitive.content.isNotEmpty())
        assertEquals("ONNX", firstModel["dtype_detail"]!!.jsonPrimitive.content)
        assertEquals("onnx", firstModel["variant"]!!.jsonPrimitive.content)
        assertTrue(firstModel["description"]!!.jsonPrimitive.content.isNotEmpty())

        // /api/models/ipa-references/index
        val refIndex = request("GET", "/api/models/ipa-references/index")
        assertEquals(200, refIndex.status)
        val refObj = json.parseToJsonElement(refIndex.text()).jsonObject
        assertTrue(refObj["ok"]!!.jsonPrimitive.boolean)
        assertFalse(refObj["records"]!!.jsonArray.isEmpty())

        // /api/models/ipa-references/main-T001/audio with Range 0-1023 -> 206 & out-of-range -> 416
        val fullAudio = request("GET", "/api/models/ipa-references/main-T001/audio")
        assertEquals(200, fullAudio.status)
        assertTrue(fullAudio.body.size > 1024)

        val partAudio = request("GET", "/api/models/ipa-references/main-T001/audio", headers = mapOf("Range" to "bytes=0-1023"))
        assertEquals(206, partAudio.status)
        assertEquals(1024, partAudio.body.size)
        assertArrayEquals(fullAudio.body.copyOfRange(0, 1024), partAudio.body)
        assertTrue(partAudio.header("Content-Range").orEmpty().startsWith("bytes 0-1023/"))

        val unsatAudio = request("GET", "/api/models/ipa-references/main-T001/audio", headers = mapOf("Range" to "bytes=99999999-"))
        assertEquals(416, unsatAudio.status)

        // /api/models/ipa-recording-edits/limits
        val limits = request("GET", "/api/models/ipa-recording-edits/limits")
        assertEquals(200, limits.status)
        val limitsObj = json.parseToJsonElement(limits.text()).jsonObject
        assertEquals(50, limitsObj["fps"]?.jsonPrimitive?.int)
        assertEquals(27, limitsObj["fields"]?.jsonArray?.size)

        // Auxiliary compatibility shims
        for (auxPath in listOf("/api/app/announcements", "/api/portable/cache", "/api/ai/status")) {
            val auxResp = request("GET", auxPath)
            assertEquals("Expected 200 on $auxPath", 200, auxResp.status)
            assertTrue(json.parseToJsonElement(auxResp.text()).jsonObject["ok"]!!.jsonPrimitive.boolean)
        }

        // /api/android/export-temp
        val samplePayload = ByteArray(4096) { i -> (i and 0xFF).toByte() }
        val exportResp = request(
            method = "POST",
            path = "/api/android/export-temp?filename=test.wav&mime=audio/wav",
            body = samplePayload,
            contentType = "application/octet-stream",
        )
        assertEquals(200, exportResp.status)
        val expObj = json.parseToJsonElement(exportResp.text()).jsonObject
        assertTrue(expObj["ok"]!!.jsonPrimitive.boolean)
        assertEquals(4096, expObj["bytes"]?.jsonPrimitive?.int)
        val stagedFile = File(expObj["path"]!!.jsonPrimitive.content)
        assertTrue(stagedFile.isFile)
        assertArrayEquals(samplePayload, stagedFile.readBytes())

        // /api/android/export-temp rejects declared payloads exceeding MAX_EXPORT_BINARY_BYTES (512 MiB) with 413
        val oversizedStatus = rawSocketStatusLine(
            "POST /api/android/export-temp?filename=huge.webm&mime=video/webm HTTP/1.1\r\n" +
                "Host: 127.0.0.1:${info.port}\r\n" +
                "Content-Type: application/octet-stream\r\n" +
                "Content-Length: ${ServerSecurityGuard.MAX_EXPORT_BINARY_BYTES + 1L}\r\n" +
                "Cookie: ${ServerSecurityGuard.SESSION_COOKIE_NAME}=${info.sessionToken}\r\n" +
                "Connection: close\r\n\r\n",
        )
        assertTrue("Expected 413 for >512 MiB export-temp, got: $oversizedStatus", oversizedStatus.contains(" 413 "))

        // /api/m27/transcribe clean 503
        val transcribe = request(
            method = "POST",
            path = "/api/m27/transcribe",
            body = "{}".toByteArray(Charsets.UTF_8),
            contentType = "application/json",
        )
        assertEquals(503, transcribe.status)
        assertEquals(
            "model_unavailable",
            json.parseToJsonElement(transcribe.text()).jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content,
        )
    }

    @Test
    fun `VtlRequestParser and ProsodyApiHelpers match upstream validation and punctuation contracts`() {
        val (pArr, uttP) = ProsodyApiHelpers.extractPunctBySyllable("不(bu2)好，你好吗？", 5)
        assertEquals(3, uttP)
        assertEquals(1, pArr[1]) // comma after 好
        assertEquals(3, pArr[4]) // question at end

        val (koP, koUtt) = ProsodyApiHelpers.extractPunctBySyllable("안녕, 하세요!", 5)
        assertEquals(4, koUtt)
        assertEquals(1, koP[1])
        assertEquals(4, koP[4])

        assertEquals("ipa", ProsodyApiHelpers.detectProsodyLanguage("[pʰ a]"))
        assertEquals("ipa", ProsodyApiHelpers.detectProsodyLanguage("pʰ a"))
        assertEquals("en", ProsodyApiHelpers.detectProsodyLanguage("hello, banana chatbots!"))
        assertEquals("en", ProsodyApiHelpers.detectProsodyLanguage("say [pʰ a] now"))
        assertEquals("ko", ProsodyApiHelpers.detectProsodyLanguage("안녕, 하세요!"))
        assertEquals("zh", ProsodyApiHelpers.detectProsodyLanguage("不(bu2)好"))

        val tgtJson = json.parseToJsonElement("""{"TTY": 0.4, "F0": 261.63}""")
        val dltJson = json.parseToJsonElement("""{"TRY": -0.5, "VO": 0.2}""")
        val edits = VtlRequestParser.parsePoseTargetOrDelta(tgtJson, dltJson)
        assertEquals(0.4f, edits.m27Target[11]!!, 1e-5f)
        assertEquals(0.4f, edits.t19Target[11]!!, 1e-5f)
        assertEquals(261.63f, edits.m27Target[17]!!, 1e-4f)
        assertEquals(-0.5f, edits.t19Delta[15]!!, 1e-5f)
        assertEquals(0.2f, edits.m27Delta[7]!!, 1e-5f)

        var threw = false
        try {
            VtlRequestParser.parsePoseTargetOrDelta(json.parseToJsonElement("""{"TTY": 99.0}"""), null)
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Out-of-range TTY should throw without silent clamping", threw)

        // parseParams19 & parseShapeArray & validateVtlScalarArgs
        val valid19 = (0 until 19).joinToString(",") { (it * 0.05).toString() }
        val parsed19 = VtlRequestParser.parseParams19(json.parseToJsonElement("[$valid19]").jsonArray)
        assertNotNull(parsed19)
        assertEquals(19, parsed19!!.size)
        assertEquals(0.45, parsed19[9], 1e-6)
        assertEquals(null, VtlRequestParser.parseParams19(json.parseToJsonElement("[1.0, 2.0]").jsonArray))
        assertEquals(null, VtlRequestParser.parseParams19(json.parseToJsonElement("""[${(0 until 18).joinToString(",") { "0" }},"NaN"]""").jsonArray))

        val shape4 = VtlRequestParser.parseShapeArray(json.parseToJsonElement("[0.12, -0.05]"), 4)
        assertArrayEquals(doubleArrayOf(0.12, -0.05, 0.0, 0.0), shape4, 1e-9)

        assertEquals(null, VtlRequestParser.validateVtlScalarArgs(json.parseToJsonElement("""{"lip_width":1.0,"larynx_height":0.0,"section_count":65}""").jsonObject))
        assertEquals("lip_width", VtlRequestParser.validateVtlScalarArgs(json.parseToJsonElement("""{"lip_width":0.2}""").jsonObject)?.first)
        assertEquals("larynx_height", VtlRequestParser.validateVtlScalarArgs(json.parseToJsonElement("""{"larynx_height":1.5}""").jsonObject)?.first)
        assertEquals("section_count", VtlRequestParser.validateVtlScalarArgs(json.parseToJsonElement("""{"section_count":42}""").jsonObject)?.first)

        // validateShapeArray bounds (Meta JD2 limits: [0.5, 0.8, 0.5, 0.4] for tongue_shape)
        val (validTs, validTsErr) = VtlRequestParser.validateShapeArray(
            json.parseToJsonElement("[0.45, -0.75, 0.48, -0.35]"),
            "tongue_shape",
            VtlRequestParser.TONGUE_SHAPE_LIMITS,
        )
        assertEquals(null, validTsErr)
        assertArrayEquals(doubleArrayOf(0.45, -0.75, 0.48, -0.35), validTs!!, 1e-9)
        assertEquals(
            "tongue_shape[2]",
            VtlRequestParser.validateShapeArray(
                json.parseToJsonElement("[0, 0, 0.6, 0]"),
                "tongue_shape",
                VtlRequestParser.TONGUE_SHAPE_LIMITS,
            ).second?.first,
        )
        assertEquals(
            "tongue_shape[3]",
            VtlRequestParser.validateShapeArray(
                json.parseToJsonElement("[0, 0, 0, 0.45]"),
                "tongue_shape",
                VtlRequestParser.TONGUE_SHAPE_LIMITS,
            ).second?.first,
        )

        // validateLivePullArgs strict bounds & glottis validation
        val (lpOk, lpOkErr) = VtlRequestParser.validateLivePullArgs(
            json.parseToJsonElement("""{"params":[$valid19],"blocks":5,"f0_hz":220.0,"pressure_pa":900.0,"glottis":[220,900,0.01,0.02,1,0,0,0]}""").jsonObject,
        )
        assertEquals(null, lpOkErr)
        assertNotNull(lpOk)
        assertEquals(5, lpOk!!.blocks)
        assertEquals(220.0, lpOk.f0Hz, 1e-6)
        assertEquals(
            "blocks",
            VtlRequestParser.validateLivePullArgs(json.parseToJsonElement("""{"params":[$valid19],"blocks":0}""").jsonObject).second?.first,
        )
        assertEquals(
            "blocks",
            VtlRequestParser.validateLivePullArgs(json.parseToJsonElement("""{"params":[$valid19],"blocks":99}""").jsonObject).second?.first,
        )
        assertEquals(
            "blocks",
            VtlRequestParser.validateLivePullArgs(json.parseToJsonElement("""{"params":[$valid19],"blocks":"abc"}""").jsonObject).second?.first,
        )
        assertEquals(
            "f0_hz",
            VtlRequestParser.validateLivePullArgs(json.parseToJsonElement("""{"params":[$valid19],"f0_hz":10.0}""").jsonObject).second?.first,
        )
        assertEquals(
            "f0_hz",
            VtlRequestParser.validateLivePullArgs(json.parseToJsonElement("""{"params":[$valid19],"f0_hz":700.0}""").jsonObject).second?.first,
        )
        assertEquals(
            "pressure_pa",
            VtlRequestParser.validateLivePullArgs(json.parseToJsonElement("""{"params":[$valid19],"pressure_pa":-5.0}""").jsonObject).second?.first,
        )
        assertEquals(
            "pressure_pa",
            VtlRequestParser.validateLivePullArgs(json.parseToJsonElement("""{"params":[$valid19],"pressure_pa":2000.0}""").jsonObject).second?.first,
        )
        assertEquals(
            "glottis",
            VtlRequestParser.validateLivePullArgs(json.parseToJsonElement("""{"params":[$valid19],"glottis":[1,2]}""").jsonObject).second?.first,
        )
        assertEquals(
            "glottis[6]",
            VtlRequestParser.validateLivePullArgs(json.parseToJsonElement("""{"params":[$valid19],"glottis":[1,2,3,4,5,6,"NaN"]}""").jsonObject).second?.first,
        )

        // validateBatchContourArgs top-level shape broadcast + per-frame override + bounds + length parity
        val (bcOk, bcErr) = VtlRequestParser.validateBatchContourArgs(
            json.parseToJsonElement(
                """{"poses":[[$valid19],[$valid19]],"tongue_shape":[0.1,-0.2,0.3,-0.1],"lip_shape":[0.2,0,0,0],"lip_width_frames":[1.2,null]}""",
            ).jsonObject,
            poseCount = 2,
        )
        assertEquals(null, bcErr)
        assertEquals(2, bcOk!!.frames.size)
        assertEquals(1.2, bcOk.frames[0].lipWidth, 1e-6)
        assertEquals(1.0, bcOk.frames[1].lipWidth, 1e-6)
        assertArrayEquals(doubleArrayOf(0.1, -0.2, 0.3, -0.1), bcOk.frames[1].tongueShape2!!, 1e-6)
        assertArrayEquals(doubleArrayOf(0.2, 0.0, 0.0, 0.0), bcOk.frames[0].lipShape4!!, 1e-6)
        assertEquals(
            "lip_width_frames",
            VtlRequestParser.validateBatchContourArgs(
                json.parseToJsonElement("""{"poses":[[$valid19],[$valid19]],"lip_width_frames":[1.2]}""").jsonObject,
                poseCount = 2,
            ).second?.first,
        )
        assertEquals(
            "lip_width_frames[0]",
            VtlRequestParser.validateBatchContourArgs(
                json.parseToJsonElement("""{"poses":[[$valid19]],"lip_width_frames":[2.5]}""").jsonObject,
                poseCount = 1,
            ).second?.first,
        )
        assertEquals(
            "tongue_shape_frames[0][2]",
            VtlRequestParser.validateBatchContourArgs(
                json.parseToJsonElement("""{"poses":[[$valid19]],"tongue_shape_frames":[[0,0,0.75,0]]}""").jsonObject,
                poseCount = 1,
            ).second?.first,
        )
    }

    @Test
    fun `vtl pose-batch and live-pull return explicit 503 when engine absent`() {
        for (path in listOf("/api/vtl/pose-batch", "/api/vtl/live-pull")) {
            val resp = request(
                method = "POST",
                path = path,
                body = "{}".toByteArray(Charsets.UTF_8),
                contentType = "application/json",
            )
            assertEquals(503, resp.status)
            assertEquals(
                "model_unavailable",
                json.parseToJsonElement(resp.text()).jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content,
            )
        }
    }

    @Test
    fun `M27RequestValidator enforces VTLN modes bounds and hold-preview speaker inputs`() {
        val (vtlnDefault, vtlnDefErr) = M27RequestValidator.parseVtlnArgs(
            json.parseToJsonElement("{}").jsonObject,
        )
        assertEquals(null, vtlnDefErr)
        assertEquals("off", vtlnDefault!!.mode)
        assertEquals(1800.0, vtlnDefault.fBreakHz, 1e-6)

        val (vtlnValid, vtlnValidErr) = M27RequestValidator.parseVtlnArgs(
            json.parseToJsonElement(
                """{"anatomy_vtln_mode":"female","anatomy_vtln_alpha_pharynx":0.85,"anatomy_vtln_alpha_oral":0.94,"anatomy_vtln_f_break_hz":2000}""",
            ).jsonObject,
        )
        assertEquals(null, vtlnValidErr)
        assertEquals("female", vtlnValid!!.mode)
        assertEquals(0.85, vtlnValid.alphaPharynx!!, 1e-6)
        assertEquals(0.94, vtlnValid.alphaOral!!, 1e-6)
        assertEquals(2000.0, vtlnValid.fBreakHz, 1e-6)

        assertEquals(
            "validation_error",
            M27RequestValidator.parseVtlnArgs(
                json.parseToJsonElement("""{"anatomy_vtln_mode":"bogus"}""").jsonObject,
            ).second?.first,
        )
        assertEquals(
            "out_of_range",
            M27RequestValidator.parseVtlnArgs(
                json.parseToJsonElement("""{"anatomy_vtln_alpha_pharynx":0.50}""").jsonObject,
            ).second?.first,
        )
        assertEquals(
            "out_of_range",
            M27RequestValidator.parseVtlnArgs(
                json.parseToJsonElement("""{"anatomy_vtln_alpha_oral":1.50}""").jsonObject,
            ).second?.first,
        )
        assertEquals(
            "out_of_range",
            M27RequestValidator.parseVtlnArgs(
                json.parseToJsonElement("""{"anatomy_vtln_f_break_hz":500.0}""").jsonObject,
            ).second?.first,
        )

        val zeros27 = List(27) { 0.0 }.joinToString(",")
        val (hpOk, hpErr) = M27RequestValidator.parseHoldPreviewArgs(
            json.parseToJsonElement(
                """{"controls":[$zeros27],"frames":40,"speaker_profile":"default-female","speaker_ref_wav_base64":"AAAA"}""",
            ).jsonObject,
        )
        assertEquals(null, hpErr)
        assertEquals(40, hpOk!!.frames)
        assertEquals(com.voxfigura.android.core.domain.SpeakerProfile.FEMALE, hpOk.speakerProfile)
        assertEquals("AAAA", hpOk.customSpeakerB64)

        assertEquals(
            "out_of_range",
            M27RequestValidator.parseHoldPreviewArgs(
                json.parseToJsonElement("""{"controls":[$zeros27],"frames":5}""").jsonObject,
            ).second?.first,
        )
        assertEquals(
            "validation_error",
            M27RequestValidator.parseHoldPreviewArgs(
                json.parseToJsonElement("""{"controls":[$zeros27],"frames":30,"speaker_wav_base64":123}""").jsonObject,
            ).second?.first,
        )
    }

    @Test
    fun `app update check stub never triggers web desktop update modal`() {
        val resp = request("GET", "/api/app/update-check")
        assertEquals(200, resp.status)
        val obj = json.parseToJsonElement(resp.text()).jsonObject
        assertEquals(true, obj["ok"]?.jsonPrimitive?.boolean)
        assertEquals("local-android", obj["source"]?.jsonPrimitive?.content)
        val manifest = obj["manifest"]!!.jsonObject
        assertEquals("voxfigura/update-manifest", manifest["schema"]?.jsonPrimitive?.content)
        val channels = manifest["channels"]!!.jsonObject
        assertEquals(setOf("public"), channels.keys)
        assertEquals("0.0.0", channels["public"]?.jsonObject?.get("version")?.jsonPrimitive?.content)
    }

    @Test
    fun `timbre anchor parser, portable locale route, and trilingual IPA catalog overlays work`() {
        val (noneSpec, noneErr) = VtlRequestParser.validateTimbreAnchor(null)
        assertEquals(null, noneSpec)
        assertEquals(null, noneErr)

        val validJson = json.parseToJsonElement(
            """{"version":1,"f0_quantiles_hz":[150,210,280],"pressure_quantiles_pa":[750,880,1020],"frames_per_step":25,"silence_frames":25}""",
        )
        val (okSpec, okErr) = VtlRequestParser.validateTimbreAnchor(validJson)
        assertEquals(null, okErr)
        assertNotNull(okSpec)
        assertEquals(3, okSpec!!.f0QuantilesHz.size)
        assertEquals(210f, okSpec.f0QuantilesHz[1], 1e-4f)

        val badF0 = json.parseToJsonElement("""{"version":1,"f0_quantiles_hz":[25,210],"pressure_quantiles_pa":[750,880]}""")
        assertEquals("out_of_range", VtlRequestParser.validateTimbreAnchor(badF0).second?.first)
        val badVer = json.parseToJsonElement("""{"version":2,"f0_quantiles_hz":[150,210],"pressure_quantiles_pa":[750,880]}""")
        assertEquals("validation_error", VtlRequestParser.validateTimbreAnchor(badVer).second?.first)
        val badBool = json.parseToJsonElement("""{"version":true,"f0_quantiles_hz":[150,210],"pressure_quantiles_pa":[750,880]}""")
        assertEquals("validation_error", VtlRequestParser.validateTimbreAnchor(badBool).second?.first)

        val locResp = request(
            method = "POST",
            path = "/api/portable/locale",
            body = """{"locale":"ja"}""".toByteArray(Charsets.UTF_8),
            contentType = "application/json",
        )
        assertEquals(200, locResp.status)
        assertTrue(json.parseToJsonElement(locResp.text()).jsonObject["ok"]!!.jsonPrimitive.boolean)

        assertTrue(
            "Expected .vcproj MIME to be application/json",
            mimeForPath("examples/bishangguan.vcproj").toString().startsWith("application/json"),
        )
        if (hasStagedAssets) {
            for (catalogPath in listOf("/data/ipa-plus-catalog.charts.en.json", "/data/ipa-plus-catalog.ja.json")) {
                val catResp = request("GET", catalogPath)
                assertEquals("Expected 200 on $catalogPath", 200, catResp.status)
                assertTrue("Expected non-empty JSON on $catalogPath", catResp.body.size > 1000)
            }
            val projResp = request("GET", "/examples/bishangguan.vcproj")
            assertEquals(200, projResp.status)
            assertTrue(projResp.header("Content-Type").orEmpty().startsWith("application/json"))
            assertTrue(projResp.body.size > 1000)
        } else {
            val demoProjResp = request("GET", "/examples/demo.vcproj")
            assertEquals(200, demoProjResp.status)
            assertTrue(demoProjResp.header("Content-Type").orEmpty().startsWith("application/json"))
        }
    }

    @Test
    fun `models audio-decode route transcodes WAV and enforces max_sec and validation`() {
        val wav1s = com.voxfigura.android.core.engine.WavCodec.encodePcm16Wav(FloatArray(16000) { 0.05f }, 16000)
        val okResp = request(
            method = "POST",
            path = "/api/models/audio-decode?filename=test.wav&max_sec=2.0",
            body = wav1s,
            contentType = "application/octet-stream",
        )
        assertEquals(200, okResp.status)
        assertTrue(okResp.header("Content-Type").orEmpty().startsWith("audio/wav"))
        assertTrue(AudioFormatDecoder.isRiffWaveBytes(okResp.body))

        val tooLong = request(
            method = "POST",
            path = "/api/models/audio-decode?filename=test.wav&max_sec=0.5",
            body = wav1s,
            contentType = "application/octet-stream",
        )
        assertEquals(400, tooLong.status)
        assertEquals(
            "audio_too_long",
            json.parseToJsonElement(tooLong.text()).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content,
        )

        val badRange = request(
            method = "POST",
            path = "/api/models/audio-decode?filename=test.wav&max_sec=999",
            body = wav1s,
            contentType = "application/octet-stream",
        )
        assertEquals(400, badRange.status)
        assertEquals(
            "out_of_range",
            json.parseToJsonElement(badRange.text()).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content,
        )

        val badNum = request(
            method = "POST",
            path = "/api/models/audio-decode?filename=test.wav&max_sec=abc",
            body = wav1s,
            contentType = "application/octet-stream",
        )
        assertEquals(400, badNum.status)
        assertEquals(
            "validation_error",
            json.parseToJsonElement(badNum.text()).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content,
        )

        val shortBody = request(
            method = "POST",
            path = "/api/models/audio-decode?filename=empty.wav",
            body = ByteArray(4),
            contentType = "application/octet-stream",
        )
        assertEquals(400, shortBody.status)
        assertEquals(
            "audio_decode_failed",
            json.parseToJsonElement(shortBody.text()).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content,
        )
    }
}
