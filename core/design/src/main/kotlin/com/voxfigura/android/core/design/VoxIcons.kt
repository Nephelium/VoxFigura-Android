package com.voxfigura.android.core.design

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * 1.6dp linear stroke vector icons aligned with Editorial Phonetic Lab.
 * Zero UI Emoji.
 */
object VoxIcons {

    private fun strokeIcon(name: String, block: ImageVector.Builder.() -> Unit): ImageVector {
        return ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply(block).build()
    }

    private val strokeBrush = SolidColor(Color.Black)

    val Synth: ImageVector by lazy {
        strokeIcon("Synth") {
            path(
                stroke = strokeBrush,
                strokeLineWidth = 1.6f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
                pathFillType = PathFillType.NonZero,
            ) {
                moveTo(3f, 12f)
                horizontalLineTo(6f)
                lineTo(8.5f, 5.5f)
                lineTo(11.5f, 18.5f)
                lineTo(14.5f, 8.5f)
                lineTo(17f, 14.5f)
                lineTo(18.5f, 12f)
                horizontalLineTo(21f)
            }
        }
    }

    val IpaTable: ImageVector by lazy {
        strokeIcon("IpaTable") {
            path(
                stroke = strokeBrush,
                strokeLineWidth = 1.6f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(4f, 5f); horizontalLineTo(20f); verticalLineTo(19f); horizontalLineTo(4f); close()
                moveTo(4f, 10f); horizontalLineTo(20f)
                moveTo(12f, 5f); verticalLineTo(19f)
            }
        }
    }

    val Lexicon: ImageVector by lazy {
        strokeIcon("Lexicon") {
            path(
                stroke = strokeBrush,
                strokeLineWidth = 1.6f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(5f, 4.5f); horizontalLineTo(18f); verticalLineTo(19.5f); horizontalLineTo(5f); close()
                moveTo(8.5f, 4.5f); verticalLineTo(19.5f)
                moveTo(11.5f, 9f); horizontalLineTo(15.5f)
                moveTo(11.5f, 13f); horizontalLineTo(15.5f)
            }
        }
    }

    val Mirror: ImageVector by lazy {
        strokeIcon("Mirror") {
            path(
                stroke = strokeBrush,
                strokeLineWidth = 1.6f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(12f, 3.5f); arcToRelative(3f, 3f, 0f, false, true, 3f, 3f); verticalLineTo(11.5f)
                arcToRelative(3f, 3f, 0f, false, true, -6f, 0f); verticalLineTo(6.5f)
                arcToRelative(3f, 3f, 0f, false, true, 3f, -3f)
                moveTo(6.5f, 11.5f); arcToRelative(5.5f, 5.5f, 0f, false, false, 11f, 0f)
                moveTo(12f, 17f); verticalLineTo(20.5f)
                moveTo(8.5f, 20.5f); horizontalLineTo(15.5f)
            }
        }
    }

    val Resources: ImageVector by lazy {
        strokeIcon("Resources") {
            path(
                stroke = strokeBrush,
                strokeLineWidth = 1.6f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(12f, 4f); verticalLineTo(14.5f)
                moveTo(8f, 10.5f); lineTo(12f, 14.5f); lineTo(16f, 10.5f)
                moveTo(4.5f, 16.5f); verticalLineTo(19f); horizontalLineTo(19.5f); verticalLineTo(16.5f)
            }
        }
    }

    val ThemeSwitch: ImageVector by lazy {
        strokeIcon("ThemeSwitch") {
            path(
                stroke = strokeBrush,
                strokeLineWidth = 1.6f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(12f, 3.5f); verticalLineTo(5.5f)
                moveTo(12f, 18.5f); verticalLineTo(20.5f)
                moveTo(3.5f, 12f); horizontalLineTo(5.5f)
                moveTo(18.5f, 12f); horizontalLineTo(20.5f)
                moveTo(12f, 8f); arcToRelative(4f, 4f, 0f, true, false, 0f, 8f); arcToRelative(4f, 4f, 0f, true, false, 0f, -8f)
            }
        }
    }

    val Play: ImageVector by lazy {
        strokeIcon("Play") {
            path(
                stroke = strokeBrush,
                strokeLineWidth = 1.6f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(7f, 5f); lineTo(19f, 12f); lineTo(7f, 19f); close()
            }
        }
    }

    val Stop: ImageVector by lazy {
        strokeIcon("Stop") {
            path(
                stroke = strokeBrush,
                strokeLineWidth = 1.6f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(6.5f, 6.5f); horizontalLineTo(17.5f); verticalLineTo(17.5f); horizontalLineTo(6.5f); close()
            }
        }
    }
}
