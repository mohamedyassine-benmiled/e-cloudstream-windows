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
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvSeriesSearchResponse
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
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
    val hits: MutableList<Hit> = java.util.Collections.synchronizedList(ArrayList())
    private val concurrent = AtomicInteger(0)
    val maxConcurrent = AtomicInteger(0)
    @Volatile var answer: (Hit) -> Pair<Int, String> = { 404 to "" }
    /** The one login this fake panel lets in; it is made up and means nothing */
    @Volatile var user: String = "iptvuser"
    @Volatile var pass: String = "iptvpass"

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
            {"id":"1","epg_id":"1","title":"${b64("Evening News")}","lang":"en","start":"","end":"","description":"${b64("Main bulletin")}","channel_id":"news24","start_timestamp":"${now - 600}","stop_timestamp":"${now + 3000}"},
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
            "get_vod_categories" -> 200 to if (moviesEmpty) "[]" else movieCategories
            "get_vod_streams" -> 200 to if (moviesEmpty) "[]" else moviesJson()
            "get_series_categories" -> 200 to if (seriesEmpty) "[]" else seriesCategories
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
        assertNull(mixed.getMainPage(2, MainPageRequest("second", "list:second", false)))
        val thirdRow = mixed.getMainPage(1, MainPageRequest("third", "list:third", false))!!
        assertEquals("Drama", thirdRow.items.single().name)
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
}
