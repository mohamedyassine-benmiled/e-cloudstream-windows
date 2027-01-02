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
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.NativeKeys
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.screens.player.Hud
import com.lagradost.desktop.ui.screens.player.TvPlayerHost
import com.lagradost.desktop.ui.screens.player.TvPlayerMenuData
import com.lagradost.desktop.ui.screens.player.TvPlayerMenuOption
import com.lagradost.desktop.ui.screens.player.TvPlayerOverlayUi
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * TV mode's player controls with the real overlay and the real key layer over a fake session: menus open on the line of what is playing,
 * highlight it and pick from there; the bar hides after five idle seconds while playing (not while paused); volume/mute/pause show a HUD
 * that clears after a second and buffering shows a pill; a pending seek is carried out by OK or dropped when the episode/source changes; a
 * skippable segment brings Skip under the cursor and auto-skip follows the desktop setting.
 */
class TvPlayerUiTest {
    @get:Rule
    val compose = createComposeRule()

    private class FakeHost : TvPlayerHost {
        override var title by mutableStateOf("The Show")
        override var episodeLabel by mutableStateOf<String?>("S1 · E1")
        override var subtitle by mutableStateOf<String?>("S1 · E1 · Source A · 1920×1080")
        override var loadingText by mutableStateOf<String?>(null)
        override var failure by mutableStateOf<String?>(null)
        override var live by mutableStateOf(false)
        override var hasNext by mutableStateOf(true)
        override var hasPrev by mutableStateOf(false)
        override var activeStamp by mutableStateOf<Any?>(null)
        override var stampLabel by mutableStateOf("Skip intro")
        override var positionMs by mutableStateOf(60_000L)
        override var durationMs by mutableStateOf(2_400_000L)
        override var showsPause by mutableStateOf(true)
        override var playing by mutableStateOf(true)
        override var buffering by mutableStateOf(false)
        override var hud by mutableStateOf<Hud?>(null)
        override var hasChannels by mutableStateOf(false)
        override var mediaKey by mutableStateOf<Any?>("e1|srcA")
        val log = ArrayList<String>()

        var sources = TvPlayerMenuData(
            "Quality and source",
            listOf(
                TvPlayerMenuOption("src0", "1080p", pick = { log += "source:0" }),
                TvPlayerMenuOption("src1", "720p", hint = "Playing", checked = true, pick = { log += "source:1" }),
                TvPlayerMenuOption("src2", "480p", pick = { log += "source:2" }),
                TvPlayerMenuOption("src3", "Broken", enabled = false, pick = { log += "source:3" }),
            ),
            currentIndex = 1,
        )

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
        override fun stepVolume(dir: Int) { log += "volume:$dir"; hud = Hud(Icons.Volume, "${80 + dir * 5}%", 0.4f) }
        override fun toggleMute() { log += "mute"; hud = Hud(Icons.Mute, "Muted") }
        override fun restartPlayback() { log += "retry" }
        var subtitles: TvPlayerMenuData = TvPlayerMenuData("Subtitles", listOf(TvPlayerMenuOption("off", "Off", checked = true) { log += "sub:off" }), 0)
        override var subtitleStatus: com.lagradost.desktop.ui.screens.player.SubtitleStatus? by mutableStateOf(null)
        override fun subtitlesMenu(): TvPlayerMenuData = subtitles
        override fun audioMenu(): TvPlayerMenuData = TvPlayerMenuData("Audio", listOf(TvPlayerMenuOption("none", "No audio tracks yet", enabled = false)), 0)
        override fun sourcesMenu(): TvPlayerMenuData = sources
        override fun episodesMenu(): TvPlayerMenuData = TvPlayerMenuData("Episodes", emptyList(), 0)
    }

    private var clock = 10_000L
    private lateinit var catcher: FocusRequester
    private lateinit var ui: TvPlayerUi
    private var autoSkipSaved = false
    private var autoSkipDelaySaved = false

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-player-ui-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        clock = 10_000L
        TvInput.resetForTest { clock }
        TvOverlays.reset()
        TvNav.reset()
        InputMode.keyboard = false
        TvMode.setForTest(true)
        autoSkipSaved = Appearance.autoSkipStamps
        autoSkipDelaySaved = Appearance.autoSkipDelay5s
        Appearance.autoSkipStamps = false
        Appearance.autoSkipDelay5s = false
    }

    @After
    fun tearDown() {
        Appearance.autoSkipStamps = autoSkipSaved
        Appearance.autoSkipDelay5s = autoSkipDelaySaved
        TvMode.setForTest(false)
        TvInput.resetForTest()
        TvOverlays.reset()
        TvNav.reset()
        NativeKeys.focusManager = null
        InputMode.keyboard = false
    }

    private fun start(host: FakeHost) {
        compose.setContent {
            FluentTheme {
                val fm = LocalFocusManager.current
                SideEffect { NativeKeys.focusManager = fm }
                val catch = remember { FocusRequester() }
                catcher = catch
                val scope = rememberCoroutineScope()
                val state = remember { TvPlayerUi(host, scope).also { ui = it } }
                Box(
                    Modifier.fillMaxSize().background(Color.Black)
                        .onPreviewKeyEvent { NativeKeys.onPreviewKey(it) }.onKeyEvent { NativeKeys.onKey(it) },
                ) {
                    TvPlayerOverlayUi(state, host)
                    Box(Modifier.size(1.dp).focusRequester(catch).focusable().testTag("tv-player-catcher"))
                }
            }
        }
        compose.mainClock.autoAdvance = false
        compose.waitForIdle()
        frames(3)
        compose.runOnIdle { runCatching { catcher.requestFocus() } }
        frames(2)
    }

    /** With autoAdvance off the test moves the clock itself: frames apply composition, [advance] also runs the delays in between */
    private fun frames(n: Int = 2) {
        repeat(n) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
    }

    private fun advance(ms: Long) {
        compose.mainClock.advanceTimeBy(ms)
        compose.waitForIdle()
    }

    private fun press(key: Key, times: Int = 1) {
        repeat(times) {
            compose.waitForIdle()
            clock += 400
            compose.onNodeWithTag("tv-player-catcher").performKeyInput { pressKey(key) }
            frames(2)
        }
    }

    @Test
    fun channelKeysCanSkipStillTuningOrFailedChannels() {
        val host = FakeHost().apply {
            hasChannels = true
            live = true
            loadingText = "Tuning"
        }
        start(host)
        press(Key.PageUp)
        press(Key.PageDown)
        compose.runOnIdle {
            host.loadingText = null
            host.failure = "Channel unavailable"
        }
        press(Key.PageUp)
        assertEquals(listOf("next", "prev", "next"), host.log)
    }

    @Test
    fun playerMenusStartOnTheCurrentlyPlayingLineHighlightItAndPickFromThere() {
        val host = FakeHost()
        start(host)
        // the controls are hidden while playing: OK brings up the bar on the first button (Play / Pause)
        assertFalse(ui.controls)
        compose.onNodeWithTag("tv-player-button-playpause").assertDoesNotExist()
        press(Key.Enter)
        assertTrue(ui.controls)
        assertEquals("bar", ui.cursor.row)
        assertEquals("playpause", ui.cursor.item)

        // along the bar to Quality (playpause, rewind, forward, subtitles, audio, sources, episodes, next)
        press(Key.DirectionRight, 5)
        assertEquals("sources", ui.cursor.item)
        press(Key.Enter)

        // the menu opens on the source that is playing (720p, the second line), highlighted and chosen, not on the first line
        assertEquals("Quality and source", ui.menu?.title)
        assertEquals("pm:1", ui.cursor.row, "the menu must start on the line of the source that is playing")
        assertEquals("src1", ui.cursor.item, "the cursor remembers the option's own id, not its number")
        compose.onNodeWithTag("tv-player-menu-item-1").assertIsSelected()
        compose.onNodeWithTag("tv-player-menu-item-0").assertIsNotSelected()
        compose.onNodeWithTag("tv-player-menu-item-2").assertIsNotSelected()

        // Down: the highlight follows to 480p; Up twice reaches 1080p and OK picks it
        press(Key.DirectionDown)
        assertEquals("src2", ui.cursor.item)
        compose.onNodeWithTag("tv-player-menu-item-2").assertIsSelected()
        compose.onNodeWithTag("tv-player-menu-item-1").assertIsNotSelected()
        press(Key.DirectionUp, 2)
        assertEquals("src0", ui.cursor.item)
        compose.onNodeWithTag("tv-player-menu-item-0").assertIsSelected()
        press(Key.Enter)
        assertEquals(listOf("source:0"), host.log, "OK must pick the option under the highlight")
        assertNull(ui.menu)
        assertEquals("bar", ui.cursor.row)
        assertEquals("sources", ui.cursor.item, "after a pick that is not an episode the bar keeps the focus on the same button")

        // the menu opens again on the playing line; Back closes it and leaves the bar on the same button
        press(Key.Enter)
        assertEquals("pm:1", ui.cursor.row)
        press(Key.Escape)
        assertNull(ui.menu)
        assertEquals("bar", ui.cursor.row)
        assertEquals("sources", ui.cursor.item)
    }


    @Test
    fun theControlsHideAfterFiveIdleSecondsWhilePlayingAndStayWhilePaused() {
        val host = FakeHost()
        start(host)
        press(Key.Enter)
        assertTrue(ui.controls)
        // four idle seconds: still there
        advance(4_000)
        frames(1)
        assertTrue(ui.controls, "the controls must stay for a few seconds")
        compose.onNodeWithTag("tv-player-button-playpause").assertExists()
        // a volume key counts as activity: the five seconds start again (the HUD it shows is not a control)
        press(Key.VolumeUp)
        advance(4_000)
        frames(1)
        assertTrue(ui.controls, "a key pressed in between must restart the idle time")
        // 5.5 s after that key: hidden
        advance(1_500)
        frames(2)
        assertFalse(ui.controls, "the controls must hide after about five idle seconds while playing")
        compose.onNodeWithTag("tv-player-button-playpause").assertDoesNotExist()

        // paused: the controls stay up however long nothing is pressed
        press(Key.Enter)
        assertTrue(ui.controls)
        press(Key.Enter) // Play / Pause on the bar: pauses
        assertFalse(host.playing)
        assertFalse(host.showsPause)
        advance(20_000)
        frames(2)
        assertTrue(ui.controls, "paused controls must not hide by themselves")
        compose.onNodeWithTag("tv-player-button-playpause").assertExists()
    }

    @Test
    fun volumeMuteAndPauseShowAHudThatClearsAndBufferingShowsAPill() {
        val host = FakeHost()
        start(host)
        // volume: the session's HUD is drawn and clears after a second
        press(Key.VolumeUp)
        assertEquals("volume:1", host.log.last())
        compose.onNodeWithTag("tv-player-hud").assertExists()
        compose.onNodeWithText("85%").assertExists()
        advance(600)
        frames(1)
        compose.onNodeWithTag("tv-player-hud").assertExists()
        advance(600)
        frames(2)
        assertNull(host.hud, "the HUD must clear itself after about a second")
        compose.onNodeWithTag("tv-player-hud").assertDoesNotExist()

        // mute
        press(Key.VolumeMute)
        compose.onNodeWithText("Muted").assertExists()
        advance(1_200)
        frames(2)
        compose.onNodeWithTag("tv-player-hud").assertDoesNotExist()

        // pause shows "Paused" (the media key works with the controls hidden) and clears as well
        press(Key.MediaPlayPause)
        assertFalse(host.playing)
        compose.onNodeWithText("Paused").assertExists()
        advance(1_200)
        frames(2)
        compose.onNodeWithTag("tv-player-hud").assertDoesNotExist()
        compose.onNodeWithText("Paused").assertDoesNotExist()

        // buffering: a pill while the picture waits for data, gone when it plays again
        compose.runOnIdle { host.buffering = true }
        frames(2)
        compose.onNodeWithTag("tv-player-buffering").assertExists()
        compose.onNodeWithText("Buffering…").assertExists()
        compose.runOnIdle { host.buffering = false }
        frames(2)
        compose.onNodeWithTag("tv-player-buffering").assertDoesNotExist()
    }

    @Test
    fun aPendingSeekIsCarriedOutByOkAndDroppedWhenTheEpisodeOrSourceChanges() {
        val host = FakeHost()
        start(host)
        // controls hidden: Right starts a seek preview (+10 s from 60 s) that is not carried out yet
        press(Key.DirectionRight)
        assertEquals(70_000L, ui.previewTarget)
        assertEquals(10_000L, ui.previewDelta)
        compose.onNodeWithTag("tv-player-seek-target").assertExists()
        assertTrue(host.log.isEmpty(), "a seek preview must not seek yet")

        // another episode starts (next episode, a fallback source): the preview belonged to the old one and is dropped
        compose.runOnIdle { host.mediaKey = "e2|srcA"; host.episodeLabel = "S1 · E2" }
        frames(3)
        assertNull(ui.previewTarget, "a seek preview must be dropped when another episode or source plays")
        compose.onNodeWithTag("tv-player-seek-target").assertDoesNotExist()
        advance(2_000)
        frames(2)
        assertTrue(host.log.none { it.startsWith("seek:") }, "the old preview must never seek the new episode, was ${host.log}")

        // Right again, then OK carries the preview out at once
        press(Key.DirectionRight)
        assertEquals(70_000L, ui.previewTarget)
        press(Key.Enter)
        assertNull(ui.previewTarget)
        assertEquals(listOf("seek:70000"), host.log.filter { it.startsWith("seek:") }, "OK must carry out the preview")
        advance(2_000)
        frames(2)
        assertEquals(1, host.log.count { it.startsWith("seek:") }, "a carried out preview must not seek a second time when its timer would have run out")

        // a preview nobody confirms is carried out by itself after the rest time; the committed target anchors it even if the host position lags
        press(Key.DirectionRight)
        assertEquals(80_000L, ui.previewTarget, "the next preview starts from the authoritative pending target, not a stale host position")
        advance(1_300)
        frames(2)
        assertEquals(2, host.log.count { it.startsWith("seek:") }, "a preview is carried out when the key rests long enough")
        assertEquals("seek:80000", host.log.filter { it.startsWith("seek:") }.last())
    }

    @Test
    fun aSkipSegmentPutsSkipUnderTheCursorAndAutoSkipFollowsTheSetting() {
        val host = FakeHost()
        start(host)
        assertFalse(ui.controls)
        // a skippable intro starts while the controls are hidden: the bar comes up with Skip under the cursor, one OK skips it
        compose.runOnIdle { host.activeStamp = "intro-1"; host.stampLabel = "Skip intro" }
        frames(3)
        assertTrue(ui.controls, "a skippable segment must bring up the Skip prompt")
        assertEquals("bar", ui.cursor.row)
        assertEquals("skip", ui.cursor.item)
        compose.onNodeWithText("Skip intro").assertExists()
        press(Key.Enter)
        assertEquals(listOf("skip"), host.log)
        assertNull(host.activeStamp)
        assertEquals("playpause", ui.cursor.item, "after Skip the cursor goes to Play/Pause, not to the button that took Skip's place (Back 10 s)")
        assertTrue(ui.buttons.none { it == com.lagradost.desktop.tv.TvPlayerButton.Skip }, "the Skip button is gone from the bar after skipping")
        advance(6_000)
        frames(2)

        // auto-skip at once (desktop setting: Auto): no key is needed and no bar pops up
        compose.runOnIdle { Appearance.autoSkipStamps = true; Appearance.autoSkipDelay5s = false; host.log.clear(); host.activeStamp = "intro-2" }
        frames(4)
        assertEquals(listOf("skip"), host.log, "with auto-skip on the segment is skipped at once")
        assertFalse(ui.controls, "nothing has to be shown when the segment skips itself")
        assertNull(host.activeStamp)

        // auto-skip after the countdown (desktop setting: Auto 5s): Skip is focused with the seconds counting down, then it skips
        compose.runOnIdle { Appearance.autoSkipStamps = true; Appearance.autoSkipDelay5s = true; host.log.clear(); host.activeStamp = "intro-3" }
        frames(3)
        assertTrue(ui.controls)
        assertEquals("skip", ui.cursor.item)
        compose.onNodeWithText("Skip intro · 5s").assertExists()
        advance(1_100)
        frames(1)
        compose.onNodeWithText("Skip intro · 4s").assertExists()
        advance(3_000)
        frames(1)
        assertTrue("skip" !in host.log, "the countdown must not skip before its five playing seconds are over")
        compose.onNodeWithText("Skip intro · 1s").assertExists()
        advance(1_050)
        frames(2)
        assertEquals(listOf("skip"), host.log, "when the countdown ends the segment is skipped")
        assertNull(host.activeStamp)
    }

    @Test
    fun subtitleMenuStaysOpenWhileTheChosenSubtitleLoadsShowsTheTickOrAClearError() {
        val host = FakeHost()
        fun menu(note: String?, hint: String?, checked: Boolean) = TvPlayerMenuData(
            "Subtitles",
            listOf(
                TvPlayerMenuOption("off", "Off", checked = !checked) { host.log += "sub:off" },
                TvPlayerMenuOption("sub0", "English 1", hint, checked = checked) { host.log += "sub:1" },
            ),
            1, note,
        )
        host.subtitles = menu(note = null, hint = "en", checked = false)
        start(host)
        ui.showBar()
        ui.openMenu(com.lagradost.desktop.tv.TvPlayerButton.Subtitles)
        frames(2)
        // move to English 1 and choose it: the list stays open (its pick runs, the cursor stays on the line)
        ui.cursor.focus("pm:1", "sub0")
        ui.pickMenu(1)
        frames(2)
        assertEquals("sub:1", host.log.last(), "OK on a subtitle chooses it")
        assertTrue(ui.menu != null, "the subtitle list stays open to show how the choice is going")
        assertEquals("sub0", ui.cursor.item, "the cursor stays on the chosen line")

        // the player reports the subtitle loading: the line says Loading… and the note under the title says what is loading
        compose.runOnIdle {
            host.subtitles = menu(note = "Loading subtitles · English 1", hint = "Loading…", checked = false)
            host.subtitleStatus = com.lagradost.desktop.ui.screens.player.SubtitleStatus(com.lagradost.desktop.player.SubtitleLoadState.Loading, "Loading subtitles · English 1")
        }
        frames(3)
        assertEquals("Loading…", ui.menu?.options?.get(1)?.hint, "the chosen line shows Loading…")
        assertEquals("Loading subtitles · English 1", ui.menu?.note)
        compose.onNodeWithTag("tv-player-menu-note").assertExists()

        // loaded: the tick is on the chosen line and there is no loading note any more
        compose.runOnIdle {
            host.subtitles = menu(note = null, hint = "en", checked = true)
            host.subtitleStatus = com.lagradost.desktop.ui.screens.player.SubtitleStatus(com.lagradost.desktop.player.SubtitleLoadState.Loaded, "Subtitles on · English 1")
        }
        frames(3)
        assertTrue(ui.menu?.options?.get(1)?.checked == true, "the chosen line has the tick when the subtitle is on")
        assertNull(ui.menu?.note, "no loading note once the subtitle is on")

        // failed: the line and the note say clearly that it could not be loaded
        compose.runOnIdle {
            host.subtitles = menu(note = "Couldn't load subtitles · English 1", hint = "Couldn't load this subtitle", checked = true)
            host.subtitleStatus = com.lagradost.desktop.ui.screens.player.SubtitleStatus(com.lagradost.desktop.player.SubtitleLoadState.Failed, "Couldn't load subtitles · English 1")
        }
        frames(3)
        assertEquals("Couldn't load this subtitle", ui.menu?.options?.get(1)?.hint)
        assertTrue(ui.menu?.note?.contains("Couldn't load") == true, "a clear error is shown in the subtitle list")
        compose.onNodeWithTag("tv-player-menu-note").assertExists()
    }
}
