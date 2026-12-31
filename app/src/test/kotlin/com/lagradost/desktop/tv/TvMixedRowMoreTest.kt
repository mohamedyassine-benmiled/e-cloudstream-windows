package com.lagradost.desktop.tv

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.screens.home.HomeLayout
import com.lagradost.desktop.ui.tv.tvMixedRowMore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * "See all" of a mixed-in row loads its next page off the calling (UI) thread, and a failed page is not taken for the end of the list: the
 * next ask tries the same page again and the row goes on.
 */
class TvMixedRowMoreTest {
    private val registered = ArrayList<MainAPI>()

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-mixed-more-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
    }

    @After
    fun tearDown() {
        registered.forEach { api -> synchronized(APIHolder.allProviders) { APIHolder.allProviders.remove(api) } }
        registered.clear()
        HomeLayout.clearMixedCache()
        runCatching { HomeLayout.setMixed(emptyList()) }
    }

    @Test
    fun theNextPageRunsOffTheCallingThreadAndAFailureCanBeTriedAgain() = runBlocking {
        val attempts = AtomicInteger(0)
        val threads = CopyOnWriteArrayList<String>()
        val name = "FlakyMixedRowProvider"
        val api = object : MainAPI() {
            override var name = name
            override var mainUrl = "https://example.invalid"
            override val hasMainPage = true
            override val mainPage = listOf(MainPageData("Popular", "popular-row", false))
            override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
                threads += Thread.currentThread().name
                if (page == 2) {
                    // the first ask for page 2 fails (a dropped connection); the second answers it
                    if (attempts.incrementAndGet() == 1) throw java.io.IOException("connection reset")
                    val items = (31..40).map { i -> newMovieSearchResponse("Title $i", "https://example.invalid/t/$i", TvType.Movie, false) }
                    return newHomePageResponse(HomePageList(request.name, items, false), hasNext = false)
                }
                val items = (1..30).map { i -> newMovieSearchResponse("Title $i", "https://example.invalid/t/$i", TvType.Movie, false) }
                return newHomePageResponse(HomePageList(request.name, items, false), hasNext = true)
            }
        }
        synchronized(APIHolder.allProviders) { APIHolder.allProviders.add(api) }
        registered += api

        val preview = (1..30).map { i -> api.newMovieSearchResponse("Title $i", "https://example.invalid/t/$i", TvType.Movie, false) as com.lagradost.cloudstream3.SearchResponse }
        val req = HomeLayout.MixedRowRequest(name, "Popular", "popular-row", false, "Popular")
        val more = tvMixedRowMore(req, preview)
        val caller = Thread.currentThread().name
        // first ask: the provider throws; the error reaches the caller (TvSection keeps "more" then) and was raised off the caller's thread
        assertFailsWith<java.io.IOException> { more() }
        assertEquals(1, attempts.get())
        assertTrue(threads.none { it == caller }, "the page request must run on an IO thread, not the caller's ($caller): $threads")
        // second ask: the same page is asked again and the list goes on past the first thirty
        val got = more()
        assertEquals(2, attempts.get(), "the failed page is tried again, not skipped")
        assertEquals(10, got.first.size - preview.size)
        assertEquals("Title 40", got.first.last().name)
        kotlin.test.assertFalse(got.second, "the source said there is no page after 40")
        assertTrue(threads.none { it == caller }, "every page request runs off the caller's thread: $threads")
        // once the end came, another ask requests nothing more
        val (items, hasNext) = more()
        assertEquals(40, items.size)
        kotlin.test.assertFalse(hasNext)
        assertEquals(2, attempts.get())
    }
}
