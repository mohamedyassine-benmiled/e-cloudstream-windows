package com.lagradost.desktop.tv

import androidx.compose.ui.input.key.Key
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The media keys of Linux arrive through AWT as "undefined" keys with the X11 key code in `KeyEvent.rawCode`, a private field of java.desktop
 * that is only readable when `java.desktop/java.awt.event` is open to the app (the launchers and the test JVM pass
 * --add-opens=java.desktop/java.awt.event=ALL-UNNAMED).
 */
class TvRawKeyCodeTest {
    private fun awtWithRaw(raw: Int): java.awt.event.KeyEvent {
        val awt = java.awt.event.KeyEvent(java.awt.Canvas(), java.awt.event.KeyEvent.KEY_PRESSED, 0L, 0, java.awt.event.KeyEvent.VK_UNDEFINED, '\uFFFF')
        java.awt.event.KeyEvent::class.java.getDeclaredField("rawCode").apply { isAccessible = true }.setInt(awt, raw)
        return awt
    }

    @Test
    fun theRawX11KeyCodeOfAnAwtKeyEventIsReadable() {
        val awt = awtWithRaw(172)
        assertEquals(172L, TvKeys.rawCodeOf(awt), "with java.desktop/java.awt.event open the X11 key code can be read from an AWT key event")
        assertEquals(TvKey.PlayPause, TvKeys.of(Key.Unknown, TvKeys.rawCodeOf(awt)))
        assertEquals(171L, TvKeys.rawCodeOf(awtWithRaw(171)))
        assertEquals(TvKey.Previous, TvKeys.of(Key.Unknown, TvKeys.rawCodeOf(awtWithRaw(173))))
        assertEquals(TvKey.Back, TvKeys.of(Key.Unknown, TvKeys.rawCodeOf(awtWithRaw(166))))
        assertNull(TvKeys.of(Key.Unknown, TvKeys.rawCodeOf(awtWithRaw(12))), "an ordinary key code is not a media key")
    }

    @Test
    fun theMenuKeyOfX11IsMapped() {
        assertEquals(TvKey.Menu, TvKeys.ofX11(147), "KEY_MENU of Linux (evdev 139 + 8)")
        assertEquals(TvKey.Menu, TvKeys.ofX11(135))
        assertEquals(TvKey.Next, TvKeys.ofX11(171))
        assertEquals(TvKey.Stop, TvKeys.ofX11(174))
        assertEquals(TvKey.Rewind, TvKeys.ofX11(176))
        assertEquals(TvKey.FastForward, TvKeys.ofX11(216))
    }

    @Test
    fun theCodesAboveTheX11RangeAreKeptForRemotesThatCanSendThem() {
        // X11 key codes are 8 bit: KEY_OK (352), KEY_CHANNELUP (402) and KEY_CHANNELDOWN (403) never arrive through XWayland (they are
        // documented in TvKeys); a phone remote bridge can hand them in directly
        assertEquals(TvKey.Ok, TvKeys.ofX11(352L + 8))
        assertEquals(TvKey.ChannelUp, TvKeys.ofX11(402L + 8))
        assertEquals(TvKey.ChannelDown, TvKeys.ofX11(403L + 8))
    }
}
