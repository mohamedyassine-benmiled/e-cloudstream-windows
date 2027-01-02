package com.lagradost.desktop.ui.tv

import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.desktop.iptv.IptvApi
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Returning to Live TV: the kept cards stay while each source is revalidated once, and only Refresh asks for a fresh read */
class LiveTvRevalidateTest {
    @Test
    fun reenteredSourceKeepsItsCardsWhileRevalidatingOnce() = runBlocking {
        val key = "p:one"
        val previous = CompletedRead(0, ChannelRead())
        val reads = mutableMapOf<Any, CompletedRead>(key to previous)
        var calls = 0
        var freshArg: Boolean? = null
        var seenDuringRead: CompletedRead? = null
        revalidateRead(key, 0, reads) { fresh ->
            calls++
            freshArg = fresh
            seenDuringRead = reads[key]
            ChannelRead()
        }
        assertEquals(1, calls, "one revalidation per entry, no duplicate reads")
        assertEquals(false, freshArg, "re-entry without Refresh leaves the playlist to its own TTL")
        assertSame(previous, seenDuringRead, "the earlier cards are still stored while the playlist revalidates")
        assertNotSame(previous, reads[key], "the new read replaces the kept one once it has finished")
    }

    @Test
    fun refreshPressAsksForAFreshRead() = runBlocking {
        val key = "p:one"
        val reads = mutableMapOf<Any, CompletedRead>(key to CompletedRead(0, ChannelRead()))
        var freshArg: Boolean? = null
        revalidateRead(key, 1, reads) { fresh ->
            freshArg = fresh
            ChannelRead()
        }
        assertEquals(true, freshArg)
        assertEquals(1, reads[key]?.refresh)
    }

    @Test
    fun failedRevalidationIsMarkedIncompleteAndKeepsTheEarlierResult() = runBlocking {
        val key = "e:ext:1"
        val earlier = listOf(channel("News"), channel("Sport"))
        val previous = CompletedRead(0, ChannelRead(earlier))
        val reads = mutableMapOf<Any, CompletedRead>(key to previous)
        revalidateRead(key, 0, reads) { throw IllegalStateException("source is down") }
        val stored = reads[key] ?: error("the source must keep a result")
        assertTrue(stored.result.incomplete, "the failure is shown as incomplete, not as an empty list")
        assertEquals(earlier, stored.result.channels, "the earlier channels stay on the screen")
        assertEquals(0, stored.refresh)
    }

    @Test
    fun partialRereadWithUnchangedRefreshNeverOverwritesACompleteList() = runBlocking {
        val key = "e:ext:1"
        val earlier = listOf(channel("News"), channel("Sport"), channel("Movies"))
        val reads = mutableMapOf<Any, CompletedRead>(key to CompletedRead(0, ChannelRead(earlier)))
        revalidateRead(key, 0, reads) { ChannelRead(listOf(channel("News")), incomplete = true) }
        val stored = reads[key] ?: error("the source must keep a result")
        assertEquals(earlier, stored.result.channels, "a partly failed re-read must not shrink the list")
        assertTrue(stored.result.incomplete, "the source is marked incomplete")
    }

    @Test
    fun partialReadAfterRefreshPressIsShownAsItIs() = runBlocking {
        val key = "e:ext:1"
        val reads = mutableMapOf<Any, CompletedRead>(key to CompletedRead(0, ChannelRead(listOf(channel("News")))))
        val fresh = listOf(channel("Sport"))
        revalidateRead(key, 1, reads) { ChannelRead(fresh, incomplete = true) }
        val stored = reads[key] ?: error("the source must keep a result")
        assertEquals(fresh, stored.result.channels, "a Refresh press asks for what the source has now")
        assertTrue(stored.result.incomplete)
        assertEquals(1, stored.refresh)
    }

    @Test
    fun completeRereadReplacesTheEarlierList() = runBlocking {
        val key = "e:ext:1"
        val reads = mutableMapOf<Any, CompletedRead>(key to CompletedRead(0, ChannelRead(listOf(channel("News")))))
        val fresh = listOf(channel("Sport"), channel("Movies"))
        revalidateRead(key, 0, reads) { ChannelRead(fresh) }
        val stored = reads[key] ?: error("the source must keep a result")
        assertEquals(fresh, stored.result.channels)
        assertFalse(stored.result.incomplete)
    }

    private fun channel(name: String): Channel = Channel(
        id = "e:ext:$name",
        card = IptvApi("ext", "Extension").newLiveSearchResponse(name, "http://example.com/live/$name"),
        category = "News",
        provider = "Extension",
    )
}
