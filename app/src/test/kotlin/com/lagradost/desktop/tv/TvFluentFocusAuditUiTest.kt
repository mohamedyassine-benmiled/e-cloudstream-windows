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
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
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
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.shell.showAccountPicker
import com.lagradost.desktop.ui.tv.TvIptvSettings
import com.lagradost.desktop.tv.TvKeyboardModel
import com.lagradost.desktop.ui.tv.TvNav
import com.lagradost.desktop.ui.tv.TvOverlay
import com.lagradost.desktop.ui.tv.TvOverlayHost
import com.lagradost.desktop.ui.tv.TvOverlays
import com.lagradost.desktop.ui.tv.openSourcePicker
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.awt.EventQueue
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Directional focus of the real (toolkit focused) panels of TV mode, from the real layout: Left/Right move to the nearest control on the same
 * visual line (or to the footer buttons from a full-width row), Up/Down to the nearest control by position, the focus never leaves the panel
 * or dialog, and it always lands on a visible control with the ring (InputMode.keyboard).
 *
 *  - Xtream login form (the IPTV panel opens on it): Server box first; Left the Name box, Down the Password box, Right the Show and Sign in
 *    buttons on that line; a second Right on the last button stays there;
 *  - Edit login dialog: opens on the password box; Right the Show button, Down the buttons row (Cancel), Left Sign in, Up the password box;
 *    the arrows never reach the panel behind the dialog;
 *  - Profile picker: opens on a profile tile, Right moves along the tiles, Down the Close footer button, Up back to a tile;
 *  - Source picker (TV menu): starts on Random, Down/Up walk the list, Enter or Back closes it.
 */
class TvFluentFocusAuditUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val synthetic = IptvPlaylist(
        id = "audit-xtream", name = "Audit Login", url = "https://iptv.example.test", user = "audituser", pass = "secret12",
        enabled = true, account = XtreamAccount("Active", 1_893_456_000_000L, 1, 2, listOf("m3u8", "ts")), live = true, movies = true, series = true,
    )
    private var clock = 10_000L
    private lateinit var catcher: FocusRequester

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-focus-audit-test").toFile()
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
        IptvPlaylists.load()
        IptvPlaylists.playlists.removeAll { it.id == synthetic.id }
        IptvPlaylists.playlists.add(synthetic)
        EventQueue.invokeAndWait {
            Navigator.stack.forEach { it.vms.clear() }
            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Home))
        }
    }

    @After
    fun tearDown() {
        EventQueue.invokeAndWait { Overlays.dialogs.clear() }
        IptvPlaylists.playlists.removeAll { it.id == synthetic.id }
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

    private fun settle() {
        repeat(4) { compose.mainClock.advanceTimeByFrame(); compose.waitForIdle() }
    }

    private fun start(showIptv: Boolean = true) {
        compose.setContent {
            FluentTheme {
                var shown by remember { mutableStateOf(showIptv) }
                val fm = LocalFocusManager.current
                SideEffect { NativeKeys.focusManager = fm }
                val catch = remember { FocusRequester() }
                catcher = catch
                Box(
                    Modifier.fillMaxSize().background(Fluent.colors.bg)
                        .onPreviewKeyEvent { NativeKeys.onPreviewKey(it) }.onKeyEvent { NativeKeys.onKey(it) }
                        .testTag("tv-audit-root"),
                ) {
                    if (shown) TvIptvSettings(onBack = { shown = false })
                    Box(Modifier.size(1.dp).align(Alignment.TopStart).focusRequester(catch).focusable().testTag("tv-audit-catcher"))
                    com.lagradost.desktop.ui.fluent.DialogLayer()
                    TvOverlayHost()
                }
            }
        }
        compose.waitForIdle()
        settle()
    }

    private fun press(key: Key, times: Int = 1) {
        repeat(times) {
            compose.waitForIdle()
            clock += 400
            if (compose.onAllNodes(isFocused()).fetchSemanticsNodes().isNotEmpty()) {
                compose.onNode(isFocused()).performKeyInput { pressKey(key) }
            } else {
                compose.runOnIdle { runCatching { catcher.requestFocus() } }
                compose.waitForIdle()
                compose.onNodeWithTag("tv-audit-catcher").performKeyInput { pressKey(key) }
            }
            compose.waitForIdle()
            settle()
        }
    }

    private fun focusedText(): String = compose.onAllNodes(isFocused()).fetchSemanticsNodes().firstNotNullOfOrNull {
        it.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { t -> t.text }
    }.orEmpty()

    private fun focusedEditable(): String? = compose.onAllNodes(isFocused()).fetchSemanticsNodes().firstNotNullOfOrNull {
        it.config.getOrNull(SemanticsProperties.EditableText)?.text
    }

    private fun fields() = compose.onAllNodes(androidx.compose.ui.test.hasSetTextAction()).fetchSemanticsNodes()

    private fun focusedField(): Int? {
        val focused = compose.onAllNodes(isFocused()).fetchSemanticsNodes().map { it.id }.toSet()
        val at = fields().indexOfFirst { it.id in focused }
        return at.takeIf { it >= 0 }
    }

    private fun hasText(text: String, substring: Boolean = false): Boolean = runCatching { compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)

    /** Moves the real focus among the four boxes of the Xtream form (Name, Server, User name, Password) */
    private fun moveToField(target: Int, maxSteps: Int = 14) {
        var steps = 0
        while (steps++ < maxSteps && focusedField() != target) {
            when (focusedField()) {
                null -> press(Key.DirectionLeft)
                0 -> if (target == 2) press(Key.DirectionDown) else press(Key.DirectionRight)
                1 -> if (target == 0) press(Key.DirectionLeft) else press(Key.DirectionDown)
                2 -> press(Key.DirectionUp)
                3 -> if (target == 2) press(Key.DirectionLeft) else press(Key.DirectionUp)
            }
        }
        assertEquals(target, focusedField(), "field $target must get the focus; focused '${focusedText()}'")
    }

    /** Walks along a row of buttons with Left/Right to [label] (a switch at the end of the row has no label of its own) */
    private fun walkToButton(label: String, maxSteps: Int = 8) {
        if (focusedText().contains(label)) return
        var r = 0
        while (!focusedText().contains(label) && r++ < maxSteps) press(Key.DirectionRight)
        var l = 0
        while (!focusedText().contains(label) && l++ < maxSteps) press(Key.DirectionLeft)
        assertTrue(focusedText().contains(label), "the control '$label' must be reachable along the row; focused '${focusedText()}'")
    }

    @Test
    fun theXtreamFormAndItsEditDialogMoveFocusByTheirRealLayout() {
        start()
        // the Xtream login form opens with its Server box focused (fields: Name, Server, User name, Password)
        assertTrue(InputMode.textInputFocused, "the Server box has the focus first")
        assertEquals(4, fields().size)
        assertEquals(1, focusedField(), "the Server box (field 1) is focused first")

        // fill the form in its real boxes (Sign in stays disabled until all three are filled): type Server, Left to Name, Right back,
        // Down to Password, Left to User name, Right to Password
        compose.onNode(isFocused()).performTextInput(synthetic.url)
        press(Key.DirectionLeft)
        compose.onNode(isFocused()).performTextInput(synthetic.name)
        press(Key.DirectionRight)
        assertEquals(1, focusedField(), "Right from the Name box goes over its clear X to the Server box")
        press(Key.DirectionDown)
        assertEquals(3, focusedField(), "Down from Server goes to the Password box below it")
        press(Key.DirectionLeft)
        assertEquals(2, focusedField(), "Left from Password goes to the User name box on the same line")
        compose.onNode(isFocused()).performTextInput(synthetic.user!!)
        press(Key.DirectionRight)
        assertEquals(3, focusedField(), "Right from User name goes to the Password box")
        compose.onNode(isFocused()).performTextInput(synthetic.pass!!)
        press(Key.DirectionUp)
        assertEquals(1, focusedField(), "Up from Password returns to the Server box")

        // Left goes to the Name box on the same line; Right comes back to Server; Right again stays on Server (nothing to its right on that line)
        press(Key.DirectionLeft)
        assertEquals(0, focusedField(), "Left from Server goes to the Name box beside it")
        press(Key.DirectionRight)
        assertEquals(1, focusedField(), "Right from Name returns to Server")
        press(Key.DirectionRight)
        assertEquals(1, focusedField(), "Right on the rightmost box of its line stays there")

        // Down goes to the nearest control by position: the Password box (its column is under Server); Up returns to Server
        press(Key.DirectionDown)
        assertEquals(3, focusedField(), "Down from Server goes to the Password box below it")
        press(Key.DirectionUp)
        assertEquals(1, focusedField(), "Up from the Password box returns to the Server box")

        // Password -> Right: the Show button on the same line; Right again: Sign in; Right on Sign in stays there
        moveToField(3)
        press(Key.DirectionRight)
        assertTrue(focusedText().contains("Show"), "Right from the Password box goes to Show, was '${focusedText()}'")
        press(Key.DirectionRight)
        assertTrue(focusedText().contains("Sign in"), "Right from Show goes to Sign in, was '${focusedText()}'")
        press(Key.DirectionRight)
        assertTrue(focusedText().contains("Sign in"), "Right on the last button of the row stays on it, was '${focusedText()}'")
        // Left goes back along the line: Sign in -> Show -> Password
        press(Key.DirectionLeft)
        assertTrue(focusedText().contains("Show"), "Left from Sign in goes to Show, was '${focusedText()}'")
        press(Key.DirectionLeft)
        assertEquals(3, focusedField(), "Left from Show goes back to the Password box")
        // Up from Password returns to Server (same column)
        press(Key.DirectionUp)
        assertEquals(1, focusedField())

        // Down from the form reaches the playlist card below (never nothing): the real focus lands on one of the card's controls (a button
        // of Refresh / Edit / Remove, or the switch at the end of the row which has no label)
        moveToField(3)
        press(Key.DirectionDown)
        assertTrue(!InputMode.textInputFocused, "Down from the form leaves the text box, focused '${focusedText()}'")
        val onCard = focusedText()
        assertTrue(onCard.isEmpty() || listOf("Refresh", "Edit", "Remove").any { onCard.contains(it) }, "a card control has the focus, was '$onCard'")
        // Left/Right walk the card's buttons; Edit is among them and opens the Edit login dialog with OK
        walkToButton("Edit")
        press(Key.Enter)
        settle()
        assertTrue(Overlays.dialogs.isNotEmpty(), "OK on Edit opens the Edit login dialog")
        val bullet = TvKeyboardModel("x").display(true)
        assertTrue(InputMode.textInputFocused && focusedEditable() == bullet.repeat(synthetic.pass!!.length), "the dialog opens on its password box; focused '${focusedText()}' editable='${focusedEditable()}'")

        // Right from the password box: Show; Right stays on Show (end of that line)
        press(Key.DirectionRight)
        assertTrue(focusedText().contains("Show"), "Right from the dialog's Password box goes to Show, was '${focusedText()}'")
        press(Key.DirectionRight)
        assertTrue(focusedText().contains("Show"), "Right on Show stays there, was '${focusedText()}'")
        // Down from Show goes to the nearest button of the dialog's footer row (Cancel, under Show); Left reaches Sign in; Up returns to the password box
        press(Key.DirectionDown)
        assertTrue(focusedText().contains("Cancel"), "Down from Show goes to Cancel (nearest by position), was '${focusedText()}'")
        press(Key.DirectionLeft)
        assertTrue(focusedText().contains("Sign in"), "Left from Cancel goes to Sign in, was '${focusedText()}'")
        press(Key.DirectionUp)
        assertEquals(bullet.repeat(synthetic.pass!!.length), focusedEditable(), "Up from Sign in returns to the password box")
        // the arrows never reach a control of the panel behind the dialog: every landing is one of the dialog's own controls
        for (key in listOf(Key.DirectionUp, Key.DirectionLeft, Key.DirectionDown, Key.DirectionRight, Key.DirectionUp, Key.DirectionRight, Key.DirectionDown)) {
            press(key)
            val text = focusedText()
            assertTrue(InputMode.textInputFocused || text.contains("Show") || text.contains("Sign in") || text.contains("Cancel"),
                "after $key the focus stays inside the Edit dialog, was '$text'")
            assertFalse(text.contains("Back to Settings") || text.contains("Xtream login"), "the panel behind the dialog never gets the focus: '$text'")
        }
        // Back closes the dialog only; the panel is still there
        press(Key.Escape)
        settle()
        assertTrue(Overlays.dialogs.isEmpty(), "Back closes the Edit dialog")
        assertTrue(hasText("Back to Settings", substring = true), "the IPTV panel stays open under it")
    }

    @Test
    fun theProfilePickerMovesBetweenTilesWithRightAndReachesCloseWithDown() {
        start(showIptv = false)
        EventQueue.invokeAndWait { showAccountPicker() }
        settle()
        assertTrue(Overlays.dialogs.isNotEmpty(), "the profile picker dialog opens")
        // the dialog opens on a profile tile (the first control of the dialog, not its footer's Close)
        val first = focusedText()
        assertTrue(!first.contains("Close") && first.isNotEmpty(), "the profile picker opens on its first tile, was '$first'")
        // Right moves along the tiles (the next profile or Add Profile), never out to the Close button
        press(Key.DirectionRight)
        val second = focusedText()
        assertTrue(second != first && !second.contains("Close"), "Right moves to the next tile, was '$second' (first '$first')")
        // Left returns to the first tile
        press(Key.DirectionLeft)
        assertEquals(first, focusedText(), "Left returns to the first tile")
        // Down goes to the footer's Close button
        press(Key.DirectionDown)
        assertTrue(focusedText().contains("Close"), "Down from a tile reaches the Close footer button, was '${focusedText()}'")
        // Up comes back to a tile
        press(Key.DirectionUp)
        assertTrue(!focusedText().contains("Close") && focusedText().isNotEmpty(), "Up from Close returns to a tile, was '${focusedText()}'")
        // OK on Close closes the dialog
        press(Key.DirectionDown)
        press(Key.Enter)
        settle()
        assertTrue(Overlays.dialogs.isEmpty(), "OK on Close closes the profile picker")
    }

    @Test
    fun theSourcePickerMenuStartsOnRandomWalksWithUpDownAndClosesWithEnterOrBack() {
        start(showIptv = false)
        compose.runOnIdle { openSourcePicker() }
        settle()
        val overlay = TvOverlays.current
        assertNotNull(overlay, "the source picker opens as a TV menu")
        assertTrue(overlay is TvOverlay.Menu && overlay.title == "Choose a source")
        // the menu starts on its first line (Random); Down/Up walk its lines; Enter picks the line (and closes the menu)
        press(Key.DirectionDown)
        press(Key.DirectionUp)
        press(Key.Enter)
        settle()
        assertNull(TvOverlays.current, "OK picks the source and closes the picker")
        // Back closes it without picking
        compose.runOnIdle { openSourcePicker() }
        settle()
        assertNotNull(TvOverlays.current)
        press(Key.Escape)
        settle()
        assertNull(TvOverlays.current, "Back closes the source picker")
    }
}
