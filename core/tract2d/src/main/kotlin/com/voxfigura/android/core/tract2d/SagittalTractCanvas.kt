package com.voxfigura.android.core.tract2d

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.voxfigura.android.core.design.VoxTheme
import com.voxfigura.android.core.domain.VtlTractFrame2D
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.min
import kotlin.math.roundToInt

@Immutable
data class TractPose2D(
    val phoneLabel: String = "ə",
    val f1Hz: Int = 520,
    val f2Hz: Int = 1480,
    val minAreaCm2: Float = 0.85f,
    val jawOpen: Float = 0.35f,      // 0..1
    val tongueFront: Float = 0.50f,  // 0 (back) .. 1 (front)
    val tongueHigh: Float = 0.45f,   // 0 (low) .. 1 (high)
    val lipOpen: Float = 0.55f,      // 0 (closed) .. 1 (wide)
    val velumOpen: Float = 0.0f,     // 0 (oral) .. 1 (nasal)
)

@Immutable
data class HeadSilhouetteData(
    val vertexCount: Int,
    val triangleCount: Int,
)

@Serializable
private data class RegisteredHeadJson(
    val outline: List<List<Float>> = emptyList(),
    val nasal: List<List<List<Float>>> = emptyList(),
)

class RegisteredHeadContours(
    val outline: FloatArray,
    val nasalLoops: List<FloatArray>,
)

object RegisteredHeadAsset {
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var cached: RegisteredHeadContours? = null

    fun loadOrNull(context: Context): RegisteredHeadContours? {
        cached?.let { return it }
        return synchronized(this) {
            cached?.let { return@synchronized it }
            runCatching {
                val raw = context.assets.open("voxfigura/anatomy/registered-head.json")
                    .bufferedReader(Charsets.UTF_8)
                    .use { it.readText() }
                val parsed = json.decodeFromString<RegisteredHeadJson>(raw)
                val out = FloatArray(parsed.outline.size * 2)
                for (i in parsed.outline.indices) {
                    out[i * 2] = parsed.outline[i].getOrElse(0) { 0f }
                    out[i * 2 + 1] = parsed.outline[i].getOrElse(1) { 0f }
                }
                val nasal = parsed.nasal.map { loop ->
                    FloatArray(loop.size * 2).also { arr ->
                        for (i in loop.indices) {
                            arr[i * 2] = loop[i].getOrElse(0) { 0f }
                            arr[i * 2 + 1] = loop[i].getOrElse(1) { 0f }
                        }
                    }
                }
                RegisteredHeadContours(out, nasal).also { cached = it }
            }.getOrNull()
        }
    }
}

object HeadAssetLoader {
    fun inspect(context: Context): HeadSilhouetteData {
        return runCatching {
            val raw = context.assets.open("voxfigura/anatomy/head.json")
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
            val vIdx = raw.indexOf("\"vertices\"")
            val tIdx = raw.indexOf("\"triangles\"")
            val approxVerts = if (vIdx >= 0 && tIdx > vIdx) raw.substring(vIdx, tIdx).count { it == ',' } / 3 else 0
            val approxTris = if (tIdx >= 0) raw.substring(tIdx).count { it == ',' } / 3 else 0
            HeadSilhouetteData(approxVerts, approxTris)
        }.getOrDefault(HeadSilhouetteData(0, 0))
    }
}

/**
 * CAD-style 2D mid-sagittal vocal tract visualizer styled in Editorial Phonetic Lab tokens.
 * Renders real 9-contour VTL 2.4 JD2 geometry + `registered-head.json` anatomical profile when
 * [vtlFrame] is available, falling back to procedural vector geometry otherwise.
 */
@Composable
fun SagittalTractCanvas(
    pose: TractPose2D,
    modifier: Modifier = Modifier,
    vtlFrame: VtlTractFrame2D? = null,
    playbackProgress: Float? = null,
) {
    val c = VoxTheme.colors
    val a = VoxTheme.anatomy
    val context = LocalContext.current
    val headContours = remember(context) { RegisteredHeadAsset.loadOrNull(context) }

    val displayF1 = vtlFrame?.f1Hz?.roundToInt() ?: pose.f1Hz
    val displayF2 = vtlFrame?.f2Hz?.roundToInt() ?: pose.f2Hz
    val displayAmin = vtlFrame?.minAreaCm2 ?: pose.minAreaCm2
    val displayPhone = vtlFrame?.phoneLabel?.ifBlank { pose.phoneLabel } ?: pose.phoneLabel

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = c.tractStageBg,
        border = BorderStroke(1.dp, c.border),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    MetricChip("F1", "$displayF1 Hz", a.f0Curve)
                    MetricChip("F2", "$displayF2 Hz", a.airway)
                    MetricChip("Amin", "${"%.2f".format(displayAmin)} cm²", a.pressurePr)
                }
                Box(
                    modifier = Modifier
                        .background(c.selected, RoundedCornerShape(8.dp))
                        .border(1.dp, c.accent, RoundedCornerShape(8.dp))
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = "[$displayPhone]",
                        style = VoxTheme.type.ipaCard.copy(color = c.accent),
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(196.dp),
            ) {
                val frame = vtlFrame
                if (frame != null && frame.contours.size == 9 && frame.contours[6].size >= 6) {
                    drawRealVtlFrame(
                        frame = frame,
                        head = headContours,
                        borderColor = c.border,
                        surfaceColor = c.surface,
                        headColor = a.headContour,
                        palateColor = a.palateWall,
                        velumColor = a.velum,
                        tongueFillColor = a.tongueFill,
                        tongueStrokeColor = a.tongueStroke,
                        airwayColor = a.airway,
                    )
                } else {
                    drawFallbackPose(
                        pose = pose,
                        borderColor = c.border,
                        headColor = a.headContour,
                        palateColor = a.palateWall,
                        velumColor = a.velum,
                        tongueFillColor = a.tongueFill,
                        tongueStrokeColor = a.tongueStroke,
                        airwayColor = a.airway,
                    )
                }

                if (playbackProgress != null && playbackProgress in 0f..1f) {
                    val trackY = size.height - 2.dp.toPx()
                    drawLine(
                        color = c.border,
                        start = Offset(0f, trackY),
                        end = Offset(size.width, trackY),
                        strokeWidth = 2.dp.toPx(),
                    )
                    drawRect(
                        color = c.accent,
                        topLeft = Offset(0f, trackY - 1.dp.toPx()),
                        size = Size(size.width * playbackProgress, 2.dp.toPx()),
                    )
                }
            }
        }
    }
}

private fun DrawScope.drawRealVtlFrame(
    frame: VtlTractFrame2D,
    head: RegisteredHeadContours?,
    borderColor: androidx.compose.ui.graphics.Color,
    surfaceColor: androidx.compose.ui.graphics.Color,
    headColor: androidx.compose.ui.graphics.Color,
    palateColor: androidx.compose.ui.graphics.Color,
    velumColor: androidx.compose.ui.graphics.Color,
    tongueFillColor: androidx.compose.ui.graphics.Color,
    tongueStrokeColor: androidx.compose.ui.graphics.Color,
    airwayColor: androidx.compose.ui.graphics.Color,
) {
    // Focused VTL anatomical viewBox (cm, y-svg = -y_vtl) matching upstream stage orientation
    val viewXMin = -9.8f
    val viewW = 18.4f
    val viewYMin = -8.2f
    val viewH = 17.0f
    val scale = min(size.width / viewW, size.height / viewH)
    val originX = (size.width - viewW * scale) * 0.5f - viewXMin * scale
    val originY = (size.height - viewH * scale) * 0.5f - viewYMin * scale

    fun mapX(vx: Float): Float = originX + vx * scale
    fun mapY(vyUp: Float): Float = originY - vyUp * scale

    clipRect {
        // 1 cm coordinate reticle & origin crosshair
        val dash = PathEffect.dashPathEffect(floatArrayOf(5f, 5f), 0f)
        drawLine(borderColor.copy(alpha = 0.45f), Offset(mapX(-9.0f), mapY(0f)), Offset(mapX(8.2f), mapY(0f)), pathEffect = dash)
        drawLine(borderColor.copy(alpha = 0.45f), Offset(mapX(0f), mapY(7.8f)), Offset(mapX(0f), mapY(-7.8f)), pathEffect = dash)

        if (head != null && head.outline.size >= 6) {
            val headPath = buildPathFromFlat(head.outline, closed = true, ::mapX, ::mapY)
            drawPath(headPath, color = headColor.copy(alpha = 0.08f))
            drawPath(
                headPath,
                color = headColor.copy(alpha = 0.72f),
                style = Stroke(width = 1.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
            for (loop in head.nasalLoops) {
                if (loop.size >= 6) {
                    val np = buildPathFromFlat(loop, closed = true, ::mapX, ::mapY)
                    drawPath(np, color = airwayColor.copy(alpha = 0.14f))
                    drawPath(
                        np,
                        color = headColor.copy(alpha = 0.45f),
                        style = Stroke(width = 1.0.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                    )
                }
            }
        }

        val c = frame.contours
        // 0 = UPPER_COVER, 1 = LOWER_COVER
        if (c[0].size >= 4) {
            val smoothUp = chaikinFlat(c[0], iterations = 2, closed = false)
            drawPath(
                buildPathFromFlat(smoothUp, closed = false, ::mapX, ::mapY),
                color = palateColor,
                style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }
        if (c[1].size >= 4) {
            val smoothLo = chaikinFlat(c[1], iterations = 2, closed = false)
            drawPath(
                buildPathFromFlat(smoothLo, closed = false, ::mapX, ::mapY),
                color = palateColor.copy(alpha = 0.72f),
                style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }

        // 2 = UPPER_TEETH, 3 = LOWER_TEETH
        for (teethIdx in intArrayOf(2, 3)) {
            if (c[teethIdx].size >= 6) {
                val tp = buildPathFromFlat(c[teethIdx], closed = true, ::mapX, ::mapY)
                drawPath(tp, color = surfaceColor)
                drawPath(tp, color = headColor.copy(alpha = 0.65f), style = Stroke(width = 1.1.dp.toPx(), join = StrokeJoin.Round))
            }
        }

        // 7 = UVULA (soft palate tip), 8 = EPIGLOTTIS
        if (c[7].size >= 4) {
            val uv = chaikinFlat(c[7], iterations = 2, closed = false)
            drawPath(
                buildPathFromFlat(uv, closed = false, ::mapX, ::mapY),
                color = velumColor,
                style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }
        if (c[8].size >= 4) {
            val epi = chaikinFlat(c[8], iterations = 2, closed = false)
            drawPath(
                buildPathFromFlat(epi, closed = false, ::mapX, ::mapY),
                color = palateColor.copy(alpha = 0.85f),
                style = Stroke(width = 2.0.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }

        // 6 = TONGUE (filled + bold stroke)
        if (c[6].size >= 6) {
            val tongueSm = chaikinFlat(c[6], iterations = 2, closed = false)
            val tongueFillPath = buildPathFromFlat(tongueSm, closed = true, ::mapX, ::mapY)
            drawPath(tongueFillPath, color = tongueFillColor)
            val tongueEdgePath = buildPathFromFlat(tongueSm, closed = false, ::mapX, ::mapY)
            drawPath(
                tongueEdgePath,
                color = tongueStrokeColor,
                style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }

        // 4 = UPPER_LIP, 5 = LOWER_LIP
        for (lipIdx in intArrayOf(4, 5)) {
            if (c[lipIdx].size >= 6) {
                val lipSm = chaikinFlat(c[lipIdx], iterations = 1, closed = true)
                val lp = buildPathFromFlat(lipSm, closed = true, ::mapX, ::mapY)
                drawPath(lp, color = tongueFillColor.copy(alpha = 0.55f))
                drawPath(
                    lp,
                    color = headColor,
                    style = Stroke(width = 1.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
        }
    }
}

private fun DrawScope.drawFallbackPose(
    pose: TractPose2D,
    borderColor: androidx.compose.ui.graphics.Color,
    headColor: androidx.compose.ui.graphics.Color,
    palateColor: androidx.compose.ui.graphics.Color,
    velumColor: androidx.compose.ui.graphics.Color,
    tongueFillColor: androidx.compose.ui.graphics.Color,
    tongueStrokeColor: androidx.compose.ui.graphics.Color,
    airwayColor: androidx.compose.ui.graphics.Color,
) {
    val w = size.width
    val h = size.height
    val gridStroke = Stroke(width = 1.dp.toPx())
    val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 6f), 0f)

    drawLine(borderColor.copy(alpha = 0.45f), Offset(w * 0.1f, h * 0.5f), Offset(w * 0.9f, h * 0.5f), pathEffect = dash)
    drawLine(borderColor.copy(alpha = 0.45f), Offset(w * 0.5f, h * 0.08f), Offset(w * 0.5f, h * 0.92f), pathEffect = dash)

    val headPath = Path().apply {
        moveTo(w * 0.16f, h * 0.88f)
        lineTo(w * 0.22f, h * 0.36f)
        quadraticTo(w * 0.26f, h * 0.12f, w * 0.54f, h * 0.12f)
        quadraticTo(w * 0.72f, h * 0.12f, w * 0.76f, h * 0.30f)
        lineTo(w * 0.83f, h * 0.44f)
        lineTo(w * 0.77f, h * 0.50f)
        lineTo(w * 0.75f, h * 0.53f)
    }
    drawPath(headPath, color = headColor, style = gridStroke)

    val palatePath = Path().apply {
        moveTo(w * 0.73f, h * 0.50f)
        quadraticTo(w * 0.62f, h * 0.34f, w * 0.44f, h * 0.34f)
        quadraticTo(w * 0.36f, h * 0.35f, w * 0.34f, h * 0.52f)
        lineTo(w * 0.34f, h * 0.88f)
    }
    drawPath(palatePath, color = palateColor, style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))

    val velumDrop = pose.velumOpen.coerceIn(0f, 1f) * h * 0.10f
    val velumPath = Path().apply {
        moveTo(w * 0.44f, h * 0.34f)
        quadraticTo(w * 0.39f, h * 0.40f + velumDrop, w * 0.38f, h * 0.49f + velumDrop)
    }
    drawPath(velumPath, color = velumColor, style = Stroke(width = 2.6.dp.toPx(), cap = StrokeCap.Round))

    val jawDrop = pose.jawOpen.coerceIn(0f, 1f) * h * 0.12f
    val lipGap = pose.lipOpen.coerceIn(0f, 1f) * h * 0.08f
    val jawPath = Path().apply {
        moveTo(w * 0.74f, h * 0.56f + lipGap)
        lineTo(w * 0.75f, h * 0.68f + jawDrop)
        quadraticTo(w * 0.68f, h * 0.80f + jawDrop * 0.4f, w * 0.50f, h * 0.84f)
    }
    drawPath(jawPath, color = headColor, style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round))

    val tcX = w * (0.43f + pose.tongueFront.coerceIn(0f, 1f) * 0.18f)
    val tcY = h * (0.64f - pose.tongueHigh.coerceIn(0f, 1f) * 0.24f) + jawDrop * 0.35f
    val tipX = w * (0.63f + pose.tongueFront.coerceIn(0f, 1f) * 0.08f)
    val tipY = h * (0.60f - pose.tongueHigh.coerceIn(0f, 1f) * 0.14f) + jawDrop * 0.45f

    val tonguePath = Path().apply {
        moveTo(w * 0.43f, h * 0.86f)
        quadraticTo(w * 0.40f, h * 0.68f, tcX - w * 0.05f, tcY)
        quadraticTo(tcX + w * 0.07f, tcY - h * 0.04f, tipX, tipY)
        quadraticTo(w * 0.66f, h * 0.72f + jawDrop * 0.4f, w * 0.54f, h * 0.86f)
        close()
    }
    drawPath(tonguePath, color = tongueFillColor)
    drawPath(tonguePath, color = tongueStrokeColor, style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))

    val airwayPath = Path().apply {
        moveTo(w * 0.39f, h * 0.84f)
        quadraticTo(w * 0.38f, h * 0.45f, tcX, tcY - h * 0.06f)
        quadraticTo(w * 0.68f, h * 0.48f, w * 0.78f, h * 0.53f + lipGap * 0.4f)
    }
    drawPath(
        airwayPath,
        color = airwayColor.copy(alpha = 0.85f),
        style = Stroke(width = 1.6.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 5f), 0f)),
    )
}

private inline fun buildPathFromFlat(
    xy: FloatArray,
    closed: Boolean,
    mapX: (Float) -> Float,
    mapY: (Float) -> Float,
): Path {
    val p = Path()
    if (xy.size < 4) return p
    p.moveTo(mapX(xy[0]), mapY(xy[1]))
    var i = 2
    while (i + 1 < xy.size) {
        p.lineTo(mapX(xy[i]), mapY(xy[i + 1]))
        i += 2
    }
    if (closed) p.close()
    return p
}

private fun chaikinFlat(pts: FloatArray, iterations: Int, closed: Boolean): FloatArray {
    val n = pts.size / 2
    if (n < 3 || iterations <= 0) return pts
    var cur = pts
    repeat(iterations) {
        val count = cur.size / 2
        val out = FloatArray(((if (closed) count * 2 else (count - 1) * 2 + 2)) * 2)
        var k = 0
        if (!closed) {
            out[k++] = cur[0]
            out[k++] = cur[1]
        }
        val m = if (closed) count else count - 1
        for (i in 0 until m) {
            val j = (i + 1) % count
            val ax = cur[i * 2]; val ay = cur[i * 2 + 1]
            val bx = cur[j * 2]; val by = cur[j * 2 + 1]
            out[k++] = ax * 0.75f + bx * 0.25f
            out[k++] = ay * 0.75f + by * 0.25f
            out[k++] = ax * 0.25f + bx * 0.75f
            out[k++] = ay * 0.25f + by * 0.75f
        }
        if (!closed) {
            out[k++] = cur[(count - 1) * 2]
            out[k++] = cur[(count - 1) * 2 + 1]
        }
        cur = out.copyOf(k)
    }
    return cur
}

@Composable
private fun MetricChip(label: String, value: String, color: androidx.compose.ui.graphics.Color) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(text = label, style = VoxTheme.type.label.copy(color = color))
        Text(text = value, style = VoxTheme.type.metricMono)
    }
}
