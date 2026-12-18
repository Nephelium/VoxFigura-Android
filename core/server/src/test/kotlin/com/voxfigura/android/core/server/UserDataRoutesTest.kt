package com.voxfigura.android.core.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.net.URLEncoder
import java.nio.file.Files

class UserDataRoutesTest {

    private lateinit var tempDir: File
    private lateinit var userDataDir: File
    private lateinit var server: LocalEngineServer
    private lateinit var info: StartedServerInfo
    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("vf-user-data-test").toFile()
        userDataDir = File(tempDir, "persistent-user-data")
        val assetsRoot = File(tempDir, "fake-assets").apply {
            File(this, "web").mkdirs()
            File(this, "web/index.html").writeText("<html><head></head><body>ok</body></html>", Charsets.UTF_8)
        }
        server = LocalEngineServer(
            LocalEngineServices(
                assetSource = FilesystemAssetSource(assetsRoot),
                cacheDir = tempDir,
                appVersionName = "1.1.8-test",
                userDataDir = userDataDir,
            ),
        )
        info = server.ensureStarted()
    }

    @After
    fun tearDown() {
        server.stop()
        tempDir.deleteRecursively()
    }

    @Test
    fun `downloads-dir returns empty string 200 without 404 noise`() {
        val resp = request("GET", "/api/system/downloads-dir", includeUserDataHeader = false)
        assertEquals(200, resp.status)
        val obj = json.parseToJsonElement(resp.text()).jsonObject
        assertEquals(true, obj["ok"]?.jsonPrimitive?.boolean)
        assertEquals("", obj["downloadsDir"]?.jsonPrimitive?.content)
    }

    @Test
    fun `user-data enforces custom header, method allowlist, and json content-type`() {
        val noHdr = request("GET", "/api/user-data/lexicon", includeUserDataHeader = false)
        assertEquals(403, noHdr.status)
        assertEquals("forbidden_origin", errorCode(noHdr))

        val badMethod = request("POST", "/api/user-data/lexicon", body = "{}".toByteArray())
        assertEquals(405, badMethod.status)
        assertEquals("method_not_allowed", errorCode(badMethod))
        assertEquals("GET, PUT", badMethod.allowHeader)

        val badCt = request(
            "PUT",
            "/api/user-data/lexicon",
            body = "{}".toByteArray(),
            contentType = "application/octet-stream",
        )
        assertEquals(415, badCt.status)
        assertEquals("unsupported_media_type", errorCode(badCt))

        val badJson = request("PUT", "/api/user-data/lexicon", body = "{not-json".toByteArray())
        assertEquals(400, badJson.status)
        assertEquals("invalid_json", errorCode(badJson))
    }

    @Test
    fun `manifest merge preserves disk books, guards empty overwrite, honors tombstones, and recovers from bak`() {
        val initial = request("GET", "/api/user-data/lexicon")
        assertEquals(200, initial.status)
        val initObj = json.parseToJsonElement(initial.text()).jsonObject
        assertEquals(true, initObj["ok"]?.jsonPrimitive?.boolean)
        assertTrue(initObj["manifest"] is JsonNull)

        val put1 = request(
            "PUT",
            "/api/user-data/lexicon",
            body = """
                {
                  "schema": "voxfigura/user-lexicon-backup",
                  "books": [
                    {"id": "book-a", "name": "广州粤语", "updatedAt": 1000, "entryCount": 50},
                    {"id": "book-b", "name": "潮汕话", "updatedAt": 2000, "entryCount": 30}
                  ],
                  "aux": {"vocalcut.dictPrefs.v1": "{\"lang\":\"yue\"}"}
                }
            """.trimIndent().toByteArray(),
        )
        assertEquals(200, put1.status)

        // Second write from another origin: omits book-a, tries to overwrite book-b with empty entryCount=0,
        // adds book-c, and tombstones book-a with deletedAt < updatedAt (must NOT delete book-a).
        val put2 = request(
            "PUT",
            "/api/user-data/lexicon",
            body = """
                {
                  "schema": "voxfigura/user-lexicon-backup",
                  "books": [
                    {"id": "book-b", "name": "潮汕话", "updatedAt": 3000, "entryCount": 0},
                    {"id": "book-c", "name": "客家话", "updatedAt": 2500, "entryCount": 12}
                  ],
                  "tombstones": [{"id": "book-a", "deletedAt": 900}]
                }
            """.trimIndent().toByteArray(),
        )
        assertEquals(200, put2.status)
        val merged2 = json.parseToJsonElement(put2.text()).jsonObject["manifest"]!!.jsonObject
        val books2 = merged2["books"]!!.jsonArray.associateBy { it.jsonObject["id"]!!.jsonPrimitive.content }
        assertEquals(setOf("book-a", "book-b", "book-c"), books2.keys)
        // Empty incoming must not overwrite non-empty book-b
        assertEquals(30, books2["book-b"]!!.jsonObject["entryCount"]!!.jsonPrimitive.int)
        // Existing aux survived empty incoming aux
        assertEquals("{\"lang\":\"yue\"}", merged2["aux"]!!.jsonObject["vocalcut.dictPrefs.v1"]!!.jsonPrimitive.content)

        // Now send tombstone newer than book-a.updatedAt (1500 >= 1000) -> deletes book-a
        val put3 = request(
            "PUT",
            "/api/user-data/lexicon",
            body = """
                {
                  "schema": "voxfigura/user-lexicon-backup",
                  "books": [{"id": "book-c", "name": "客家话", "updatedAt": 2500, "entryCount": 12}],
                  "tombstones": [{"id": "book-a", "deletedAt": 1500}]
                }
            """.trimIndent().toByteArray(),
        )
        assertEquals(200, put3.status)
        val books3 = json.parseToJsonElement(put3.text()).jsonObject["manifest"]!!.jsonObject["books"]!!.jsonArray
            .map { it.jsonObject["id"]!!.jsonPrimitive.content }.toSet()
        assertEquals(setOf("book-b", "book-c"), books3)

        // Corrupt primary manifest.json -> read falls back to manifest.json.bak
        val manifestFile = File(userDataDir, "lexicon/manifest.json")
        val bakFile = File(userDataDir, "lexicon/manifest.json.bak")
        assertTrue(manifestFile.isFile)
        assertTrue(bakFile.isFile)
        manifestFile.writeText("{{{corrupted-json", Charsets.UTF_8)

        val recovered = request("GET", "/api/user-data/lexicon")
        assertEquals(200, recovered.status)
        val recManifest = json.parseToJsonElement(recovered.text()).jsonObject["manifest"]!!.jsonObject
        assertEquals("voxfigura/user-lexicon-backup", recManifest["schema"]!!.jsonPrimitive.content)
        assertTrue(recManifest["books"]!!.jsonArray.isNotEmpty())

        // Invalid aux key rejected with 400
        val badAux = request(
            "PUT",
            "/api/user-data/lexicon",
            body = """{"schema":"voxfigura/user-lexicon-backup","books":[],"aux":{"evil.key":"1"}}""".toByteArray(),
        )
        assertEquals(400, badAux.status)
        assertEquals("validation_error", errorCode(badAux))
    }

    @Test
    fun `book snapshot enforces traversal safety, conflict guards, and 404 on missing`() {
        val missing = request("GET", "/api/user-data/lexicon/book?id=does-not-exist")
        assertEquals(404, missing.status)
        assertEquals("not_found", errorCode(missing))

        val trickyId = "../../../evil/../../custom-book"
        val putBook = request(
            "PUT",
            "/api/user-data/lexicon/book",
            body = """
                {
                  "id": "$trickyId",
                  "updatedAt": 5000,
                  "entries": {
                    "好": {"word": "好", "ipa": "hou˧˥"}
                  }
                }
            """.trimIndent().toByteArray(),
        )
        assertEquals(200, putBook.status)
        val putObj = json.parseToJsonElement(putBook.text()).jsonObject
        assertEquals(trickyId, putObj["id"]?.jsonPrimitive?.content)
        assertEquals(1, putObj["entryCount"]?.jsonPrimitive?.int)

        // File stays strictly inside lexicon/books/ with sha256-derived filename
        val booksDir = File(userDataDir, "lexicon/books")
        val files = booksDir.listFiles()?.filter { it.name.endsWith(".json") }.orEmpty()
        assertEquals(1, files.size)
        assertTrue(files[0].name.startsWith("book-"))
        assertFalse(files[0].name.contains("evil"))

        // Read back via URL-encoded id
        val encId = URLEncoder.encode(trickyId, "UTF-8")
        val got = request("GET", "/api/user-data/lexicon/book?id=$encId")
        assertEquals(200, got.status)
        val bookObj = json.parseToJsonElement(got.text()).jsonObject["book"]!!.jsonObject
        assertEquals(trickyId, bookObj["id"]?.jsonPrimitive?.content)
        assertEquals("hou˧˥", bookObj["entries"]!!.jsonObject["好"]!!.jsonObject["ipa"]?.jsonPrimitive?.content)

        // Stale updatedAt rejected with 409 stale_snapshot
        val stale = request(
            "PUT",
            "/api/user-data/lexicon/book",
            body = """{"id":"$trickyId","updatedAt":4000,"entries":{"好":{"word":"好"}}}""".toByteArray(),
        )
        assertEquals(409, stale.status)
        assertEquals("stale_snapshot", errorCode(stale))

        // Empty overwrite of non-empty book rejected with 409 empty_snapshot_rejected
        val emptyOverwrite = request(
            "PUT",
            "/api/user-data/lexicon/book",
            body = """{"id":"$trickyId","updatedAt":6000,"entries":{}}""".toByteArray(),
        )
        assertEquals(409, emptyOverwrite.status)
        assertEquals("empty_snapshot_rejected", errorCode(emptyOverwrite))
    }

    @Test
    fun `aux timestamps, auxTombstones, deleted_book_rejected, and corrupted-primary bak protection work`() {
        val put1 = request(
            "PUT",
            "/api/user-data/lexicon",
            body = """
                {
                  "schema": "voxfigura/user-lexicon-backup",
                  "books": [{"id": "b1", "name": "广府", "updatedAt": 2000, "entryCount": 5}],
                  "aux": {
                    "vocalcut.dictPrefs.v1": "{\"lang\":\"yue\"}",
                    "vocalcut.pack.a": "v2"
                  },
                  "auxUpdatedAt": {
                    "vocalcut.dictPrefs.v1": 2000,
                    "vocalcut.pack.a": 2000
                  }
                }
            """.trimIndent().toByteArray(),
        )
        assertEquals(200, put1.status)

        // Older auxUpdatedAt must NOT clobber newer value; auxTombstone newer than stamp deletes vocalcut.pack.a
        val put2 = request(
            "PUT",
            "/api/user-data/lexicon",
            body = """
                {
                  "schema": "voxfigura/user-lexicon-backup",
                  "books": [{"id": "b1", "name": "广府", "updatedAt": 2000, "entryCount": 5}],
                  "aux": {
                    "vocalcut.dictPrefs.v1": "{\"lang\":\"cmn\"}",
                    "vocalcut.pack.b": "added"
                  },
                  "auxUpdatedAt": {
                    "vocalcut.dictPrefs.v1": 1000,
                    "vocalcut.pack.b": 2500
                  },
                  "auxTombstones": [{"key": "vocalcut.pack.a", "deletedAt": 2100}],
                  "tombstones": [{"id": "b1", "deletedAt": 2500}]
                }
            """.trimIndent().toByteArray(),
        )
        assertEquals(200, put2.status)
        val m2 = json.parseToJsonElement(put2.text()).jsonObject["manifest"]!!.jsonObject
        // Even though b1 was in incoming.books, tombstone deletedAt (2500) >= book.updatedAt (2000) removes it
        assertTrue(m2["books"]!!.jsonArray.isEmpty())
        val aux2 = m2["aux"]!!.jsonObject
        assertEquals("{\"lang\":\"yue\"}", aux2["vocalcut.dictPrefs.v1"]!!.jsonPrimitive.content)
        assertFalse(aux2.containsKey("vocalcut.pack.a"))
        assertEquals("added", aux2["vocalcut.pack.b"]!!.jsonPrimitive.content)

        // Writing a stale snapshot of deleted book b1 is rejected with 409 deleted_book_rejected
        val staleDeletedBook = request(
            "PUT",
            "/api/user-data/lexicon/book",
            body = """{"id":"b1","updatedAt":2000,"entries":{"好":{"word":"好"}}}""".toByteArray(),
        )
        assertEquals(409, staleDeletedBook.status)
        assertEquals("deleted_book_rejected", errorCode(staleDeletedBook))

        // Corrupt primary manifest.json -> next valid write must NOT overwrite valid .bak with the corrupted bytes
        val manifestFile = File(userDataDir, "lexicon/manifest.json")
        val bakFile = File(userDataDir, "lexicon/manifest.json.bak")
        val bakBefore = bakFile.readText(Charsets.UTF_8)
        manifestFile.writeText("{{{broken-primary", Charsets.UTF_8)

        val put3 = request(
            "PUT",
            "/api/user-data/lexicon",
            body = """{"schema":"voxfigura/user-lexicon-backup","books":[{"id":"b2","name":"闽南","updatedAt":3000,"entryCount":1}]}""".toByteArray(),
        )
        assertEquals(200, put3.status)
        assertEquals(bakBefore, bakFile.readText(Charsets.UTF_8))
    }

    @Test
    fun `LocalEngineServer binds preferred port with BindException fallback and stable rebind`() {
        val blocker = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val occupiedPort = blocker.localPort
        val probe = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val preferredFreePort = probe.localPort
        probe.close()

        val assetsRoot = File(tempDir, "fake-assets")
        val srv1 = LocalEngineServer(
            LocalEngineServices(
                assetSource = FilesystemAssetSource(assetsRoot),
                cacheDir = tempDir,
                appVersionName = "1.1.8-test",
                userDataDir = userDataDir,
                preferredPorts = listOf(occupiedPort, preferredFreePort),
            ),
        )
        try {
            val started1 = srv1.ensureStarted()
            assertEquals(preferredFreePort, started1.port)
        } finally {
            srv1.stop()
            blocker.close()
        }

        // Immediate restart rebinds the exact same preferred port cleanly via reuseAddress = true
        val srv2 = LocalEngineServer(
            LocalEngineServices(
                assetSource = FilesystemAssetSource(assetsRoot),
                cacheDir = tempDir,
                appVersionName = "1.1.8-test",
                userDataDir = userDataDir,
                preferredPorts = listOf(preferredFreePort),
            ),
        )
        try {
            val started2 = srv2.ensureStarted()
            assertEquals(preferredFreePort, started2.port)
            assertNotNull(started2.sessionToken)
        } finally {
            srv2.stop()
        }
    }

    private data class HttpResult(val status: Int, val body: ByteArray, val allowHeader: String?) {
        fun text(): String = body.toString(Charsets.UTF_8)
    }

    private fun errorCode(res: HttpResult): String? =
        json.parseToJsonElement(res.text()).jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content

    private fun request(
        method: String,
        path: String,
        body: ByteArray? = null,
        contentType: String = "application/json",
        includeUserDataHeader: Boolean = true,
    ): HttpResult {
        val conn = URL("${info.baseUrl}$path").openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.setRequestProperty("Cookie", "${ServerSecurityGuard.SESSION_COOKIE_NAME}=${info.sessionToken}")
        conn.setRequestProperty("Origin", info.baseUrl)
        if (includeUserDataHeader) {
            conn.setRequestProperty(UserLexiconBackupStore.USER_DATA_CLIENT_HEADER, "1")
        }
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", contentType)
            conn.outputStream.use { it.write(body) }
        }
        val status = conn.responseCode
        val stream = if (status in 200..299) conn.inputStream else conn.errorStream
        val respBytes = stream?.use { it.readBytes() } ?: ByteArray(0)
        val allow = conn.getHeaderField("Allow")
        conn.disconnect()
        return HttpResult(status, respBytes, allow)
    }
}
