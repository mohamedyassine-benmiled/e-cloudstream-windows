package com.lagradost.desktop.platform

import androidx.compose.runtime.SideEffect
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.Color
import com.lagradost.desktop.ui.fluent.FluentFonts
import com.lagradost.desktop.ui.fluent.FluentTheme
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WinThemeTest {

    @BeforeTest
    fun setUp() {
        WinTheme.resetForTest()
    }

    @AfterTest
    fun tearDown() {
        WinTheme.resetForTest()
    }

    @Test
    fun nonWindowsSkipsRegistryReadsAndReturnsSafeDefaults() {
        val darkReads = AtomicInteger(0)
        val accentReads = AtomicInteger(0)
        WinTheme.isWindowsForTest = false
        WinTheme.darkReaderForTest = { darkReads.incrementAndGet(); false }
        WinTheme.accentReaderForTest = { accentReads.incrementAndGet(); AccentPalette.Default }

        assertTrue(WinTheme.systemIsDark())
        assertEquals(AccentPalette.Default.base, WinTheme.systemAccent().base)
        WinTheme.refreshIfChanged()

        assertEquals(0, darkReads.get(), "Non-Windows must not invoke registry dark-mode reader")
        assertEquals(0, accentReads.get(), "Non-Windows must not invoke registry accent reader")
        assertEquals(0, WinTheme.systemRevision, "Non-Windows refreshIfChanged must not bump systemRevision")
        assertTrue(WinTheme.cachedSystemIsDark)
        assertEquals(AccentPalette.Default.base, WinTheme.cachedSystemAccent.base)
    }

    @Test
    fun windowsRefreshCachesThemeAndBumpsRevisionOnlyOnChanges() {
        var dark = true
        val customAccent = AccentPalette(
            Color(0xFFFFD6D6), Color(0xFFFFA8A8), Color(0xFFFF7575), Color(0xFFE50914),
            Color(0xFFB80710), Color(0xFF8C050C), Color(0xFF5E0308),
        )
        var accent = AccentPalette.Default

        WinTheme.isWindowsForTest = true
        WinTheme.darkReaderForTest = { dark }
        WinTheme.accentReaderForTest = { accent }

        // Initial poll matches defaults -> no revision bump
        WinTheme.refreshIfChanged()
        assertEquals(0, WinTheme.systemRevision)
        assertTrue(WinTheme.cachedSystemIsDark)
        assertEquals(AccentPalette.Default.base, WinTheme.cachedSystemAccent.base)

        // OS switches to Light mode -> updates cache and bumps revision
        dark = false
        WinTheme.refreshIfChanged()
        assertEquals(1, WinTheme.systemRevision)
        assertFalse(WinTheme.cachedSystemIsDark)

        // Unchanged poll -> no bump
        WinTheme.refreshIfChanged()
        assertEquals(1, WinTheme.systemRevision)

        // OS changes accent color -> updates cache and bumps revision
        accent = customAccent
        WinTheme.refreshIfChanged()
        assertEquals(2, WinTheme.systemRevision)
        assertEquals(customAccent.base, WinTheme.cachedSystemAccent.base)
    }

    @Test
    fun aBackgroundThemeChangeDoesNotTouchTheComposeOwnerFromTheIoThread() {
        WinTheme.isWindowsForTest = true
        // Light Windows theme differs from the cached default: the app's own FluentTheme effect
        // performs the refresh on Dispatchers.IO and bumps the revision from there.
        WinTheme.darkReaderForTest = { false }
        WinTheme.accentReaderForTest = { AccentPalette.Default }
        val observed = CountDownLatch(1)
        val scene = ImageComposeScene(64, 64) {
            FluentTheme {
                val revision = WinTheme.systemRevision
                SideEffect { if (revision > 0) observed.countDown() }
            }
        }
        try {
            scene.render(0)
            var nanos = 20_000_000L
            while (!observed.await(10, TimeUnit.MILLISECONDS)) {
                check(nanos < 2_000_000_000L) { "the theme change never reached the composition" }
                scene.render(nanos)
                nanos += 20_000_000L
            }
            assertEquals(1, WinTheme.systemRevision)
            scene.render(nanos)
        } finally {
            scene.close()
        }
    }

    @Test
    fun fluentFontsWarmupInitializesAllFontFamilies() {
        FluentFonts.warmup()
        assertNotNull(FluentFonts.text)
        assertNotNull(FluentFonts.heading)
        assertNotNull(FluentFonts.icons)
    }
}
