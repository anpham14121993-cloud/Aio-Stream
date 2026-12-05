package com.nuvio.tv.ui.screens.player

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/** Default setting value (~70.6% luminance) matching [capSubtitleHighlight] and the legacy 180/255 cap. */
internal const val DEFAULT_HDR_OVERLAY_BRIGHTNESS_PERCENT = 58

/** White ends at the same level as [capSubtitleHighlight]. */
internal const val HDR_OVERLAY_COLOR_SCALE = 180f / 255f

/**
 * Maps a 0..100 user HDR GUI brightness setting to a linear RGB multiplier in [0.30, 1.00],
 * following Kodi's Android HDR GUI peak formula: `(0.7 * percent + 30) / 100`.
 * At [DEFAULT_HDR_OVERLAY_BRIGHTNESS_PERCENT] (58), returns exact [HDR_OVERLAY_COLOR_SCALE] (180/255).
 */
internal fun hdrOverlayColorScale(brightnessPercent: Int = DEFAULT_HDR_OVERLAY_BRIGHTNESS_PERCENT): Float {
    val clamped = brightnessPercent.coerceIn(0, 100)
    if (clamped == DEFAULT_HDR_OVERLAY_BRIGHTNESS_PERCENT) return HDR_OVERLAY_COLOR_SCALE
    return (0.7f * clamped + 30f) / 100f
}

/**
 * Tones down the colours of the player overlay while keeping their opacity, so bright text and icons stop glaring
 * on HDR video and the glass behind them stays as dark as before.
 */
internal fun hdrOverlayColor(argb: Int, scale: Float = HDR_OVERLAY_COLOR_SCALE): Int {
    val s = scale.coerceIn(0.3f, 1f)
    fun channel(shift: Int) = (((argb ushr shift) and 255) * s).roundToInt().coerceIn(0, 255)
    return (argb and 0xFF000000.toInt()) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
}

private val hdrOverlayFilterCache = ConcurrentHashMap<Int, ColorFilter>()

private fun hdrOverlayFilterFor(scale: Float): ColorFilter {
    val s = scale.coerceIn(0.3f, 1f)
    val key = (s * 1000f).roundToInt()
    return hdrOverlayFilterCache.getOrPut(key) {
        ColorFilter.colorMatrix(
            ColorMatrix(
                floatArrayOf(
                    s, 0f, 0f, 0f, 0f,
                    0f, s, 0f, 0f, 0f,
                    0f, 0f, s, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
        )
    }
}

internal fun Modifier.hdrOverlayDim(
    enabled: Boolean,
    scale: Float = HDR_OVERLAY_COLOR_SCALE
): Modifier = if (!enabled || scale >= 0.999f) this else drawWithContent {
    val paint = Paint().apply { colorFilter = hdrOverlayFilterFor(scale) }
    drawIntoCanvas { canvas ->
        canvas.saveLayer(Rect(Offset.Zero, size), paint)
        drawContent()
        canvas.restore()
    }
}
