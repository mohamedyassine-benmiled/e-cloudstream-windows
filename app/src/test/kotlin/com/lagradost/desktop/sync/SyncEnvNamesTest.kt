package com.lagradost.desktop.sync

import com.lagradost.desktop.update.UpdateCheck
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Current E_CLOUDSTREAM_SYNC_* names first, legacy EIMON_SYNC_* fallback, and the supervisor marker presence rule. */
class SyncEnvNamesTest {
    private fun setting(env: Map<String, String>, name: String): String? =
        SyncEnvNames.setting({ env[it] }, name)

    @Test
    fun currentNameWinsOverLegacyName() {
        val env = mapOf("E_CLOUDSTREAM_SYNC_HOME" to "new", "EIMON_SYNC_HOME" to "old")
        assertEquals("new", setting(env, "HOME"))
    }

    @Test
    fun legacyNameIsTheFallback() {
        assertEquals("old", setting(mapOf("EIMON_SYNC_HOME" to "old"), "HOME"))
    }

    @Test
    fun emptyCurrentNameCountsAsUnsetAndLegacyIsUsed() {
        val env = mapOf("E_CLOUDSTREAM_SYNC_HOME" to "", "EIMON_SYNC_HOME" to "old")
        assertEquals("old", setting(env, "HOME"))
    }

    @Test
    fun emptyEverywhereIsUnsetAndDifferentSettingsAreNotMixed() {
        assertNull(setting(mapOf("E_CLOUDSTREAM_SYNC_HOME" to "", "EIMON_SYNC_HOME" to ""), "HOME"))
        assertNull(setting(mapOf("EIMON_SYNC_PORT" to "8444"), "HOME"))
    }

    @Test
    fun supervisorMarkerPresenceAcceptsEitherGenerationAndEitherName() {
        fun present(vararg names: String): Boolean {
            val set = names.toSet()
            return SyncEnvNames.supervisorMarkersPresent { it in set }
        }
        assertFalse(present())
        assertFalse(present("E_CLOUDSTREAM_SYNC_HOME", "EIMON_SYNC_HOME"), "unrelated names are not supervisor markers")
        assertTrue(present("E_CLOUDSTREAM_SYNC_ACTIVE_PROFILE_ID"))
        assertTrue(present("E_CLOUDSTREAM_SYNC_SUPERVISOR_PID"))
        assertTrue(present("EIMON_SYNC_ACTIVE_PROFILE_ID"))
        assertTrue(present("EIMON_SYNC_SUPERVISOR_PID"))
        assertTrue(present("E_CLOUDSTREAM_SYNC_ACTIVE_PROFILE_ID", "EIMON_SYNC_SUPERVISOR_PID"))
    }

    @Test
    fun startupPolicyTreatsLegacyMarkersAsSupervised() {
        val legacy = StartupSyncPolicy.detect(mapOf("EIMON_SYNC_ACTIVE_PROFILE_ID" to "p_legacy1"), emptyList(), emptyMap(), 1, false)
        val current = StartupSyncPolicy.detect(mapOf("E_CLOUDSTREAM_SYNC_SUPERVISOR_PID" to "123"), emptyList(), emptyMap(), 1, false)
        val none = StartupSyncPolicy.detect(mapOf("EIMON_SYNC_HOME" to "/x"), emptyList(), emptyMap(), 1, false)
        assertTrue(legacy.supervised)
        assertTrue(current.supervised)
        assertFalse(none.supervised)
    }

    @Test
    fun updateGuardTreatsLegacyMarkersAsSupervisedAndReadsLegacyHome() {
        assertEquals(
            UpdateCheck.UPDATE_PROFILE_REFUSAL,
            UpdateCheck.profileUpdateRefusal(mapOf("EIMON_SYNC_SUPERVISOR_PID" to "77"), emptyList(), emptyMap()),
        )
        assertNull(UpdateCheck.profileUpdateRefusal(mapOf("EIMON_SYNC_HOME" to "/x"), emptyList(), emptyMap()))

        val dir = Files.createTempDirectory("ecs-env-legacy-home-").toFile()
        try {
            val home = UpdateCheck.launcherSyncHome(
                mapOf("EIMON_SYNC_HOME" to dir.path), userHome = null, osName = "Windows 11",
            )
            assertEquals(dir.canonicalFile, home)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun launcherHomeAndAppImageReadCurrentThenLegacyNames() {
        val current = SyncEnvironment.resolve(
            appPath = null, isWindows = false, env = mapOf("E_CLOUDSTREAM_SYNC_HOME" to "/srv/sync-new"), userHome = "/home/u",
        )
        assertEquals(File("/srv/sync-new").absoluteFile, current.launcherHome)

        val legacy = SyncEnvironment.resolve(
            appPath = null, isWindows = false, env = mapOf("EIMON_SYNC_HOME" to "/srv/sync-old"), userHome = "/home/u",
        )
        assertEquals(File("/srv/sync-old").absoluteFile, legacy.launcherHome)

        val portablePath = File(System.getProperty("java.io.tmpdir"), "ecs-portable/CloudStream").path
        assertTrue(SyncEnvironment.resolve(portablePath, false, mapOf("E_CLOUDSTREAM_SYNC_APPIMAGE" to "1"), "/home/u").appImage)
        assertTrue(SyncEnvironment.resolve(portablePath, false, mapOf("EIMON_SYNC_APPIMAGE" to "1"), "/home/u").appImage)
        assertFalse(SyncEnvironment.resolve(portablePath, false, mapOf("EIMON_SYNC_APPIMAGE" to "0"), "/home/u").appImage)
    }
}
