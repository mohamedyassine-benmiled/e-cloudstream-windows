package com.lagradost.desktop.tv

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint

/** What a remote can say */
enum class TvKey {
    Up, Down, Left, Right, Ok, Back, Menu,
    PlayPause, Play, Pause, Stop, Next, Previous, Rewind, FastForward,
    ChannelUp, ChannelDown, VolumeUp, VolumeDown, Mute;

    val move: TvMove?
        get() = when (this) {
            Up -> TvMove.Up
            Down -> TvMove.Down
            Left -> TvMove.Left
            Right -> TvMove.Right
            else -> null
        }
}

object TvKeys {
    /**
     * Java has no key codes for the media keys of Linux: they arrive as "undefined" with the X11 key code in the raw code. These are the codes of evdev
     * plus 8, which every current X server and XWayland uses (evdev 164 Play/Pause, 163 Next, 165 Previous, 166 Stop, 168 Rewind, 208 FastForward,
     * 158 Back, 139 Menu).
     *
     * X11 and XWayland key codes are 8 bit (8..255), so the codes above 255 - KEY_OK (352), KEY_CHANNELUP (402) and KEY_CHANNELDOWN (403) - can never
     * arrive this way: a remote's OK comes as Enter and Page Up / Page Down stand in for the channel keys. A phone remote bridge can send them
     * directly (it has its own keys: see TvInput / NativeKeys); on X11 those three entries are only reached by a synthetic event.
     */
    private val x11 = mapOf(
        172L to TvKey.PlayPause, 215L to TvKey.Play, 208L to TvKey.Play, 209L to TvKey.Pause, 127L to TvKey.Pause, 174L to TvKey.Stop,
        171L to TvKey.Next, 173L to TvKey.Previous, 176L to TvKey.Rewind, 216L to TvKey.FastForward,
        166L to TvKey.Back, 135L to TvKey.Menu, 147L to TvKey.Menu,
        402L + 8 to TvKey.ChannelUp, 403L + 8 to TvKey.ChannelDown, 352L + 8 to TvKey.Ok,
    )

    fun of(key: Key, raw: Long = 0L): TvKey? = when (key) {
        Key.DirectionUp -> TvKey.Up
        Key.DirectionDown -> TvKey.Down
        Key.DirectionLeft -> TvKey.Left
        Key.DirectionRight -> TvKey.Right
        Key.Enter, Key.NumPadEnter, Key.DirectionCenter -> TvKey.Ok
        Key.Escape, Key.Back, Key.Backspace -> TvKey.Back
        Key.Menu -> TvKey.Menu
        Key.MediaPlayPause, Key.Spacebar -> TvKey.PlayPause
        Key.MediaPlay -> TvKey.Play
        Key.MediaPause -> TvKey.Pause
        Key.MediaStop -> TvKey.Stop
        Key.MediaNext, Key.MediaSkipForward -> TvKey.Next
        Key.MediaPrevious, Key.MediaSkipBackward -> TvKey.Previous
        Key.MediaRewind -> TvKey.Rewind
        Key.MediaFastForward -> TvKey.FastForward
        Key.PageUp, Key.ChannelUp -> TvKey.ChannelUp
        Key.PageDown, Key.ChannelDown -> TvKey.ChannelDown
        Key.VolumeUp -> TvKey.VolumeUp
        Key.VolumeDown -> TvKey.VolumeDown
        Key.VolumeMute -> TvKey.Mute
        else -> if (raw != 0L) x11[raw] else null
    }

    fun of(e: KeyEvent): TvKey? {
        if (e.isCtrlPressed || e.isAltPressed || e.isMetaPressed) return null
        return of(e.key) ?: rawCode(e).takeIf { it != 0L }?.let { of(Key.Unknown, it) }
    }

    /** What a keyboard typed with this key, null for a key that types nothing */
    fun text(e: KeyEvent): String? {
        if (e.type != KeyEventType.KeyDown || e.isCtrlPressed || e.isMetaPressed) return null
        val code = e.utf16CodePoint
        if (code < 0x20 || code == 0x7F || code == 0xFFFF || code in 0xE000..0xF8FF) return null
        return String(Character.toChars(code))
    }

    private val warnedRaw = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun warnRawOnce(reason: Throwable? = null) {
        if (warnedRaw.compareAndSet(false, true)) {
            runCatching {
                android.util.Log.w("TvKeys", "the raw X11 key codes of media keys cannot be read (java.desktop/java.awt.event is not open to the app: start with --add-opens=java.desktop/java.awt.event=ALL-UNNAMED); media keys without a Java key code are ignored" + (reason?.let { ": $it" } ?: ""))
            }
        }
    }

    private val rawField by lazy {
        val f = runCatching { java.awt.event.KeyEvent::class.java.getDeclaredField("rawCode").apply { isAccessible = true } }.onFailure { warnRawOnce(it) }.getOrNull()
        f
    }

    /** The X11 key code the X server put in an AWT key event (`KeyEvent.rawCode`), 0 when Java does not give it to us */
    internal fun rawCodeOf(native: java.awt.event.KeyEvent): Long {
        val f = rawField ?: return 0L
        return try {
            f.getLong(native)
        } catch (t: Throwable) {
            warnRawOnce(t)
            0L
        }
    }

    /** The TV key of an X11 / evdev key code (tests and the raw code path) */
    internal fun ofX11(raw: Long): TvKey? = x11[raw]

    internal fun rawCode(e: KeyEvent): Long {
        if (com.lagradost.desktop.DesktopPlatform.isWindows) return 0L
        val native = awtEvent(e) ?: return 0L
        return rawCodeOf(native)
    }

    internal fun awtEvent(e: KeyEvent): java.awt.event.KeyEvent? =
        runCatching { e.nativeKeyEvent.let { n -> n as? java.awt.event.KeyEvent ?: nativeOf(n) } }.getOrNull()

    /** Compose wraps the AWT event in a class of its own */
    private fun nativeOf(wrapped: Any): java.awt.event.KeyEvent? =
        wrapped.javaClass.methods.firstOrNull { it.name == "getNativeEvent" && it.parameterCount == 0 }?.invoke(wrapped) as? java.awt.event.KeyEvent
}

/** One press of a remote's key. [streak]: how many times this key came without a pause before (a held key counts up), 0 for a single press */
class TvPress(val key: TvKey, val streak: Int = 0)

/**
 * Turns key events into presses: counts how long a key is held, and tells a long OK from a short one.
 * A held key repeats as "down, down, down" on Windows and as "down, up, down, up" under X11, so both are read by their times.
 * For OK the hold is tracked explicitly between its down and its up: every further down without a release is a repeat of that hold,
 * also when the first repeat comes long after [REPEAT_GAP_MS] (Windows' first repeat delay is 250-660 ms). A hold that has been silent
 * for too long is taken as a lost release (focus loss, window switch) and the next down starts a new press.
 */
class TvPressReader(private val now: () -> Long = System::currentTimeMillis) {
    private var last: TvKey? = null
    private var lastAt = 0L
    private var streak = 0

    /** OK was pressed down and its release (or a lost-release timeout) has not ended that hold yet */
    private var okHeld = false
    /** First down of the current OK hold (kept across X11's release + press auto-repeat pairs) */
    private var okStartedAt = 0L
    /** Last OK event (down or up) of this hold, for the lost-release timeout */
    private var okLastAt = 0L
    /** True once an auto-repeat down (or an X11 repeat pair) was seen in this hold */
    private var okRepeated = false
    /** True once this hold's press (OK or Menu) has been handed out */
    private var okEmitted = false
    /** Whether this hold is read as a held-OK menu key (taken from the first down's longOk) */
    private var okLong = false
    /** When the last real OK release was seen, for X11's release-then-press auto-repeat debounce */
    private var lastOkUpAt = Long.MIN_VALUE

    /** An OK that has not been let go yet */
    val okPending: Boolean get() = okHeld

    /** Forgets an unfinished OK hold (another key was pressed, the window lost the focus): the next OK down is a fresh press. */
    fun clearOkHold() {
        okHeld = false
        okStartedAt = 0L
        okLastAt = 0L
        okRepeated = false
        okEmitted = false
        okLong = false
        lastOkUpAt = Long.MIN_VALUE
    }

    /**
     * True while an OK down is still part of its hold. A hold with no OK event for longer than the repeat window is a lost release:
     * it is forgotten here so the next OK down is a new press. Windows' first repeat arrives after up to 660 ms; once a repeat has been
     * seen the next repeats come every 30-50 ms, so the quiet limit is shorter then.
     */
    fun holdingOk(): Boolean = holdingOk(now())

    private fun holdingOk(t: Long): Boolean {
        if (!okHeld) return false
        val quiet = t - okLastAt
        val limit = if (okRepeated) REPEAT_IDLE_MS else FIRST_REPEAT_IDLE_MS
        if (quiet >= limit) {
            clearOkHold()
            return false
        }
        return true
    }

    /** The presses this event stands for: OK comes when it is let go ([longOk]: a page that has a menu for a held OK), everything else at once */
    fun read(key: TvKey, down: Boolean, longOk: Boolean): TvPress? {
        val t = now()
        if (key != TvKey.Ok) {
            if (down) {
                // a different key: an OK hold that never saw its release is over
                clearOkHold()
                streak = if (key == last && t - lastAt <= REPEAT_GAP_MS) streak + 1 else 0
                last = key
                lastAt = t
                return TvPress(key, streak)
            }
            return null
        }
        val held = holdingOk(t)
        if (!down) {
            // the release belongs to the press before it: it is read on the terms that press had (a layer may have changed under it)
            last = TvKey.Ok
            lastAt = t
            if (!held) return null
            okHeld = false
            okLastAt = t
            lastOkUpAt = t
            if (okLong && !okEmitted) {
                okEmitted = true
                return TvPress(if (t - okStartedAt >= LONG_MS) TvKey.Menu else TvKey.Ok)
            }
            return null
        }
        // a down while OK is held is an auto-repeat of that hold, whatever the gap (the first repeat of Windows comes after 250-660 ms)
        if (held) {
            okRepeated = true
            okLastAt = t
            last = TvKey.Ok
            lastAt = t
            lastOkUpAt = Long.MIN_VALUE
            if (okLong && !okEmitted && t - okStartedAt >= LONG_MS) {
                okEmitted = true
                return TvPress(TvKey.Menu)
            }
            return null
        }
        // X11 repeats a held key as release + press a few milliseconds apart: same hold, not a new press. A second real press (even a
        // fast double tap 60 ms after the release) comes later than this debounce and is a press of its own.
        val x11Repeat = last == TvKey.Ok && lastOkUpAt != Long.MIN_VALUE && t - lastOkUpAt <= X11_REPEAT_MS
        if (x11Repeat) {
            okHeld = true
            okRepeated = true
            okLastAt = t
            last = TvKey.Ok
            lastAt = t
            lastOkUpAt = Long.MIN_VALUE
            // a long-OK hold already delivered its short OK or Menu on the release before this repeat pair
            return null
        }
        // a brand new hold
        okHeld = true
        okStartedAt = t
        okLastAt = t
        okRepeated = false
        okEmitted = false
        okLong = longOk
        last = TvKey.Ok
        lastAt = t
        lastOkUpAt = Long.MIN_VALUE
        if (!longOk) {
            okEmitted = true
            return TvPress(TvKey.Ok)
        }
        return null
    }

    companion object {
        /** Repeats of a held key come every 30 to 50 ms, the first one after 250 to 660 ms (that gap is the first step of the streak, too) */
        const val REPEAT_GAP_MS = 180L
        const val LONG_MS = 350L
        /** An X11 auto-repeat pair (release then the next press of the held key) comes back within this many milliseconds (30-50 ms) */
        const val X11_REPEAT_MS = 35L
        /** Silence after a repeat has begun: no repeat for this long means its release was lost and a new down is a new press */
        const val REPEAT_IDLE_MS = 350L
        /** Silence before the first repeat: Windows' first repeat can come up to 660 ms after the down; after this quiet the release was lost */
        const val FIRST_REPEAT_IDLE_MS = 1_000L
    }
}
