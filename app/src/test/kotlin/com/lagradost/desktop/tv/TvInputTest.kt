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
        // two separate presses on the keyboard (each one released): each is a plain OK of the keyboard, never the page's Menu
        time += 1_000
        TvInput.handle(TvKey.Ok, null, false, down = true)
        assertEquals(listOf("keyboard:Ok"), got, "over a keyboard OK types on the press")
        assertTrue(TvInput.handle(TvKey.Ok, null, false, down = false), "the keyboard keeps the release of its OK")
        time += 400
        TvInput.handle(TvKey.Ok, null, false, down = true)
        TvInput.handle(TvKey.Ok, null, false, down = false)
        assertEquals(listOf("keyboard:Ok", "keyboard:Ok"), got, "a second real press of the keyboard is Ok again and never becomes the page's Menu")
    }

    @Test
    fun aDelayedFirstRepeatOnAKeyboardDoesNotTypeTwice() {
        val got = ArrayList<String>()
        TvInput.add(TvInput.Layer(TvInput.KEYBOARD, modal = true) { got += "keyboard:${it.key}"; true })
        time += 1_000
        assertTrue(TvInput.handle(TvKey.Ok, null, false, down = true))
        assertEquals(1, got.size, "the first down types once on the keyboard")
        // a Windows auto-repeat starts after the system's repeat delay (250-660 ms), past REPEAT_GAP_MS, without any release in between
        time += 500
        assertTrue(TvInput.handle(TvKey.Ok, null, false, down = true), "the delayed first repeat is still taken as the same hold")
        assertEquals(1, got.size, "the delayed first repeat must not type a second character")
        repeat(6) {
            time += 40
            assertTrue(TvInput.handle(TvKey.Ok, null, false, down = true), "a further repeat is the same hold")
        }
        assertEquals(1, got.size, "while OK is held the keyboard types only once")
        assertTrue(TvInput.handle(TvKey.Ok, null, false, down = false), "the release ends the hold")
        assertEquals(1, got.size)
        time += 100
        TvInput.handle(TvKey.Ok, null, false, down = true)
        TvInput.handle(TvKey.Ok, null, false, down = false)
        assertEquals(2, got.size, "a real new press after the release types again")
    }

    @Test
    fun aHeldOkOnAControlWithoutAMenuActsOnceEvenWithADelayedRepeat() {
        // a "skip" control / plain button: longOk is false, a held OK is a plain OK once on the press, never Menu
        val got = ArrayList<String>()
        TvInput.add(TvInput.Layer(TvInput.PAGE) { got += it.key.name; true })
        time += 1_000
        TvInput.handle(TvKey.Ok, null, false, down = true)
        time += 600
        TvInput.handle(TvKey.Ok, null, false, down = true)
        repeat(5) { time += 40; TvInput.handle(TvKey.Ok, null, false, down = true) }
        TvInput.handle(TvKey.Ok, null, false, down = false)
        assertEquals(listOf("Ok"), got, "a held OK on a control without a menu is one plain OK, not a repeat and not Menu")
        time += 100
        TvInput.handle(TvKey.Ok, null, false, down = true)
        TvInput.handle(TvKey.Ok, null, false, down = false)
        assertEquals(listOf("Ok", "Ok"), got)
    }

    @Test
    fun aReleaseLessSyntheticDeviceAfterInactivityCountsEachDownAsANewPress() {
        // some synthetic remotes / key injectors only ever send downs. With no release, downs inside a hold are repeats, but after the
        // inactivity timeout every next down starts a fresh press again (no lost release may swallow it forever).
        val got = ArrayList<String>()
        TvInput.add(TvInput.Layer(TvInput.PAGE) { got += it.key.name; true })
        time += 1_000
        TvInput.handle(TvKey.Ok, null, false, down = true)
        assertEquals(listOf("Ok"), got)
        time += TvPressReader.FIRST_REPEAT_IDLE_MS + 1
        TvInput.handle(TvKey.Ok, null, false, down = true)
        time += TvPressReader.FIRST_REPEAT_IDLE_MS + 1
        TvInput.handle(TvKey.Ok, null, false, down = true)
        assertEquals(listOf("Ok", "Ok", "Ok"), got, "each down after a quiet longer than a hold is a press of its own")
    }

    @Test
    fun aHeldOkOnAPageWithAMenuDeliversMenuOnceWithDelayedRepeats() {
        val got = ArrayList<String>()
        TvInput.add(TvInput.Layer(TvInput.PAGE, longOk = { true }) { got += it.key.name; true })
        time += 1_000
        assertTrue(TvInput.handle(TvKey.Ok, null, false, down = true), "a long-OK page waits for the hold")
        assertEquals(emptyList(), got)
        // the first Windows repeat arrives 500 ms later: the hold crosses LONG_MS and becomes Menu once
        time += 500
        assertTrue(TvInput.handle(TvKey.Ok, null, false, down = true))
        assertEquals(listOf("Menu"), got, "the held OK opens the page's menu exactly once")
        repeat(5) { time += 40; TvInput.handle(TvKey.Ok, null, false, down = true) }
        assertEquals(listOf("Menu"), got, "further repeats do not send a second Menu")
        assertFalse(TvInput.handle(TvKey.Ok, null, false, down = false), "the page does not keep the release of a plain OK")
        assertEquals(listOf("Menu"), got, "the release of the held OK sends nothing more")
        time += 100
        // a short new press is a plain OK of the page
        TvInput.handle(TvKey.Ok, null, false, down = true)
        TvInput.handle(TvKey.Ok, null, false, down = false)
        assertEquals(listOf("Menu", "Ok"), got, "the next short press is a plain OK")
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
    fun afterDoneClosesTheKeyboardALostReleaseDoesNotSwallowTheNextOk() {
        val got = ArrayList<String>()
        TvInput.add(TvInput.Layer(TvInput.PAGE, longOk = { true }) { got += "page:${it.key}"; true })
        var remove: (() -> Unit)? = null
        val keyboard = TvInput.Layer(TvInput.KEYBOARD, modal = true) { if (it.key == TvKey.Ok) { remove?.invoke(); true } else true }
        remove = TvInput.add(keyboard)
        time += 1_000
        assertTrue(TvInput.handle(TvKey.Ok, null, false, down = true), "Done closes the keyboard on the press")
        assertEquals(emptyList(), got)
        // the key-up got lost (focus stayed, no other key was pressed): the guard recovers once the hold has been quiet long enough
        time += TvPressReader.FIRST_REPEAT_IDLE_MS + 1
        assertTrue(TvInput.handle(TvKey.Ok, null, false, down = true), "the next OK after the inactivity timeout is a fresh press")
        assertTrue(TvInput.handle(TvKey.Ok, null, false, down = false))
        assertEquals(listOf("page:Ok"), got, "the fresh press is a plain OK of the page, not swallowed and not Menu")
    }

    @Test
    fun afterDoneClosesTheKeyboardALostReleaseAfterRepeatsRecoversSooner() {
        val got = ArrayList<String>()
        TvInput.add(TvInput.Layer(TvInput.PAGE) { got += it.key.name; true })
        var remove: (() -> Unit)? = null
        val keyboard = TvInput.Layer(TvInput.KEYBOARD, modal = true) { if (it.key == TvKey.Ok) { remove?.invoke(); true } else true }
        remove = TvInput.add(keyboard)
        time += 1_000
        TvInput.handle(TvKey.Ok, null, false, down = true)
        repeat(4) { time += 40; assertTrue(TvInput.handle(TvKey.Ok, null, false, down = true), "a repeat of the held Done is eaten") }
        // release lost after the repeat stream: once the repeats have stopped for REPEAT_IDLE_MS the next OK is fresh
        time += TvPressReader.REPEAT_IDLE_MS + 1
        assertTrue(TvInput.handle(TvKey.Ok, null, false, down = true), "after the repeats stop, the next OK is not swallowed")
        TvInput.handle(TvKey.Ok, null, false, down = false)
        assertEquals(listOf("Ok"), got)
    }

    @Test
    fun afterDoneX11RepeatPairsStayEatenAndARealNextPressPasses() {
        val got = ArrayList<String>()
        TvInput.add(TvInput.Layer(TvInput.PAGE) { got += it.key.name; true })
        var remove: (() -> Unit)? = null
        val keyboard = TvInput.Layer(TvInput.KEYBOARD, modal = true) { if (it.key == TvKey.Ok) { remove?.invoke(); true } else true }
        remove = TvInput.add(keyboard)
        time += 1_000
        assertTrue(TvInput.handle(TvKey.Ok, null, false, down = true), "Done closes the keyboard")
        // X11 auto-repeat: release and press a few ms apart, still the same hold
        time += 40
        assertTrue(TvInput.handle(TvKey.Ok, null, false, down = false), "the first release is eaten")
        repeat(3) {
            time += 5
            assertTrue(TvInput.handle(TvKey.Ok, null, false, down = true), "an X11 repeat press after Done is eaten")
            time += 30
            assertTrue(TvInput.handle(TvKey.Ok, null, false, down = false), "its release is eaten")
        }
        assertEquals(emptyList(), got, "no click-through behind the closed keyboard")
        // a real new press after the release debounce is a fresh OK of the page
        time += 100
        assertTrue(TvInput.handle(TvKey.Ok, null, false, down = true))
        TvInput.handle(TvKey.Ok, null, false, down = false)
        assertEquals(listOf("Ok"), got)
    }

    @Test
    fun focusLossForgetsAHoldThatClosedAModalLayer() {
        val got = ArrayList<String>()
        TvInput.add(TvInput.Layer(TvInput.PAGE) { got += it.key.name; true })
        var remove: (() -> Unit)? = null
        val keyboard = TvInput.Layer(TvInput.KEYBOARD, modal = true) { if (it.key == TvKey.Ok) { remove?.invoke(); true } else true }
        remove = TvInput.add(keyboard)
        time += 1_000
        assertTrue(TvInput.handle(TvKey.Ok, null, false, down = true), "Done closes the keyboard")
        // the window loses the focus while OK is still held down: its release will never arrive here
        com.lagradost.desktop.DesktopLifecycle.windowFocus(false)
        try {
            time += 10
            assertTrue(TvInput.handle(TvKey.Ok, null, false, down = true), "the first OK after regaining focus is not swallowed")
            TvInput.handle(TvKey.Ok, null, false, down = false)
            assertEquals(listOf("Ok"), got)
        } finally {
            com.lagradost.desktop.DesktopLifecycle.windowFocus(true)
        }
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
