package com.lagradost.desktop.tv

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

import kotlin.test.assertNull
import kotlin.test.assertTrue

class TvKeyboardModelTest {
    @Test
    fun lettersAreTypedLowerAndUpperCaseWithShift() {
        val m = TvKeyboardModel()
        m.press("h"); m.press("i")
        assertEquals("hi", m.text)
        m.press(TvKeyboardKeys.SHIFT)
        assertTrue(m.shift)
        val pressed = m.press("A")
        assertEquals("hiA", m.text)
        assertEquals("A", pressed, "an upper-case key types the upper-case letter")
        m.press(TvKeyboardKeys.SHIFT)
        assertFalse(m.shift)
        m.press("b")
        assertEquals("hiAb", m.text)
    }

    @Test
    fun thePrimaryPageAlreadyHasThePunctuationOfAnAddress() {
        val keys = TvKeyboardKeys.letters.flatten()
        for (c in listOf(".", "/", ":", "@")) {
            assertTrue(c in keys, "expected '$c' on the primary page")
        }
    }

    @Test
    fun theSymbolsPageHasThePunctuationOfAServerUrl() {
        val keys = TvKeyboardKeys.symbols.flatten()
        for (c in listOf(":", "/", "?", "=", "&", ".", "-", "_", "@", "#", "%", "+", "~")) {
            assertTrue(c in keys, "expected '$c' on the symbols page")
        }
        val m = TvKeyboardModel()
        assertNull(m.press(TvKeyboardKeys.SYMBOLS), "the symbols key only changes the page")
        assertTrue(m.symbols)
        assertEquals("ABC", m.label(TvKeyboardKeys.SYMBOLS, "Done"))
        assertNull(m.press(TvKeyboardKeys.SYMBOLS))
        assertFalse(m.symbols)
        assertEquals("#+=", m.label(TvKeyboardKeys.SYMBOLS, "Done"))
    }

    @Test
    fun anXtreamServerUrlFromAUsernameAndAPasswordCanBeTypedWithTheKeys() {
        val wanted = "https://iptv.example.com:8080/get.php?username=alice_01&password=S3cret!&type=m3u_plus&output=ts"
        val m = TvKeyboardModel()
        val pressed = m.typeWithKeys(wanted)
        assertEquals(wanted, m.text, "the keys pressed must spell the address exactly")
        assertTrue(pressed.size >= wanted.length, "every character is a key press")
        // the page was only changed to type what is not on the primary page: the address is typed with few page changes
        val pageChanges = pressed.count { it == TvKeyboardKeys.SYMBOLS || it == TvKeyboardKeys.SHIFT }
        assertTrue(pageChanges <= 30, "expected few page changes, was $pageChanges")
    }

    @Test
    fun aPasswordIsShownAsOneDotPerCharacter() {
        val m = TvKeyboardModel()
        m.typeWithKeys("S3cret!Pass")
        assertEquals("S3cret!Pass", m.text)
        val shown = m.display(password = true)
        assertEquals("•".repeat(11), shown)
        assertFalse(shown.contains("S3cret"))
        assertFalse(shown.contains("Pass"))
        assertEquals("S3cret!Pass", m.display(password = false), "a plain field shows what was typed")
    }

    @Test
    fun deleteAndClearChangeTheText() {
        val m = TvKeyboardModel("abc")
        m.press(TvKeyboardKeys.BACKSPACE)
        assertEquals("ab", m.text)
        m.press(TvKeyboardKeys.CLEAR)
        assertEquals("", m.text)
        assertNull(m.press(TvKeyboardKeys.BACKSPACE), "delete on an empty text does nothing")
        m.type("hardware")
        m.backspace()
        assertEquals("hardwar", m.text)
        assertEquals("•••••••", m.display(password = true))
    }

    @Test
    fun theRowsAreACursorGridAndTheActionsARow() {
        val m = TvKeyboardModel()
        val lines = m.lines()
        assertEquals(5, lines.size)
        for (i in 0..3) {
            assertEquals("k$i", lines[i].key)
            assertEquals("keys", lines[i].group, "the key rows are one grid: moving up and down keeps the column")
            assertEquals(10, lines[i].items.size)
        }
        assertEquals("actions", lines[4].key)
        assertNull(lines[4].group)
        assertEquals(TvKeyboardKeys.actions, lines[4].items)
        val shifted = TvKeyboardModel().apply { press(TvKeyboardKeys.SHIFT) }.rows
        assertEquals("Q", shifted[1][0])
        assertEquals(":", shifted[3][9], "the punctuation of the primary page is the same in upper case")
    }

    @Test
    fun horizontalMovesWrapOnEveryKeyboardRowOfEveryPage() {
        val m = TvKeyboardModel()
        fun checkPage(page: String) {
            val lines = m.lines()
            val c = TvCursor().apply { sync(lines) }
            for (line in lines) {
                assertTrue(line.wrap, "$page ${line.key}: a keyboard row wraps")
                assertTrue(line.items.size >= 2, "$page ${line.key}: has a neighbour on each side")
                val first = line.items.first()
                val last = line.items.last()
                c.focus(line.key, first)
                assertEquals(first, c.item)
                assertTrue(c.move(TvMove.Left), "$page ${line.key}: Left on the first key wraps")
                assertEquals(last, c.item, "$page ${line.key}: Left on the first key lands on the last key of the same row")
                assertEquals(line.key, c.row)
                assertTrue(c.move(TvMove.Right), "$page ${line.key}: Right on the last key wraps")
                assertEquals(first, c.item, "$page ${line.key}: Right on the last key lands on the first key of the same row")
                // moving left from the rightmost key always steps to its neighbour before wrapping
                c.focus(line.key, last)
                assertTrue(c.move(TvMove.Left), "$page ${line.key}: Left on the last key moves")
                assertEquals(line.items[line.items.size - 2], c.item, "$page ${line.key}: Left on the rightmost key lands on the key before it")
                assertTrue(c.move(TvMove.Right))
                assertEquals(last, c.item)
                assertTrue(c.move(TvMove.Right))
                assertEquals(first, c.item)
                assertEquals(line.key, c.row, "$page ${line.key}: wrapping keeps the focus on its row")
            }
        }
        checkPage("lower-case letters")
        m.press(TvKeyboardKeys.SHIFT)
        assertTrue(m.shift)
        checkPage("upper-case letters")
        m.press(TvKeyboardKeys.SYMBOLS)
        assertTrue(m.symbols)
        checkPage("symbols")
    }

    @Test
    fun theShorterActionRowWrapsOverItsOwnSevenKeys() {
        val m = TvKeyboardModel()
        val lines = m.lines()
        val actions = lines.last()
        assertEquals("actions", actions.key)
        assertEquals(TvKeyboardKeys.actions, actions.items)
        assertEquals(7, actions.items.size, "the action row has fewer keys than the ten-key rows")
        assertTrue(actions.wrap)
        val c = TvCursor().apply { sync(lines) }
        c.focus("k3", "z")
        assertTrue(c.move(TvMove.Down))
        assertEquals("actions", c.row)
        assertEquals(TvKeyboardKeys.SHIFT, c.item)
        assertTrue(c.move(TvMove.Left))
        assertEquals(TvKeyboardKeys.DONE, c.item, "Left from Shift wraps to Done, the seventh key")
        assertTrue(c.move(TvMove.Left))
        assertEquals(TvKeyboardKeys.CANCEL, c.item, "Left from the rightmost key Done moves to Cancel")
        assertTrue(c.move(TvMove.Right))
        assertEquals(TvKeyboardKeys.DONE, c.item)
        assertTrue(c.move(TvMove.Right))
        assertEquals(TvKeyboardKeys.SHIFT, c.item, "Right from Done wraps to Shift")
        // Space is wider on the screen, still one key between Symbols and Delete
        c.focus("actions", TvKeyboardKeys.SPACE)
        assertTrue(c.move(TvMove.Left))
        assertEquals(TvKeyboardKeys.SYMBOLS, c.item)
        assertTrue(c.move(TvMove.Right))
        assertEquals(TvKeyboardKeys.SPACE, c.item)
        assertTrue(c.move(TvMove.Right))
        assertEquals(TvKeyboardKeys.BACKSPACE, c.item)
        // Up leaves the action row where it was, also from its shorter end
        c.focus("actions", TvKeyboardKeys.DONE)
        assertTrue(c.move(TvMove.Up))
        assertEquals("k3", c.row)
        assertTrue(c.move(TvMove.Down))
        assertEquals("actions", c.row)
        assertEquals(TvKeyboardKeys.DONE, c.item)
    }

    @Test
    fun wrappingIsOptInPerRowAndUsesItsActualLength() {
        assertTrue(TvKeyboardModel().lines().all { it.wrap })
        val short = TvLine("short", listOf("a", "b", "c"), wrap = true)
        val c = TvCursor().apply { sync(listOf(short)) }
        assertTrue(c.move(TvMove.Left)); assertEquals("c", c.item)
        assertTrue(c.move(TvMove.Left)); assertEquals("b", c.item, "Left from the rightmost key moves to its neighbour, not back to the end")
        assertTrue(c.move(TvMove.Right)); assertEquals("c", c.item)
        assertTrue(c.move(TvMove.Right)); assertEquals("a", c.item)
        // a row that does not ask for it keeps the edge for the page around it
        val edge = TvCursor().apply { sync(listOf(TvLine("nav", listOf("a", "b", "c")))) }
        assertFalse(edge.move(TvMove.Left), "the keyboard wrap is not a global cursor wrap")
        assertEquals("a", edge.item)
        assertTrue(edge.move(TvMove.Right)); assertTrue(edge.move(TvMove.Right))
        assertFalse(edge.move(TvMove.Right), "a plain TV row still stops at its last key")
        assertEquals("c", edge.item)
    }

    @Test
    fun theLabelsOfTheKeysSayWhatTheyDo() {
        val m = TvKeyboardModel()
        assertEquals("Shift", m.label(TvKeyboardKeys.SHIFT, "Search"))
        assertEquals("#+=", m.label(TvKeyboardKeys.SYMBOLS, "Search"))
        assertEquals("Delete", m.label(TvKeyboardKeys.BACKSPACE, "Search"))
        assertEquals("Space", m.label(TvKeyboardKeys.SPACE, "Search"))
        assertEquals("Cancel", m.label(TvKeyboardKeys.CANCEL, "Search"))
        assertEquals("Search", m.label(TvKeyboardKeys.DONE, "Search"))
        assertEquals("q", m.label("q", "Search"))
        m.press(TvKeyboardKeys.SHIFT)
        assertEquals("abc", m.label(TvKeyboardKeys.SHIFT, "Search"))
        assertEquals("Q", m.label("Q", "Search"))
        m.press(TvKeyboardKeys.SYMBOLS)
        assertEquals("?", m.label("?", "Search"))
        assertEquals("Shift", m.label(TvKeyboardKeys.SHIFT, "Search"))
    }
}
