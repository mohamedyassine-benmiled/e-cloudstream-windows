package com.lagradost.desktop.tv

import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.desktop.ui.tv.DetailRow
import com.lagradost.desktop.ui.tv.TV_ROW_CAST
import com.lagradost.desktop.ui.tv.TV_ROW_EPISODES
import com.lagradost.desktop.ui.tv.TV_ROW_SIMILAR
import com.lagradost.desktop.ui.tv.TvCastModel
import com.lagradost.desktop.ui.tv.TvDetailAction
import com.lagradost.desktop.ui.tv.TvDetailsModel
import com.lagradost.desktop.ui.tv.TvDubModel
import com.lagradost.desktop.ui.tv.TvEpisodeModel
import com.lagradost.desktop.ui.tv.detailRows
import com.lagradost.desktop.ui.tv.tvDetailsModelKeys
import com.lagradost.desktop.ui.tv.tvEpisodeModels
import com.lagradost.desktop.ui.tv.tvOpenEpisodeIds
import com.lagradost.desktop.ui.tv.tvSeasonLabel
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The rows of TV's title page: their keys follow what a row shows (a late loading episode row never takes the key of cast/similar),
 * repeated titles and episodes get unique list keys (LazyRow/LazyColumn crash on duplicates), the dub/sub chips exist only when there is a
 * choice, the spoiler rule is the desktop one, and a season caption is short.
 */
class TvDetailsModelTest {
    private object DemoApi : MainAPI() {
        override var name = "Demo"
        override var mainUrl = "https://demo.test"
    }

    private fun card(name: String): SearchResponse = with(DemoApi) { newMovieSearchResponse(name, "https://demo.test/title/$name", TvType.Movie) }

    private fun model(
        episodes: List<TvEpisodeModel> = emptyList(),
        cast: List<TvCastModel> = emptyList(),
        similar: List<SearchResponse> = emptyList(),
        dubs: List<TvDubModel> = emptyList(),
        selectedDub: Int = 0,
        actions: List<TvDetailAction> = listOf(TvDetailAction("play", "Play", "▶", primary = true), TvDetailAction("library", "Library", "＋")),
    ) = TvDetailsModel(
        title = "Title", logo = null, backdrop = null, facts = emptyList(), plot = null, actions = actions,
        dubs = dubs, selectedDubIndex = selectedDub,
        seasons = listOf("S1" to 1, "S2" to 2), selectedSeasonIndex = 0,
        ranges = emptyList(), selectedRangeIndex = -1, jumpLabel = null, nextEpisodeKey = null,
        episodes = episodes, cast = cast, similar = similar,
    )

    private fun ep(id: Int, episode: Int, name: String, position: Long = 0, duration: Long = 100_000, watched: Boolean = false, header: String = "Show") = ResultEpisode(
        headerName = header, name = name, poster = "https://img.test/$id.jpg", episode = episode, seasonIndex = 0, season = 1,
        data = "data$id", apiName = "Demo", id = id, index = episode, position = position, duration = duration, score = null,
        description = null, isFiller = null, tvType = TvType.TvSeries, parentId = 1,
        videoWatchState = if (watched) VideoWatchState.Watched else VideoWatchState.None,
    )

    private fun episode(key: String, title: String = key) = TvEpisodeModel(key, "E1", title, null, 0f, false, false)

    @Test
    fun everyRowAndItemHasAKeyOfItsOwnEvenWithRepeats() {
        val dup = card("Same")
        val rows = detailRows(
            model(
                actions = listOf(TvDetailAction("play", "Play", "▶"), TvDetailAction("play", "Play again", "▶")),
                episodes = listOf(episode("same"), episode("same"), episode("other")),
                cast = listOf(TvCastModel("cast:0", "A", null, null), TvCastModel("cast:1", "B", null, null)),
                similar = listOf(dup, dup, card("Other"), dup),
            )
        )
        for (row in rows.all) {
            val ids = row.line.items
            assertEquals(ids.size, ids.distinct().size, "row ${row.line.key} has repeated item keys: $ids")
        }
        val epRow = rows.episodeRow
        assertNotNull(epRow)
        assertEquals(listOf("same", "same#1", "other"), epRow.line.items, "repeated episode keys are numbered; lookups go by position")
        assertEquals(epRow.episodes[1], epRow.episodes[epRow.line.items.indexOf("same#1")])
        val similar = rows.scroll.first { it is DetailRow.Similar } as DetailRow.Similar
        assertEquals(4, similar.cards.size)
        assertEquals(listOf("m0", "m1", "m2", "m3"), similar.line.items)
    }

    @Test
    fun rowsAreNamedByWhatTheyShowNotByWhereTheyAre() {
        // the title opens while the episodes are still loading: cast and similar are all there is
        val late = detailRows(model(cast = listOf(TvCastModel("cast:0", "A", null, null)), similar = listOf(card("One"))))
        assertEquals(listOf(TV_ROW_CAST, TV_ROW_SIMILAR), late.scroll.map { it.line.key }, "cast and similar have their own keys, whatever their place")
        assertNull(late.episodeRow)
        // the episodes arrive: the episode row takes its own key and never the cast's or similar's (which used to be scroll:0 and scroll:1)
        val loaded = detailRows(model(episodes = listOf(episode("e1"), episode("e2")), cast = listOf(TvCastModel("cast:0", "A", null, null)), similar = listOf(card("One"))))
        assertEquals(listOf(TV_ROW_EPISODES, TV_ROW_CAST, TV_ROW_SIMILAR), loaded.scroll.map { it.line.key })
        assertEquals(TV_ROW_EPISODES, loaded.episodeRow?.line?.key)
        // the fixed rows above them are always in the same order and named the same
        assertEquals(listOf("fixed:actions", "fixed:seasons"), loaded.fixed.map { it.line.key })
    }

    @Test
    fun dubsGetTheirOwnRowWithTheChosenOneLitWhenThereIsAChoice() {
        val both = listOf(TvDubModel("d0", "Subbed", DubStatus.Subbed), TvDubModel("d1", "Dubbed", DubStatus.Dubbed))
        val none = detailRows(model())
        assertTrue(none.fixed.none { it is DetailRow.Dubs }, "one edition: no dub chips")
        assertTrue(detailRows(model(dubs = both.take(1))).fixed.none { it is DetailRow.Dubs }, "a single dub is no choice")
        val rows = detailRows(model(dubs = both, selectedDub = 1))
        assertEquals(listOf("fixed:actions", "fixed:dubs", "fixed:seasons"), rows.fixed.map { it.line.key })
        val dubs = rows.fixed.first { it is DetailRow.Dubs } as DetailRow.Dubs
        assertEquals(listOf("d0", "d1"), dubs.line.items)
        assertEquals(1, dubs.selected)
        assertEquals(listOf("Dubbed", "Subbed"), dubs.dubs.map { it.label }.sorted(), "labels are shown as given")
        val subbed = detailRows(model(dubs = both, selectedDub = 0)).fixed.first { it is DetailRow.Dubs } as DetailRow.Dubs
        assertEquals("d0", subbed.line.first, "the chips start on the edition that is chosen")
    }

    @Test
    fun spoilersAreHiddenByTheRuleOfTheDesktopTitlePage() {
        val eps = listOf(
            ep(1, 1, "Pilot"),
            ep(2, 2, "The Second", watched = true),
            ep(3, 3, "The Third", position = 30_000),
            ep(4, 4, "The Fourth"),
        )
        assertNull(tvOpenEpisodeIds(eps, hideSpoilers = false), "spoilers shown: nothing is covered")
        assertEquals(setOf(1, 2, 3), tvOpenEpisodeIds(eps, hideSpoilers = true), "every episode up to the furthest reached (3), and the watched/started ones")
        // the account's cloud progress knows that episode 2 was not really watched: the lambda decides for the episodes it knows
        assertEquals(setOf(1, 3), tvOpenEpisodeIds(eps, hideSpoilers = true) { if (it.id == 2) false else null })

        val models = tvEpisodeModels(eps, resumeKey = "3", resumePosition = 30_000, openIds = setOf(1, 2, 3), revealed = emptySet(), hideSpoilerTitles = false)
        assertEquals(listOf(false, false, false, true), models.map { it.spoiler })
        assertEquals(listOf(false, false, false, true), models.map { it.covered })
        assertEquals("The Fourth", models[3].title, "without hideSpoilerTitles the name is shown")
        assertTrue(models[2].current, "the episode to resume is the current one")
        assertTrue(models[1].watched)
        assertFalse(models[3].current)

        // hideSpoilerTitles: a covered episode shows only its number; the others keep their names
        val numbered = tvEpisodeModels(eps, "3", 30_000, setOf(1, 2, 3), emptySet(), hideSpoilerTitles = true)
        assertEquals("Episode 4", numbered[3].title)
        assertEquals("The Third", numbered[2].title)
        // revealed by the viewer: covered and numbered are off again
        val shown = tvEpisodeModels(eps, "3", 30_000, setOf(1, 2, 3), setOf(4), hideSpoilerTitles = true)
        assertFalse(shown[3].covered)
        assertEquals("The Fourth", shown[3].title)
        assertTrue(shown[3].spoiler && shown[3].revealed, "the episode is still ahead, it is just revealed by the viewer")
    }

    @Test
    fun theTitlePageModelIsRebuiltWhenCloudProgressChangesWhichEpisodesAreOpen() {
        // the open episodes come from the account's cloud progress when it is known; that progress can arrive after the episodes did (the same
        // episode list). The open set is a key of the model on its own: without it the episode the cloud says was reached stayed covered.
        val eps = listOf(ep(1, 1, "Pilot", watched = true), ep(2, 2, "The Second"), ep(3, 3, "The Third"))
        val local = tvOpenEpisodeIds(eps, hideSpoilers = true)
        assertEquals(setOf(1), local, "local progress: only the pilot was reached")
        val cloud = tvOpenEpisodeIds(eps, hideSpoilers = true) { ep -> if (ep.id == 2) true else null }
        assertEquals(setOf(1, 2), cloud, "the cloud knows episode 2 was reached")
        val a = tvDetailsModelKeys(null, eps, null, null, null, null, null, null, null, null, null, "Title", null, null, true, false, emptySet(), local)
        val b = tvDetailsModelKeys(null, eps, null, null, null, null, null, null, null, null, null, "Title", null, null, true, false, emptySet(), cloud)
        assertFalse(a.contentEquals(b), "the keys differ when only the open episodes changed (the cloud progress arrived later)")
        val c = tvDetailsModelKeys(null, eps, null, null, null, null, null, null, null, null, null, "Title", null, null, true, false, emptySet(), cloud)
        assertTrue(b.contentEquals(c), "the same open episodes give the same keys")
        // and the episode models built from them really differ for the same list of episodes
        val before = tvEpisodeModels(eps, null, 0L, local, emptySet(), hideSpoilerTitles = false)
        val after = tvEpisodeModels(eps, null, 0L, cloud, emptySet(), hideSpoilerTitles = false)
        assertTrue(before[1].covered, "episode 2 is covered with local progress only")
        assertFalse(after[1].covered, "episode 2 is open once the cloud says it was reached")
    }

    @Test
    fun theTitlePageModelIsRebuiltWhenAnEmptyEpisodeListChangesFromLoadingToFailure() {
        val loading = Resource.Loading()
        val failure = Resource.Failure(false, "episode request failed")
        val empty = Resource.Success(emptyList<ResultEpisode>())
        val key = { state: Resource<List<ResultEpisode>> ->
            tvDetailsModelKeys(
                null, emptyList(), null, null, null, null, null, null, null, null, null, "Title", null, null,
                false, false, emptySet(), null, state, null,
            )
        }
        assertFalse(key(loading).contentEquals(key(failure)), "an empty loading list must not keep the loading model after failure")
        assertFalse(key(failure).contentEquals(key(empty)), "an empty loaded list must replace the failure model")
        assertTrue(key(failure).contentEquals(key(Resource.Failure(false, "episode request failed"))))
    }

    @Test
    fun seasonPacksAreNeverCoveredAndSeasonCaptionsAreShort() {
        val pack = ep(9, 1, "Show.S01.Complete.Pack.1080p", header = "Season 1")
        val models = tvEpisodeModels(listOf(pack, ep(10, 2, "Later")), null, 0L, emptySet(), emptySet(), hideSpoilerTitles = true)
        assertFalse(models[0].spoiler && models[0].covered, "a whole-season archive is no episode to spoil")
        assertTrue(models[1].covered)
        assertEquals("Episode 2", models[1].title)

        // "Season 2" becomes "S2" (this regex used to be over-escaped and matched nothing)
        assertEquals("S2", tvSeasonLabel("Season 2", 2))
        assertEquals("S12", tvSeasonLabel("Season 12", 12))
        assertEquals("Specials", tvSeasonLabel("Specials", 0))
        assertEquals("S3", tvSeasonLabel(null, 3))
    }
}
