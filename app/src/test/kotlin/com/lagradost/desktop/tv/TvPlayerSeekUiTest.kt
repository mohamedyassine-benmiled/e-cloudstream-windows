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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.DesktopLifecycle
import com.lagradost.desktop.NativeKeys
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.screens.player.Hud
import com.lagradost.desktop.ui.screens.player.TV_SEEK_TICK_MS
import com.lagradost.desktop.ui.screens.player.TvPlayerHost
import com.lagradost.desktop.ui.screens.player.TvPlayerMenuData
import com.lagradost.desktop.ui.screens.player.TvPlayerMenuOption
import com.lagradost.desktop.ui.screens.player.TvPlayerOverlayUi
import com.lagradost.desktop.ui.screens.player.TvPlayerRawKeyObserver
import com.lagradost.desktop.ui.screens.player.TvPlayerUi
import com.lagradost.desktop.ui.tv.TvNav
import com.lagradost.desktop.ui.tv.TvOverlays
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Deterministic simulated-clock regressions for TV seek/ hold-to-seek: rapid taps (10 s each, actual clamped delta, one commit, authoritative
 * target across delayed host callbacks), holding Left/Right and OK on focused Back/Forward from 0 to 1:45:00 in tens of seconds, release,
 * direction change, bounds, watchdog, focus/overlay/dialog/menu/disposal stops, buffering, live/DVR restrictions and untouched D-pad/menu
 * navigation. No real player, network, TV or user data is touched.
 */
class TvPlayerSeekUiTest {
    @get:Rule
    val compose = createComposeRule()

    private class FakeHost : TvPlayerHost {
        override var title by mutableStateOf("The Show")
        override var episodeLabel by mutableStateOf<String?>("S1 · E1")
        override var subtitle by mutableStateOf<String?>("S1 · E1 · Source A")
        override var loadingText by mutableStateOf<String?>(null)
        override var failure by mutableStateOf<String?>(null)
        override var live by mutableStateOf(false)
        override var hasNext by mutableStateOf(true)
        override var hasPrev by mutableStateOf(false)
        override var activeStamp by mutableStateOf<Any?>(null)
        override var stampLabel by mutableStateOf("Skip intro")
        override var positionMs by mutableStateOf(0L)
        override var durationMs by mutableStateOf(6_300_000L)
        override var showsPause by mutableStateOf(true)
        override var playing by mutableStateOf(true)
        override var buffering by mutableStateOf(false)
        override var hud by mutableStateOf<Hud?>(null)
        override var hasChannels by mutableStateOf(false)
        override var mediaKey by mutableStateOf<Any?>("e1|srcA")
        override var seekRange by mutableStateOf<TvSeekRange?>(TvSeekRange(0L, 6_300_000L))
        val log = ArrayList<String>()

        override fun clearHud(h: Hud) { if (hud === h) hud = null }
        override fun showHud(glyph: String, text: String, fraction: Float?) { hud = Hud(glyph, text, fraction) }
        override fun leave() { log += "leave" }
        override fun togglePlay(): Boolean {
            playing = !playing
            showsPause = playing
            log += "toggle"
            return playing
        }
        override fun play() { playing = true; showsPause = true; log += "play" }
        override fun pause() { playing = false; showsPause = false; log += "pause" }
        override fun seekTo(ms: Long) { log += "seek:$ms" }
        override fun seekBy(ms: Long) { log += "seekBy:$ms" }
        override fun nextEpisode() { log += "next" }
        override fun prevEpisode() { log += "prev" }
        override fun skipStamp() { log += "skip"; activeStamp = null }
        override fun stepVolume(dir: Int) { log += "volume:$dir" }
        override fun toggleMute() { log += "mute" }
        override fun restartPlayback() { log += "retry" }
        override fun subtitlesMenu(): TvPlayerMenuData = TvPlayerMenuData(
            "Subtitles",
            listOf(TvPlayerMenuOption("off", "Off", checked = true) { log += "sub:off" }, TvPlayerMenuOption("sub0", "English") { log += "sub:en" }),
            0,
        )
        override fun audioMenu(): TvPlayerMenuData = TvPlayerMenuData("Audio", listOf(TvPlayerMenuOption("none", "No audio tracks yet", enabled = false)), 0)
        override fun sourcesMenu(): TvPlayerMenuData = TvPlayerMenuData("Quality and source", listOf(TvPlayerMenuOption("src0", "1080p", checked = true) { log += "source:0" }), 0)
        override fun episodesMenu(): TvPlayerMenuData = TvPlayerMenuData("Episodes", listOf(TvPlayerMenuOption("ep0", "S1 · E1", checked = true) { log += "ep:0" }), 0)
    }

    private var clock = 0L
    private lateinit var catcher: FocusRequester
    private lateinit var ui: TvPlayerUi
    private var autoSkipSaved = false
    private var autoSkipDelaySaved = false
    private var pinSaved = false
    private var recorderSaved: ((androidx.compose.ui.input.key.KeyEvent) -> Boolean)? = null

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-player-seek-ui-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        clock = 0L
        TvInput.resetForTest { clock }
        TvOverlays.reset()
        TvNav.reset()
        InputMode.keyboard = false
        TvMode.setForTest(true)
        pinSaved = com.lagradost.desktop.ui.shell.PinLock.covered
        recorderSaved = com.lagradost.desktop.ui.screens.player.KeyRecorder.listener
        com.lagradost.desktop.ui.shell.PinLock.covered = false
        com.lagradost.desktop.ui.screens.player.KeyRecorder.listener = null
        DesktopLifecycle.windowFocus(true)
        autoSkipSaved = Appearance.autoSkipStamps
        autoSkipDelaySaved = Appearance.autoSkipDelay5s
        Appearance.autoSkipStamps = false
        Appearance.autoSkipDelay5s = false
    }

    @After
    fun tearDown() {
        runCatching { compose.runOnIdle { Overlays.dialogs.clear() } }
        DesktopLifecycle.windowFocus(true)
        com.lagradost.desktop.ui.shell.PinLock.covered = pinSaved
        com.lagradost.desktop.ui.screens.player.KeyRecorder.listener = recorderSaved
        Appearance.autoSkipStamps = autoSkipSaved
        Appearance.autoSkipDelay5s = autoSkipDelaySaved
        TvMode.setForTest(false)
        TvInput.resetForTest()
        TvOverlays.reset()
        TvNav.reset()
        NativeKeys.focusManager = null
        InputMode.keyboard = false
    }

    private fun start(host: FakeHost, deferRawRelease: Boolean = false) {
        compose.setContent {
            FluentTheme {
                val fm = LocalFocusManager.current
                SideEffect { NativeKeys.focusManager = fm }
                val catch = remember { FocusRequester() }
                catcher = catch
                val scope = rememberCoroutineScope()
                val state = remember { TvPlayerUi(host, scope, deferRawRelease) { clock }.also { ui = it } }
                Box(
                    Modifier.fillMaxSize().background(Color.Black)
                        .onPreviewKeyEvent { NativeKeys.onPreviewKey(it) }.onKeyEvent { NativeKeys.onKey(it) },
                ) {
                    TvPlayerOverlayUi(state, host)
                    Box(Modifier.size(1.dp).focusRequester(catch).focusable().testTag("tv-seek-catcher"))
                }
            }
        }
        compose.mainClock.autoAdvance = false
        compose.waitForIdle()
        frames(3)
        compose.runOnIdle { runCatching { catcher.requestFocus() } }
        frames(2)
    }

    private fun frames(n: Int = 2) {
        repeat(n) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
    }

    private fun advanceCompose(ms: Long) {
        compose.mainClock.advanceTimeBy(ms)
        compose.waitForIdle()
    }

    private fun pressCompose(key: Key) {
        compose.waitForIdle()
        compose.onNodeWithTag("tv-seek-catcher").performKeyInput { pressKey(key) }
        frames(2)
    }

    /** Raw key down (initial press); [rawKey] runs on the UI thread like an AWT dispatcher callback */
    private fun down(key: TvKey, at: Long) {
        compose.runOnIdle {
            clock = at
            ui.rawKey(key, down = true, repeat = false, at = at)
        }
    }

    /** Raw repeat + tick at the same simulated instant (a held key repeat and the frame clock) */
    private fun repeatTick(key: TvKey, at: Long) {
        compose.runOnIdle {
            clock = at
            ui.rawKey(key, down = true, repeat = true, at = at)
            ui.tick(at)
        }
    }

    /** Raw key up, then a tick past the X11 repeat window so the release finalizes at its exact timestamp on every desktop OS */
    private fun up(key: TvKey, at: Long) {
        compose.runOnIdle {
            clock = at
            ui.rawKey(key, down = false, repeat = false, at = at)
            ui.tick(at + TvPressReader.X11_REPEAT_MS + 1)
        }
    }

    /** Short physical tap: down then up (release keeps the preview pending for rapid taps/rest, or commits a focused skip control) */
    private fun tap(key: TvKey, downAt: Long, upAt: Long = downAt + 70) {
        compose.runOnIdle {
            clock = downAt
            ui.rawKey(key, down = true, repeat = false, at = downAt)
            clock = upAt
            ui.rawKey(key, down = false, repeat = false, at = upAt)
            ui.tick(upAt + TvPressReader.X11_REPEAT_MS + 1)
        }
    }

    private fun tapOk(at: Long, upAt: Long = at + 70) = tap(TvKey.Ok, at, upAt)

    private fun seeks(host: FakeHost): List<String> = host.log.filter { it.startsWith("seek:") || it.startsWith("seekBy:") }

    @Test
    fun rapidTapsKeepTenSecondStepsCoalesceAndUseTheAuthoritativeTargetWithDelayedCallbacks() {
        val host = FakeHost()
        start(host)
        // three quick taps while the controls are hidden: 10 s each, +30 s preview, nothing sent yet
        tap(TvKey.Right, 100, 170)
        tap(TvKey.Right, 300, 370)
        tap(TvKey.Right, 500, 570)
        frames(2)
        assertEquals(30_000L, ui.previewTarget)
        assertEquals(30_000L, ui.previewDelta, "actual cumulative delta is +10 s per tap, no growing 5/10/15/25 step and no clamp lie")
        assertEquals(30_000L, ui.previewTarget?.minus(0L))
        compose.onNodeWithTag("tv-player-seek-target").assertTextEquals("00:30")
        assertTrue(seeks(host).isEmpty(), "a tap preview does not seek until OK or the rest timer")

        // OK commits the single pending target once; the host position callback is delayed and still reports 0
        tapOk(1_000)
        frames(2)
        assertNull(ui.previewTarget)
        assertEquals(listOf("seek:30000"), seeks(host), "coalesced into one seek, not one per repeat/tap")
        assertEquals(0L, host.positionMs, "mpv callback delayed: still at the old position")

        // another rapid tap while the callback is still stale must build on 30 s, not on the old 0
        tap(TvKey.Right, 1_200, 1_270)
        frames(2)
        assertEquals(40_000L, ui.previewTarget)
        assertEquals(10_000L, ui.previewDelta)
        // a stale late callback arriving now must not move the authoritative pending target
        compose.runOnIdle { host.positionMs = 0L; ui.tick(1_400) }
        assertEquals(40_000L, ui.previewTarget)
        tapOk(1_500)
        assertEquals(listOf("seek:30000", "seek:40000"), seeks(host))

        // once the position catches up and playback advances, the next preview starts from real playback
        compose.runOnIdle { host.positionMs = 40_000L; ui.tick(1_600); host.positionMs = 40_600L }
        tap(TvKey.Right, 2_600, 2_670)
        frames(2)
        assertEquals(50_600L, ui.previewTarget)
        assertEquals(10_000L, ui.previewDelta)
        // rest timer (Compose clock) commits the pending preview once
        advanceCompose(TvSeek.RESET_MS + 100)
        assertEquals("seek:50600", seeks(host).last())
        assertEquals(3, seeks(host).size)
        // no duplicate seek when more time passes
        advanceCompose(2_000)
        assertEquals(3, seeks(host).size)
    }

    @Test
    fun holdingRightHiddenReachesOneFortyFiveCommitsOnceAtReleaseAndStops() {
        val host = FakeHost()
        start(host)
        var reachedAt = -1L
        var releaseAt = 0L
        compose.runOnIdle {
            clock = 0L
            ui.rawKey(TvKey.Right, down = true, repeat = false, at = 0)
            ui.tick(0)
            assertEquals(10_000L, ui.previewTarget)
            var t = 0L
            while (t < 50_000L && ui.previewTarget != 6_300_000L) {
                t += 40
                clock = t
                ui.rawKey(TvKey.Right, down = true, repeat = true, at = t)
                ui.tick(t)
            }
            reachedAt = t
            assertTrue(reachedAt in 10_000..45_000, "0 -> 1:45:00 must take tens of seconds, took $reachedAt ms")
            assertEquals(6_300_000L, ui.previewTarget)
            assertEquals(6_300_000L, ui.previewDelta)
            // hold far past the end: target and actual delta stay clamped at 1:45:00
            repeat(50) {
                t += 40
                clock = t
                ui.rawKey(TvKey.Right, down = true, repeat = true, at = t)
                ui.tick(t)
            }
            assertEquals(6_300_000L, ui.previewTarget)
            assertEquals(6_300_000L, ui.previewDelta)
            assertTrue(seeks(host).isEmpty(), "holding only previews; no per-repeat seeks are sent")
            releaseAt = t
            ui.rawKey(TvKey.Right, down = false, repeat = false, at = releaseAt)
            ui.tick(releaseAt + 40)
        }
        frames(2)
        assertTrue(releaseAt > reachedAt)
        assertNull(ui.previewTarget)
        assertFalse(ui.seekHolding)
        assertEquals(listOf("seek:6300000"), seeks(host), "release commits the exact frozen target exactly once")
        compose.onNodeWithTag("tv-player-seek-target").assertDoesNotExist()
        // nothing after release can continue the seek or commit again
        compose.runOnIdle {
            clock = releaseAt + 60_000
            ui.tick(clock)
            ui.rawKey(TvKey.Right, down = true, repeat = true, at = clock)
            ui.tick(clock)
            ui.rawKey(TvKey.Right, down = false, repeat = false, at = clock)
            ui.tick(clock + 40)
        }
        assertEquals(listOf("seek:6300000"), seeks(host))
        assertNull(ui.previewTarget)
    }

    @Test
    fun holdingOkOnFocusedForwardAndRewindReachesFeatureLengthBothWaysWhileShortOkKeepsTenSeconds() {
        val host = FakeHost()
        start(host)
        compose.runOnIdle { ui.showBar(TvPlayerButton.Forward.id) }
        frames(2)
        assertEquals("forward", ui.cursor.item)

        // short OK on Forward: configured 10 s step, committed on release, focus stays on the button
        tapOk(10, 80)
        frames(2)
        assertEquals(listOf("seek:10000"), seeks(host))
        assertTrue(ui.controls)
        assertEquals("forward", ui.cursor.item)
        assertEquals(0L, host.positionMs, "host callback still delayed")

        // hold OK on Forward from the authoritative 10 s target all the way to 1:45:00
        var reachedAt = -1L
        var releaseAt = 0L
        compose.runOnIdle {
            var t = 200L
            clock = t
            ui.rawKey(TvKey.Ok, down = true, repeat = false, at = t)
            ui.tick(t)
            assertEquals(20_000L, ui.previewTarget, "+10 s from the authoritative pending target")
            while (t < 50_000L && ui.previewTarget != 6_300_000L) {
                t += 40
                clock = t
                ui.rawKey(TvKey.Ok, down = true, repeat = true, at = t)
                ui.tick(t)
            }
            reachedAt = t
            assertTrue(reachedAt - 200L in 10_000..45_000, "holding OK Forward took ${reachedAt - 200L} ms")
            assertEquals(6_300_000L, ui.previewTarget)
            assertEquals(6_290_000L, ui.previewDelta, "actual movement from the authoritative 10 s base to 1:45:00 is +1:44:50")
            assertTrue(ui.controls, "holding OK on the bar does not close the controls")
            assertEquals("forward", ui.cursor.item)
            assertEquals(1, seeks(host).size, "no seek while OK is held")
            repeat(5) {
                t += 40
                clock = t
                ui.rawKey(TvKey.Ok, down = true, repeat = true, at = t)
                ui.tick(t)
            }
            assertEquals(6_300_000L, ui.previewTarget)
            releaseAt = t
            ui.rawKey(TvKey.Ok, down = false, repeat = false, at = releaseAt)
            ui.tick(releaseAt + 40)
        }
        frames(2)
        assertTrue(releaseAt > reachedAt)
        assertEquals(listOf("seek:10000", "seek:6300000"), seeks(host))
        assertEquals("forward", ui.cursor.item)
        assertTrue(ui.controls)
        assertNull(ui.previewTarget)

        // callbacks caught up at 1:45:00; focus Rewind: short OK goes back 10 s, holding OK goes back to 0 in tens of seconds
        compose.runOnIdle { host.positionMs = 6_300_000L; ui.showBar(TvPlayerButton.Rewind.id) }
        frames(2)
        assertEquals("rewind", ui.cursor.item)
        tapOk(50_000, 50_070)
        frames(2)
        assertEquals("seek:6290000", seeks(host).last())
        assertEquals("rewind", ui.cursor.item)
        var backAt = 0L
        compose.runOnIdle {
            var t = 50_200L
            clock = t
            ui.rawKey(TvKey.Ok, down = true, repeat = false, at = t)
            ui.tick(t)
            assertEquals(6_280_000L, ui.previewTarget)
            while (t < 110_000L && ui.previewTarget != 0L) {
                t += 40
                clock = t
                ui.rawKey(TvKey.Ok, down = true, repeat = true, at = t)
                ui.tick(t)
            }
            backAt = t
            assertTrue(backAt - 50_200L in 10_000..45_000, "holding OK Rewind took ${backAt - 50_200L} ms")
            assertEquals(0L, ui.previewTarget)
            assertEquals(-6_290_000L, ui.previewDelta, "actual signed delta from the authoritative 1:44:50 base to 0 is -1:44:50")
            ui.rawKey(TvKey.Ok, down = false, repeat = false, at = t)
            ui.tick(t + 40)
        }
        frames(2)
        assertEquals(listOf("seek:10000", "seek:6300000", "seek:6290000", "seek:0"), seeks(host))
        assertTrue(ui.controls)
        assertEquals("rewind", ui.cursor.item)
    }

    @Test
    fun reverseDirectionWhileHoldingAndClampingAtBothBounds() {
        val host = FakeHost().apply { positionMs = 3_000_000L }
        start(host)
        var forwardTarget = 0L
        var committed = 0L
        compose.runOnIdle {
            clock = 0L
            ui.rawKey(TvKey.Right, down = true, repeat = false, at = 0)
            ui.tick(0)
            var t = 0L
            repeat(75) {
                t += 40
                clock = t
                ui.rawKey(TvKey.Right, down = true, repeat = true, at = t)
                ui.tick(t)
            }
            forwardTarget = ui.previewTarget!!
            assertTrue(forwardTarget > 3_000_000L)
            // direction change while still in the same preview: 10 s step back from the pending target, then accelerate back
            t += 100
            clock = t
            ui.rawKey(TvKey.Left, down = true, repeat = false, at = t)
            ui.tick(t)
            assertEquals(forwardTarget - 10_000L, ui.previewTarget)
            assertEquals((forwardTarget - 10_000L) - 3_000_000L, ui.previewDelta, "anchor stays the preview start; delta stays actual signed movement")
            val reverseStart = ui.previewTarget!!
            var tt = 0L
            repeat(50) {
                tt += 40
                clock = t + tt
                ui.rawKey(TvKey.Left, down = true, repeat = true, at = t + tt)
                ui.tick(t + tt)
            }
            assertTrue(ui.previewTarget!! < reverseStart, "reversing must move back from the pending target")
            assertEquals(ui.previewTarget!! - 3_000_000L, ui.previewDelta)
            // release of the old Right key is ignored; release of Left commits the frozen target once
            committed = ui.previewTarget!!
            ui.rawKey(TvKey.Right, down = false, repeat = false, at = t + tt)
            assertEquals(committed, ui.previewTarget)
            ui.rawKey(TvKey.Left, down = false, repeat = false, at = t + tt)
            ui.tick(t + tt + 40)
        }
        frames(2)
        assertEquals(listOf("seek:$committed"), seeks(host))

        // clamping at 0: Left at 00:00 previews 00:00 with ±00:00 delta and commits no no-op seek
        compose.runOnIdle {
            host.mediaKey = "e2|srcA"
            ui.onMediaChanged()
            host.positionMs = 0L
            ui.tick(1_000_000)
        }
        frames(2)
        tap(TvKey.Left, 2_000_000, 2_000_070)
        frames(2)
        assertEquals(0L, ui.previewTarget)
        assertEquals(0L, ui.previewDelta)
        val countBefore = seeks(host).size
        tapOk(2_000_100)
        frames(2)
        assertEquals(countBefore, seeks(host).size, "a clamped no-op must not send a seek")

        // clamping at the end: only 5 s left; holding shows +5 s / 1:45:00, not a made-up step sum
        compose.runOnIdle { host.positionMs = 6_295_000L; ui.tick(5_000_000) }
        tap(TvKey.Right, 5_000_000, 5_000_070)
        frames(2)
        assertEquals(6_300_000L, ui.previewTarget)
        assertEquals(5_000L, ui.previewDelta)
        compose.runOnIdle {
            clock = 5_000_100
            ui.rawKey(TvKey.Right, down = true, repeat = false, at = clock)
            ui.tick(clock)
            var t = clock
            repeat(75) {
                t += 40
                clock = t
                ui.rawKey(TvKey.Right, down = true, repeat = true, at = t)
                ui.tick(t)
            }
            assertEquals(6_300_000L, ui.previewTarget)
            assertEquals(5_000L, ui.previewDelta, "actual delta stays clamped to the 5 s that were left")
            clock = t
            ui.rawKey(TvKey.Right, down = false, repeat = false, at = t)
            ui.tick(t + 40)
        }
        frames(2)
        assertEquals("seek:6300000", seeks(host).last())
    }

    @Test
    fun missingKeyUpIsStoppedByTheWatchdogAndNeverRunsAway() {
        val host = FakeHost()
        start(host)
        var expected = 0L
        compose.runOnIdle {
            clock = 0L
            ui.rawKey(TvKey.Right, down = true, repeat = false, at = 0)
            ui.tick(0)
            var t = 0L
            while (t < 1_000L) {
                t += 40
                clock = t
                ui.rawKey(TvKey.Right, down = true, repeat = true, at = t)
                ui.tick(t)
            }
            val lastInput = t
            // no repeats or key-up ever arrive: tick until the stale watchdog stops the hold and commits the frozen target
            while (ui.seekHolding && t < lastInput + 5_000L) {
                t += 40
                clock = t
                ui.tick(t)
            }
            assertFalse(ui.seekHolding)
            expected = 10_000L + TvSeek.holdBoostMs(lastInput + TvSeek.HOLD_STALE_MS)
        }
        frames(2)
        assertEquals(listOf("seek:$expected"), seeks(host), "watchdog commits the frozen target once")
        assertTrue(expected > 10_000L && expected < 1_000_000L, "lost key-up target stays bounded, was $expected")
        assertNull(ui.previewTarget)
        compose.runOnIdle {
            clock = 300_000L
            ui.tick(clock)
            ui.rawKey(TvKey.Right, down = true, repeat = true, at = clock)
            ui.tick(clock)
        }
        assertEquals(listOf("seek:$expected"), seeks(host), "nothing continues after the watchdog stopped the hold")
    }

    @Test
    fun focusLossOverlayDialogAndPlayerMenuStopTheHoldAndDisposalDropsIt() {
        val host = FakeHost()
        start(host)

        // focus loss while holding: cancel the preview/hold without seeking behind the lost focus or continuing in the background
        compose.runOnIdle {
            clock = 0L
            ui.rawKey(TvKey.Right, down = true, repeat = false, at = 0)
            ui.tick(0)
            var t = 0L
            repeat(50) {
                t += 40
                clock = t
                ui.rawKey(TvKey.Right, down = true, repeat = true, at = t)
                ui.tick(t)
            }
            DesktopLifecycle.windowFocus(false)
            ui.tick(t + 100)
            assertEquals(0, seeks(host).size, "a commit must not land after focus was lost")
            assertNull(ui.previewTarget)
            assertFalse(ui.seekHolding)
            clock = 100_000L
            ui.tick(clock)
            // even a Windows-style raw release while focus is still lost must not commit
            ui.rawKey(TvKey.Right, down = false, repeat = false, at = clock)
            DesktopLifecycle.windowFocus(true)
            ui.tick(clock)
            assertEquals(0, seeks(host).size, "focus loss must not leave the hold running or commit later")
        }

        // TV overlay (e.g. keyboard/menu) stops the hold without seeking behind it
        host.log.clear()
        compose.runOnIdle {
            clock = 200_000L
            ui.rawKey(TvKey.Right, down = true, repeat = false, at = clock)
            ui.tick(clock)
            var t = clock
            repeat(50) {
                t += 40
                clock = t
                ui.rawKey(TvKey.Right, down = true, repeat = true, at = t)
                ui.tick(t)
            }
            TvOverlays.menu("Overlay", null, emptyList())
            ui.tick(t + 16)
            assertNull(ui.previewTarget)
            assertFalse(ui.seekHolding)
            clock = t + 10_000
            ui.tick(clock)
            assertTrue(seeks(host).isEmpty(), "an overlay cancels the preview instead of seeking behind it")
            TvOverlays.reset()
        }

        // an app dialog (Fluent/Android) stops the hold without seeking behind it
        compose.runOnIdle {
            clock = 300_000L
            ui.rawKey(TvKey.Right, down = true, repeat = false, at = clock)
            ui.tick(clock)
            var t = clock
            repeat(50) {
                t += 40
                clock = t
                ui.rawKey(TvKey.Right, down = true, repeat = true, at = t)
                ui.tick(t)
            }
            val dialog = Overlays.Dialog(title = "Dialog", body = { _ -> })
            Overlays.dialogs.add(dialog)
            ui.tick(t + 16)
            assertNull(ui.previewTarget)
            assertFalse(ui.seekHolding)
            clock = t + 10_000
            ui.tick(clock)
            assertTrue(seeks(host).isEmpty(), "a dialog cancels the preview instead of seeking behind it")
            Overlays.dialogs.remove(dialog)
        }

        // opening the player's own menu commits the pending preview once and stops the hold; nothing grows while it is open
        compose.runOnIdle {
            clock = 400_000L
            ui.rawKey(TvKey.Right, down = true, repeat = false, at = clock)
            ui.tick(clock)
            var t = clock
            repeat(50) {
                t += 40
                clock = t
                ui.rawKey(TvKey.Right, down = true, repeat = true, at = t)
                ui.tick(t)
            }
            val before = ui.previewTarget!!
            ui.openMenu(TvPlayerButton.Subtitles)
            assertEquals(listOf("seek:$before"), seeks(host))
            assertFalse(ui.seekHolding)
            assertNotNull(ui.menu)
            clock = t + 20_000
            ui.tick(clock)
            ui.rawKey(TvKey.Right, down = true, repeat = true, at = clock)
            ui.tick(clock)
            assertEquals(listOf("seek:$before"), seeks(host), "no hold movement while a menu is open")
            ui.closeMenu()
        }
        frames(2)

        // disposal drops the preview and ignores every later key/tick
        host.log.clear()
        compose.runOnIdle {
            clock = 500_000L
            ui.rawKey(TvKey.Right, down = true, repeat = false, at = clock)
            ui.tick(clock)
            var t = clock
            repeat(50) {
                t += 40
                clock = t
                ui.rawKey(TvKey.Right, down = true, repeat = true, at = t)
                ui.tick(t)
            }
            ui.dispose()
            assertNull(ui.previewTarget)
            assertFalse(ui.seekHolding)
            clock = t + 10_000
            ui.tick(clock)
            ui.rawKey(TvKey.Right, down = true, repeat = true, at = clock)
            ui.rawKey(TvKey.Right, down = false, repeat = false, at = clock)
            ui.tick(clock + 40)
            assertEquals(0, seeks(host).size)
            assertNull(ui.previewTarget)
        }
    }

    @Test
    fun bufferingStillAllowsSeeksAndPlainLiveIsRestrictedWhileDvrIsClampedToItsWindow() {
        val host = FakeHost().apply {
            positionMs = 100_000L
            buffering = true
        }
        start(host)
        // buffering: preview and commit still work (position callbacks may be stale)
        tap(TvKey.Right, 0, 70)
        frames(2)
        assertEquals(110_000L, ui.previewTarget)
        assertEquals(10_000L, ui.previewDelta)
        tapOk(100)
        frames(2)
        assertEquals(listOf("seek:110000"), seeks(host))

        // plain live (no DVR window): no preview, no seek, no seek buttons
        compose.runOnIdle {
            host.mediaKey = "live"
            ui.onMediaChanged()
            host.buffering = false
            host.live = true
            host.durationMs = 0L
            host.positionMs = 300_000L
            host.seekRange = null
        }
        frames(2)
        assertTrue(ui.buttons.none { it == TvPlayerButton.Rewind || it == TvPlayerButton.Forward })
        compose.runOnIdle {
            clock = 1_000_000L
            ui.rawKey(TvKey.Right, down = true, repeat = false, at = clock)
            ui.tick(clock)
            ui.rawKey(TvKey.Right, down = false, repeat = false, at = clock + 80)
            ui.tick(clock + 200)
            ui.rawKey(TvKey.Ok, down = true, repeat = false, at = clock + 300)
            ui.rawKey(TvKey.Ok, down = false, repeat = false, at = clock + 350)
        }
        frames(2)
        assertNull(ui.previewTarget)
        assertEquals(listOf("seek:110000"), seeks(host), "plain live must not seek")

        // DVR live: seekable only inside [liveStart, liveEdge], hidden Left/Right still works there and clamps
        compose.runOnIdle {
            host.mediaKey = "dvr"
            ui.onMediaChanged()
            host.positionMs = 300_000L
            host.seekRange = TvSeekRange(100_000L, 400_000L)
            clock = 2_000_000L
        }
        frames(2)
        tap(TvKey.Right, 2_000_000, 2_000_070)
        frames(2)
        assertEquals(310_000L, ui.previewTarget)
        assertEquals(10_000L, ui.previewDelta)
        tapOk(2_000_100)
        frames(2)
        assertEquals("seek:310000", seeks(host).last())

        // held DVR seek from 310 s (callback caught up) forward: clamped at the live edge 400 s, delta +90 s, one commit
        compose.runOnIdle {
            host.positionMs = 310_000L
            clock = 2_000_200L
            ui.rawKey(TvKey.Right, down = true, repeat = false, at = clock)
            ui.tick(clock)
            var t = clock
            while (t < 2_050_000L && ui.previewTarget != 400_000L) {
                t += 40
                clock = t
                ui.rawKey(TvKey.Right, down = true, repeat = true, at = t)
                ui.tick(t)
            }
            assertEquals(400_000L, ui.previewTarget)
            assertEquals(90_000L, ui.previewDelta)
            repeat(10) {
                t += 40
                clock = t
                ui.rawKey(TvKey.Right, down = true, repeat = true, at = t)
                ui.tick(t)
            }
            assertEquals(400_000L, ui.previewTarget)
            assertEquals(90_000L, ui.previewDelta)
            clock = t
            ui.rawKey(TvKey.Right, down = false, repeat = false, at = t)
            ui.tick(t + 40)
        }
        frames(2)
        assertEquals("seek:400000", seeks(host).last())

        // DVR window vanishes (live without DVR now): hold is cancelled, no out-of-window seek
        compose.runOnIdle {
            host.positionMs = 300_000L
            host.seekRange = TvSeekRange(100_000L, 400_000L)
            clock = 3_000_000L
            ui.rawKey(TvKey.Left, down = true, repeat = false, at = clock)
            ui.tick(clock)
            var t = clock
            repeat(20) {
                t += 40
                clock = t
                ui.rawKey(TvKey.Left, down = true, repeat = true, at = t)
                ui.tick(t)
            }
            val count = seeks(host).size
            host.seekRange = null
            ui.tick(t + 16)
            assertNull(ui.previewTarget)
            clock = t + 10_000
            ui.tick(clock)
            assertEquals(count, seeks(host).size)
        }
    }

    @Test
    fun dpadNavigationMenusAndOtherLongPressesAreNotTurnedIntoSeeks() {
        val host = FakeHost().apply { positionMs = 60_000L }
        start(host)
        compose.runOnIdle { ui.showBar(TvPlayerButton.PlayPause.id) }
        frames(2)
        // controls visible: Left/Right move along the bar, never seek or show a preview
        pressCompose(Key.DirectionRight)
        pressCompose(Key.DirectionRight)
        frames(1)
        assertEquals("forward", ui.cursor.item)
        assertEquals(0L, ui.previewDelta)
        assertNull(ui.previewTarget)
        assertFalse(ui.seekHolding)
        assertTrue(host.log.isEmpty())
        pressCompose(Key.DirectionLeft)
        assertEquals("rewind", ui.cursor.item)
        assertTrue(host.log.isEmpty())
        // a repeated Right while only navigating does not start a hold either
        compose.runOnIdle {
            clock = 500L
            ui.rawKey(TvKey.Right, down = true, repeat = true, at = clock)
            ui.rawKey(TvKey.Right, down = false, repeat = false, at = clock)
            ui.tick(clock + 100)
        }
        assertNull(ui.previewTarget)
        assertTrue(host.log.isEmpty())

        // OK on Play/Pause toggles once; raw OK repeats with no skip-control hold are ignored (no other long-press breakage)
        compose.runOnIdle { ui.showBar(TvPlayerButton.PlayPause.id) }
        frames(2)
        pressCompose(Key.Enter)
        frames(1)
        assertEquals(listOf("toggle"), host.log)
        compose.runOnIdle {
            clock = 1_000L
            ui.rawKey(TvKey.Ok, down = true, repeat = true, at = 1_000)
            ui.rawKey(TvKey.Ok, down = true, repeat = true, at = 1_040)
            ui.rawKey(TvKey.Ok, down = false, repeat = false, at = 1_080)
            ui.tick(1_200)
        }
        assertEquals(listOf("toggle"), host.log, "holding OK elsewhere must not repeat the command or seek")
        assertNull(ui.previewTarget)

        // menus keep D-pad navigation and pick with OK
        compose.runOnIdle { ui.openMenu(TvPlayerButton.Subtitles) }
        frames(2)
        assertEquals("pm:0", ui.cursor.row)
        pressCompose(Key.DirectionDown)
        frames(1)
        assertEquals("sub0", ui.cursor.item)
        pressCompose(Key.Enter)
        frames(1)
        assertEquals("sub:en", host.log.last())
        assertTrue(seeks(host).isEmpty())
    }

    @Test
    fun overlayTickerAdvancesAHoldOnTheSimulatedClockAndStopsOnRelease() {
        val host = FakeHost()
        start(host)
        compose.runOnIdle {
            clock = 0L
            ui.rawKey(TvKey.Right, down = true, repeat = false, at = 0)
        }
        frames(2)
        assertTrue(ui.seekHolding, "the overlay observes the hold and starts its ticker")
        // the overlay LaunchedEffect ticker (delay TV_SEEK_TICK_MS) reads the injected simulated clock
        compose.runOnIdle { clock = 1_000L }
        compose.mainClock.advanceTimeBy(TV_SEEK_TICK_MS * 4)
        compose.waitForIdle()
        frames(1)
        val at1s = ui.previewTarget
        assertNotNull(at1s)
        assertEquals(10_000L + TvSeek.holdBoostMs(1_000), at1s, "ticker advanced the preview target on the simulated clock")
        assertTrue(seeks(host).isEmpty())
        compose.runOnIdle {
            clock = 1_000L
            ui.rawKey(TvKey.Right, down = false, repeat = false, at = 1_000)
            ui.tick(1_040)
        }
        frames(2)
        assertEquals(listOf("seek:$at1s"), seeks(host), "release commits exactly the ticker's last previewed target once")
        assertFalse(ui.seekHolding)
        assertNull(ui.previewTarget)
        // ticker stopped
        compose.runOnIdle { clock = 50_000L }
        compose.mainClock.advanceTimeBy(TV_SEEK_TICK_MS * 4)
        compose.waitForIdle()
        frames(1)
        assertEquals(listOf("seek:$at1s"), seeks(host))
    }

    @Test
    fun samePhysicalKeyThroughRawAndComposeIsDeduplicatedNotDoubleCounted() {
        val host = FakeHost()
        start(host)
        var firstCommit = 0L
        compose.runOnIdle {
            clock = 100L
            // one physical Right press: AWT raw handler runs before the Compose key layer delivers the same press
            ui.rawKey(TvKey.Right, down = true, repeat = false, at = 100)
            assertEquals(10_000L, ui.previewTarget)
            ui.key(TvPress(TvKey.Right, streak = 0))
            assertEquals(10_000L, ui.previewTarget, "the same physical press must not add a second 10 s step")
            assertEquals(10_000L, ui.previewDelta)
            // the same physical auto-repeat: raw repeat + Compose duplicate repeat at the same instant
            clock = 140L
            ui.rawKey(TvKey.Right, down = true, repeat = true, at = 140)
            val afterRawRepeat = ui.previewTarget
            ui.key(TvPress(TvKey.Right, streak = 1))
            assertEquals(afterRawRepeat, ui.previewTarget, "the same physical repeat must not be applied twice")
            // another Compose duplicate arriving just after the raw event is still the same token
            ui.rawKey(TvKey.Right, down = true, repeat = true, at = 180)
            val afterSecondRaw = ui.previewTarget
            ui.key(TvPress(TvKey.Right, streak = 2))
            assertEquals(afterSecondRaw, ui.previewTarget)
            // release through raw commits once
            clock = 1_100L
            ui.rawKey(TvKey.Right, down = false, repeat = false, at = 1_100)
            firstCommit = 10_000L + TvSeek.holdBoostMs(1_000)
        }
        frames(2)
        assertEquals(listOf("seek:$firstCommit"), seeks(host))

        // now OK on the focused Forward control: same physical press/repeat delivered through raw and Compose must not double-step or double-commit
        compose.runOnIdle { host.positionMs = firstCommit; ui.showBar(TvPlayerButton.Forward.id) }
        frames(2)
        var beforeOkRelease = 0L
        compose.runOnIdle {
            clock = 2_000L
            ui.rawKey(TvKey.Ok, down = true, repeat = false, at = 2_000)
            assertEquals(firstCommit + 10_000L, ui.previewTarget)
            ui.key(TvPress(TvKey.Ok))
            assertEquals(firstCommit + 10_000L, ui.previewTarget, "the duplicate Compose OK must not start a second hold or commit early")
            clock = 2_400L
            ui.rawKey(TvKey.Ok, down = true, repeat = true, at = 2_400)
            val afterRawRepeat = ui.previewTarget
            // even if the shared reader has a gap and delivers an OK press for the same repeat, the raw token suppresses it
            ui.key(TvPress(TvKey.Ok))
            assertEquals(afterRawRepeat, ui.previewTarget)
            beforeOkRelease = ui.previewTarget!!
            clock = 2_400L
            ui.rawKey(TvKey.Ok, down = false, repeat = false, at = 2_400)
        }
        frames(2)
        assertEquals(listOf("seek:$firstCommit", "seek:$beforeOkRelease"), seeks(host), "one commit for the held skip control")
        assertTrue(ui.controls)
        assertEquals("forward", ui.cursor.item)

        // a pending preview committed by raw OK also consumes the duplicate Compose OK
        compose.runOnIdle {
            ui.hideControls()
            host.mediaKey = "e2|srcA"
            ui.onMediaChanged()
            host.positionMs = 0L
            clock = 3_000L
            ui.rawKey(TvKey.Right, down = true, repeat = false, at = 3_000)
            clock = 3_100L
            ui.rawKey(TvKey.Right, down = false, repeat = false, at = 3_100)
        }
        frames(1)
        compose.runOnIdle {
            assertEquals(10_000L, ui.previewTarget)
            clock = 3_200L
            ui.rawKey(TvKey.Ok, down = true, repeat = false, at = 3_200) // commits the pending preview
            ui.key(TvPress(TvKey.Ok)) // duplicate of the same physical OK
            ui.rawKey(TvKey.Ok, down = false, repeat = false, at = 3_250)
        }
        frames(2)
        assertEquals(listOf("seek:$firstCommit", "seek:$beforeOkRelease", "seek:10000"), seeks(host))
        assertTrue(host.log.none { it == "toggle" }, "the duplicate Compose OK of the committing press must not fall through to Play/Pause")
    }

    @Test
    fun x11RepeatPairsAfterCapAndBackNeverStartANewSeekUntilReleaseOrStaleTimeout() {
        val host = FakeHost().apply {
            durationMs = 100_000_000L
            seekRange = TvSeekRange(0L, 100_000_000L)
        }
        start(host, deferRawRelease = true)
        val expectedCap = 10_000L + TvSeek.holdBoostMs(TvSeek.MAX_HOLD_MS)
        compose.runOnIdle {
            // hold Right with Windows-like repeats until the 60 s hard cap stops it
            clock = 0L
            ui.rawKey(TvKey.Right, down = true, repeat = false, at = 0)
            ui.tick(0)
            var t = 0L
            while (ui.seekHolding && t < 65_000L) {
                t += 40
                clock = t
                ui.rawKey(TvKey.Right, down = true, repeat = true, at = t)
                ui.tick(t)
            }
            assertEquals(60_000L, t, "the 60 s cap stops the hold")
            assertFalse(ui.seekHolding)
            assertNull(ui.previewTarget)
            assertEquals(listOf("seek:$expectedCap"), seeks(host), "cap commits the frozen target once")

            // physical Right is still down; X11 keeps sending release + press pairs after the cap
            repeat(6) {
                t += 40
                clock = t
                ui.rawKey(TvKey.Right, down = false, repeat = false, at = t)
                t += 20
                clock = t
                ui.rawKey(TvKey.Right, down = true, repeat = false, at = t)
                ui.tick(t)
            }
            assertNull(ui.previewTarget, "an X11 repeat pair after the cap must not start a new seek")
            assertEquals(1, seeks(host).size)

            // no genuine release ever arrives (missed key-up): after the stale timeout a new physical press is accepted as fresh
            val staleAt = t + TvSeek.HOLD_STALE_MS + 100
            clock = staleAt
            ui.tick(staleAt)
            ui.rawKey(TvKey.Right, down = true, repeat = true, at = staleAt) // observer may still flag repeat because it missed the up
            assertNotNull(ui.previewTarget, "a missed key-up must not suppress a fresh press forever")
            assertEquals(expectedCap + 10_000L, ui.previewTarget)
            // settle that fresh press with a release + tick (short tap keeps preview), then Back cancels it
            ui.rawKey(TvKey.Right, down = false, repeat = false, at = staleAt + 80)
            ui.tick(staleAt + 80 + TvPressReader.X11_REPEAT_MS + 1)
            clock = staleAt + 200
            ui.key(TvPress(TvKey.Back))
            assertNull(ui.previewTarget)
            ui.rawKey(TvKey.Back, down = true, repeat = false, at = clock) // no-op: raw observer ignores non-seek keys
            assertEquals(1, seeks(host).size)

            // Back cancels a held preview while physical Right is still down: following X11 pairs must be ignored until genuine release
            t = staleAt + 1_000
            clock = t
            ui.rawKey(TvKey.Right, down = true, repeat = false, at = t)
            ui.tick(t)
            assertNotNull(ui.previewTarget)
            t += 40
            clock = t
            ui.rawKey(TvKey.Right, down = false, repeat = false, at = t)
            t += 20
            clock = t
            ui.rawKey(TvKey.Right, down = true, repeat = false, at = t)
            ui.tick(t)
            assertNotNull(ui.previewTarget, "an X11 pair during the hold stays one hold")
            val targetBeforeBack = ui.previewTarget
            assertNotNull(targetBeforeBack)
            t += 20
            clock = t
            ui.key(TvPress(TvKey.Back))
            assertNull(ui.previewTarget, "Back cancels the preview")
            assertFalse(ui.seekHolding)
            repeat(4) {
                t += 40
                clock = t
                ui.rawKey(TvKey.Right, down = false, repeat = false, at = t)
                t += 20
                clock = t
                ui.rawKey(TvKey.Right, down = true, repeat = false, at = t)
                ui.tick(t)
            }
            assertNull(ui.previewTarget, "X11 repeat pairs after Back must not restart a cancelled seek")
            assertEquals(1, seeks(host).size, "nothing committed after Back")
            // genuine release (no press follows): after the repeat window physical state clears; the next fresh press works and starts at the committed target
            t += 40
            clock = t
            ui.rawKey(TvKey.Right, down = false, repeat = false, at = t)
            ui.tick(t + TvPressReader.X11_REPEAT_MS + 1)
            t += 200
            clock = t
            ui.rawKey(TvKey.Right, down = true, repeat = false, at = t)
            assertNotNull(ui.previewTarget, "after a genuine release a fresh press starts a new preview")
            assertEquals(expectedCap + 10_000L, ui.previewTarget)
            ui.tick(t)
            assertEquals(1, seeks(host).size)
        }
        frames(2)
    }

    @Test
    fun x11ReleaseBehindModalCancelsAndDoesNotCommitAfterModalCloses() {
        val host = FakeHost()
        start(host, deferRawRelease = true)
        compose.runOnIdle {
            clock = 0L
            ui.rawKey(TvKey.Right, down = true, repeat = false, at = 0)
            ui.tick(0)
            var t = 0L
            repeat(50) {
                t += 40
                clock = t
                ui.rawKey(TvKey.Right, down = true, repeat = true, at = t)
                ui.tick(t)
            }
            assertNotNull(ui.previewTarget)
            val dialog = Overlays.Dialog(title = "Modal", body = { _ -> })
            Overlays.dialogs.add(dialog)
            // X11 release + press pair while the modal is open: release cancels, press pair is suppressed (not a fresh press while modal is up)
            t += 40
            clock = t
            ui.rawKey(TvKey.Right, down = false, repeat = false, at = t)
            t += 20
            clock = t
            ui.rawKey(TvKey.Right, down = true, repeat = false, at = t)
            ui.tick(t)
            assertNull(ui.previewTarget)
            assertFalse(ui.seekHolding)
            // modal closes before the next tick/release: the old release must still not commit
            Overlays.dialogs.remove(dialog)
            clock = t + 200
            ui.tick(clock)
            ui.rawKey(TvKey.Right, down = false, repeat = false, at = clock)
            ui.tick(clock + TvPressReader.X11_REPEAT_MS + 1)
            assertEquals(0, seeks(host).size, "a release that happened behind a modal must never commit after it closes")
            // genuine fresh press now works
            clock += 100
            ui.rawKey(TvKey.Right, down = true, repeat = false, at = clock)
            assertNotNull(ui.previewTarget)
            assertTrue(seeks(host).isEmpty())
        }
        frames(2)
    }

    @Test
    fun modalPinFocusAndModifierChordsBlockInputAndEveryCommitPath() {
        val host = FakeHost()
        start(host)
        val source = java.awt.Canvas()
        fun awt(id: Int, code: Int, mods: Int = 0, whenMs: Long = clock) =
            java.awt.event.KeyEvent(source, id, whenMs, mods, code, java.awt.event.KeyEvent.CHAR_UNDEFINED)
        val observer = TvPlayerRawKeyObserver(ui)

        // modifier chords are not seek keys
        compose.runOnIdle {
            clock = 100L
            observer.observe(awt(java.awt.event.KeyEvent.KEY_PRESSED, java.awt.event.KeyEvent.VK_RIGHT, java.awt.event.InputEvent.CTRL_DOWN_MASK))
            observer.observe(awt(java.awt.event.KeyEvent.KEY_RELEASED, java.awt.event.KeyEvent.VK_RIGHT, java.awt.event.InputEvent.CTRL_DOWN_MASK))
            observer.observe(awt(java.awt.event.KeyEvent.KEY_PRESSED, java.awt.event.KeyEvent.VK_RIGHT, java.awt.event.InputEvent.ALT_DOWN_MASK))
            observer.observe(awt(java.awt.event.KeyEvent.KEY_RELEASED, java.awt.event.KeyEvent.VK_RIGHT, java.awt.event.InputEvent.ALT_DOWN_MASK))
            observer.observe(awt(java.awt.event.KeyEvent.KEY_PRESSED, java.awt.event.KeyEvent.VK_RIGHT, java.awt.event.InputEvent.META_DOWN_MASK))
            observer.observe(awt(java.awt.event.KeyEvent.KEY_RELEASED, java.awt.event.KeyEvent.VK_RIGHT, java.awt.event.InputEvent.META_DOWN_MASK))
            assertNull(ui.previewTarget)
            assertTrue(host.log.isEmpty())
        }
        // OK chord on a focused skip control must not start a hold either
        compose.runOnIdle { ui.showBar(TvPlayerButton.Forward.id) }
        frames(2)
        compose.runOnIdle {
            clock = 200L
            observer.observe(awt(java.awt.event.KeyEvent.KEY_PRESSED, java.awt.event.KeyEvent.VK_ENTER, java.awt.event.InputEvent.CTRL_DOWN_MASK))
            observer.observe(awt(java.awt.event.KeyEvent.KEY_RELEASED, java.awt.event.KeyEvent.VK_ENTER, java.awt.event.InputEvent.CTRL_DOWN_MASK))
            assertNull(ui.previewTarget)
            assertTrue(host.log.isEmpty())
        }

        // focus loss, PIN lock, TV overlay, app dialog and shortcut recorder all block raw input
        compose.runOnIdle {
            clock = 300L
            DesktopLifecycle.windowFocus(false)
            observer.observe(awt(java.awt.event.KeyEvent.KEY_PRESSED, java.awt.event.KeyEvent.VK_LEFT))
            observer.observe(awt(java.awt.event.KeyEvent.KEY_RELEASED, java.awt.event.KeyEvent.VK_LEFT))
            DesktopLifecycle.windowFocus(true)
            com.lagradost.desktop.ui.shell.PinLock.covered = true
            observer.observe(awt(java.awt.event.KeyEvent.KEY_PRESSED, java.awt.event.KeyEvent.VK_LEFT))
            observer.observe(awt(java.awt.event.KeyEvent.KEY_RELEASED, java.awt.event.KeyEvent.VK_LEFT))
            com.lagradost.desktop.ui.shell.PinLock.covered = false
            TvOverlays.menu("Overlay", null, emptyList())
            observer.observe(awt(java.awt.event.KeyEvent.KEY_PRESSED, java.awt.event.KeyEvent.VK_LEFT))
            observer.observe(awt(java.awt.event.KeyEvent.KEY_RELEASED, java.awt.event.KeyEvent.VK_LEFT))
            TvOverlays.reset()
            val dialog = Overlays.Dialog(title = "Dialog", body = { _ -> })
            Overlays.dialogs.add(dialog)
            observer.observe(awt(java.awt.event.KeyEvent.KEY_PRESSED, java.awt.event.KeyEvent.VK_LEFT))
            observer.observe(awt(java.awt.event.KeyEvent.KEY_RELEASED, java.awt.event.KeyEvent.VK_LEFT))
            Overlays.dialogs.remove(dialog)
            com.lagradost.desktop.ui.screens.player.KeyRecorder.listener = { true }
            observer.observe(awt(java.awt.event.KeyEvent.KEY_PRESSED, java.awt.event.KeyEvent.VK_RIGHT))
            observer.observe(awt(java.awt.event.KeyEvent.KEY_RELEASED, java.awt.event.KeyEvent.VK_RIGHT))
            com.lagradost.desktop.ui.screens.player.KeyRecorder.listener = null
            assertNull(ui.previewTarget)
            assertTrue(host.log.isEmpty(), "no guard may start a seek")
        }
        frames(2)

        // hold started plainly, then Ctrl is down on the release: it must cancel rather than commit (and not leave a stale physical press)
        compose.runOnIdle {
            ui.hideControls()
            clock = 400L
            observer.observe(awt(java.awt.event.KeyEvent.KEY_PRESSED, java.awt.event.KeyEvent.VK_RIGHT))
            var t = 400L
            repeat(20) {
                t += 40
                clock = t
                observer.observe(awt(java.awt.event.KeyEvent.KEY_PRESSED, java.awt.event.KeyEvent.VK_RIGHT, 0, t))
                // OS repeat events have no modifier; rawKey repeat=true is inferred by observer's pressed set
                ui.tick(t)
            }
            assertNotNull(ui.previewTarget)
            clock = t + 20
            observer.observe(awt(java.awt.event.KeyEvent.KEY_RELEASED, java.awt.event.KeyEvent.VK_RIGHT, java.awt.event.InputEvent.CTRL_DOWN_MASK, clock))
            assertNull(ui.previewTarget)
            assertTrue(host.log.isEmpty(), "a release with Ctrl must not commit")
            // a plain fresh press right after is accepted (no stale pressed streak)
            clock += 100
            observer.observe(awt(java.awt.event.KeyEvent.KEY_PRESSED, java.awt.event.KeyEvent.VK_RIGHT, 0, clock))
            assertNotNull(ui.previewTarget)
            observer.observe(awt(java.awt.event.KeyEvent.KEY_RELEASED, java.awt.event.KeyEvent.VK_RIGHT, 0, clock + 50))
        }
        frames(2)
        assertTrue(host.log.isEmpty())

        // Windows-style release while a modal/dialog/PIN/focus guard is up cancels instead of committing
        compose.runOnIdle {
            ui.hideControls()
            host.mediaKey = "guard"
            ui.onMediaChanged()
            host.positionMs = 0L
            var t = 10_000L
            clock = t
            ui.rawKey(TvKey.Right, down = true, repeat = false, at = t)
            ui.tick(t)
            repeat(20) {
                t += 40
                clock = t
                ui.rawKey(TvKey.Right, down = true, repeat = true, at = t)
                ui.tick(t)
            }
            assertNotNull(ui.previewTarget)
            com.lagradost.desktop.ui.shell.PinLock.covered = true
            ui.rawKey(TvKey.Right, down = false, repeat = false, at = t + 20)
            assertNull(ui.previewTarget)
            assertTrue(seeks(host).isEmpty())
            com.lagradost.desktop.ui.shell.PinLock.covered = false

            t = 20_000L
            clock = t
            ui.rawKey(TvKey.Right, down = true, repeat = false, at = t)
            ui.tick(t)
            repeat(20) {
                t += 40
                clock = t
                ui.rawKey(TvKey.Right, down = true, repeat = true, at = t)
                ui.tick(t)
            }
            val dialog = Overlays.Dialog(title = "Dialog", body = { _ -> })
            Overlays.dialogs.add(dialog)
            ui.rawKey(TvKey.Right, down = false, repeat = false, at = t + 20)
            assertNull(ui.previewTarget)
            assertTrue(seeks(host).isEmpty())
            Overlays.dialogs.remove(dialog)

            clock = 30_000L
            ui.showBar(TvPlayerButton.Forward.id)
            clock = 30_100L
            ui.rawKey(TvKey.Ok, down = true, repeat = false, at = clock)
            ui.tick(clock)
            repeat(20) {
                clock += 40
                ui.rawKey(TvKey.Ok, down = true, repeat = true, at = clock)
                ui.tick(clock)
            }
            assertNotNull(ui.previewTarget)
            DesktopLifecycle.windowFocus(false)
            ui.rawKey(TvKey.Ok, down = false, repeat = false, at = clock + 20)
            assertNull(ui.previewTarget)
            assertTrue(seeks(host).isEmpty(), "releases behind PIN/dialog/lost focus must never commit")
            DesktopLifecycle.windowFocus(true)
        }
        frames(2)
    }

    @Test
    fun staleUnchangedHostPositionAfterPausedRewindDoesNotBecomeThirteenSeconds() {
        val host = FakeHost().apply { positionMs = 3_000L }
        start(host)
        // rewind 3 s -> 0; the paused/buffering host callback stays at 3 s
        tap(TvKey.Left, 100, 170)
        frames(2)
        assertEquals(0L, ui.previewTarget)
        assertEquals(-3_000L, ui.previewDelta)
        tapOk(200)
        frames(2)
        assertEquals(listOf("seek:0"), seeks(host))
        assertEquals(3_000L, host.positionMs)
        // three seconds later the host position is still unchanged: elapsed time alone is not evidence of a new position
        tap(TvKey.Right, 3_200, 3_270)
        frames(2)
        assertEquals(10_000L, ui.previewTarget, "from the authoritative 0 the next Right is +10 s, not 3 s stale host + 10 s = 13 s")
        assertEquals(10_000L, ui.previewDelta)
        tapOk(3_400)
        frames(2)
        assertEquals(listOf("seek:0", "seek:10000"), seeks(host))
    }

    @Test
    fun staleUnchangedHostPositionAfterForwardSeekKeepsAuthorityUntilEvidenceChanges() {
        val host = FakeHost().apply { positionMs = 0L }
        start(host)
        // forward 0 -> 10 s; host callback stays at 0 while paused/buffering
        tap(TvKey.Right, 100, 170)
        frames(2)
        assertEquals(10_000L, ui.previewTarget)
        tapOk(200)
        frames(2)
        assertEquals(listOf("seek:10000"), seeks(host))
        assertEquals(0L, host.positionMs)
        // five seconds later still unchanged: next Right must start from authoritative 10 s -> 20 s, not stale 0 -> 10 s
        tap(TvKey.Right, 5_400, 5_470)
        frames(2)
        assertEquals(20_000L, ui.previewTarget)
        assertEquals(10_000L, ui.previewDelta)
        tapOk(5_600)
        frames(2)
        assertEquals(listOf("seek:10000", "seek:20000"), seeks(host))
    }

    @Test
    fun hostPositionChangeIsEvidenceToAdoptTheNewPosition() {
        val host = FakeHost().apply { positionMs = 3_000L }
        start(host)
        tap(TvKey.Left, 100, 170) // 3 s -> 0
        tapOk(200)
        frames(2)
        assertEquals(listOf("seek:0"), seeks(host))
        compose.runOnIdle { host.positionMs = 1_200L } // host callback moved (new playback position after the seek)
        tap(TvKey.Right, 1_000, 1_070)
        frames(2)
        assertEquals(11_200L, ui.previewTarget, "changed host position is adopted as evidence: 1.2 s + 10 s")
        assertEquals(10_000L, ui.previewDelta, "actual movement of this press from the adopted 1.2 s base is +10 s")
        tapOk(1_200)
        frames(2)
        assertEquals(listOf("seek:0", "seek:11200"), seeks(host))
    }

}

/** The raw AWT observer only maps the three keys that can start/hold a seek; D-pad/menu/other keys stay with the normal TV key path */
class TvPlayerRawKeyMappingTest {
    @Test
    fun rawObserverMapsOnlyLeftRightAndOk() {
        assertEquals(TvKey.Left, TvPlayerRawKeyObserver.awtSeekKey(java.awt.event.KeyEvent.VK_LEFT))
        assertEquals(TvKey.Right, TvPlayerRawKeyObserver.awtSeekKey(java.awt.event.KeyEvent.VK_RIGHT))
        assertEquals(TvKey.Ok, TvPlayerRawKeyObserver.awtSeekKey(java.awt.event.KeyEvent.VK_ENTER))
        assertNull(TvPlayerRawKeyObserver.awtSeekKey(java.awt.event.KeyEvent.VK_UP))
        assertNull(TvPlayerRawKeyObserver.awtSeekKey(java.awt.event.KeyEvent.VK_DOWN))
        assertNull(TvPlayerRawKeyObserver.awtSeekKey(java.awt.event.KeyEvent.VK_ESCAPE))
        assertNull(TvPlayerRawKeyObserver.awtSeekKey(java.awt.event.KeyEvent.VK_SPACE))
    }
}
