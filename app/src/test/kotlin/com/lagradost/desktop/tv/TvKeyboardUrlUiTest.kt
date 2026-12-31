package com.lagradost.desktop.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.NativeKeys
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A real text box of a TV page (the playlist address box of IPTV settings): OK opens the on-screen keyboard over the page, the remote types
 * a whole server URL "https://a.b/c" (all of it on the letter page: h, t, t, p, s, :, /, /, a, ., b, /, c), Done puts it into the box and
 * gives the box its focus back, and the keyboard also closes through Cancel and through Back (keeping the box as it was after Cancel).
 */
class TvKeyboardUrlUiTest {
    @get:Rule
    val compose = createComposeRule()

    private var clock = 10_000L
    private lateinit var catcher: FocusRequester

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-keyboard-url-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        clock = 10_000L
        TvInput.resetForTest { clock }
        TvOverlays.reset()
        TvNav.reset()
        InputMode.keyboard = false
        TvMode.setForTest(true)
    }

    @After
    fun tearDown() {
        TvMode.setForTest(false)
        TvOverlays.reset()
        TvInput.resetForTest()
        TvNav.reset()
        NativeKeys.focusManager = null
        InputMode.keyboard = false
    }

    private fun settle() {
        repeat(4) { compose.mainClock.advanceTimeByFrame(); compose.waitForIdle() }
    }

    private fun start() {
        compose.setContent {
            FluentTheme {
                val fm = LocalFocusManager.current
                SideEffect { NativeKeys.focusManager = fm }
                val catch = remember { FocusRequester() }
                catcher = catch
                Box(
                    Modifier.fillMaxSize().background(Fluent.colors.bg)
                        .onPreviewKeyEvent { NativeKeys.onPreviewKey(it) }.onKeyEvent { NativeKeys.onKey(it) }
                        .testTag("tv-url-root"),
                ) {
                    TvIptvSettings(onBack = {})
                    // the window catches the keys of the remote even when no control has the focus: a keyboard opened from a text box
                    // clears the focus of the box first. It is only focusable while a TV overlay (the keyboard) is open
                    val catcherFocusable = TvOverlays.current != null
                    Box(Modifier.size(1.dp).align(Alignment.TopStart).focusRequester(catch).then(if (catcherFocusable) Modifier.focusable() else Modifier).testTag("tv-url-catcher"))
                    TvOverlayHost()
                }
            }
        }
        compose.waitForIdle()
        settle()
    }

    /** Sends a key to whatever has the real focus (the text box); with no control focused (the keyboard overlay), to the window catcher */
    private fun press(key: Key) {
        compose.waitForIdle()
        clock += 400
        val node = compose.onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull()
        if (node != null) {
            compose.onNode(isFocused()).performKeyInput { pressKey(key) }
        } else {
            compose.runOnIdle { runCatching { catcher.requestFocus() } }
            compose.waitForIdle()
            compose.onNodeWithTag("tv-url-catcher").performKeyInput { pressKey(key) }
        }
        compose.waitForIdle()
    }

    /** The text in the focused box (the Xtream form opens on its Server box, which is the second of its four boxes) */
    private fun boxText(): String =
        compose.onAllNodes(isFocused()).fetchSemanticsNodes()
            .firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.EditableText)?.text }.orEmpty()

    /** The keys of the letter page to type [wanted] from where the cursor is now (it starts on 'q', row 1 column 0) */
    private class KeyboardWalker {
        var row = 1
        var col = 0
        var actionsCol = 0
        val keys = ArrayList<Key>()

        private fun right(times: Int) { repeat(times) { keys += Key.DirectionRight; col++ } }
        private fun left(times: Int) { repeat(times) { keys += Key.DirectionLeft; col-- } }
        private fun up() { keys += Key.DirectionUp; row-- }
        private fun down() { keys += Key.DirectionDown; row++ }

        /** Moves on the letter page (rows 0..3 of ten keys) and presses OK on the key at [targetRow], [targetCol] */
        fun tap(targetRow: Int, targetCol: Int) {
            check(row in 0..3)
            while (row < targetRow) down()
            while (row > targetRow) up()
            if (targetCol > col) right(targetCol - col) else if (targetCol < col) left(col - targetCol)
            keys += Key.Enter
        }

        /** Down to the actions row (starting on Shift) and along to [actionCol] (0 shift, 1 symbols, 2 space, 3 delete, 4 clear, 5 cancel, 6 done) */
        fun action(actionCol: Int) {
            while (row < 3) down()
            down() // k3 -> actions
            row = 4
            this.actionsCol = 0
            repeat(actionCol) { keys += Key.DirectionRight; this.actionsCol++ }
            keys += Key.Enter
        }
    }

    @Test
    fun theRemoteTypesAServerUrlOnTheKeyboardAndDoneCancelAndBackCloseIt() {
        start()
        // the TV IPTV page opens on the Xtream login form: its Server box takes the real focus first
        assertTrue(InputMode.textInputFocused, "the Server box of the Xtream login form must have the focus first")

        // OK opens the on-screen keyboard over the page
        press(Key.Enter)
        settle()
        val overlay = TvOverlays.current
        assertTrue(overlay is TvOverlay.Keyboard, "OK on a text box must open the TV keyboard, was $overlay")
        assertFalse((overlay as TvOverlay.Keyboard).password)
        compose.onNodeWithTag("tv-keyboard").assertExists()

        // type "https://a.b/c" with the arrows and OK of the remote on the letter page
        //      h:        k2 col5          t:        k1 col4 x2        p:         k1 col9
        //      s:        k2 col1          :        k3 col9            /:         k3 col8 x2
        //      a:        k2 col0          .        k3 col7            b:         k3 col4
        //      /:        k3 col8          c:        k3 col2
        val walk = KeyboardWalker()
        walk.tap(2, 5)              // h
        walk.tap(1, 4); walk.keys += Key.Enter // t, t
        walk.tap(1, 9)              // p
        walk.tap(2, 1)              // s
        walk.tap(3, 9)              // :
        walk.tap(3, 8); walk.keys += Key.Enter // /, /
        walk.tap(2, 0)              // a
        walk.tap(3, 7)              // .
        walk.tap(3, 4)              // b
        walk.tap(3, 8)              // /
        walk.tap(3, 2)              // c
        walk.keys.forEach { press(it) }
        settle()
        compose.onNodeWithTag("tv-keyboard-text").assertTextEquals("https://a.b/c")
        assertTrue(TvOverlays.current is TvOverlay.Keyboard, "typing keeps the keyboard open")

        // Done: from 'c' Down to the actions row, Right x6 to Done, OK. The keyboard closes, the text is in the box and the box has the focus
        val done = KeyboardWalker().also { it.row = 3; it.col = 2 }
        done.action(6)
        done.keys.forEach { press(it) }
        settle()
        settle()
        assertNull(TvOverlays.current, "Done closes the keyboard overlay (the old panel stayed open)")
        assertTrue(InputMode.textInputFocused, "the focus must come back to the text box after Done")
        assertEquals("https://a.b/c", boxText(), "what was typed on the keyboard must be in the box")

        // OK on the box opens the keyboard again, this time with the text in it; Back closes it and keeps the box as it was
        press(Key.Enter)
        settle()
        assertTrue(TvOverlays.current is TvOverlay.Keyboard)
        compose.onNodeWithTag("tv-keyboard-text").assertTextEquals("https://a.b/c")
        press(Key.Escape)
        settle()
        settle()
        assertNull(TvOverlays.current, "Back closes the keyboard overlay")
        assertTrue(InputMode.textInputFocused, "the focus comes back to the box after Back")
        assertEquals("https://a.b/c", boxText(), "cancelling keeps the text of the box")

        // OK again, then Cancel (from 'q' Down x3 to the actions row, Right x5 to Cancel, OK): the keyboard closes and the box is unchanged
        press(Key.Enter)
        settle()
        assertTrue(TvOverlays.current is TvOverlay.Keyboard)
        val cancel = KeyboardWalker()
        cancel.action(5)
        cancel.keys.forEach { press(it) }
        settle()
        settle()
        assertNull(TvOverlays.current, "Cancel closes the keyboard overlay")
        assertTrue(InputMode.textInputFocused, "the focus comes back to the box after Cancel")
        assertEquals("https://a.b/c", boxText(), "Cancel keeps the text of the box")
    }

    @Test
    fun holdingOkOnDoneDoesNotOpenTheKeyboardAgain() {
        start()
        assertTrue(InputMode.textInputFocused)
        press(Key.Enter)
        settle()
        assertTrue(TvOverlays.current is TvOverlay.Keyboard)
        // to the Done key: from q (letter row 1) Down x3 to the actions row, Right x6 to Done (the last action)
        repeat(3) { press(Key.DirectionDown) }
        repeat(6) { press(Key.DirectionRight) }
        // OK goes down and stays held: the first down closes the keyboard (Done), the auto-repeat down comes while the box has the focus again
        compose.waitForIdle()
        compose.onNode(isFocused()).performKeyInput { keyDown(Key.Enter) }
        settle()
        assertNull(TvOverlays.current, "Done closes the keyboard on the press")
        assertTrue(InputMode.textInputFocused, "the box has the focus again at once")
        // X11 sends each held-key repeat as a release immediately followed by another press.
        repeat(3) {
            clock += 40
            compose.onNode(isFocused()).performKeyInput { keyUp(Key.Enter) }
            clock += 5
            compose.onNode(isFocused()).performKeyInput { keyDown(Key.Enter) }
            settle()
            assertNull(TvOverlays.current, "an X11 repeat pair must not reopen the keyboard")
        }
        clock += 40
        compose.onNode(isFocused()).performKeyInput { keyUp(Key.Enter) }
        settle()
        assertNull(TvOverlays.current, "the release of the held OK opens nothing")
        // a new OK press after it is let go opens the keyboard normally again
        press(Key.Enter)
        settle()
        assertTrue(TvOverlays.current is TvOverlay.Keyboard, "a new OK press opens the keyboard again")
    }
}
