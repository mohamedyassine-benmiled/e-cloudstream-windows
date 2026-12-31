package com.lagradost.desktop.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.NativeKeys
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Button
import com.lagradost.desktop.ui.fluent.DialogLayer
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.tv.TvFocus
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.awt.EventQueue
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Desktop mode (TV mode off) must behave as it did before the TV focus model: no clickable registers with TvFocus or tracks its position,
 * opening a dialog does not switch the input to keyboard (no focus ring), does not move the focus onto the first control, and Enter still
 * presses the dialog's main button (through Overlays.onEnter, the desktop rule) instead of the control that has the focus. Only with TV
 * mode on do the controls register and the TV focus rules apply.
 */
class TvDesktopFocusUiTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var catcher: FocusRequester
    private var primaryClicks = 0
    private var bodyClicks = 0
    private var pageClicks = 0

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-desktop-focus-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        TvMode.setForTest(false)
        Overlays.dialogs.clear()
        InputMode.keyboard = false
        primaryClicks = 0
        bodyClicks = 0
        pageClicks = 0
    }

    @After
    fun tearDown() {
        EventQueue.invokeAndWait { Overlays.dialogs.clear() }
        TvMode.setForTest(false)
        NativeKeys.focusManager = null
        InputMode.keyboard = false
    }

    private fun frames(n: Int = 4) {
        repeat(n) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
    }

    private fun pressEnter() {
        compose.waitForIdle()
        val focused = compose.onAllNodes(isFocused()).fetchSemanticsNodes()
        if (focused.isEmpty()) {
            compose.runOnIdle { runCatching { catcher.requestFocus() } }
            compose.waitForIdle()
            compose.onNodeWithTag("tv-desktop-focus-catcher").performKeyInput { pressKey(Key.Enter) }
        } else {
            compose.onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        }
        frames(3)
    }

    @Test
    fun desktopModeRegistersNothingAndAPDialogKeepsItsKeyboardAndMainButtonBehaviour() {
        compose.setContent {
            FluentTheme {
                val fm = LocalFocusManager.current
                SideEffect { NativeKeys.focusManager = fm }
                val catch = remember { FocusRequester() }
                catcher = catch
                Box(
                    Modifier.fillMaxSize().background(Fluent.colors.bg)
                        .onPreviewKeyEvent { NativeKeys.onPreviewKey(it) }.onKeyEvent { NativeKeys.onKey(it) },
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        Button("Page button", { pageClicks++ })
                    }
                    Box(Modifier.size(1.dp).align(Alignment.TopStart).focusRequester(catch).focusable().testTag("tv-desktop-focus-catcher"))
                    DialogLayer()
                }
            }
        }
        compose.waitForIdle()
        frames(3)
        // desktop: no clickable is registered with the TV focus model, and nothing switched to the keyboard ring
        assertEquals(0, TvFocus.sizeForTest(), "with TV mode off no control registers with TvFocus")
        assertFalse(TvFocus.hasFocus())
        assertFalse(InputMode.keyboard, "a plain desktop page does not switch to keyboard input")
        assertFalse(TvFocus.move(TvMove.Down), "TvFocus does not drive the desktop focus")

        // a dialog opens (primary OK, body button): the focus stays with the dialog's own focus trap, not the first control
        composesDialog()
        frames(6)
        assertFalse(InputMode.keyboard, "opening a dialog on the desktop must not switch the window to the keyboard ring")
        assertEquals(0, TvFocus.sizeForTest(), "the dialog's buttons do not register with TvFocus on the desktop either")
        assertFalse(TvFocus.hasFocus())

        // Enter presses the dialog's main button (the desktop rule of Overlays.onEnter), not the body button
        pressEnter()
        assertEquals(1, primaryClicks, "Enter presses the dialog's main button as before the TV focus model")
        assertEquals(0, bodyClicks, "the body button must not be pressed by Enter")
        assertEquals(0, pageClicks, "the page behind the dialog is not pressed")

        // with TV mode on the very same controls register with TvFocus and leave with TV mode off again
        compose.runOnIdle { TvMode.setForTest(true) }
        frames(4)
        assertTrue(TvFocus.sizeForTest() > 0, "with TV mode on the controls register with TvFocus")
        compose.runOnIdle { TvMode.setForTest(false) }
        frames(4)
        assertEquals(0, TvFocus.sizeForTest(), "turning TV mode off unregisters the controls again")
    }

    private fun composesDialog() {
        EventQueue.invokeAndWait {
            Overlays.dialogs.add(
                Overlays.Dialog(title = "Desktop dialog", primary = "OK", close = "Cancel", width = 360.dp, onPrimary = { primaryClicks++ }) { _ ->
                    Column(Modifier.fillMaxWidth()) {
                        Button("Body", { bodyClicks++ })
                    }
                },
            )
        }
    }
}
