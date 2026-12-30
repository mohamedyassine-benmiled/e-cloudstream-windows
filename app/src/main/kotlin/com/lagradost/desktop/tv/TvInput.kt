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
            if (layer.onKey(press)) return true
            if (layer.modal) return true
        }
        return false
    }

    internal fun resetForTest(now: () -> Long = System::currentTimeMillis) {
        layers.clear()
        clock = now
        reader = TvPressReader(now)
        paused = false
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
