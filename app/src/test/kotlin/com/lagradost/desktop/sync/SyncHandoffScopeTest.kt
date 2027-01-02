package com.lagradost.desktop.sync

import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SyncHandoffScopeTest {
    private val roots = mutableListOf<File>()

    @After
    fun cleanup() {
        roots.forEach { runCatching { it.deleteRecursively() } }
        roots.clear()
    }

    private class FakeProcess(val args: List<String>) : RunningSyncProcess {
        var stdout: ((String) -> Unit)? = null
        var exit: ((Int?, String?) -> Unit)? = null
        val stdin = StringBuilder()
        var stdinClosed = false
        var killed = false

        override fun readLines(onStdout: (String) -> Unit, onStderr: (String) -> Unit, onExit: (exitCode: Int?, startError: String?) -> Unit) {
            stdout = onStdout
            exit = onExit
        }
        override fun writeStdin(text: String): Boolean {
            if (stdinClosed) return false
            stdin.append(text)
            return true
        }
        override fun closeStdin() { stdinClosed = true }
        override fun kill() { killed = true }
        fun out(line: String) = requireNotNull(stdout)(line)
        fun finish(code: Int?, error: String? = null) = requireNotNull(exit)(code, error)
    }

    private class RecordingRunner : SyncProcessRunner {
        val runCalls = mutableListOf<List<String>>()
        val launches = mutableListOf<FakeProcess>()

        override fun run(args: List<String>, timeoutMs: Long): SyncRunResult {
            runCalls += args
            return SyncRunResult(0, "", "")
        }
        override fun launch(args: List<String>): RunningSyncProcess = FakeProcess(args).also { launches += it }
    }

    private val systemdEnv = mapOf("INVOCATION_ID" to "5d0149bfa2c34b79bccb13074001eb20", "XDG_RUNTIME_DIR" to "/run/user/1000")
    private val systemdRunPresent: (String) -> Boolean = { it == "systemd-run" }

    @Test
    fun linuxServiceWithSystemdRunGetsTheScopeWrapper() {
        assertEquals(
            listOf("systemd-run", "--user", "--scope", "--quiet", "--collect", "--"),
            SyncHandoffScope.prefix("Linux", systemdEnv, systemdRunPresent),
        )
    }

    @Test
    fun theSessionBusVariableAloneIsEnoughForSystemdRun() {
        val env = mapOf("INVOCATION_ID" to "abc", "DBUS_SESSION_BUS_ADDRESS" to "unix:path=/run/user/1000/bus")
        assertEquals(SyncHandoffScope.PREFIX, SyncHandoffScope.prefix("Linux", env, systemdRunPresent))
    }

    @Test
    fun windowsAndMacOsNeverGetTheWrapperEvenInsideASystemdLikeEnvironment() {
        for (os in listOf("Windows 11", "Windows Server 2022", "Mac OS X", "Darwin")) {
            assertTrue(SyncHandoffScope.prefix(os, systemdEnv, systemdRunPresent).isEmpty(), os)
        }
        assertTrue(SyncHandoffScope.prefix(null, systemdEnv, systemdRunPresent).isEmpty())
    }

    @Test
    fun anAppNotStartedAsASystemdServiceKeepsTheCurrentCommand() {
        assertTrue(SyncHandoffScope.prefix("Linux", systemdEnv - "INVOCATION_ID", systemdRunPresent).isEmpty())
        assertTrue(SyncHandoffScope.prefix("Linux", systemdEnv + ("INVOCATION_ID" to "   "), systemdRunPresent).isEmpty())
    }

    @Test
    fun withoutAUserBusSystemdRunCannotReachTheUserManagerSoTheCommandIsUnchanged() {
        assertTrue(SyncHandoffScope.prefix("Linux", mapOf("INVOCATION_ID" to "x"), systemdRunPresent).isEmpty())
        assertTrue(SyncHandoffScope.prefix("Linux", systemdEnv + ("XDG_RUNTIME_DIR" to ""), systemdRunPresent).isEmpty())
    }

    @Test
    fun missingSystemdRunFallsBackToTheCurrentCommand() {
        val asked = mutableListOf<String>()
        val prefix = SyncHandoffScope.prefix("Linux", systemdEnv) { asked += it; false }
        assertTrue(prefix.isEmpty())
        assertEquals(listOf("systemd-run"), asked)
    }

    @Test
    fun wrapAddsThePrefixOnlyWhenThereIsOne() {
        val args = listOf("/opt/app/eimon-sync/node", "launcher.mjs", "open-id", "p_two456", "--after-exit", "4242", "--json")
        assertEquals(args, SyncHandoffScope.wrap(emptyList(), args))
        assertEquals(SyncHandoffScope.PREFIX + args, SyncHandoffScope.wrap(SyncHandoffScope.PREFIX, args))
        assertEquals(emptyList(), SyncHandoffScope.wrap(SyncHandoffScope.PREFIX, emptyList()))
    }

    @Test
    fun onPathFindsOnlyAnExistingFileInAPathDirectory() {
        val dir = Files.createTempDirectory("ecs-scope-path-test").toFile().also { roots += it }
        assertFalse(SyncHandoffScope.onPath("systemd-run", null))
        assertFalse(SyncHandoffScope.onPath("systemd-run", ""))
        assertFalse(SyncHandoffScope.onPath("systemd-run", dir.absolutePath))
        val program = File(dir, "systemd-run").also { it.writeText("#!/bin/sh\n") }
        program.setExecutable(true)
        assumeTrue(program.canExecute())
        val path = listOf(File(dir, "missing").absolutePath, dir.absolutePath).joinToString(File.pathSeparator)
        assertTrue(SyncHandoffScope.onPath("systemd-run", path))
        assertFalse(SyncHandoffScope.onPath("systemctl", path))
    }

    @Test
    fun handoffsCarryThePrefixAndKeepTheCancelAndAbortPathsWorking() {
        val env = envWithLauncher()
        val runner = RecordingRunner()
        val launcher = RealSyncLauncher(env, runner, abortGraceMs = 40L, handoffPrefix = SyncHandoffScope.PREFIX)
        val node = requireNotNull(env.nodeExecutable)
        val script = env.scriptFile!!.absolutePath

        val ready = mutableListOf<Unit>()
        val ends = mutableListOf<SyncOpenEnd>()
        val handle = assertNotNull(launcher.openHandoffById("p_two456", true, 4242L, { ready += Unit }, { ends += it }))
        val proc = runner.launches.single()
        assertEquals(
            SyncHandoffScope.PREFIX + listOf(node, script, "open-id", "p_two456", "--after-exit", "4242", "--json", "--tv"),
            proc.args,
        )
        proc.out("""{"event":"ready"}""")
        assertEquals(1, ready.size)
        assertTrue(handle.writeProceed())
        assertEquals("proceed\n", proc.stdin.toString())
        proc.finish(0)
        assertEquals(listOf(SyncOpenEnd(0, null)), ends)

        // abort still closes stdin and the bounded kill still reaches the process handle
        val aborted = assertNotNull(launcher.openHandoff("Mom", false, 77L, {}, { ends += it }))
        val p2 = runner.launches.last()
        assertEquals(SyncHandoffScope.PREFIX + listOf(node, script, "open", "Mom", "--after-exit", "77", "--json"), p2.args)
        aborted.abort()
        assertTrue(p2.stdinClosed)
        assertEquals("", p2.stdin.toString())
        waitUntil { p2.killed }
    }

    @Test
    fun otherLauncherCommandsNeverGetThePrefix() {
        val env = envWithLauncher()
        val runner = RecordingRunner()
        val launcher = RealSyncLauncher(env, runner, handoffPrefix = SyncHandoffScope.PREFIX)

        launcher.listProfiles()
        assertEquals(SyncCommands.listArgs(env), runner.runCalls.single())

        val target = assertNotNull(SyncServerTarget.parse("192.168.50.10"))
        launcher.connect(target, "ABCD-EFGH", {}, {})
        assertEquals(SyncCommands.connectArgs(env, target), runner.launches.single().args)
    }

    @Test
    fun withoutAPrefixTheHandoffCommandIsUnchanged() {
        val env = envWithLauncher()
        val runner = RecordingRunner()
        val launcher = RealSyncLauncher(env, runner)
        launcher.openHandoff("Mom", false, 9L, {}, {})
        assertEquals(SyncCommands.openHandoffArgs(env, "Mom", false, 9L), runner.launches.single().args)
    }

    private fun envWithLauncher(): SyncEnvironment {
        val root = Files.createTempDirectory("ecs-sync-scope-test").toFile().also { roots += it }
        val exe = File(root, "bin/CloudStream").also { it.parentFile.mkdirs(); it.writeText("exe") }
        File(root, "eimon-sync/src/launcher.mjs").also { it.parentFile.mkdirs(); it.writeText("//") }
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
}
