package com.lagradost.desktop.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.NativeKeys
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.tv.TV_ROW_EPISODES
import com.lagradost.desktop.ui.tv.TvCastModel
import com.lagradost.desktop.ui.tv.TvDetailAction
import com.lagradost.desktop.ui.tv.TvDetailsContent
import com.lagradost.desktop.ui.tv.TvDetailsKeyLayer
import com.lagradost.desktop.ui.tv.TvDetailsModel
import com.lagradost.desktop.ui.tv.TvEpisodeModel
import com.lagradost.desktop.ui.tv.TvNav
import com.lagradost.desktop.ui.tv.TvOverlays
import com.lagradost.desktop.ui.tv.detailRows
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals

/**
 * The real title page rows with the real key layer: the page opens while the episodes are still loading (cast and similar are already
 * there); when the episodes arrive the focus stays on the cast row (the row keys follow what a row shows, not its place), the next Down
 * reaches similar titles and OK opens one. A season change forgets the old row of episodes, so the new season starts on its first episode.
 */
class TvDetailsLateRowsUiTest {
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
            val dir = Files.createTempDirectory("cs3d-tv-details-ui-test").toFile()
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
        compose.onNodeWithTag("tv-details-catcher").performKeyInput { pressKey(key) }
        compose.waitForIdle()
        settle()
    }

    private fun card(name: String): SearchResponse = with(DemoApi) { newMovieSearchResponse(name, "https://demo.test/title/$name", TvType.Movie) }

    private fun base(
        episodes: List<TvEpisodeModel>,
        cast: List<TvCastModel> = listOf(TvCastModel("cast:0", "Mara Ellison", "Keeper", null), TvCastModel("cast:1", "Jon Vale", "Pilot", null)),
        similar: List<SearchResponse> = listOf(card("One")),
        seasons: List<Pair<String, Int>> = listOf("S1" to 1, "S2" to 2),
    ) = TvDetailsModel(
        title = "The Late Show", logo = null, backdrop = null, facts = listOf("2024", "Series"), plot = "A series.",
        actions = listOf(TvDetailAction("play", "Play E1", "▶", primary = true), TvDetailAction("library", "Library", "＋")),
        seasons = seasons, selectedSeasonIndex = 0,
        ranges = emptyList(), selectedRangeIndex = -1, jumpLabel = null, nextEpisodeKey = episodes.firstOrNull()?.key,
        episodes = episodes, cast = cast, similar = similar, episodesNote = if (episodes.isEmpty()) "Loading episodes…" else "${episodes.size} shown",
    )

    @Test
    fun episodesArrivingLateDoNotTakeTheFocusFromCastAndTheNextDownReachesSimilarTitles() {
        val cursor = TvCursor()
        val opened = ArrayList<String>()
        val episodes = (1..3).map { TvEpisodeModel("e$it", "E$it", "Episode $it", null, 0f, false, it == 1) }
        var loadEpisodes: (() -> Unit)? = null
        compose.setContent {
            FluentTheme {
                val fm = LocalFocusManager.current
                SideEffect { NativeKeys.focusManager = fm }
                val catch = remember { FocusRequester() }
                catcher = catch
                var model by remember { mutableStateOf(base(episodes = emptyList())) }
                SideEffect { loadEpisodes = { model = base(episodes = episodes) } }
                Box(
                    Modifier.requiredSize(960.dp, 540.dp).background(Color(0xFF101010))
                        .onPreviewKeyEvent { NativeKeys.onPreviewKey(it) }.onKeyEvent { NativeKeys.onKey(it) },
                ) {
                    val layout = remember(model) { detailRows(model) }
                    TvDetailsContent(
                        model, cursor, active = true, onAction = {}, onDub = { _, _ -> }, onSeason = { _, _ -> }, onRange = { _, _ -> }, onJump = {},
                        onEpisode = {}, onEpisodeMenu = {}, onSimilar = { opened += it.name }, onSimilarMenu = {},
                    )
                    TvDetailsKeyLayer(
                        layout = layout, cursor = cursor, active = true, episodeRowKey = layout.episodeRow?.line?.key,
                        onAction = {}, onDub = {}, onSeason = {}, onRange = { _, _ -> }, onEpisode = {}, onEpisodeMenu = {},
                        onSimilar = { opened += it.name }, onSimilarMenu = {},
                    )
                    Box(Modifier.size(1.dp).focusRequester(catch).focusable().testTag("tv-details-catcher"))
                }
            }
        }
        compose.waitForIdle()
        compose.runOnIdle { runCatching { catcher.requestFocus() } }
        settle()

        // The page opens on Play. Down passes seasons and the loading row before reaching cast.
        assertEquals("fixed:actions", cursor.row)
        press(Key.DirectionDown)
        assertEquals("fixed:seasons", cursor.row)
        press(Key.DirectionDown)
        assertEquals("scroll:episodes", cursor.row)
        press(Key.DirectionDown)
        assertEquals("scroll:cast", cursor.row)
        assertEquals("cast:0", cursor.item)

        // the episodes arrive while the focus sits on the cast row
        compose.runOnIdle { loadEpisodes?.invoke() }
        settle()
        assertEquals("scroll:cast", cursor.row, "the late episode row must not take the focus: the cast row keeps its own key")
        assertEquals("cast:0", cursor.item)

        // Down from cast reaches the similar titles, OK opens the first one
        press(Key.DirectionDown)
        assertEquals("scroll:similar", cursor.row)
        assertEquals("m0", cursor.item)
        press(Key.Enter)
        assertEquals(listOf("One"), opened, "OK on a similar title must open it (the focus was on the cast row, not on similar titles)")
    }

    @Test
    fun aSeasonChangeStartsTheEpisodesRowOnTheFirstEpisodeOfTheNewSeason() {
        val cursor = TvCursor()
        val seasonOne = (1..3).map { TvEpisodeModel("s1e$it", "E$it", "Season one $it", null, 0f, false, false) }
        val seasonTwo = (1..3).map { TvEpisodeModel("s2e$it", "E$it", "Season two $it", null, 0f, false, false) }
        compose.setContent {
            FluentTheme {
                val fm = LocalFocusManager.current
                SideEffect { NativeKeys.focusManager = fm }
                val catch = remember { FocusRequester() }
                catcher = catch
                var model by remember { mutableStateOf(base(episodes = seasonOne)) }
                // a season chip does on the page: the view model switches the season and the old row of episodes is forgotten
                val changeSeason: (String, Int) -> Unit = { _, _ -> cursor.forget(TV_ROW_EPISODES); model = base(episodes = seasonTwo) }
                Box(
                    Modifier.requiredSize(960.dp, 540.dp).background(Color(0xFF101010))
                        .onPreviewKeyEvent { NativeKeys.onPreviewKey(it) }.onKeyEvent { NativeKeys.onKey(it) },
                ) {
                    val layout = remember(model) { detailRows(model) }
                    TvDetailsContent(
                        model, cursor, active = true, onAction = {}, onDub = { _, _ -> }, onSeason = changeSeason, onRange = { _, _ -> }, onJump = {},
                        onEpisode = {}, onEpisodeMenu = {}, onSimilar = {}, onSimilarMenu = {},
                    )
                    TvDetailsKeyLayer(
                        layout = layout, cursor = cursor, active = true, episodeRowKey = layout.episodeRow?.line?.key,
                        onAction = {}, onDub = {}, onSeason = { changeSeason("", it) }, onRange = { _, _ -> }, onEpisode = {}, onEpisodeMenu = {},
                        onSimilar = {}, onSimilarMenu = {},
                    )
                    Box(Modifier.size(1.dp).focusRequester(catch).focusable().testTag("tv-details-catcher"))
                }
            }
        }
        compose.waitForIdle()
        compose.runOnIdle { runCatching { catcher.requestFocus() } }
        settle()

        // actions -> seasons (S1) -> episodes; Right Right puts the focus on the third episode
        press(Key.DirectionDown)
        assertEquals("fixed:seasons", cursor.row)
        press(Key.DirectionDown)
        assertEquals(TV_ROW_EPISODES, cursor.row)
        assertEquals("s1e1", cursor.item)
        press(Key.DirectionRight)
        press(Key.DirectionRight)
        assertEquals("s1e3", cursor.item)

        // Up to the seasons, then OK on S1: the page changes the season and forgets the old row of episodes
        press(Key.DirectionUp)
        assertEquals("fixed:seasons", cursor.row)
        assertEquals("s0", cursor.item)
        press(Key.Enter)
        settle()
        // Down back into the episodes: the new season starts on its first episode, not on the place of the old one
        press(Key.DirectionDown)
        assertEquals(TV_ROW_EPISODES, cursor.row)
        assertEquals("s2e1", cursor.item, "a changed season must start on its first episode (the third one of the old list is gone)")
    }
}
