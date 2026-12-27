package family.full.passprint.service

import android.print.PrintAttributes
import family.full.passprint.ipp.CupsPrinterAttributes
import family.full.passprint.ipp.IppProtocol
import family.full.passprint.ipp.IppValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CapabilitiesMapperTest {
    @Test
    fun mapsCanonMx490LikeSimplexColorCapabilities() {
        val attrs = CupsPrinterAttributes(
            queueName = "Canon_MX490",
            displayName = "Canon MX490",
            location = "Home Office",
            makeAndModel = "Canon Printer, driverless",
            state = IppProtocol.PRINTER_STATE_IDLE,
            stateReasons = listOf("none"),
            isAcceptingJobs = true,
            mediaSupported = listOf(
                "na_index-4x6_4x6in",
                "na_5x7_5x7in",
                "na_govt-letter_8x10in",
                "iso_a4_210x297mm",
                "iso_a5_148x210mm",
                "jis_b5_182x257mm",
                "na_number-10_4.125x9.5in",
                "iso_dl_110x220mm",
                "na_legal_8.5x14in",
                "na_letter_8.5x11in",
            ),
            mediaDefault = "na_letter_8.5x11in",
            colorModesSupported = listOf("color", "monochrome", "auto-monochrome"),
            colorModeDefault = "color",
            colorSupported = true,
            sidesSupported = listOf("one-sided"),
            sidesDefault = "one-sided",
            resolutionsSupported = listOf(IppValue.ResolutionVal(600, 600, IppProtocol.UNIT_DPI)),
            resolutionDefault = IppValue.ResolutionVal(600, 600, IppProtocol.UNIT_DPI),
            documentFormatsSupported = listOf("application/pdf", "image/jpeg", "image/urf"),
            copiesRange = IppValue.RangeVal(1, 99),
            topMarginsHundredthsMm = listOf(0, 500),
            bottomMarginsHundredthsMm = listOf(0, 500),
            leftMarginsHundredthsMm = listOf(0, 340),
            rightMarginsHundredthsMm = listOf(0, 340),
        )

        val mapped = CapabilitiesMapper.mapCapabilities(attrs)

        assertEquals(10, mapped.mediaSizes.size)
        assertEquals("na_letter_8.5x11in", mapped.defaultMedia.pwgName)
        assertEquals(
            PrintAttributes.COLOR_MODE_COLOR or PrintAttributes.COLOR_MODE_MONOCHROME,
            mapped.colorModesMask,
        )
        assertEquals(PrintAttributes.COLOR_MODE_COLOR, mapped.defaultColorMode)
        assertEquals(PrintAttributes.DUPLEX_MODE_NONE, mapped.duplexModesMask)
        assertEquals(PrintAttributes.DUPLEX_MODE_NONE, mapped.defaultDuplexMode)
        assertEquals(600, mapped.defaultResolution.horizontalDpi)
        assertEquals(MarginsMils(0, 0, 0, 0), mapped.minMargins)
    }

    @Test
    fun mapsDuplexMonoPrinterAndDpcmResolution() {
        val attrs = CupsPrinterAttributes(
            queueName = "Laser_Duplex",
            displayName = "Laser Duplex",
            location = null,
            makeAndModel = null,
            state = IppProtocol.PRINTER_STATE_IDLE,
            stateReasons = emptyList(),
            isAcceptingJobs = true,
            mediaSupported = listOf("iso_a4_210x297mm", "custom_receipt_80x200mm"),
            mediaDefault = "iso_a4_210x297mm",
            colorModesSupported = listOf("monochrome"),
            colorModeDefault = "monochrome",
            colorSupported = false,
            sidesSupported = listOf("one-sided", "two-sided-long-edge", "two-sided-short-edge"),
            sidesDefault = "two-sided-long-edge",
            // 118 dots per cm ~= 300 DPI.
            resolutionsSupported = listOf(IppValue.ResolutionVal(118, 118, IppProtocol.UNIT_DPCM)),
            resolutionDefault = null,
            documentFormatsSupported = listOf("application/pdf"),
            copiesRange = null,
            topMarginsHundredthsMm = listOf(423),
            bottomMarginsHundredthsMm = listOf(423),
            leftMarginsHundredthsMm = listOf(423),
            rightMarginsHundredthsMm = listOf(423),
        )

        val mapped = CapabilitiesMapper.mapCapabilities(attrs)

        assertEquals("iso_a4_210x297mm", mapped.defaultMedia.pwgName)
        assertEquals(2, mapped.mediaSizes.size)
        val custom = mapped.mediaSizes.first { it.pwgName == "custom_receipt_80x200mm" }
        assertEquals(3150, custom.widthMils)
        assertEquals(7874, custom.heightMils)
        assertEquals(PrintAttributes.COLOR_MODE_MONOCHROME, mapped.colorModesMask)
        assertEquals(
            PrintAttributes.DUPLEX_MODE_NONE or
                PrintAttributes.DUPLEX_MODE_LONG_EDGE or
                PrintAttributes.DUPLEX_MODE_SHORT_EDGE,
            mapped.duplexModesMask,
        )
        assertEquals(PrintAttributes.DUPLEX_MODE_LONG_EDGE, mapped.defaultDuplexMode)
        assertEquals(300, mapped.defaultResolution.horizontalDpi)
        assertTrue(mapped.minMargins.leftMils in 165..168)
    }

    @Test
    fun resolvesPwgMediaRoundTripFromAndroidIdOrDimensions() {
        val supported = listOf("na_letter_8.5x11in", "iso_a4_210x297mm", "na_index-4x6_4x6in")

        assertEquals(
            "na_letter_8.5x11in",
            CapabilitiesMapper.resolvePwgMediaName("NA_LETTER", 8500, 11000, supported),
        )
        assertEquals(
            "iso_a4_210x297mm",
            CapabilitiesMapper.resolvePwgMediaName(null, 11693, 8268, supported),
        )
        assertNotNull(CapabilitiesMapper.parsePwgMedia("na_monarch_3.875x7.5in"))
    }
}
