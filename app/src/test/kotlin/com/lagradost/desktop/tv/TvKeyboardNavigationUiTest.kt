package com.lagradost.desktop.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.NativeKeys
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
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
import kotlin.test.assertTrue

/**
 * Remote navigation on the on-screen keyboard of TV mode through the real key path (the window's preview key handling, TvInput's modal
 * keyboard layer and the Compose focus behind it): Left and Right wrap around the ends of the row that has the focus, also on the shorter
 * action row and on the upper-case and symbols pages. Left from the rightmost key always steps to the key before it. A held arrow keeps
 * wrapping. None of the keys escapes to the real Compose focus behind the keyboard.
 */
class TvKeyboardNavigationUiTest {
    @get:Rule
    val compose = createComposeRule()

    /** The clock of the key reader: separate presses are far apart, a held key repeats every 40 ms */
    private var clock = 10_000L
    private var done: String? = null
    private var cancelled = false
    private lateinit var behindLeft: FocusRequester

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-keyboard-navigation-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        clock = 10_000L
        TvInput.resetForTest { clock }
        TvOverlays.reset()
        TvNav.reset()
        InputMode.keyboard = false
        TvMode.setForTest(true)
        done = null
        cancelled = false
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

    /**
     * Opens the keyboard as the TV overlay over two real focusable controls of a page (the left one has the Compose focus, as the control
     * that opened the keyboard may still have it). The window's key handling is on the root, like the app's Window.
     */
    private fun start(rtl: Boolean = false, doneLabel: String = "Search") {
        TvOverlays.keyboard(
            title = "Search", initial = "", doneLabel = doneLabel, hint = "Titles, genres, people…",
            onDone = { done = it }, onCancel = { cancelled = true },
        )
        compose.setContent {
            FluentTheme {
                val fm = LocalFocusManager.current
                SideEffect { NativeKeys.focusManager = fm }
                val left = remember { FocusRequester() }
                val right = remember { FocusRequester() }
                behindLeft = left
                val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
                CompositionLocalProvider(LocalLayoutDirection provides direction) {
                    Box(
                        Modifier.fillMaxSize().background(Fluent.colors.bg)
                            .onPreviewKeyEvent { NativeKeys.onPreviewKey(it) }
                            .onKeyEvent { NativeKeys.onKey(it) },
                    ) {
                        Row(Modifier.align(Alignment.TopStart).padding(16.dp)) {
                            Box(Modifier.size(52.dp).focusRequester(left).focusable().testTag("behind-left"))
                            Box(Modifier.size(52.dp).testTag("behind-right").focusRequester(right).focusable())
                        }
                        TvOverlayHost()
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.runOnIdle { behindLeft.requestFocus() }
        compose.waitForIdle()
        assertKeyboardOpen()
    }

    private fun assertKeyboardOpen() {
        assertTrue(TvOverlays.current is TvOverlay.Keyboard, "the keyboard overlay must stay open")
        compose.onNodeWithTag("tv-keyboard").assertExists()
        // the real focus stays on the control behind: directional keys must never leak to Compose's focus traversal
        compose.onNodeWithTag("behind-left").assertIsFocused()
    }

    private fun press(key: Key, times: Int = 1) {
        repeat(times) {
            compose.waitForIdle()
            clock += 400
            compose.onNode(isFocused()).performKeyInput { pressKey(key) }
            compose.waitForIdle()
        }
    }

    /** Repeats [key] every 40 ms without a pause, the way a held key repeats (down/up pairs under X11; the reader counts the streak) */
    private fun hold(key: Key, times: Int) {
        repeat(times) {
            compose.waitForIdle()
            clock += 40
            compose.onNode(isFocused()).performKeyInput { pressKey(key) }
        }
        compose.waitForIdle()
    }

    private fun selected(id: String) {
        compose.onNodeWithTag("tv-key-$id").assertIsSelected()
    }

    private fun bounds(id: String) = compose.onNodeWithTag("tv-key-$id").fetchSemanticsNode().boundsInRoot

    @Test
    fun wrapMovesThroughEveryKeyRowAndLeftFromTheRightmostKeyAlwaysWorks() {
        start()
        // the cursor starts on 'q' (row k1, first key)
        selected("q")

        // row k1: Right from the last key wraps to the first, Left from the first wraps to the last, Left from the rightmost key steps left
        press(Key.DirectionRight, 9)
        selected("p")
        press(Key.DirectionLeft)
        selected("o")
        press(Key.DirectionRight)
        selected("p")
        press(Key.DirectionRight)
        selected("q")
        press(Key.DirectionLeft)
        selected("p")
        press(Key.DirectionLeft)
        selected("o")
        press(Key.Enter)
        compose.onNodeWithTag("tv-keyboard-text").assertTextEquals("o")
        assertKeyboardOpen()

        // row k0 (digits): Up from 'o' keeps the column (index 8 -> '9')
        press(Key.DirectionUp)
        selected("9")
        press(Key.DirectionLeft)
        selected("8")
        press(Key.DirectionRight, 2)
        selected("0")
        press(Key.DirectionLeft)
        selected("9")
        press(Key.DirectionRight, 2)
        selected("1")
        press(Key.DirectionLeft)
        selected("0")
        assertKeyboardOpen()

        // row k2: Down from '0' goes back to row k1 ('p' in the same column 9), Down again to row k2 ('@'); Right wraps to 'a', Left
        // wraps to '@', Left from '@' steps to 'l'
        press(Key.DirectionDown)
        selected("p")
        press(Key.DirectionDown)
        selected("@")
        press(Key.DirectionRight)
        selected("a")
        press(Key.DirectionLeft)
        selected("@")
        press(Key.DirectionLeft)
        selected("l")
        assertKeyboardOpen()

        // row k3: Down from 'l' keeps the column (index 8 -> '/'); Right to ':', Left to '/', Right wraps to 'z', Left wraps to ':'
        press(Key.DirectionDown)
        selected("/")
        press(Key.DirectionRight)
        selected(":")
        press(Key.DirectionLeft)
        selected("/")
        press(Key.DirectionRight)
        selected(":")
        press(Key.DirectionRight)
        selected("z")
        press(Key.DirectionLeft)
        selected(":")
        press(Key.DirectionLeft)
        selected("/")
        press(Key.Enter)
        compose.onNodeWithTag("tv-keyboard-text").assertTextEquals("o/")
        assertKeyboardOpen()
    }

    @Test
    fun theUnevenActionRowAndTheAlternatePagesWrapOverTheirOwnKeys() {
        start()
        // Down x3 from 'q' reaches the actions row on Shift (its first key)
        press(Key.DirectionDown, 3)
        selected("shift")

        // the keys are laid out left to right, with wider action keys, and still move one key at a time
        val shift = bounds("shift")
        val symbols = bounds("symbols")
        val space = bounds("space")
        val backspace = bounds("backspace")
        val clear = bounds("clear")
        val cancelKey = bounds("cancel")
        val doneKey = bounds("done")
        val keyboard = compose.onNodeWithTag("tv-keyboard").fetchSemanticsNode().boundsInRoot
        assertTrue(shift.left < symbols.left && symbols.left < space.left && space.left < backspace.left, "the action row is left to right")
        assertTrue(backspace.left < clear.left && clear.left < cancelKey.left && cancelKey.left < doneKey.left, "Done is the rightmost action")
        // the focused Shift is drawn a little larger by its ring (the scale reaches past the row's padding); the row itself stays inside
        assertTrue(doneKey.right <= keyboard.right + 0.5f, "the action row stays inside the keyboard: done=${doneKey.right} keyboard=${keyboard.right}")
        assertTrue(symbols.left >= keyboard.left - 0.5f && symbols.right <= keyboard.right + 0.5f, "the action keys stay inside the keyboard")
        assertTrue(space.width > clear.width * 1.5f, "Space is a wider key, not two keys")
        assertTrue(shift.width > clear.width * 1.1f, "Shift is wider than a letter-width action key")
        compose.onNodeWithTag("tv-key-shift").assertIsDisplayed()
        compose.onNodeWithTag("tv-key-done").assertIsDisplayed()

        // Left from Shift (the first action) wraps to Done (the seventh, not a tenth key); Left from Done moves to Cancel
        press(Key.DirectionLeft)
        selected("done")
        press(Key.DirectionLeft)
        selected("cancel")
        press(Key.DirectionLeft)
        selected("clear")
        press(Key.DirectionLeft)
        selected("backspace")
        press(Key.DirectionLeft)
        selected("space")
        press(Key.DirectionLeft)
        selected("symbols")
        press(Key.DirectionLeft)
        selected("shift")
        press(Key.DirectionLeft)
        selected("done")
        assertKeyboardOpen()

        // Right from Done wraps to Shift; Space's neighbours are Symbols and Delete, however wide Space is
        press(Key.DirectionRight)
        selected("shift")
        press(Key.DirectionRight)
        selected("symbols")
        press(Key.DirectionRight)
        selected("space")
        press(Key.DirectionRight)
        selected("backspace")
        press(Key.DirectionLeft)
        selected("space")
        press(Key.DirectionLeft)
        selected("symbols")
        press(Key.DirectionLeft)
        selected("shift")
        assertKeyboardOpen()

        // Shift page: Enter toggles upper case while the cursor stays on the action row; Up returns to row k3 in upper case
        press(Key.Enter)
        compose.onNodeWithTag("tv-key-Q").assertExists()
        compose.onNodeWithTag("tv-key-q").assertDoesNotExist()
        selected("shift")
        press(Key.DirectionUp)
        selected("Z")
        press(Key.Enter)
        compose.onNodeWithTag("tv-keyboard-text").assertTextEquals("Z")
        press(Key.DirectionRight, 9)
        selected(":")
        press(Key.DirectionLeft)
        selected("/")
        press(Key.DirectionRight, 2)
        selected("Z")
        press(Key.DirectionLeft)
        selected(":")
        press(Key.DirectionLeft)
        selected("/")
        press(Key.Enter)
        compose.onNodeWithTag("tv-keyboard-text").assertTextEquals("Z/")
        assertKeyboardOpen()

        // Symbols page: Down to the action row on Shift, Right to #+=, Enter switches the page; Up returns to row k3 on the symbols page
        press(Key.DirectionDown)
        selected("shift")
        press(Key.DirectionRight)
        selected("symbols")
        press(Key.Enter)
        compose.onNodeWithTag("tv-key-#").assertExists()
        compose.onNodeWithTag("tv-key-Q").assertDoesNotExist()
        selected("symbols")
        press(Key.DirectionUp)
        selected("<")
        press(Key.DirectionRight)
        selected(">")
        press(Key.DirectionLeft)
        selected("<")
        press(Key.DirectionRight, 2)
        selected(".")
        press(Key.DirectionLeft)
        selected(">")
        press(Key.DirectionLeft)
        selected("<")
        press(Key.DirectionRight, 2)
        selected(".")
        press(Key.Enter)
        compose.onNodeWithTag("tv-keyboard-text").assertTextEquals("Z/.")
        assertKeyboardOpen()
    }

    @Test
    fun aHeldArrowKeepsWrappingAndDoneFinishesWithTheTypedText() {
        start()
        selected("q")
        // hold Right from 'q': 9 presses reach 'p', the 10th wraps to 'q', the 11th goes on to 'w'
        hold(Key.DirectionRight, 11)
        selected("w")
        press(Key.Enter)
        compose.onNodeWithTag("tv-keyboard-text").assertTextEquals("w")
        // hold Left from 'w': one press to 'q', the second wraps to 'p'
        hold(Key.DirectionLeft, 2)
        selected("p")
        press(Key.Enter)
        compose.onNodeWithTag("tv-keyboard-text").assertTextEquals("wp")
        assertKeyboardOpen()

        // down to the actions row (Shift), then hold Right 8 times over its 7 keys: Shift -> Done -> wraps to Shift -> Symbols
        press(Key.DirectionDown, 3)
        selected("shift")
        hold(Key.DirectionRight, 8)
        selected("symbols")
        // hold Left twice from Symbols: Shift, then wraps to Done; OK on Done finishes with what was typed
        hold(Key.DirectionLeft, 2)
        selected("done")
        press(Key.Enter)
        compose.waitForIdle()
        assertEquals("wp", done, "Done hands over the text typed after wrapping, and repeated keys type only once per press")
        assertTrue(TvOverlays.current == null, "Done closes the keyboard overlay")
        assertTrue(!cancelled)
    }

    @Test
    fun theKeyboardStaysLeftToRightInRightToLeftUiAndKeepsTheRealFocus() {
        start(rtl = true)
        // the QWERTY grid and its action row keep the left-to-right order the cursor moves in, also in a right-to-left interface
        assertTrue(bounds("q").left < bounds("w").left && bounds("w").left < bounds("e").left, "the letter row stays left to right")
        assertTrue(bounds("1").left < bounds("0").left, "the digit row stays left to right")
        press(Key.DirectionDown, 3)
        selected("shift")
        assertTrue(bounds("shift").left < bounds("symbols").left && bounds("symbols").left < bounds("space").left, "the action row stays left to right")
        assertTrue(bounds("space").left < bounds("done").left && bounds("done").left < bounds("done").right)
        assertKeyboardOpen()

        // Left from the visually leftmost key Shift wraps to the visually rightmost Done; Left from Done goes to Cancel
        press(Key.DirectionLeft)
        selected("done")
        press(Key.DirectionLeft)
        selected("cancel")
        press(Key.DirectionRight)
        selected("done")
        press(Key.DirectionRight)
        selected("shift")
        assertKeyboardOpen()

        // back to row k1: Up returns to where the row was (k3 'z'), Up x3 keeps the column 0 on 'q'
        press(Key.DirectionUp, 3)
        selected("q")
        press(Key.DirectionLeft)
        selected("p")
        press(Key.DirectionLeft)
        selected("o")
        press(Key.DirectionRight)
        selected("p")
        press(Key.DirectionRight)
        selected("q")
        press(Key.DirectionRight)
        selected("w")
        assertKeyboardOpen()
        compose.onNodeWithTag("tv-key-q").assertIsNotSelected()
        // real focus never escaped to the control beside the initially focused one
        compose.onNodeWithTag("behind-left").assertIsFocused()
    }
}
