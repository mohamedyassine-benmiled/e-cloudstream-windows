package com.lagradost.desktop.iptv

/**
 * Used from a class loader of its own together with a fresh IptvPlaylists (IptvStateTest.aFailedReadLeavesTheStoreUnloadedAndNoSaveOverwritesTheUnreadLogins):
 * the probe and that IptvPlaylists are loaded by the same isolated loader, so the probe can call it with plain Kotlin.
 */
internal object FreshIptvProbe {
    /** Signs in on the given (freshly loaded) IptvPlaylists and returns the id of the playlist it created in memory */
    suspend fun signInFresh(instance: Any, server: String, user: String, pass: String, name: String): String {
        val fresh = instance as IptvPlaylists
        return fresh.signIn(server, user, pass, wantedName = name, prefetch = false).getOrThrow().playlist.id
    }
}
