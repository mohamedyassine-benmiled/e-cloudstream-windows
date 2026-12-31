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
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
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
import com.lagradost.desktop.ui.screens.player.NativeVideo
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

/**
 * With the Windows native video playing, the video window (TvPlayer.kt) draws the app's dialogs over the picture (Fluent requests, engine
 * dialogs, Fluent dialogs). The TV shell in the main window must not draw a second copy under it: an open dialog appears once, not twice.
 */
class TvNativeDialogLayerTest {
    @get:Rule
    val compose = createComposeRule()

    private var clock = 10_000L
    private var savedOverlay = false

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-dialog-layer-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        clock = 10_000L
        TVInputReset()
        TvOverlays.reset()
        TvNav.reset()
        Overlays.dialogs.clear()
        InputMode.keyboard = false
        TvMode.setForTest(true)
        savedOverlay = NativeVideo.overlayActive
        NativeVideo.overlayActive = false
        EventQueue.invokeAndWait {
            Navigator.stack.forEach { it.vms.clear() }
            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Home))
        }
    }

    private fun TVInputReset() = TvInput.resetForTest { clock }

    @After
    fun tearDown() {
        NativeVideo.overlayActive = savedOverlay
        EventQueue.invokeAndWait { Overlays.dialogs.clear() }
        TvMode.setForTest(false)
        TvOverlays.reset()
        TvInput.resetForTest()
        TvNav.reset()
        NativeKeys.focusManager = null
        InputMode.keyboard = false
    }

    private fun frames(n: Int = 3) {
        repeat(n) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
    }

    private fun dialogCopies(): Int = runCatching { compose.onAllNodesWithText("Test dialog", useUnmergedTree = true).fetchSemanticsNodes().size }.getOrDefault(0)

    @Test
    fun theShellDrawsNoDialogLayerUnderTheNativeVideoWindow() {
        compose.setContent {
            FluentTheme {
                val fm = LocalFocusManager.current
                SideEffect { NativeKeys.focusManager = fm }
                val catch = remember { FocusRequester() }
                Box(
                    Modifier.requiredSize(960.dp, 540.dp).background(Fluent.colors.bg)
                        .onPreviewKeyEvent { NativeKeys.onPreviewKey(it) }.onKeyEvent { NativeKeys.onKey(it) },
                ) {
                    TvShell()
                    Box(Modifier.size(1.dp).focusRequester(catch).focusable().testTag("tv-dlg-catcher"))
                }
            }
        }
        compose.waitForIdle()
        frames(3)
        EventQueue.invokeAndWait { Overlays.dialogs.add(Overlays.Dialog(title = "Test dialog", close = "OK") {}) }
        frames(4)
        assertEquals(1, dialogCopies(), "without native video the TV shell draws the open dialog once")
        // the native video window is up (it draws the dialog layers over the picture): the shell's copy must be gone
        compose.runOnIdle { NativeVideo.overlayActive = true }
        frames(4)
        assertEquals(0, dialogCopies(), "with the native video overlay window up, the TV shell draws no second dialog layer")
        // video closed: the shell draws it again
        compose.runOnIdle { NativeVideo.overlayActive = false }
        frames(4)
        assertEquals(1, dialogCopies(), "after the native video closes the shell draws the dialog once again")
    }
}
