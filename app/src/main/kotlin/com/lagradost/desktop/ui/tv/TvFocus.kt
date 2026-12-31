package com.lagradost.desktop.ui.tv

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** The panel a control belongs to: directional focus never leaves it (a dialog, the setup wizard, the IPTV panel) */
internal val LocalTvFocusScope = compositionLocalOf<Any> { TvFocus.DEFAULT_SCOPE }

/** Controls of one footer row (Skip / Back / Next of a panel): Left/Right from a full-width row of the panel go to them */
internal val LocalTvFocusGroup = compositionLocalOf<String?> { null }

/**
 * A scrollable area for TvFocus. Controls inside it ([LocalTvScrollArea]) are looked for first when moving along its axis: if the next
 * control in that direction is not visible yet (a LazyColumn has not composed the row, or it is clipped out of the viewport) the area is
 * scrolled, its layout awaited and the search runs again; only when it cannot scroll further does the focus leave the area (to a footer
 * button below a list, say).
 */
internal class TvScrollArea(
    private val parent: TvScrollArea?,
    val vertical: Boolean,
    private val canForward: () -> Boolean,
    private val canBackward: () -> Boolean,
    private val scrollBy: suspend (Float) -> Unit,
    private val step: (TvScrollArea) -> Float,
) {
    /** The visible part of the area in window coordinates (set by [Modifier.tvScrollArea]) */
    var viewport: Rect? = null

    fun canScroll(forward: Boolean): Boolean = runCatching { if (forward) canForward() else canBackward() }.getOrDefault(false)

    /** Scrolls about one row (or a third of the visible height) towards [forward]; the caller waits for the layout and looks again */
    suspend fun scroll(forward: Boolean) {
        val delta = step(this).coerceAtLeast(1f)
        scrollBy(if (forward) delta else -delta)
    }

    /** True when [area] is this area or lies inside it (nested scrollables: a control inside a list inside another list) */
    fun isInside(area: TvScrollArea?): Boolean {
        var a = area
        while (a != null) {
            if (a === this) return true
            a = a.parent
        }
        return false
    }

    /** The nearest area in the chain that scrolls along [dir] (vertical for Up/Down, horizontal for Left/Right), null when none does */
    fun along(dir: TvMove): TvScrollArea? {
        val wantVertical = dir == TvMove.Up || dir == TvMove.Down
        var a: TvScrollArea? = this
        while (a != null) {
            if (a.vertical == wantVertical) return a
            a = a.parent
        }
        return null
    }
}

/** The scroll area a control lives in (nested areas point at their parent area); null outside any scrollable list */
internal val LocalTvScrollArea = compositionLocalOf<TvScrollArea?> { null }

/** Records the visible bounds of a scroll container for [area]: put it on the container next to its state, then provide [area] around it */
internal fun Modifier.tvScrollArea(area: TvScrollArea): Modifier = this.onGloballyPositioned { area.viewport = it.boundsInWindow() }

/** A scroll area for a LazyColumn ([vertical]) or LazyRow: one step is about the size of its first visible row */
@Composable
internal fun rememberTvLazyScrollArea(state: LazyListState, vertical: Boolean = true): TvScrollArea {
    val parent = LocalTvScrollArea.current
    return remember(state, vertical, parent) {
        TvScrollArea(
            parent = parent, vertical = vertical,
            canForward = { state.canScrollForward }, canBackward = { state.canScrollBackward },
            scrollBy = { delta -> state.scrollBy(delta) },
            step = { _ -> state.layoutInfo.visibleItemsInfo.firstOrNull()?.size?.toFloat() ?: 80f },
        )
    }
}

/** A scroll area for a Column/Row with verticalScroll/horizontalScroll ([vertical]): one step is about a third of the visible height */
@Composable
internal fun rememberTvScrollArea(state: ScrollState, vertical: Boolean = true): TvScrollArea {
    val parent = LocalTvScrollArea.current
    return remember(state, vertical, parent) {
        TvScrollArea(
            parent = parent, vertical = vertical,
            canForward = { state.canScrollForward }, canBackward = { state.canScrollBackward },
            scrollBy = { delta -> state.scrollBy(delta) },
            step = { area -> ((if (vertical) area.viewport?.height else area.viewport?.width) ?: 240f) * 0.35f },
        )
    }
}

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
        /** The scroll area this control lives in (nearest first through its parents), null outside any scrollable list */
        internal var scroll: TvScrollArea? = null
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

    // The follow-up of a scroll (moving the focus once the list has been laid out again): one at a time, dropped by the next direction
    private val scrollScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var scrollJob: Job? = null
    private var scrollToken = 0

    /** The live controls of a panel with their visible bounds, as one string: changes once a scroll has placed them anew */
    private fun layoutSignature(scope: Any): String = synchronized(nodes) {
        nodes.filter { it.scope == scope && it.enabled && it.bounds != null && !it.bounds!!.isEmpty }
            .sortedBy { it.order }
            .joinToString("|") { "${it.order}:${it.bounds}" }
    }

    private fun focus(target: Node?): Boolean {
        if (target == null) return true
        InputMode.keyboard = true
        target.requester?.let { runCatching { it.requestFocus() } }
        return true
    }

    /** Moves the real focus one step in [dir]; false when nothing registered has the focus */
    fun move(dir: TvMove): Boolean {
        val override = moveOverride
        if (override != null) {
            val taken = override(dir)
            if (taken == true) return true
        }
        // a new direction from the remote drops the follow-up of a scroll that was still under way (held keys each start their own step)
        scrollToken++
        scrollJob?.cancel()
        scrollJob = null
        return moveFrom(dir, allowScroll = true)
    }

    /**
     * One step: the nearest control of the same panel in [dir], by the real layout; only controls with visible (non-empty) bounds are
     * seen, so a control a list has not laid out yet cannot be picked. For a control inside a scrollable area the controls of that area
     * come first: when none is visible that way the area is scrolled and the search runs again after its layout ([requestScroll]); only
     * when it cannot scroll further (or a scroll changed nothing) does the move leave the area, for example to a footer button below.
     */
    private fun moveFrom(dir: TvMove, allowScroll: Boolean): Boolean {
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
        fun sameLine(a: Rect, b: Rect): Boolean {
            val overlap = min(a.bottom, b.bottom) - max(a.top, b.top)
            return overlap >= 0.5f * min(a.height, b.height)
        }
        fun horizontalGap(a: Rect, b: Rect): Float = if (b.right <= a.left) a.left - b.right else max(0f, a.left - b.right)

        /** The best control of [list] in [dir] from [curB] by geometry; null when none lies that way */
        fun pick(list: List<Node>): Node? = when (dir) {
            TvMove.Left, TvMove.Right -> {
                val side = list.filter { c ->
                    val b = c.bounds!!
                    sameLine(curB, b) && if (dir == TvMove.Right) b.center.x > curB.center.x + 1f && b.left >= curB.right - 4f
                    else b.center.x < curB.center.x - 1f && b.right <= curB.left + 4f
                }
                side.minWithOrNull(compareBy<Node> { horizontalGap(curB, it.bounds!!) }.thenBy { abs(it.bounds!!.center.y - curB.center.y) })
            }
            TvMove.Up, TvMove.Down -> {
                val down = dir == TvMove.Down
                val side = list.filter { c ->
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
                side.minWithOrNull(compareBy<Node> { score(it) }.thenBy { abs(it.bounds!!.center.x - curB.center.x) }.thenBy { it.bounds!!.top })
            }
        }

        // a control in a scrollable area: the controls inside that area come first along the area's own direction
        val area = cur.scroll?.along(dir)
        if (area != null) {
            val bestInside = pick(candidates.filter { area.isInside(it.scroll) })
            if (bestInside != null) return focus(bestInside)
            if (area.canScroll(dir == TvMove.Down || dir == TvMove.Right)) {
                if (allowScroll) {
                    requestScroll(area, dir, cur.scope)
                    return true
                }
            }
        }
        val best = pick(candidates)
        val down = dir == TvMove.Down
        // a full-width list row has nothing beside it: Left/Right go to the footer row (Left to its first button, Right to its last)
        if ((dir == TvMove.Left || dir == TvMove.Right) && curB.width >= 0.72f * scopeW) {
            val footer = candidates.filter { it.group == FOOTER && it.bounds!!.top >= curB.bottom - 4f }
            val target = if (dir == TvMove.Right) footer.maxByOrNull { it.bounds!!.center.x } else footer.minByOrNull { it.bounds!!.center.x }
            if (target != null) return focus(target)
        }
        if (best != null) {
            // Down from a full-width list row lands on the main button of the footer (Skip / Back / Next: the last one) when no other row of the list is below it
            if (best.group == FOOTER && down && curB.width >= 0.72f * scopeW) {
                val main = candidates.filter { it.group == FOOTER }.maxByOrNull { it.bounds!!.center.x }
                if (main != null) return focus(main)
            }
            return focus(best)
        }
        return true
    }

    /**
     * Scrolls [area] one step towards [dir], waits until its layout has placed the controls anew (a few frames at most, bounded) and
     * then looks for the next control again. If the scroll moved nothing visible, the next search may not scroll again (the move leaves
     * the area). A newer directions drops this follow-up ([scrollToken]).
     */
    private fun requestScroll(area: TvScrollArea, dir: TvMove, scope: Any) {
        val token = scrollToken
        val forward = dir == TvMove.Down || dir == TvMove.Right
        scrollJob = scrollScope.launch {
            val before = layoutSignature(scope)
            runCatching { area.scroll(forward) }
            if (scrollToken != token) return@launch
            var waited = 0
            while (scrollToken == token && waited < SCROLL_LAYOUT_WAIT_MS) {
                delay(16)
                waited += 16
                if (layoutSignature(scope) != before) break
            }
            if (scrollToken != token) return@launch
            scrollJob = null
            val changed = layoutSignature(scope) != before
            // with a layout change another scroll may follow when the next control is still not visible; without one, leave the area
            moveFrom(dir, allowScroll = changed)
        }
    }

    /** Puts the focus on the first control of [scope] (a dialog opening); false when the panel has no registered control. "First" is by place
     * on the screen (top line by the middle of each control, then left), not by the order the controls registered: the items of a LazyRow are
     * composed while it is measured, after the dialog's footer buttons, so the footer's Close was registered first and took the focus when
     * the profile picker opened. The middle of a control and not its top edge, because a button is taller than the text box beside it.
     */
    fun focusFirst(scope: Any): Boolean {
        // TV mode only: on the desktop the dialog's own focus trap takes the focus and InputMode stays as it always was, so Enter still
        // presses the main button instead of the first control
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

    /** How long the follow-up of a scroll waits for the list to lay its rows out again before it looks anyway */
    private const val SCROLL_LAYOUT_WAIT_MS = 480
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
    node.scroll = LocalTvScrollArea.current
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
