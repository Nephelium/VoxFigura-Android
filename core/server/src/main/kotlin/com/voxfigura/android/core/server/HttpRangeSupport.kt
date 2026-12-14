package com.voxfigura.android.core.server

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed interface ParsedRange {
    data class Valid(val start: Long, val endInclusive: Long) : ParsedRange {
        val length: Long get() = endInclusive - start + 1L
    }
    data object Unsatisfiable : ParsedRange
    data object NoneOrInvalid : ParsedRange
}

/**
 * Pure-JVM HTTP `Range: bytes=...` parser and Ktor responder supporting `206`, `416`, and `HEAD`.
 */
object HttpRangeSupport {

    fun parseByteRange(rangeHeader: String?, totalLength: Long): ParsedRange {
        if (rangeHeader.isNullOrBlank() || totalLength <= 0L) return ParsedRange.NoneOrInvalid
        val raw = rangeHeader.trim()
        if (!raw.startsWith("bytes=", ignoreCase = true)) return ParsedRange.NoneOrInvalid
        val spec = raw.substring(6).trim().substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return ParsedRange.NoneOrInvalid
        val left = spec.substring(0, dash).trim()
        val right = spec.substring(dash + 1).trim()

        return if (left.isEmpty()) {
            // Suffix range: bytes=-N
            if (right.isEmpty() || !right.all { it.isDigit() }) return ParsedRange.NoneOrInvalid
            val suffix = right.toLongOrNull() ?: return ParsedRange.NoneOrInvalid
            if (suffix <= 0L) return ParsedRange.Unsatisfiable
            val start = (totalLength - suffix).coerceAtLeast(0L)
            ParsedRange.Valid(start, totalLength - 1L)
        } else {
            if (!left.all { it.isDigit() }) return ParsedRange.NoneOrInvalid
            val start = left.toLongOrNull() ?: return ParsedRange.NoneOrInvalid
            if (start < 0L || start >= totalLength) return ParsedRange.Unsatisfiable
            val end = if (right.isEmpty()) {
                totalLength - 1L
            } else {
                if (!right.all { it.isDigit() }) return ParsedRange.NoneOrInvalid
                val parsedEnd = right.toLongOrNull() ?: return ParsedRange.NoneOrInvalid
                parsedEnd.coerceAtMost(totalLength - 1L)
            }
            if (end < start) return ParsedRange.Unsatisfiable
            ParsedRange.Valid(start, end)
        }
    }

    suspend fun respondSlice(
        call: ApplicationCall,
        slice: OpenedAssetSlice,
        contentType: ContentType,
        cacheControl: String = "no-cache",
    ) {
        slice.use { opened ->
            val total = opened.totalBytes
            call.response.header(HttpHeaders.AcceptRanges, "bytes")
            call.response.header("X-Content-Type-Options", "nosniff")
            call.response.header(HttpHeaders.CacheControl, cacheControl)
            val isHead = call.request.httpMethod == HttpMethod.Head

            when (val range = parseByteRange(call.request.header(HttpHeaders.Range), total)) {
                ParsedRange.Unsatisfiable -> {
                    call.response.header(HttpHeaders.ContentRange, "bytes */$total")
                    if (isHead) {
                        call.respond(headNoContent(HttpStatusCode.RequestedRangeNotSatisfiable, contentType, 0L))
                    } else {
                        call.respondBytes(ByteArray(0), contentType, HttpStatusCode.RequestedRangeNotSatisfiable)
                    }
                }
                is ParsedRange.Valid -> {
                    call.response.header(HttpHeaders.ContentRange, "bytes ${range.start}-${range.endInclusive}/$total")
                    if (isHead) {
                        call.respond(headNoContent(HttpStatusCode.PartialContent, contentType, range.length))
                    } else {
                        val payload = withContext(Dispatchers.IO) {
                            opened.readSlice(range.start, range.length.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                        }
                        call.respondBytes(payload, contentType, HttpStatusCode.PartialContent)
                    }
                }
                ParsedRange.NoneOrInvalid -> {
                    if (isHead) {
                        call.respond(headNoContent(HttpStatusCode.OK, contentType, total))
                    } else {
                        val payload = withContext(Dispatchers.IO) { opened.readAll() }
                        call.respondBytes(payload, contentType, HttpStatusCode.OK)
                    }
                }
            }
        }
    }

    internal fun headNoContent(
        status: HttpStatusCode,
        contentType: ContentType,
        contentLength: Long,
    ): OutgoingContent.NoContent = object : OutgoingContent.NoContent() {
        override val status: HttpStatusCode = status
        override val contentType: ContentType = contentType
        override val contentLength: Long = contentLength
    }

    suspend fun respondByteArray(
        call: ApplicationCall,
        bytes: ByteArray,
        contentType: ContentType,
        cacheControl: String = "no-cache",
    ) {
        respondSlice(
            call = call,
            slice = object : OpenedAssetSlice {
                override val totalBytes: Long = bytes.size.toLong()
                override fun readSlice(offset: Long, length: Int): ByteArray {
                    val s = offset.toInt().coerceIn(0, bytes.size)
                    val e = (s + length).coerceIn(s, bytes.size)
                    return bytes.copyOfRange(s, e)
                }
                override fun readAll(): ByteArray = bytes
            },
            contentType = contentType,
            cacheControl = cacheControl,
        )
    }
}
