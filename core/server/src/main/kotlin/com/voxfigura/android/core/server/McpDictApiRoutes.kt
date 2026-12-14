package com.voxfigura.android.core.server

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.io.FileNotFoundException

/**
 * Registers zero-bundled local read-only osfans/MCPDict routes under `/api/lexicons/mcpdict/...`.
 */
internal fun Route.registerMcpDictApiRoutes(
    services: LocalEngineServices,
    heavyDispatcher: CoroutineDispatcher,
) {
    val jsonParser = Json { ignoreUnknownKeys = true }

    suspend fun respondHintJson(call: ApplicationCall, status: HttpStatusCode, obj: JsonObject) {
        call.response.header("Cache-Control", "no-store")
        call.respondText(obj.toString(), ContentType.Application.Json, status)
    }

    fun requireBridge(): McpDictBridge =
        services.mcpDictBridge ?: error("本地汉字音典桥接服务尚未初始化")

    get("/api/lexicons/mcpdict/status") {
        val bridge = runCatching { requireBridge() }.getOrElse {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "unavailable", it.message ?: "服务不可用")
            return@get
        }
        val status = withContext(Dispatchers.IO) { bridge.statusJson() }
        respondHintJson(call, HttpStatusCode.OK, status)
    }

    get("/api/lexicons/mcpdict/scan-downloads") {
        val filename = call.request.queryParameters["filename"].orEmpty()
        try {
            val bridge = requireBridge()
            val payload = withContext(heavyDispatcher) { bridge.scanDownloads(filenameHint = filename) }
            respondHintJson(call, HttpStatusCode.OK, payload)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            respondHintJson(
                call,
                HttpStatusCode.InternalServerError,
                buildJsonObject {
                    put("ok", JsonPrimitive(false))
                    put("hint", JsonPrimitive("扫描本机下载目录失败：${t.message ?: "未知错误"}"))
                },
            )
        }
    }

    post("/api/lexicons/mcpdict/pick-file") {
        ServerSecurityGuard.readLimitedBodyBytes(call, 16L * 1024L) ?: return@post
        val picker = services.mcpDictFilePicker
        if (picker == null) {
            respondHintJson(
                call,
                HttpStatusCode.OK,
                buildJsonObject {
                    put("ok", JsonPrimitive(false))
                    put("unsupported", JsonPrimitive(true))
                    put("hint", JsonPrimitive("当前环境不支持系统文件选择器，请在浏览器中点击或手动输入路径"))
                },
            )
            return@post
        }
        when (val result = picker.pickFile()) {
            is McpPickResult.Picked -> respondHintJson(
                call,
                HttpStatusCode.OK,
                buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("cancelled", JsonPrimitive(false))
                    put("path", JsonPrimitive(result.path))
                },
            )
            is McpPickResult.Cancelled -> respondHintJson(
                call,
                HttpStatusCode.OK,
                buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("cancelled", JsonPrimitive(true))
                },
            )
            is McpPickResult.Unsupported -> respondHintJson(
                call,
                HttpStatusCode.OK,
                buildJsonObject {
                    put("ok", JsonPrimitive(false))
                    put("unsupported", JsonPrimitive(true))
                    put("hint", JsonPrimitive(result.hint))
                },
            )
            is McpPickResult.Conflict -> respondHintJson(
                call,
                HttpStatusCode.Conflict,
                buildJsonObject {
                    put("ok", JsonPrimitive(false))
                    put("hint", JsonPrimitive(result.hint))
                },
            )
        }
    }

    post("/api/lexicons/mcpdict/mount") {
        val rawBytes = ServerSecurityGuard.readLimitedBodyBytes(call, 64L * 1024L) ?: return@post
        val bodyObj = runCatching { jsonParser.parseToJsonElement(rawBytes.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        val rawPath = bodyObj?.get("path").stringOrNull().orEmpty()
        try {
            val bridge = requireBridge()
            val (code, payload) = withContext(heavyDispatcher) {
                bridge.preloadCharVariants()
                bridge.mount(rawPath)
            }
            val httpStatus = HttpStatusCode.fromValue(code)
            respondHintJson(call, httpStatus, payload)
        } catch (e: FileNotFoundException) {
            respondHintJson(
                call,
                HttpStatusCode.NotFound,
                buildJsonObject {
                    put("ok", JsonPrimitive(false))
                    put("hint", JsonPrimitive(e.message ?: "找不到目标文件"))
                },
            )
        } catch (e: IllegalArgumentException) {
            respondHintJson(
                call,
                HttpStatusCode.BadRequest,
                buildJsonObject {
                    put("ok", JsonPrimitive(false))
                    put("hint", JsonPrimitive(e.message ?: "无效文件路径"))
                },
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            respondHintJson(
                call,
                HttpStatusCode.InternalServerError,
                buildJsonObject {
                    put("ok", JsonPrimitive(false))
                    put("hint", JsonPrimitive("挂载汉字音典失败：${t.message ?: "未知错误"}"))
                },
            )
        }
    }

    post("/api/lexicons/mcpdict/unmount") {
        val rawBytes = ServerSecurityGuard.readLimitedBodyBytes(call, 16L * 1024L) ?: return@post
        val bodyObj = runCatching { jsonParser.parseToJsonElement(rawBytes.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        val deleteCache = bodyObj?.get("deleteCache").booleanOrNull() ?: false
        val bridge = runCatching { requireBridge() }.getOrElse {
            respondHintJson(
                call,
                HttpStatusCode.InternalServerError,
                buildJsonObject {
                    put("ok", JsonPrimitive(false))
                    put("hint", JsonPrimitive(it.message ?: "卸载失败"))
                },
            )
            return@post
        }
        val payload = withContext(heavyDispatcher) { bridge.unmount(deleteCache) }
        respondHintJson(call, HttpStatusCode.OK, payload)
    }

    fun parseLangKeysParam(raw: String?): List<String>? =
        raw?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }

    get("/api/lexicons/mcpdict/catalog") {
        val qp = call.request.queryParameters
        try {
            val bridge = requireBridge()
            val payload = withContext(heavyDispatcher) {
                bridge.preloadCharVariants()
                bridge.getCatalog(
                    groupBy = qp["group_by"]?.ifEmpty { "province" } ?: "province",
                    region = qp["region"].orEmpty(),
                    partition = qp["partition"].orEmpty(),
                    query = qp["query"].orEmpty(),
                    ipaOnly = qp["ipa_only"] != "0",
                    historyOnly = qp["history_only"] == "1",
                    hideBuiltinDups = qp["hide_builtin_dups"] == "1",
                    langKeys = parseLangKeysParam(qp["lang_keys"]),
                    limit = qp["limit"]?.toIntOrNull() ?: 120,
                    offset = qp["offset"]?.toIntOrNull() ?: 0,
                )
            }
            respondHintJson(call, HttpStatusCode.OK, payload)
        } catch (e: IllegalArgumentException) {
            respondHintJson(
                call,
                HttpStatusCode.BadRequest,
                buildJsonObject {
                    put("ok", JsonPrimitive(false))
                    put("hint", JsonPrimitive(e.message ?: "无效筛选参数"))
                },
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            respondHintJson(
                call,
                HttpStatusCode.InternalServerError,
                buildJsonObject {
                    put("ok", JsonPrimitive(false))
                    put("hint", JsonPrimitive("读取汉字音典目录失败：${t.message ?: "未知错误"}"))
                },
            )
        }
    }

    get("/api/lexicons/mcpdict/lookup") {
        val qp = call.request.queryParameters
        try {
            val bridge = requireBridge()
            val payload = withContext(heavyDispatcher) {
                bridge.lookupChar(
                    rawChar = qp["char"].orEmpty(),
                    region = qp["region"].orEmpty(),
                    partition = qp["partition"].orEmpty(),
                    query = qp["query"].orEmpty(),
                    ipaOnly = qp["ipa_only"] != "0",
                    historyOnly = qp["history_only"] == "1",
                    hideBuiltinDups = qp["hide_builtin_dups"] == "1",
                    langKeys = parseLangKeysParam(qp["lang_keys"]),
                    limit = qp["limit"]?.toIntOrNull() ?: 100,
                    offset = qp["offset"]?.toIntOrNull() ?: 0,
                )
            }
            respondHintJson(call, HttpStatusCode.OK, payload)
        } catch (e: FileNotFoundException) {
            respondHintJson(
                call,
                HttpStatusCode.Conflict,
                buildJsonObject {
                    put("ok", JsonPrimitive(false))
                    put("hint", JsonPrimitive(e.message ?: "尚未挂载本地汉字音典数据库"))
                },
            )
        } catch (e: IllegalArgumentException) {
            respondHintJson(
                call,
                HttpStatusCode.BadRequest,
                buildJsonObject {
                    put("ok", JsonPrimitive(false))
                    put("hint", JsonPrimitive(e.message ?: "无效查字参数"))
                },
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            respondHintJson(
                call,
                HttpStatusCode.InternalServerError,
                buildJsonObject {
                    put("ok", JsonPrimitive(false))
                    put("hint", JsonPrimitive("查询汉字音典失败：${t.message ?: "未知错误"}"))
                },
            )
        }
    }

    post("/api/lexicons/mcpdict/export-dialect") {
        val rawBytes = ServerSecurityGuard.readLimitedBodyBytes(call, 16L * 1024L) ?: return@post
        val bodyObj = runCatching { jsonParser.parseToJsonElement(rawBytes.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        val langKey = bodyObj?.get("langKey").stringOrNull().orEmpty()
        try {
            val bridge = requireBridge()
            val payload = withContext(heavyDispatcher) { bridge.exportDialect(langKey) }
            respondHintJson(call, HttpStatusCode.OK, payload)
        } catch (e: FileNotFoundException) {
            respondHintJson(
                call,
                HttpStatusCode.Conflict,
                buildJsonObject {
                    put("ok", JsonPrimitive(false))
                    put("hint", JsonPrimitive(e.message ?: "尚未挂载本地汉字音典数据库"))
                },
            )
        } catch (e: IllegalArgumentException) {
            respondHintJson(
                call,
                HttpStatusCode.BadRequest,
                buildJsonObject {
                    put("ok", JsonPrimitive(false))
                    put("hint", JsonPrimitive(e.message ?: "无效方言标识"))
                },
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            respondHintJson(
                call,
                HttpStatusCode.InternalServerError,
                buildJsonObject {
                    put("ok", JsonPrimitive(false))
                    put("hint", JsonPrimitive("导出汉字音典方言失败：${t.message ?: "未知错误"}"))
                },
            )
        }
    }
}
