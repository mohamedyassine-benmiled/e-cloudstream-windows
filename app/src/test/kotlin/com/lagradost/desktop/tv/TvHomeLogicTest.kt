package com.lagradost.desktop.tv

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.desktop.ui.tv.TvHomeEntry
import com.lagradost.desktop.ui.tv.cursorLines
import com.lagradost.desktop.ui.tv.tvCardKey
import com.lagradost.desktop.ui.tv.tvHomeCardAt
import com.lagradost.desktop.ui.tv.tvHomeFocused
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The card under the cursor of Home is found by its key ("index|url|api"), not taken for an index: the hero and OK use it */
class TvHomeLogicTest {
    private object DemoApi : MainAPI() {
        override var name = "Demo"
        override var mainUrl = "https://demo.test"
    }

    private fun movie(name: String, i: Int) = DemoApi.newMovieSearchResponse(name, "https://demo.test/m/$i", TvType.Movie)

    private fun row(key: String, count: Int) = TvHomeEntry.Row(key, key, (0 until count).map { movie("$key $it", it) }, landscape = false)

    @Test
    fun theFocusedCardIsLookedUpByItsKeyNotParsedAsAnIndex() {
        val a = row("row:a", 4)
        val b = row("row:b", 3)
        val message = TvHomeEntry.Message("msg", "Loading…", actionLabel = "Reload", action = {})
        val entries: List<TvHomeEntry> = listOf(a, message, b)
        val cursor = TvCursor()
        cursor.sync(cursorLines(entries))
        // the page opens on the first card of the first row: the hero has a card to show
        assertEquals(a to 0, tvHomeFocused(entries, cursor))
        assertNull(tvHomeCardAt(b, "2"), "an index string is not a card key")
        cursor.focus("row:b", tvCardKey(2, b.cards[2]))
        assertEquals(b to 2, tvHomeFocused(entries, cursor), "OK on the third card of row b must open that card")
        assertEquals(2, tvHomeCardAt(b, cursor.item))
        // a message row has no card (its OK runs the action)
        cursor.sync(cursorLines(listOf(TvHomeEntry.Message("msg", "Could not load", actionLabel = "Try again", action = {}))))
        assertEquals("msg", cursor.row)
        assertNull(tvHomeFocused(listOf(TvHomeEntry.Message("msg", "Could not load")), cursor))
        // an empty page has no card either
        cursor.sync(emptyList())
        assertNull(tvHomeFocused(entries, cursor))
    }
}
