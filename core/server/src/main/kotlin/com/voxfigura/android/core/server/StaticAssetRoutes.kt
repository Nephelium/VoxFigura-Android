package com.voxfigura.android.core.server

import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.route

private val RANGE_MIME_EXTS = setOf("mp3", "wav", "ogg", "mp4", "webm")

private val ASSET_MIME_TYPES: Map<String, ContentType> = mapOf(
    "html" to ContentType.Text.Html.withParameter("charset", "utf-8"),
    "js" to ContentType("application", "javascript").withParameter("charset", "utf-8"),
    "mjs" to ContentType("application", "javascript").withParameter("charset", "utf-8"),
    "css" to ContentType.Text.CSS.withParameter("charset", "utf-8"),
    "json" to ContentType.Application.Json.withParameter("charset", "utf-8"),
    "vcproj" to ContentType.Application.Json.withParameter("charset", "utf-8"),
    "svg" to ContentType.Image.SVG,
    "png" to ContentType.Image.PNG,
    "webp" to ContentType("image", "webp"),
    "jpg" to ContentType.Image.JPEG,
    "jpeg" to ContentType.Image.JPEG,
    "woff2" to ContentType("font", "woff2"),
    "ttf" to ContentType("font", "ttf"),
    "obj" to ContentType.Text.Plain.withParameter("charset", "utf-8"),
    "dict" to ContentType.Text.Plain.withParameter("charset", "utf-8"),
    "txt" to ContentType.Text.Plain.withParameter("charset", "utf-8"),
    "mp3" to ContentType("audio", "mpeg"),
    "wav" to ContentType("audio", "wav"),
    "ogg" to ContentType("audio", "ogg"),
    "mp4" to ContentType("video", "mp4"),
    "webm" to ContentType("video", "webm"),
    "mid" to ContentType("audio", "midi"),
    "gz" to ContentType.Application.OctetStream,
    "vfgz" to ContentType.Application.OctetStream,
)

internal fun mimeForPath(relPath: String): ContentType {
    val ext = relPath.substringAfterLast('.', "").lowercase()
    return ASSET_MIME_TYPES[ext] ?: ContentType.Application.OctetStream
}

internal fun injectAndroidOverlayIntoHtml(rawHtml: String): String {
    val headInject = """
        <script src="/__android/android-mobile-boot.js"></script>
        <link rel="stylesheet" href="/__android/android-mobile.css">
    """.trimIndent()
    val bodyInject = """<script defer src="/__android/android-mobile.js"></script>"""

    var out = rawHtml
    out = if (out.contains("</head>", ignoreCase = true)) {
        out.replaceFirst(Regex("</head>", RegexOption.IGNORE_CASE), "$headInject\n</head>")
    } else {
        "$headInject\n$out"
    }
    out = if (out.contains("</body>", ignoreCase = true)) {
        out.replaceFirst(Regex("</body>", RegexOption.IGNORE_CASE), "$bodyInject\n</body>")
    } else {
        "$out\n$bodyInject"
    }
    return out
}

internal fun Route.registerStaticAssetRoutes(
    assetSource: AssetSource,
    sessionToken: String,
    bootNonce: String,
) {
    suspend fun serveIndexHtml(call: ApplicationCall) {
        val rawBytes = assetSource.readBytes("web/index.html")
        if (rawBytes == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.NotFound, "not_found", "缺少前端入口 index.html")
            return
        }
        val html = injectAndroidOverlayIntoHtml(rawBytes.toString(Charsets.UTF_8))
        val ct = ContentType.Text.Html.withParameter("charset", "utf-8")
        call.response.header("X-Content-Type-Options", "nosniff")
        call.response.header(HttpHeaders.CacheControl, "no-store")
        if (call.request.httpMethod == HttpMethod.Head) {
            val byteLen = html.toByteArray(Charsets.UTF_8).size.toLong()
            call.respond(HttpRangeSupport.headNoContent(HttpStatusCode.OK, ct, byteLen))
        } else {
            call.respondText(html, ct, HttpStatusCode.OK)
        }
    }

    suspend fun handleStatic(call: ApplicationCall) {
        val reqPath = call.request.path()
        if (reqPath.startsWith("/api/")) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.NotFound, "not_found", "未知引擎接口: $reqPath")
            return
        }

        if ((reqPath == "/" || reqPath == "/index.html")) {
            val suppliedNonce = call.request.queryParameters["boot"]
            if (!suppliedNonce.isNullOrEmpty() && ServerSecurityGuard.constantTimeEquals(suppliedNonce, bootNonce)) {
                call.response.cookies.append(
                    Cookie(
                        name = ServerSecurityGuard.SESSION_COOKIE_NAME,
                        value = sessionToken,
                        path = "/",
                        httpOnly = true,
                        extensions = mapOf("SameSite" to "Strict"),
                    ),
                )
                call.respondRedirect("/", permanent = false)
                return
            }
            serveIndexHtml(call)
            return
        }

        val clean = ServerSecurityGuard.sanitizeRelativePath(reqPath)
        if (clean == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.Forbidden, "forbidden_path", "非法静态资源路径")
            return
        }

        // Android-owned responsive overlay assets (empty placeholder until Wave A3 populates android-overlay/)
        if (clean.startsWith("__android/")) {
            val name = clean.removePrefix("__android/")
            if (name !in setOf("android-mobile-boot.js", "android-mobile.css", "android-mobile.js")) {
                ServerSecurityGuard.respondError(call, HttpStatusCode.NotFound, "not_found", "未知 Android 注入资源: $clean")
                return
            }
            val bytes = assetSource.readBytes("android-overlay/$name") ?: ByteArray(0)
            val ct = mimeForPath(name)
            HttpRangeSupport.respondByteArray(call, bytes, ct, cacheControl = "no-cache")
            return
        }

        // Virtual mappings for curated deduplicated assets outside web/
        if (clean.startsWith("vocal-tract/assets/")) {
            val rest = clean.removePrefix("vocal-tract/assets/")
            val webCandidate = "web/vocal-tract/assets/$rest"
            val slice = assetSource.openSlice(webCandidate)
            if (slice != null) {
                HttpRangeSupport.respondSlice(call, slice, mimeForPath(rest), "no-cache")
                return
            }
            val dictBase = "dicts/$rest"
            if (rest.endsWith(".gz")) {
                val vfgzRel = dictBase.removeSuffix(".gz") + ".vfgz"
                val raw = assetSource.readBytes(vfgzRel)
                if (raw != null) {
                    // Preserve raw 0x1f 0x8b gzip payload (without Content-Encoding: gzip) for JS DecompressionStream
                    HttpRangeSupport.respondByteArray(call, raw, ContentType.Application.OctetStream, "no-cache")
                    return
                }
            } else {
                val rawText = assetSource.readTextGunzipped("$dictBase.vfgz")
                    ?: assetSource.readTextGunzipped(dictBase)
                if (rawText != null) {
                    HttpRangeSupport.respondByteArray(
                        call,
                        rawText.toByteArray(Charsets.UTF_8),
                        mimeForPath(rest),
                        "no-cache",
                    )
                    return
                }
            }
            if (rest == "head.json") {
                val headBytes = assetSource.readBytes("anatomy/head.json")
                if (headBytes != null) {
                    HttpRangeSupport.respondByteArray(call, headBytes, mimeForPath("head.json"), "no-cache")
                    return
                }
            }
        }

        if (clean == "data/ipa-plus-catalog.json" && !assetSource.exists("web/data/ipa-plus-catalog.json")) {
            val text = assetSource.readTextGunzipped("catalog/ipa-plus-catalog.json.vfgz")
            if (text != null) {
                HttpRangeSupport.respondByteArray(call, text.toByteArray(Charsets.UTF_8), ContentType.Application.Json, "no-cache")
                return
            }
        }

        val strippedVocalTract = if (clean.startsWith("vocal-tract/")) clean.removePrefix("vocal-tract/") else clean

        if ((strippedVocalTract == "prewarm/meta_JD2.json" || strippedVocalTract == "prewarm/meta_W02.json") && !assetSource.exists("web/$strippedVocalTract")) {
            val mapped = "anatomy/" + strippedVocalTract.removePrefix("prewarm/")
            val bytes = assetSource.readBytes(mapped)
            if (bytes != null) {
                HttpRangeSupport.respondByteArray(call, bytes, ContentType.Application.Json, "no-cache")
                return
            }
        }

        val relCandidate = if (assetSource.exists("web/$clean")) clean else strippedVocalTract
        val webPath = "web/$relCandidate"
        val slice = assetSource.openSlice(webPath)
        if (slice != null) {
            val ext = relCandidate.substringAfterLast('.', "").lowercase()
            val cacheControl = if (relCandidate.startsWith("assets/") && ext !in RANGE_MIME_EXTS) {
                "public, max-age=31536000, immutable"
            } else {
                "no-cache"
            }
            HttpRangeSupport.respondSlice(call, slice, mimeForPath(relCandidate), cacheControl)
            return
        }

        // SPA history fallback for clean extensionless routes
        val lastSeg = clean.substringAfterLast('/')
        if (!lastSeg.contains('.')) {
            serveIndexHtml(call)
            return
        }

        ServerSecurityGuard.respondError(call, HttpStatusCode.NotFound, "not_found", "静态资源不存在: /$clean")
    }

    route("/api/{...}") {
        handle {
            ServerSecurityGuard.respondError(call, HttpStatusCode.NotFound, "not_found", "未知引擎接口: ${call.request.path()}")
        }
    }
    get("/") { handleStatic(call) }
    head("/") { handleStatic(call) }
    get("/{...}") { handleStatic(call) }
    head("/{...}") { handleStatic(call) }
}
