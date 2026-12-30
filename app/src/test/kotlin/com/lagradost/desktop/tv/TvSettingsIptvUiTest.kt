package com.lagradost.desktop.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.NativeKeys
import com.lagradost.desktop.iptv.IptvPlaylists
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.tv.TvNav
import com.lagradost.desktop.ui.tv.TvOverlayHost
import com.lagradost.desktop.ui.tv.TvOverlays
import com.lagradost.desktop.ui.tv.TvSettings
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Reachability: TV Settings lists "IPTV and playlists"; OK on it opens the hosted playlist panel (real Compose focus), Back leaves a text box,
 * Back again returns to the Settings list with the cursor still on that entry, and OK opens the panel once more.
 */
class TvSettingsIptvUiTest {
    @get:Rule
    val compose = createComposeRule()

    private var clock = 10_000L
    private lateinit var catcher: FocusRequester
    private var debugEntry: com.lagradost.desktop.core.Entry? = null

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-settings-ui-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        clock = 10_000L
        TvInput.resetForTest { clock }
        TvOverlays.reset()
        TvNav.reset()
        InputMode.keyboard = false
        TvMode.setForTest(true)
        runCatching { IptvPlaylists.load() }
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
        compose.onNodeWithTag("tv-settings-catcher").performKeyInput { pressKey(key) }
        compose.waitForIdle()
        settle()
    }

    @Test
    fun tvSettingsOpensIptvAndBackReturnsToTheSameEntry() {
        compose.setContent {
            FluentTheme {
                val fm = LocalFocusManager.current
                SideEffect { NativeKeys.focusManager = fm }
                val catch = remember { FocusRequester() }
                catcher = catch
                Box(
                    Modifier.fillMaxSize().background(Fluent.colors.bg)
                        .onPreviewKeyEvent { NativeKeys.onPreviewKey(it) }.onKeyEvent { NativeKeys.onKey(it) }
                        .testTag("tv-settings-root"),
                ) {
                    val entry = remember { com.lagradost.desktop.core.Entry(com.lagradost.desktop.core.Route.Settings()) }
                    androidx.compose.runtime.CompositionLocalProvider(
                        com.lagradost.desktop.core.LocalNavEntry provides entry,
                        com.lagradost.desktop.ui.shell.LocalPageActive provides true,
                    ) { TvSettings() }
                    debugEntry = entry
                    // the keys of the test come through this focused catcher (the app's Window does this): it is the last child, so the
                    // Compose focus traversal into the hosted panel never lands on it
                    Box(Modifier.size(1.dp).focusRequester(catch).focusable().testTag("tv-settings-catcher"))
                    TvOverlayHost()
                }
            }
        }
        compose.waitForIdle()
        compose.runOnIdle { runCatching { catcher.requestFocus() } }
        settle()

        // the list opens on the first setting; "IPTV and playlists" is the ninth (tv, accent, performance, autoplay, spoilers, spoiler titles, smooth, source, iptv)
        compose.onNodeWithText("Settings").assertExists()
        compose.onNodeWithText("IPTV and playlists").assertExists()
        repeat(8) { press(Key.DirectionDown) }
        press(Key.Enter)
        settle()

        // the hosted playlist panel is open and its address box has the real Compose focus
        assertTrue(InputMode.textInputFocused, "the playlist address box must take the focus when the panel opens")
        assertEquals(1, compose.onAllNodesWithTag("tv-iptv-back").fetchSemanticsNodes().size)

        // first Back leaves the text box (to the Back to Settings chip), it does not close the panel
        press(Key.Escape)
        compose.onNodeWithTag("tv-iptv-back").assertIsFocused()
        assertEquals(1, compose.onAllNodesWithTag("tv-iptv-back").fetchSemanticsNodes().size)

        // second Back returns to the Settings list, with the cursor still on "IPTV and playlists"
        press(Key.Escape)
        compose.onNodeWithText("Settings").assertExists()
        assertEquals(0, compose.onAllNodesWithTag("tv-iptv-back").fetchSemanticsNodes().size)

        // the panel took the real Compose focus with it when it closed: the test gives the focus back to its window catcher (in the app
        // the Window sees every key whatever has the focus)
        compose.runOnIdle { runCatching { catcher.requestFocus() } }
        settle()
        // OK opens the panel again straight away: the cursor was kept on the entry
        press(Key.Enter)
        settle()
        assertTrue(InputMode.textInputFocused, "OK on IPTV and playlists opens the panel again")
        assertEquals(1, compose.onAllNodesWithTag("tv-iptv-back").fetchSemanticsNodes().size)
    }
}
