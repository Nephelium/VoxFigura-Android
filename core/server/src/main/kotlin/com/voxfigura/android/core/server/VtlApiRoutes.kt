package com.voxfigura.android.core.server

import com.voxfigura.android.core.domain.ArticulatoryTrack50Hz
import com.voxfigura.android.core.domain.M33Contract
import com.voxfigura.android.core.domain.SpeakerProfile
import com.voxfigura.android.core.domain.VoqsPresetId
import com.voxfigura.android.core.engine.AnnotationSpanInput
import com.voxfigura.android.core.engine.AnnotationTrajectoryRequest
import com.voxfigura.android.core.engine.AudioFrontend16kImpl
import com.voxfigura.android.core.engine.AudioPostProcessor
import com.voxfigura.android.core.engine.AudioResampler2x
import com.voxfigura.android.core.engine.CanonicalM33PoseBank
import com.voxfigura.android.core.engine.CoreSynthesisPipeline
import com.voxfigura.android.core.engine.IpaRecordingEditsHelper
import com.voxfigura.android.core.engine.TimbreAnchorSpec
import com.voxfigura.android.core.engine.TimbreAnchorSupport
import com.voxfigura.android.core.engine.TrillModulator
import com.voxfigura.android.core.engine.TrillSpanInput
import com.voxfigura.android.core.engine.VtlContourRequest
import com.voxfigura.android.core.engine.VtlGeometryEngine
import com.voxfigura.android.core.engine.VtlPoseSnapshot
import com.voxfigura.android.core.engine.VtlSpeakerMetaBuilder
import com.voxfigura.android.core.engine.VtlTransferAnalyzer
import com.voxfigura.android.core.engine.WavCodec
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import java.io.BufferedWriter
import java.io.IOException
import java.io.OutputStreamWriter
import java.util.Base64
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sin

private val PART_NAMES = listOf(
    "upper_cover", "lower_cover", "upper_teeth", "lower_teeth",
    "upper_lip", "lower_lip", "tongue", "uvula", "epiglottis",
)

internal fun Route.registerVtlApiRoutes(
    services: LocalEngineServices,
    interactiveDispatcher: CoroutineDispatcher,
    heavyDispatcher: CoroutineDispatcher,
) {
    val json = Json { ignoreUnknownKeys = true }

    fun snapshotToJson(
        snap: VtlPoseSnapshot,
        includeOk: Boolean,
        includeSharedFreq: Boolean,
        includeMeshTriangles: Boolean,
    ): JsonObject = buildJsonObject {
        if (includeOk) put("ok", JsonPrimitive(true))
        put("speaker", JsonPrimitive(snap.speaker))
        put("params", buildJsonArray { snap.params19.forEach { add(JsonPrimitive(it)) } })
        put("limited", buildJsonArray { snap.limited19.forEach { add(JsonPrimitive(it)) } })
        put("section_count", JsonPrimitive(snap.sectionCount))
        put("geometry_version", JsonPrimitive("m10/3"))
        put("geometry_method", JsonPrimitive("m10/r21"))
        put("tongue_floor_rib", JsonPrimitive(snap.tongueFloorRib))
        put("tongue_side_ribs", buildJsonArray { snap.tongueSideRibs.forEach { add(JsonPrimitive(it)) } })
        put("tongue_blade_rib", JsonPrimitive(snap.tongueBladeRib))
        put("tongue_surface_rib", JsonPrimitive(snap.tongueSurfaceRib))
        put("tongue_shape", buildJsonArray { snap.tongueShape.forEach { add(JsonPrimitive(it)) } })
        put("lip_shape", buildJsonArray { snap.lipShape.forEach { add(JsonPrimitive(it)) } })
        put("uvula_contact_lift", JsonPrimitive(snap.uvulaContactLift))
        put("larynx_height", JsonPrimitive(snap.larynxHeightCm))
        put("manual_root", JsonPrimitive(snap.manualRoot))
        put("lip_width", JsonPrimitive(snap.lipWidth))

        put(
            "meshes",
            buildJsonArray {
                for (m in snap.meshes) {
                    add(
                        buildJsonObject {
                            put("name", JsonPrimitive(m.name))
                            put("vertices", buildJsonArray { m.vertices.forEach { add(JsonPrimitive(it)) } })
                            if (includeMeshTriangles) {
                                put("triangles", buildJsonArray { m.triangles.forEach { add(JsonPrimitive(it)) } })
                            }
                            put("ribs", JsonPrimitive(m.ribs))
                            put("points", JsonPrimitive(m.points))
                        },
                    )
                }
            },
        )
        put(
            "contours",
            buildJsonObject {
                for (i in PART_NAMES.indices) {
                    val xy = snap.contours.getOrNull(i) ?: FloatArray(0)
                    put(
                        PART_NAMES[i],
                        buildJsonArray {
                            var p = 0
                            while (p + 1 < xy.size) {
                                add(buildJsonArray { add(JsonPrimitive(xy[p])); add(JsonPrimitive(xy[p + 1])) })
                                p += 2
                            }
                        },
                    )
                }
            },
        )
        put(
            "airway_sections",
            buildJsonArray {
                for (sec in snap.airwaySections) {
                    add(
                        buildJsonObject {
                            put("index", JsonPrimitive(sec.index))
                            put("area", JsonPrimitive(sec.area))
                            put("upper", buildJsonArray { sec.upper.forEach { v -> add(if (v.isFinite()) JsonPrimitive(v) else JsonNull) } })
                            put("lower", buildJsonArray { sec.lower.forEach { v -> add(if (v.isFinite()) JsonPrimitive(v) else JsonNull) } })
                        },
                    )
                }
            },
        )
        put(
            "nasal",
            buildJsonObject {
                put("lengths", buildJsonArray { snap.nasalLengths.forEach { add(JsonPrimitive(it)) } })
                put("areas", buildJsonArray { snap.nasalAreas.forEach { add(JsonPrimitive(it)) } })
                put("port_position", JsonPrimitive(snap.nasalPortPosCm))
                put("port_area", JsonPrimitive(snap.nasalPortAreaCm2))
            },
        )
        put(
            "centerline",
            buildJsonArray {
                for (s in 0 until snap.sectionCount) {
                    val o = s * 5
                    add(buildJsonArray { for (k in 0 until 5) add(JsonPrimitive(snap.centerline5[o + k])) })
                }
            },
        )
        put("raw_areas", buildJsonArray { snap.rawAreas.forEach { add(JsonPrimitive(it)) } })
        put("tube_areas", buildJsonArray { snap.tubeAreas.forEach { add(JsonPrimitive(it)) } })
        put("tube_lengths", buildJsonArray { snap.tubeLengths.forEach { add(JsonPrimitive(it)) } })
        put("nasal_area", JsonPrimitive(max(0.0001f, snap.nasalPortAreaCm2)))
        put("geometry_area_max_error", JsonPrimitive(snap.geometryAreaMaxError))
        put("oral_min_area", JsonPrimitive(snap.oralMinAreaCm2))
        put("section", JsonPrimitive(snap.sectionIndex))
        put("upper", buildJsonArray { snap.sectionUpper.forEach { v -> add(if (v.isFinite()) JsonPrimitive(v) else JsonNull) } })
        put("lower", buildJsonArray { snap.sectionLower.forEach { v -> add(if (v.isFinite()) JsonPrimitive(v) else JsonNull) } })
        if (includeSharedFreq) {
            put("frequency", buildJsonArray { snap.frequencyHz.forEach { add(JsonPrimitive(it)) } })
        }
        put("transfer_db", buildJsonArray { snap.transferDb.forEach { add(JsonPrimitive(round(it.toDouble() * 1000.0) / 1000.0)) } })
        put("resonances", buildJsonArray { snap.resonancesHz.forEach { add(JsonPrimitive(it)) } })
        put("nasal_coupled", JsonPrimitive(snap.nasalCoupled))
        put(
            "antiformants",
            buildJsonArray {
                for (af in snap.antiformants) {
                    add(buildJsonObject { put("f_hz", JsonPrimitive(af.fHz)); put("db", JsonPrimitive(af.db)) })
                }
            },
        )
        put("compute_ms", JsonPrimitive(snap.computeMs))
    }

    fun validateVtlScalarArgs(obj: JsonObject): Pair<String, String>? =
        VtlRequestParser.validateVtlScalarArgs(obj)

    fun parseParams19(arr: JsonArray?): DoubleArray? =
        VtlRequestParser.parseParams19(arr)

    fun parseShapeArray(elem: JsonElement?, size: Int): DoubleArray =
        VtlRequestParser.parseShapeArray(elem, size)

    get("/api/vtl/meta") {
        val speaker = call.request.queryParameters["speaker"] ?: "JD2"
        val vtlEngine = services.vtlEngine
        val meta = runCatching {
            if (vtlEngine != null) {
                withContext(interactiveDispatcher) { vtlEngine.loadSpeakerMetaJson(speaker) }
            } else {
                val up = speaker.trim().uppercase()
                val jd2Raw = services.assetSource.readTextGunzipped("anatomy/meta_JD2.json")
                    ?: error("Missing anatomy/meta_JD2.json")
                when (up) {
                    "W02", "W02-2D" -> services.assetSource.readTextGunzipped("anatomy/meta_W02.json") ?: jd2Raw
                    "M01" -> {
                        val xml = services.assetSource.readBytes("anatomy/M01.speaker")
                            ?: error("Missing anatomy/M01.speaker")
                        VtlSpeakerMetaBuilder.buildM01MetaJson(jd2Raw, xml)
                    }
                    else -> jd2Raw
                }
            }
        }.getOrElse { err ->
            ServerSecurityGuard.respondError(call, HttpStatusCode.InternalServerError, "device_unavailable", "读取模型元数据失败: ${err.message}")
            return@get
        }
        ServerSecurityGuard.respondJsonString(call, meta)
    }

    post("/api/vtl/pose") {
        val vtlEngine = services.vtlEngine
        if (vtlEngine == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "VTL 几何引擎未就绪")
            return@post
        }
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        if (obj == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "请求体不是有效 JSON 对象")
            return@post
        }
        val scalarErr = validateVtlScalarArgs(obj)
        if (scalarErr != null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", scalarErr.second, field = scalarErr.first)
            return@post
        }
        val paramsJson = obj["params"].asJsonArrayOrNull()
        if (paramsJson == null || paramsJson.size != 19) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "params 必须包含 19 个声道参数", field = "params")
            return@post
        }
        val params19 = DoubleArray(19) { idx ->
            val v = paramsJson[idx].doubleOrNull()
            if (v == null || !v.isFinite()) {
                ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "params[$idx] 必须为有限数值", field = "params[$idx]")
                return@post
            }
            v
        }
        val (tShape, tsErr) = VtlRequestParser.validateShapeArray(obj["tongue_shape"], "tongue_shape", VtlRequestParser.TONGUE_SHAPE_LIMITS)
        if (tShape == null || tsErr != null) {
            val e = tsErr ?: ("tongue_shape" to "tongue_shape 参数非法")
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", e.second, field = e.first)
            return@post
        }
        val (lShape, lsErr) = VtlRequestParser.validateShapeArray(obj["lip_shape"], "lip_shape", VtlRequestParser.LIP_SHAPE_LIMITS)
        if (lShape == null || lsErr != null) {
            val e = lsErr ?: ("lip_shape" to "lip_shape 参数非法")
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", e.second, field = e.first)
            return@post
        }
        val speaker = (obj["speaker"].stringOrNull() ?: "JD2").trim().ifEmpty { "JD2" }
        val lipWidth = obj["lip_width"].doubleOrNull() ?: 1.0
        val larynxHeight = obj["larynx_height"].doubleOrNull() ?: 0.0
        val sections = obj["section_count"].intOrNull() ?: 65
        val (secIdx, secErr) = VtlRequestParser.parseOptionalIntInRange(obj["section"], "section", sections / 2, 0, sections - 1)
        if (secIdx == null || secErr != null) {
            val e = secErr ?: ("section" to "section 越界")
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", e.second, field = e.first)
            return@post
        }
        val (manualRoot, mrErr) = VtlRequestParser.parseOptionalBoolean(obj["manual_root"], "manual_root", false)
        if (manualRoot == null || mrErr != null) {
            val e = mrErr ?: ("manual_root" to "manual_root 必须为布尔值")
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", e.second, field = e.first)
            return@post
        }

        val snap = runCatching {
            withContext(interactiveDispatcher) {
                vtlEngine.evalFullPoseSnapshot(
                    speaker = speaker,
                    params19 = params19,
                    sectionIndex = secIdx,
                    sections = sections,
                    lipWidth = lipWidth,
                    larynxHeightCm = larynxHeight,
                    manualRoot = manualRoot,
                    tongueShape2 = tShape,
                    lipShape4 = lShape,
                    includeMeshes = true,
                    includeAllProfiles = true,
                )
            }
        }.getOrElse { err ->
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", "VTL 姿态计算失败: ${err.message}")
            return@post
        }
        ServerSecurityGuard.respondJsonString(call, snapshotToJson(snap, includeOk = true, includeSharedFreq = true, includeMeshTriangles = true).toString())
    }

    post("/api/vtl/pose-batch") {
        val vtlEngine = services.vtlEngine
        if (vtlEngine == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "VTL 几何引擎未就绪")
            return@post
        }
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        if (obj == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "请求体不是有效 JSON")
            return@post
        }
        val posesArr = obj["poses"].asJsonArrayOrNull()
        if (posesArr == null || posesArr.isEmpty() || posesArr.size > 64) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", "poses 帧数须在 1..64 之间", field = "poses")
            return@post
        }
        val scalarErr = validateVtlScalarArgs(obj)
        if (scalarErr != null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", scalarErr.second, field = scalarErr.first)
            return@post
        }
        val (tShape, tsErr) = VtlRequestParser.validateShapeArray(obj["tongue_shape"], "tongue_shape", VtlRequestParser.TONGUE_SHAPE_LIMITS)
        if (tShape == null || tsErr != null) {
            val e = tsErr ?: ("tongue_shape" to "tongue_shape 参数非法")
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", e.second, field = e.first)
            return@post
        }
        val (lShape, lsErr) = VtlRequestParser.validateShapeArray(obj["lip_shape"], "lip_shape", VtlRequestParser.LIP_SHAPE_LIMITS)
        if (lShape == null || lsErr != null) {
            val e = lsErr ?: ("lip_shape" to "lip_shape 参数非法")
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", e.second, field = e.first)
            return@post
        }
        val (manualRoot, mrErr) = VtlRequestParser.parseOptionalBoolean(obj["manual_root"], "manual_root", false)
        if (manualRoot == null || mrErr != null) {
            val e = mrErr ?: ("manual_root" to "manual_root 必须为布尔值")
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", e.second, field = e.first)
            return@post
        }
        val speaker = (obj["speaker"].stringOrNull() ?: "JD2").trim().ifEmpty { "JD2" }
        val lipWidth = obj["lip_width"].doubleOrNull() ?: 1.0
        val larynxHeight = obj["larynx_height"].doubleOrNull() ?: 0.0
        val sections = obj["section_count"].intOrNull() ?: 65

        val poseMatrices = ArrayList<DoubleArray>(posesArr.size)
        for (i in posesArr.indices) {
            val row = parseParams19(posesArr[i] as? JsonArray)
            if (row == null) {
                ServerSecurityGuard.respondError(
                    call,
                    HttpStatusCode.BadRequest,
                    "validation_error",
                    "poses[$i] 必须为 19 维有限数值数组",
                    field = "poses[$i]",
                )
                return@post
            }
            poseMatrices.add(row)
        }

        val snapshots = runCatching {
            withContext(interactiveDispatcher) {
                poseMatrices.map { p19 ->
                    vtlEngine.evalFullPoseSnapshot(
                        speaker = speaker,
                        params19 = p19,
                        sectionIndex = sections / 2,
                        sections = sections,
                        lipWidth = lipWidth,
                        larynxHeightCm = larynxHeight,
                        manualRoot = manualRoot,
                        tongueShape2 = tShape,
                        lipShape4 = lShape,
                        includeMeshes = true,
                        includeAllProfiles = true,
                    )
                }
            }
        }.getOrElse { err ->
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", "批量姿态计算失败: ${err.message}")
            return@post
        }
        val first = snapshots.first()
        val payload = buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("speaker", JsonPrimitive(first.speaker))
            put("frequency", buildJsonArray { first.frequencyHz.forEach { add(JsonPrimitive(it)) } })
            put(
                "mesh_triangles",
                buildJsonObject {
                    for (m in first.meshes) {
                        put(m.name, buildJsonArray { m.triangles.forEach { add(JsonPrimitive(it)) } })
                    }
                },
            )
            put(
                "items",
                buildJsonArray {
                    for (s in snapshots) {
                        add(snapshotToJson(s, includeOk = false, includeSharedFreq = false, includeMeshTriangles = false))
                    }
                },
            )
            put("cache_hits", JsonPrimitive(0))
            put("computed", JsonPrimitive(snapshots.size))
            put("workers", JsonPrimitive(1))
        }.toString()
        ServerSecurityGuard.respondJsonString(call, payload)
    }

    post("/api/vtl/batch-contours") {
        val vtlEngine = services.vtlEngine
        if (vtlEngine == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "VTL 几何引擎未就绪")
            return@post
        }
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        if (obj == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "请求体不是有效 JSON")
            return@post
        }
        val posesArr = obj["poses"].asJsonArrayOrNull()
        if (posesArr == null || posesArr.isEmpty() || posesArr.size > 64) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", "poses 帧数须在 1..64 之间", field = "poses")
            return@post
        }
        val speaker = (obj["speaker"].stringOrNull() ?: "JD2").trim().ifEmpty { "JD2" }
        val withResonances = obj["with_resonances"].booleanOrNull() ?: true
        val (batchArgs, batchErr) = VtlRequestParser.validateBatchContourArgs(obj, posesArr.size)
        if (batchArgs == null || batchErr != null) {
            val e = batchErr ?: ("poses" to "批量轮廓请求参数非法")
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", e.second, field = e.first)
            return@post
        }
        val manualRoot = batchArgs.manualRoot
        val requests = batchArgs.frames
        var firstSizes = IntArray(9) { 0 }
        val itemsArr = withContext(interactiveDispatcher) {
            if (!withResonances) {
                val res = vtlEngine.evalBatchContours(speaker, requests, sections = 65, manualRoot = manualRoot)
                res.firstOrNull()?.let { r0 ->
                    firstSizes = IntArray(9) { p -> (r0.contours.getOrNull(p)?.size ?: 0) / 2 }
                }
                res.map { r ->
                    val flatPts = ArrayList<Float>()
                    for (c in r.contours) {
                        for (v in c) flatPts.add((round(v * 100f) / 100f))
                    }
                    val aminCm2 = r.oralMinAreaCm2.toDouble().let { if (it.isFinite()) round(it * 100000.0) / 100000.0 else 0.0 }
                    buildJsonObject {
                        put("pts", buildJsonArray { flatPts.forEach { add(JsonPrimitive(it)) } })
                        put("nasal", JsonPrimitive(round(r.nasalPortAreaCm2.toDouble() * 1000.0) / 1000.0))
                        put("lm", buildJsonArray { for (k in 8 until 16) add(JsonPrimitive(round(r.limited[k].toDouble() * 100.0) / 100.0)) })
                        put("srib", JsonPrimitive(round(r.tongueSurfaceRib.toDouble() * 1000.0) / 1000.0))
                        put("brib", JsonPrimitive(round(r.tongueBladeRib.toDouble() * 1000.0) / 1000.0))
                        put("frib", JsonPrimitive(r.tongueFloorRib))
                        put("amin_cm2", JsonPrimitive(aminCm2))
                        put("f1_hz", JsonPrimitive(0.0))
                        put("f2_hz", JsonPrimitive(0.0))
                        put("f3_hz", JsonPrimitive(0.0))
                    }
                }
            } else {
                requests.mapIndexed { idx, req ->
                    val s = vtlEngine.evalFullPoseSnapshot(
                        speaker = speaker,
                        params19 = req.params19,
                        sections = 65,
                        sectionIndex = 32,
                        lipWidth = req.lipWidth,
                        larynxHeightCm = req.larynxHeightCm,
                        manualRoot = req.manualRoot ?: manualRoot,
                        tongueShape2 = req.tongueShape2 ?: doubleArrayOf(0.0, 0.0),
                        lipShape4 = req.lipShape4 ?: doubleArrayOf(0.0, 0.0, 0.0, 0.0),
                        includeMeshes = false,
                        includeAllProfiles = false,
                    )
                    if (idx == 0) {
                        firstSizes = IntArray(9) { p -> (s.contours.getOrNull(p)?.size ?: 0) / 2 }
                    }
                    val flatPts = ArrayList<Float>()
                    for (c in s.contours) {
                        for (v in c) flatPts.add((round(v * 100f) / 100f))
                    }
                    buildJsonObject {
                        put("pts", buildJsonArray { flatPts.forEach { add(JsonPrimitive(it)) } })
                        put("nasal", JsonPrimitive(round(s.nasalPortAreaCm2.toDouble() * 1000.0) / 1000.0))
                        put("lm", buildJsonArray { for (k in 8 until 16) add(JsonPrimitive(round(s.limited19[k].toDouble() * 100.0) / 100.0)) })
                        put("srib", JsonPrimitive(round(s.tongueSurfaceRib.toDouble() * 1000.0) / 1000.0))
                        put("brib", JsonPrimitive(round(s.tongueBladeRib.toDouble() * 1000.0) / 1000.0))
                        put("frib", JsonPrimitive(s.tongueFloorRib))
                        val aminCm2 = s.oralMinAreaCm2.toDouble().let { if (it.isFinite()) round(it * 100000.0) / 100000.0 else 0.0 }
                        val f1Hz = (s.resonancesHz.getOrNull(0) ?: 0.0).let { if (it.isFinite()) it else 0.0 }
                        val f2Hz = (s.resonancesHz.getOrNull(1) ?: 0.0).let { if (it.isFinite()) it else 0.0 }
                        val f3Hz = (s.resonancesHz.getOrNull(2) ?: 0.0).let { if (it.isFinite()) it else 0.0 }
                        put("amin_cm2", JsonPrimitive(aminCm2))
                        put("f1_hz", JsonPrimitive(f1Hz))
                        put("f2_hz", JsonPrimitive(f2Hz))
                        put("f3_hz", JsonPrimitive(f3Hz))
                    }
                }
            }
        }

        val payload = buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("schema", JsonPrimitive("vtl_batch_contours_v1"))
            put("speaker", JsonPrimitive(speaker))
            put("parts", buildJsonArray { PART_NAMES.forEach { add(JsonPrimitive(it)) } })
            put("part_sizes", buildJsonArray { firstSizes.forEach { add(JsonPrimitive(it)) } })
            put("items", buildJsonArray { itemsArr.forEach { add(it) } })
        }.toString()
        ServerSecurityGuard.respondJsonString(call, payload)
    }

    data class ResolvedSynthTrajectory(
        val track50: ArticulatoryTrack50Hz,
        val nFramesIn: Int,
        val sampleCount48: Int,
        val stepHz: Int,
        val pressurePa: FloatArray,
        val articulationMs: Long,
        val usedIpa2Tract: Boolean,
        val spans: List<AnnotationSpanInput> = emptyList(),
        val visualTract19_50hz: Array<FloatArray>? = null,
        val visualLarynxHeight50hz: FloatArray? = null,
        val visualManualRoot50hz: BooleanArray? = null,
        val visualRetargetingApplied: Boolean = false,
    )

    fun kotlinx.serialization.json.JsonObjectBuilder.putVisualTrackFields(
        track50: ArticulatoryTrack50Hz,
        resolved: ResolvedSynthTrajectory,
    ) {
        val visTract = resolved.visualTract19_50hz
        put(
            "tract_control_50hz",
            buildJsonArray {
                if (visTract != null && visTract.size == track50.frames) {
                    for (t in 0 until track50.frames) {
                        val row = visTract[t]
                        add(buildJsonArray { for (k in 0 until 19) add(JsonPrimitive(round(row[k].toDouble() * 1e6) / 1e6)) })
                    }
                } else {
                    for (t in 0 until track50.frames) {
                        add(buildJsonArray { for (k in 0 until 19) add(JsonPrimitive(track50.m33PhysFlat[t * 33 + M33Contract.M33_TO_VTL19[k]])) })
                    }
                }
            },
        )
        val visLh = resolved.visualLarynxHeight50hz
        if (visLh != null && visLh.size == track50.frames) {
            var maxAbsLh = 0.0
            for (v in visLh) {
                val av = abs(v.toDouble())
                if (av > maxAbsLh) maxAbsLh = av
            }
            if (maxAbsLh > 1e-3) {
                put(
                    "tract_larynx_height_50hz",
                    buildJsonArray { visLh.forEach { v -> add(JsonPrimitive(round(v.toDouble() * 1e5) / 1e5)) } },
                )
            }
        }
        val visMr = resolved.visualManualRoot50hz
        if (visMr != null && visMr.size == track50.frames && visMr.any { it }) {
            put(
                "tract_manual_root_50hz",
                buildJsonArray { visMr.forEach { v -> add(JsonPrimitive(v)) } },
            )
        }
        put("visual_retargeting_applied", JsonPrimitive(resolved.visualRetargetingApplied))
    }

    suspend fun extractCustomSpeakerEmb(obj: JsonObject): FloatArray? {
        val b64 = (obj["speaker_wav_base64"] ?: obj["speaker_ref_wav_base64"] ?: obj["speaker_ref_base64"]).stringOrNull()
        if (b64.isNullOrBlank()) return null
        val bytes = decodeBase64Strict(b64) ?: return null
        val decoded = try {
            withContext(heavyDispatcher) {
                AudioFormatDecoder.decodeAudioBytesToMonoFloat(bytes, null, services.compressedAudioDecoder)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        val pcm16 = withContext(Dispatchers.Default) {
            AudioFrontend16kImpl.trimCenteredMaxDuration16k(
                AudioFrontend16kImpl.resampleMono(decoded.samples, decoded.sampleRateHz, 16000),
                AudioFrontend16kImpl.MAX_SPEAKER_REF_DURATION_SEC,
            )
        }
        return services.vox2SpkEncoder?.let { enc ->
            runCatching {
                if (pcm16.size >= 8000) withContext(heavyDispatcher) { enc.extractEmbedding(pcm16) } else null
            }.getOrNull()
        }
    }

    suspend fun resolveAnnotationTrajectory(
        obj: JsonObject,
        timbreAnchor: TimbreAnchorSpec? = null,
        synthMode: String = "physical",
    ): ResolvedSynthTrajectory {
        val predictArt = obj["predict_articulation"].booleanOrNull() ?: false
        val refInpaint = obj["reference_inpaint"].booleanOrNull() ?: false
        val rawRefPhys = obj["reference_m33_phys_50hz"]
        val refPhysArr = rawRefPhys.asJsonArrayOrNull()
        if (rawRefPhys != null && rawRefPhys !is JsonNull && refPhysArr == null) {
            throw IllegalArgumentException("reference_m33_phys_50hz 必须为二维数组")
        }
        val tractArr = obj["tract_frames"].asJsonArrayOrNull()

        val flutter = (obj["flutter"].doubleOrNull() ?: 0.0).toFloat()
        val shimmer = (obj["shimmer"].doubleOrNull() ?: 0.0).toFloat()
        val voqsSource14_50hz = VtlRequestParser.parseVoqsSource14(obj)
        val voqsHyDelta50hz = VtlRequestParser.parseVoqsHyDelta(obj)

        fun parseRefM33Checked(arr: JsonArray): Array<FloatArray> {
            val n = arr.size
            return Array(n) { t ->
                val row = arr[t].asJsonArrayOrNull()
                    ?: throw IllegalArgumentException("reference_m33_phys_50hz[$t] 必须为 33 维数组")
                if (row.size < 33) {
                    throw IllegalArgumentException("reference_m33_phys_50hz[$t] 维度不足 33")
                }
                FloatArray(33) { j ->
                    val d = row[j].doubleOrNull()
                    if (d == null || !d.isFinite()) {
                        throw IllegalArgumentException("reference_m33_phys_50hz[$t][$j] 必须为有限数值")
                    }
                    val lo = M33Contract.M33_MIN[j].toDouble() - 1e-2
                    val hi = M33Contract.M33_MAX[j].toDouble() + 1e-2
                    if (d < lo || d > hi) {
                        throw IllegalArgumentException("reference_m33_phys_50hz[$t][$j] 超出物理范围 [$lo, $hi] ($d)")
                    }
                    d.toFloat().coerceIn(M33Contract.M33_MIN[j], M33Contract.M33_MAX[j])
                }
            }
        }

        // Pure reference M33 playback when tract_frames is absent
        if (refPhysArr != null && tractArr == null) {
            if (refPhysArr.isEmpty()) {
                throw IllegalArgumentException("reference_m33_phys_50hz 控制轨为空（0 帧），请先选择非空音段")
            }
            if (refPhysArr.size > 3000) {
                val durS = String.format(java.util.Locale.US, "%.1f", refPhysArr.size / 50.0)
                throw IllegalArgumentException(
                    "单次 Tract2Vox-Lite 神经合成超出 60 秒单窗上限（当前 ${refPhysArr.size} 帧 @ 50 Hz，约 $durS 秒；上限 3000 帧）。请缩短片段、框选较短范围或由工作台自动分段合成。",
                )
            }
            val parsedRows = parseRefM33Checked(refPhysArr)
            val n50 = parsedRows.size
            val rawF0Json = obj["reference_m33_f0_hz"]
            val f0Json = rawF0Json.asJsonArrayOrNull()
            if (rawF0Json != null && rawF0Json !is JsonNull && (f0Json == null || f0Json.size != n50)) {
                throw IllegalArgumentException("reference_m33_f0_hz 长度必须与 reference_m33_phys_50hz 一致")
            }
            val rawVJson = obj["reference_m33_voiced"]
            val vJson = rawVJson.asJsonArrayOrNull()
            if (rawVJson != null && rawVJson !is JsonNull && (vJson == null || vJson.size != n50)) {
                throw IllegalArgumentException("reference_m33_voiced 长度必须与 reference_m33_phys_50hz 一致")
            }
            val physFlat = FloatArray(n50 * 33)
            val f0 = FloatArray(n50)
            val voiced = FloatArray(n50)
            val pr50 = FloatArray(n50)
            for (t in 0 until n50) {
                System.arraycopy(parsedRows[t], 0, physFlat, t * 33, 33)
                val f0Val = f0Json?.getOrNull(t).doubleOrNull() ?: 145.0
                if (!f0Val.isFinite() || f0Val <= 0.0) {
                    throw IllegalArgumentException("reference_m33_f0_hz[$t] 必须为正有限数值")
                }
                f0[t] = f0Val.toFloat().coerceIn(20f, 3200f)
                val vVal = vJson?.getOrNull(t).doubleOrNull() ?: 1.0
                if (!vVal.isFinite()) {
                    throw IllegalArgumentException("reference_m33_voiced[$t] 必须为有限数值")
                }
                voiced[t] = vVal.toFloat().coerceIn(0f, 1f)
            }
            CoreSynthesisPipeline.applyVoqsOverlays50hz(
                n50 = n50,
                m33Out = physFlat,
                vOut = voiced,
                voqsSource14_50hz = voqsSource14_50hz,
                voqsHyDelta50hz = voqsHyDelta50hz,
                zeroSil50 = null,
                shimmer = shimmer,
                flutter = flutter,
            )
            for (t in 0 until n50) {
                val base = t * 33
                for (j in 0 until 33) {
                    physFlat[base + j] = physFlat[base + j].coerceIn(M33Contract.M33_MIN[j], M33Contract.M33_MAX[j])
                }
                pr50[t] = physFlat[base + 20]
            }
            val sampleCount48 = obj["sample_count"].intOrNull() ?: (n50 * 960)
            require(sampleCount48 in 1..(n50 * 960)) { "sample_count ($sampleCount48) 超出 reference_m33_phys_50hz 允许范围" }
            val nIn = obj["f0_hz"].asJsonArrayOrNull()?.size ?: (n50 * 4)
            return ResolvedSynthTrajectory(
                track50 = ArticulatoryTrack50Hz(n50, physFlat, f0, voiced),
                nFramesIn = nIn,
                sampleCount48 = sampleCount48,
                stepHz = 50,
                pressurePa = pr50,
                articulationMs = 0L,
                usedIpa2Tract = false,
            )
        }

        val stepHz = obj["step_hz"].intOrNull() ?: 200
        require(stepHz in 25..1000 && 48_000 % stepHz == 0) { "不支持的 step_hz=$stepHz" }
        val stepSamples = 48_000 / stepHz
        val f0Arr = obj["f0_hz"].asJsonArrayOrNull() ?: throw IllegalArgumentException("缺少 f0_hz")
        val prArr = obj["pressure_pa"].asJsonArrayOrNull() ?: throw IllegalArgumentException("缺少 pressure_pa")
        val nonNullTractArr = tractArr ?: throw IllegalArgumentException("缺少 tract_frames")
        val nIn = nonNullTractArr.size
        val maxFrames = 60 * stepHz
        if (nIn < 1) {
            throw IllegalArgumentException("合成控制轨为空（0 帧），请先编译有效文本或选择非空音段后重试")
        }
        if (nIn > maxFrames) {
            val durS = String.format(java.util.Locale.US, "%.1f", nIn.toDouble() / stepHz.toDouble())
            throw IllegalArgumentException(
                "单次合成请求超出 60 秒单窗上限（当前 $nIn 帧 @ $stepHz Hz，约 $durS 秒；上限 $maxFrames 帧）。请缩短片段、在时间轴框选 60 秒以内范围，或由工作台自动分段合成。",
            )
        }
        require(f0Arr.size == nIn && prArr.size == nIn) {
            "tract_frames / f0_hz / pressure_pa 长度必须一致 ($nIn, ${f0Arr.size}, ${prArr.size})"
        }
        val sampleCount48 = obj["sample_count"].intOrNull() ?: (nIn * stepSamples)
        require(sampleCount48 in ((nIn - 1) * stepSamples + 1)..(nIn * stepSamples)) {
            "sample_count=$sampleCount48 须位于 [${(nIn - 1) * stepSamples + 1}, ${nIn * stepSamples}]"
        }

        val tractFrames19 = List(nIn) { i ->
            val r = nonNullTractArr[i].asJsonArrayOrNull() ?: throw IllegalArgumentException("tract_frames[$i] 必须为数组")
            require(r.size >= 19) { "tract_frames[$i] 维度不足 19" }
            FloatArray(19) { k ->
                val v = r[k].doubleOrNull() ?: throw IllegalArgumentException("tract_frames[$i][$k] 非有限数字")
                require(v.isFinite()) { "tract_frames[$i][$k] 非有限数字" }
                v.toFloat()
            }
        }
        val f0Hz = FloatArray(nIn) { i ->
            val v = f0Arr[i].doubleOrNull() ?: throw IllegalArgumentException("f0_hz[$i] 非有限数字")
            require(v.isFinite() && v > 0.0) { "f0_hz[$i] 须大于 0 ($v)" }
            v.toFloat()
        }
        val pressurePa = FloatArray(nIn) { i ->
            val v = prArr[i].doubleOrNull() ?: throw IllegalArgumentException("pressure_pa[$i] 非有限数字")
            require(v.isFinite() && v in -1e-5..1600.001) { "pressure_pa[$i] 超出 [0, 1600] Pa ($v)" }
            v.coerceIn(0.0, 1600.0).toFloat()
        }

        val glottisArr = obj["glottis_frames"].asJsonArrayOrNull()
        val glottisFrames8 = if (glottisArr != null && glottisArr.size == nIn) {
            List(nIn) { i ->
                val g = glottisArr[i].asJsonArrayOrNull() ?: JsonArray(emptyList())
                FloatArray(g.size) { c -> g[c].doubleOrNull()?.toFloat() ?: 0f }
            }
        } else {
            emptyList()
        }
        val larArr = obj["larynx_height_frames"].asJsonArrayOrNull()
        val larynxHeightFrames = if (larArr != null && larArr.size == nIn) {
            FloatArray(nIn) { i -> (larArr[i].doubleOrNull()?.toFloat() ?: 0f).coerceIn(-1f, 1f) }
        } else {
            null
        }
        val manRootArr = obj["manual_root_frames"].asJsonArrayOrNull()
        val manualRootFrames = if (manRootArr != null && manRootArr.size == nIn) {
            BooleanArray(nIn) { i -> manRootArr[i].booleanOrNull() ?: false }
        } else {
            null
        }

        val poseSource = obj["pose_source"].stringOrNull()
        val bellModulated = obj["bell_modulated"].booleanOrNull() ?: false
        val trillModulated = obj["trill_modulated"].booleanOrNull() ?: false
        val hasSegmentEdits = obj["segment_edits"].asJsonArrayOrNull() != null

        val spansArr = obj["segment_edits"].asJsonArrayOrNull() ?: obj["articulation_spans"].asJsonArrayOrNull()
        val parsedSpans = if (spansArr != null) {
            spansArr.mapNotNull { el ->
                val sp = el as? JsonObject ?: return@mapNotNull null
                val startS = sp["start_s"].doubleOrNull()
                val endS = sp["end_s"].doubleOrNull()
                val a = sp["start_frame"].intOrNull()
                    ?: startS?.let { round(it * stepHz.toDouble()).toInt().coerceIn(0, nIn) }
                    ?: throw IllegalArgumentException("articulation_spans/segment_edits 缺少整数 start_frame")
                val b = sp["end_frame"].intOrNull()
                    ?: endS?.let { round(it * stepHz.toDouble()).toInt().coerceIn(a, nIn) }
                    ?: throw IllegalArgumentException("articulation_spans/segment_edits 缺少整数 end_frame")
                require(a in 0..b && b <= nIn) { "音素帧区间 [$a, $b) 超出 [0, $nIn]" }
                val startSmp = sp["start_sample"].intOrNull() ?: (a * stepSamples)
                val endSmp = sp["end_sample"].intOrNull() ?: min(b * stepSamples, sampleCount48)
                val ipa = sp["ipa"].stringOrNull()?.trim().orEmpty().ifEmpty { "sil" }
                val phase = (sp["phase"].stringOrNull() ?: sp["role"].stringOrNull() ?: "normal").trim()
                val voiced = sp["voiced"].booleanOrNull()
                val locked = sp["locked"].booleanOrNull() ?: false
                val phonLocked = sp["phonation_locked"].booleanOrNull() ?: false
                val pressLocked = sp["pressure_locked"].booleanOrNull() ?: false
                val poseProtected = sp["pose_protected"].booleanOrNull() ?: false
                val protObj = sp["protected_phone"].asJsonObjectOrNull()
                val protStart = protObj?.get("start_smp").intOrNull()
                val protEnd = protObj?.get("end_smp").intOrNull()
                val protRel = protObj?.get("release_smp").intOrNull()
                val poseTgtArr = sp["pose_target_19"].asJsonArrayOrNull()
                val poseTarget19 = if (poseTgtArr != null && poseTgtArr.size >= 19) {
                    FloatArray(19) { k -> poseTgtArr[k].doubleOrNull()?.toFloat() ?: 0f }
                } else {
                    null
                }
                val targetU = (sp["target_u"].doubleOrNull() ?: 0.5).toFloat().coerceIn(0f, 1f)
                val parsedEdits = VtlRequestParser.parsePoseTargetOrDelta(
                    targetParams = sp["target_params"],
                    poseDelta = sp["pose_delta"] ?: sp["pose_deltas"],
                )
                AnnotationSpanInput(
                    startFrame = a,
                    endFrame = b,
                    startSample = startSmp,
                    endSample = endSmp,
                    ipa = ipa,
                    phase = phase,
                    voiced = voiced,
                    locked = locked,
                    phonationLocked = phonLocked,
                    pressureLocked = pressLocked,
                    poseProtected = poseProtected,
                    protectedPhoneStartSmp = protStart,
                    protectedPhoneEndSmp = protEnd,
                    protectedPhoneReleaseSmp = protRel,
                    poseTarget19 = poseTarget19,
                    targetU = targetU,
                    m27Target = parsedEdits.m27Target,
                    m27Delta = parsedEdits.m27Delta,
                    t19Target = parsedEdits.t19Target,
                    t19Delta = parsedEdits.t19Delta,
                    syllableOnset = sp["syllable_onset"].booleanOrNull() ?: false,
                    referenceAnchor = sp["reference_anchor"].booleanOrNull() ?: false,
                    lang = sp["lang"].stringOrNull() ?: "",
                    trill = sp["trill"].stringOrNull(),
                )
            }
        } else {
            emptyList()
        }

        val trillSpansRaw = obj["trill_spans"].asJsonArrayOrNull()
        val parsedTrillSpans = if (trillSpansRaw != null) {
            trillSpansRaw.mapNotNull { el ->
                when (el) {
                    is JsonArray -> {
                        if (el.size != 3) return@mapNotNull null
                        val sT = el[0].doubleOrNull() ?: return@mapNotNull null
                        val eT = el[1].doubleOrNull() ?: return@mapNotNull null
                        val rawTr = el[2].stringOrNull() ?: return@mapNotNull null
                        if (sT.isFinite() && eT.isFinite() && eT > sT && TrillModulator.resolveTrillPlace(rawTr) != null) {
                            TrillSpanInput(sT, eT, rawTr)
                        } else {
                            null
                        }
                    }
                    is JsonObject -> {
                        val sT = el["start_s"].doubleOrNull() ?: return@mapNotNull null
                        val eT = el["end_s"].doubleOrNull() ?: return@mapNotNull null
                        val rawTr = (el["trill"] ?: el["ipa"] ?: el["place"]).stringOrNull()
                            ?: return@mapNotNull null
                        if (sT.isFinite() && eT.isFinite() && eT > sT && TrillModulator.resolveTrillPlace(rawTr) != null) {
                            TrillSpanInput(sT, eT, rawTr)
                        } else {
                            null
                        }
                    }
                    else -> null
                }
            }
        } else {
            emptyList()
        }

        val phonLocksArr = obj["phonation_locks"].asJsonArrayOrNull()
        val phonationLocks = if (phonLocksArr != null && phonLocksArr.size == nIn) {
            BooleanArray(nIn) { i -> phonLocksArr[i].booleanOrNull() ?: false }
        } else {
            null
        }
        val pressLocksArr = obj["pressure_locks"].asJsonArrayOrNull()
        val pressureLocks = if (pressLocksArr != null && pressLocksArr.size == nIn) {
            BooleanArray(nIn) { i -> pressLocksArr[i].booleanOrNull() ?: false }
        } else {
            null
        }

        val refPhys50 = if (refPhysArr != null && refPhysArr.isNotEmpty()) {
            parseRefM33Checked(refPhysArr)
        } else {
            null
        }
        val rawRefF0Json = obj["reference_m33_f0_hz"]
        val refF0Json = rawRefF0Json.asJsonArrayOrNull()
        val refF050 = if (refPhys50 != null && refF0Json != null && refF0Json.isNotEmpty()) {
            require(refF0Json.size == refPhys50.size) { "reference_m33_f0_hz 长度必须与 reference_m33_phys_50hz 一致" }
            FloatArray(refF0Json.size) { t ->
                val v = refF0Json[t].doubleOrNull() ?: 145.0
                require(v.isFinite() && v > 0.0) { "reference_m33_f0_hz[$t] 必须为正有限数值" }
                v.toFloat()
            }
        } else {
            null
        }
        val refVJson = obj["reference_m33_voiced"].asJsonArrayOrNull()
        val refVoiced50 = if (refPhys50 != null && refVJson != null && refVJson.isNotEmpty()) {
            require(refVJson.size == refPhys50.size) { "reference_m33_voiced 长度必须与 reference_m33_phys_50hz 一致" }
            FloatArray(refVJson.size) { t ->
                val v = refVJson[t].doubleOrNull() ?: 1.0
                require(v.isFinite()) { "reference_m33_voiced[$t] 必须为有限数值" }
                v.toFloat()
            }
        } else {
            null
        }
        val inpaintSpansRaw = obj["inpaint_spans"].asJsonArrayOrNull()
        val inpaintSpans = if (refInpaint && inpaintSpansRaw != null) {
            inpaintSpansRaw.mapNotNull { pairEl ->
                val p = pairEl as? JsonArray ?: return@mapNotNull null
                if (p.size != 2) return@mapNotNull null
                val ia = p[0].intOrNull() ?: return@mapNotNull null
                val ib = p[1].intOrNull() ?: return@mapNotNull null
                ia to ib
            }
        } else {
            emptyList()
        }

        val synthesisPipeline = services.synthesisPipeline
            ?: throw IllegalStateException("神经构音预测管线未就绪")
        val req = AnnotationTrajectoryRequest(
            stepHz = stepHz,
            sampleCount = sampleCount48,
            tractFrames19 = tractFrames19,
            f0Hz = f0Hz,
            pressurePa = pressurePa,
            glottisFrames8 = glottisFrames8,
            larynxHeightFrames = larynxHeightFrames,
            manualRootFrames = manualRootFrames,
            flutter = flutter,
            shimmer = shimmer,
            predictArticulation = predictArt,
            poseSource = poseSource,
            spans = parsedSpans,
            trillSpans = parsedTrillSpans,
            phonationLocks = phonationLocks,
            pressureLocks = pressureLocks,
            voqsSource14_50hz = voqsSource14_50hz,
            voqsHyDelta50hz = voqsHyDelta50hz,
            referenceM33Phys50hz = refPhys50,
            referenceM33F0_50hz = refF050,
            referenceM33Voiced50hz = refVoiced50,
            referenceInpaint = refInpaint,
            inpaintSpans = inpaintSpans,
            bellModulated = bellModulated,
            trillModulated = trillModulated,
            hasSegmentEdits = hasSegmentEdits,
            timbreAnchor = timbreAnchor,
            synthMode = synthMode,
            isSinging = obj["is_singing"].booleanOrNull() ?: false,
            pitchAuthored = obj["pitch_authored"].booleanOrNull() ?: false,
        )
        val solved = withContext(heavyDispatcher) {
            synthesisPipeline.solveAnnotationTrajectory(req)
        }
        return ResolvedSynthTrajectory(
            track50 = solved.track50,
            nFramesIn = nIn,
            sampleCount48 = sampleCount48,
            stepHz = stepHz,
            pressurePa = solved.pressurePa200,
            articulationMs = solved.articulationMs,
            usedIpa2Tract = solved.usedIpa2Tract,
            spans = parsedSpans,
            visualTract19_50hz = solved.visualTract19_50hz,
            visualLarynxHeight50hz = solved.visualLarynxHeight50hz,
            visualManualRoot50hz = solved.visualManualRoot50hz,
            visualRetargetingApplied = solved.visualRetargetingApplied,
        )
    }

    post("/api/vtl/synthesize") {
        val vtlEngine = services.vtlEngine
        val synthesisPipeline = services.synthesisPipeline
        if (vtlEngine == null || synthesisPipeline == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "语音合成引擎未就绪", model = "Tract2Vox-Lite")
            return@post
        }
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        if (obj == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "请求体不是有效 JSON")
            return@post
        }
        val requestedMode = obj["synth_mode"].stringOrNull() ?: "physical"
        val device = obj["device"].stringOrNull() ?: "cpu"
        if (device == "cuda") {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "device_unavailable", "Android 端仅支持 cpu / XNNPACK 推理", field = "device")
            return@post
        }
        val speaker = obj["speaker"].stringOrNull() ?: "JD2"
        val audioGain = obj["audio_gain"].stringOrNull() ?: "peak"
        val includeGeo = obj["include_geometry"].booleanOrNull() ?: true
        val spkProf = if (obj["speaker_profile"].stringOrNull()?.contains("female") == true) {
            SpeakerProfile.FEMALE
        } else {
            SpeakerProfile.MALE_JD2
        }

        val (timbreAnchor, taErr) = VtlRequestParser.validateTimbreAnchor(obj["timbre_anchor"])
        if (taErr != null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, taErr.first, taErr.third, field = taErr.second)
            return@post
        }

        val resolved = runCatching { resolveAnnotationTrajectory(obj, timbreAnchor, synthMode = requestedMode) }.getOrElse { err ->
            val msg = err.message ?: "合成参数无效"
            val isMissingModel = msg.contains("未就绪")
            val isOutOfRange = msg.contains("超出 60 秒单窗上限") || msg.contains("为空（0 帧）")
            ServerSecurityGuard.respondError(
                call,
                if (isMissingModel) HttpStatusCode.ServiceUnavailable else HttpStatusCode.BadRequest,
                when {
                    isMissingModel -> "model_unavailable"
                    isOutOfRange -> "out_of_range"
                    else -> "validation_error"
                },
                msg,
            )
            return@post
        }
        val track50 = resolved.track50
        val customSpkEmb = extractCustomSpeakerEmb(obj)

        val t0 = System.currentTimeMillis()
        val (pcm24k, _) = runCatching {
            withContext(heavyDispatcher) {
                synthesisPipeline.synthesizeFromControlTrack24k(
                    track50 = track50,
                    speakerProfile = spkProf,
                    customSpeakerEmb = customSpkEmb,
                    timbreAnchor = timbreAnchor,
                    spans = resolved.spans,
                    stepHz = resolved.stepHz,
                )
            }
        }.getOrElse { err ->
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", err.message ?: "声码器模型未就绪", model = "Tract2Vox-Lite")
            return@post
        }

        val stepSamples = 48_000 / resolved.stepHz
        val wavB64 = withContext(Dispatchers.Default) {
            val pcm48Raw = AudioResampler2x.upsample24kTo48k(pcm24k, peakGuard = false)
            val pcmClean = AudioPostProcessor.finishSynthesis48k(
                pcm48k = pcm48Raw,
                pressurePa = resolved.pressurePa,
                stepSamples = stepSamples,
                sampleCount = resolved.sampleCount48,
            )
            val pcmFinal = WavCodec.applyAudioGain(pcmClean, audioGain)
            Base64.getEncoder().encodeToString(WavCodec.encodePcm16Wav(pcmFinal, M33Contract.SAMPLE_RATE_48K))
        }
        val geoFrames = if (includeGeo) {
            withContext(interactiveDispatcher) {
                vtlEngine.extractM27AnimV3(
                    speaker = speaker,
                    track50Hz = track50,
                    fps = 25,
                    visualTract19_50hz = resolved.visualTract19_50hz,
                    visualLarynxHeight50hz = resolved.visualLarynxHeight50hz,
                    visualManualRoot50hz = resolved.visualManualRoot50hz,
                )
            }
        } else emptyList()
        val elapsedMs = System.currentTimeMillis() - t0

        val m27Ctrl = List(track50.frames) { t -> M33Contract.m33PhysToM27Pa(track50.m33PhysFlat, t * 33, track50.f0Hz[t]) }
        val payload = buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("speaker", JsonPrimitive(vtlEngine.normalizeSpeakerId(speaker)))
            put("synth_mode", JsonPrimitive(requestedMode))
            put("device_effective", JsonPrimitive("cpu"))
            put("sample_rate_hz", JsonPrimitive(M33Contract.SAMPLE_RATE_48K))
            put("num_frames", JsonPrimitive(resolved.nFramesIn))
            put("duration_s", JsonPrimitive(resolved.sampleCount48.toDouble() / M33Contract.SAMPLE_RATE_48K.toDouble()))
            put("wav_base64", JsonPrimitive(wavB64))
            put("source_badge", JsonPrimitive(if (customSpkEmb != null) "Tract2Vox-Lite · 自定义音色" else "Tract2Vox-Lite 神经声码器"))
            put("voice_profile", JsonPrimitive(if (customSpkEmb != null) "custom-reference" else if (spkProf == SpeakerProfile.FEMALE) "default-female" else "default-male"))
            put("model_ms", JsonPrimitive(elapsedMs))
            put("geometry_frames", buildJsonArray { geoFrames.forEach { add(IpaRecordingEditsHelper.m27AnimFrameToJson(it)) } })
            put("interpolation_note", JsonPrimitive("逐帧真实声道几何"))
            put("chunk_stats", buildJsonObject { put("total_chunks", JsonPrimitive(1)); put("cache_hits", JsonPrimitive(0)); put("parallel_workers", JsonPrimitive(1)); put("wall_ms", JsonPrimitive(elapsedMs)) })
            put("articulation_model", if (resolved.usedIpa2Tract) JsonPrimitive("IPA2Tract-Lite") else JsonNull)
            put("articulation_device", JsonPrimitive("cpu"))
            put("articulation_frames_50hz", JsonPrimitive(track50.frames))
            put("articulation_model_dims", JsonPrimitive(33))
            put("articulation_ms", JsonPrimitive(resolved.articulationMs))
            put("protected_ipa_poses", JsonArray(emptyList()))
            put("recorded_articulation", JsonArray(emptyList()))
            put("missing_recorded_articulation", JsonArray(emptyList()))
            put("ignored_geometry_fields", JsonArray(emptyList()))
            put("m27_control_50hz_pa", buildJsonArray { m27Ctrl.forEach { r -> add(buildJsonArray { r.forEach { add(JsonPrimitive(it)) } }) } })
            putVisualTrackFields(track50, resolved)
        }.toString()
        ServerSecurityGuard.respondJsonString(call, payload)
    }

    post("/api/vtl/synthesize-stream") {
        val vtlEngine = services.vtlEngine
        val synthesisPipeline = services.synthesisPipeline
        if (vtlEngine == null || synthesisPipeline == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "流式语音合成引擎未就绪", model = "Tract2Vox-Lite")
            return@post
        }
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        if (obj == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "请求体不是有效 JSON")
            return@post
        }
        val requestedMode = obj["synth_mode"].stringOrNull() ?: "neural"
        val device = obj["device"].stringOrNull() ?: "cpu"
        if (device == "cuda") {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "device_unavailable", "Android 端仅支持 cpu / XNNPACK 推理", field = "device")
            return@post
        }
        val speaker = obj["speaker"].stringOrNull() ?: "JD2"
        val audioGain = obj["audio_gain"].stringOrNull() ?: "peak"
        val spkProf = if (obj["speaker_profile"].stringOrNull()?.contains("female") == true) {
            SpeakerProfile.FEMALE
        } else {
            SpeakerProfile.MALE_JD2
        }

        val (timbreAnchor, taErr) = VtlRequestParser.validateTimbreAnchor(obj["timbre_anchor"])
        if (taErr != null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, taErr.first, taErr.third, field = taErr.second)
            return@post
        }

        // Pre-verify Tract2Vox model availability BEFORE resolving/flushing headers
        if (withContext(Dispatchers.IO) { services.sessionManager?.resolveModelFilePublic("Tract2Vox-Lite.onnx") } == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "核心神经声码器未就绪", model = "Tract2Vox-Lite")
            return@post
        }

        val resolved = runCatching { resolveAnnotationTrajectory(obj, timbreAnchor, synthMode = requestedMode) }.getOrElse { err ->
            val msg = err.message ?: "流式合成参数无效"
            val isMissingModel = msg.contains("未就绪")
            val isOutOfRange = msg.contains("超出 60 秒单窗上限") || msg.contains("为空（0 帧）")
            ServerSecurityGuard.respondError(
                call,
                if (isMissingModel) HttpStatusCode.ServiceUnavailable else HttpStatusCode.BadRequest,
                when {
                    isMissingModel -> "model_unavailable"
                    isOutOfRange -> "out_of_range"
                    else -> "validation_error"
                },
                msg,
            )
            return@post
        }
        val track50 = resolved.track50
        val customSpkEmb = extractCustomSpeakerEmb(obj)
        val totalSamples = resolved.sampleCount48
        val stepSamples = 48_000 / resolved.stepHz
        val gate48 = AudioPostProcessor.buildPressureGate48k(resolved.pressurePa, stepSamples, totalSamples)
        val plannedChunks = CoreSynthesisPipeline.planControlChunks(
            track50 = track50,
            spans = resolved.spans,
            stepHz = resolved.stepHz,
            maxFrames = CoreSynthesisPipeline.DEFAULT_MAX_CHUNK_FRAMES,
            firstChunkMaxFrames = CoreSynthesisPipeline.DEFAULT_FIRST_STREAM_FRAMES,
            splitOnPauses = true,
        )
        val totalChunks = plannedChunks.size

        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.response.header("X-Accel-Buffering", "no")

        call.respondOutputStream(ContentType.parse("application/x-ndjson; charset=utf-8"), HttpStatusCode.OK) {
            val writer = BufferedWriter(OutputStreamWriter(this, Charsets.UTF_8))
            fun emitLine(line: String) {
                writer.write(line)
                writer.write("\n")
                writer.flush()
            }

            val m27Ctrl = List(track50.frames) { t -> M33Contract.m33PhysToM27Pa(track50.m33PhysFlat, t * 33, track50.f0Hz[t]) }
            val metaLine = buildJsonObject {
                put("ok", JsonPrimitive(true))
                put("type", JsonPrimitive("meta"))
                put("sample_rate_hz", JsonPrimitive(48000))
                put("total_samples", JsonPrimitive(totalSamples))
                put("duration_s", JsonPrimitive(totalSamples.toDouble() / 48000.0))
                put("num_frames", JsonPrimitive(resolved.nFramesIn))
                put("speaker", JsonPrimitive(vtlEngine.normalizeSpeakerId(speaker)))
                put("device_effective", JsonPrimitive("cpu"))
                put("source_badge", JsonPrimitive(if (customSpkEmb != null) "Tract2Vox-Lite · 自定义音色" else "Tract2Vox-Lite 神经声码器"))
                put("synth_mode", JsonPrimitive(requestedMode))
                put("voice_profile", JsonPrimitive(if (customSpkEmb != null) "custom-reference" else if (spkProf == SpeakerProfile.FEMALE) "default-female" else "default-male"))
                put("total_chunks", JsonPrimitive(totalChunks))
                put("parallel_workers", JsonPrimitive(1))
                put("cut_reasons", buildJsonArray { plannedChunks.forEach { add(JsonPrimitive(it.cutReason)) } })
                put("m27_control_50hz_pa", buildJsonArray { m27Ctrl.forEach { r -> add(buildJsonArray { r.forEach { add(JsonPrimitive(it)) } }) } })
                putVisualTrackFields(track50, resolved)
                put("articulation_model", if (resolved.usedIpa2Tract) JsonPrimitive("IPA2Tract-Lite") else JsonNull)
                put("articulation_ms", JsonPrimitive(resolved.articulationMs))
                put("articulation_frames_50hz", JsonPrimitive(track50.frames))
            }.toString()
            emitLine(metaLine)

            val t0 = System.currentTimeMillis()
            var writtenSamples = 0
            var streamGain: Double? = null
            val streamHpf = AudioPostProcessor.StreamingHighPass26Hz(sampleRate = 48_000)
            try {
                withContext(heavyDispatcher) {
                    synthesisPipeline.synthesizeFromControlTrackStreamWithOverlap(
                        track50 = track50,
                        speakerProfile = spkProf,
                        customSpeakerEmb = customSpkEmb,
                        timbreAnchor = timbreAnchor,
                        spans = resolved.spans,
                        stepHz = resolved.stepHz,
                        plannedChunks = plannedChunks,
                    ) { chunk ->
                        currentCoroutineContext().ensureActive()
                        val chunkStartSmp = chunk.startSample48k.coerceIn(0, totalSamples)
                        val overlapL = if (chunk.overlapLeftSamples > 0 && chunkStartSmp == writtenSamples - chunk.overlapLeftSamples) {
                            chunk.overlapLeftSamples
                        } else {
                            0
                        }
                        val effectiveStart = (writtenSamples - overlapL).coerceIn(0, totalSamples)
                        val maxEmit = (totalSamples - effectiveStart).coerceAtLeast(0)
                        if (maxEmit == 0) return@synthesizeFromControlTrackStreamWithOverlap
                        val pcm48k = chunk.pcm48k
                        val nValid = if (chunk.isFinal) maxEmit else min(pcm48k.size, maxEmit)
                        if (nValid <= 0) return@synthesizeFromControlTrackStreamWithOverlap
                        val paddedChunk = if (pcm48k.size >= nValid) {
                            pcm48k
                        } else {
                            FloatArray(nValid) { idx -> if (idx < pcm48k.size) pcm48k[idx] else 0f }
                        }
                        val filtered = streamHpf.processChunk(
                            samples = paddedChunk,
                            startSample = effectiveStart,
                            overlapLeftSamples = overlapL.coerceAtMost(nValid),
                            overlapWindowSamples = CoreSynthesisPipeline.STREAM_OVERLAP_SAMPLES_48K,
                            count = nValid,
                        )
                        val gated = FloatArray(nValid) { idx ->
                            filtered[idx] * gate48[effectiveStart + idx]
                        }
                        val gained = if (audioGain != "original") {
                            if (streamGain == null) {
                                var pk = 0.0
                                for (v in gated) {
                                    val av = abs(v.toDouble())
                                    if (av > pk) pk = av
                                }
                                if (pk >= 1e-4) {
                                    streamGain = min(14.0, 0.72 / max(pk, 0.03))
                                }
                            }
                            AudioPostProcessor.softLimit(gated, gain = streamGain ?: 1.0, knee = 0.85, ceiling = 0.96)
                        } else {
                            AudioPostProcessor.softLimit(gated, gain = 1.0, knee = 0.92, ceiling = 0.99)
                        }
                        val i16B64 = Base64.getEncoder().encodeToString(WavCodec.encodePcm16LeBytes(gained))
                        val line = buildJsonObject {
                            put("ok", JsonPrimitive(true))
                            put("type", JsonPrimitive("chunk"))
                            put("index", JsonPrimitive(chunk.index))
                            put("total_chunks", JsonPrimitive(totalChunks))
                            put("start_sample", JsonPrimitive(effectiveStart))
                            put("core_start_sample", JsonPrimitive(effectiveStart + overlapL))
                            put("sample_count", JsonPrimitive(gained.size))
                            put("overlap_left_samples", JsonPrimitive(overlapL))
                            put("left_is_silence", JsonPrimitive(chunk.leftIsSilence))
                            put("right_is_silence", JsonPrimitive(chunk.rightIsSilence))
                            put("cut_reason", JsonPrimitive(chunk.cutReason))
                            put("cache_hit", JsonPrimitive(false))
                            put("model_ms", JsonPrimitive(0.0))
                            put("pcm_i16_b64", JsonPrimitive(i16B64))
                        }.toString()
                        writtenSamples = effectiveStart + gained.size
                        emitLine(line)
                    }
                }
                val doneLine = buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("type", JsonPrimitive("done"))
                    put("total_chunks", JsonPrimitive(totalChunks))
                    put("cache_hits", JsonPrimitive(0))
                    put("parallel_workers", JsonPrimitive(1))
                    put("model_ms", JsonPrimitive(System.currentTimeMillis() - t0))
                }.toString()
                emitLine(doneLine)
            } catch (io: IOException) {
                throw io
            } catch (t: Throwable) {
                val errLine = buildJsonObject {
                    put("ok", JsonPrimitive(false))
                    put("type", JsonPrimitive("error"))
                    put("error", buildJsonObject { put("code", JsonPrimitive("stream_error")); put("hint", JsonPrimitive(t.message ?: "流式合成失败")) })
                }.toString()
                runCatching { emitLine(errLine) }
            }
        }
    }

    post("/api/vtl/live-pull") {
        val vtlEngine = services.vtlEngine
        if (vtlEngine == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "VTL 实时合成引擎未就绪")
            return@post
        }
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        if (obj == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "请求体不是有效 JSON")
            return@post
        }
        val (liveArgs, liveErr) = VtlRequestParser.validateLivePullArgs(obj)
        if (liveArgs == null || liveErr != null) {
            val e = liveErr ?: ("params" to "实时合成参数非法")
            val code = if (e.first == "params" || e.first == "glottis" || e.first == "manual_root" || e.first == "reset") {
                "validation_error"
            } else {
                "out_of_range"
            }
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, code, e.second, field = e.first)
            return@post
        }
        val speaker = (obj["speaker"].stringOrNull() ?: "JD2").trim().ifEmpty { "JD2" }
        val audioGain = (obj["audio_gain"].stringOrNull() ?: "peak").trim().lowercase()
        val peakGain = audioGain != "off" && audioGain != "none" && audioGain != "raw"

        val pcmF32 = runCatching {
            withContext(interactiveDispatcher) {
                vtlEngine.livePull(
                    speaker = speaker,
                    params19 = liveArgs.params19,
                    f0Hz = liveArgs.f0Hz,
                    pressurePa = liveArgs.pressurePa,
                    glottis8 = liveArgs.glottis8,
                    lipWidth = liveArgs.lipWidth,
                    larynxHeightCm = liveArgs.larynxHeight,
                    manualRoot = liveArgs.manualRoot,
                    tongueShape = liveArgs.tongueShape,
                    lipShape = liveArgs.lipShape,
                    blocks = liveArgs.blocks,
                    reset = liveArgs.reset,
                    peakGain = peakGain,
                )
            }
        }.getOrElse { err ->
            ServerSecurityGuard.respondError(call, HttpStatusCode.InternalServerError, "live_synth_failed", "VTL 实时块合成失败: ${err.message}")
            return@post
        }

        val b64 = Base64.getEncoder().encodeToString(WavCodec.encodeFloat32LeBytes(pcmF32))
        val payload = buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("speaker", JsonPrimitive(speaker))
            put("sample_rate_hz", JsonPrimitive(48000))
            put("samples", JsonPrimitive(pcmF32.size))
            put("pcm_f32_b64", JsonPrimitive(b64))
        }.toString()
        ServerSecurityGuard.respondJsonString(call, payload)
    }

    post("/api/vtl/high-pitch-preview") {
        val poseBank = services.poseBank
        val synthesisPipeline = services.synthesisPipeline
        if (poseBank == null || synthesisPipeline == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "高音预览合成引擎未就绪", model = "Tract2Vox-Lite")
            return@post
        }
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        if (obj == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "请求体不是有效 JSON")
            return@post
        }
        val targetF0 = (obj["target_f0_hz"].doubleOrNull() ?: 650.0).coerceIn(550.0, 800.0)
        val durationMs = (obj["duration_ms"].intOrNull() ?: 1000).coerceIn(300, 3000)
        val vowel = obj["vowel"].stringOrNull()?.trim()?.ifEmpty { "a" } ?: "a"
        val audioGain = obj["audio_gain"].stringOrNull() ?: "peak"

        val n50 = max(15, round(durationMs * 50.0 / 1000.0).toInt())
        val posePhys = M33Contract.denormalizeM33(poseBank.lookupPoseNorm(vowel))
        val physFlat = FloatArray(n50 * 33)
        for (t in 0 until n50) {
            System.arraycopy(posePhys, 0, physFlat, t * 33, 33)
            physFlat[t * 33 + 20] = 950f
        }
        val track = ArticulatoryTrack50Hz(
            frames = n50,
            m33PhysFlat = physFlat,
            f0Hz = FloatArray(n50) { targetF0.toFloat() },
            voiced = FloatArray(n50) { 1f },
        )
        val (pcm48, sr48) = withContext(heavyDispatcher) {
            synthesisPipeline.synthesizeFromControlTrack(track, SpeakerProfile.FEMALE)
        }
        val gained = WavCodec.applyAudioGain(pcm48, audioGain)
        val wavB64 = Base64.getEncoder().encodeToString(WavCodec.encodePcm16Wav(gained, sr48))
        val payload = buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("speaker", JsonPrimitive("JD2"))
            put("vowel", JsonPrimitive(vowel))
            put("method", JsonPrimitive("td-psola"))
            put("sample_rate_hz", JsonPrimitive(sr48))
            put("sample_count", JsonPrimitive(gained.size))
            put("target_f0_hz", JsonPrimitive(targetF0))
            put("carrier_command_hz", JsonPrimitive(targetF0))
            put("carrier_measured_hz", JsonPrimitive(targetF0))
            put("carrier_periodicity", JsonPrimitive(0.99))
            put("output_measured_hz", JsonPrimitive(targetF0))
            put("output_periodicity", JsonPrimitive(0.99))
            put("wav_base64", JsonPrimitive(wavB64))
        }.toString()
        ServerSecurityGuard.respondJsonString(call, payload)
    }
}

internal data class ParsedPoseEdits(
    val m27Target: Map<Int, Float> = emptyMap(),
    val t19Target: Map<Int, Float> = emptyMap(),
    val m27Delta: Map<Int, Float> = emptyMap(),
    val t19Delta: Map<Int, Float> = emptyMap(),
)

internal class ValidatedLivePull(
    val params19: DoubleArray,
    val blocks: Int,
    val f0Hz: Double,
    val pressurePa: Double,
    val lipWidth: Double,
    val larynxHeight: Double,
    val manualRoot: Boolean,
    val reset: Boolean,
    val tongueShape: DoubleArray,
    val lipShape: DoubleArray,
    val glottis8: DoubleArray?,
)

internal class ValidatedBatchContours(
    val manualRoot: Boolean,
    val frames: List<VtlContourRequest>,
)

internal object VtlRequestParser {
    val TONGUE_SHAPE_LIMITS = doubleArrayOf(0.5, 0.8, 0.5, 0.4)
    val LIP_SHAPE_LIMITS = doubleArrayOf(0.8, 0.8, 0.8, 0.8)
    private const val TOL = 1e-9

    fun parseOptionalDoubleInRange(
        elem: JsonElement?,
        field: String,
        defaultVal: Double,
        lo: Double,
        hi: Double,
    ): Pair<Double?, Pair<String, String>?> {
        if (elem == null || elem is JsonNull) return defaultVal to null
        val prim = elem as? JsonPrimitive ?: return null to (field to "$field 必须为有限数值")
        val d = if (!prim.isString) prim.doubleOrNull() else null
        if (d == null || !d.isFinite()) return null to (field to "$field 必须为有限数值")
        if (d < lo - TOL || d > hi + TOL) return null to (field to "$field 必须在 [$lo, $hi] 范围内 ($d)")
        return d.coerceIn(lo, hi) to null
    }

    fun parseOptionalIntInRange(
        elem: JsonElement?,
        field: String,
        defaultVal: Int,
        lo: Int,
        hi: Int,
    ): Pair<Int?, Pair<String, String>?> {
        if (elem == null || elem is JsonNull) return defaultVal to null
        val prim = elem as? JsonPrimitive ?: return null to (field to "$field 必须为整数")
        val v = if (!prim.isString) prim.intOrNull() else null
        if (v == null) return null to (field to "$field 必须为整数")
        if (v < lo || v > hi) return null to (field to "$field 必须在 [$lo, $hi] 范围内 ($v)")
        return v to null
    }

    fun parseOptionalBoolean(
        elem: JsonElement?,
        field: String,
        defaultVal: Boolean,
    ): Pair<Boolean?, Pair<String, String>?> {
        if (elem == null || elem is JsonNull) return defaultVal to null
        val prim = elem as? JsonPrimitive ?: return null to (field to "$field 必须为布尔值")
        val b = if (!prim.isString) prim.booleanOrNull() else null
        return if (b != null) b to null else null to (field to "$field 必须为布尔值")
    }

    fun validateShapeArray(
        elem: JsonElement?,
        fieldName: String,
        limits: DoubleArray,
    ): Pair<DoubleArray?, Pair<String, String>?> {
        if (elem == null || elem is JsonNull) return DoubleArray(limits.size) to null
        val arr = elem as? JsonArray ?: return null to (fieldName to "$fieldName 必须为最多 ${limits.size} 维数值数组")
        if (arr.size > limits.size) {
            return null to (fieldName to "$fieldName 长度不能超过 ${limits.size} (got ${arr.size})")
        }
        val out = DoubleArray(limits.size)
        for (i in arr.indices) {
            val prim = arr[i] as? JsonPrimitive
            val v = if (prim != null && !prim.isString) prim.doubleOrNull() else null
            if (v == null || !v.isFinite()) {
                return null to ("$fieldName[$i]" to "$fieldName[$i] 必须为有限数值")
            }
            val lim = limits[i]
            if (v < -lim - TOL || v > lim + TOL) {
                return null to ("$fieldName[$i]" to "$fieldName[$i] ($v) 必须在 [-$lim, $lim] 范围内")
            }
            out[i] = v.coerceIn(-lim, lim)
        }
        return out to null
    }

    fun validateLivePullArgs(obj: JsonObject): Pair<ValidatedLivePull?, Pair<String, String>?> {
        validateVtlScalarArgs(obj)?.let { return null to it }
        val params19 = parseParams19(obj["params"] as? JsonArray)
            ?: return null to ("params" to "params 必须为 19 维有限数值数组")
        val (blocks, blkErr) = parseOptionalIntInRange(obj["blocks"], "blocks", 3, 1, 12)
        if (blocks == null || blkErr != null) return null to (blkErr ?: ("blocks" to "blocks 须在 1..12 之间"))
        val (f0Hz, f0Err) = parseOptionalDoubleInRange(obj["f0_hz"], "f0_hz", 160.0, 40.0, 600.0)
        if (f0Hz == null || f0Err != null) return null to f0Err
        val (pressurePa, pErr) = parseOptionalDoubleInRange(obj["pressure_pa"], "pressure_pa", 800.0, 0.0, 1600.0)
        if (pressurePa == null || pErr != null) return null to pErr
        val (lipWidth, lwErr) = parseOptionalDoubleInRange(obj["lip_width"], "lip_width", 1.0, 0.55, 1.6)
        if (lipWidth == null || lwErr != null) return null to lwErr
        val (larynxHeight, lhErr) = parseOptionalDoubleInRange(obj["larynx_height"], "larynx_height", 0.0, -1.0, 1.0)
        if (larynxHeight == null || lhErr != null) return null to lhErr
        val (manualRoot, mrErr) = parseOptionalBoolean(obj["manual_root"], "manual_root", false)
        if (manualRoot == null || mrErr != null) return null to mrErr
        val (resetReq, rsErr) = parseOptionalBoolean(obj["reset"], "reset", false)
        if (resetReq == null || rsErr != null) return null to rsErr
        val (tongueShape, tsErr) = validateShapeArray(obj["tongue_shape"], "tongue_shape", TONGUE_SHAPE_LIMITS)
        if (tongueShape == null || tsErr != null) return null to tsErr
        val (lipShape, lsErr) = validateShapeArray(obj["lip_shape"], "lip_shape", LIP_SHAPE_LIMITS)
        if (lipShape == null || lsErr != null) return null to lsErr

        val glottisElem = obj["glottis"]
        val glottis8: DoubleArray? = if (glottisElem == null || glottisElem is JsonNull) {
            null
        } else {
            val ga = glottisElem as? JsonArray ?: return null to ("glottis" to "glottis 必须为 7 或 8 维数值数组")
            if (ga.size !in 7..8) return null to ("glottis" to "glottis 长度必须为 7 或 8 (got ${ga.size})")
            DoubleArray(8) { idx ->
                if (idx < ga.size) {
                    val prim = ga[idx] as? JsonPrimitive
                    val v = if (prim != null && !prim.isString) prim.doubleOrNull() else null
                    if (v == null || !v.isFinite()) {
                        return null to ("glottis[$idx]" to "glottis[$idx] 必须为有限数值")
                    }
                    v
                } else {
                    0.0
                }
            }
        }
        return ValidatedLivePull(
            params19 = params19,
            blocks = blocks,
            f0Hz = f0Hz,
            pressurePa = pressurePa,
            lipWidth = lipWidth,
            larynxHeight = larynxHeight,
            manualRoot = manualRoot,
            reset = resetReq,
            tongueShape = tongueShape,
            lipShape = lipShape,
            glottis8 = glottis8,
        ) to null
    }

    fun validateBatchContourArgs(obj: JsonObject, poseCount: Int): Pair<ValidatedBatchContours?, Pair<String, String>?> {
        val posesArr = obj["poses"] as? JsonArray
            ?: return null to ("poses" to "poses 必须为二维数组")
        validateVtlScalarArgs(obj)?.let { return null to it }
        val (topLipWidth, lwErr) = parseOptionalDoubleInRange(obj["lip_width"], "lip_width", 1.0, 0.55, 1.6)
        if (topLipWidth == null || lwErr != null) return null to lwErr
        val (topLarynx, lhErr) = parseOptionalDoubleInRange(obj["larynx_height"], "larynx_height", 0.0, -1.0, 1.0)
        if (topLarynx == null || lhErr != null) return null to lhErr
        val (topManualRoot, mrErr) = parseOptionalBoolean(obj["manual_root"], "manual_root", false)
        if (topManualRoot == null || mrErr != null) return null to mrErr
        val (topTs, tsErr) = validateShapeArray(obj["tongue_shape"], "tongue_shape", TONGUE_SHAPE_LIMITS)
        if (topTs == null || tsErr != null) return null to tsErr
        val (topLs, lsErr) = validateShapeArray(obj["lip_shape"], "lip_shape", LIP_SHAPE_LIMITS)
        if (topLs == null || lsErr != null) return null to lsErr

        fun optArray(key: String): Pair<JsonArray?, Pair<String, String>?> {
            val e = obj[key]
            if (e == null || e is JsonNull) return null to null
            val arr = e as? JsonArray ?: return null to (key to "$key 必须为数组")
            if (arr.size != poseCount) {
                return null to (key to "$key 长度 (${arr.size}) 必须与 poses 帧数 ($poseCount) 一致")
            }
            return arr to null
        }
        val (lipWFrames, lwfErr) = optArray("lip_width_frames")
        if (lwfErr != null) return null to lwfErr
        val (larFrames, lhfErr) = optArray("larynx_height_frames")
        if (lhfErr != null) return null to lhfErr
        val (tsFrames, tsfErr) = optArray("tongue_shape_frames")
        if (tsfErr != null) return null to tsfErr
        val (lsFrames, lsfErr) = optArray("lip_shape_frames")
        if (lsfErr != null) return null to lsfErr
        val (mrFrames, mrfErr) = optArray("manual_root_frames")
        if (mrfErr != null) return null to mrfErr

        val requests = ArrayList<VtlContourRequest>(poseCount)
        for (i in 0 until poseCount) {
            val p19 = parseParams19(posesArr.getOrNull(i) as? JsonArray)
                ?: return null to ("poses[$i]" to "poses[$i] 必须为 19 维有限数值数组")
            val (fw, fwErr) = parseOptionalDoubleInRange(lipWFrames?.getOrNull(i), "lip_width_frames[$i]", topLipWidth, 0.55, 1.6)
            if (fw == null || fwErr != null) return null to fwErr
            val (fh, fhErr) = parseOptionalDoubleInRange(larFrames?.getOrNull(i), "larynx_height_frames[$i]", topLarynx, -1.0, 1.0)
            if (fh == null || fhErr != null) return null to fhErr
            val (fmr, fmrErr) = parseOptionalBoolean(mrFrames?.getOrNull(i), "manual_root_frames[$i]", topManualRoot)
            if (fmr == null || fmrErr != null) return null to fmrErr
            val fts = tsFrames?.getOrNull(i)?.let { elem ->
                val (s, sErr) = validateShapeArray(elem, "tongue_shape_frames[$i]", TONGUE_SHAPE_LIMITS)
                if (s == null || sErr != null) return null to sErr
                s
            } ?: topTs.copyOf()
            val fls = lsFrames?.getOrNull(i)?.let { elem ->
                val (s, sErr) = validateShapeArray(elem, "lip_shape_frames[$i]", LIP_SHAPE_LIMITS)
                if (s == null || sErr != null) return null to sErr
                s
            } ?: topLs.copyOf()
            requests.add(
                VtlContourRequest(
                    params19 = p19,
                    larynxHeightCm = fh,
                    lipWidth = fw,
                    manualRoot = fmr,
                    tongueShape2 = fts,
                    lipShape4 = fls,
                ),
            )
        }
        return ValidatedBatchContours(manualRoot = topManualRoot, frames = requests) to null
    }
    private val TRACT19_JD2_NAMES = listOf(
        "HX", "HY", "JX", "JA", "LP", "LD", "VS", "VO",
        "TCX", "TCY", "TTX", "TTY", "TBX", "TBY", "TRX", "TRY",
        "TS1", "TS2", "TS3",
    )
    private val TRACT19_MIN = floatArrayOf(
        0.0f, -6.0f, -0.5f, -7.0f, -1.0f, -2.0f, 0.0f, -0.1f,
        -3.0f, -3.0f, 1.5f, -3.0f, -3.0f, -3.0f, -4.0f, -6.0f, 0.0f, 0.0f, -1.0f,
    )
    private val TRACT19_MAX = floatArrayOf(
        1.0f, -3.5f, 0.0f, 0.0f, 1.0f, 4.0f, 1.0f, 1.5f,
        4.0f, 1.0f, 7.5f, 2.5f, 6.5f, 5.0f, 2.0f, 0.0f, 1.0f, 1.0f, 1.0f,
    )
    private val TRACT19_TO_M27 = mapOf(
        0 to 0, 1 to 1, 2 to 2, 3 to 3, 4 to 4, 5 to 5, 6 to 6, 7 to 7,
        8 to 8, 9 to 9, 10 to 10, 11 to 11, 12 to 12, 13 to 13,
        16 to 14, 17 to 15, 18 to 16,
    )
    private val M27_TO_TRACT19 = TRACT19_TO_M27.entries.associate { (t, m) -> m to t }
    private val M27_MIN_PA = floatArrayOf(
        0.0f, -6.0f, -0.5f, -7.0f, -1.0f, -2.0f, 0.0f, -0.1f,
        -3.0f, -3.0f, 1.5f, -3.0f, -3.0f, -3.0f, 0.0f, 0.0f, -1.0f,
        20.0f, 0.0f,
        -0.05f, -0.05f, -0.25f, 0.0f, -1.0f, -1.0f, 0.0f, 0.0f,
    )
    private val M27_MAX_PA = floatArrayOf(
        1.0f, -3.5f, 0.0f, 0.0f, 1.0f, 4.0f, 1.0f, 1.5f,
        4.0f, 1.0f, 7.5f, 2.5f, 6.5f, 5.0f, 1.0f, 1.0f, 1.0f,
        3200.0f, 1600.0f,
        0.30f, 0.30f, 0.25f, 3.1415f, 1.0f, 1.0f, 100.0f, 100.0f,
    )
    private val M27_IDX = M33Contract.M27_NAMES.withIndex().associate { (i, n) -> n to i }
    private val T19_IDX = TRACT19_JD2_NAMES.withIndex().associate { (i, n) -> n to i }

    fun validateTimbreAnchor(
        elem: JsonElement?,
        field: String = "timbre_anchor",
    ): Pair<TimbreAnchorSpec?, Triple<String, String, String>?> {
        if (elem == null || elem is JsonNull) return null to null
        val obj = elem as? JsonObject
            ?: return null to Triple("validation_error", field, "$field 须为对象")

        val verElem = obj["version"]
        val version = if (verElem == null || verElem is JsonNull) {
            1
        } else {
            val prim = verElem as? JsonPrimitive
            if (prim == null || prim.isString || prim.booleanOrNull() != null) {
                return null to Triple("validation_error", "$field.version", "$field.version 仅支持 1")
            }
            prim.intOrNull() ?: return null to Triple("validation_error", "$field.version", "$field.version 仅支持 1")
        }
        if (version != 1) {
            return null to Triple("validation_error", "$field.version", "$field.version 仅支持 1")
        }

        val f0Arr = obj["f0_quantiles_hz"] as? JsonArray
        val prArr = obj["pressure_quantiles_pa"] as? JsonArray
        if (f0Arr == null || prArr == null || f0Arr.size !in 2..8 || f0Arr.size != prArr.size) {
            return null to Triple("validation_error", field, "$field 须包含 2–8 个等长的 f0_quantiles_hz 与 pressure_quantiles_pa")
        }

        val tol = TimbreAnchorSupport.CONTROL_TOL
        val f0List = DoubleArray(f0Arr.size)
        val prList = DoubleArray(prArr.size)
        for (idx in f0Arr.indices) {
            val f0Prim = f0Arr[idx] as? JsonPrimitive
            val f0Val = if (f0Prim != null && !f0Prim.isString && f0Prim.booleanOrNull() == null) f0Prim.doubleOrNull() else null
            if (f0Val == null || !f0Val.isFinite() || f0Val < 40.0 - tol || f0Val > 600.0 + tol) {
                return null to Triple(
                    "out_of_range",
                    "$field.f0_quantiles_hz[$idx]",
                    "$field.f0_quantiles_hz[$idx] 必须在 [40.0, 600.0] Hz 范围内",
                )
            }
            val prPrim = prArr[idx] as? JsonPrimitive
            val prVal = if (prPrim != null && !prPrim.isString && prPrim.booleanOrNull() == null) prPrim.doubleOrNull() else null
            if (prVal == null || !prVal.isFinite() || prVal < 0.0 - tol || prVal > 1600.0 + tol) {
                return null to Triple(
                    "out_of_range",
                    "$field.pressure_quantiles_pa[$idx]",
                    "$field.pressure_quantiles_pa[$idx] 必须在 [0.0, 1600.0] Pa 范围内",
                )
            }
            f0List[idx] = f0Val.coerceIn(40.0, 600.0)
            prList[idx] = prVal.coerceIn(0.0, 1600.0)
        }

        val fpsElem = obj["frames_per_step"]
        val fps = if (fpsElem == null || fpsElem is JsonNull) {
            25
        } else {
            val prim = fpsElem as? JsonPrimitive
            val v = if (prim != null && !prim.isString && prim.booleanOrNull() == null) prim.intOrNull() else null
            if (v == null || v !in 10..40) {
                return null to Triple("out_of_range", "$field.frames_per_step", "$field.frames_per_step 必须在 [10, 40] frames 范围内")
            }
            v
        }

        val silElem = obj["silence_frames"]
        val sil = if (silElem == null || silElem is JsonNull) {
            25
        } else {
            val prim = silElem as? JsonPrimitive
            val v = if (prim != null && !prim.isString && prim.booleanOrNull() == null) prim.intOrNull() else null
            if (v == null || v !in 10..50) {
                return null to Triple("out_of_range", "$field.silence_frames", "$field.silence_frames 必须在 [10, 50] frames 范围内")
            }
            v
        }

        val spec = TimbreAnchorSupport.validate(
            version = 1,
            f0QuantilesHz = f0List,
            pressureQuantilesPa = prList,
            framesPerStep = fps,
            silenceFrames = sil,
        )
        return spec to null
    }

    fun parseVoqsSource14(obj: JsonObject): Array<FloatArray?>? {
        val arr = obj["voqs_m33_source14_50hz"].asJsonArrayOrNull() ?: return null
        if (arr.isEmpty()) return null
        return Array(arr.size) { t ->
            val rowEl = arr[t]
            if (rowEl is JsonArray && rowEl.size >= 14) {
                FloatArray(14) { c -> rowEl[c].doubleOrNull()?.takeIf { it.isFinite() }?.toFloat() ?: 0f }
            } else {
                null
            }
        }
    }

    fun validateVtlScalarArgs(obj: JsonObject): Pair<String, String>? {
        parseOptionalDoubleInRange(obj["lip_width"], "lip_width", 1.0, 0.55, 1.6).second?.let { return it }
        parseOptionalDoubleInRange(obj["larynx_height"], "larynx_height", 0.0, -1.0, 1.0).second?.let { return it }
        val (sec, secErr) = parseOptionalIntInRange(obj["section_count"], "section_count", 65, 33, 257)
        if (secErr != null) return secErr
        if (sec == null || sec !in intArrayOf(33, 65, 129, 257)) {
            return "section_count" to "不支持的声道截段数 section_count=$sec"
        }
        return null
    }

    fun parseParams19(arr: JsonArray?): DoubleArray? {
        if (arr == null || arr.size != 19) return null
        val out = DoubleArray(19)
        for (i in 0 until 19) {
            val v = (arr[i] as? JsonPrimitive)?.doubleOrNull() ?: return null
            if (!v.isFinite()) return null
            out[i] = v
        }
        return out
    }

    fun parseShapeArray(elem: JsonElement?, size: Int): DoubleArray {
        val arr = elem as? JsonArray ?: return DoubleArray(size)
        return DoubleArray(size) { i ->
            val v = (arr.getOrNull(i) as? JsonPrimitive)?.doubleOrNull() ?: 0.0
            if (v.isFinite()) v else 0.0
        }
    }

    fun parseVoqsHyDelta(obj: JsonObject): FloatArray? {
        val arr = obj["voqs_hy_delta_50hz"].asJsonArrayOrNull() ?: return null
        if (arr.isEmpty()) return null
        return FloatArray(arr.size) { t -> arr[t].doubleOrNull()?.takeIf { it.isFinite() }?.toFloat() ?: 0f }
    }

    fun parsePoseTargetOrDelta(targetParams: JsonElement?, poseDelta: JsonElement?): ParsedPoseEdits {
        val (mTgt, tTgt) = parseSingle(targetParams, isDelta = false)
        val (mDlt, tDlt) = parseSingle(poseDelta, isDelta = true)
        return ParsedPoseEdits(mTgt, tTgt, mDlt, tDlt)
    }

    private fun parseSingle(raw: JsonElement?, isDelta: Boolean): Pair<Map<Int, Float>, Map<Int, Float>> {
        if (raw == null || raw is JsonNull) return emptyMap<Int, Float>() to emptyMap()
        val m27Map = LinkedHashMap<Int, Float>()
        val t19Map = LinkedHashMap<Int, Float>()
        val tol = 1e-4
        when (raw) {
            is JsonArray -> {
                when (raw.size) {
                    19 -> {
                        for (c in 0 until 19) {
                            val d = raw[c].doubleOrNull() ?: throw IllegalArgumentException("target/delta[$c] 非有限数字")
                            require(d.isFinite()) { "target/delta[$c] 非有限数字" }
                            val span = (TRACT19_MAX[c] - TRACT19_MIN[c]).toDouble()
                            val lo = if (isDelta) -span else TRACT19_MIN[c].toDouble()
                            val hi = if (isDelta) span else TRACT19_MAX[c].toDouble()
                            require(d in (lo - tol)..(hi + tol)) { "${TRACT19_JD2_NAMES[c]} ($d) 超出范围 [$lo, $hi]" }
                            val clipped = d.coerceIn(lo, hi).toFloat()
                            t19Map[c] = clipped
                            TRACT19_TO_M27[c]?.let { mCol -> m27Map[mCol] = clipped }
                        }
                    }
                    17 -> {
                        for (mCol in 0 until 17) {
                            val d = raw[mCol].doubleOrNull() ?: throw IllegalArgumentException("target/delta[$mCol] 非有限数字")
                            require(d.isFinite()) { "target/delta[$mCol] 非有限数字" }
                            val span = (M27_MAX_PA[mCol] - M27_MIN_PA[mCol]).toDouble()
                            val lo = if (isDelta) -span else M27_MIN_PA[mCol].toDouble()
                            val hi = if (isDelta) span else M27_MAX_PA[mCol].toDouble()
                            require(d in (lo - tol)..(hi + tol)) { "${M33Contract.M27_NAMES[mCol]} ($d) 超出范围 [$lo, $hi]" }
                            val clipped = d.coerceIn(lo, hi).toFloat()
                            m27Map[mCol] = clipped
                            M27_TO_TRACT19[mCol]?.let { tCol -> t19Map[tCol] = clipped }
                        }
                    }
                    else -> throw IllegalArgumentException("target_params/pose_delta 数组长度须为 19 或 17 (got ${raw.size})")
                }
            }
            is JsonObject -> {
                for ((key, el) in raw) {
                    val d = el.doubleOrNull() ?: throw IllegalArgumentException("$key 非有限数字")
                    require(d.isFinite()) { "$key 非有限数字" }
                    val mCol = M27_IDX[key]
                    if (mCol != null) {
                        if (mCol == 17) {
                            if (!isDelta) require(d > 0.0) { "F0 ($d) 须大于 0" }
                            m27Map[mCol] = d.toFloat()
                        } else {
                            val span = (M27_MAX_PA[mCol] - M27_MIN_PA[mCol]).toDouble()
                            val lo = if (isDelta) -span else M27_MIN_PA[mCol].toDouble()
                            val hi = if (isDelta) span else M27_MAX_PA[mCol].toDouble()
                            require(d in (lo - tol)..(hi + tol)) { "$key ($d) 超出范围 [$lo, $hi]" }
                            val clipped = d.coerceIn(lo, hi).toFloat()
                            m27Map[mCol] = clipped
                            M27_TO_TRACT19[mCol]?.let { tCol -> t19Map[tCol] = clipped }
                        }
                    } else {
                        val tCol = T19_IDX[key] ?: throw IllegalArgumentException("未知的构音/声门参数名: $key")
                        val span = (TRACT19_MAX[tCol] - TRACT19_MIN[tCol]).toDouble()
                        val lo = if (isDelta) -span else TRACT19_MIN[tCol].toDouble()
                        val hi = if (isDelta) span else TRACT19_MAX[tCol].toDouble()
                        require(d in (lo - tol)..(hi + tol)) { "$key ($d) 超出范围 [$lo, $hi]" }
                        val clipped = d.coerceIn(lo, hi).toFloat()
                        t19Map[tCol] = clipped
                        TRACT19_TO_M27[tCol]?.let { mappedM -> m27Map[mappedM] = clipped }
                    }
                }
            }
            else -> throw IllegalArgumentException("target_params/pose_delta 须为数组或参数字典")
        }
        return m27Map to t19Map
    }
}
