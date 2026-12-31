package com.lagradost.desktop.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.iptv.IptvPlaylist
import com.lagradost.desktop.iptv.IptvPlaylists
import com.lagradost.desktop.iptv.XtreamAccount
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.tmdb.TmdbInfo
import com.lagradost.desktop.tv.TvEpisodes
import com.lagradost.desktop.ui.fluent.DialogLayer
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.screens.settings.showEditLogin
import com.lagradost.desktop.ui.tv.LocalTvArtwork
import com.lagradost.desktop.ui.tv.LocalTvPageActive
import com.lagradost.desktop.ui.tv.TV_ROW_CAST
import com.lagradost.desktop.ui.tv.TV_ROW_EPISODES
import com.lagradost.desktop.ui.tv.TV_ROW_SIMILAR
import com.lagradost.desktop.ui.tv.TvBackdropLayer
import com.lagradost.desktop.ui.tv.TvBackdropSpec
import com.lagradost.desktop.ui.tv.TvCardWideArt
import com.lagradost.desktop.ui.tv.TvCastModel
import com.lagradost.desktop.ui.tv.TvDetailAction
import com.lagradost.desktop.ui.tv.TvHomeBackdropBand
import com.lagradost.desktop.ui.tv.tvDetailsBackdrop
import com.lagradost.desktop.ui.tv.tvHomeFeaturedBackdrop
import com.lagradost.desktop.ui.tv.tvHomeHeroBackdrop
import com.lagradost.desktop.ui.tv.TvDetailsContent
import com.lagradost.desktop.ui.tv.TvDetailsModel
import com.lagradost.desktop.ui.tv.TvDubModel
import com.lagradost.desktop.ui.tv.TvEpisodeModel
import com.lagradost.desktop.ui.tv.TvHomeEntry
import com.lagradost.desktop.ui.tv.TvHomeFeatured
import com.lagradost.desktop.ui.tv.TvHomeHero
import com.lagradost.desktop.ui.tv.TvHomeRows
import com.lagradost.desktop.ui.tv.TvIptvSettings
import com.lagradost.desktop.ui.tv.TvNav
import com.lagradost.desktop.ui.tv.TvNavBar
import com.lagradost.desktop.ui.tv.TvNavHeight
import com.lagradost.desktop.ui.tv.TvOverlayHost
import com.lagradost.desktop.ui.tv.TvOverlays
import com.lagradost.desktop.ui.tv.TvSearchContent
import com.lagradost.desktop.ui.tv.TvSettingItem
import com.lagradost.desktop.ui.tv.TvSettingsContent
import com.lagradost.desktop.ui.tv.gridLines
import com.lagradost.desktop.ui.tv.tvCardKey
import com.lagradost.desktop.ui.tv.tvHomeLines
import com.lagradost.desktop.ui.tv.TV_HOME_FEATURED
import com.lagradost.desktop.ui.tv.verticalLines
import com.lagradost.desktop.ui.screens.player.TvPlayerPreview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.swing.Swing
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Draws the TV pages off screen at 1366 x 768 and 1920 x 1080 with made-up titles and made-up artwork (no network, no window), into
 * app/build/tv-ui. The pictures are there to look at the layout, the focus and the contrast of TV mode. Every picture is drawn after a
 * series of frames, so focus changes, effects (the hosted IPTV panel asks for the address box) and short animations have settled.
 * Names carry a -v3 suffix: the earlier renders are not overwritten.
 */
class TvUiRenderTest {
    private val outDir = File("build/tv-ui")

    private object DemoApi : MainAPI() {
        override var name = "Demo"
        override var mainUrl = "https://demo.test"
    }

    private fun ensureRuntime() {
        if (!AndroidRuntime.isInitialized) {
            val dir = java.nio.file.Files.createTempDirectory("cs3d-tv-ui-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
    }

    /** Made-up artwork: a gradient with soft circles, by the name in the address ("gen:backdrop:name", "gen:poster:name", "gen:still:name") */
    private fun art(url: String?): ImageBitmap? {
        if (url == null || (!url.startsWith("gen:") && url != "player:frame")) return null
        val kind = url.split(":").getOrNull(1)
        val name = url.substringAfterLast(":")
        val (w, h) = when (kind) {
            "backdrop" -> 640 to 360
            "still" -> 480 to 270
            "frame" -> 640 to 360
            "person" -> 128 to 128
            else -> 240 to 360
        }
        val seed = name.hashCode()
        val hue = (((seed % 360) + 360) % 360).toFloat()
        val surface = Surface.makeRasterN32Premul(w, h)
        val canvas = surface.canvas
        val a = Color.hsl(hue, 0.55f, 0.40f).toArgb()
        val b = Color.hsl((hue + 45f) % 360f, 0.60f, 0.14f).toArgb()
        canvas.drawRect(Rect.makeWH(w.toFloat(), h.toFloat()), Paint().apply { color = a })
        // the gradient by hand: bands that grow darker towards the bottom
        for (i in 0 until 24) {
            val t = (i + 1) / 24f
            val band = Color(
                red = Color(b).red * t + Color(a).red * (1 - t), green = Color(b).green * t + Color(a).green * (1 - t), blue = Color(b).blue * t + Color(a).blue * (1 - t), alpha = 0.5f,
            )
            canvas.drawRect(Rect.makeXYWH(0f, h * i / 24f, w.toFloat(), h / 24f + 1f), Paint().apply { color = band.toArgb() })
        }
        val dot = Paint().apply { isAntiAlias = true }
        for (i in 0 until 5) {
            dot.color = Color.hsl((hue + 30f * i) % 360f, 0.70f, 0.62f).copy(alpha = 0.16f).toArgb()
            val r = w * (0.10f + 0.07f * ((seed ushr (i * 3)) and 3))
            canvas.drawCircle(w * (0.15f + 0.19f * i), h * (0.25f + 0.11f * ((i + (seed and 7)) and 7)), r, dot)
        }
        val stripe = Paint().apply { color = Color.White.copy(alpha = 0.08f).toArgb() }
        canvas.drawRect(Rect.makeXYWH(0f, h * 0.72f, w.toFloat(), h * 0.04f), stripe)
        val snapshot = surface.makeImageSnapshot()
        return org.jetbrains.skia.Bitmap.makeFromImage(snapshot).asComposeImageBitmap()
    }

    /** Runs [block] on the UI thread and hands its result or its failure back to the test */
    private fun <T> onUiThread(block: () -> T): T {
        var result: Result<T>? = null
        java.awt.EventQueue.invokeAndWait { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    /**
     * Draws [frames] frames of 20 ms and returns the last one as a PNG. Composition, effects and drawing all stay on the UI thread, as in
     * the app: by default a scene goes on with its effects on whichever thread woke them, and Compose refuses that during a drawing.
     */
    @OptIn(InternalComposeUiApi::class)
    private fun drawPng(width: Int, height: Int, frames: Int, content: @Composable () -> Unit): ByteArray {
        val scene = onUiThread { ImageComposeScene(width = width, height = height, coroutineContext = Dispatchers.Swing, content = content) }
        try {
            // one turn of the UI thread per frame, so effects and posted work run between two frames
            for (frame in 0 until frames) onUiThread { scene.render(frame * 20_000_000L) }
            return onUiThread { scene.render(frames * 20_000_000L).encodeToData(EncodedImageFormat.PNG)?.bytes } ?: error("PNG could not be encoded")
        } finally {
            onUiThread { scene.close() }
        }
    }

    private fun render(name: String, width: Int, height: Int, content: @Composable () -> Unit) {
        val density = TvMetrics.density(width, height)
        // 600 ms: focus requests (the hosted IPTV panel asks for its address box after two frames), LaunchedEffects and the 110 ms focus
        // animations all settle before the picture is taken
        val png = drawPng(width, height, frames = 30) {
            CompositionLocalProvider(LocalDensity provides Density(density, 1f), LocalTvArtwork provides { url -> art(url) }) {
                FluentTheme {
                    Box(Modifier.fillMaxSize().background(Fluent.colors.bg)) { content() }
                }
            }
        }
        outDir.mkdirs()
        File(outDir, "${name}_${width}x${height}.png").writeBytes(png)
    }

    private fun both(name: String, content: @Composable () -> Unit) {
        for ((w, h) in listOf(1366 to 768, 1920 to 1080)) render(name, w, h, content)
        for ((w, h) in listOf(1366 to 768, 1920 to 1080)) {
            val f = File(outDir, "${name}_${w}x${h}.png")
            assertTrue(f.isFile && f.length() > 8_000, "expected a picture in ${f.absolutePath}")
            val img = ImageIO.read(f)
            assertEquals(w, img.width)
            assertEquals(h, img.height)
        }
    }

    private val threeSizes = listOf(1366 to 768, 1920 to 1080, 2560 to 1440)

    /** The new pictures of the backdrop work are drawn at all three sizes the user tests on, with the top bar in the picture */
    private fun atThreeSizes(name: String, content: @Composable () -> Unit) {
        for ((w, h) in threeSizes) render(name, w, h, content)
        for ((w, h) in threeSizes) {
            val f = File(outDir, "${name}_${w}x${h}.png")
            assertTrue(f.isFile && f.length() > 8_000, "expected a picture in ${f.absolutePath}")
            val img = ImageIO.read(f)
            assertEquals(w, img.width)
            assertEquals(h, img.height)
        }
    }

    /**
     * The TV window as TvShell lays it out: the page's backdrop behind the whole window (from the very top, the top bar included, with the
     * bar's dark fade over it), the top bar with no solid colour over a backdrop, and the page below the bar.
     */
    @Composable
    private fun TvFrame(backdrop: TvBackdropSpec?, page: @Composable () -> Unit) {
        Box(Modifier.fillMaxSize()) {
            TvBackdropLayer(backdrop)
            Column(Modifier.fillMaxSize()) {
                TvNavBar(previewSource = "DemoFlix", previewProfile = "Alex", overBackdrop = backdrop != null)
                Box(Modifier.weight(1f).fillMaxWidth()) { page() }
            }
        }
    }

    private fun movie(name: String, i: Int, type: TvType = TvType.Movie) = DemoApi.newMovieSearchResponse(name, "https://demo.test/title/$i", type) { posterUrl = "gen:poster:$name" }
    private fun live(name: String) = DemoApi.newLiveSearchResponse(name, "https://demo.test/live/$name", TvType.Live, false) { posterUrl = "gen:poster:$name" }

    private val continueTitles = listOf("Harbor Lights", "The Quiet Orbit", "Paper Lanterns", "North of Winter")
    private val trending = listOf("The Lantern Keepers", "Salt and Thunder", "Glasshouse", "The Long Meridian", "Copper Sky", "Field Notes", "A Small Eternity")
    private val fresh = listOf("Midnight Compass", "The Cartographer", "Tides of Marrow", "Silver Line", "Echo Garden")
    private val saved = listOf("The Lantern Keepers", "Harbor Lights", "Glasshouse", "North of Winter", "Salt and Thunder", "Copper Sky")

    private fun homeEntries(): List<TvHomeEntry> = listOf(
        TvHomeEntry.Row("mylist", "My list", saved.mapIndexed { i, n -> movie(n, 400 + i) }, landscape = false, seeAll = {}),
        TvHomeEntry.Row("continue", "Continue watching", continueTitles.mapIndexed { i, n -> movie(n, 100 + i, if (i % 2 == 0) TvType.TvSeries else TvType.Movie) }, landscape = true, seeAll = {}),
        TvHomeEntry.Row("row:Trending now", "Trending now", trending.mapIndexed { i, n -> movie(n, i) }, landscape = false, seeAll = {}),
        TvHomeEntry.Row("row:New releases", "New releases", fresh.mapIndexed { i, n -> movie(n, 50 + i) }, landscape = false, seeAll = {}),
        TvHomeEntry.Row("row:Because you watched", "Because you watched Harbor Lights", trending.reversed().mapIndexed { i, n -> movie(n, 70 + i) }, landscape = false, seeAll = {}),
    )

    private val lanternInfo = TmdbInfo(
        id = 7, isMovie = false, title = "The Lantern Keepers", tagline = null,
        overview = "On a harbour of glass and fog, a family of lighthouse tenders keeps a thousand promises lit, one episode at a time.",
        rating = 8.4, votes = 1200, runtime = 52, status = null, date = "2024-03-14", certification = "TV-14",
        genres = listOf("Drama"), studios = emptyList(), logo = null, backdrop = "gen:backdrop:The Lantern Keepers",
        poster = "gen:poster:The Lantern Keepers", backdrops = emptyList(), cast = emptyList(), directors = emptyList(), writers = emptyList(),
        trailerKey = null, reviews = emptyList(), providers = emptyList(), similar = emptyList(), collection = null, imdbId = null, seasons = 10, episodes = 1000, networks = emptyList(),
    )

    @Test
    fun drawsTheTvPagesAtBothSizes() {
        ensureRuntime()
        TvMode.setForTest(true)
        val syntheticIptv = IptvPlaylist(id = "tv-preview-playlist", name = "Harbour IPTV", url = "https://iptv.example.test/harbour.m3u", enabled = true)
        try {
            // 1. Home, the focus on the first card of My list (the saved titles, now loaded with all watch types by default)
            val entries = homeEntries()
            val homeCursor = TvCursor()
            homeCursor.sync(entries.map { e -> TvLine(e.key, (e as TvHomeEntry.Row).cards.indices.map { tvCardKey(it, e.cards[it]) }) })
            homeCursor.focus("mylist", tvCardKey(0, (entries[0] as TvHomeEntry.Row).cards[0]))
            TvNav.sync(listOf("home", "search", "library", "livetv", "downloads", "settings", "source", "profile"))
            TvNav.reset()
            TvNav.sync(listOf("home", "search", "library", "livetv", "downloads", "settings", "source", "profile"))
            val homeHeroCard = (entries[0] as TvHomeEntry.Row).cards[0]
            both("home-v3") {
                CompositionLocalProvider(LocalTvPageActive provides true) {
                    TvFrame(tvHomeHeroBackdrop(homeHeroCard, lanternInfo)) {
                        Column(Modifier.fillMaxSize()) {
                            TvHomeHero(homeHeroCard, "CloudStream", null, info = lanternInfo)
                            TvHomeRows(homeCursor, entries, active = true, Modifier.weight(1f)) { _, _, _ -> }
                        }
                    }
                }
            }
            // 1a. Home v6, a card in a row focused (Continue watching): the header picture is a tall band from the top of the screen behind the
            // top bar, the header and the first row's heading, fading out, cropped from the top (a fifth) instead of the centre; the title's
            // wide backdrop is used when one is already known (TMDB / looked up before: TvCardWideArt), so the Continue watching card shows
            // it too, and a Continue watching card without one crops its episode still from the top. And a focused card with only a portrait
            // poster: the soft copy in the band, the whole poster rounded at the right (never blown up into the strip). At all three sizes.
            fun rowLines(): List<TvLine> = entries.map { e -> TvLine(e.key, (e as TvHomeEntry.Row).cards.indices.map { tvCardKey(it, e.cards[it]) }) }
            val continueRow = entries[1] as TvHomeEntry.Row
            val continueCard = continueRow.cards[0]
            val continueCursor = TvCursor().also { it.sync(rowLines()); it.focus("continue", tvCardKey(0, continueCard)) }
            TvCardWideArt.clearForTest()
            TvCardWideArt.put(continueCard, "gen:backdrop:Harbor Lights")
            try {
                atThreeSizes("home-hero-continue-wide-v6") {
                    CompositionLocalProvider(LocalTvPageActive provides true) {
                        TvFrame(tvHomeHeroBackdrop(continueCard, null)) {
                            Column(Modifier.fillMaxSize()) {
                                TvHomeHero(continueCard, "CloudStream", null, info = null)
                                TvHomeRows(continueCursor, entries, active = true, Modifier.weight(1f)) { _, _, _ -> }
                            }
                        }
                    }
                }
            } finally {
                TvCardWideArt.clearForTest()
            }
            val posterHeroCursor = TvCursor().also { it.sync(rowLines()); it.focus("mylist", tvCardKey(0, homeHeroCard)) }
            atThreeSizes("home-hero-poster-v6") {
                CompositionLocalProvider(LocalTvPageActive provides true) {
                    TvFrame(tvHomeHeroBackdrop(homeHeroCard, null)) {
                        Column(Modifier.fillMaxSize()) {
                            TvHomeHero(homeHeroCard, "CloudStream", null, info = null)
                            TvHomeRows(posterHeroCursor, entries, active = true, Modifier.weight(1f)) { _, _, _ -> }
                        }
                    }
                }
            }

            // 1b. Home v5: the featured area focused (the source's random preview slides above the rows), with its dots and the card menu hint
            val featuredSlides = kotlinx.coroutines.runBlocking {
                (0 until 3).map { i ->
                    DemoApi.newMovieLoadResponse(if (i == 0) "The Lantern Keepers" else "Featured Title ${i + 1}", "https://demo.test/title/$i", TvType.TvSeries, "https://demo.test/title/$i") {
                        posterUrl = "gen:poster:The Lantern Keepers"
                        backgroundPosterUrl = "gen:backdrop:The Lantern Keepers"
                        year = 2024
                        plot = lanternInfo.overview
                    }
                }
            }
            val featuredCursor = TvCursor()
            featuredCursor.sync(tvHomeLines(entries, featuredSlides))
            featuredCursor.focus(TV_HOME_FEATURED, "f0")
            both("home-v5") {
                CompositionLocalProvider(LocalTvPageActive provides true) {
                    TvFrame(tvHomeFeaturedBackdrop(featuredSlides[0])) {
                        Column(Modifier.fillMaxSize()) {
                            TvHomeFeatured(featuredSlides[0], 0, featuredSlides.size, focused = true)
                            TvHomeRows(featuredCursor, entries, active = true, Modifier.weight(1f)) { _, _, _ -> }
                        }
                    }
                }
            }
            // 1c. Home v6: the featured slide with only a portrait poster (its soft copy in the band behind bar and slide, never painting
            // outside it; the poster whole at the right with rounded corners; the focus sign inside the safe area beside the dots) with
            // the top bar and the first row in the picture, and the slide with a wide backdrop, at all three sizes
            val posterOnlySlide = kotlinx.coroutines.runBlocking {
                DemoApi.newMovieLoadResponse("Way of Choices", "https://demo.test/title/poster-only", TvType.TvSeries, "https://demo.test/title/poster-only") {
                    posterUrl = "gen:poster:Way of Choices"
                    year = 2026
                    plot = "In a fictional world where humans, demons and monsters coexist, Chen Changsheng comes to the capital of gods with a marriage certificate in order to change his fate. Together with a group of young heroes he sets out to change the world."
                }
            }
            val posterFeaturedCursor = TvCursor()
            posterFeaturedCursor.sync(tvHomeLines(entries, listOf(posterOnlySlide, featuredSlides[1], featuredSlides[2])))
            posterFeaturedCursor.focus(TV_HOME_FEATURED, "f0")
            atThreeSizes("home-featured-poster-v6") {
                CompositionLocalProvider(LocalTvPageActive provides true) {
                    TvFrame(tvHomeFeaturedBackdrop(posterOnlySlide)) {
                        Column(Modifier.fillMaxSize()) {
                            TvHomeFeatured(posterOnlySlide, 0, 3, focused = true)
                            TvHomeRows(posterFeaturedCursor, entries, active = true, Modifier.weight(1f)) { _, _, _ -> }
                        }
                    }
                }
            }
            atThreeSizes("home-featured-wide-v6") {
                CompositionLocalProvider(LocalTvPageActive provides true) {
                    TvFrame(tvHomeFeaturedBackdrop(featuredSlides[0])) {
                        Column(Modifier.fillMaxSize()) {
                            TvHomeFeatured(featuredSlides[0], 0, featuredSlides.size, focused = true)
                            TvHomeRows(featuredCursor, entries, active = true, Modifier.weight(1f)) { _, _, _ -> }
                        }
                    }
                }
            }

            // 2. Title page of a series of 1000 episodes: dub chips, season 4 of 10, range 5 of 10 shown, the focus on episode 403 in view
            val total = 1000
            val rangeIndex = 4
            val rangeStart = TvEpisodes.startOf(rangeIndex)
            val episodes = (rangeStart until rangeStart + TvEpisodes.RANGE).map { i ->
                val num = i + 1
                val watched = num < 412
                val progress = if (num == 412) 0.36f else if (watched) 1f else 0f
                TvEpisodeModel(
                    "e$num", "E$num", listOf("The Glass Harbor", "A Thousand Promises", "Salt on the Stairs", "The Keeper's Ledger", "Low Tide")[i % 5] + if (num > 412) " (Part ${(i % 3) + 1})" else "",
                    "gen:still:ep$num", progress, watched, num == 412,
                )
            }
            val detailModel = TvDetailsModel(
                title = "The Lantern Keepers", logo = null, backdrop = "gen:backdrop:The Lantern Keepers",
                facts = listOf("2024", "Series", "★ 8.4", "TV-14", "52 min"),
                plot = "On a harbour of glass and fog, a family of lighthouse tenders keeps a thousand promises lit, one episode at a time. As the old lamp flickers, the youngest keeper finds a ledger that names every ship the harbour ever lost.",
                actions = listOf(TvDetailAction("play", "Resume S4 · E12", "▶", primary = true), TvDetailAction("trailer", "Trailer", "◉"), TvDetailAction("library", "In library", "✓", active = true), TvDetailAction("watched", "Mark watched", "◯")),
                dubs = listOf(TvDubModel("d0", "Subbed", DubStatus.Subbed), TvDubModel("d1", "Dubbed", DubStatus.Dubbed)), selectedDubIndex = 0,
                seasons = (1..10).map { "S$it" to it }, selectedSeasonIndex = 3,
                ranges = TvEpisodes.chips(total)!!, selectedRangeIndex = rangeIndex, jumpLabel = "Jump to E412", nextEpisodeKey = "e412",
                episodes = episodes,
                cast = listOf(TvCastModel("cast:0", "Mara Ellison", "Keeper Ada", "gen:person:Mara"), TvCastModel("cast:1", "Tomas Vey", "Keeper Orin", "gen:person:Tomas"), TvCastModel("cast:2", "Ines Marlow", "The Surveyor", "gen:person:Ines"), TvCastModel("cast:3", "Devon Hale", "Old Pebble", "gen:person:Devon"), TvCastModel("cast:4", "Rhea Sol", "Captain Quill", "gen:person:Rhea")),
                similar = trending.drop(1).mapIndexed { i, n -> movie(n, 200 + i) },
                episodesNote = "100 shown · 11 watched · 89 unwatched",
            )
            val detailsCursor = TvCursor()
            val detailRows = listOf(
                TvLine("fixed:actions", detailModel.actions.map { it.id }),
                TvLine("fixed:dubs", detailModel.dubs.map { it.id }),
                TvLine("fixed:seasons", detailModel.seasons.indices.map { "s$it" }),
                TvLine("fixed:ranges", detailModel.ranges.indices.map { "r$it" } + "jump"),
                TvLine(TV_ROW_EPISODES, episodes.map { it.key }, first = "e412"),
                TvLine(TV_ROW_CAST, detailModel.cast.map { it.key }),
                TvLine(TV_ROW_SIMILAR, detailModel.similar.indices.map { "m$it" }),
            )
            detailsCursor.sync(detailRows)
            // focus an episode that is in view, so the ring is seen
            detailsCursor.focus(TV_ROW_EPISODES, "e403")
            both("details-1000-episodes-v3") {
                TvFrame(tvDetailsBackdrop(detailModel)) {
                    TvDetailsContent(detailModel, detailsCursor, active = true, onAction = {}, onDub = { _, _ -> }, onSeason = { _, _ -> }, onRange = { _, _ -> }, onJump = {}, onEpisode = {}, onEpisodeMenu = {}, onSimilar = {}, onSimilarMenu = {})
                }
            }

            // 2b. Title page v5: a landscape backdrop filling the page behind the content, and a title with only a portrait poster (whole at the
            // right of the header, a soft enlarged copy behind); some episodes have no still (the show's artwork softly behind the big number)
            fun detailWith(backdrop: String?, poster: String?): TvDetailsModel = TvDetailsModel(
                title = detailModel.title, logo = null, backdrop = backdrop, facts = detailModel.facts, plot = detailModel.plot, actions = detailModel.actions,
                dubs = detailModel.dubs, selectedDubIndex = 0, seasons = detailModel.seasons, selectedSeasonIndex = 3, ranges = detailModel.ranges,
                selectedRangeIndex = rangeIndex, jumpLabel = detailModel.jumpLabel, nextEpisodeKey = "e412",
                episodes = episodes.mapIndexed { i, e -> if (i % 4 == 1) TvEpisodeModel(e.key, e.code, e.title, null, e.progress, e.watched, e.current, fallback = poster, number = i + 1) else e },
                cast = detailModel.cast, similar = detailModel.similar, episodesNote = detailModel.episodesNote,
                poster = poster, posterHeaders = mapOf("Referer" to "https://site.test/"), artSource = poster,
            )
            val heroRows = listOf(
                TvLine("fixed:actions", detailModel.actions.map { it.id }),
                TvLine("fixed:dubs", detailModel.dubs.indices.map { "d$it" }),
                TvLine("fixed:seasons", detailModel.seasons.indices.map { "s$it" }),
                TvLine("fixed:ranges", detailModel.ranges.indices.map { "r$it" } + "jump"),
                TvLine(TV_ROW_EPISODES, episodes.map { it.key }, first = "e403"),
                TvLine(TV_ROW_CAST, detailModel.cast.map { it.key }),
                TvLine(TV_ROW_SIMILAR, detailModel.similar.indices.map { "m$it" }),
            )
            val wideModel = detailWith("gen:backdrop:The Lantern Keepers", "gen:poster:The Lantern Keepers")
            val posterModel = detailWith(null, "gen:poster:The Lantern Keepers")
            val detailsV5Cursor = TvCursor().also { it.sync(heroRows); it.focus("fixed:actions", "play") }
            val detailsV6Cursor = TvCursor().also { it.sync(heroRows); it.focus("fixed:actions", "play") }
            val detailsV6PosterCursor = TvCursor().also { it.sync(heroRows); it.focus("fixed:actions", "play") }
            // the title page with the top bar in the picture: the backdrop runs from the very top behind the bar and fades into the page
            // (never sticking out over the bar's lower half as the old 16:9 image did), with the whole poster rounded at the right
            atThreeSizes("details-wide-v6") {
                TvFrame(tvDetailsBackdrop(wideModel)) {
                    TvDetailsContent(wideModel, detailsV6Cursor, active = true, onAction = {}, onDub = { _, _ -> }, onSeason = { _, _ -> }, onRange = { _, _ -> }, onJump = {}, onEpisode = {}, onEpisodeMenu = {}, onSimilar = {}, onSimilarMenu = {})
                }
            }
            atThreeSizes("details-poster-v6") {
                TvFrame(tvDetailsBackdrop(posterModel)) {
                    TvDetailsContent(posterModel, detailsV6PosterCursor, active = true, onAction = {}, onDub = { _, _ -> }, onSeason = { _, _ -> }, onRange = { _, _ -> }, onJump = {}, onEpisode = {}, onEpisodeMenu = {}, onSimilar = {}, onSimilarMenu = {})
                }
            }
            both("details-v5") {
                TvFrame(tvDetailsBackdrop(wideModel)) {
                    TvDetailsContent(wideModel, detailsV5Cursor, active = true, onAction = {}, onDub = { _, _ -> }, onSeason = { _, _ -> }, onRange = { _, _ -> }, onJump = {}, onEpisode = {}, onEpisodeMenu = {}, onSimilar = {}, onSimilarMenu = {})
                }
            }
            val detailsPosterCursor = TvCursor().also { it.sync(heroRows); it.focus("fixed:actions", "play") }
            both("details-poster-v5") {
                TvFrame(tvDetailsBackdrop(posterModel)) {
                    TvDetailsContent(posterModel, detailsPosterCursor, active = true, onAction = {}, onDub = { _, _ -> }, onSeason = { _, _ -> }, onRange = { _, _ -> }, onJump = {}, onEpisode = {}, onEpisodeMenu = {}, onSimilar = {}, onSimilarMenu = {})
                }
            }

            // 3. Player controls over a made-up frame: the bar and the Skip prompt, and the source menu open on the playing line
            both("player-controls-v3") {
                TvPlayerPreview(
                    controlsVisible = true, title = "The Lantern Keepers", subtitle = "S4 · E12 “The Glass Harbor” · Northwind HD · 1080p",
                    playing = true, hasSkip = true, hasNext = true, focusBar = "skip", positionMs = 2_535_000L, durationMs = 3_510_000L,
                )
            }
            both("player-controls-source-menu-v3") {
                TvPlayerPreview(
                    controlsVisible = true, title = "The Lantern Keepers", subtitle = "S4 · E12 “The Glass Harbor” · Northwind HD · 1080p",
                    playing = true, hasSkip = true, hasNext = true, focusBar = null,
                    menuTitle = "Quality and source", menuItems = listOf("Northwind HD · 1080p" to "Playing", "Mirror Stream · 720p" to "Last used", "Archive Copy · 480p" to null), selectedMenu = 0, focusMenu = 0,
                    positionMs = 2_535_000L, durationMs = 3_510_000L,
                )
            }

            // 4. Search and the on-screen keyboard (over the results of an earlier search); the keyboard is on its symbols page with the URL punctuation
            val results = (trending + fresh + continueTitles).mapIndexed { i, n -> movie(n, 300 + i, if (i % 3 == 0) TvType.TvSeries else TvType.Movie) }
            val searchCursor = TvCursor()
            searchCursor.sync(listOf(TvLine("field", listOf("query"))) + gridLines("results", results.indices.map { "r|${results[it].url}|${results[it].apiName}|${results[it].name}" }, 5))
            searchCursor.focus("field", "query")
            TvOverlays.keyboard(title = "Search", initial = "lantern k", hint = "Titles, genres, people…", doneLabel = "Search", onDone = {}, onCancel = {})
            both("search-keyboard-v3") {
                CompositionLocalProvider(LocalTvPageActive provides true) {
                    Box(Modifier.fillMaxSize()) {
                        TvSearchContent(query = "lantern k", submitted = "lantern", results = results, loading = false, failed = null, cursor = searchCursor, active = true, onCard = {})
                        TvOverlayHost()
                    }
                }
            }
            TvOverlays.reset()

            // 5. Settings, the focus on the accent colour (with the TV mode's own entries: spoiler titles, IPTV and playlists)
            val settingsCursor = TvCursor()
            val settings = listOf(
                TvSettingItem("tv", "TV mode", "On, Off, or Automatic inside a TV desktop (Plasma Bigscreen)", "On", header = "General"),
                TvSettingItem("accent", "Accent colour", "The one colour of buttons, bars and the chosen item", "Blue (Cinema)", swatch = Color(0xFF00A4DC)),
                TvSettingItem("performance", "Performance", "Light is used in TV mode unless another mode is chosen", "Automatic"),
                TvSettingItem("autoplay", "Autoplay next episode", "Starts the next episode when one ends", "On", header = "Playback"),
                TvSettingItem("spoilers", "Hide spoilers in episode lists", "Stills of episodes ahead are covered and their descriptions hidden", "On"),
                TvSettingItem("spoilerTitles", "Hide titles of unreached episodes", "An episode ahead shows only its number instead of its name", "Off"),
                TvSettingItem("smooth", "Smooth motion", "Stops 24 and 25 fps video from juddering", "On"),
                TvSettingItem("source", "Home source", "The extension whose rows fill Home", "DemoFlix", header = "Sources and profiles"),
                TvSettingItem("iptv", "IPTV and playlists", "M3U addresses and Xtream logins: add, remove, switch off", "Open"),
                TvSettingItem("extensions", "Extensions and repositories", "Add repositories, install extensions, extension settings", "Open"),
                TvSettingItem("profiles", "Profiles", "Who is watching: choose, add or edit", "Alex"),
                TvSettingItem("about", "About CloudStream", "Version", "1.6.1", header = "About"),
            )
            settingsCursor.sync(verticalLines("set", settings.map { it.id }))
            settingsCursor.focus("set:1", "accent")
            both("settings-v3") {
                TvSettingsContent(settings, settingsCursor, active = true, onPick = {})
            }

            // 6. Settings > IPTV and playlists: the hosted playlist cards of the desktop page, the address box under the real Compose focus
            IptvPlaylists.load()
            IptvPlaylists.playlists.removeAll { it.id == syntheticIptv.id }
            IptvPlaylists.playlists.add(syntheticIptv)
            try {
                both("iptv-settings-v3") {
                    CompositionLocalProvider(LocalTvPageActive provides true) {
                        Box(Modifier.fillMaxSize()) { TvIptvSettings(onBack = {}, startOnXtream = false) }
                    }
                }
            } finally {
                IptvPlaylists.playlists.removeAll { it.id == syntheticIptv.id }
            }

            // 7. The merged IPTV settings page with the Xtream login form and an Xtream card, and its edit-password dialog, at both sizes
            val syntheticXtream = IptvPlaylist(
                id = "tv-preview-xtream", name = "Harbour Xtream", url = "https://iptv.example.test", user = "harbour", pass = "preview-only",
                enabled = true, account = XtreamAccount("Active", 1_893_456_000_000L, 1, 2, listOf("m3u8", "ts")), live = true, movies = true, series = true,
            )
            IptvPlaylists.playlists.removeAll { it.id == syntheticXtream.id }
            IptvPlaylists.playlists.add(syntheticXtream)
            try {
                both("iptv-settings-v4") {
                    CompositionLocalProvider(LocalTvPageActive provides true) {
                        Box(Modifier.fillMaxSize()) { TvIptvSettings(onBack = {}, startOnXtream = true) }
                    }
                }
                showEditLogin(syntheticXtream)
                // Overlays.show posts the dialog to the EDT; let it arrive before the off-screen
                // scene (rendered on the test worker) starts observing the dialog state.
                java.awt.EventQueue.invokeAndWait { }
                assertTrue(Overlays.dialogs.any { it.title == "Edit login" }, "the edit-login dialog is present")
                both("iptv-edit-password-v4") {
                    CompositionLocalProvider(LocalTvPageActive provides true) {
                        Box(Modifier.fillMaxSize()) {
                            TvIptvSettings(onBack = {}, startOnXtream = true)
                            DialogLayer()
                        }
                    }
                }
            } finally {
                Overlays.dialogs.clear()
                IptvPlaylists.playlists.removeAll { it.id == syntheticXtream.id }
            }
        } finally {
            InputMode.keyboard = false
            TvOverlays.reset()
            TvNav.reset()
            TvMode.setForTest(false)
        }
    }

    // ------------------------------------------------------------------ backdrops over a white picture

    /** A flat white picture for every address: the hardest backdrop for the top bar's text, and every edge of a fade or a box shows */
    private val whiteArt: ImageBitmap by lazy {
        val surface = Surface.makeRasterN32Premul(640, 360)
        surface.canvas.drawRect(Rect.makeWH(640f, 360f), Paint().apply { color = Color.White.toArgb() })
        org.jetbrains.skia.Bitmap.makeFromImage(surface.makeImageSnapshot()).asComposeImageBitmap()
    }

    private fun sceneImage(width: Int, height: Int, white: Boolean, content: @Composable () -> Unit): java.awt.image.BufferedImage {
        val density = TvMetrics.density(width, height)
        val png = drawPng(width, height, frames = 6) {
            CompositionLocalProvider(
                LocalDensity provides Density(density, 1f),
                LocalTvArtwork provides { url -> if (url == null) null else if (white) whiteArt else art(url) },
            ) {
                FluentTheme { Box(Modifier.fillMaxSize().background(Fluent.colors.bg)) { content() } }
            }
        }
        return ImageIO.read(java.io.ByteArrayInputStream(png))
    }

    private fun maxChannelDiff(a: Int, b: Int): Int = maxOf(
        kotlin.math.abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)),
        kotlin.math.abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)),
        kotlin.math.abs((a and 0xFF) - (b and 0xFF)),
    )

    private fun srgbToLinear(channel: Int): Double {
        val c = channel / 255.0
        return if (c <= 0.03928) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
    }

    /** WCAG relative luminance of an opaque sRGB colour */
    private fun relativeLuminance(argb: Int): Double =
        0.2126 * srgbToLinear((argb shr 16) and 0xFF) + 0.7152 * srgbToLinear((argb shr 8) and 0xFF) + 0.0722 * srgbToLinear(argb and 0xFF)

    private fun luminance(argb: Int): Double = relativeLuminance(argb)

    /** The colour [fg] (with its alpha over [bg]) as it is drawn on screen, opaque */
    private fun compositeOver(fg: Int, bg: Int): Int {
        val a = ((fg ushr 24) and 0xFF) / 255.0
        fun ch(shift: Int) = ((((fg ushr shift) and 0xFF) * a) + (((bg ushr shift) and 0xFF) * (1 - a))).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /** The page colour of TV mode (Fluent.colors.bg is a composable value: read it through a tiny off-screen frame) */
    @OptIn(InternalComposeUiApi::class)
    private fun pageBackgroundColor(): Int {
        var argb = 0
        val scene = ImageComposeScene(width = 4, height = 4) { FluentTheme { argb = Fluent.colors.bg.toArgb() } }
        try {
            scene.render(0)
        } finally {
            scene.close()
        }
        return argb
    }

    /** WCAG contrast ratio: 1 (same) to 21 (black on white) */
    private fun contrastRatio(a: Int, b: Int): Double {
        val la = relativeLuminance(a)
        val lb = relativeLuminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    /**
     * The backdrop layer over a pure white picture, at 1366x768, 1920x1080 and 2560x1440, for every kind of backdrop (title page wide and
     * poster-only, Home band wide and poster-only):
     *  - no hard edge anywhere in or below the bar: from the top of the screen down over the bar and the fade, two neighbouring rows (and
     *    columns) differ by at most 8/255 (a solid bar over the picture, a picture ending at its box or a scaled poster sticking out shows
     *    as a jump of tens or hundreds);
     *  - the top bar's dark fade keeps even a white picture dark enough that white text and the unselected tabs (0xB3 white) have at
     *    least 4.5:1 contrast on the brightest background pixel of the bar;
     *  - the picture is really shown below the bar, fading into the page colour.
     */
    @Test
    fun theBackdropsHaveNoHardEdgeInOrBelowTheBarAndKeepTheBarReadableOverAWhitePicture() {
        ensureRuntime()
        TvMode.setForTest(true)
        try {
            val white = "gen:white:backdrop"
            val specs = listOf(
                "title page wide" to TvBackdropSpec(wide = white),
                "title page poster" to TvBackdropSpec(poster = white),
                "home band wide" to TvBackdropSpec(wide = white, bandHeight = TvHomeBackdropBand),
                "home band poster" to TvBackdropSpec(poster = white, bandHeight = TvHomeBackdropBand),
            )
            val pageBg = pageBackgroundColor()
            val whiteText = 0xFFFFFFFF.toInt()
            for ((w, h) in threeSizes) {
                val density = TvMetrics.density(w, h)
                val navPx = (TvNavHeight.value * density).toInt()
                for ((name, spec) in specs) {
                    val img = sceneImage(w, h, white = true) { TvBackdropLayer(spec) }
                    var maxRowJump = 0
                    var maxColJump = 0
                    for (y in 1 until h) for (x in 0 until w) {
                        val d = maxChannelDiff(img.getRGB(x, y), img.getRGB(x, y - 1))
                        if (d > maxRowJump) maxRowJump = d
                    }
                    for (y in 0 until h) for (x in 1 until w) {
                        val d = maxChannelDiff(img.getRGB(x, y), img.getRGB(x - 1, y))
                        if (d > maxColJump) maxColJump = d
                    }
                    assertTrue(maxRowJump <= 8, "$name ${w}x$h: a smooth fade changes at most 8/255 from one row to the next, was $maxRowJump (a hard edge in or below the bar)")
                    assertTrue(maxColJump <= 8, "$name ${w}x$h: a smooth fade changes at most 8/255 from one column to the next, was $maxColJump")

                    // the picture shows below the bar and fades into the page colour (a white picture makes the picture area clearly lighter)
                    val below = img.getRGB(w / 2, navPx + (h - navPx) / 8)
                    assertTrue(luminance(below) > luminance(pageBg) + 0.03, "$name ${w}x$h: the picture is shown below the bar, was ${Integer.toHexString(below)}")
                    val bottom = img.getRGB(w / 2, h - 2)
                    assertTrue(maxChannelDiff(bottom, pageBg) <= 1, "$name ${w}x$h: the backdrop ends in the page colour at the bottom, was ${Integer.toHexString(bottom)}")

                    // the bar over the white picture: the brightest background pixel of the bar region and the nav bar's own text colours
                    var brightest = 0
                    var brightestLum = -1.0
                    for (y in 0 until navPx) for (x in 0 until w) {
                        val c = img.getRGB(x, y)
                        val l = relativeLuminance(c)
                        if (l > brightestLum) {
                            brightestLum = l
                            brightest = c
                        }
                    }
                    val cWhite = contrastRatio(whiteText, brightest)
                    val cTab = contrastRatio(compositeOver(0xB3FFFFFF.toInt(), brightest), brightest)
                    assertTrue(cWhite >= 4.5, "$name ${w}x$h: white bar text over the brightest bar pixel has $cWhite:1, needs 4.5:1")
                    assertTrue(cTab >= 4.5, "$name ${w}x$h: unselected tab text (0xB3 white) over the brightest bar pixel has $cTab:1, needs 4.5:1")

                    // the full picture: the real top bar with its tabs, Source and profile drawn over the white backdrop is readable too
                    val full = sceneImage(w, h, white = true) {
                        Box(Modifier.fillMaxSize()) {
                            TvBackdropLayer(spec)
                            Column(Modifier.fillMaxSize()) {
                                TvNavBar(previewSource = "DemoFlix", previewProfile = "Alex", overBackdrop = true)
                            }
                        }
                    }
                    // the left gutter (inside the safe edge, before the first tab) shows the bar background without text over the white picture
                    val gutter = full.getRGB((4 * density).toInt(), (navPx * 0.6f).toInt())
                    assertTrue(contrastRatio(whiteText, gutter) >= 4.5, "$name ${w}x$h: the real top bar over the white picture keeps white text at 4.5:1 (gutter ${Integer.toHexString(gutter)})")
                    // and the tabs themselves are drawn (white-ish text pixels exist in the bar)
                    var bright = 0
                    for (y in 0 until navPx) for (x in 0 until w) if (relativeLuminance(full.getRGB(x, y)) > 0.45) bright++
                    assertTrue(bright > 50, "$name ${w}x$h: the top bar's text is drawn over the backdrop")
                }
            }
        } finally {
            TvMode.setForTest(false)
        }
    }
}
