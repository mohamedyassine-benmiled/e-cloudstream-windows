package com.lagradost.desktop.tv

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.LiveStreamLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.isEpisodeBased
import com.lagradost.cloudstream3.isLiveStream
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.newLiveStreamLoadResponse
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.home.HomeViewModel
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.player.RepoLinkGenerator
import com.lagradost.cloudstream3.ui.result.ResultViewModel2
import com.lagradost.cloudstream3.ui.search.SearchViewModel
import com.lagradost.cloudstream3.utils.AppContextUtils.filterProviderByPreferredMedia
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.core.VmScope
import com.lagradost.desktop.iptv.IptvApi
import com.lagradost.desktop.iptv.IptvIds
import com.lagradost.desktop.iptv.IptvLiveChannels
import com.lagradost.desktop.iptv.IptvPlaylist
import com.lagradost.desktop.iptv.IptvPlaylists
import com.lagradost.desktop.iptv.IptvSection
import com.lagradost.desktop.iptv.XtreamKind
import com.lagradost.desktop.iptv.XtreamLists
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.lagradost.desktop.ui.screens.home.HomeLayout
import com.lagradost.desktop.ui.tv.tvFlattenSearch
import com.lagradost.desktop.ui.tv.tvPlayTarget
import com.lagradost.desktop.ui.tv.tvSectionMerge
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A stand-in Xtream panel on the loopback address with live channels (more than one page of them), films and series; made-up logins only */
private class TvFakePanel : AutoCloseable {
    class Hit(val path: String, val query: Map<String, String>)
    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
    val port: Int get() = server.address.port
    val base: String get() = "http://127.0.0.1:$port"
    val hits: MutableList<Hit> = java.util.concurrent.CopyOnWriteArrayList()
    @Volatile var user: String = "tvuser"
    @Volatile var pass: String = "tvpass"
    /** A second, films/series-only login on the same panel (another user name): its live actions answer with empty lists */
    @Volatile var vodUser: String? = null
    @Volatile var vodPass: String = "vodpass"
    @Volatile var answer: (Hit) -> Pair<Int, String> = { 404 to "" }
    private val running = AtomicInteger(0)

    init {
        server.executor = Executors.newFixedThreadPool(8)
        server.createContext("/") { ex -> handle(ex) }
        server.start()
    }

    private fun handle(ex: HttpExchange) {
        running.incrementAndGet()
        try {
            val raw = ex.requestURI.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }
            val query = raw.associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8") }
            val hit = Hit(ex.requestURI.path, query)
            hits += hit
            val (code, body) = answer(hit)
            val send = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            ex.sendResponseHeaders(code, if (send.isEmpty()) -1 else send.size.toLong())
            if (send.isNotEmpty()) ex.responseBody.use { it.write(send) } else ex.close()
        } catch (_: Throwable) {
            runCatching { ex.sendResponseHeaders(500, -1); ex.close() }
        } finally {
            running.decrementAndGet()
        }
    }

    override fun close() {
        server.stop(0)
        (server.executor as? java.util.concurrent.ExecutorService)?.shutdownNow()
    }
}

class TvXtreamIntegrationTest {
    private lateinit var panel: TvFakePanel
    private var savedAllowed: Set<String> = emptySet()
    private lateinit var oldRoot: () -> File
    private val added = ArrayList<String>()
    private var scope: VmScope? = null
    private val activity get() = DesktopBootstrap.activity

    @BeforeTest
    fun setUp() {
        bootOnce()
        savedAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = savedAllowed + "127.0.0.1"
        oldRoot = XtreamLists.root
        val dir = Files.createTempDirectory("tv-xtream-lists").toFile()
        XtreamLists.root = { File(dir, "iptv") }
        panel = TvFakePanel()
        panel.answer = { answer(it) }
        HomeLayout.clearMixedCache()
        HomeLayout.setMixed(emptyList())
    }

    @AfterTest
    fun tearDown() {
        scope?.clear(); scope = null
        added.forEach { IptvPlaylists.remove(it) }; added.clear()
        panel.close()
        XtreamLists.root = oldRoot
        PrivateNetworkGuard.testAllowedHosts = savedAllowed
        HomeLayout.clearMixedCache()
        HomeLayout.setMixed(emptyList())
    }

    // ------------------------------------------------------------------ the fake panel's fixtures

    private val liveStreams: String = buildString {
        append('[')
        var first = true
        fun one(id: Int, name: String, cat: String, logo: String? = null) {
            if (!first) append(',')
            first = false
            append("""{"name":${JSONObject.quote(name)},"stream_id":$id,"stream_icon":${if (logo == null) "\"\"" else JSONObject.quote(logo)},"category_id":"$cat","epg_channel_id":"ch$id","tv_archive":0}""")
        }
        // 33 channels in one group: more than the first page of 30
        for (i in 1..33) one(100 + i, "News %02d".format(i), "1", if (i == 1) "http://img.example/news.png" else null)
        for (i in 1..3) one(200 + i, "Sports %02d".format(i), "2")
        append(']')
    }

    private val moviesJson: String = buildString {
        append('[')
        var first = true
        fun one(id: Int, name: String, cat: String) {
            if (!first) append(',')
            first = false
            append("""{"name":${JSONObject.quote(name)},"stream_id":$id,"stream_icon":"http://img.example/p$id.jpg","rating":"7.5","category_id":"$cat","container_extension":"mkv"}""")
        }
        // 170 films in Action: pages of 30, 120 and 20
        for (i in 0 until 170) one(201 + i, when (i) { 0 -> "Dune (2021)"; 1 -> "Dune Part Two"; else -> "Film ${201 + i}" }, "1")
        for (i in 0 until 25) one(401 + i, "Drama Film ${401 + i}", "2")
        append(']')
    }

    private val seriesJson: String = buildString {
        append('[')
        for (i in 1..32) {
            if (i > 1) append(',')
            val name = if (i == 1) "Dark" else "Show $i"
            append("""{"name":${JSONObject.quote(name)},"series_id":${3000 + i},"cover":"http://img.example/s${3000 + i}.jpg","rating":"8.0","category_id":"1"}""")
        }
        append(']')
    }

    private val darkInfo = """{"info":{"name":"Dark","cover":"http://img.example/dark.jpg","plot":"A family saga","releaseDate":"2017-12-01","rating":"8.7","genre":"Drama"},
        "episodes":{"1":[
            {"id":"4001","episode_num":1,"title":"Secrets","container_extension":"mkv","info":{"duration":"00:51:00"}},
            {"id":"4002","episode_num":2,"title":"Lies","container_extension":"mp4","info":{"duration":"00:49:00"}}
        ],"2":[{"id":"4003","episode_num":1,"title":"Episode 1","info":[]}]}}"""

    private val duneInfo = """{"info":{"movie_image":"http://img.example/dune.jpg","plot":"A mythic journey.","year":"2021","rating":"7.8","genre":"Science Fiction","cast":"Timothee Chalamet","duration_secs":"9360"},
        "movie_data":{"stream_id":201,"name":"Dune (2021)","container_extension":"mkv"}}"""

    private fun account(username: String, password: String) =
        """{"user_info":{"username":"$username","password":"$password","auth":1,"status":"Active","exp_date":"1893456000","active_cons":"1","max_connections":"2","allowed_output_formats":["m3u8","ts"]}}"""

    private fun shortEpg(): String {
        fun b64(s: String) = Base64.getEncoder().encodeToString(s.toByteArray(Charsets.UTF_8))
        val now = System.currentTimeMillis() / 1000
        return """{"epg_listings":[{"title":"${b64("Evening News")}","description":"","start_timestamp":"${now - 600}","stop_timestamp":"${now + 3000}"}]}"""
    }

    private fun answer(hit: TvFakePanel.Hit): Pair<Int, String> {
        if (hit.path == "/xmltv.php") return 404 to ""
        if (hit.path != "/player_api.php") return 404 to "<html>not found</html>"
        val u = hit.query["username"]
        val pw = hit.query["password"]
        val isVod = panel.vodUser != null && u == panel.vodUser && pw == panel.vodPass
        if (!isVod && (u != panel.user || pw != panel.pass)) return 200 to """{"user_info":{"auth":0}}"""
        val liveEmpty = isVod
        return when (hit.query["action"].orEmpty()) {
            "" -> 200 to account(u.orEmpty(), pw.orEmpty())
            "get_live_categories" -> 200 to if (liveEmpty) "[]" else """[{"category_id":"1","category_name":"News"},{"category_id":"2","category_name":"Sports"}]"""
            "get_live_streams" -> 200 to if (liveEmpty) "[]" else liveStreams
            "get_vod_categories" -> 200 to """[{"category_id":"1","category_name":"Action"},{"category_id":"2","category_name":"Drama"}]"""
            "get_vod_streams" -> 200 to moviesJson
            "get_series_categories" -> 200 to """[{"category_id":"1","category_name":"Shows"}]"""
            "get_series" -> 200 to seriesJson
            "get_vod_info" -> 200 to if (hit.query["vod_id"] == "201") duneInfo else """{"info":{},"movie_data":{}}"""
            "get_series_info" -> 200 to if (hit.query["series_id"] == "3001") darkInfo else """{"info":{},"episodes":{}}"""
            "get_short_epg" -> 200 to if (hit.query["stream_id"] == "101") shortEpg() else """{"epg_listings":[]}"""
            else -> 200 to "[]"
        }
    }

    // ------------------------------------------------------------------ helpers

    private suspend fun signIn(name: String, server: String = panel.base, prefetch: Boolean = true): IptvPlaylists.SignedIn {
        val s = IptvPlaylists.signIn(server, panel.user, panel.pass, wantedName = name, prefetch = prefetch).getOrThrow()
        added += s.playlist.id
        return s
    }

    /** A films/series-only login: its own user name on the same panel (another login of the same provider, as the app asks for) */
    private suspend fun vodSignIn(name: String, prefetch: Boolean = true): IptvPlaylists.SignedIn {
        panel.vodUser = "voduser"
        val s = IptvPlaylists.signIn(panel.base, panel.vodUser!!, panel.vodPass, wantedName = name, prefetch = prefetch).getOrThrow()
        added += s.playlist.id
        return s
    }

    private suspend fun list(p: IptvPlaylist, kind: XtreamKind) = withTimeout(15_000) { XtreamLists.of(p, kind) }

    private suspend fun waitFor(what: String, ms: Long = 15_000, check: suspend () -> Boolean) {
        try {
            withTimeout(ms) { while (!check()) delay(15) }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("timed out waiting for: $what")
        }
    }

    private fun vmScope() = VmScope().also { scope?.clear(); scope = it }

    private suspend fun linksOf(apiName: String, data: String): List<com.lagradost.cloudstream3.utils.ExtractorLink> {
        val api = APIHolder.getApiFromNameNull(apiName) ?: throw AssertionError("no source named $apiName")
        val links = ArrayList<com.lagradost.cloudstream3.utils.ExtractorLink>()
        assertTrue(api.loadLinks(data, false, {}) { links += it }, "loadLinks returned false for $data")
        return links
    }

    private fun m3uFile(count: Int): File {
        val file = File.createTempFile("zap-list", ".m3u")
        file.writeText(buildString {
            append("#EXTM3U\n")
            for (i in 1..count) {
                append("""#EXTINF:-1 tvg-id="m$i" group-title="M3U Group",M3U Chan %02d""".format(i) + "\n")
                append("http://cdn.example/m3u/%02d.m3u8\n".format(i))
            }
        })
        file.deleteOnExit()
        return file
    }

    // ------------------------------------------------------------------ 1. source picker

    @Test
    fun tvSourcePickerListsTheFilmsAndSeriesOfVodOnlyAndMixedLogins() = runBlocking<Unit> {
        // a mixed login: live, films and series
        val mixed = signIn("Mixed TV", prefetch = false)
        // a films/series-only login (the provider's live actions answer with empty lists)
        val vod = vodSignIn("Vod Only", prefetch = false)
        assertEquals(true, mixed.playlist.live)
        assertEquals(false, vod.playlist.live)
        assertEquals(true, vod.playlist.movies); assertEquals(true, vod.playlist.series)

        // the list the TV source picker reads (openSourcePicker): every source that can fill Home
        val names = activity.filterProviderByPreferredMedia().map { it.name }
        assertTrue("Mixed TV" in names, names.toString())
        assertTrue("Mixed TV · Movies" in names, names.toString())
        assertTrue("Mixed TV · Series" in names, names.toString())
        assertTrue("Vod Only · Movies" in names, names.toString())
        assertTrue("Vod Only · Series" in names, names.toString())
        // a films/series-only login has no empty live source in the picker (and so no Live TV entry for it)
        assertFalse("Vod Only" in names, names.toString())
        // the three lanes of the mixed login are the kinds a films/series choice expects
        val byName = APIHolder.getApiFromNameNull("Mixed TV · Movies") as IptvApi
        assertEquals(IptvSection.Movies, byName.section)
        assertTrue(byName.supportedTypes.all { it == TvType.Movie })
        assertTrue((APIHolder.getApiFromNameNull("Vod Only · Series") as IptvApi).supportedTypes.all { it == TvType.TvSeries })
        assertTrue((APIHolder.getApiFromNameNull("Mixed TV") as IptvApi).supportedTypes.all { it == TvType.Live })
    }

    // ------------------------------------------------------------------ 2. Home + See all

    @Test
    fun tvHomeSeeAllPagesThroughFilmsSeriesAndLiveChannels() = runBlocking<Unit> {
        val s = signIn("TV Home")
        val p = s.playlist
        val scope = vmScope()
        val vm = scope.get<HomeViewModel>()
        suspend fun loadSource(name: String, vararg rows: String) {
            vm.loadAndCancel(name).join()
            waitFor("Home of $name with rows ${rows.toList()}") {
                val page = vm.page.value
                page is Resource.Success && rows.all { page.value[it]?.list?.list?.isNotEmpty() == true }
            }
        }

        // ---- films: a cold source (placeholders in mainPage) loads its rows
        loadSource("TV Home · Movies", "Action", "Drama")
        val moviesPage = (vm.page.value as Resource.Success).value
        val action = moviesPage.getValue("Action")
        assertEquals(30, action.list.list.size)
        assertTrue(action.hasNext)
        assertEquals(25, moviesPage.getValue("Drama").list.list.size)
        assertFalse(moviesPage.getValue("Drama").hasNext)
        assertEquals("Dune (2021)", action.list.list.first().name)
        assertEquals("iptv://${p.id}/movie/201", action.list.list.first().url)

        // "See all" (TvHome's row -> Route.Section -> TvSection.loadMore), through HomeViewModel.expandAndReturn
        val more: suspend () -> Pair<List<SearchResponse>, Boolean> = {
            val expanded = vm.expandAndReturn("Action")
            (expanded?.list?.list ?: action.list.list).toList() to (expanded?.hasNext ?: true)
        }
        var items = action.list.list.toList()
        var hasMore = true
        val (next1, more1) = tvSectionMerge(items, more())
        items = next1; hasMore = more1
        assertEquals(150, items.size)
        assertTrue(hasMore, "170 films: the second page (120) leaves 20 more")
        val (next2, more2) = tvSectionMerge(items, more())
        items = next2; hasMore = more2
        assertEquals(170, items.size)
        assertFalse(hasMore)
        assertEquals("Film 370", items.last().name)
        assertEquals(170, items.map { it.url }.toSet().size)
        // a film beyond the first page and beyond 120 opens and plays
        val film236 = items.first { it.name == "Film 236" }
        assertEquals("iptv://${p.id}/movie/236", film236.url)
        assertTrue(film236.type == TvType.Movie)
        val repo = APIRepository(APIHolder.getApiFromNameNull(film236.apiName)!!)
        val filmPage = (repo.load(film236.url) as Resource.Success).value as MovieLoadResponse
        assertEquals("Film 236", filmPage.name)
        assertEquals("http://127.0.0.1:${panel.port}/movie/${panel.user}/${panel.pass}/236.mkv", linksOf(filmPage.apiName, filmPage.dataUrl).single().url)

        // ---- series: 32 in one category: 30 first, 2 more
        loadSource("TV Home · Series", "Shows")
        val seriesRow = (vm.page.value as Resource.Success).value.getValue("Shows")
        assertEquals(30, seriesRow.list.list.size)
        assertTrue(seriesRow.hasNext)
        val moreSeries: suspend () -> Pair<List<SearchResponse>, Boolean> = {
            val expanded = vm.expandAndReturn("Shows")
            (expanded?.list?.list ?: seriesRow.list.list).toList() to (expanded?.hasNext ?: true)
        }
        val (seriesItems, seriesMore) = tvSectionMerge(seriesRow.list.list.toList(), moreSeries())
        assertEquals(32, seriesItems.size)
        assertFalse(seriesMore)
        val dark = seriesItems.first { it.name == "Dark" }
        assertEquals("iptv://${p.id}/series/3001", dark.url)
        val seriesPage = (APIRepository(APIHolder.getApiFromNameNull(dark.apiName)!!).load(dark.url) as Resource.Success).value as TvSeriesLoadResponse
        assertEquals("Dark", seriesPage.name)
        assertEquals(3, seriesPage.episodes.size)
        assertEquals("Show 32", seriesItems.last().name)
        assertTrue(seriesItems.last().name.isNotEmpty())

        // ---- live: News has 33 channels (30 first, 3 more); Sports has 3
        loadSource("TV Home", "News", "Sports")
        val livePage = (vm.page.value as Resource.Success).value
        val news = livePage.getValue("News")
        assertEquals(30, news.list.list.size)
        assertTrue(news.hasNext)
        assertEquals(3, livePage.getValue("Sports").list.list.size)
        assertFalse(livePage.getValue("Sports").hasNext)
        val moreNews: suspend () -> Pair<List<SearchResponse>, Boolean> = {
            val expanded = vm.expandAndReturn("News")
            (expanded?.list?.list ?: news.list.list).toList() to (expanded?.hasNext ?: true)
        }
        val (newsItems, newsMore) = tvSectionMerge(news.list.list.toList(), moreNews())
        assertEquals(33, newsItems.size)
        assertFalse(newsMore)
        val news33 = newsItems.first { it.name == "News 33" }
        assertEquals("iptv://${p.id}/live/133", news33.url)
        assertEquals("TV Home", news33.apiName)
        val liveRepo = APIRepository(APIHolder.getApiFromNameNull(news33.apiName)!!)
        val news33Page = (liveRepo.load(news33.url) as Resource.Success).value
        assertEquals("News 33", news33Page.name)
        assertEquals("http://127.0.0.1:${panel.port}/live/${panel.user}/${panel.pass}/133.m3u8", linksOf(news33.apiName, (news33Page as LiveStreamLoadResponse).dataUrl).single().url)

        // ---- a films/series-only login: its sources fill Home too
        val vod = vodSignIn("Home VOD", prefetch = false)
        assertFalse("Home VOD" in activity.filterProviderByPreferredMedia().map { it.name }, "a films/series-only login has no live source")
        assertTrue("Home VOD · Movies" in activity.filterProviderByPreferredMedia().map { it.name })
        loadSource("Home VOD · Movies", "Action", "Drama")
        val vodAction = (vm.page.value as Resource.Success).value.getValue("Action")
        assertEquals(30, vodAction.list.list.size)
        assertTrue(vodAction.hasNext)
        assertEquals("iptv://${vod.playlist.id}/movie/201", vodAction.list.list.first().url)
        loadSource("Home VOD · Series", "Shows")
        assertEquals(30, (vm.page.value as Resource.Success).value.getValue("Shows").list.list.size)
    }

    // ------------------------------------------------------------------ 3. search

    @Test
    fun tvSearchFindsIptvFilmsSeriesAndChannelsAndTheyOpenAndPlay() = runBlocking<Unit> {
        val mixed = signIn("Search TV")
        val p = mixed.playlist
        val vod = vodSignIn("Search VOD", prefetch = false)
        val scope = vmScope()
        val vm = scope.get<SearchViewModel>()

        suspend fun search(query: String, expectSource: String): List<SearchResponse> {
            vm.searchAndCancel(query)
            waitFor("search '$query' with a result from $expectSource") {
                val map = vm.currentSearch.value
                !map.isNullOrEmpty() && map[expectSource]?.list?.isNotEmpty() == true
            }
            // every IPTV source that has the title in its list has answered by now (the other lanes may take a moment on the first search)
            delay(150)
            val map = vm.currentSearch.value.orEmpty()
            return tvFlattenSearch(map.map { it.key to it.value.list })
        }

        // a film: the card opens its title page and plays its real address
        val dune = search("dune", "Search TV · Movies").first { it.name == "Dune (2021)" && it.apiName == "Search TV · Movies" }
        assertEquals("iptv://${p.id}/movie/201", dune.url)
        val dunePage = (APIRepository(APIHolder.getApiFromNameNull(dune.apiName)!!).load(dune.url) as Resource.Success).value as MovieLoadResponse
        assertEquals("Dune (2021)", dunePage.name)
        assertEquals("http://127.0.0.1:${panel.port}/movie/${panel.user}/${panel.pass}/201.mkv", linksOf(dunePage.apiName, dunePage.dataUrl).single().url)
        // the films/series-only login's film source is searched as well
        waitFor("Search VOD · Movies answers") { vm.currentSearch.value?.get("Search VOD · Movies")?.list?.isNotEmpty() == true }
        val vodDune = vm.currentSearch.value!!.getValue("Search VOD · Movies").list.first()
        assertEquals("iptv://${vod.playlist.id}/movie/201", vodDune.url)
        assertEquals("Dune (2021)", (APIRepository(APIHolder.getApiFromNameNull(vodDune.apiName)!!).load(vodDune.url) as Resource.Success).value.name)

        // a series: opens with its episodes, the first episode plays
        val dark = search("dark", "Search TV · Series").first { it.name == "Dark" && it.apiName == "Search TV · Series" }
        assertEquals("iptv://${p.id}/series/3001", dark.url)
        val darkPage = (APIRepository(APIHolder.getApiFromNameNull(dark.apiName)!!).load(dark.url) as Resource.Success).value as TvSeriesLoadResponse
        assertEquals(listOf("iptv://${p.id}/episode/4001.mkv", "iptv://${p.id}/episode/4002.mp4", "iptv://${p.id}/episode/4003.mp4"), darkPage.episodes.map { it.data })
        assertEquals("http://127.0.0.1:${panel.port}/series/${panel.user}/${panel.pass}/4001.mkv", linksOf(darkPage.apiName, darkPage.episodes[0].data).single().url)

        // a live channel past the first 30 of its group is found by name and plays
        val news33 = search("news 33", "Search TV").first { it.name == "News 33" }
        assertEquals("iptv://${p.id}/live/133", news33.url)
        val newsPage = (APIRepository(APIHolder.getApiFromNameNull(news33.apiName)!!).load(news33.url) as Resource.Success).value as LiveStreamLoadResponse
        assertEquals("News 33", newsPage.name)
        assertEquals("http://127.0.0.1:${panel.port}/live/${panel.user}/${panel.pass}/133.m3u8", linksOf(news33.apiName, newsPage.dataUrl).single().url)
        vm.clearSearch()
    }

    // ------------------------------------------------------------------ 4. live channel switching

    @Test
    fun liveChannelSwitchingUsesOnlyTheLiveSourceOfTheSamePlaylistForXtreamAndM3u() = runBlocking<Unit> {
        val s = signIn("Zap TV", prefetch = false)
        val p = s.playlist
        val liveName = "Zap TV"
        val api = APIHolder.getApiFromNameNull(liveName) as IptvApi
        assertEquals(IptvSection.Live, api.section)

        // open channel 30 by its title address (the real caller: APIRepository.load), then list the channels it can change to
        val repo = APIRepository(api)
        val page30 = (repo.load("iptv://${p.id}/live/130") as Resource.Success).value as LiveStreamLoadResponse
        assertTrue(IptvLiveChannels.isLiveChannel(page30))
        val listing = IptvLiveChannels.of(page30)!!
        assertEquals(36, listing.items.size) // 33 News + 3 Sports; the list is the whole playlist, not the first page of 30
        assertEquals(29, listing.current)
        assertEquals("News 30", listing.items[listing.current].channel.name)
        assertTrue(listing.hasPrev && listing.hasNext)
        // in playlist order: the films/series lanes are nowhere in it
        assertEquals("News 33", listing.items[32].channel.name)
        assertEquals("Sports 01", listing.items[33].channel.name)
        assertTrue(listing.items.all { it.url.startsWith("iptv://${p.id}/live/") }, "every channel belongs to this playlist")

        // TV's channel up/down: from channel 30 three steps up pass channel 31, 32 and reach 33 (past the first 30 channels)
        var live = listing
        repeat(3) { live = live.at(live.current + 1) }
        assertEquals(32, live.current)
        assertEquals("News 33", live.items[live.current].channel.name)
        // (the sports channels come after the news group: channel up goes on to them, and stops at the last channel of the playlist)
        assertTrue(live.hasNext && live.hasPrev)
        assertEquals("Sports 01", live.items[live.current + 1].channel.name)
        assertFalse(live.at(35).hasNext)
        assertFalse(live.at(0).hasPrev)
        // the player plays the target channel through a generator for that channel on the same live source (PlayerSession.switchLiveChannel)
        val target = live.items[live.current]
        val targetPage = IptvLiveChannels.page(live, live.current)!!
        assertEquals("News 33", targetPage.name)
        assertEquals("iptv://${p.id}/live/133", targetPage.url)
        assertEquals("iptv://${p.id}/live/133", target.episode.data)
        assertEquals(liveName, target.episode.apiName)
        assertEquals(TvType.Live, target.episode.tvType)
        assertFalse(target.episode.tvType.isEpisodeBased())
        assertEquals(33, target.episode.episode)
        val pgvm = PlayerGeneratorViewModel()
        pgvm.attachGenerator(RepoLinkGenerator(listOf(target.episode), page = targetPage), 0)
        pgvm.loadLinks()
        waitFor("links of News 33") { pgvm.state.links.isNotEmpty() }
        assertEquals("http://127.0.0.1:${panel.port}/live/${panel.user}/${panel.pass}/133.m3u8", pgvm.state.links.single().first?.url)
        assertEquals(target.episode.id, pgvm.state.generatorState?.id)
        assertEquals("News 33", (pgvm.state.generatorState?.meta as com.lagradost.cloudstream3.ui.result.ResultEpisode).name)
        assertFalse(pgvm.hasNextEpisode() == true, "a channel switch is not an episode of the one before")
        // a channel of the sports group works the same way
        val sports = IptvLiveChannels.page(live.at(33), 33)!!
        assertEquals("Sports 01", sports.name)
        assertEquals("iptv://${p.id}/live/201", sports.url)

        // only the live source: a film or series page never gives channels, and a channel page of another playlist is refused
        val moviesApi = APIHolder.getApiFromNameNull("Zap TV · Movies") as IptvApi
        assertEquals(IptvSection.Movies, moviesApi.section)
        val moviePage = (APIRepository(moviesApi).load("iptv://${p.id}/movie/201") as Resource.Success).value
        assertFalse(IptvLiveChannels.isLiveChannel(moviePage))
        assertNull(IptvLiveChannels.of(moviePage))
        val seriesPage = (APIRepository(APIHolder.getApiFromNameNull("Zap TV · Series")!!).load("iptv://${p.id}/series/3001") as Resource.Success).value
        assertFalse(IptvLiveChannels.isLiveChannel(seriesPage))
        assertNull(IptvLiveChannels.of(seriesPage))
        val foreign = with(api) { newLiveStreamLoadResponse("Elsewhere", "iptv://anotherlogin/live/101", "iptv://anotherlogin/live/101") { } }
        assertNull(IptvLiveChannels.of(foreign), "a channel address of another playlist is not listed under this source")
        assertNull(IptvLiveChannels.of(null))

        // a second live login (another server) lists only its own channels and builds its links on its own server
        val other = TvFakePanel()
        other.answer = { hit -> answer(hit) }
        try {
            val s2 = IptvPlaylists.signIn(other.base, panel.user, panel.pass, wantedName = "Zap TV Two", prefetch = false).getOrThrow()
            added += s2.playlist.id
            val api2 = APIHolder.getApiFromNameNull("Zap TV Two") as IptvApi
            val pageOther = (APIRepository(api2).load("iptv://${s2.playlist.id}/live/133") as Resource.Success).value
            val list2 = IptvLiveChannels.of(pageOther)!!
            assertEquals(36, list2.items.size)
            assertTrue(list2.items.all { it.url.startsWith("iptv://${s2.playlist.id}/live/") && it.episode.apiName == "Zap TV Two" })
            val p2 = IptvLiveChannels.page(list2.at(0), 0)!!
            assertEquals("iptv://${s2.playlist.id}/live/101", p2.url)
            val links2 = linksOf("Zap TV Two", list2.items[0].episode.data)
            assertEquals("http://127.0.0.1:${other.port}/live/${panel.user}/${panel.pass}/101.m3u8", links2.single().url)
            // the first login's list and links are untouched by the second
            assertEquals("http://127.0.0.1:${panel.port}/live/${panel.user}/${panel.pass}/133.m3u8", linksOf(liveName, target.episode.data).single().url)
        } finally {
            other.close()
        }

        // ---- M3U playlist: the same channel list and switching, with the channel's own URL
        val m3u = m3uFile(35)
        val m3uPlaylist = IptvPlaylists.add(m3u.absolutePath, "Zap M3U").getOrThrow().first
        m3u.delete()
        added += m3uPlaylist.id
        assertEquals(false, m3uPlaylist.xtream)
        val m3uApi = APIHolder.getApiFromNameNull("Zap M3U") as IptvApi
        assertEquals(IptvSection.Live, m3uApi.section)
        val m3uPage = (APIRepository(m3uApi).load("http://cdn.example/m3u/33.m3u8") as Resource.Success).value as LiveStreamLoadResponse
        assertTrue(IptvLiveChannels.isLiveChannel(m3uPage))
        val m3uList = IptvLiveChannels.of(m3uPage)!!
        assertEquals(35, m3uList.items.size)
        assertEquals(32, m3uList.current)
        assertEquals("M3U Chan 33", m3uList.items[m3uList.current].channel.name)
        assertEquals("http://cdn.example/m3u/33.m3u8", m3uList.items[m3uList.current].url)
        assertEquals("M3U Chan 35", m3uList.items[34].channel.name)
        // two channel steps up from 33 reach 35, past the first 30 channels; the page and the generator play the M3U URL itself
        val m3uTargetIndex = m3uList.at(m3uList.current + 2).current
        assertEquals(34, m3uTargetIndex)
        val m3uItem = m3uList.items[m3uTargetIndex]
        val m3uTargetPage = IptvLiveChannels.page(m3uList, m3uTargetIndex)!!
        assertEquals("M3U Chan 35", m3uTargetPage.name)
        assertEquals("http://cdn.example/m3u/35.m3u8", m3uTargetPage.url)
        assertEquals("Zap M3U", m3uItem.episode.apiName)
        assertEquals(TvType.Live, m3uItem.episode.tvType)
        val m3uVm = PlayerGeneratorViewModel()
        m3uVm.attachGenerator(RepoLinkGenerator(listOf(m3uItem.episode), page = m3uTargetPage), 0)
        m3uVm.loadLinks()
        waitFor("links of M3U Chan 35") { m3uVm.state.links.isNotEmpty() }
        assertEquals("http://cdn.example/m3u/35.m3u8", m3uVm.state.links.single().first?.url)
        // a page of another M3U playlist is not taken for this one's channel
        assertNull(IptvLiveChannels.of((APIRepository(m3uApi).load("http://elsewhere.example/other/1.m3u8") as? Resource.Success)?.value?.takeIf { it is LiveStreamLoadResponse }))
    }

    // ------------------------------------------------------------------ 5. films and episodes: VOD ids, resume, controls

    @Test
    fun filmsAndEpisodesUseVodPlaybackIdsAndResumeThroughTheTitleModel() = runBlocking<Unit> {
        val s = signIn("VOD TV")
        val p = s.playlist
        list(p, XtreamKind.Movies); list(p, XtreamKind.Series)
        val ctx = activity

        // ---- a film never played: the result model has it in its movie slot, not in an episode list
        val vm = ResultViewModel2()
        vm.load(ctx, "iptv://${p.id}/movie/201", "VOD TV · Movies", false, DubStatus.Subbed, null, loadTrailers = false).join()
        waitFor("film page") { vm.page.value is Resource.Success && vm.movie.value is Resource.Success }
        val movie = (vm.movie.value as Resource.Success).value.second
        assertEquals("Dune (2021)", movie.name)
        assertEquals(TvType.Movie, movie.tvType)
        assertTrue(movie.tvType.isMovieType())
        assertFalse(movie.tvType.isLiveStream())
        assertNull((vm.episodes.value as? Resource.Success)?.value, "a film has no episode list")
        // what TvDetails' Play button picks: the film's item (it used to be null for a film without saved progress)
        assertEquals(movie.id, tvPlayTarget(null, movie, emptyList())?.id)
        // the player opens it through a generator of its own; the generator's id is the film's saved id
        val movieApiName = "VOD TV · Movies"
        val moviePage = (APIRepository(APIHolder.getApiFromNameNull(movieApiName)!!).load("iptv://${p.id}/movie/201") as Resource.Success).value as MovieLoadResponse
        val filmVm = PlayerGeneratorViewModel()
        filmVm.attachGenerator(RepoLinkGenerator(listOf(movie), page = moviePage), 0)
        filmVm.loadLinks()
        waitFor("film links") { filmVm.state.links.isNotEmpty() }
        assertEquals(movie.id, filmVm.state.generatorState?.id)
        assertEquals("http://127.0.0.1:${panel.port}/movie/${panel.user}/${panel.pass}/201.mkv", filmVm.state.links.single().first?.url)
        assertFalse(filmVm.hasNextEpisode() == true)
        // progress saved under that id (the way the player saves it) comes back on the page, and the play target is then the resume item
        DataStoreHelper.setViewPosAndResume(movie.id, 12 * 60_000L, 100 * 60_000L, movie, null)
        val vm2 = ResultViewModel2()
        vm2.load(ctx, "iptv://${p.id}/movie/201", movieApiName, false, DubStatus.Subbed, null, loadTrailers = false).join()
        waitFor("film resume") { vm2.resumeWatching.value?.result?.id == movie.id && vm2.movie.value is Resource.Success }
        val resumed = vm2.resumeWatching.value!!
        assertNotNull(resumed.progress)
        assertEquals(movie.id, tvPlayTarget(resumed.result, movie, emptyList())?.id)
        assertEquals(12 * 60_000L, (vm2.movie.value as Resource.Success).value.second.position)

        // ---- episodes: saved ids follow the stream id; resume picks the episode left half watched
        val seriesUrl = "iptv://${p.id}/series/3001"
        val svm = ResultViewModel2()
        svm.load(ctx, seriesUrl, "VOD TV · Series", false, DubStatus.Subbed, null, loadTrailers = false).join()
        waitFor("series page") { svm.page.value is Resource.Success && svm.episodes.value is Resource.Success }
        // season 1 is the season on the page: its two episodes, in order
        val eps = (svm.episodes.value as Resource.Success).value
        assertEquals(listOf("Secrets", "Lies"), eps.map { it.name })
        assertEquals(listOf(1, 2), eps.map { it.episode })
        assertEquals(listOf(1, 1), eps.map { it.season })
        assertEquals(listOf("iptv://${p.id}/episode/4001.mkv", "iptv://${p.id}/episode/4002.mp4"), eps.map { it.data })
        assertTrue(eps.all { it.tvType == TvType.TvSeries && !it.tvType.isMovieType() && !it.tvType.isLiveStream() })
        // the ids the title model gave the episodes are the stream-id ids (the provider's renumbering cannot move saved progress)
        val titleId = "iptv-${p.id}-series-3001".hashCode()
        assertEquals(listOf("4001", "4002").map { IptvIds.episodeId(titleId, "iptv://${p.id}/episode/$it.mkv") }, eps.map { it.id })
        assertEquals(2, eps.map { it.id }.toSet().size)
        // the second season's episode is the stream 4003's id (the provider's third episode)
        svm.changeSeason(2)
        waitFor("season 2 of the series") {
            val list = (svm.episodes.value as? Resource.Success)?.value
            list != null && list.size == 1 && list[0].data == "iptv://${p.id}/episode/4003.mp4"
        }
        assertEquals(IptvIds.episodeId(titleId, "iptv://${p.id}/episode/4003.mp4"), (svm.episodes.value as Resource.Success).value.single().id)
        svm.changeSeason(1)
        waitFor("season 1 of the series") { (svm.episodes.value as? Resource.Success)?.value?.size == 2 }
        // no saved progress: the Play button takes the first episode
        assertEquals(eps[0].id, tvPlayTarget(null, null, eps)?.id)
        // episode 2 left at 20 %: it is saved under its own id and comes back as the resume target
        val ep2 = eps[1]
        DataStoreHelper.setViewPosAndResume(ep2.id, 10 * 60_000L, 50 * 60_000L, ep2, null)
        val svm2 = ResultViewModel2()
        svm2.load(ctx, seriesUrl, "VOD TV · Series", false, DubStatus.Subbed, null, loadTrailers = false).join()
        waitFor("series resume") { svm2.resumeWatching.value?.result?.id == ep2.id && svm2.episodes.value is Resource.Success }
        val epsAfter = (svm2.episodes.value as Resource.Success).value
        val resumedEp = svm2.resumeWatching.value!!.result!!
        assertEquals(ep2.id, resumedEp.id)
        assertEquals(2, resumedEp.episode)
        assertEquals("Lies", resumedEp.name)
        assertEquals(ep2.id, tvPlayTarget(resumedEp, null, epsAfter)?.id)
        assertEquals(10 * 60_000L, resumedEp.position)
        // the player gets the season's episodes with the half-watched one at its place (index 1): its id and its link are that episode's
        val epVm = PlayerGeneratorViewModel()
        epVm.attachGenerator(RepoLinkGenerator(eps, page = (APIRepository(APIHolder.getApiFromNameNull("VOD TV · Series")!!).load(seriesUrl) as Resource.Success).value), 1)
        epVm.loadLinks()
        waitFor("episode links") { epVm.state.links.isNotEmpty() }
        assertEquals("http://127.0.0.1:${panel.port}/series/${panel.user}/${panel.pass}/4002.mp4", epVm.state.links.single().first?.url)
        assertEquals(ep2.id, epVm.state.generatorState?.id)
        // from the first episode there is a next episode (the player's Next button and autoplay); the last episode of the season has none
        val nextVm = PlayerGeneratorViewModel()
        nextVm.attachGenerator(RepoLinkGenerator(eps, page = (APIRepository(APIHolder.getApiFromNameNull("VOD TV · Series")!!).load(seriesUrl) as Resource.Success).value), 0)
        assertTrue(nextVm.hasNextEpisode() == true)
        nextVm.loadThisEpisode(1)
        nextVm.loadLinks()
        waitFor("second episode links") { nextVm.state.links.isNotEmpty() }
        assertEquals(ep2.id, nextVm.state.generatorState?.id)
        assertEquals("http://127.0.0.1:${panel.port}/series/${panel.user}/${panel.pass}/4002.mp4", nextVm.state.links.single().first?.url)
        assertFalse(nextVm.hasNextEpisode() == true)
        // TV's VOD controls show for films and episodes (not live)
        assertTrue(TvPlayerBar.buttons(hasNext = true, hasSkip = false, live = movie.tvType.isLiveStream()).contains(TvPlayerButton.Rewind))
        assertTrue(TvPlayerBar.buttons(hasNext = true, hasSkip = false, live = ep2.tvType.isLiveStream()).contains(TvPlayerButton.Forward))
    }
}

private fun bootOnce() {
    if (!AndroidRuntime.isInitialized || CloudStreamApp.context == null || ContextImpl.appResourceTable == null) {
        val freshDir = if (AndroidRuntime.isInitialized) null else File.createTempFile("tv-xtream-test-data", "").also {
            it.delete(); it.mkdirs(); it.deleteOnExit()
        }
        DesktopBootstrap.init(freshDir ?: AndroidRuntime.dataDir)
    }
}
