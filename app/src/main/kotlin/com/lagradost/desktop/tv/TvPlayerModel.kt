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

/**
 * Left and Right with the controls hidden: the first press is a short step, and the longer the key is held the bigger the steps get. The move
 * is only a preview (nothing is seeked yet): it is carried out when the key rest has lasted [RESET_MS], or at once on OK. Pressing the other
 * side starts a new preview.
 */
class TvSeek(private val now: () -> Long = System::currentTimeMillis) {
    var direction = 0
        private set
    var deltaMs = 0L
        private set
    private var presses = 0
    private var lastAt = 0L

    /** A preview is waiting to be carried out */
    val previewing: Boolean get() = direction != 0 && deltaMs != 0L

    /** One press of Left (-1) or Right (+1): the distance from the place the preview started, in ms (signed) */
    fun press(dir: Int, at: Long = now()): Long {
        val d = if (dir < 0) -1 else 1
        if (d != direction || at - lastAt > RESET_MS) {
            direction = d
            presses = 0
            deltaMs = 0L
        }
        presses++
        lastAt = at
        deltaMs += stepFor(presses)
        return d * deltaMs
    }

    /** Where the preview takes playback from [startMs], kept inside the video */
    fun target(startMs: Long, durationMs: Long): Long {
        val t = startMs + direction * deltaMs
        return if (durationMs > 0L) t.coerceIn(0L, durationMs) else t.coerceAtLeast(0L)
    }

    fun reset() {
        direction = 0
        deltaMs = 0L
        presses = 0
        lastAt = 0L
    }

    companion object {
        /** How long the key has to rest before the preview is carried out */
        const val RESET_MS = 1_200L

        /** The step of the press that is the [streak]th of a hold: 5 s, then longer */
        fun stepFor(streak: Int): Long = when {
            streak <= 3 -> 5_000L
            streak <= 7 -> 10_000L
            streak <= 12 -> 20_000L
            streak <= 20 -> 30_000L
            else -> 60_000L
        }
    }
}
