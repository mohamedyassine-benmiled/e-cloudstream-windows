package com.lagradost.desktop.tv

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TvPlayerModelTest {
    @Test
    fun okAndDownShowTheControlsAndOkLeaves() {
        assertEquals(TvPlayerCmd.ShowControls, TvPlayerKeys.hidden(TvKey.Ok, live = false, hasChannels = false))
        assertEquals(TvPlayerCmd.ShowControls, TvPlayerKeys.hidden(TvKey.Down, live = false, hasChannels = false))
        assertEquals(TvPlayerCmd.ShowControls, TvPlayerKeys.hidden(TvKey.Up, live = false, hasChannels = false))
        assertEquals(TvPlayerCmd.Leave, TvPlayerKeys.hidden(TvKey.Back, live = false, hasChannels = false))
    }

    @Test
    fun leftAndRightPreviewASeek() {
        assertEquals(TvPlayerCmd.SeekPreviewBack, TvPlayerKeys.hidden(TvKey.Left, live = false, hasChannels = false))
        assertEquals(TvPlayerCmd.SeekPreviewForward, TvPlayerKeys.hidden(TvKey.Right, live = false, hasChannels = false))
        assertEquals(TvPlayerCmd.SeekBack10, TvPlayerKeys.hidden(TvKey.Rewind, live = false, hasChannels = false))
        assertEquals(TvPlayerCmd.SeekForward30, TvPlayerKeys.hidden(TvKey.FastForward, live = false, hasChannels = false))
    }

    @Test
    fun aLiveChannelWithAListChangesChannelWithUpAndDown() {
        assertEquals(TvPlayerCmd.ChannelUp, TvPlayerKeys.hidden(TvKey.Up, live = true, hasChannels = true))
        assertEquals(TvPlayerCmd.ChannelDown, TvPlayerKeys.hidden(TvKey.Down, live = true, hasChannels = true))
        assertEquals(TvPlayerCmd.ChannelUp, TvPlayerKeys.hidden(TvKey.ChannelUp, live = true, hasChannels = true))
        assertEquals(TvPlayerCmd.ChannelDown, TvPlayerKeys.hidden(TvKey.ChannelDown, live = true, hasChannels = true))
        // a single live stream has nothing to change to: Down still reaches the controls, the channel keys do nothing
        assertEquals(TvPlayerCmd.ShowControls, TvPlayerKeys.hidden(TvKey.Down, live = true, hasChannels = false))
        assertEquals(TvPlayerCmd.None, TvPlayerKeys.hidden(TvKey.ChannelUp, live = true, hasChannels = false))
        assertEquals(TvPlayerCmd.None, TvPlayerKeys.hidden(TvKey.ChannelDown, live = false, hasChannels = false))
    }

    @Test
    fun mediaKeysAlwaysWork() {
        assertEquals(TvPlayerCmd.TogglePlay, TvPlayerKeys.media(TvKey.PlayPause, true, true, false, false))
        assertEquals(TvPlayerCmd.NextEpisode, TvPlayerKeys.media(TvKey.Next, true, true, false, false))
        assertEquals(TvPlayerCmd.PrevEpisode, TvPlayerKeys.media(TvKey.Previous, true, true, false, false))
        assertEquals(TvPlayerCmd.None, TvPlayerKeys.media(TvKey.Next, false, false, false, false))
        assertEquals(TvPlayerCmd.ChannelUp, TvPlayerKeys.media(TvKey.Next, true, true, true, true))
        assertEquals(TvPlayerCmd.ChannelDown, TvPlayerKeys.media(TvKey.Previous, true, true, true, true))
        assertEquals(TvPlayerCmd.Leave, TvPlayerKeys.media(TvKey.Stop, true, true, false, false))
        assertEquals(TvPlayerCmd.VolumeUp, TvPlayerKeys.media(TvKey.VolumeUp, false, false, false, false))
        assertNull(TvPlayerKeys.media(TvKey.Ok, true, true, false, false))
        assertNull(TvPlayerKeys.media(TvKey.Down, true, true, false, false))
    }

    @Test
    fun theBarOffersWhatTheVideoHas() {
        assertEquals(
            listOf(TvPlayerButton.PlayPause, TvPlayerButton.Rewind, TvPlayerButton.Forward, TvPlayerButton.Subtitles, TvPlayerButton.Audio, TvPlayerButton.Sources, TvPlayerButton.Episodes),
            TvPlayerBar.buttons(hasNext = false, hasSkip = false, live = false),
        )
        assertEquals(
            listOf(TvPlayerButton.PlayPause, TvPlayerButton.Skip, TvPlayerButton.Subtitles, TvPlayerButton.Audio, TvPlayerButton.Sources, TvPlayerButton.Episodes, TvPlayerButton.Next),
            TvPlayerBar.buttons(hasNext = true, hasSkip = true, live = true),
        )
        assertTrue(TvPlayerBar.buttons(hasNext = true, hasSkip = false, live = false).last() == TvPlayerButton.Next)
    }

    @Test
    fun theStepGrowsWhileTheKeyIsHeld() {
        var t = 10_000L
        val seek = TvSeek { t }
        assertEquals(5_000L, seek.press(1, t)); t += 300
        assertEquals(10_000L, seek.press(1, t)); t += 250
        assertEquals(15_000L, seek.press(1, t)); t += 250
        assertEquals(75_000L, seek.target(startMs = 60_000, durationMs = 600_000)); t += 250
        assertEquals(10_000L, seek.press(1, t) - 15_000L)
        assertEquals(-5_000L, seek.press(-1, t), "the other side starts a new preview")
        assertEquals(55_000L, seek.target(startMs = 60_000, durationMs = 600_000))
        t += TvSeek.RESET_MS + 1
        assertEquals(-5_000L, seek.press(-1, t), "after a rest the step is short again")
    }

    @Test
    fun thePreviewStaysInsideTheVideo() {
        val seek = TvSeek { 0L }
        seek.press(-1, 100)
        assertEquals(0L, seek.target(startMs = 2_000, durationMs = 600_000))
        assertTrue(seek.previewing)
        seek.reset()
        assertFalse(seek.previewing)
        seek.press(1, 100)
        assertEquals(600_000L, seek.target(startMs = 598_000, durationMs = 600_000))
        assertEquals(903_000L, seek.target(startMs = 898_000, durationMs = 0), "a live video has no length to clamp to")
    }

    @Test
    fun stepsGrowByStreak() {
        assertEquals(5_000L, TvSeek.stepFor(1))
        assertEquals(5_000L, TvSeek.stepFor(3))
        assertEquals(10_000L, TvSeek.stepFor(4))
        assertEquals(20_000L, TvSeek.stepFor(8))
        assertEquals(30_000L, TvSeek.stepFor(13))
        assertEquals(60_000L, TvSeek.stepFor(21))
    }
}
