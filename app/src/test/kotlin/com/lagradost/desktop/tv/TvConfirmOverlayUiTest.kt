package com.lagradost.desktop.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.test.junit4.v2.createComposeRule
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
import com.lagradost.desktop.ui.tv.TvNav
import com.lagradost.desktop.ui.tv.TvOverlayHost
import com.lagradost.desktop.ui.tv.TvOverlays
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals

/**
 * The question over the page (Quit CloudStream? and every other confirm overlay) with the real overlay host and the real keys: it opens on
 * Stay, Right moves the highlight to Quit and it stays there even though the overlay recomposes (the old code's SideEffect put the focus
 * back on Stay on every recomposition, so OK always answered Stay), OK picks Quit and Back cancels.
 */
class TvConfirmOverlayUiTest {
    @get:Rule
    val compose = createComposeRule()

    private var clock = 10_000L
    private lateinit var catcher: FocusRequester
    private var confirmed = 0
    private var cancelled = 0
    private var bump: (() -> Unit)? = null

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-confirm-ui-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        clock = 10_000L
        TvInput.resetForTest { clock }
        TvOverlays.reset()
        TvNav.reset()
        InputMode.keyboard = false
        TvMode.setForTest(true)
        confirmed = 0
        cancelled = 0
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

    private fun press(key: Key) {
        compose.waitForIdle()
        clock += 400
        compose.onNodeWithTag("tv-confirm-catcher").performKeyInput { pressKey(key) }
        settle()
    }

    private fun ask() {
        compose.runOnIdle {
            TvOverlays.confirm(
                title = "Quit CloudStream?",
                text = "Do you want to close the app?",
                confirmLabel = "Quit",
                cancelLabel = "Stay",
                onConfirm = { confirmed++ },
                onCancel = { cancelled++ },
            )
        }
        settle()
    }

    private fun start() {
        compose.setContent {
            FluentTheme {
                val fm = LocalFocusManager.current
                SideEffect { NativeKeys.focusManager = fm }
                val catch = remember { FocusRequester() }
                catcher = catch
                var tick by remember { mutableIntStateOf(0) }
                SideEffect { bump = { tick++ } }
                Box(
                    Modifier.fillMaxSize().background(Fluent.colors.bg)
                        .onPreviewKeyEvent { NativeKeys.onPreviewKey(it) }.onKeyEvent { NativeKeys.onKey(it) },
                ) {
                    // reads the counter so a tick recomposes the host and the question inside it
                    if (tick >= 0) TvOverlayHost()
                    Box(Modifier.size(1.dp).focusRequester(catch).focusable().testTag("tv-confirm-catcher"))
                }
            }
        }
        compose.waitForIdle()
        compose.runOnIdle { runCatching { catcher.requestFocus() } }
        settle()
    }

    @Test
    fun rightMovesToConfirmThroughRecompositionsAndOkPicksIt() {
        start()
        ask()
        compose.onNodeWithText("Quit CloudStream?").assertExists()
        compose.onNodeWithText("Do you want to close the app?").assertExists()
        compose.onNodeWithText("Stay").assertExists()
        compose.onNodeWithText("Quit").assertExists()

        // it opens on Stay: OK without moving stays (cancels)
        press(Key.Enter)
        assertEquals(0, confirmed)
        assertEquals(1, cancelled, "the question opens on Stay, so OK answers Stay")
        assertEquals(null, TvOverlays.current)

        // Right moves to Quit; the overlay recomposes (the cursor move itself, and something behind the question ticking over)
        confirmed = 0; cancelled = 0
        ask()
        press(Key.DirectionRight)
        compose.runOnIdle { bump?.invoke() }
        settle()
        compose.runOnIdle { bump?.invoke() }
        settle()
        // OK picks Confirm: on the old code the SideEffect focused Stay again on every recomposition and OK cancelled
        press(Key.Enter)
        assertEquals(1, confirmed, "OK must pick Quit after Right moved the highlight there, through recompositions")
        assertEquals(0, cancelled)
        assertEquals(null, TvOverlays.current)

        // Back closes the question as Stay
        confirmed = 0; cancelled = 0
        ask()
        press(Key.Escape)
        assertEquals(0, confirmed)
        assertEquals(1, cancelled, "Back cancels the question")
        assertEquals(null, TvOverlays.current)
    }
}
