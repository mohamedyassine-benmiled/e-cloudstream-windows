package com.lagradost.desktop.tv

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.desktop.tmdb.TmdbInfo
import com.lagradost.desktop.ui.tv.TvBackdropSpec
import com.lagradost.desktop.ui.tv.TvCardWideArt
import com.lagradost.desktop.ui.tv.TvHomeBackdropBand
import com.lagradost.desktop.ui.tv.tvHomeFeaturedBackdrop
import com.lagradost.desktop.ui.tv.tvHomeHeroBackdrop
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Home header's backdrop choice (item 15): the focused card's header is always the Home band from the top of the screen (behind the top
 * bar, the header and down behind the first row's heading), with the title's wide backdrop when one is known (TMDB info or already looked up
 * for the title), a Continue watching card's own picture (its episode still, a wide picture) cropped from the top, only a portrait poster
 * as its soft copy (the whole poster is shown at the right of the header instead of blowing it up into the strip), or the plain gradient.
 * Nothing about the card art makes a network request here; the wide backdrop lookup is remembered per title in TvCardWideArt.
 */
class TvHomeBackdropTest {
    private object DemoApi : MainAPI() {
        override var name = "Demo"
        override var mainUrl = "https://demo.test"
    }

    private fun card(name: String, poster: String?): SearchResponse = with(DemoApi) {
        newMovieSearchResponse(name, "https://demo.test/title/$name", TvType.TvSeries) { posterUrl = poster }
    }

    private fun still(name: String, poster: String?): DataStoreHelper.ResumeWatchingResult = DataStoreHelper.ResumeWatchingResult(
        name = name, url = "https://demo.test/title/$name", apiName = "Demo", type = TvType.TvSeries, posterUrl = poster,
        watchPos = null, id = 1, parentId = 1, episode = 2, season = 1, isFromDownload = false,
    )

    private fun info(backdrop: String?) = TmdbInfo(
        id = 1, isMovie = false, title = "Title", tagline = null, overview = null, rating = null, votes = 0, runtime = null, status = null,
        date = null, certification = null, genres = emptyList(), studios = emptyList(), logo = null, backdrop = backdrop, poster = null,
        backdrops = emptyList(), cast = emptyList(), directors = emptyList(), writers = emptyList(), trailerKey = null, reviews = emptyList(),
        providers = emptyList(), similar = emptyList(), collection = null, imdbId = null, seasons = null, episodes = null, networks = emptyList(),
    )

    @After
    fun tearDown() {
        TvCardWideArt.clearForTest()
    }

    @Test
    fun aPortraitPosterOnlyCardIsNotBlownUpIntoAStripButShownAsASoftCopyWithTheWholePosterAtTheRight() {
        val c = card("Portrait Only", "gen:poster:Portrait Only")
        val spec = tvHomeHeroBackdrop(c, null)
        assertEquals(TvHomeBackdropBand, spec.bandHeight, "the Home header is a band from the top of the screen in every state")
        assertEquals("gen:poster:Portrait Only", spec.poster, "only a portrait poster: its soft copy, never a wide strip of the poster")
        assertNull(spec.wide)
        // the featured slide with only a portrait poster is the same: soft copy in the band, whole poster at the right by the slide itself
        val slide = kotlinx.coroutines.runBlocking {
            with(DemoApi) {
                newMovieLoadResponse("Slide", "https://demo.test/title/slide", TvType.TvSeries, "https://demo.test/title/slide") {
                    posterUrl = "gen:poster:Slide"
                    backgroundPosterUrl = null
                }
            }
        }
        val featured = tvHomeFeaturedBackdrop(slide)
        assertEquals("gen:poster:Slide", featured.poster)
        assertEquals(TvHomeBackdropBand, featured.bandHeight)
        assertNull(featured.wide)
        // and the whole-poster-at-the-right rule applies to the hero: a poster-only focused card (not a Continue watching still) shows it
        assertTrue(tvHomeHeroBackdrop(c, null).hasArt)
    }

    @Test
    fun aWideBackdropThatIsKnownWinsAndIsSharedWithContinueWatchingCardsOfTheSameTitle() {
        val c = card("Known Wide", "gen:poster:Known Wide")
        val withInfo = tvHomeHeroBackdrop(c, info("gen:backdrop:Known Wide"))
        assertEquals("gen:backdrop:Known Wide", withInfo.wide)
        assertNull(withInfo.poster)
        assertEquals(TvHomeBackdropBand, withInfo.bandHeight)
        assertEquals(0.22f, withInfo.bias, "the wide header picture is cropped about a fifth from the top, not the centre")
        // the header lookup remembered the backdrop for the title: the Continue watching card (another SearchResponse with the same title
        // name) finds it without any request of its own
        assertNull(TvCardWideArt.get(c))
        assertEquals(null, TvCardWideArt.get(still("Known Wide", "gen:still:ep2")))
        TvCardWideArt.put(c, "gen:backdrop:Known Wide")
        assertEquals("gen:backdrop:Known Wide", TvCardWideArt.get(still("Known Wide", "gen:still:ep2")))
        assertEquals("gen:backdrop:Known Wide", TvCardWideArt.get(card("  known wide ", null)), "the cache is keyed by the title name, trimmed and ignoring case")
        // a card of the same title in a row (the hero) uses the remembered wide backdrop too
        assertEquals("gen:backdrop:Known Wide", tvHomeHeroBackdrop(still("Known Wide", "gen:still:ep2"), null).wide)
    }

    @Test
    fun aContinueWatchingCardWithNoKnownWideBackdropUsesItsOwnWideStillCroppedFromTheTop() {
        // the card's picture is the episode still (a wide picture): it fills the band as a wide picture cropped from the top, it is not
        // treated as a portrait poster (no soft copy + no whole poster at the right)
        val s = still("Still Only", "gen:still:Still Only")
        val spec = tvHomeHeroBackdrop(s, null)
        assertEquals("gen:still:Still Only", spec.wide)
        assertNull(spec.poster)
        assertEquals(TvHomeBackdropBand, spec.bandHeight)
        assertEquals(0.22f, spec.bias)
        // a card with no artwork at all still gets the band (the plain header gradient), so the bar keeps its style on every Home state
        val plain = tvHomeHeroBackdrop(card("No Art", null), null)
        assertEquals(TvHomeBackdropBand, plain.bandHeight)
        assertTrue(plain.plain)
        assertNull(plain.wide)
        assertNull(plain.poster)
        val plainStill = tvHomeHeroBackdrop(still("No Art Still", null), null)
        assertTrue(plainStill.plain && plainStill.wide == null && plainStill.poster == null)
        val noCard = tvHomeHeroBackdrop(null, null)
        assertTrue(noCard.plain && noCard.bandHeight == TvHomeBackdropBand)
    }

    private fun backdropSpecOf(spec: TvBackdropSpec): TvBackdropSpec = spec
}
