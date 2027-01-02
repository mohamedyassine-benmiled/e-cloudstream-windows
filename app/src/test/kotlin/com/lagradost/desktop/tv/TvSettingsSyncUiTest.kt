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
 * Reachability: TV Settings lists "Sync profiles" after IPTV; OK opens the hosted panel, Back returns
 * to the list with the cursor still on that entry, and OK opens the panel again.
 */
class TvSettingsSyncUiTest {
    @get:Rule
    val compose = createComposeRule()

    private var clock = 10_000L
    private lateinit var catcher: FocusRequester

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("ecs-tv-settings-sync-ui-test").toFile()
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
    fun tvSettingsOpensSyncProfilesAndBackReturnsToTheSameEntry() {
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
                    Box(Modifier.size(1.dp).focusRequester(catch).focusable().testTag("tv-settings-catcher"))
                    TvOverlayHost()
                }
            }
        }
        compose.waitForIdle()
        compose.runOnIdle { runCatching { catcher.requestFocus() } }
        settle()

        compose.onNodeWithText("Sync profiles").assertExists()
        // TV mode, accent, performance, autoplay, spoilers, spoiler titles, smooth, source, IPTV, then Sync profiles
        repeat(9) { press(Key.DirectionDown) }
        press(Key.Enter)
        settle()

        assertEquals(1, compose.onAllNodesWithTag("tv-sync-back").fetchSemanticsNodes().size)
        compose.onNodeWithTag("tv-sync-back").assertExists()
        // This test session has no bundled launcher, so the status card's Refresh holds the panel focus instead of a text box.
        assertTrue(!InputMode.textInputFocused, "without a launcher there is no text box to focus")
        compose.onNodeWithTag("sync-refresh").assertIsFocused()

        press(Key.Escape)
        assertEquals(0, compose.onAllNodesWithTag("tv-sync-back").fetchSemanticsNodes().size)
        compose.onNodeWithText("Settings").assertExists()

        compose.runOnIdle { runCatching { catcher.requestFocus() } }
        settle()
        press(Key.Enter)
        settle()
        assertEquals(1, compose.onAllNodesWithTag("tv-sync-back").fetchSemanticsNodes().size)
    }
}
