package com.lagradost.desktop.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.NativeKeys
import com.lagradost.desktop.core.Entry
import com.lagradost.desktop.core.LocalNavEntry
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.tv.TvNav
import com.lagradost.desktop.ui.tv.TvOverlays
import com.lagradost.desktop.ui.tv.TvSection
import com.lagradost.desktop.ui.tv.tvUniqueIds
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A "See all" row (TV Section) with the real page and keys: loading its next page while the remote is already moving on (moving the
 * cursor must not cancel the page that is on its way and mark the row as having no more), and a row with repeated titles (the same
 * address twice: a lazy grid crashes on two items with one key).
 */
class TvSectionLoadMoreUiTest {
    @get:Rule
    val compose = createComposeRule()

    private var clock = 10_000L
    private lateinit var catcher: FocusRequester
    private val pages = ArrayDeque<CompletableDeferred<Pair<List<SearchResponse>, Boolean>>>()
    private var calls = 0

    private object DemoApi : MainAPI() {
        override var name = "Demo"
        override var mainUrl = "https://demo.test"
    }

    private fun card(i: Int): SearchResponse = with(DemoApi) { newMovieSearchResponse("Title $i", "https://demo.test/title/$i", TvType.Movie) }

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-section-ui-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        clock = 10_000L
        TvInput.resetForTest { clock }
        TvOverlays.reset()
        TvNav.reset()
        InputMode.keyboard = false
        TvMode.setForTest(true)
        pages.clear()
        calls = 0
    }

    @After
    fun tearDown() {
        TvMode.setForTest(false)
        TvOverlays.reset()
        TvInput.resetForTest()
        TvNav.reset()
        NativeKeys.focusManager = null
        InputMode.keyboard = false
    }

    private fun settle() {
        repeat(4) { compose.mainClock.advanceTimeByFrame(); compose.waitForIdle() }
    }

    private fun press(key: Key) {
        compose.waitForIdle()
        clock += 400
        compose.onNodeWithTag("tv-section-catcher").performKeyInput { pressKey(key) }
        compose.waitForIdle()
    }

    private fun start(route: Route.Section) {
        compose.setContent {
            FluentTheme {
                val fm = LocalFocusManager.current
                SideEffect { NativeKeys.focusManager = fm }
                val catch = remember { FocusRequester() }
                catcher = catch
                Box(
                    Modifier.fillMaxSize().background(Fluent.colors.bg)
                        .onPreviewKeyEvent { NativeKeys.onPreviewKey(it) }.onKeyEvent { NativeKeys.onKey(it) },
                ) {
                    val entry = remember { Entry(route) }
                    CompositionLocalProvider(LocalNavEntry provides entry) { TvSection(route) }
                    Box(Modifier.size(1.dp).align(Alignment.TopStart).focusRequester(catch).focusable().testTag("tv-section-catcher"))
                }
            }
        }
        compose.waitForIdle()
        compose.runOnIdle { runCatching { catcher.requestFocus() } }
        settle()
    }

    @Test
    fun movingTheCursorDoesNotCancelThePageBeingLoaded() {
        val first = (1..4).map(::card)
        val second = (5..8).map(::card)
        val third = (9..12).map(::card)
        val route = Route.Section(
            title = "Trending", items = first,
            more = {
                calls++
                val page = CompletableDeferred<Pair<List<SearchResponse>, Boolean>>()
                pages.addLast(page)
                page.await()
            },
        )
        start(route)

        // the first page is asked for as soon as the row opens (the focus is already near its end: the columns of the window decide)
        assertEquals(1, calls, "the first page of the row must be requested")
        // the remote moves on while that page is still on its way
        press(Key.DirectionRight)
        press(Key.DirectionRight)
        settle()
        // now the page arrives
        compose.runOnIdle { pages.removeFirst().complete(second to true) }
        settle()
        settle()
        compose.onNodeWithText("8+ titles").assertExists()
        compose.onNodeWithText("Title 8").assertExists()

        // the focus is still near the end of the eight: the next page was asked for, the remote keeps moving and that one arrives too
        assertEquals(2, calls, "eight cards with more to come ask for the next page")
        press(Key.DirectionRight)
        compose.runOnIdle { pages.removeFirst().complete(third to false) }
        settle()
        settle()
        compose.onNodeWithText("12 titles").assertExists()
        compose.onNodeWithText("Title 12").assertExists()
        assertTrue(calls >= 2)
    }

    @Test
    fun repeatedTitlesInARowGetUniqueListKeys() {
        // the same title (address, extension and name) twice, once more and another one: a lazy grid crashes on repeated keys
        fun same(): SearchResponse = with(DemoApi) { newMovieSearchResponse("Same Title", "https://demo.test/same", TvType.Movie) }
        val route = Route.Section(title = "Duplicates", items = listOf(same(), same(), card(9), same()))
        assertEquals(listOf("a", "a#1", "b", "a#2"), tvUniqueIds(listOf("a", "a", "b", "a")), "the helper numbers repeated keys")
        start(route)
        assertEquals(3, compose.onAllNodesWithText("Same Title").fetchSemanticsNodes().size, "all three copies of the repeated title are shown (no crash on a duplicate key)")
        compose.onNodeWithText("Title 9").assertExists()
        // the last copy (the third "Same Title") is reachable with the arrows and is its own cursor item
        press(Key.DirectionRight)
        press(Key.DirectionRight)
        press(Key.DirectionRight)
        settle()
        compose.onNodeWithText("Duplicates").assertExists()
    }
}
