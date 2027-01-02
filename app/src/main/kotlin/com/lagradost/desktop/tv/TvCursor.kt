package com.lagradost.desktop.tv

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** The directions a remote has */
enum class TvMove { Up, Down, Left, Right }

/**
 * One row of a TV page as the cursor sees it: its key, and the keys of what can be focused in it, in order.
 * Rows with the same [group] are the lines of one grid: moving between them keeps the column, any other move goes to where the row was left.
 * With [wrap] the row wraps around its own ends when moving left or right (the TV keyboard does this; other pages keep the edge for the page around them).
 */
class TvLine(
    val key: String,
    val items: List<String>,
    val group: String? = null,
    val first: String? = null,
    val placeholder: Boolean = false,
    val wrap: Boolean = false,
)

/**
 * Where the focus is on a TV page: a row, and an item in it. Not the toolkit's focus but plain state, because that can always say what has the focus: it is
 * by key, so a page that is left, loaded again or refreshed finds its place, and when the item is taken away its neighbour has the focus at once.
 *
 * What the user moved to is remembered apart from what can be shown at the moment ([sync]): rows that arrive one after another, or an empty page while
 * it loads, do not make it forget.
 */
class TvCursor {
    private class Place(val key: String, val index: Int, val placeholder: Boolean = false)

    private var lines by mutableStateOf<List<TvLine>>(emptyList())

    /** The row that has the focus now, null on an empty page */
    var row by mutableStateOf<String?>(null)
        private set

    /** The item each row has the focus on (or had, when it was left) */
    private val places = mutableStateMapOf<String, Place>()

    /** What the user went to last */
    private var wantedRow: String? = null
    private var wantedRowIndex = 0
    private val wanted = HashMap<String, Place>()

    val isEmpty: Boolean get() = row == null

    /** The focused item of the focused row */
    val item: String? get() = row?.let { places[it]?.key }

    fun itemOf(row: String): String? = places[row]?.key

    fun indexOf(row: String): Int = places[row]?.index ?: 0

    val rowIndex: Int get() = row?.let { r -> lines.indexOfFirst { it.key == r } }?.coerceAtLeast(0) ?: 0

    fun isAt(row: String, item: String): Boolean = this.row == row && places[row]?.key == item

    /** True once the user has moved on this page */
    val touched: Boolean get() = wantedRow != null

    /** The page's content changed: every row finds its item again, or the one nearest to where it was */
    fun sync(next: List<TvLine>) {
        val before = lines
        lines = next
        val shown = HashSet<String>(next.size)
        for (line in next) {
            if (line.items.isEmpty()) continue
            shown += line.key
            val want = wanted[line.key]?.takeUnless { it.placeholder && !line.placeholder }
            val now = places[line.key]
            val place = find(line, want) ?: (if (want == null) find(line, now?.takeIf { line.first == null || touched }) else null)
                ?: (want ?: now?.takeIf { line.first == null })?.let { at(line, it.index) }
                ?: at(line, line.first?.let(line.items::indexOf)?.coerceAtLeast(0) ?: 0)
            if (now == null || now.key != place.key || now.index != place.index) places[line.key] = place
        }
        places.keys.filter { it !in shown }.forEach { places.remove(it) }
        val wantRow = wantedRow
        row = when {
            shown.isEmpty() -> null
            wantRow != null && wantRow in shown -> wantRow
            // the row went away: the one that has its place now, else the last one
            wantRow != null -> {
                val old = before.indexOfFirst { it.key == wantRow }.let { if (it >= 0) it else wantedRowIndex }
                wantedRowIndex = old
                next.drop(old.coerceAtMost(next.size)).firstOrNull { it.key in shown }?.key ?: next.last { it.key in shown }.key
            }
            else -> next.first { it.key in shown }.key
        }
        if (wantRow != null) next.indexOfFirst { it.key == wantRow }.let { if (it >= 0) wantedRowIndex = it }
    }

    private fun find(line: TvLine, place: Place?): Place? {
        if (place == null) return null
        // where it was, most of the time: a list of a thousand is not searched for nothing
        if (line.items.getOrNull(place.index) == place.key) return place
        val i = line.items.indexOf(place.key)
        return if (i >= 0) Place(place.key, i, line.placeholder) else null
    }

    private fun at(line: TvLine, index: Int): Place = index.coerceIn(0, line.items.lastIndex).let { Place(line.items[it], it, line.placeholder) }

    /** Goes one step; false at the edge of the page (or of the row), where the page around it decides */
    fun move(direction: TvMove): Boolean {
        val at = lines.indexOfFirst { it.key == row }
        if (at < 0) return false
        val line = lines[at]
        return when (direction) {
            TvMove.Left -> step(line, -1)
            TvMove.Right -> step(line, 1)
            TvMove.Up -> to(line, lines.subList(0, at).lastOrNull { it.items.isNotEmpty() })
            TvMove.Down -> to(line, lines.subList(at + 1, lines.size).firstOrNull { it.items.isNotEmpty() })
        }
    }

    private fun step(line: TvLine, by: Int): Boolean {
        val count = line.items.size
        if (count == 0) return false
        val i = indexOf(line.key) + by
        if (i !in line.items.indices) {
            if (!line.wrap) return false
            // around the row's own ends, whatever its length (the keyboard's actions row has fewer keys than its letter rows)
            choose(line, Math.floorMod(i, count))
            return true
        }
        choose(line, i)
        return true
    }

    private fun to(from: TvLine, line: TvLine?): Boolean {
        if (line == null) return false
        val index = if (line.group != null && line.group == from.group) indexOf(from.key).coerceAtMost(line.items.lastIndex) else indexOf(line.key)
        choose(line, index)
        return true
    }

    private fun choose(line: TvLine, index: Int) {
        val place = at(line, index)
        places[line.key] = place
        wanted[line.key] = place
        wantedRow = line.key
        wantedRowIndex = lines.indexOf(line)
        row = line.key
    }

    /** Puts the focus on an item (a jump, a click). An item that is not there yet gets it when it arrives. */
    fun focus(row: String, item: String? = null) {
        val line = lines.firstOrNull { it.key == row }
        val index = if (item == null) indexOf(row) else line?.items?.indexOf(item) ?: -1
        if (line != null && index in line.items.indices) return choose(line, index)
        wantedRow = row
        wantedRowIndex = lines.indexOfFirst { it.key == row }.coerceAtLeast(0)
        if (item != null) wanted[row] = Place(item, 0)
    }

    /** Chooses the item of a row without going to that row */
    fun place(row: String, item: String) {
        val line = lines.firstOrNull { it.key == row }
        val i = line?.items?.indexOf(item) ?: -1
        val place = Place(item, i.coerceAtLeast(0), line?.placeholder == true)
        wanted[row] = place
        if (i >= 0) places[row] = place
    }

    /** Forgets where a row was (its content is another one now: a new season, a new search) */
    fun forget(row: String) {
        wanted.remove(row)
        places.remove(row)
    }

    /** The page starts over */
    fun reset() {
        wantedRow = null
        wantedRowIndex = 0
        wanted.clear()
        places.clear()
        row = null
        sync(lines)
    }
}
