package com.lagradost.desktop.ui.screens.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.lagradost.desktop.DesktopLifecycle
import com.lagradost.desktop.DesktopPlatform
import com.lagradost.desktop.tv.TvCursor
import com.lagradost.desktop.tv.TvInput
import com.lagradost.desktop.tv.TvKey
import com.lagradost.desktop.tv.TvLayer
import com.lagradost.desktop.tv.TvLine
import com.lagradost.desktop.tv.TvPlayerBar
import com.lagradost.desktop.tv.TvPlayerButton
import com.lagradost.desktop.tv.TvPlayerCmd
import com.lagradost.desktop.tv.TvPlayerKeys
import com.lagradost.desktop.tv.TvPress
import com.lagradost.desktop.tv.TvPressReader
import com.lagradost.desktop.tv.TvSeek
import com.lagradost.desktop.tv.TvSeekRange
import com.lagradost.desktop.tv.TvSeekRelease
import com.lagradost.desktop.tv.TvSeekTick
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.Icons
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One line of a player menu: subtitles, audio tracks, sources or episodes. [pick] does the choice when OK is pressed on it. */
internal class TvPlayerMenuOption(
    val id: String, val label: String, val hint: String? = null, val checked: Boolean = false, val enabled: Boolean = true, val pick: () -> Unit = {},
)

/** A menu of the player: its title, its lines, the line of what is playing or chosen now and a note under the title (loading, an error) */
internal class TvPlayerMenuData(val title: String, val options: List<TvPlayerMenuOption>, val currentIndex: Int, val note: String? = null)

/** What a remote does on a player menu: the lines are keyed by the options' own ids, and it starts on the playing/chosen line */
internal object TvPlayerMenus {
    fun lines(options: List<TvPlayerMenuOption>): List<TvLine> = com.lagradost.desktop.ui.tv.verticalLines("pm", options.map { it.id })

    /** The line the cursor starts on: the chosen/playing option when there is one, else [currentIndex] kept inside the list */
    fun startIndex(options: List<TvPlayerMenuOption>, currentIndex: Int): Int =
        options.indexOfFirst { it.checked }.takeIf { it >= 0 } ?: currentIndex.coerceIn(0, (options.size - 1).coerceAtLeast(0))

    /** The option under the cursor (by its id; ids may repeat only if a provider makes them so: the first one is meant) */
    fun indexOf(options: List<TvPlayerMenuOption>, id: String?): Int = if (id == null) -1 else options.indexOfFirst { it.id == id }
}

/** What the TV player's controls need from a playing session: [SessionTvPlayerHost] wraps PlayerSession, tests hand in a fake */
internal interface TvPlayerHost {
    val title: String
    val episodeLabel: String?
    val subtitle: String?
    val loadingText: String?
    val failure: String?
    val live: Boolean
    val hasNext: Boolean
    val hasPrev: Boolean
    val activeStamp: Any?
    val stampLabel: String
    val positionMs: Long
    val durationMs: Long
    val showsPause: Boolean
    val playing: Boolean
    val buffering: Boolean
    val hud: Hud?
    val hasChannels: Boolean
    /** Changes when another episode or source plays: a seek preview of the old one is dropped */
    val mediaKey: Any?
    /**
     * Where a seek may land right now: the whole video for VOD, the DVR window for a live channel with one, null when seeking is not available
     * (plain live, non-seekable source, loading/failure). Buffering still allows seeking.
     */
    val seekRange: TvSeekRange?
        get() = when {
            live -> null
            durationMs > 0L -> TvSeekRange(0L, durationMs)
            else -> TvSeekRange(0L, Long.MAX_VALUE)
        }
    /** The subtitle the player is loading / has loaded / could not load (the subtitle menu shows it and refreshes as it changes) */
    val subtitleStatus: SubtitleStatus? get() = null
    fun clearHud(h: Hud)
    fun showHud(glyph: String, text: String, fraction: Float? = null)
    fun leave()
    fun togglePlay(): Boolean
    fun play()
    fun pause()
    fun seekTo(ms: Long)
    fun seekBy(ms: Long)
    fun nextEpisode()
    fun prevEpisode()
    fun skipStamp()
    fun stepVolume(dir: Int)
    fun toggleMute()
    fun restartPlayback()
    fun subtitlesMenu(): TvPlayerMenuData
    fun audioMenu(): TvPlayerMenuData
    fun sourcesMenu(): TvPlayerMenuData
    fun episodesMenu(): TvPlayerMenuData
}

/**
 * The state and keys of TV mode's player controls: the bar of buttons, the menus (subtitles, audio, quality, episodes), the seek preview and
 * the error screen. It does not draw anything ([TvPlayerOverlayUi] does) and talks to the session through [host].
 *
 * Seeking has one authoritative pending target in [TvSeek]. Short Left/Right presses (hidden controls) and a short OK on the focused
 * Back/Forward buttons move the configured 10 s step; rapid taps add another 10 s each and the preview commits once after the rest time or on
 * OK. Holding Left/Right in playback/seek context, or OK on a focused Back/Forward control, accelerates with elapsed time; releasing commits
 * the exact frozen target. The base position is the last committed target until the host's (possibly late) position callback catches up, so
 * rapid taps and releases never compute from a stale mpv position. A seek is only sent to the session once per tap/hold (no per-repeat seeks),
 * always clamped to [TvPlayerHost.seekRange]. Holds stop on release, focus loss, overlays/dialogs/menus, source changes and disposal; a missing
 * key-up is stopped by the model's stale/max watchdog.
 */
internal class TvPlayerUi(
    val host: TvPlayerHost,
    private val scope: CoroutineScope,
    /** X11 repeats a held key as release + press a few ms apart; tests force this on any desktop to exercise that path deterministically */
    private val deferRawRelease: Boolean = !DesktopPlatform.isWindows,
    private val now: () -> Long = System::currentTimeMillis,
) {
    val cursor = TvCursor()
    val errorCursor = TvCursor()
    var controls by mutableStateOf(false)
        private set
    var menu by mutableStateOf<TvPlayerMenuData?>(null)
        private set
    var previewTarget by mutableStateOf<Long?>(null)
        private set
    var previewDelta by mutableStateOf(0L)
        private set
    /** Bumped by every key: the idle timer that hides the controls while playing starts again */
    var activity by mutableIntStateOf(0)
        private set
    /** True while a seek key/control is held: the overlay runs the seek ticker */
    var seekHolding by mutableStateOf(false)
        private set
    private var menuButtonOf by mutableStateOf<TvPlayerButton?>(null)
    private val seek = TvSeek()
    private var commitJob: Job? = null
    private var errorPlaced = false
    private var lastMediaKey: Any? = UNSET
    private var lastStamp: Any? = null

    // Hold / raw-key tracking. Physical key state is independent of any preview: a key still held after Back/cancellation or after the
    // watchdog/60 s cap keeps producing repeats that must be ignored until its real release (or a stale timeout) — never a new seek.
    private var holdKey: TvKey? = null
    private var okHoldButton: TvPlayerButton? = null
    private val heldKeys = HashSet<TvKey>()
    private val physicalDownAt = HashMap<TvKey, Long>()
    private val pendingRawUpAt = HashMap<TvKey, Long>()
    private var lastSeekDownAt = Long.MIN_VALUE
    /** True once real AWT key events (down/up, including releases) drive this UI; the Compose-only key path stays the fallback for tests */
    private var rawSeekInput = false
    private var rawComposeToken: TvKey? = null
    private var rawTokenAt = 0L
    private var disposed = false

    // The one authoritative pending target persists across commits until the host's position callback catches up with evidence
    private var authorityTargetMs: Long? = null
    /** The host position observed just before the seek was sent: while it is unchanged the host callback is stale, regardless of elapsed time */
    private var authorityHostAtCommitMs = 0L

    val buttons: List<TvPlayerButton>
        get() = TvPlayerBar.buttons(hasNext = host.hasNext, hasSkip = host.activeStamp != null, live = host.live)

    private fun barLine(): TvLine = TvLine("bar", buttons.map { it.id })

    /** Keeps the cursor on what is on screen: the bar, the open menu, or the buttons of a failure */
    fun sync() {
        if (host.failure != null) {
            errorCursor.sync(listOf(TvLine("error", listOf("retry", "back"))))
            if (!errorPlaced) {
                errorPlaced = true
                errorCursor.focus("error", "retry")
            }
            return
        }
        val m = menu
        if (m != null) cursor.sync(TvPlayerMenus.lines(m.options)) else cursor.sync(listOf(barLine()))
    }

    fun showBar(focus: String? = null) {
        controls = true
        menu = null
        menuButtonOf = null
        val ids = buttons.map { it.id }
        cursor.sync(listOf(TvLine("bar", ids)))
        cursor.focus("bar", focus ?: ids.firstOrNull() ?: return)
        activity++
    }

    fun hideControls() {
        controls = false
        menu = null
        menuButtonOf = null
    }

    private fun syncPreview() {
        if (seek.active) {
            previewTarget = seek.targetMs
            previewDelta = seek.deltaMs
        } else {
            previewTarget = null
            previewDelta = 0L
        }
        seekHolding = seek.holding
    }

    /** Drops logical hold/preview tracking only: physical key-down state stays until the real release (or its stale timeout) */
    private fun clearHoldTracking() {
        holdKey = null
        okHoldButton = null
        heldKeys.clear()
        lastSeekDownAt = Long.MIN_VALUE
        rawComposeToken = null
    }

    private fun clearAuthority() {
        authorityTargetMs = null
        authorityHostAtCommitMs = 0L
    }

    /** Drops a seek preview that has not been carried out (Back, overlay/dialog, or the episode/source changed under it) */
    fun cancelSeek() {
        commitJob?.cancel()
        commitJob = null
        seek.reset()
        clearHoldTracking()
        syncPreview()
    }

    /** The seek preview is carried out once, at its clamped target: the base is remembered until the host position catches up */
    fun commitSeek() {
        commitJob?.cancel()
        commitJob = null
        if (disposed) {
            cancelSeek()
            return
        }
        if (!seek.active) {
            seek.reset()
            clearHoldTracking()
            syncPreview()
            return
        }
        // No commit may land behind a dialog, PIN lock, overlay/menu, lost focus, loading/failure or shortcut recorder
        if (environmentBlocked()) {
            cancelSeek()
            return
        }
        val range = host.seekRange
        if (range == null) {
            cancelSeek()
            return
        }
        seek.updateRange(range)
        val target = seek.targetMs
        val base = seek.baseMs
        val hostBefore = host.positionMs
        seek.reset()
        clearHoldTracking()
        syncPreview()
        if (target != base) {
            host.seekTo(target)
            authorityTargetMs = target
            authorityHostAtCommitMs = hostBefore
            val icon = if (target < base) Icons.Rewind else Icons.FastForward
            host.showHud(icon, if (host.durationMs > 0) "${fmt(target)} / ${fmt(host.durationMs)}" else fmt(target))
        }
    }

    private fun scheduleRest(at: Long) {
        commitJob?.cancel()
        val job = scope.launch {
            delay(TvSeek.RESET_MS)
            if (disposed) return@launch
            if (previewTarget == null) return@launch
            if (!DesktopLifecycle.windowActive || overlayOrDialogOpen() || menu != null || host.failure != null || host.loadingText != null) {
                cancelSeek()
                return@launch
            }
            // With real key-up events a held key commits on release (or by the watchdog), never by this tap timer
            if (seek.holding && rawSeekInput) return@launch
            commitSeek()
        }
        commitJob = job
    }

    private fun overlayOrDialogOpen(): Boolean =
        com.lagradost.desktop.ui.tv.TvOverlays.isOpen || hasPlayerModalDialog() || TvInput.coversFrom(TvInput.PLAYER + 1)

    private fun environmentBlocked(): Boolean =
        overlayOrDialogOpen() || menu != null || host.failure != null || host.loadingText != null ||
            !DesktopLifecycle.windowActive || com.lagradost.desktop.ui.shell.PinLock.covered || KeyRecorder.listener != null

    /**
     * The playback position a new preview starts from: the last committed target while mpv's callback is still behind. A callback is adopted
     * only with evidence that the host position actually changed since the seek was sent (matches the target, or moved to a new value);
     * elapsed time alone never overrides the authoritative target, because a paused/buffering rewind can leave host.positionMs unchanged.
     */
    private fun authoritativePosition(at: Long): Long {
        val t = authorityTargetMs
        if (t != null) {
            val p = host.positionMs
            if (kotlin.math.abs(p - t) <= TV_SEEK_AUTHORITY_TOLERANCE_MS) {
                authorityTargetMs = null
                return t
            }
            if (p != authorityHostAtCommitMs) {
                authorityTargetMs = null
                return p
            }
            return t
        }
        return host.positionMs
    }

    private fun repeatSeek(dir: Int, at: Long) {
        val range = host.seekRange ?: run {
            cancelSeek()
            return
        }
        seek.updateRange(range)
        seek.repeat(dir, at)
        lastSeekDownAt = at
        syncPreview()
        if (!rawSeekInput) scheduleRest(at)
    }

    private fun startDirectionPress(key: TvKey, dir: Int, at: Long): Boolean {
        val range = host.seekRange ?: return false
        val anchor = if (seek.active) seek.baseMs else authoritativePosition(at)
        seek.press(dir, anchor, range, at)
        holdKey = key
        okHoldButton = null
        heldKeys.add(key)
        lastSeekDownAt = at
        syncPreview()
        if (rawSeekInput) {
            commitJob?.cancel()
            commitJob = null
        } else {
            scheduleRest(at)
        }
        return true
    }

    private fun startControlHold(button: TvPlayerButton, at: Long): Boolean {
        val range = host.seekRange ?: return false
        val dir = when (button) {
            TvPlayerButton.Rewind -> -1
            TvPlayerButton.Forward -> 1
            else -> return false
        }
        val anchor = authoritativePosition(at)
        seek.press(dir, anchor, range, at)
        okHoldButton = button
        holdKey = TvKey.Ok
        heldKeys.add(TvKey.Ok)
        lastSeekDownAt = at
        syncPreview()
        if (rawSeekInput) {
            commitJob?.cancel()
            commitJob = null
        } else {
            scheduleRest(at)
        }
        return true
    }

    /** A Left/Right down on the Compose key path (fallback when no raw AWT events drive the seek keys) */
    private fun handleComposeDirection(key: TvKey, dir: Int, press: TvPress, at: Long) {
        if (environmentBlocked()) return
        val range = host.seekRange ?: return
        val sameKeyHeld = seek.holding && holdKey == key
        val isRepeat = sameKeyHeld && (press.streak > 0 || at - lastSeekDownAt <= TV_SEEK_REPEAT_GAP_MS)
        if (isRepeat) {
            // repeatSeek clamps to the current range and updates the rest timer for the Compose-only path
            repeatSeek(dir, at)
            return
        }
        if (press.streak > 0 && seek.holding) return
        startDirectionPress(key, dir, at)
    }

    private fun logicalHoldKey(): TvKey? = when {
        !seek.holding -> null
        okHoldButton != null -> TvKey.Ok
        else -> holdKey
    }

    private fun finalizeRelease(key: TvKey, at: Long, allowed: Boolean) {
        heldKeys.remove(key)
        val barHold = okHoldButton != null
        if (!seek.holding) {
            if (key == TvKey.Ok) okHoldButton = null
            return
        }
        val activeKey = if (barHold) TvKey.Ok else holdKey
        if (activeKey != key) return
        // A release behind a dialog/PIN/overlay/lost focus or a modifier chord cancels the preview and must never seek
        if (!allowed || environmentBlocked()) {
            cancelSeek()
            return
        }
        val release = seek.release(at)
        holdKey = null
        okHoldButton = null
        syncPreview()
        when {
            barHold -> if (seek.active) commitSeek()
            release == TvSeekRelease.Hold -> if (seek.active) commitSeek()
            release == TvSeekRelease.Tap -> if (seek.active) scheduleRest(at)
            else -> {}
        }
    }

    private fun completeRelease(key: TvKey, at: Long, allowed: Boolean) {
        physicalDownAt.remove(key)
        pendingRawUpAt.remove(key)
        finalizeRelease(key, at, allowed)
    }

    private fun handleRawUp(key: TvKey, at: Long, allowed: Boolean) {
        if (!physicalDownAt.containsKey(key) && !pendingRawUpAt.containsKey(key) && logicalHoldKey() != key) {
            heldKeys.remove(key)
            return
        }
        if (deferRawRelease) {
            // X11 release candidate: keep physical hold + logical hold open until the repeat window closes (or a press pair cancels it)
            pendingRawUpAt[key] = at
            if (!allowed || environmentBlocked()) {
                if (seek.active) cancelSeek()
            }
        } else {
            completeRelease(key, at, allowed)
        }
    }

    private fun handleRawRepeat(key: TvKey, at: Long) {
        if (environmentBlocked()) return
        if (key == TvKey.Ok) {
            if (okHoldButton != null && seek.holding) {
                activity++
                repeatSeek(seek.holdingDirection, at)
            }
            return
        }
        val dir = if (key == TvKey.Left) -1 else 1
        if (seek.holding && holdKey == key && seek.holdingDirection == dir) {
            activity++
            repeatSeek(dir, at)
        }
    }

    /** Suppress the Compose copy of a physical repeat only in seek context; controls-visible Left/Right navigation keeps moving the cursor */
    private fun composeRepeatSuppressed(key: TvKey): Boolean =
        key == TvKey.Ok || seek.active || !controls

    /**
     * Raw key event stream (AWT key dispatcher): supplies physical releases and OK auto-repeats that the shared TV key layer does not
     * forward, while the initial key-down still arrives through [key] (suppressed by [rawComposeToken] when handled here).
     *
     * [allowed] is false for modifier chords or blocked focus/PIN/overlay/dialog input from the AWT observer. Physical tracking is updated
     * either way; while a key is physically down its repeats are never allowed to start a new seek (until a genuine release or a stale
     * timeout after a missed key-up).
     */
    fun rawKey(key: TvKey, down: Boolean, repeat: Boolean = false, at: Long = now(), allowed: Boolean = true) {
        if (disposed) return
        if (key != TvKey.Left && key != TvKey.Right && key != TvKey.Ok) return
        if (!down) {
            rawComposeToken = null
            rawSeekInput = true
            handleRawUp(key, at, allowed)
            return
        }
        rawSeekInput = true
        // 1. X11 auto-repeat pair: release then press within the repeat window is the same physical hold, never a release + new seek
        val pendingAt = pendingRawUpAt[key]
        if (pendingAt != null) {
            if (at - pendingAt <= TvPressReader.X11_REPEAT_MS) {
                pendingRawUpAt.remove(key)
                physicalDownAt[key] = at
                val usable = allowed && !environmentBlocked()
                if (usable) {
                    if (seek.holding) handleRawRepeat(key, at)
                } else if (seek.active) {
                    cancelSeek()
                }
                if (composeRepeatSuppressed(key)) {
                    rawComposeToken = key
                    rawTokenAt = at
                }
                return
            }
            // The release was genuine: finalize it before treating this as a new physical press
            pendingRawUpAt.remove(key)
            completeRelease(key, pendingAt, allowed = true)
        }
        // 2. Physical key state: stale timeout covers a missed key-up; repeats never become fresh presses before a release/timeout
        val lastDownAt = physicalDownAt[key]
        val stale = lastDownAt != null && at - lastDownAt > TvSeek.HOLD_STALE_MS
        if (stale) physicalDownAt.remove(key)
        val hadDown = lastDownAt != null && !stale
        val isRepeat = (hadDown && (repeat || at - lastDownAt!! <= TV_SEEK_REPEAT_GAP_MS)) || (!hadDown && repeat && !stale)
        if (isRepeat) {
            physicalDownAt[key] = at
            val usable = allowed && !environmentBlocked()
            if (usable) {
                if (seek.holding) handleRawRepeat(key, at)
            } else if (seek.active) {
                cancelSeek()
            }
            // A held key whose preview was cancelled (Back, watchdog, cap) only suppresses repeats until release; it never starts a new seek
            if (composeRepeatSuppressed(key)) {
                rawComposeToken = key
                rawTokenAt = at
            }
            return
        }
        // 3. Fresh physical press
        physicalDownAt[key] = at
        if (!allowed) {
            if (seek.active) cancelSeek()
            return
        }
        if (environmentBlocked()) {
            if (seek.active) cancelSeek()
            // controls-visible Left/Right D-pad navigation (e.g. an open player menu) is still handled by the Compose key path without a token
            return
        }
        if (key == TvKey.Ok) {
            if (seek.active) {
                activity++
                commitSeek()
                rawComposeToken = TvKey.Ok
                rawTokenAt = at
                return
            }
            if (controls) {
                val b = buttons.firstOrNull { it.id == cursor.item }
                if (b == TvPlayerButton.Rewind || b == TvPlayerButton.Forward) {
                    activity++
                    if (startControlHold(b, at)) {
                        rawComposeToken = TvKey.Ok
                        rawTokenAt = at
                    }
                }
            }
            return
        }
        val dir = if (key == TvKey.Left) -1 else 1
        if (!seek.active && controls) return // D-pad navigation along the bar: the normal Compose key path handles it
        if (seek.holding && holdKey == key && seek.holdingDirection == dir) {
            // repeated down without an up in between: same hold, no extra step
            activity++
            repeatSeek(dir, at)
            rawComposeToken = key
            rawTokenAt = at
            return
        }
        activity++
        if (startDirectionPress(key, dir, at)) {
            rawComposeToken = key
            rawTokenAt = at
        }
    }

    /**
     * Advances an active seek hold on the simulated/real clock. Stops the hold when the window lost focus, a PIN lock/dialog/overlay/menu
     * opened, the source failed/loaded again, the focused skip button lost the cursor, or the range disappeared (plain live / not seekable).
     * Stale X11 release candidates past the repeat window are finalized here; no commit can happen while a guard is active.
     */
    fun tick(at: Long = now()) {
        if (disposed) return
        if (environmentBlocked()) {
            if (seek.active) cancelSeek()
            rawComposeToken = null
            return
        }
        val expired = pendingRawUpAt.entries.filter { at - it.value > TvPressReader.X11_REPEAT_MS }.map { it.key to it.value }
        for ((key, upAt) in expired) {
            pendingRawUpAt.remove(key)
            completeRelease(key, upAt, allowed = true)
        }
        if (!seek.holding) return
        val range = host.seekRange
        if (range == null) {
            cancelSeek()
            return
        }
        val barButton = okHoldButton
        if (barButton != null) {
            val focused = controls && menu == null && cursor.item == barButton.id && buttons.any { it == barButton }
            if (!focused) {
                cancelSeek()
                return
            }
        }
        seek.updateRange(range)
        when (seek.tick(at)) {
            TvSeekTick.HoldStopped -> commitSeek()
            TvSeekTick.Updated, TvSeekTick.Idle -> syncPreview()
        }
    }

    /** The player page is going away: drop previews/holds and never seek after this */
    fun dispose() {
        if (disposed) return
        disposed = true
        commitJob?.cancel()
        commitJob = null
        seek.reset()
        clearAuthority()
        clearHoldTracking()
        physicalDownAt.clear()
        pendingRawUpAt.clear()
        previewTarget = null
        previewDelta = 0L
        seekHolding = false
    }

    private fun runCmd(cmd: TvPlayerCmd, hasChannels: Boolean) {
        when (cmd) {
            TvPlayerCmd.TogglePlay -> {
                val resumes = host.togglePlay()
                host.showHud(if (resumes) Icons.Play else Icons.Pause, if (resumes) "Playing" else "Paused")
            }
            TvPlayerCmd.Play -> host.play()
            TvPlayerCmd.Pause -> host.pause()
            TvPlayerCmd.SeekBack10 -> { clearAuthority(); host.seekBy(-10_000) }
            TvPlayerCmd.SeekForward30 -> { clearAuthority(); host.seekBy(30_000) }
            TvPlayerCmd.NextEpisode -> { cancelSeek(); clearAuthority(); host.nextEpisode() }
            TvPlayerCmd.PrevEpisode -> { cancelSeek(); clearAuthority(); host.prevEpisode() }
            TvPlayerCmd.ChannelUp -> if (hasChannels) { cancelSeek(); clearAuthority(); host.nextEpisode() }
            TvPlayerCmd.ChannelDown -> if (hasChannels) { cancelSeek(); clearAuthority(); host.prevEpisode() }
            TvPlayerCmd.VolumeUp -> host.stepVolume(1)
            TvPlayerCmd.VolumeDown -> host.stepVolume(-1)
            TvPlayerCmd.Mute -> host.toggleMute()
            TvPlayerCmd.Leave -> { cancelSeek(); leave() }
            else -> {}
        }
    }

    fun leave() {
        // the player page is popped by the caller's host through the session's exit; the layer only reports the intent
        cancelSeek()
        clearAuthority()
        host.leave()
    }

    fun openMenu(b: TvPlayerButton) {
        if (previewTarget != null) commitSeek()
        val data = when (b) {
            TvPlayerButton.Subtitles -> host.subtitlesMenu()
            TvPlayerButton.Audio -> host.audioMenu()
            TvPlayerButton.Sources -> host.sourcesMenu()
            TvPlayerButton.Episodes -> host.episodesMenu()
            else -> return
        }
        val opts = data.options
        menu = data
        menuButtonOf = b
        controls = true
        cursor.sync(TvPlayerMenus.lines(opts))
        val start = TvPlayerMenus.startIndex(opts, data.currentIndex)
        cursor.focus("pm:$start", opts.getOrNull(start)?.id)
        activity++
    }

    fun closeMenu(keepControls: Boolean = true) {
        menu = null
        if (keepControls) {
            controls = true
            val ids = buttons.map { it.id }
            cursor.sync(listOf(TvLine("bar", ids)))
            cursor.focus("bar", menuButtonOf?.id?.takeIf { it in ids } ?: ids.firstOrNull())
        }
        menuButtonOf = null
        activity++
    }

    fun onBar(b: TvPlayerButton) {
        if (previewTarget != null) commitSeek()
        menuButtonOf = null
        when (b) {
            TvPlayerButton.PlayPause -> runCmd(TvPlayerCmd.TogglePlay, false)
            // after skipping, the Skip button is gone from the bar: the cursor goes to Play/Pause instead of being left on the button that
            // took its place (Back 10 s)
            TvPlayerButton.Skip -> if (host.activeStamp != null) { host.skipStamp(); showBar(TvPlayerButton.PlayPause.id) }
            TvPlayerButton.Rewind -> { clearAuthority(); host.seekBy(-10_000) }
            TvPlayerButton.Forward -> { clearAuthority(); host.seekBy(10_000) }
            TvPlayerButton.Next -> runCmd(TvPlayerCmd.NextEpisode, false)
            TvPlayerButton.Subtitles, TvPlayerButton.Audio, TvPlayerButton.Sources, TvPlayerButton.Episodes -> openMenu(b)
        }
    }

    /** Rebuilds the open subtitle menu (the player reported a subtitle loading, loaded or failed) keeping the cursor on the same line */
    fun refreshMenu() {
        if (menu == null || menuButtonOf != TvPlayerButton.Subtitles) return
        val data = host.subtitlesMenu()
        val keep = cursor.item
        menu = data
        cursor.sync(TvPlayerMenus.lines(data.options))
        val at = TvPlayerMenus.indexOf(data.options, keep)
        if (at >= 0) cursor.focus("pm:$at", keep)
        else {
            val start = TvPlayerMenus.startIndex(data.options, data.currentIndex)
            cursor.focus("pm:$start", data.options.getOrNull(start)?.id)
        }
    }

    fun pickMenu(index: Int) {
        val m = menu ?: return
        val item = m.options.getOrNull(index) ?: return
        if (!item.enabled) return
        val fromEpisodes = menuButtonOf == TvPlayerButton.Episodes
        // subtitles: the list stays open, the chosen line shows Loading…, then the tick (or the error the player reports)
        if (menuButtonOf == TvPlayerButton.Subtitles) {
            item.pick()
            refreshMenu()
            activity++
            return
        }
        // a chosen item closes the list and does its work; the bar keeps the focus unless it started another episode
        menu = null
        item.pick()
        if (fromEpisodes) {
            controls = false
            menuButtonOf = null
        } else {
            val back = menuButtonOf
            controls = true
            val ids = buttons.map { it.id }
            menuButtonOf = null
            cursor.sync(listOf(TvLine("bar", ids)))
            cursor.focus("bar", back?.id?.takeIf { it in ids } ?: ids.firstOrNull())
        }
        activity++
    }

    /** A skippable segment (intro, recap, credits) just started: bring up the bar with Skip focused, one OK skips it */
    fun onStampChanged(stamp: Any?) {
        val fresh = stamp != null && stamp !== lastStamp
        lastStamp = stamp
        if (!fresh) return
        if (host.failure != null || host.loadingText != null || menu != null || previewTarget != null) return
        // with auto-skip on and no countdown the session skips by itself; otherwise the viewer gets the Skip button under the cursor
        if (Appearance.autoSkipStamps && !Appearance.autoSkipDelay5s) return
        showBar(TvPlayerButton.Skip.id)
    }

    /** The episode or source changed (next episode, a fallback source, the viewer picked another one): a pending seek preview belongs to the old one */
    fun onMediaChanged() {
        val key = host.mediaKey
        if (lastMediaKey === UNSET) {
            lastMediaKey = key
            return
        }
        if (key != lastMediaKey) {
            lastMediaKey = key
            cancelSeek()
            clearAuthority()
        }
    }

    fun key(press: TvPress) {
        if (disposed) return
        val token = rawComposeToken
        rawComposeToken = null
        if (token == press.key && now() - rawTokenAt <= TV_SEEK_RAW_TOKEN_MS) return
        activity++
        val at = now()
        val hasChan = host.hasChannels
        if (host.failure != null) {
            if (previewTarget != null) cancelSeek()
            when (press.key) {
                TvKey.Left -> { errorCursor.move(com.lagradost.desktop.tv.TvMove.Left); return }
                TvKey.Right -> { errorCursor.move(com.lagradost.desktop.tv.TvMove.Right); return }
                TvKey.Ok -> {
                    if (errorCursor.item == "retry") host.restartPlayback() else leave()
                    return
                }
                TvKey.Back -> { leave(); return }
                else -> {}
            }
            val media = TvPlayerKeys.media(press.key, host.hasNext, host.hasPrev, hasChan, host.live)
            if (media != null && media != TvPlayerCmd.None && press.key != TvKey.Stop) { runCmd(media, hasChan); return }
            return
        }
        if (host.loadingText != null) {
            if (previewTarget != null) cancelSeek()
            when (press.key) {
                TvKey.Back, TvKey.Stop -> { cancelSeek(); leave() }
                TvKey.ChannelUp -> runCmd(TvPlayerCmd.ChannelUp, hasChan)
                TvKey.ChannelDown -> runCmd(TvPlayerCmd.ChannelDown, hasChan)
                else -> Unit
            }
            return
        }
        if (press.key == TvKey.Back) {
            if (previewTarget != null) cancelSeek()
            else if (menu != null) closeMenu()
            else if (controls) hideControls()
            else leave()
            return
        }
        // media keys always work, whatever is on screen
        val media = TvPlayerKeys.media(press.key, host.hasNext, host.hasPrev, hasChan, host.live)
        if (media != null && media != TvPlayerCmd.None) {
            if (previewTarget != null) {
                when (press.key) {
                    TvKey.Rewind, TvKey.FastForward -> commitSeek()
                    // another episode, channel or leaving: the preview belonged to what was playing before
                    else -> if (media == TvPlayerCmd.NextEpisode || media == TvPlayerCmd.PrevEpisode || media == TvPlayerCmd.ChannelUp || media == TvPlayerCmd.ChannelDown || media == TvPlayerCmd.Leave) cancelSeek()
                }
            }
            runCmd(media, hasChan)
            return
        }
        // a pending seek preview: OK carries it out, Left/Right keeps seeking (direction changes included)
        if (previewTarget != null) {
            when (press.key) {
                // a Compose duplicate OK while a bar skip-control hold is running must not commit it early
                TvKey.Ok -> if (okHoldButton == null) commitSeek()
                TvKey.Left -> handleComposeDirection(TvKey.Left, -1, press, at)
                TvKey.Right -> handleComposeDirection(TvKey.Right, 1, press, at)
                else -> {}
            }
            return
        }
        val m = menu
        if (m != null) {
            when (press.key) {
                TvKey.Up, TvKey.Down, TvKey.Left, TvKey.Right -> cursor.move(press.key.move!!)
                TvKey.Ok -> TvPlayerMenus.indexOf(m.options, cursor.item).takeIf { it >= 0 }?.let(::pickMenu)
                else -> {}
            }
            return
        }
        if (!controls) {
            when (TvPlayerKeys.hidden(press.key, host.live, hasChan)) {
                TvPlayerCmd.ShowControls -> showBar(null)
                TvPlayerCmd.SeekPreviewBack -> handleComposeDirection(TvKey.Left, -1, press, at)
                TvPlayerCmd.SeekPreviewForward -> handleComposeDirection(TvKey.Right, 1, press, at)
                TvPlayerCmd.ChannelUp -> runCmd(TvPlayerCmd.ChannelUp, true)
                TvPlayerCmd.ChannelDown -> runCmd(TvPlayerCmd.ChannelDown, true)
                else -> {}
            }
            return
        }
        // controls are on screen: the cursor moves along the bar
        when (press.key) {
            TvKey.Left, TvKey.Right -> cursor.move(press.key.move!!)
            TvKey.Ok -> cursor.item?.let { id ->
                val b = buttons.firstOrNull { it.id == id }
                if (b == TvPlayerButton.Rewind || b == TvPlayerButton.Forward) {
                    startControlHold(b, at)
                } else {
                    b?.let(::onBar)
                }
            }
            TvKey.Down -> hideControls()
            TvKey.Menu -> openMenu(TvPlayerButton.Episodes)
            else -> {}
        }
    }

    companion object {
        private val UNSET = Any()
        private const val TV_SEEK_REPEAT_GAP_MS = 220L
        private const val TV_SEEK_RAW_TOKEN_MS = 250L
        private const val TV_SEEK_AUTHORITY_TOLERANCE_MS = 400L
    }
}

/** How long the controls stay up while a video plays without a key being pressed */
internal const val TV_CONTROLS_IDLE_MS = 5_000L

/** How long a HUD (volume, pause, seek) stays on the picture */
internal const val TV_HUD_MS = 1_000L

/** The seek ticker of the TV overlay while a hold is active */
internal const val TV_SEEK_TICK_MS = 16L
