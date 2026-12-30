package com.lagradost.desktop.iptv

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.LiveSearchResponse
import com.lagradost.cloudstream3.LiveStreamLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvSeriesSearchResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.ui.result.getId
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.lagradost.desktop.ui.fluent.cardDetailsText
import com.lagradost.desktop.ui.screens.details.detailsCanOpenInBrowser
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A stand-in Xtream panel on the loopback address; never a real service, never real logins */
private class FakePanel : AutoCloseable {
    class Hit(val path: String, val query: Map<String, String>, val userAgent: String?)

    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
    val port: Int get() = server.address.port
    val base: String get() = "http://127.0.0.1:$port"
    // iterated by the test while the server threads add to it: a list that can be walked while it changes
    val hits: MutableList<Hit> = java.util.concurrent.CopyOnWriteArrayList()
    private val concurrent = AtomicInteger(0)
    val maxConcurrent = AtomicInteger(0)
    @Volatile var answer: (Hit) -> Pair<Int, String> = { 404 to "" }
    /** The Location header sent when [answer] gives a 3xx (for the redirect tests) */
    @Volatile var location: (Hit) -> String? = { null }
    /** The one login this fake panel lets in; it is made up and means nothing */
    @Volatile var user: String = "iptvuser"
    @Volatile var pass: String = "iptvpass"
    /** What the short guide (get_short_epg) says is on now */
    @Volatile var epgTitle: String = "Evening News"

    init {
        server.executor = Executors.newFixedThreadPool(8)
        server.createContext("/") { ex -> handle(ex) }
        server.start()
    }

    private fun handle(ex: HttpExchange) {
        val now = concurrent.incrementAndGet()
        maxConcurrent.accumulateAndGet(now) { a, b -> maxOf(a, b) }
        try {
            val raw = ex.requestURI.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }
            val query = raw.associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8") }
            val hit = Hit(ex.requestURI.path, query, ex.requestHeaders.getFirst("User-Agent"))
            hits += hit
            val (code, body) = answer(hit)
            if (code in 300..399) location(hit)?.let { ex.responseHeaders.add("Location", it) }
            val send = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            ex.sendResponseHeaders(code, if (send.isEmpty()) -1 else send.size.toLong())
            if (send.isNotEmpty()) ex.responseBody.use { it.write(send) } else ex.close()
        } catch (_: Throwable) {
            runCatching {
                ex.sendResponseHeaders(500, -1)
                ex.close()
            }
        } finally {
            concurrent.decrementAndGet()
        }
    }

    override fun close() {
        server.stop(0)
        (server.executor as? java.util.concurrent.ExecutorService)?.shutdownNow()
    }
}

/**
 * A real TLS attempt from the test JVM: there OkHttp falls back to the JDK's TLS while the Conscrypt JCE provider is registered first, which
 * makes SunJSSE fail to start. The provider is put aside for that moment only (the app itself uses Conscrypt's own sockets).
 */
private suspend fun <T> withJdkTls(block: suspend () -> T): T {
    val provider = java.security.Security.getProvider("Conscrypt")
    if (provider != null) java.security.Security.removeProvider("Conscrypt")
    try {
        return block()
    } finally {
        if (provider != null) runCatching { java.security.Security.insertProviderAt(provider, 1) }
    }
}

private fun bootOnce() {
    if (!AndroidRuntime.isInitialized || CloudStreamApp.context == null || ContextImpl.appResourceTable == null) {
        val freshDir = if (AndroidRuntime.isInitialized) null else File.createTempFile("xtream-test-data", "").also {
            it.delete(); it.mkdirs(); it.deleteOnExit()
        }
        DesktopBootstrap.init(freshDir ?: AndroidRuntime.dataDir)
    }
}

/**
 * An Xtream login end to end against a fake panel: signing in, the three sources, reading the lists, title pages, playing,
 * editing, and what is said when the panel answers badly.
 */
class XtreamPanelTest {
    private lateinit var panel: FakePanel
    private var savedAllowed: Set<String> = emptySet()
    private lateinit var oldRoot: () -> File
    private val added = ArrayList<String>()
    @Volatile private var liveEmpty = false
    @Volatile private var moviesEmpty = false
    @Volatile private var seriesEmpty = false
    /** The category list is empty while the titles themselves are still there (some panels answer get_vod_categories with []) */
    @Volatile private var movieCategoriesEmpty = false
    @Volatile private var seriesCategoriesEmpty = false
    @Volatile private var formats = """["m3u8","ts"]"""

    @BeforeTest
    fun setUp() {
        bootOnce()
        savedAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = savedAllowed + "127.0.0.1"
        oldRoot = XtreamLists.root
        val dir = Files.createTempDirectory("xtream-lists").toFile()
        XtreamLists.root = { File(dir, "iptv") }
        panel = FakePanel()
        panel.answer = { answer(it) }
    }

    @AfterTest
    fun tearDown() {
        added.forEach { IptvPlaylists.remove(it) }
        added.clear()
        panel.close()
        XtreamLists.root = oldRoot
        PrivateNetworkGuard.testAllowedHosts = savedAllowed
    }

    // ------------------------------------------------------------------ the fake panel's answers

    private fun accountJson() =
        """{"user_info":{"username":"${panel.user}","password":"${panel.pass}","auth":1,"status":"Active","exp_date":"1893456000","is_trial":"0","active_cons":"1","max_connections":"2","allowed_output_formats":$formats}}"""

    private val movieCategories =
        """[{"category_id":"1","category_name":"Action"},{"category_id":"10","category_name":"Drama"}]"""

    private fun moviesJson(): String = buildString {
        append('[')
        for (i in 1..100) {
            if (i > 1) append(',')
            val cat = if (i <= 70) "1" else if (i <= 95) "10" else "77"
            // only the last five titles were added lately; the others have no date (the panel often sends "" or "0" for older ones)
            val addedAt = if (i > 95) "${1900000000 + i}" else ""
            val name = when (i) {
                1 -> "Dune (2021)"
                2 -> "Dune Part Two"
                3 -> "Blade Runner 2049"
                else -> "Film $i"
            }
            append(
                """{"num":$i,"name":${JSONObject.quote(name)},"stream_type":"movie","stream_id":${2000 + i},"stream_icon":"http://img.example/p$i.jpg","rating":"${5 + i % 5}.5","rating_5based":${2.5 + (i % 5) * 0.5},"added":"$addedAt","category_id":${JSONObject.quote(cat)},"container_extension":"mkv"}""",
            )
        }
        append(']')
    }

    private val seriesCategories = """[{"category_id":"1","category_name":"Drama Series"}]"""

    private fun seriesJson(): String = buildString {
        append('[')
        for (i in 1..40) {
            if (i > 1) append(',')
            val name = if (i == 1) "Dark" else "Show $i"
            val modified = if (i > 35) "${1700000000 + i}" else ""
            append(
                """{"num":$i,"name":${JSONObject.quote(name)},"series_id":${3000 + i},"cover":"http://img.example/s${3000 + i}.jpg","plot":"","cast":"","director":"","genre":"","releaseDate":"","last_modified":"$modified","category_id":"1","rating":"8.0","rating_5based":4.0,"backdrop_path":[],"youtube_trailer":"","episode_run_time":""}""",
            )
        }
        append(']')
    }

    private val liveStreams = """[
        {"num":1,"name":"News 24","stream_type":"live","stream_id":101,"stream_icon":"http://img.example/logo.png","epg_channel_id":"news24","added":"1700000001","category_id":"1","tv_archive":1,"tv_archive_duration":"7"},
        {"num":2,"name":"Sport One","stream_type":"live","stream_id":"102","stream_icon":"","epg_channel_id":null,"added":"1700000002","category_id":"2","tv_archive":"0","tv_archive_duration":0},
        {"num":3,"name":"Uncategorised","stream_type":"live","stream_id":103,"category_id":"9"},
        {"num":4,"name":"News Extra","stream_type":"live","stream_id":104,"category_id":1,"tv_archive":false,"stream_icon":null},
        {"num":5,"name":"No Id","stream_type":"live","category_id":1}
    ]"""

    private val duneInfo = """{"info":{"movie_image":"http://img.example/dune.jpg","backdrop_path":["http://img.example/dune-b.jpg"],"plot":"A mythic journey.","year":"2021","rating":"7.8","genre":"Science Fiction, Adventure","cast":"Timothée Chalamet, Rebecca Ferguson","duration_secs":"9360","tmdb_id":"438631","youtube_trailer":"https://www.youtube.com/watch?v=n9xhJrPXop4","container_extension":"webm"},"movie_data":{"stream_id":2001,"name":"Dune (2021)","added":"1700000001","category_id":"1","container_extension":"mkv"}}"""

    private val darkInfo = """{"seasons":[{"season_number":1,"name":"Season 1"},{"season_number":2}],
        "info":{"name":"Dark","cover":"http://img.example/dark.jpg","plot":"A family saga","releaseDate":"2017-12-01","rating":"8.7","genre":"Drama, Mystery","cast":"Louis Hofmann, Lisa Vicari","duration":"50 min","tmdb_id":"70523","youtube_trailer":"abc12345678","backdrop_path":["http://img.example/dark-b.jpg"]},
        "episodes":{
          "1":[
            {"id":"4001","episode_num":1,"title":"Secrets","container_extension":"mkv","info":{"duration":"00:51:00","plot":"Pilot","releasedate":"2017-12-01","rating":"8.1","movie_image":"http://img.example/e1.jpg"}},
            {"id":"4002","episode_num":"2","title":"Dark - S01E02 - Lies","container_extension":"mp4","info":{"duration_secs":2940}}
          ],
          "2":[{"id":"4003","episode_num":1,"title":"Episode 1","info":[]}]
        }}"""

    private fun shortEpg(): String {
        fun b64(s: String) = Base64.getEncoder().encodeToString(s.toByteArray(Charsets.UTF_8))
        val now = System.currentTimeMillis() / 1000
        return """{"epg_listings":[
            {"id":"1","epg_id":"1","title":"${b64(panel.epgTitle)}","lang":"en","start":"","end":"","description":"${b64("Main bulletin")}","channel_id":"news24","start_timestamp":"${now - 600}","stop_timestamp":"${now + 3000}"},
            {"id":"2","epg_id":"1","title":"${b64("Late Show")}","lang":"en","start":"","end":"","description":"${b64("Talk")}","channel_id":"news24","start_timestamp":"${now + 3000}","stop_timestamp":"${now + 6600}"}
        ]}"""
    }

    private fun answer(hit: FakePanel.Hit): Pair<Int, String> {
        if (hit.path == "/xmltv.php") return 404 to ""
        if (hit.path != "/player_api.php") return 404 to "<html>not found</html>"
        if (hit.query["username"] != panel.user || hit.query["password"] != panel.pass) return 200 to """{"user_info":{"auth":0}}"""
        return when (hit.query["action"].orEmpty()) {
            "" -> 200 to accountJson()
            "get_live_categories" -> 200 to if (liveEmpty) "[]" else """[{"category_id":"1","category_name":"News"},{"category_id":2,"category_name":"Sports"}]"""
            "get_live_streams" -> 200 to if (liveEmpty) "[]" else liveStreams
            "get_vod_categories" -> 200 to if (moviesEmpty || movieCategoriesEmpty) "[]" else movieCategories
            "get_vod_streams" -> 200 to if (moviesEmpty) "[]" else moviesJson()
            "get_series_categories" -> 200 to if (seriesEmpty || seriesCategoriesEmpty) "[]" else seriesCategories
            "get_series" -> 200 to if (seriesEmpty) "[]" else seriesJson()
            "get_vod_info" -> 200 to if (hit.query["vod_id"] == "2001") duneInfo else """{"info":{},"movie_data":{}}"""
            "get_series_info" -> 200 to if (hit.query["series_id"] == "3001") darkInfo else """{"info":{},"episodes":{}}"""
            "get_short_epg" -> 200 to if (hit.query["stream_id"] == "101") shortEpg() else """{"epg_listings":[]}"""
            else -> 200 to "[]"
        }
    }

    // ------------------------------------------------------------------ helpers

    private suspend fun signInNew(name: String = "My TV", prefetch: Boolean = true, server: String = panel.base): IptvPlaylists.SignedIn {
        val s = IptvPlaylists.signIn(server, panel.user, panel.pass, wantedName = name, prefetch = prefetch).getOrThrow()
        added += s.playlist.id
        return s
    }

    private suspend fun list(p: IptvPlaylist, kind: XtreamKind) = withTimeout(15_000) { XtreamLists.of(p, kind) }

    private suspend fun linksOf(api: IptvApi, data: String): ExtractorLink {
        val links = ArrayList<ExtractorLink>()
        assertTrue(api.loadLinks(data, false, {}) { links += it }, "loadLinks returned false for $data")
        return links.single()
    }

    // ------------------------------------------------------------------ tests

    @Test
    fun signsInAndBuildsThreeSources() = runBlocking<Unit> {
        val s = signInNew(name = "My TV")
        val p = s.playlist
        assertEquals("My TV", p.name)
        assertEquals(panel.base, p.url)
        assertEquals(4, s.channels)
        assertEquals(2, s.movies)
        assertEquals(1, s.series)
        assertEquals(1893456000000L, s.account.expires)
        assertEquals(1, s.account.active)
        assertEquals(2, s.account.max)
        assertEquals(listOf("m3u8", "ts"), s.account.formats)
        assertTrue(s.account.summary().contains("1 of 2 connections"), s.account.summary())
        assertEquals("4 channels, 2 movie categories, 1 series category", s.found())
        assertEquals(true, p.live)
        assertEquals(true, p.movies)
        assertEquals(true, p.series)

        // three sources: the live one keeps the plain name, for rows, Home settings and history saved before
        val names = APIHolder.apis.filterIsInstance<IptvApi>().filter { it.playlistId == p.id }.map { it.name to it.section }.toSet()
        assertEquals(
            setOf("My TV" to IptvSection.Live, "My TV · Movies" to IptvSection.Movies, "My TV · Series" to IptvSection.Series),
            names,
        )

        // the lists arrive behind the sign-in, page by page; the settings card reads their progress
        val movies = list(p, XtreamKind.Movies)
        val series = list(p, XtreamKind.Series)
        assertEquals(100, movies.total)
        assertEquals(40, series.total)
        assertEquals(listOf("Recently added", "Action", "Drama", "Other"), movies.rows.map { it.name })
        assertEquals(listOf("Recently added", "Drama Series"), series.rows.map { it.name })

        // what is saved is all a restart needs
        val saved = JSONObject(p.toJson().toString())
        assertEquals(p, IptvPlaylist.fromJson(saved))
        assertEquals(1893456000000L, IptvPlaylist.fromJson(saved).account?.expires)
        assertEquals(true, IptvPlaylist.fromJson(saved).live)
        assertFalse(p.toString().contains(panel.user), p.toString())
        assertFalse(p.toString().contains(panel.pass), p.toString())
        // the account kept with the playlist holds no login
        assertFalse(saved.getJSONObject("account").toString().contains(panel.pass))
        assertFalse(saved.getJSONObject("account").toString().contains(panel.user))
        // a real player is asked for with a player user agent, and the login travels in the query only
        assertTrue(panel.hits.any { it.query["username"] == panel.user && it.userAgent == IptvPlaylists.USER_AGENT })
    }

    @Test
    fun moviesSourcePagesRowsSearchesAndLoads() = runBlocking<Unit> {
        val s = signInNew(name = "TV Box")
        val p = s.playlist
        list(p, XtreamKind.Movies)
        val api = IptvApi(p.id, p.name + " · Movies", IptvSection.Movies)

        // rows are named after the provider's categories, with a bounded "Recently added" first
        assertEquals(listOf("Recently added", "Action", "Drama", "Other"), api.mainPage.map { it.name })
        val recent = api.getMainPage(1, MainPageRequest("Recently added", "row", false))!!
        assertEquals(listOf("Film 100", "Film 99", "Film 98", "Film 97", "Film 96"), recent.items.single().list.map { it.name })
        assertFalse(recent.hasNext)

        val first = api.getMainPage(1, MainPageRequest("Action", "row", false))!!
        val row = first.items.single()
        assertEquals("Action", row.name)
        assertFalse(row.isHorizontalImages)
        assertEquals(30, row.list.size)
        assertTrue(first.hasNext)
        val dune = row.list[0] as MovieSearchResponse
        assertEquals("Dune (2021)", dune.name)
        assertEquals("iptv://${p.id}/movie/2001", dune.url)
        assertEquals("http://img.example/p1.jpg", dune.posterUrl)
        assertEquals(2021, dune.year)
        assertEquals("Blade Runner 2049", row.list[2].name)
        assertNull((row.list[2] as MovieSearchResponse).year)
        assertEquals(6.5, dune.score!!.toDouble(10), 1e-6)

        // page 2 goes on with the same row; after the last title there is nothing
        val second = api.getMainPage(2, MainPageRequest("Action", "row", false))!!
        assertEquals(40, second.items.single().list.size)
        assertEquals(40, second.items.single().list.map { it.url }.toSet().size)
        assertEquals("Film 70", second.items.single().list.last().name)
        // both pages together hold each of the 70 titles once
        assertEquals(70, (row.list + second.items.single().list).map { it.url }.toSet().size)
        assertFalse(second.hasNext)
        val third = api.getMainPage(3, MainPageRequest("Action", "row", false))!!
        assertTrue(third.items.single().list.isEmpty())
        assertFalse(third.hasNext)

        val drama = api.getMainPage(1, MainPageRequest("Drama", "row", false))!!
        assertEquals(25, drama.items.single().list.size)
        assertFalse(drama.hasNext)
        assertEquals("Film 71", drama.items.single().list.first().name)
        assertEquals("iptv://${p.id}/movie/2071", drama.items.single().list.first().url)

        // before the list is here, a source still answers a mixed Home with a few stand-ins instead of nothing
        val cold = IptvApi("cold-playlist", "Cold · Movies", IptvSection.Movies)
        assertEquals(listOf("first", "second", "third", "others"), cold.mainPage.map { it.name })
        assertEquals(listOf("list:first", "list:second", "list:third", "list:others"), cold.mainPage.map { it.data })

        // "also show rows from" asks one entry at a time; the row is answered once the list has come
        val mixed = IptvApi(p.id, p.name + " · Movies", IptvSection.Movies)
        val secondRow = mixed.getMainPage(1, MainPageRequest("second", "list:second", false))!!
        assertEquals("Action", secondRow.items.single().name)
        assertEquals(30, secondRow.items.single().list.size)
        assertTrue(secondRow.hasNext)
        // a stand-in entry that says more follows: page 2 of the same entry goes on with the same row, and page 3 is its empty end
        val secondPage = mixed.getMainPage(2, MainPageRequest("second", "list:second", false))!!
        assertEquals("Action", secondPage.items.single().name)
        assertEquals(40, secondPage.items.single().list.size)
        assertEquals("Film 70", secondPage.items.single().list.last().name)
        assertFalse(secondPage.hasNext)
        val secondEnd = mixed.getMainPage(3, MainPageRequest("second", "list:second", false))!!
        assertTrue(secondEnd.items.single().list.isEmpty())
        assertFalse(secondEnd.hasNext)
        val thirdRow = mixed.getMainPage(1, MainPageRequest("third", "list:third", false))!!
        assertEquals("Drama", thirdRow.items.single().name)
        assertEquals(25, thirdRow.items.single().list.size)
        assertFalse(thirdRow.hasNext)
        val others = mixed.getMainPage(1, MainPageRequest("others", "list:others", false))!!
        assertEquals(listOf("Other"), others.items.map { it.name })
        assertEquals(5, others.items.single().list.size)
        assertFalse(others.hasNext)

        // search looks at every title in the list
        assertEquals(listOf("Dune (2021)", "Dune Part Two"), api.search("dune").map { it.name })
        assertEquals("iptv://${p.id}/movie/2001", api.search("dune").first().url)
        assertEquals(listOf("Dune Part Two"), api.search("  PART   dune ").map { it.name })
        assertEquals(97, api.search("film").size)
        assertTrue(api.search("").isEmpty())
        assertTrue(api.search("zzzz").isEmpty())

        // rows and search come from the list on disk: no request for them
        val hits = panel.hits.size
        api.getMainPage(1, MainPageRequest("Action", "row", false))!!
        api.getMainPage(2, MainPageRequest("Action", "row", false))!!
        api.search("dune")
        api.mainPage
        assertEquals(hits, panel.hits.size, "rows and search must not ask the provider again")
        assertTrue(panel.hits.none { it.query["action"] == "get_vod_streams" && it.query["category_id"] != null })

        // the title page: what the provider says about the film, with the list as a fallback for the rest
        val r = api.load("iptv://${p.id}/movie/2001") as MovieLoadResponse
        assertEquals("Dune (2021)", r.name)
        assertEquals("iptv://${p.id}/movie/2001", r.url)
        assertEquals("iptv-${p.id}-movie-2001", r.uniqueUrl)
        assertEquals("iptv://${p.id}/movie/2001.mkv", r.dataUrl)
        assertEquals("http://img.example/dune.jpg", r.posterUrl)
        assertEquals("http://img.example/dune-b.jpg", r.backgroundPosterUrl)
        assertEquals("A mythic journey.", r.plot)
        assertEquals(2021, r.year)
        assertEquals(7.8, r.score!!.toDouble(10), 1e-6)
        assertEquals(listOf("Science Fiction", "Adventure"), r.tags)
        assertEquals(156, r.duration)
        assertEquals(listOf("Timothée Chalamet", "Rebecca Ferguson"), r.actors?.map { it.actor?.name })
        assertTrue(r.syncData.values.any { "438631" in it }, r.syncData.toString())
        assertEquals("https://www.youtube.com/watch?v=n9xhJrPXop4", r.trailers.firstOrNull()?.extractorUrl)
        // the engine may hand the address with the source's own prefix in front
        val again = api.load("${api.mainUrl}/iptv://${p.id}/movie/2001") as MovieLoadResponse
        assertEquals(r.uniqueUrl, again.uniqueUrl)
        assertEquals(r.dataUrl, again.dataUrl)

        // playing a film: the real address is built now, with the login encoded in the path
        val link = linksOf(api, r.dataUrl)
        assertEquals("http://127.0.0.1:${panel.port}/movie/${panel.user}/${panel.pass}/2001.mkv", link.url)
        assertEquals(ExtractorLinkType.VIDEO, link.type)
        assertFalse(link.url.contains("iptv://"))
        assertEquals(IptvPlaylists.USER_AGENT, link.headers["User-Agent"])
        // the extension follows the title; an id the list does not know falls back to mp4
        assertEquals("http://127.0.0.1:${panel.port}/movie/${panel.user}/${panel.pass}/2085.mkv", linksOf(api, "iptv://${p.id}/movie/2085.mkv").url)
        assertEquals("http://127.0.0.1:${panel.port}/movie/${panel.user}/${panel.pass}/7777.mp4", linksOf(api, "iptv://${p.id}/movie/7777").url)

        // a film the provider says nothing about still opens with what the list knows
        val plain = api.load("iptv://${p.id}/movie/2085") as MovieLoadResponse
        assertEquals("Film 85", plain.name)
        assertEquals("http://img.example/p85.jpg", plain.posterUrl)
        assertEquals("iptv://${p.id}/movie/2085.mkv", plain.dataUrl)
        // an id that is nowhere is explained, not a crash
        assertFailsWith<ErrorLoadingException> { api.load("iptv://${p.id}/movie/999999") }
    }

    @Test
    fun seriesSourceShowsSeasonsAndEpisodes() = runBlocking<Unit> {
        val s = signInNew(name = "Series TV")
        val p = s.playlist
        list(p, XtreamKind.Series)
        val api = IptvApi(p.id, p.name + " · Series", IptvSection.Series)

        assertEquals(listOf("Recently added", "Drama Series"), api.mainPage.map { it.name })
        val page = api.getMainPage(1, MainPageRequest("Drama Series", "row", false))!!
        assertEquals(30, page.items.single().list.size)
        assertTrue(page.hasNext)
        val dark = page.items.single().list.first()
        assertTrue(dark is TvSeriesSearchResponse)
        assertEquals("Dark", dark.name)
        assertEquals("iptv://${p.id}/series/3001", dark.url)
        assertEquals("http://img.example/s3001.jpg", dark.posterUrl)
        val second = api.getMainPage(2, MainPageRequest("Drama Series", "row", false))!!
        assertEquals(10, second.items.single().list.size)
        assertFalse(second.hasNext)
        assertEquals(listOf("Dark"), api.search("dark").map { it.name })
        assertEquals(39, api.search("show").size)

        val r = api.load("iptv://${p.id}/series/3001") as TvSeriesLoadResponse
        assertEquals("Dark", r.name)
        assertEquals("iptv://${p.id}/series/3001", r.url)
        assertEquals("iptv-${p.id}-series-3001", r.uniqueUrl)
        assertEquals("http://img.example/dark.jpg", r.posterUrl)
        assertEquals("http://img.example/dark-b.jpg", r.backgroundPosterUrl)
        assertEquals("A family saga", r.plot)
        assertEquals(2017, r.year)
        assertEquals(8.7, r.score!!.toDouble(10), 1e-6)
        assertEquals(listOf("Drama", "Mystery"), r.tags)
        assertEquals(50, r.duration)
        assertEquals(listOf("Louis Hofmann", "Lisa Vicari"), r.actors?.map { it.actor?.name })
        assertTrue(r.syncData.values.any { "70523" in it }, r.syncData.toString())
        assertEquals("https://www.youtube.com/watch?v=abc12345678", r.trailers.firstOrNull()?.extractorUrl)

        // the page shows "Episode 1" itself when the provider only sent a number
        assertEquals(listOf("Secrets", "Lies", null), r.episodes.map { it.name })
        assertEquals(listOf(1, 1, 2), r.episodes.map { it.season })
        assertEquals(listOf(1, 2, 1), r.episodes.map { it.episode })
        assertEquals(listOf("iptv://${p.id}/episode/4001.mkv", "iptv://${p.id}/episode/4002.mp4", "iptv://${p.id}/episode/4003.mp4"), r.episodes.map { it.data })
        assertEquals("http://img.example/e1.jpg", r.episodes[0].posterUrl)
        assertEquals("Pilot", r.episodes[0].description)
        assertEquals(51, r.episodes[0].runTime)
        assertEquals(49, r.episodes[1].runTime)
        assertEquals(8.1, r.episodes[0].score!!.toDouble(10), 1e-6)
        assertNotNull(r.episodes[0].date)
        assertNull(r.episodes[2].date)
        // episodes play as episodes: in the series folder, with the episode's own extension
        assertEquals("http://127.0.0.1:${panel.port}/series/${panel.user}/${panel.pass}/4001.mkv", linksOf(api, r.episodes[0].data).url)
        assertEquals("http://127.0.0.1:${panel.port}/series/${panel.user}/${panel.pass}/4002.mp4", linksOf(api, r.episodes[1].data).url)

        // a series the provider says nothing about still opens with what the list knows
        val plain = api.load("iptv://${p.id}/series/3005") as TvSeriesLoadResponse
        assertEquals("Show 5", plain.name)
        assertEquals("http://img.example/s3005.jpg", plain.posterUrl)
        assertTrue(plain.episodes.isEmpty())
    }

    @Test
    fun liveChannelsShowWhatsOnAndRevealTheLoginOnlyWhenPlayed() = runBlocking<Unit> {
        val s = signInNew(name = "Live TV")
        val p = s.playlist
        val api = IptvApi(p.id, p.name, IptvSection.Live)

        // channels are kept as internal addresses, without the login
        val channels = Channels.of(p)
        assertEquals(listOf("News 24", "Sport One", "Uncategorised", "News Extra"), channels.map { it.name })
        assertTrue(channels.none { it.url.contains(panel.pass) || it.url.contains(panel.user) }, channels.joinToString { it.url })
        val news = channels[0]
        assertEquals("iptv://${p.id}/live/101", news.url)
        assertEquals("News", news.group)
        assertEquals("http://img.example/logo.png", news.logo)
        assertEquals("news24", news.tvgId)
        assertEquals(7, news.archiveDays)
        assertEquals(0, channels[1].archiveDays)
        assertEquals("Channels", channels[2].group)
        assertEquals("News", channels[3].group)
        assertEquals(IptvAddress("${p.id}", "live", "101", null), IptvAddress.parse(news.url))

        // rows are the groups in the provider's order, laid out wide, one page of 30 at a time
        assertEquals(listOf("News", "Sports", "Channels"), api.mainPage.map { it.name })
        val row = api.getMainPage(1, MainPageRequest("News", "row", false))!!
        assertTrue(row.items.single().isHorizontalImages)
        assertEquals(listOf("News 24", "News Extra"), row.items.single().list.map { it.name })
        assertFalse(row.hasNext)
        val card = row.items.single().list[0]
        assertTrue(card is LiveSearchResponse)
        assertEquals("iptv://${p.id}/live/101", card.url)
        assertEquals("http://img.example/logo.png", card.posterUrl)
        assertNull(row.items.single().list[1].posterUrl)

        // search by name or group
        assertEquals(listOf("News 24", "News Extra"), api.search("new").map { it.name })
        assertEquals(listOf("Sport One"), api.search("sports").map { it.name })
        assertTrue(api.search("").isEmpty())

        // the channel page: what is on now and next, decoded from the base64 the panel sends
        val r = api.load("iptv://${p.id}/live/101") as LiveStreamLoadResponse
        assertEquals("News 24", r.name)
        assertEquals("iptv-${p.id}-live-101", r.uniqueUrl)
        assertEquals("iptv://${p.id}/live/101", r.url)
        assertEquals(listOf("News"), r.tags)
        assertEquals("http://img.example/logo.png", r.posterUrl)
        val plot = r.plot.orEmpty()
        assertTrue(plot.contains("Now · Evening News (until "), plot)
        assertTrue(plot.contains("Main bulletin"), plot)
        assertTrue(plot.contains("Late Show"), plot)

        // an address saved by an earlier version has the login in it: it still opens the same channel and keeps its number
        val old = "http://127.0.0.1:${panel.port}/live/${panel.user}/${panel.pass}/101.m3u8"
        val oldR = api.load(old) as LiveStreamLoadResponse
        assertEquals(old, oldR.uniqueUrl)
        assertEquals("iptv://${p.id}/live/101", oldR.url)
        assertEquals("News 24", oldR.name)
        assertTrue(oldR.plot.orEmpty().contains("Evening News"))

        // a channel saved before under its real address keeps that number when it is opened by bookmark or favourite
        val oldKey = "http://127.0.0.1:${panel.port}/live/${panel.user}/${panel.pass}/102.m3u8"
        val oldId = oldKey.replace("/", "").hashCode()
        DataStoreHelper.setResultWatchState(oldId, WatchType.WATCHING.internalId)
        try {
            val bookmarked = api.load("iptv://${p.id}/live/102") as LiveStreamLoadResponse
            assertEquals(oldKey, bookmarked.uniqueUrl)
            assertEquals("iptv://${p.id}/live/102", bookmarked.url)
            // and a channel with nothing saved gets the new stable number
            val fresh = api.load("iptv://${p.id}/live/104") as LiveStreamLoadResponse
            assertEquals("iptv-${p.id}-live-104", fresh.uniqueUrl)
        } finally {
            DataStoreHelper.setResultWatchState(oldId, WatchType.NONE.internalId)
        }

        // playing opens the provider's live address with the login, as HLS when the login allows it
        val link = linksOf(api, r.dataUrl)
        assertEquals("http://127.0.0.1:${panel.port}/live/${panel.user}/${panel.pass}/101.m3u8", link.url)
        assertEquals(ExtractorLinkType.M3U8, link.type)
        assertEquals("http://127.0.0.1:${panel.port}/live/${panel.user}/${panel.pass}/102.m3u8", linksOf(api, "iptv://${p.id}/live/102").url)
        // playing the old address data works too
        assertEquals(link.url, linksOf(api, "iptv://${p.id}/live/101").url)

        // the guide data a guide screen reads: groups, and a page of channels with their programmes for a time window
        assertEquals(listOf("News", "Sports", "Channels"), TvGuide.groups(p.id))
        val now = System.currentTimeMillis()
        val lines = TvGuide.lines(p.id, "News", now - 3_600_000, now + 3_600_000)
        assertEquals(listOf("News 24", "News Extra"), lines.map { it.channel.name })
        assertEquals(listOf("Evening News", "Late Show"), lines[0].shows.map { it.title })
        assertTrue(lines[0].shows.all { it.stop > now - 3_600_000 && it.start < now + 3_600_000 })
        assertTrue(lines[1].shows.isEmpty())
        assertEquals(listOf("Sport One"), TvGuide.lines(p.id, "Sports", now, now + 3_600_000).map { it.channel.name })
        assertEquals(listOf("News 24", "Sport One"), TvGuide.lines(p.id, null, now, now + 3_600_000, offset = 0, limit = 2).map { it.channel.name })
        assertEquals(listOf("Uncategorised", "News Extra"), TvGuide.lines(p.id, null, now, now + 3_600_000, offset = 2, limit = 2).map { it.channel.name })
    }

    @Test
    fun liveFallsBackToTsWhenTheLoginCannotUseM3u8() = runBlocking<Unit> {
        formats = """["ts"]"""
        val s = signInNew(name = "TS TV")
        val p = s.playlist
        assertEquals(listOf("ts"), p.account?.formats)
        val api = IptvApi(p.id, p.name, IptvSection.Live)
        val r = api.load("iptv://${p.id}/live/101") as LiveStreamLoadResponse
        val link = linksOf(api, r.dataUrl)
        assertEquals("http://127.0.0.1:${panel.port}/live/${panel.user}/${panel.pass}/101.ts", link.url)
        assertEquals(ExtractorLinkType.VIDEO, link.type)
    }

    @Test
    fun signInExplainsWhatWentWrongWithoutShowingTheLogin() = runBlocking<Unit> {
        // asked through the playlists: a login that is not on the panel is refused and not saved
        val wrong = IptvPlaylists.signIn(panel.base, "someUser", "SomeSecret99")
        val wrongError = wrong.exceptionOrNull() as XtreamException
        assertEquals(XtreamProblem.WrongLogin, wrongError.problem)
        assertFalse(wrongError.message.orEmpty().contains("SomeSecret99"), wrongError.message)
        assertFalse(wrongError.message.orEmpty().contains("someUser"), wrongError.message)
        assertTrue(IptvPlaylists.playlists.none { it.user == "someUser" })

        val probe = IptvPlaylist("err-1", "Err", panel.base, panel.user, panel.pass)
        suspend fun problemOf(answer: (FakePanel.Hit) -> Pair<Int, String>, server: String = panel.base): XtreamException {
            panel.answer = answer
            val e = assertFailsWith<XtreamException> { Xtream.account(probe.copy(url = server)) }
            assertFalse(e.message.orEmpty().contains(panel.pass), e.message)
            assertFalse(e.message.orEmpty().contains(panel.user), e.message)
            return e
        }
        assertEquals(XtreamProblem.WrongLogin, problemOf({ 401 to "{}" }).problem)
        val refused = problemOf({ 403 to "" })
        assertEquals(XtreamProblem.Refused, refused.problem)
        assertTrue(refused.message.orEmpty().contains("refused"), refused.message)
        assertEquals(XtreamProblem.NotXtream, problemOf({ 404 to "" }).problem)
        assertEquals(XtreamProblem.NotXtream, problemOf({ 200 to "<html><body>Welcome to nginx</body></html>" }).problem)
        assertEquals(XtreamProblem.NotXtream, problemOf({ 200 to """{"hello":"world"}""" }).problem)
        assertEquals(XtreamProblem.ServerError, problemOf({ 500 to "" }).problem)
        assertEquals(XtreamProblem.ServerError, problemOf({ 503 to "" }).problem)
        assertEquals(XtreamProblem.ServerError, problemOf({ 502 to "bad gateway" }).problem)
        val banned = problemOf({ 200 to """{"user_info":{"status":"Banned","auth":1}}""" })
        assertEquals(XtreamProblem.Banned, banned.problem)
        val expired = problemOf({ 200 to """{"user_info":{"status":"Active","auth":1,"exp_date":"1600000000"}}""" })
        assertEquals(XtreamProblem.Expired, expired.problem)
        assertTrue(expired.message.orEmpty().contains("ended on"), expired.message)
        assertEquals(XtreamProblem.Disabled, problemOf({ 200 to """{"user_info":{"status":"Disabled","auth":1}}""" }).problem)

        // a port nobody listens on
        val free = ServerSocket(0).use { it.localPort }
        val down = problemOf({ 500 to "" }, server = "http://127.0.0.1:$free")
        assertEquals(XtreamProblem.Unreachable, down.problem)
        assertTrue(down.message.orEmpty().contains("127.0.0.1"), down.message)
    }

    @Test
    fun bareAddressUsesHttpsOnlyAndNeverSendsTheLoginInPlaintext() = runBlocking<Unit> {
        // a listener that records what really arrives on the wire, then hangs up: it speaks no TLS and no HTTP
        val listener = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val seen = java.io.ByteArrayOutputStream()
        val accepted = java.util.concurrent.atomic.AtomicInteger(0)
        val thread = Thread {
            while (!listener.isClosed) {
                val s = runCatching { listener.accept() }.getOrNull() ?: break
                accepted.incrementAndGet()
                runCatching {
                    s.soTimeout = 1000
                    val buf = ByteArray(4096)
                    val n = s.getInputStream().read(buf)
                    if (n > 0) synchronized(seen) { seen.write(buf, 0, n) }
                }
                runCatching { s.close() }
            }
        }.apply { isDaemon = true; start() }
        try {
            val port = listener.localPort
            val r = withJdkTls { IptvPlaylists.signIn("127.0.0.1:$port", "aliceUser", "SuperSecret99") }
            val e = r.exceptionOrNull()
            assertTrue(e is XtreamException, e.toString())
            e as XtreamException
            assertTrue(e.problem == XtreamProblem.Unreachable || e.problem == XtreamProblem.NotXtream, e.problem.name)
            // the message guides to an explicit http:// and holds no login
            assertTrue(e.message.orEmpty().contains("Only https:// was tried"), e.message)
            assertTrue(e.message.orEmpty().contains("start the server address with http://"), e.message)
            assertFalse(e.message.orEmpty().contains("SuperSecret99"), e.message)
            assertFalse(e.message.orEmpty().contains("aliceUser"), e.message)
            // nothing was saved, and the first thing on the wire was a TLS handshake, never an HTTP request with the login
            assertTrue(IptvPlaylists.playlists.none { it.user == "aliceUser" })
            withTimeout(5_000) { while (accepted.get() == 0) delay(10) }
            Thread.sleep(100)
            val bytes = synchronized(seen) { seen.toByteArray() }
            assertTrue(bytes.size >= 2, "the listener saw ${bytes.size} bytes")
            assertEquals(0x16, bytes[0].toInt() and 0xFF, "first byte on the wire")
            assertEquals(0x03, bytes[1].toInt() and 0xFF, "second byte on the wire")
            val text = String(bytes, Charsets.ISO_8859_1)
            assertFalse(text.contains("SuperSecret99"), "the password was sent in plain text")
            assertFalse(text.contains("aliceUser"), "the user name was sent in plain text")
            assertFalse(text.contains("GET ") || text.contains("POST "), "an HTTP request was sent in plain text")
        } finally {
            runCatching { listener.close() }
            thread.join(2_000)
        }

        // the same provider that only speaks http is still usable by typing http:// - and the login says it is unencrypted
        val plain = IptvPlaylists.signIn("http://127.0.0.1:${panel.port}", panel.user, panel.pass, wantedName = "Plain HTTP")
        val s = plain.getOrThrow()
        added += s.playlist.id
        assertEquals("http://127.0.0.1:${panel.port}", s.playlist.url)
        assertEquals(4, s.channels)
        assertTrue(XtreamLogin.read("http://127.0.0.1:${panel.port}", panel.user, panel.pass)!!.unencrypted)
    }

    @Test
    fun aBareAddressIsRefusedWhenHttpsFailsWithoutTryingThePlainHttpPanel() = runBlocking<Unit> {
        // the fake panel speaks plain HTTP only: a bare host means https:// and fails against it
        val r = withJdkTls { IptvPlaylists.signIn("127.0.0.1:${panel.port}", panel.user, panel.pass, wantedName = "Bare") }
        val e = r.exceptionOrNull()
        assertTrue(e is XtreamException, e.toString())
        e as XtreamException
        assertTrue(e.problem == XtreamProblem.Unreachable || e.problem == XtreamProblem.NotXtream, e.problem.name)
        assertTrue(e.message.orEmpty().contains("start the server address with http://"), e.message)
        assertFalse(e.message.orEmpty().contains(panel.pass), e.message)
        // no plain HTTP request reached the panel: the login never travelled unencrypted
        assertTrue(panel.hits.none { it.query["username"] != null || it.query["password"] != null }, panel.hits.toString())
        assertTrue(panel.hits.isEmpty(), panel.hits.toString())
        assertTrue(IptvPlaylists.playlists.none { it.name == "Bare" })

        // an explicit http:// to the same panel works and is saved as typed
        val ok = signInNew(name = "Explicit HTTP", server = "http://127.0.0.1:${panel.port}")
        assertEquals("http://127.0.0.1:${panel.port}", ok.playlist.url)
        assertEquals(4, ok.channels)
    }

    @Test
    fun savedExplicitHttpAddressIsKeptOnRefresh() = runBlocking<Unit> {
        val s = signInNew(name = "Saved HTTP")
        val p = s.playlist
        assertEquals("http://127.0.0.1:${panel.port}", p.url)
        // Refresh asks again with the saved address, as typed before: nothing is silently switched to https or the other way round
        val refreshed = IptvPlaylists.refresh(p.id).getOrThrow()
        assertEquals(p.id, refreshed.playlist.id)
        assertEquals("http://127.0.0.1:${panel.port}", refreshed.playlist.url)
        assertEquals(4, refreshed.channels)
        // and playing still uses the saved explicit address
        val api = IptvApi(p.id, p.name, IptvSection.Live)
        val live = api.load("iptv://${p.id}/live/101") as LiveStreamLoadResponse
        assertEquals("http://127.0.0.1:${panel.port}/live/${panel.user}/${panel.pass}/101.m3u8", linksOf(api, live.dataUrl).url)
    }

    @Test
    fun xtreamLinksAreKeptOffTheClipboardWhileOrdinaryLinksStayCopyable() = runBlocking<Unit> {
        val s = signInNew(name = "Copy TV")
        val p = s.playlist
        val liveUrl = "http://127.0.0.1:${panel.port}/live/${panel.user}/${panel.pass}/101.m3u8"
        val movieUrl = "http://127.0.0.1:${panel.port}/movie/${panel.user}/${panel.pass}/2001.mkv"
        // by the address alone (what the player's sources list and the link picker copy)
        assertTrue(IptvPlaylists.isXtreamLink(null, liveUrl))
        assertTrue(IptvPlaylists.isXtreamLink("Some other provider", movieUrl))
        assertTrue(IptvPlaylists.isXtreamLink(null, "http://tv.example.com:8080/${panel.user}/${panel.pass}/101"))
        // by the source it was played from, even for data that does not look like an address at all
        assertTrue(IptvPlaylists.isXtreamLink(p.name, "http://127.0.0.1:${panel.port}/live/${panel.user}/${panel.pass}/abc-def.m3u8"))
        assertTrue(IptvPlaylists.isXtreamLink(p.name + " · Movies", "http://127.0.0.1:${panel.port}/anything/at/all"))
        assertTrue(IptvPlaylists.isXtreamLink(p.name + " · Series", "http://127.0.0.1:${panel.port}/series/${panel.user}/${panel.pass}/4001.mkv"))
        // the links themselves that are played are recognised too
        val api = IptvApi(p.id, p.name, IptvSection.Live)
        val live = api.load("iptv://${p.id}/live/101") as LiveStreamLoadResponse
        val link = linksOf(api, live.dataUrl)
        assertTrue(IptvPlaylists.isXtreamLink(link.source, link.url))

        // ordinary links of other sources stay copyable, even shapes that only look a little like a panel's
        assertFalse(IptvPlaylists.isXtreamLink("Some extension", "https://cdn.example/videos/hd/123.mp4"))
        assertFalse(IptvPlaylists.isXtreamLink("Some extension", "https://cdn.example/live/index.m3u8"))
        assertFalse(IptvPlaylists.isXtreamLink("Some extension", "https://example.com/series/breaking-bad/season-1/episode-1.m3u8"))
        assertFalse(IptvPlaylists.isXtreamLink("Some extension", "https://example.com/watch?v=abc123"))
        assertFalse(IptvPlaylists.isXtreamLink("Some extension", "https://example.com/series/breaking-bad/season-1/3"))
        assertFalse(IptvPlaylists.isXtreamLink("Some extension", "http://192.168.1.10:8000/media/films/12.mp4"))
        assertFalse(IptvPlaylists.isXtreamLink(null, "magnet:?xt=urn:btih:0123456789abcdef"))
        // an M3U playlist is not an Xtream login: its channel links are copied as before
        val m3u = File.createTempFile("copy-test", ".m3u")
        try {
            m3u.writeText("#EXTM3U\n#EXTINF:-1,Plain\nhttps://cdn.example/news/index.m3u8\n")
            val addedM3u = IptvPlaylists.add(m3u.absolutePath, "Plain M3U").getOrThrow().first
            added += addedM3u.id
            assertFalse(IptvPlaylists.isXtreamLink(addedM3u.name, "https://cdn.example/news/index.m3u8"))
        } finally {
            m3u.delete()
        }
    }

    @Test
    fun theSameLoginIsNotAddedTwiceAndRemovingItTakesItsSourcesAway() = runBlocking<Unit> {
        val s = signInNew(name = "Once")
        val p = s.playlist
        list(p, XtreamKind.Movies)
        val again = IptvPlaylists.signIn(panel.base + "/", panel.user, panel.pass)
        assertTrue(again.isFailure)
        assertTrue(again.exceptionOrNull()!!.message.orEmpty().contains("already added"), again.exceptionOrNull()!!.message)
        val bare = IptvPlaylists.signIn("127.0.0.1:${panel.port}", panel.user, panel.pass)
        assertTrue(bare.isFailure)
        assertEquals(1, IptvPlaylists.playlists.count { it.id == p.id })

        val folder = File(XtreamLists.root(), p.id)
        assertTrue(folder.exists())
        IptvPlaylists.remove(p.id)
        added -= p.id
        assertNull(IptvPlaylists.find(p.id))
        // its sources are taken off Home and its list on disk is removed (both behind the scenes)
        withTimeout(5_000) { while (APIHolder.apis.any { it is IptvApi && it.playlistId == p.id } || folder.exists()) delay(20) }
        assertTrue(APIHolder.apis.none { it is IptvApi && it.playlistId == p.id })
        assertFalse(folder.exists())
        // and the same login can be added again
        val back = signInNew(name = "Once Again")
        assertEquals(4, back.channels)
    }

    @Test
    fun aLoginWithOnlyMoviesAndSeriesHasNoEmptyLiveSource() = runBlocking<Unit> {
        liveEmpty = true
        val s = signInNew(name = "VOD Only")
        val p = s.playlist
        assertEquals(0, s.channels)
        assertEquals(2, s.movies)
        assertEquals(1, s.series)
        assertEquals(false, p.live)
        assertEquals(true, p.movies)
        assertEquals(listOf(IptvSection.Movies, IptvSection.Series), IptvPlaylists.sectionsOf(p))
        val names = APIHolder.apis.filterIsInstance<IptvApi>().filter { it.playlistId == p.id }.map { it.name }.toSet()
        assertEquals(setOf("VOD Only · Movies", "VOD Only · Series"), names)
        assertEquals("2 movie categories, 1 series category", s.found())
        // a film of that login still opens
        list(p, XtreamKind.Movies)
        val api = IptvApi(p.id, p.name + " · Movies", IptvSection.Movies)
        assertEquals("Dune (2021)", (api.load("iptv://${p.id}/movie/2001") as MovieLoadResponse).name)
    }

    @Test
    fun aLoginWithNothingToOfferIsRefused() = runBlocking<Unit> {
        liveEmpty = true
        moviesEmpty = true
        seriesEmpty = true
        val r = IptvPlaylists.signIn(panel.base, panel.user, panel.pass, wantedName = "Empty")
        val e = r.exceptionOrNull()
        assertTrue(e is IllegalStateException, e.toString())
        assertTrue(e!!.message.orEmpty().contains("no channels, movies or series"), e.message)
        assertTrue(IptvPlaylists.playlists.none { it.name == "Empty" })
        assertTrue(APIHolder.apis.none { it is IptvApi && it.name == "Empty" })
    }

    @Test
    fun editingThePasswordKeepsIdNameBookmarksAndHistory() = runBlocking<Unit> {
        val s = signInNew(name = "Editable")
        val p = s.playlist
        list(p, XtreamKind.Movies)
        val api = IptvApi(p.id, p.name + " · Movies", IptvSection.Movies)
        val before = api.load("iptv://${p.id}/movie/2001") as MovieLoadResponse
        val listBefore = XtreamLists.peek(p.id, XtreamKind.Movies)
        assertNotNull(listBefore)

        // the provider changes the password: the old one no longer works, and saying so shows neither the login nor the password
        panel.pass = "newSecret42"
        val bad = IptvPlaylists.signIn(panel.base, panel.user, "wrongSecret1", editing = p.id)
        val badError = bad.exceptionOrNull() as XtreamException
        assertEquals(XtreamProblem.WrongLogin, badError.problem)
        assertFalse(badError.message.orEmpty().contains("wrongSecret1"))
        assertFalse(badError.message.orEmpty().contains(panel.user))
        // the old login is still kept untouched, so the person can try again
        assertEquals(s.playlist, IptvPlaylists.find(p.id))

        // Edit: the same id and name, whatever name is sent; the old page keeps its number and plays with the new password
        val streamsBefore = panel.hits.count { it.query["action"] == "get_vod_streams" || it.query["action"] == "get_series" }
        val edited = IptvPlaylists.signIn(panel.base, panel.user, panel.pass, wantedName = "Ignored", editing = p.id).getOrThrow()
        assertEquals(p.id, edited.playlist.id)
        assertEquals(p.name, edited.playlist.name)
        assertEquals(1, IptvPlaylists.playlists.count { it.id == p.id })
        // the same provider and user have the same films: the list already read is not fetched again for a new password
        assertEquals(listBefore, XtreamLists.peek(p.id, XtreamKind.Movies))
        assertEquals(streamsBefore, panel.hits.count { it.query["action"] == "get_vod_streams" || it.query["action"] == "get_series" })
        val after = api.load("iptv://${p.id}/movie/2001") as MovieLoadResponse
        assertEquals(before.uniqueUrl, after.uniqueUrl)
        assertEquals(before.dataUrl, after.dataUrl)
        assertEquals(before.url, after.url)
        val link = linksOf(api, after.dataUrl)
        assertEquals("http://127.0.0.1:${panel.port}/movie/${panel.user}/newSecret42/2001.mkv", link.url)
        // the sources keep their names, and playing live asks the server again with the new password
        val live = IptvApi(p.id, p.name, IptvSection.Live)
        val liveR = live.load("iptv://${p.id}/live/101") as LiveStreamLoadResponse
        assertEquals("http://127.0.0.1:${panel.port}/live/${panel.user}/newSecret42/101.m3u8", linksOf(live, liveR.dataUrl).url)
    }

    @Test
    fun oldSavedPlaylistsLoadAndOldLoginsAskTheServerWhenPlayed() = runBlocking<Unit> {
        val json = """[
            {"id":"old-x","name":"Old Xtream","url":"http://tv.example.com:8080","user":"u1","pass":"p1","enabled":true,"someOldField":1},
            {"id":"old-m","name":"Old M3U","url":"https://example.com/list.m3u"},
            {"name":"Broken, no id"},
            42,
            "text",
            {"id":"new-x","name":"New Xtream","url":"https://tv.example.com","user":"u2","pass":"p2","enabled":false,"live":true,"movies":false,"series":true,"account":{"status":"Active","expires":1893456000000,"active":1,"max":2,"formats":["m3u8"]}}
        ]"""
        val list = IptvPlaylists.read(json)
        assertEquals(listOf("old-x", "old-m", "new-x"), list.map { it.id })

        val oldX = list[0]
        assertTrue(oldX.xtream)
        assertEquals("Old Xtream", oldX.name)
        assertEquals(null, oldX.account)
        assertEquals(null, oldX.live)
        assertEquals(null, oldX.movies)
        assertEquals(null, oldX.series)
        // a login saved before films and series existed offers all three until the server says otherwise; an M3U list only its channels
        assertEquals(listOf(IptvSection.Live, IptvSection.Movies, IptvSection.Series), IptvPlaylists.sectionsOf(oldX))
        assertEquals(listOf(IptvSection.Live), IptvPlaylists.sectionsOf(list[1]))
        assertFalse(oldX.toJson().toString().contains("account"))
        assertFalse(oldX.toJson().toString().contains("movies"))
        assertFalse(oldX.toString().contains("p1"), oldX.toString())
        assertFalse(oldX.toString().contains("u1"), oldX.toString())

        val newX = list[2]
        assertFalse(newX.enabled)
        assertEquals(true, newX.live)
        assertEquals(false, newX.movies)
        assertEquals(true, newX.series)
        assertEquals(1893456000000L, newX.account?.expires)
        assertEquals(listOf("m3u8"), newX.account?.formats)
        assertEquals(listOf(IptvSection.Live, IptvSection.Series), IptvPlaylists.sectionsOf(newX))
        // saved again and read back, nothing is lost
        assertEquals(newX, IptvPlaylist.fromJson(JSONObject(newX.toJson().toString())))
        assertEquals(oldX, IptvPlaylist.fromJson(JSONObject(oldX.toJson().toString())))

        // a login from before asks the server about its login and stream formats the first time a channel is played
        formats = """["ts"]"""
        val legacy = oldX.copy(id = "old-live-1", name = "Legacy", url = panel.base, user = panel.user, pass = panel.pass)
        IptvPlaylists.playlists.add(legacy)
        added += legacy.id
        val api = IptvApi(legacy.id, legacy.name, IptvSection.Live)
        val link = linksOf(api, "iptv://${legacy.id}/live/101")
        assertEquals("http://127.0.0.1:${panel.port}/live/${panel.user}/${panel.pass}/101.ts", link.url)
        assertEquals(listOf("ts"), IptvPlaylists.find(legacy.id)?.account?.formats)
        // a channel of it opened by its old address with the login in it still opens
        val oldAddress = "http://127.0.0.1:${panel.port}/live/${panel.user}/${panel.pass}/102.m3u8"
        val r = api.load(oldAddress) as LiveStreamLoadResponse
        assertEquals(oldAddress, r.uniqueUrl)
        assertTrue(r.name.isNotBlank())
    }

    @Test
    fun atMostTwoRequestsAtOncePerLogin() = runBlocking<Unit> {
        val base = panel.answer
        panel.answer = { hit ->
            if (hit.query["action"] == "get_vod_info") {
                Thread.sleep(120)
                base(hit)
            } else base(hit)
        }
        val p = IptvPlaylist("gate-1", "Gate", panel.base, panel.user, panel.pass)
        val results = (1..6).map { i -> async(Dispatchers.IO) { Xtream.tree(p, mapOf("action" to "get_vod_info", "vod_id" to "$i")) } }.awaitAll()
        assertEquals(6, results.size)
        assertEquals(6, panel.hits.count { it.query["action"] == "get_vod_info" })
        assertTrue(panel.maxConcurrent.get() in 1..2, "the panel saw ${panel.maxConcurrent.get()} requests at once")
    }

    @Test
    fun staleListIsShownAtOnceAndRenewedBehindIt() = runBlocking<Unit> {
        val s = signInNew(name = "Stale TV", prefetch = false)
        val p = s.playlist
        // a list read a day and a bit ago: still shown at once, read again in the background
        val oldAt = System.currentTimeMillis() - 25 * 3_600_000L
        val folder = File(XtreamLists.root(), p.id).apply { mkdirs() }
        val oldFile = File(folder, "Movies-$oldAt.list")
        XtreamCatalog.write(oldFile, XtreamKind.Movies, listOf("1" to "Action"), oldAt) { emit ->
            emit(mapOf("stream_id" to "1", "name" to "Old Film", "category_id" to "1", "container_extension" to "mkv"))
        }
        val first = withTimeout(5_000) { XtreamLists.of(p, XtreamKind.Movies) }
        assertEquals(1, first.total)
        assertEquals("Old Film", first.page("Action", 1).single().name)
        assertEquals(oldAt, first.at)
        // behind it, the list is read again from the server and replaces the old one
        withTimeout(15_000) { while (XtreamLists.peek(p.id, XtreamKind.Movies)?.total != 100) delay(25) }
        assertEquals(100, XtreamLists.peek(p.id, XtreamKind.Movies)?.total)
        // the stale file is cleaned up once the new one is in place
        withTimeout(5_000) { while (oldFile.exists()) delay(25) }
        val files = folder.listFiles().orEmpty().filter { it.name.startsWith("Movies-") && it.name.endsWith(".list") }
        assertEquals(1, files.size)
        assertTrue(files.single().name != oldFile.name)
    }

    @Test
    fun aListTooLongForTheServerIsReadCategoryByCategory() = runBlocking<Unit> {
        val base = panel.answer
        panel.answer = { hit ->
            if (hit.query["action"] == "get_vod_streams") {
                when (hit.query["category_id"]) {
                    null -> 500 to ""
                    "1" -> 200 to """[{"stream_id":"5001","name":"Cat One A","category_id":"1","container_extension":"mkv"},{"stream_id":"5002","name":"Cat One B","category_id":"1","container_extension":"mp4"}]"""
                    "10" -> 200 to """[{"stream_id":"5003","name":"Cat Ten","category_id":"10","container_extension":"mkv"}]"""
                    else -> 200 to "[]"
                }
            } else base(hit)
        }
        val s = signInNew(name = "By Category", prefetch = false)
        val cat = withTimeout(15_000) { XtreamLists.refresh(s.playlist, XtreamKind.Movies).await() }
        assertEquals(3, cat.total)
        assertEquals(listOf("Action", "Drama"), cat.rows.map { it.name })
        assertEquals(listOf("Cat One A", "Cat One B"), cat.page("Action", 1).map { it.name })
        assertEquals(listOf("Cat Ten"), cat.page("Drama", 1).map { it.name })
        // the fallback asked for each category, one at a time, never the whole list twice
        assertEquals(1, panel.hits.count { it.query["action"] == "get_vod_streams" && it.query["category_id"] == null })
        assertEquals(2, panel.hits.count { it.query["action"] == "get_vod_streams" && it.query["category_id"] != null })
    }

    @Test
    fun aTitleThatCannotBeOpenedIsExplainedSafely() = runBlocking<Unit> {
        val s = signInNew(name = "Errors TV")
        val p = s.playlist
        list(p, XtreamKind.Movies)
        val base = panel.answer
        panel.answer = { hit -> if (hit.query["action"] == "get_vod_info") 401 to "{}" else base(hit) }
        val api = IptvApi(p.id, p.name + " · Movies", IptvSection.Movies)
        val e = assertFailsWith<XtreamException> { api.load("iptv://${p.id}/movie/2001") }
        assertEquals(XtreamProblem.WrongLogin, e.problem)
        assertFalse(e.message.orEmpty().contains(panel.pass), e.message)
        assertFalse(e.message.orEmpty().contains(panel.user), e.message)
        // a server that breaks on a title page does not leave it blank: what the list knows is shown and it still plays
        panel.answer = { hit -> if (hit.query["action"] == "get_vod_info") 500 to "" else base(hit) }
        val r = api.load("iptv://${p.id}/movie/2001") as MovieLoadResponse
        assertEquals("Dune (2021)", r.name)
        assertEquals("http://img.example/p1.jpg", r.posterUrl)
        assertEquals("iptv://${p.id}/movie/2001.mkv", r.dataUrl)
    }

    /** Finding 9: the real Home path for a cold source, end to end: stand-in rows, then the next page of the row that says it has more */
    @Test
    fun standInRowsPageOnAndLeadIntoTheRealRows() = runBlocking<Unit> {
        // a login whose list is not read yet (as after a restart): mainPage shows the four stand-ins
        val s = signInNew(name = "Cold Home", prefetch = false)
        val p = s.playlist
        val home = IptvApi(p.id, p.name + " · Movies", IptvSection.Movies)
        assertEquals(listOf("first", "second", "third", "others"), home.mainPage.map { it.name })
        assertEquals(listOf("list:first", "list:second", "list:third", "list:others"), home.mainPage.map { it.data })
        val entries = home.mainPage.toList()

        // page 1 of each stand-in is what Home fetches when the source is picked
        val rows = LinkedHashMap<String, Pair<List<SearchResponse>, Boolean>>()
        for (entry in entries) {
            val answer = home.getMainPage(1, MainPageRequest(entry.name, entry.data, entry.horizontalImages))!!
            for (row in answer.items) rows[row.name] = row.list to answer.hasNext
        }
        assertEquals(listOf("Recently added", "Action", "Drama", "Other"), rows.keys.toList())
        // the list has come: mainPage now names the real rows, with the plain data Home asks the next pages with
        assertEquals(listOf("Recently added", "Action", "Drama", "Other"), home.mainPage.map { it.name })
        assertEquals(setOf("row"), home.mainPage.map { it.data }.toSet())

        val (actionFirst, actionMore) = rows.getValue("Action")
        assertEquals(30, actionFirst.size)
        assertTrue(actionMore)
        // Home keeps the page it loaded (one) and expands by the row's name: the place in mainPage, then page 2 of that row
        val index = home.mainPage.indexOfFirst { it.name == "Action" }
        assertTrue(index >= 0)
        val data = home.mainPage[index]
        val actionNext = home.getMainPage(2, MainPageRequest(data.name, data.data, data.horizontalImages))!!
        assertEquals("Action", actionNext.items.single().name)
        assertEquals(40, actionNext.items.single().list.size)
        assertFalse(actionNext.hasNext)
        assertEquals(70, (actionFirst + actionNext.items.single().list).map { it.url }.toSet().size)
        // a row with no more says so on page 1
        assertFalse(rows.getValue("Drama").second)
        assertEquals(25, rows.getValue("Drama").first.size)
        assertEquals(5, rows.getValue("Recently added").first.size)

        // and a stand-in entry that was asked for its next page directly keeps answering the same row (the list was built by then)
        val again = home.getMainPage(2, MainPageRequest("second", "list:second", false))!!
        assertEquals("Action", again.items.single().name)
        assertEquals(40, again.items.single().list.size)
        assertFalse(again.hasNext)
        // the series list of the same login has not been read yet either: its cold source pages the same way
        val seriesApi = IptvApi(p.id, p.name + " · Series", IptvSection.Series)
        assertEquals(listOf("first", "second", "third", "others"), seriesApi.mainPage.map { it.name })
        val stand = seriesApi.getMainPage(1, MainPageRequest("second", "list:second", false))!!
        assertEquals("Drama Series", stand.items.single().name)
        assertEquals(30, stand.items.single().list.size)
        assertTrue(stand.hasNext)
        val standNext = seriesApi.getMainPage(2, MainPageRequest("second", "list:second", false))!!
        assertEquals("Drama Series", standNext.items.single().name)
        assertEquals(10, standNext.items.single().list.size)
        assertFalse(standNext.hasNext)
    }

    // ------------------------------------------------------------------ regressions from the static review of 98c9e990

    /**
     * Redirects of an Xtream request: same-scheme on the same host are followed, another host and too many are refused. (The https:// to
     * http:// refusal is decided by the same rule, Xtream.redirectTarget / redirectRefusal, tested in XtreamRedirectTest.)
     */
    @Test
    fun redirectsOfXtreamRequestsStayOnTheSameHostAndScheme() = runBlocking<Unit> {
        val probe = IptvPlaylist("redir-1", "Redir", panel.base, panel.user, panel.pass)
        val baseAnswer = panel.answer
        try {
            // a same-scheme redirect on the same host (as an http panel that moved its api folder answers) is followed
            panel.answer = { hit ->
                when (hit.path) {
                    "/player_api.php" -> 302 to ""
                    "/moved/player_api.php" -> baseAnswer(FakePanel.Hit("/player_api.php", hit.query, hit.userAgent))
                    else -> baseAnswer(hit)
                }
            }
            panel.location = { hit -> if (hit.path == "/player_api.php") "/moved/player_api.php?username=${panel.user}&password=${panel.pass}" else null }
            val account = Xtream.account(probe)
            assertEquals("Active", account.status)
            assertEquals(2, account.max)
            val paths = panel.hits.map { it.path }
            assertEquals(listOf("/player_api.php", "/moved/player_api.php"), paths)
            // every request still names the panel and carries the player user agent
            assertTrue(panel.hits.all { it.userAgent == IptvPlaylists.USER_AGENT })
            assertTrue(panel.hits[1].query["username"] == panel.user && panel.hits[1].query["password"] == panel.pass)

            // another host: the login is not handed to it (the fake "other host" here is localhost)
            panel.hits.clear()
            panel.answer = { 302 to "" }
            panel.location = { "http://localhost:${panel.port}/player_api.php?username=${panel.user}&password=${panel.pass}" }
            val elsewhere = assertFailsWith<XtreamException> { Xtream.account(probe) }
            assertEquals(XtreamProblem.UnsafeRedirect, elsewhere.problem)
            assertTrue(elsewhere.message.orEmpty().contains("another host (localhost)"), elsewhere.message)
            assertFalse(elsewhere.message.orEmpty().contains(panel.pass))
            assertEquals(listOf("/player_api.php"), panel.hits.map { it.path }, "the other host was not asked")

            // a redirect loop is stopped after a few hops, not followed for ever
            panel.hits.clear()
            panel.location = { "/player_api.php?username=${panel.user}&password=${panel.pass}" }
            val loop = assertFailsWith<XtreamException> { Xtream.account(probe) }
            assertEquals(XtreamProblem.ServerError, loop.problem)
            assertTrue(loop.message.orEmpty().contains("too many times"), loop.message)
            assertEquals(6, panel.hits.size)

            // a redirect without a usable target is "not an Xtream server", not a crash
            panel.hits.clear()
            panel.location = { null }
            assertEquals(XtreamProblem.NotXtream, assertFailsWith<XtreamException> { Xtream.account(probe) }.problem)
            panel.location = { "ftp://127.0.0.1/file" }
            assertEquals(XtreamProblem.NotXtream, assertFailsWith<XtreamException> { Xtream.account(probe) }.problem)
        } finally {
            panel.answer = baseAnswer
            panel.location = { null }
        }
    }

    /** Finding 1: editing a login is password-only; an address of another login or of another kind is never loaded or played by a source */
    @Test
    fun editingIsPasswordOnlyAndAddressesOfOtherSourcesAreRefused() = runBlocking<Unit> {
        val other = FakePanel()
        other.answer = { hit -> answer(hit) }
        try {
            val s = signInNew(name = "Fixed")
            val p = s.playlist
            list(p, XtreamKind.Movies); list(p, XtreamKind.Series)
            val otherUrl = "http://127.0.0.1:${other.port}"

            // another server is refused for an edit; the login keeps everything it had
            val movedServer = IptvPlaylists.signIn(otherUrl, panel.user, panel.pass, editing = p.id)
            val e1 = movedServer.exceptionOrNull()
            assertTrue(e1 is IllegalStateException, e1.toString())
            assertTrue(e1!!.message.orEmpty().contains("Only the password can be changed"), e1.message)
            assertEquals(p, IptvPlaylists.find(p.id))
            // another user name is refused too
            val movedUser = IptvPlaylists.signIn(panel.base, "someoneElse", panel.pass, editing = p.id)
            val e2 = movedUser.exceptionOrNull()
            assertTrue(e2 is IllegalStateException, e2.toString())
            assertTrue(e2!!.message.orEmpty().contains("new login"), e2.message)
            assertEquals(p, IptvPlaylists.find(p.id))
            // and neither attempt asked the server anything about the login
            assertTrue(panel.hits.none { it.query["username"] == "someoneElse" })

            // a second login on the other panel: another server with other titles
            val q = IptvPlaylists.signIn(otherUrl, panel.user, panel.pass, wantedName = "Other TV", prefetch = false).getOrThrow()
            added += q.playlist.id
            val qp = q.playlist
            val live = IptvApi(p.id, p.name, IptvSection.Live)
            val movies = IptvApi(p.id, p.name + " · Movies", IptvSection.Movies)
            val series = IptvApi(p.id, p.name + " · Series", IptvSection.Series)
            // a title page of another login, or of another kind, is refused instead of being loaded with this login
            assertFailsWith<ErrorLoadingException> { movies.load("iptv://${qp.id}/movie/2001") }
            assertFailsWith<ErrorLoadingException> { movies.load("iptv://${p.id}/series/3001") }
            assertFailsWith<ErrorLoadingException> { series.load("iptv://${p.id}/movie/2001") }
            assertFailsWith<ErrorLoadingException> { live.load("iptv://${p.id}/movie/2001") }
            assertFailsWith<ErrorLoadingException> { live.load("iptv://${qp.id}/live/101") }
            // the right source of the right login still works
            assertEquals("Dune (2021)", (movies.load("iptv://${p.id}/movie/2001") as MovieLoadResponse).name)
            assertEquals("Dark", (series.load("iptv://${p.id}/series/3001") as TvSeriesLoadResponse).name)

            // playback: wrong kind or wrong owner is not played
            val links = ArrayList<ExtractorLink>()
            val cb: (ExtractorLink) -> Unit = { links += it }
            assertFalse(series.loadLinks("iptv://${p.id}/movie/2001.mkv", false, {}, cb))
            assertFalse(movies.loadLinks("iptv://${p.id}/episode/4001.mkv", false, {}, cb))
            assertFalse(live.loadLinks("iptv://${p.id}/movie/2001.mkv", false, {}, cb))
            assertFalse(movies.loadLinks("iptv://${qp.id}/movie/2001.mkv", false, {}, cb))
            assertFalse(live.loadLinks("iptv://${qp.id}/live/101", false, {}, cb))
            assertTrue(links.isEmpty())
            assertTrue(movies.loadLinks("iptv://${p.id}/movie/2001.mkv", false, {}, cb))
            assertTrue(series.loadLinks("iptv://${p.id}/episode/4001.mkv", false, {}, cb))
            assertEquals(2, links.size)

            // an address of an earlier version (login in the path): only for a live channel, only on this login's own server and address
            val ownOld = "http://127.0.0.1:${panel.port}/live/${panel.user}/${panel.pass}/101.m3u8"
            val foreignOld = "http://127.0.0.1:${other.port}/live/${panel.user}/${panel.pass}/101.m3u8"
            val elsewhere = "http://elsewhere.example:8080/live/${panel.user}/${panel.pass}/101.m3u8"
            assertFailsWith<ErrorLoadingException> { live.load(foreignOld) }
            assertFailsWith<ErrorLoadingException> { live.load(elsewhere) }
            assertFailsWith<ErrorLoadingException> { movies.load(ownOld) }
            assertEquals(ownOld, (live.load(ownOld) as LiveStreamLoadResponse).uniqueUrl)

            // data saved by an earlier version: channel JSON with the real address; played with today's password, only by the live source, only on
            // this login's server
            val oldChannelJson = IptvChannel("News 24", ownOld, null, "News", null, emptyMap()).toJson()
            val foreignJson = IptvChannel("News 24", foreignOld, null, "News", null, emptyMap()).toJson()
            assertFalse(movies.loadLinks(oldChannelJson, false, {}, cb))
            assertFalse(live.loadLinks(foreignJson, false, {}, cb))
            assertFalse(live.loadLinks(IptvChannel("News 24", elsewhere, null, "News", null, emptyMap()).toJson(), false, {}, cb))
            val before = links.size
            assertTrue(live.loadLinks(oldChannelJson, false, {}, cb))
            assertEquals(ownOld, links[before].url)
            // the old address of the other login's source would not even be accepted by the other login's live source when it is not its own
            val otherLive = IptvApi(qp.id, qp.name, IptvSection.Live)
            assertTrue(otherLive.loadLinks(oldChannelJson, false, {}, cb).not())
        } finally {
            other.close()
        }
    }

    /** Finding 2: a sign-in or edit that fails leaves the working login, its channels and its account exactly as they were */
    @Test
    fun aFailedEditLeavesTheWorkingLoginChannelsAndAccountAlone() = runBlocking<Unit> {
        val s = signInNew(name = "Steady", prefetch = false)
        val p = s.playlist
        assertEquals(4, Channels.of(p).size)
        val channelCalls = panel.hits.count { it.query["action"] == "get_live_streams" }

        // the provider changes the password; a sign-in with a wrong one fails
        panel.pass = "newSecret42"
        val bad = IptvPlaylists.signIn(panel.base, panel.user, "wrongSecret1", editing = p.id)
        assertEquals(XtreamProblem.WrongLogin, (bad.exceptionOrNull() as XtreamException).problem)
        // the old login is still the one shown, with the channels already here and no new channel request (the failed probe was kept aside)
        assertEquals(p, IptvPlaylists.find(p.id))
        assertEquals(4, Channels.of(p).size)
        assertEquals(channelCalls, panel.hits.count { it.query["action"] == "get_live_streams" })
        val live = IptvApi(p.id, p.name, IptvSection.Live)
        val r = live.load("iptv://${p.id}/live/101") as LiveStreamLoadResponse
        val oldLink = linksOf(live, r.dataUrl)
        assertTrue(oldLink.url.contains("/iptvpass/"), oldLink.url)

        // the right new password is put in place together with the channels read with it
        val ok = IptvPlaylists.signIn(panel.base, panel.user, panel.pass, editing = p.id, prefetch = false).getOrThrow()
        val now = IptvPlaylists.find(p.id)!!
        assertEquals(ok.playlist, now)
        assertEquals("newSecret42", now.pass)
        assertEquals(4, Channels.of(now).size)
        val r2 = live.load("iptv://${p.id}/live/101") as LiveStreamLoadResponse
        assertTrue(linksOf(live, r2.dataUrl).url.contains("/newSecret42/"))
        // and the guide page came with the new login
        assertTrue(r2.plot.orEmpty().contains("Evening News"), r2.plot)
        assertEquals(p.id, now.id); assertEquals(p.name, now.name)
    }

    /** Finding 2: a list read that is still on its way when the playlist is removed or edited never lands */
    @Test
    fun aReadStillOnItsWayDoesNotLandAfterRemovalOrEdit() = runBlocking<Unit> {
        val base = panel.answer
        try {
            // --- removed while the list is being read
            val s = signInNew(name = "Gone Soon", prefetch = false)
            val p = s.playlist
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            panel.answer = { hit ->
                if (hit.query["action"] == "get_vod_streams" && hit.query["category_id"] == null) {
                    entered.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    base(hit)
                } else base(hit)
            }
            val job = XtreamLists.refresh(p, XtreamKind.Movies)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val folder = File(XtreamLists.root(), p.id)
            IptvPlaylists.remove(p.id)
            added -= p.id
            release.countDown()
            val outcome = runCatching { withTimeout(10_000) { job.await() } }
            assertTrue(outcome.isFailure, "a read for a removed playlist must not give a catalogue: $outcome")
            withTimeout(5_000) { while (folder.exists()) delay(20) }
            assertNull(XtreamLists.peek(p.id, XtreamKind.Movies))
            assertNull(IptvPlaylists.find(p.id))
            assertFalse(folder.exists(), "the stale read left files behind")

            // --- password edited while the list is being read: the read of the old revision is stopped and its file never becomes the list
            val s2 = signInNew(name = "Race", prefetch = false)
            val p2 = s2.playlist
            val entered2 = java.util.concurrent.CountDownLatch(1)
            val release2 = java.util.concurrent.CountDownLatch(1)
            panel.answer = { hit ->
                if (hit.query["action"] == "get_vod_streams" && hit.query["category_id"] == null) {
                    entered2.countDown()
                    release2.await(10, TimeUnit.SECONDS)
                    base(hit)
                } else base(hit)
            }
            val oldJob = XtreamLists.refresh(p2, XtreamKind.Movies)
            assertTrue(entered2.await(5, TimeUnit.SECONDS))
            panel.answer = base
            val oldRev = IptvPlaylists.revision(p2.id)
            panel.pass = "newSecret42"
            val edited = IptvPlaylists.signIn(panel.base, panel.user, panel.pass, editing = p2.id, prefetch = false).getOrThrow()
            assertTrue(IptvPlaylists.revision(p2.id) > oldRev)
            release2.countDown()
            val oldOutcome = runCatching { withTimeout(10_000) { oldJob.await() } }
            assertTrue(oldOutcome.isFailure, "a read of the old revision must not give a catalogue: $oldOutcome")
            // the stopped read starts again for the new revision (it was already being read, so this is not a prefetch), with the new password
            val newRev = IptvPlaylists.revision(p2.id)
            val fresh = withTimeout(15_000) {
                var cat: XtreamCatalog? = null
                while (true) {
                    val c = XtreamLists.peek(p2.id, XtreamKind.Movies)
                    if (c != null && c.rev == newRev && XtreamLists.progress.isEmpty()) { cat = c; break }
                    delay(25)
                }
                cat!!
            }
            assertEquals(100, fresh.total)
            assertEquals(newRev, fresh.rev)
            // only one list file is there, from the new revision, and the read that used the new password is the one that produced it
            val folder2 = File(XtreamLists.root(), p2.id)
            val files = folder2.listFiles().orEmpty().filter { it.name.startsWith("Movies-") && it.name.endsWith(".list") }
            assertEquals(1, files.size)
            assertEquals(1, panel.hits.count { it.query["action"] == "get_vod_streams" && it.query["category_id"] == null && it.query["password"] == "newSecret42" })
            // a later read for the new revision works and is the one shown
            val refreshed = withTimeout(15_000) { XtreamLists.refresh(edited.playlist, XtreamKind.Movies).await() }
            assertEquals(100, refreshed.total)
            assertEquals(refreshed, XtreamLists.peek(p2.id, XtreamKind.Movies))
        } finally {
            panel.answer = base
        }
    }

    /** Finding 2: offers and account updates that answer a revision before an edit do not touch the login as it is now */
    @Test
    fun lateOffersAndAccountUpdatesOfAnOldRevisionAreDropped() = runBlocking<Unit> {
        val s = signInNew(name = "Meta", prefetch = false)
        val p = s.playlist
        val oldRev = IptvPlaylists.revision(p.id)
        panel.pass = "newSecret42"
        val edited = IptvPlaylists.signIn(panel.base, panel.user, panel.pass, editing = p.id, prefetch = false).getOrThrow().playlist
        val newRev = IptvPlaylists.revision(p.id)
        assertTrue(newRev > oldRev)
        val staleAccount = XtreamAccount("Expired", 1L, 9, 9, emptyList())
        IptvPlaylists.offers(p.id, XtreamKind.Movies, false, oldRev)
        IptvPlaylists.updateAccount(p.id, staleAccount, oldRev)
        assertEquals(true, IptvPlaylists.find(p.id)?.movies)
        assertEquals(edited.account, IptvPlaylists.find(p.id)?.account)
        // while answers for the current revision are taken
        IptvPlaylists.offers(p.id, XtreamKind.Movies, false, newRev)
        IptvPlaylists.updateAccount(p.id, staleAccount, newRev)
        assertEquals(false, IptvPlaylists.find(p.id)?.movies)
        assertEquals(staleAccount, IptvPlaylists.find(p.id)?.account)
        // the login itself still has its identity, server, user name and name
        assertEquals(p.id, edited.id); assertEquals(p.name, edited.name); assertEquals(p.url, edited.url); assertEquals(p.user, edited.user)
    }

    /** Finding 3: Refresh reads both lists again; a failed read keeps them, an empty answer clears them and their source */
    @Test
    fun refreshReadsBothListsAgainAndKeepsOrClearsThemByTheAnswer() = runBlocking<Unit> {
        val base = panel.answer
        val s = signInNew(name = "Forced")
        val p = s.playlist
        assertEquals(100, list(p, XtreamKind.Movies).total)
        assertEquals(40, list(p, XtreamKind.Series).total)
        fun streamCalls() = panel.hits.count { it.query["action"] == "get_vod_streams" && it.query["category_id"] == null }
        fun seriesCalls() = panel.hits.count { it.query["action"] == "get_series" && it.query["category_id"] == null }
        assertEquals(1, streamCalls()); assertEquals(1, seriesCalls())
        val folder = File(XtreamLists.root(), p.id)
        fun moviesFiles() = folder.listFiles().orEmpty().filter { it.name.startsWith("Movies-") && it.name.endsWith(".list") }

        try {
            // Refresh: both lists are read again even though they are already here
            val refreshed = IptvPlaylists.refresh(p.id).getOrThrow()
            assertEquals(p.id, refreshed.playlist.id)
            withTimeout(15_000) { while (streamCalls() < 2 || seriesCalls() < 2 || XtreamLists.progress.isNotEmpty()) delay(25) }
            assertEquals(2, streamCalls()); assertEquals(2, seriesCalls())
            assertEquals(100, XtreamLists.peek(p.id, XtreamKind.Movies)?.total)
            assertEquals(40, XtreamLists.peek(p.id, XtreamKind.Series)?.total)

            // a failed refresh keeps the lists that were here, on disk and in memory
            panel.answer = { hit -> if (hit.query["action"] == "get_vod_streams" || hit.query["action"] == "get_series") 500 to "" else base(hit) }
            IptvPlaylists.refresh(p.id).getOrThrow()
            withTimeout(15_000) { while (streamCalls() < 3 || seriesCalls() < 3 || XtreamLists.progress.isNotEmpty()) delay(25) }
            val kept = XtreamLists.peek(p.id, XtreamKind.Movies)
            assertEquals(100, kept?.total)
            assertEquals(30, kept?.page("Action", 1)?.size)
            assertEquals(1, moviesFiles().size)
            assertEquals(40, XtreamLists.peek(p.id, XtreamKind.Series)?.total)
            assertEquals(true, IptvPlaylists.find(p.id)?.movies)

            // an empty answer is the server saying there are none: the titles read before go, and the film source with them
            panel.answer = { hit -> if (hit.query["action"] == "get_vod_streams") 200 to "[]" else base(hit) }
            IptvPlaylists.refresh(p.id).getOrThrow()
            withTimeout(15_000) {
                while (XtreamLists.peek(p.id, XtreamKind.Movies) != null || moviesFiles().isNotEmpty() || IptvPlaylists.find(p.id)?.movies != false) delay(25)
            }
            assertNull(XtreamLists.peek(p.id, XtreamKind.Movies))
            assertTrue(moviesFiles().isEmpty(), moviesFiles().joinToString { it.name })
            assertEquals(false, IptvPlaylists.find(p.id)?.movies)
            assertEquals(40, XtreamLists.peek(p.id, XtreamKind.Series)?.total)
            withTimeout(5_000) { while (APIHolder.apis.any { it is IptvApi && it.playlistId == p.id && it.section == IptvSection.Movies }) delay(25) }

            // and when a film list comes back on Refresh, the film source comes back with it
            panel.answer = base
            IptvPlaylists.refresh(p.id).getOrThrow()
            withTimeout(15_000) { while (XtreamLists.peek(p.id, XtreamKind.Movies)?.total != 100 || IptvPlaylists.find(p.id)?.movies != true) delay(25) }
            withTimeout(5_000) { while (APIHolder.apis.none { it is IptvApi && it.playlistId == p.id && it.section == IptvSection.Movies }) delay(25) }
            assertEquals(40, XtreamLists.peek(p.id, XtreamKind.Series)?.total)
        } finally {
            panel.answer = base
        }
    }

    /** Finding 4: the category-by-category fallback needs every category; a partial answer never replaces a good list */
    @Test
    fun theCategoryFallbackIsAllOrNothingAndNeverReplacesAGoodListWithAPartialOne() = runBlocking<Unit> {
        val base = panel.answer
        fun handler(cat1: Pair<Int, String>, cat10: Pair<Int, String>): (FakePanel.Hit) -> Pair<Int, String> = { hit ->
            if (hit.query["action"] == "get_vod_streams") {
                when (hit.query["category_id"]) {
                    null -> 500 to ""
                    "1" -> cat1
                    "10" -> cat10
                    else -> 200 to "[]"
                }
            } else base(hit)
        }
        val two = 200 to """[{"stream_id":"5001","name":"Cat One A","category_id":"1","container_extension":"mkv"},{"stream_id":"5002","name":"Cat One B","category_id":"1","container_extension":"mp4"}]"""
        val one = 200 to """[{"stream_id":"5003","name":"Cat Ten","category_id":"10","container_extension":"mkv"}]"""
        try {
            // the whole list fails, the first category answers and the second fails: nothing is published and nothing is left on disk
            panel.answer = handler(two, 500 to "")
            val s = signInNew(name = "Partial", prefetch = false)
            val p = s.playlist
            val folder = File(XtreamLists.root(), p.id)
            fun lists() = folder.listFiles().orEmpty().filter { it.name.endsWith(".list") }
            val failed = runCatching { withTimeout(15_000) { XtreamLists.refresh(p, XtreamKind.Movies).await() } }
            assertTrue(failed.isFailure)
            assertEquals(XtreamProblem.ServerError, (failed.exceptionOrNull() as XtreamException).problem)
            assertNull(XtreamLists.peek(p.id, XtreamKind.Movies))
            assertTrue(lists().isEmpty(), lists().joinToString { it.name })
            assertEquals(2, panel.hits.count { it.query["action"] == "get_vod_streams" && it.query["category_id"] != null })

            // the first category is empty and the second fails: still a failed read, not a partial "one title" catalogue
            panel.answer = handler(200 to "[]", 500 to "")
            assertTrue(runCatching { withTimeout(15_000) { XtreamLists.refresh(p, XtreamKind.Movies).await() } }.isFailure)
            assertNull(XtreamLists.peek(p.id, XtreamKind.Movies))
            assertTrue(lists().isEmpty())

            // the first category is empty and the second answers: that is a complete answer, and there is the catalogue of the second category
            panel.answer = handler(200 to "[]", one)
            val emptyFirst = withTimeout(15_000) { XtreamLists.refresh(p, XtreamKind.Movies).await() }
            assertEquals(1, emptyFirst.total)
            assertEquals(listOf("Drama"), emptyFirst.rows.map { it.name })
            assertEquals(listOf("Cat Ten"), emptyFirst.page("Drama", 1).map { it.name })
            assertTrue(emptyFirst.page("Action", 1).isEmpty())

            // a good list stays when the next read only gets part of it
            panel.answer = base
            val good = withTimeout(15_000) { XtreamLists.refresh(p, XtreamKind.Movies).await() }
            assertEquals(100, good.total)
            panel.answer = handler(two, 500 to "")
            assertTrue(runCatching { withTimeout(15_000) { XtreamLists.refresh(p, XtreamKind.Movies).await() } }.isFailure)
            val kept = XtreamLists.peek(p.id, XtreamKind.Movies)
            assertEquals(100, kept?.total)
            assertEquals(30, kept?.page("Action", 1)?.size)
            assertEquals(1, lists().size)
        } finally {
            panel.answer = base
        }
    }

    /** Finding 5: a reader that still holds the catalogue of a renewed list goes on reading from the list that took its place */
    @Test
    fun readersOfAnOldCatalogueKeepReadingAfterItWasRenewedAndRetired() = runBlocking<Unit> {
        val s = signInNew(name = "Renewed")
        val p = s.playlist
        val old = list(p, XtreamKind.Movies)
        assertEquals(30, old.page("Action", 1).size)
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val reader = Thread {
            try {
                var n = 0
                while (!stop.get() && n < 20_000) {
                    val items = old.page("Action", 1)
                    if (items.size != 30) throw IllegalStateException("page of the old handle had ${items.size} titles")
                    if (old.find("2001")?.name != "Dune (2021)") throw IllegalStateException("find on the old handle failed")
                    n++
                }
            } catch (t: Throwable) {
                errors += t
            }
        }.apply { isDaemon = true; start() }
        repeat(2) {
            val before = XtreamLists.peek(p.id, XtreamKind.Movies)
            IptvPlaylists.refresh(p.id).getOrThrow()
            withTimeout(15_000) { while (XtreamLists.peek(p.id, XtreamKind.Movies) === before || XtreamLists.progress.isNotEmpty()) delay(10) }
            val now = XtreamLists.peek(p.id, XtreamKind.Movies)
            assertTrue(now != null && now !== old)
        }
        stop.set(true)
        reader.join(10_000)
        assertTrue(errors.isEmpty(), errors.joinToString { it.toString() })
        // the old handle still serves pages, here from the list that took over
        assertEquals(30, old.page("Action", 1).size)
        assertEquals(40, old.page("Action", 2).size)
        assertEquals("Dune (2021)", old.find("2001")?.name)
        assertEquals(listOf("Dune (2021)", "Dune Part Two"), old.search("dune", 10).map { it.name })
        // only the newest file is kept; a file that was still held open is deleted on a later try
        val folder = File(XtreamLists.root(), p.id)
        withTimeout(8_000) {
            while (true) {
                XtreamLists.of(p, XtreamKind.Movies)
                val files = folder.listFiles().orEmpty().count { it.name.startsWith("Movies-") && it.name.endsWith(".list") }
                if (files <= 1) break
                delay(50)
            }
        }
        assertTrue(folder.listFiles().orEmpty().any { it.name.startsWith("Movies-") && it.name.endsWith(".list") })
    }

    /** Finding 8: after a password change a channel saved under the old address keeps its number, without the old password being stored */
    @Test
    fun aPasswordChangeKeepsTheNumberOldLiveBookmarksWereSavedUnder() = runBlocking<Unit> {
        val s = signInNew(name = "Rotate", prefetch = false)
        val p = s.playlist
        val oldPass = panel.pass
        val oldUrl = "http://127.0.0.1:${panel.port}/live/${panel.user}/$oldPass/102.m3u8"
        val oldId = oldUrl.replace("/", "").hashCode()
        DataStoreHelper.setResultWatchState(oldId, WatchType.WATCHING.internalId)
        try {
            panel.pass = "newSecret42"
            val edited = IptvPlaylists.signIn(panel.base, panel.user, panel.pass, editing = p.id, prefetch = false).getOrThrow().playlist
            // only what is needed to work out the old number is kept with the login: the hash prefix and extensions, no old password, no old address
            assertEquals(1, edited.legacyLive.size)
            assertTrue(oldId in edited.legacyLive.single().numbers("102"))
            assertTrue(oldId !in edited.legacyLive.single().numbers("101"))
            val json = edited.toJson().toString()
            assertFalse(json.contains(oldPass), "the old password was kept")
            assertFalse(json.contains(oldUrl), "the old address was kept")
            assertEquals(edited, IptvPlaylist.fromJson(JSONObject(json)))

            val api = IptvApi(p.id, p.name, IptvSection.Live)
            val r = api.load("iptv://${p.id}/live/102") as LiveStreamLoadResponse
            assertEquals("iptv://${p.id}/live/102", r.url)
            assertEquals(oldId, r.uniqueUrl.replace("/", "").hashCode())
            assertFalse(r.uniqueUrl.contains(oldPass), r.uniqueUrl)
            // the old address itself still opens the same channel with the same number
            val oldR = api.load(oldUrl) as LiveStreamLoadResponse
            assertEquals(oldId, oldR.uniqueUrl.replace("/", "").hashCode())
            // and it plays with the new password
            assertEquals("http://127.0.0.1:${panel.port}/live/${panel.user}/newSecret42/102.m3u8", linksOf(api, r.dataUrl).url)
            // a channel nothing was saved for gets the plain key and no old number
            val fresh = api.load("iptv://${p.id}/live/101") as LiveStreamLoadResponse
            assertEquals("iptv-${p.id}-live-101", fresh.uniqueUrl)

            // a second password change keeps the number
            val middlePass = panel.pass
            panel.pass = "thirdSecret77"
            val again = IptvPlaylists.signIn(panel.base, panel.user, panel.pass, editing = p.id, prefetch = false).getOrThrow().playlist
            assertEquals(2, again.legacyLive.size)
            assertTrue(again.legacyLive.any { oldId in it.numbers("102") })
            assertTrue(again.legacyLive.none { oldId in it.numbers("101") })
            val json2 = again.toJson().toString()
            assertFalse(json2.contains(oldPass)); assertFalse(json2.contains(middlePass))
            val liveNow = IptvApi(p.id, p.name, IptvSection.Live)
            val r2 = liveNow.load("iptv://${p.id}/live/102") as LiveStreamLoadResponse
            assertEquals(oldId, r2.uniqueUrl.replace("/", "").hashCode())
            assertEquals("http://127.0.0.1:${panel.port}/live/${panel.user}/thirdSecret77/102.m3u8", linksOf(liveNow, r2.dataUrl).url)
        } finally {
            panel.pass = oldPass
            DataStoreHelper.setResultWatchState(oldId, WatchType.NONE.internalId)
        }
    }

    /** Findings 6 and 7: saved episode ids follow the stream id when the provider renumbers or adds episodes; stream_id-only episodes are read */
    @Test
    fun episodeIdentityFollowsTheStreamIdWhenTheProviderRenumbersOrAddsEpisodes() = runBlocking<Unit> {
        val s = signInNew(name = "Episodes")
        val p = s.playlist
        list(p, XtreamKind.Series)
        val api = IptvApi(p.id, p.name + " · Series", IptvSection.Series)
        val first = api.load("iptv://${p.id}/series/3001") as TvSeriesLoadResponse
        fun ids(r: TvSeriesLoadResponse) = r.episodes.associate { ep ->
            val stream = IptvAddress.parse(ep.data)!!.id
            stream to IptvIds.episodeId(ep.data)
        }
        val before = ids(first)
        assertEquals(setOf("4001", "4002", "4003"), before.keys)
        assertEquals(3, before.values.toSet().size)
        assertEquals(listOf(1, 1, 2), first.episodes.map { it.season })
        assertEquals(listOf(1, 2, 1), first.episodes.map { it.episode })

        // the provider adds an episode at the front and reorders: the displayed numbers of the old episodes move...
        val base = panel.answer
        try {
            panel.answer = { hit ->
                if (hit.query["action"] == "get_series_info" && hit.query["series_id"] == "3001") 200 to """{
                    "info":{"name":"Dark","cover":"http://img.example/dark.jpg"},
                    "episodes":{"1":[
                        {"id":"4009","episode_num":1,"title":"New First","container_extension":"mkv"},
                        {"id":"4001","episode_num":2,"title":"Secrets","container_extension":"mkv"},
                        {"id":"4002","episode_num":3,"title":"Lies","container_extension":"mp4"}
                    ],"2":[{"id":"4003","episode_num":1,"title":"Episode 1","info":[]}]}}""" else base(hit)
            }
            val second = api.load("iptv://${p.id}/series/3001") as TvSeriesLoadResponse
            val after = ids(second)
            assertEquals(listOf(1, 2, 3, 1), second.episodes.map { it.episode })
            assertEquals(listOf("4009", "4001", "4002", "4003"), second.episodes.map { IptvAddress.parse(it.data)!!.id })
            // ...but every episode keeps the saved id of its stream, so progress and Continue Watching stay with the right episode
            for (stream in listOf("4001", "4002", "4003")) assertEquals(before[stream], after[stream], "stream $stream moved to another saved id")
            assertEquals(4, after.values.toSet().size)
            assertEquals(IptvIds.episodeId("iptv://${p.id}/episode/4009.mkv"), after["4009"])

            // episodes that only carry stream_id in a flat list are read and playable
            panel.answer = { hit ->
                if (hit.query["action"] == "get_series_info" && hit.query["series_id"] == "3002") 200 to """{"info":{"name":"Show 2","cover":"http://img.example/s3002.jpg"},
                    "episodes":[{"stream_id":5101,"episode_num":1,"season":1,"title":"Flat One","container_extension":"mkv"},{"stream_id":"5102","episode_num":2,"season":1,"title":"Flat Two","container_extension":"mp4"}]}""" else base(hit)
            }
            val flat = api.load("iptv://${p.id}/series/3002") as TvSeriesLoadResponse
            assertEquals(listOf("Flat One", "Flat Two"), flat.episodes.map { it.name })
            assertEquals(listOf("iptv://${p.id}/episode/5101.mkv", "iptv://${p.id}/episode/5102.mp4"), flat.episodes.map { it.data })
            assertEquals("http://127.0.0.1:${panel.port}/series/${panel.user}/${panel.pass}/5102.mp4", linksOf(api, flat.episodes[1].data).url)
            assertTrue(flat.episodes.all { IptvIds.episodeId(it.data) != null })
        } finally {
            panel.answer = base
        }
    }

    /** Finding 10: a whole-list read that stalls falls back to the categories; a server that is unreachable does not */
    @Test
    fun aStalledWholeListFallsBackToCategoriesWhileAnUnreachableServerDoesNot() = runBlocking<Unit> {
        val oldWhole = XtreamLists.wholeListSeconds
        val oldCat = XtreamLists.categorySeconds
        val base = panel.answer
        try {
            XtreamLists.wholeListSeconds = 1
            XtreamLists.categorySeconds = 5
            panel.answer = { hit ->
                if (hit.query["action"] == "get_vod_streams") {
                    when (hit.query["category_id"]) {
                        null -> { Thread.sleep(2500); base(hit) }
                        "1" -> 200 to """[{"stream_id":"6001","name":"Early One","category_id":"1","container_extension":"mkv"},{"stream_id":"6002","name":"Early Two","category_id":"1","container_extension":"mp4"}]"""
                        "10" -> 200 to """[{"stream_id":"6003","name":"Late One","category_id":"10","container_extension":"mkv"}]"""
                        else -> 200 to "[]"
                    }
                } else base(hit)
            }
            val s = signInNew(name = "Stalled", prefetch = false)
            val p = s.playlist
            val started = System.nanoTime()
            val cat = withTimeout(20_000) { XtreamLists.refresh(p, XtreamKind.Movies).await() }
            // the whole-list request timed out and the slower category read finished the list, completely
            assertEquals(3, cat.total)
            assertEquals(listOf("Action", "Drama"), cat.rows.map { it.name })
            assertEquals(2, cat.page("Action", 1).size)
            val hits = panel.hits.filter { it.query["action"] == "get_vod_streams" }
            assertEquals(1, hits.count { it.query["category_id"] == null })
            assertEquals(listOf("1", "10"), hits.filter { it.query["category_id"] != null }.map { it.query["category_id"] })
            assertTrue((System.nanoTime() - started) / 1_000_000L < 15_000L, "the fallback did not wait for the stalled whole list")

            // a category that stalls as well fails the read (no partial list) and is reported as a timeout, not as an unreachable server
            XtreamLists.categorySeconds = 1
            panel.answer = { hit ->
                if (hit.query["action"] == "get_vod_streams") {
                    when (hit.query["category_id"]) {
                        null -> 500 to ""
                        "1" -> 200 to """[{"stream_id":"6001","name":"Early One","category_id":"1","container_extension":"mkv"}]"""
                        "10" -> { Thread.sleep(2500); 200 to "[]" }
                        else -> 200 to "[]"
                    }
                } else base(hit)
            }
            val stalled = runCatching { withTimeout(20_000) { XtreamLists.refresh(p, XtreamKind.Movies).await() } }
            assertTrue(stalled.isFailure)
            assertEquals(XtreamProblem.Timeout, (stalled.exceptionOrNull() as XtreamException).problem)
            assertEquals(3, XtreamLists.peek(p.id, XtreamKind.Movies)?.total)

            // a server that cannot be reached at all is unreachable (not a timeout), and is not asked again for every category
            val free = ServerSocket(0).use { it.localPort }
            val down = assertFailsWith<XtreamException> { Xtream.call(p.copy(url = "http://127.0.0.1:$free"), mapOf("action" to "get_vod_streams")) { } }
            assertEquals(XtreamProblem.Unreachable, down.problem)
        } finally {
            XtreamLists.wholeListSeconds = oldWhole
            XtreamLists.categorySeconds = oldCat
            panel.answer = base
        }
    }

    /** Finding 11 (and 2): short-guide answers belong to the revision of the login and are dropped with the playlist */
    @Test
    fun shortGuideAnswersBelongToTheRevisionAndGoWithTheirPlaylist() = runBlocking<Unit> {
        val s = signInNew(name = "Guide Rev", prefetch = false)
        val p = s.playlist
        val api = IptvApi(p.id, p.name, IptvSection.Live)
        fun epgHits() = panel.hits.count { it.query["action"] == "get_short_epg" }
        val first = api.load("iptv://${p.id}/live/101") as LiveStreamLoadResponse
        assertTrue(first.plot.orEmpty().contains("Evening News"), first.plot)
        assertEquals(1, epgHits())
        // the same login keeps using the answer it has
        val again = api.load("iptv://${p.id}/live/101") as LiveStreamLoadResponse
        assertTrue(again.plot.orEmpty().contains("Evening News"))
        assertEquals(1, epgHits())
        assertTrue(Guide.shortEntries(p.id) >= 1)

        // the password changes and the provider now says something else is on: the answer fetched with the old login is not shown
        panel.epgTitle = "Breaking Now"
        panel.pass = "newSecret42"
        IptvPlaylists.signIn(panel.base, panel.user, panel.pass, editing = p.id, prefetch = false).getOrThrow()
        val renewed = api.load("iptv://${p.id}/live/101") as LiveStreamLoadResponse
        assertTrue(renewed.plot.orEmpty().contains("Breaking Now"), renewed.plot)
        assertFalse(renewed.plot.orEmpty().contains("Evening News"), renewed.plot)
        assertEquals(2, epgHits())

        // removing the login leaves none of its short answers behind
        IptvPlaylists.remove(p.id)
        added -= p.id
        assertEquals(0, Guide.shortEntries(p.id))
    }

    // ------------------------------------------------------------------ regressions from the second static review of 531a13a8

    /** Finding 8: a bare address that times out over https:// also gets the hint about typing http:// */
    @Test
    fun aBareAddressThatTimesOutOverHttpsShowsTheHttpHint() = runBlocking<Unit> {
        val oldSeconds = Xtream.accountSeconds
        val listener = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val accepted = java.util.concurrent.CopyOnWriteArrayList<java.net.Socket>()
        val thread = Thread {
            while (!listener.isClosed) {
                val s = runCatching { listener.accept() }.getOrNull() ?: break
                accepted += s // says nothing at all: the TLS handshake never gets an answer and times out
            }
        }.apply { isDaemon = true; start() }
        try {
            Xtream.accountSeconds = 1
            val r = withJdkTls { IptvPlaylists.signIn("127.0.0.1:${listener.localPort}", "aliceUser", "SuperSecret99") }
            val e = r.exceptionOrNull()
            assertTrue(e is XtreamException, e.toString())
            e as XtreamException
            assertEquals(XtreamProblem.Timeout, e.problem)
            assertTrue(e.message.orEmpty().contains("Only https:// was tried"), e.message)
            assertTrue(e.message.orEmpty().contains("start the server address with http://"), e.message)
            assertFalse(e.message.orEmpty().contains("SuperSecret99"), e.message)
            assertFalse(e.message.orEmpty().contains("aliceUser"), e.message)
            assertTrue(IptvPlaylists.playlists.none { it.user == "aliceUser" })
        } finally {
            Xtream.accountSeconds = oldSeconds
            runCatching { listener.close() }
            accepted.forEach { runCatching { it.close() } }
            thread.join(2_000)
        }
    }

    /** Finding 2: the guide never keeps a channel from opening; a short guide that times out gives no guide and no XMLTV file is downloaded */
    @Test
    fun aStalledGuideNeverBlocksOrFailsOpeningALiveChannel() = runBlocking<Unit> {
        val base = panel.answer
        val oldShort = Guide.shortGuideSeconds
        val oldChannel = Guide.channelSeconds
        val xmltvHits = AtomicInteger(0)
        fun ts(ms: Long) = java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(java.time.ZoneOffset.UTC).format(java.time.Instant.ofEpochMilli(ms)) + " +0000"
        fun xmltv(): String {
            val now = System.currentTimeMillis()
            return """<?xml version="1.0" encoding="UTF-8"?><tv><channel id="news24"><display-name>News 24</display-name></channel>""" +
                """<programme start="${ts(now - 600_000)}" stop="${ts(now + 3_000_000)}" channel="news24"><title>Fallback Show</title></programme></tv>"""
        }
        try {
            val s = signInNew(name = "Guide Stall", prefetch = false)
            val p = s.playlist
            val api = IptvApi(p.id, p.name, IptvSection.Live)
            panel.answer = { hit ->
                when {
                    hit.path == "/xmltv.php" -> { xmltvHits.incrementAndGet(); 200 to xmltv() }
                    hit.query["action"] == "get_short_epg" -> { Thread.sleep(3000); base(hit) }
                    else -> base(hit)
                }
            }

            // a short guide that times out gives no guide; the full XMLTV file is not downloaded after it
            Guide.shortGuideSeconds = 1
            Guide.channelSeconds = 10
            val started = System.nanoTime()
            val first = api.load("iptv://${p.id}/live/101") as LiveStreamLoadResponse
            val firstMs = (System.nanoTime() - started) / 1_000_000L
            assertEquals("News 24", first.name)
            assertTrue(first.plot.isNullOrBlank(), "a timed-out short guide fell back to the full XMLTV guide: ${first.plot}")
            assertEquals(0, xmltvHits.get(), "the XMLTV file was asked for after the short guide timed out")
            assertTrue(firstMs < 2_500L, "opening the channel took $firstMs ms with a guide that times out after 1 s")

            // and with the limit on the guide work of the channel page: the channel opens after about that limit, with no guide
            Guide.channelSeconds = 1
            Guide.shortGuideSeconds = 10
            val secondStarted = System.nanoTime()
            val second = api.load("iptv://${p.id}/live/101") as LiveStreamLoadResponse
            val secondMs = (System.nanoTime() - secondStarted) / 1_000_000L
            assertEquals("News 24", second.name)
            assertTrue(second.plot.isNullOrBlank(), "the channel page waited for its guide: ${second.plot}")
            assertTrue(secondMs < 2_500L, "opening the channel took $secondMs ms with a guide limit of 1 s")
            assertEquals(0, xmltvHits.get())

            // and when the short guide fails outright and the full XMLTV download stalls, the channel page still opens within the limit
            xmltvHits.set(0)
            panel.answer = { hit ->
                when {
                    hit.path == "/xmltv.php" -> { xmltvHits.incrementAndGet(); Thread.sleep(3000); 200 to xmltv() }
                    hit.query["action"] == "get_short_epg" -> 500 to ""
                    else -> base(hit)
                }
            }
            val thirdStarted = System.nanoTime()
            val third = api.load("iptv://${p.id}/live/101") as LiveStreamLoadResponse
            val thirdMs = (System.nanoTime() - thirdStarted) / 1_000_000L
            assertEquals("News 24", third.name)
            assertTrue(third.plot.isNullOrBlank(), "the channel page showed a guide from a stalled XMLTV download: ${third.plot}")
            assertTrue(xmltvHits.get() >= 1, "the XMLTV fallback was not tried")
            assertTrue(thirdMs < 2_500L, "opening the channel took $thirdMs ms with a stalled XMLTV download and a guide limit of 1 s")
        } finally {
            Guide.shortGuideSeconds = oldShort
            Guide.channelSeconds = oldChannel
            panel.answer = base
        }
    }

    /** Finding 3: a password edit while Refresh is reading the lists clears "Reading..." and restarts the stopped reads with the new revision */
    @Test
    fun aPasswordEditDuringARefreshRestartsTheStoppedListReads() = runBlocking<Unit> {
        val base = panel.answer
        val oldPass = panel.pass
        val s = signInNew(name = "Refresh Edit", prefetch = false)
        val p = s.playlist
        assertEquals(100, list(p, XtreamKind.Movies).total)
        assertEquals(40, list(p, XtreamKind.Series).total)
        val oldIn = java.util.concurrent.CountDownLatch(1)
        val oldRelease = java.util.concurrent.CountDownLatch(1)
        val newIn = java.util.concurrent.CountDownLatch(1)
        val newRelease = java.util.concurrent.CountDownLatch(1)
        val mode = AtomicInteger(0)
        try {
            panel.answer = { hit ->
                if (hit.query["action"] == "get_vod_streams" && hit.query["category_id"] == null) {
                    if (hit.query["password"] == oldPass && mode.get() == 1) {
                        oldIn.countDown()
                        oldRelease.await(10, TimeUnit.SECONDS)
                        base(hit)
                    } else if (hit.query["password"] == "newSecret42" && mode.get() == 2) {
                        newIn.countDown()
                        newRelease.await(10, TimeUnit.SECONDS)
                        base(hit)
                    } else base(hit)
                } else base(hit)
            }
            // Refresh starts reading both lists; the film list is slow (this Refresh was asked for before the password changed)
            mode.set(1)
            IptvPlaylists.refresh(p.id).getOrThrow()
            assertTrue(oldIn.await(5, TimeUnit.SECONDS), "the Refresh did not start reading the film list")
            val key = XtreamLists.key(p.id, XtreamKind.Movies)
            assertNotNull(XtreamLists.progress[key], "the card should show the film list being read")

            // the password is edited while that read is still waiting for the server; the restarted read will be slow too
            panel.pass = "newSecret42"
            mode.set(2)
            val edited = IptvPlaylists.signIn(panel.base, panel.user, panel.pass, editing = p.id).getOrThrow().playlist
            assertEquals("newSecret42", edited.pass)
            // the stopped read's "Reading..." is gone at once, and the old read cannot bring it back
            assertNull(XtreamLists.progress[key], "the cancelled read left its progress behind")
            oldRelease.countDown()
            // the stopped kind was started again for the new revision, with the new password
            assertTrue(newIn.await(8, TimeUnit.SECONDS), "the stopped film list read was not restarted with the new revision")
            assertEquals(0, XtreamLists.progress[key], "the restarted read should show as reading")
            newRelease.countDown()
            val newRev = IptvPlaylists.revision(p.id)
            val fresh = withTimeout(15_000) {
                var cat: XtreamCatalog? = null
                while (true) {
                    val c = XtreamLists.peek(p.id, XtreamKind.Movies)
                    if (c != null && c.rev == newRev && XtreamLists.progress.isEmpty()) { cat = c; break }
                    delay(25)
                }
                cat!!
            }
            assertEquals(100, fresh.total)
            assertEquals(newRev, fresh.rev)
            withTimeout(10_000) { while (XtreamLists.peek(p.id, XtreamKind.Series)?.total != 40) delay(25) }
            assertEquals(1, panel.hits.count { it.query["action"] == "get_vod_streams" && it.query["category_id"] == null && it.query["password"] == "newSecret42" })
        } finally {
            oldRelease.countDown()
            newRelease.countDown()
            mode.set(0)
            panel.pass = oldPass
            panel.answer = base
        }
    }

    /** Finding 4: old live numbers are kept for other profiles and when the channel list could not be read during the password change */
    @Test
    fun aPasswordChangeKeepsOldLiveNumbersForOtherProfilesAndAFailedChannelList() = runBlocking<Unit> {
        val base = panel.answer
        val oldPass = panel.pass
        val newPass = "newSecret42"
        val originalProfile = DataStoreHelper.selectedKeyIndex
        val secondProfile = 91
        val oldUrl = "http://127.0.0.1:${panel.port}/live/${panel.user}/$oldPass/102.m3u8"
        val oldId = oldUrl.replace("/", "").hashCode()
        try {
            // --- a bookmark saved in another profile (the active profile has nothing saved for this channel)
            val s = signInNew(name = "Profiles", prefetch = false)
            val p = s.playlist
            DataStoreHelper.selectedKeyIndex = secondProfile
            DataStoreHelper.setResultWatchState(oldId, WatchType.WATCHING.internalId)
            assertEquals(WatchType.WATCHING, DataStoreHelper.getResultWatchState(oldId))
            DataStoreHelper.selectedKeyIndex = originalProfile
            assertEquals(WatchType.NONE, DataStoreHelper.getResultWatchState(oldId))
            panel.pass = newPass
            val edited = IptvPlaylists.signIn(panel.base, panel.user, newPass, editing = p.id, prefetch = false).getOrThrow().playlist
            assertEquals(1, edited.legacyLive.size)
            assertTrue(edited.legacyLive.single().numbers("102").contains(oldId))
            // in that other profile the channel page gets the old number (and nothing of the old password is stored)
            DataStoreHelper.selectedKeyIndex = secondProfile
            val api = IptvApi(p.id, p.name, IptvSection.Live)
            val r = api.load("iptv://${p.id}/live/102") as LiveStreamLoadResponse
            assertEquals(oldId, r.uniqueUrl.replace("/", "").hashCode())
            assertEquals("http://127.0.0.1:${panel.port}/live/${panel.user}/$newPass/102.m3u8", linksOf(api, r.dataUrl).url)
            val fresh = api.load("iptv://${p.id}/live/101") as LiveStreamLoadResponse
            assertEquals("iptv-${p.id}-live-101", fresh.uniqueUrl)
            DataStoreHelper.setResultWatchState(oldId, WatchType.NONE.internalId)
            DataStoreHelper.selectedKeyIndex = originalProfile
            assertEquals(WatchType.NONE, DataStoreHelper.getResultWatchState(oldId))

            // --- the password is edited in the active profile while the channel list fails; the bookmark is in the active profile
            // (another login on the same panel has to be another login: the first one is removed, its old bookmark was cleared above)
            IptvPlaylists.remove(p.id)
            added -= p.id
            panel.pass = oldPass
            panel.answer = base
            val s2 = signInNew(name = "Live Fails", prefetch = false)
            val p2 = s2.playlist
            DataStoreHelper.setResultWatchState(oldId, WatchType.WATCHING.internalId)
            assertEquals(WatchType.WATCHING, DataStoreHelper.getResultWatchState(oldId))
            panel.pass = newPass
            panel.answer = { hit ->
                if (hit.query["action"] == "get_live_categories" || hit.query["action"] == "get_live_streams") 500 to "" else base(hit)
            }
            val edited2 = IptvPlaylists.signIn(panel.base, panel.user, newPass, editing = p2.id, prefetch = false).getOrThrow().playlist
            assertEquals(true, edited2.live)
            assertEquals(1, edited2.legacyLive.size)
            assertTrue(edited2.legacyLive.single().numbers("102").contains(oldId))
            // once the panel answers again, the channel page in the active profile still gets the old number
            panel.answer = base
            val api2 = IptvApi(p2.id, p2.name, IptvSection.Live)
            val r2 = api2.load("iptv://${p2.id}/live/102") as LiveStreamLoadResponse
            assertEquals(oldId, r2.uniqueUrl.replace("/", "").hashCode())
            assertEquals("http://127.0.0.1:${panel.port}/live/${panel.user}/$newPass/102.m3u8", linksOf(api2, r2.dataUrl).url)
            DataStoreHelper.setResultWatchState(oldId, WatchType.NONE.internalId)
        } finally {
            panel.answer = base
            panel.pass = oldPass
            if (DataStoreHelper.getResultWatchState(oldId) != WatchType.NONE) DataStoreHelper.setResultWatchState(oldId, WatchType.NONE.internalId)
            DataStoreHelper.selectedKeyIndex = secondProfile
            if (DataStoreHelper.getResultWatchState(oldId) != WatchType.NONE) DataStoreHelper.setResultWatchState(oldId, WatchType.NONE.internalId)
            DataStoreHelper.selectedKeyIndex = originalProfile
        }
    }

    /** Finding 5: an empty category answer is not proof that films or series are gone; only a list read that comes back empty turns them off */
    @Test
    fun anEmptyCategoryAnswerDoesNotTurnOffASourceThatWorkedBefore() = runBlocking<Unit> {
        val base = panel.answer
        val oldPass = panel.pass
        try {
            // --- a login whose film source worked before (list open): an empty category answer on a password edit keeps it on
            val s = signInNew(name = "Kept On", prefetch = false)
            val p = s.playlist
            assertEquals(true, p.movies)
            assertEquals(100, list(p, XtreamKind.Movies).total)
            movieCategoriesEmpty = true
            panel.pass = "newSecret42"
            val edited = IptvPlaylists.signIn(panel.base, panel.user, panel.pass, editing = p.id).getOrThrow().playlist
            assertEquals(true, edited.movies, "an empty category answer must not turn films off")
            assertTrue(APIHolder.apis.any { it is IptvApi && it.playlistId == p.id && it.section == IptvSection.Movies })
            assertEquals(100, XtreamLists.peek(p.id, XtreamKind.Movies)?.total)
            IptvPlaylists.remove(p.id)
            added -= p.id

            // --- a login whose film source worked before, no list open: the category answer is empty and the list read fails; the source stays on
            movieCategoriesEmpty = false
            val s2 = signInNew(name = "Read Fails", prefetch = false)
            val p2 = s2.playlist
            assertEquals(true, s2.playlist.movies)
            assertNull(XtreamLists.peek(p2.id, XtreamKind.Movies))
            movieCategoriesEmpty = true
            panel.pass = "thirdSecret77"
            val hitsBefore = panel.hits.count { it.query["action"] == "get_vod_streams" && it.query["password"] == panel.pass }
            panel.answer = { hit ->
                if (hit.query["action"] == "get_vod_streams" && hit.query["password"] == panel.pass) 500 to "" else base(hit)
            }
            val edited2 = IptvPlaylists.signIn(panel.base, panel.user, panel.pass, editing = p2.id).getOrThrow().playlist
            assertEquals(true, edited2.movies)
            withTimeout(10_000) {
                while (panel.hits.count { it.query["action"] == "get_vod_streams" && it.query["password"] == panel.pass } == hitsBefore ||
                    XtreamLists.progress.isNotEmpty()
                ) delay(25)
            }
            assertNull(XtreamLists.peek(p2.id, XtreamKind.Movies))
            assertEquals(true, IptvPlaylists.find(p2.id)?.movies, "a failed list read must not turn films off")
            assertTrue(APIHolder.apis.any { it is IptvApi && it.playlistId == p2.id && it.section == IptvSection.Movies })
            panel.answer = base
            IptvPlaylists.remove(p2.id)
            added -= p2.id

            // --- a new login with empty categories and a working list: the list read turns films on
            val hitsBefore3 = panel.hits.count { it.query["action"] == "get_vod_streams" }
            val s3 = signInNew(name = "Cats Empty", prefetch = true)
            withTimeout(15_000) {
                while (XtreamLists.peek(s3.playlist.id, XtreamKind.Movies)?.total != 100 || IptvPlaylists.find(s3.playlist.id)?.movies != true) delay(25)
            }
            assertEquals(true, IptvPlaylists.find(s3.playlist.id)?.movies)
            assertTrue(APIHolder.apis.any { it is IptvApi && it.playlistId == s3.playlist.id && it.section == IptvSection.Movies })
            assertTrue(panel.hits.count { it.query["action"] == "get_vod_streams" } > hitsBefore3)
            IptvPlaylists.remove(s3.playlist.id)
            added -= s3.playlist.id

            // --- a new login with empty categories and an empty list: the authoritative empty list turns films off
            panel.answer = { hit -> if (hit.query["action"] == "get_vod_streams") 200 to "[]" else base(hit) }
            val hitsBefore4 = panel.hits.count { it.query["action"] == "get_vod_streams" }
            val s4 = signInNew(name = "Cats Empty Empty", prefetch = true)
            withTimeout(15_000) {
                while (XtreamLists.progress.isNotEmpty() || IptvPlaylists.find(s4.playlist.id)?.movies != false) delay(25)
            }
            assertTrue(panel.hits.count { it.query["action"] == "get_vod_streams" } > hitsBefore4, "the films were turned off before the list was read")
            assertNull(XtreamLists.peek(s4.playlist.id, XtreamKind.Movies))
            assertEquals(false, IptvPlaylists.find(s4.playlist.id)?.movies)
            assertTrue(APIHolder.apis.none { it is IptvApi && it.playlistId == s4.playlist.id && it.section == IptvSection.Movies })
            IptvPlaylists.remove(s4.playlist.id)
            added -= s4.playlist.id

            // --- a new login with empty categories whose list read fails: unknown, so the section is not turned off
            panel.answer = { hit -> if (hit.query["action"] == "get_vod_streams") 500 to "" else base(hit) }
            val hitsBefore5 = panel.hits.count { it.query["action"] == "get_vod_streams" }
            val s5 = signInNew(name = "Cats Empty Fails", prefetch = true)
            withTimeout(10_000) {
                while (panel.hits.count { it.query["action"] == "get_vod_streams" } == hitsBefore5 || XtreamLists.progress.isNotEmpty()) delay(25)
            }
            assertNull(XtreamLists.peek(s5.playlist.id, XtreamKind.Movies))
            assertNull(IptvPlaylists.find(s5.playlist.id)?.movies, "a failed list read may not turn films off")
            assertTrue(APIHolder.apis.any { it is IptvApi && it.playlistId == s5.playlist.id && it.section == IptvSection.Movies })
        } finally {
            movieCategoriesEmpty = false
            seriesCategoriesEmpty = false
            panel.answer = base
            panel.pass = oldPass
        }
    }

    /** Finding 6: copy, share and open guard addresses tied to a saved login; ordinary look-alike links stay copyable and unmasked in Details */
    @Test
    fun ordinaryLookAlikeLinksStayCopyableAndUnmaskedWhileSavedLoginsAreGuarded() = runBlocking<Unit> {
        val s = signInNew(name = "Guard TV", prefetch = false)
        val p = s.playlist
        val liveUrl = "http://127.0.0.1:${panel.port}/live/${panel.user}/${panel.pass}/101.m3u8"
        // a saved login's host: links on it that look like a panel stream are treated as carrying the login
        assertTrue(XtreamUrls.hasLogin(liveUrl))
        assertEquals(XtreamUrls.hasLogin(liveUrl), IptvPlaylists.isXtreamLink(null, liveUrl))
        // a saved user name in the path (or username query) of another host is the login too (provider moved the host, password changed)
        assertTrue(XtreamUrls.hasLogin("http://tv.example.com:8080/live/${panel.user}/otherPass/101.m3u8"))
        assertTrue(XtreamUrls.hasLogin("http://tv.example.com/player_api.php?username=${panel.user}&password=otherPass&action=get_live_streams"))
        // the link's source being an Xtream IptvApi, even for an address that does not look like a panel's at all
        assertTrue(IptvPlaylists.isXtreamLink(p.name, "http://127.0.0.1:${panel.port}/anything/at/all"))
        assertTrue(IptvPlaylists.isXtreamLink(p.name + " · Movies", "https://cdn.example/video/12345.mp4"))

        // ordinary links, including these two that match the broad log pattern: other host, no saved user name -> copyable, not a login
        val ordinaryUrls = listOf("https://example.com/series/breaking-bad/season-1/3", "http://192.168.1.10:8000/media/films/12.mp4")
        for (u in ordinaryUrls) {
            assertTrue(XtreamUrls.looksLikeLogin(u), u)
            assertFalse(XtreamUrls.hasLogin(u), u)
            assertFalse(IptvPlaylists.isXtreamLink("Some extension", u), u)
        }
        // logs still mask those shapes (the broad patterns are for logs)
        val maskedLog = com.lagradost.desktop.runtime.LogMask.mask("GET https://example.com/series/breaking-bad/season-1/3")
        assertFalse(maskedLog.contains("breaking-bad"), maskedLog)
        // the card Details dialog shows an ordinary title's address in full ...
        val someApi = IptvApi("not-saved", "Some extension")
        val ordinaryCard = someApi.newMovieSearchResponse("Breaking Bad", "https://example.com/series/breaking-bad/season-1/3", TvType.Movie, false)
        val ordinaryCard2 = someApi.newMovieSearchResponse("Local Film", "http://192.168.1.10:8000/media/films/12.mp4", TvType.Movie, false)
        assertTrue(cardDetailsText(ordinaryCard).contains("https://example.com/series/breaking-bad/season-1/3"), cardDetailsText(ordinaryCard))
        assertTrue(cardDetailsText(ordinaryCard2).contains("http://192.168.1.10:8000/media/films/12.mp4"), cardDetailsText(ordinaryCard2))
        // ... while a card whose address holds a saved login is masked
        val loginCard = someApi.newMovieSearchResponse("IPTV Channel", liveUrl, TvType.Movie, false)
        val loginText = cardDetailsText(loginCard)
        assertFalse(loginText.contains(panel.pass), loginText)
        assertFalse(loginText.contains(panel.user), loginText)
        assertTrue(loginText.contains("IPTV Channel"), loginText)
    }

    /** Finding 7: an older sign-in (started before a password edit) cannot write its old password back when it finishes later */
    @Test
    fun anOlderSignInCannotWriteTheOldPasswordBack() = runBlocking<Unit> {
        val base = panel.answer
        val oldPass = panel.pass
        val newPass = "newSecret42"
        val s = signInNew(name = "Race Pass", prefetch = false)
        val p = s.playlist
        val oldIn = java.util.concurrent.CountDownLatch(1)
        val oldRelease = java.util.concurrent.CountDownLatch(1)
        try {
            panel.pass = newPass
            // the stand-in panel still answers requests that carry the old password (as a session opened before the password changed would), so
            // the older sign-in gets all the way to saving after the newer one has finished
            panel.answer = { hit ->
                if (hit.query["password"] == oldPass && hit.query["action"] == "get_live_categories") {
                    oldIn.countDown()
                    oldRelease.await(10, TimeUnit.SECONDS)
                    base(FakePanel.Hit(hit.path, hit.query + ("password" to newPass), hit.userAgent))
                } else if (hit.query["password"] == oldPass) {
                    base(FakePanel.Hit(hit.path, hit.query + ("password" to newPass), hit.userAgent))
                } else base(hit)
            }
            val older = async(Dispatchers.IO) { IptvPlaylists.signIn(panel.base, panel.user, oldPass, editing = p.id, prefetch = false) }
            assertTrue(oldIn.await(5, TimeUnit.SECONDS))
            // the password edit finishes first
            val edited = IptvPlaylists.signIn(panel.base, panel.user, newPass, editing = p.id, prefetch = false).getOrThrow().playlist
            val newRev = IptvPlaylists.revision(p.id)
            assertEquals(newPass, edited.pass)
            // now the older sign-in finishes: it must not write the old password back
            oldRelease.countDown()
            val oldResult = withTimeout(15_000) { older.await() }
            assertTrue(oldResult.isFailure, "the older sign-in was kept: $oldResult")
            val now = IptvPlaylists.find(p.id)!!
            assertEquals(newPass, now.pass)
            assertEquals(newRev, IptvPlaylists.revision(p.id))
            assertEquals(edited, now)
        } finally {
            oldRelease.countDown()
            panel.answer = base
            panel.pass = oldPass
        }
    }

    /** Finding 9: the details error page does not offer the browser for an address that holds an IPTV login */
    @Test
    fun theDetailsErrorPageDoesNotOfferTheBrowserForALoginAddress() = runBlocking<Unit> {
        val s = signInNew(name = "Browser Guard", prefetch = false)
        val p = s.playlist
        val liveUrl = "http://127.0.0.1:${panel.port}/live/${panel.user}/${panel.pass}/101.m3u8"
        assertFalse(detailsCanOpenInBrowser(liveUrl, p.name), "the error page offered the browser for a login address")
        assertFalse(detailsCanOpenInBrowser(liveUrl, "Some extension"))
        assertFalse(detailsCanOpenInBrowser("https://tv.example.com/live/${panel.user}/oldPass/101.m3u8", null))
        // ordinary addresses stay openable, as before; non-http addresses never are
        assertTrue(detailsCanOpenInBrowser("https://example.com/series/breaking-bad/season-1/3", "Some extension"))
        assertTrue(detailsCanOpenInBrowser("http://192.168.1.10:8000/media/films/12.mp4", null))
        assertFalse(detailsCanOpenInBrowser("iptv://${p.id}/movie/2001", "Browser Guard · Movies"))
        assertFalse(detailsCanOpenInBrowser("magnet:?xt=urn:btih:0123456789abcdef", null))
    }
}
