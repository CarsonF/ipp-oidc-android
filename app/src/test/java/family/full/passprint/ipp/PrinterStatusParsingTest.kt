package family.full.passprint.ipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrinterStatusParsingTest {
    @Test
    fun parsesSingleAndMultiColorMarkerHexValues() {
        assertEquals(
            listOf(0xFF101010L),
            IppOperations.parseMarkerColors("#101010"),
        )
        assertEquals(
            listOf(0xFF39D2E7L, 0xFFD945DDL, 0xFFDFD31DL),
            IppOperations.parseMarkerColors("#39D2E7#D945DD#DFD31D"),
        )
        assertTrue(IppOperations.parseMarkerColors("none").isEmpty())
        assertTrue(IppOperations.parseMarkerColors("").isEmpty())
        assertTrue(IppOperations.parseMarkerColors(null).isEmpty())
    }

    @Test
    fun parsesCanonMarkersWithTriColorLowLevelAndNegativeUnknownSentinels() {
        val response = IppMessage(
            code = IppProtocol.STATUS_SUCCESSFUL_OK,
            requestId = 9,
            groups = listOf(
                IppAttributeGroup(
                    tag = IppProtocol.TAG_PRINTER_ATTRIBUTES,
                    attributes = listOf(
                        IppAttribute(
                            "printer-name",
                            listOf(IppValue.TextVal("Canon_MX490", IppProtocol.TAG_NAME_WITHOUT_LANGUAGE)),
                        ),
                        IppAttribute(
                            "marker-names",
                            listOf(
                                IppValue.TextVal("Black", IppProtocol.TAG_NAME_WITHOUT_LANGUAGE),
                                IppValue.TextVal("Color", IppProtocol.TAG_NAME_WITHOUT_LANGUAGE),
                                IppValue.TextVal("Photo", IppProtocol.TAG_NAME_WITHOUT_LANGUAGE),
                                IppValue.TextVal("Maintenance", IppProtocol.TAG_NAME_WITHOUT_LANGUAGE),
                                IppValue.TextVal("Auxiliary", IppProtocol.TAG_NAME_WITHOUT_LANGUAGE),
                            ),
                        ),
                        IppAttribute(
                            "marker-levels",
                            listOf(
                                IppValue.IntVal(70),
                                IppValue.IntVal(10),
                                IppValue.IntVal(-1),
                                IppValue.IntVal(-2),
                                IppValue.IntVal(-3),
                            ),
                        ),
                        IppAttribute(
                            "marker-low-levels",
                            listOf(
                                IppValue.IntVal(15),
                                IppValue.IntVal(15),
                                IppValue.IntVal(10),
                                IppValue.IntVal(10),
                                IppValue.IntVal(10),
                            ),
                        ),
                        IppAttribute(
                            "marker-high-levels",
                            listOf(
                                IppValue.IntVal(100),
                                IppValue.IntVal(100),
                                IppValue.IntVal(100),
                                IppValue.IntVal(100),
                                IppValue.IntVal(100),
                            ),
                        ),
                        IppAttribute(
                            "marker-colors",
                            listOf(
                                IppValue.TextVal("#101010", IppProtocol.TAG_NAME_WITHOUT_LANGUAGE),
                                IppValue.TextVal("#39D2E7#D945DD#DFD31D", IppProtocol.TAG_NAME_WITHOUT_LANGUAGE),
                                IppValue.TextVal("none", IppProtocol.TAG_NAME_WITHOUT_LANGUAGE),
                                IppValue.TextVal("none", IppProtocol.TAG_NAME_WITHOUT_LANGUAGE),
                                IppValue.TextVal("#00AAFF", IppProtocol.TAG_NAME_WITHOUT_LANGUAGE),
                            ),
                        ),
                        IppAttribute(
                            "marker-types",
                            listOf(
                                IppValue.TextVal("ink-cartridge", IppProtocol.TAG_KEYWORD),
                                IppValue.TextVal("ink-cartridge", IppProtocol.TAG_KEYWORD),
                                IppValue.TextVal("ink-cartridge", IppProtocol.TAG_KEYWORD),
                                IppValue.TextVal("waste-ink", IppProtocol.TAG_KEYWORD),
                                IppValue.TextVal("ink", IppProtocol.TAG_KEYWORD),
                            ),
                        ),
                    ),
                ),
            ),
        )

        val decoded = IppCodec.decode(IppCodec.encode(response))
        val attrs = IppOperations.parsePrinterAttributes("Canon_MX490", decoded)

        assertEquals(5, attrs.markers.size)

        val black = attrs.markers[0]
        assertEquals("Black", black.name)
        assertEquals(70, black.percent)
        assertEquals(listOf(0xFF101010L), black.colorArgbValues)
        assertFalse(black.isLow)
        assertFalse(black.isUnknown)

        val triColor = attrs.markers[1]
        assertEquals("Color", triColor.name)
        assertEquals(10, triColor.percent)
        assertEquals(listOf(0xFF39D2E7L, 0xFFD945DDL, 0xFFDFD31DL), triColor.colorArgbValues)
        assertTrue(triColor.isLow)
        assertFalse(triColor.isUnknown)

        for (unknownMarker in attrs.markers.subList(2, 5)) {
            assertTrue(unknownMarker.isUnknown)
            assertNull(unknownMarker.percent)
            assertFalse(unknownMarker.isLow)
        }
    }

    @Test
    fun parsesAndFiltersPrinterStateReasonAlertsBySeverity() {
        val alerts = IppOperations.parsePrinterAlerts(
            listOf(
                "none",
                "none-report",
                "marker-supply-low-warning",
                "media-empty-error",
                "door-open",
                "paused-report",
                "fuser-over-temp-warning",
                "cups-remote-pending-report",
            ),
        )

        assertEquals(6, alerts.size)
        // Errors sorted first, then warnings, then info.
        assertEquals(AlertSeverity.ERROR, alerts[0].severity)
        assertEquals("Out of paper", alerts[0].label)
        assertEquals(AlertSeverity.ERROR, alerts[1].severity)
        assertEquals("Door open", alerts[1].label)

        assertEquals(AlertSeverity.WARNING, alerts[2].severity)
        assertEquals("Ink low", alerts[2].label)
        assertEquals(AlertSeverity.WARNING, alerts[3].severity)
        assertEquals("Fuser over temp", alerts[3].label)

        assertEquals(AlertSeverity.INFO, alerts[4].severity)
        assertEquals("Printer paused", alerts[4].label)
        assertEquals(AlertSeverity.INFO, alerts[5].severity)
        assertEquals("Cups remote pending", alerts[5].label)
    }
}
