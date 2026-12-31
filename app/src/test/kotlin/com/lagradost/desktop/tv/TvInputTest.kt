package com.lagradost.desktop.tv

import androidx.compose.ui.input.key.Key
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TvInputTest {
    private var time = 1_000L

    @Before fun setUp() = TvInput.resetForTest { time }
    @After fun tearDown() = TvInput.resetForTest()

    private fun press(key: TvKey, wait: Long = 1_000): Boolean {
        time += wait
        val used = TvInput.handle(key, null, false, down = true)
        time += 20
        TvInput.handle(key, null, false, down = false)
        return used
    }

    @Test
    fun theKeysOfARemote() {
        assertEquals(TvKey.Ok, TvKeys.of(Key.Enter))
        assertEquals(TvKey.Back, TvKeys.of(Key.Escape))
        assertEquals(TvKey.Back, TvKeys.of(Key.Back))
        assertEquals(TvKey.PlayPause, TvKeys.of(Key.MediaPlayPause))
        assertEquals(TvKey.Next, TvKeys.of(Key.MediaNext))
        assertEquals(TvKey.ChannelUp, TvKeys.of(Key.PageUp))
        assertNull(TvKeys.of(Key.A))
    }

    @Test
    fun theMediaKeysOfLinuxComeAsRawCodes() {
        assertEquals(TvKey.PlayPause, TvKeys.of(Key.Unknown, 172))
        assertEquals(TvKey.Next, TvKeys.of(Key.Unknown, 171))
        assertEquals(TvKey.Previous, TvKeys.of(Key.Unknown, 173))
        assertEquals(TvKey.Rewind, TvKeys.of(Key.Unknown, 176))
        assertEquals(TvKey.FastForward, TvKeys.of(Key.Unknown, 216))
        assertEquals(TvKey.Back, TvKeys.of(Key.Unknown, 166))
        assertNull(TvKeys.of(Key.Unknown, 12))
    }

    @Test
    fun theTopLayerGetsTheKeyAndPassesOnWhatItDoesNotUse() {
        val got = ArrayList<String>()
        TvInput.add(TvInput.Layer(TvInput.PAGE) { got += "page:${it.key}"; true })
        val remove = TvInput.add(TvInput.Layer(TvInput.MENU) { got += "menu:${it.key}"; it.key == TvKey.Back })
        press(TvKey.Back)
        press(TvKey.Down)
        remove()
        press(TvKey.Back)
        assertEquals(listOf("menu:Back", "menu:Down", "page:Down", "page:Back"), got)
    }

    @Test
    fun nothingGetsPastAModalLayer() {
        TvInput.add(TvInput.Layer(TvInput.PAGE) { error("the page is covered") })
        TvInput.add(TvInput.Layer(TvInput.MENU, modal = true) { false })
        assertTrue(press(TvKey.Down))
    }

    @Test
    fun aHeldArrowCountsUp() {
        val streaks = ArrayList<Int>()
        TvInput.add(TvInput.Layer(TvInput.PAGE) { streaks += it.streak; true })
        // Windows: down, down, down
        repeat(3) { time += 40; TvInput.handle(TvKey.Right, null, false, down = true) }
        time += 1_000
        // X11: down, up, down, up
        repeat(3) {
            time += 30; TvInput.handle(TvKey.Right, null, false, down = true)
            time += 5; TvInput.handle(TvKey.Right, null, false, down = false)
        }
        assertEquals(listOf(0, 1, 2, 0, 1, 2), streaks)
    }

    @Test
    fun aHeldOkPressesOnce() {
        var count = 0
        TvInput.add(TvInput.Layer(TvInput.PAGE) { if (it.key == TvKey.Ok) count++; true })
        repeat(10) { time += 40; TvInput.handle(TvKey.Ok, null, false, down = true) }
        TvInput.handle(TvKey.Ok, null, false, down = false)
        assertEquals(1, count)
        repeat(10) {
            time += 30; TvInput.handle(TvKey.Ok, null, false, down = true)
            time += 5; TvInput.handle(TvKey.Ok, null, false, down = false)
        }
        assertEquals(1, count, "still the same hold, as X11 reports it")
        press(TvKey.Ok)
        assertEquals(2, count)
    }

    @Test
    fun aLongOkIsTheMenuKeyWhereThePageHasOne() {
        val got = ArrayList<TvKey>()
        TvInput.add(TvInput.Layer(TvInput.PAGE, longOk = { true }) { got += it.key; true })
        press(TvKey.Ok)
        // Windows: repeats while it is held
        time += 1_000
        TvInput.handle(TvKey.Ok, null, false, down = true)
        repeat(20) { time += 40; TvInput.handle(TvKey.Ok, null, false, down = true) }
        TvInput.handle(TvKey.Ok, null, false, down = false)
        // X11: the first "up" comes with the first repeat
        time += 1_000
        TvInput.handle(TvKey.Ok, null, false, down = true)
        time += 600
        repeat(5) {
            TvInput.handle(TvKey.Ok, null, false, down = false)
            time += 2
            TvInput.handle(TvKey.Ok, null, false, down = true)
            time += 30
        }
        TvInput.handle(TvKey.Ok, null, false, down = false)
        assertEquals(listOf(TvKey.Ok, TvKey.Menu, TvKey.Menu), got)
    }

    @Test
    fun anOkWhoseReleaseWasLostIsPressedAgainWhenTimeHasPassed() {
        var count = 0
        TvInput.add(TvInput.Layer(TvInput.PAGE) { if (it.key == TvKey.Ok) count++; true })
        time += 1_000
        TvInput.handle(TvKey.Ok, null, false, down = true)   // the press; its release never arrives
        assertEquals(1, count)
        time += 12
        TvInput.handle(TvKey.Ok, null, false, down = true)   // a repeat while it is held: not a second press
        assertEquals(1, count)
        time += 400
        // much later: a new press (the release of the first was lost, a hold repeats every 30 to 50 ms)
        TvInput.handle(TvKey.Ok, null, false, down = true)
        assertEquals(2, count)
    }

    @Test
    fun theReleaseOfOkGoesBackToThePageWhileAModalLayerKeepsIt() {
        val page = TvInput.add(TvInput.Layer(TvInput.PAGE) { true })
        time += 1_000
        assertTrue(TvInput.handle(TvKey.Ok, null, false, down = true))
        assertFalse(TvInput.handle(TvKey.Ok, null, false, down = false), "the page does not keep the release of OK: a focused button of the app is pressed on it")
        page()
        TvInput.add(TvInput.Layer(TvInput.KEYBOARD, modal = true) { true })
        assertTrue(TvInput.handle(TvKey.Ok, null, false, down = true))
        time += 1_000
        assertTrue(TvInput.handle(TvKey.Ok, null, false, down = false), "a keyboard or a menu keeps the whole press")
    }

    @Test
    fun aLongOkIsAskedOfTheLayerThatWillHandleItNotOfTheShellAboveIt() {
        val got = ArrayList<String>()
        // the shell layer sits above the page and has no long OK of its own; the page wants a held OK as its Menu key
        TvInput.add(TvInput.Layer(TvInput.SHELL) { got += "shell:${it.key}"; false })
        TvInput.add(TvInput.Layer(TvInput.PAGE, longOk = { true }) {
            got += "page:${it.key}"
            it.key == TvKey.Menu || it.key == TvKey.Ok
        })
        time += 1_000
        TvInput.handle(TvKey.Ok, null, false, down = true)
        time += 400
        TvInput.handle(TvKey.Ok, null, false, down = true)   // held: the page's long OK makes it the Menu key
        time += 40
        TvInput.handle(TvKey.Ok, null, false, down = false)
        assertTrue("page:Menu" in got, "the held OK must reach the page as Menu, not be swallowed as a plain OK; got $got")
        assertTrue("page:Ok" !in got, "a held OK must not come to the page as a plain OK")
    }

    @Test
    fun aModalKeyboardAboveThePageKeepsItsOwnOkRule() {
        val got = ArrayList<String>()
        TvInput.add(TvInput.Layer(TvInput.PAGE, longOk = { true }) { got += "page:${it.key}"; true })
        TvInput.add(TvInput.Layer(TvInput.KEYBOARD, modal = true) { got += "keyboard:${it.key}"; true })
        time += 1_000
        TvInput.handle(TvKey.Ok, null, false, down = true)
        assertEquals(listOf("keyboard:Ok"), got, "over a keyboard a held OK still types one character when it is let go")
        time += 400
        TvInput.handle(TvKey.Ok, null, false, down = true)
        TvInput.handle(TvKey.Ok, null, false, down = false)
        assertEquals(listOf("keyboard:Ok", "keyboard:Ok"), got, "and never becomes the page's Menu")
    }

    @Test
    fun anOkThatClosedAModalLayerKeepsTheRestOfItsHold() {
        var pageOk = 0
        TvInput.add(TvInput.Layer(TvInput.PAGE) { if (it.key == TvKey.Ok) pageOk++; true })
        var remove: (() -> Unit)? = null
        // a modal layer like the TV keyboard: OK acts on the way down and closes the layer (Done)
        val keyboard = TvInput.Layer(TvInput.KEYBOARD, modal = true) { if (it.key == TvKey.Ok) { remove?.invoke(); true } else true }
        remove = TvInput.add(keyboard)
        time += 1_000
        assertTrue(TvInput.handle(TvKey.Ok, null, false, down = true), "the keyboard's Done takes the press")
        // the keyboard is gone; the remote still holds OK: its auto-repeat downs and its release are eaten, nothing reaches the page and no
        // text box with the focus back opens the keyboard again
        repeat(5) { time += 40; assertTrue(TvInput.handle(TvKey.Ok, null, false, down = true), "a repeat of the held OK is eaten") }
        assertTrue(TvInput.handle(TvKey.Ok, null, false, down = false), "the release of the held OK is eaten")
        assertEquals(0, pageOk, "the page must not get an OK from the hold on Done")
        // a new press after it was let go is a plain OK of the page (not a repeat of the hold: a moment has passed since the release)
        time += 100
        assertTrue(TvInput.handle(TvKey.Ok, null, false, down = true))
        TvInput.handle(TvKey.Ok, null, false, down = false)
        assertEquals(1, pageOk)
    }

    @Test
    fun afterAModalLayerClosedOnOkTheNextOkOnAPageWithAMenuIsAPlainOk() {
        // a page whose held OK opens a menu (a card row) under a modal layer that acts on the way down (a menu pick)
        val got = ArrayList<TvKey>()
        var pageLong = false
        TvInput.add(TvInput.Layer(TvInput.PAGE, longOk = { pageLong }) { got += it.key; true })
        var remove: (() -> Unit)? = null
        val menu = TvInput.Layer(TvInput.MENU, modal = true) { if (it.key == TvKey.Ok) { remove?.invoke(); true } else true }
        remove = TvInput.add(menu)
        time += 1_000
        assertTrue(TvInput.handle(TvKey.Ok, null, false, down = true), "the menu picks on the press")
        assertTrue(TvInput.handle(TvKey.Ok, null, false, down = false), "the release of the pick is eaten, the page does not get it")
        // the menu is gone; the page under it has a held-OK menu now
        pageLong = true
        time += 400
        assertTrue(TvInput.handle(TvKey.Ok, null, false, down = true))
        assertTrue(TvInput.handle(TvKey.Ok, null, false, down = false))
        assertEquals(listOf(TvKey.Ok), got, "a full OK press opens the card (Ok); it must not be taken for a held menu key on the way down")
    }

    @Test
    fun aDialogTakingTheKeysResetsTheReaderWhenTheyComeBack() {
        var count = 0
        TvInput.add(TvInput.Layer(TvInput.PAGE) { if (it.key == TvKey.Ok) count++; true })
        time += 1_000
        TvInput.handle(TvKey.Ok, null, false, down = true)   // OK pressed and still held when the dialog opens
        assertEquals(1, count)
        TvInput.pause()                                      // a dialog of the app took the keys; its release goes to the dialog
        time += 50
        TvInput.resume()                                     // the dialog closed
        time += 100
        TvInput.handle(TvKey.Ok, null, false, down = true)   // the first press after the dialog is a new press
        assertEquals(2, count)
        // a held arrow does not keep its streak across the dialog
        val streaks = ArrayList<Int>()
        TvInput.add(TvInput.Layer(TvInput.PAGE + 1) { streaks += it.streak; true })
        time += 1_000; TvInput.handle(TvKey.Right, null, false, down = true)
        time += 40; TvInput.handle(TvKey.Right, null, false, down = true)
        TvInput.pause(); TvInput.resume()
        time += 40; TvInput.handle(TvKey.Right, null, false, down = true)
        assertEquals(listOf(0, 1, 0), streaks)
    }

    @Test
    fun typedTextGoesToTheLayerThatTakesIt() {
        val typed = StringBuilder()
        TvInput.add(TvInput.Layer(TvInput.PAGE, onText = { typed.append(it); true }, onBackspace = { typed.isNotEmpty().also { if (it) typed.setLength(typed.length - 1) } }) { false })
        TvInput.handle(null, "a", false, down = true)
        TvInput.handle(TvKey.PlayPause, " ", false, down = true)
        TvInput.handle(null, "b", false, down = true)
        assertEquals("a b", typed.toString())
        assertTrue(TvInput.handle(TvKey.Back, null, true, down = true))
        assertEquals("a ", typed.toString())
        assertFalse(TvInput.handle(TvKey.Back, null, false, down = true), "Escape is not a backspace")
    }
}
