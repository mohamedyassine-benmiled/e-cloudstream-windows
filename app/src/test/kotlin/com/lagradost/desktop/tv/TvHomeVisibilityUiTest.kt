package com.lagradost.desktop.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.NativeKeys
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.tv.LocalTvPageActive
import com.lagradost.desktop.ui.tv.TvHomeEntry
import com.lagradost.desktop.ui.tv.TvHomeRows
import com.lagradost.desktop.ui.tv.TvNav
import com.lagradost.desktop.ui.tv.TvOverlays
import com.lagradost.desktop.ui.tv.cursorLines
import com.lagradost.desktop.ui.tv.tvCardKey
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The focused card of Home, with its title, its type label and the ring around it, is fully inside the rows area (and so on the screen):
 * when the page opens on a restored focus (first frame), while the arrows move along the rows and down into the next ones, and after the
 * list is read again (a row added in front, the focused row taken away).
 */
class TvHomeVisibilityUiTest {
    @get:Rule
    val compose = createComposeRule()

    private object DemoApi : MainAPI() {
        override var name = "Demo"
        override var mainUrl = "https://demo.test"
    }

    private var clock = 10_000L
    private lateinit var catcher: FocusRequester

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-home-ui-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        clock = 10_000L
        TvInput.resetForTest { clock }
        TvOverlays.reset()
        TvNav.reset()
        InputMode.keyboard = false
        TvMode.setForTest(true)
    }

    @After
    fun tearDown() {
        TvMode.setForTest(false)
        TvInput.resetForTest()
        TvNav.reset()
        NativeKeys.focusManager = null
        InputMode.keyboard = false
    }

    private fun settle() {
        repeat(3) { compose.mainClock.advanceTimeByFrame(); compose.waitForIdle() }
    }

    private fun press(key: Key) {
        compose.waitForIdle()
        clock += 400
        compose.onNodeWithTag("tv-home-catcher").performKeyInput { pressKey(key) }
        compose.waitForIdle()
        settle()
    }

    private fun press(keys: List<Key>) = keys.forEach { press(it) }

    private fun movie(name: String, i: Int) = DemoApi.newMovieSearchResponse(name, "https://demo.test/m/$i", TvType.Movie) { posterUrl = "gen:$name" }

    private fun row(key: String, title: String, names: List<String>, landscape: Boolean = false) =
        TvHomeEntry.Row(key, title, names.mapIndexed { i, n -> movie(n, key.hashCode() + i) }, landscape)

    private val continueRow = row("continue", "Continue watching", listOf("Harbor Lights", "The Quiet Orbit", "Paper Lanterns", "North of Winter"), landscape = true)
    private val trending = row("row:Trending now", "Trending now", listOf("The Lantern Keepers", "Salt and Thunder", "Glasshouse", "The Long Meridian", "Copper Sky", "Field Notes", "A Small Eternity"))
    private val fresh = row("row:New releases", "New releases", listOf("Midnight Compass", "The Cartographer", "Tides of Marrow", "Silver Line", "Echo Garden"))
    private val more = row("row:More like this", "More like this", listOf("Northwind", "Southbound", "East of Eden", "Westward", "Belvedere", "Cinder", "Marlowe", "Quarry"))

    private fun cardTag(entries: List<TvHomeEntry>, rowKey: String, index: Int): String {
        val r = entries.first { it.key == rowKey } as TvHomeEntry.Row
        return "tv-card-$rowKey-${r.cards[index].name}"
    }

    /** The focused card, its labels and room for its ring: inside the rows area, inside the window */
    private fun assertFocusedCardFullyVisible(entries: List<TvHomeEntry>, rowKey: String, index: Int, cursor: TvCursor, why: String) {
        val r = entries.first { it.key == rowKey } as TvHomeEntry.Row
        assertEquals(rowKey, cursor.row, "$why: the cursor must be on $rowKey")
        assertEquals(tvCardKey(index, r.cards[index]), cursor.item, "$why: the cursor must be on card $index of $rowKey")
        val rows = compose.onNodeWithTag("tv-home-rows").getUnclippedBoundsInRoot()
        val card = compose.onNodeWithTag(cardTag(entries, rowKey, index)).getUnclippedBoundsInRoot()
        // room the ring needs outside the layout box of the card: the picture grows 7 % (about 5 dp around a 147 dp tall poster)
        val ring = 5.dp
        assertTrue(card.top >= rows.top + ring, "$why: top ${card.top} of the card must be at least $ring below the top ${rows.top} of the rows area")
        assertTrue(card.bottom <= rows.bottom - ring, "$why: bottom ${card.bottom} of the card (title and label included) must be at least $ring above the bottom ${rows.bottom} of the rows area")
        assertTrue(card.left >= rows.left + ring, "$why: left ${card.left} must be at least $ring inside ${rows.left}")
        assertTrue(card.right <= rows.right - ring, "$why: right ${card.right} must be at least $ring inside ${rows.right}")
        // the screen is 960 x 540 units (density 1 in this test): the whole card is on the screen
        assertTrue(card.top >= 0.dp && card.bottom <= 540.dp && card.left >= 0.dp && card.right <= 960.dp, "$why: the card must be on the screen, was $card")
    }

    @Test
    fun theFocusedCardIsFullyVisibleOnRestoreOnMovesAndAfterARefresh() {
        // what Home shows under the 186 dp backdrop: continue watching, trending, new releases, more like this
        val initial = listOf(continueRow, trending, fresh, more)
        val state = mutableStateOf(initial)
        val cursor = TvCursor()
        cursor.sync(cursorLines(initial))
        // a restored focus: the third card of the second row before the page is first composed
        cursor.focus("row:Trending now", tvCardKey(2, trending.cards[2]))
        compose.setContent {
            FluentTheme {
                val fm = LocalFocusManager.current
                SideEffect { NativeKeys.focusManager = fm }
                val catch = remember { FocusRequester() }
                catcher = catch
                Box(
                    Modifier.requiredSize(960.dp, 540.dp).background(Color(0xFF101010))
                        .onPreviewKeyEvent { NativeKeys.onPreviewKey(it) }.onKeyEvent { NativeKeys.onKey(it) }
                        .testTag("tv-home-root"),
                ) {
                    val list = state.value
                    SideEffect { cursor.sync(cursorLines(list)) }
                    androidx.compose.runtime.CompositionLocalProvider(LocalTvPageActive provides true) {
                        Column(Modifier.fillMaxSize()) {
                            // the backdrop with title and synopsis of Home
                            Box(Modifier.fillMaxWidth().height(186.dp).background(Color(0xFF15161B)))
                            TvHomeRows(cursor, list, active = true, modifier = Modifier.weight(1f)) { _, _, _ -> }
                        }
                    }
                    TvLayer(TvInput.PAGE) { press ->
                        when (press.key) {
                            TvKey.Up, TvKey.Down, TvKey.Left, TvKey.Right -> { cursor.move(press.key.move!!); true }
                            else -> false
                        }
                    }
                    Box(Modifier.size(1.dp).focusRequester(catch).focusable().testTag("tv-home-catcher"))
                }
            }
        }
        compose.waitForIdle()
        compose.runOnIdle { runCatching { catcher.requestFocus() } }
        settle()

        // 1. restored focus: on the very first laid out frame the focused row is at the top of the rows area and the card is whole
        assertFocusedCardFullyVisible(initial, "row:Trending now", 2, cursor, "restored focus")

        // 2. Down to the next row (its own place, card 0) and along it to the last card: each focused card is whole
        press(Key.DirectionDown)
        assertFocusedCardFullyVisible(initial, "row:New releases", 0, cursor, "Down to the next row")
        press(listOf(Key.DirectionRight, Key.DirectionRight, Key.DirectionRight))
        assertFocusedCardFullyVisible(initial, "row:New releases", 3, cursor, "Right along the row")
        press(listOf(Key.DirectionRight, Key.DirectionRight))
        assertFocusedCardFullyVisible(initial, "row:New releases", 4, cursor, "the last card of the row")
        // Left returns to the row's remembered card 0
        press(listOf(Key.DirectionLeft, Key.DirectionLeft, Key.DirectionLeft, Key.DirectionLeft, Key.DirectionLeft, Key.DirectionLeft))
        assertFocusedCardFullyVisible(initial, "row:New releases", 0, cursor, "Left to the first card")

        // 3. Up: the row above remembers its card (2), and the landscape row above still shows its first card whole
        press(Key.DirectionUp)
        assertFocusedCardFullyVisible(initial, "row:Trending now", 2, cursor, "Up to the row above (remembered card)")
        press(Key.DirectionUp)
        assertFocusedCardFullyVisible(initial, "continue", 0, cursor, "Up to continue watching")
        press(listOf(Key.DirectionRight, Key.DirectionRight, Key.DirectionRight))
        assertFocusedCardFullyVisible(initial, "continue", 3, cursor, "the last card of continue watching")
        press(Key.DirectionDown)
        assertFocusedCardFullyVisible(initial, "row:Trending now", 2, cursor, "Down again (remembered card)")

        // 4. a refresh adds a row in front of the list while the focus stays on its row: it is put at the top of the rows area at once
        compose.runOnIdle {
            state.value = listOf(row("row:new", "New on CloudStream", listOf("Arrival", "Beacon", "Cascade"))) + initial
        }
        compose.waitForIdle()
        settle()
        assertFocusedCardFullyVisible(state.value, "row:Trending now", 2, cursor, "a row added in front (refresh)")

        // 5. a refresh takes the focused row away: the next row takes over with its remembered card, whole
        compose.runOnIdle { state.value = state.value.filter { it.key != "row:Trending now" } }
        compose.waitForIdle()
        settle()
        assertFocusedCardFullyVisible(state.value, "row:New releases", 0, cursor, "the focused row removed (refresh)")

        // 6. and the arrows still work after the refresh
        press(Key.DirectionDown)
        assertFocusedCardFullyVisible(state.value, "row:More like this", 0, cursor, "Down after the refresh")
    }
}
