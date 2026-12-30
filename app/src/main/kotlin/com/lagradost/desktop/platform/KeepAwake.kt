package com.lagradost.desktop.platform

/**
 * Keeps the screen on and the PC awake while a video plays on Linux (Windows does the same in [WinMedia] with SetThreadExecutionState).
 *
 * A child of `systemd-inhibit` holds the idle, sleep and lid locks; `tail --pid=<this pid> -f /dev/null` ends it as soon as this process is
 * gone (a crash leaves no inhibitor behind for ever), and it is ended at once when playback pauses, the player is closed or the app exits.
 * A PC without systemd-inhibit (or tail) is left alone: a video still plays, the screen may just dim.
 */
object LinuxKeepAwake {
    /** What is run while the screen is held; [pid] is the process whose end releases the lock even when nobody asked to */
    fun command(pid: Long = ProcessHandle.current().pid()): List<String> = listOf(
        "systemd-inhibit", "--what=idle:sleep:handle-lid-switch", "--who=CloudStream", "--why=Playing a video",
        "--mode=block", "tail", "--pid=$pid", "-f", "/dev/null",
    )

    /** Starts an inhibitor; tests replace it to watch what is started and stopped */
    internal var launch: (List<String>) -> Process? = { cmd ->
        runCatching { ProcessBuilder(cmd).redirectErrorStream(true).start() }.getOrNull()
    }

    private var process: Process? = null
    private var held = false

    /** The screen is held right now (an inhibitor was started and not stopped yet) */
    val holding: Boolean @Synchronized get() = held

    /** [on]: hold the screen while a video plays; the same state twice does nothing (the player reports pause/resume and every status tick) */
    @Synchronized
    fun set(on: Boolean) {
        if (on == held) return
        held = on
        if (on) {
            process = runCatching { launch(command()) }.getOrNull()
        } else {
            val p = process
            process = null
            runCatching { p?.destroy() }
        }
    }

    /** Tests: drop the state (and any child) and put the default launcher back */
    internal fun resetForTest() {
        val p = process
        process = null
        held = false
        runCatching { p?.destroy() }
        launch = { cmd -> runCatching { ProcessBuilder(cmd).redirectErrorStream(true).start() }.getOrNull() }
    }
}
