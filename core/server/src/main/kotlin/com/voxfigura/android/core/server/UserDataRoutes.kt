package com.voxfigura.android.core.server

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.route
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * Origin-independent persistent user lexicon backup endpoints matching upstream
 * `server/user-data-store.mjs` (`/api/user-data/lexicon` and `/api/user-data/lexicon/book`).
 */
internal fun Route.registerUserDataRoutes(
    store: UserLexiconBackupStore,
) {
    suspend fun respondUserDataJson(call: ApplicationCall, jsonStr: String, status: HttpStatusCode = HttpStatusCode.OK) {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respondText(jsonStr, ContentType.Application.Json, status)
    }

    suspend fun respondUserDataError(call: ApplicationCall, status: HttpStatusCode, code: String, hint: String) {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        if (status == HttpStatusCode.PayloadTooLarge) {
            call.response.header(HttpHeaders.Connection, "close")
        }
        ServerSecurityGuard.respondError(call, status, code, hint)
    }

    suspend fun enforceUserDataHeader(call: ApplicationCall): Boolean {
        val marker = call.request.header(UserLexiconBackupStore.USER_DATA_CLIENT_HEADER)?.trim()
        if (marker != "1") {
            respondUserDataError(
                call,
                HttpStatusCode.Forbidden,
                "forbidden_origin",
                "缺少本机工作台用户数据请求标记",
            )
            return false
        }
        return true
    }

    suspend fun enforceJsonPutContentType(call: ApplicationCall): Boolean {
        val ct = call.request.contentType()
        if (!ct.match(ContentType.Application.Json)) {
            respondUserDataError(
                call,
                HttpStatusCode.UnsupportedMediaType,
                "unsupported_media_type",
                "用户数据写入接口仅接受 application/json",
            )
            return false
        }
        return true
    }

    route("/api/user-data/lexicon") {
        handle {
            if (!enforceUserDataHeader(call)) return@handle
            when (call.request.httpMethod) {
                HttpMethod.Get -> {
                    try {
                        val manifest = withContext(Dispatchers.IO) { store.readBackupManifest() }
                        val payload = buildJsonObject {
                            put("ok", JsonPrimitive(true))
                            put("manifest", manifest ?: JsonNull)
                        }.toString()
                        respondUserDataJson(call, payload)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (err: UserDataStoreException) {
                        respondUserDataError(call, err.status, err.code, err.hint)
                    } catch (_: Exception) {
                        respondUserDataError(call, HttpStatusCode.InternalServerError, "storage_failed", "词典备份读写失败")
                    }
                }
                HttpMethod.Put -> {
                    if (!enforceJsonPutContentType(call)) return@handle
                    val body = ServerSecurityGuard.readLimitedBodyBytes(call, UserLexiconBackupStore.MAX_MANIFEST_BYTES)
                        ?: return@handle
                    try {
                        val merged = withContext(Dispatchers.IO) { store.writeBackupManifest(body) }
                        val payload = buildJsonObject {
                            put("ok", JsonPrimitive(true))
                            put("manifest", merged)
                        }.toString()
                        respondUserDataJson(call, payload)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (err: UserDataStoreException) {
                        respondUserDataError(call, err.status, err.code, err.hint)
                    } catch (_: Exception) {
                        respondUserDataError(call, HttpStatusCode.InternalServerError, "storage_failed", "词典备份读写失败")
                    }
                }
                else -> {
                    call.response.header(HttpHeaders.Allow, "GET, PUT")
                    respondUserDataError(call, HttpStatusCode.MethodNotAllowed, "method_not_allowed", "该接口仅支持 GET 与 PUT")
                }
            }
        }
    }

    route("/api/user-data/lexicon/book") {
        handle {
            if (!enforceUserDataHeader(call)) return@handle
            when (call.request.httpMethod) {
                HttpMethod.Get -> {
                    val id = call.request.queryParameters["id"].orEmpty()
                    if (!store.isValidBackupBookId(id)) {
                        respondUserDataError(call, HttpStatusCode.BadRequest, "validation_error", "词典 id 无效")
                        return@handle
                    }
                    try {
                        val found = withContext(Dispatchers.IO) { store.readBackupBook(id) }
                        if (found == null) {
                            respondUserDataError(call, HttpStatusCode.NotFound, "not_found", "备份中没有该词典")
                            return@handle
                        }
                        respondUserDataJson(call, """{"ok":true,"book":${found.rawText}}""")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (err: UserDataStoreException) {
                        respondUserDataError(call, err.status, err.code, err.hint)
                    } catch (_: Exception) {
                        respondUserDataError(call, HttpStatusCode.InternalServerError, "storage_failed", "词典备份读写失败")
                    }
                }
                HttpMethod.Put -> {
                    if (!enforceJsonPutContentType(call)) return@handle
                    val body = ServerSecurityGuard.readLimitedBodyBytes(call, UserLexiconBackupStore.MAX_BOOK_BYTES)
                        ?: return@handle
                    try {
                        val saved = withContext(Dispatchers.IO) { store.writeBackupBook(body) }
                        val payload = buildJsonObject {
                            put("ok", JsonPrimitive(true))
                            put("id", JsonPrimitive(saved.id))
                            put("updatedAt", JsonPrimitive(saved.updatedAt))
                            put("entryCount", JsonPrimitive(saved.entryCount))
                        }.toString()
                        respondUserDataJson(call, payload)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (err: UserDataStoreException) {
                        respondUserDataError(call, err.status, err.code, err.hint)
                    } catch (_: Exception) {
                        respondUserDataError(call, HttpStatusCode.InternalServerError, "storage_failed", "词典备份读写失败")
                    }
                }
                else -> {
                    call.response.header(HttpHeaders.Allow, "GET, PUT")
                    respondUserDataError(call, HttpStatusCode.MethodNotAllowed, "method_not_allowed", "该接口仅支持 GET 与 PUT")
                }
            }
        }
    }
}
