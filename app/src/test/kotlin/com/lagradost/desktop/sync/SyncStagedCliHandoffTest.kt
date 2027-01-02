package com.lagradost.desktop.sync

import org.junit.AssumptionViolatedException
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Real staged handoff through the sibling e-cloudstream-sync CLI: real Node, real launcher.mjs,
 * a dummy app and a synthetic launcher home in a temp folder. No real app, server, profile or
 * installation is used; the "server" is an unreachable loopback address so the launcher takes its
 * documented offline path. Skipped when the sibling repository, Node or the dummy-app compiler is
 * not available on this machine.
 */
class SyncStagedCliHandoffTest {
    private val windows = System.getProperty("os.name").lowercase().contains("win")

    private fun findNode(): File? {
        val names = if (windows) listOf("node.exe") else listOf("node")
        val direct = buildList {
            System.getenv("EIMON_SYNC_NODE")?.let { add(File(it)) }
            add(File("E:/Dev/node/node24.23.0/node.exe"))
            add(File("E:/Dev/node/node.exe"))
            add(File("E:/Dev/node/node24.23.0/node"))
            add(File("E:/Dev/node/node"))
        }.firstOrNull { it.isFile }
        if (direct != null) return direct
        val path = System.getenv("PATH") ?: return null
        return path.split(File.pathSeparator).asSequence().flatMap { dir -> names.asSequence().map { File(dir, it) } }.firstOrNull { it.isFile }
    }

    private fun findLauncher(): File? {
        val cwd = File(System.getProperty("user.dir"))
        val candidates = buildList {
            System.getenv("EIMON_SYNC_DIR")?.let { add(File(it, "src/launcher.mjs")) }
            // The staged bundled copy in this repository, then the sibling checkout used for development.
            add(File(cwd, "tools/eimon-sync/src/launcher.mjs"))
            add(File(cwd, "../tools/eimon-sync/src/launcher.mjs"))
            add(File(cwd, "../e-cloudstream-sync/src/launcher.mjs"))
            add(File(cwd, "e-cloudstream-sync/src/launcher.mjs"))
        }
        return candidates.firstOrNull { it.isFile }?.canonicalFile
    }

    private fun csc(): File? {
        if (!windows) return null
        val roots = listOf(
            "C:/Windows/Microsoft.NET/Framework64/v4.0.30319/csc.exe",
            "C:/Windows/Microsoft.NET/Framework/v4.0.30319/csc.exe",
        )
        return roots.map(::File).firstOrNull { it.isFile }
    }

    private fun buildDummyApp(base: File): File? {
        val csc = csc()
        if (windows) {
            if (csc == null) return null
            val cs = File(base, "DummyApp.cs")
            cs.writeText(
                """
                using System;
                using System.IO;
                using System.Text;
                class DummyApp {
                    static int Main(string[] args) {
                        string rec = Environment.GetEnvironmentVariable("ECS_DUMMY_RECORD");
                        if (!String.IsNullOrEmpty(rec)) {
                            StringBuilder sb = new StringBuilder();
                            sb.Append("args=").Append(String.Join("|", args)).Append("\n");
                            sb.Append("jto=").Append(Environment.GetEnvironmentVariable("JAVA_TOOL_OPTIONS") ?? "").Append("\n");
                            sb.Append("tv=").Append(Environment.GetEnvironmentVariable("CLOUDSTREAM_TV") ?? "").Append("\n");
                            sb.Append("active=").Append(Environment.GetEnvironmentVariable("E_CLOUDSTREAM_SYNC_ACTIVE_PROFILE_ID") ?? "").Append("\n");
                            sb.Append("supervisor=").Append(Environment.GetEnvironmentVariable("E_CLOUDSTREAM_SYNC_SUPERVISOR_PID") ?? "").Append("\n");
                            sb.Append("cwd=").Append(Directory.GetCurrentDirectory()).Append("\n");
                            string dir = Path.GetDirectoryName(rec);
                            if (!String.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
                            File.WriteAllText(rec, sb.ToString(), new UTF8Encoding(false));
                        }
                        return 0;
                    }
                }
                """.trimIndent(),
            )
            val exe = File(base, "DummyApp.exe")
            val p = ProcessBuilder(csc.absolutePath, "/nologo", "/optimize+", "/out:${exe.absolutePath}", cs.absolutePath)
                .redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            assertTrue(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0, "dummy app compile failed: $out")
            return exe.takeIf { it.isFile }
        }
        val script = File(base, "dummy-app")
        script.writeText(
            """
            #!/bin/sh
            if [ -n "${'$'}ECS_DUMMY_RECORD" ]; then
              mkdir -p "$(dirname "${'$'}ECS_DUMMY_RECORD")"
              printf 'args=%s\n' "${'$'}*" > "${'$'}ECS_DUMMY_RECORD"
              printf 'jto=%s\ntv=%s\nactive=%s\nsupervisor=%s\ncwd=%s\n' "${'$'}JAVA_TOOL_OPTIONS" "${'$'}CLOUDSTREAM_TV" "${'$'}E_CLOUDSTREAM_SYNC_ACTIVE_PROFILE_ID" "${'$'}E_CLOUDSTREAM_SYNC_SUPERVISOR_PID" "${'$'}PWD" >> "${'$'}ECS_DUMMY_RECORD"
            fi
            exit 0
            """.trimIndent() + "\n",
        )
        script.setExecutable(true)
        return script.takeIf { it.isFile }
    }

    private class LineCollector(process: Process) {
        val lines = CopyOnWriteArrayList<String>()
        private val queue = LinkedBlockingQueue<String>()
        private val err = StringBuilder()

        init {
            Thread({
                runCatching {
                    process.inputStream.bufferedReader().use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isNotBlank()) {
                                lines += line
                                queue.offer(line)
                            }
                        }
                    }
                }
            }, "staged-cli-stdout").apply { isDaemon = true; start() }
            Thread({
                runCatching {
                    process.errorStream.bufferedReader().use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            synchronized(err) { err.append(line).append('\n') }
                        }
                    }
                }
            }, "staged-cli-stderr").apply { isDaemon = true; start() }
        }

        fun nextLine(timeoutMs: Long): String? = queue.poll(timeoutMs, TimeUnit.MILLISECONDS)
        fun stderr(): String = synchronized(err) { err.toString() }
    }

    private fun syntheticEnv(base: File, home: File, record: File): MutableMap<String, String> {
        val drop = setOf(
            "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "E_CLOUDSTREAM_SYNC_HOME", "FAKE_APP_CONTROL", "CLOUDSTREAM_TV",
            "ECS_DUMMY_RECORD", "E_CLOUDSTREAM_SYNC_AFTER_EXIT_TIMEOUT_MS",
            // legacy names too: an inherited EIMON_SYNC_* value must never reach the staged launcher
            "EIMON_SYNC_HOME", "EIMON_SYNC_AFTER_EXIT_TIMEOUT_MS", "EIMON_SYNC_APPIMAGE",
            "E_CLOUDSTREAM_SYNC_APPIMAGE", "E_CLOUDSTREAM_SYNC_ACTIVE_PROFILE_ID", "E_CLOUDSTREAM_SYNC_SUPERVISOR_PID",
            "EIMON_SYNC_ACTIVE_PROFILE_ID", "EIMON_SYNC_SUPERVISOR_PID",
        )
        val env = System.getenv().filterKeys { it.uppercase() !in drop }.toMutableMap()
        val user = File(base, "user").also { it.mkdirs() }
        env["E_CLOUDSTREAM_SYNC_HOME"] = home.absolutePath
        env["APPDATA"] = File(base, "roaming").also { it.mkdirs() }.absolutePath
        env["LOCALAPPDATA"] = File(base, "local").also { it.mkdirs() }.absolutePath
        env["XDG_DATA_HOME"] = File(base, "xdg").also { it.mkdirs() }.absolutePath
        env["HOME"] = user.absolutePath
        env["USERPROFILE"] = user.absolutePath
        env["ECS_DUMMY_RECORD"] = record.absolutePath
        // Marker-free on purpose: a normal handoff from an unmanaged window runs in scan mode.
        return env
    }

    private fun runCli(node: File, launcher: File, base: File, env: Map<String, String>, args: List<String>): Pair<Int, String> {
        val p = ProcessBuilder(listOf(node.absolutePath, launcher.absolutePath) + args)
            .directory(base).apply { environment().clear(); environment().putAll(env) }
            .redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(30, TimeUnit.SECONDS), "CLI timed out: $args")
        return p.exitValue() to out
    }

    private fun startLauncher(node: File, launcher: File, base: File, env: Map<String, String>, args: List<String>): Pair<Process, LineCollector> {
        val p = ProcessBuilder(listOf(node.absolutePath, launcher.absolutePath) + args)
            .directory(base).apply { environment().clear(); environment().putAll(env) }
            .start()
        return p to LineCollector(p)
    }

    private fun startCaller(node: File, base: File, env: Map<String, String>): Process {
        val p = ProcessBuilder(node.absolutePath, "-e", "setInterval(()=>{}, 1000)")
            .directory(base).apply { environment().clear(); environment().putAll(env) }
            .redirectErrorStream(true).start()
        return p
    }

    @Test
    fun realLauncherStagesHandoffReadyProceedsAfterExitLaunchesDummyAppAndAbortsCleanly() {
        val required = System.getenv("EIMON_REQUIRE_INTEROP") == "1"
        val node: File = findNode() ?: prerequisiteMissing(required, "Node")
        val launcher: File = findLauncher() ?: prerequisiteMissing(required, "the staged/sibling launcher.mjs")
        val base = Files.createTempDirectory("ecs-staged-handoff").toFile()
        val callers = mutableListOf<Process>()
        var launcherProcess: Process? = null
        try {
            val dummy: File = buildDummyApp(base) ?: prerequisiteMissing(required, "the dummy-app compiler")
            val home = File(base, "EimonSync")
            val record = File(base, "record.txt")
            val env = syntheticEnv(base, home, record)

            val (cfgCode, cfgOut) = runCli(node, launcher, base, env, listOf("config", "--app", dummy.absolutePath))
            assertEquals(0, cfgCode, cfgOut)
            val profileId = "p_synthhandoff01"
            val (addCode, addOut) = runCli(node, launcher, base, env, listOf("profile", "add", profileId, "Mom"))
            assertEquals(0, addCode, addOut)
            val port = Regex("port (\\d+)").find(runCli(node, launcher, base, env, listOf("profile", "list")).second)?.groupValues?.get(1)?.toInt()
            assertNotNull(port, "profile list must show the synthetic profile's port")

            // Synthetic paired config: an unreachable loopback "server" with a throwaway certificate, offline path only.
            val config = File(home, "config.json")
            val serverJson = """{"url":"https://127.0.0.1:1","cert":${jsonString(TEST_CERT_PEM)},"token":"synthetic-test-token"}"""
            val patched = config.readText()
                .replace("\"server\": null", "\"server\": $serverJson")
                .replace("\"exclusive\": true", "\"exclusive\": false")
            assertTrue(patched.contains("\"server\":") && patched.contains("\"exclusive\": false"))
            config.writeText(patched)

            // 1. Stale inherited markers: refused before ready as SOURCE_SESSION_INVALID; caller stays, nothing launches.
            record.delete()
            val staleEnv = env + mapOf(
                "E_CLOUDSTREAM_SYNC_ACTIVE_PROFILE_ID" to "p_synthstale01",
                "E_CLOUDSTREAM_SYNC_SUPERVISOR_PID" to "999999",
            )
            val callerStale = startCaller(node, base, env).also { callers += it }
            val (staleProcess, staleLog) = startLauncher(node, launcher, base, staleEnv, listOf("open", "Mom", "--after-exit", callerStale.pid().toString(), "--json"))
            val staleLine = staleLog.nextLine(20_000)
            assertTrue(
                staleLine != null && staleLine.contains("\"event\":\"error\"") && staleLine.contains("SOURCE_SESSION_INVALID") && !staleLine.contains("\"ready\""),
                "stale markers must fail before ready with SOURCE_SESSION_INVALID; line=$staleLine stderr=${staleLog.stderr()}",
            )
            assertTrue(staleProcess.waitFor(15, TimeUnit.SECONDS), "stale-marker launcher did not exit; stderr=${staleLog.stderr()}")
            assertTrue(staleProcess.exitValue() != 0)
            assertTrue(staleLog.lines.none { it.contains("\"event\":\"ready\"") }, "lines=${staleLog.lines}")
            assertFalse(record.exists(), "stale markers must not launch the dummy app")
            assertTrue(callerStale.isAlive, "the caller must remain running after a stale-marker refusal")
            callerStale.destroy()
            callerStale.waitFor(5, TimeUnit.SECONDS)

            // 2. Marker-free success: ready, proceed, caller exits, dummy app gets this target profile and the launcher PID.
            val caller = startCaller(node, base, env).also { callers += it }
            val (p, log) = startLauncher(node, launcher, base, env, listOf("open", "Mom", "--after-exit", caller.pid().toString(), "--json"))
            launcherProcess = p
            val ready = log.nextLine(20_000)
            assertEquals("""{"event":"ready"}""", ready, "stderr: ${log.stderr()}")
            assertTrue(caller.isAlive, "the launcher must not close the caller before proceed")
            assertFalse(record.exists(), "the dummy app must not start before proceed")

            p.outputStream.write("proceed\n".toByteArray(Charsets.UTF_8))
            p.outputStream.flush()
            // The app now takes its normal exit path; the test's stand-in caller exits.
            caller.destroy()
            caller.waitFor(5, TimeUnit.SECONDS)
            assertTrue(p.waitFor(40, TimeUnit.SECONDS), "launcher did not finish the handoff; stdout=${log.lines} stderr=${log.stderr()}")
            assertEquals(0, p.exitValue(), "stdout=${log.lines} stderr=${log.stderr()}")
            assertTrue(record.isFile, "dummy app did not run; stdout=${log.lines} stderr=${log.stderr()}")
            val rec = record.readText()
            assertTrue(rec.contains("args=--no-tv"), rec)
            assertTrue(rec.contains("tv=0"), rec)
            assertTrue(rec.contains("active=$profileId"), "the launched app must receive the target profile marker: $rec")
            assertTrue(rec.contains("supervisor=${p.pid()}"), "the launched app must receive the actual launcher PID (${p.pid()}): $rec")
            val launcherArgs = listOf("open", "Mom", "--after-exit", caller.pid().toString(), "--json")
            assertTrue(launcherArgs.none { "EIMON_SYNC" in it || "E_CLOUDSTREAM_SYNC" in it || "ACTIVE_PROFILE" in it || "SUPERVISOR" in it })
            val dataDir = File(home, "profiles/$profileId/data")
            assertTrue(rec.contains("cloudstream.data="), rec)
            assertTrue(rec.replace('\\', '/').contains("profiles/$profileId/data"), rec)
            assertTrue(rec.contains("cloudstream.ipcport=$port"), rec)
            assertTrue(rec.contains("cloudstream.devport=disabled"), rec)
            assertTrue(rec.replace('\\', '/').contains("profiles/$profileId/downloads"), rec)
            assertTrue(dataDir.isDirectory, "the dummy app's profile data folder must exist")

            // 3. Abort: ready is shown, stdin closes without proceed, no app starts and the caller stays alive.
            record.delete()
            val caller2 = startCaller(node, base, env).also { callers += it }
            val (p2, log2) = startLauncher(node, launcher, base, env, listOf("open", "Mom", "--after-exit", caller2.pid().toString(), "--json"))
            assertEquals("""{"event":"ready"}""", log2.nextLine(20_000), "stderr: ${log2.stderr()}")
            p2.outputStream.close()
            assertTrue(p2.waitFor(15, TimeUnit.SECONDS), "launcher did not abort after stdin closed; stderr=${log2.stderr()}")
            assertEquals(1, p2.exitValue())
            assertTrue(log2.lines.any { it.contains("\"event\":\"error\"") && it.contains("\"ABORTED\"") }, "lines=${log2.lines}")
            assertFalse(record.exists(), "aborting before proceed must not launch the dummy app")
            assertTrue(caller2.isAlive, "the app stays running after an abort")
            caller2.destroy()
            caller2.waitFor(5, TimeUnit.SECONDS)

            // 4. Failure before ready: the caller is still running and gets a JSON error, never ready.
            record.delete()
            val caller3 = startCaller(node, base, env).also { callers += it }
            val (p3, log3) = startLauncher(node, launcher, base, env, listOf("open", "Missing", "--after-exit", caller3.pid().toString(), "--json"))
            val first3 = log3.nextLine(20_000)
            assertTrue(first3 != null && first3.contains("\"event\":\"error\"") && !first3.contains("ready"), "line=$first3 stderr=${log3.stderr()}")
            assertTrue(p3.waitFor(15, TimeUnit.SECONDS))
            assertTrue(p3.exitValue() != 0)
            assertFalse(record.exists())
            assertTrue(caller3.isAlive)
            caller3.destroy()
            caller3.waitFor(5, TimeUnit.SECONDS)
        } finally {
            callers.forEach { runCatching { it.destroyForcibly() } }
            launcherProcess?.let { runCatching { if (it.isAlive) it.destroyForcibly() } }
            base.deleteRecursively()
        }
    }

    /**
     * A prerequisite that is not on this machine. Strict mode (EIMON_REQUIRE_INTEROP=1) fails; the optional mode reports the test as skipped,
     * never as passed.
     */
    private fun prerequisiteMissing(required: Boolean, what: String): Nothing {
        if (required) throw AssertionError("EIMON_REQUIRE_INTEROP=1 requires $what")
        throw AssumptionViolatedException("$what is not available: staged handoff skipped (set EIMON_REQUIRE_INTEROP=1 to fail instead)")
    }

    private fun jsonString(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "") + "\""

    companion object {
        // Throwaway self-signed certificate generated only for this test; never trusted by anything.
        private const val TEST_CERT_PEM = "-----BEGIN CERTIFICATE-----\n" +
            "MIIC2zCCAcOgAwIBAgIIW/CtSzNr43kwDQYJKoZIhvcNAQEMBQAwHDEaMBgGA1UE\n" +
            "AxMRc3ludGhldGljLmludmFsaWQwHhcNMjcwMTAxMDQwMDI4WhcNMzYxMjI5MDQw\n" +
            "MDI4WjAcMRowGAYDVQQDExFzeW50aGV0aWMuaW52YWxpZDCCASIwDQYJKoZIhvcN\n" +
            "AQEBBQADggEPADCCAQoCggEBAK4dqjiznJWEa43rRaFf1/329yD5R4wdB321/A11\n" +
            "DMwF/V9gousfWlc1vClmIo5m1ou8oFpU9aJzp+Z28sj5nSDbVXp2fzDPOMsyP3nv\n" +
            "553h6fpviw+xkEOXs+8Cs7n7mOLbNdXr0/q4b/IWXP97vmdiYwBB0QMZW8q9wBQX\n" +
            "McHBonRPk12tU5821Pm4dsda21OIEAf9yQmlPnI3wBCtbR1L54TfxIrk5D1feV30\n" +
            "qZcTPMQYDerC5dx/OiFDj089wQ/ybv61r2T+Wn8F7lFt1gTt4emelCfB501h5ez/\n" +
            "dn6Q+kUW88eVsc4Y67YmnNcB/tQG6eV5Wf8KsWVhLUW4F1kCAwEAAaMhMB8wHQYD\n" +
            "VR0OBBYEFIUvFyfFltVmVVXZLBvZqmJezvFNMA0GCSqGSIb3DQEBDAUAA4IBAQB1\n" +
            "SDinywKuIR68+eDpxDLueD58K23m4sEZ6WeYD0rZ3IyittlyPAA0eGb3w8/ELI7L\n" +
            "yEgH6aQozj9FMq9chbYLIIzlax+MX1fKLgkUckajSPttH1cKZ12AB9q3+6GQ5jT3\n" +
            "o9PsyZ6UZY7n1tHUUwDDwQa9NFREtRr9bWIuG2DOmBMh88ip9Ch8bXSKRRPL7n44\n" +
            "c+2fb+Ct5+FMxXUaQ2c2ok4X2hdgV53g/IHU46iUkq91jvrvuN/4VcY4gjNeSMks\n" +
            "LyeYpkFYlRi/UdrSU1dWMFFsmuSo0vMdah041JLbm5vrKypTMd7FvVbHfsVN8/P5\n" +
            "Xnh8hOUZBSRm7Ogn4Gsz\n" +
            "-----END CERTIFICATE-----\n"
    }
}
