package com.lagradost.desktop.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.DesktopLifecycle
import com.lagradost.desktop.NativeKeys
import com.lagradost.desktop.core.Entry
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.tv.TvChoice
import com.lagradost.desktop.ui.tv.TvNav
import com.lagradost.desktop.ui.tv.TvOverlay
import com.lagradost.desktop.ui.tv.TvOverlayHost
import com.lagradost.desktop.ui.tv.TvOverlays
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.awt.EventQueue
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Real key dispatch of the TV window's preview handling ([NativeKeys.onPreviewKey]) into the input layers, the on-screen keyboard and the
 * overlays with synthetic key events (so Windows' repeated key-downs without a release can be sent too):
 *  - a delayed first Windows repeat of OK on the keyboard types once, X11 release/press repeat pairs type once, a fresh press types again;
 *  - Done (or a menu pick) that closes a modal layer does not click through on its repeats/release, and a lost release recovers on focus loss
 *    or inactivity;
 *  - a held OK on a control without a menu is one plain OK, on a page with a menu it is one Menu, and a menu opened by it is not picked by
 *    the same hold.
 */
@OptIn(InternalComposeUiApi::class)
class TvInputOkDispatchUiTest {
    @get:Rule
    val compose = createComposeRule()

    private var clock = 10_000L
    private var pageLongOk = false
    private var pageOk = 0
    private var pageMenu = 0
    private var picked = ArrayList<String>()
    private var done: String? = null

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-input-ok-dispatch-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        clock = 10_000L
        pageLongOk = false
        pageOk = 0
        pageMenu = 0
        picked = ArrayList()
        done = null
        TvInput.resetForTest { clock }
        TvOverlays.reset()
        TvNav.reset()
        InputMode.keyboard = false
        TvMode.setForTest(true)
        DesktopLifecycle.windowFocus(true)
        setStack(Route.Home)
    }

    @After
    fun tearDown() {
        DesktopLifecycle.windowFocus(true)
        TvMode.setForTest(false)
        TvOverlays.reset()
        TvInput.resetForTest()
        TvNav.reset()
        NativeKeys.focusManager = null
        InputMode.keyboard = false
        setStack(Route.Home)
    }

    private fun flushEdt() {
        if (!EventQueue.isDispatchThread()) repeat(2) { EventQueue.invokeAndWait { } }
    }

    private fun setStack(vararg routes: Route) {
        flushEdt()
        EventQueue.invokeAndWait {
            Navigator.stack.forEach { it.vms.clear() }
            Navigator.stack.clear()
            routes.forEach { Navigator.stack.add(Entry(it)) }
        }
    }

    /** Starts the TV shell's keyboard/menu overlay host over a page layer that records what reaches it */
    private fun start(withKeyboard: Boolean = false) {
        if (withKeyboard) {
            TvOverlays.keyboard(
                title = "Search", initial = "", doneLabel = "Search",
                onDone = { done = it }, onCancel = {},
            )
        }
        compose.setContent {
            FluentTheme {
                Box(Modifier.fillMaxSize().background(Fluent.colors.bg)) {
                    TvLayer(TvInput.PAGE, longOk = { pageLongOk }) { press ->
                        when (press.key) {
                            TvKey.Ok -> { pageOk++; true }
                            TvKey.Menu -> {
                                pageMenu++
                                TvOverlays.menu(
                                    "Page menu", null,
                                    listOf(TvChoice("Play") { picked += "play" }, TvChoice("Open") { picked += "open" }),
                                )
                                true
                            }
                            else -> false
                        }
                    }
                    TvOverlayHost()
                }
            }
        }
        compose.waitForIdle()
    }

    private fun key(key: Key, down: Boolean): Boolean {
        var used = false
        compose.runOnIdle {
            used = NativeKeys.onPreviewKey(KeyEvent(key = key, type = if (down) KeyEventType.KeyDown else KeyEventType.KeyUp))
        }
        compose.waitForIdle()
        return used
    }

    private fun down(key: Key): Boolean = key(key, true)
    private fun up(key: Key): Boolean = key(key, false)

    private fun press(key: Key) {
        down(key)
        up(key)
    }

    /** Moves the keyboard cursor from its start ('q') to the Done action: Down x3 to the actions row, Right x6 to the last action */
    private fun toDone() {
        repeat(3) { press(Key.DirectionDown) }
        repeat(6) { press(Key.DirectionRight) }
        compose.onNodeWithTag("tv-key-done").assertIsSelected()
    }

    private fun keyboardText(text: String) {
        compose.onNodeWithTag("tv-keyboard-text").assertTextEquals(text)
    }

    @Test
    fun delayedWindowsRepeatAndX11PairsOnTheKeyboardTypeOnce() {
        start(withKeyboard = true)
        // the cursor starts on 'q'
        down(Key.Enter)
        keyboardText("q")
        // Windows auto-repeat: delayed first repeat after 500 ms and further repeats 40 ms apart, without any release
        clock += 500
        down(Key.Enter)
        keyboardText("q")
        repeat(4) { clock += 40; down(Key.Enter) }
        keyboardText("q")
        up(Key.Enter)
        keyboardText("q")
        assertEquals(0, pageOk, "the keyboard is modal: nothing reaches the page behind")
        assertTrue(TvOverlays.current is TvOverlay.Keyboard, "the keyboard stays open while OK is held")

        // a real release followed by a new press types again
        clock += 100
        press(Key.Enter)
        keyboardText("qq")

        // X11 auto-repeat: release + press pairs 5 ms apart are the same hold, typing once
        clock += 100
        down(Key.Enter)
        keyboardText("qqq")
        clock += 40
        up(Key.Enter)
        repeat(2) {
            clock += 5
            down(Key.Enter)
            clock += 30
            up(Key.Enter)
            keyboardText("qqq")
        }
        clock += 100
        press(Key.Enter)
        keyboardText("qqqq")
        assertTrue(TvOverlays.current is TvOverlay.Keyboard)
    }

    @Test
    fun heldDoneDoesNotClickThroughOnDelayedRepeatsAndAFreshPressPassesAfterTheRelease() {
        start(withKeyboard = true)
        toDone()
        down(Key.Enter)
        assertNull(TvOverlays.current, "Done closes the keyboard on the press")
        assertEquals(0, pageOk, "the press that closed the keyboard did not reach the page")
        // Windows auto-repeat of the held Done: the first repeat after 500 ms and the following ones must be eaten, not click through
        clock += 500
        down(Key.Enter)
        assertEquals(0, pageOk, "the delayed first repeat of Done must not reach the page behind")
        repeat(4) { clock += 40; down(Key.Enter) }
        assertEquals(0, pageOk, "further repeats of Done must not reach the page behind")
        up(Key.Enter)
        assertEquals(0, pageOk, "the release of Done must not reach the page behind")
        assertTrue(TvOverlays.current == null)
        // a fresh press after the release is a plain OK of the page
        clock += 100
        press(Key.Enter)
        assertEquals(1, pageOk, "a fresh OK after Done works again")
        assertEquals(0, pageMenu)
    }

    @Test
    fun heldDoneDoesNotClickThroughOnX11RepeatPairs() {
        start(withKeyboard = true)
        toDone()
        down(Key.Enter)
        assertNull(TvOverlays.current)
        clock += 40
        up(Key.Enter)
        repeat(3) {
            clock += 5
            down(Key.Enter)
            clock += 30
            up(Key.Enter)
            assertEquals(0, pageOk, "an X11 repeat pair of Done must not click through")
        }
        clock += 100
        press(Key.Enter)
        assertEquals(1, pageOk, "a real new press after the hold reaches the page")
    }

    @Test
    fun aLostReleaseAfterDoneRecoversAfterInactivityWithoutAnotherKey() {
        start(withKeyboard = true)
        pageLongOk = true
        toDone()
        down(Key.Enter)
        assertNull(TvOverlays.current)
        // the key-up is lost and no other key is pressed; after the hold goes quiet the guard recovers
        clock += TvPressReader.FIRST_REPEAT_IDLE_MS + 1
        press(Key.Enter)
        assertEquals(1, pageOk, "the next OK after the inactivity timeout is a fresh OK, not swallowed")
        assertEquals(0, pageMenu, "a fresh short press is a plain OK, not the page's Menu")
    }

    @Test
    fun focusLossForgetsAHeldDoneWithoutWaitingForInactivity() {
        start(withKeyboard = true)
        toDone()
        down(Key.Enter)
        assertNull(TvOverlays.current)
        // the window loses focus while OK is held: no key-up will arrive, the guard must forget it at once
        DesktopLifecycle.windowFocus(false)
        try {
            clock += 10
            press(Key.Enter)
            assertEquals(1, pageOk, "the first OK after focus returns is a fresh OK, even a moment later")
        } finally {
            DesktopLifecycle.windowFocus(true)
        }
        assertEquals(0, pageMenu)
    }

    @Test
    fun aHeldOkOnAControlWithoutAMenuIsOnePlainOk() {
        start()
        pageLongOk = false // e.g. a Skip / plain control: no long-OK menu
        clock += 1_000
        down(Key.Enter)
        assertEquals(1, pageOk)
        // delayed Windows first repeat and further repeats of the held OK are the same hold: no second OK, no Menu
        clock += 500
        down(Key.Enter)
        repeat(4) { clock += 40; down(Key.Enter) }
        up(Key.Enter)
        assertEquals(1, pageOk, "a held OK on a control without a menu acts exactly once")
        assertEquals(0, pageMenu, "a held OK on a control without a menu never becomes Menu")
        clock += 100
        press(Key.Enter)
        assertEquals(2, pageOk, "a fresh press acts again")
    }

    @Test
    fun aHeldOkOnAPageWithAMenuOpensItOnceAndTheSameHoldDoesNotPickAnItem() {
        start()
        pageLongOk = true
        clock += 1_000
        down(Key.Enter)
        assertEquals(0, pageMenu, "a long-OK page waits for the hold")
        // the delayed Windows first repeat crosses the long-OK threshold: the page's Menu opens exactly once
        clock += 500
        down(Key.Enter)
        assertEquals(1, pageMenu, "the held OK opens the page's menu once")
        assertNotNull(TvOverlays.current as? TvOverlay.Menu)
        // the rest of the same hold (repeats and release) stays on the menu, without picking an item or clicking through
        repeat(4) { clock += 40; down(Key.Enter) }
        up(Key.Enter)
        assertEquals(emptyList(), picked, "the repeats/release of the OK that opened the menu must not pick a menu item")
        assertEquals(0, pageOk)
        assertNotNull(TvOverlays.current as? TvOverlay.Menu, "the menu stays open until a new OK press")
        // a fresh short press picks the first menu item once
        clock += 100
        press(Key.Enter)
        assertEquals(listOf("play"), picked, "a new OK press clicks the menu item once")
        assertNull(TvOverlays.current, "the menu closes after its item was picked")
        assertEquals(0, pageOk, "picking the menu item did not click through to the page")
        // and the page's long-OK rule is intact for the next short press (plain OK, not Menu)
        clock += 100
        press(Key.Enter)
        assertEquals(1, pageOk)
        assertEquals(1, pageMenu)
        assertEquals(listOf("play"), picked)
    }

    @Test
    fun aHeldMenuPickDoesNotClickThroughWhenMenuCloses() {
        start()
        pageLongOk = true
        compose.runOnIdle {
            TvOverlays.menu("Menu", null, listOf(TvChoice("Play") { picked += "play" }, TvChoice("Open") { picked += "open" }))
        }
        compose.waitForIdle()
        assertNotNull(TvOverlays.current as? TvOverlay.Menu)
        clock += 1_000
        down(Key.Enter)
        assertEquals(listOf("play"), picked, "a menu picks its item on the press")
        assertNull(TvOverlays.current, "the menu closes after the pick")
        // the rest of that held OK (Windows delayed first repeat, further repeats, release) must not reach the page behind or become its Menu
        clock += 500
        down(Key.Enter)
        repeat(4) { clock += 40; down(Key.Enter) }
        up(Key.Enter)
        assertEquals(listOf("play"), picked, "a held menu pick does not click through or pick again")
        assertEquals(0, pageOk, "the hold that picked the menu item does not reach the page")
        assertEquals(0, pageMenu)
        clock += 100
        press(Key.Enter)
        assertEquals(1, pageOk, "a fresh press after the menu pick is a plain OK of the page")
        assertFalse(TvOverlays.current is TvOverlay.Menu)
    }
}
