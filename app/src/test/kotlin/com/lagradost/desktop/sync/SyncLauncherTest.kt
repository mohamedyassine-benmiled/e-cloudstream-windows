package com.lagradost.desktop.sync

import org.junit.After
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SyncLauncherTest {
    private val roots = mutableListOf<File>()

    @After
    fun cleanup() {
        roots.forEach { runCatching { it.deleteRecursively() } }
        roots.clear()
    }

    private class FakeProcess(val args: List<String>) : RunningSyncProcess {
        var stdout: ((String) -> Unit)? = null
        var stderr: ((String) -> Unit)? = null
        var exit: ((Int?, String?) -> Unit)? = null
        val stdin = StringBuilder()
        var stdinClosed = false
        var killed = false
        var acceptWrites = true

        override fun readLines(onStdout: (String) -> Unit, onStderr: (String) -> Unit, onExit: (exitCode: Int?, startError: String?) -> Unit) {
            stdout = onStdout
            stderr = onStderr
            exit = onExit
        }
        override fun writeStdin(text: String): Boolean {
            if (!acceptWrites || stdinClosed) return false
            stdin.append(text)
            return true
        }
        override fun closeStdin() { stdinClosed = true }
        override fun kill() { killed = true }
        fun out(line: String) = requireNotNull(stdout)(line)
        fun err(line: String) = requireNotNull(stderr)(line)
        fun finish(code: Int?, error: String? = null) = requireNotNull(exit)(code, error)
    }

    private class FakeRunner : SyncProcessRunner {
        val runCalls = mutableListOf<Pair<List<String>, Long>>()
        val runResults = ArrayDeque<SyncRunResult>()
        val launches = mutableListOf<FakeProcess>()

        fun queueRun(result: SyncRunResult) { runResults.addLast(result) }

        override fun run(args: List<String>, timeoutMs: Long): SyncRunResult {
            runCalls += args to timeoutMs
            return runResults.removeFirstOrNull() ?: SyncRunResult(0, "", "")
        }
        override fun launch(args: List<String>): RunningSyncProcess = FakeProcess(args).also { launches += it }
    }

    private fun envWithLauncher(): SyncEnvironment {
        val root = Files.createTempDirectory("ecs-sync-launcher-test").toFile().also { roots += it }
        val exe = File(root, "bin/CloudStream").also { it.parentFile.mkdirs(); it.writeText("exe") }
        val script = File(root, "eimon-sync/src/launcher.mjs").also { it.parentFile.mkdirs(); it.writeText("//") }
        File(root, "eimon-sync/node").writeText("node")
        return SyncEnvironment.resolve(
            appPath = exe.absolutePath,
            isWindows = false,
            env = mapOf("E_CLOUDSTREAM_SYNC_HOME" to File(root, "home").absolutePath),
            userHome = root.absolutePath,
        ).also { assertTrue(it.available) }
    }

    private fun waitUntil(timeoutMs: Long = 2_000L, what: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (what()) return
            Thread.sleep(10)
        }
        assertTrue(what(), "condition not reached within ${timeoutMs}ms")
    }

    @Test
    fun listProfilesRunsTheLauncherDirectlyAndParsesItsAnswer() {
        val env = envWithLauncher()
        val runner = FakeRunner()
        val launcher = RealSyncLauncher(env, runner)

        runner.queueRun(SyncRunResult(0, "Mom  p_mom123  port 53001\nDad  p_dad456  port 53002\n", ""))
        val ok = launcher.listProfiles()
        assertEquals(
            SyncListResult.Success(listOf(SyncProfile("p_mom123", "Mom", 53001), SyncProfile("p_dad456", "Dad", 53002))),
            ok,
        )
        val call = runner.runCalls.single()
        assertEquals(SyncCommands.listArgs(env), call.first)
        assertEquals(env.nodeExecutable, call.first.first())
        assertFalse(call.first.any { it.contains("cmd.exe", true) || it == "/bin/sh" || it == "sh" }, "never through a shell")
        assertEquals(RealSyncLauncher.LIST_TIMEOUT_MS, call.second)

        runner.queueRun(SyncRunResult(0, "No profiles yet.\n", ""))
        assertEquals(SyncListResult.Success(emptyList()), launcher.listProfiles())
        runner.queueRun(SyncRunResult(0, "Something unexpected\n", ""))
        assertEquals(SyncListResult.Failure("PROFILE_LIST_INVALID"), launcher.listProfiles())
        runner.queueRun(SyncRunResult(1, "", "Error (UNSAFE_PATH): folder refused\n"))
        assertEquals(SyncListResult.Failure("UNSAFE_PATH"), launcher.listProfiles())
        runner.queueRun(SyncRunResult(null, "", "", timedOut = true))
        assertEquals(SyncListResult.Failure("TIMEOUT"), launcher.listProfiles())
        runner.queueRun(SyncRunResult(null, "", "", startFailed = true))
        assertEquals(SyncListResult.Failure("START_FAILED"), launcher.listProfiles())
    }

    @Test
    fun connectSendsCodeOnStdinKeepsThePipeOpenAndCancelsWithTheCancelLine() {
        val env = envWithLauncher()
        val runner = FakeRunner()
        val launcher = RealSyncLauncher(env, runner, cancelGraceMs = 5_000L)
        val target = assertNotNull(SyncServerTarget.parse("https://192.168.50.10:8444/"))
        val events = mutableListOf<SyncConnectEvent>()
        val ends = mutableListOf<SyncConnectEnd>()
        val code = "ABCD-EFGH"

        val handle = assertNotNull(launcher.connect(target, code, { events += it }, { ends += it }))
        val proc = runner.launches.single()
        assertEquals(
            listOf(env.nodeExecutable, env.scriptFile!!.absolutePath, "connect", "192.168.50.10:8444", "--json"),
            proc.args,
        )
        assertFalse(proc.args.any { it.contains(code) || it.contains("ABCD") }, "the short code is never an argument")
        assertTrue(proc.stdin.isEmpty())
        assertFalse(handle.cancel(), "nothing to cancel before the code was requested")
        assertTrue(proc.stdin.isEmpty())

        proc.out("not JSON noise")
        proc.out("""{"event":"need-code"}""")
        assertEquals("$code\n", proc.stdin.toString())
        assertFalse(proc.stdinClosed, "stdin stays open for the cancel line after the code")
        proc.out("""{"event":"need-code"}""")
        assertEquals("$code\n", proc.stdin.toString(), "the code is never sent twice")
        proc.out("""{"event":"check-number","number":"012345"}""")
        proc.out("""{"event":"waiting"}""")

        assertTrue(handle.cancel())
        assertEquals("$code\ncancel\n", proc.stdin.toString())
        assertFalse(proc.stdinClosed, "stdin stays open while the launcher cancels")
        assertFalse(handle.cancel(), "cancel is not sent twice")

        proc.out("""{"event":"error","code":"CANCELLED"}""")
        proc.finish(1)
        assertEquals(
            listOf(
                SyncConnectEvent.NeedCode,
                SyncConnectEvent.NeedCode,
                SyncConnectEvent.CheckNumber("012345"),
                SyncConnectEvent.Waiting,
                SyncConnectEvent.Error("CANCELLED"),
            ),
            events,
        )
        assertEquals(listOf(SyncConnectEnd(1, "CANCELLED", false)), ends)
    }

    @Test
    fun connectBoundedCleanupKillsTheProcessOnlyIfCancelIsNotAnswered() {
        val env = envWithLauncher()
        val runner = FakeRunner()
        val launcher = RealSyncLauncher(env, runner, cancelGraceMs = 40L)
        val target = assertNotNull(SyncServerTarget.parse("192.168.50.10"))

        val answered = assertNotNull(launcher.connect(target, "CODE-AAAA", {}, {}))
        val p1 = runner.launches.last()
        p1.out("""{"event":"need-code"}""")
        assertTrue(answered.cancel())
        p1.out("""{"event":"error","code":"CANCELLED"}""")
        p1.finish(1)
        Thread.sleep(120)
        assertFalse(p1.killed, "an answered cancel is not killed")

        val unanswered = assertNotNull(launcher.connect(target, "CODE-BBBB", {}, {}))
        val p2 = runner.launches.last()
        p2.out("""{"event":"need-code"}""")
        assertTrue(unanswered.cancel())
        waitUntil { p2.killed }
    }

    @Test
    fun connectReportsJsonErrorsAndPlainStderrCodes() {
        val env = envWithLauncher()
        val runner = FakeRunner()
        val launcher = RealSyncLauncher(env, runner)
        val target = assertNotNull(SyncServerTarget.parse("sync.example.test"))

        val events = mutableListOf<SyncConnectEvent>()
        val ends = mutableListOf<SyncConnectEnd>()
        launcher.connect(target, "WRONG-CODE", { events += it }, { ends += it })
        val proc = runner.launches.last()
        proc.out("""{"event":"need-code"}""")
        proc.out("""{"event":"error","code":"RETIRE_REFUSED"}""")
        proc.finish(1)
        assertEquals(SyncConnectEvent.Error("RETIRE_REFUSED"), events.last())
        assertEquals(SyncConnectEnd(1, "RETIRE_REFUSED", false), ends.single())

        val ends2 = mutableListOf<SyncConnectEnd>()
        launcher.connect(target, "CODE-2222", {}, { ends2 += it })
        val proc2 = runner.launches.last()
        proc2.err("Error (SERVER_MISMATCH): This computer is already paired with a different server")
        proc2.finish(1)
        assertEquals(SyncConnectEnd(1, "SERVER_MISMATCH", false), ends2.single())

        val ends3 = mutableListOf<SyncConnectEnd>()
        launcher.connect(target, "CODE-3333", {}, { ends3 += it })
        runner.launches.last().finish(0)
        assertEquals(SyncConnectEnd(0, null, false), ends3.single(), "exit 0 without done is not a successful pairing")
    }

    @Test
    fun connectDoesNotStartWhenTheLauncherIsMissing() {
        val root = Files.createTempDirectory("ecs-sync-missing-test").toFile().also { roots += it }
        val env = SyncEnvironment.resolve(File(root, "nothing.exe").absolutePath, isWindows = true, env = mapOf("LOCALAPPDATA" to root.absolutePath), userHome = root.absolutePath)
        val runner = FakeRunner()
        val launcher = RealSyncLauncher(env, runner)
        val ends = mutableListOf<SyncConnectEnd>()
        val handoffEnds = mutableListOf<SyncOpenEnd>()
        val handoffReady = mutableListOf<Unit>()
        assertFalse(env.available)
        assertEquals(SyncListResult.Failure("LAUNCHER_MISSING"), launcher.listProfiles())
        assertEquals(SyncOpResult(false, "LAUNCHER_MISSING"), launcher.configureApp())
        val handle = launcher.connect(assertNotNull(SyncServerTarget.parse("192.168.50.10")), "ABCD-EFGH", {}, { ends += it })
        val openHandle = launcher.openHandoff("Mom", true, 4242L, { handoffReady += Unit }) { handoffEnds += it }
        assertEquals(null, handle)
        assertEquals(null, openHandle)
        assertEquals(listOf(SyncConnectEnd(null, "START_FAILED", false)), ends)
        assertEquals(listOf(SyncOpenEnd(null, "START_FAILED")), handoffEnds)
        assertTrue(handoffReady.isEmpty())
        assertTrue(runner.runCalls.isEmpty() && runner.launches.isEmpty())
    }

    @Test
    fun handoffPassesAfterExitPidAndWaitsForProceedBeforeTheAppCanExit() {
        val env = envWithLauncher()
        val runner = FakeRunner()
        val launcher = RealSyncLauncher(env, runner, abortGraceMs = 5_000L)
        val ready = mutableListOf<Unit>()
        val ends = mutableListOf<SyncOpenEnd>()

        val handle = assertNotNull(launcher.openHandoff("Living Room TV", true, 4242L, { ready += Unit }, { ends += it }))
        val proc = runner.launches.single()
        assertEquals(
            listOf(
                env.nodeExecutable, env.scriptFile!!.absolutePath,
                "open", "Living Room TV", "--after-exit", "4242", "--json", "--tv",
            ),
            proc.args,
        )
        assertTrue(proc.args.none { it.contains("cmd.exe", true) || it == "sh" || it == "/bin/sh" })
        assertTrue(ready.isEmpty())
        assertFalse(handle.writeProceed(), "proceed is never written before ready")
        assertTrue(proc.stdin.isEmpty())

        proc.out("not JSON")
        proc.out("""{"event":"ready"}""")
        assertEquals(1, ready.size)
        proc.out("""{"event":"ready"}""")
        assertEquals(1, ready.size, "ready is delivered once")
        assertTrue(handle.writeProceed())
        assertEquals("proceed\n", proc.stdin.toString())
        assertFalse(proc.stdinClosed)
        proc.finish(0)
        assertEquals(listOf(SyncOpenEnd(0, null)), ends)
    }

    @Test
    fun handoffAbortClosesStdinWithoutProceedAndBoundsCleanup() {
        val env = envWithLauncher()
        val runner = FakeRunner()
        val launcher = RealSyncLauncher(env, runner, abortGraceMs = 40L)
        val ready = mutableListOf<Unit>()
        val ends = mutableListOf<SyncOpenEnd>()

        val handle = assertNotNull(launcher.openHandoff("Mom", false, 77L, { ready += Unit }, { ends += it }))
        val proc = runner.launches.single()
        assertEquals(
            listOf(env.nodeExecutable, env.scriptFile!!.absolutePath, "open", "Mom", "--after-exit", "77", "--json"),
            proc.args,
        )
        proc.out("""{"event":"ready"}""")
        assertTrue(ready.isNotEmpty())
        handle.abort()
        assertTrue(proc.stdinClosed)
        assertEquals("", proc.stdin.toString(), "aborting never writes proceed")
        assertFalse(handle.writeProceed())
        waitUntil { proc.killed }
        assertTrue(ends.isEmpty(), "an aborted handoff has not exited yet")

        // Abort before ready also closes stdin without proceed.
        val early = assertNotNull(launcher.openHandoff("Mom", false, 78L, {}, { ends += it }))
        val p2 = runner.launches.last()
        early.abort()
        assertTrue(p2.stdinClosed)
        assertEquals("", p2.stdin.toString())
    }

    @Test
    fun handoffReportsJsonAndStderrRefusalsBeforeReady() {
        val env = envWithLauncher()
        val runner = FakeRunner()
        val launcher = RealSyncLauncher(env, runner)
        val ready = mutableListOf<Unit>()
        val ends = mutableListOf<SyncOpenEnd>()

        launcher.openHandoff("Mom", false, 99L, { ready += Unit }, { ends += it })
        val proc = runner.launches.last()
        proc.out("""{"event":"error","code":"CALLER_NOT_RUNNING"}""")
        proc.finish(1)
        assertTrue(ready.isEmpty())
        assertEquals(listOf(SyncOpenEnd(1, "CALLER_NOT_RUNNING")), ends)

        launcher.openHandoff("Mom", false, 0L, { ready += Unit }, { ends += it })
        assertEquals(SyncOpenEnd(null, "BAD_ARGS"), ends.last())
        assertEquals(1, runner.launches.size, "an invalid pid never starts the launcher")
    }

    private fun findNode(): File? {
        val win = System.getProperty("os.name").lowercase().contains("win")
        val direct = listOf(
            "E:/Dev/node/node24.23.0/node.exe", "E:/Dev/node/node.exe",
            "E:/Dev/node/node24.23.0/node", "E:/Dev/node/node",
        ).map(::File).firstOrNull { it.isFile }
        if (direct != null) return direct
        val exe = if (win) "node.exe" else "node"
        return (System.getenv("PATH") ?: "").split(File.pathSeparator).asSequence().map { File(it, exe) }.firstOrNull { it.isFile }
    }

    @Test
    fun handoffByIdUsesOpenIdArgumentsAndRejectsOptionLikeNamesOrInvalidIds() {
        val env = envWithLauncher()
        val runner = FakeRunner()
        val launcher = RealSyncLauncher(env, runner, abortGraceMs = 5_000L)
        val ready = mutableListOf<Unit>()
        val ends = mutableListOf<SyncOpenEnd>()

        val handle = assertNotNull(launcher.openHandoffById("p_two456", true, 4242L, { ready += Unit }, { ends += it }))
        val proc = runner.launches.single()
        assertEquals(
            listOf(
                env.nodeExecutable, env.scriptFile!!.absolutePath,
                "open-id", "p_two456", "--after-exit", "4242", "--json", "--tv",
            ),
            proc.args,
        )
        assertFalse("Same" in proc.args, "the display label is never an argument")
        assertTrue(ready.isEmpty())
        proc.out("""{"event":"ready"}""")
        assertEquals(1, ready.size)
        assertTrue(handle.writeProceed())
        assertEquals("proceed\n", proc.stdin.toString())
        proc.finish(0)
        assertEquals(listOf(SyncOpenEnd(0, null)), ends)

        val before = runner.launches.size
        assertEquals(null, launcher.openHandoffById("--tv", false, 4242L, {}, { ends += it }))
        assertEquals(null, launcher.openHandoffById("bad id", false, 4242L, {}, { ends += it }))
        assertEquals(null, launcher.openHandoffById("p_two456", false, 0L, {}, { ends += it }))
        assertEquals(SyncOpenEnd(null, "BAD_ARGS"), ends.last())
        assertEquals(before, runner.launches.size, "an invalid id or pid never starts the launcher")
    }

    @Test
    fun appImageDisablesConfigAndHandoffBeforeStartingAnyLauncherProcess() {
        val root = Files.createTempDirectory("ecs-sync-appimage-test").toFile().also { roots += it }
        val exe = File(root, "usr/opt/cloudstream/bin/CloudStream").also { it.parentFile.mkdirs(); it.writeText("exe") }
        File(root, "usr/opt/cloudstream/eimon-sync/src/launcher.mjs").also { it.parentFile.mkdirs(); it.writeText("//") }
        File(root, "usr/opt/cloudstream/eimon-sync/node").writeText("node")
        val env = SyncEnvironment.resolve(
            exe.absolutePath, isWindows = false,
            env = mapOf(
                "E_CLOUDSTREAM_SYNC_HOME" to File(root, "home").absolutePath,
                "E_CLOUDSTREAM_SYNC_APPIMAGE" to "1",
            ),
            userHome = root.absolutePath,
        )
        assertTrue(env.appImage && env.available)

        val runner = FakeRunner()
        val launcher = RealSyncLauncher(env, runner)
        assertEquals(SyncOpResult(false, "APPIMAGE_UNSUPPORTED"), launcher.configureApp())
        assertTrue(runner.runCalls.isEmpty(), "config --app must never be spawned from an AppImage")

        val ready = mutableListOf<Unit>()
        val ends = mutableListOf<SyncOpenEnd>()
        val handle = launcher.openHandoff("Mom", false, 4242L, { ready += Unit }) { ends += it }
        assertEquals(null, handle)
        assertTrue(runner.launches.isEmpty(), "handoff must not start a supervisor from the temporary AppImage mount")
        assertTrue(ready.isEmpty())
        assertEquals(listOf(SyncOpenEnd(null, "APPIMAGE_UNSUPPORTED")), ends)

        // Pairing and listing stay available.
        runner.queueRun(SyncRunResult(0, "Mom  p_mom123  port 53001\n", ""))
        assertTrue(launcher.listProfiles() is SyncListResult.Success)
        assertEquals(SyncCommands.listArgs(env), runner.runCalls.single().first)
        val connectEnds = mutableListOf<SyncConnectEnd>()
        launcher.connect(assertNotNull(SyncServerTarget.parse("192.168.50.10")), "ABCD-EFGH", {}, { connectEnds += it })
        assertEquals(1, runner.launches.size)
        runner.launches.last().out("""{"event":"need-code"}""")
        runner.launches.last().finish(1)
        assertEquals(SyncConnectEnd(1, "PAIR_FAILED", false), connectEnds.single())
    }

    @Test
    fun restartMarkersAreNotPassedToTheLauncher() {
        val builder = ProcessBuilder("unused")
        builder.environment()["CLOUDSTREAM_RESTART_TARGET"] = "default"
        builder.environment()["CLOUDSTREAM_RESTART_WAIT_PID"] = "12"
        builder.environment()["E_CLOUDSTREAM_SYNC_ACTIVE_PROFILE_ID"] = "p_abc"
        val env = RealSyncProcessRunner.launcherProcess(listOf("unused"), builder).environment()
        assertTrue(env.keys.none { it.startsWith("CLOUDSTREAM_RESTART_", ignoreCase = true) })
        assertEquals("p_abc", env["E_CLOUDSTREAM_SYNC_ACTIVE_PROFILE_ID"])
    }

    @Test
    fun theKillBackstopOutlastsTheControllersCancelLimit() {
        // the controller gives up on a cancel after 6 s and then says it was not confirmed
        assertTrue(RealSyncLauncher.DEFAULT_CANCEL_GRACE_MS > 6_000L)
    }

    @Test
    fun startupUsesAShorterLimitAndSkipsAHomeWithoutProfiles() {
        val env = envWithLauncher()
        val runner = FakeRunner()
        val launcher = RealSyncLauncher(env, runner)
        assertTrue(!launcher.hasConfiguredProfiles(), "no launcher home yet")
        val profiles = File(env.launcherHome, "profiles").apply { mkdirs() }
        assertTrue(!launcher.hasConfiguredProfiles(), "an empty profiles folder")
        File(profiles, "p_mom123").mkdirs()
        assertTrue(launcher.hasConfiguredProfiles())

        runner.queueRun(SyncRunResult(0, "No profiles yet.\n", ""))
        launcher.listProfilesAtStartup()
        assertEquals(RealSyncLauncher.STARTUP_LIST_TIMEOUT_MS, runner.runCalls.single().second)
        assertTrue(RealSyncLauncher.STARTUP_LIST_TIMEOUT_MS < RealSyncLauncher.LIST_TIMEOUT_MS)
    }

    @Test
    fun startupRetriesOnceOnTimeoutWhenProfilesAreConfigured() {
        val env = envWithLauncher()
        val runner = FakeRunner()
        val launcher = RealSyncLauncher(env, runner)
        val profiles = File(env.launcherHome, "profiles").apply { mkdirs() }
        File(profiles, "p_mom123").mkdirs()
        assertTrue(launcher.hasConfiguredProfiles())

        runner.queueRun(SyncRunResult(null, "", "", timedOut = true))
        runner.queueRun(SyncRunResult(0, "Mom  p_mom123  port 53001\n", ""))
        val result = launcher.listProfilesAtStartup()
        assertEquals(SyncListResult.Success(listOf(SyncProfile("p_mom123", "Mom", 53001))), result)
        assertEquals(2, runner.runCalls.size)
        assertEquals(RealSyncLauncher.STARTUP_LIST_TIMEOUT_MS, runner.runCalls[0].second)
        assertEquals(RealSyncLauncher.LIST_TIMEOUT_MS, runner.runCalls[1].second)
    }

    @Test
    fun theStartupGateDoesNotStartNodeForAHomeWithoutProfiles() {
        val fake = TestSyncLauncher(testSyncEnvironment())
        val launcher = object : SyncLauncher by fake {
            override fun hasConfiguredProfiles() = false
        }
        var proceeded = 0
        val gate = StartupSyncGate(
            launcher = launcher,
            scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
            launch = StartupSyncLaunch(),
            io = kotlinx.coroutines.Dispatchers.Unconfined,
            onProceed = { proceeded++ },
        )
        gate.start()
        assertEquals(1, proceeded)
        assertEquals(0, fake.listCalls)
    }

    @Test
    fun aGrandchildHoldingThePipesCanNotStretchTheTimeLimit() {
        if (!System.getProperty("os.name").lowercase().contains("win")) return
        val started = System.nanoTime()
        RealSyncProcessRunner.run(listOf("cmd.exe", "/d", "/c", "start /b ping -n 8 127.0.0.1"), timeoutMs = 1_000L)
        val took = (System.nanoTime() - started) / 1_000_000
        assertTrue(took < 2_500, "took $took ms")
    }

    @Test
    fun appImageVariablesInheritedByAnInstalledPackageAreIgnored() {
        val root = Files.createTempDirectory("ecs-sync-appdir-test").toFile().also { roots += it }
        val inherited = mapOf(
            "E_CLOUDSTREAM_SYNC_HOME" to File(root, "home").absolutePath,
            "APPIMAGE" to "/home/someone/Other.AppImage",
            "APPDIR" to "/tmp/.mount_OtherAb12",
            "APPIMAGE_EXTRACT_AND_RUN" to "1",
        )
        fun appImage(path: String) = SyncEnvironment.resolve(path, isWindows = false, env = inherited, userHome = root.absolutePath).appImage
        assertTrue(!appImage("/opt/cloudstream/bin/CloudStream"), "another AppImage started this installed package")
        assertTrue(!appImage("/usr/lib/cloudstream/bin/CloudStream"))
        assertTrue(appImage("/tmp/.mount_CloudAb12/usr/bin/CloudStream"), "running from the AppImage mount")
    }

    @Test
    fun realRunnerInheritsTheProcessEnvironmentForHandoffMarkers() {
        val node = findNode() ?: return
        val pathKey = System.getenv().keys.firstOrNull { it.equals("PATH", ignoreCase = true) } ?: return
        val expected = System.getenv(pathKey) ?: return
        val proc = RealSyncProcessRunner.launch(listOf(node.absolutePath, "-e", "process.stdout.write(process.env.PATH || '')"))
        val out = StringBuilder()
        val done = java.util.concurrent.CountDownLatch(1)
        var code: Int? = null
        proc.readLines({ out.append(it) }, {}, { c, _ -> code = c; done.countDown() })
        assertTrue(done.await(15, java.util.concurrent.TimeUnit.SECONDS), "environment probe did not finish")
        assertEquals(0, code)
        assertEquals(expected, out.toString(), "the child must inherit this process's environment (including launcher markers)")
    }

    @Test
    fun configureAppUsesThePackagedExecutableAndReportsKnownFailures() {
        val env = envWithLauncher()
        val runner = FakeRunner()
        val launcher = RealSyncLauncher(env, runner)

        runner.queueRun(SyncRunResult(0, "App path saved.\n", ""))
        assertEquals(SyncOpResult(true), launcher.configureApp())
        assertEquals(
            listOf(env.nodeExecutable, env.scriptFile!!.absolutePath, "config", "--app", env.appExecutable!!.absolutePath),
            runner.runCalls.single().first,
        )
        runner.queueRun(SyncRunResult(1, "", "Error (CONFIG_INVALID): Launcher config is missing or invalid\n"))
        assertEquals(SyncOpResult(false, "CONFIG_INVALID"), launcher.configureApp())
        runner.queueRun(SyncRunResult(null, "", "", timedOut = true))
        assertEquals(SyncOpResult(false, "TIMEOUT"), launcher.configureApp())
        runner.queueRun(SyncRunResult(null, "", "", startFailed = true))
        assertEquals(SyncOpResult(false, "START_FAILED"), launcher.configureApp())
    }
}
