package com.lagradost.desktop.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream3.newLiveStreamLoadResponse
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.ui.player.RepoLinkGenerator
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.NativeKeys
import com.lagradost.desktop.core.Entry
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.iptv.IptvPlaylists
import com.lagradost.desktop.iptv.ExtensionLiveTv
import com.lagradost.desktop.iptv.XtreamLists
import com.lagradost.desktop.isolate.Isolation
import com.lagradost.desktop.isolate.IsolationSerde
import com.lagradost.desktop.isolate.ProviderDescriptor
import com.lagradost.desktop.isolate.RemoteMainAPI
import com.lagradost.desktop.net.PluginLoadState
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.screens.player.tvPlayerScreenForTest
import com.lagradost.desktop.ui.tv.LiveTvScreen
import com.lagradost.desktop.ui.tv.TvNav
import com.lagradost.desktop.ui.tv.TvOverlays
import com.lagradost.desktop.ui.tv.TvShell
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.awt.EventQueue
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A login whose server only has live channels (35 news channels in one group and 2 sports channels in another; the film and series lists are
 * empty): signing in shows the account status on the card, adds only the live source (no Movies or Series sources), Live TV opens with the
 * channels, picking a group and opening a channel keeps the group and the channels when Back returns.
 */
class TvLiveOnlyUiTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var panel: TvFakePanel
    private var savedAllowed: Set<String> = emptySet()
    private var oldRoot: () -> File = { File(".") }
    private val added = ArrayList<String>()
    private var clock = 10_000L
    private lateinit var catcher: FocusRequester
    private var savedNativeUi = false
    private var savedHomePage: String? = null
    private val registered = mutableListOf<MainAPI>()

    private class LiveExtension(
        override var name: String,
        private val slow: Boolean = false,
        private val beforeRead: suspend (Int) -> Unit = {},
    ) : MainAPI() {
        override var mainUrl = "https://live-extension.example.test"
        override val supportedTypes = setOf(TvType.Live)
        override val hasMainPage = true
        val tunes = AtomicInteger()
        val catalogReads = AtomicInteger()
        @Volatile var channelName = "Community One"

        init { sourcePlugin = "$name.cs3" }

        override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
            beforeRead(catalogReads.incrementAndGet())
            if (slow) awaitCancellation()
            val cards = if (channelName.isBlank()) emptyList() else listOf(newLiveSearchResponse(channelName, "$mainUrl/one"))
            return newHomePageResponse("Community", cards, hasNext = false)
        }

        override suspend fun load(url: String) = newLiveStreamLoadResponse("Community One", url, "token-${tunes.incrementAndGet()}")
    }

    private fun register(api: MainAPI) {
        registered += api
        APIHolder.allProviders.add(api)
        PluginLoadState.onPluginsChanged()
    }

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-live-only-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        savedNativeUi = com.lagradost.desktop.core.NativeUi.active
        com.lagradost.desktop.core.NativeUi.active = true
        savedAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = savedAllowed + "127.0.0.1"
        oldRoot = XtreamLists.root
        val dir = Files.createTempDirectory("tv-live-only-lists").toFile()
        XtreamLists.root = { File(dir, "iptv") }
        savedHomePage = com.lagradost.cloudstream3.utils.DataStoreHelper.currentHomePage
        com.lagradost.cloudstream3.utils.DataStoreHelper.currentHomePage = null
        panel = TvFakePanel()
        panel.answer = { hit -> answer(hit) }
        clock = 10_000L
        TvInput.resetForTest { clock }
        TvOverlays.reset()
        TvNav.reset()
        Overlays.dialogs.clear()
        InputMode.keyboard = false
        TvMode.setForTest(true)
        com.lagradost.desktop.ui.screens.home.HomeLayout.setMixed(emptyList())
        com.lagradost.desktop.ui.screens.home.HomeLayout.clearMixedCache()
        IptvPlaylists.load()
        EventQueue.invokeAndWait {
            Navigator.stack.forEach { it.vms.clear() }
            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Home))
        }
    }

    @After
    fun tearDown() {
        tvPlayerScreenForTest = null
        ExtensionLiveTv.installed(registered).forEach { ExtensionLiveTv.setEnabled(it, true) }
        APIHolder.allProviders.removeAll(registered.toSet())
        if (registered.isNotEmpty()) PluginLoadState.onPluginsChanged()
        added.forEach { runCatching { IptvPlaylists.remove(it) } }
        added.clear()
        runCatching { panel.close() }
        XtreamLists.root = oldRoot
        PrivateNetworkGuard.testAllowedHosts = savedAllowed
        com.lagradost.desktop.core.NativeUi.active = savedNativeUi
        runCatching { com.lagradost.cloudstream3.utils.DataStoreHelper.currentHomePage = savedHomePage }
        TvMode.setForTest(false)
        TvOverlays.reset()
        TvInput.resetForTest()
        TvNav.reset()
        NativeKeys.focusManager = null
        InputMode.keyboard = false
        EventQueue.invokeAndWait {
            Navigator.stack.forEach { it.vms.clear() }
            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Home))
        }
    }

    private fun answer(hit: TvFakePanel.Hit): Pair<Int, String> {
        if (hit.path == "/xmltv.php") return 404 to ""
        if (hit.path != "/player_api.php") return 404 to "not found"
        if (hit.query["username"] != panel.user || hit.query["password"] != panel.pass) return 200 to """{"user_info":{"auth":0}}"""
        val live = ((1..35).map { i -> """{"name":"News $i","stream_id":${100 + i},"stream_icon":"","category_id":"1","epg_channel_id":"n$i","tv_archive":0}""" } +
            (1..2).map { i -> """{"name":"Sports $i","stream_id":${200 + i},"stream_icon":"","category_id":"2","epg_channel_id":"s$i","tv_archive":0}""" })
            .joinToString(prefix = "[", postfix = "]")
        return when (hit.query["action"].orEmpty()) {
            "" -> 200 to """{"user_info":{"username":"${panel.user}","password":"${panel.pass}","auth":1,"status":"Active","exp_date":"1893456000","active_cons":"1","max_connections":"2","allowed_output_formats":["m3u8","ts"]}}"""
            "get_live_categories" -> 200 to """[{"category_id":"1","category_name":"News"},{"category_id":"2","category_name":"Sports"}]"""
            "get_live_streams" -> 200 to live
            "get_vod_categories" -> 200 to "[]"
            "get_series_categories" -> 200 to "[]"
            "get_vod_streams" -> 200 to "[]"
            "get_series" -> 200 to "[]"
            "get_vod_info" -> 200 to """{"info":{"name":"x"},"movie_data":{}}"""
            "get_series_info" -> 200 to """{"info":{"name":"x"},"episodes":{}}"""
            "get_short_epg" -> 200 to """{"epg_listings":[]}"""
            else -> 200 to "[]"
        }
    }

    private fun flushEdt() {
        if (!EventQueue.isDispatchThread()) repeat(2) { EventQueue.invokeAndWait { } }
    }

    private fun frames(n: Int = 3) {
        repeat(n) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
    }

    private fun waitFor(timeoutMs: Long = 8_000L, what: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            flushEdt()
            frames(1)
            if (what()) return
            Thread.sleep(25)
        }
        assertTrue(what(), "timed out after ${timeoutMs}ms")
    }

    private fun startShell() {
        compose.setContent {
            FluentTheme {
                val fm = LocalFocusManager.current
                SideEffect { NativeKeys.focusManager = fm }
                val catch = remember { FocusRequester() }
                catcher = catch
                Box(
                    Modifier.requiredSize(960.dp, 540.dp).background(Fluent.colors.bg)
                        .onPreviewKeyEvent { NativeKeys.onPreviewKey(it) }.onKeyEvent { NativeKeys.onKey(it) },
                ) {
                    TvShell()
                    Box(Modifier.size(1.dp).focusRequester(catch).focusable().testTag("tv-live-catcher"))
                }
            }
        }
        compose.waitForIdle()
        frames(3)
        compose.runOnIdle { runCatching { catcher.requestFocus() } }
        frames(2)
    }

    private fun press(key: Key, times: Int = 1) {
        repeat(times) {
            compose.waitForIdle()
            clock += 400
            if (compose.onAllNodes(androidx.compose.ui.test.isFocused()).fetchSemanticsNodes().isNotEmpty()) {
                compose.onNode(androidx.compose.ui.test.isFocused()).performKeyInput { pressKey(key) }
            } else {
                compose.runOnIdle { runCatching { catcher.requestFocus() } }
                compose.waitForIdle()
                compose.onNodeWithTag("tv-live-catcher").performKeyInput { pressKey(key) }
            }
            flushEdt()
            frames(2)
        }
    }

    private fun hasText(text: String, substring: Boolean = false): Boolean = runCatching { compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    private fun hasTag(tag: String): Boolean = runCatching { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    private fun routeIs(clazz: Class<out Route>): Boolean = Navigator.current.route::class.java == clazz

    private fun openNav(item: String) {
        // Up walks to the first row of the page and then to the navigation bar
        for (i in 0 until 24) { if (TvNav.focused) break; press(Key.DirectionUp) }
        assertTrue(TvNav.focused, "Up from the page must focus the navigation (route=${Navigator.current.route}, cursor=${(Navigator.current.uiState.peek("tv.cursor") as? TvCursor)?.let { "${it.row}/${it.item}" }}, sub=${Navigator.current.uiState.peek("tvsettings:sub")}, focused=${compose.onAllNodes(androidx.compose.ui.test.isFocused()).fetchSemanticsNodes().size})")
        var guard = 0
        while (TvNav.cursor.item != item && guard++ < 10) press(Key.DirectionRight)
        guard = 0
        while (TvNav.cursor.item != item && guard++ < 10) press(Key.DirectionLeft)
        assertEquals(item, TvNav.cursor.item, "the navigation must reach $item")
        press(Key.Enter)
        flushEdt()
        frames(3)
    }

    @Test
    fun groupChipsArePrefixedSoAGroupNamedAllIsNotTheAllChip() {
        // the All chip and a channel group literally named "all" get different keys (with plain names both were "all": the cursor could not
        // tell them apart and picking the group went to All)
        val all = com.lagradost.desktop.ui.tv.TV_LIVE_GROUP_ALL
        val groupAll = com.lagradost.desktop.ui.tv.tvLiveGroupKey("all")
        assertEquals("\u0000all", all, "the All chip has a key no channel group name can have")
        assertTrue(groupAll != all, "the group named all has a key of its own: $groupAll")
        assertTrue(com.lagradost.desktop.ui.tv.tvLiveGroupKey("Sports") != all)
        assertEquals(null, com.lagradost.desktop.ui.tv.tvLiveGroupOf(all), "the All chip stands for no group filter")
        assertEquals("all", com.lagradost.desktop.ui.tv.tvLiveGroupOf(groupAll), "the group named all stands for itself")
        assertEquals("Sports", com.lagradost.desktop.ui.tv.tvLiveGroupOf(com.lagradost.desktop.ui.tv.tvLiveGroupKey("Sports")))
    }

    @Test
    fun installedExtensionsOpenLiveTvAndTheRemoteTunesWithoutWaitingForASlowProvider() {
        val fast = LiveExtension("Community TV fixture")
        register(LiveExtension("A slow TV fixture", slow = true))
        register(fast)
        tvPlayerScreenForTest = { _, _ -> true }
        startShell()
        openNav("livetv")
        waitFor { hasText("Community One") && hasText("Community TV fixture") && hasText("Community") }
        assertEquals(0, fast.tunes.get(), "Browsing must only read the catalog")

        press(Key.DirectionDown)
        press(Key.Enter)
        waitFor { Navigator.current.route is Route.Player }
        val generator = (Navigator.current.route as Route.Player).generator as RepoLinkGenerator
        assertEquals("token-1", generator.videos.single().data)
        assertEquals("Community One", generator.liveQueue?.episode(0)?.name)
        assertEquals(1, fast.tunes.get())

        EventQueue.invokeAndWait { Navigator.back() }
        waitFor { Navigator.current.route is Route.LiveTv && hasText("Community One") }
        press(Key.Menu)
        waitFor { hasTag("live-provider-${fast.name}") }
        val toggle = hasTestTag("live-provider-${fast.name}")
        repeat(10) {
            if (compose.onAllNodes(toggle and isFocused()).fetchSemanticsNodes().isEmpty()) press(Key.DirectionDown)
        }
        assertTrue(compose.onAllNodes(toggle and isFocused()).fetchSemanticsNodes().isNotEmpty(), "Remote reaches the provider switch")
        press(Key.Enter)
        compose.onNodeWithTag("live-provider-${fast.name}").assertIsOff()
    }

    @Test
    fun sandboxedDownloadAndUnloadUpdateAnAlreadyOpenLiveTvPage() = runBlocking<Unit> {
        val existing = LiveExtension("Existing live provider")
        register(existing)
        startShell()
        openNav("livetv")
        waitFor { hasText("Community One") }
        val liveEntry = Navigator.current
        val version = PluginLoadState.state.value.revision
        val directory = Files.createTempDirectory("live-tv-install").toFile()
        val file = File(directory, "live.cs3")
        val archive = ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use {
                it.putNextEntry(ZipEntry("manifest.json"))
                it.write("""{"name":"LiveInstallFixture","version":14,"requiresResources":false}""".toByteArray())
                it.closeEntry()
            }
        }.toByteArray()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/live.cs3") { exchange -> exchange.use {
                it.sendResponseHeaders(200, archive.size.toLong())
                it.responseBody.write(archive)
            } }
            start()
        }
        val tryLoad = PluginManager.tryLoadPlugin
        try {
            PluginManager.tryLoadPlugin = { installed, _ ->
                val definition = ProviderDescriptor(
                    name = "Runtime live fixture", mainUrl = "https://runtime-live.example.test",
                    types = listOf("Live"), hasMainPage = true,
                    mainPage = listOf(ProviderDescriptor.MainPageDescriptor("All stations", "/live")),
                )
                val api = RemoteMainAPI(RemoteMainAPI.Meta.from(installed.absolutePath, definition), rpcCall = { op, _, _, _ ->
                    assertEquals("mainPage", op)
                    val card = object : MainAPI() { override var name = definition.name }
                        .newLiveSearchResponse("New station", "${definition.mainUrl}/one")
                    val shelf = mapper.createObjectNode().put("name", "All stations").put("horizontal", false)
                    shelf.putArray("list").add(IsolationSerde.write(card, SearchResponse::class.java))
                    mapper.createObjectNode().put("hasNext", false).also { it.putArray("lists").add(shelf) }
                })
                // Same host registry writes as Isolation.tryLoad, but no AppContainer or actual extension is needed.
                registered += api
                APIHolder.allProviders.add(api)
                APIHolder.addPluginMapping(api)
                true
            }
            assertTrue(PluginManager.downloadPlugin(
                DesktopBootstrap.activity, "http://127.0.0.1:${server.address.port}/live.cs3", null,
                "LiveInstallFixture-${System.nanoTime()}", file, true,
            ))
            waitFor { hasText("New station") && hasText("Runtime live fixture") && hasText("All stations") }
            assertTrue(PluginLoadState.state.value.revision > version)
            assertTrue(Navigator.current === liveEntry)
            assertEquals(1, existing.catalogReads.get(), "Installing a provider must not reload other catalogs")

            Isolation.unload(file.absolutePath)
            waitFor { !hasText("New station") && hasText("Community One") }
            assertEquals(1, existing.catalogReads.get())
        } finally {
            PluginManager.tryLoadPlugin = tryLoad
            if (file.exists()) PluginManager.deletePlugin(file)
            server.stop(0)
            directory.delete()
        }
    }

    @Test
    fun leavingLiveTvCancelsAnUnfinishedCatalogAndBackReadsItAgain() {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val api = LiveExtension("Cancellable live fixture", beforeRead = { attempt ->
            if (attempt == 1) {
                started.complete(Unit)
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            }
        })
        register(api)
        startShell()
        openNav("livetv")
        waitFor { started.isCompleted }
        val liveEntry = Navigator.current
        EventQueue.invokeAndWait { Navigator.go(Route.Search()) }
        waitFor { cancelled.isCompleted && Navigator.current.route is Route.Search }
        EventQueue.invokeAndWait { Navigator.back() }
        waitFor { Navigator.current === liveEntry && hasText("Community One") }
        assertEquals(2, api.catalogReads.get())
    }

    @Test
    fun classicLiveTvShowsPlaylistsAndExtensionsTogetherAndObservesTheSharedToggle() = runBlocking<Unit> {
        val file = Files.createTempFile("classic-live", ".m3u")
        Files.writeString(file, "#EXTM3U\n#EXTINF:-1 group-title=\"Local\",Playlist One\nhttps://playlist.example.test/one.m3u8\n")
        try {
            val playlist = IptvPlaylists.add(file.toString(), wantedName = "Classic M3U fixture").getOrThrow().first
            added += playlist.id
            val api = LiveExtension("Classic TV fixture").apply { channelName = "" }
            register(api)
            TvMode.setForTest(false)
            // Render the two entry points in the same scene so the Settings switch can change a mounted catalog.
            compose.setContent {
                FluentTheme {
                    androidx.compose.foundation.layout.Row(Modifier.fillMaxSize()) {
                        Box(Modifier.weight(2f)) { LiveTvScreen() }
                        Box(Modifier.weight(1f)) { com.lagradost.desktop.ui.screens.settings.LiveProviderSwitches() }
                    }
                }
            }
            waitFor { hasText("1 channels") && hasText("Playlist One") && !hasText("Reading sources…") }
            api.channelName = "Community One"
            Files.writeString(file, "#EXTM3U\n#EXTINF:-1 group-title=\"Local\",Playlist Two\nhttps://playlist.example.test/two.m3u8\n")
            compose.onNodeWithText("Refresh").performClick()
            waitFor { hasText("Community One") && hasText("Playlist Two") && !hasText("Playlist One") }
            assertEquals(0, api.tunes.get())
            val toggle = compose.onNodeWithTag("live-provider-${api.name}")
            toggle.assertIsOn().performClick()
            waitFor { !hasText("Community One") && hasText("Playlist Two") }
            api.channelName = "Community Two"
            toggle.assertIsOff().performClick()
            waitFor { hasText("Community Two") && hasText("Playlist Two") }
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun aLiveOnlyLoginShowsItsStatusAddsNoFilmOrSeriesSourcesAndLiveTvKeepsItsGroup() = runBlocking<Unit> {
        // sign in on a background thread like the IPTV form does; the prefetch reads both empty lists behind it
        val signed = withContext(Dispatchers.IO) {
            IptvPlaylists.signIn(panel.base, panel.user, panel.pass, wantedName = "Live Only", prefetch = true).getOrThrow()
        }
        added += signed.playlist.id
        withTimeout(20_000) {
            while (XtreamLists.progress.isNotEmpty() || IptvPlaylists.find(signed.playlist.id)?.let { it.movies == null || it.series == null } != false) delay(25)
        }
        val saved = IptvPlaylists.find(signed.playlist.id)!!
        assertEquals(true, saved.live)
        assertEquals(false, saved.movies, "an empty film list turns the film source off")
        assertEquals(false, saved.series, "an empty series list turns the series source off")
        val names = APIHolder.apis.map { it.name }
        assertTrue(names.any { it == "Live Only" }, "the live source is there: $names")
        assertFalse(names.any { it.contains("Movies") && it.startsWith("Live Only") }, "no Movies source for a live-only login: $names")
        assertFalse(names.any { it.contains("Series") && it.startsWith("Live Only") }, "no Series source for a live-only login: $names")

        startShell()
        waitFor { hasText("CloudStream") || hasText("Open Settings") || hasText("No source") || hasTag("tv-home-rows") }
        // Settings > IPTV and playlists: the card shows the Xtream login and the account status (not the progress of a film/series read)
        openNav("settings")
        waitFor { hasText("TV mode") }
        press(Key.DirectionDown, 8)
        press(Key.Enter)
        flushEdt()
        frames(4)
        waitFor { hasTag("tv-iptv-back") && hasText("Live Only") }
        waitFor { hasText("Active", substring = true) && hasText("connections in use", substring = true) }
        assertTrue(hasText("Xtream login", substring = true), "the card says it is an Xtream login")
        assertFalse(hasText("Reading movies", substring = true), "no film list is being read")
        assertFalse(hasText("Reading series", substring = true), "no series list is being read")
        // Back leaves the panel for the Settings list (Back leaves a text box first, then the header chip closes the panel)
        for (i in 0 until 4) {
            press(Key.Escape)
            frames(2)
            if (!hasTag("tv-iptv-back")) break
        }
        waitFor { !hasTag("tv-iptv-back") && hasText("IPTV and playlists") }

        // Live TV: the first line has All, Refresh and the group chips.
        openNav("livetv")
        waitFor { routeIs(Route.LiveTv::class.java) && hasText("Live TV") }
        waitFor(15_000) { hasText("37 channels") && hasText("News 1") }
        // Pass Refresh and News to pick Sports.
        val cursor = { (Navigator.current.uiState.peek("tv.cursor") as? TvCursor)?.let { "${it.row}/${it.item}" } }
        assertEquals("groups/" + com.lagradost.desktop.ui.tv.TV_LIVE_GROUP_ALL, cursor(), "Live TV starts on the All group")
        press(Key.DirectionRight, 3)
        assertEquals("groups/g:Sports", cursor(), "Right walks the group chips")
        press(Key.Enter)
        frames(3)
        waitFor { hasText("Sports 1") && !hasText("News 1") }
        assertTrue(hasText("2 channels", substring = true) || hasText("Sports", substring = true), "the page shows the picked group")

        // OK on a channel opens its title page; Back returns to Live TV with the same group and the same channels (not loaded again)
        press(Key.Enter)
        flushEdt()
        frames(3)
        waitFor(15_000) { routeIs(Route.Details::class.java) }
        waitFor(15_000) { hasText("Sports 1") }
        press(Key.Escape)
        flushEdt()
        frames(3)
        waitFor { routeIs(Route.LiveTv::class.java) && hasText("Live TV") }
        waitFor { hasText("Sports 1") }
        assertFalse(hasText("News 1"), "Back from a channel keeps the Sports group")
        assertEquals("channels:0/" + (Navigator.current.uiState.peek("tv.cursor") as? TvCursor)?.item, cursor(), "the cursor is on the channel grid of the group")
        assertTrue((Navigator.current.uiState.peek("tvlivetv:group") as? androidx.compose.runtime.MutableState<*>)?.value == "Sports", "the group is kept with the page's entry")
    }
}
