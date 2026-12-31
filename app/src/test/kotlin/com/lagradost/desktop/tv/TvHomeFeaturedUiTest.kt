package com.lagradost.desktop.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.NativeKeys
import com.lagradost.desktop.core.AppVms
import com.lagradost.desktop.core.Entry
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.screens.home.HomeLayout
import com.lagradost.desktop.ui.tv.TvNav
import com.lagradost.desktop.ui.tv.TvOverlays
import com.lagradost.desktop.ui.tv.TvShell
import kotlinx.coroutines.delay
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.awt.EventQueue
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The featured area of TV Home: the source's random preview slides (the desktop Home carousel titles, not part of any row) are a real first
 * stop above the rows. Home opens on them, Left/Right go through the slides round the end with position dots, OK opens the title page, held
 * OK opens the card menu, Down goes to the rows (and the hero shows the focused card's details as before), Up returns to the featured title,
 * Up again reaches the navigation; moving starts no network requests beyond the preview's own loads. A source without featured titles looks
 * and works as before.
 */
class TvHomeFeaturedUiTest {
    @get:Rule
    val compose = createComposeRule()

    private class DemoApi(val banner: Boolean) : MainAPI() {
        override var name = if (banner) "Featured Demo" else "Plain Demo"
        override var mainUrl = "https://featured.test"
        override val hasMainPage = true
        override val mainPage = listOf(MainPageData("Featured", "", false))
        val loads = AtomicInteger(0)
        val rowLoads = AtomicInteger(0)
        override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
            rowLoads.incrementAndGet()
            if (page > 1) return null
            val list = (0 until 6).map { i -> newMovieSearchResponse("Film $i", "https://featured.test/t/$i", TvType.Movie) { posterUrl = null } }
            return newHomePageResponse(listOf(HomePageList("Trending", list, false)), false)
        }
        override suspend fun load(url: String): LoadResponse? {
            loads.incrementAndGet()
            if (!banner) return null
            val i = url.substringAfterLast('/').toIntOrNull() ?: 0
            return newMovieLoadResponse("Featured $i", url, TvType.Movie, url) {
                year = 2024
                plot = "Featured slide $i plot."
            }
        }
    }

    private var clock = 10_000L
    private lateinit var catcher: FocusRequester
    private var savedHomePage: String? = null
    private val apis = ArrayList<MainAPI>()

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-home-featured-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        clock = 10_000L
        TvInput.resetForTest { clock }
        TvOverlays.reset()
        TvNav.reset()
        Overlays.dialogs.clear()
        InputMode.keyboard = false
        TvMode.setForTest(true)
        savedHomePage = DataStoreHelper.currentHomePage
        HomeLayout.setMixed(emptyList())
        HomeLayout.clearMixedCache()
        EventQueue.invokeAndWait {
            Navigator.stack.forEach { it.vms.clear() }
            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Home))
        }
    }

    @After
    fun tearDown() {
        val vm = AppVms.get<com.lagradost.cloudstream3.ui.home.HomeViewModel>()
        runCatching { vm.loadAndCancel(null, forceReload = true) }
        apis.forEach { api -> synchronized(APIHolder.allProviders) { APIHolder.allProviders.remove(api) } }
        apis.clear()
        runCatching { DataStoreHelper.currentHomePage = savedHomePage }
        HomeLayout.clearMixedCache()
        runCatching { HomeLayout.setMixed(emptyList()) }
        TvMode.setForTest(false)
        TvOverlays.reset()
        TvInput.resetForTest()
        TvNav.reset()
        NativeKeys.focusManager = null
        InputMode.keyboard = false
        EventQueue.invokeAndWait {
            Navigator.stack.forEach { it.vms.clear() }
            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Home))
        }
    }

    private fun install(api: DemoApi) {
        apis += api
        synchronized(APIHolder.allProviders) { APIHolder.allProviders.add(api) }
        DataStoreHelper.currentHomePage = api.name
    }

    private fun flushEdt() {
        if (!EventQueue.isDispatchThread()) repeat(2) { EventQueue.invokeAndWait { } }
    }

    private fun frames(n: Int = 3) {
        repeat(n) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
    }

    private fun waitFor(timeoutMs: Long = 8_000L, what: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            flushEdt()
            frames(1)
            if (what()) return
            Thread.sleep(25)
        }
        assertTrue(what(), "timed out after ${timeoutMs}ms")
    }

    private fun startShell() {
        compose.setContent {
            FluentTheme {
                val fm = LocalFocusManager.current
                SideEffect { NativeKeys.focusManager = fm }
                val catch = remember { FocusRequester() }
                catcher = catch
                Box(
                    Modifier.requiredSize(960.dp, 540.dp).background(Fluent.colors.bg)
                        .onPreviewKeyEvent { NativeKeys.onPreviewKey(it) }.onKeyEvent { NativeKeys.onKey(it) },
                ) {
                    TvShell()
                    Box(Modifier.size(1.dp).focusRequester(catch).focusable().testTag("tv-feat-catcher"))
                }
            }
        }
        compose.waitForIdle()
        frames(3)
    }

    private fun press(key: Key, times: Int = 1) {
        repeat(times) {
            compose.waitForIdle()
            clock += 400
            if (compose.onAllNodes(isFocused()).fetchSemanticsNodes().isNotEmpty()) {
                compose.onNode(isFocused()).performKeyInput { pressKey(key) }
            } else {
                compose.runOnIdle { runCatching { catcher.requestFocus() } }
                compose.waitForIdle()
                compose.onNodeWithTag("tv-feat-catcher").performKeyInput { pressKey(key) }
            }
            flushEdt()
            frames(2)
        }
    }

    private fun holdOk() {
        compose.waitForIdle()
        clock += 400
        if (compose.onAllNodes(isFocused()).fetchSemanticsNodes().isEmpty()) {
            compose.runOnIdle { runCatching { catcher.requestFocus() } }
            compose.waitForIdle()
        }
        val node = if (compose.onAllNodes(isFocused()).fetchSemanticsNodes().isNotEmpty()) compose.onNode(isFocused()) else compose.onNodeWithTag("tv-feat-catcher")
        node.performKeyInput { keyDown(Key.Enter) }
        clock += 500
        frames(1)
        node.performKeyInput { keyUp(Key.Enter) }
        flushEdt()
        frames(3)
    }

    private fun hasTag(tag: String): Boolean = runCatching { compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    private fun hasText(text: String): Boolean = runCatching { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    private fun heroTitle(): String = compose.onAllNodesWithTag("tv-home-hero-title", useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()
        ?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
    private fun cursorState(): String? = runCatching { (Navigator.current.uiState.peek("tv.cursor") as? TvCursor)?.let { "${it.row}/${it.item}" } }.getOrNull()
    private fun cursorRow(): String? = runCatching { (Navigator.current.uiState.peek("tv.cursor") as? TvCursor)?.row }.getOrNull()
    private fun cursorItem(): String? = runCatching { (Navigator.current.uiState.peek("tv.cursor") as? TvCursor)?.item }.getOrNull()
    private fun dotSelected(i: Int): Boolean =
        compose.onAllNodesWithTag("tv-featured-dot-$i", useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()?.config?.getOrNull(SemanticsProperties.Selected) == true
    private fun slides(): List<LoadResponse> {
        val vm = AppVms.get<com.lagradost.cloudstream3.ui.home.HomeViewModel>()
        val res = vm.preview.value as? Resource.Success ?: return emptyList()
        return res.value.second
    }
    @Test
    fun theFeaturedSlidesAreTheFirstStopWithDotsOkMenuAndTheCardReturningOnDown() {
        val api = DemoApi(banner = true)
        install(api)
        startShell()
        waitFor { slides().isNotEmpty() && hasTag("tv-featured") && hasText("Trending") }
        val slides = slides()
        assertTrue(slides.size >= 2, "the source supplied featured titles")
        waitFor { heroTitle() == slides[0].name }
        // Home opens on the featured area (first slide), with its dots
        assertEquals("featured/f0", cursorState(), "Home opens with the featured area focused")
        assertTrue(dotSelected(0), "the first position dot is the current one")
        assertFalse(dotSelected(1))
        assertFalse(hasTag("tv-featured-poster"), "a slide without a portrait poster shows no poster box")
        val loadsAfterPreview = api.loads.get()
        val rowsAfterPreview = api.rowLoads.get()

        // Right/Left go through the slides (round the end) without leaving the featured area or starting requests
        press(Key.DirectionRight)
        assertEquals("featured/f1", cursorState())
        waitFor { heroTitle() == slides[1].name }
        assertTrue(dotSelected(1) && !dotSelected(0), "the dot follows the slide")
        press(Key.DirectionLeft)
        assertEquals("featured/f0", cursorState())
        waitFor { heroTitle() == slides[0].name }
        press(Key.DirectionLeft)
        assertEquals("featured/f${slides.size - 1}", cursorState(), "Left from the first slide goes round to the last")
        waitFor { heroTitle() == slides.last().name }
        assertTrue(dotSelected(slides.size - 1))
        press(Key.DirectionRight)
        assertEquals("featured/f0", cursorState(), "Right from the last slide goes round to the first")
        waitFor { heroTitle() == slides[0].name }
        assertEquals(loadsAfterPreview, api.loads.get(), "moving through the featured slides starts no network request")
        assertEquals(rowsAfterPreview, api.rowLoads.get(), "moving through the featured slides reloads no row")

        // Down goes to the rows: the hero shows the focused card's details as before (not the featured title)
        press(Key.DirectionDown)
        assertTrue(cursorRow()?.startsWith("row:") == true, "Down from the featured area goes to the first row, was ${cursorState()}")
        val firstCardItem = cursorItem()
        assertNotNull(firstCardItem)
        waitFor { heroTitle() == "Film 0" }
        assertFalse(hasTag("tv-featured"), "a focused card shows its own details, not the featured area")
        press(Key.DirectionRight)
        waitFor { heroTitle() == "Film 1" }
        val secondCardItem = cursorItem()

        // Up from the first row returns to the featured title; Up again reaches the navigation bar; Down comes back to the page
        press(Key.DirectionUp)
        assertEquals("featured/f0", cursorState(), "Up from the first row goes to the featured area")
        waitFor { heroTitle() == slides[0].name && hasTag("tv-featured") }
        press(Key.DirectionUp)
        assertTrue(TvNav.focused, "Up again from the featured area reaches the navigation bar")
        press(Key.DirectionDown)
        assertFalse(TvNav.focused, "Down from the navigation comes back to the page")
        assertEquals("featured/f0", cursorState(), "the featured area is still where the page was left")
        waitFor { heroTitle() == slides[0].name }
        // Down returns to the card the user came from (Film 1 in the row), not the first card
        press(Key.DirectionDown)
        assertEquals("row:Trending/$secondCardItem", cursorState(), "Down returns to the card the user came from")
        waitFor { heroTitle() == "Film 1" }
        // Up from the row again, Down returns to that same card
        press(Key.DirectionUp)
        press(Key.DirectionDown)
        assertEquals("row:Trending/$secondCardItem", cursorState(), "Down again returns to the same card")
        waitFor { heroTitle() == "Film 1" }

        // OK on a featured title opens its title page
        press(Key.DirectionUp)
        assertEquals("featured/f0", cursorState())
        press(Key.Enter)
        flushEdt()
        frames(3)
        waitFor { Navigator.current.route is Route.Details }
        val details = Navigator.current.route as Route.Details
        assertEquals(slides[0].url, details.url, "OK on the featured title opens that title's page")
        assertEquals(slides[0].name, details.name)
        // Back returns to Home with the featured area still focused
        press(Key.Escape)
        flushEdt()
        frames(3)
        waitFor { Navigator.current.route is Route.Home && hasTag("tv-featured") }
        waitFor { heroTitle() == slides[0].name }
        // held OK opens the usual card menu (Play / Open title page)
        holdOk()
        val overlay = TvOverlays.current
        assertNotNull(overlay, "holding OK on a featured title opens its menu")
        assertTrue(overlay is com.lagradost.desktop.ui.tv.TvOverlay.Menu && overlay.title == slides[0].name, "the menu is the title's card menu, was $overlay")
        assertTrue(overlay.items.any { it.label == "Play" } && overlay.items.any { it.label == "Open title page" }, "the card menu has Play and Open title page")
        press(Key.DirectionDown)
        press(Key.Enter)
        flushEdt()
        frames(3)
        waitFor { Navigator.current.route is Route.Details }
        assertEquals(slides[0].url, (Navigator.current.route as Route.Details).url, "the menu's Open title page opens the featured title")
        assertEquals(0, (Navigator.current.route as Route.Details).startAction, "Open title page does not start playing")
    }

    @Test
    fun aSourceWithoutFeaturedTitlesLooksAndWorksAsBefore() {
        val api = DemoApi(banner = false)
        install(api)
        startShell()
        waitFor { hasText("Trending") && hasText("Film 0") }
        waitFor { heroTitle() == "Film 0" }
        assertFalse(hasTag("tv-featured"), "no featured area for a source without featured titles")
        assertEquals(TV_HOME_FEATURED_NEVER, cursorRow()?.takeIf { it == "featured" } ?: TV_HOME_FEATURED_NEVER)
        assertTrue(cursorRow()?.startsWith("row:") == true, "Home opens on the first row, was ${cursorState()}")
        assertTrue(cursorItem()?.contains("https://featured.test/t/0") == true, "the first card has the cursor, was ${cursorItem()}")
        // Up from the first row reaches the navigation directly (there is no featured stop)
        press(Key.DirectionUp)
        assertTrue(TvNav.focused, "Up from the first row reaches the navigation bar")
    }

    private companion object {
        const val TV_HOME_FEATURED_NEVER = "__none__"
    }
}
