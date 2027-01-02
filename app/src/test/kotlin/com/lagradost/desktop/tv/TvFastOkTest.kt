package com.lagradost.desktop.tv

import org.junit.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The remote's OK reader: a fast double press of OK (a second press right after the release, as on TV keyboard keys) is a press of its own
 * and must not be dropped as a repeat of the first; the auto-repeat of a held key (down, down on Windows; down, up, down a moment apart on
 * X11) stays one hold.
 */
class TvFastOkTest {
    @Test
    fun aFastSecondOkAfterTheReleaseIsAPressOfItsOwn() {
        var now = 0L
        val reader = TvPressReader { now }
        assertNotNull(reader.read(TvKey.Ok, down = true, longOk = false), "the first OK press")
        assertNull(reader.read(TvKey.Ok, down = false, longOk = false), "its release does not press anything")
        now += 80
        val second = reader.read(TvKey.Ok, down = true, longOk = false)
        assertNotNull(second, "a fast second OK press 80 ms after the release must be a press, not lost as a repeat")
        assertNull(reader.read(TvKey.Ok, down = false, longOk = false))
        now += 60
        assertNotNull(reader.read(TvKey.Ok, down = true, longOk = false), "even 60 ms apart (a quick double tap on the keyboard) the second press counts")
    }

    @Test
    fun theAutoRepeatOfAHeldOkStaysOneHold() {
        // Windows: the held key repeats as down, down, down without a release in between
        var now = 0L
        val windows = TvPressReader { now }
        assertNotNull(windows.read(TvKey.Ok, down = true, longOk = false))
        now += 40
        assertNull(windows.read(TvKey.Ok, down = true, longOk = false), "a repeated down without a release is the same hold")
        now += 40
        assertNull(windows.read(TvKey.Ok, down = true, longOk = false))
        assertNull(windows.read(TvKey.Ok, down = false, longOk = false))
        now += 40
        assertNotNull(windows.read(TvKey.Ok, down = true, longOk = false), "after the release a new press counts again")

        // X11: the held key repeats as down, up, down, up with the release and the next press a moment (a few ms) apart
        now = 0L
        val x11 = TvPressReader { now }
        assertNotNull(x11.read(TvKey.Ok, down = true, longOk = false))
        now += 30
        assertNull(x11.read(TvKey.Ok, down = false, longOk = false))
        now += 1
        assertNull(x11.read(TvKey.Ok, down = true, longOk = false), "the next auto-repeat press a moment after the release is the same hold")
        now += 30
        assertNull(x11.read(TvKey.Ok, down = false, longOk = false))
        now += 1
        assertNull(x11.read(TvKey.Ok, down = true, longOk = false))
        now += 30
        assertNull(x11.read(TvKey.Ok, down = false, longOk = false))
        now += 80
        assertNotNull(x11.read(TvKey.Ok, down = true, longOk = false), "a real press after the hold is a new press")
    }

    @Test
    fun theFirstWindowsRepeatAfterTheRepeatDelayIsStillTheSameHold() {
        var now = 0L
        val reader = TvPressReader { now }
        assertNotNull(reader.read(TvKey.Ok, down = true, longOk = false))
        // Windows' first repeat arrives 250-660 ms after the down (past REPEAT_GAP_MS), with no release in between
        now += 500
        assertNull(reader.read(TvKey.Ok, down = true, longOk = false), "a delayed first repeat without a release is the same hold")
        now += 40
        assertNull(reader.read(TvKey.Ok, down = true, longOk = false))
        now += 40
        assertNull(reader.read(TvKey.Ok, down = false, longOk = false))
        now += 100
        assertNotNull(reader.read(TvKey.Ok, down = true, longOk = false), "after the release a new press counts")
    }

    @Test
    fun aLostReleaseIsRecoveredByInactivity() {
        var now = 0L
        val beforeRepeat = TvPressReader { now }
        assertNotNull(beforeRepeat.read(TvKey.Ok, down = true, longOk = false))
        now += TvPressReader.FIRST_REPEAT_IDLE_MS + 1
        assertNotNull(beforeRepeat.read(TvKey.Ok, down = true, longOk = false), "after a long quiet time the lost release is forgotten: a new press")

        now = 0L
        val afterRepeat = TvPressReader { now }
        assertNotNull(afterRepeat.read(TvKey.Ok, down = true, longOk = false))
        now += 40
        assertNull(afterRepeat.read(TvKey.Ok, down = true, longOk = false))
        now += TvPressReader.REPEAT_IDLE_MS + 1
        assertNotNull(afterRepeat.read(TvKey.Ok, down = true, longOk = false), "after the repeat stream stops the next down is a new press")
    }

    @Test
    fun clearOkHoldForgetsAHeldOkAtOnce() {
        var now = 0L
        val reader = TvPressReader { now }
        assertNotNull(reader.read(TvKey.Ok, down = true, longOk = false))
        now += 40
        assertNull(reader.read(TvKey.Ok, down = true, longOk = false))
        reader.clearOkHold()
        now += 1
        assertNotNull(reader.read(TvKey.Ok, down = true, longOk = false), "after a focus loss / another key the next OK is fresh, even a moment later")
    }
}
