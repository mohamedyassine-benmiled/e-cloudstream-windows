package com.lagradost.desktop.tv

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TvCursorTest {
    private fun line(key: String, count: Int, group: String? = null) = TvLine(key, List(count) { "$key$it" }, group)
    private fun cursor(vararg lines: TvLine) = TvCursor().apply { sync(lines.toList()) }
    private fun TvCursor.go(vararg moves: TvMove) = moves.forEach { move(it) }

    @Test
    fun startsOnTheFirstItemOfTheFirstRowThatHasOne() {
        val c = cursor(line("empty", 0), line("a", 3))
        assertEquals("a", c.row)
        assertEquals("a0", c.item)
        assertFalse(c.touched)
    }

    @Test
    fun everyRowKeepsItsPlaceWhileTheFocusIsElsewhere() {
        val c = cursor(line("a", 9), line("b", 9), line("c", 2))
        c.go(TvMove.Right, TvMove.Right, TvMove.Right, TvMove.Down, TvMove.Right, TvMove.Down)
        assertEquals("c0", c.item)
        c.go(TvMove.Up)
        assertEquals("b1", c.item)
        c.go(TvMove.Up)
        assertEquals("a3", c.item)
    }

    @Test
    fun theLinesOfAGridKeepTheColumn() {
        val c = cursor(line("a", 5, "g"), line("b", 5, "g"), line("c", 2, "g"), line("d", 4))
        c.go(TvMove.Right, TvMove.Right, TvMove.Down)
        assertEquals("b2", c.item)
        c.go(TvMove.Down)
        assertEquals("c1", c.item, "a shorter last line: its last item")
        c.go(TvMove.Down)
        assertEquals("d0", c.item, "another row is not part of the grid")
    }

    @Test
    fun edgesAreLeftToThePage() {
        val c = cursor(line("a", 2))
        assertFalse(c.move(TvMove.Left))
        assertFalse(c.move(TvMove.Up))
        assertFalse(c.move(TvMove.Down))
        assertTrue(c.move(TvMove.Right))
        assertFalse(c.move(TvMove.Right))
        assertEquals("a1", c.item)
    }

    @Test
    fun emptyRowsAreSteppedOver() {
        val c = cursor(line("a", 2), line("b", 0), line("c", 2))
        assertTrue(c.move(TvMove.Down))
        assertEquals("c", c.row)
        assertTrue(c.move(TvMove.Up))
        assertEquals("a", c.row)
    }

    @Test
    fun aRefreshWithTheSameContentKeepsTheItem() {
        val c = cursor(line("a", 5), line("b", 5))
        c.go(TvMove.Down, TvMove.Right, TvMove.Right)
        // new items in front of it and a new row above
        c.sync(listOf(line("new", 3), line("a", 5), TvLine("b", listOf("x", "y") + List(5) { "b$it" })))
        assertEquals("b", c.row)
        assertEquals("b2", c.item)
        assertEquals(4, c.indexOf("b"))
    }

    @Test
    fun aPageThatIsEmptyWhileItLoadsFindsItsPlaceAgain() {
        val c = cursor(line("a", 5), line("b", 5))
        c.go(TvMove.Down, TvMove.Right, TvMove.Right)
        c.sync(emptyList())
        assertNull(c.row)
        assertNull(c.item)
        // the rows come back one after another
        c.sync(listOf(line("a", 5)))
        assertEquals("a", c.row)
        c.sync(listOf(line("a", 5), line("b", 5)))
        assertEquals("b2", c.item)
    }

    @Test
    fun theNeighbourTakesOverWhenAnItemIsRemoved() {
        val c = cursor(line("a", 4))
        c.go(TvMove.Right, TvMove.Right)
        c.sync(listOf(TvLine("a", listOf("a0", "a1", "a3"))))
        assertEquals("a3", c.item)
        c.sync(listOf(TvLine("a", listOf("a0"))))
        assertEquals("a0", c.item)
    }

    @Test
    fun theNextRowTakesOverWhenARowIsRemoved() {
        val c = cursor(line("a", 4), line("b", 4), line("c", 4))
        c.go(TvMove.Down)
        c.sync(listOf(line("a", 4), line("c", 4)))
        assertEquals("c", c.row)
        c.sync(listOf(line("a", 4)))
        assertEquals("a", c.row)
        assertEquals("a0", c.item)
    }

    @Test
    fun anUntouchedPageStaysAtItsTop() {
        val c = cursor(line("popular", 4))
        c.sync(listOf(line("continue", 2), line("popular", 4)))
        assertEquals("continue0", c.item)
    }

    @Test
    fun aRowCanNameWhereItStarts() {
        val c = TvCursor()
        c.sync(listOf(line("buttons", 2), TvLine("episodes", List(1200) { "e$it" }, first = "e640")))
        c.go(TvMove.Down)
        assertEquals("e640", c.item)
        c.go(TvMove.Right)
        // the page is composed again: the user's own place wins
        c.sync(listOf(line("buttons", 2), TvLine("episodes", List(1200) { "e$it" }, first = "e640")))
        assertEquals("e641", c.item)
    }

    @Test
    fun theStartOfARowFollowsUntilTheUserHasBeenThere() {
        val c = TvCursor()
        c.sync(listOf(line("buttons", 2), TvLine("episodes", List(50) { "e$it" })))
        c.go(TvMove.Right)
        c.sync(listOf(line("buttons", 2), TvLine("episodes", List(50) { "e$it" }, first = "e7")))
        assertEquals("buttons1", c.item)
        c.place("episodes", "e7")
        c.go(TvMove.Down)
        assertEquals("e7", c.item)
    }

    @Test
    fun aFocusForAnItemThatIsNotThereYetIsKept() {
        val c = cursor(line("buttons", 2))
        c.focus("episodes", "e30")
        assertEquals("buttons", c.row)
        c.sync(listOf(line("buttons", 2), TvLine("episodes", List(50) { "e$it" })))
        assertEquals("e30", c.item)
    }

    @Test
    fun aThousandItemsAreQuick() {
        val lines = listOf(line("buttons", 5), line("episodes", 5_000))
        val c = cursor(*lines.toTypedArray())
        c.go(TvMove.Down)
        val started = System.nanoTime()
        repeat(4_999) { assertTrue(c.move(TvMove.Right)) }
        repeat(200) { c.sync(lines) }
        assertEquals("episodes4999", c.item)
        assertTrue(System.nanoTime() - started < 2_000_000_000L)
    }
}
