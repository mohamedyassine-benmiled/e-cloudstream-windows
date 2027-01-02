package com.lagradost.desktop.sync

import com.lagradost.desktop.DesktopPlatform
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Running the sibling e-cloudstream-sync launcher from the app.
 *
 * The launcher ships next to the packaged app: on Windows <exe dir>/eimon-sync/node.exe and
 * <exe dir>/eimon-sync/src/launcher.mjs; on Linux the install root is the parent of bin/, with
 * eimon-sync/node and eimon-sync/src/launcher.mjs. Both the bundled Node runtime and the script
 * must exist; there is no fallback to a Node installation on PATH. Processes are always started
 * from an argument list (never a shell). Secrets (the short pairing code) go only to stdin.
 */

enum class SyncPlatform { Windows, Linux }

data class SyncEnvironment(
    val platform: SyncPlatform,
    val appExecutable: File?,
    val nodeExecutable: String?,
    val scriptFile: File?,
    val launcherHome: File?,
    val configFile: File?,
    /**
     * Linux AppImage runs extract the app into a temporary FUSE mount or temp folder that disappears
     * when the app exits. The launcher's supervisor runs from that same mount, so closing/switching
     * profiles from inside an AppImage is disabled; pairing and listing stay available and the
     * temporary app path is never written to the launcher config.
     */
    val appImage: Boolean = false,
) {
    val available: Boolean get() = appExecutable != null && nodeExecutable != null && scriptFile != null

    /** Only whether a launcher setup file exists. Its contents (server token, certificate) are never read here. */
    fun setupPresent(): Boolean = configFile?.isFile == true

    companion object {
        private fun flagOn(value: String?): Boolean {
            val v = value?.trim()?.lowercase() ?: return false
            return v.isNotEmpty() && v != "0" && v != "false" && v != "no"
        }

        private fun looksLikeAppImagePath(path: String?): Boolean {
            if (path.isNullOrBlank()) return false
            val p = path.replace('\\', '/').lowercase()
            val segments = p.split('/')
            return p.contains("/.mount_") ||
                p.contains("/appimage_extracted_") ||
                p.contains("/appimage_extracted") ||
                p.contains("/.appimage") ||
                segments.any { it == "squashfs-root" }
        }

        /** Where deb, rpm and Arch packages put the app; an AppImage only ever runs from its mount or extract folder */
        private fun isSystemInstall(path: String?): Boolean {
            val p = path?.replace('\\', '/') ?: return false
            return p.startsWith("/opt/") || p.startsWith("/usr/")
        }

        private fun isAppImage(appPath: String?, installRoot: File?, env: Map<String, String>): Boolean {
            if (looksLikeAppImagePath(appPath) || looksLikeAppImagePath(installRoot?.absolutePath)) return true
            // the variables are inherited by everything an AppImage starts (a terminal, a file manager), also by an
            // installed package run from there: they say nothing about that one
            if (isSystemInstall(appPath)) return false
            if (flagOn(SyncEnvNames.setting({ env[it] }, "APPIMAGE"))) return true
            if (!env["APPIMAGE"].isNullOrBlank()) return true
            if (!env["APPDIR"].isNullOrBlank()) return true
            return flagOn(env["APPIMAGE_EXTRACT_AND_RUN"])
        }

        fun resolve(
            appPath: String? = System.getProperty("jpackage.app-path"),
            isWindows: Boolean = DesktopPlatform.isWindows,
            env: Map<String, String> = System.getenv(),
            userHome: String? = System.getProperty("user.home"),
        ): SyncEnvironment {
            val platform = if (isWindows) SyncPlatform.Windows else SyncPlatform.Linux
            val exe = appPath?.takeIf { it.isNotBlank() }?.let { File(it).absoluteFile }?.takeIf { it.isFile }
            val exeDir = exe?.parentFile
            val installRoot = when {
                exeDir == null -> null
                platform == SyncPlatform.Windows -> exeDir
                exeDir.name == "bin" -> exeDir.parentFile
                else -> exeDir
            }
            val syncDir = installRoot?.let { File(it, "eimon-sync") }
            val script = syncDir?.let { File(it, "src/launcher.mjs") }?.takeIf { it.isFile }
            // The packaged runtime only: a development run or a copy without node.exe/node stays unavailable.
            val node = if (script == null || syncDir == null) null else {
                val bundled = File(syncDir, if (platform == SyncPlatform.Windows) "node.exe" else "node")
                bundled.takeIf { it.isFile }?.absolutePath
            }

            // as src/launcher.mjs resolves it; Node reads variable names without case on Windows
            fun variable(name: String): String? =
                env[name] ?: if (isWindows) env.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value else null

            val explicit = SyncEnvNames.setting({ variable(it) }, "HOME")
            val home: File? = when {
                explicit != null -> File(explicit).absoluteFile
                isWindows -> {
                    val base = variable("LOCALAPPDATA")?.takeIf { it.isNotEmpty() }
                        ?: userHome?.takeIf { it.isNotEmpty() }?.let { File(it, "AppData/Local").path }
                    base?.let { File(File(it), "EimonSync").absoluteFile }
                }
                else -> {
                    val base = env["XDG_DATA_HOME"]?.takeIf { it.isNotEmpty() }
                        ?: env["HOME"]?.takeIf { it.isNotEmpty() }?.let { File(it, ".local/share").path }
                        ?: userHome?.takeIf { it.isNotEmpty() }?.let { File(it, ".local/share").path }
                    base?.let { File(File(it), "eimon-sync").absoluteFile }
                }
            }
            return SyncEnvironment(
                platform = platform,
                appExecutable = exe,
                nodeExecutable = node,
                scriptFile = script?.absoluteFile,
                launcherHome = home,
                configFile = home?.let { File(it, "config.json") },
                appImage = platform == SyncPlatform.Linux && isAppImage(appPath, installRoot, env),
            )
        }
    }
}

/** Launcher command lines. Kept in one place so tests can check arguments and stdin rules. */
internal object SyncCommands {
    fun launcherArgs(env: SyncEnvironment, vararg args: String): List<String> {
        val node = env.nodeExecutable ?: return emptyList()
        val script = env.scriptFile?.absolutePath ?: return emptyList()
        return listOf(node, script) + args
    }

    fun listArgs(env: SyncEnvironment): List<String> = launcherArgs(env, "profile", "list")

    fun connectArgs(env: SyncEnvironment, target: SyncServerTarget): List<String> =
        launcherArgs(env, "connect", target.cliTarget, "--json")

    /** `open <profile> --after-exit <pid> --json [--tv]` after `config --app`. Environment markers are inherited, never passed as arguments. */
    fun openHandoffArgs(env: SyncEnvironment, profileName: String, tv: Boolean, afterExitPid: Long): List<String> {
        if (env.appImage || afterExitPid <= 0L) return emptyList()
        val base = launcherArgs(env, "open", profileName, "--after-exit", afterExitPid.toString(), "--json")
        if (base.isEmpty()) return emptyList()
        return if (tv) base + "--tv" else base
    }

    /**
     * `open-id <profile-id> --after-exit <pid> --json [--tv]` after `config --app`: the stable id selects
     * the profile directly, so duplicate display labels and names starting with `-` are never parsed as
     * arguments. Environment markers are inherited, never passed as arguments.
     */
    fun openIdHandoffArgs(env: SyncEnvironment, profileId: String, tv: Boolean, afterExitPid: Long): List<String> {
        if (env.appImage || afterExitPid <= 0L || !isProfileId(profileId)) return emptyList()
        val base = launcherArgs(env, "open-id", profileId, "--after-exit", afterExitPid.toString(), "--json")
        if (base.isEmpty()) return emptyList()
        return if (tv) base + "--tv" else base
    }

    private val PROFILE_ID = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{2,63}$")
    fun isProfileId(id: String): Boolean = PROFILE_ID.matches(id)

    fun configArgs(env: SyncEnvironment): List<String> {
        // Never persist a transient AppImage mount/extract path as the launcher's app path.
        if (env.appImage) return emptyList()
        val exe = env.appExecutable?.absolutePath ?: return emptyList()
        return launcherArgs(env, "config", "--app", exe)
    }
}

/**
 * Linux only. A desktop launcher starts the app in a transient systemd service with KillMode=control-group, so
 * stopping the app stops every process in that cgroup, including a launcher started as its child; the profile
 * would then never open. `systemd-run --user --scope` moves the command into its own scope and execs it in place:
 * same pid, inherited stdio pipes and environment, exit status passed through. Other systems never get it.
 */
internal object SyncHandoffScope {
    const val SYSTEMD_RUN = "systemd-run"
    val PREFIX: List<String> = listOf("systemd-run", "--user", "--scope", "--quiet", "--collect", "--")

    /**
     * The prefix for after-exit handoff commands, or empty: not Linux, not inside a systemd service, no user bus
     * variables for systemd-run to reach the user manager, or systemd-run missing. Pure: the caller supplies the
     * OS name, the environment and the command lookup.
     */
    fun prefix(osName: String?, env: Map<String, String>, commandAvailable: (String) -> Boolean): List<String> {
        if (osName?.trim()?.startsWith("Linux", ignoreCase = true) != true) return emptyList()
        if (env["INVOCATION_ID"].isNullOrBlank()) return emptyList()
        if (env["XDG_RUNTIME_DIR"].isNullOrBlank() && env["DBUS_SESSION_BUS_ADDRESS"].isNullOrBlank()) return emptyList()
        return if (commandAvailable(SYSTEMD_RUN)) PREFIX else emptyList()
    }

    fun wrap(prefix: List<String>, args: List<String>): List<String> =
        if (prefix.isEmpty() || args.isEmpty()) args else prefix + args

    /** True when [name] is an executable file in one of the [path] directories. */
    fun onPath(name: String, path: String?): Boolean {
        if (path.isNullOrEmpty()) return false
        return path.split(File.pathSeparatorChar).any { dir ->
            dir.isNotEmpty() && File(dir, name).let { it.isFile && it.canExecute() }
        }
    }
}

internal data class SyncRunResult(
    val exitCode: Int?,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false,
    val startFailed: Boolean = false,
)

internal interface SyncProcessHandle {
    fun kill()
}

/** A running `connect --json`: after the code was sent, `cancel` asks it to stop and report CANCELLED or done. */
internal interface SyncConnectHandle : SyncProcessHandle {
    /** Sends the `cancel` line. False when the code was not sent yet or the process already ended; then the caller kills it. */
    fun cancel(): Boolean
}

/** A running `open --after-exit ... --json`: `ready` was received; proceed or abort the handoff. */
internal interface SyncOpenHandle : SyncProcessHandle {
    /** Writes exactly `proceed\n`; false when ready was not reached or the pipe is already closed. */
    fun writeProceed(): Boolean
    /** Closes stdin without `proceed` and bounds cleanup by killing the process if it does not stop. */
    fun abort()
}

internal interface RunningSyncProcess : SyncProcessHandle {
    /**
     * Starts draining both output streams. [onExit] is called once, after both streams ended and the
     * process exited (or at once with a start error). [exitCode] is null when the process could not be
     * started or was killed before an exit status was read.
     */
    fun readLines(onStdout: (String) -> Unit, onStderr: (String) -> Unit, onExit: (exitCode: Int?, startError: String?) -> Unit)
    /** Writes UTF-8 text and flushes; false when the pipe could not be written. Never closes stdin. */
    fun writeStdin(text: String): Boolean
    /** Closes the child's standard input (EOF) without writing. Safe to call more than once. */
    fun closeStdin()
}

internal interface SyncProcessRunner {
    fun run(args: List<String>, timeoutMs: Long): SyncRunResult
    fun launch(args: List<String>): RunningSyncProcess
}

internal object RealSyncProcessRunner : SyncProcessRunner {
    private const val MAX_CAPTURE = 1 shl 20

    private fun daemon(name: String, body: () -> Unit): Thread =
        Thread(body, name).apply { isDaemon = true; start() }

    /**
     * A launcher process. The app's own restart markers are not passed on: the launcher would hand them to the profile
     * it opens, which would then treat an ordinary start as a restart.
     */
    internal fun launcherProcess(args: List<String>, builder: ProcessBuilder = ProcessBuilder(args)): ProcessBuilder {
        builder.environment().keys.removeAll { it.startsWith("CLOUDSTREAM_RESTART_", ignoreCase = true) }
        return builder
    }

    override fun run(args: List<String>, timeoutMs: Long): SyncRunResult {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1))
        val process = try {
            launcherProcess(args).start()
        } catch (_: Exception) {
            return SyncRunResult(null, "", "", startFailed = true)
        }
        val out = StringBuffer()
        val err = StringBuffer()
        fun drain(stream: java.io.InputStream, into: StringBuffer, name: String) = daemon(name) {
            try {
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (into.length < MAX_CAPTURE) into.append(line).append('\n')
                    }
                }
            } catch (_: Exception) {
                // stream closed while the process is being stopped
            }
        }
        val outThread = drain(process.inputStream, out, "ecs-sync-out")
        val errThread = drain(process.errorStream, err, "ecs-sync-err")
        val finished = try {
            process.waitFor(timeoutMs.coerceAtLeast(1), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!finished) {
            try { process.destroyForcibly() } catch (_: Exception) {}
        }
        // closing the output is part of the time limit: something the launcher started can hold the pipes open
        for (thread in listOf(outThread, errThread)) {
            val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceIn(100L, 2000L)
            try { thread.join(left) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
        return if (finished) {
            SyncRunResult(process.exitValue(), out.toString(), err.toString())
        } else {
            SyncRunResult(null, out.toString(), err.toString(), timedOut = true)
        }
    }

    override fun launch(args: List<String>): RunningSyncProcess {
        return try {
            // Environment is inherited unchanged: E_CLOUDSTREAM_SYNC_ACTIVE_PROFILE_ID / E_CLOUDSTREAM_SYNC_SUPERVISOR_PID
            // injected by the launcher must reach a handoff supervisor; they are never command arguments.
            RealRunningProcess(launcherProcess(args).start())
        } catch (_: Exception) {
            FailedRunningProcess
        }
    }
}

private class RealRunningProcess(private val process: Process) : RunningSyncProcess {
    override fun readLines(onStdout: (String) -> Unit, onStderr: (String) -> Unit, onExit: (exitCode: Int?, startError: String?) -> Unit) {
        fun drain(stream: java.io.InputStream, sink: (String) -> Unit, name: String): Thread = Thread({
            try {
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        try { sink(line) } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {
                // stream closed while the process is being stopped
            }
        }, name).apply { isDaemon = true; start() }

        val outThread = drain(process.inputStream, onStdout, "ecs-sync-out")
        val errThread = drain(process.errorStream, onStderr, "ecs-sync-err")
        Thread({
            var code: Int? = null
            try { code = process.waitFor() } catch (_: Exception) { code = null }
            try { outThread.join(5000) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            try { errThread.join(5000) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            try { onExit(code, null) } catch (_: Exception) {}
        }, "ecs-sync-wait").apply { isDaemon = true; start() }
    }

    override fun writeStdin(text: String): Boolean {
        return try {
            process.outputStream.write(text.toByteArray(Charsets.UTF_8))
            process.outputStream.flush()
            true
        } catch (_: IOException) {
            false
        }
    }

    override fun closeStdin() {
        try { process.outputStream.close() } catch (_: Exception) {}
    }

    override fun kill() {
        try { process.destroy() } catch (_: Exception) {}
        try { if (process.isAlive) process.destroyForcibly() } catch (_: Exception) {}
    }
}

private object FailedRunningProcess : RunningSyncProcess {
    override fun readLines(onStdout: (String) -> Unit, onStderr: (String) -> Unit, onExit: (exitCode: Int?, startError: String?) -> Unit) {
        onExit(null, "START_FAILED")
    }
    override fun writeStdin(text: String): Boolean = false
    override fun closeStdin() = Unit
    override fun kill() = Unit
}

private fun daemonThread(name: String, body: () -> Unit) {
    Thread(body, name).apply { isDaemon = true; start() }
}

/** Writes the code and cancels with the `cancel` line; keeps stdin open and bounds cleanup after cancel. */
private class RealConnectHandle(
    private val proc: RunningSyncProcess,
    private val cancelGraceMs: Long,
) : SyncConnectHandle {
    @Volatile private var codeSent = false
    @Volatile private var cancelSent = false
    @Volatile private var ended = false

    /** Called on the stdout reader thread when the launcher asks for the code. */
    fun sendCode(code: String): Boolean {
        if (codeSent || ended) return false
        if (!proc.writeStdin(code + "\n")) return false
        codeSent = true
        return true
    }

    fun markEnded() {
        ended = true
    }

    override fun cancel(): Boolean {
        if (!codeSent || ended || cancelSent) return false
        if (!proc.writeStdin("cancel\n")) return false
        cancelSent = true
        // The launcher should answer with error CANCELLED (or done) and exit; kill only if it does not.
        daemonThread("ecs-sync-cancel-cleanup") {
            try { Thread.sleep(cancelGraceMs.coerceAtLeast(1L)) } catch (_: InterruptedException) { return@daemonThread }
            if (!ended) proc.kill()
        }
        return true
    }

    override fun kill() {
        ended = true
        proc.kill()
    }
}

/** Writes `proceed` once after ready, or closes stdin before proceed to abort, with bounded cleanup. */
private class RealOpenHandle(
    private val proc: RunningSyncProcess,
    private val abortGraceMs: Long,
) : SyncOpenHandle {
    @Volatile private var ready = false
    @Volatile private var proceeded = false
    @Volatile private var aborted = false
    @Volatile private var ended = false

    fun markReady() {
        ready = true
    }

    fun markEnded() {
        ended = true
    }

    override fun writeProceed(): Boolean {
        if (!ready || ended || aborted || proceeded) return false
        if (!proc.writeStdin("proceed\n")) return false
        proceeded = true
        return true
    }

    override fun abort() {
        if (ended || proceeded || aborted) return
        aborted = true
        proc.closeStdin()
        daemonThread("ecs-sync-handoff-abort") {
            try { Thread.sleep(abortGraceMs.coerceAtLeast(1L)) } catch (_: InterruptedException) { return@daemonThread }
            if (!ended) proc.kill()
        }
    }

    override fun kill() {
        ended = true
        proc.kill()
    }
}

/** The launcher as the settings page needs it; a fake implementation drives controller and UI tests. */
internal interface SyncLauncher {
    val environment: SyncEnvironment
    fun isSetupPresent(): Boolean
    fun listProfiles(): SyncListResult
    /** The same list under the shorter limit of the app's start. */
    fun listProfilesAtStartup(): SyncListResult = listProfiles()
    /** False only when the launcher's home surely holds no profile folder; nothing inside them is read. */
    fun hasConfiguredProfiles(): Boolean = true
    fun configureApp(): SyncOpResult
    fun connect(
        target: SyncServerTarget,
        code: String,
        onEvent: (SyncConnectEvent) -> Unit,
        onEnd: (SyncConnectEnd) -> Unit,
    ): SyncConnectHandle?

    /**
     * Starts `open <profile> --after-exit <pid> --json [--tv]` (legacy name selection). [onReady] is called
     * at most once when the launcher has validated everything and waits for `proceed`; [onEnd] when the process exits.
     */
    fun openHandoff(
        profileName: String,
        tv: Boolean,
        afterExitPid: Long,
        onReady: () -> Unit,
        onEnd: (SyncOpenEnd) -> Unit,
    ): SyncOpenHandle?

    /**
     * Same verified handoff as [openHandoff], but selects the profile by its stable id using the
     * launcher's `open-id` command. This is what profile switching uses so equal display labels and
     * option-like names cannot select the wrong profile or be parsed as flags.
     */
    fun openHandoffById(
        profileId: String,
        tv: Boolean,
        afterExitPid: Long,
        onReady: () -> Unit,
        onEnd: (SyncOpenEnd) -> Unit,
    ): SyncOpenHandle? = openHandoff(profileId, tv, afterExitPid, onReady, onEnd)
}

internal object SyncLaunchers {
    fun create(): SyncLauncher {
        val prefix = SyncHandoffScope.prefix(System.getProperty("os.name"), System.getenv()) {
            SyncHandoffScope.onPath(it, System.getenv("PATH"))
        }
        return RealSyncLauncher(SyncEnvironment.resolve(), handoffPrefix = prefix)
    }
}

internal class RealSyncLauncher(
    override val environment: SyncEnvironment,
    private val runner: SyncProcessRunner = RealSyncProcessRunner,
    private val cancelGraceMs: Long = DEFAULT_CANCEL_GRACE_MS,
    private val abortGraceMs: Long = DEFAULT_ABORT_GRACE_MS,
    /** Prepended to the after-exit handoff commands only; see [SyncHandoffScope]. Empty everywhere but Linux services. */
    private val handoffPrefix: List<String> = emptyList(),
) : SyncLauncher {
    override fun isSetupPresent(): Boolean = environment.setupPresent()

    override fun listProfiles(): SyncListResult = list(LIST_TIMEOUT_MS)

    override fun listProfilesAtStartup(): SyncListResult {
        val first = list(STARTUP_LIST_TIMEOUT_MS)
        // A configured launcher home may need more than the startup budget on slow machines; retry once with
        // the normal list timeout before falling back. No retry on refusal, missing launcher, or an empty home.
        if (first is SyncListResult.Failure && first.code == "TIMEOUT" && hasConfiguredProfiles()) {
            return list(LIST_TIMEOUT_MS)
        }
        return first
    }

    override fun hasConfiguredProfiles(): Boolean {
        val dir = File(environment.launcherHome ?: return true, "profiles")
        if (java.nio.file.Files.notExists(dir.toPath())) return false
        // unreadable or not a folder: the launcher is asked and reports it
        return dir.list()?.isNotEmpty() ?: true
    }

    private fun list(timeoutMs: Long): SyncListResult {
        if (!environment.available) return SyncListResult.Failure("LAUNCHER_MISSING")
        val r = runner.run(SyncCommands.listArgs(environment), timeoutMs)
        if (r.startFailed) return SyncListResult.Failure("START_FAILED")
        if (r.timedOut) return SyncListResult.Failure("TIMEOUT")
        if (r.exitCode != 0) return SyncListResult.Failure(SyncParse.errorCode(r.stderr) ?: "PROFILE_LIST_FAILED")
        return SyncParse.profileList(r.stdout)
    }

    override fun configureApp(): SyncOpResult {
        if (environment.appImage) return SyncOpResult(false, "APPIMAGE_UNSUPPORTED")
        if (!environment.available) return SyncOpResult(false, "LAUNCHER_MISSING")
        val args = SyncCommands.configArgs(environment)
        if (args.isEmpty()) return SyncOpResult(false, "APP_MISSING")
        val r = runner.run(args, CONFIG_TIMEOUT_MS)
        if (r.startFailed) return SyncOpResult(false, "START_FAILED")
        if (r.timedOut) return SyncOpResult(false, "TIMEOUT")
        if (r.exitCode == 0) return SyncOpResult(true)
        return SyncOpResult(false, SyncParse.errorCode(r.stderr) ?: "CONFIG_FAILED")
    }

    override fun connect(
        target: SyncServerTarget,
        code: String,
        onEvent: (SyncConnectEvent) -> Unit,
        onEnd: (SyncConnectEnd) -> Unit,
    ): SyncConnectHandle? {
        if (!environment.available) {
            onEnd(SyncConnectEnd(null, "START_FAILED", false))
            return null
        }
        val proc = runner.launch(SyncCommands.connectArgs(environment, target))
        val handle = RealConnectHandle(proc, cancelGraceMs)
        var doneSeen = false
        var errorCode: String? = null
        var stderrCode: String? = null
        proc.readLines(
            onStdout = { line ->
                val event = SyncParse.connectEvent(line)
                if (event != null) {
                    if (event == SyncConnectEvent.NeedCode) {
                        // The code is a secret: only standard input, never arguments, files or logs. Stdin stays open for cancel.
                        handle.sendCode(code)
                    }
                    if (event == SyncConnectEvent.Done) doneSeen = true
                    if (event is SyncConnectEvent.Error) errorCode = event.code
                    onEvent(event)
                }
            },
            onStderr = { line -> SyncParse.errorCode(line)?.let { stderrCode = it } },
            onExit = { exitCode, startError ->
                handle.markEnded()
                val failure = if (exitCode == 0) null else errorCode ?: stderrCode ?: startError ?: "PAIR_FAILED"
                onEnd(SyncConnectEnd(exitCode, failure, doneSeen))
            },
        )
        return handle
    }

    override fun openHandoff(
        profileName: String,
        tv: Boolean,
        afterExitPid: Long,
        onReady: () -> Unit,
        onEnd: (SyncOpenEnd) -> Unit,
    ): SyncOpenHandle? {
        if (environment.appImage) {
            onEnd(SyncOpenEnd(null, "APPIMAGE_UNSUPPORTED"))
            return null
        }
        if (!environment.available) {
            onEnd(SyncOpenEnd(null, "START_FAILED"))
            return null
        }
        val args = SyncCommands.openHandoffArgs(environment, profileName, tv, afterExitPid)
        if (args.isEmpty()) {
            onEnd(SyncOpenEnd(null, "BAD_ARGS"))
            return null
        }
        return startHandoff(args, onReady, onEnd)
    }

    override fun openHandoffById(
        profileId: String,
        tv: Boolean,
        afterExitPid: Long,
        onReady: () -> Unit,
        onEnd: (SyncOpenEnd) -> Unit,
    ): SyncOpenHandle? {
        if (environment.appImage) {
            onEnd(SyncOpenEnd(null, "APPIMAGE_UNSUPPORTED"))
            return null
        }
        if (!environment.available) {
            onEnd(SyncOpenEnd(null, "START_FAILED"))
            return null
        }
        val args = SyncCommands.openIdHandoffArgs(environment, profileId, tv, afterExitPid)
        if (args.isEmpty()) {
            onEnd(SyncOpenEnd(null, "BAD_ARGS"))
            return null
        }
        return startHandoff(args, onReady, onEnd)
    }

    private fun startHandoff(
        args: List<String>,
        onReady: () -> Unit,
        onEnd: (SyncOpenEnd) -> Unit,
    ): SyncOpenHandle? {
        val proc = runner.launch(SyncHandoffScope.wrap(handoffPrefix, args))
        val handle = RealOpenHandle(proc, abortGraceMs)
        var readySeen = false
        var errorCode: String? = null
        var stderrCode: String? = null
        proc.readLines(
            onStdout = { line ->
                when (val event = SyncParse.handoffEvent(line)) {
                    SyncHandoffEvent.Ready -> if (!readySeen) {
                        readySeen = true
                        handle.markReady()
                        onReady()
                    }
                    is SyncHandoffEvent.Error -> errorCode = event.code
                    null -> Unit
                }
            },
            onStderr = { line -> SyncParse.errorCode(line)?.let { stderrCode = it } },
            onExit = { exitCode, startError ->
                handle.markEnded()
                val failure = if (exitCode == 0) null else errorCode ?: stderrCode ?: startError ?: "LAUNCH_FAILED"
                onEnd(SyncOpenEnd(exitCode, failure))
            },
        )
        return handle
    }

    companion object {
        const val LIST_TIMEOUT_MS = 15_000L
        const val STARTUP_LIST_TIMEOUT_MS = 6_000L
        const val CONFIG_TIMEOUT_MS = 15_000L
        // only a backstop: the controller's own limit (6 s) ends an unanswered cancel first and says it was not confirmed
        const val DEFAULT_CANCEL_GRACE_MS = 8_000L
        const val DEFAULT_ABORT_GRACE_MS = 4_000L
    }
}
