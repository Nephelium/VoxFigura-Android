package com.voxfigura.android.core.server

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.utils.io.readAvailable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest

class PayloadTooLargeException(val limitBytes: Long) : RuntimeException("Payload exceeded $limitBytes bytes")

class EngineBusyException(message: String) : RuntimeException(message)

/**
 * Pure-JVM request guard and uniform error envelope helpers enforcing strict loopback-origin,
 * per-launch session cookie, content-type, body-size, and path-traversal invariants.
 */
object ServerSecurityGuard {
    const val SESSION_COOKIE_NAME = "vf_session"
    const val DEFAULT_MAX_BODY_BYTES = 64L * 1024L * 1024L
    const val MAX_MOUNT_BINARY_BYTES = 256L * 1024L * 1024L
    const val MAX_EXPORT_BINARY_BYTES = 512L * 1024L * 1024L

    fun sanitizeRelativePath(rawPath: String): String? {
        val preserved = rawPath.replace("+", "%2B")
        val decoded = runCatching { URLDecoder.decode(preserved, Charsets.UTF_8.name()) }.getOrNull() ?: return null
        val norm = decoded.replace('\\', '/').trimStart('/')
        if (decoded.contains('\\') || norm.contains(':')) return null
        val segments = norm.split('/')
        for (seg in segments) {
            if (seg == ".." || seg == "." || (seg.startsWith(".") && seg.isNotEmpty())) {
                return null
            }
        }
        return norm
    }

    fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    fun hasSessionCookie(cookieHeader: String?, expectedToken: String): Boolean {
        if (cookieHeader.isNullOrBlank()) return false
        for (part in cookieHeader.split(';')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val name = part.substring(0, eq).trim()
            val value = part.substring(eq + 1).trim()
            if (name == SESSION_COOKIE_NAME && constantTimeEquals(value, expectedToken)) {
                return true
            }
        }
        return false
    }

    /**
     * Validate request headers against local-origin & session cookie policies.
     * Returns null when allowed, or Pair(HttpStatusCode, errorCode) on rejection.
     */
    fun validateHeaders(
        port: Int,
        expectedToken: String,
        method: HttpMethod,
        path: String,
        hostHeader: String?,
        secFetchSite: String?,
        originHeader: String?,
        refererHeader: String?,
        cookieHeader: String?,
        bootNonceQuery: String?,
        expectedBootNonce: String,
    ): Pair<HttpStatusCode, String>? {
        val expectedHost = "127.0.0.1:$port"
        if (!hostHeader.equals(expectedHost, ignoreCase = true)) {
            return HttpStatusCode.Forbidden to "forbidden_host"
        }
        if (secFetchSite.equals("cross-site", ignoreCase = true)) {
            return HttpStatusCode.Forbidden to "forbidden_cross_site"
        }
        val expectedOrigin = "http://$expectedHost"
        if (!originHeader.isNullOrBlank() && !originHeader.equals(expectedOrigin, ignoreCase = true)) {
            return HttpStatusCode.Forbidden to "forbidden_origin"
        }
        val isStateChanging = method == HttpMethod.Post || method == HttpMethod.Put || method == HttpMethod.Delete
        if (isStateChanging && originHeader.isNullOrBlank() && !refererHeader.isNullOrBlank()) {
            val refOrigin = runCatching {
                val uri = URI(refererHeader)
                "${uri.scheme}://${uri.authority}"
            }.getOrNull()
            if (refOrigin == null || !refOrigin.equals(expectedOrigin, ignoreCase = true)) {
                return HttpStatusCode.Forbidden to "forbidden_referer"
            }
        }

        val isBootstrapRoot = (path == "/" || path == "/index.html") &&
            method == HttpMethod.Get &&
            !bootNonceQuery.isNullOrEmpty() &&
            constantTimeEquals(bootNonceQuery, expectedBootNonce)

        if (!isBootstrapRoot && !hasSessionCookie(cookieHeader, expectedToken)) {
            return HttpStatusCode.Forbidden to "forbidden_session"
        }
        return null
    }

    suspend fun enforceRequestGuard(
        call: ApplicationCall,
        port: Int,
        expectedToken: String,
        expectedBootNonce: String,
    ): Boolean {
        val path = call.request.path()
        val rejection = validateHeaders(
            port = port,
            expectedToken = expectedToken,
            method = call.request.httpMethod,
            path = path,
            hostHeader = call.request.header(HttpHeaders.Host),
            secFetchSite = call.request.header("Sec-Fetch-Site"),
            originHeader = call.request.header(HttpHeaders.Origin),
            refererHeader = call.request.header(HttpHeaders.Referrer),
            cookieHeader = call.request.header(HttpHeaders.Cookie),
            bootNonceQuery = call.request.queryParameters["boot"],
            expectedBootNonce = expectedBootNonce,
        )
        if (rejection != null) {
            respondError(
                call = call,
                status = rejection.first,
                code = rejection.second,
                hint = "本地引擎访问被安全策略拒绝 (${rejection.second})",
            )
            return false
        }

        val method = call.request.httpMethod
        if (method == HttpMethod.Post || method == HttpMethod.Put || method == HttpMethod.Delete) {
            val ct = call.request.contentType()
            val ctStr = "${ct.contentType}/${ct.contentSubtype}".lowercase()
            if (ctStr in setOf("text/plain", "application/x-www-form-urlencoded", "multipart/form-data")) {
                respondError(
                    call = call,
                    status = HttpStatusCode.UnsupportedMediaType,
                    code = "unsupported_media_type",
                    hint = "不支持的请求内容类型 ($ctStr)",
                )
                return false
            }
        }
        return true
    }

    suspend fun readLimitedBodyBytes(call: ApplicationCall, maxBytes: Long = DEFAULT_MAX_BODY_BYTES): ByteArray? {
        val declared = call.request.header(HttpHeaders.ContentLength)?.toLongOrNull()
        if (declared != null && declared > maxBytes) {
            call.response.header(HttpHeaders.Connection, "close")
            respondError(call, HttpStatusCode.PayloadTooLarge, "payload_too_large", "请求体超过大小限制 ($maxBytes bytes)")
            return null
        }
        val channel = call.receiveChannel()
        val out = ByteArrayOutputStream(minOf(maxBytes, 65536L).toInt())
        val buf = ByteArray(16384)
        var total = 0L
        while (!channel.isClosedForRead) {
            val read = channel.readAvailable(buf, 0, buf.size)
            if (read <= 0) break
            total += read
            if (total > maxBytes) {
                call.response.header(HttpHeaders.Connection, "close")
                respondError(call, HttpStatusCode.PayloadTooLarge, "payload_too_large", "请求体超过大小限制 ($maxBytes bytes)")
                return null
            }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    suspend fun streamLimitedBodyTo(
        call: ApplicationCall,
        dest: OutputStream,
        maxBytes: Long,
    ): Long? {
        val declared = call.request.header(HttpHeaders.ContentLength)?.toLongOrNull()
        if (declared != null && declared > maxBytes) {
            call.response.header(HttpHeaders.Connection, "close")
            respondError(call, HttpStatusCode.PayloadTooLarge, "payload_too_large", "上传二进制超过限制 ($maxBytes bytes)")
            return null
        }
        val channel = call.receiveChannel()
        val buf = ByteArray(32768)
        var total = 0L
        while (!channel.isClosedForRead) {
            val read = channel.readAvailable(buf, 0, buf.size)
            if (read <= 0) break
            total += read
            if (total > maxBytes) {
                call.response.header(HttpHeaders.Connection, "close")
                respondError(call, HttpStatusCode.PayloadTooLarge, "payload_too_large", "上传二进制超过限制 ($maxBytes bytes)")
                return null
            }
            dest.write(buf, 0, read)
        }
        return total
    }

    suspend fun respondError(
        call: ApplicationCall,
        status: HttpStatusCode,
        code: String,
        hint: String,
        field: String? = null,
        value: Double? = null,
        model: String? = null,
    ) {
        val jsonStr = buildJsonObject {
            put("ok", JsonPrimitive(false))
            put("hint", JsonPrimitive(hint))
            put(
                "error",
                buildJsonObject {
                    put("code", JsonPrimitive(code))
                    put("field", field?.let { JsonPrimitive(it) } ?: JsonNull)
                    if (value != null) put("value", JsonPrimitive(value))
                    if (model != null) put("model", JsonPrimitive(model))
                    put("hint", JsonPrimitive(hint))
                },
            )
        }.toString()
        call.respondText(jsonStr, ContentType.Application.Json, status)
    }

    suspend fun respondJsonString(call: ApplicationCall, jsonStr: String, status: HttpStatusCode = HttpStatusCode.OK) {
        call.respondText(jsonStr, ContentType.Application.Json, status)
    }
}
