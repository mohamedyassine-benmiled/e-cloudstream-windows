package com.lagradost.desktop.tv

import androidx.compose.ui.graphics.Color
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.Skin
import com.lagradost.desktop.ui.fluent.Skins
import com.lagradost.desktop.ui.fluent.Themes
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** With TV mode off the desktop keeps its own themes, skins and scale; the Cinema look is TV mode's alone */
class TvDesktopUnchangedTest {
    private var theme = "classic"
    private var palette = "classic"
    private var skinLayout = true
    private var inPlayer = false

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = java.nio.file.Files.createTempDirectory("cs3d-tv-desktop-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        theme = Appearance.theme
        palette = Appearance.palette
        skinLayout = Appearance.skinLayout
        inPlayer = Skins.inPlayer
        TvMode.setForTest(false)
        Skins.inPlayer = false
        Appearance.skinLayout = true
    }

    @After
    fun tearDown() {
        Appearance.theme = theme
        Appearance.palette = palette
        Appearance.skinLayout = skinLayout
        Skins.inPlayer = inPlayer
        TvMode.setForTest(false)
    }

    @Test
    fun desktopThemesAndSkinsAreWhatTheyWere() {
        Appearance.theme = "classic"
        assertEquals("classic", Skins.preset.id)
        assertEquals(Skin.None, Skins.active)
        assertNull(Skins.spec)

        Appearance.theme = "netflix"
        assertEquals("netflix", Skins.preset.id)
        assertEquals(Skin.Netflix, Skins.active)
        assertEquals(Skin.Netflix, Themes.byId("netflix").skin)

        Appearance.theme = "slate"
        assertEquals("slate", Skins.preset.id)
        assertEquals(Skin.None, Skins.active)

        // the player keeps the Default theme's colours whatever the theme is
        Appearance.theme = "netflix"
        Appearance.palette = "slate"
        Skins.inPlayer = true
        assertEquals("slate", Skins.preset.id)
        assertEquals(Skin.None, Skins.active)
    }

    @Test
    fun cinemaIsNotOfferedOnTheDesktop() {
        assertTrue(Themes.all.none { it.id == "cinema" })
        assertTrue(Themes.specials.none { it.id == "cinema" })
        assertTrue(Themes.cinema !in Themes.all && Themes.cinema !in Themes.specials)
        assertEquals("classic", Themes.byId("cinema").id, "a saved id that is not offered falls back to the Default theme")
        assertEquals(Skin.Cinema, Themes.cinema.skin)
        assertEquals(Color(0xFF15181E), Themes.cinema.bg)
        assertEquals(Color(0xFF62BCDE), Themes.cinema.accent)
    }

    @Test
    fun tvModeIsOffUnlessItIsAskedFor() {
        // no --tv, no property, no environment, the Automatic setting, a desktop session: off
        assertNull(TvMode.forcedBy(emptyArray(), null, null))
        assertEquals(false, TvMode.resolve(null, TvChoice.Auto, mapOf("PLASMA_PLATFORM" to "desktop")))
        assertEquals(false, TvMode.resolve(null, TvChoice.Auto, emptyMap()))
    }
}
