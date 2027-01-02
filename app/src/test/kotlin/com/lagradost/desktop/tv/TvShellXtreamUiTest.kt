package com.lagradost.desktop.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.player.RepoLinkGenerator
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.NativeKeys
import com.lagradost.desktop.core.Entry
import com.lagradost.desktop.core.NativeUi
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.iptv.IptvApi
import com.lagradost.desktop.iptv.IptvPlaylist
import com.lagradost.desktop.iptv.IptvPlaylists
import com.lagradost.desktop.iptv.XtreamKind
import com.lagradost.desktop.iptv.XtreamLists
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.screens.home.HomeLayout
import com.lagradost.desktop.ui.screens.player.tvPlayerScreenForTest
import com.lagradost.desktop.ui.tv.TvNav
import com.lagradost.desktop.ui.tv.TvOverlay
import com.lagradost.desktop.ui.tv.TvOverlays
import com.lagradost.desktop.ui.tv.TvShell
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.awt.EventQueue
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The real TV shell (TvShell: navigation, the real pages, the real overlays and dialogs) driven with key presses of the remote against a
 * stand-in Xtream panel on the loopback address: Live TV channel, Movies row beyond its first 30 titles, a series and its episode, and the
 * hosted Settings > IPTV playlist panel with the Xtream login form (typing with the TV keyboard, the account status and changing the password).
 * Only the player page itself is handed to a hook (no video device or native player in these tests).
 */
class TvShellXtreamUiTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var panel: TvFakePanel
    private var savedAllowed: Set<String> = emptySet()
    private lateinit var oldRoot: () -> File
    private val added = ArrayList<String>()
    private var savedNativeUi = false
    private var savedHomePage: String? = null
    private var savedHideSpoilers = false
    private var savedHideSpoilerTitles = false
    private var savedPlayerHook: ((Entry, Route.Player) -> Boolean)? = null
    private var clock = 10_000L
    private lateinit var catcher: FocusRequester
    private var capturedPlayer: Route.Player? = null

    @Before
    fun setUp() {
        bootOnce()
        savedAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = savedAllowed + "127.0.0.1"
        oldRoot = XtreamLists.root
        val dir = Files.createTempDirectory("tv-shell-xtream-test").toFile()
        XtreamLists.root = { File(dir, "iptv") }
        panel = TvFakePanel()
        panel.answer = { hit -> answer(hit) }
        savedNativeUi = NativeUi.active
        savedHomePage = DataStoreHelper.currentHomePage
        savedHideSpoilers = Appearance.hideSpoilers
        savedHideSpoilerTitles = Appearance.hideSpoilerTitles
        savedPlayerHook = tvPlayerScreenForTest
        NativeUi.active = true
        Appearance.hideSpoilers = false
        Appearance.hideSpoilerTitles = false
        clock = 10_000L
        TvInput.resetForTest { clock }
        TvOverlays.reset()
        TvNav.reset()
        Overlays.dialogs.clear()
        InputMode.keyboard = false
        TvMode.setForTest(true)
        capturedPlayer = null
        tvPlayerScreenForTest = { _, route -> capturedPlayer = route; true }
        IptvPlaylists.load()
        HomeLayout.setMixed(emptyList())
        HomeLayout.clearMixedCache()
    }

    @After
    fun tearDown() {
        tvPlayerScreenForTest = savedPlayerHook
        added.forEach { runCatching { IptvPlaylists.remove(it) } }
        added.clear()
        runCatching { panel.close() }
        XtreamLists.root = oldRoot
        PrivateNetworkGuard.testAllowedHosts = savedAllowed
        NativeUi.active = savedNativeUi
        runCatching { DataStoreHelper.currentHomePage = savedHomePage }
        Appearance.hideSpoilers = savedHideSpoilers
        Appearance.hideSpoilerTitles = savedHideSpoilerTitles
        Overlays.dialogs.clear()
        HomeLayout.clearMixedCache()
        runCatching { HomeLayout.setMixed(emptyList()) }
        TvMode.setForTest(false)
        TvOverlays.reset()
        TvInput.resetForTest()
        TvNav.reset()
        NativeKeys.focusManager = null
        InputMode.keyboard = false
        setStack(Route.Home)
    }

    // ------------------------------------------------------------------ the stand-in panel

    private fun accountJson(): String =
        """{"user_info":{"username":"${panel.user}","password":"${panel.pass}","auth":1,"status":"Active","exp_date":"1893456000","active_cons":"1","max_connections":"2","allowed_output_formats":["m3u8","ts"]}}"""

    private fun liveJson(): String {
        val items = ArrayList<String>()
        for (i in 1..3) items += """{"name":"News 0$i","stream_id":${100 + i},"stream_icon":"","category_id":"1","epg_channel_id":"news$i","tv_archive":0}"""
        for (i in 1..3) items += """{"name":"Sports 0$i","stream_id":${100 + 10 + i},"stream_icon":"","category_id":"2","epg_channel_id":"sport$i","tv_archive":0}"""
        return items.joinToString(prefix = "[", postfix = "]")
    }

    private fun moviesJson(): String {
        val items = (1..35).map { i ->
            """{"num":$i,"name":"Film $i","stream_type":"movie","stream_id":${2000 + i},"stream_icon":"","rating":"7.5","added":"","category_id":"1","container_extension":"mkv"}"""
        }
        return items.joinToString(prefix = "[", postfix = "]")
    }

    private fun seriesJson(): String =
        (1..2).joinToString(prefix = "[", postfix = "]") { i ->
            val id = 3000 + i
            val name = if (i == 1) "Dark" else "Show 2"
            """{"num":$i,"name":"$name","series_id":$id,"cover":"","rating":"8.0","category_id":"1"}"""
        }

    private val darkInfo = """{"info":{"name":"Dark","cover":"","plot":"A family saga","releaseDate":"2017-12-01","rating":"8.7","genre":"Drama"},
        "episodes":{"1":[
            {"id":"4001","episode_num":1,"title":"Secrets","container_extension":"mkv","info":{"duration":"00:50:00"}},
            {"id":"4002","episode_num":2,"title":"Lies","container_extension":"mp4","info":{"duration":"00:49:00"}}
        ]}}"""

    private fun movieInfo(id: String): String {
        val n = id.removePrefix("20").toIntOrNull() ?: 1
        return """{"info":{"movie_image":"","plot":"A film.","year":"2021","rating":"7.5","genre":"Action","duration_secs":"3600"},"movie_data":{"stream_id":$id,"name":"Film $n","container_extension":"mkv"}}"""
    }

    private fun answer(hit: TvFakePanel.Hit): Pair<Int, String> {
        if (hit.path == "/xmltv.php") return 404 to ""
        if (hit.path != "/player_api.php") return 404 to "<html>not found</html>"
        if (hit.query["username"] != panel.user || hit.query["password"] != panel.pass) return 200 to """{"user_info":{"auth":0}}"""
        return when (hit.query["action"].orEmpty()) {
            "" -> 200 to accountJson()
            "get_live_categories" -> 200 to """[{"category_id":"1","category_name":"News"},{"category_id":"2","category_name":"Sports"}]"""
            "get_live_streams" -> 200 to liveJson()
            "get_vod_categories" -> 200 to """[{"category_id":"1","category_name":"Action"}]"""
            "get_vod_streams" -> 200 to moviesJson()
            "get_series_categories" -> 200 to """[{"category_id":"1","category_name":"Shows"}]"""
            "get_series" -> 200 to seriesJson()
            "get_vod_info" -> 200 to movieInfo(hit.query["vod_id"].orEmpty())
            "get_series_info" -> 200 to if (hit.query["series_id"] == "3001") darkInfo else """{"info":{"name":"Show 2"},"episodes":{}}"""
            "get_short_epg" -> 200 to """{"epg_listings":[]}"""
            else -> 200 to "[]"
        }
    }

    // ------------------------------------------------------------------ helpers

    private suspend fun signIn(name: String, prefetch: Boolean = false): IptvPlaylist {
        val s = IptvPlaylists.signIn(panel.base, panel.user, panel.pass, wantedName = name, prefetch = prefetch).getOrThrow()
        added += s.playlist.id
        return s.playlist
    }

    private fun flushEdt() {
        if (!EventQueue.isDispatchThread()) repeat(3) { EventQueue.invokeAndWait {} }
    }

    private fun setStack(vararg routes: Route) {
        flushEdt()
        EventQueue.invokeAndWait {
            Navigator.stack.forEach { it.vms.clear() }
            Navigator.stack.clear()
            routes.forEach { Navigator.stack.add(Entry(it)) }
        }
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

    private fun startShell(vararg routes: Route) {
        setStack(*routes)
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
                    Box(Modifier.size(1.dp).focusRequester(catch).focusable().testTag("tv-xcatcher"))
                }
            }
        }
        compose.waitForIdle()
        compose.runOnIdle { runCatching { catcher.requestFocus() } }
        frames(3)
    }

    private fun keyTarget() = if (compose.onAllNodes(isFocused()).fetchSemanticsNodes().isNotEmpty()) {
        compose.onNode(isFocused())
    } else {
        compose.runOnIdle { runCatching { catcher.requestFocus() } }
        compose.waitForIdle()
        compose.onNodeWithTag("tv-xcatcher")
    }

    private fun press(key: Key, times: Int = 1) {
        repeat(times) {
            compose.waitForIdle()
            clock += 400
            keyTarget().performKeyInput { pressKey(key) }
            flushEdt()
            frames(2)
        }
    }

    private fun holdOk() {
        compose.waitForIdle()
        clock += 400
        keyTarget().performKeyInput { keyDown(Key.Enter) }
        clock += 500
        frames(1)
        keyTarget().performKeyInput { keyUp(Key.Enter) }
        flushEdt()
        frames(3)
    }

    /** Home opens on the source's featured area when the preview slides arrived: Down goes to the first row's card */
    private fun focusFirstCardOnHome() {
        val vm = com.lagradost.desktop.core.AppVms.get<com.lagradost.cloudstream3.ui.home.HomeViewModel>()
        waitFor {
            val pv = vm.preview.value
            pv is com.lagradost.cloudstream3.mvvm.Resource.Success || pv is com.lagradost.cloudstream3.mvvm.Resource.Failure
        }
        frames(2)
        val row = (Navigator.current.uiState.peek("tv.cursor") as? TvCursor)?.row
        if (row == "featured") press(Key.DirectionDown)
        frames(2)
    }

    private fun hasText(text: String): Boolean = runCatching { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    private fun hasTextContaining(text: String): Boolean = runCatching { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    private fun routeIs(clazz: Class<out Route>): Boolean = Navigator.current.route::class.java == clazz

    private fun assertSelectedKey(id: String) {
        compose.onNodeWithTag("tv-key-$id").assertIsSelected()
    }

    /** The action key (Shift, #+=, …) that has the keyboard cursor now */
    private fun selectedAction(): String? = TvKeyboardKeys.actions.firstOrNull { id ->
        runCatching {
            compose.onNodeWithTag("tv-key-$id").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Selected) == true
        }.getOrDefault(false)
    }

    private fun focusedText(): String {
        val nodes = compose.onAllNodes(isFocused()).fetchSemanticsNodes()
        return nodes.firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { t -> t.text } }.orEmpty()
    }

    private fun keyboardText(): String = compose.onAllNodesWithTag("tv-keyboard-text").fetchSemanticsNodes().firstOrNull()
        ?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()

    private fun textFieldNodes() = compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes()

    private fun fieldValues(): List<String> = textFieldNodes().map { it.config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty() }

    private fun focusedFieldIndex(): Int? {
        val focused = compose.onAllNodes(isFocused()).fetchSemanticsNodes().map { it.id }.toSet()
        if (focused.isEmpty()) return null
        val at = textFieldNodes().indexOfFirst { it.id in focused }
        return at.takeIf { it >= 0 }
    }

    private fun navItem(): String? = runCatching { TvNav.cursor.item }.getOrNull()

    /** Up from the page to the navigation, along it to [item], OK */
    private fun openNav(item: String) {
        for (i in 0 until 8) {
            if (TvNav.focused) break
            press(Key.DirectionUp)
        }
        assertTrue(TvNav.focused, "Up from the page must focus the navigation")
        var guard = 0
        while (navItem() != item && guard++ < 12) press(Key.DirectionRight)
        assertEquals(item, navItem(), "the navigation must reach $item")
        press(Key.Enter)
        flushEdt()
        frames(3)
    }

    private fun backToHome() {
        var guard = 0
        while (!routeIs(Route.Home::class.java) && guard++ < 8) {
            press(Key.Escape)
            flushEdt()
            frames(2)
        }
        assertTrue(routeIs(Route.Home::class.java), "Back must reach Home, was ${Navigator.current.route}")
    }

    /**
     * The keys of the letter page of the TV keyboard that type [text] from [startRow], [startCol] (the keyboard opens on 'q', row 1 column 0),
     * then Done at the end. [beforeDone] runs while the keyboard is still open, after the last character was typed.
     */
    private fun typeOnKeyboard(text: String, startRow: Int = 1, startCol: Int = 0, beforeDone: (() -> Unit)? = null) {
        var row = startRow
        var col = startCol
        val keys = ArrayList<Key>()
        fun down() { keys += Key.DirectionDown; row++ }
        fun up() { keys += Key.DirectionUp; row-- }
        fun right(n: Int) { repeat(n) { keys += Key.DirectionRight; col++ } }
        fun left(n: Int) { repeat(n) { keys += Key.DirectionLeft; col-- } }
        fun tap(r: Int, c: Int) {
            while (row < r) down()
            while (row > r) up()
            if (c > col) right(c - col) else if (c < col) left(col - c)
            keys += Key.Enter
        }
        for (ch in text) {
            val s = ch.toString()
            val r = TvKeyboardKeys.letters.indexOfFirst { it.contains(s) }
            check(r >= 0) { "the test keyboard walker cannot type '$s' on the letter page" }
            tap(r, TvKeyboardKeys.letters[r].indexOf(s))
        }
        for (k in keys) press(k)
        flushEdt()
        frames(2)
        beforeDone?.invoke()
        // Done: to the last letter row, down to the actions, along to Done (the last action), OK. The action row wraps around its seven keys
        // and remembers the action it was left on (Clear on a field that was cleared first), so walk from the action that really has the cursor.
        keys.clear()
        while (row < 3) down()
        down() // k3 -> actions
        for (k in keys) press(k)
        flushEdt()
        frames(1)
        val action = selectedAction()
        assertNotNull(action, "an action key must have the keyboard cursor")
        val at = TvKeyboardKeys.actions.indexOf(action)
        val doneAt = TvKeyboardKeys.actions.indexOf(TvKeyboardKeys.DONE)
        val right = (doneAt - at + TvKeyboardKeys.actions.size) % TvKeyboardKeys.actions.size
        repeat(right) { press(Key.DirectionRight) }
        assertSelectedKey(TvKeyboardKeys.DONE)
        // the action row wraps: Right from Done (the rightmost key) goes to Shift (the first), Left from Shift returns to Done
        press(Key.DirectionRight)
        assertSelectedKey(TvKeyboardKeys.SHIFT)
        press(Key.DirectionLeft)
        assertSelectedKey(TvKeyboardKeys.DONE)
        press(Key.Enter)
        flushEdt()
        frames(2)
    }

    private fun focusedEditable(): String? = compose.onAllNodes(isFocused()).fetchSemanticsNodes().firstNotNullOfOrNull {
        it.config.getOrNull(SemanticsProperties.EditableText)?.text
    }

    /** Moves the real focus among the four boxes of the Xtream form (Name, Server, User name, Password) with the arrows */
    private fun moveToField(target: Int, maxSteps: Int = 14) {
        var steps = 0
        while (steps++ < maxSteps && focusedFieldIndex() != target) {
            when (focusedFieldIndex()) {
                null -> press(Key.DirectionLeft) // a button (or the clear icon) beside the fields: Left returns to a field
                0 -> if (target == 2) press(Key.DirectionDown) else press(Key.DirectionRight) // Right to Server (a filled box's Right is its Clear icon)
                1 -> if (target == 0) press(Key.DirectionLeft) else press(Key.DirectionDown)
                2 -> press(Key.DirectionUp) // Up to Name/Server, then Right/Down (the filled User box has a Clear icon on its right)
                3 -> if (target == 2) press(Key.DirectionLeft) else press(Key.DirectionUp)
            }
        }
        assertEquals(target, focusedFieldIndex(), "field $target must get the focus; focused '${focusedText()}' boxes=${fieldValues()}")
    }

    private fun isBackChipFocused(): Boolean {
        val focused = compose.onAllNodes(isFocused()).fetchSemanticsNodes().map { it.id }.toSet()
        return compose.onAllNodesWithTag("tv-iptv-back").fetchSemanticsNodes().any { it.id in focused }
    }

    /** Moves the real Compose focus with the arrows until the focused control's text contains [label] (max [maxSteps]) */
    private fun focusControl(label: String, maxSteps: Int = 20) {
        val seen = ArrayList<String>()
        var steps = 0
        while (steps++ < maxSteps) {
            val f = focusedText()
            if (f.contains(label)) return
            val field = focusedFieldIndex()
            seen += if (field != null) "field$field" else "'$f'"
            when {
                field != null -> press(Key.DirectionDown)
                f.contains("Back to Settings") || f.contains("Xtream login") || f.contains("M3U playlist") -> press(Key.DirectionDown)
                f.contains("Show") || f.contains("Hide") || f.contains("Sign in") || f.contains("Cancel") -> press(Key.DirectionDown)
                f.contains("Refresh") -> press(Key.DirectionRight)
                f.contains("Remove") -> press(Key.DirectionLeft)
                f.isEmpty() -> press(Key.DirectionUp) // a switch has no label: Up goes to the buttons of its card
                else -> press(Key.DirectionDown)
            }
            flushEdt()
            frames(1)
        }
        assertTrue(focusedText().contains(label), "the control '$label' must get the focus; focused '${focusedText()}' history=$seen")
    }

    private suspend fun linksOf(apiName: String, data: String): List<ExtractorLink> {
        val api = APIHolder.getApiFromNameNull(apiName) as? IptvApi ?: throw AssertionError("no IPTV source named $apiName")
        val links = ArrayList<ExtractorLink>()
        assertTrue(api.loadLinks(data, false, {}) { links += it }, "loadLinks returned false for $data")
        return links
    }

    /** Leaves the player route (the test hook draws no player controls of its own, so the remote's Back is given to a small test layer) */
    private fun pressBackInPlayerThenRemoveLayer(removeLayer: () -> Unit) {
        press(Key.Escape)
        flushEdt()
        frames(2)
        removeLayer()
        flushEdt()
        frames(2)
    }

    // ------------------------------------------------------------------ Live TV

    @Test
    fun liveTvChannelOpensAndPlaysFromTheLiveTvPageAndBackReturnsHome() = runBlocking<Unit> {
        val p = signIn("Shell Live")
        DataStoreHelper.currentHomePage = p.name
        startShell(Route.Home)
        waitFor { hasText("News 01") }
        // the Live TV entry of the navigation (only a login with live TV has it)
        openNav("livetv")
        waitFor { hasText("News 01") }
        // the group chips are the first line; Down goes to the channel grid, OK opens the channel under the cursor
        press(Key.DirectionDown)
        press(Key.Enter)
        waitFor { Navigator.current.route is Route.Details }
        waitFor { hasText("Play") && hasText("News 01") }
        val playerLayer = TvInput.add(TvInput.Layer(TvInput.PLAYER) { press -> if (press.key == TvKey.Back) { Navigator.back(); true } else false })
        press(Key.Enter)
        flushEdt()
        frames(3)
        waitFor { capturedPlayer != null }
        val route = capturedPlayer!!
        assertTrue(route.generator is RepoLinkGenerator)
        val gen = route.generator as RepoLinkGenerator
        val video = gen.videos.single()
        assertEquals("News 01", video.name)
        assertEquals(TvType.Live, video.tvType)
        assertEquals(p.name, video.apiName)
        assertEquals("News 01", gen.page?.name)
        assertEquals("iptv://${p.id}/live/101", gen.page?.url)
        assertEquals("http://127.0.0.1:${panel.port}/live/${panel.user}/${panel.pass}/101.m3u8", linksOf(video.apiName, video.data).single().url)

        // Back from the player returns to the channel page, then Back again leaves it for Home
        pressBackInPlayerThenRemoveLayer(playerLayer)
        waitFor { Navigator.current.route is Route.Details }
        backToHome()
    }

    // ------------------------------------------------------------------ Movies: paging past the first 30

    @Test
    fun moviesRowPagesPastThirtyAndAPlayedFilmOpensInThePlayer() = runBlocking<Unit> {
        val p = signIn("Shell Movies", prefetch = true)
        withTimeout(15_000) { while (XtreamLists.peek(p.id, XtreamKind.Movies)?.total != 35) delay(25) }
        DataStoreHelper.currentHomePage = p.name + " · Movies"
        startShell(Route.Home)
        waitFor { hasText("Action") && hasText("Film 1") }
        focusFirstCardOnHome()
        // one row (Action) of 35 films: the first page holds 30 cards (the row is lazy: check its model, not the off-screen cards)
        val homeVm = com.lagradost.desktop.core.AppVms.get<com.lagradost.cloudstream3.ui.home.HomeViewModel>()
        waitFor { (homeVm.page.value as? com.lagradost.cloudstream3.mvvm.Resource.Success)?.value?.get("Action")?.list?.list?.size == 30 }
        val actionRow = (homeVm.page.value as com.lagradost.cloudstream3.mvvm.Resource.Success).value.getValue("Action")
        assertFalse(actionRow.list.list.any { it.name == "Film 31" }, "the film after the first 30 waits for the next page")

        // the row's menu (held OK) offers See all; OK on it opens the whole row
        holdOk()
        waitFor { TvOverlays.current is TvOverlay.Menu }
        waitFor { hasText("See all in Action") }
        press(Key.DirectionDown, 2)
        press(Key.Enter)
        waitFor { Navigator.current.route is Route.Section }
        waitFor { hasText("Action") && hasTextContaining("30+ titles") }

        // moving down the grid (six rows at most) and along asks for the next page near its end; the films past thirty arrive and the row says 35 titles
        press(Key.DirectionDown, 6)
        press(Key.DirectionRight, 6)
        waitFor(15_000) { hasTextContaining("35 titles") }
        // the last card is Film 35: OK opens its title page, OK on Play starts it
        press(Key.DirectionDown)
        press(Key.DirectionRight, 10)
        waitFor { hasText("Film 35") }
        press(Key.Enter)
        waitFor { Navigator.current.route is Route.Details }
        waitFor { hasText("Play") && hasText("Film 35") }
        val layer = TvInput.add(TvInput.Layer(TvInput.PLAYER) { press -> if (press.key == TvKey.Back) { Navigator.back(); true } else false })
        press(Key.Enter)
        flushEdt()
        frames(3)
        waitFor { capturedPlayer != null }
        val route = capturedPlayer!!
        assertTrue(route.generator is RepoLinkGenerator)
        val gen = route.generator as RepoLinkGenerator
        val video = gen.videos.single()
        assertEquals("Film 35", video.name)
        assertEquals(TvType.Movie, video.tvType)
        assertEquals(p.name + " · Movies", video.apiName)
        assertEquals("Film 35", gen.page?.name)
        assertEquals("iptv://${p.id}/movie/2035", gen.page?.url)
        assertEquals("http://127.0.0.1:${panel.port}/movie/${panel.user}/${panel.pass}/2035.mkv", linksOf(video.apiName, video.data).single().url)

        // Back from the player returns to the title page; Back again leaves it and the section for Home
        pressBackInPlayerThenRemoveLayer(layer)
        waitFor { Navigator.current.route is Route.Details }
        backToHome()
    }

    // ------------------------------------------------------------------ Series and an episode

    @Test
    fun seriesOpensItsEpisodesAndAnEpisodePlays() = runBlocking<Unit> {
        val p = signIn("Shell Series", prefetch = true)
        withTimeout(15_000) { while (XtreamLists.peek(p.id, XtreamKind.Series)?.total != 2) delay(25) }
        DataStoreHelper.currentHomePage = p.name + " · Series"
        startShell(Route.Home)
        waitFor { hasText("Shows") && hasText("Dark") }
        focusFirstCardOnHome()

        // OK on Dark opens the series page; Down moves to the episodes row, which scrolls into view with its episodes
        press(Key.Enter)
        waitFor { Navigator.current.route is Route.Details }
        waitFor { hasText("Dark") && hasTextContaining("Play") }
        var downs = 0
        while (!hasText("Secrets") && downs++ < 10) press(Key.DirectionDown)
        waitFor { hasText("Secrets") && hasText("Lies") }

        // OK on the first episode starts it
        val layer = TvInput.add(TvInput.Layer(TvInput.PLAYER) { press -> if (press.key == TvKey.Back) { Navigator.back(); true } else false })
        press(Key.Enter)
        flushEdt()
        frames(3)
        waitFor { capturedPlayer != null }
        val route = capturedPlayer!!
        assertTrue(route.generator is RepoLinkGenerator)
        val gen = route.generator as RepoLinkGenerator
        assertEquals(listOf("Secrets", "Lies"), gen.videos.map { it.name })
        assertEquals(0, route.index)
        val video = gen.videos[route.index]
        assertEquals(TvType.TvSeries, video.tvType)
        assertEquals("iptv://${p.id}/episode/4001.mkv", video.data)
        assertEquals("Dark", gen.page?.name)
        assertEquals("http://127.0.0.1:${panel.port}/series/${panel.user}/${panel.pass}/4001.mkv", linksOf(video.apiName, video.data).single().url)

        pressBackInPlayerThenRemoveLayer(layer)
        waitFor { Navigator.current.route is Route.Details }
        backToHome()
    }

    // ------------------------------------------------------------------ Settings > IPTV and playlists: the Xtream form with the TV keyboard

    @Test
    fun settingsIptvXtreamFormIsTypedWithTheTvKeyboardSignsInAndChangesThePassword() = runBlocking<Unit> {
        DataStoreHelper.currentHomePage = null
        startShell(Route.Home)
        waitFor { hasText("CloudStream") || hasTextContaining("No source") || hasText("Open Settings") }

        // Settings > IPTV and playlists (the list opens on TV mode; IPTV and playlists is the ninth entry)
        openNav("settings")
        waitFor { hasText("Settings") && hasText("TV mode") }
        press(Key.DirectionDown, 8)
        press(Key.Enter)
        flushEdt()
        frames(3)
        waitFor { compose.onAllNodesWithTag("tv-iptv-back").fetchSemanticsNodes().isNotEmpty() && InputMode.textInputFocused && focusedFieldIndex() == 1 }

        // the panel opens on the Xtream login form (not M3U), its Server box focused
        waitFor { textFieldNodes().size == 4 }
        assertTrue(hasText("Sign in") && hasText("Show"))
        waitFor { InputMode.textInputFocused && focusedFieldIndex() == 1 }

        // the fields are, in order: Name, Server, User name, Password; the Server box has the focus
        moveToField(1)

        // server address with the on-screen keyboard
        val serverUrl = panel.base
        press(Key.Enter)
        flushEdt()
        frames(3)
        waitFor { TvOverlays.current is TvOverlay.Keyboard }
        assertFalse((TvOverlays.current as TvOverlay.Keyboard).password)
        typeOnKeyboard(serverUrl)
        waitFor { TvOverlays.current == null }
        waitFor { InputMode.textInputFocused && focusedFieldIndex() == 1 }
        assertEquals(serverUrl, fieldValues()[1], "the Server box must hold what was typed on the TV keyboard")

        // user name
        moveToField(2)
        press(Key.Enter)
        flushEdt()
        frames(3)
        waitFor { TvOverlays.current is TvOverlay.Keyboard }
        typeOnKeyboard("tvuser")
        waitFor { TvOverlays.current == null }
        waitFor { InputMode.textInputFocused && focusedFieldIndex() == 2 }
        assertEquals("tvuser", fieldValues()[2])

        // password: the TV keyboard shows dots, never the password, while Show is off
        moveToField(3)
        val pass = panel.pass
        val bullet = TvKeyboardModel("x").display(true)
        press(Key.Enter)
        flushEdt()
        frames(3)
        waitFor { TvOverlays.current is TvOverlay.Keyboard }
        assertTrue((TvOverlays.current as TvOverlay.Keyboard).password, "the Password box opens the keyboard as a password field")
        assertTrue(hasText("Hidden while you type"))
        typeOnKeyboard(pass) {
            val overlay = TvOverlays.current as? TvOverlay.Keyboard
            assertTrue(overlay?.password == true, "the password keyboard stays hidden while typing")
            val shown = keyboardText()
            assertEquals(bullet.repeat(pass.length), shown, "one dot per password character (got ${shown.length} of ${pass.length})")
            assertTrue(hasText("Hidden while you type"))
        }
        waitFor { TvOverlays.current == null }
        waitFor { InputMode.textInputFocused && focusedFieldIndex() == 3 }
        assertEquals(bullet.repeat(pass.length), fieldValues()[3], "the password box shows one dot per character while masked")

        // Show: Right reaches the Show button; OK turns it into Hide and the keyboard then shows the password
        var guard = 0
        press(Key.DirectionRight)
        assertTrue(focusedText().contains("Show"), "Right from the Password box must reach the Show button; focused '${focusedText()}'")
        press(Key.Enter)
        waitFor { focusedText().contains("Hide") }
        guard = 0
        while (focusedFieldIndex() != 3 && guard++ < 4) press(Key.DirectionLeft)
        assertEquals(3, focusedFieldIndex(), "Left from Hide returns to the Password box; focused '${focusedText()}'")
        press(Key.Enter)
        flushEdt()
        frames(3)
        waitFor { TvOverlays.current is TvOverlay.Keyboard }
        assertFalse((TvOverlays.current as TvOverlay.Keyboard).password, "with Show chosen the keyboard shows the password")
        assertEquals(pass, keyboardText())
        // Back closes the keyboard and leaves the box as it was
        press(Key.Escape)
        waitFor { TvOverlays.current == null }
        waitFor { InputMode.textInputFocused && focusedFieldIndex() == 3 }
        assertEquals(pass, fieldValues()[3])

        // Sign in: Right past Hide reaches Sign in; OK signs in and the account status appears
        press(Key.DirectionRight)
        guard = 0
        while (!focusedText().contains("Sign in") && guard++ < 5) press(Key.DirectionRight)
        assertTrue(focusedText().contains("Sign in"), "the Sign in button must be reachable; focused '${focusedText()}'")
        press(Key.Enter)
        waitFor(15_000) { IptvPlaylists.playlists.any { it.url == panel.base && it.user == panel.user } }
        val saved = IptvPlaylists.playlists.first { it.url == panel.base && it.user == panel.user }
        added += saved.id
        assertEquals(pass, saved.pass)
        assertEquals("Active", saved.account?.status)
        assertEquals(true, saved.live)
        waitFor { hasTextContaining("Signed in to") }
        waitFor { hasTextContaining("connections in use") }
        assertTrue(hasTextContaining("Xtream login · ${panel.user}"), "the new playlist card must show the Xtream login")

        // Edit on the new card: move the real focus to the Edit button and press OK
        focusControl("Edit")
        press(Key.Enter)
        waitFor { Overlays.dialogs.isNotEmpty() }
        // the dialog opens on its Sign in button; Up reaches the password box, which holds the current password hidden
        var upSteps = 0
        while (upSteps++ < 6 && !(InputMode.textInputFocused && focusedEditable() == bullet.repeat(pass.length))) press(Key.DirectionUp)
        assertTrue(InputMode.textInputFocused && focusedEditable() == bullet.repeat(pass.length), "Up from Sign in must reach the password box; focused '${focusedText()}' editable='${focusedEditable()}'")

        // changing the password: the dialog's password box opens the keyboard masked too; Clear, then type the new password
        val newPass = "newpass2"
        press(Key.Enter)
        flushEdt()
        frames(3)
        waitFor { TvOverlays.current is TvOverlay.Keyboard }
        assertTrue((TvOverlays.current as TvOverlay.Keyboard).password, "the edit dialog's password opens the keyboard masked")
        assertEquals(bullet.repeat(pass.length), keyboardText(), "the dialog's keyboard shows one dot per character, not the password")
        assertTrue(hasText("Hidden while you type"))
        // Clear (the 5th action: Down x3 to the actions row, Right x4, OK), then Up to the letters again
        press(Key.DirectionDown, 3)
        press(Key.DirectionRight, 4)
        press(Key.Enter)
        flushEdt()
        frames(2)
        assertEquals("", keyboardText())
        press(Key.DirectionUp)
        typeOnKeyboard(newPass, startRow = 3, startCol = 0) {
            val overlay = TvOverlays.current as? TvOverlay.Keyboard
            assertTrue(overlay?.password == true, "the new password stays masked while typing")
            val shown = keyboardText()
            assertEquals(bullet.repeat(newPass.length), shown, "the new password is hidden too (got ${shown.length} of ${newPass.length})")
            assertTrue(hasText("Hidden while you type"))
        }
        waitFor { TvOverlays.current == null }
        waitFor { focusedEditable() == bullet.repeat(newPass.length) }

        // the provider's password is now the new one; Sign in in the dialog saves it and closes the dialog
        panel.pass = newPass
        focusControl("Sign in", maxSteps = 8)
        press(Key.Enter)
        waitFor(15_000) { Overlays.dialogs.isEmpty() }
        waitFor(15_000) { IptvPlaylists.find(saved.id)?.pass == newPass }
        assertEquals("Active", IptvPlaylists.find(saved.id)?.account?.status)

        // Back from the panel to Settings, then Back to Home
        waitFor { isBackChipFocused() || InputMode.textInputFocused }
        backToHome()
        assertTrue(Navigator.current.route is Route.Home)
    }
}

private fun bootOnce() {
    if (!AndroidRuntime.isInitialized || CloudStreamApp.context == null || ContextImpl.appResourceTable == null) {
        val freshDir = if (AndroidRuntime.isInitialized) null else File.createTempFile("tv-shell-xtream-test-data", "").also {
            it.delete(); it.mkdirs(); it.deleteOnExit()
        }
        DesktopBootstrap.init(freshDir ?: AndroidRuntime.dataDir)
    }
}
