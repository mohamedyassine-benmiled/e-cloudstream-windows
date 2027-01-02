package com.lagradost.desktop.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.NativeKeys
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.sync.SyncConnectEvent
import com.lagradost.desktop.sync.SyncListResult
import com.lagradost.desktop.sync.SyncPairStage
import com.lagradost.desktop.sync.SyncProfile
import com.lagradost.desktop.sync.SyncProfilesController
import com.lagradost.desktop.sync.TestHandoffExit
import com.lagradost.desktop.sync.TestSyncLauncher
import com.lagradost.desktop.sync.testSyncController
import com.lagradost.desktop.sync.testSyncEnvironment
import com.lagradost.desktop.ui.fluent.DialogLayer
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.tv.TvNav
import com.lagradost.desktop.ui.tv.TvOverlay
import com.lagradost.desktop.ui.tv.TvOverlayHost
import com.lagradost.desktop.ui.tv.TvOverlays
import com.lagradost.desktop.ui.tv.TvSyncSettings
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * TV Settings > Sync profiles with real Compose focus and key events: the server box takes the
 * focus first, OK opens the TV keyboard, arrows reach Connect, while pairing Cancel takes the focus
 * when Connect turns off, and OK on Cancel returns the focus to the server box.
 */
class TvSyncUiTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var catcher: FocusRequester
    private var backCount = 0
    private var clock = 10_000L
    private val controllers = mutableListOf<SyncProfilesController>()

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("ecs-tv-sync-ui-test").toFile()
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
    }

    @After
    fun tearDown() {
        controllers.forEach { it.onLeaving() }
        controllers.clear()
        TvMode.setForTest(false)
        TvOverlays.reset()
        TvInput.resetForTest()
        TvNav.reset()
        Overlays.dialogs.clear()
        NativeKeys.focusManager = null
        InputMode.keyboard = false
    }

    private fun launch(
        configure: (TestSyncLauncher) -> Unit = {},
        exit: TestHandoffExit = TestHandoffExit(),
    ): Triple<TestSyncLauncher, SyncProfilesController, TestHandoffExit> {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        launcher.listResult = SyncListResult.Success(listOf(SyncProfile("p_mom123", "Mom", 53001)))
        configure(launcher)
        val controller = testSyncController(launcher, exit).also { controllers += it }
        return Triple(launcher, controller, exit)
    }

    private fun focusedText(): String {
        val nodes = compose.onAllNodes(isFocused()).fetchSemanticsNodes()
        return nodes.firstOrNull()?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
    }

    private fun start(controller: SyncProfilesController) {
        backCount = 0
        compose.setContent {
            FluentTheme {
                var shown by remember { mutableStateOf(true) }
                val fm = LocalFocusManager.current
                SideEffect { NativeKeys.focusManager = fm }
                val catch = remember { FocusRequester() }
                catcher = catch
                Box(
                    Modifier.fillMaxSize().background(Fluent.colors.bg)
                        .onPreviewKeyEvent { NativeKeys.onPreviewKey(it) }
                        .onKeyEvent { NativeKeys.onKey(it) }
                        .testTag("tv-sync-root"),
                ) {
                    if (shown) TvSyncSettings(onBack = { backCount++; shown = false }, controller = controller)
                    val catcherFocusable = TvOverlays.current != null
                    Box(Modifier.size(1.dp).focusRequester(catch).then(if (catcherFocusable) Modifier.focusable() else Modifier).testTag("tv-sync-catcher"))
                    DialogLayer()
                    TvOverlayHost()
                }
            }
        }
        compose.waitForIdle()
        settle()
    }

    private fun settle() {
        repeat(4) { compose.mainClock.advanceTimeByFrame(); compose.waitForIdle() }
    }

    private fun focusedInfo(): String {
        val nodes = compose.onAllNodes(isFocused()).fetchSemanticsNodes()
        return nodes.joinToString(" | ") { n ->
            "text=" + (n.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text } ?: "") +
                " editable=" + (n.config.getOrNull(SemanticsProperties.EditableText)?.text ?: "") +
                " tag=" + (n.config.getOrNull(SemanticsProperties.TestTag) ?: "")
        }
    }

    private fun press(key: Key) {
        compose.waitForIdle()
        clock += 400
        val node = compose.onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull()
        if (node != null) {
            compose.onNode(isFocused()).performKeyInput { pressKey(key) }
        } else {
            compose.runOnIdle { runCatching { catcher.requestFocus() } }
            compose.waitForIdle()
            compose.onNodeWithTag("tv-sync-catcher").performKeyInput { pressKey(key) }
        }
        compose.waitForIdle()
    }

    private fun waitFor(timeoutMs: Long = 3_000L, what: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            if (what()) return
            Thread.sleep(15)
        }
        assertTrue(what(), "timed out after ${timeoutMs}ms")
    }

    private fun focusedTag(): String? =
        compose.onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull()?.config?.getOrNull(SemanticsProperties.TestTag)

    private fun isTagFocused(tag: String): Boolean =
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes().any { it.config.getOrNull(SemanticsProperties.TestTag) == tag } &&
            compose.onAllNodes(isFocused()).fetchSemanticsNodes().any { focused -> compose.onAllNodesWithTag(tag).fetchSemanticsNodes().any { it.id == focused.id } }

    private fun editableField(index: Int): String =
        compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes()[index].config
            .let { it.getOrNull(SemanticsProperties.EditableText)?.text ?: "" }

    @Test
    fun serverBoxTakesTheFocusTvKeyboardTypesAndBackLeavesThePanel() {
        val (_, controller, _) = launch()
        start(controller)

        assertTrue(InputMode.textInputFocused, "the server box must take the focus first; focused: ${focusedInfo()}")
        assertTrue(InputMode.keyboard, "TV mode shows the focus rings of the hosted controls")
        compose.onNodeWithTag("tv-sync-back").assertIsDisplayed()
        compose.onAllNodes(hasSetTextAction()).onFirst().assertIsDisplayed()

        // OK on the server box opens the TV keyboard; Down reaches 'a', OK types it, and Done puts it in the box.
        press(Key.Enter)
        settle()
        val overlay = TvOverlays.current
        assertTrue(overlay is TvOverlay.Keyboard, "OK on a text box must open the TV keyboard, was $overlay")
        assertEquals("", (overlay as TvOverlay.Keyboard).initial)
        press(Key.DirectionDown)
        press(Key.Enter)
        settle()
        compose.onNodeWithTag("tv-keyboard-text").assertTextEquals("a")
        press(Key.DirectionDown)
        press(Key.DirectionDown)
        repeat(6) { press(Key.DirectionRight) }
        press(Key.Enter)
        settle()
        settle()
        assertTrue(TvOverlays.current == null, "Done closes the TV keyboard, was ${TvOverlays.current}")
        assertTrue(InputMode.textInputFocused, "the focus must come back to the server box; focused: ${focusedInfo()}")
        assertEquals("a", editableField(0), "what was typed on the TV keyboard must be in the box")

        // Back leaves the text box first (to the Back to Settings chip), then returns to TV Settings.
        press(Key.Escape)
        settle()
        compose.onNodeWithTag("tv-sync-back").assertIsFocused()
        assertEquals(0, backCount, "the first Back leaves the text box, not the page")
        press(Key.Escape)
        settle()
        assertEquals(1, backCount, "Back on the chip returns to TV Settings")
        assertTrue(compose.onAllNodesWithTag("tv-sync-back").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun remoteReachesConnectAndFocusMovesToCancelWhilePairingThenBackToTheServerBox() {
        val (launcher, controller, _) = launch()
        controller.serverInput = "192.168.50.10:8444"
        controller.codeInput = "ABCD-EFGH"
        start(controller)

        assertTrue(InputMode.textInputFocused, "the server box has the focus first; focused: ${focusedInfo()}")
        compose.onNodeWithTag("sync-browser-url").assertTextEquals("https://192.168.50.10:8444")

        // Down from the server box reaches the controls below it; walk to Connect.
        var guard = 0
        while (focusedTag() != "sync-connect" && guard++ < 10) press(Key.DirectionDown)
        assertTrue(isTagFocused("sync-connect"), "the arrows must reach Connect; focused: ${focusedInfo()}")

        press(Key.Enter)
        settle()
        settle()
        val call = launcher.connectCalls.single()
        assertEquals("192.168.50.10", call.target.host)
        assertEquals("ABCD-EFGH", call.code)
        // Connect is now off; the focus guard must put the remote on Cancel so it can still cancel.
        waitFor { isTagFocused("sync-cancel") }
        compose.onNodeWithTag("sync-cancel").assertIsFocused()
        assertTrue(!InputMode.textInputFocused, "Cancel, not a text box, holds the remote now; focused: ${focusedInfo()}")

        // The check number stays on screen while waiting, and Cancel keeps the focus.
        compose.runOnIdle { call.onEvent(SyncConnectEvent.CheckNumber("012345")) }
        compose.runOnIdle { call.onEvent(SyncConnectEvent.Waiting) }
        settle()
        compose.onNodeWithTag("sync-check-number").assertTextEquals("012 345")
        compose.onNodeWithTag("sync-cancel").assertIsFocused()

        // OK on Cancel sends the cancel line; the remote stays on the same Cancel button while cancelling.
        press(Key.Enter)
        settle()
        assertEquals(1, call.handle?.cancelRequests)
        assertFalse(call.handle?.killed == true, "the process is not killed; it is asked to cancel")
        assertEquals(SyncPairStage.Cancelling, controller.pairState.stage)
        compose.onNodeWithTag("sync-check-number").assertTextEquals("012 345")
        compose.onNodeWithTag("sync-cancel-status").assertTextEquals("Cancelling pairing…")
        compose.onNodeWithTag("sync-cancel").assertIsFocused()

        // The terminal CANCELLED answer ends pairing and puts the focus back on the server box for another try.
        compose.runOnIdle { call.onEvent(SyncConnectEvent.Error("CANCELLED")) }
        settle()
        compose.onNodeWithTag("sync-pair-message").assertIsDisplayed()
        assertEquals("", controller.codeInput)
        assertFalse(call.handle?.killed == true)
        waitFor { InputMode.textInputFocused }
        assertTrue(InputMode.textInputFocused, "after Cancel the server box takes the focus again; focused: ${focusedInfo()}")
        assertEquals("", editableField(1))
    }

    @Test
    fun remoteAsksForConfirmationBeforeSwitchingAndOnlySwitchesAfterReady() {
        val (launcher, controller, exit) = launch()
        start(controller)

        // Walk the remote focus from the server box down to the profile's Open button.
        var guard = 0
        while (!isTagFocused("sync-open-p_mom123") && guard++ < 24) press(Key.DirectionDown)
        assertTrue(isTagFocused("sync-open-p_mom123"), "the arrows must reach the profile Open button; focused: ${focusedInfo()}")

        // OK opens the confirmation; nothing is closed or started yet, and Cancel holds the focus.
        press(Key.Enter)
        settle()
        settle()
        compose.onNodeWithText("Close and switch to Mom?").assertExists()
        compose.onNodeWithText("Close and switch to Mom").assertExists()
        compose.onNodeWithTag("fluent-dialog-close").assertIsFocused()
        assertEquals(0, exit.requests)
        assertTrue(launcher.openCalls.isEmpty())

        // OK on Cancel keeps the app open and returns the remote to the panel.
        press(Key.Enter)
        settle()
        settle()
        compose.onNodeWithText("Close and switch to Mom?").assertDoesNotExist()
        assertEquals(0, exit.requests)
        assertTrue(launcher.openCalls.isEmpty())
        waitFor { InputMode.textInputFocused }

        // Open again, move Left to the explicit "Close and switch to Mom" action and confirm with OK.
        guard = 0
        while (!isTagFocused("sync-open-p_mom123") && guard++ < 24) press(Key.DirectionDown)
        assertTrue(isTagFocused("sync-open-p_mom123"), "Open must be reachable again; focused: ${focusedInfo()}")
        press(Key.Enter)
        settle()
        settle()
        compose.onNodeWithTag("fluent-dialog-close").assertIsFocused()
        press(Key.DirectionLeft)
        assertTrue(focusedText().contains("Close and switch to Mom"), "Left must reach the confirming button; focused: ${focusedInfo()} / ${focusedText()}")
        press(Key.Enter)
        settle()
        settle()

        val open = launcher.openCalls.single()
        assertEquals("p_mom123", open.profileId)
        assertEquals(4242L, open.afterExitPid)
        assertTrue(open.tv, "TV mode asks the launcher for --tv")
        assertEquals(0, exit.requests, "the app is not asked to close until ready arrives")
        compose.onNodeWithTag("sync-launch-busy").assertExists()

        compose.runOnIdle { launcher.emitReady(open) }
        settle()
        settle()
        assertEquals(1, exit.requests)
        assertEquals(1, exit.writeProceedCalls)
        assertEquals(1, open.handle.proceedWrites)
        assertFalse(open.handle.aborted)
        assertTrue(controller.launchState?.closing == true)
        compose.onNodeWithTag("sync-switch-closing").assertExists()
    }
}
