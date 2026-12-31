package com.lagradost.desktop.ui.tv

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot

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
    fun report(t: Throwable) {
        val raw = (t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName).lineSequence().take(3).joinToString(" ").take(200)
        val detail = com.lagradost.desktop.runtime.LogMask.mask(raw)
        Snapshot.withMutableSnapshot { current = PageError(entryId, "This page could not be shown", detail) }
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
