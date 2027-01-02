package com.lagradost.desktop.tv

/** The big buttons of the player's control bar in TV mode */
enum class TvPlayerButton(val id: String) {
    PlayPause("playpause"), Skip("skip"), Rewind("rewind"), Forward("forward"),
    Subtitles("subtitles"), Audio("audio"), Sources("sources"), Episodes("episodes"), Next("next"),
}

object TvPlayerBar {
    /**
     * Which buttons the bar offers: skip intro while a skippable segment plays, seek only on what can be seeked (not live), next episode
     * when there is one. The order is the one the remote moves through.
     */
    fun buttons(hasNext: Boolean, hasSkip: Boolean, live: Boolean): List<TvPlayerButton> = buildList {
        add(TvPlayerButton.PlayPause)
        if (hasSkip) add(TvPlayerButton.Skip)
        if (!live) { add(TvPlayerButton.Rewind); add(TvPlayerButton.Forward) }
        add(TvPlayerButton.Subtitles)
        add(TvPlayerButton.Audio)
        add(TvPlayerButton.Sources)
        add(TvPlayerButton.Episodes)
        if (hasNext) add(TvPlayerButton.Next)
    }
}

/** What a key of the remote means to the player */
enum class TvPlayerCmd {
    ShowControls, TogglePlay, Play, Pause, Leave, SeekPreviewBack, SeekPreviewForward, SeekBack10, SeekForward30,
    NextEpisode, PrevEpisode, ChannelUp, ChannelDown, VolumeUp, VolumeDown, Mute, None,
}

object TvPlayerKeys {
    /**
     * A key while the controls are hidden: OK or Down shows the controls (OK pauses once they are there); on a live channel with a list Up
     * and Down change the channel instead; Left and Right seek with a preview; Back leaves.
     */
    fun hidden(key: TvKey, live: Boolean, hasChannels: Boolean): TvPlayerCmd = when (key) {
        TvKey.Ok -> TvPlayerCmd.ShowControls
        TvKey.Down -> if (live && hasChannels) TvPlayerCmd.ChannelDown else TvPlayerCmd.ShowControls
        TvKey.Up -> if (live && hasChannels) TvPlayerCmd.ChannelUp else TvPlayerCmd.ShowControls
        TvKey.Back -> TvPlayerCmd.Leave
        TvKey.Left -> TvPlayerCmd.SeekPreviewBack
        TvKey.Right -> TvPlayerCmd.SeekPreviewForward
        TvKey.PlayPause -> TvPlayerCmd.TogglePlay
        TvKey.Play -> TvPlayerCmd.Play
        TvKey.Pause -> TvPlayerCmd.Pause
        TvKey.Next -> TvPlayerCmd.NextEpisode
        TvKey.Previous -> TvPlayerCmd.PrevEpisode
        TvKey.Stop -> TvPlayerCmd.Leave
        TvKey.Rewind -> TvPlayerCmd.SeekBack10
        TvKey.FastForward -> TvPlayerCmd.SeekForward30
        TvKey.ChannelUp -> if (hasChannels) TvPlayerCmd.ChannelUp else TvPlayerCmd.None
        TvKey.ChannelDown -> if (hasChannels) TvPlayerCmd.ChannelDown else TvPlayerCmd.None
        TvKey.VolumeUp -> TvPlayerCmd.VolumeUp
        TvKey.VolumeDown -> TvPlayerCmd.VolumeDown
        TvKey.Mute -> TvPlayerCmd.Mute
        else -> TvPlayerCmd.None
    }

    /**
     * The media keys: they work whatever is on screen and whatever button has the cursor. Null for keys that are not media keys (those go to the
     * controls or the menu). On a live channel with a list, Next and Previous change the channel.
     */
    fun media(key: TvKey, hasNext: Boolean, hasPrev: Boolean, hasChannels: Boolean, live: Boolean): TvPlayerCmd? = when (key) {
        TvKey.PlayPause -> TvPlayerCmd.TogglePlay
        TvKey.Play -> TvPlayerCmd.Play
        TvKey.Pause -> TvPlayerCmd.Pause
        TvKey.Next -> if (live && hasChannels) TvPlayerCmd.ChannelUp else if (hasNext) TvPlayerCmd.NextEpisode else TvPlayerCmd.None
        TvKey.Previous -> if (live && hasChannels) TvPlayerCmd.ChannelDown else if (hasPrev) TvPlayerCmd.PrevEpisode else TvPlayerCmd.None
        TvKey.Stop -> TvPlayerCmd.Leave
        TvKey.Rewind -> TvPlayerCmd.SeekBack10
        TvKey.FastForward -> TvPlayerCmd.SeekForward30
        TvKey.ChannelUp -> if (hasChannels) TvPlayerCmd.ChannelUp else TvPlayerCmd.None
        TvKey.ChannelDown -> if (hasChannels) TvPlayerCmd.ChannelDown else TvPlayerCmd.None
        TvKey.VolumeUp -> TvPlayerCmd.VolumeUp
        TvKey.VolumeDown -> TvPlayerCmd.VolumeDown
        TvKey.Mute -> TvPlayerCmd.Mute
        else -> null
    }
}

/** The range a seek may land in: the whole video, or the DVR window of a live channel. [endMs] may be [Long.MAX_VALUE] when the length is unknown */
data class TvSeekRange(val startMs: Long, val endMs: Long) {
    fun clamp(ms: Long): Long = ms.coerceIn(startMs, maxOf(startMs, endMs))
}

/** What one update of a held seek did: nothing, moved the pending target, or stopped a hold whose key-up never came / ran too long */
enum class TvSeekTick { Idle, Updated, HoldStopped }

/** How a seek key was let go: no hold was active, it was a short tap, or it was held long enough to accelerate */
enum class TvSeekRelease { None, Tap, Hold }

/**
 * The seek preview and the hold-to-seek state machine of the TV player. Time is passed in (or read from [now]) so regressions run on a simulated clock.
 *
 * There is one authoritative pending target ([targetMs]), always inside the current [TvSeekRange]. [baseMs] is the playback position the preview
 * started from and [deltaMs] is the actual signed movement (`targetMs - baseMs`), so clamping is reflected in both the timestamp and the delta:
 * pressing Right near the end shows only the time that is actually left, and Left at 00:00 shows 00:00 and ±00:00 rather than a made-up jump.
 *
 * A press moves [STEP_MS] (10 s). Rapid presses add another 10 s each; the step no longer grows with the press streak. While a key is held,
 * [tick]/[repeat] add an elapsed-time boost on top of that first step: it starts after [HOLD_DELAY_MS] and accelerates smoothly (10 s/s,
 * +30 s/s each second, capped at 240 s/s) until [MAX_HOLD_MS]. A feature-length jump (1:45:00) takes about 30 s of holding. Releasing freezes
 * the target at the exact release time. A different direction steps from the current pending target and accelerates the other way without
 * losing the preview anchor. If repeats stop (lost key-up) [HOLD_STALE_MS] stops the hold at the last live moment, and [MAX_HOLD_MS] is a hard
 * cap. [reset] drops everything (media change, Back, disposal).
 */
class TvSeek(private val now: () -> Long = System::currentTimeMillis) {
    /** A preview is waiting to be carried out */
    var active = false
        private set

    /** A seek key/control is physically held and accelerating */
    var holding = false
        private set

    /** Direction of the last step / current hold: -1 back, +1 forward, 0 none */
    var direction = 0
        private set

    /** The playback position the preview started from (the single anchor even while host callbacks are late) */
    var baseMs = 0L
        private set

    /** The single authoritative pending target, kept clamped to the current range */
    var targetMs = 0L
        private set

    /** Actual signed movement from [baseMs] to [targetMs] (clamped, unlike a requested delta) */
    val deltaMs: Long get() = targetMs - baseMs

    /** A preview is waiting to be carried out */
    val previewing: Boolean get() = active

    /** Direction of the active hold, or 0 when nothing is held */
    val holdingDirection: Int get() = if (holding) holdDirection else 0

    private var range = TvSeekRange(0L, Long.MAX_VALUE)
    private var holdDirection = 0
    private var holdStartedAt = 0L
    private var holdOriginTargetMs = 0L
    private var lastInputAt = 0L

    /**
     * One key-down of Left/Right, or OK on a focused skip control: starts the preview from [anchorMs] when there is none, applies the configured
     * 10 s step in [dir] from the current pending target (also on a direction change), and begins a hold that accelerates from [at].
     */
    fun press(dir: Int, anchorMs: Long, range: TvSeekRange, at: Long = now()): Long {
        val d = if (dir < 0) -1 else 1
        if (!active) {
            active = true
            baseMs = anchorMs
            this.range = range
            targetMs = range.clamp(anchorMs)
            direction = 0
        } else {
            updateRange(range)
        }
        direction = d
        targetMs = range.clamp(offset(targetMs, d, STEP_MS))
        holding = true
        holdDirection = d
        holdStartedAt = at
        holdOriginTargetMs = targetMs
        lastInputAt = at
        return targetMs
    }

    /** A repeat of the held direction (or a clock tick feeding it): refresh the hold and apply the elapsed-time boost once */
    fun repeat(dir: Int, at: Long = now()): Long {
        val d = if (dir < 0) -1 else 1
        if (!holding || holdDirection != d) return targetMs
        lastInputAt = at
        applyHold(at)
        return targetMs
    }

    /** Clock tick while holding: advances the preview target by elapsed time, or stops a hold whose key-up went missing / ran too long */
    fun tick(at: Long = now()): TvSeekTick {
        if (!holding) return TvSeekTick.Idle
        val stopAt = minOf(lastInputAt + HOLD_STALE_MS, holdStartedAt + MAX_HOLD_MS)
        if (at >= stopAt) {
            applyHold(stopAt)
            holding = false
            holdDirection = 0
            return TvSeekTick.HoldStopped
        }
        applyHold(at)
        return TvSeekTick.Updated
    }

    /**
     * The seek key/control was let go at [at]: the target is frozen at that exact moment. [TvSeekRelease.Hold] means it was held long enough to
     * have started accelerating (the caller commits at once); [TvSeekRelease.Tap] is a short press (the preview stays for rapid taps / rest).
     */
    fun release(at: Long = now()): TvSeekRelease {
        if (!holding) return TvSeekRelease.None
        val stopAt = minOf(lastInputAt + HOLD_STALE_MS, holdStartedAt + MAX_HOLD_MS)
        val endAt = minOf(at, stopAt)
        val held = endAt - holdStartedAt >= HOLD_DELAY_MS
        applyHold(endAt)
        holding = false
        holdDirection = 0
        return if (held) TvSeekRelease.Hold else TvSeekRelease.Tap
    }

    /** Bounds changed while the preview is open (duration arrived, live window moved): clamp the single pending target */
    fun updateRange(range: TvSeekRange) {
        if (!active) return
        this.range = range
        targetMs = range.clamp(targetMs)
    }

    /** Drops the preview and any hold (Back, media change, disposal) */
    fun reset() {
        active = false
        holding = false
        direction = 0
        baseMs = 0L
        targetMs = 0L
        range = TvSeekRange(0L, Long.MAX_VALUE)
        holdDirection = 0
        holdStartedAt = 0L
        holdOriginTargetMs = 0L
        lastInputAt = 0L
    }

    private fun applyHold(at: Long) {
        val elapsed = (at - holdStartedAt).coerceIn(0L, MAX_HOLD_MS)
        val raw = offset(holdOriginTargetMs, holdDirection, holdBoostMs(elapsed))
        targetMs = range.clamp(raw)
    }

    private fun offset(value: Long, dir: Int, amount: Long): Long = if (dir > 0) {
        if (value > Long.MAX_VALUE - amount) Long.MAX_VALUE else value + amount
    } else {
        if (value < Long.MIN_VALUE + amount) Long.MIN_VALUE else value - amount
    }

    companion object {
        /** The configured short step of Left/Right and of OK on Back/Forward: 10 s */
        const val STEP_MS = 10_000L

        /** How long the preview rests after a tap before it is carried out (or until OK) */
        const val RESET_MS = 1_200L

        /** How long a seek key has to stay down before acceleration starts; shorter releases keep exactly the 10 s step */
        const val HOLD_DELAY_MS = 350L

        /** A held key repeats every 30-50 ms (first repeat within ~1 s): no repeat for this long means the key-up was lost */
        const val HOLD_STALE_MS = 1_500L

        /** A hard safety cap: even with continuous repeats a hold stops here */
        const val MAX_HOLD_MS = 60_000L

        // Speed of the elapsed-time boost, in target-ms per held-ms: 10 ms/ms (= 10 s/s), +30 ms/ms each second (= +30 s/s per s),
        // capped at 240 ms/ms (= 240 s/s).
        private const val RATE_PER_MS = 10.0
        private const val ACCEL_PER_MS2 = 0.030
        private const val MAX_RATE_PER_MS = 240.0

        /**
         * The extra movement (ms, unsigned) added by holding for [elapsedMs], on top of the first 10 s step. Zero up to [HOLD_DELAY_MS],
         * then a linear ramp of acceleration (quadratic distance) until the speed cap. About 6.29 million ms (1:45:00) at ~30.2 s of holding.
         */
        fun holdBoostMs(elapsedMs: Long): Long {
            val h = (elapsedMs - HOLD_DELAY_MS).coerceIn(0L, MAX_HOLD_MS - HOLD_DELAY_MS)
            if (h <= 0L) return 0L
            val t = h.toDouble()
            val rampMs = (MAX_RATE_PER_MS - RATE_PER_MS) / ACCEL_PER_MS2
            val dist = if (t <= rampMs) {
                RATE_PER_MS * t + 0.5 * ACCEL_PER_MS2 * t * t
            } else {
                RATE_PER_MS * rampMs + 0.5 * ACCEL_PER_MS2 * rampMs * rampMs + MAX_RATE_PER_MS * (t - rampMs)
            }
            return dist.toLong()
        }
    }
}
