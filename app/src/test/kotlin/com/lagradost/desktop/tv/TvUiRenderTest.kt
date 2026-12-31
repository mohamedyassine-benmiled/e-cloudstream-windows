package com.lagradost.desktop.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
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
import com.lagradost.desktop.ui.tv.TvCastModel
import com.lagradost.desktop.ui.tv.TvDetailAction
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

    @OptIn(InternalComposeUiApi::class)
    private fun render(name: String, width: Int, height: Int, content: @Composable () -> Unit) {
        val density = TvMetrics.density(width, height)
        val scene = ImageComposeScene(width = width, height = height) {
            CompositionLocalProvider(LocalDensity provides Density(density, 1f), LocalTvArtwork provides { url -> art(url) }) {
                FluentTheme {
                    Box(Modifier.fillMaxSize().background(Fluent.colors.bg)) { content() }
                }
            }
        }
        try {
            // frames of 20 ms, up to ~600 ms: focus requests (the hosted IPTV panel asks for its address box after two frames),
            // LaunchedEffects and the 110 ms focus animations all settle before the picture is taken
            var nanos = 0L
            var image = scene.render(nanos)
            repeat(30) {
                nanos += 20_000_000L
                image = scene.render(nanos)
            }
            val data = image.encodeToData(EncodedImageFormat.PNG) ?: error("PNG could not be encoded")
            outDir.mkdirs()
            File(outDir, "${name}_${width}x${height}.png").writeBytes(data.bytes)
        } finally {
            scene.close()
        }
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
            both("home-v3") {
                CompositionLocalProvider(LocalTvPageActive provides true) {
                    Column(Modifier.fillMaxSize()) {
                        TvNavBar(previewSource = "DemoFlix", previewProfile = "Alex")
                        TvHomeHero((entries[0] as TvHomeEntry.Row).cards[0], "CloudStream", null, previewInfo = lanternInfo)
                        TvHomeRows(homeCursor, entries, active = true, Modifier.weight(1f)) { _, _, _ -> }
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
                    Column(Modifier.fillMaxSize()) {
                        TvNavBar(previewSource = "DemoFlix", previewProfile = "Alex")
                        TvHomeFeatured(featuredSlides[0], 0, featuredSlides.size, focused = true)
                        TvHomeRows(featuredCursor, entries, active = true, Modifier.weight(1f)) { _, _, _ -> }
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
                TvDetailsContent(detailModel, detailsCursor, active = true, onAction = {}, onDub = { _, _ -> }, onSeason = { _, _ -> }, onRange = { _, _ -> }, onJump = {}, onEpisode = {}, onEpisodeMenu = {}, onSimilar = {}, onSimilarMenu = {})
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
            val detailsV5Cursor = TvCursor().also { it.sync(heroRows); it.focus("fixed:actions", "play") }
            both("details-v5") {
                TvDetailsContent(detailWith("gen:backdrop:The Lantern Keepers", "gen:poster:The Lantern Keepers"), detailsV5Cursor, active = true, onAction = {}, onDub = { _, _ -> }, onSeason = { _, _ -> }, onRange = { _, _ -> }, onJump = {}, onEpisode = {}, onEpisodeMenu = {}, onSimilar = {}, onSimilarMenu = {})
            }
            val detailsPosterCursor = TvCursor().also { it.sync(heroRows); it.focus("fixed:actions", "play") }
            both("details-poster-v5") {
                TvDetailsContent(detailWith(null, "gen:poster:The Lantern Keepers"), detailsPosterCursor, active = true, onAction = {}, onDub = { _, _ -> }, onSeason = { _, _ -> }, onRange = { _, _ -> }, onJump = {}, onEpisode = {}, onEpisodeMenu = {}, onSimilar = {}, onSimilarMenu = {})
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
}
