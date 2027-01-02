package com.lagradost.desktop.platform

import java.awt.EventQueue
import java.awt.Window
import java.awt.event.WindowEvent

/**
 * The app's normal window-close path, shared with the profile handoff.
 *
 * A plain close (close button, TV Quit, dev server /quit, tray) dispatches WINDOW_CLOSING and reaches
 * NativeApp.onCloseRequest, which runs the shutdown steps (geometry, IPC server stop, clean-exit mark,
 * activities destroyed, temp files cleaned) and exits.
 *
 * A handoff registers a one-shot proceed action and then dispatches the same WINDOW_CLOSING event.
 * The proceed action (writing `proceed\n` to the launcher) is called at the start of onCloseRequest —
 * only after the close was accepted and only if the exit is not blocked. If it fails, onCloseRequest
 * stops without marking a clean exit or calling exitApplication, so the app stays open and the
 * launcher sees stdin closed before proceed.
 */
object AppShutdown {
    private data class Pending(val proceed: () -> Boolean, val onResult: (String?) -> Unit)

    private val lock = Any()
    private var pending: Pending? = null

    @Volatile
    private var closing = false

    /** True while a close has passed the handoff gate and the normal shutdown is running. */
    fun isShuttingDown(): Boolean = closing

    /** Extra exit guard: true means unsaved/blocked work must keep the window open. Only applies to handoff closes. */
    internal var exitBlocked: () -> Boolean = { false }

    /** Window lookup; replaced in tests. */
    internal var windowProvider: () -> Window? = { com.lagradost.desktop.ui.DesktopUiHost.window }

    /**
     * Called at the start of the normal close handler (EDT). Runs a pending handoff proceed action.
     * Returns false when the exact proceed write failed and the window must stay open.
     */
    fun beforeShutdown(): Boolean {
        val p: Pending?
        synchronized(lock) {
            if (closing) return true
            p = pending
            pending = null
        }
        if (p == null) return true
        val blocked = runCatching { exitBlocked() }.getOrDefault(true)
        if (blocked) {
            runCatching { p.onResult("EXIT_BLOCKED") }
            return false
        }
        val ok = runCatching { p.proceed() }.getOrDefault(false)
        if (!ok) {
            runCatching { p.onResult("PROCEED_FAILED") }
            return false
        }
        synchronized(lock) { closing = true }
        runCatching { p.onResult(null) }
        return true
    }

    /**
     * Requests the normal close path for a handoff. [proceed] runs on the EDT inside onCloseRequest;
     * [onResult] receives null when the shutdown is underway, or EXIT_BLOCKED / PROCEED_FAILED when
     * the app stays open.
     */
    fun requestHandoffClose(proceed: () -> Boolean, onResult: (String?) -> Unit) {
        val window = windowProvider()
        if (window == null || !window.isDisplayable) {
            onResult("EXIT_BLOCKED")
            return
        }
        if (runCatching { exitBlocked() }.getOrDefault(true)) {
            onResult("EXIT_BLOCKED")
            return
        }
        synchronized(lock) {
            if (closing || pending != null) {
                onResult("EXIT_BLOCKED")
                return
            }
            pending = Pending(proceed, onResult)
        }
        EventQueue.invokeLater {
            if (!window.isDisplayable) {
                val p = synchronized(lock) { pending?.also { pending = null } }
                p?.onResult?.invoke("EXIT_BLOCKED")
                return@invokeLater
            }
            val dispatched = runCatching {
                window.dispatchEvent(WindowEvent(window, WindowEvent.WINDOW_CLOSING))
            }.isSuccess
            if (!dispatched) {
                val p = synchronized(lock) { pending?.also { pending = null } }
                p?.onResult?.invoke("EXIT_BLOCKED")
            }
        }
    }

    /** Arms a pending handoff without needing an AWT window (unit tests of the close gate). */
    internal fun installPendingForTest(proceed: () -> Boolean, onResult: (String?) -> Unit) {
        synchronized(lock) { pending = Pending(proceed, onResult) }
    }

    internal fun resetForTest() {
        synchronized(lock) {
            pending = null
            closing = false
        }
        exitBlocked = { false }
        windowProvider = { com.lagradost.desktop.ui.DesktopUiHost.window }
    }
}
