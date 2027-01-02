package com.lagradost.desktop.update

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** Focused tests for the portable folder updater: payload validation, eimon-sync replacement, data safety and rollback. */
class PortableUpdateTest {
    private val windows: Boolean = System.getProperty("os.name").lowercase().contains("win")

    private fun tempDir(name: String): File = Files.createTempDirectory("cs-portable-$name-").toFile().canonicalFile

    private fun write(path: File, text: String) {
        path.parentFile.mkdirs()
        path.writeText(text)
    }

    private fun newEntries(version: String = "new"): LinkedHashMap<String, String> = linkedMapOf(
        "CloudStream.exe" to "$version exe",
        "app/$version.jar" to "$version app",
        "runtime/bin/javaw.exe" to "$version java",
        "eimon-sync/node.exe" to "$version node",
        "eimon-sync/src/launcher.mjs" to "$version launcher",
        "eimon-sync/LICENSE-node.txt" to "$version license",
        "eimon-sync/vendor-manifest.json" to "{}",
        "portable.txt" to "portable $version",
    )

    private fun buildZip(file: File, entries: Map<String, String>, prefix: String = ""): File {
        file.parentFile.mkdirs()
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            for ((name, text) in entries) {
                zip.putNextEntry(ZipEntry(prefix + name))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return file
    }

    private fun buildTarget(dir: File, withSync: Boolean = true) {
        write(File(dir, "CloudStream.exe"), "old exe")
        write(File(dir, "app/old.jar"), "old app")
        write(File(dir, "runtime/bin/javaw.exe"), "old java")
        if (withSync) {
            write(File(dir, "eimon-sync/node.exe"), "old node")
            write(File(dir, "eimon-sync/src/launcher.mjs"), "old launcher")
            write(File(dir, "eimon-sync/src/stale.mjs"), "stale")
            write(File(dir, "eimon-sync/LICENSE-node.txt"), "old license")
        }
        write(File(dir, "portable.txt"), "portable old")
        write(File(dir, "data/profiles/keep.txt"), "important profile")
        write(File(dir, "data/state.bin"), "state")
        write(File(dir, "my-note.txt"), "user note")
    }

    private fun startUpdater(
        target: File,
        zip: File,
        updateDir: File,
        waitSeconds: Int = 5,
        pollMs: Int = 50,
        extra: List<String> = emptyList(),
    ): Pair<Process, File> {
        updateDir.mkdirs()
        val ps1 = File(updateDir, UpdateCheck.PORTABLE_UPDATER_SCRIPT).apply { writeText(UpdateCheck.portableUpdaterScript()) }
        val log = File(updateDir, "update-test.log")
        val command = mutableListOf(
            "powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", ps1.absolutePath,
            "-Target", target.absolutePath, "-Zip", zip.absolutePath, "-Log", log.absolutePath,
            "-LauncherWaitSeconds", waitSeconds.toString(), "-PollMilliseconds", pollMs.toString(),
        )
        command.addAll(extra)
        return ProcessBuilder(command).redirectErrorStream(true).start() to log
    }

    private fun runUpdater(
        target: File,
        zip: File,
        updateDir: File,
        waitSeconds: Int = 5,
        pollMs: Int = 50,
        extra: List<String> = emptyList(),
    ): Pair<Int, String> {
        val (proc, log) = startUpdater(target, zip, updateDir, waitSeconds, pollMs, extra)
        if (!proc.waitFor(60, TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            fail("portable update helper timed out")
        }
        val output = proc.inputStream.bufferedReader().readText()
        return proc.exitValue() to (if (log.isFile) log.readText() else output)
    }

    private fun createJunction(link: File, target: File): Boolean {
        link.parentFile.mkdirs()
        val proc = ProcessBuilder("cmd.exe", "/d", "/c", "mklink /J \"${link.absolutePath}\" \"${target.absolutePath}\"")
            .redirectErrorStream(true).start()
        proc.inputStream.readBytes()
        return proc.waitFor(15, TimeUnit.SECONDS) && proc.exitValue() == 0 && link.exists()
    }

    private fun removeJunction(link: File) {
        val proc = ProcessBuilder("cmd.exe", "/d", "/c", "rmdir \"${link.absolutePath}\"").redirectErrorStream(true).start()
        proc.inputStream.readBytes()
        proc.waitFor(15, TimeUnit.SECONDS)
    }

    private fun assertOldTargetIntact(target: File, withSync: Boolean = true) {
        assertEquals("old exe", File(target, "CloudStream.exe").readText())
        assertEquals("old app", File(target, "app/old.jar").readText())
        assertFalse(File(target, "app/new.jar").exists())
        assertEquals("old java", File(target, "runtime/bin/javaw.exe").readText())
        if (withSync) {
            assertEquals("old node", File(target, "eimon-sync/node.exe").readText())
            assertEquals("old launcher", File(target, "eimon-sync/src/launcher.mjs").readText())
            assertEquals("stale", File(target, "eimon-sync/src/stale.mjs").readText())
            assertEquals("old license", File(target, "eimon-sync/LICENSE-node.txt").readText())
        }
        assertEquals("portable old", File(target, "portable.txt").readText())
        assertEquals("important profile", File(target, "data/profiles/keep.txt").readText())
        assertEquals("state", File(target, "data/state.bin").readText())
        assertEquals("user note", File(target, "my-note.txt").readText())
        assertTrue(target.listFiles()!!.none { it.name.startsWith(".cloudstream-update-backup-") })
    }

    @Test
    fun payloadValidationAcceptsRootAndWrappedBundlesAndOldTargets() {
        val root = tempDir("validate-accept")
        try {
            val oldTarget = File(root, "portable").also { buildTarget(it, withSync = false) }
            val updates = File(root, "updates")
            val rootZip = buildZip(File(updates, "root.zip"), newEntries())
            assertNull(UpdateCheck.validatePortableUpdatePayload(rootZip, oldTarget))
            val wrappedZip = buildZip(File(updates, "wrapped.zip"), newEntries(), "CloudStream/")
            assertNull(UpdateCheck.validatePortableUpdatePayload(wrappedZip, oldTarget))
            val newTarget = File(root, "new-portable").also { buildTarget(it, withSync = true) }
            assertNull(UpdateCheck.validatePortableUpdatePayload(rootZip, newTarget))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun payloadValidationRejectsIncompleteUnsafeOrDataBearingArchives() {
        val root = tempDir("validate-reject")
        try {
            val target = File(root, "portable").also { buildTarget(it, withSync = true) }
            val updates = File(root, "updates")
            val valid = newEntries()
            val cases = linkedMapOf<String, Map<String, String>>(
                "no eimon-sync" to valid.filterKeys { !it.startsWith("eimon-sync/") },
                "no node" to valid.filterKeys { it != "eimon-sync/node.exe" },
                "no launcher" to valid.filterKeys { it != "eimon-sync/src/launcher.mjs" },
                "no license" to valid.filterKeys { it != "eimon-sync/LICENSE-node.txt" },
                "no exe" to valid.filterKeys { it != "CloudStream.exe" },
                "no javaw" to valid.filterKeys { it != "runtime/bin/javaw.exe" },
                "data folder" to valid + ("data/keep.txt" to "should never be written"),
                "traversal" to valid + ("../escape.txt" to "escape"),
                "nested traversal" to valid + ("app/../../escape.txt" to "escape"),
                "absolute path" to valid + ("/escape.txt" to "escape"),
                "backslash path" to valid + ("app\\evil.txt" to "escape"),
            )
            for ((label, entries) in cases) {
                val zip = buildZip(File(updates, label.replace(' ', '-') + ".zip"), entries)
                assertNotNull(UpdateCheck.validatePortableUpdatePayload(zip, target), "expected rejection for $label")
            }
            // a file outside the wrapped top-level folder is refused too
            val stray = File(updates, "stray.zip")
            ZipOutputStream(FileOutputStream(stray.apply { parentFile.mkdirs() })).use { zip ->
                zip.putNextEntry(ZipEntry("stray.txt")); zip.write("x".toByteArray()); zip.closeEntry()
                for ((name, text) in valid) {
                    zip.putNextEntry(ZipEntry("CloudStream/$name")); zip.write(text.toByteArray()); zip.closeEntry()
                }
            }
            assertNotNull(UpdateCheck.validatePortableUpdatePayload(stray, target))
            assertNotNull(UpdateCheck.validatePortableUpdatePayload(File(updates, "missing.zip"), target))
            val notZip = File(updates, "not-a-zip.zip").apply { writeText("not a zip") }
            assertNotNull(UpdateCheck.validatePortableUpdatePayload(notZip, target))
            assertFalse(File(root, "escape.txt").exists())
            assertOldTargetIntact(target)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun portableUpdateReplacesEcsSyncWithoutStaleFilesAndKeepsUserData() {
        if (!windows) return
        val root = tempDir("replace")
        try {
            val target = File(root, "CloudStream (portable 100%)").also { buildTarget(it, withSync = true) }
            val updates = File(root, "updates")
            val zip = buildZip(File(updates, "e-cloudstream-1.6.2-windows-x64-portable.zip"), newEntries())
            assertNull(UpdateCheck.validatePortableUpdatePayload(zip, target))
            val (exit, log) = runUpdater(target, zip, updates)
            assertEquals(0, exit, log)
            assertEquals("new exe", File(target, "CloudStream.exe").readText())
            assertEquals("new app", File(target, "app/new.jar").readText())
            assertFalse(File(target, "app/old.jar").exists())
            assertEquals("new java", File(target, "runtime/bin/javaw.exe").readText())
            assertEquals("new node", File(target, "eimon-sync/node.exe").readText())
            assertEquals("new launcher", File(target, "eimon-sync/src/launcher.mjs").readText())
            assertEquals("new license", File(target, "eimon-sync/LICENSE-node.txt").readText())
            assertFalse(File(target, "eimon-sync/src/stale.mjs").exists(), "stale bundled launcher files must be removed")
            assertEquals(setOf("new.jar"), File(target, "app").list()!!.toSet())
            assertEquals("important profile", File(target, "data/profiles/keep.txt").readText())
            assertEquals("state", File(target, "data/state.bin").readText())
            assertEquals("user note", File(target, "my-note.txt").readText())
            assertEquals("portable new", File(target, "portable.txt").readText())
            assertTrue(target.listFiles()!!.none { it.name.startsWith(".cloudstream-update-backup-") })
            assertTrue(updates.listFiles()!!.none { it.name.startsWith("portable-extract-") })
            assertTrue(log.contains("update applied"), log)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun oldBundleWithoutEcsSyncUpdatesFromWrappedPortableZip() {
        if (!windows) return
        val root = tempDir("old-bundle")
        try {
            val target = File(root, "portable").also { buildTarget(it, withSync = false) }
            assertFalse(File(target, "eimon-sync").exists())
            val updates = File(root, "updates")
            val zip = buildZip(File(updates, "e-cloudstream-1.6.2-windows-x64-portable.zip"), newEntries(), "CloudStream/")
            assertNull(UpdateCheck.validatePortableUpdatePayload(zip, target))
            val (exit, log) = runUpdater(target, zip, updates)
            assertEquals(0, exit, log)
            assertEquals("new exe", File(target, "CloudStream.exe").readText())
            assertEquals("new app", File(target, "app/new.jar").readText())
            assertEquals("new java", File(target, "runtime/bin/javaw.exe").readText())
            assertEquals("new node", File(target, "eimon-sync/node.exe").readText())
            assertEquals("new launcher", File(target, "eimon-sync/src/launcher.mjs").readText())
            assertEquals("new license", File(target, "eimon-sync/LICENSE-node.txt").readText())
            assertEquals("important profile", File(target, "data/profiles/keep.txt").readText())
            assertEquals("state", File(target, "data/state.bin").readText())
            assertEquals("user note", File(target, "my-note.txt").readText())
            assertTrue(target.listFiles()!!.none { it.name.startsWith(".cloudstream-update-backup-") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun incompletePayloadIsRefusedByHelperWithoutTouchingOldCopy() {
        if (!windows) return
        val root = tempDir("bad-payload")
        try {
            val target = File(root, "portable").also { buildTarget(it, withSync = true) }
            val updates = File(root, "updates")
            val zip = buildZip(File(updates, "broken.zip"), newEntries().filterKeys { it != "eimon-sync/node.exe" })
            assertNotNull(UpdateCheck.validatePortableUpdatePayload(zip, target))
            val (exit, log) = runUpdater(target, zip, updates)
            assertNotEquals(0, exit, log)
            assertTrue(log.contains("failed"), log)
            assertOldTargetIntact(target)
            assertTrue(updates.listFiles()!!.none { it.name.startsWith("portable-extract-") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun junctionsAreNeverFollowedOrDeleted() {
        if (!windows) return
        val root = tempDir("junction")
        val junctions = mutableListOf<File>()
        try {
            val outside = File(root, "outside").apply { mkdirs() }
            write(File(outside, "victim.txt"), "keep me")
            val target = File(root, "portable").also { buildTarget(it, withSync = false) }
            val syncLink = File(target, "eimon-sync")
            assertTrue(createJunction(syncLink, outside), "could not create test junction")
            junctions.add(syncLink)
            val updates = File(root, "updates")
            val zip = buildZip(File(updates, "update.zip"), newEntries())
            val firstReason = UpdateCheck.validatePortableUpdatePayload(zip, target)
            assertNotNull(firstReason)
            assertTrue(firstReason.contains("eimon-sync"), firstReason)
            val (exit1, log1) = runUpdater(target, zip, updates)
            assertNotEquals(0, exit1, log1)
            assertEquals("keep me", File(outside, "victim.txt").readText())
            assertOldTargetIntact(target, withSync = false)
            assertTrue(UpdateCheck.isReparsePoint(syncLink), "the refused junction must not be removed")

            removeJunction(syncLink)
            junctions.remove(syncLink)
            write(File(target, "eimon-sync/node.exe"), "old node")
            write(File(target, "eimon-sync/src/launcher.mjs"), "old launcher")
            write(File(target, "eimon-sync/src/stale.mjs"), "stale")
            write(File(target, "eimon-sync/LICENSE-node.txt"), "old license")
            val outside2 = File(root, "outside2").apply { mkdirs() }
            write(File(outside2, "victim2.txt"), "keep me 2")
            val nested = File(target, "eimon-sync/src/trap")
            assertTrue(createJunction(nested, outside2), "could not create nested test junction")
            junctions.add(nested)
            val secondReason = UpdateCheck.validatePortableUpdatePayload(zip, target)
            assertNotNull(secondReason)
            assertTrue(secondReason.contains("eimon-sync"), secondReason)
            val (exit2, log2) = runUpdater(target, zip, updates)
            assertNotEquals(0, exit2, log2)
            assertEquals("keep me 2", File(outside2, "victim2.txt").readText())
            assertOldTargetIntact(target, withSync = true)
            assertTrue(UpdateCheck.isReparsePoint(nested), "the refused nested junction must not be removed")
        } finally {
            for (junction in junctions) removeJunction(junction)
            root.deleteRecursively()
        }
    }

    @Test
    fun dataJunctionIsLeftAloneAndProfileDataSurvivesUpdate() {
        if (!windows) return
        val root = tempDir("data-junction")
        val junctions = mutableListOf<File>()
        try {
            val target = File(root, "portable").also { buildTarget(it, withSync = true) }
            val realData = File(root, "real-profile-data")
            assertTrue(File(target, "data").renameTo(realData))
            val dataLink = File(target, "data")
            assertTrue(createJunction(dataLink, realData), "could not create data junction")
            junctions.add(dataLink)
            val updates = File(root, "updates")
            val zip = buildZip(File(updates, "update.zip"), newEntries())
            assertNull(UpdateCheck.validatePortableUpdatePayload(zip, target))
            val (exit, log) = runUpdater(target, zip, updates)
            assertEquals(0, exit, log)
            assertEquals("important profile", File(realData, "profiles/keep.txt").readText())
            assertEquals("state", File(realData, "state.bin").readText())
            assertTrue(UpdateCheck.isReparsePoint(dataLink), "the data junction must be left in place")
            assertEquals("new node", File(target, "eimon-sync/node.exe").readText())
        } finally {
            for (junction in junctions) removeJunction(junction)
            root.deleteRecursively()
        }
    }

    @Test
    fun bundledLauncherFinishesFinalSyncBeforeRuntimeIsReplaced() {
        if (!windows) return
        val root = tempDir("launcher-wait")
        var child: Process? = null
        try {
            val target = File(root, "portable").also { buildTarget(it, withSync = true) }
            val fakeNode = File(target, "eimon-sync/node.exe")
            File(System.getenv("SystemRoot") ?: "C:\\Windows", "System32/cmd.exe").copyTo(fakeNode, overwrite = true)
            val syncDone = File(target, "sync-done.txt")
            child = ProcessBuilder(
                fakeNode.absolutePath, "/d", "/c", "ping -n 4 127.0.0.1 >nul & echo synced> \"${syncDone.absolutePath}\"",
            ).redirectErrorStream(true).start()
            Thread.sleep(400)
            assertTrue(child.isAlive, "fake bundled launcher did not stay running")
            val updates = File(root, "updates")
            val zip = buildZip(File(updates, "update.zip"), newEntries())
            val (updater, log) = startUpdater(target, zip, updates, waitSeconds = 20, pollMs = 100)
            try {
                Thread.sleep(800)
                assertTrue(updater.isAlive, "updater must wait for the running bundled launcher")
                assertTrue(File(target, "eimon-sync/src/stale.mjs").exists(), "old runtime must stay until final sync finishes")
                assertFalse(syncDone.exists())
                assertTrue(child.waitFor(30, TimeUnit.SECONDS))
                assertTrue(updater.waitFor(30, TimeUnit.SECONDS), "updater did not finish after launcher exit")
                val logText = if (log.isFile) log.readText() else updater.inputStream.bufferedReader().readText()
                assertEquals(0, updater.exitValue(), logText)
                assertTrue(syncDone.isFile && syncDone.readText().trim() == "synced", "final sync must run before replacement")
                assertEquals("new launcher", File(target, "eimon-sync/src/launcher.mjs").readText())
                assertEquals("new node", File(target, "eimon-sync/node.exe").readText())
                assertFalse(File(target, "eimon-sync/src/stale.mjs").exists())
                assertEquals("important profile", File(target, "data/profiles/keep.txt").readText())
                assertTrue(logText.contains("waiting for bundled E-Cloudstream Sync launcher"), logText)
                assertTrue(logText.contains("bundled E-Cloudstream Sync launcher finished"), logText)
            } finally {
                if (updater.isAlive) updater.destroyForcibly()
            }
        } finally {
            child?.destroyForcibly()
            child?.waitFor(5, TimeUnit.SECONDS)
            Thread.sleep(200)
            root.deleteRecursively()
        }
    }

    @Test
    fun bundledLauncherTimeoutAbortsWithoutReplacingAnything() {
        if (!windows) return
        val root = tempDir("launcher-timeout")
        var child: Process? = null
        try {
            val target = File(root, "portable").also { buildTarget(it, withSync = true) }
            val fakeNode = File(target, "eimon-sync/node.exe")
            File(System.getenv("SystemRoot") ?: "C:\\Windows", "System32/cmd.exe").copyTo(fakeNode, overwrite = true)
            child = ProcessBuilder(fakeNode.absolutePath, "/d", "/c", "ping -n 30 127.0.0.1 >nul").redirectErrorStream(true).start()
            Thread.sleep(400)
            assertTrue(child.isAlive)
            val updates = File(root, "updates")
            val zip = buildZip(File(updates, "update.zip"), newEntries())
            val (exit, log) = runUpdater(target, zip, updates, waitSeconds = 1, pollMs = 100)
            assertNotEquals(0, exit, log)
            assertTrue(log.contains("still running"), log)
            assertTrue(log.contains("without changing any files"), log)
            assertEquals("old exe", File(target, "CloudStream.exe").readText())
            assertEquals("old app", File(target, "app/old.jar").readText())
            assertFalse(File(target, "app/new.jar").exists())
            assertEquals("old java", File(target, "runtime/bin/javaw.exe").readText())
            assertEquals("old launcher", File(target, "eimon-sync/src/launcher.mjs").readText())
            assertEquals("stale", File(target, "eimon-sync/src/stale.mjs").readText())
            assertEquals("important profile", File(target, "data/profiles/keep.txt").readText())
            assertTrue(target.listFiles()!!.none { it.name.startsWith(".cloudstream-update-backup-") })
        } finally {
            child?.destroyForcibly()
            child?.waitFor(5, TimeUnit.SECONDS)
            Thread.sleep(200)
            root.deleteRecursively()
        }
    }

    /** The update script of a Setup, MSI or patch update: the wait, then a stand-in for the installer */
    private fun runWaitScript(kind: UpdateCheck.InstallKind, isPatch: Boolean, target: File, updates: File, waitSeconds: Int): Pair<Boolean, String> {
        updates.mkdirs()
        val log = File(updates, "update.log")
        val installed = File(updates, "installed.txt").apply { delete() }
        val block = UpdateCheck.launcherWaitBlock(kind, isPatch, updates, target, log, waitSeconds)
        assertTrue(block.contains("-WaitOnly"), "expected a wait for $kind patch=$isPatch")
        val script = File(updates, "cloudstream-update.cmd")
        script.writeText(
            "@echo off\r\nsetlocal\r\nset \"CS_LOG=${log.absolutePath.replace("%", "%%")}\"\r\n" + block +
                "echo yes> \"${installed.absolutePath.replace("%", "%%")}\"\r\n:restart\r\n",
        )
        val proc = ProcessBuilder("cmd.exe", "/d", "/c", script.absolutePath).redirectErrorStream(true)
            .redirectOutput(File(updates, "cmd.txt")).start()
        if (!proc.waitFor(60, TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            fail("update script timed out")
        }
        return installed.isFile to (if (log.isFile) log.readText() else File(updates, "cmd.txt").readText())
    }

    @Test
    fun setupMsiAndPatchUpdatesWaitForARunningSupervisedProfile() {
        if (!windows) return
        val root = tempDir("installer-wait")
        var child: Process? = null
        try {
            val target = File(root, "CloudStream (x86) 100%").also { buildTarget(it, withSync = true) }
            val fakeNode = File(target, "eimon-sync/node.exe")
            File(System.getenv("SystemRoot") ?: "C:\\Windows", "System32/cmd.exe").copyTo(fakeNode, overwrite = true)
            val cases = listOf(UpdateCheck.InstallKind.Setup to false, UpdateCheck.InstallKind.Msi to false, UpdateCheck.InstallKind.Portable to true)
            child = ProcessBuilder(fakeNode.absolutePath, "/d", "/c", "ping -n 40 127.0.0.1 >nul").redirectErrorStream(true).start()
            Thread.sleep(400)
            for ((kind, isPatch) in cases) {
                val updates = File(root, "busy-$kind")
                updates.mkdirs()
                val marker = File(updates, "pending-patch.properties").apply { writeText("tag=v1") }
                val (installed, log) = runWaitScript(kind, isPatch, target, updates, waitSeconds = 1)
                assertFalse(installed, "$kind must not install while a profile runs: $log")
                assertTrue(log.contains("update not installed"), log)
                assertEquals(!isPatch, marker.exists(), "a patch that was never tried leaves no failure marker")
            }
            child.destroyForcibly()
            assertTrue(child.waitFor(10, TimeUnit.SECONDS))
            for ((kind, isPatch) in cases) {
                val (installed, log) = runWaitScript(kind, isPatch, target, File(root, "idle-$kind"), waitSeconds = 10)
                assertTrue(installed, "$kind installs once no profile runs: $log")
            }
            // the portable helper waits by itself, and a copy without the bundle has nothing to wait for
            assertEquals("", UpdateCheck.launcherWaitBlock(UpdateCheck.InstallKind.Portable, false, root, target, File(root, "l")))
            assertEquals("", UpdateCheck.launcherWaitBlock(UpdateCheck.InstallKind.Setup, false, root, File(root, "none"), File(root, "l")))
        } finally {
            child?.destroyForcibly()
            child?.waitFor(5, TimeUnit.SECONDS)
            Thread.sleep(200)
            root.deleteRecursively()
        }
    }

    private fun setReadOnly(root: File) = root.walkBottomUp().filter { it.isFile }.forEach { assertTrue(it.setReadOnly()) }

    private fun clearReadOnly(root: File) {
        root.walkBottomUp().forEach { it.setWritable(true) }
    }

    @Test
    fun readOnlyFilesAreReplacedAndOnlyTheRootDataFolderIsLeftOut() {
        if (!windows) return
        val root = tempDir("read-only")
        try {
            val target = File(root, "portable").also { buildTarget(it, withSync = true) }
            setReadOnly(target)
            val updates = File(root, "updates")
            val zip = buildZip(File(updates, "update.zip"), newEntries() + ("app/resources/data/table.bin" to "nested program data"))
            val (exit, log) = runUpdater(target, zip, updates)
            assertEquals(0, exit, log)
            assertEquals("new exe", File(target, "CloudStream.exe").readText())
            assertEquals("portable new", File(target, "portable.txt").readText())
            assertEquals("nested program data", File(target, "app/resources/data/table.bin").readText())
            assertEquals("important profile", File(target, "data/profiles/keep.txt").readText())
            assertTrue(target.listFiles()!!.none { it.name.startsWith(".cloudstream-update-backup-") }, log)
        } finally {
            clearReadOnly(root)
            root.deleteRecursively()
        }
    }

    @Test
    fun aFailedUpdateRestoresReadOnlyFiles() {
        if (!windows) return
        val root = tempDir("read-only-rollback")
        try {
            val target = File(root, "portable").also { buildTarget(it, withSync = true) }
            setReadOnly(target)
            val updates = File(root, "updates")
            val zip = buildZip(File(updates, "update.zip"), newEntries())
            val (exit, log) = runUpdater(target, zip, updates, extra = listOf("-TestFailAfterPartialCopy"))
            assertNotEquals(0, exit, log)
            assertOldTargetIntact(target)
        } finally {
            clearReadOnly(root)
            root.deleteRecursively()
        }
    }

    @Test
    fun packageVerificationTimeLimitAppliesToAProcessThatNeverClosesItsOutput() {
        if (!windows) return
        val script = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .map { File(it, "tools/sync/verify-windows-packages.ps1") }.first { it.isFile }
        val root = tempDir("verify-limit")
        try {
            val probe = File(root, "probe.ps1")
            probe.writeText(
                """
                param([string]${'$'}Script)
                ${'$'}ast = [System.Management.Automation.Language.Parser]::ParseFile(${'$'}Script, [ref]${'$'}null, [ref]${'$'}null)
                ${'$'}f = ${'$'}ast.Find({ param(${'$'}n) ${'$'}n -is [System.Management.Automation.Language.FunctionDefinitionAst] -and ${'$'}n.Name -eq 'Wait-BoundedOutput' }, ${'$'}true)
                . ([scriptblock]::Create(${'$'}f.Extent.Text))
                ${'$'}psi = New-Object System.Diagnostics.ProcessStartInfo 'ping.exe', '-n 30 127.0.0.1'
                ${'$'}psi.UseShellExecute = ${'$'}false
                ${'$'}psi.RedirectStandardOutput = ${'$'}true
                ${'$'}psi.RedirectStandardError = ${'$'}true
                ${'$'}result = Wait-BoundedOutput ([System.Diagnostics.Process]::Start(${'$'}psi)) 1500
                if (${'$'}result) { exit 2 }
                exit 0
                """.trimIndent(),
            )
            val proc = ProcessBuilder(
                "powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", probe.absolutePath, "-Script", script.absolutePath,
            ).redirectErrorStream(true).redirectOutput(File(root, "out.txt")).start()
            val done = proc.waitFor(20, TimeUnit.SECONDS)
            if (!done) proc.destroyForcibly()
            assertTrue(done, "the limit did not apply")
            assertEquals(0, proc.exitValue(), File(root, "out.txt").readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun failedCopyRollsBackOldAppRuntimeAndEcsSync() {
        if (!windows) return
        val root = tempDir("rollback")
        try {
            val target = File(root, "portable").also { buildTarget(it, withSync = true) }
            val updates = File(root, "updates")
            val zip = buildZip(File(updates, "update.zip"), newEntries())
            val (exit, log) = runUpdater(target, zip, updates, extra = listOf("-TestFailAfterPartialCopy"))
            assertNotEquals(0, exit, log)
            assertTrue(log.contains("restoring the previous files"), log)
            assertOldTargetIntact(target, withSync = true)
            assertTrue(updates.listFiles()!!.none { it.name.startsWith("portable-extract-") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun failedRollbackKeepsRecoveryFilesAndSurfacesTheirPath() {
        if (!windows) return
        val cases = listOf(
            Triple("app", "app/old.jar", "old app"),
            Triple("CloudStream.exe", "CloudStream.exe", "old exe"),
        )
        for ((failName, recoveryRel, recoveryText) in cases) {
            val root = tempDir("recovery-" + failName)
            try {
                val target = File(root, "portable").also { buildTarget(it, withSync = true) }
                val updates = File(root, "updates")
                val zip = buildZip(File(updates, "update.zip"), newEntries())
                val (exit, log) = runUpdater(
                    target, zip, updates,
                    extra = listOf("-TestFailAfterPartialCopy", "-TestFailRestore", failName),
                )
                assertNotEquals(0, exit, log)
                assertTrue(log.contains("could not restore") && log.contains(failName), log)
                assertTrue(log.contains("RECOVERY:"), log)
                val backups = target.listFiles()!!.filter { it.name.startsWith(".cloudstream-update-backup-") }
                assertEquals(1, backups.size, log)
                val backup = backups[0]
                assertTrue(log.contains(backup.absolutePath), log)
                assertEquals(recoveryText, File(backup, recoveryRel.replace('/', File.separatorChar)).readText())
                assertFalse(File(target, "app/new.jar").exists())
                assertEquals("important profile", File(target, "data/profiles/keep.txt").readText())
                assertEquals("old java", File(target, "runtime/bin/javaw.exe").readText())
                assertTrue(File(target, "eimon-sync/src/stale.mjs").isFile)
                val note = File(updates, "portable-update-recovery.txt")
                assertTrue(note.isFile, "recovery note missing")
                assertTrue(note.readText().contains(backup.absolutePath))
                if (failName == "app") {
                    assertFalse(File(target, "app").exists(), "failed app restore must leave the recovery folder in place")
                    assertEquals("old exe", File(target, "CloudStream.exe").readText())
                } else {
                    assertFalse(File(target, "CloudStream.exe").exists(), "failed launcher restore must keep the recovery copy")
                    assertEquals("old app", File(target, "app/old.jar").readText())
                }
            } finally {
                root.deleteRecursively()
            }
        }
    }

    @Test
    fun portableCommandBlockEscapesPercentAndInvokesPowerShellHelper() {
        val root = File("C:\\Users\\Test (100%)\\AppData\\Local\\Temp\\cloudstream-update")
        val block = UpdateCheck.buildPortableUpdateCommandBlock(
            updateDir = root,
            targetDir = File("C:\\Games (50%)\\CloudStream"),
            zipFile = File(root, "e-cloudstream-1.6.2-windows-x64-portable.zip"),
            logFile = File(root, "update.log"),
        )
        assertTrue(block.contains("powershell.exe"))
        assertTrue(block.contains("Test (100%%)"))
        assertTrue(block.contains("Games (50%%)"))
        assertTrue(block.contains("-LauncherWaitSeconds ${UpdateCheck.PORTABLE_LAUNCHER_WAIT_SECONDS}"))
        assertTrue(block.contains("set \"CS_EXIT=%ERRORLEVEL%\""))
        assertTrue(block.contains("portable update finished, exit code %CS_EXIT%"))
        assertFalse(block.contains("rmdir /s"), "the blind folder deletion must not be used")
        val script = UpdateCheck.portableUpdaterScript()
        assertTrue(script.contains("eimon-sync"))
        assertTrue(script.contains("ReparsePoint"))
    }
}
