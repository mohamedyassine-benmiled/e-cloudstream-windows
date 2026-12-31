package com.lagradost.desktop.core

import androidx.compose.runtime.snapshots.Snapshot

/**
 * Creates the app's global Compose snapshot states once, at engine start, before the first composition runs.
 *
 * Compose refuses to read a state that was created on another thread after the reading composition's snapshot was taken ("Reading a state that
 * was created after the snapshot was taken or in a snapshot that has not yet been applied"). Most states are made by their object's first
 * touch; when a background thread (the IPTV sign-in, a list read, a plugin load) touches such an object while a page is being composed, that
 * page crashes. Warming them here keeps their creation on the starting thread. Background writes are applied in a mutable snapshot of their own
 * (see `IptvPlaylists.editPlaylists`), or are not Compose state at all (XtreamLists.progress is a StateFlow).
 */
object GlobalState {
    @Volatile
    private var warmed = false

    fun warm() {
        if (warmed) return
        synchronized(this) {
            if (warmed) return
            warmed = true
            // IPTV: touched by sign-in and list reads on IO threads while the playlist cards compose
            com.lagradost.desktop.iptv.IptvPlaylists.playlists
            com.lagradost.desktop.iptv.XtreamLists.progress
            // TV mode shell and overlays (SHELL, keyboard, menus, lock, pointer, focus registry)
            com.lagradost.desktop.tv.TvMode.choice
            com.lagradost.desktop.tv.TvMode.active
            com.lagradost.desktop.ui.tv.TvNav.focused
            com.lagradost.desktop.ui.tv.TvNav.items
            com.lagradost.desktop.ui.tv.TvNav.cursor.sync(emptyList())
            com.lagradost.desktop.ui.tv.TvOverlays.current
            com.lagradost.desktop.ui.tv.TvPointer.visible
            com.lagradost.desktop.ui.tv.TvFocus.hasFocus()
            com.lagradost.desktop.ui.shell.PinLock.covered
            com.lagradost.desktop.ui.fluent.Overlays.dialogs
            // navigation and the rest of the global state of the app
            Navigator.stack
            Navigator.lastWasBack
            Navigator.enteringPlayer
            Kids.version
            com.lagradost.desktop.ui.screens.home.HomeLayout.mixed()
        }
    }

    /** Applies a change to global Compose state from any thread (a mutable snapshot of its own; nested ones are fine) */
    inline fun <T> edit(block: () -> T): T = Snapshot.withMutableSnapshot(block)
}
