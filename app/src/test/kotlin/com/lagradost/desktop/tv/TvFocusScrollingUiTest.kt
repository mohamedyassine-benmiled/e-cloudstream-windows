package com.lagradost.desktop.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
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
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.NativeKeys
import com.lagradost.desktop.core.Entry
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.iptv.IptvPlaylist
import com.lagradost.desktop.iptv.IptvPlaylists
import com.lagradost.desktop.iptv.XtreamAccount
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.DesktopDialogs
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.tv.TvNav
import com.lagradost.desktop.ui.tv.TvOverlays
import com.lagradost.desktop.ui.tv.TvShell
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.awt.EventQueue
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Focus inside scrollable lists with the remote: rows a LazyColumn has not composed yet, and controls below the visible part of a
 * scrolling panel, are reached by scrolling the list a step and looking again (both directions, also while the key is held).
 *  - A 60-item choice list (the engine's selection dialog): Down walks every row to the 60th, scrolling the list on the way; at the very
 *    end Down leaves for the footer buttons; Up goes back over every row to the first, where it stays; Up from the footer returns into
 *    the list.
 *  - The IPTV panel with three logins (the window is 960x540, so the second and third card are below the visible part): the third
 *    card's buttons are reached with Down, the card's other buttons with Left/Right, its Edit dialog shows the third login's server, and Up
 *    returns over the second and first card.
 */
class TvFocusScrollingUiTest {
    @get:Rule
    val compose = createComposeRule()

    private var clock = 10_000L
    private lateinit var catcher: FocusRequester

    private fun login(n: Int) = IptvPlaylist(
        id = "scroll-$n", name = "Login $n", url = "https://login$n.example.test", user = "user$n", pass = "secret1$n",
        enabled = true, account = XtreamAccount("Active", 1_893_456_000_000L, 1, 2, listOf("m3u8", "ts")), live = true, movies = true, series = true,
    )

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-focus-scrolling-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        clock = 10_000L
        TvInput.resetForTest { clock }
        TvOverlays.reset()
        TvNav.reset()
        Overlays.dialogs.clear()
        DesktopDialogs.requests.clear()
        InputMode.keyboard = false
        TvMode.setForTest(true)
        IptvPlaylists.load()
        EventQueue.invokeAndWait {
            IptvPlaylists.playlists.removeAll { it.id.startsWith("scroll-") }
            IptvPlaylists.playlists.add(login(1))
            IptvPlaylists.playlists.add(login(2))
            IptvPlaylists.playlists.add(login(3))
            Navigator.stack.forEach { it.vms.clear() }
            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Home))
        }
    }

    @After
    fun tearDown() {
        DesktopDialogs.requests.clear()
        EventQueue.invokeAndWait {
            Overlays.dialogs.clear()
            IptvPlaylists.playlists.removeAll { it.id.startsWith("scroll-") }
        }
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

    private fun waitFor(timeoutMs: Long = 2_000L, what: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            flushEdt()
            frames(1)
            if (what()) return
            Thread.sleep(15)
        }
        assertTrue(what(), "timed out after ${timeoutMs}ms")
    }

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
                    Box(Modifier.size(1.dp).focusRequester(catch).focusable().testTag("tv-scroll-catcher"))
                }
            }
        }
        compose.waitForIdle()
        frames(3)
        if (compose.onAllNodes(isFocused()).fetchSemanticsNodes().isEmpty()) compose.runOnIdle { runCatching { catcher.requestFocus() } }
        frames(2)
    }

    private fun press(key: Key, times: Int = 1) {
        repeat(times) {
            compose.waitForIdle()
            clock += 400
            val focused = compose.onAllNodes(isFocused()).fetchSemanticsNodes()
            if (focused.isNotEmpty()) compose.onNode(isFocused()).performKeyInput { pressKey(key) }
            else {
                compose.runOnIdle { runCatching { catcher.requestFocus() } }
                compose.waitForIdle()
                compose.onNodeWithTag("tv-scroll-catcher").performKeyInput { pressKey(key) }
            }
            flushEdt()
            frames(2)
        }
    }

    private fun hasText(text: String): Boolean = runCatching { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    private fun hasTextContaining(text: String): Boolean = runCatching { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    private fun hasTag(tag: String): Boolean = runCatching { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    private fun focusedText(): String = compose.onAllNodes(isFocused()).fetchSemanticsNodes().firstNotNullOfOrNull { n ->
        n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
    }.orEmpty()
    private fun focusedTag(): String? = compose.onAllNodes(isFocused()).fetchSemanticsNodes().firstNotNullOfOrNull { n ->
        n.config.getOrNull(SemanticsProperties.TestTag)
    }
    /** The text of every text box on screen, enabled or not (the Edit login dialog shows server and user name in disabled boxes) */
    private fun editableValues(): List<String> = compose.onAllNodes(
        androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText),
    ).fetchSemanticsNodes().map { it.config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty() }

    @Test
    fun aSixtyItemChoiceListIsWalkedToItsLastItemAndBackAndDownLeavesForTheFooterOnlyAtTheEnd() {
        startShell(Route.Home)
        waitFor { hasText("CloudStream") || hasTextContaining("No source") || hasTag("tv-home-rows") }
        val request = DesktopDialogs.Request.Selection(
            items = (1..60).map { "Choice $it" }, selected = listOf(0), name = "Pick one", showApply = true, isMultiSelect = true, instant = false, poster = null,
            callback = {}, dismissCallback = {},
        )
        EventQueue.invokeAndWait { DesktopDialogs.show(request) }
        // the dialog opens with the keyboard ring on the first row
        waitFor { hasText("Pick one") && focusedText().contains("Choice 1") }

        // Down walks every row: at the bottom of the visible part the list is scrolled and the next row focused
        for (step in 2..60) {
            press(Key.DirectionDown)
            waitFor(2_000) { focusedText().contains("Choice $step") }
        }
        // the last row is reached: only now does Down leave the list for the footer buttons (Apply / Cancel)
        press(Key.DirectionDown)
        waitFor(2_000) { focusedText().let { it.contains("Apply") || it.contains("Cancel") } }
        // Up from the footer returns into the list at its last row, then walks every row back up to the first
        press(Key.DirectionUp)
        waitFor(2_000) { focusedText().contains("Choice 60") }
        for (step in 59 downTo 1) {
            press(Key.DirectionUp)
            waitFor(2_000) { focusedText().contains("Choice $step") }
        }
        // at the top Up has nowhere to go: the focus stays on the first row (no wrap around, no jump away)
        press(Key.DirectionUp)
        frames(4)
        Thread.sleep(200)
        frames(4)
        assertTrue(focusedText().contains("Choice 1"), "Up at the first row stays there, was '${focusedText()}'")
    }

    @Test
    fun theIptvPanelWithThreeLoginsScrollsToTheThirdCardAndBackToTheFirstWithEveryButtonReachable() {
        startShell(Route.Settings())
        waitFor { hasText("TV mode") }
        // Settings opens on TV mode; IPTV and playlists is the ninth entry
        press(Key.DirectionDown, 8)
        press(Key.Enter)
        waitFor { hasTag("tv-iptv-back") && InputMode.textInputFocused }
        frames(3)

        fun sig(): String = (focusedTag() ?: "") + "|" + focusedText()
        val visited = LinkedHashSet<String>()
        fun record() {
            focusedTag()?.let { visited += it }
        }

        // Down from the form through the first and second card (scrolling the panel) to the third card's row
        var steps = 0
        record()
        while (!visited.any { it.endsWith("-scroll-3") } && steps++ < 40) {
            val before = sig()
            press(Key.DirectionDown)
            waitFor(1_500) { sig() != before }
            record()
        }
        assertTrue(visited.any { it.endsWith("-scroll-3") }, "the third playlist's controls are reached with Down; visited $visited")

        // along the third card's row: Refresh -> Edit -> Remove -> switch and back, every button has the focus in turn
        val third = "scroll-3"
        while (focusedTag() != "tv-iptv-refresh-$third") {
            val before = sig()
            press(Key.DirectionLeft)
            waitFor(1_500) { sig() != before }
        }
        press(Key.DirectionRight)
        waitFor(1_500) { focusedTag() == "tv-iptv-edit-$third" }
        press(Key.DirectionRight)
        waitFor(1_500) { focusedTag() == "tv-iptv-remove-$third" }
        press(Key.DirectionRight)
        waitFor(1_500) { focusedTag() == "tv-iptv-toggle-$third" }
        press(Key.DirectionLeft, 2)
        waitFor(1_500) { focusedTag() == "tv-iptv-edit-$third" }

        // OK on the third card's Edit opens its dialog: the server shown is the third login's, so the focus really reached that card
        press(Key.Enter)
        waitFor { Overlays.dialogs.isNotEmpty() && hasText("Edit login") }
        waitFor { editableValues().any { it == "https://login3.example.test" } }
        press(Key.Escape)
        waitFor { Overlays.dialogs.isEmpty() }
        frames(3)

        // Up returns over the second and the first card (scrolling the panel back) and into the form
        steps = 0
        record()
        while (!InputMode.textInputFocused && steps++ < 25) {
            val before = sig()
            press(Key.DirectionUp)
            waitFor(1_500) { sig() != before }
            record()
        }
        assertTrue(InputMode.textInputFocused, "Up from the third card returns into the form at the top")
        assertTrue(visited.any { it.contains("scroll-2") }, "the second card's controls were reached with Up; visited $visited")
        assertTrue(visited.any { it.contains("scroll-1") }, "the first card's controls were reached with Up; visited $visited")
        assertEquals(3, IptvPlaylists.playlists.count { it.id.startsWith("scroll-") }, "nothing was removed by navigating")
    }
}
