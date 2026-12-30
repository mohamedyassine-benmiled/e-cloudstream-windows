package com.lagradost.desktop.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.NativeKeys
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.tv.TvKeyboardPanel
import com.lagradost.desktop.ui.tv.TvNav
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
 * The on-screen keyboard with real key events: a password shows one dot per character (nothing of it is on the screen), the symbols page
 * (#+=) is reachable and has the punctuation of a server URL, Done hands the text over, Back cancels.
 */
class TvKeyboardUiTest {
    @get:Rule
    val compose = createComposeRule()

    /** The clock of the key reader: every press here is a separate press (a held key repeats every 30 to 50 ms) */
    private var clock = 10_000L
    private var done: String? = null
    private var cancelled = false
    private lateinit var catcher: FocusRequester

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-keyboard-ui-test").toFile()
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

    /** Starts the keyboard at the bottom of the screen; the keys come from a focused catcher that has the window's key handling */
    private fun start(title: String, password: Boolean, doneLabel: String) {
        compose.setContent {
            FluentTheme {
                val fm = LocalFocusManager.current
                SideEffect { NativeKeys.focusManager = fm }
                val catch = remember { FocusRequester() }
                catcher = catch
                Box(Modifier.fillMaxSize().background(Fluent.colors.bg)) {
                    Column(Modifier.fillMaxSize()) {
                        Spacer(Modifier.weight(1f))
                        TvKeyboardPanel(title = title, initial = "", password = password, doneLabel = doneLabel, onDone = { done = it }, onCancel = { cancelled = true })
                    }
                    // the window catches the keys and has no focus of its own here (the app's Window does this); the key handling of the
                    // window (NativeKeys) sees every key before the catcher focused here
                    Box(
                        Modifier.size(1.dp).align(Alignment.TopStart).focusRequester(catch).focusable().testTag("tv-kbd-catcher")
                            .onPreviewKeyEvent { NativeKeys.onPreviewKey(it) }
                            .onKeyEvent { NativeKeys.onKey(it) },
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.runOnIdle { runCatching { catcher.requestFocus() } }
        compose.waitForIdle()
    }

    private fun type(keys: List<Key>) {
        compose.waitForIdle()
        for (key in keys) {
            clock += 400
            compose.onNodeWithTag("tv-kbd-catcher").performKeyInput { pressKey(key) }
            compose.waitForIdle()
        }
    }

    @Test
    fun aPasswordIsShownAsDotsAndTheSymbolsPageIsReachableWithTheKeys() {
        start(title = "Password", password = true, doneLabel = "Sign in")

        // the cursor starts on 'q' (row 1, first key). Type "abc": a = Down + OK; b = Down + Right x4 + OK; c = Left x2 + OK
        type(listOf(Key.DirectionDown, Key.Enter))
        compose.onNodeWithTag("tv-keyboard-text").assertTextEquals("•")
        type(listOf(Key.DirectionDown, Key.DirectionRight, Key.DirectionRight, Key.DirectionRight, Key.DirectionRight, Key.Enter))
        type(listOf(Key.DirectionLeft, Key.DirectionLeft, Key.Enter))
        compose.onNodeWithTag("tv-keyboard-text").assertTextEquals("•••")
        // nothing of the password is on the screen
        compose.onAllNodesWithText("abc").assertCountEquals(0)
        compose.onNodeWithText("Hidden while you type").assertIsDisplayed()

        // the symbols page: from 'c' (row 3) Down to the actions row, Right to the #+= key, OK
        type(listOf(Key.DirectionDown, Key.DirectionRight, Key.Enter))
        compose.onNodeWithText("#+=").assertDoesNotExist()
        compose.onNodeWithText("ABC").assertIsDisplayed()
        for (s in listOf("?", "=", "&", "/", ":", "@", "_", "+", "#")) compose.onNodeWithText(s).assertExists()
        compose.onNodeWithText("q").assertDoesNotExist()

        // type '?' (row 1 of the symbols page, 8th key of "- _ : / @ # & ? = +"): from the actions row Up to row 3, Left x2 to the first
        // column (the page change kept the column: it starts at column 2), Up x2 to row 1 column 0, Right x6, OK
        type(listOf(Key.DirectionUp, Key.DirectionLeft, Key.DirectionLeft, Key.DirectionUp, Key.DirectionUp, Key.DirectionRight, Key.DirectionRight, Key.DirectionRight, Key.DirectionRight, Key.DirectionRight, Key.DirectionRight, Key.DirectionRight, Key.Enter))
        compose.onNodeWithTag("tv-keyboard-text").assertTextEquals("••••")

        // Done: from '?' (row 1, column 7) Down x3 to the actions row (on #+=, remembered), Right x5 to "Sign in", OK
        type(listOf(Key.DirectionDown, Key.DirectionDown, Key.DirectionDown, Key.DirectionRight, Key.DirectionRight, Key.DirectionRight, Key.DirectionRight, Key.DirectionRight, Key.Enter))
        assertEquals("abc?", done, "the password typed with the keys must be handed over as it was typed, with the symbol from the symbols page")
    }

    @Test
    fun backCancelsAndANormalFieldShowsWhatIsTyped() {
        start(title = "Server URL", password = false, doneLabel = "Add")
        // type "1" (row 0, first key): Up from 'q', OK
        type(listOf(Key.DirectionUp, Key.Enter))
        compose.onNodeWithTag("tv-keyboard-text").assertTextEquals("1")
        compose.onNodeWithText("Type here or on a keyboard").assertIsDisplayed()
        assertNull(done)
        // Back cancels the keyboard
        type(listOf(Key.Escape))
        assertTrue(cancelled, "Back must cancel the keyboard")
        assertNull(done)
    }
}
