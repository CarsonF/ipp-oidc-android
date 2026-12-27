package family.full.passprint.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkerColorContrastTest {
    @Test
    fun liftsBlackInkOnDarkTrackToHighContrast() {
        val darkTrack = 0xFF49454FL
        val blackInk = 0xFF101010L

        val adapted = MarkerColorContrast.adaptColor(blackInk, darkTrack)

        assertNotEquals(blackInk, adapted)
        assertTrue(MarkerColorContrast.contrastRatio(adapted, darkTrack) >= 4.5)
    }

    @Test
    fun preservesBlackInkOnLightTrackAndDarkensWhiteOnLightTrack() {
        val lightTrack = 0xFFE7E0ECL
        val blackInk = 0xFF101010L
        val whiteInk = 0xFFFFFFFFL

        assertEquals(blackInk, MarkerColorContrast.adaptColor(blackInk, lightTrack))

        val adaptedWhite = MarkerColorContrast.adaptColor(whiteInk, lightTrack)
        assertNotEquals(whiteInk, adaptedWhite)
        assertTrue(MarkerColorContrast.contrastRatio(adaptedWhite, lightTrack) >= 4.5)
    }

    @Test
    fun keepsVibrantCanonTriColorGradientUnchangedOnBothThemes() {
        val cmy = listOf(0xFF39D2E7L, 0xFFD945DDL, 0xFFDFD31DL)
        val darkTrack = 0xFF49454FL
        val lightTrack = 0xFFE7E0ECL

        assertEquals(cmy, MarkerColorContrast.adaptColors(cmy, darkTrack))
        assertEquals(cmy, MarkerColorContrast.adaptColors(cmy, lightTrack))
    }
}
