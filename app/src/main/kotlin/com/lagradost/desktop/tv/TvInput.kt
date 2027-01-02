package com.lagradost.desktop.tv

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type

/**
 * Who gets the remote's keys. The pages of TV mode do not depend on a focused control: what is on top (a menu, the keyboard, the player's controls, the
 * page) registers a [Layer], the highest one that wants a key has it. A key can therefore never fall into nothing because a control was taken away.
 */
object TvInput {
    /** From the bottom up */
    const val PAGE = 0
    const val SHELL = 5
    const val PLAYER = 10
    const val MENU = 20
    const val KEYBOARD = 30

    class Layer(
        val level: Int,
        /** a held OK is the Menu key here, so OK acts when it is let go */
        val longOk: () -> Boolean = { false },
        /** takes what a keyboard types (true: used) */
        val onText: ((String) -> Boolean)? = null,
        val onBackspace: (() -> Boolean)? = null,
        /** nothing below gets a key this layer did not use */
        val modal: Boolean = false,
        val onKey: (TvPress) -> Boolean,
    )

    private val layers = ArrayList<Layer>()
    private var clock: () -> Long = System::currentTimeMillis
    private var reader = TvPressReader(clock)
    private var paused = false
    private var swallowOwner: Layer? = null
    private var swallowedOkReleasedAt: Long? = null

    /**
     * Eats the rest of a held OK after a modal layer (the keyboard's Done, a menu) acted on its press and went away: the auto-repeat downs
     * and the release must not reach the page or the text box that took the focus back (which would open the keyboard again at once).
     * True: this OK event is the held one and has been eaten. Used by the key routing of a page without layers (the setup wizard).
     * The guard recovers when the reader's OK hold expires from inactivity, or at once on [focusLost].
     */
    fun swallowHeldOk(key: TvKey?, down: Boolean): Boolean {
        if (swallowOwner == null) return false
        if (key != TvKey.Ok) {
            if (down) {
                swallowOwner = null
                swallowedOkReleasedAt = null
                reader.clearOkHold()
            }
            return false
        }
        val now = clock()
        if (!down) {
            // the release of the hold that closed the modal layer is eaten; keep the guard for X11, which inserts a release before each
            // repeat press, until the next down tells us whether the hold really ended
            swallowedOkReleasedAt = now
            reader.read(TvKey.Ok, down = false, longOk = false)
            return true
        }
        val releasedAt = swallowedOkReleasedAt
        swallowedOkReleasedAt = null
        if (releasedAt != null) {
            if (now - releasedAt > TvPressReader.X11_REPEAT_MS) {
                // a real release was seen and time passed: this is a fresh press
                swallowOwner = null
                return false
            }
            // X11 auto-repeat: release then press a moment later, still the same hold
            reader.read(TvKey.Ok, down = true, longOk = false)
            return true
        }
        // no release was seen since the modal layer acted. Without a release the down is a Windows auto-repeat of that hold, whatever the
        // gap (the first repeat can come 250-660 ms later); only when the reader's explicit hold has gone quiet for too long (release lost,
        // no focus loss event arrived) is this a fresh press.
        if (!reader.holdingOk()) {
            swallowOwner = null
            return false
        }
        reader.read(TvKey.Ok, down = true, longOk = false)
        return true
    }

    /**
     * The window lost the keyboard focus (or was minimised): keys still held will never send their release to us, so the reader and the
     * hold guard of a modal layer forget them. The first OK after coming back is a fresh press.
     */
    fun focusLost() {
        reader = TvPressReader(clock)
        swallowOwner = null
        swallowedOkReleasedAt = null
    }

    /**
     * Which layer's long OK counts: the first one from the top that has a long-OK action, down to the first modal layer (a keyboard, a menu,
     * the player): those keep the keys and their own rule decides. A non-modal shell layer above the page does not hide the page's long OK.
     */
    internal fun longOkFor(order: List<Layer>): Boolean {
        for (layer in order) {
            if (layer.longOk()) return true
            if (layer.modal) return false
        }
        return false
    }

    /**
     * Something of the app took the keys (a dialog, the PIN lock): a key held while it opened must not count as held when the keys come
     * back, and the first press after it opened starts a new streak.
     */
    fun pause() {
        if (!paused) {
            paused = true
            reader = TvPressReader(clock)
            swallowOwner = null
            swallowedOkReleasedAt = null
        }
    }

    /** The keys of TV mode are back (the dialog closed): the reader starts fresh */
    fun resume() {
        if (paused) {
            paused = false
            reader = TvPressReader(clock)
        }
    }

    fun add(layer: Layer): () -> Unit {
        layers.add(layer)
        return { layers.remove(layer) }
    }

    /** The top one first; of two on one level the one that came later */
    internal fun order(): List<Layer> = layers.withIndex().sortedWith(compareByDescending<IndexedValue<Layer>> { it.value.level }.thenByDescending { it.index }).map { it.value }

    /** True while something of TV mode's own (a menu, the keyboard) lies over the page and over the app's dialogs */
    fun coversFrom(level: Int): Boolean = layers.any { it.level >= level }

    /** A key event of the window. [from]: only layers of this level and above are asked (a dialog of the app lies over the page) */
    fun handle(e: KeyEvent, from: Int = PAGE): Boolean {
        if (e.type != KeyEventType.KeyDown && e.type != KeyEventType.KeyUp) return false
        val down = e.type == KeyEventType.KeyDown
        return handle(TvKeys.of(e), if (down) TvKeys.text(e) else null, e.key == Key.Backspace, down, from)
    }

    internal fun handle(key: TvKey?, text: String?, backspace: Boolean, down: Boolean, from: Int = PAGE): Boolean {
        val order = order().filter { it.level >= from }
        val ownerReadsDown = key == TvKey.Ok && down && order.any { it === swallowOwner }
        if (!ownerReadsDown && swallowHeldOk(key, down)) return true
        if (order.isEmpty()) return false
        if (down) for (layer in order) {
            if (backspace && layer.onBackspace?.invoke() == true) return true
            if (text != null && key != TvKey.Ok && layer.onText?.invoke(text) == true) return true
            if (layer.modal) break
        }
        if (key == null) return false
        val press = reader.read(key, down, longOkFor(order))
        if (press == null) {
            // a key going up, or a repeat of a held OK that is taken once: on the way down the layer had its say, a modal layer keeps the
            // whole press (keyboard, menu, player), while a page that does not take keys must let the release of OK reach the focused control
            // of the app (a button or switch is pressed when Enter is let go)
            return if (down) true else order.first().modal
        }
        for (layer in order) {
            if (layer.onKey(press)) {
                // an OK that acted on the way down in a modal layer (a keyboard's Done, a menu's pick) keeps the rest of its hold once the
                // layer is gone: the repeats and the release are eaten here instead of falling through to a text box that would open the
                // keyboard again (a non-modal page layer does not keep the release: a focused button of the app is pressed on it)
                if (down && key == TvKey.Ok && layer.modal) {
                    swallowOwner = layer
                    swallowedOkReleasedAt = null
                }
                return true
            }
            if (layer.modal) return true
        }
        return false
    }

    internal fun resetForTest(now: () -> Long = System::currentTimeMillis) {
        layers.clear()
        clock = now
        reader = TvPressReader(now)
        paused = false
        swallowOwner = null
        swallowedOkReleasedAt = null
    }
}

/** Registers a layer while it is composed; the callbacks may change with every composition */
@Composable
fun TvLayer(
    level: Int,
    enabled: Boolean = true,
    longOk: () -> Boolean = { false },
    onText: ((String) -> Boolean)? = null,
    onBackspace: (() -> Boolean)? = null,
    modal: Boolean = false,
    onKey: (TvPress) -> Boolean,
) {
    val key by rememberUpdatedState(onKey)
    val long by rememberUpdatedState(longOk)
    val text by rememberUpdatedState(onText)
    val backspace by rememberUpdatedState(onBackspace)
    val layer = remember(level, modal) {
        TvInput.Layer(level, { long() }, { text?.invoke(it) ?: false }, { backspace?.invoke() ?: false }, modal) { key(it) }
    }
    DisposableEffect(layer, enabled) {
        val remove = if (enabled) TvInput.add(layer) else null
        onDispose { remove?.invoke() }
    }
}
