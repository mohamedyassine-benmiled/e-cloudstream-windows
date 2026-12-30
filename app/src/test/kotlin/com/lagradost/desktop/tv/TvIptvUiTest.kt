package com.lagradost.desktop.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.NativeKeys
import com.lagradost.desktop.iptv.IptvPlaylist
import com.lagradost.desktop.iptv.IptvPlaylists
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.tv.TvIptvSettings
import com.lagradost.desktop.ui.tv.TvNav
import com.lagradost.desktop.ui.tv.TvOverlay
import com.lagradost.desktop.ui.tv.TvOverlayHost
import com.lagradost.desktop.ui.tv.TvOverlays
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * TV Settings > IPTV and playlists with real Compose focus and real key events: the hosted playlist cards of the desktop settings page
 * ([com.lagradost.desktop.ui.screens.settings.IptvCards]) are moved by the arrows of the remote, typed with the TV keyboard, switched with OK
 * and left cleanly with Back.
 */
class TvIptvUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val synthetic = IptvPlaylist(id = "tv-test-playlist", name = "Harbour Test", url = "https://iptv.example.test/list.m3u", enabled = true)
    private lateinit var catcher: FocusRequester
    private var backCount = 0

    /** The clock of the key reader: every press in these tests is a separate press (a held key repeats every 30 to 50 ms) */
    private var clock = 10_000L

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-iptv-ui-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        clock = 10_000L
        TvInput.resetForTest { clock }
        TvOverlays.reset()
        TvNav.reset()
        InputMode.keyboard = false
        TvMode.setForTest(true)
        IptvPlaylists.load()
        IptvPlaylists.playlists.removeAll { it.id == synthetic.id }
        IptvPlaylists.playlists.add(synthetic)
    }

    @After
    fun tearDown() {
        IptvPlaylists.playlists.removeAll { it.id == synthetic.id }
        TvMode.setForTest(false)
        TvOverlays.reset()
        TvInput.resetForTest()
        TvNav.reset()
        NativeKeys.focusManager = null
        InputMode.keyboard = false
    }

    private fun start(content: @androidx.compose.runtime.Composable (onBack: () -> Unit) -> Unit = { onBack -> TvIptvSettings(onBack = onBack) }) {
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
                        .testTag("tv-test-root"),
                ) {
                    // like TV Settings: Back from the playlist panel returns to the settings list (here the panel is simply left)
                    if (shown) content { backCount++; shown = false }
                    // the window catches the keys of the remote even when no control has the focus (the app's Window does this, the
                    // test scene has no window): a keyboard opened from a text box clears the focus of the box first. It can only be
                    // focused while a TV overlay (the keyboard) is open, so the arrows of the controls never land on it
                    val catcherFocusable = TvOverlays.current != null
                    Box(Modifier.size(1.dp).focusRequester(catch).then(if (catcherFocusable) Modifier.focusable() else Modifier).testTag("tv-test-catcher"))
                    TvOverlayHost()
                }
            }
        }
        compose.waitForIdle()
        settle()
    }

    private fun settle() {
        repeat(3) { compose.mainClock.advanceTimeByFrame(); compose.waitForIdle() }
    }

    private fun focusedInfo(): String {
        val nodes = compose.onAllNodes(isFocused()).fetchSemanticsNodes()
        return nodes.joinToString(" | ") { n ->
            "text=" + (n.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text } ?: "") +
                " editable=" + (n.config.getOrNull(SemanticsProperties.EditableText)?.text ?: "") +
                " tag=" + (n.config.getOrNull(SemanticsProperties.TestTag) ?: "")
        }
    }

    /** Sends a key of the remote to whatever has the real focus; with no control focused (the keyboard overlay), to the window catcher */
    private fun press(key: Key) {
        compose.waitForIdle()
        clock += 400
        val node = compose.onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull()
        if (node != null) {
            compose.onNode(isFocused()).performKeyInput { pressKey(key) }
        } else {
            compose.runOnIdle { runCatching { catcher.requestFocus() } }
            compose.waitForIdle()
            compose.onNodeWithTag("tv-test-catcher").performKeyInput { pressKey(key) }
        }
        compose.waitForIdle()
    }

    private fun press(keys: List<Key>) = keys.forEach { press(it) }

    private fun focusedText(): String {
        val nodes = compose.onAllNodes(isFocused()).fetchSemanticsNodes()
        return nodes.firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { t -> t.text } }.orEmpty()
    }

    private fun focusedRole(): Role? = compose.onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull()?.config?.getOrNull(SemanticsProperties.Role)

    private fun isBackChipFocused(): Boolean {
        val nodes = compose.onAllNodes(isFocused()).fetchSemanticsNodes()
        val tags = compose.onAllNodesWithTag("tv-iptv-back").fetchSemanticsNodes().map { it.id }
        return nodes.any { it.id in tags }
    }

    @Test
    fun arrowsMoveRealFocusBetweenFieldButtonsAndSwitchTypingUsesTheTvKeyboardAndBackLeavesCleanly() {
        start()
        // 1. the playlist address box takes the focus when the page opens
        assertTrue(InputMode.textInputFocused, "the playlist address box must have the focus first; focused: ${focusedInfo()}")
        assertTrue(InputMode.keyboard, "TV mode shows the rings of the hosted controls")

        // 2. OK on the box opens the TV keyboard (over the page); typing works, Done puts the text into the box and gives it the focus back
        press(Key.Enter)
        settle()
        val overlay = TvOverlays.current
        assertTrue(overlay is TvOverlay.Keyboard, "OK on a text box must open the TV keyboard, was $overlay")
        assertEquals("", (overlay as TvOverlay.Keyboard).initial)
        assertFalse(overlay.password, "the playlist address is not a password field")
        // the keyboard starts on 'q' (row 1, first key): Down reaches 'a' (row 2, first key), OK types it
        press(Key.DirectionDown)
        press(Key.Enter)
        settle()
        compose.onNodeWithTag("tv-keyboard-text").assertTextEquals("a")
        // Done: from 'a' (row 2, column 0) Down reaches row 3 (column 0), Down again the actions row (shift), then Right along to Done
        press(listOf(Key.DirectionDown, Key.DirectionDown, Key.DirectionRight, Key.DirectionRight, Key.DirectionRight, Key.DirectionRight, Key.DirectionRight, Key.DirectionRight))
        press(Key.Enter)
        settle()
        settle()
        assertTrue(TvOverlays.current == null, "Done closes the TV keyboard, was ${TvOverlays.current}")
        assertTrue(InputMode.textInputFocused, "the focus must come back to the address box after the keyboard closes; focused: ${focusedInfo()}")
        val boxText = compose.onAllNodes(androidx.compose.ui.test.hasSetTextAction()).fetchSemanticsNodes().firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.EditableText)?.text }
        assertEquals("a", boxText, "what was typed on the TV keyboard must be in the box")

        // 3. the arrows leave the box for the buttons beside it (real Compose focus): Right reaches the clear button in the box (it has
        // text now) and then Add, then File, Left comes back to Add
        var toAdd = 0
        while (!focusedText().contains("Add") && toAdd++ < 4) press(Key.DirectionRight)
        assertTrue(focusedText().contains("Add"), "Right from the address box must reach the Add button; focused: ${focusedInfo()}")
        press(Key.DirectionRight)
        assertTrue(focusedText().contains("File"), "Right from Add must reach the File button; focused: ${focusedInfo()}")
        press(Key.DirectionLeft)
        assertTrue(focusedText().contains("Add"), "Left goes back to Add; focused: ${focusedInfo()}")

        // 4. Down from the buttons reaches the playlist below: its Remove button and the switch beside it, which OK toggles
        press(Key.DirectionDown)
        assertFalse(InputMode.textInputFocused, "Down must leave the address box; focused: ${focusedInfo()}")
        assertTrue(focusedInfo().isNotEmpty(), "Down from the buttons must reach a control of the playlist; focused: ${focusedInfo()}")
        var guard = 0
        while (focusedRole() != Role.Switch && guard++ < 6) press(Key.DirectionRight)
        assertEquals(Role.Switch, focusedRole(), "Right along the playlist row must reach its switch; focused: ${focusedInfo()}")
        val before = IptvPlaylists.playlists.first { it.id == synthetic.id }.enabled
        press(Key.Enter)
        settle()
        val after = IptvPlaylists.playlists.first { it.id == synthetic.id }.enabled
        assertEquals(!before, after, "OK on the switch must switch the playlist off (or on) again")

        // 5. Back returns cleanly: the arrows reach the address box again (Up through the controls above, or Up to the chip and Down);
        // the first Back only leaves the box (to the chip)
        guard = 0
        while (!InputMode.textInputFocused && guard++ < 16) {
            // the form's mode chips (Xtream login, M3U playlist) sit between the header chip and the address box: Down from a chip or the
            // header enters the form, Up reaches them from the controls below
            val f = focusedText()
            if (isBackChipFocused() || f.contains("Xtream login") || f.contains("M3U playlist")) press(Key.DirectionDown) else press(Key.DirectionUp)
        }
        assertTrue(InputMode.textInputFocused, "the arrows must reach the address box again; focused: ${focusedInfo()}")
        press(Key.Escape)
        settle()
        compose.onNodeWithTag("tv-iptv-back").assertIsFocused()
        assertEquals(0, backCount, "the first Back leaves the text box, not the page")
        // Back on the chip returns to TV Settings
        press(Key.Escape)
        assertEquals(1, backCount, "Back on the chip returns to TV Settings")
    }

    @Test
    fun upReachesTheBackToSettingsChipAndOkOnItReturnsToTvSettings() {
        start()
        assertTrue(InputMode.textInputFocused, "the address box has the focus first")
        press(Key.DirectionDown)
        assertFalse(InputMode.textInputFocused, "Down must leave the address box; focused: ${focusedInfo()}")
        assertTrue(focusedInfo().isNotEmpty(), "a hosted control must have the focus; focused: ${focusedInfo()}")
        var guard = 0
        while (!isBackChipFocused() && guard++ < 8) press(Key.DirectionUp)
        assertTrue(isBackChipFocused(), "Up must reach the Back to Settings chip; focused: ${focusedInfo()}")
        // OK (Enter) on the focusable chip returns to TV Settings
        press(Key.Enter)
        settle()
        assertEquals(1, backCount, "OK on Back to Settings returns to TV Settings; focused: ${focusedInfo()}")
        assertEquals(0, compose.onAllNodesWithTag("tv-iptv-back").fetchSemanticsNodes().size, "the page is gone")
    }

    @Test
    fun aDialogOfTheAppTakesTheKeysAndTheFocusComesBackToThePanelWhenItCloses() {
        start()
        assertTrue(InputMode.textInputFocused, "the address box has the focus first")
        // keys that get as far as the TV layers are counted here: while a dialog of the app is open none may reach them
        var tvLayerKeys = 0
        val probeLayer = TvInput.Layer(TvInput.PAGE) { tvLayerKeys++; false }
        val removeProbe = TvInput.add(probeLayer)
        try {
            // the same question the Remove button asks: a Fluent dialog over the page takes the keys while it is open
            compose.runOnIdle {
                com.lagradost.desktop.ui.fluent.Overlays.message("Remove?", "Its channels are no longer a source.", primary = "Remove", onPrimary = {})
            }
            settle()
            settle()
            assertTrue(com.lagradost.desktop.ui.fluent.Overlays.dialogs.isNotEmpty())
            assertTrue(com.lagradost.desktop.ui.screens.player.hasPlayerModalDialog(), "the app knows a dialog is open")
            // the dialog's own control has the real Compose focus; arrows move inside the dialog with the desktop focus handling
            val focusedDialog = compose.onAllNodes(isFocused()).fetchSemanticsNodes()
            assertTrue(focusedDialog.isNotEmpty(), "a control of the dialog must have the real focus")
            press(Key.DirectionLeft)
            press(Key.DirectionRight)
            assertEquals(0, tvLayerKeys, "while a dialog of the app is open the keys go to the dialog, not to the TV layers")
            // close it as Esc does from the desktop handling; the focus is put back on the panel's chip so the remote can move on
            compose.runOnIdle { com.lagradost.desktop.ui.fluent.Overlays.dialogs.toList().lastOrNull()?.let { com.lagradost.desktop.ui.fluent.Overlays.dismiss(it) } }
            settle()
            settle()
            compose.onNodeWithTag("tv-iptv-back").assertIsFocused()
            // and the remote works again from there: Down enters the hosted panel again
            press(Key.DirectionDown)
            assertTrue(focusedInfo().isNotEmpty() && !isBackChipFocused(), "Down from the chip must enter the hosted panel again; focused: ${focusedInfo()}")
        } finally {
            removeProbe()
        }
    }
}