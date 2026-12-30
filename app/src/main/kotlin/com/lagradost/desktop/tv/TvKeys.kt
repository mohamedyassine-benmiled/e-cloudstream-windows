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
 */
class TvPressReader(private val now: () -> Long = System::currentTimeMillis) {
    private var last: TvKey? = null
    private var lastAt = 0L
    private var streak = 0
    private var okAt = 0L
    private var okHandled = true
    private var longMode = false

    /** An OK that has not been let go yet */
    val okPending: Boolean get() = !okHandled

    /** The presses this event stands for: OK comes when it is let go ([longOk]: a page that has a menu for a held OK), everything else at once */
    fun read(key: TvKey, down: Boolean, longOk: Boolean): TvPress? {
        val t = now()
        if (key == TvKey.Ok) {
            // the release belongs to the press before it: it is read on the terms that press had (a layer may have changed under it)
            val long = if (down) longOk.also { longMode = longOk } else longMode
            return ok(down, long, t)
        }
        if (!down) return null
        streak = if (key == last && t - lastAt <= REPEAT_GAP_MS) streak + 1 else 0
        last = key
        lastAt = t
        return TvPress(key, streak)
    }

    private fun ok(down: Boolean, longOk: Boolean, t: Long): TvPress? {
        val repeating = last == TvKey.Ok && t - lastAt <= REPEAT_GAP_MS
        last = TvKey.Ok
        lastAt = t
        if (!longOk) {
            // at once, and one time only however long it is held
            if (!down) { okHandled = true; return null }
            // the release of the last press was never seen (the window lost the focus, a control went away) and time has passed since:
            // this is a new press, not a repeat of the old hold
            if (!okHandled && !repeating) okHandled = true
            val held = !okHandled || repeating
            okHandled = false
            return if (held) null else TvPress(TvKey.Ok)
        }
        if (down) {
            if (okHandled) {
                if (repeating) return null
                okHandled = false
                okAt = t
                return null
            }
            if (t - okAt < LONG_MS) return null
            okHandled = true
            return TvPress(TvKey.Menu)
        }
        if (okHandled) return null
        okHandled = true
        return TvPress(if (t - okAt >= LONG_MS) TvKey.Menu else TvKey.Ok)
    }

    companion object {
        /** Repeats of a held key come every 30 to 50 ms, the first one after 250 to 660 ms (that gap is the first step of the streak, too) */
        const val REPEAT_GAP_MS = 180L
        const val LONG_MS = 350L
    }
}
