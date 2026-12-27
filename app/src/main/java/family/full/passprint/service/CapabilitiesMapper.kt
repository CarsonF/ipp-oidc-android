package family.full.passprint.service

import android.print.PrintAttributes
import android.print.PrinterCapabilitiesInfo
import android.print.PrinterId
import family.full.passprint.ipp.CupsPrinterAttributes
import family.full.passprint.ipp.IppProtocol
import family.full.passprint.ipp.IppValue
import kotlin.math.abs
import kotlin.math.roundToInt

/** Maps CUPS IPP printer attributes to Android PrintAttributes and back. */
object CapabilitiesMapper {
    fun mapCapabilities(attrs: CupsPrinterAttributes): MappedCapabilities {
        val media = mapMediaSizes(attrs.mediaSupported, attrs.mediaDefault)
        val defaultMedia = media.firstOrNull { it.pwgName == attrs.mediaDefault }
            ?: media.firstOrNull { it.pwgName == "na_letter_8.5x11in" }
            ?: media.firstOrNull()
            ?: FALLBACK_LETTER

        val (colorModesMask, defaultColorMode) = mapColorModes(
            supported = attrs.colorModesSupported,
            defaultMode = attrs.colorModeDefault,
            colorSupported = attrs.colorSupported,
        )

        val (duplexModesMask, defaultDuplexMode) = mapDuplexModes(
            supported = attrs.sidesSupported,
            defaultSide = attrs.sidesDefault,
        )

        val resolutions = mapResolutions(attrs.resolutionsSupported)
        val defaultResolution = attrs.resolutionDefault?.let { def ->
            resolutions.firstOrNull {
                it.horizontalDpi == def.horizontalDpi() && it.verticalDpi == def.verticalDpi()
            }
        } ?: resolutions.first()

        val margins = MarginsMils(
            leftMils = minMarginMils(attrs.leftMarginsHundredthsMm),
            topMils = minMarginMils(attrs.topMarginsHundredthsMm),
            rightMils = minMarginMils(attrs.rightMarginsHundredthsMm),
            bottomMils = minMarginMils(attrs.bottomMarginsHundredthsMm),
        )

        return MappedCapabilities(
            mediaSizes = media.ifEmpty { listOf(FALLBACK_LETTER) },
            defaultMedia = defaultMedia,
            colorModesMask = colorModesMask,
            defaultColorMode = defaultColorMode,
            duplexModesMask = duplexModesMask,
            defaultDuplexMode = defaultDuplexMode,
            resolutions = resolutions,
            defaultResolution = defaultResolution,
            minMargins = margins,
        )
    }

    fun toAndroidCapabilities(
        printerId: PrinterId,
        mapped: MappedCapabilities,
    ): PrinterCapabilitiesInfo {
        val builder = PrinterCapabilitiesInfo.Builder(printerId)
        for (media in mapped.mediaSizes) {
            val isDefault = media.pwgName == mapped.defaultMedia.pwgName
            builder.addMediaSize(media.toAndroidMediaSize(), isDefault)
        }
        for (res in mapped.resolutions) {
            val isDefault = res == mapped.defaultResolution
            builder.addResolution(
                PrintAttributes.Resolution(res.id, res.label, res.horizontalDpi, res.verticalDpi),
                isDefault,
            )
        }
        builder.setColorModes(mapped.colorModesMask, mapped.defaultColorMode)
        builder.setDuplexModes(mapped.duplexModesMask, mapped.defaultDuplexMode)
        builder.setMinMargins(
            PrintAttributes.Margins(
                mapped.minMargins.leftMils,
                mapped.minMargins.topMils,
                mapped.minMargins.rightMils,
                mapped.minMargins.bottomMils,
            ),
        )
        return builder.build()
    }

    fun parsePwgMedia(pwgName: String): MediaSizeSpec? {
        KNOWN_PWG_MEDIA[pwgName]?.let { return it }
        val match = PWG_MEDIA_REGEX.matchEntire(pwgName) ?: return null
        val labelBase = match.groupValues[1]
            .replace('-', ' ')
            .split(' ')
            .filter { it.isNotEmpty() }
            .joinToString(" ") { part -> part.replaceFirstChar { it.uppercaseChar() } }
        val widthVal = match.groupValues[2].toDoubleOrNull() ?: return null
        val heightVal = match.groupValues[3].toDoubleOrNull() ?: return null
        val unit = match.groupValues[4]
        val (widthMils, heightMils) = when (unit) {
            "in" -> (widthVal * 1000.0).roundToInt() to (heightVal * 1000.0).roundToInt()
            "mm" -> (widthVal / 0.0254).roundToInt() to (heightVal / 0.0254).roundToInt()
            else -> return null
        }
        if (widthMils <= 0 || heightMils <= 0) return null
        return MediaSizeSpec(
            pwgName = pwgName,
            androidId = pwgName,
            label = labelBase.ifBlank { pwgName },
            widthMils = widthMils,
            heightMils = heightMils,
        )
    }

    fun resolvePwgMediaName(
        androidMediaId: String?,
        widthMils: Int,
        heightMils: Int,
        supportedPwgMedia: List<String> = emptyList(),
    ): String? {
        if (!androidMediaId.isNullOrBlank()) {
            if (androidMediaId in supportedPwgMedia || '_' in androidMediaId) {
                KNOWN_ANDROID_ID_TO_PWG[androidMediaId]?.let { return it }
                if (androidMediaId in supportedPwgMedia) return androidMediaId
            }
            KNOWN_ANDROID_ID_TO_PWG[androidMediaId]?.let { known ->
                if (supportedPwgMedia.isEmpty() || known in supportedPwgMedia) return known
            }
        }
        val candidates = if (supportedPwgMedia.isNotEmpty()) {
            supportedPwgMedia.mapNotNull(::parsePwgMedia)
        } else {
            KNOWN_PWG_MEDIA.values.toList()
        }
        val minW = minOf(widthMils, heightMils)
        val maxH = maxOf(widthMils, heightMils)
        return candidates
            .map { spec ->
                val specMin = minOf(spec.widthMils, spec.heightMils)
                val specMax = maxOf(spec.widthMils, spec.heightMils)
                spec to (abs(specMin - minW) + abs(specMax - maxH))
            }
            .filter { (_, delta) -> delta <= 120 }
            .minByOrNull { (_, delta) -> delta }
            ?.first
            ?.pwgName
    }

    fun toIppColorMode(androidColorMode: Int): String? = when (androidColorMode) {
        PrintAttributes.COLOR_MODE_COLOR -> "color"
        PrintAttributes.COLOR_MODE_MONOCHROME -> "monochrome"
        else -> null
    }

    fun toIppSides(androidDuplexMode: Int): String? = when (androidDuplexMode) {
        PrintAttributes.DUPLEX_MODE_NONE -> "one-sided"
        PrintAttributes.DUPLEX_MODE_LONG_EDGE -> "two-sided-long-edge"
        PrintAttributes.DUPLEX_MODE_SHORT_EDGE -> "two-sided-short-edge"
        else -> null
    }

    fun toIppResolution(horizontalDpi: Int, verticalDpi: Int): IppValue.ResolutionVal? {
        if (horizontalDpi <= 0 || verticalDpi <= 0) return null
        return IppValue.ResolutionVal(horizontalDpi, verticalDpi, IppProtocol.UNIT_DPI)
    }

    //#region Mapping helpers
    private fun mapMediaSizes(supported: List<String>, defaultMedia: String?): List<MediaSizeSpec> {
        val seenIds = LinkedHashSet<String>()
        val result = mutableListOf<MediaSizeSpec>()
        val ordered = buildList {
            if (!defaultMedia.isNullOrBlank() && defaultMedia in supported) {
                add(defaultMedia)
            }
            addAll(supported)
        }
        for (pwg in ordered) {
            val spec = parsePwgMedia(pwg) ?: continue
            if (seenIds.add(spec.androidId)) {
                result.add(spec)
            }
        }
        return result
    }

    private fun mapColorModes(
        supported: List<String>,
        defaultMode: String?,
        colorSupported: Boolean,
    ): Pair<Int, Int> {
        val hasColor = colorSupported || supported.any { it == "color" || it == "process-color" }
        val hasMono = supported.any {
            it == "monochrome" || it == "auto-monochrome" || it == "process-monochrome"
        } || !hasColor

        var mask = 0
        if (hasColor) mask = mask or PrintAttributes.COLOR_MODE_COLOR
        if (hasMono) mask = mask or PrintAttributes.COLOR_MODE_MONOCHROME
        if (mask == 0) mask = PrintAttributes.COLOR_MODE_MONOCHROME

        val defaultIsMono = defaultMode == "monochrome" ||
            defaultMode == "auto-monochrome" ||
            defaultMode == "process-monochrome"
        val resolvedDefault = when {
            defaultIsMono && hasMono -> PrintAttributes.COLOR_MODE_MONOCHROME
            hasColor -> PrintAttributes.COLOR_MODE_COLOR
            else -> PrintAttributes.COLOR_MODE_MONOCHROME
        }
        return mask to resolvedDefault
    }

    private fun mapDuplexModes(supported: List<String>, defaultSide: String?): Pair<Int, Int> {
        var mask = 0
        if (supported.isEmpty() || "one-sided" in supported) {
            mask = mask or PrintAttributes.DUPLEX_MODE_NONE
        }
        if ("two-sided-long-edge" in supported) {
            mask = mask or PrintAttributes.DUPLEX_MODE_LONG_EDGE
        }
        if ("two-sided-short-edge" in supported) {
            mask = mask or PrintAttributes.DUPLEX_MODE_SHORT_EDGE
        }
        if (mask == 0) mask = PrintAttributes.DUPLEX_MODE_NONE

        val defaultMode = when (defaultSide) {
            "two-sided-long-edge" -> PrintAttributes.DUPLEX_MODE_LONG_EDGE
            "two-sided-short-edge" -> PrintAttributes.DUPLEX_MODE_SHORT_EDGE
            else -> PrintAttributes.DUPLEX_MODE_NONE
        }
        val safeDefault = if ((mask and defaultMode) != 0) defaultMode else PrintAttributes.DUPLEX_MODE_NONE
        return mask to safeDefault
    }

    private fun mapResolutions(supported: List<IppValue.ResolutionVal>): List<ResolutionSpec> {
        val mapped = supported
            .map { res ->
                val x = res.horizontalDpi()
                val y = res.verticalDpi()
                ResolutionSpec(
                    id = "${x}x${y}dpi",
                    label = if (x == y) "$x DPI" else "${x}x$y DPI",
                    horizontalDpi = x,
                    verticalDpi = y,
                )
            }
            .filter { it.horizontalDpi > 0 && it.verticalDpi > 0 }
            .distinctBy { it.horizontalDpi to it.verticalDpi }
        return mapped.ifEmpty {
            listOf(ResolutionSpec(id = "600x600dpi", label = "600 DPI", 600, 600))
        }
    }

    private fun minMarginMils(hundredthsMm: List<Int>): Int {
        val minVal = hundredthsMm.filter { it >= 0 }.minOrNull() ?: return 0
        return (minVal / 2.54).roundToInt()
    }

    private val PWG_MEDIA_REGEX =
        Regex("^[a-z0-9-]+_([a-z0-9.-]+)_([0-9.]+)x([0-9.]+)(in|mm)$")

    private val FALLBACK_LETTER = MediaSizeSpec(
        pwgName = "na_letter_8.5x11in",
        androidId = "NA_LETTER",
        label = "US Letter",
        widthMils = 8500,
        heightMils = 11000,
    )

    private val KNOWN_PWG_MEDIA: Map<String, MediaSizeSpec> = mapOf(
        "na_letter_8.5x11in" to FALLBACK_LETTER,
        "na_legal_8.5x14in" to MediaSizeSpec("na_legal_8.5x14in", "NA_LEGAL", "US Legal", 8500, 14000),
        "na_index-4x6_4x6in" to MediaSizeSpec("na_index-4x6_4x6in", "NA_INDEX_4X6", "4x6 Photo", 4000, 6000),
        "na_5x7_5x7in" to MediaSizeSpec("na_5x7_5x7in", "NA_5X7", "5x7 Photo", 5000, 7000),
        "na_govt-letter_8x10in" to MediaSizeSpec("na_govt-letter_8x10in", "NA_GOVT_LETTER", "8x10", 8000, 10000),
        "na_number-10_4.125x9.5in" to MediaSizeSpec("na_number-10_4.125x9.5in", "NA_NUMBER_10", "#10 Envelope", 4125, 9500),
        "iso_a4_210x297mm" to MediaSizeSpec("iso_a4_210x297mm", "ISO_A4", "A4", 8268, 11693),
        "iso_a5_148x210mm" to MediaSizeSpec("iso_a5_148x210mm", "ISO_A5", "A5", 5827, 8268),
        "iso_a6_105x148mm" to MediaSizeSpec("iso_a6_105x148mm", "ISO_A6", "A6", 4134, 5827),
        "jis_b5_182x257mm" to MediaSizeSpec("jis_b5_182x257mm", "JIS_B5", "JIS B5", 7165, 10118),
        "iso_b5_176x250mm" to MediaSizeSpec("iso_b5_176x250mm", "ISO_B5", "ISO B5", 6929, 9843),
        "iso_dl_110x220mm" to MediaSizeSpec("iso_dl_110x220mm", "ISO_DL", "DL Envelope", 4331, 8661),
    )

    private val KNOWN_ANDROID_ID_TO_PWG: Map<String, String> =
        KNOWN_PWG_MEDIA.values.associate { it.androidId to it.pwgName }
    //#endregion
}

data class MappedCapabilities(
    val mediaSizes: List<MediaSizeSpec>,
    val defaultMedia: MediaSizeSpec,
    val colorModesMask: Int,
    val defaultColorMode: Int,
    val duplexModesMask: Int,
    val defaultDuplexMode: Int,
    val resolutions: List<ResolutionSpec>,
    val defaultResolution: ResolutionSpec,
    val minMargins: MarginsMils,
)

data class MediaSizeSpec(
    val pwgName: String,
    val androidId: String,
    val label: String,
    val widthMils: Int,
    val heightMils: Int,
) {
    fun toAndroidMediaSize(): PrintAttributes.MediaSize = when (androidId) {
        "NA_LETTER" -> PrintAttributes.MediaSize.NA_LETTER
        "NA_LEGAL" -> PrintAttributes.MediaSize.NA_LEGAL
        "NA_INDEX_4X6" -> PrintAttributes.MediaSize.NA_INDEX_4X6
        "ISO_A4" -> PrintAttributes.MediaSize.ISO_A4
        "ISO_A5" -> PrintAttributes.MediaSize.ISO_A5
        "ISO_A6" -> PrintAttributes.MediaSize.ISO_A6
        "JIS_B5" -> PrintAttributes.MediaSize.JIS_B5
        "ISO_B5" -> PrintAttributes.MediaSize.ISO_B5
        else -> PrintAttributes.MediaSize(androidId, label, widthMils, heightMils)
    }
}

data class ResolutionSpec(
    val id: String,
    val label: String,
    val horizontalDpi: Int,
    val verticalDpi: Int,
)

data class MarginsMils(
    val leftMils: Int,
    val topMils: Int,
    val rightMils: Int,
    val bottomMils: Int,
)
