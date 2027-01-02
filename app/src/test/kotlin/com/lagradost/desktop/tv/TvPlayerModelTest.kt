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

    private val featureRange = TvSeekRange(0L, 6_300_000L) // 1:45:00

    @Test
    fun shortPressesKeepTheTenSecondStepAndReportActualClampedDelta() {
        val seek = TvSeek()
        // rapid taps in the same direction: 10 s each, never the old 5/10/15/25 growing streak
        assertEquals(70_000L, seek.press(1, anchorMs = 60_000, range = featureRange, at = 100))
        assertEquals(10_000L, seek.deltaMs)
        assertEquals(TvSeekRelease.Tap, seek.release(150))
        assertEquals(10_000L, seek.deltaMs, "a short tap keeps the preview pending for rapid taps/rest")
        assertEquals(80_000L, seek.press(1, anchorMs = 60_000, range = featureRange, at = 300))
        assertEquals(20_000L, seek.deltaMs)
        assertEquals(90_000L, seek.press(1, anchorMs = 60_000, range = featureRange, at = 500))
        assertEquals(90_000L, seek.targetMs)
        assertEquals(30_000L, seek.deltaMs, "delta is the actual movement from the preview base, not a growing step sum")
        // the other side steps from the single pending target (30 s -> 20 s), anchor stays 60 s
        assertEquals(80_000L, seek.press(-1, anchorMs = 60_000, range = featureRange, at = 700))
        assertEquals(20_000L, seek.deltaMs)
        // clamped at the start: Left at 0 moves nothing and reports 0, not -10 s / -20 s
        seek.reset()
        assertEquals(0L, seek.press(-1, anchorMs = 0, range = featureRange, at = 1_000))
        assertEquals(0L, seek.deltaMs)
        assertEquals(0L, seek.press(-1, anchorMs = 0, range = featureRange, at = 1_200))
        assertEquals(0L, seek.deltaMs)
        // clamped at the end: only the time actually left is reported
        seek.reset()
        assertEquals(6_300_000L, seek.press(1, anchorMs = 6_290_000, range = featureRange, at = 2_000))
        assertEquals(10_000L, seek.deltaMs)
        assertEquals(6_300_000L, seek.press(1, anchorMs = 6_290_000, range = featureRange, at = 2_200))
        assertEquals(10_000L, seek.deltaMs, "pressing past the end must not report a made-up +20 s")
    }

    @Test
    fun holdAcceleratesWithElapsedTimeAndReleaseFreezesTheExactTarget() {
        var t = 0L
        val seek = TvSeek { t }
        assertEquals(10_000L, seek.press(1, anchorMs = 0, range = featureRange, at = 0))
        // before the hold delay there is no boost: a short release stays exactly 10 s
        assertEquals(TvSeekTick.Updated, seek.tick(350))
        assertEquals(10_000L, seek.targetMs)
        // repeats refresh the hold and the boost starts after the delay
        seek.repeat(1, 500)
        val at500 = seek.targetMs
        assertTrue(at500 > 10_000L)
        assertEquals(10_000L + TvSeek.holdBoostMs(500), at500)
        seek.repeat(1, 1_000)
        val at1s = seek.targetMs
        seek.repeat(1, 2_000)
        val at2s = seek.targetMs
        seek.repeat(1, 5_000)
        val at5s = seek.targetMs
        val early = at1s - 10_000L
        val mid = at2s - at1s
        val late = at5s - at2s
        assertTrue(early > 0 && mid > early && late > mid * 2, "movement per second must accelerate: $early, $mid, $late")
        // repeated downs at the same time never double count
        seek.repeat(1, 5_000)
        assertEquals(at5s, seek.targetMs)
        // a repeat + ticker at the same instant drives the preview while held
        t = 10_000
        seek.repeat(1, t)
        assertEquals(TvSeekTick.Updated, seek.tick(t))
        assertEquals(10_000L + TvSeek.holdBoostMs(10_000), seek.targetMs)
        // release at exact time freezes there and stops being a hold
        t = 10_000
        assertEquals(TvSeekRelease.Hold, seek.release(t))
        val released = seek.targetMs
        assertEquals(10_000L + TvSeek.holdBoostMs(10_000), released)
        assertEquals(released, seek.deltaMs)
        assertFalse(seek.holding)
        assertEquals(TvSeekTick.Idle, seek.tick(50_000))
        assertEquals(released, seek.targetMs, "nothing may move after release")
        assertEquals(TvSeekRelease.None, seek.release(60_000))
        seek.reset()
        assertFalse(seek.active)
        assertFalse(seek.previewing)
        assertEquals(0L, seek.deltaMs)
    }

    @Test
    fun holdingForwardReachesFeatureLengthInTensOfSeconds() {
        var t = 0L
        val seek = TvSeek { t }
        seek.press(1, anchorMs = 0, range = featureRange, at = 0)
        while (seek.targetMs < featureRange.endMs && t < 60_000) {
            t += 40
            seek.repeat(1, t)
            if (seek.targetMs < featureRange.endMs) seek.tick(t)
        }
        assertEquals(6_300_000L, seek.targetMs, "0 -> 1:45:00")
        assertTrue(t in 10_000..45_000, "a feature-length jump must take tens of seconds, took $t ms")
        assertEquals(6_300_000L, seek.deltaMs)
        assertEquals(TvSeekRelease.Hold, seek.release(t + 50))
        assertEquals(6_300_000L, seek.targetMs)
        // continuing to hold past the end stays clamped and reports the real +1:45:00
        seek.reset()
        t = 0
        seek.press(1, anchorMs = 0, range = featureRange, at = 0)
        while (t < 32_000) {
            t += 40
            seek.repeat(1, t)
            seek.tick(t)
        }
        assertEquals(6_300_000L, seek.targetMs)
        assertEquals(6_300_000L, seek.deltaMs)
        assertEquals(TvSeekRelease.Hold, seek.release(t))
    }

    @Test
    fun holdingBackFromTheEndReachesZeroAndClampsWithoutRunaway() {
        var t = 0L
        val seek = TvSeek { t }
        seek.press(-1, anchorMs = featureRange.endMs, range = featureRange, at = 0)
        assertEquals(6_290_000L, seek.targetMs)
        while (seek.targetMs > featureRange.startMs && t < 60_000) {
            t += 40
            seek.repeat(-1, t)
            if (seek.targetMs > featureRange.startMs) seek.tick(t)
        }
        assertEquals(0L, seek.targetMs, "1:45:00 -> 0")
        assertTrue(t in 10_000..45_000, "reverse feature-length jump took $t ms")
        assertEquals(-6_300_000L, seek.deltaMs)
        // hold far past the start: target stays 0 and delta reports only -1:45:00
        while (t < 40_000) {
            t += 40
            seek.repeat(-1, t)
            seek.tick(t)
        }
        assertEquals(0L, seek.targetMs)
        assertEquals(-6_300_000L, seek.deltaMs)
        assertEquals(TvSeekRelease.Hold, seek.release(t))
    }

    @Test
    fun reverseWhileHoldingMovesFromThePendingTargetWithoutLosingTheAnchor() {
        var t = 0L
        val seek = TvSeek { t }
        seek.press(1, anchorMs = 100_000, range = featureRange, at = 0)
        t = 5_000
        seek.repeat(1, t)
        val forward = seek.targetMs
        assertTrue(forward > 110_000L)
        // press the other side while still in the same preview: one 10 s step back from the pending target, then accelerate back
        t = 6_000
        seek.press(-1, anchorMs = 100_000, range = featureRange, at = t)
        assertEquals(forward - 10_000L, seek.targetMs)
        assertEquals(seek.targetMs - 100_000L, seek.deltaMs)
        assertTrue(seek.holding && seek.direction == -1)
        t = 8_000
        seek.repeat(-1, t)
        val back = seek.targetMs
        assertEquals(forward - 10_000L - TvSeek.holdBoostMs(2_000), back)
        assertEquals(back - 100_000L, seek.deltaMs)
        assertTrue(back < forward - 10_000L)
        assertEquals(TvSeekRelease.Hold, seek.release(t))
        assertEquals(back, seek.targetMs)
    }

    @Test
    fun aMissingKeyUpStopsAtTheStaleWatchdogAndNeverRunsAway() {
        var t = 0L
        val seek = TvSeek { t }
        seek.press(1, anchorMs = 0, range = featureRange, at = 0)
        val lastInput = 5_000L
        while (t < lastInput) {
            t += 40
            seek.repeat(1, t)
        }
        val live = seek.targetMs
        assertTrue(live > 0L)
        // no repeats after 5 s: the tick up to the stale window still advances a little, then the hold stops itself
        assertEquals(TvSeekTick.Updated, seek.tick(lastInput + TvSeek.HOLD_STALE_MS - 1))
        assertTrue(seek.holding)
        assertEquals(TvSeekTick.HoldStopped, seek.tick(lastInput + TvSeek.HOLD_STALE_MS))
        assertFalse(seek.holding)
        val frozen = seek.targetMs
        assertTrue(frozen < featureRange.endMs, "a lost key-up must not reach feature length")
        assertEquals(TvSeekTick.Idle, seek.tick(lastInput + 60_000))
        assertEquals(frozen, seek.targetMs, "target must stay frozen after the watchdog stopped the hold")
        assertEquals(TvSeekRelease.None, seek.release(lastInput + 60_000))
        assertEquals(frozen, seek.targetMs)
    }

    @Test
    fun aHardMaximumHoldStopsEvenWithEndlessRepeats() {
        var t = 0L
        val seek = TvSeek { t }
        seek.press(1, anchorMs = 0, range = TvSeekRange(0L, 100_000_000L), at = 0)
        var stopped = false
        while (t < 70_000 && !stopped) {
            t += 40
            seek.repeat(1, t)
            stopped = seek.tick(t) == TvSeekTick.HoldStopped
        }
        assertTrue(stopped)
        assertEquals(seek.targetMs, 10_000L + TvSeek.holdBoostMs(TvSeek.MAX_HOLD_MS))
        assertFalse(seek.holding)
        val maxed = seek.targetMs
        seek.repeat(1, 80_000)
        seek.tick(80_000)
        assertEquals(maxed, seek.targetMs)
    }

    @Test
    fun aRangeChangeClampsTheSinglePendingTarget() {
        val seek = TvSeek()
        seek.press(1, anchorMs = 0, range = TvSeekRange(0L, 100_000L), at = 0)
        assertEquals(10_000L, seek.targetMs)
        seek.updateRange(TvSeekRange(0L, 5_000L))
        assertEquals(5_000L, seek.targetMs)
        assertEquals(5_000L, seek.deltaMs)
        seek.updateRange(TvSeekRange(20_000L, 50_000L))
        assertEquals(20_000L, seek.targetMs)
        assertEquals(20_000L, seek.deltaMs)
        // DVR window bounds clamp both sides
        seek.reset()
        seek.press(-1, anchorMs = 22_000L, range = TvSeekRange(20_000L, 50_000L), at = 0)
        assertEquals(20_000L, seek.targetMs)
        assertEquals(-2_000L, seek.deltaMs)
        seek.reset()
        seek.press(1, anchorMs = 48_000L, range = TvSeekRange(20_000L, 50_000L), at = 0)
        assertEquals(50_000L, seek.targetMs)
        assertEquals(2_000L, seek.deltaMs)
    }

    @Test
    fun holdBoostIsZeroBeforeTheDelayThenAcceleratesAndReachesFeatureLengthInTensOfSeconds() {
        assertEquals(0L, TvSeek.holdBoostMs(0))
        assertEquals(0L, TvSeek.holdBoostMs(TvSeek.HOLD_DELAY_MS))
        val b1 = TvSeek.holdBoostMs(1_500)
        val b2 = TvSeek.holdBoostMs(5_000)
        val b3 = TvSeek.holdBoostMs(10_000)
        assertTrue(b1 > 0 && b2 > b1 && b3 > b2)
        assertTrue(b2 - b1 > b1 * 2, "acceleration must grow with elapsed time")
        val at25 = TvSeek.holdBoostMs(25_000)
        assertTrue(at25 > 4_500_000 && at25 < 6_000_000)
        val at35 = TvSeek.holdBoostMs(35_000)
        assertTrue(at35 > 6_290_000, "1:45:00 must be reachable in tens of seconds (at 35 s: $at35)")
    }
}
