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
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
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
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.shell.PinLock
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
 * The lock cover and the PIN pad in TV mode: the cover is drawn inside the TV shell, under the dialogs (it used to be drawn by the window after
 * the whole shell, so the PIN pad opened behind it and could not be used); with no dialog open the remote starts on Enter PIN and stays on
 * the cover; with the PIN pad open the remote types the PIN, and Back closes only the PIN pad.
 */
class TvLockCoverUiTest {
    @get:Rule
    val compose = createComposeRule()

    private var clock = 10_000L
    private lateinit var catcher: FocusRequester
    private var answer: String? = "unset"

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-lock-ui-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        clock = 10_000L
        TvInput.resetForTest { clock }
        TvOverlays.reset()
        TvNav.reset()
        Overlays.dialogs.clear()
        InputMode.keyboard = false
        TvMode.setForTest(true)
        PinLock.covered = true
        answer = "unset"
        EventQueue.invokeAndWait {
            Navigator.stack.forEach { it.vms.clear() }
            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Settings()))
        }
    }

    @After
    fun tearDown() {
        EventQueue.invokeAndWait { Overlays.dialogs.clear() }
        PinLock.covered = false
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

    private fun frames(n: Int = 3) {
        repeat(n) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
    }

    private fun waitFor(timeoutMs: Long = 5_000L, what: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            frames(1)
            if (what()) return
            Thread.sleep(20)
        }
        assertTrue(what(), "timed out after ${timeoutMs}ms")
    }

    private fun start() {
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
                    Box(Modifier.size(1.dp).focusRequester(catch).focusable().testTag("tv-lock-catcher"))
                }
            }
        }
        compose.waitForIdle()
        frames(4)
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
                compose.onNodeWithTag("tv-lock-catcher").performKeyInput { pressKey(key) }
            }
            frames(2)
        }
    }

    private fun hasTag(tag: String): Boolean = runCatching { compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    private fun hasText(text: String): Boolean = runCatching { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    private fun focusedText(): String {
        val nodes = compose.onAllNodes(isFocused()).fetchSemanticsNodes()
        return nodes.firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { t -> t.text } }.orEmpty()
    }

    private fun tagsInTreeOrder(node: SemanticsNode, out: MutableList<String>) {
        node.config.getOrNull(SemanticsProperties.TestTag)?.let { out += it }
        for (c in node.children) tagsInTreeOrder(c, out)
    }

    @Test
    fun thePinPadOpensOverTheLockCoverAndTakesTheRemote() {
        start()
        // the cover is part of the TV shell and the remote starts on its Enter PIN button
        waitFor { hasTag("tv-lock-cover") && runCatching { compose.onAllNodesWithText("is locked", substring = true).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false) }
        waitFor { focusedText().contains("Enter PIN") }
        // the arrows stay on the cover: Left/Right move between its two buttons, nothing reaches the Settings page behind it
        val cursorBefore = runCatching { Navigator.current.uiState.peek("tv.cursor") as? TvCursor }.getOrNull()?.let { "${it.row}/${it.item}" }
        press(Key.DirectionRight)
        assertTrue(focusedText().contains("Profiles"), "Right on the cover moves to Profiles, was '${focusedText()}'")
        press(Key.DirectionLeft)
        assertTrue(focusedText().contains("Enter PIN"), "Left returns to Enter PIN, was '${focusedText()}'")
        press(Key.DirectionDown)
        press(Key.DirectionUp)
        assertTrue(focusedText().contains("Enter PIN"), "Up/Down have nothing else on the cover")
        assertEquals(cursorBefore, runCatching { Navigator.current.uiState.peek("tv.cursor") as? TvCursor }.getOrNull()?.let { "${it.row}/${it.item}" }, "the page behind the lock cover must not move")

        // the PIN question opens over the cover: the cover is drawn below the dialog in the shell (not after it as the window did before)
        EventQueue.invokeAndWait { PinLock.ask("Enter PIN", expected = "1234") { answer = it } }
        waitFor { hasTag("tv-pin-pad") && hasTag("tv-lock-cover") }
        frames(3)
        val tags = ArrayList<String>()
        tagsInTreeOrder(compose.onNodeWithTag("tv-lock-cover", useUnmergedTree = true).fetchSemanticsNode().parent!!, tags)
        val lockAt = tags.indexOf("tv-lock-cover")
        val padAt = tags.indexOf("tv-pin-pad")
        assertTrue(lockAt >= 0 && padAt >= 0, "both the lock cover and the PIN pad are in the shell: $tags")
        assertTrue(lockAt < padAt, "the PIN pad must be drawn after (over) the lock cover: $tags")
        // a key typed on the pad reaches it, not the cover or the page
        waitFor { hasTag("tv-pin-dot-empty-0") }
        press(Key.Enter)
        assertTrue(hasTag("tv-pin-dot-filled-0"), "OK on the PIN pad types the first digit")
        // Back closes the PIN pad only: the profile stays locked and the cover takes the remote again at Enter PIN
        press(Key.Escape)
        frames(3)
        assertTrue(Overlays.dialogs.isEmpty(), "Back closes the PIN pad dialog")
        assertEquals(null, answer, "Back cancels the PIN question")
        assertTrue(PinLock.covered && hasTag("tv-lock-cover"), "the lock cover stays after closing the PIN pad")
        waitFor { focusedText().contains("Enter PIN") }
    }
}
