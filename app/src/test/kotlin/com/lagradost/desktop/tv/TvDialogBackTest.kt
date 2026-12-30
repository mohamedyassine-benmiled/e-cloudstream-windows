package com.lagradost.desktop.tv

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.NativeKeys
import com.lagradost.desktop.core.Entry
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.isTvDialogBack
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Overlays
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.awt.EventQueue
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The remote's Back key closes an open dialog of the app in TV mode: Escape, the Back key, the X11 raw key code 166, and Backspace while no
 * text field is typing (in a focused text box Backspace deletes a character instead).
 */
@OptIn(InternalComposeUiApi::class)
class TvDialogBackTest {
    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-dialog-back-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        EventQueue.invokeAndWait {
            Navigator.stack.forEach { it.vms.clear() }
            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Home))
        }
        Overlays.dialogs.clear()
        TvMode.setForTest(true)
        TvInput.resetForTest { 10_000L }
    }

    @After
    fun tearDown() {
        Overlays.dialogs.clear()
        TvInput.resetForTest()
        TvMode.setForTest(false)
    }

    private fun keyDown(key: Key) = KeyEvent(key = key, type = KeyEventType.KeyDown)

    private fun openDialog() {
        Overlays.show(Overlays.Dialog(title = "Remove?", close = "Keep", primary = "Remove") {})
        // Overlays.show adds the dialog on the event thread
        EventQueue.invokeAndWait {}
        assertEquals(1, Overlays.dialogs.size)
    }

    @Test
    fun theBackKeysOfARemoteAreBackForADialog() {
        // X11 raw key code 166 (Back on a Linux remote, an "undefined" Java key carrying the raw code)
        assertTrue(isTvDialogBack(tvMode = true, key = Key.Unknown, raw = 166L, textInputFocused = false), "raw 166 is Back")
        // Backspace is Back on a remote when no text box is typing; in a text box it deletes the last character instead
        assertTrue(isTvDialogBack(tvMode = true, key = Key.Backspace, raw = 0L, textInputFocused = false), "Backspace outside a text box is Back")
        assertFalse(isTvDialogBack(tvMode = true, key = Key.Backspace, raw = 0L, textInputFocused = true), "Backspace in a text box belongs to the box")
        // Escape and the Back key are Back as well, also while a text box has the focus
        assertTrue(isTvDialogBack(tvMode = true, key = Key.Escape, raw = 0L, textInputFocused = true))
        assertTrue(isTvDialogBack(tvMode = true, key = Key.Back, raw = 0L, textInputFocused = true))
        // outside TV mode, or for other keys, the desktop handling stays as it was
        assertFalse(isTvDialogBack(tvMode = false, key = Key.Escape, raw = 0L, textInputFocused = false))
        assertFalse(isTvDialogBack(tvMode = false, key = Key.Backspace, raw = 0L, textInputFocused = false))
        assertFalse(isTvDialogBack(tvMode = false, key = Key.Unknown, raw = 166L, textInputFocused = false))
        assertFalse(isTvDialogBack(tvMode = true, key = Key.Unknown, raw = 12L, textInputFocused = false))
        assertFalse(isTvDialogBack(tvMode = true, key = Key.A, raw = 0L, textInputFocused = false))
    }

    @Test
    fun rawBackspaceAndTheBackKeysCloseAnOpenAppDialogThroughTheWindowKeys() {
        assertFalse(InputModeProxy.textInputFocused, "no text box may hold the focus in this test")
        // Backspace (a remote whose Back key arrives as Backspace) closes the top dialog of the app
        openDialog()
        assertTrue(NativeKeys.onPreviewKey(keyDown(Key.Backspace)), "Backspace in TV mode is taken from the dialog")
        assertTrue(Overlays.dialogs.isEmpty(), "Backspace closed the open app dialog")
        // the Compose Back key closes it too
        openDialog()
        assertTrue(NativeKeys.onPreviewKey(keyDown(Key.Back)))
        assertTrue(Overlays.dialogs.isEmpty(), "the Back key closed the open app dialog")
        // and Escape, the desktop Back, as before
        openDialog()
        assertTrue(NativeKeys.onPreviewKey(keyDown(Key.Escape)))
        assertTrue(Overlays.dialogs.isEmpty(), "Escape closed the open app dialog")
        // a key that is not Back leaves the dialog open
        openDialog()
        NativeKeys.onPreviewKey(keyDown(Key.A))
        assertEquals(1, Overlays.dialogs.size, "an ordinary key must not close the dialog")
    }
}

/** Reads [com.lagradost.desktop.ui.fluent.InputMode.textInputFocused] without importing the whole UI mode in every test line */
private object InputModeProxy {
    val textInputFocused: Boolean get() = com.lagradost.desktop.ui.fluent.InputMode.textInputFocused
}
