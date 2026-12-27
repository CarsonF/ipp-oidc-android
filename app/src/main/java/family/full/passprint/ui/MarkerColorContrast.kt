package family.full.passprint.ui

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** Contrast-aware marker bar color adaptation using WCAG 2.1 relative luminance. */
object MarkerColorContrast {
    const val MIN_CONTRAST_RATIO: Double = 3.0
    private const val VIBRANT_SATURATION_THRESHOLD: Double = 0.35
    private const val DEFAULT_LIGHT_NEUTRAL_ARGB: Long = 0xFFD8D8D8L
    private const val DEFAULT_DARK_NEUTRAL_ARGB: Long = 0xFF424242L

    fun adaptColors(
        colors: List<Long>,
        trackArgb: Long,
        onDarkTrackArgb: Long = DEFAULT_LIGHT_NEUTRAL_ARGB,
        onLightTrackArgb: Long = DEFAULT_DARK_NEUTRAL_ARGB,
    ): List<Long> = colors.map { color ->
        adaptColor(
            colorArgb = color,
            trackArgb = trackArgb,
            onDarkTrackArgb = onDarkTrackArgb,
            onLightTrackArgb = onLightTrackArgb,
        )
    }

    fun adaptColor(
        colorArgb: Long,
        trackArgb: Long,
        onDarkTrackArgb: Long = DEFAULT_LIGHT_NEUTRAL_ARGB,
        onLightTrackArgb: Long = DEFAULT_DARK_NEUTRAL_ARGB,
    ): Long {
        if (contrastRatio(colorArgb, trackArgb) >= MIN_CONTRAST_RATIO) {
            return colorArgb
        }
        // Preserve vibrant chromatic ink colors (such as cyan, magenta, yellow) as-is.
        if (hsvSaturation(colorArgb) >= VIBRANT_SATURATION_THRESHOLD) {
            return colorArgb
        }
        val trackIsDark = relativeLuminance(trackArgb) < 0.5
        val preferred = if (trackIsDark) onDarkTrackArgb else onLightTrackArgb
        if (contrastRatio(preferred, trackArgb) >= 4.5) {
            return preferred
        }
        return if (trackIsDark) DEFAULT_LIGHT_NEUTRAL_ARGB else DEFAULT_DARK_NEUTRAL_ARGB
    }

    fun contrastRatio(firstArgb: Long, secondArgb: Long): Double {
        val l1 = relativeLuminance(firstArgb)
        val l2 = relativeLuminance(secondArgb)
        val lighter = max(l1, l2)
        val darker = min(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }

    fun relativeLuminance(argb: Long): Double {
        val r = linearizeChannel(((argb shr 16) and 0xFFL).toInt())
        val g = linearizeChannel(((argb shr 8) and 0xFFL).toInt())
        val b = linearizeChannel((argb and 0xFFL).toInt())
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    //#region Helpers
    private fun linearizeChannel(channel: Int): Double {
        val s = channel / 255.0
        return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
    }

    private fun hsvSaturation(argb: Long): Double {
        val r = ((argb shr 16) and 0xFFL).toInt()
        val g = ((argb shr 8) and 0xFFL).toInt()
        val b = (argb and 0xFFL).toInt()
        val maxVal = max(r, max(g, b))
        if (maxVal == 0) return 0.0
        val minVal = min(r, min(g, b))
        return (maxVal - minVal).toDouble() / maxVal.toDouble()
    }
    //#endregion
}
