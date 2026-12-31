package com.lagradost.desktop.ui.tv

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import com.lagradost.desktop.platform.WinChrome
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.tv.TvMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import java.awt.Point
import java.awt.Toolkit
import java.awt.image.BufferedImage

/** Keeps the window over the whole screen while TV mode is on, and gives the desktop window back when it is switched off */
@Composable
internal fun TvWindow() {
    val on = TvMode.active
    val was = remember { booleanArrayOf(false) }
    LaunchedEffect(on) {
        if (on) {
            was[0] = true
            // Windows: the borderless full screen belongs to the window procedure, which is installed a moment after the window shows
            var waited = 0
            while (!WinChrome.enabled && waited < 4_000) { delay(50); waited += 50 }
            AndroidRuntime.host.setFullscreen(true)
        } else if (was[0]) {
            was[0] = false
            AndroidRuntime.host.setFullscreen(false)
        }
    }
}

/** The pointer in TV mode: out of sight until a mouse really moves, and gone again a few seconds after it stops */
internal class TvPointerState {
    var visible by mutableStateOf(false)
        private set
    private var last: Offset? = null
    var movedAt = 0L
        private set

    /** A window that opens under a resting pointer also reports a "move": only another place counts */
    fun moved(position: Offset, now: Long) {
        val before = last
        last = position
        if (before == null || (before - position).getDistance() < 3f) return
        movedAt = now
        visible = true
    }

    fun hideIfIdle(now: Long): Boolean {
        if (now - movedAt >= IDLE_MS) visible = false
        return !visible
    }

    fun hide() { visible = false }

    companion object {
        const val IDLE_MS = 3_000L
    }
}

internal val TvPointer = TvPointerState()

private val hiddenPointer by lazy {
    PointerIcon(Toolkit.getDefaultToolkit().createCustomCursor(BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB), Point(0, 0), "tv-blank"))
}

/** For the root of a window: hides the pointer in TV mode (nothing in desktop mode) */
@Composable
internal fun Modifier.tvPointer(): Modifier {
    if (!TvMode.active) return this
    val visible = TvPointer.visible
    LaunchedEffect(visible) {
        while (visible && !TvPointer.hideIfIdle(System.currentTimeMillis())) delay(500)
    }
    return this
        .pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    val e = awaitPointerEvent(PointerEventPass.Initial)
                    if (e.type == PointerEventType.Move) e.changes.firstOrNull()?.let { TvPointer.moved(it.position, System.currentTimeMillis()) }
                }
            }
        }
        .then(if (visible) Modifier else Modifier.pointerHoverIcon(hiddenPointer, overrideDescendants = true))
}

/**
 * TV mode's link to the text fields of extension screens and dialogs (an extension's login form, drawn as Android views by the runtime):
 * OK opens the on-screen keyboard (one dot per character for a password field), the arrows leave the field, and the shared InputMode
 * learns about the focus so Back leaves the field first. Nothing is set while TV mode is off.
 */
@Composable
internal fun TvTextInputBridge() {
    val active = TvMode.active
    // the frame clock of the composition: withFrameNanos waits for a frame of this window (a plain coroutine scope has none and threw)
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    DisposableEffect(active) {
        if (!active) {
            com.lagradost.desktop.runtime.TouchMode.forceKeyboard = false
            return@DisposableEffect onDispose {}
        }
        com.lagradost.desktop.runtime.TouchMode.forceKeyboard = true
        com.lagradost.desktop.runtime.ui.TvTextInput.set(
            handler = { _, current, password, apply, restore ->
                TvOverlays.keyboard(
                    title = if (password) "Password" else "Type here", initial = current, password = password,
                    onDone = { text -> apply(text); scope.launch { androidx.compose.runtime.withFrameNanos { }; restore() } },
                    onCancel = { scope.launch { androidx.compose.runtime.withFrameNanos { }; restore() } },
                )
                true
            },
            focus = { token, focused -> com.lagradost.desktop.ui.fluent.InputMode.setTextInputFocused(token, focused) },
            direction = { dir ->
                if (!TvMode.active) false
                else com.lagradost.desktop.ui.AndroidViewFocus.topDialogDecor()?.let { decor -> com.lagradost.desktop.ui.AndroidViewFocus.move(decor, dir) } ?: false
            },
        )
        onDispose {
            com.lagradost.desktop.runtime.ui.TvTextInput.clear()
            com.lagradost.desktop.runtime.TouchMode.forceKeyboard = false
        }
    }
}
