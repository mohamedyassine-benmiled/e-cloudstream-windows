package com.lagradost.desktop

import com.lagradost.desktop.platform.FramePresentation
import com.lagradost.desktop.platform.MultiInstance
import com.lagradost.desktop.platform.SingleInstanceIpc
import com.lagradost.desktop.sync.StartupResolution
import com.lagradost.desktop.sync.StartupSyncPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.net.ServerSocket
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What must wait until the process knows it runs the local (Default) app */
class StartupResolutionTest {
    private var previousData: String? = null
    private var previousPort: String? = null

    @BeforeTest
    fun setUp() {
        previousData = System.getProperty("cloudstream.data")
        previousPort = System.getProperty("cloudstream.ipcport")
        StartupResolution.app.resetForTest()
    }

    @AfterTest
    fun tearDown() {
        SingleInstanceIpc.stopServer()
        MultiInstance.resetForTest()
        StartupResolution.app.resetForTest()
        NativeLinks.resetForTest()
        NativeLinks.openHandlerForTest = null
        NativeLinks.isEngineReadyForTest = null
        previousData?.let { System.setProperty("cloudstream.data", it) } ?: System.clearProperty("cloudstream.data")
        previousPort?.let { System.setProperty("cloudstream.ipcport", it) } ?: System.clearProperty("cloudstream.ipcport")
    }

    @Test
    fun aSecondStartWhileTheFirstWindowIsUndecidedIsForwardedToItInsteadOfOpeningDefault() {
        val data = Files.createTempDirectory("ecs-startup-ipc").toFile()
        try {
            System.setProperty("cloudstream.data", data.absolutePath)
            val port = 52525 // MultiInstance's primary slot is intentionally fixed.
            System.setProperty("cloudstream.ipcport", port.toString())
            val received = java.util.concurrent.LinkedBlockingQueue<List<String>>()
            assertTrue(SingleInstanceIpc.startServer(port) { received.put(it) })

            StartupResolution.app.begin()
            assertTrue(SingleInstanceIpc.isStartupPending(port))
            assertFalse(MultiInstance.becomeSecondWindow(emptyArray()))
            assertEquals(1, MultiInstance.number)
            assertEquals(StartupInstanceAction.FORWARDED, resolveStartupInstance(emptyArray(), isRunning = { true }))
            assertEquals(emptyList(), received.poll(5, java.util.concurrent.TimeUnit.SECONDS), "the first window is brought to the front")

            StartupResolution.app.resolve()
            assertFalse(SingleInstanceIpc.isStartupPending(port))
        } finally {
            data.deleteRecursively()
        }
    }

    @Test
    fun trackerRetriesThemesCacheCleanupAndSettingsWaitForTheLocalEngine() = runBlocking {
        val ready = CompletableDeferred<Unit>()
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val jobs = listOf(
            scope.launch { retryTrackersAfterStartup(ready, wait = { events += "wait $it" }, resume = { events += "resume" }) },
            scope.launch { populateThemesWhenReady(ready, { error("no activity theme") }, { events += "app theme" }) },
            scope.launch { pruneVideoCacheWhenLocal(ready) { events += "prune" } },
            scope.launch { Warmups.takeLastRunBrowserUse(ready) { events += "browser flag" } },
        )
        assertEquals(emptyList(), events.toList(), "nothing runs before a profile is chosen")
        ready.complete(Unit)
        jobs.forEach { it.join() }
        assertTrue(events.indexOf("wait 60000") >= 0 && events.indexOf("resume") > events.indexOf("wait 60000"), events.toString())
        assertTrue(events.containsAll(listOf("app theme", "prune", "browser flag")), "one failing theme does not stop the other: $events")
    }

    @Test
    fun anExitBeforeDefaultWasChosenLeavesItsTemporaryFileListAlone() = runBlocking {
        assertEquals(2, shutdownSteps(local = false).size)
        assertEquals(3, shutdownSteps(local = true).size)
        var persisted = false
        StartupResolution.app.begin()
        val job = CoroutineScope(Dispatchers.Unconfined).launch { StartupResolution.app.awaitNotBlocking(); persisted = true }
        assertFalse(persisted, "window geometry is not written while the choice is open")
        StartupResolution.app.resolve()
        job.join()
        assertTrue(persisted)
    }

    @Test
    fun heldLinksAreCounted() {
        val opened = mutableListOf<String>()
        NativeLinks.resetForTest()
        NativeLinks.isEngineReadyForTest = { false }
        NativeLinks.openHandlerForTest = { opened += it }
        NativeLinks.open("cloudstreamapp://one")
        assertEquals(1, NativeLinks.held)
        NativeLinks.drainPending()
        assertEquals(0, NativeLinks.held)
        assertEquals(listOf("cloudstreamapp://one"), opened)
    }

    @Test
    fun anAppImageIsNotOfferedAChooser() {
        val appImage = StartupSyncPolicy.detect(emptyMap(), emptyList(), emptyMap(), 1, switchingUnsupported = true)
        assertFalse(StartupSyncPolicy.shouldQuery(appImage, launcherAvailable = true))
    }

    @Test
    fun aStartCountsAsDrawnOnlyWhenOneRendererStillHasDrawnAMomentLater() = runBlocking {
        val first = Any()
        val fallback = Any()
        val answers = ArrayDeque(
            listOf(
                FramePresentation.Evidence.Pending,
                FramePresentation.Evidence.Drawn(first),
                // the first renderer failed and Skiko built the next one
                FramePresentation.Evidence.Pending,
                FramePresentation.Evidence.Drawn(fallback),
                FramePresentation.Evidence.Drawn(fallback),
            ),
        )
        val waits = mutableListOf<Long>()
        FramePresentation.awaitDrawnFrame({ answers.removeFirst() }, { waits += it })
        assertTrue(answers.isEmpty(), "left over: ${answers.size}")
        assertEquals(listOf(250L, 1_000L, 1_000L), waits)

        var asked = 0
        FramePresentation.awaitDrawnFrame({ asked++; FramePresentation.Evidence.Unavailable }, { error("no wait") })
        assertEquals(1, asked)
    }

    @Test
    fun theBundledSkikoStillHasTheMembersThatShowADrawPass() {
        assertEquals("getRedrawer\$skiko", FramePresentation.redrawerGetter().name)
        assertEquals(Boolean::class.javaPrimitiveType, FramePresentation.firstFrameField().type)
    }
}
