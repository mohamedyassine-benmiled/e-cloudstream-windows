package com.lagradost.desktop.sync

/**
 * Environment names shared with the E-Cloudstream Sync launcher (e-cloudstream-sync).
 *
 * A setting is read under its current name first (E_CLOUDSTREAM_SYNC_<NAME>) and then under the
 * legacy name (EIMON_SYNC_<NAME>), so existing installs and scripts keep working. The launcher
 * sets both names for the children it starts, and this app reads the supervisor markers the same
 * way the launcher does: one pair is used as a whole.
 */
internal object SyncEnvNames {
    const val CURRENT_PREFIX = "E_CLOUDSTREAM_SYNC_"
    const val LEGACY_PREFIX = "EIMON_SYNC_"

    const val ACTIVE_PROFILE_ID = "ACTIVE_PROFILE_ID"
    const val SUPERVISOR_PID = "SUPERVISOR_PID"

    /**
     * Value of setting [name] (the part after the prefix): the current name if set, else the legacy
     * name. An empty value counts as unset. [get] reads one exact variable name.
     */
    fun setting(get: (String) -> String?, name: String): String? {
        for (prefix in listOf(CURRENT_PREFIX, LEGACY_PREFIX)) {
            val value = get(prefix + name)
            if (!value.isNullOrEmpty()) return value
        }
        return null
    }

    /**
     * Whether a supervisor marker is present, so this process runs under a synced profile or the
     * supervisor. The launcher reads one marker pair as a whole (the current names when either is set,
     * otherwise the legacy pair) to find the values; this app only needs presence, so a marker under
     * either generation of names counts. [has] reports whether one exact variable name is present.
     */
    fun supervisorMarkersPresent(has: (String) -> Boolean): Boolean =
        listOf(
            CURRENT_PREFIX + ACTIVE_PROFILE_ID, CURRENT_PREFIX + SUPERVISOR_PID,
            LEGACY_PREFIX + ACTIVE_PROFILE_ID, LEGACY_PREFIX + SUPERVISOR_PID,
        ).any(has)
}
