package com.lagradost.desktop.tv

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TvModeTest {
    private val bigscreen = mapOf("PLASMA_PLATFORM" to "mediacenter")

    @Test
    fun knowsPlasmaBigscreen() {
        assertTrue(TvMode.isTvDesktop(bigscreen))
        assertTrue(TvMode.isTvDesktop(mapOf("PLASMA_DEFAULT_SHELL" to "org.kde.plasma.bigscreen")))
        assertFalse(TvMode.isTvDesktop(mapOf("PLASMA_DEFAULT_SHELL" to "org.kde.plasma.desktop", "PLASMA_PLATFORM" to "desktop")))
        assertFalse(TvMode.isTvDesktop(emptyMap()))
    }

    @Test
    fun theSettingDecidesWhenTheStartSaysNothing() {
        assertTrue(TvMode.resolve(null, TvChoice.On, emptyMap()))
        assertFalse(TvMode.resolve(null, TvChoice.Off, bigscreen))
        assertTrue(TvMode.resolve(null, TvChoice.Auto, bigscreen))
        assertFalse(TvMode.resolve(null, TvChoice.Auto, emptyMap()))
    }

    @Test
    fun theStartWinsOverTheSetting() {
        assertTrue(TvMode.resolve(true, TvChoice.Off, emptyMap()))
        assertFalse(TvMode.resolve(false, TvChoice.On, bigscreen))
    }

    @Test
    fun argumentThenPropertyThenEnvironment() {
        assertEquals(true, TvMode.forcedBy(arrayOf("--tv"), "false", "0"))
        assertEquals(false, TvMode.forcedBy(arrayOf("--no-tv"), "true", "1"))
        assertEquals(false, TvMode.forcedBy(emptyArray(), "false", "1"))
        assertEquals(true, TvMode.forcedBy(arrayOf("cloudstreamapp://x"), null, "1"))
        assertEquals(true, TvMode.forcedBy(emptyArray(), null, " ON "))
        assertNull(TvMode.forcedBy(emptyArray(), null, null))
        assertNull(TvMode.forcedBy(emptyArray(), "", "maybe"))
    }

    @Test
    fun theLayoutFillsCommonScreens() {
        assertEquals(2f, TvMetrics.density(1920, 1080))
        assertEquals(768 / 540f, TvMetrics.density(1366, 768), 0.001f)
        assertEquals(4f, TvMetrics.density(3840, 2160))
        // a narrower screen: everything still fits its width
        assertEquals(1280 / 960f, TvMetrics.density(1280, 1024), 0.001f)
        assertEquals(1f, TvMetrics.density(0, 0))
    }
}
