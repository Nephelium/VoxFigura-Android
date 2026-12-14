package com.voxfigura.android.core.server

import com.voxfigura.android.core.engine.EngineSessionManager
import com.voxfigura.android.core.engine.WavCodec
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.header
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * Registers `/api/health`, zero-error-toast desktop compatibility shims (`/api/app/...`, `/api/ai/...`,
 * `/api/portable/cache`, `/api/studio/...`, `/api/explore/...`), and `/api/android/export-temp`.
 */
internal fun Route.registerAuxiliaryAndBridgeRoutes(
    sessionManager: EngineSessionManager?,
    cacheDir: File,
    @Suppress("UNUSED_PARAMETER") appVersionName: String,
    portProvider: () -> Int,
    compressedAudioDecoder: CompressedAudioDecoder? = null,
) {
    val jsonParser = Json { ignoreUnknownKeys = true }

    get("/api/health") {
        val diag = runCatching { sessionManager?.diagnosticInfo() }.getOrNull()
        val nativeReady = diag?.nativeDspAvailable ?: false
        val tractAvail = sessionManager?.isSlotAvailableFast("Vox2Tract-Lite.onnx") ?: false
        val alignAvail = sessionManager?.isSlotAvailableFast("Vox2Align-Lite.onnx") ?: false
        val vocoderAvail = sessionManager?.isSlotAvailableFast("Tract2Vox-Lite.onnx") ?: false
        val payload = buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("service", JsonPrimitive("voxfigura-android-engine"))
            put("engine_url", JsonPrimitive("http://127.0.0.1:${portProvider()}"))
            put(
                "vtl",
                buildJsonObject {
                    put("ready", JsonPrimitive(nativeReady))
                    put("loaded_speakers", buildJsonArray { add(JsonPrimitive("JD2")); add(JsonPrimitive("W02")); add(JsonPrimitive("M01")) })
                    put("resource_dir", JsonPrimitive("android-assets://voxfigura/anatomy"))
                    put("dll_exists", JsonPrimitive(nativeReady))
                },
            )
            put(
                "m27",
                buildJsonObject {
                    put("tt3_root_exists", JsonPrimitive(tractAvail || alignAvail || vocoderAvail))
                    put("stage4_ready", JsonPrimitive(tractAvail && alignAvail))
                    put("alignment_model", JsonPrimitive("Vox2Align-Lite v2"))
                    put("stage5_ready", JsonPrimitive(vocoderAvail))
                    put("default_voice_profile", JsonPrimitive("default-male.spk.json"))
                    put("default_voice_ready", JsonPrimitive(vocoderAvail))
                    put("cuda_available", JsonPrimitive(false))
                    put("runtime", JsonPrimitive("onnxruntime-android"))
                    put("loaded_device", JsonPrimitive("cpu"))
                    put("stage5_loaded_device", JsonPrimitive("cpu"))
                    put(
                        "checkpoints",
                        buildJsonObject {
                            put("pr_encoder", JsonPrimitive(tractAvail))
                            put("motor_natural", JsonPrimitive(alignAvail))
                            put("neural_synth", JsonPrimitive(vocoderAvail))
                        },
                    )
                },
            )
            put("speech_to_text", buildJsonObject { put("ready", JsonPrimitive(false)); put("enabled", JsonPrimitive(false)) })
            put(
                "reserved_slots",
                buildJsonObject {
                    put("kf2tract", buildJsonObject { put("status", JsonPrimitive("local_lite")); put("model", JsonPrimitive("IPA2Tract-Lite")) })
                    put("browser_light_m27", buildJsonObject { put("status", JsonPrimitive("local_lite")); put("endpoint", JsonPrimitive("/m27/reconstruct")) })
                    put("speaker", buildJsonObject { put("status", JsonPrimitive("ready_zero_shot_vc")); put("default_profile", JsonPrimitive("jingjing-lecture")); put("custom_weights", JsonPrimitive("untrained_slot")) })
                },
            )
        }.toString()
        ServerSecurityGuard.respondJsonString(call, payload)
    }

    get("/api/app/announcements") {
        val payload = buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("source", JsonPrimitive("local-android"))
            put(
                "manifest",
                buildJsonObject {
                    put("schema", JsonPrimitive("voxfigura-announcements/1"))
                    put("items", buildJsonArray {})
                },
            )
        }.toString()
        ServerSecurityGuard.respondJsonString(call, payload)
    }

    get("/api/app/update-check") {
        // 内嵌网页包包含编译期写入的 APP_VERSION（桌面版 UpdateModal.vue）。
        // Android 端版本检查与 APK 更新已统一由原生 AppUpdateManager / AppUpdateSheet 接管；
        // 这里固定返回 "0.0.0"，确保 compareSemver("0.0.0", APP_VERSION) 恒为负，防止网页弹窗误触发或拉取桌面清单。
        val payload = buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("source", JsonPrimitive("local-android"))
            put("channel_source", JsonPrimitive("server"))
            put("region", JsonPrimitive("unknown"))
            put("source_mode", JsonPrimitive("auto"))
            put(
                "manifest",
                buildJsonObject {
                    put("schema", JsonPrimitive("voxfigura/update-manifest"))
                    put(
                        "channels",
                        buildJsonObject {
                            put("public", buildJsonObject { put("version", JsonPrimitive("0.0.0")) })
                            put("hackathon", buildJsonObject { put("version", JsonPrimitive("0.0.0")) })
                        },
                    )
                },
            )
        }.toString()
        ServerSecurityGuard.respondJsonString(call, payload)
    }

    get("/api/ai/status") {
        val payload = buildJsonObject {
            put("ok", JsonPrimitive(true))
            put(
                "hosted",
                buildJsonObject {
                    put("available", JsonPrimitive(false))
                    put("providerName", JsonPrimitive("DeepSeek"))
                    put("model", JsonPrimitive("deepseek-flash"))
                    put("limit", JsonPrimitive(0))
                    put("used", JsonPrimitive(0))
                    put("remaining", JsonPrimitive(0))
                    put("day", JsonPrimitive(""))
                },
            )
        }.toString()
        ServerSecurityGuard.respondJsonString(call, payload)
    }

    post("/api/ai/chat") {
        val byokKey = call.request.header("x-llm-byok-key")?.trim().orEmpty()
        val byokBase = call.request.header("x-llm-byok-base-url")?.trim().orEmpty()
        if (byokKey.isEmpty() || byokBase.isEmpty()) {
            ServerSecurityGuard.respondError(
                call,
                HttpStatusCode.BadRequest,
                "validation_error",
                "请先在 AI 设置中填写服务地址、模型名称与 API Key",
            )
            return@post
        }
        val body = ServerSecurityGuard.readLimitedBodyBytes(call, 20L * 1024L * 1024L) ?: return@post
        val _unusedLen = body.size
        ServerSecurityGuard.respondError(
            call,
            HttpStatusCode.BadGateway,
            "device_unavailable",
            "离线本地引擎模式请直接使用内置语音学分析，外部模型请求暂未启用",
        )
    }

    post("/api/ai/deepseek-asr") {
        val byokKey = call.request.header("x-llm-byok-key")?.trim().orEmpty()
        if (byokKey.isEmpty()) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "请先填写 DeepSeek API Key")
            return@post
        }
        ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "device_unavailable", "Android 端暂不支持云端 DeepSeek ASR 转发")
    }

    get("/api/portable/cache") {
        val freeBytes = withContext(Dispatchers.IO) { runCatching { cacheDir.usableSpace }.getOrDefault(0L) }
        val payload = buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("portable", JsonPrimitive(false))
            put("configPath", JsonPrimitive(""))
            put("defaultCacheRoot", JsonPrimitive(cacheDir.absolutePath))
            put("cacheRoot", JsonPrimitive(cacheDir.absolutePath))
            put("configuredCacheRoot", JsonPrimitive(""))
            put("knownCacheRoots", buildJsonArray {})
            put("autoCleanPolicy", JsonPrimitive("manual"))
            put("pendingRestart", JsonPrimitive(false))
            put("activeDirName", JsonPrimitive(""))
            put("activeDiskFreeBytes", JsonPrimitive(freeBytes))
            put("totalBytes", JsonPrimitive(0))
            put("cleanableBytes", JsonPrimitive(0))
            put("cleanableCount", JsonPrimitive(0))
            put("cleanableEntries", buildJsonArray {})
            put("foreignCount", JsonPrimitive(0))
            put("foreignBytes", JsonPrimitive(0))
            put("roots", buildJsonArray {})
            put("entries", buildJsonArray {})
            put(
                "asrCache",
                buildJsonObject {
                    put("path", JsonPrimitive(""))
                    put("exists", JsonPrimitive(false))
                    put("sizeBytes", JsonPrimitive(0))
                    put("modelCount", JsonPrimitive(0))
                },
            )
        }.toString()
        ServerSecurityGuard.respondJsonString(call, payload)
    }

    post("/api/portable/cache") {
        ServerSecurityGuard.respondJsonString(call, """{"ok":true,"portable":false}""")
    }

    get("/api/studio/encoder") {
        ServerSecurityGuard.respondJsonString(
            call,
            """{"encoder":"android-browser","encoderLabel":"浏览器原生导出 (WebM / WAV)"}""",
        )
    }

    post("/api/studio/audio") {
        val fmt = call.request.queryParameters["format"]?.trim()?.lowercase() ?: "wav"
        val body = ServerSecurityGuard.readLimitedBodyBytes(call, ServerSecurityGuard.DEFAULT_MAX_BODY_BYTES) ?: return@post
        if (fmt == "wav") {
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
        } else {
            ServerSecurityGuard.respondError(
                call,
                HttpStatusCode.NotImplemented,
                "unsupported_format",
                "Android 端请直接选择 WAV 无损导出；MP3 / FLAC 等服务端转码请前往网页版或桌面 EXE 版使用",
            )
        }
    }

    post("/api/studio/movie") {
        ServerSecurityGuard.respondError(
            call,
            HttpStatusCode.NotImplemented,
            "unsupported_format",
            "Android 端视频导出请切换 WebM 格式；完整 FFmpeg MP4/MOV 成片封装请前往网页版或桌面 EXE 版",
        )
    }

    post("/api/explore/fetch-url") {
        ServerSecurityGuard.readLimitedBodyBytes(call, 32L * 1024L) ?: return@post
        ServerSecurityGuard.respondJsonString(
            call,
            """{"ok":false,"blocked":false,"message":"Android 本地运行模式下暂不支持网页外链抓取，需要在线网页解析可前往网页版或桌面 EXE 版使用"}""",
        )
    }

    post("/api/explore/card-job") {
        ServerSecurityGuard.respondError(
            call,
            HttpStatusCode.NotImplemented,
            "unsupported_format",
            "Android 端暂不支持服务端卡片离线转码，请直接在浏览器画布导出图片，或前往网页版 / 桌面 EXE 版使用",
        )
    }

    // Stream large Blob downloads (e.g. >1.5 MB WAV/WebM/JSON) into cacheDir/exports/<token> for SAF save
    post("/api/android/export-temp") {
        val rawName = call.request.queryParameters["filename"]?.trim().orEmpty().ifEmpty { "voxfigura-export.bin" }
        val safeName = rawName
            .replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1F]"), "_")
            .trim()
            .trimStart('.')
            .take(120)
            .ifEmpty { "voxfigura-export.bin" }
        val rawMime = call.request.queryParameters["mime"]?.trim().orEmpty()
        val mime = rawMime.substringBefore(';').trim().ifEmpty { "application/octet-stream" }
        val token = UUID.randomUUID().toString().replace("-", "").take(16)
        val exportDir = withContext(Dispatchers.IO) {
            File(cacheDir, "exports").apply {
                mkdirs()
                val cutoffMs = System.currentTimeMillis() - 3_600_000L
                listFiles()?.forEach { f ->
                    if (f.isFile && f.lastModified() < cutoffMs) {
                        runCatching { f.delete() }
                    }
                }
            }
        }
        val outFile = File(exportDir, "${token}_$safeName")

        val written = withContext(Dispatchers.IO) {
            FileOutputStream(outFile).use { fos ->
                ServerSecurityGuard.streamLimitedBodyTo(call, fos, ServerSecurityGuard.DEFAULT_MAX_BODY_BYTES)
            }
        }
        if (written == null) {
            withContext(Dispatchers.IO) { runCatching { outFile.delete() } }
            return@post
        }

        val payload = buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("token", JsonPrimitive(token))
            put("filename", JsonPrimitive(safeName))
            put("mimeType", JsonPrimitive(mime))
            put("path", JsonPrimitive(outFile.absolutePath))
            put("bytes", JsonPrimitive(written))
        }.toString()
        ServerSecurityGuard.respondJsonString(call, payload)
    }

    // Also allow small JSON base64 export-temp if preferred
    post("/api/android/export-temp-meta") {
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call, 1024L * 1024L) ?: return@post
        val obj = runCatching { jsonParser.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        val filename = obj?.get("filename").stringOrNull()?.takeIf { it.isNotBlank() } ?: "export.bin"
        val payload = buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("filename", JsonPrimitive(filename))
        }.toString()
        ServerSecurityGuard.respondJsonString(call, payload)
    }
}
