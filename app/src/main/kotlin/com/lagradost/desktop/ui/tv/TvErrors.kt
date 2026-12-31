package com.lagradost.desktop.ui.tv

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.WindowExceptionHandler
import java.awt.EventQueue

/**
 * A page of TV mode failed while it was being drawn (an error in a page, a view or an extension's data): the window's exception handler tells
 * this object, and the shell shows an error page with Reload and Home instead of a dead or frozen page. The remote keeps working on it.
 */
object TvErrors {
    class PageError(val entryId: Long, val title: String, val detail: String)

    var current by mutableStateOf<PageError?>(null)
        private set

    /** The entry of the page in front (set by the TV shell): an error belongs to the page that was open when it happened */
    @Volatile
    internal var entryId: Long = -1L

    /** Called from the window's uncaught exception handler (any thread): no logins in the words shown (the message is masked) */
    internal fun report(t: Throwable, failedEntry: Long = entryId) {
        val raw = (t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName).lineSequence().take(3).joinToString(" ").take(200)
        val detail = com.lagradost.desktop.runtime.LogMask.mask(raw)
        Snapshot.withMutableSnapshot { current = PageError(failedEntry, "This page could not be shown", detail) }
    }

    internal fun forEntry(id: Long): PageError? = current?.takeIf { it.entryId == id || it.entryId < 0L }

    fun clear() {
        if (current != null) Snapshot.withMutableSnapshot { current = null }
    }

    internal fun resetForTest() {
        current = null
        entryId = -1L
    }
}

/** Lives outside the window scene that may lose its recomposer. */
@OptIn(ExperimentalComposeUiApi::class)
internal class TvWindowRecovery {
    var generation by mutableStateOf(0)
        private set

    private val recent = ArrayDeque<Long>()

    @Composable
    fun WindowGeneration(content: @Composable (Int) -> Unit) {
        val current = generation
        key(current) { content(current) }
    }

    fun handler(windowGeneration: Int, onUnhandled: (Throwable) -> Unit) = WindowExceptionHandler { failure ->
        val entry = TvErrors.entryId
        // Compose may still be unwinding when the window exception handler runs.
        EventQueue.invokeLater {
            if (windowGeneration != generation) return@invokeLater
            if (!com.lagradost.desktop.tv.TvMode.active) {
                onUnhandled(failure)
                return@invokeLater
            }
            val now = System.nanoTime()
            while (recent.isNotEmpty() && now - recent.first() > 10_000_000_000L) recent.removeFirst()
            if (recent.size >= 3) {
                android.util.Log.w("UI", "TV window recovery limit reached")
                onUnhandled(failure)
                return@invokeLater
            }
            recent.addLast(now)
            TvErrors.report(failure, entry)
            TvNav.leave()
            generation++
        }
    }
}
