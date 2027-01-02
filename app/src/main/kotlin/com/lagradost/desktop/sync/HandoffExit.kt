package com.lagradost.desktop.sync

/**
 * The app's normal window-close path, as used by the profile handoff. The real implementation runs
 * the same onCloseRequest steps as a user closing the window (geometry, IPC stop, clean-exit mark,
 * activity destruction, temp-file cleanup) and calls [writeProceed] from inside that close request;
 * only if it returns true does the app close. Tests replace it with a fake.
 */
internal interface HandoffExit {
    /**
     * Asks for the normal shutdown. [writeProceed] writes `proceed\n` to the launcher and returns
     * whether that worked. [onResult] is called with null when shutdown is underway, or with an error
     * code ("EXIT_BLOCKED", "PROCEED_FAILED") when the app stayed open.
     */
    fun requestClose(writeProceed: () -> Boolean, onResult: (errorCode: String?) -> Unit)
}

internal object DesktopHandoffExit : HandoffExit {
    override fun requestClose(writeProceed: () -> Boolean, onResult: (errorCode: String?) -> Unit) {
        com.lagradost.desktop.platform.AppShutdown.requestHandoffClose(writeProceed, onResult)
    }
}
