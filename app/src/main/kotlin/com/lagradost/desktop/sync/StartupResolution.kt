package com.lagradost.desktop.sync

import kotlinx.coroutines.CompletableDeferred

/**
 * Whether this process has decided that it runs the local (Default) app. It lives outside the window, so a window that is
 * rebuilt (TV error recovery) never asks for a profile again. Between [begin] and [resolve] nothing behind the startup
 * screens may take input or write the Default profile's data.
 */
internal class StartupResolution {
    @Volatile private var begun = false

    @Volatile
    var resolved = false
        private set

    @Volatile private var signal = CompletableDeferred<Unit>()

    /** True while the startup profile check or chooser is still undecided. Never true where no startup gate was begun. */
    val blocking: Boolean get() = begun && !resolved

    fun begin() {
        begun = true
    }

    fun resolve() {
        resolved = true
        signal.complete(Unit)
    }

    suspend fun awaitNotBlocking() {
        if (blocking) signal.await()
    }

    internal fun resetForTest() {
        begun = false
        resolved = false
        signal = CompletableDeferred()
    }

    companion object {
        /** The one state of this app process */
        val app = StartupResolution()
    }
}
