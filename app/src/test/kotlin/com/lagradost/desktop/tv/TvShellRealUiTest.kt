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
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.ui.search.SearchViewModel
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.NativeKeys
import com.lagradost.desktop.core.AppVms
import com.lagradost.desktop.core.Entry
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.tv.TvNav
import com.lagradost.desktop.ui.tv.TvOverlay
import com.lagradost.desktop.ui.tv.TvOverlays
import com.lagradost.desktop.ui.tv.TvShell
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.awt.EventQueue
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The real TV shell (TvShell: navigation, the real page of the current route, the real overlays) with the real key handling of the
 * window, off-screen:
 *  - Home shows the saved titles of the library in My list; the hero follows the focused card and OK opens the card under the cursor;
 *  - holding OK opens the page's menu (TV Settings: the TV mode choice) and OK changes a setting;
 *  - before Back leaves, a question comes up: Right moves to Confirm, a recomposition behind it does not pull the focus back, OK confirms.
 */
class TvShellRealUiTest {
    @get:Rule
    val compose = createComposeRule()

    private var clock = 10_000L
    private lateinit var catcher: FocusRequester
    private var savedHideSpoilers = true
    private val seeded = listOf(101, 102)

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-shell-ui-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        clock = 10_000L
        TvInput.resetForTest { clock }
        TvOverlays.reset()
        TvNav.reset()
        InputMode.keyboard = false
        TvMode.setForTest(true)
        savedHideSpoilers = Appearance.hideSpoilers
        Appearance.hideSpoilers = true
    }

    @After
    fun tearDown() {
        Appearance.hideSpoilers = savedHideSpoilers
        seeded.forEach { runCatching { DataStoreHelper.deleteBookmarkedData(it) } }
        runCatching { DataStoreHelper.homeBookmarkedList = IntArray(0) }
        setStack(Route.Home)
        TvMode.setForTest(false)
        TvOverlays.reset()
        TvInput.resetForTest()
        TvNav.reset()
        NativeKeys.focusManager = null
        InputMode.keyboard = false
    }

    private fun flushEdt() {
        if (!EventQueue.isDispatchThread()) repeat(3) { EventQueue.invokeAndWait {} }
    }

    private fun setStack(vararg routes: Route) {
        flushEdt()
        EventQueue.invokeAndWait {
            Navigator.stack.forEach { it.vms.clear() }
            Navigator.stack.clear()
            routes.forEach { Navigator.stack.add(Entry(it)) }
        }
    }

    private fun frames(n: Int = 3) {
        repeat(n) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
    }

    /** Waits (real time, pumping frames) until [what] is true: pages load their lists on other threads and answer on the main one */
    private fun waitFor(timeoutMs: Long = 5_000L, what: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            flushEdt()
            frames(1)
            if (what()) return
            Thread.sleep(25)
        }
        assertTrue(what(), "timed out after ${timeoutMs}ms")
    }

    private fun startShell(vararg routes: Route) {
        setStack(*routes)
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
                    Box(Modifier.size(1.dp).focusRequester(catch).focusable().testTag("tv-real-catcher"))
                }
            }
        }
        compose.waitForIdle()
        compose.runOnIdle { runCatching { catcher.requestFocus() } }
        frames(3)
    }

    private fun press(key: Key, times: Int = 1) {
        repeat(times) {
            compose.waitForIdle()
            clock += 400
            compose.onNodeWithTag("tv-real-catcher").performKeyInput { pressKey(key) }
            flushEdt()
            frames(2)
        }
    }

    /** Holds the OK key longer than a tap: the press comes when it is let go, and a held OK is the page's Menu key */
    private fun holdOk() {
        compose.waitForIdle()
        clock += 400
        compose.onNodeWithTag("tv-real-catcher").performKeyInput { keyDown(Key.Enter) }
        clock += 500
        frames(1)
        compose.onNodeWithTag("tv-real-catcher").performKeyInput { keyUp(Key.Enter) }
        flushEdt()
        frames(3)
    }

    private fun click(key: Key) {
        press(key)
    }

    private fun hasText(text: String): Boolean = runCatching { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    private fun heroTitle(): String = runCatching {
        compose.onAllNodesWithTag("tv-home-hero-title").fetchSemanticsNodes().firstOrNull()?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
    }.getOrDefault("")

    private fun seedLibrary() {
        val now = System.currentTimeMillis()
        fun add(id: Int, name: String, updated: Long) {
            DataStoreHelper.setBookmarkedData(id, DataStoreHelper.BookmarkedData(
                bookmarkedTime = now, id = id, latestUpdatedTime = updated, name = name,
                url = "https://demo.test/$name", apiName = "Demo", type = TvType.Movie, posterUrl = null, year = 2024,
            ))
            DataStoreHelper.setResultWatchState(id, WatchType.WATCHING.internalId)
        }
        add(101, "Alpha", 2_000L)
        add(102, "Beta", 1_000L)
        DataStoreHelper.homeBookmarkedList = IntArray(0)
    }

    @Test
    fun onHomeTheHeroFollowsTheFocusedCardAndOkOpensIt() {
        seedLibrary()
        startShell(Route.Home)
        // the library's saved titles arrive as the My list row of the real page; Alpha (newest) has the focus, the hero shows it
        waitFor { hasText("My list") }
        waitFor { hasText("Alpha") && hasText("Beta") }
        waitFor { heroTitle() == "Alpha" }
        compose.onNodeWithTag("tv-home-hero-title").assertTextEquals("Alpha")

        // Right: the focus moves to Beta and the hero follows it at once
        press(Key.DirectionRight)
        frames(2)
        compose.onNodeWithTag("tv-home-hero-title").assertTextEquals("Beta")

        // OK opens the title under the cursor (on the old code OK looked the cursor's card name up as a number and did nothing)
        press(Key.Enter)
        flushEdt()
        frames(2)
        val route = Navigator.current.route
        assertTrue(route is Route.Details, "OK on a Home card must open its title page, was $route")
        assertEquals("https://demo.test/Beta", (route as Route.Details).url)
    }

    @Test
    fun okChangesASettingAndAHeldOkOpensTheMenuOfThePage() {
        startShell(Route.Settings())
        waitFor { hasText("Hide spoilers in episode lists") }
        // the list opens on TV mode (first item): Down x4 reaches Hide spoilers (tv, accent, performance, autoplay, spoilers)
        press(Key.DirectionDown, 4)
        // OK toggles the setting: the old code parsed the focused item's id as a number and did nothing
        assertTrue(Appearance.hideSpoilers)
        press(Key.Enter)
        assertTrue(!Appearance.hideSpoilers, "OK on a setting must change it")
        compose.onNodeWithText("Stills of episodes ahead are covered and their descriptions hidden").assertExists()
        press(Key.Enter)
        assertTrue(Appearance.hideSpoilers, "OK again switches it back on")

        // Up x4 back to TV mode, then a held OK is the page's Menu key: the TV mode choice opens over the page
        press(Key.DirectionUp, 4)
        holdOk()
        val overlay = TvOverlays.current
        assertNotNull(overlay, "holding OK on TV Settings must open the menu (the old code dropped the held press)")
        assertTrue(overlay is TvOverlay.Menu && overlay.title == "TV mode", "the held OK must open the TV mode menu, was $overlay")
        compose.onNodeWithText("When TV mode is on").assertExists()
        compose.onNodeWithText("On inside Plasma Bigscreen only").assertExists()
        // the menu has the keys: Back closes it, the page is still Settings
        press(Key.Escape)
        assertEquals(null, TvOverlays.current)
        assertTrue(Navigator.current.route is Route.Settings)
    }

    @Test
    fun backspaceOnAnEmptySearchBoxIsBack() {
        startShell(Route.Home, Route.Search())
        waitFor { hasText("Searches every extension you have installed.") }
        // the search box has the cursor and nothing is typed: Backspace is Back, so the page is left (it used to be swallowed)
        press(Key.Backspace)
        flushEdt()
        frames(2)
        assertTrue(Navigator.current.route is Route.Home, "Backspace in an empty search box must go Back, was ${Navigator.current.route}")
    }

    @Test
    fun comingBackToTheSearchPageDoesNotSearchTheSameQueryAgain() {
        val vm = AppVms.get<SearchViewModel>()
        startShell(Route.Home, Route.Search(query = "dune"))
        waitFor { hasText("0 results for “dune”") }
        waitFor { vm.searchResponse.value is Resource.Success || vm.searchResponse.value is Resource.Failure }
        val before = vm.searchResponse.value
        val beforeSearch = vm.currentSearch.value

        // open a title on top of the search (as OK on a result does) and leave it with Back
        compose.runOnIdle { Navigator.go(Route.Details("https://demo.test/title", "Demo", "A Title", null)) }
        flushEdt()
        waitFor { Navigator.current.route is Route.Details }
        frames(3)
        press(Key.Escape)
        flushEdt()
        waitFor { Navigator.current.route is Route.Search }
        frames(4)
        Thread.sleep(150)
        frames(2)
        // the query and its results were still in the view model: searching again would have cancelled them and started over
        assertTrue(vm.searchResponse.value === before, "coming Back to the search page must not start the same search again")
        assertTrue(vm.currentSearch.value === beforeSearch, "the results of the query are kept as they were")
        assertTrue(hasText("0 results for “dune”"), "the results of the query are still on the page")
    }

    @Test
    fun holdingOkOnASettingWithoutAMenuTogglesItInsteadOfDoingNothing() {
        val ctx = DesktopBootstrap.activity
        val key = ctx.getString(com.lagradost.cloudstream3.R.string.autoplay_next_key)
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(ctx)
        val before = prefs.getBoolean(key, true)
        try {
            startShell(Route.Settings())
            waitFor { hasText("TV mode") }
            // the settings list opens on TV mode (the one entry with a menu: its held OK opens the TV mode choice); autoplay is the fourth entry
            press(Key.DirectionDown, 3)
            waitFor { hasText("Autoplay next episode") }
            // a held OK on a setting without a menu is a plain OK: it toggles the setting (it used to be swallowed as a held menu key that did nothing)
            holdOk()
            assertEquals(!before, prefs.getBoolean(key, before), "holding OK on Autoplay next episode must toggle it")
            holdOk()
            assertEquals(before, prefs.getBoolean(key, before), "holding OK again toggles it back")
        } finally {
            prefs.edit().putBoolean(key, before).apply()
        }
    }
}
