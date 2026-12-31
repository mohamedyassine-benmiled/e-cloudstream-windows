package com.lagradost.desktop.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.tv.LocalTvArtwork
import com.lagradost.desktop.ui.tv.TvDetailAction
import com.lagradost.desktop.ui.tv.TvDetailsContent
import com.lagradost.desktop.ui.tv.TvDetailsModel
import com.lagradost.desktop.ui.tv.TvEpisodeModel
import com.lagradost.desktop.ui.tv.detailRows
import com.lagradost.desktop.ui.tv.sameHostHeaders
import com.lagradost.desktop.ui.tv.tvEpisodeModels
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The pictures of the TV title page: episode stills get the show's headers only on the show's host (the desktop rule), an episode without a
 * still shows the show's artwork softly behind a big episode number, covered spoilers look like the desktop's covered card, and only the
 * visible episode cards ask for a picture.
 */
class TvDetailsImagesTest {
    @get:Rule
    val compose = createComposeRule()

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-details-images-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
    }

    @After
    fun tearDown() {
        com.lagradost.desktop.ui.fluent.Overlays.dialogs.clear()
    }

    private fun ep(n: Int, still: String?): ResultEpisode = ResultEpisode(
        headerName = "Show", name = "Episode $n", poster = still, episode = n, seasonIndex = 0, season = 1,
        data = "data$n", apiName = "Demo", id = n, index = n, position = 0, duration = 100_000, score = null,
        description = null, isFiller = null, tvType = com.lagradost.cloudstream3.TvType.TvSeries, parentId = 1,
        videoWatchState = com.lagradost.cloudstream3.ui.result.VideoWatchState.None,
    )

    @Test
    fun stillHeadersFollowTheSameHostRuleAndEpisodesCarryFallbackAndNumber() {
        val headers = mapOf("Referer" to "https://site.test/", "User-Agent" to "test")
        val fallback = "https://cdn.site.test/poster.jpg"
        // same host as the show's artwork: the show's headers; another host (a CDN, TMDB): none
        assertEquals(headers, sameHostHeaders("https://cdn.site.test/stills/1.jpg", fallback, headers))
        assertNull(sameHostHeaders("https://image.tmdb.org/t/p/w500/still.jpg", fallback, headers))
        assertNull(sameHostHeaders("https://cdn.site.test/stills/1.jpg", fallback, null))
        assertNull(sameHostHeaders(null, fallback, headers))
        assertNull(sameHostHeaders("not a url", fallback, headers))

        val eps = listOf(ep(1, "https://cdn.site.test/stills/1.jpg"), ep(2, "https://image.tmdb.org/t/p/w500/2.jpg"), ep(3, null))
        val models = tvEpisodeModels(eps, resumeKey = null, resumePosition = 0, openIds = null, revealed = emptySet(), hideSpoilerTitles = false, fallback = fallback, fallbackHeaders = headers)
        assertEquals(headers, models[0].stillHeaders, "a still on the show's host gets the show's headers")
        assertNull(models[1].stillHeaders, "a still on another host does not get the show's headers")
        assertNull(models[2].stillHeaders)
        for (m in models) {
            assertEquals(fallback, m.fallback, "every episode knows the show's artwork as its fallback")
            assertEquals(headers, m.fallbackHeaders)
        }
        assertEquals(listOf(1, 2, 3), models.map { it.number }, "each episode carries its number for the no-still card")
    }

    private fun hasTag(tag: String): Boolean = runCatching { compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    private fun hasText(text: String, substring: Boolean = false): Boolean = runCatching { compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)

    @Test
    fun aStilllessEpisodeShowsTheShowArtworkBehindTheBigNumberAndOnlyVisibleCardsLoadPictures() {
        val requested = ArrayList<String>()
        val made = ImageBitmap(8, 8)
        val episodes = (1..40).map { n ->
            TvEpisodeModel(
                key = "e$n", code = "E$n", title = "Episode $n",
                still = when {
                    n == 2 -> null
                    else -> "gen:still:$n"
                },
                progress = 0f, watched = false, current = false,
                spoiler = n == 4, revealed = false,
                fallback = "gen:poster:Show", fallbackHeaders = mapOf("Referer" to "https://site.test/"), number = n,
                stillHeaders = if (n != 2) mapOf("Referer" to "https://site.test/") else null,
            )
        }
        val model = TvDetailsModel(
            title = "The Show", logo = null, backdrop = null, facts = listOf("2024"), plot = "A plot.",
            actions = listOf(TvDetailAction("play", "Play", "x", primary = true)),
            seasons = emptyList(), selectedSeasonIndex = 0, ranges = emptyList(), selectedRangeIndex = -1, jumpLabel = null, nextEpisodeKey = null,
            episodes = episodes, cast = emptyList(), similar = emptyList(),
            poster = "gen:poster:Show", posterHeaders = mapOf("Referer" to "https://site.test/"), artSource = "gen:poster:Show",
        )
        val cursor = TvCursor()
        val rows = detailRows(model)
        cursor.sync(rows.all.map { it.line })
        // the cursor on the episodes row at the first episode: the row shows the first few cards including E2 (no still) and E4 (covered)
        cursor.focus("scroll:episodes", "e1")
        compose.setContent {
            FluentTheme {
                CompositionLocalProvider(LocalTvArtwork provides { url ->
                    if (url != null && url.startsWith("gen:")) requested += url
                    if (url != null && url.startsWith("gen:")) made else null
                }) {
                    Box(Modifier.fillMaxSize().background(Fluent.colors.bg)) {
                        TvDetailsContent(model, cursor, active = true, onAction = {}, onSeason = { _, _ -> }, onRange = { _, _ -> }, onJump = {}, onEpisode = {}, onEpisodeMenu = {}, onSimilar = {}, onSimilarMenu = {})
                    }
                }
            }
        }
        compose.waitForIdle()
        repeat(3) { compose.mainClock.advanceTimeByFrame(); compose.waitForIdle() }

        // E2 has no still: the big episode number is shown (with the show's artwork softly behind it)
        assertTrue(hasTag("tv-episode-number-e2"), "an episode without a still shows the large episode number")
        assertTrue(hasText("2"), "the large episode number is the episode's own number")
        // E4 is ahead while spoilers are hidden: the desktop covered look with the Spoiler — show chip
        assertTrue(hasText("Spoiler — show"), "a covered episode shows the desktop's covered look and chip")
        // only the visible cards asked for their picture (40 episodes in the row, a handful composed)
        val stills = requested.filter { it.startsWith("gen:still:") }.distinct()
        assertTrue(stills.isNotEmpty(), "visible episode stills are loaded")
        assertTrue(stills.size < 15, "only the visible episode cards load pictures, not all 40 (requested ${stills.size}: $stills)")
        assertTrue(stills.contains("gen:still:1"), "the still of the first visible episode is requested")
    }
}
