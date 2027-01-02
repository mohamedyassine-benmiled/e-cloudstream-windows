package com.lagradost.desktop.sync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Normal-startup Sync profile chooser policy and gate: no Default UI/engine before the choice, stable-id handoffs, safe failures. */
class StartupSyncChooserTest {
    private val mom = SyncProfile("p_mom123", "Mom", 53001)
    private val sameOne = SyncProfile("p_one123", "Same", 53002)
    private val sameTwo = SyncProfile("p_two456", "Same", 53003)
    private val optionName = SyncProfile("p_opt789", "--tv", 53004)

    // Harness with a mutable counter readable after the gate acts.
    private class GateBox(
        val launcher: TestSyncLauncher,
        val exit: TestHandoffExit,
        val gate: StartupSyncGate,
        val counter: IntArray,
        val logs: MutableList<String>,
    )

    private fun box(
        launcher: TestSyncLauncher = TestSyncLauncher(testSyncEnvironment()),
        launch: StartupSyncLaunch = StartupSyncLaunch(),
        tv: Boolean = false,
        exit: TestHandoffExit = TestHandoffExit(),
    ): GateBox {
        val logs = mutableListOf<String>()
        val counter = intArrayOf(0)
        val gate = StartupSyncGate(
            launcher = launcher,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            launch = launch,
            tv = { tv },
            io = Dispatchers.Unconfined,
            exit = exit,
            currentPid = 4242L,
            readyTimeoutMs = 60_000L,
            onProceed = { counter[0]++ },
            onLog = { logs += it },
        )
        gate.start()
        return GateBox(launcher, exit, gate, counter, logs)
    }

    @Test
    fun policySkipsSupervisorTargetedRestartOpenTargetsSecondaryWindowsAndCustomProfileOptions() {
        assertTrue(StartupSyncPolicy.shouldQuery(StartupSyncLaunch(), launcherAvailable = true))
        assertFalse(StartupSyncPolicy.shouldQuery(StartupSyncLaunch(), launcherAvailable = false))

        val skipped = listOf(
            StartupSyncPolicy.detect(mapOf("E_CLOUDSTREAM_SYNC_ACTIVE_PROFILE_ID" to "p_x123"), emptyList(), emptyMap(), 1, false),
            StartupSyncPolicy.detect(mapOf("eimon_sync_supervisor_pid" to "123"), emptyList(), emptyMap(), 1, false),
            StartupSyncPolicy.detect(emptyMap(), listOf("--open-id", "p_x123"), emptyMap(), 1, false),
            StartupSyncPolicy.detect(emptyMap(), listOf("--open-id=p_x123"), emptyMap(), 1, false),
            StartupSyncPolicy.detect(emptyMap(), listOf("open-id", "p_x123"), emptyMap(), 1, false),
            StartupSyncPolicy.detect(mapOf("JAVA_TOOL_OPTIONS" to "-Dcloudstream.data=C:/tmp/x"), emptyList(), emptyMap(), 1, false),
            StartupSyncPolicy.detect(emptyMap(), emptyList(), mapOf("cloudstream.ipcport" to "53000"), 1, false),
            StartupSyncPolicy.detect(mapOf("CLOUDSTREAM_RESTART_WAIT_PID" to "987"), emptyList(), emptyMap(), 1, false),
            StartupSyncPolicy.detect(mapOf("CLOUDSTREAM_RESTART_TARGET" to "default"), emptyList(), emptyMap(), 1, false),
            StartupSyncPolicy.detect(emptyMap(), emptyList(), emptyMap(), 2, false),
            StartupSyncPolicy.detect(emptyMap(), listOf("movie.mkv"), emptyMap(), 1, false),
            StartupSyncPolicy.detect(emptyMap(), listOf("cloudstreamapp://open"), emptyMap(), 1, false),
            // Explicitly targeted local launch/preview only; the saved StartProfile preference is not this.
            StartupSyncPolicy.detect(emptyMap(), emptyList(), emptyMap(), 1, explicitLocalTarget = true),
        )
        skipped.forEachIndexed { index, launch ->
            assertFalse(StartupSyncPolicy.shouldQuery(launch, launcherAvailable = true), "case $index must skip the chooser")
        }
        assertTrue(StartupSyncPolicy.shouldQuery(StartupSyncPolicy.detect(emptyMap(), listOf("--tv"), emptyMap(), 1, false), true))
        assertTrue(StartupSyncPolicy.shouldQuery(StartupSyncPolicy.detect(emptyMap(), listOf("--no-tv"), emptyMap(), 1, false), true))
    }

    @Test
    fun noProfilesLauncherFailureOrUnavailableLauncherContinuesNormalStartup() {
        val empty = TestSyncLauncher(testSyncEnvironment()).apply { listResult = SyncListResult.Success(emptyList()) }
        val emptyBox = box(empty)
        assertEquals(StartupSyncPhase.Skipped, emptyBox.gate.phase)
        assertEquals(1, emptyBox.counter[0])
        assertEquals(1, empty.listCalls)
        assertTrue(empty.openCalls.isEmpty() && empty.configureCalls == 0)

        val failed = TestSyncLauncher(testSyncEnvironment()).apply { listResult = SyncListResult.Failure("TIMEOUT") }
        val failedBox = box(failed)
        assertEquals(StartupSyncPhase.Skipped, failedBox.gate.phase)
        assertEquals(1, failedBox.counter[0])
        assertEquals(1, failed.listCalls)
        assertTrue(failedBox.logs.any { "TIMEOUT" in it })

        val missing = TestSyncLauncher(testSyncEnvironment(available = false)).apply { listResult = SyncListResult.Success(listOf(mom)) }
        val missingBox = box(missing)
        assertEquals(StartupSyncPhase.Skipped, missingBox.gate.phase)
        assertEquals(1, missingBox.counter[0])
        assertEquals(0, missing.listCalls)
        assertTrue(missing.openCalls.isEmpty())
        missingBox.gate.chooseSynced(mom)
        assertTrue(missing.openCalls.isEmpty(), "no handoff is possible when the launcher is missing")
    }

    @Test
    fun skippedLaunchesNeverQueryTheLauncherOrBlockTheEngine() {
        val launches = listOf(
            StartupSyncLaunch(supervised = true),
            StartupSyncLaunch(targetedArguments = true),
            StartupSyncLaunch(customProfileOptions = true),
            StartupSyncLaunch(explicitRestart = true),
            StartupSyncLaunch(secondaryWindow = true),
            StartupSyncLaunch(openTargetArgument = true),
            StartupSyncLaunch(explicitLocalTarget = true),
        )
        for (launch in launches) {
            val launcher = TestSyncLauncher(testSyncEnvironment()).apply { listResult = SyncListResult.Success(listOf(mom)) }
            val b = box(launcher, launch = launch)
            assertEquals(StartupSyncPhase.Skipped, b.gate.phase)
            assertEquals(1, b.counter[0])
            assertEquals(0, launcher.listCalls)
            assertTrue(launcher.openCalls.isEmpty())
        }
    }

    @Test
    fun chooserOffersAllSyncedProfilesAndDoesNotStartTheEngineUntilDefaultIsChosen() {
        val launcher = TestSyncLauncher(testSyncEnvironment()).apply {
            listResult = SyncListResult.Success(listOf(mom, sameOne, sameTwo, optionName))
        }
        val b = box(launcher)
        b.gate.start()
        assertEquals(StartupSyncPhase.Choosing, b.gate.phase)
        assertEquals(listOf(mom, sameOne, sameTwo, optionName), b.gate.profiles)
        assertEquals(1, launcher.listCalls, "the list is queried once")
        assertEquals(0, b.counter[0], "the local engine/Default UI is not started while choosing")
        assertEquals(0, launcher.configureCalls)
        assertTrue(launcher.openCalls.isEmpty() && b.exit.requests == 0)

        b.gate.chooseDefault()
        assertEquals(StartupSyncPhase.Skipped, b.gate.phase)
        assertEquals(1, b.counter[0], "Default continues the existing local startup")
        b.gate.chooseDefault()
        b.gate.chooseSynced(mom)
        assertEquals(1, b.counter[0], "a resolved chooser never fires again")
        assertTrue(launcher.openCalls.isEmpty() && launcher.configureCalls == 0)
        assertEquals(0, launcher.listCalls - 1)
    }

    @Test
    fun syncedChoiceUsesStableOpenIdForDuplicateLabelsAndOptionLikeNamesAndConfirmedShutdownHandoff() {
        val launcher = TestSyncLauncher(testSyncEnvironment()).apply {
            listResult = SyncListResult.Success(listOf(mom, sameOne, sameTwo, optionName))
        }
        val exit = TestHandoffExit()
        val b = box(launcher, tv = true, exit = exit)
        assertEquals(StartupSyncPhase.Choosing, b.gate.phase)

        b.gate.chooseSynced(sameTwo)
        assertEquals(1, launcher.configureCalls)
        val call = launcher.openCalls.single()
        assertEquals("p_two456", call.profileId)
        assertNull(call.profileName, "the display label is never sent for a switch")
        assertTrue(call.tv)
        assertEquals(4242L, call.afterExitPid)
        assertEquals(0, b.counter[0], "no local startup when a synced profile is chosen")
        assertEquals(0, exit.requests, "nothing closes before the launcher is ready")
        assertEquals(StartupSyncPhase.Choosing, b.gate.phase)

        launcher.emitReady(call)
        assertEquals(1, exit.requests)
        assertEquals(1, exit.writeProceedCalls)
        assertEquals(true, exit.lastProceedResult)
        assertEquals(1, call.handle.proceedWrites)
        assertEquals(true, b.gate.controller.launchState?.closing)
        assertFalse(call.handle.aborted)
        assertEquals(0, b.counter[0], "choosing synced closes the app; it never opens Default")
        b.gate.chooseDefault()
        assertEquals(0, b.counter[0], "Default can not be started once the closing handoff is underway")

        // An option-like display name is safe too: only its id reaches the launcher arguments.
        val launcher2 = TestSyncLauncher(testSyncEnvironment()).apply { listResult = SyncListResult.Success(listOf(optionName)) }
        val b2 = box(launcher2, tv = false)
        b2.gate.chooseSynced(optionName)
        val call2 = launcher2.openCalls.single()
        assertEquals("p_opt789", call2.profileId)
        assertNull(call2.profileName)
        assertFalse(call2.tv)
    }

    @Test
    fun unknownOrTamperedProfileIsIgnoredWithoutStartingAHandoff() {
        val launcher = TestSyncLauncher(testSyncEnvironment()).apply { listResult = SyncListResult.Success(listOf(mom)) }
        val b = box(launcher)
        b.gate.chooseSynced(SyncProfile("p_evil99", "Mom", 53001))
        b.gate.chooseSynced(SyncProfile("p_mom123", "Changed", 53001))
        assertTrue(launcher.openCalls.isEmpty())
        assertEquals(0, launcher.configureCalls)
        assertEquals(StartupSyncPhase.Choosing, b.gate.phase)
    }

    @Test
    fun handoffFailureBeforeReadyReturnsToChooserWithoutStartingDefaultAndCanRetryOrPickDefault() {
        val launcher = TestSyncLauncher(testSyncEnvironment()).apply { listResult = SyncListResult.Success(listOf(mom)) }
        val exit = TestHandoffExit()
        val b = box(launcher, exit = exit)
        b.gate.chooseSynced(mom)
        val call = launcher.openCalls.single()
        launcher.emitOpenEnd(SyncOpenEnd(1, "OFFLINE"), call)
        assertEquals(StartupSyncPhase.Choosing, b.gate.phase)
        assertEquals(0, b.counter[0], "a failed handoff does not fall through to the local app on its own")
        assertEquals("OFFLINE", b.gate.controller.launchState?.errorCode)
        assertTrue("Offline" in b.gate.controller.launchState?.message.orEmpty() || "server" in b.gate.controller.launchState?.message.orEmpty())
        assertEquals(0, exit.requests)

        b.gate.chooseSynced(mom)
        assertEquals(2, launcher.openCalls.size, "the chooser allows a retry after a safe failure")
        assertEquals(StartupSyncPhase.Choosing, b.gate.phase)
        b.gate.chooseDefault()
        assertEquals(StartupSyncPhase.Choosing, b.gate.phase, "Default waits while another handoff is preparing")
        assertEquals(0, b.counter[0])
        launcher.emitOpenEnd(SyncOpenEnd(1, "OFFLINE"), launcher.openCalls.last())
        b.gate.chooseDefault()
        assertEquals(StartupSyncPhase.Skipped, b.gate.phase)
        assertEquals(1, b.counter[0], "Default still works after a failed synced attempt")
    }

    @Test
    fun blockedShutdownReturnsToChooserWithErrorAndNeverWritesProceedOrOpensDefault() {
        val launcher = TestSyncLauncher(testSyncEnvironment()).apply { listResult = SyncListResult.Success(listOf(mom)) }
        val exit = TestHandoffExit(blocked = true)
        val b = box(launcher, exit = exit)
        b.gate.chooseSynced(mom)
        val call = launcher.openCalls.single()
        launcher.emitReady(call)
        assertEquals(0, exit.writeProceedCalls)
        assertEquals(0, call.handle.proceedWrites)
        assertTrue(call.handle.aborted)
        assertEquals(0, b.counter[0])
        assertEquals(StartupSyncPhase.Choosing, b.gate.phase)
        assertEquals("EXIT_BLOCKED", b.gate.controller.launchState?.errorCode)
        b.gate.chooseDefault()
        assertEquals(StartupSyncPhase.Skipped, b.gate.phase)
        assertEquals(1, b.counter[0])
    }

    @Test
    fun appImageShowsSyncedProfilesButRefusesHandoffHonestlyAndLeavesDefaultAvailable() {
        val env = testSyncEnvironment().copy(appImage = true)
        val launcher = TestSyncLauncher(env).apply { listResult = SyncListResult.Success(listOf(mom)) }
        val exit = TestHandoffExit()
        val b = box(launcher, exit = exit)
        assertEquals(StartupSyncPhase.Choosing, b.gate.phase)
        b.gate.chooseSynced(mom)
        assertEquals(StartupSyncPhase.Choosing, b.gate.phase)
        assertEquals("APPIMAGE_UNSUPPORTED", b.gate.controller.launchState?.errorCode)
        assertEquals(SyncMessages.APPIMAGE_NOTE, b.gate.controller.launchState?.message)
        assertEquals(0, launcher.configureCalls, "config --app must not run from a temporary AppImage mount")
        assertTrue(launcher.openCalls.isEmpty())
        assertEquals(0, exit.requests)
        assertEquals(0, b.counter[0])
        b.gate.chooseDefault()
        assertEquals(StartupSyncPhase.Skipped, b.gate.phase)
        assertEquals(1, b.counter[0])
    }

    @Test
    fun realLauncherCommandByProfileIdNeverUsesTheDisplayName() {
        val env = SyncEnvironment(SyncPlatform.Linux, null, "/opt/cloudstream/eimon-sync/node", java.io.File("/opt/cloudstream/eimon-sync/src/launcher.mjs"), null, null, appImage = false)
        assertEquals(
            listOf(
                env.nodeExecutable, env.scriptFile!!.absolutePath,
                "open-id", "p_two456", "--after-exit", "4242", "--json", "--tv",
            ),
            SyncCommands.openIdHandoffArgs(env, sameTwo.id, tv = true, afterExitPid = 4242L),
        )
        assertTrue(SyncCommands.openIdHandoffArgs(env, "--tv", tv = false, afterExitPid = 4242L).isEmpty())
        assertTrue(SyncCommands.openIdHandoffArgs(env, "bad id", tv = false, afterExitPid = 4242L).isEmpty())
        assertTrue(SyncCommands.openIdHandoffArgs(env.copy(appImage = true), sameTwo.id, tv = false, afterExitPid = 4242L).isEmpty())
        assertTrue(SyncCommands.openIdHandoffArgs(env, sameTwo.id, tv = false, afterExitPid = 0L).isEmpty())
    }
}
