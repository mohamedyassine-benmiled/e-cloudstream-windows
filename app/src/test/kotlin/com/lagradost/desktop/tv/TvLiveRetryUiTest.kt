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
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.NativeKeys
import com.lagradost.desktop.core.Entry
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.iptv.Channels
import com.lagradost.desktop.iptv.IptvPlaylists
import com.lagradost.desktop.iptv.XtreamLists
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.tv.TvNav
import com.lagradost.desktop.ui.tv.TvOverlays
import com.lagradost.desktop.ui.tv.TvShell
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.awt.EventQueue
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertTrue

/**
 * Live TV remembers the channels of the live logins it read; a read that FAILED (the playlist server answered 500, the connection dropped)
 * must not be remembered as "this login has no channels". The playlist server is down for the first visit; after coming back to the page
 * (the list is fetched again) the channels show up.
 */
class TvLiveRetryUiTest {
    @get:Rule
    val compose = createComposeRule()

    private var savedAllowed: Set<String> = emptySet()
    private var oldRoot: () -> File = { File(".") }
    private val added = ArrayList<String>()
    private var clock = 10_000L
    private lateinit var catcher: FocusRequester
    private var savedNativeUi = false
    private val fail = AtomicBoolean(true)
    private lateinit var server: com.sun.net.httpserver.HttpServer

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-live-retry-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        savedNativeUi = com.lagradost.desktop.core.NativeUi.active
        com.lagradost.desktop.core.NativeUi.active = true
        savedAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = savedAllowed + "127.0.0.1"
        oldRoot = XtreamLists.root
        val dir = Files.createTempDirectory("tv-live-retry-lists").toFile()
        XtreamLists.root = { File(dir, "iptv") }
        server = com.sun.net.httpserver.HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/list.m3u") { ex ->
            if (fail.get()) {
                ex.sendResponseHeaders(500, -1)
                ex.close()
            } else {
                val body = ("#EXTM3U\n#EXTINF:-1 group-title=\"News\",News One\nhttp://127.0.0.1:${server.address.port}/live/one.m3u8\n" +
                    "#EXTINF:-1 group-title=\"Sports\",Sports One\nhttp://127.0.0.1:${server.address.port}/live/two.m3u8\n").toByteArray()
                ex.responseHeaders.add("Content-Type", "audio/x-mpegurl")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        }
        server.start()
        clock = 10_000L
        TvInput.resetForTest { clock }
        TvOverlays.reset()
        TvNav.reset()
        Overlays.dialogs.clear()
        InputMode.keyboard = false
        TvMode.setForTest(true)
        IptvPlaylists.load()
        EventQueue.invokeAndWait {
            Navigator.stack.forEach { it.vms.clear() }
            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Home))
        }
    }

    @After
    fun tearDown() {
        added.forEach { runCatching { IptvPlaylists.remove(it) } }
        added.clear()
        runCatching { server.stop(0) }
        XtreamLists.root = oldRoot
        PrivateNetworkGuard.testAllowedHosts = savedAllowed
        com.lagradost.desktop.core.NativeUi.active = savedNativeUi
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

    private fun hasText(text: String): Boolean = runCatching { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)

    private fun startShell(vararg routes: Route) {
        flushEdt()
        EventQueue.invokeAndWait {
            Navigator.stack.forEach { it.vms.clear() }
            Navigator.stack.clear()
            routes.forEach { Navigator.stack.add(Entry(it)) }
        }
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
                    Box(Modifier.size(1.dp).focusRequester(catch).focusable().testTag("tv-live-retry-catcher"))
                }
            }
        }
        compose.waitForIdle()
        frames(3)
        if (compose.onAllNodes(isFocused()).fetchSemanticsNodes().isEmpty()) compose.runOnIdle { runCatching { catcher.requestFocus() } }
        frames(2)
    }

    @Test
    fun aFailedChannelReadIsNotRememberedAsNoChannelsAndTheNextVisitReadsAgain() = runBlocking<Unit> {
        // the playlist is added while its server answers; its channel list is then forgotten (as when it changed) and the server starts failing
        val url = "http://127.0.0.1:${server.address.port}/list.m3u"
        fail.set(false)
        val addedList = IptvPlaylists.add(url, wantedName = "Retry List").getOrThrow().first
        added += addedList.id
        Channels.forget(addedList.id)
        fail.set(true)
        startShell(Route.LiveTv)
        waitFor { hasText("Live TV") }
        // the first read fails: no channels are shown and the page says there are none
        waitFor { hasText("0 channels") }
        frames(3)
        assertTrue(hasText("No channels"), "the failed read leaves no channels for now")
        // the server is back; leaving the page and coming Back to the same entry reads the playlist again instead of keeping the failure
        fail.set(false)
        flushEdt()
        EventQueue.invokeAndWait { Navigator.go(Route.Home) }
        waitFor { Navigator.current.route is Route.Home }
        frames(2)
        flushEdt()
        EventQueue.invokeAndWait { Navigator.back() }
        waitFor { Navigator.current.route is Route.LiveTv }
        // with the failure remembered as "no channels" it would stay on "0 channels"; it must read again and show the channels
        waitFor { hasText("2 channels") && hasText("News One") && hasText("Sports One") }
    }
}
