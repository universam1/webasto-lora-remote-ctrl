package dev.webasto.app

import androidx.compose.ui.graphics.Color
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class ThemeTest {
    @Test
    fun systemFollowsTheDarkSetting() {
        assertEquals(ThemeKind.Light, resolveTheme(ThemeChoice.System, false))
        assertEquals(ThemeKind.Dark, resolveTheme(ThemeChoice.System, true))
    }

    @Test
    fun storedChoiceOverridesTheSystem() {
        assertEquals(ThemeKind.Light, resolveTheme(ThemeChoice.Light, true))
        assertEquals(ThemeKind.Dark, resolveTheme(ThemeChoice.Dark, false))
        assertEquals(ThemeKind.Night, resolveTheme(ThemeChoice.Night, false))
        assertEquals(ThemeKind.Night, resolveTheme(ThemeChoice.Night, true))
    }

    @Test
    fun keysRoundTripAndUnknownMeansSystem() {
        for (c in ThemeChoice.entries) assertEquals(c, ThemeChoice.fromKey(c.key))
        assertEquals(ThemeChoice.System, ThemeChoice.fromKey(null))
        assertEquals(ThemeChoice.System, ThemeChoice.fromKey("x"))
    }

    @Test
    fun palettesFollowTheCss() {
        assertEquals(Color(0xFFEEF2F6), WebastoColors.Light.bg)
        assertEquals(Color(0xFF000000), WebastoColors.Dark.bg)
        assertEquals(Color(0xFF0A0705), WebastoColors.Night.bg)
        assertEquals(Color(0xFFD9A36A), WebastoColors.Night.text)
        assertNotEquals(WebastoColors.Dark.accent, WebastoColors.Night.accent)
    }
}
