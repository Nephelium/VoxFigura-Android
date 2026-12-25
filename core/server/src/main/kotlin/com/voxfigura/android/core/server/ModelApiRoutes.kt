package com.voxfigura.android.core.server

import com.voxfigura.android.core.domain.M33Contract
import com.voxfigura.android.core.domain.SynthesisSyllableInput
import com.voxfigura.android.core.engine.ProsodyPredictionResult
import com.voxfigura.android.core.engine.AudioFrontend16kImpl
import com.voxfigura.android.core.engine.CanonicalM33PoseBank
import com.voxfigura.android.core.engine.CoreSynthesisPipeline
import com.voxfigura.android.core.engine.CustomMorphPresetRecord
import com.voxfigura.android.core.engine.DpdfNetDenoiser
import com.voxfigura.android.core.engine.EngineSessionManager
import com.voxfigura.android.core.engine.FrameEditError
import com.voxfigura.android.core.engine.IpaRecordingEditsHelper
import com.voxfigura.android.core.engine.IpaReferenceService
import com.voxfigura.android.core.engine.VowelPoseEvalItem
import com.voxfigura.android.core.engine.ModelSlotRuntimeStatus
import com.voxfigura.android.core.engine.MorphKnot
import com.voxfigura.android.core.engine.RecordingEditKeyframe
import com.voxfigura.android.core.engine.SwiftF0Tracker
import com.voxfigura.android.core.engine.VoiceMorphService
import com.voxfigura.android.core.engine.WavCodec
import com.voxfigura.android.core.g2p.QuickJsG2pEngine
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.header
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.post
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.UUID
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

private val IPA_ID_REGEX = Regex("^[A-Za-z0-9_-]+$")

/**
 * Registers neural model registry, IPA/VoQS reference library, G2P-prosody,
 * SwiftF0, DPDFNet, and VoiceMorph/Transfer routes under `/api/models/...`.
 */
internal fun Route.registerModelApiRoutes(
    services: LocalEngineServices,
    interactiveDispatcher: CoroutineDispatcher,
    heavyDispatcher: CoroutineDispatcher,
) {
    val json = Json { ignoreUnknownKeys = true }

    fun slotToJson(s: ModelSlotRuntimeStatus, xnnpackSupported: Boolean = false): JsonObject = buildJsonObject {
        val sizeMb = round((s.fileBytes.toDouble() / (1024.0 * 1024.0)) * 100.0) / 100.0
        val paramsM = round((s.params.toDouble() / 1_000_000.0) * 100.0) / 100.0
        val providerName = if (s.inMemory) {
            if (xnnpackSupported) "XNNPACKExecutionProvider" else "CPUExecutionProvider"
        } else {
            null
        }
        put("name", JsonPrimitive(s.name))
        put("slug", JsonPrimitive(s.slug))
        put("asset", JsonPrimitive(s.assetId))
        put("relpath", JsonPrimitive(s.relPath))
        put("file", JsonPrimitive(s.externalPath ?: s.relPath))
        put("available", JsonPrimitive(s.available))
        put("enabled", JsonPrimitive(s.enabled))
        put("loaded", JsonPrimitive(s.loaded))
        put("in_memory", JsonPrimitive(s.inMemory))
        put("source", JsonPrimitive(s.source))
        put("external_path", s.externalPath?.let { JsonPrimitive(it) } ?: JsonNull)
        put("external_label", s.externalLabel?.let { JsonPrimitive(it) } ?: JsonNull)
        put("variant", JsonPrimitive("onnx"))
        put("size_bytes", JsonPrimitive(s.fileBytes))
        put("file_bytes", JsonPrimitive(s.fileBytes))
        put("size_mb", JsonPrimitive(sizeMb))
        put("params", JsonPrimitive(s.params))
        put("params_m", JsonPrimitive(paramsM))
        put("precision", JsonPrimitive("ONNX"))
        put("dtype_detail", JsonPrimitive("ONNX"))
        put("role", JsonPrimitive(s.role))
        put("description", JsonPrimitive(s.role))
        put("provider", providerName?.let { JsonPrimitive(it) } ?: JsonNull)
        put("contract_summary", JsonPrimitive(s.contractSummary))
        put("load_ms", s.loadMs?.let { JsonPrimitive(round(it * 10.0) / 10.0) } ?: JsonNull)
    }

    suspend fun currentSlotStatuses(): List<ModelSlotRuntimeStatus> {
        val mgr = services.sessionManager
        if (mgr != null) return withContext(Dispatchers.IO) { mgr.listModelSlotStatuses() }
        return EngineSessionManager.CANONICAL_SLOTS.map { spec ->
            ModelSlotRuntimeStatus(
                name = spec.name,
                slug = spec.slug,
                assetId = spec.assetId,
                relPath = spec.relPath,
                available = false,
                enabled = true,
                loaded = false,
                inMemory = false,
                source = "builtin",
                externalPath = null,
                externalLabel = null,
                fileBytes = 0L,
                params = spec.fallbackParams,
                role = spec.role,
                contractSummary = spec.contractSummary,
                loadMs = null,
            )
        }
    }

    suspend fun buildLocalModelsState(errors: List<Pair<String, String>>? = null): JsonObject {
        val statuses = currentSlotStatuses()
        val diag = runCatching { services.sessionManager?.diagnosticInfo() }.getOrNull()
        val xnnpackSupported = diag?.xnnpackSupported == true
        val totalBytes = statuses.sumOf { it.fileBytes }
        val totalParams = statuses.sumOf { it.params }
        val totalSizeMb = round((totalBytes.toDouble() / (1024.0 * 1024.0)) * 100.0) / 100.0
        val totalParamsM = round((totalParams.toDouble() / 1_000_000.0) * 100.0) / 100.0
        val providers = if (xnnpackSupported) {
            listOf("XNNPACKExecutionProvider", "CPUExecutionProvider")
        } else {
            listOf("CPUExecutionProvider")
        }
        return buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("runtime", JsonPrimitive("onnxruntime-android"))
            put("runtime_version", JsonPrimitive(diag?.ortVersion ?: "unknown"))
            put("runtime_providers", buildJsonArray { providers.forEach { add(JsonPrimitive(it)) } })
            put("device", JsonPrimitive("cpu"))
            put("cuda_available", JsonPrimitive(false))
            put("cpu_threads", JsonPrimitive(2))
            put("cpu_cores", JsonPrimitive(Runtime.getRuntime().availableProcessors().coerceAtLeast(1)))
            put("adaptive_threads_heavy", JsonPrimitive(2))
            put("count", JsonPrimitive(statuses.size))
            put("available_count", JsonPrimitive(statuses.count { it.available }))
            put("loaded_count", JsonPrimitive(statuses.count { it.loaded }))
            put("in_memory_count", JsonPrimitive(statuses.count { it.inMemory }))
            put("external_count", JsonPrimitive(statuses.count { it.source == "external" }))
            put("total_bytes", JsonPrimitive(totalBytes))
            put("total_size_mb", JsonPrimitive(totalSizeMb))
            put("total_params_m", JsonPrimitive(totalParamsM))
            put("parallel_chunk_workers", JsonPrimitive(1))
            put("models", buildJsonArray { statuses.forEach { add(slotToJson(it, xnnpackSupported)) } })
            if (errors != null) {
                put(
                    "errors",
                    buildJsonArray {
                        for ((n, h) in errors) {
                            add(buildJsonObject { put("name", JsonPrimitive(n)); put("hint", JsonPrimitive(h)) })
                        }
                    },
                )
            }
        }
    }

    fun validAudioGain(raw: String?): String? {
        val g = (raw ?: "peak").trim().lowercase()
        return if (g == "peak" || g == "original") g else null
    }

    suspend fun currentXnnpackSupported(): Boolean =
        withContext(Dispatchers.IO) { runCatching { services.sessionManager?.diagnosticInfo()?.xnnpackSupported == true }.getOrDefault(false) }

    fun cleanupMountedFilesForSlug(slug: String?, keepFile: File? = null) {
        val mountDir = File(services.cacheDir, "mounted_models")
        if (!mountDir.isDirectory) return
        mountDir.listFiles()?.forEach { f ->
            if (!f.isFile) return@forEach
            if (keepFile != null && f.absolutePath == keepFile.absolutePath) return@forEach
            if (slug == null || f.name.startsWith("${slug}_")) {
                runCatching { f.delete() }
            }
        }
    }

    fun writeBytesAtomic(dest: File, bytes: ByteArray) {
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, ".${dest.name}.${UUID.randomUUID().toString().take(8)}.tmp")
        try {
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(dest)) {
                dest.writeBytes(bytes)
            }
        } finally {
            runCatching { if (tmp.exists()) tmp.delete() }
        }
    }

    get("/api/models/local") {
        val payload = buildLocalModelsState().toString()
        ServerSecurityGuard.respondJsonString(call, payload)
    }

    post("/api/models/local/load") {
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        if (obj == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "请求体不是有效 JSON")
            return@post
        }
        val mgr = services.sessionManager
        if (mgr == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "模型运行时管理器未初始化")
            return@post
        }
        val loadAll = obj["all"].booleanOrNull() == true
        if (loadAll) {
            val errors = mutableListOf<Pair<String, String>>()
            withContext(heavyDispatcher) {
                for (spec in EngineSessionManager.CANONICAL_SLOTS) {
                    runCatching { mgr.warmLoadModel(spec.assetId) }
                        .onFailure { err -> errors.add(spec.name to (err.message ?: "加载失败")) }
                }
            }
            ServerSecurityGuard.respondJsonString(call, buildLocalModelsState(errors).toString())
            return@post
        }
        val name = obj["name"].stringOrNull()?.trim().orEmpty()
        val spec = mgr.findSlotSpec(name)
        if (spec == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.NotFound, "not_found", "未知模型槽位: $name")
            return@post
        }
        val err = runCatching { withContext(heavyDispatcher) { mgr.warmLoadModel(spec.assetId) } }.exceptionOrNull()
        if (err != null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", err.message ?: "模型未安装", model = spec.name)
            return@post
        }
        val xnnpack = currentXnnpackSupported()
        val state = buildLocalModelsState()
        val statuses = currentSlotStatuses()
        val target = statuses.first { it.assetId == spec.assetId }
        val payload = buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("model", slotToJson(target, xnnpack))
            put("models_state", state)
        }.toString()
        ServerSecurityGuard.respondJsonString(call, payload)
    }

    post("/api/models/local/unload") {
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        if (obj == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "请求体不是有效 JSON")
            return@post
        }
        val mgr = services.sessionManager
        if (mgr == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "模型运行时管理器未初始化")
            return@post
        }
        if (obj["all"].booleanOrNull() == true) {
            for (spec in EngineSessionManager.CANONICAL_SLOTS) mgr.unloadModel(spec.assetId)
            ServerSecurityGuard.respondJsonString(call, buildLocalModelsState().toString())
            return@post
        }
        val name = obj["name"].stringOrNull()?.trim().orEmpty()
        val spec = mgr.findSlotSpec(name)
        if (spec == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.NotFound, "not_found", "未知模型槽位: $name")
            return@post
        }
        mgr.unloadModel(spec.assetId)
        val xnnpack = currentXnnpackSupported()
        val state = buildLocalModelsState()
        val target = currentSlotStatuses().first { it.assetId == spec.assetId }
        ServerSecurityGuard.respondJsonString(
            call,
            buildJsonObject {
                put("ok", JsonPrimitive(true))
                put("model", slotToJson(target, xnnpack))
                put("models_state", state)
            }.toString(),
        )
    }

    post("/api/models/local/reset") {
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        if (obj == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "请求体不是有效 JSON")
            return@post
        }
        val mgr = services.sessionManager
        if (mgr == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "模型运行时管理器未初始化")
            return@post
        }
        if (obj["all"].booleanOrNull() == true) {
            mgr.evictByAssetIds(EngineSessionManager.CANONICAL_SLOTS.map { it.assetId }.toSet())
            for (spec in EngineSessionManager.CANONICAL_SLOTS) mgr.resetModel(spec.assetId)
            withContext(Dispatchers.IO) { cleanupMountedFilesForSlug(null) }
            ServerSecurityGuard.respondJsonString(call, buildLocalModelsState().toString())
            return@post
        }
        val name = obj["name"].stringOrNull()?.trim().orEmpty()
        val spec = mgr.findSlotSpec(name)
        if (spec == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.NotFound, "not_found", "未知模型槽位: $name")
            return@post
        }
        mgr.evictByAssetIds(setOf(spec.assetId))
        mgr.resetModel(spec.assetId)
        withContext(Dispatchers.IO) { cleanupMountedFilesForSlug(spec.slug) }
        val xnnpack = currentXnnpackSupported()
        val state = buildLocalModelsState()
        val target = currentSlotStatuses().first { it.assetId == spec.assetId }
        ServerSecurityGuard.respondJsonString(
            call,
            buildJsonObject {
                put("ok", JsonPrimitive(true))
                put("model", slotToJson(target, xnnpack))
                put("models_state", state)
            }.toString(),
        )
    }

    post("/api/models/local/mount") {
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        if (obj == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "请求体不是有效 JSON")
            return@post
        }
        val mgr = services.sessionManager
        if (mgr == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "模型运行时管理器未初始化")
            return@post
        }
        val pathStr = obj["path"].stringOrNull()?.trim()
        val slotHint = obj["name"].stringOrNull()?.trim().orEmpty()
        val label = obj["label"].stringOrNull()?.trim()
        if (pathStr != null) {
            val f = File(pathStr)
            if (!withContext(Dispatchers.IO) { f.isFile }) {
                ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "not_found", "指定模型文件不存在，Android 端请通过模型文件选择上传")
                return@post
            }
            val spec = mgr.findSlotSpec(slotHint.ifEmpty { f.nameWithoutExtension })
            if (spec == null) {
                ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "无法匹配模型槽位")
                return@post
            }
            val mountErr = runCatching {
                mgr.evictByAssetIds(setOf(spec.assetId))
                mgr.mountExternalModel(spec.assetId, f, label)
                withContext(heavyDispatcher) { mgr.warmLoadModel(spec.assetId) }
            }.exceptionOrNull()
            if (mountErr != null) {
                mgr.evictByAssetIds(setOf(spec.assetId))
                mgr.resetModel(spec.assetId)
                ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "外部 ONNX 模型加载或校验失败: ${mountErr.message}")
                return@post
            }
            val xnnpack = currentXnnpackSupported()
            val state = buildLocalModelsState()
            val target = currentSlotStatuses().first { it.assetId == spec.assetId }
            ServerSecurityGuard.respondJsonString(
                call,
                buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("model", slotToJson(target, xnnpack))
                    put("models_state", state)
                }.toString(),
            )
            return@post
        }
        ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "Android 端请使用文件选择上传 .onnx 权重 (/api/models/local/mount-binary)")
    }

    post("/api/models/local/mount-binary") {
        val mgr = services.sessionManager
        if (mgr == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "模型运行时管理器未初始化")
            return@post
        }
        val ct = call.request.contentType()
        if (!ct.match(ContentType.Application.OctetStream)) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.UnsupportedMediaType, "unsupported_media_type", "需要 application/octet-stream 二进制权重流")
            return@post
        }
        val filename = call.request.queryParameters["filename"]?.trim().orEmpty().ifEmpty { "custom.onnx" }
        val slotParam = call.request.queryParameters["name"]?.trim().orEmpty()
        val spec = mgr.findSlotSpec(slotParam.ifEmpty { filename.removeSuffix(".onnx") })
        if (spec == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "无法匹配目标模型槽位: ${slotParam.ifEmpty { filename }}")
            return@post
        }

        val mountDir = withContext(Dispatchers.IO) { File(services.cacheDir, "mounted_models").apply { mkdirs() } }
        val tmpFile = File(mountDir, "${spec.slug}_${UUID.randomUUID().toString().replace("-", "").take(12)}.onnx")
        val written = withContext(Dispatchers.IO) {
            FileOutputStream(tmpFile).use { fos ->
                ServerSecurityGuard.streamLimitedBodyTo(call, fos, ServerSecurityGuard.MAX_MOUNT_BINARY_BYTES)
            }
        }
        if (written == null) {
            withContext(Dispatchers.IO) { runCatching { tmpFile.delete() } }
            return@post
        }
        if (written < 16L) {
            withContext(Dispatchers.IO) { runCatching { tmpFile.delete() } }
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "上传的模型文件内容过短 ($written bytes)")
            return@post
        }
        val err = runCatching {
            mgr.evictByAssetIds(setOf(spec.assetId))
            mgr.mountExternalModel(spec.assetId, tmpFile, filename)
            withContext(heavyDispatcher) { mgr.warmLoadModel(spec.assetId) }
        }.exceptionOrNull()
        if (err != null) {
            mgr.evictByAssetIds(setOf(spec.assetId))
            mgr.resetModel(spec.assetId)
            withContext(Dispatchers.IO) { runCatching { tmpFile.delete() } }
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "外部 ONNX 模型加载或校验失败: ${err.message}")
            return@post
        }
        withContext(Dispatchers.IO) { cleanupMountedFilesForSlug(spec.slug, keepFile = tmpFile) }
        val xnnpack = currentXnnpackSupported()
        val state = buildLocalModelsState()
        val target = currentSlotStatuses().first { it.assetId == spec.assetId }
        ServerSecurityGuard.respondJsonString(
            call,
            buildJsonObject {
                put("ok", JsonPrimitive(true))
                put("model", slotToJson(target, xnnpack))
                put("models_state", state)
            }.toString(),
        )
    }

    get("/api/models/ipa-references/index") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val text = withContext(Dispatchers.IO) {
            services.ipaReferenceService?.loadReferenceIndexJson()
                ?: services.assetSource.readTextGunzipped("ipa-references/index.json")
        }
        if (text == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.NotFound, "not_found", "未找到国际音标实录索引")
            return@get
        }
        ServerSecurityGuard.respondJsonString(call, text)
    }

    get("/api/models/ipa-references/trill-demos") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val text = withContext(Dispatchers.IO) {
            services.ipaReferenceService?.loadTrillDemosJson()
                ?: services.assetSource.readTextGunzipped("ipa-references/trill-demos/index.json")
        }
        if (text == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.NotFound, "not_found", "未找到颤音生理示例索引")
            return@get
        }
        ServerSecurityGuard.respondJsonString(call, text)
    }

    get("/api/models/ipa-references/poses") {
        val text = withContext(Dispatchers.IO) {
            services.ipaReferenceService?.loadReferencePosesJson()
                ?: run {
                    val raw = services.assetSource.readTextGunzipped("acoustic/ipa-recorded-poses.json") ?: return@run null
                    val parsed = runCatching { json.parseToJsonElement(raw) }.getOrNull()
                    if (parsed is JsonObject && parsed["ok"] != null && parsed["poses"] != null) {
                        raw
                    } else {
                        val posesArr = buildJsonArray {
                            if (parsed is JsonObject) {
                                for ((sym, v) in parsed) {
                                    if (v is JsonArray && v.size >= 19) {
                                        add(buildJsonObject { put("symbol", JsonPrimitive(sym)); put("params", JsonArray(v.take(19))) })
                                    }
                                }
                            }
                        }
                        buildJsonObject { put("ok", JsonPrimitive(true)); put("poses", posesArr) }.toString()
                    }
                }
        }
        if (text == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.NotFound, "not_found", "未找到实录参考构音姿态")
            return@get
        }
        ServerSecurityGuard.respondJsonString(call, text)
    }

    get("/api/models/ipa-references/vowel-formants") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val source = call.request.queryParameters["source"] ?: "recorded"
        val speaker = call.request.queryParameters["speaker"] ?: "JD2"
        val text = withContext(Dispatchers.IO) {
            services.ipaReferenceService?.loadVowelFormantsJson(source, speaker)
                ?: run {
                    val rel = if (source.trim().lowercase() == "transfer") {
                        when (speaker.trim().uppercase()) {
                            "W02" -> "acoustic/formants-transfer-W02.json"
                            "M01" -> "acoustic/formants-transfer-M01.json"
                            "JD2-2D" -> "acoustic/formants-transfer-JD2-2D.json"
                            "W02-2D" -> "acoustic/formants-transfer-W02-2D.json"
                            else -> "acoustic/formants-transfer-JD2.json"
                        }
                    } else {
                        "acoustic/formants-recorded.json"
                    }
                    services.assetSource.readTextGunzipped(rel)
                }
        }
        if (text == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.NotFound, "not_found", "未找到元音共振峰测量数据")
            return@get
        }
        ServerSecurityGuard.respondJsonString(call, text)
    }

    post("/api/models/ipa-references/vowel-poses") {
        val refSvc = services.ipaReferenceService
        if (refSvc == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "声道几何计算服务未就绪")
            return@post
        }
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        if (obj == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "请求体不是有效 JSON")
            return@post
        }
        val speaker = obj["speaker"].stringOrNull() ?: "JD2"
        val posesJson = obj["poses"].asJsonArrayOrNull()
        if (posesJson == null || posesJson.isEmpty() || posesJson.size > 40) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", "poses 数量必须在 [1, 40] 范围内", field = "poses")
            return@post
        }
        val topLipW = obj["lip_width"].doubleOrNull() ?: 1.0
        val topLarH = obj["larynx_height"].doubleOrNull() ?: 0.0
        val topManualRoot = obj["manual_root"].booleanOrNull() ?: false
        val topTShape = obj["tongue_shape"].asJsonArrayOrNull()?.let { a -> DoubleArray(2) { i -> a.getOrNull(i).doubleOrNull() ?: 0.0 } } ?: doubleArrayOf(0.0, 0.0)
        val topLShape = obj["lip_shape"].asJsonArrayOrNull()?.let { a -> DoubleArray(4) { i -> a.getOrNull(i).doubleOrNull() ?: 0.0 } } ?: doubleArrayOf(0.0, 0.0, 0.0, 0.0)

        val parsedItems = posesJson.mapNotNull { elem ->
            val pObj = elem.asJsonObjectOrNull() ?: return@mapNotNull null
            val sym = pObj["symbol"].stringOrNull() ?: return@mapNotNull null
            val arr = pObj["params"].asJsonArrayOrNull() ?: return@mapNotNull null
            if (arr.size != 19) return@mapNotNull null
            val p19 = DoubleArray(19) { idx -> arr[idx].doubleOrNull()?.takeIf { it.isFinite() } ?: return@mapNotNull null }
            val pLipW = pObj["lip_width"].doubleOrNull()?.takeIf { it.isFinite() } ?: topLipW
            val pLarH = pObj["larynx_height"].doubleOrNull()?.takeIf { it.isFinite() } ?: topLarH
            val pManRoot = pObj["manual_root"].booleanOrNull() ?: topManualRoot
            val pTShape = pObj["tongue_shape"].asJsonArrayOrNull()?.let { a -> DoubleArray(2) { i -> a.getOrNull(i).doubleOrNull() ?: 0.0 } } ?: topTShape
            val pLShape = pObj["lip_shape"].asJsonArrayOrNull()?.let { a -> DoubleArray(4) { i -> a.getOrNull(i).doubleOrNull() ?: 0.0 } } ?: topLShape
            VowelPoseEvalItem(
                symbol = sym,
                params19 = p19,
                lipWidth = pLipW,
                larynxHeight = pLarH,
                manualRoot = pManRoot,
                tongueShape = pTShape,
                lipShape = pLShape,
            )
        }
        if (parsedItems.size != posesJson.size) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "每个 pose 必须包含 symbol 与 19 维有限 params")
            return@post
        }
        val res = withContext(interactiveDispatcher) {
            refSvc.evalVowelPosesDetailed(speaker, parsedItems)
        }
        ServerSecurityGuard.respondJsonString(call, res.toString())
    }

    post("/api/models/ipa-references/vowel-track") {
        val refSvc = services.ipaReferenceService
        if (refSvc == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "声道几何计算服务未就绪")
            return@post
        }
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        if (obj == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "请求体不是有效 JSON")
            return@post
        }
        val speaker = obj["speaker"].stringOrNull() ?: "JD2"
        val rowsArr = obj["rows"].asJsonArrayOrNull()
        if (rowsArr == null || rowsArr.isEmpty() || rowsArr.size > 400) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", "rows 帧数必须在 [1, 400] 范围内", field = "rows")
            return@post
        }
        val rows = rowsArr.map { elem ->
            val a = elem.asJsonArrayOrNull()
            if (a == null || a.size < 17) {
                ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "每行构音向量至少需 17 维")
                return@post
            }
            DoubleArray(a.size) { i -> a[i].doubleOrNull() ?: 0.0 }
        }
        val res = withContext(interactiveDispatcher) { refSvc.evalVowelTrack(speaker, rows) }
        ServerSecurityGuard.respondJsonString(call, res.toString())
    }

    post("/api/models/speaker-vowel-space") {
        val refSvc = services.ipaReferenceService
        if (refSvc == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "参考声学服务未就绪")
            return@post
        }
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull() ?: JsonObject(emptyMap())
        val b64 = (obj["speaker_wav_base64"] ?: obj["speaker_ref_wav_base64"] ?: obj["speaker_ref_base64"]).stringOrNull()?.takeIf { it.isNotBlank() }
        val wavBytes = b64?.let { rawB64 ->
            val rawDecoded = decodeBase64Strict(rawB64) ?: return@let null
            try {
                withContext(heavyDispatcher) {
                    AudioFormatDecoder.ensureRiffWavBytes(rawDecoded, null, services.compressedAudioDecoder)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (err: Exception) {
                ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "参考音频解码失败: ${err.message}")
                return@post
            }
        }
        if (b64 != null && wavBytes == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "speaker_wav_base64 解码失败")
            return@post
        }
        val res = withContext(interactiveDispatcher) { refSvc.computeSpeakerVowelSpace(wavBytes) }
        ServerSecurityGuard.respondJsonString(call, res.toString())
    }

    get("/api/models/ipa-references/library-bundle") {
        val payload = buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("state", JsonPrimitive("idle"))
            put("finished", JsonPrimitive(0))
            put("total", JsonPrimitive(0))
            put("hint", JsonPrimitive("Android 端已将实录参考音频与轨迹内置于本地资产中"))
        }.toString()
        ServerSecurityGuard.respondJsonString(call, payload)
    }

    post("/api/models/ipa-references/library-bundle") {
        ServerSecurityGuard.respondJsonString(
            call,
            buildJsonObject {
                put("ok", JsonPrimitive(false))
                put("state", JsonPrimitive("failed"))
                put("finished", JsonPrimitive(0))
                put("total", JsonPrimitive(0))
                put("hint", JsonPrimitive("Android 端暂不打包离线合集 ZIP，可单条导出音频与轨迹 JSON"))
            }.toString(),
        )
    }

    get("/api/models/ipa-references/library-bundle/download") {
        ServerSecurityGuard.respondError(call, HttpStatusCode.Conflict, "not_ready", "合集压缩包尚未生成")
    }

    suspend fun handleReferenceAudio(call: ApplicationCall) {
        val id = call.parameters["id"].orEmpty()
        if (!IPA_ID_REGEX.matches(id)) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "非法实录编号: $id")
            return
        }
        if (validAudioGain(call.request.queryParameters["audio_gain"]) == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", "audio_gain 仅支持 peak 或 original", field = "audio_gain")
            return
        }
        val candidates = listOf(
            "ipa-references/audio/$id.mp3" to ContentType("audio", "mpeg"),
            "ipa-references/$id.mp3" to ContentType("audio", "mpeg"),
            "ipa-references/trill-demos/$id.mp3" to ContentType("audio", "mpeg"),
            "ipa-references/audio/$id.wav" to ContentType("audio", "wav"),
            "ipa-references/$id.wav" to ContentType("audio", "wav"),
        )
        for ((rel, ct) in candidates) {
            val slice = services.assetSource.openSlice(rel)
            if (slice != null) {
                HttpRangeSupport.respondSlice(call, slice, ct, cacheControl = "public, max-age=86400")
                return
            }
        }
        ServerSecurityGuard.respondError(call, HttpStatusCode.NotFound, "not_found", "未找到实录参考音频: $id")
    }

    get("/api/models/ipa-references/{id}/audio") { handleReferenceAudio(call) }
    head("/api/models/ipa-references/{id}/audio") { handleReferenceAudio(call) }

    get("/api/models/ipa-references/{id}/animation") {
        val id = call.parameters["id"].orEmpty()
        if (!IPA_ID_REGEX.matches(id)) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "非法实录编号: $id")
            return@get
        }
        val payload = withContext(Dispatchers.IO) {
            runCatching {
                services.ipaReferenceService?.loadReferenceAnimJson(id)
                    ?: services.assetSource.readTextGunzipped("ipa-references/anim/$id.json.vfgz")?.let { raw ->
                        val elem = json.parseToJsonElement(raw).asJsonObjectOrNull() ?: return@let null
                        if (elem["animation"] != null && elem["m27_50hz_pa"] != null) raw
                        else buildJsonObject {
                            put("animation", elem["animation"] ?: elem)
                            put("m27_50hz_pa", elem["m27_50hz_pa"] ?: JsonArray(emptyList()))
                        }.toString()
                    }
            }.getOrNull()
        }
        if (payload == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.NotFound, "not_found", "未找到实录动画轨迹: $id")
            return@get
        }
        ServerSecurityGuard.respondJsonString(call, payload)
    }

    get("/api/models/ipa-references/{id}/reconstruction") {
        val id = call.parameters["id"].orEmpty()
        if (!IPA_ID_REGEX.matches(id)) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "非法实录编号: $id")
            return@get
        }
        val gain = validAudioGain(call.request.queryParameters["audio_gain"])
        if (gain == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", "audio_gain 仅支持 peak 或 original", field = "audio_gain")
            return@get
        }
        val refSvc = services.ipaReferenceService
        if (refSvc == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "重合成服务未就绪")
            return@get
        }
        val cacheFile = File(services.cacheDir, "ipa_recon/${id}_$gain.wav")
        val cachedBytes = withContext(Dispatchers.IO) {
            if (cacheFile.isFile && cacheFile.length() > 44L) cacheFile.readBytes() else null
        }
        if (cachedBytes != null) {
            HttpRangeSupport.respondByteArray(call, cachedBytes, ContentType("audio", "wav"))
            return@get
        }
        val wav = runCatching {
            withContext(heavyDispatcher) { refSvc.synthesizeReferenceReconstructionWav(id, gain) }
        }.getOrElse { err ->
            val status = if (err is NoSuchElementException) HttpStatusCode.NotFound else HttpStatusCode.ServiceUnavailable
            val code = if (err is NoSuchElementException) "not_found" else "model_unavailable"
            ServerSecurityGuard.respondError(call, status, code, err.message ?: "实录重合成失败")
            return@get
        }
        withContext(Dispatchers.IO) { runCatching { writeBytesAtomic(cacheFile, wav) } }
        HttpRangeSupport.respondByteArray(call, wav, ContentType("audio", "wav"))
    }

    get("/api/models/ipa-references/{id}/voqs-track") {
        val id = call.parameters["id"].orEmpty()
        if (!IPA_ID_REGEX.matches(id)) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "非法实录编号: $id")
            return@get
        }
        val text = withContext(Dispatchers.IO) {
            services.ipaReferenceService?.loadVoqsTrackJson(id)
                ?: run {
                    val clean = id.removePrefix("supplement-")
                    listOf("ipa-references/voqs/$clean.json", "ipa-references/voqs/$id.json")
                        .firstNotNullOfOrNull { p -> services.assetSource.readTextGunzipped(p) }
                }
        }
        if (text == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.NotFound, "not_found", "未找到 VoQS 发声轨迹: $id")
            return@get
        }
        ServerSecurityGuard.respondJsonString(call, text)
    }

    get("/api/models/ipa-references/{id}/voqs-reconstruction") {
        val id = call.parameters["id"].orEmpty()
        if (!IPA_ID_REGEX.matches(id)) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "非法实录编号: $id")
            return@get
        }
        val gain = validAudioGain(call.request.queryParameters["audio_gain"])
        if (gain == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", "audio_gain 仅支持 peak 或 original", field = "audio_gain")
            return@get
        }
        val heightCm = call.request.queryParameters["height_cm"]?.toDoubleOrNull()
        if (heightCm != null && (!heightCm.isFinite() || heightCm < -1.0 || heightCm > 1.0)) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", "height_cm 必须在 [-1.0, 1.0] 范围内", field = "height_cm")
            return@get
        }
        val spkParam = call.request.queryParameters["speaker"]?.trim()?.lowercase()
        val spkProfile = if (spkParam in setOf("female", "default-female", "w02")) {
            com.voxfigura.android.core.domain.SpeakerProfile.FEMALE
        } else {
            com.voxfigura.android.core.domain.SpeakerProfile.MALE_JD2
        }
        val spkTag = if (spkProfile == com.voxfigura.android.core.domain.SpeakerProfile.FEMALE) "female" else "male"
        val refSvc = services.ipaReferenceService
        if (refSvc == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "VoQS 重合成服务未就绪")
            return@get
        }
        val hTag = heightCm?.let { "%.2f".format(it) } ?: "auto"
        val cacheFile = File(services.cacheDir, "voqs_recon/${id}_${spkTag}_${hTag}_$gain.wav")
        val cachedBytes = withContext(Dispatchers.IO) {
            if (cacheFile.isFile && cacheFile.length() > 44L) cacheFile.readBytes() else null
        }
        if (cachedBytes != null) {
            HttpRangeSupport.respondByteArray(call, cachedBytes, ContentType("audio", "wav"))
            return@get
        }
        val wav = runCatching {
            withContext(heavyDispatcher) { refSvc.synthesizeVoqsReconstructionWav(id, heightCm, gain, spkProfile) }
        }.getOrElse { err ->
            val status = if (err is NoSuchElementException) HttpStatusCode.NotFound else HttpStatusCode.ServiceUnavailable
            ServerSecurityGuard.respondError(call, status, if (err is NoSuchElementException) "not_found" else "model_unavailable", err.message ?: "VoQS 重合成失败")
            return@get
        }
        withContext(Dispatchers.IO) { runCatching { writeBytesAtomic(cacheFile, wav) } }
        HttpRangeSupport.respondByteArray(call, wav, ContentType("audio", "wav"))
    }

    get("/api/models/ipa-references/{id}/bundle") {
        ServerSecurityGuard.respondError(call, HttpStatusCode.NotImplemented, "unsupported_format", "Android 端请分别导出音频与动画轨迹")
    }
    get("/api/models/ipa-references/{id}/bundle-video") {
        ServerSecurityGuard.respondError(call, HttpStatusCode.NotImplemented, "unsupported_format", "Android 端请在前端画布直接导出视频")
    }

    get("/api/models/ipa-recording-edits/limits") {
        ServerSecurityGuard.respondJsonString(call, IpaRecordingEditsHelper.buildLimitsJson().toString())
    }

    post("/api/models/ipa-recording-edits/render") {
        val refSvc = services.ipaReferenceService
        if (refSvc == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "实录编辑渲染服务未就绪")
            return@post
        }
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        if (obj == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "请求体不是有效 JSON")
            return@post
        }
        val recId = obj["recording_id"].stringOrNull()?.trim().orEmpty()
        if (!IPA_ID_REGEX.matches(recId)) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "非法 recording_id")
            return@post
        }
        val device = obj["device"].stringOrNull()?.trim()?.lowercase() ?: "cpu"
        if (device == "cuda") {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "device_unavailable", "Android 设备仅支持 CPU/XNNPACK 推理")
            return@post
        }
        val mode = obj["mode"].stringOrNull()?.trim()?.lowercase() ?: "neural"
        val gain = validAudioGain(obj["audio_gain"].stringOrNull()) ?: "peak"
        val keyframesArr = obj["keyframes"].asJsonArrayOrNull()
        if (obj.containsKey("keyframes") && obj["keyframes"] !is JsonNull && keyframesArr == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "keyframes 必须为数组", field = "keyframes")
            return@post
        }
        val keyframes = keyframesArr?.map { el ->
            val kfObj = el.asJsonObjectOrNull() ?: run {
                ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "keyframes 元素必须为对象", field = "keyframes")
                return@post
            }
            val vals = mutableMapOf<String, Double>()
            kfObj["values"].asJsonObjectOrNull()?.forEach { (k, v) ->
                v.doubleOrNull()?.let { vals[k] = it }
            }
            RecordingEditKeyframe(
                frame = kfObj["frame"].intOrNull() ?: 0,
                radius = (kfObj["radius"].intOrNull() ?: 6).coerceIn(0, 50),
                values = vals,
            )
        } ?: emptyList()

        val result = try {
            withContext(heavyDispatcher) { refSvc.renderRecordingEdits(recId, keyframes, mode, gain) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (fe: FrameEditError) {
            val errJson = buildJsonObject {
                put("ok", JsonPrimitive(false))
                put("hint", JsonPrimitive(fe.message ?: "参数校验失败"))
                put(
                    "error",
                    buildJsonObject {
                        put("code", JsonPrimitive(fe.code))
                        put("field", JsonPrimitive(fe.field))
                        put("hint", JsonPrimitive(fe.message ?: "参数校验失败"))
                        fe.allowed?.let { put("allowed", it) }
                        fe.invalidValue?.let { put("value", JsonPrimitive(it)) }
                    },
                )
            }.toString()
            ServerSecurityGuard.respondJsonString(call, errJson, HttpStatusCode.BadRequest)
            return@post
        } catch (err: NoSuchElementException) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.NotFound, "not_found", err.message ?: "未找到实录参考")
            return@post
        } catch (err: Exception) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", err.message ?: "渲染失败")
            return@post
        }
        ServerSecurityGuard.respondJsonString(call, result.toString())
    }

    post("/api/models/text-prosody") {
        val synth = services.synthesisPipeline
        val g2p = services.g2pEngine
        if (synth == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "韵律预测引擎未就绪")
            return@post
        }
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        if (obj == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "请求体不是有效 JSON")
            return@post
        }

        val text = obj["text"].stringOrNull().orEmpty()
        val jaMoras = obj["ja_moras"].asJsonArrayOrNull()
        val ipaSyls = obj["ipa_syllables"].asJsonArrayOrNull()
        val hasNonEmptyMoras = jaMoras != null && jaMoras.isNotEmpty()
        val hasNonEmptyIpa = ipaSyls != null && ipaSyls.isNotEmpty()
        if (!hasNonEmptyMoras && !hasNonEmptyIpa && (text.isBlank() || text.length > 1200)) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", "text 长度必须在 [1, 1200] 范围内（或提供非空音节数组）", field = "text")
            return@post
        }
        val baseF0 = obj["base_f0"].doubleOrNull() ?: 165.0
        val speedScale = obj["speed_scale"].doubleOrNull() ?: 1.0
        val pitchScale = obj["pitch_scale"].doubleOrNull() ?: 1.35
        val toneSandhi = obj["tone_sandhi"].booleanOrNull() ?: true
        val rawF0Min = obj["f0_min_hz"]
        val f0MinHz = obj["f0_min_hz"].doubleOrNull()
        if (rawF0Min != null && rawF0Min !is JsonNull && (f0MinHz == null || !f0MinHz.isFinite() || f0MinHz <= 0.0 || f0MinHz > 800.0)) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", "f0_min_hz 必须在 (0, 800] 范围内", field = "f0_min_hz", value = f0MinHz)
            return@post
        }
        if (!baseF0.isFinite() || baseF0 <= 0.0 || baseF0 > 800.0) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", "base_f0 超出允许范围", field = "base_f0", value = baseF0)
            return@post
        }
        if (!speedScale.isFinite() || speedScale < 0.5 || speedScale > 2.0) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", "speed_scale 必须在 [0.5, 2.0]", field = "speed_scale", value = speedScale)
            return@post
        }
        if (!pitchScale.isFinite() || pitchScale < 0.5 || pitchScale > 2.5) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", "pitch_scale 必须在 [0.5, 2.5]", field = "pitch_scale", value = pitchScale)
            return@post
        }

        val langReq = (obj["lang"].stringOrNull() ?: "auto").trim().lowercase()
        val effLang = if (langReq == "auto") ProsodyApiHelpers.detectProsodyLanguage(text) else langReq

        val builtInputs = mutableListOf<SynthesisSyllableInput>()
        val respSyls = mutableListOf<Triple<String, String, String>>() // text, lang, tone
        var uttPunctOverride: Int? = null

        try {
            if (ipaSyls != null && ipaSyls.isNotEmpty()) {
                for (el in ipaSyls.take(400)) {
                    val sObj = el.asJsonObjectOrNull() ?: continue
                    val sText = sObj["text"].stringOrNull() ?: ""
                    val phones = sObj["phones"].asJsonArrayOrNull()?.mapNotNull { it.stringOrNull()?.takeIf(String::isNotBlank) }.orEmpty()
                    val tone = sObj["tone"].stringOrNull() ?: ""
                    val lHint = sObj["lang_hint"].stringOrNull() ?: effLang
                    val pauseMs = sObj["pause_ms"].doubleOrNull()?.toFloat() ?: 0f
                    val phraseEnd = sObj["phrase_end"].booleanOrNull() ?: false
                    val isQ = sObj["is_question"].booleanOrNull() ?: false
                    val explicitTone = sObj["explicit_tone"].booleanOrNull() ?: false
                    val accentPhraseEnd = sObj["accent_phrase_end"].booleanOrNull() ?: false
                    if (phones.isNotEmpty()) {
                        builtInputs.add(
                            SynthesisSyllableInput(
                                text = sText,
                                phones = phones,
                                tone = tone,
                                langHint = lHint,
                                pauseMs = pauseMs,
                                phraseEnd = phraseEnd,
                                isQuestion = isQ,
                                explicitTone = explicitTone,
                                accentPhraseEnd = accentPhraseEnd,
                            ),
                        )
                        respSyls.add(Triple(sText, lHint, tone))
                    }
                }
                if (builtInputs.isNotEmpty()) {
                    val last = builtInputs.last()
                    if (!last.isQuestion && last.pauseMs < 120f && !last.phraseEnd) {
                        uttPunctOverride = when {
                            "?" in text || "？" in text -> 3
                            "!" in text || "！" in text -> 4
                            else -> 2
                        }
                    }
                }
            } else if (jaMoras != null && jaMoras.isNotEmpty()) {
                for (el in jaMoras.take(400)) {
                    val mObj = el.asJsonObjectOrNull() ?: continue
                    val mText = mObj["text"].stringOrNull() ?: ""
                    val ipaStr = mObj["ipa"].stringOrNull() ?: mText
                    val tone = mObj["tone"].stringOrNull() ?: "L"
                    val pauseMs = mObj["pause_ms"].doubleOrNull()?.toFloat() ?: 0f
                    val phraseEnd = mObj["phrase_end"].booleanOrNull() ?: false
                    val isQ = mObj["is_question"].booleanOrNull() ?: false
                    val accentPhraseEnd = mObj["accent_phrase_end"].booleanOrNull() ?: false
                    val phones = g2p?.tokenizeIpa(ipaStr)?.takeIf { it.isNotEmpty() } ?: listOf("a")
                    builtInputs.add(
                        SynthesisSyllableInput(
                            text = mText,
                            phones = phones,
                            tone = tone,
                            langHint = "ja",
                            pauseMs = pauseMs,
                            phraseEnd = phraseEnd,
                            isQuestion = isQ,
                            accentPhraseEnd = accentPhraseEnd,
                        ),
                    )
                    respSyls.add(Triple(mText, "ja", tone))
                }
                if (builtInputs.isNotEmpty()) {
                    val last = builtInputs.last()
                    if (!last.isQuestion && last.pauseMs < 120f && !last.phraseEnd) {
                        uttPunctOverride = when {
                            "?" in text || "？" in text -> 3
                            "!" in text || "！" in text -> 4
                            else -> 2
                        }
                    }
                }
            } else if (g2p != null) {
                var applyTextPunct = true
                when (effLang) {
                    "zh" -> {
                        val hanBuf = StringBuilder()
                        suspend fun flushHan() {
                            if (hanBuf.isEmpty()) return
                            val mand = g2p.convertMandarin(hanBuf.toString(), "Standard Chinese (Beijing)严", false)
                            for (tok in mand.tokens) {
                                if (!tok.mapped) continue
                                val phones = g2p.tokenizeIpa(tok.ipa).takeIf { it.isNotEmpty() } ?: continue
                                val toneStr = if (tok.tone in 0..5) tok.tone.toString() else ""
                                builtInputs.add(
                                    SynthesisSyllableInput(
                                        text = tok.char,
                                        phones = phones,
                                        tone = toneStr,
                                        langHint = "zh",
                                        explicitTone = tok.explicitTone,
                                    ),
                                )
                                respSyls.add(Triple(tok.char, "zh", toneStr))
                            }
                            hanBuf.clear()
                        }
                        val tokenRe = Regex("""\[[^\]]+\]|[\u4e00-\u9fff](?:[(\uff08][a-zA-Z\u00e0-\u01dcüÜvV:0-5]{1,10}[)\uff09])?|[A-Za-z]+(?:'[A-Za-z]+)?""")
                        for (m in tokenRe.findAll(text)) {
                            val tok = m.value
                            if (tok.startsWith("[") && tok.endsWith("]")) {
                                flushHan()
                                val ipaInner = tok.substring(1, tok.length - 1).trim()
                                val parts = ipaInner.split(Regex("\\s+|\\|")).filter { it.isNotBlank() }
                                for (part in parts) {
                                    val phones = g2p.tokenizeIpa(part).takeIf { it.isNotEmpty() } ?: continue
                                    val label = if (parts.size == 1) tok else "[$part]"
                                    builtInputs.add(SynthesisSyllableInput(label, phones, "", "ipa"))
                                    respSyls.add(Triple(label, "ipa", ""))
                                }
                            } else if (tok.first().isLetter() && tok.first().code < 128) {
                                flushHan()
                                val enSyls = g2p.analyzeEnglishSyllables(tok)
                                for (s in enSyls) {
                                    val phones = g2p.tokenizeIpa(s.ipa).takeIf { it.isNotEmpty() } ?: listOf("ə")
                                    builtInputs.add(SynthesisSyllableInput(s.text, phones, s.stress, s.language))
                                    respSyls.add(Triple(s.text, s.language, s.stress))
                                }
                            } else {
                                hanBuf.append(tok)
                            }
                        }
                        flushHan()
                    }
                    "ja" -> {
                        val moras = g2p.analyzeJapaneseMoras(text)
                        if (moras.isNotEmpty()) {
                            applyTextPunct = false
                            for (m in moras) {
                                val phones = g2p.tokenizeIpa(m.ipa).takeIf { it.isNotEmpty() } ?: listOf("a")
                                builtInputs.add(
                                    SynthesisSyllableInput(
                                        text = m.text,
                                        phones = phones,
                                        tone = m.tone,
                                        langHint = "ja",
                                        pauseMs = m.pauseMs.toFloat(),
                                        phraseEnd = m.phraseEnd,
                                        isQuestion = m.isQuestion,
                                        accentPhraseEnd = m.accentPhraseEnd,
                                    ),
                                )
                                respSyls.add(Triple(m.text, "ja", m.tone))
                            }
                            if (builtInputs.isNotEmpty()) {
                                val last = builtInputs.last()
                                if (!last.isQuestion && last.pauseMs < 120f && !last.phraseEnd) {
                                    uttPunctOverride = when {
                                        "?" in text || "？" in text -> 3
                                        "!" in text || "！" in text -> 4
                                        else -> 2
                                    }
                                }
                            }
                        } else {
                            val ja = g2p.lookupJapanese(text)
                            for (s in ja.syllables) {
                                val phones = g2p.tokenizeIpa(s.replace("ꜜ", "")).takeIf { it.isNotEmpty() } ?: continue
                                val t = if ("ꜜ" in s) "H↘" else "H"
                                builtInputs.add(SynthesisSyllableInput(s, phones, t, "ja"))
                                respSyls.add(Triple(s, "ja", t))
                            }
                        }
                    }
                    "ko" -> {
                        val koSyls = g2p.analyzeKoreanSyllables(text)
                        for (s in koSyls) {
                            val phones = g2p.tokenizeIpa(s.ipa).takeIf { it.isNotEmpty() } ?: continue
                            builtInputs.add(
                                SynthesisSyllableInput(
                                    text = s.text,
                                    phones = phones,
                                    tone = "",
                                    langHint = "ko",
                                    accentPhraseEnd = s.accentPhraseEnd,
                                ),
                            )
                            respSyls.add(Triple(s.text, "ko", ""))
                        }
                    }
                    "en" -> {
                        val enSyls = g2p.analyzeEnglishSyllables(text)
                        for (s in enSyls) {
                            val phones = g2p.tokenizeIpa(s.ipa).takeIf { it.isNotEmpty() } ?: continue
                            builtInputs.add(SynthesisSyllableInput(s.text, phones, s.stress, s.language))
                            respSyls.add(Triple(s.text, s.language, s.stress))
                        }
                    }
                    else -> {
                        val words = text.split(Regex("\\s+|\\|")).filter { it.isNotBlank() }
                        for (w in words) {
                            val cleanTok = w.trim().trim('[', ']').trim()
                            if (cleanTok.isEmpty()) continue
                            val phones = g2p.tokenizeIpa(cleanTok).takeIf { it.isNotEmpty() } ?: listOf("ə")
                            builtInputs.add(SynthesisSyllableInput(w, phones, "", "ipa"))
                            respSyls.add(Triple(w, "ipa", ""))
                        }
                    }
                }
                if (applyTextPunct && builtInputs.isNotEmpty()) {
                    val (punctArr, uttP) = ProsodyApiHelpers.extractPunctBySyllable(text, builtInputs.size)
                    uttPunctOverride = uttP
                    for (idx in builtInputs.indices) {
                        val pCode = punctArr[idx]
                        if (pCode != 0) {
                            val cur = builtInputs[idx]
                            builtInputs[idx] = cur.copy(
                                pauseMs = if (pCode >= 2) max(cur.pauseMs, 350f) else max(cur.pauseMs, 150f),
                                phraseEnd = true,
                                isQuestion = pCode == 3,
                            )
                        }
                    }
                }
            }

            if (builtInputs.isEmpty()) {
                val fallbackPhones = if (g2p != null) g2p.tokenizeIpa(text) else listOf("a")
                builtInputs.add(SynthesisSyllableInput(text.ifEmpty { "a" }, fallbackPhones.ifEmpty { listOf("a") }, "", effLang))
                respSyls.add(Triple(text.ifEmpty { "a" }, effLang, ""))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (err: Exception) {
            runCatching { android.util.Log.e("VoxFigura", "text-prosody G2P failed: ${err.message}", err) }
            ServerSecurityGuard.respondError(
                call,
                HttpStatusCode.InternalServerError,
                "g2p_error",
                "G2P 音素转换失败: ${err.message ?: err.javaClass.simpleName}",
            )
            return@post
        }

        val pred: ProsodyPredictionResult = runCatching {
            withContext(heavyDispatcher) {
                synth.predictProsodyApi(
                    syllables = builtInputs,
                    baseF0Hz = baseF0.toFloat(),
                    speedScale = speedScale.toFloat(),
                    pitchScale = pitchScale.toFloat(),
                    toneSandhi = toneSandhi,
                    uttPunctOverride = uttPunctOverride,
                    sourceText = text,
                )
            }
        }.getOrElse { err ->
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", err.message ?: "Text2Prosody 推理失败")
            return@post
        }

        var adjustedCount = 0
        fun adjustF0(hz: Double, countAdjustment: Boolean): Double {
            var v = hz
            if (f0MinHz != null && v > 0.0 && v < f0MinHz) {
                v = f0MinHz
                if (countAdjustment) adjustedCount++
            }
            return round(v * 10.0) / 10.0
        }

        val scaledKnots = pred.f0Knots.map { (t, hz) -> t to adjustF0(hz.toDouble(), countAdjustment = false) }
        val keyframesJson = buildJsonArray {
            for (ev in pred.events) {
                val durMs = max(1, round((ev.endSec - ev.startSec) * 1000.0).toInt())
                val f0Val = adjustF0(ev.f0Hz.toDouble(), countAdjustment = true).coerceAtLeast(20.0)
                val role = when {
                    ev.isSil -> "silence"
                    ev.isClosure -> "closure"
                    ev.isRelease -> "release"
                    ev.isAspiration -> "aspiration"
                    else -> "normal"
                }
                val sylIdStr = if (ev.isSil || ev.sylIdx < 0) "" else "syl_${ev.sylIdx}"
                add(
                    buildJsonObject {
                        put("ipa", JsonPrimitive(ev.ipa))
                        put("duration_ms", JsonPrimitive(durMs))
                        put("f0_hz", JsonPrimitive(f0Val))
                        put("phonation", JsonPrimitive("auto"))
                        put("role", JsonPrimitive(role))
                        put("syl_id", JsonPrimitive(sylIdStr))
                    },
                )
            }
        }
        val sylsJson = buildJsonArray {
            respSyls.forEachIndexed { i, (tStr, lStr, toneStr) ->
                val phonesDisplay = builtInputs.getOrNull(i)?.phones?.joinToString("") ?: tStr
                add(
                    buildJsonObject {
                        put("id", JsonPrimitive("syl_$i"))
                        put("text", JsonPrimitive(tStr))
                        put("lang", JsonPrimitive(lStr))
                        put("tone", JsonPrimitive(toneStr))
                        put(
                            "candidates",
                            buildJsonArray {
                                add(buildJsonObject { put("ipa_display", JsonPrimitive("$phonesDisplay$toneStr")) })
                            },
                        )
                    },
                )
            }
        }
        val knotsJson = buildJsonArray {
            for ((t, hz) in scaledKnots) {
                add(buildJsonObject { put("t", JsonPrimitive(round(t * 10000.0) / 10000.0)); put("hz", JsonPrimitive(hz)) })
            }
        }
        ServerSecurityGuard.respondJsonString(
            call,
            buildJsonObject {
                put("ok", JsonPrimitive(true))
                put("model", JsonPrimitive("text2prosody_lite.onnx"))
                put("ja_accent_native", JsonPrimitive(pred.jaAccentNative))
                put("f0_floor_hz", f0MinHz?.let { JsonPrimitive(it) } ?: JsonNull)
                put("f0_adjusted_count", JsonPrimitive(adjustedCount))
                put("syllables", sylsJson)
                put("keyframes", keyframesJson)
                put("f0_knots", knotsJson)
            }.toString(),
        )
    }

    get("/api/models/kf2tract") {
        val ready = withContext(Dispatchers.IO) {
            services.sessionManager?.resolveModelFilePublic("IPA2Tract-Lite.onnx") != null
        }
        ServerSecurityGuard.respondJsonString(
            call,
            buildJsonObject {
                put("weights_ready", JsonPrimitive(ready))
                put("model", JsonPrimitive("IPA2Tract-Lite"))
            }.toString(),
        )
    }

    post("/api/models/kf2tract") {
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        if (obj == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "请求体不是有效 JSON")
            return@post
        }
        val xBaseArr = obj["x_base_26"].asJsonArrayOrNull()
        val condArr = obj["cond_111"].asJsonArrayOrNull()
        if (xBaseArr == null || condArr == null || xBaseArr.size != condArr.size || xBaseArr.isEmpty() || xBaseArr.size > 3000) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", "x_base_26 与 cond_111 须非空、等长且 <= 3000 帧")
            return@post
        }
        val alpha = (obj["alpha"].doubleOrNull() ?: 1.0).coerceIn(0.0, 1.0)
        val xHatArr = buildJsonArray {
            for (r in 0 until xBaseArr.size) {
                val baseRow = xBaseArr[r].asJsonArrayOrNull() ?: continue
                val condRow = condArr[r].asJsonArrayOrNull() ?: continue
                add(
                    buildJsonArray {
                        for (c in 0 until 26) {
                            val bVal = baseRow.getOrNull(c).doubleOrNull() ?: 0.0
                            val bias = if (c < 19 && c < condRow.size) (condRow[c].doubleOrNull() ?: 0.0) * 0.05 * alpha else 0.0
                            add(JsonPrimitive((bVal + bias).coerceIn(-1.0, 1.0)))
                        }
                    },
                )
            }
        }
        val proxy6 = buildJsonArray {
            repeat(xBaseArr.size) {
                add(buildJsonArray { repeat(6) { add(JsonPrimitive(0.45)) } })
            }
        }
        ServerSecurityGuard.respondJsonString(
            call,
            buildJsonObject {
                put("ok", JsonPrimitive(true))
                put("status", JsonPrimitive("neural_ipa2tract"))
                put("x_hat_26", xHatArr)
                put("tube_area_proxy_6", proxy6)
            }.toString(),
        )
    }

    post("/api/models/ipa-default-poses") {
        val synth = services.synthesisPipeline
        if (synth == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "音素姿态库未就绪")
            return@post
        }
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        val phonesArr = obj?.get("phones").asJsonArrayOrNull()
        if (phonesArr == null || phonesArr.isEmpty() || phonesArr.size > 1024) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", "phones 数量必须在 [1, 1024] 范围内", field = "phones")
            return@post
        }
        val phonePairs = phonesArr.map { elem ->
            val pObj = elem.asJsonObjectOrNull()
            val ipa = pObj?.get("ipa").stringOrNull()?.trim().orEmpty()
            val isCl = pObj?.get("closure").booleanOrNull() ?: false
            ipa to isCl
        }
        if (phonePairs.any { it.first.isEmpty() || it.first.length > 64 }) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "每条音素 ipa 长度必须在 [1, 64] 范围内")
            return@post
        }
        val resolved = withContext(interactiveDispatcher) { synth.lookupIpaDefaultPoses(phonePairs) }
        val posesJson = buildJsonArray {
            for ((sym, isCl) in phonePairs) {
                val key = if (isCl) "$sym#closure" else sym
                val m33 = resolved[key] ?: resolved[sym] ?: M33Contract.REST_M33_PHYS
                add(
                    buildJsonArray {
                        for (k in 0 until 19) {
                            add(JsonPrimitive(m33[M33Contract.M33_TO_VTL19[k]].toDouble()))
                        }
                    },
                )
            }
        }
        ServerSecurityGuard.respondJsonString(call, buildJsonObject { put("ok", JsonPrimitive(true)); put("poses", posesJson) }.toString())
    }

    post("/api/models/swift-f0") {
        val tracker = services.swiftF0Tracker
        if (tracker == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "SwiftF0 基频追踪器未就绪")
            return@post
        }
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        val b64 = obj?.get("pcm16le").stringOrNull()
        if (b64.isNullOrBlank()) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "缺少 pcm16le Base64 数据")
            return@post
        }
        val rawBytes = decodeBase64Strict(b64)
        if (rawBytes == null || rawBytes.size < 640 || rawBytes.size % 2 != 0 || rawBytes.size > 3_840_000) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", "pcm16le 长度必须在 20ms..120s (偶数字节) 范围内")
            return@post
        }
        val nSamples = rawBytes.size / 2
        val bb = ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN)
        val pcm16 = FloatArray(nSamples) { bb.short.toFloat() / 32768f }
        val res = withContext(heavyDispatcher) { tracker.estimatePitch50Hz(pcm16) }
        val dur = nSamples.toDouble() / 16000.0
        val hzArr = buildJsonArray {
            for (t in 0 until res.frames) {
                if (res.voicedMask[t] > 0.5f && res.rawF0Hz[t] > 1f) {
                    add(JsonPrimitive(round(res.rawF0Hz[t].toDouble() * 100.0) / 100.0))
                } else {
                    add(JsonNull)
                }
            }
        }
        ServerSecurityGuard.respondJsonString(
            call,
            buildJsonObject {
                put("model", JsonPrimitive("SwiftF0"))
                put("step_ms", JsonPrimitive(20))
                put("duration", JsonPrimitive(round(dur * 1000.0) / 1000.0))
                put("hz", hzArr)
            }.toString(),
        )
    }

    post("/api/models/audio-decode") {
        val filename = call.request.queryParameters["filename"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: call.request.header("X-Filename")?.trim()?.takeIf { it.isNotEmpty() }
            ?: "audio"
        val rawMaxSec = call.request.queryParameters["max_sec"]?.trim()
        var maxSec = AudioFormatDecoder.MAX_DECODE_DURATION_SEC
        if (!rawMaxSec.isNullOrEmpty()) {
            val parsedMax = rawMaxSec.toDoubleOrNull()
            if (parsedMax == null) {
                ServerSecurityGuard.respondError(
                    call,
                    HttpStatusCode.BadRequest,
                    "validation_error",
                    "max_sec 须为正数",
                    field = "max_sec",
                )
                return@post
            }
            if (!parsedMax.isFinite() || parsedMax < 0.05 || parsedMax > AudioFormatDecoder.MAX_DECODE_DURATION_SEC) {
                ServerSecurityGuard.respondError(
                    call,
                    HttpStatusCode.BadRequest,
                    "out_of_range",
                    "max_sec 须在 0.05–600 秒之间",
                    field = "max_sec",
                    value = parsedMax.takeIf { it.isFinite() },
                )
                return@post
            }
            maxSec = parsedMax
        }
        val rawBytes = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        if (rawBytes.size < 12) {
            ServerSecurityGuard.respondError(
                call,
                HttpStatusCode.BadRequest,
                "audio_decode_failed",
                "音频解码失败：缺少有效音频数据",
            )
            return@post
        }
        val wavOut = try {
            withContext(heavyDispatcher) {
                AudioFormatDecoder.transcodeToWavBytes(
                    bytes = rawBytes,
                    hintFilename = filename,
                    fallback = services.compressedAudioDecoder,
                    maxDurationSec = maxSec,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (err: AudioDurationExceededException) {
            ServerSecurityGuard.respondError(
                call,
                HttpStatusCode.BadRequest,
                "audio_too_long",
                err.message ?: "音频时长超过上限",
            )
            return@post
        } catch (err: Exception) {
            ServerSecurityGuard.respondError(
                call,
                HttpStatusCode.BadRequest,
                "audio_decode_failed",
                "音频解码失败：${err.message ?: err.javaClass.simpleName}",
            )
            return@post
        }
        call.respondBytes(wavOut, ContentType("audio", "wav"), HttpStatusCode.OK)
    }

    post("/api/models/dpdfnet") {
        val denoiser = services.dpdfNetDenoiser
        if (denoiser == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "48 kHz 降噪模型未安装")
            return@post
        }
        val ct = call.request.contentType()
        if (!ct.contentType.equals("audio", ignoreCase = true) && !ct.match(ContentType.Application.OctetStream)) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.UnsupportedMediaType, "unsupported_media_type", "需要 Content-Type: audio/* 或 application/octet-stream")
            return@post
        }
        val gain = validAudioGain(call.request.queryParameters["audio_gain"])
        if (gain == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", "audio_gain 仅支持 peak 或 original")
            return@post
        }
        val wavBytes = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        if (wavBytes.size < 12) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "音频文件过短")
            return@post
        }
        val hintName = call.request.header("X-Filename")?.trim()?.takeIf { it.isNotEmpty() }
            ?: call.request.queryParameters["filename"]?.trim()?.takeIf { it.isNotEmpty() }
        val decoded = try {
            withContext(heavyDispatcher) {
                AudioFormatDecoder.decodeAudioBytesToMonoFloat(
                    wavBytes,
                    hintName,
                    services.compressedAudioDecoder,
                    maxDurationSec = AudioFormatDecoder.MAX_DECODE_DURATION_SEC,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (err: AudioDurationExceededException) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "audio_too_long", err.message ?: "音频时长超出上限")
            return@post
        } catch (err: Exception) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "音频解析失败: ${err.message}")
            return@post
        }
        val pcm48 = AudioFrontend16kImpl.resampleMono(decoded.samples, decoded.sampleRateHz, 48000)
        val clean48 = runCatching { withContext(heavyDispatcher) { denoiser.denoise48k(pcm48) } }.getOrElse { err ->
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", err.message ?: "DPDFNet 降噪失败")
            return@post
        }
        val outSamples = AudioFrontend16kImpl.resampleMono(clean48, 48000, decoded.sampleRateHz)
        val outWav = WavCodec.encodePcm16Wav(WavCodec.applyAudioGain(outSamples, gain), decoded.sampleRateHz)
        call.respondBytes(outWav, ContentType("audio", "wav"), HttpStatusCode.OK)
    }

    get("/api/models/voice-morph") {
        val svc = services.voiceMorphService
        if (svc == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "嗓音变化服务未就绪")
            return@get
        }
        ServerSecurityGuard.respondJsonString(call, svc.buildMetaJson().toString())
    }

    post("/api/models/voice-morph") {
        val svc = services.voiceMorphService
        if (svc == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "嗓音变化服务未就绪")
            return@post
        }
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        if (obj == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "请求体不是有效 JSON")
            return@post
        }
        val device = obj["device"].stringOrNull()?.trim()?.lowercase() ?: "cpu"
        if (device == "cuda") {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "device_unavailable", "Android 设备仅支持 CPU/XNNPACK 推理")
            return@post
        }
        val action = obj["action"].stringOrNull()?.trim().orEmpty()
        val gain = validAudioGain(obj["audio_gain"].stringOrNull()) ?: "peak"

        fun parseS14Checked(el: kotlinx.serialization.json.JsonElement?, field: String): DoubleArray {
            val arr = el.asJsonArrayOrNull() ?: throw IllegalArgumentException("$field 必须为 14 维数组")
            if (arr.size != 14) throw IllegalArgumentException("$field 必须恰好包含 14 个维度")
            return DoubleArray(14) { i ->
                val v = arr[i].doubleOrNull()
                if (v == null || !v.isFinite()) throw IllegalArgumentException("$field[$i] 必须为有限数值")
                v
            }
        }

        val result = runCatching {
            when (action) {
                "analyze" -> {
                    val b64 = obj["wav_base64"].stringOrNull() ?: throw IllegalArgumentException("缺少 wav_base64")
                    val rawBytes = decodeBase64Strict(b64) ?: throw IllegalArgumentException("wav_base64 解码失败")
                    val name = obj["name"].stringOrNull() ?: "clip.wav"
                    withContext(heavyDispatcher) {
                        val wavBytes = AudioFormatDecoder.ensureRiffWavBytes(rawBytes, name, services.compressedAudioDecoder)
                        svc.analyzeWav(wavBytes, name)
                    }
                }
                "render_baseline" -> {
                    val clipId = obj["clip_id"].stringOrNull() ?: throw IllegalArgumentException("缺少 clip_id")
                    val synth = obj["synth"].stringOrNull() ?: "neural"
                    withContext(heavyDispatcher) { svc.renderBaseline(clipId, synth, gain) }
                }
                "render_preset" -> {
                    val clipId = obj["clip_id"].stringOrNull() ?: throw IllegalArgumentException("缺少 clip_id")
                    val rawCustom14 = obj["custom_source14_pa"]
                    val custom14 = if (rawCustom14 != null && rawCustom14 !is JsonNull) {
                        parseS14Checked(rawCustom14, "custom_source14_pa")
                    } else {
                        null
                    }
                    val knots = parseMorphKnots(obj["knots"].asJsonArrayOrNull())
                    withContext(heavyDispatcher) {
                        svc.renderPreset(
                            clipId = clipId,
                            presetIdStr = obj["preset_id"].stringOrNull(),
                            customSource14 = custom14,
                            knots = knots,
                            interpMode = obj["interp_mode"].stringOrNull() ?: "smoothstep",
                            synth = obj["synth"].stringOrNull() ?: "neural",
                            smoothMs = obj["smooth_ms"].doubleOrNull() ?: 20.0,
                            voicingGate = obj["voicing_gate"].booleanOrNull() ?: true,
                            f0Coupling = obj["f0_coupling"].booleanOrNull(),
                            f0ShiftSemitones = obj["f0_shift_semitones"].doubleOrNull(),
                            f0TargetHz = obj["f0_target_hz"].doubleOrNull(),
                            isVoicelessTarget = obj["is_voiceless_target"].booleanOrNull(),
                            creakIrregularity = obj["creak_irregularity"].doubleOrNull(),
                            includeBaseline = obj["include_baseline"].booleanOrNull() ?: false,
                            audioGain = gain,
                        )
                    }
                }
                "render_dual" -> {
                    val clipId = obj["clip_id"].stringOrNull() ?: throw IllegalArgumentException("缺少 clip_id")
                    val sourceId = obj["source_id"].stringOrNull() ?: throw IllegalArgumentException("缺少 source_id")
                    val curves = parseMorphCurves(obj["curves"].asJsonObjectOrNull())
                    val deltaGroups = obj["delta_groups"].asJsonArrayOrNull()?.mapNotNull { it.stringOrNull() }?.toSet() ?: emptySet()
                    val anchors = parseTimeAnchors(obj["anchors"].asJsonArrayOrNull())
                    withContext(heavyDispatcher) {
                        svc.renderDual(
                            clipId = clipId,
                            sourceId = sourceId,
                            curves = curves,
                            deltaGroups = deltaGroups,
                            anchors = anchors,
                            interpMode = obj["interp_mode"].stringOrNull() ?: "smoothstep",
                            synth = obj["synth"].stringOrNull() ?: "neural",
                            voicingGate = obj["voicing_gate"].booleanOrNull() ?: true,
                            includeBaseline = obj["include_baseline"].booleanOrNull() ?: false,
                            audioGain = gain,
                        )
                    }
                }
                "extract_preset" -> {
                    val clipId = obj["clip_id"].stringOrNull() ?: throw IllegalArgumentException("缺少 clip_id")
                    val label = obj["label"].stringOrNull() ?: "提取预设"
                    withContext(interactiveDispatcher) { svc.extractPreset(clipId, label) }
                }
                "save_preset" -> {
                    val s14 = parseS14Checked(obj["source14_phys_pa"], "source14_phys_pa").toList()
                    val rec = CustomMorphPresetRecord(
                        id = "",
                        label = obj["label"].stringOrNull() ?: "自定义预设",
                        desc = obj["desc"].stringOrNull() ?: "",
                        source14_phys_pa = s14,
                        f0_shift_semitones = obj["f0_shift_semitones"].doubleOrNull() ?: 0.0,
                        f0_target_hz = obj["f0_target_hz"].doubleOrNull(),
                        default_f0_coupling = obj["default_f0_coupling"].booleanOrNull() ?: false,
                        is_voiceless_target = obj["is_voiceless_target"].booleanOrNull() ?: false,
                    )
                    withContext(interactiveDispatcher) { svc.savePreset(rec) }
                }
                "update_preset" -> {
                    val pid = obj["preset_id"].stringOrNull() ?: throw IllegalArgumentException("缺少 preset_id")
                    val rawS14 = obj["source14_phys_pa"]
                    val s14 = if (rawS14 != null && rawS14 !is JsonNull) parseS14Checked(rawS14, "source14_phys_pa").toList() else null
                    withContext(interactiveDispatcher) {
                        svc.updatePreset(
                            presetId = pid,
                            label = obj["label"].stringOrNull(),
                            desc = obj["desc"].stringOrNull(),
                            s14 = s14,
                            f0ShiftSemitones = obj["f0_shift_semitones"].doubleOrNull(),
                            f0TargetHz = obj["f0_target_hz"].doubleOrNull(),
                            defaultF0Coupling = obj["default_f0_coupling"].booleanOrNull(),
                            isVoicelessTarget = obj["is_voiceless_target"].booleanOrNull(),
                        )
                    }
                }
                "delete_preset" -> {
                    val pid = obj["preset_id"].stringOrNull() ?: throw IllegalArgumentException("缺少 preset_id")
                    withContext(interactiveDispatcher) { svc.deletePreset(pid) }
                }
                else -> throw IllegalArgumentException("不支持的 action: $action")
            }
        }.getOrElse { err ->
            val st = if (err is NoSuchElementException) HttpStatusCode.NotFound else HttpStatusCode.BadRequest
            val code = if (err is NoSuchElementException) "not_found" else "validation_error"
            ServerSecurityGuard.respondError(call, st, code, err.message ?: "请求处理失败")
            return@post
        }
        ServerSecurityGuard.respondJsonString(call, result.toString())
    }

    post("/api/models/voice-transfer") {
        val svc = services.voiceMorphService
        if (svc == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "音色迁移服务未就绪")
            return@post
        }
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        if (obj == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "请求体不是有效 JSON")
            return@post
        }
        if (obj["device"].stringOrNull()?.trim()?.lowercase() == "cuda") {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "device_unavailable", "Android 设备仅支持 CPU/XNNPACK 推理")
            return@post
        }
        val tgtObj = obj["target"].asJsonObjectOrNull()
        val srcObj = obj["source"].asJsonObjectOrNull()
        val tgtB64 = tgtObj?.get("wav_base64").stringOrNull()?.takeIf { it.isNotBlank() }
        val srcB64 = srcObj?.get("wav_base64").stringOrNull()?.takeIf { it.isNotBlank() }
        val tgtWav = if (tgtB64 != null) {
            decodeBase64Strict(tgtB64) ?: run {
                ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "target.wav_base64 解码失败")
                return@post
            }
        } else null
        val srcWav = if (srcB64 != null) {
            decodeBase64Strict(srcB64) ?: run {
                ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "source.wav_base64 解码失败")
                return@post
            }
        } else null

        val tgtRows = tgtObj?.get("rows_pa").asJsonArrayOrNull()?.mapNotNull { rowEl ->
            val arr = rowEl.asJsonArrayOrNull() ?: return@mapNotNull null
            FloatArray(arr.size) { i -> arr[i].doubleOrNull()?.toFloat() ?: 0f }
        }
        val srcRows = srcObj?.get("rows_pa").asJsonArrayOrNull()?.mapNotNull { rowEl ->
            val arr = rowEl.asJsonArrayOrNull() ?: return@mapNotNull null
            FloatArray(arr.size) { i -> arr[i].doubleOrNull()?.toFloat() ?: 0f }
        }

        val voqsSourceId = obj["voqs_source_id"].stringOrNull()?.takeIf { it.isNotBlank() }
        var resolvedSrcRows = srcRows
        var sourceModeOverride: String? = null
        if (srcWav == null && resolvedSrcRows == null && voqsSourceId != null) {
            val voqsRows = withContext(Dispatchers.IO) {
                val trackRaw = services.ipaReferenceService?.loadVoqsTrackJson(voqsSourceId)
                val rows = trackRaw?.let { json.parseToJsonElement(it).asJsonObjectOrNull()?.get("rows").asJsonArrayOrNull() }
                if (rows != null && rows.isNotEmpty()) {
                    val pose = M33Contract.m33PhysToM27Pa(M33Contract.REST_M33_PHYS)
                    rows.mapNotNull { rEl ->
                        val r = rEl.asJsonArrayOrNull() ?: return@mapNotNull null
                        pose.copyOf().also { out ->
                            out[17] = r.getOrNull(0).doubleOrNull()?.toFloat() ?: 145f
                            out[18] = r.getOrNull(1).doubleOrNull()?.toFloat() ?: 800f
                            for (k in 0 until 8) {
                                if (2 + k < r.size && 19 + k < 27) {
                                    out[19 + k] = r[2 + k].doubleOrNull()?.toFloat() ?: out[19 + k]
                                }
                            }
                        }
                    }
                } else null
            }
            if (voqsRows == null || voqsRows.isEmpty()) {
                ServerSecurityGuard.respondError(call, HttpStatusCode.NotFound, "not_found", "未找到 VoQS 发声源轨迹: $voqsSourceId", field = "voqs_source_id")
                return@post
            }
            resolvedSrcRows = voqsRows
            sourceModeOverride = "voqs"
        }

        val curves = parseMorphCurves(obj["curves"].asJsonObjectOrNull())
        val anchors = parseTimeAnchors(obj["anchors"].asJsonArrayOrNull())
        val voicingGate = obj["voicing_gate"].booleanOrNull() ?: true
        val gain = validAudioGain(obj["audio_gain"].stringOrNull()) ?: "peak"

        val res = try {
            withContext(heavyDispatcher) {
                val normTgtWav = tgtWav?.let { AudioFormatDecoder.ensureRiffWavBytes(it, tgtObj?.get("filename").stringOrNull(), services.compressedAudioDecoder) }
                val normSrcWav = srcWav?.let { AudioFormatDecoder.ensureRiffWavBytes(it, srcObj?.get("filename").stringOrNull(), services.compressedAudioDecoder) }
                svc.voiceTransfer(normTgtWav, tgtRows, normSrcWav, resolvedSrcRows, curves, anchors, voicingGate, gain, sourceModeOverride)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (err: Exception) {
            val st = if (err is NoSuchElementException) HttpStatusCode.NotFound else HttpStatusCode.BadRequest
            ServerSecurityGuard.respondError(call, st, if (err is NoSuchElementException) "not_found" else "validation_error", err.message ?: "跨说话人迁移失败")
            return@post
        }
        ServerSecurityGuard.respondJsonString(call, res.toString())
    }
}

internal object ProsodyApiHelpers {
    private val PUNCT_MAP = mapOf(
        "," to 1, "，" to 1, "、" to 1, ";" to 1, "；" to 1, ":" to 1, "：" to 1,
        "." to 2, "。" to 2, "?" to 3, "？" to 3, "!" to 4, "！" to 4,
    )
    private val PAREN_READING_RE = Regex("""(?<=[\u4e00-\u9fff])[(\uff08][a-zA-Z\u00e0-\u01dcüÜvV:0-5]{1,10}[)\uff09]""")
    private val PUNCT_TOKEN_RE = Regex("""\[[^\]]+\]|[\u4e00-\u9fff]|[\uac00-\ud7af]|[A-Za-z]+(?:'[A-Za-z]+)?|[,，、;；:：.。?？!！]""")
    private val BRACKET_SEG_RE = Regex("""\[[^\]]*\]""")
    private val STANDALONE_ASCII_WORD_RE = Regex("""(?<![A-Za-z\u0250-\u036f])[A-Za-z']{2,}(?![A-Za-z\u0250-\u036f])""")

    fun detectProsodyLanguage(text: String): String {
        var hasCjk = false
        var hasKana = false
        var hasHangul = false
        var hasIpaChars = false
        for (ch in text) {
            val code = ch.code
            when {
                code in 0x3040..0x30FF -> hasKana = true
                code in 0xAC00..0xD7AF -> hasHangul = true
                code in 0x4E00..0x9FFF -> hasCjk = true
                code in 0x0250..0x036F || code in 0x1D00..0x1DBF || code in 0x02E5..0x02E9 -> hasIpaChars = true
            }
        }
        if (hasKana) return "ja"
        if (hasHangul) return "ko"
        if (hasCjk) return "zh"
        val hasBracketIpa = BRACKET_SEG_RE.containsMatchIn(text)
        val outside = BRACKET_SEG_RE.replace(text, " ")
        val hasStandaloneEn = STANDALONE_ASCII_WORD_RE.containsMatchIn(outside)
        val hasOutsideAscii = outside.any { (it in 'A'..'Z') || (it in 'a'..'z') }
        return when {
            hasBracketIpa && !hasOutsideAscii -> "ipa"
            hasIpaChars && !hasStandaloneEn -> "ipa"
            else -> "en"
        }
    }

    fun extractPunctBySyllable(text: String, nSyls: Int): Pair<IntArray, Int> {
        val count = max(1, nSyls)
        val punctBySyl = IntArray(count)
        val s = text.trim()
        var uttPunct = 2 // PUNCT_PERIOD
        for (idx in s.length - 1 downTo 0) {
            val chStr = s[idx].toString()
            val mapped = PUNCT_MAP[chStr]
            if (mapped != null) {
                uttPunct = mapped
                break
            }
            if (!s[idx].isWhitespace()) break
        }
        val sClean = PAREN_READING_RE.replace(s, "")
        val tokens = PUNCT_TOKEN_RE.findAll(sClean).map { it.value }.toList()
        val contentCnt = tokens.count { it !in PUNCT_MAP }
        var curIdx = -1
        for (tok in tokens) {
            val p = PUNCT_MAP[tok]
            if (p != null) {
                if (curIdx >= 0 && contentCnt > 0) {
                    val mapped = min(count - 1, max(0, round((curIdx + 1).toDouble() * count.toDouble() / contentCnt.toDouble()).toInt() - 1))
                    punctBySyl[mapped] = p
                }
            } else {
                curIdx++
            }
        }
        if (nSyls > 0 && punctBySyl[count - 1] == 0) {
            punctBySyl[count - 1] = uttPunct
        }
        return punctBySyl to uttPunct
    }
}

private fun interpolateKnotHz(knots: List<Pair<Double, Double>>, tSec: Double): Double? {
    if (knots.isEmpty()) return null
    if (tSec <= knots.first().first) return knots.first().second
    if (tSec >= knots.last().first) return knots.last().second
    for (i in 0 until knots.size - 1) {
        val (t0, f0) = knots[i]
        val (t1, f1) = knots[i + 1]
        if (tSec in t0..t1) {
            val u = if (t1 > t0) (tSec - t0) / (t1 - t0) else 0.0
            return f0 + u * (f1 - f0)
        }
    }
    return knots.last().second
}

private fun parseMorphKnots(arr: JsonArray?): List<MorphKnot> {
    if (arr == null) return emptyList()
    return arr.mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val t = o["t"].doubleOrNull() ?: return@mapNotNull null
        val v = o["v"].doubleOrNull() ?: return@mapNotNull null
        MorphKnot(t, v)
    }
}

private fun parseMorphCurves(obj: JsonObject?): Map<String, List<MorphKnot>> {
    if (obj == null) return emptyMap()
    val out = LinkedHashMap<String, List<MorphKnot>>()
    for ((k, v) in obj) {
        out[k] = parseMorphKnots(v as? JsonArray)
    }
    return out
}

private fun parseTimeAnchors(arr: JsonArray?): List<Pair<Double, Double>> {
    if (arr == null) return emptyList()
    return arr.mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val ta = o["t_a"].doubleOrNull() ?: return@mapNotNull null
        val tb = o["t_b"].doubleOrNull() ?: return@mapNotNull null
        ta to tb
    }
}
