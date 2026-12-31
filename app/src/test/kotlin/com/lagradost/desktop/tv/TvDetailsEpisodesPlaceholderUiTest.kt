package com.lagradost.desktop.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.tv.DetailRow
import com.lagradost.desktop.ui.tv.LocalTvArtwork
import com.lagradost.desktop.ui.tv.TV_EPISODES_PLACEHOLDER
import com.lagradost.desktop.ui.tv.TV_ROW_EPISODES
import com.lagradost.desktop.ui.tv.TV_ROW_SIMILAR
import com.lagradost.desktop.ui.tv.TvDetailAction
import com.lagradost.desktop.ui.tv.TvDetailsContent
import com.lagradost.desktop.ui.tv.TvDetailsModel
import com.lagradost.desktop.ui.tv.TvEpisodeModel
import com.lagradost.desktop.ui.tv.detailRows
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The episodes row of the TV title page while the episodes are not there yet (item 16): the title page of a series whose episodes arrive
 * late showed "More like this" right under the dub chips, with neither an episode list nor a loading or error message (the note was only
 * drawn when there was no scrolling row at all).
 *  - `detailRows` keeps an episodes row (key TV_ROW_EPISODES) in its place before cast and similar while loading, on failure and when
 *    there are none; a film has no such row.
 *  - The title page draws a placeholder row (quiet cards of the episode cards' size, tag tv-episodes-placeholder, "Loading episodes…")
 *    above "More like this"; on failure or with none the note stands there (tag tv-episodes-note).
 *  - The cursor keeps the episodes row when the episodes arrive or fail: it was on the row's single placeholder item and lands on the
 *    first episode (or next episode) of the same row, never on another row.
 */
class TvDetailsEpisodesPlaceholderUiTest {
    @get:Rule
    val compose = createComposeRule()

    private object DemoApi : MainAPI() {
        override var name = "Demo"
        override var mainUrl = "https://demo.test"
    }

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-episodes-placeholder-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
    }

    @After
    fun tearDown() {
        com.lagradost.desktop.ui.fluent.Overlays.dialogs.clear()
    }

    private fun similarCards(n: Int = 3): List<SearchResponse> = (1..n).map { i ->
        with(DemoApi) { newMovieSearchResponse("Similar $i", "https://demo.test/title/s$i", TvType.Movie) { posterUrl = "gen:poster:Similar $i" } }
    }

    private fun episode(key: String, code: String, title: String, watched: Boolean = false) =
        TvEpisodeModel(key, code, title, "gen:still:$key", progress = 0f, watched = watched, current = false)

    private fun model(
        episodes: List<TvEpisodeModel> = emptyList(),
        note: String? = null,
        placeholder: Boolean = false,
        nextKey: String? = null,
        playLabel: String = "Play",
    ) = TvDetailsModel(
        title = "The Show", logo = null, backdrop = null, facts = listOf("2024", "Series"), plot = "A story.",
        actions = listOf(TvDetailAction("play", playLabel, ">", primary = true), TvDetailAction("library", "Library", "+")),
        dubs = emptyList(), selectedDubIndex = 0, seasons = listOf("S1" to 1), selectedSeasonIndex = 0, ranges = emptyList(), selectedRangeIndex = -1,
        jumpLabel = null, nextEpisodeKey = nextKey, episodes = episodes, cast = emptyList(), similar = similarCards(),
        episodesNote = note, episodePlaceholder = placeholder,
    )

    @Test
    fun theEpisodesRowStandsInItsPlaceBeforeCastAndSimilarWhileLoadingOnFailureAndWhenThereAreNone() {
        val loading = detailRows(model(note = "Loading episodes…", placeholder = true))
        assertTrue(loading.episodeRow != null, "while episodes load there is an episodes row")
        assertEquals(TV_ROW_EPISODES, loading.scroll.first().line.key, "the episodes row is the first scrolling row, above More like this")
        assertEquals(listOf(TV_EPISODES_PLACEHOLDER), loading.episodeRow!!.line.items)
        assertEquals(listOf(TV_ROW_EPISODES, TV_ROW_SIMILAR), loading.scroll.map { it.line.key })

        // episodes arrived: the same row, now with the episodes (its key does not change)
        val loaded = detailRows(model(episodes = listOf(episode("e1", "E1", "Pilot"), episode("e2", "E2", "Second")), note = "2 shown", nextKey = "e1"))
        assertEquals(TV_ROW_EPISODES, loaded.scroll.first().line.key)
        assertEquals(listOf("e1", "e2"), loaded.episodeRow!!.line.items)
        assertEquals("e1", loaded.episodeRow!!.line.first)

        // failed: the note stands in the episodes row (not only when there is no other row)
        val failed = detailRows(model(note = "The episodes could not be loaded."))
        assertEquals(listOf(TV_ROW_EPISODES, TV_ROW_SIMILAR), failed.scroll.map { it.line.key })
        assertEquals(emptyList(), failed.episodeRow!!.episodes)
        assertTrue(failed.episodeRow!!.line.items.isNotEmpty(), "the note row has an item so the remote can stop on it")

        // none: the note from the title (no episodes found) in the same place
        val none = detailRows(model(note = "No episodes found."))
        assertEquals(listOf(TV_ROW_EPISODES, TV_ROW_SIMILAR), none.scroll.map { it.line.key })

        // a film/live title (no episodes, no note, no placeholder): no episodes row at all, only More like this
        val film = detailRows(model(playLabel = "Play"))
        assertTrue(film.episodeRow == null, "a film has no episodes row")
        assertEquals(listOf(TV_ROW_SIMILAR), film.scroll.map { it.line.key })
        assertTrue(film.scroll.none { it is DetailRow.Episodes })
    }

    private fun hasTag(tag: String): Boolean = runCatching { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    private fun hasText(text: String, substring: Boolean = false): Boolean = runCatching { compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    private fun frames(n: Int = 4) {
        repeat(n) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
    }
    private fun waitFor(what: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < until) {
            frames(1)
            if (what()) return
            Thread.sleep(15)
        }
        assertTrue(what(), "timed out")
    }

    @Test
    fun theLoadingPlaceholderAndTheFailureNoteShowAboveMoreLikeThisAndTheFocusStaysOnTheEpisodesRow() {
        val cursor = TvCursor()
        val loading = model(note = "Loading episodes…", placeholder = true)
        var current by mutableStateOf(loading)
        val made = ImageBitmap(8, 8)
        compose.setContent {
            FluentTheme {
                Box(Modifier.requiredSize(960.dp, 540.dp).background(Fluent.colors.bg)) {
                    CompositionLocalProvider(LocalTvArtwork provides { made }) {
                        TvDetailsContent(
                            current, cursor, active = true, onAction = {}, onSeason = { _, _ -> }, onRange = { _, _ -> }, onJump = {},
                            onEpisode = {}, onEpisodeMenu = {}, onSimilar = {}, onSimilarMenu = {},
                        )
                    }
                }
            }
        }
        waitFor { hasTag("tv-episodes-placeholder") && hasText("Loading episodes…") }
        // the placeholder row is above "More like this" (not below it, not missing)
        val placeholderTop = compose.onNodeWithTag("tv-episodes-placeholder").fetchSemanticsNode().boundsInRoot.top
        val similarTop = compose.onNodeWithText("More like this").fetchSemanticsNode().boundsInRoot.top
        assertTrue(placeholderTop < similarTop, "the loading placeholder stands in the episodes' place, above More like this")
        // the episodes row is the first scrolling row under the fixed actions: Down from the actions reaches the placeholder item
        assertEquals("fixed:actions", cursor.row)
        compose.runOnIdle { cursor.move(TvMove.Down) }
        assertEquals(TV_ROW_EPISODES, cursor.row, "Down from the actions reaches the episodes row (the placeholder)")
        assertEquals(TV_EPISODES_PLACEHOLDER, cursor.item)
        // and Down again goes on to More like this, Up returns to the placeholder
        compose.runOnIdle { cursor.move(TvMove.Down) }
        assertEquals(TV_ROW_SIMILAR, cursor.row, "the placeholder row is above More like this")
        compose.runOnIdle { cursor.move(TvMove.Up) }
        assertEquals(TV_ROW_EPISODES, cursor.row)
        assertEquals(TV_EPISODES_PLACEHOLDER, cursor.item)

        // the episodes arrive: the placeholder gives way to the episode cards; the cursor stays on the episodes row and lands on an episode
        val loaded = model(
            episodes = listOf(episode("e1", "E1", "Pilot", watched = true), episode("e2", "E2", "The Second"), episode("e3", "E3", "The Third")),
            note = "3 shown · 1 watched · 2 unwatched", nextKey = "e2",
        )
        compose.runOnIdle { current = loaded }
        waitFor { hasText("Pilot") && hasText("The Second") && !hasTag("tv-episodes-placeholder") }
        assertEquals(TV_ROW_EPISODES, cursor.row, "the focus stays on the episodes row when the episodes arrive")
        assertTrue(cursor.item in setOf("e1", "e2", "e3"), "the cursor lands on an episode of that row, was ${cursor.item}")
        assertFalse(hasText("Loading episodes…"), "the loading note is gone")
        assertTrue(hasText("3 shown", substring = true))
        // the loaded row is still above More like this
        assertTrue(
            compose.onNodeWithText("Pilot").fetchSemanticsNode().boundsInRoot.top < compose.onNodeWithText("More like this").fetchSemanticsNode().boundsInRoot.top,
            "the episodes are above More like this",
        )

        // the episodes fail on a reload: the note stands in the episodes row above More like this, and the cursor still does not leave the row
        compose.runOnIdle { current = model(note = "The episodes could not be loaded.") }
        waitFor { hasTag("tv-episodes-note") && hasText("The episodes could not be loaded.") }
        assertEquals(TV_ROW_EPISODES, cursor.row, "the focus stays on the episodes row when the episodes are gone")
        assertTrue(
            compose.onNodeWithTag("tv-episodes-note").fetchSemanticsNode().boundsInRoot.top < compose.onNodeWithText("More like this").fetchSemanticsNode().boundsInRoot.top,
            "the failure note stands in the episodes' place, above More like this",
        )
        assertFalse(hasText("Pilot"), "no episode cards are shown when the episodes could not be loaded")

        // and with none found: the note there too
        compose.runOnIdle { current = model(note = "No episodes found.") }
        waitFor { hasText("No episodes found.") }
        assertTrue(hasTag("tv-episodes-note"))
        assertTrue(
            compose.onNodeWithTag("tv-episodes-note").fetchSemanticsNode().boundsInRoot.top < compose.onNodeWithText("More like this").fetchSemanticsNode().boundsInRoot.top,
            "the no-episodes note stands above More like this",
        )
    }
}
