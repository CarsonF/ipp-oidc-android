package family.full.passprint.discovery

import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LanServerDiscoveryTest {
    @Test
    fun extractsNormalizedPublicHttpsUrlFromTxtRecord() {
        val attrs = mapOf(
            "URL" to " https://Print.Example.com/ ".toByteArray(StandardCharsets.UTF_8),
        )
        val parsed = LanServerParser.parseDiscoveredServer("Home Printer", attrs)

        assertEquals(
            DiscoveredPrintServer(
                name = "Home Printer",
                url = "https://print.example.com",
                serviceName = "Home Printer",
            ),
            parsed,
        )
    }

    @Test
    fun fallsBackToHostWhenServiceNameIsBlank() {
        val attrs = mapOf(
            "url" to "https://print.example.com/cups?foo=bar#frag".toByteArray(StandardCharsets.UTF_8),
        )
        val parsed = LanServerParser.parseDiscoveredServer("   ", attrs)

        assertEquals("print.example.com", parsed?.name)
        assertEquals("https://print.example.com/cups", parsed?.url)
    }

    @Test
    fun ignoresMissingHttpInvalidAndDotLocalUrls() {
        assertNull(LanServerParser.parseDiscoveredServer("NoTxt", emptyMap()))
        assertNull(LanServerParser.parseDiscoveredServer("NullVal", mapOf("url" to null)))
        assertNull(
            LanServerParser.parseDiscoveredServer(
                "HttpOnly",
                mapOf("url" to "http://print.example.com".toByteArray(StandardCharsets.UTF_8)),
            ),
        )
        assertNull(
            LanServerParser.parseDiscoveredServer(
                "NoScheme",
                mapOf("url" to "print.example.com".toByteArray(StandardCharsets.UTF_8)),
            ),
        )
        assertNull(
            LanServerParser.parseDiscoveredServer(
                "DotLocal",
                mapOf("url" to "https://cups.local".toByteArray(StandardCharsets.UTF_8)),
            ),
        )
        assertNull(
            LanServerParser.parseDiscoveredServer(
                "DotLocalPort",
                mapOf("url" to "https://server.LOCAL:631/".toByteArray(StandardCharsets.UTF_8)),
            ),
        )
    }

    @Test
    fun deduplicatesByNormalizedUrlSortsByNameAndRemovesLostServices() {
        val first = DiscoveredPrintServer("Zebra Office", "https://z.example.com", "Zebra Office")
        val second = DiscoveredPrintServer("Alpha Home", "https://a.example.com", "Alpha Home")
        val duplicateUrl = DiscoveredPrintServer("Alpha Updated", "https://A.EXAMPLE.COM", "Alpha Home")

        var list = emptyList<DiscoveredPrintServer>()
        list = LanServerParser.mergeDiscovered(list, first)
        list = LanServerParser.mergeDiscovered(list, second)
        list = LanServerParser.mergeDiscovered(list, duplicateUrl)

        assertEquals(2, list.size)
        assertEquals("Alpha Updated", list[0].name)
        assertEquals("Zebra Office", list[1].name)

        list = LanServerParser.removeByServiceName(list, "Alpha Home")
        assertEquals(listOf(first), list)
    }

    @Test
    fun ignoresLateCallbacksAfterStopAndAcrossRestartGenerations() {
        val state = LanDiscoveryState()
        val attrs = mapOf("url" to "https://print.example.com".toByteArray(StandardCharsets.UTF_8))

        val gen1 = state.beginSession()
        state.onResolved(gen1, "Home Print", attrs)
        assertEquals(1, state.servers.value.size)

        // Stop clears list; late async callbacks from gen1 must be ignored.
        state.endSession()
        assertEquals(0, state.servers.value.size)
        state.onResolved(gen1, "Home Print", attrs)
        assertEquals(0, state.servers.value.size)

        // Restart starts a new generation; stale gen1 onLost must not wipe gen2 entries.
        val gen2 = state.beginSession()
        state.onResolved(gen2, "Home Print", attrs)
        assertEquals(1, state.servers.value.size)
        state.onLost(gen1, "Home Print")
        assertEquals(1, state.servers.value.size)
        state.onLost(gen2, "Home Print")
        assertEquals(0, state.servers.value.size)
    }
}
