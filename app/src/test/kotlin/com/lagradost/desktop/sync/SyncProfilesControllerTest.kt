package com.lagradost.desktop.sync

import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncProfilesControllerTest {
    private val mom = SyncProfile("p_mom123", "Mom", 53001)
    private val target = assertNotNull(SyncServerTarget.parse("192.168.50.10:8444"))

    private fun waitUntil(timeoutMs: Long = 2_000L, what: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (what()) return
            Thread.sleep(10)
        }
        assertTrue(what(), "condition not reached within ${timeoutMs}ms")
    }

    private fun controller(
        launcher: TestSyncLauncher,
        exit: TestHandoffExit = TestHandoffExit(),
        pid: Long = 4242L,
        cancelTimeoutMs: Long = 60_000L,
        readyTimeoutMs: Long = 60_000L,
    ): SyncProfilesController = testSyncController(launcher, exit, pid, cancelTimeoutMs, readyTimeoutMs)

    @Test
    fun refreshLoadsProfilesAndSetupState() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        launcher.setup = true
        launcher.listResult = SyncListResult.Success(listOf(mom))
        val c = controller(launcher)
        assertTrue(c.setupFound)
        c.refresh()
        assertEquals(1, launcher.listCalls)
        assertEquals(listOf(mom), c.profiles)
        assertNull(c.profilesError)
        assertFalse(c.profilesLoading)

        launcher.listResult = SyncListResult.Failure("PROFILE_LIST_INVALID")
        c.refresh()
        assertEquals("The synced profiles could not be read: the launcher's answer was not understood.", c.profilesError)
        assertEquals(listOf(mom), c.profiles, "the last good list stays visible when a refresh fails")
    }

    @Test
    fun unavailableLauncherShowsNoProfilesAndNeverCallsTheCli() {
        val launcher = TestSyncLauncher(testSyncEnvironment(available = false))
        val exit = TestHandoffExit()
        val c = controller(launcher, exit)
        c.refresh()
        assertFalse(c.environment.available)
        assertEquals(0, launcher.listCalls)
        assertTrue(c.profiles.isEmpty())
        assertNull(c.profilesError)

        c.serverInput = "192.168.50.10"
        c.codeInput = "ABCD-EFGH"
        c.connect()
        assertEquals(SyncPairStage.Failed, c.pairState.stage)
        assertEquals("LAUNCHER_MISSING", c.pairState.errorCode)
        assertTrue("not bundled" in c.pairState.message.orEmpty())
        assertTrue(launcher.connectCalls.isEmpty())

        c.switchProfile(mom, tv = true)
        assertEquals("LAUNCHER_MISSING", c.launchState?.errorCode)
        assertTrue("not bundled" in c.launchState?.message.orEmpty())
        assertTrue(launcher.openCalls.isEmpty())
        assertEquals(0, exit.requests)
    }

    @Test
    fun connectValidatesAddressAndCodeBeforeStartingTheProcess() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        val c = controller(launcher)

        c.serverInput = "http://192.168.50.10:8444"
        c.codeInput = "ABCD-EFGH"
        c.connect()
        assertEquals("BAD_TARGET", c.pairState.errorCode)
        assertEquals(SyncMessages.INVALID_SERVER_HINT, c.pairState.message)
        assertTrue(launcher.connectCalls.isEmpty())

        c.serverInput = "192.168.50.10"
        c.codeInput = "   "
        c.connect()
        assertEquals("CODE_REQUIRED", c.pairState.errorCode)
        assertTrue(launcher.connectCalls.isEmpty())

        c.codeInput = "A".repeat(65)
        c.connect()
        assertEquals("BAD_CODE", c.pairState.errorCode)
        assertTrue(launcher.connectCalls.isEmpty())
    }

    @Test
    fun pairingShowsCheckNumberWaitsForApprovalAndRefreshesProfilesOnDone() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        val c = controller(launcher)
        c.serverInput = "https://192.168.50.10:8444/"
        c.codeInput = "  ABCD-EFGH  "
        c.connect()

        val call = launcher.connectCalls.single()
        assertEquals(target, call.target)
        assertEquals("ABCD-EFGH", call.code, "the code is trimmed before it goes to stdin")
        assertEquals(SyncPairStage.Starting, c.pairState.stage)
        assertTrue(c.pairState.active)
        assertNull(c.pairState.checkNumber)

        launcher.emitConnect(call, SyncConnectEvent.NeedCode)
        launcher.emitConnect(call, SyncConnectEvent.CheckNumber("012345"))
        assertEquals(SyncPairStage.CheckNumber, c.pairState.stage)
        assertEquals("012345", c.pairState.checkNumber)
        assertEquals("012 345", SyncFormat.checkNumber(c.pairState.checkNumber!!))

        launcher.emitConnect(call, SyncConnectEvent.Waiting)
        assertEquals(SyncPairStage.Waiting, c.pairState.stage)
        assertEquals("012345", c.pairState.checkNumber, "the number stays visible while waiting")
        assertTrue(c.pairState.active)

        launcher.listResult = SyncListResult.Success(listOf(mom))
        launcher.emitConnect(call, SyncConnectEvent.Done)
        assertEquals(SyncPairStage.Done, c.pairState.stage)
        assertEquals(SyncMessages.PAIRED, c.pairState.message)
        assertEquals("", c.codeInput, "the code is dropped once it was used")
        assertFalse(c.pairState.active)
        assertEquals(1, launcher.listCalls)
        assertEquals(listOf(mom), c.profiles)
        assertTrue(c.setupFound)
        assertFalse(call.handle?.killed ?: false)

        // late callbacks from the exiting process change nothing
        launcher.emitConnect(call, SyncConnectEvent.Error("PAIR_FAILED"))
        launcher.emitConnectEnd(call, SyncConnectEnd(0, null, true))
        assertEquals(SyncPairStage.Done, c.pairState.stage)
        assertEquals(1, launcher.listCalls)
    }

    @Test
    fun pairingErrorsUseFriendlyMessagesAndIgnoreLateEvents() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        val c = controller(launcher)
        c.serverInput = "192.168.50.10"
        c.codeInput = "WRONG-CODE"
        c.connect()
        val call = launcher.connectCalls.single()
        launcher.emitConnect(call, SyncConnectEvent.NeedCode)
        launcher.emitConnect(call, SyncConnectEvent.Error("RETIRE_REFUSED"))
        assertEquals(SyncPairStage.Failed, c.pairState.stage)
        assertEquals("RETIRE_REFUSED", c.pairState.errorCode)
        assertTrue("previous working setup was restored" in c.pairState.message.orEmpty())
        assertEquals("", c.codeInput)
        assertFalse(c.pairState.active)

        launcher.emitConnect(call, SyncConnectEvent.CheckNumber("123456"))
        launcher.emitConnectEnd(call, SyncConnectEnd(1, "RETIRE_REFUSED", false))
        assertEquals(SyncPairStage.Failed, c.pairState.stage)
        assertNull(c.pairState.checkNumber)

        c.codeInput = "CODE-2222"
        c.connect()
        val second = launcher.connectCalls.last()
        assertEquals(SyncPairStage.Starting, c.pairState.stage)
        launcher.emitConnectEnd(second, SyncConnectEnd(1, "PROFILE_GRANT_MISSING", false))
        assertEquals("PROFILE_GRANT_MISSING", c.pairState.errorCode)
        assertTrue("select all profiles" in c.pairState.message.orEmpty())

        c.codeInput = "CODE-3333"
        c.connect()
        launcher.emitConnectEnd(launcher.connectCalls.last(), SyncConnectEnd(0, null, false))
        assertEquals("PAIR_FAILED", c.pairState.errorCode)
        assertTrue(c.profiles.isEmpty())
    }

    @Test
    fun cancelAfterCodeSendsCancelLineAwaitsCancelledAndIgnoresLateEvents() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        val c = controller(launcher)
        c.serverInput = "192.168.50.10"
        c.codeInput = "ABCD-EFGH"
        c.connect()
        val call = launcher.connectCalls.single()
        val handle = assertNotNull(call.handle)
        launcher.emitConnect(call, SyncConnectEvent.NeedCode)
        launcher.emitConnect(call, SyncConnectEvent.CheckNumber("123456"))
        launcher.emitConnect(call, SyncConnectEvent.Waiting)

        c.cancelPairing()
        assertEquals(1, handle.cancelRequests, "cancel goes as the cancel line, not an immediate kill")
        assertFalse(handle.killed)
        assertEquals(SyncPairStage.Cancelling, c.pairState.stage)
        assertTrue(c.pairState.active)
        assertEquals("123456", c.pairState.checkNumber)
        // pressing cancel again while cancelling does nothing
        c.cancelPairing()
        assertEquals(1, handle.cancelRequests)

        launcher.emitConnect(call, SyncConnectEvent.Error("CANCELLED"))
        assertEquals(SyncPairStage.Cancelled, c.pairState.stage)
        assertEquals(SyncMessages.CANCELLED, c.pairState.message)
        assertEquals("", c.codeInput)
        assertFalse(c.pairState.active)
        assertFalse(handle.killed, "the launcher answered and exits on its own")

        launcher.emitConnect(call, SyncConnectEvent.Done)
        launcher.emitConnectEnd(call, SyncConnectEnd(1, "CANCELLED", false))
        assertEquals(SyncPairStage.Cancelled, c.pairState.stage)
        assertTrue(c.profiles.isEmpty())
    }

    @Test
    fun cancelFinishesAsDoneWhenApprovalRacedIn() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        val c = controller(launcher)
        c.serverInput = "192.168.50.10"
        c.codeInput = "ABCD-EFGH"
        c.connect()
        val call = launcher.connectCalls.single()
        launcher.emitConnect(call, SyncConnectEvent.NeedCode)
        launcher.emitConnect(call, SyncConnectEvent.Waiting)

        c.cancelPairing()
        assertEquals(SyncPairStage.Cancelling, c.pairState.stage)
        launcher.listResult = SyncListResult.Success(listOf(mom))
        launcher.emitConnect(call, SyncConnectEvent.Done)
        assertEquals(SyncPairStage.Done, c.pairState.stage, "a completed approval is not reported as cancelled")
        assertEquals(SyncMessages.PAIRED, c.pairState.message)
        assertEquals(listOf(mom), c.profiles)
        assertEquals("", c.codeInput)
        assertFalse(call.handle?.killed ?: false)
    }

    @Test
    fun cancelDuringConfirmationThatCannotBeAcknowledgedIsNotReportedAsCancelled() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        val c = controller(launcher)
        c.serverInput = "192.168.50.10"
        c.codeInput = "ABCD-EFGH"
        c.connect()
        val call = launcher.connectCalls.single()
        launcher.emitConnect(call, SyncConnectEvent.NeedCode)
        launcher.emitConnect(call, SyncConnectEvent.Waiting)

        c.cancelPairing()
        assertEquals(SyncPairStage.Cancelling, c.pairState.stage)
        // The owner approved while the cancel was in flight and confirmation could not be verified.
        launcher.emitConnect(call, SyncConnectEvent.Error("CONFIRM_PENDING"))
        assertEquals(SyncPairStage.Failed, c.pairState.stage, "an unacknowledged cancel must not claim pairing was cancelled")
        assertEquals("CONFIRM_PENDING", c.pairState.errorCode)
        assertTrue("will be finished the next time E-Cloudstream Sync runs" in c.pairState.message.orEmpty())
        assertFalse(c.pairState.active)
        assertEquals("", c.codeInput)
        launcher.emitConnectEnd(call, SyncConnectEnd(1, "CONFIRM_PENDING", false))
        assertEquals(SyncPairStage.Failed, c.pairState.stage)
    }

    @Test
    fun cancelBeforeCodeStopsTheProcessDirectly() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        launcher.connectHandle?.cancelResult = false
        val c = controller(launcher)
        c.serverInput = "192.168.50.10"
        c.codeInput = "ABCD-EFGH"
        c.connect()
        val handle = assertNotNull(launcher.connectHandle)
        c.cancelPairing()
        assertEquals(1, handle.cancelRequests)
        assertTrue(handle.killed, "before the code is sent there is no session to cancel")
        assertEquals(SyncPairStage.Cancelled, c.pairState.stage)
        assertEquals(SyncMessages.CANCELLED, c.pairState.message)
        assertEquals("", c.codeInput)
    }

    @Test
    fun cancelWithoutATerminalAnswerIsBoundedAndKilled() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        val c = controller(launcher, cancelTimeoutMs = 30L)
        c.serverInput = "192.168.50.10"
        c.codeInput = "ABCD-EFGH"
        c.connect()
        val call = launcher.connectCalls.single()
        val handle = assertNotNull(call.handle)
        launcher.emitConnect(call, SyncConnectEvent.NeedCode)
        launcher.emitConnect(call, SyncConnectEvent.Waiting)

        c.cancelPairing()
        assertEquals(SyncPairStage.Cancelling, c.pairState.stage)
        assertFalse(handle.killed)
        waitUntil { c.pairState.stage == SyncPairStage.Cancelled }
        assertTrue(handle.killed)
        assertFalse(c.pairState.active)
        assertEquals("", c.codeInput)
        // the launcher never answered: this must not claim that nothing was saved
        assertEquals(SyncMessages.CANCEL_UNCONFIRMED, c.pairState.message)
        assertEquals("CANCEL_UNCONFIRMED", c.pairState.errorCode)
        // a late terminal event after the bounded fallback changes nothing
        launcher.emitConnect(call, SyncConnectEvent.Error("CANCELLED"))
        assertEquals(SyncPairStage.Cancelled, c.pairState.stage)
    }

    @Test
    fun aProcessThatEndsDuringACancelWithoutAnAnswerIsNotACleanCancel() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        val c = controller(launcher)
        c.serverInput = "192.168.50.10"
        c.codeInput = "ABCD-EFGH"
        c.connect()
        val call = launcher.connectCalls.single()
        launcher.emitConnect(call, SyncConnectEvent.Waiting)
        c.cancelPairing()
        val listed = launcher.listCalls
        launcher.emitConnectEnd(call, SyncConnectEnd(1, "PAIR_FAILED", false))
        assertEquals(SyncMessages.CANCEL_UNCONFIRMED, c.pairState.message)
        assertEquals(listed + 1, launcher.listCalls, "the profiles are read again: the pairing may have gone through")
    }

    @Test
    fun aFailedPairingReadsTheProfilesAgain() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        val c = controller(launcher)
        c.serverInput = "192.168.50.10"
        c.codeInput = "ABCD-EFGH"
        c.connect()
        launcher.listResult = SyncListResult.Success(listOf(SyncProfile("p_new123", "New", 53001)))
        launcher.emitConnect(launcher.connectCalls.single(), SyncConnectEvent.Error("REVOKE_PENDING"))
        assertEquals(SyncPairStage.Failed, c.pairState.stage)
        assertEquals(listOf("p_new123"), c.profiles.map { it.id })
    }

    @Test
    fun launcherProcessesAreStartedOnTheIoDispatcher() {
        val fake = TestSyncLauncher(testSyncEnvironment())
        val io = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "test-io") }
        val threads = java.util.concurrent.CopyOnWriteArrayList<String>()
        val launcher = object : SyncLauncher by fake {
            override fun connect(target: SyncServerTarget, code: String, onEvent: (SyncConnectEvent) -> Unit, onEnd: (SyncConnectEnd) -> Unit): SyncConnectHandle? {
                threads += Thread.currentThread().name
                return fake.connect(target, code, onEvent, onEnd)
            }

            override fun openHandoffById(profileId: String, tv: Boolean, afterExitPid: Long, onReady: () -> Unit, onEnd: (SyncOpenEnd) -> Unit): SyncOpenHandle? {
                threads += Thread.currentThread().name
                return fake.openHandoffById(profileId, tv, afterExitPid, onReady, onEnd)
            }
        }
        try {
            val c = SyncProfilesController(
                launcher,
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
                io = io.asCoroutineDispatcher(),
                exit = TestHandoffExit(),
            )
            c.serverInput = "192.168.50.10"
            c.codeInput = "ABCD-EFGH"
            c.connect()
            waitUntil { threads.size == 1 }
            c.switchProfile(SyncProfile("p_new123", "New", 53001), tv = false)
            waitUntil { threads.size == 2 }
            assertTrue(threads.all { it.startsWith("test-io") }, threads.toString())
        } finally {
            io.shutdownNow()
        }
    }

    @Test
    fun aPageLeftWhileTheHandoffProcessStartsStillAbortsIt() {
        val fake = TestSyncLauncher(testSyncEnvironment())
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Unconfined)
        lateinit var c: SyncProfilesController
        val launcher = object : SyncLauncher by fake {
            override fun openHandoffById(profileId: String, tv: Boolean, afterExitPid: Long, onReady: () -> Unit, onEnd: (SyncOpenEnd) -> Unit): SyncOpenHandle? {
                // the page goes away while the process is being started: its scope is cancelled with it
                c.onLeaving()
                scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
                return fake.openHandoffById(profileId, tv, afterExitPid, onReady, onEnd)
            }
        }
        c = SyncProfilesController(launcher, scope, io = kotlinx.coroutines.Dispatchers.Unconfined, exit = TestHandoffExit())
        c.switchProfile(SyncProfile("p_new123", "New", 53001), tv = false)
        assertTrue(fake.openCalls.single().handle.aborted)
    }

    @Test
    fun leavingStopsPairingAndAbortsAHandoffThatIsNotClosingYet() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        val c = controller(launcher)
        c.serverInput = "192.168.50.10"
        c.codeInput = "ABCD-EFGH"
        c.connect()
        val call = launcher.connectCalls.single()
        val handle = assertNotNull(call.handle)
        c.onLeaving()
        assertTrue(handle.killed)
        assertEquals("", c.codeInput)
        launcher.emitConnect(call, SyncConnectEvent.Done)
        assertFalse(c.pairState.stage == SyncPairStage.Done)

        // Handoff still preparing: leaving closes stdin before proceed (bounded abort) and never requests close.
        val launcher2 = TestSyncLauncher(testSyncEnvironment())
        val exit2 = TestHandoffExit()
        val c2 = controller(launcher2, exit2)
        c2.switchProfile(mom, tv = false)
        val open = launcher2.openCalls.single()
        assertTrue(c2.launchState?.busy == true)
        c2.onLeaving()
        assertTrue(open.handle.aborted, "a not-yet-ready handoff is aborted when the page closes")
        assertFalse(open.handle.killed)
        assertEquals(0, exit2.requests)
        launcher2.emitReady(open)
        assertFalse(open.handle.ready && open.handle.proceedWrites > 0)
        assertEquals(0, exit2.writeProceedCalls)
    }

    @Test
    fun leavingDuringClosingLeavesTheHandoffAlone() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        val exit = TestHandoffExit()
        val c = controller(launcher, exit)
        c.switchProfile(mom, tv = false)
        val open = launcher.openCalls.single()
        launcher.emitReady(open)
        assertEquals(1, exit.requests)
        assertTrue(c.launchState?.closing == true)
        c.onLeaving()
        assertFalse(open.handle.aborted, "a close already underway must not be aborted by disposal")
        assertFalse(open.handle.killed)
    }

    @Test
    fun handoffValidatesConfiguresAppAndPassesTheCurrentPidAndTvFlag() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        val exit = TestHandoffExit()
        val c = controller(launcher, exit, pid = 4242L)

        c.switchProfile(mom, tv = true)
        assertEquals(1, launcher.configureCalls)
        val call = launcher.openCalls.single()
        assertEquals("p_mom123", call.profileId)
        assertNull(call.profileName, "switching selects the stable id, never the display label")
        assertTrue(call.tv)
        assertEquals(4242L, call.afterExitPid)
        assertTrue(c.launchState?.busy == true)
        assertFalse(c.launchState?.closing ?: true)
        assertEquals("Mom", c.launchState?.profileName)
        assertEquals(0, exit.requests, "nothing closes before the launcher is ready")
        assertEquals(0, call.handle.proceedAttempts)

        // A second request while the first handoff is preparing is ignored.
        c.switchProfile(mom, tv = true)
        assertEquals(1, launcher.openCalls.size)
        assertEquals(1, launcher.configureCalls)
    }

    @Test
    fun handoffReadyRunsTheNormalExitPathWhichWritesProceed() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        val exit = TestHandoffExit()
        val c = controller(launcher, exit)
        c.switchProfile(mom, tv = false)
        val call = launcher.openCalls.single()

        launcher.emitReady(call)
        assertEquals(1, exit.requests)
        assertEquals(1, exit.writeProceedCalls)
        assertEquals(true, exit.lastProceedResult)
        assertEquals(1, call.handle.proceedWrites, "proceed is written once, from inside the close path")
        assertFalse(call.handle.aborted)
        assertEquals(true, c.launchState?.closing)
        assertEquals(true, c.launchState?.busy)
        // Launcher exit after closing was accepted does not turn the UI into an error.
        launcher.emitOpenEnd(SyncOpenEnd(0, null), call)
        assertEquals(true, c.launchState?.closing)
        assertNull(c.launchState?.errorCode)
    }

    @Test
    fun blockedExitNeverWritesProceedAbortsTheLauncherAndKeepsTheAppRunning() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        val exit = TestHandoffExit()
        exit.mode = TestHandoffExit.Mode.Blocked
        val c = controller(launcher, exit)
        c.switchProfile(mom, tv = false)
        val call = launcher.openCalls.single()

        launcher.emitReady(call)
        assertEquals(1, exit.requests)
        assertEquals(0, exit.writeProceedCalls, "a blocked exit never writes proceed")
        assertEquals(0, call.handle.proceedWrites)
        assertTrue(call.handle.aborted, "the launcher is aborted (stdin closed before proceed)")
        assertEquals(false, c.launchState?.busy)
        assertEquals(false, c.launchState?.closing)
        assertEquals("EXIT_BLOCKED", c.launchState?.errorCode)
        assertTrue("left open" in c.launchState?.message.orEmpty())
        assertTrue("unsaved work" in c.launchState?.message.orEmpty())
    }

    @Test
    fun refusedProceedWriteAbortsTheHandoffAndReportsTheAppStayedOpen() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        launcher.openHandle.proceedResult = false
        val exit = TestHandoffExit()
        val c = controller(launcher, exit)
        c.switchProfile(mom, tv = false)
        val call = launcher.openCalls.single()

        launcher.emitReady(call)
        assertEquals(1, exit.writeProceedCalls)
        assertEquals(false, exit.lastProceedResult)
        assertEquals(0, call.handle.proceedWrites)
        assertTrue(call.handle.aborted)
        assertEquals("PROCEED_FAILED", c.launchState?.errorCode)
        assertEquals(false, c.launchState?.busy)
        assertTrue("stayed open" in c.launchState?.message.orEmpty())
    }

    @Test
    fun failureBeforeReadyLeavesTheAppRunningWithoutRequestingAClose() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        val exit = TestHandoffExit()
        val c = controller(launcher, exit)
        c.switchProfile(mom, tv = true)
        val call = launcher.openCalls.single()

        launcher.emitOpenEnd(SyncOpenEnd(1, "CALLER_NOT_RUNNING"), call)
        assertEquals(0, exit.requests)
        assertEquals(0, exit.writeProceedCalls)
        assertEquals(0, call.handle.proceedAttempts)
        assertEquals("CALLER_NOT_RUNNING", c.launchState?.errorCode)
        assertEquals(false, c.launchState?.busy)
        assertTrue("could not verify this window" in c.launchState?.message.orEmpty())

        // A second attempt is allowed after the failure.
        launcher.emitOpenEnd(SyncOpenEnd(1, "APP_RUNNING"))
        assertEquals(SyncPairStage.Idle, c.pairState.stage)
        c.switchProfile(mom, tv = true)
        assertEquals(2, launcher.openCalls.size)
    }

    @Test
    fun readyTimeoutAbortsBeforeExitAndLeavesTheAppRunning() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        val exit = TestHandoffExit()
        val c = controller(launcher, exit, readyTimeoutMs = 30L)
        c.switchProfile(mom, tv = false)
        val call = launcher.openCalls.single()

        waitUntil { c.launchState?.errorCode == "TIMEOUT" }
        assertTrue(call.handle.aborted)
        assertEquals(0, exit.requests)
        assertEquals(0, call.handle.proceedAttempts)
        assertEquals(false, c.launchState?.busy)
        assertTrue("not ready in time" in c.launchState?.message.orEmpty())
        // ready arriving after the timeout is ignored
        launcher.emitReady(call)
        assertEquals(0, exit.requests)
    }

    @Test
    fun appImageRefusesHandoffBeforeConfigOrClosingAndKeepsPairing() {
        val launcher = TestSyncLauncher(testSyncEnvironment().copy(appImage = true))
        val exit = TestHandoffExit()
        val c = controller(launcher, exit)
        c.serverInput = "192.168.50.10"
        c.codeInput = "ABCD-EFGH"
        c.connect()
        val call = launcher.connectCalls.single()
        launcher.emitConnect(call, SyncConnectEvent.NeedCode)
        launcher.emitConnect(call, SyncConnectEvent.Waiting)

        c.switchProfile(mom, tv = true)
        assertEquals(0, launcher.configureCalls, "config --app must not run for a temporary AppImage path")
        assertTrue(launcher.openCalls.isEmpty(), "no handoff supervisor is started from the AppImage mount")
        assertEquals(0, exit.requests, "the app is never asked to close")
        assertEquals("APPIMAGE_UNSUPPORTED", c.launchState?.errorCode)
        assertEquals(false, c.launchState?.busy)
        assertTrue("temporary AppImage mount" in c.launchState?.message.orEmpty())
        assertTrue("installed package" in c.launchState?.message.orEmpty())
        // Existing pairing progress and the form are untouched.
        assertEquals(SyncPairStage.Waiting, c.pairState.stage)
        assertEquals("ABCD-EFGH", c.codeInput)
    }

    @Test
    fun configureFailureStopsBeforeTheHandoffProcessStarts() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        launcher.configureResult = SyncOpResult(false, "CONFIG_INVALID")
        val exit = TestHandoffExit()
        val c = controller(launcher, exit)
        c.switchProfile(mom, tv = false)
        assertEquals(0, launcher.openCalls.size)
        assertEquals(0, exit.requests)
        assertEquals("CONFIG_INVALID", c.launchState?.errorCode)
        assertTrue("settings file could not be read" in c.launchState?.message.orEmpty())
        assertEquals(false, c.launchState?.busy)
    }
}
