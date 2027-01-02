package com.lagradost.desktop.platform

import com.lagradost.desktop.StartupInstanceAction
import com.lagradost.desktop.resolveStartupInstance
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The single-instance port acts only on a sender that read the secret of the running app */
class SingleInstanceIpcTest {
    private lateinit var data: File
    private var port = 0
    private var previousData: String? = null
    private var previousIpcPort: String? = null

    @BeforeTest
    fun setUp() {
        previousData = System.getProperty("cloudstream.data")
        previousIpcPort = System.getProperty("cloudstream.ipcport")
        data = File.createTempFile("ipc", "").also { it.delete(); it.mkdirs() }
        port = ServerSocket(0).use { it.localPort }
        System.setProperty("cloudstream.data", data.absolutePath)
        System.setProperty("cloudstream.ipcport", port.toString())
        MultiInstance.resetForTest()
    }

    @AfterTest
    fun tearDown() {
        SingleInstanceIpc.stopServer()
        SingleInstanceIpc.startupPending = { com.lagradost.desktop.sync.StartupResolution.app.blocking }
        MultiInstance.resetForTest()
        if (previousData != null) System.setProperty("cloudstream.data", previousData) else System.clearProperty("cloudstream.data")
        if (previousIpcPort != null) System.setProperty("cloudstream.ipcport", previousIpcPort) else System.clearProperty("cloudstream.ipcport")
        data.deleteRecursively()
    }

    private fun raw(vararg lines: String): String? = Socket(InetAddress.getByName("127.0.0.1"), port).use { s ->
        s.soTimeout = 3000
        val out = s.getOutputStream().bufferedWriter()
        for (l in lines) out.write(l + "\n")
        out.flush()
        runCatching { s.getInputStream().bufferedReader().readLine() }.getOrNull()
    }

    @Test
    fun startupStatusDistinguishesPendingReadyAndUnknownIncludingMissingToken() {
        assertEquals(SingleInstanceIpc.StartupStatus.UNKNOWN, SingleInstanceIpc.startupStatus(port, 1, 0), "unoccupied port")
        assertTrue(SingleInstanceIpc.startServer())
        SingleInstanceIpc.startupPending = { true }
        assertEquals(SingleInstanceIpc.StartupStatus.PENDING, SingleInstanceIpc.startupStatus(port, 1, 0))
        SingleInstanceIpc.startupPending = { false }
        assertEquals(SingleInstanceIpc.StartupStatus.READY, SingleInstanceIpc.startupStatus(port, 1, 0))
        assertTrue(File(data, "ipc-$port.token").delete())
        assertEquals(SingleInstanceIpc.StartupStatus.UNKNOWN, SingleInstanceIpc.startupStatus(port, 1, 0), "occupied port without token")
    }

    @Test
    fun theAppsOwnSenderIsAnswered() {
        val got = CountDownLatch(1)
        var received: List<String> = emptyList()
        assertTrue(SingleInstanceIpc.startServer { received = it; got.countDown() })
        assertTrue(File(data, "ipc-$port.token").isFile, "the secret is written to the data folder")
        assertTrue(SingleInstanceIpc.sendArgsToExistingInstance(arrayOf("cloudstreamapp://example")))
        assertTrue(got.await(3, TimeUnit.SECONDS))
        assertEquals(listOf("cloudstreamapp://example"), received)
    }

    @Test
    fun aSenderWithoutTheSecretIsRefused() {
        var called = false
        assertTrue(SingleInstanceIpc.startServer { called = true })
        assertEquals("ERR", raw("CS_IPC_ARGS", "cloudstreamapp://evil", ""))
        assertEquals("ERR", raw("CS_IPC_ARGS2 wrong-secret", "cloudstreamapp://evil", ""))
        val token = File(data, "ipc-$port.token").readText().trim()
        // an oversized first line is dropped without being read to the end
        assertEquals(null, runCatching { raw("x".repeat(100_000)) }.getOrNull().takeIf { it == "OK" })
        Thread.sleep(200)
        assertFalse(called, "nothing was acted on")
        assertEquals("OK", raw("CS_IPC_ARGS2 $token", "cloudstreamapp://fine", ""))
    }

    @Test
    fun bindCollisionReturnsFailureAndDoesNotLeaveUnregisteredServer() {
        ServerSocket(port, 50, InetAddress.getByName("127.0.0.1")).use {
            assertFalse(SingleInstanceIpc.startServer(port), "bind collision must return false")
            assertFalse(SingleInstanceIpc.isBound(), "failed bind must not leave server marked bound")
        }
        assertTrue(SingleInstanceIpc.startServer(port), "bind should succeed once port is free")
        assertTrue(SingleInstanceIpc.isBound())
    }

    @Test
    fun argumentsBufferedBeforeCallbackAreDeliveredInArrivalOrder() {
        assertTrue(SingleInstanceIpc.startServer())
        assertTrue(SingleInstanceIpc.sendArgsToExistingInstance(arrayOf("cloudstreamapp://first")))
        assertTrue(SingleInstanceIpc.sendArgsToExistingInstance(arrayOf("cloudstreamapp://second")))
        assertTrue(SingleInstanceIpc.sendArgsToExistingInstance(arrayOf("cloudstreamapp://third", "extra")))

        val delivered = Collections.synchronizedList(mutableListOf<List<String>>())
        val initialLatch = CountDownLatch(3)
        val liveLatch = CountDownLatch(4)
        SingleInstanceIpc.setOnArgsReceived { args ->
            delivered.add(args)
            initialLatch.countDown()
            liveLatch.countDown()
        }

        assertTrue(initialLatch.await(3, TimeUnit.SECONDS), "queued messages must drain when callback attaches")
        assertEquals(
            listOf(
                listOf("cloudstreamapp://first"),
                listOf("cloudstreamapp://second"),
                listOf("cloudstreamapp://third", "extra"),
            ),
            delivered.toList(),
        )

        assertTrue(SingleInstanceIpc.sendArgsToExistingInstance(arrayOf("cloudstreamapp://fourth")))
        assertTrue(liveLatch.await(3, TimeUnit.SECONDS), "subsequent live messages must also be delivered")
        assertEquals(listOf("cloudstreamapp://fourth"), delivered.last())
    }

    @Test
    fun sendArgsRetriesWhileTokenFileInitializes() {
        assertTrue(SingleInstanceIpc.startServer())
        val tokenFile = File(data, "ipc-$port.token")
        assertTrue(tokenFile.delete(), "remove token file to simulate early startup window")

        val writerThread = thread(name = "delayed-token-writer", isDaemon = true) {
            Thread.sleep(150)
            SingleInstanceIpc.ensureTokenFile()
        }

        assertTrue(
            SingleInstanceIpc.sendArgsToExistingInstance(arrayOf("cloudstreamapp://delayed-token")),
            "sender should retry briefly while token file initializes",
        )
        writerThread.join(2000)

        val got = CountDownLatch(1)
        var received: List<String> = emptyList()
        SingleInstanceIpc.setOnArgsReceived { received = it; got.countDown() }
        assertTrue(got.await(3, TimeUnit.SECONDS))
        assertEquals(listOf("cloudstreamapp://delayed-token"), received)
    }

    @Test
    fun concurrentSlotClaimingNeverAssignsDuplicatePrimaryOrSecondarySlots() {
        val reserved = (1..6).map { ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")) }
        val ports = reserved.map { it.localPort }
        reserved.forEach { it.close() }

        val workers = 4
        val barrier = CyclicBarrier(workers)
        val claimedSlots = Collections.synchronizedList(mutableListOf<Int>())
        val boundSockets = Collections.synchronizedList(mutableListOf<ServerSocket>())

        try {
            val threads = (1..workers).map { idx ->
                thread(name = "slot-racer-$idx") {
                    barrier.await(5, TimeUnit.SECONDS)
                    val slot = MultiInstance.claimSlot(1..ports.size) { candidate ->
                        val sock = SingleInstanceIpc.tryBind(ports[candidate - 1]) ?: return@claimSlot false
                        boundSockets.add(sock)
                        true
                    }
                    assertNotNull(slot, "each racing instance should claim a free slot")
                    claimedSlots.add(slot)
                }
            }
            threads.forEach { it.join(5000) }

            assertEquals(workers, claimedSlots.size)
            assertEquals(1, claimedSlots.count { it == 1 }, "at most one instance may claim primary slot 1")
            assertEquals(workers, claimedSlots.toSet().size, "no two instances may share any slot port")
        } finally {
            boundSockets.forEach { runCatching { it.close() } }
        }
    }

    @Test
    fun unknownOccupiedPrimaryNeverAuthorizesASecondaryWindow() {
        ServerSocket(52525, 50, InetAddress.getByName("127.0.0.1")).use {
            assertFalse(MultiInstance.becomeSecondWindow(emptyArray()), "an older or tokenless primary cannot prove startup is ready")
            assertEquals(1, MultiInstance.number)
            assertFalse(SingleInstanceIpc.isBound())
        }
    }

    @Test
    fun becomeSecondWindowSkipsOccupiedPortAndBindsNextSlotAtomically() {
        assertTrue(SingleInstanceIpc.startServer(52525))
        SingleInstanceIpc.startupPending = { false }
        ServerSocket(MultiInstance.portOf(2), 50, InetAddress.getByName("127.0.0.1")).use {
            assertTrue(MultiInstance.becomeSecondWindow(emptyArray()))
            assertEquals(3, MultiInstance.number)
            assertTrue(SingleInstanceIpc.isBound())
            assertEquals(MultiInstance.portOf(3).toString(), System.getProperty("cloudstream.ipcport"))
            assertTrue(SingleInstanceIpc.isRunning(MultiInstance.portOf(3)))
        }
    }

    @Test
    fun coldStartSkipsSecondWindowAndIpcForwarding() {
        var becomeSecondWindowCalled = false
        var sendArgsCalled = false

        val action = resolveStartupInstance(
            args = arrayOf("cloudstreamapp://example"),
            isRunning = { false },
            becomeSecondWindow = {
                becomeSecondWindowCalled = true
                true
            },
            sendArgs = {
                sendArgsCalled = true
                true
            },
        )

        assertEquals(StartupInstanceAction.START_PRIMARY, action)
        assertFalse(becomeSecondWindowCalled, "becomeSecondWindow should not run on cold start")
        assertFalse(sendArgsCalled, "sendArgs should not run on cold start")
    }

    @Test
    fun runningInstanceStartsSecondWindowWithoutForwardingArgs() {
        var receivedSecondWindowArgs: List<String>? = null
        var sendArgsCalled = false

        val action = resolveStartupInstance(
            args = emptyArray(),
            isRunning = { true },
            becomeSecondWindow = {
                receivedSecondWindowArgs = it.toList()
                true
            },
            sendArgs = {
                sendArgsCalled = true
                true
            },
        )

        assertEquals(StartupInstanceAction.START_SECOND_WINDOW, action)
        assertEquals(emptyList(), receivedSecondWindowArgs)
        assertFalse(sendArgsCalled, "sendArgs should not run when opening a second window")
    }

    @Test
    fun runningInstanceForwardsArgsWhenNotOpeningSecondWindow() {
        var receivedSecondWindowArgs: List<String>? = null
        var receivedForwardedArgs: List<String>? = null

        val action = resolveStartupInstance(
            args = arrayOf("cloudstreamapp://example"),
            isRunning = { true },
            becomeSecondWindow = {
                receivedSecondWindowArgs = it.toList()
                false
            },
            sendArgs = {
                receivedForwardedArgs = it.toList()
                true
            },
        )

        assertEquals(StartupInstanceAction.FORWARDED, action)
        assertEquals(listOf("cloudstreamapp://example"), receivedSecondWindowArgs)
        assertEquals(listOf("cloudstreamapp://example"), receivedForwardedArgs)
    }

    @Test
    fun runningInstanceFallsBackToPrimaryWhenForwardingReturnsFalse() {
        var becomeSecondWindowCalled = false
        var sendArgsCalled = false

        val action = resolveStartupInstance(
            args = arrayOf("cloudstreamapp://example"),
            isRunning = { true },
            becomeSecondWindow = {
                becomeSecondWindowCalled = true
                false
            },
            sendArgs = {
                sendArgsCalled = true
                false
            },
        )

        assertEquals(StartupInstanceAction.START_PRIMARY, action)
        assertTrue(becomeSecondWindowCalled, "becomeSecondWindow should be checked when an instance is running")
        assertTrue(sendArgsCalled, "sendArgs should be attempted when becomeSecondWindow returns false")
    }

    /** A listener that answers every connection with ERR: it does not know this data folder's token */
    private fun refusingListener(listenPort: Int): ServerSocket {
        val server = ServerSocket(listenPort, 50, InetAddress.getByName("127.0.0.1"))
        thread(name = "refusing-listener-$listenPort", isDaemon = true) {
            while (!server.isClosed) {
                try {
                    server.accept().use { sock ->
                        sock.soTimeout = 2000
                        runCatching { sock.getInputStream().bufferedReader().readLine() }
                        sock.getOutputStream().write("ERR\n".toByteArray())
                        sock.getOutputStream().flush()
                    }
                } catch (_: Throwable) {
                }
            }
        }
        return server
    }

    @Test
    fun foreignListenerThatRefusesOurTokenDoesNotStopAStartBesideIt() {
        // this data folder had a primary before (a stale token), and now another program holds its first port
        File(data, "ipc-52525.token").writeText("0123456789abcdef")
        refusingListener(52525).use {
            assertEquals(SingleInstanceIpc.StartupStatus.UNKNOWN, MultiInstance.firstWindowStatus())
            assertFalse(MultiInstance.becomeSecondWindow(emptyArray()), "a refusing owner is never joined as a window of this folder")
            assertFalse(SingleInstanceIpc.sendArgsToExistingInstance(arrayOf("cloudstreamapp://x"), 52525, timeoutMs = 2000), "refused, not forwarded")
            assertTrue(MultiInstance.startBesideOtherOwner(arrayOf("cloudstreamapp://x"), SingleInstanceIpc.StartupStatus.UNKNOWN))
            assertEquals(2, MultiInstance.number)
            assertEquals(MultiInstance.portOf(2).toString(), System.getProperty("cloudstream.ipcport"))
            assertTrue(SingleInstanceIpc.isBound(), "the window of its own holds its slot")
        }
    }

    @Test
    fun silentListenerDoesNotHoldForwardingPastItsDeadline() {
        val silent = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")) // accepts the connection, never answers
        silent.use {
            File(data, "ipc-${it.localPort}.token").writeText("0123456789abcdef")
            val startedNs = System.nanoTime()
            assertFalse(SingleInstanceIpc.sendArgsToExistingInstance(arrayOf("cloudstreamapp://x"), it.localPort, timeoutMs = 1000))
            val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
            assertTrue(elapsedMs < 2500, "forwarding must give up at its deadline (1000 ms), took ${elapsedMs}ms")
        }
    }

    @Test
    fun silentOwnerOfTheFirstPortIsAbandonedAndTheStartGoesBeside() {
        File(data, "ipc-52525.token").writeText("0123456789abcdef")
        ServerSocket(52525, 50, InetAddress.getByName("127.0.0.1")).use { // never answers
            val startedNs = System.nanoTime()
            assertEquals(SingleInstanceIpc.StartupStatus.UNKNOWN, MultiInstance.firstWindowStatus())
            val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
            assertTrue(elapsedMs < 6000, "the status probe has a deadline, took ${elapsedMs}ms")
            assertTrue(MultiInstance.startBesideOtherOwner(emptyArray(), SingleInstanceIpc.StartupStatus.UNKNOWN))
            assertEquals(2, MultiInstance.number)
        }
    }

    @Test
    fun pendingPrimaryOfTheSameFolderNeverLetsASecondWindowOpenBeside() {
        assertTrue(SingleInstanceIpc.startServer(52525))
        SingleInstanceIpc.startupPending = { true }
        val first = MultiInstance.firstWindowStatus()
        assertEquals(SingleInstanceIpc.StartupStatus.PENDING, first)
        assertFalse(MultiInstance.becomeSecondWindow(emptyArray()), "the profile choice of the primary is open: no Default beside it")
        assertFalse(MultiInstance.startBesideOtherOwner(emptyArray(), first), "a pending primary is never bypassed")
        assertEquals(1, MultiInstance.number)
    }

    @Test
    fun aRefusingForeignListenerOnTheFirstPortDoesNotKeepResetUnavailable() {
        File(data, "ipc-52525.token").writeText("0123456789abcdef")
        refusingListener(52525).use {
            assertTrue(MultiInstance.startBesideOtherOwner(emptyArray(), SingleInstanceIpc.StartupStatus.UNKNOWN)) // this window is number 2
            assertFalse(MultiInstance.otherWindowsRunning(), "another program that refuses this folder's token is not a window of it")
        }
    }

    @Test
    fun aWindowOfThisFolderOnTheFirstPortKeepsResetUnavailable() {
        assertTrue(SingleInstanceIpc.startServer(52525))
        SingleInstanceIpc.startupPending = { false }
        assertTrue(MultiInstance.becomeSecondWindow(emptyArray(), SingleInstanceIpc.StartupStatus.READY)) // this window is number 2
        assertTrue(MultiInstance.otherWindowsRunning(), "the first window of this folder must keep a reset unavailable")
    }
}
