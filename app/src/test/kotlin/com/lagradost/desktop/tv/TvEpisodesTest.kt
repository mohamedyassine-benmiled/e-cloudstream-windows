package com.lagradost.desktop.tv

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TvEpisodesTest {
    @Test
    fun aThousandEpisodesComeInTenRangesOfAHundred() {
        val chips = TvEpisodes.chips(1000)!!
        assertEquals(10, chips.size)
        assertEquals("1–100", chips.first())
        assertEquals("901–1000", chips.last())
        assertEquals(10, TvEpisodes.pageCount(1000))
        assertEquals(0, TvEpisodes.pageOf(0))
        assertEquals(0, TvEpisodes.pageOf(99))
        assertEquals(1, TvEpisodes.pageOf(100))
        assertEquals(4, TvEpisodes.pageOf(499))
        assertEquals(9, TvEpisodes.pageOf(999))
    }

    @Test
    fun aShortSeriesHasNoChips() {
        assertNull(TvEpisodes.chips(12))
        assertNull(TvEpisodes.chips(110))
        assertTrue(TvEpisodes.chips(111) != null)
        assertEquals(listOf("1–100", "101–111"), TvEpisodes.chips(111))
        assertNull(TvEpisodes.chipFor(3, 110))
        assertEquals(1, TvEpisodes.chipFor(120, 1200))
    }

    @Test
    fun aSinglePage() {
        assertEquals(1, TvEpisodes.pageCount(1))
        assertEquals(0, TvEpisodes.pageCount(0))
        assertEquals(300, TvEpisodes.startOf(3))
    }
}
