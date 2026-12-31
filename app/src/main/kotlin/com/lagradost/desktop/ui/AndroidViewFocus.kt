package com.lagradost.desktop.ui

import android.view.View
import android.view.ViewGroup
import android.widget.AbsSpinner
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The focus of the Android views of an extension dialog (drawn by the runtime) in TV mode. With a remote, the buttons, check boxes and fields
 * of a dialog are moved by the same layout rules as the app's own controls: Left/Right to the nearest control on the same line, Up/Down to
 * the nearest one by position, and Left/Right from a full-width field or row to the buttons below it. The dialog's own decor is the panel:
 * nothing outside it is ever chosen.
 */
object AndroidViewFocus {
    private class Item(val view: View, val l: Float, val t: Float, val r: Float, val b: Float) {
        val cx: Float get() = (l + r) / 2f
        val cy: Float get() = (t + b) / 2f
        val w: Float get() = r - l
        val h: Float get() = b - t
    }

    private fun collect(root: View, out: ArrayList<View>) {
        if (root.getVisibility() != View.VISIBLE || !root.isEnabled()) return
        val control = when (root) {
            is AbsSpinner -> root.isFocusable()
            is ViewGroup -> root.isClickable() && root.isFocusable()
            else -> root.isFocusable()
        }
        if (control && root.getWidth() > 0 && root.getHeight() > 0) out.add(root)
        if (root is ViewGroup && root !is AbsSpinner && root.getDescendantFocusability() != ViewGroup.FOCUS_BLOCK_DESCENDANTS) {
            for (i in 0 until root.getChildCount()) root.getChildAt(i)?.let { collect(it, out) }
        }
    }

    /** The focusable views of a dialog decor, in tree order */
    fun focusableViews(root: View): List<View> {
        val out = ArrayList<View>()
        collect(root, out)
        return out
    }

    fun firstFocusable(root: View): View? = focusableViews(root).firstOrNull()

    private fun item(v: View): Item {
        val loc = IntArray(2)
        v.getLocationInWindow(loc)
        return Item(v, loc[0].toFloat(), loc[1].toFloat(), loc[0].toFloat() + v.getWidth(), loc[1].toFloat() + v.getHeight())
    }

    /** Moves the focus inside [decor]: direction 0 up, 1 down, 2 left, 3 right; false when the dialog has no focused view */
    fun move(decor: View, direction: Int): Boolean {
        val all = focusableViews(decor).map(::item)
        val cur = all.firstOrNull { it.view.isFocused() } ?: return false
        fun nested(a: Item, b: Item): Boolean {
            fun inside(x: Float, y: Float, i: Item) = x >= i.l && x <= i.r && y >= i.t && y <= i.b
            return inside(b.cx, b.cy, a) || inside(a.cx, a.cy, b)
        }
        val candidates = all.filter { it !== cur && !nested(cur, it) }
        if (candidates.isEmpty()) return true
        var minX = cur.l
        var maxX = cur.r
        for (c in all) { minX = min(minX, c.l); maxX = max(maxX, c.r) }
        val scopeW = (maxX - minX).coerceAtLeast(1f)
        fun sameLine(a: Item, b: Item): Boolean = (min(a.b, b.b) - max(a.t, b.t)) >= 0.5f * min(a.h, b.h)
        fun focus(target: Item?) {
            if (target != null) target.view.requestFocus()
        }
        return when (direction) {
            2, 3 -> {
                val right = direction == 3
                val side = candidates.filter { c ->
                    sameLine(cur, c) && if (right) c.cx > cur.cx + 1f && c.l >= cur.r - 4f else c.cx < cur.cx - 1f && c.r <= cur.l + 4f
                }
                val gap = { c: Item -> if (right) max(0f, c.l - cur.r) else max(0f, cur.l - c.r) }
                val best = side.minWithOrNull(compareBy<Item> { gap(it) }.thenBy { abs(it.cy - cur.cy) })
                if (best != null) { focus(best); return true }
                if (cur.w >= 0.72f * scopeW) {
                    // a full-width field or row: Left/Right reach the buttons below it (Left the first, Right the last)
                    val below = candidates.filter { it.t >= cur.b - 4f }
                    val target = if (right) below.maxByOrNull { it.cx } else below.minByOrNull { it.cx }
                    if (target != null) { focus(target); return true }
                }
                true
            }
            0, 1 -> {
                val down = direction == 1
                val side = candidates.filter { c ->
                    if (down) c.cy > cur.cy + 2f && c.t >= cur.t + 2f else c.cy < cur.cy - 2f && c.b <= cur.b - 2f
                }
                fun score(c: Item): Float {
                    val vGap = if (down) max(0f, c.t - cur.b) else max(0f, cur.t - c.b)
                    val dx = when {
                        cur.cx < c.l -> c.l - cur.cx
                        cur.cx > c.r -> cur.cx - c.r
                        else -> 0f
                    }
                    return vGap + dx * 2.2f
                }
                val best = side.minWithOrNull(compareBy<Item> { score(it) }.thenBy { abs(it.cx - cur.cx) }.thenBy { it.t })
                focus(best)
                true
            }
            else -> false
        }
    }

    /** The open Android dialog in front (the one the remote drives), null when none shows */
    fun topDialogDecor(): View? =
        DesktopUiHost.androidDialogs.lastOrNull { it.isShowing() }?.getWindow()?.getDecorView()
}
