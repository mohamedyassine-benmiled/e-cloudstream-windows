package com.lagradost.desktop.update

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pre-shutdown refusal rules for supervised/profile launches and E-Cloudstream Sync folder overlap. */
class UpdateGuardTest {
    private fun tempDir(name: String): File = Files.createTempDirectory("cs-update-guard-$name-").toFile().canonicalFile

    @Test
    fun normalDefaultLaunchIsNotBlocked() {
        val root = tempDir("normal")
        try {
            val install = File(root, "CloudStream").apply { mkdirs() }
            val env = mapOf(
                "E_CLOUDSTREAM_SYNC_HOME" to File(root, "EimonSync").absolutePath,
                "LOCALAPPDATA" to File(root, "local").absolutePath,
            )
            assertNull(UpdateCheck.profileUpdateRefusal(emptyMap(), emptyList(), emptyMap()))
            assertNull(UpdateCheck.profileUpdateRefusal(env, listOf("--tv"), emptyMap()))
            for (kind in listOf(UpdateCheck.InstallKind.Portable, UpdateCheck.InstallKind.Setup, UpdateCheck.InstallKind.Msi)) {
                assertNull(UpdateCheck.updateRefusalReason(kind, install, env, emptyList(), emptyMap(), root.absolutePath, "Linux"))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun supervisedAndProfileLaunchesAreRefusedWithActionableGuidance() {
        val root = tempDir("profile")
        try {
            val guidance = UpdateCheck.UPDATE_PROFILE_REFUSAL
            assertTrue(guidance.contains("Close e-cloudstream first"), guidance)
            assertTrue(guidance.contains("default"), guidance)
            assertTrue(guidance.contains("Download in browser"), guidance)

            assertEquals(guidance, UpdateCheck.profileUpdateRefusal(mapOf("E_CLOUDSTREAM_SYNC_ACTIVE_PROFILE_ID" to "p_abc"), emptyList(), emptyMap()))
            assertEquals(guidance, UpdateCheck.profileUpdateRefusal(mapOf("E_CLOUDSTREAM_SYNC_SUPERVISOR_PID" to "12345"), emptyList(), emptyMap()))
            assertEquals(guidance, UpdateCheck.profileUpdateRefusal(emptyMap(), listOf("--open-id", "p_abc", "--tv"), emptyMap()))
            assertEquals(guidance, UpdateCheck.profileUpdateRefusal(emptyMap(), listOf("open-id", "p_abc"), emptyMap()))
            assertEquals(guidance, UpdateCheck.profileUpdateRefusal(emptyMap(), listOf("--open-id=p_abc"), emptyMap()))
            assertEquals(guidance, UpdateCheck.profileUpdateRefusal(emptyMap(), emptyList(), mapOf("cloudstream.data" to File(root, "profile-data").path)))
            assertEquals(guidance, UpdateCheck.profileUpdateRefusal(emptyMap(), emptyList(), mapOf("cloudstream.ipcport" to "53001")))
            assertEquals(guidance, UpdateCheck.profileUpdateRefusal(emptyMap(), emptyList(), mapOf("cloudstream.downloads" to File(root, "dl").path)))
            assertEquals(guidance, UpdateCheck.profileUpdateRefusal(mapOf("JAVA_TOOL_OPTIONS" to "-Dcloudstream.data=${File(root, "profile-data").path} -Xmx2g"), emptyList(), emptyMap()))
            assertEquals(guidance, UpdateCheck.profileUpdateRefusal(mapOf("_JAVA_OPTIONS" to "-Dcloudstream.data=${File(root, "profile-data").path}"), emptyList(), emptyMap()))
            assertEquals(guidance, UpdateCheck.profileUpdateRefusal(mapOf("JAVA_TOOL_OPTIONS" to "\"-Dcloudstream.data=${File(root, "profile data").path}\""), emptyList(), emptyMap()))

            // blank values, unrelated options and plain --tv are not profile launches by themselves
            assertNull(UpdateCheck.profileUpdateRefusal(mapOf("E_CLOUDSTREAM_SYNC_ACTIVE_PROFILE_ID" to " "), listOf("--tv"), mapOf("cloudstream.data" to "")))
            assertNull(UpdateCheck.profileUpdateRefusal(mapOf("JAVA_TOOL_OPTIONS" to "-Dfoo=bar"), listOf("--safe-graphics"), emptyMap()))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aSecondWindowIsRefusedAsASecondWindowNotAsASyncProfile() {
        val root = tempDir("second-window")
        try {
            val install = File(root, "CloudStream").apply { mkdirs() }
            val env = mapOf("E_CLOUDSTREAM_SYNC_HOME" to File(root, "sync").absolutePath)
            val own = mapOf("cloudstream.ipcport" to com.lagradost.desktop.platform.MultiInstance.portOf(2).toString())
            fun reason(env: Map<String, String>, properties: Map<String, String>) = UpdateCheck.updateRefusalReason(
                UpdateCheck.InstallKind.Setup, install, env, emptyList(), properties, root.absolutePath, "Linux", windowNumber = 2,
            )
            assertEquals(UpdateCheck.UPDATE_SECOND_WINDOW_REFUSAL, reason(env, own))
            // a second window of a synced profile keeps the profile answer
            assertEquals(UpdateCheck.UPDATE_PROFILE_REFUSAL, reason(env + ("E_CLOUDSTREAM_SYNC_SUPERVISOR_PID" to "12"), own))
            assertEquals(UpdateCheck.UPDATE_PROFILE_REFUSAL, reason(env, own + ("cloudstream.data" to "profile")))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun syncHomeOverlappingReplaceableTreesIsRefusedForEveryBranch() {
        val root = tempDir("overlap")
        try {
            val install = File(root, "CloudStream")
            for (sub in listOf("app", "runtime", "eimon-sync", "data", "other")) File(install, sub).mkdirs()
            val protected = listOf(
                File(install, "eimon-sync/profiles"),
                File(install, "eimon-sync"),
                File(install, "app/data"),
                File(install, "runtime"),
                install,
                File(install.path + File.separator + "other" + File.separator + ".." + File.separator + "eimon-sync"),
                root, // containing the installation also overlaps what is replaced
            )
            val safe = mapOf(
                "E_CLOUDSTREAM_SYNC_HOME" to File(root, "separate-sync-home").absolutePath,
                "LOCALAPPDATA" to File(root, "local").absolutePath,
            )
            assertNotNull(UpdateCheck.launcherSyncHome(safe, root.absolutePath, "Linux"))
            for (kind in listOf(UpdateCheck.InstallKind.Portable, UpdateCheck.InstallKind.Setup, UpdateCheck.InstallKind.Msi)) {
                for (home in protected) {
                    val env = mapOf("E_CLOUDSTREAM_SYNC_HOME" to home.absolutePath, "LOCALAPPDATA" to File(root, "local").absolutePath)
                    val reason = UpdateCheck.syncHomeOverlapRefusal(kind, install, env, root.absolutePath, "Linux")
                    assertNotNull(reason, "expected overlap refusal for $kind home=$home")
                    assertEquals(UpdateCheck.UPDATE_SYNC_HOME_REFUSAL, reason)
                    assertTrue(reason.contains("E_CLOUDSTREAM_SYNC_HOME"), reason)
                    assertTrue(reason.contains("default"), reason)
                }
                val reason = UpdateCheck.updateRefusalReason(kind, install, safe, emptyList(), emptyMap(), root.absolutePath, "Linux")
                assertNull(reason, "separate sync home must be allowed for $kind")
            }
            // a portable copy may keep E_CLOUDSTREAM_SYNC_HOME under its untouched data folder, but installed copies protect legacy data
            val dataHome = mapOf("E_CLOUDSTREAM_SYNC_HOME" to File(install, "data/eimon-sync").absolutePath)
            assertNull(UpdateCheck.syncHomeOverlapRefusal(UpdateCheck.InstallKind.Portable, install, dataHome, root.absolutePath, "Linux"))
            assertNotNull(UpdateCheck.syncHomeOverlapRefusal(UpdateCheck.InstallKind.Setup, install, dataHome, root.absolutePath, "Linux"))
            assertNotNull(UpdateCheck.syncHomeOverlapRefusal(UpdateCheck.InstallKind.Msi, install, dataHome, root.absolutePath, "Linux"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun defaultLauncherHomeOverlappingInstallFolderIsAlsoRefused() {
        val root = tempDir("default-home")
        try {
            val install = File(root, "CloudStream")
            for (sub in listOf("app", "runtime", "eimon-sync")) File(install, sub).mkdirs()
            // Windows default: %LOCALAPPDATA%\EimonSync; pointing LOCALAPPDATA at the install puts the home inside it.
            val winEnv = mapOf("LOCALAPPDATA" to install.absolutePath)
            assertNotNull(UpdateCheck.syncHomeOverlapRefusal(UpdateCheck.InstallKind.Setup, install, winEnv, root.absolutePath, "Windows 11"))
            assertNull(UpdateCheck.syncHomeOverlapRefusal(UpdateCheck.InstallKind.Setup, install, mapOf("LOCALAPPDATA" to File(root, "local").absolutePath), root.absolutePath, "Windows 11"))
            // Linux default: $XDG_DATA_HOME/eimon-sync, here inside the install folder so it overlaps eimon-sync
            val linuxEnv = mapOf("XDG_DATA_HOME" to install.absolutePath)
            assertNotNull(UpdateCheck.syncHomeOverlapRefusal(UpdateCheck.InstallKind.Portable, install, linuxEnv, root.absolutePath, "Linux"))
            assertNull(UpdateCheck.syncHomeOverlapRefusal(UpdateCheck.InstallKind.Portable, install, mapOf("XDG_DATA_HOME" to File(root, "share").absolutePath), root.absolutePath, "Linux"))
            val nodeHome = File(root, "node-home")
            assertEquals(File(nodeHome, ".local/share/eimon-sync").absoluteFile,
                UpdateCheck.launcherSyncHome(mapOf("HOME" to nodeHome.absolutePath), File(root, "different-jvm-home").absolutePath, "Linux"),
                "Linux's HOME fast-path must match the Node launcher when user.home disagrees")
        } finally {
            root.deleteRecursively()
        }
    }
}
