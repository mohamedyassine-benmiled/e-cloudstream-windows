package com.lagradost.desktop.platform

import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import java.net.ServerSocket
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * files/graphics.txt counts failed starts for the automatic renderer ladder. An early close counts as healthy only
 * after a rendered frame or real in-app interaction; closing a blank window, crashes, manual renderer choices and
 * secondary windows must keep their existing failed-start evidence.
 */
class GraphicsCleanExitTest {
    private val windows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
    private val firstApi get() = if (windows) "DIRECT3D" else "OPENGL"
    private val secondApi get() = if (windows) "OPENGL" else "SOFTWARE_FAST"

    private lateinit var previousChoice: RenderChoice
    private lateinit var previousState: Graphics.State
    private var previousApi = ""
    private var previousFellBack = false
    private var previousNote = ""
    private var previousRestart = false
    private var previousRenderProperty: String? = null
    private var previousDataProperty: String? = null
    private var previousPortProperty: String? = null

    @BeforeTest
    fun setUp() {
        ensureRuntime()
        previousChoice = Graphics.choice()
        previousState = Graphics.readState()
        previousApi = Graphics.api
        previousFellBack = Graphics.fellBack
        previousNote = Graphics.note
        previousRestart = Graphics.restartRequired
        previousRenderProperty = System.getProperty("skiko.renderApi")
        previousDataProperty = System.getProperty("cloudstream.data")
        previousPortProperty = System.getProperty("cloudstream.ipcport")
        MultiInstance.resetForTest()
        Graphics.setChoice(RenderChoice.Auto)
        Graphics.writeState(Graphics.State(0, 0))
        System.clearProperty("skiko.renderApi")
    }

    @AfterTest
    fun tearDown() {
        // clear the tracked start even when it had no frame evidence, before restoring the shared test state
        Graphics.markUsed()
        SingleInstanceIpc.stopServer()
        MultiInstance.resetForTest()
        Graphics.setChoice(previousChoice)
        Graphics.writeState(previousState)
        Graphics.setRuntimeStateForTest(previousApi, previousFellBack, previousNote, needsRestart = previousRestart)
        restoreProperty("skiko.renderApi", previousRenderProperty)
        restoreProperty("cloudstream.data", previousDataProperty)
        restoreProperty("cloudstream.ipcport", previousPortProperty)
    }

    private fun ensureRuntime() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-graphics-clean-exit-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        } else if (AndroidRuntime.applicationContext == null) {
            DesktopBootstrap.init(AndroidRuntime.dataDir)
        }
    }

    private fun restoreProperty(name: String, value: String?) {
        if (value == null) System.clearProperty(name) else System.setProperty(name, value)
    }

    /** Waits for the start write that begins before any window exists (synchronous after the fix, async before it). */
    private fun awaitState(level: Int, pending: Int) {
        val deadline = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < deadline) {
            val s = Graphics.readState()
            if (s.level == level && s.pending == pending) return
            Thread.sleep(5)
        }
        assertState(level, pending, null)
    }

    private fun assertState(level: Int, pending: Int, message: String?) {
        val s = Graphics.readState()
        assertEquals(level, s.level, message)
        assertEquals(pending, s.pending, message)
    }

    @Test
    fun successfulQuickCloseAfterRenderedFrameDoesNotMoveTheNextStartToSoftware() {
        repeat(2) { attempt ->
            Graphics.applyAtStart(explicitProperty = false, fromArgs = null)
            awaitState(0, 1)
            assertEquals(firstApi, Graphics.api, "start ${attempt + 1}")
            assertFalse(Graphics.fellBack)
            // normal rapid TV close after the first frame: no pointer input, closed before 20 s
            Graphics.markFrameRendered()
            Graphics.markCleanExit()
            assertState(0, 0, "clean exit after the first frame ${attempt + 1} counts as healthy")
        }

        Graphics.applyAtStart(explicitProperty = false, fromArgs = null)
        awaitState(0, 1)
        assertEquals(firstApi, Graphics.api, "the next start stays on the first renderer")
        assertFalse(Graphics.fellBack, "two clean exits must not fall back")
        assertTrue(Graphics.gpuVideoAllowed, "GPU video/VA-API stays enabled")
        assertTrue(Graphics.hwdecAllowed, "hardware decoding/VA-API stays enabled")
    }

    @Test
    fun blankWindowAltF4TwiceCountsAsFailedStartsAndFallsBack() {
        repeat(2) { attempt ->
            Graphics.applyAtStart(explicitProperty = false, fromArgs = null)
            awaitState(0, attempt + 1)
            assertEquals(firstApi, Graphics.api)
            assertFalse(Graphics.fellBack)
            // the window exists but its renderer never drew a frame and there was no in-app interaction:
            // Alt+F4 reaches onCloseRequest / markCleanExit and must not reset the failed-start evidence
            Graphics.markCleanExit()
            assertState(0, attempt + 1, "OS close of a blank window ${attempt + 1} keeps the start as failed")
        }

        Graphics.applyAtStart(explicitProperty = false, fromArgs = null)
        awaitState(1, 1)
        assertEquals(secondApi, Graphics.api)
        assertTrue(Graphics.fellBack)
        assertFalse(Graphics.gpuVideoAllowed)
        assertFalse(Graphics.hwdecAllowed)
    }

    @Test
    fun startsThatDoNotExitCleanlyStillFallBackAfterTwoFailures() {
        repeat(2) { attempt ->
            Graphics.applyAtStart(explicitProperty = false, fromArgs = null)
            awaitState(0, attempt + 1)
            assertEquals(firstApi, Graphics.api)
            assertFalse(Graphics.fellBack)
        }
        // no markCleanExit: the process crashed, was killed, or a renderer fault ended it before a clean close
        Graphics.applyAtStart(explicitProperty = false, fromArgs = null)
        awaitState(1, 1)
        assertEquals(secondApi, Graphics.api)
        assertTrue(Graphics.fellBack)
        assertFalse(Graphics.gpuVideoAllowed)
        assertFalse(Graphics.hwdecAllowed)
    }

    @Test
    fun manualSafeGraphicsAndCommandLineRendererIgnoreFrameAndCleanExit() {
        Graphics.writeState(Graphics.State(0, 2))
        Graphics.applyAtStart(explicitProperty = false, fromArgs = RenderChoice.Software)
        assertEquals("SOFTWARE_FAST", Graphics.api)
        assertTrue(Graphics.isSoftwareRenderer)
        assertFalse(Graphics.fellBack)
        assertFalse(Graphics.gpuVideoAllowed)
        assertFalse(Graphics.hwdecAllowed)
        Graphics.markFrameRendered()
        Graphics.markCleanExit()
        assertState(0, 2, "a manual safe graphics start leaves the automatic counter alone")

        Graphics.setChoice(RenderChoice.Auto)
        Graphics.writeState(Graphics.State(0, 2))
        System.setProperty("skiko.renderApi", "OPENGL")
        Graphics.applyAtStart(explicitProperty = true, fromArgs = null)
        assertEquals("OPENGL", Graphics.api)
        assertFalse(Graphics.fellBack)
        assertTrue(Graphics.gpuVideoAllowed)
        assertTrue(Graphics.hwdecAllowed)
        Graphics.markFrameRendered()
        Graphics.markCleanExit()
        assertState(0, 2, "a command-line renderer leaves the automatic counter alone")

        Graphics.setChoice(RenderChoice.Software)
        Graphics.writeState(Graphics.State(0, 2))
        System.clearProperty("skiko.renderApi")
        Graphics.applyAtStart(explicitProperty = false, fromArgs = null)
        assertEquals("SOFTWARE_FAST", Graphics.api)
        assertFalse(Graphics.fellBack)
        Graphics.markFrameRendered()
        Graphics.markCleanExit()
        assertState(0, 2, "a saved manual renderer leaves the automatic counter alone")
    }

    @Test
    fun secondaryWindowLeavesPrimaryCounterAloneOnStartAndCleanExit() {
        System.setProperty("cloudstream.data", AndroidRuntime.dataDir.absolutePath)
        val freePort = ServerSocket(0).use { it.localPort }
        System.setProperty("cloudstream.ipcport", freePort.toString())
        // the primary window is in an automatic start that has not become healthy yet
        Graphics.setChoice(RenderChoice.Auto)
        Graphics.writeState(Graphics.State(0, 1))
        assertTrue(MultiInstance.becomeSecondWindow(emptyArray()), "a second window claims its own IPC slot")
        assertTrue(MultiInstance.number > 1)
        Graphics.applyAtStart(explicitProperty = false, fromArgs = null)
        assertEquals(firstApi, Graphics.api)
        assertFalse(Graphics.fellBack)
        assertState(0, 1, "a secondary window uses the reached renderer and never writes the primary counter")
        Graphics.markFrameRendered()
        Graphics.markCleanExit()
        assertState(0, 1, "closing a secondary window never marks the primary start healthy")
    }

    @Test
    fun cleanExitKeepsAnExistingFallbackLevelAndOnlyClearsTheCount() {
        Graphics.writeState(Graphics.State(1, 0))
        Graphics.applyAtStart(explicitProperty = false, fromArgs = null)
        awaitState(1, 1)
        assertEquals(secondApi, Graphics.api)
        assertTrue(Graphics.fellBack)
        Graphics.markFrameRendered()
        Graphics.markCleanExit()
        assertState(1, 0, "a clean exit resets the count but keeps the renderer already reached")
        Graphics.applyAtStart(explicitProperty = false, fromArgs = null)
        awaitState(1, 1)
        assertEquals(secondApi, Graphics.api)
    }

    @Test
    fun cleanExitImmediatelyAfterRenderedFrameIsNotOverwrittenByThePendingCountWrite() {
        repeat(25) {
            Graphics.setChoice(RenderChoice.Auto)
            Graphics.writeState(Graphics.State(0, 0))
            Graphics.applyAtStart(explicitProperty = false, fromArgs = null)
            Graphics.markFrameRendered()
            Graphics.markCleanExit()
            assertState(0, 0, "clean exit right after the rendered frame wins over the pending start count")
        }
        Thread.sleep(100)
        assertState(0, 0, "no delayed writer puts the pending count back after the clean exit")
    }

    @Test
    fun markUsedAndCleanExitBothClearTheCount() {
        Graphics.applyAtStart(explicitProperty = false, fromArgs = null)
        awaitState(0, 1)
        Graphics.markUsed()
        assertState(0, 0, "a click marks the start healthy right away")
        Graphics.applyAtStart(explicitProperty = false, fromArgs = null)
        awaitState(0, 1)
        Graphics.markUsed()
        assertState(0, 0, "a click clears the count without changing the renderer")
        Graphics.markCleanExit()
        assertState(0, 0, "a clean exit afterwards changes nothing")
        assertEquals(firstApi, Graphics.api)
    }

    @Test
    fun healthTimerMarksARenderedStartHealthyAsBefore() {
        Graphics.applyAtStart(explicitProperty = false, fromArgs = null)
        awaitState(0, 1)
        Graphics.markFrameRendered()
        assertState(0, 1, "a rendered frame before 20 s waits for the timer as before")
        Graphics.markHealthyAfterTimer()
        assertState(0, 0, "the 20 s timer marks a rendered start healthy as before")
    }

    @Test
    fun healthTimerDoesNotClearAnUnrenderedStartAndLateFrameStillCounts() {
        Graphics.applyAtStart(explicitProperty = false, fromArgs = null)
        awaitState(0, 1)
        Graphics.markHealthyAfterTimer()
        assertState(0, 1, "20 s alone does not clear a blank window's failed-start evidence")
        Graphics.markFrameRendered()
        assertState(0, 0, "a first frame that arrives after the timer still marks the start healthy")
    }

    @Test
    fun renderedFrameEvidenceIsResetForTheNextStart() {
        Graphics.applyAtStart(explicitProperty = false, fromArgs = null)
        awaitState(0, 1)
        Graphics.markFrameRendered()
        Graphics.markCleanExit()
        assertState(0, 0, "the rendered start closes healthy")
        // the next start is blank again: the previous start's rendered frame must not be reused
        Graphics.applyAtStart(explicitProperty = false, fromArgs = null)
        awaitState(0, 1)
        Graphics.markCleanExit()
        assertState(0, 1, "clean-close evidence belongs to one start only")
    }
}
