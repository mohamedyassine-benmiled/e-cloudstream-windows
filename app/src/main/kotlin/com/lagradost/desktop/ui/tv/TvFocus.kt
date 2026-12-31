package com.lagradost.desktop.ui.tv

import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import com.lagradost.desktop.tv.TvMove
import com.lagradost.desktop.ui.fluent.InputMode
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** The panel a control belongs to: directional focus never leaves it (a dialog, the setup wizard, the IPTV panel) */
internal val LocalTvFocusScope = compositionLocalOf<Any> { TvFocus.DEFAULT_SCOPE }

/** Controls of one footer row (Skip / Back / Next of a panel): Left/Right from a full-width row of the panel go to them */
internal val LocalTvFocusGroup = compositionLocalOf<String?> { null }

/**
 * Directional focus of the controls that use the toolkit's real focus in TV mode (the first-run wizard, the IPTV panel, the dialogs of the
 * app and the pickers). The remote's Left/Right move to the nearest control on the same visual line, and from a full-width list row to the
 * footer row when there is none; Up/Down move to the nearest control by position; nothing leaves the panel the focus is in; and the focused
 * control is scrolled into view. The focused control keeps its visible ring because the keys count as keyboard input.
 */
object TvFocus {
    val DEFAULT_SCOPE = Any()
    const val FOOTER = "footer"

    class Node internal constructor(val scope: Any, val group: String?) {
        var bounds: Rect? = null
        var focused: Boolean = false
        var enabled: Boolean = true
        var order: Int = 0
        var requester: FocusRequester? = null
    }

    private val nodes = ArrayList<Node>()
    private var nextOrder = 0

    /** Lets the page in front take a direction before the geometric move (the setup wizard's Up from the footer to the chosen language) */
    @Volatile
    var moveOverride: ((TvMove) -> Boolean?)? = null

    internal fun add(node: Node) {
        synchronized(nodes) {
            node.order = nextOrder++
            nodes.add(node)
        }
    }

    internal fun remove(node: Node) {
        synchronized(nodes) { nodes.remove(node) }
    }

    /** True when one of the registered controls has the real focus */
    fun hasFocus(): Boolean = synchronized(nodes) { nodes.any { it.focused } }

    /** The bounds of the focused control (tests and screenshots) */
    internal fun focusedBounds(): Rect? = synchronized(nodes) { nodes.firstOrNull { it.focused }?.bounds }

    /** The group of the focused control (TvFocus.FOOTER for a panel's footer buttons) */
    fun focusedGroup(): String? = synchronized(nodes) { nodes.firstOrNull { it.focused }?.group }

    private fun live(): List<Node> = synchronized(nodes) { nodes.filter { it.enabled && it.bounds != null && !it.bounds!!.isEmpty } }

    /** How many controls are registered (tests: none at all on the desktop) */
    internal fun sizeForTest(): Int = synchronized(nodes) { nodes.size }

    /** Moves the real focus one step in [dir]; false when nothing registered has the focus */
    fun move(dir: TvMove): Boolean {
        val override = moveOverride
        if (override != null) {
            val taken = override(dir)
            if (taken == true) return true
        }
        val all = live()
        val cur = all.firstOrNull { it.focused } ?: return false
        val curB = cur.bounds ?: return false
        val scopeNodes = all.filter { it.scope == cur.scope }
        if (scopeNodes.size <= 1) return true
        var minX = curB.left
        var maxX = curB.right
        for (n in scopeNodes) {
            val b = n.bounds ?: continue
            minX = min(minX, b.left)
            maxX = max(maxX, b.right)
        }
        val scopeW = (maxX - minX).coerceAtLeast(1f)

        fun nested(a: Rect, b: Rect): Boolean {
            val ac = Offset(a.center.x, a.center.y)
            val bc = Offset(b.center.x, b.center.y)
            return a.contains(bc) || b.contains(ac)
        }

        val candidates = scopeNodes.filter { it !== cur && !nested(curB, it.bounds!!) }
        fun focus(target: Node?): Boolean {
            if (target == null) return true
            InputMode.keyboard = true
            target.requester?.let { runCatching { it.requestFocus() } }
            return true
        }
        fun sameLine(a: Rect, b: Rect): Boolean {
            val overlap = min(a.bottom, b.bottom) - max(a.top, b.top)
            return overlap >= 0.5f * min(a.height, b.height)
        }
        fun horizontalGap(a: Rect, b: Rect): Float = if (b.left >= a.right) b.left - a.right else max(0f, a.left - b.right)

        when (dir) {
            TvMove.Left, TvMove.Right -> {
                val side = candidates.filter { c ->
                    val b = c.bounds!!
                    sameLine(curB, b) && if (dir == TvMove.Right) b.center.x > curB.center.x + 1f && b.left >= curB.right - 4f
                    else b.center.x < curB.center.x - 1f && b.right <= curB.left + 4f
                }
                val best = side.minWithOrNull(compareBy<Node> { horizontalGap(curB, it.bounds!!) }.thenBy { abs(it.bounds!!.center.y - curB.center.y) })
                if (best != null) return focus(best)
                // a full-width list row has nothing beside it: Left/Right go to the footer row (Left to its first button, Right to its last)
                val fullRow = curB.width >= 0.72f * scopeW
                if (fullRow) {
                    val footer = candidates.filter { it.group == FOOTER && it.bounds!!.top >= curB.bottom - 4f }
                    val target = if (dir == TvMove.Right) footer.maxByOrNull { it.bounds!!.center.x } else footer.minByOrNull { it.bounds!!.center.x }
                    if (target != null) return focus(target)
                }
                return true
            }
            TvMove.Up, TvMove.Down -> {
                val down = dir == TvMove.Down
                val side = candidates.filter { c ->
                    val b = c.bounds!!
                    if (down) b.center.y > curB.center.y + 2f && b.top >= curB.top + 2f else b.center.y < curB.center.y - 2f && b.bottom <= curB.bottom - 2f
                }
                fun score(c: Node): Float {
                    val b = c.bounds!!
                    val vGap = if (down) max(0f, b.top - curB.bottom) else max(0f, curB.top - b.bottom)
                    val dx = when {
                        curB.center.x < b.left -> b.left - curB.center.x
                        curB.center.x > b.right -> curB.center.x - b.right
                        else -> 0f
                    }
                    return vGap + dx * 2.2f
                }
                val best = side.minWithOrNull(compareBy<Node> { score(it) }.thenBy { abs(it.bounds!!.center.x - curB.center.x) }.thenBy { it.bounds!!.top })
                // Down from a full-width list row lands on the main button of the footer (Skip / Back / Next: the last one) when no other
                // row of the list is below it
                if (best != null && best.group == FOOTER && down && curB.width >= 0.72f * scopeW) {
                    val footer = side.filter { it.group == FOOTER }
                    val main = footer.maxByOrNull { it.bounds!!.center.x }
                    if (main != null) return focus(main)
                }
                if (best != null) return focus(best)
                return true
            }
        }
    }

    /**
     * Puts the focus on the first control of [scope] (a dialog opening); false when the panel has no registered control. "First" is by place
     * on the screen (top line by the middle of each control, then left), not by the order the controls registered: the items of a LazyRow are
     * composed while it is measured, after the dialog's footer buttons, so the footer's Close was registered first and took the focus when
     * the profile picker opened. The middle of a control and not its top edge, because a button is taller than the text box beside it.
     */
    fun focusFirst(scope: Any): Boolean {
        // TV mode only: on the desktop the dialog's own focus trap takes the focus and InputMode stays as it always was, so Enter still
        // presses the main button instead of whatever the first control is
        if (!com.lagradost.desktop.tv.TvMode.active) return false
        val first = synchronized(nodes) {
            nodes.filter { it.scope == scope && it.enabled && it.requester != null }
                .minWithOrNull(
                    compareBy<Node> { it.bounds?.let { b -> Math.round(b.center.y / 8f) } ?: Int.MAX_VALUE }
                        .thenBy { it.bounds?.left ?: Float.MAX_VALUE }
                        .thenBy { it.order },
                )
        } ?: return false
        InputMode.keyboard = true
        return runCatching { first.requester!!.requestFocus() }.getOrDefault(false)
    }
}

/**
 * Registers a control of the real Compose focus with [TvFocus]. Put it before the focus target of the modifier chain (clickable / focusable /
 * BasicTextField): the focus requester and the focus listener attach to that target.
 */
@Composable
internal fun Modifier.tvFocusNode(enabled: Boolean = true, group: String? = null): Modifier {
    // TV mode only: on the desktop every clickable would otherwise register itself and track its position for nothing
    if (!com.lagradost.desktop.tv.TvMode.active) return this
    val scope = LocalTvFocusScope.current
    val localGroup = LocalTvFocusGroup.current
    val g = group ?: localGroup
    val requester = remember { FocusRequester() }
    val bring = remember { BringIntoViewRequester() }
    val coroutineScope = rememberCoroutineScope()
    val node = remember(scope, g) { TvFocus.Node(scope, g) }
    node.enabled = enabled
    SideEffect { node.requester = requester }
    DisposableEffect(node, enabled) {
        TvFocus.add(node)
        onDispose { TvFocus.remove(node) }
    }
    return this
        .focusRequester(requester)
        .onFocusChanged {
            node.focused = it.isFocused
            if (it.isFocused) coroutineScope.launch { runCatching { bring.bringIntoView() } }
        }
        .onGloballyPositioned { node.bounds = it.boundsInWindow() }
        .bringIntoViewRequester(bring)
}
