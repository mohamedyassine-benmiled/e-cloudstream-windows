package com.lagradost.desktop.platform

import android.util.Log
import com.lagradost.desktop.runtime.AndroidRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.io.File

/**
 * Starting the app again while it runs opens a second, independent window (a process of its own, so two videos can play side by side)
 * instead of only bringing the first one to the front.
 *
 * All windows work on the SAME data folder: the library, history, resume positions, accounts, settings and extensions are one set. The
 * saved lists are shared safely by the preferences store (`SharedPreferencesImpl`: a write is merged into what another window saved, and
 * a change made in another window is picked up within a second). Each window has its own IPC port (the first 52525, the others 52527 and
 * up: 52526 is the page the browser returns to after a sign-in, see `OAuthCallback`) and its own log file. A link of the shell (a
 * `cloudstreamapp://` address, an OAuth redirect) always goes to the first window, which also keeps the tray icon and the checks for new
 * episodes, and so does a start while the switch is off: Settings > Appearance > "Open a new window when the app is started again" (a file
 * `single-instance.txt` in the data folder).
 */
object MultiInstance {
    private const val TAG = "MultiInstance"
    private const val FIRST_PORT = 52525
    private const val OTHER_PORT_BASE = 52527

    /** 1 for the first window, 2.. for the others */
    @JvmStatic
    @Volatile
    var number: Int = 1
        private set

    internal fun portOf(n: Int) = if (n <= 1) FIRST_PORT else OTHER_PORT_BASE + n - 2

    internal fun resetForTest() {
        number = 1
    }

    internal fun claimSlot(slots: IntRange, claim: (Int) -> Boolean): Int? {
        for (slot in slots) {
            if (claim(slot)) return slot
        }
        return null
    }

    private fun baseDir(): File = System.getProperty("cloudstream.data")?.let { File(it) } ?: AndroidRuntime.defaultDataDir()

    /** The switch (on by default) */
    fun enabled(): Boolean = !File(baseDir(), "single-instance.txt").exists()

    fun setEnabled(on: Boolean) {
        val f = File(baseDir(), "single-instance.txt")
        runCatching { if (on) f.delete() else { f.parentFile?.mkdirs(); f.writeText("A second start of the app only brings the first window to the front. Delete this file to open new windows.") } }
    }

    internal fun probePortsConcurrently(ports: List<Int>, probe: (Int) -> Boolean): Boolean {
        if (ports.isEmpty()) return false
        return runBlocking(Dispatchers.IO) {
            ports.map { port -> async { probe(port) } }.awaitAll().any { it }
        }
    }

    /**
     * Is a window of this data folder other than this one running? (a reset needs the data folder to itself). A listener that explicitly
     * refuses this folder's token is another program or another copy and does not count; a listener that stays silent still does, because
     * the reset wipes the folder and silence cannot prove that it is not one of our windows.
     */
    fun otherWindowsRunning(): Boolean {
        val ports = (1..11).filter { it != number }.map(::portOf)
        return probePortsConcurrently(ports) { port ->
            when (SingleInstanceIpc.occupantOf(port)) {
                SingleInstanceIpc.Occupant.OURS, SingleInstanceIpc.Occupant.UNANSWERED -> true
                SingleInstanceIpc.Occupant.REFUSED, SingleInstanceIpc.Occupant.FREE -> false
            }
        }
    }

    /** What answers on the first window's port: this data folder's window (READY or PENDING) or something that is not ours (UNKNOWN) */
    internal fun firstWindowStatus(): SingleInstanceIpc.StartupStatus = SingleInstanceIpc.startupStatus(FIRST_PORT)

    internal fun isDeepLink(args: Array<String>) = args.any {
        it.contains("://") || it.startsWith("cloudstream", ignoreCase = true) || ShareLinks.isShareOrRedirect(it)
    }

    /**
     * Called by the start-up when the primary IPC port is already bound. Claims slots 2..11 by atomically
     * binding ports 52527..52536. True: this process is another window now (its IPC port is bound and system
     * property is set, the data folder is the same) and must go on starting; false: the arguments belong to the first window.
     */
    fun becomeSecondWindow(args: Array<String>): Boolean = becomeSecondWindow(args, firstWindowStatus())

    internal fun becomeSecondWindow(args: Array<String>, first: SingleInstanceIpc.StartupStatus): Boolean {
        // the TV launcher pressed again brings the running app back: a second full screen window over the first could not be told apart from it
        if (com.lagradost.desktop.tv.TvMode.ARG_ON in args) return false
        if (isDeepLink(args) || !enabled()) return false
        // While the primary's startup profile choice is open (PENDING), a second window must not open Default: forward/exit normally instead.
        // An occupied port that does not answer as this folder's window (UNKNOWN) is not a primary whose choice we can see, so it does not
        // authorise a second window here; the start falls back to [startBesideOtherOwner] only after forwarding has failed.
        // Nothing listening on the primary port at all means there is no primary whose choice could be open, so the
        // second window may start as before. This check is only for the primary; explicit links, disabled multi-window
        // mode, and TV starts retain their existing paths above.
        when (first) {
            SingleInstanceIpc.StartupStatus.READY -> Unit
            SingleInstanceIpc.StartupStatus.PENDING -> return false
            SingleInstanceIpc.StartupStatus.UNKNOWN -> if (SingleInstanceIpc.isRunning(FIRST_PORT)) return false
        }
        return claimWindow()
    }

    /**
     * The primary port is held by something that is not a window of this data folder that answers (another Windows user's app, a copy
     * with another data folder, a listener that refuses the token or never answers), and forwarding to it failed. Nothing of ours can take
     * the arguments, so the start opens a window of its own on a secondary slot instead of exiting. Never used while the first window
     * answers as READY or PENDING: its profile choice (or its window) is ours to respect.
     */
    internal fun startBesideOtherOwner(args: Array<String>, first: SingleInstanceIpc.StartupStatus): Boolean {
        if (first != SingleInstanceIpc.StartupStatus.UNKNOWN) return false
        Log.w(TAG, "port $FIRST_PORT is held by another program (${args.size} argument(s) could not be forwarded); starting a window of its own")
        return claimWindow()
    }

    private fun claimWindow(): Boolean {
        return runCatching {
            val n = claimSlot(2..11) { slot -> SingleInstanceIpc.startServer(portOf(slot)) } ?: return false
            System.setProperty("cloudstream.ipcport", portOf(n).toString())
            number = n
            Log.i(TAG, "window $n on the shared data folder, IPC port ${portOf(n)}")
            true
        }.getOrElse { Log.w(TAG, "could not start another window: $it"); false }
    }
}
