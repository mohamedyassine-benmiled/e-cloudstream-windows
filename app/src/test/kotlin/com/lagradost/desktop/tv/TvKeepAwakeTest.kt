package com.lagradost.desktop.tv

import com.lagradost.desktop.DesktopPlatform
import com.lagradost.desktop.platform.LinuxKeepAwake
import com.lagradost.desktop.platform.WinMedia
import org.junit.After
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Keeping the screen awake on Linux (the TV box runs KDE Plasma Bigscreen): the player calls WinMedia.keepAwake while it plays; on Linux
 * that holds a systemd-inhibit child (idle, sleep, lid) that ends with this process, paused/left kills it, and the same state twice does
 * nothing. On Windows the same call goes to SetThreadExecutionState as before.
 */
class TvKeepAwakeTest {
    private class FakeProcess : Process() {
        var destroyed = 0
        @Volatile private var alive = true
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = 0
        override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else 0
        override fun destroy() { destroyed++; alive = false }
        override fun isAlive(): Boolean = alive
    }

    @After
    fun tearDown() {
        LinuxKeepAwake.resetForTest()
        DesktopPlatform.isWindowsOverrideForTest = null
    }

    @Test
    fun theInhibitorHoldsIdleSleepAndLidAndEndsWithThisProcess() {
        val cmd = LinuxKeepAwake.command(4242)
        assertEquals("systemd-inhibit", cmd.first())
        assertTrue("--what=idle:sleep:handle-lid-switch" in cmd, "idle, sleep and the lid switch are all held: $cmd")
        assertTrue("--mode=block" in cmd)
        assertTrue("--who=CloudStream" in cmd)
        assertTrue("--pid=4242" in cmd, "tail follows this process, so its end releases the lock even after a crash: $cmd")
        assertEquals(listOf("tail"), cmd.dropWhile { it != "tail" }.take(1))
        assertTrue(LinuxKeepAwake.command().any { it == "--pid=${ProcessHandle.current().pid()}" }, "the real process id is used by default")
    }

    @Test
    fun playingStartsOneInhibitorAndPausingOrLeavingEndsIt() {
        val started = ArrayList<FakeProcess>()
        val commands = ArrayList<List<String>>()
        LinuxKeepAwake.launch = { cmd -> commands += cmd; FakeProcess().also { started += it } }
        assertFalse(LinuxKeepAwake.holding)
        LinuxKeepAwake.set(true)
        assertTrue(LinuxKeepAwake.holding)
        assertEquals(1, started.size, "playing starts the inhibitor")
        LinuxKeepAwake.set(true)
        assertEquals(1, started.size, "the status ticks of the player do not start another one")
        assertEquals(0, started[0].destroyed)
        LinuxKeepAwake.set(false)
        assertFalse(LinuxKeepAwake.holding)
        assertEquals(1, started[0].destroyed, "pausing or leaving the player ends the inhibitor")
        LinuxKeepAwake.set(false)
        assertEquals(1, started[0].destroyed, "ending twice is harmless")
        LinuxKeepAwake.set(true)
        assertEquals(2, started.size, "playing again after a pause starts a fresh one")
        assertTrue(commands.all { it == LinuxKeepAwake.command() })
    }

    @Test
    fun theScreenStaysAwakeOnlyWhilePlayingOrBuffering() {
        val keep = { status: com.lagradost.cloudstream3.ui.player.CSPlayerLoading ->
            com.lagradost.desktop.ui.screens.player.keepScreenAwakeFor(status)
        }
        assertTrue(keep(com.lagradost.cloudstream3.ui.player.CSPlayerLoading.IsPlaying), "playing keeps the screen on")
        assertTrue(keep(com.lagradost.cloudstream3.ui.player.CSPlayerLoading.IsBuffering), "buffering keeps the screen on")
        assertFalse(keep(com.lagradost.cloudstream3.ui.player.CSPlayerLoading.IsPaused), "a paused video lets the screen sleep")
        assertFalse(keep(com.lagradost.cloudstream3.ui.player.CSPlayerLoading.IsEnded), "an ended video lets the screen sleep")
    }

    @Test
    fun thePlayerCallReachesTheLinuxInhibitorAndAMissingToolIsHarmless() {
        val started = ArrayList<FakeProcess>()
        LinuxKeepAwake.launch = { FakeProcess().also { p -> started += p } }
        DesktopPlatform.isWindowsOverrideForTest = false
        // this is what TvPlayerScreen / PlayerScreen call while a video plays and when it pauses or is left
        WinMedia.keepAwake(true)
        assertTrue(LinuxKeepAwake.holding, "keepAwake(true) holds the screen on Linux")
        assertEquals(1, started.size)
        WinMedia.keepAwake(false)
        assertFalse(LinuxKeepAwake.holding, "keepAwake(false) releases it")
        assertEquals(1, started[0].destroyed)
        // a PC without systemd-inhibit: the start fails, nothing crashes, the video still plays
        LinuxKeepAwake.launch = { error("Cannot run program \"systemd-inhibit\": No such file") }
        WinMedia.keepAwake(true)
        assertTrue(LinuxKeepAwake.holding)
        WinMedia.keepAwake(false)
        assertFalse(LinuxKeepAwake.holding)
    }
}
