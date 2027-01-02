package com.lagradost.desktop.sync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File
import java.nio.file.Files

/** Small shared fakes for the Sync profiles controller and UI tests. */
internal class TestConnectHandle : SyncConnectHandle {
    var killed = false
    var cancelRequests = 0
    var cancelResult = true
    override fun cancel(): Boolean {
        cancelRequests++
        return cancelResult
    }
    override fun kill() { killed = true }
}

internal class TestOpenHandle : SyncOpenHandle {
    var ready = false
    var ended = false
    var killed = false
    var aborted = false
    var proceedResult = true
    var proceedWrites = 0
    var proceedAttempts = 0
    override fun writeProceed(): Boolean {
        proceedAttempts++
        if (!ready || aborted || ended) return false
        if (!proceedResult) return false
        proceedWrites++
        return true
    }
    override fun abort() { aborted = true }
    override fun kill() { killed = true; ended = true }
}

internal class TestConnectCall(
    val target: SyncServerTarget,
    val code: String,
    val onEvent: (SyncConnectEvent) -> Unit,
    val onEnd: (SyncConnectEnd) -> Unit,
    val handle: TestConnectHandle?,
)

internal class TestOpenCall(
    val profileName: String?,
    val profileId: String?,
    val tv: Boolean,
    val afterExitPid: Long,
    val onReady: () -> Unit,
    val onEnd: (SyncOpenEnd) -> Unit,
    val handle: TestOpenHandle,
)

internal class TestSyncLauncher(override val environment: SyncEnvironment) : SyncLauncher {
    var setup = false
    var listResult: SyncListResult = SyncListResult.Success(emptyList())
    var listCalls = 0
    var configureResult = SyncOpResult(true)
    var configureCalls = 0
    val connectCalls = mutableListOf<TestConnectCall>()
    val openCalls = mutableListOf<TestOpenCall>()
    var connectHandle: TestConnectHandle? = TestConnectHandle()
    var openHandle = TestOpenHandle()

    override fun isSetupPresent(): Boolean = setup
    override fun listProfiles(): SyncListResult {
        listCalls++
        return listResult
    }
    override fun configureApp(): SyncOpResult {
        configureCalls++
        return configureResult
    }
    override fun connect(
        target: SyncServerTarget,
        code: String,
        onEvent: (SyncConnectEvent) -> Unit,
        onEnd: (SyncConnectEnd) -> Unit,
    ): SyncConnectHandle? {
        val h = connectHandle
        connectCalls += TestConnectCall(target, code, onEvent, onEnd, h)
        return h
    }
    override fun openHandoff(
        profileName: String,
        tv: Boolean,
        afterExitPid: Long,
        onReady: () -> Unit,
        onEnd: (SyncOpenEnd) -> Unit,
    ): SyncOpenHandle? {
        val h = openHandle
        openCalls += TestOpenCall(profileName, null, tv, afterExitPid, onReady, onEnd, h)
        return h
    }

    override fun openHandoffById(
        profileId: String,
        tv: Boolean,
        afterExitPid: Long,
        onReady: () -> Unit,
        onEnd: (SyncOpenEnd) -> Unit,
    ): SyncOpenHandle? {
        val h = openHandle
        openCalls += TestOpenCall(null, profileId, tv, afterExitPid, onReady, onEnd, h)
        return h
    }

    fun emitConnect(call: TestConnectCall, event: SyncConnectEvent) = call.onEvent(event)
    fun emitConnectEnd(call: TestConnectCall, end: SyncConnectEnd) = call.onEnd(end)
    fun emitReady(call: TestOpenCall = openCalls.last()) {
        call.handle.ready = true
        call.onReady()
    }
    fun emitOpenEnd(end: SyncOpenEnd, call: TestOpenCall = openCalls.last()) {
        call.handle.ended = true
        call.onEnd(end)
    }
}

/** Stands in for the app's normal close path; records proceed writes and can simulate blocked exits. */
internal class TestHandoffExit(var blocked: Boolean = false) : HandoffExit {
    enum class Mode { Accepted, Blocked }
    var mode: Mode = if (blocked) Mode.Blocked else Mode.Accepted
    var requests = 0
    var writeProceedCalls = 0
    var lastProceedResult: Boolean? = null

    override fun requestClose(writeProceed: () -> Boolean, onResult: (errorCode: String?) -> Unit) {
        requests++
        if (mode == Mode.Blocked) {
            onResult("EXIT_BLOCKED")
            return
        }
        val ok = writeProceed()
        lastProceedResult = ok
        writeProceedCalls++
        onResult(if (ok) null else "PROCEED_FAILED")
    }
}

/** A launcher environment with real (temporary) bundle files on Linux layout: `parent/bin/CloudStream` and `parent/eimon-sync`. */
internal fun testSyncEnvironment(available: Boolean = true, withAppPath: Boolean = true): SyncEnvironment {
    if (!available) {
        return if (withAppPath) {
            val root = Files.createTempDirectory("ecs-sync-ui-env").toFile()
            val exe = File(root, "CloudStream.exe").apply { writeText("exe") }
            SyncEnvironment.resolve(exe.absolutePath, isWindows = true, env = mapOf("LOCALAPPDATA" to root.absolutePath), userHome = root.absolutePath).also { root.deleteRecursively() }
        } else {
            SyncEnvironment(SyncPlatform.Linux, null, null, null, null, null)
        }
    }
    val root = Files.createTempDirectory("ecs-sync-ui-env").toFile()
    val exe = File(root, "bin/CloudStream").apply { parentFile.mkdirs(); writeText("exe") }
    File(root, "eimon-sync/src/launcher.mjs").apply { parentFile.mkdirs(); writeText("//") }
    File(root, "eimon-sync/node").writeText("node")
    val home = File(root, "home")
    return SyncEnvironment.resolve(
        exe.absolutePath, isWindows = false,
        env = mapOf("E_CLOUDSTREAM_SYNC_HOME" to home.absolutePath), userHome = root.absolutePath,
    ).also {
        // The resolved environment only holds paths; the temp files are not needed by fakes.
        root.deleteRecursively()
    }
}

internal fun testSyncController(
    launcher: SyncLauncher,
    exit: HandoffExit = TestHandoffExit(),
    currentPid: Long = 4242L,
    cancelTimeoutMs: Long = 60_000L,
    readyTimeoutMs: Long = 60_000L,
): SyncProfilesController =
    SyncProfilesController(
        launcher = launcher,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        io = Dispatchers.Unconfined,
        exit = exit,
        currentPid = currentPid,
        cancelTimeoutMs = cancelTimeoutMs,
        readyTimeoutMs = readyTimeoutMs,
    )
