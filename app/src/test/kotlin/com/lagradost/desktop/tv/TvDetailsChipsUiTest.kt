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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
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
import com.lagradost.desktop.ui.tv.TvCastModel
import com.lagradost.desktop.ui.tv.TvDetailAction
import com.lagradost.desktop.ui.tv.TvDetailsContent
import com.lagradost.desktop.ui.tv.TvDetailsModel
import com.lagradost.desktop.ui.tv.TvEpisodeModel
import com.lagradost.desktop.ui.tv.TvNav
import com.lagradost.desktop.ui.tv.TvOverlays
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A title with many seasons and many episode ranges: the chips scroll sideways and the focused chip (the last season, the jump chip,
 * the first chip again) is brought fully into view with the arrows of the remote.
 */
class TvDetailsChipsUiTest {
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
            val dir = Files.createTempDirectory("cs3d-tv-chips-ui-test").toFile()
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

    private fun press(keys: List<Key>) {
        for (key in keys) {
            compose.waitForIdle()
            clock += 400
            compose.onNodeWithTag("tv-chips-catcher").performKeyInput { pressKey(key) }
            compose.waitForIdle()
        }
        settle()
    }

    private fun press(key: Key) = press(listOf(key))

    private fun chipBounds(text: String) = compose.onNodeWithText(text).getUnclippedBoundsInRoot()

    private fun assertChipFullyInView(text: String, why: String) {
        val root = compose.onNodeWithTag("tv-chips-root").getUnclippedBoundsInRoot()
        val chip = chipBounds(text)
        // a chip grows 7 % when focused and its ring sits on its edge: 3 dp of room around it
        val room = 3.dp
        assertTrue(chip.left >= root.left + room, "$why: left ${chip.left} of '$text' must be inside the screen (${root.left} + $room)")
        assertTrue(chip.right <= root.right - room, "$why: right ${chip.right} of '$text' must be inside the screen (${root.right} - $room)")
        assertTrue(chip.top >= root.top && chip.bottom <= root.bottom, "$why: '$text' must be inside the screen vertically, was $chip")
        assertEquals(960.dp.value, root.right.value, 1f)
    }

    @Test
    fun longSeasonAndRangeRowsScrollWithTheFocusAndTheFocusedChipIsAlwaysInView() {
        // thirty seasons and fourteen ranges: neither fits one line of 960 units
        val seasons = (1..30).map { "S$it" to it }
        val ranges = (1..14).map { i -> "${(i - 1) * 100 + 1}–${i * 100}" }
        val episodes = (1..100).map { i -> TvEpisodeModel("e$i", "E$i", "Episode $i", null, 0f, false, i == 34) }
        val similar = (1..4).mapIndexed { i, n -> DemoApi.newMovieSearchResponse("Similar $n", "https://demo.test/s/$i", TvType.Movie) }
        val model = TvDetailsModel(
            title = "The Hundred Seasons", logo = null, backdrop = null, facts = listOf("2024", "Series"),
            plot = "A series with thirty seasons and fourteen hundred episodes.",
            actions = listOf(TvDetailAction("play", "Resume S30 · E34", "▶", primary = true), TvDetailAction("library", "Library", "＋")),
            seasons = seasons, selectedSeasonIndex = 0,
            ranges = ranges, selectedRangeIndex = 0, jumpLabel = "Jump to E1234", nextEpisodeKey = "e34",
            episodes = episodes,
            cast = listOf(TvCastModel("c0", "Mara Ellison", "Keeper", null)),
            similar = similar, episodesNote = "100 shown",
        )
        val cursor = TvCursor()
        var jumps = 0
        compose.setContent {
            FluentTheme {
                val fm = LocalFocusManager.current
                SideEffect { NativeKeys.focusManager = fm }
                val catch = remember { FocusRequester() }
                catcher = catch
                Box(
                    Modifier.requiredSize(960.dp, 540.dp).background(Color(0xFF101010))
                        .onPreviewKeyEvent { NativeKeys.onPreviewKey(it) }.onKeyEvent { NativeKeys.onKey(it) }
                        .testTag("tv-chips-root"),
                ) {
                    TvDetailsContent(
                        model, cursor, active = true, onAction = {}, onSeason = { _, _ -> }, onRange = { _, _ -> },
                        onJump = { jumps++ }, onEpisode = {}, onEpisodeMenu = {}, onSimilar = {}, onSimilarMenu = {},
                    )
                    TvLayer(TvInput.PAGE) { press ->
                        when (press.key) {
                            TvKey.Up, TvKey.Down, TvKey.Left, TvKey.Right -> { cursor.move(press.key.move!!); true }
                            // the title page's own layer jumps to the current episode on OK on the jump chip
                            TvKey.Ok -> { if (cursor.row == "fixed:ranges" && cursor.item == "jump") jumps++; true }
                            else -> false
                        }
                    }
                    Box(Modifier.size(1.dp).focusRequester(catch).focusable().testTag("tv-chips-catcher"))
                }
            }
        }
        compose.waitForIdle()
        compose.runOnIdle { runCatching { catcher.requestFocus() } }
        settle()

        // 1. the page opens on the actions row (Resume)
        assertEquals("fixed:actions", cursor.row)
        assertEquals("play", cursor.item)

        // 2. Down to the seasons: 30 chips do not fit one line, so the row scrolls. The first chip is shown, the last is not made yet.
        press(Key.DirectionDown)
        assertEquals("fixed:seasons", cursor.row)
        assertEquals("s0", cursor.item)
        compose.onNodeWithText("S1").assertExists()
        assertTrue(compose.onAllNodesWithText("S30").fetchSemanticsNodes().isEmpty(), "S30 must not be in the list before the row scrolls to it")
        assertChipFullyInView("S1", "the first season")

        // 3. Right x29 to the last season: the row scrolls along and S30 is whole on the screen
        press(List(29) { Key.DirectionRight })
        assertEquals("s29", cursor.item)
        compose.onNodeWithText("S30").assertExists()
        assertChipFullyInView("S30", "the last season, after scrolling right")
        assertTrue(compose.onAllNodesWithText("S1").fetchSemanticsNodes().isEmpty(), "S1 scrolled out of the row and out of the list")

        // 4. Left x29 back to the first: the row scrolls back and S1 is whole again
        press(List(29) { Key.DirectionLeft })
        assertEquals("s0", cursor.item)
        assertChipFullyInView("S1", "the first season again, after scrolling back")

        // 5. Down to the episode ranges: "Down" on the ranges row is the episodes? No: the cursor is on the seasons; Down goes to the ranges
        press(Key.DirectionDown)
        assertEquals("fixed:ranges", cursor.row)
        assertEquals("r0", cursor.item)
        assertChipFullyInView("1–100", "the first range")
        assertTrue(compose.onAllNodesWithText("Jump to E1234").fetchSemanticsNodes().isEmpty(), "the jump chip is off the right edge before the row scrolls")

        // 6. Right x14 to the jump chip at the end of the row: the row scrolls and the jump chip is whole on the screen; OK jumps
        press(List(14) { Key.DirectionRight })
        assertEquals("jump", cursor.item)
        compose.onNodeWithText("Jump to E1234").assertExists()
        assertChipFullyInView("Jump to E1234", "the jump chip, after scrolling right")
        press(Key.Enter)
        assertEquals(1, jumps, "OK on the jump chip must jump to the current episode")

        // 7. Left x14 back to the first range: whole on the screen again
        press(List(14) { Key.DirectionLeft })
        assertEquals("r0", cursor.item)
        assertChipFullyInView("1–100", "the first range again, after scrolling back")
    }
}
