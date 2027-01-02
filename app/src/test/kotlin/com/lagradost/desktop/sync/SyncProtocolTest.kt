package com.lagradost.desktop.sync

import org.junit.After
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncProtocolTest {
    private val roots = mutableListOf<File>()

    @After
    fun cleanup() {
        roots.forEach { runCatching { it.deleteRecursively() } }
        roots.clear()
    }

    private fun tempRoot(): File = Files.createTempDirectory("ecs-sync-protocol-test").toFile().also { roots += it }

    private fun write(file: File, text: String = "") {
        file.parentFile.mkdirs()
        file.writeText(text)
    }

    // ---------------------------------------------------------------- server address

    @Test
    fun serverAddressAcceptsHostPortAndOwnerPageAddressWithDefaultPort8444() {
        val host = assertNotNull(SyncServerTarget.parse("192.168.50.10"))
        assertEquals("192.168.50.10", host.host)
        assertEquals(8444, host.port)
        assertEquals("192.168.50.10:8444", host.cliTarget)
        assertEquals("https://192.168.50.10:8444", host.browserUrl)

        val pasted = assertNotNull(SyncServerTarget.parse("  https://sync.example.test:9443/  "))
        assertEquals("sync.example.test", pasted.host)
        assertEquals(9443, pasted.port)
        assertEquals("sync.example.test:9443", pasted.cliTarget)
        assertEquals("https://sync.example.test:9443", pasted.browserUrl)

        val defaultHttpsPort = assertNotNull(SyncServerTarget.parse("https://sync.example.test:443"))
        assertEquals("https://sync.example.test", defaultHttpsPort.browserUrl)
        assertEquals("sync.example.test:443", defaultHttpsPort.cliTarget)

        val v6 = assertNotNull(SyncServerTarget.parse("https://[fe80::1]:8444"))
        assertEquals("fe80::1", v6.host)
        assertEquals("[fe80::1]:8444", v6.cliTarget)
        assertEquals("https://[fe80::1]:8444", v6.browserUrl)
    }

    @Test
    fun serverAddressRefusesSchemesPathsAndMalformedHosts() {
        listOf(
            "", "   ", "http://192.168.50.10:8444", "https://", "https:///path",
            "192.168.50.10/path", "192.168.50.10:8444/owner", "192.168.50.10:8444?x=1",
            "user@192.168.50.10", "192.168.50.10:", "192.168.50.10:0", "192.168.50.10:65536",
            "192.168.50.10:99999", "-bad.example", "bad..example", "bad example", "bad_host",
            "[fe80::1", "[fe80::1]:", "[fe80::1:8444", "[1::2::3]:8444", "[gggg::1]:8444",
            "[2001:db8::1]:70000", "192.168.50.10\nother", "192.168.50.10:8444 extra",
        ).forEach { input ->
            assertNull(SyncServerTarget.parse(input), "must refuse: $input")
        }
    }

    // ---------------------------------------------------------------- profile list

    @Test
    fun profileListReadsNamesWithSpacesUnicodeAndKeepsLauncherOrder() {
        val out = "Mom  p_mom123  port 53001\r\n" +
            "Living Room  TV  p_lr456  port 53222\n" +
            "Éimon  p_ei789  port 53999\n"
        val result = SyncParse.profileList(out)
        assertTrue(result is SyncListResult.Success)
        assertEquals(
            listOf(
                SyncProfile("p_mom123", "Mom", 53001),
                SyncProfile("p_lr456", "Living Room  TV", 53222),
                SyncProfile("p_ei789", "Éimon", 53999),
            ),
            result.profiles,
        )
    }

    @Test
    fun profileListHandlesNoProfilesAndRejectsAnswersItDoesNotUnderstand() {
        assertEquals(SyncListResult.Success(emptyList()), SyncParse.profileList("No profiles yet.\n"))
        assertEquals(SyncListResult.Success(emptyList()), SyncParse.profileList("\n"))
        assertEquals(SyncListResult.Failure("PROFILE_LIST_INVALID"), SyncParse.profileList("Profiles: 1\n"))
        assertEquals(SyncListResult.Failure("PROFILE_LIST_INVALID"), SyncParse.profileList("Mom  p_mom123  port 52525\n"), "reserved port is refused")
        assertEquals(SyncListResult.Failure("PROFILE_LIST_INVALID"), SyncParse.profileList("Mom  p_mom123  port 53001\nOther  p_mom123  port 53002\n"), "duplicate ids refused")
        assertEquals(SyncListResult.Failure("PROFILE_LIST_INVALID"), SyncParse.profileList("Mom  p_mom123  port 53001\nOther  p_other  port 53001\n"), "duplicate ports refused")
        assertEquals(SyncListResult.Failure("PROFILE_LIST_INVALID"), SyncParse.profileList("   p_mom123  port 53001\n"), "blank name refused")
    }

    // ---------------------------------------------------------------- connect JSON and errors

    @Test
    fun connectEventsAreParsedStrictly() {
        assertEquals(SyncConnectEvent.NeedCode, SyncParse.connectEvent("""{"event":"need-code"}"""))
        assertEquals(SyncConnectEvent.Waiting, SyncParse.connectEvent("""{"event":"waiting"}"""))
        assertEquals(SyncConnectEvent.Done, SyncParse.connectEvent("""{"event":"done"}"""))
        assertEquals(SyncConnectEvent.CheckNumber("012345"), SyncParse.connectEvent("""{"event":"check-number","number":"012345"}"""))
        assertEquals(SyncConnectEvent.Error("INVALID_CODE"), SyncParse.connectEvent("""{"event":"error","code":"INVALID_CODE"}"""))
        assertNull(SyncParse.connectEvent("""{"event":"check-number","number":"12345"}"""))
        assertNull(SyncParse.connectEvent("""{"event":"check-number","number":123456}"""))
        assertNull(SyncParse.connectEvent("""{"event":"error","code":"bad code"}"""))
        assertNull(SyncParse.connectEvent("not json"))
        assertNull(SyncParse.connectEvent("""{"event":"unknown"}"""))
    }

    @Test
    fun cliErrorLinesBecomeCodesAndCheckNumberKeepsLeadingZeros() {
        assertEquals("APP_RUNNING", SyncParse.errorCode("Error (APP_RUNNING): CloudStream is already running. Close it and try again."))
        assertEquals("SERVER_MISMATCH", SyncParse.errorCode("\uFEFFError (SERVER_MISMATCH): different server"))
        assertNull(SyncParse.errorCode("Error: something else"))
        assertEquals("012 345", SyncFormat.checkNumber("012345"))
        assertEquals("123 456", SyncFormat.checkNumber("123456"))
        assertEquals("", SyncFormat.checkNumber(""))
    }

    @Test
    fun handoffEventsAreParsedStrictly() {
        assertEquals(SyncHandoffEvent.Ready, SyncParse.handoffEvent("""{"event":"ready"}"""))
        assertEquals(SyncHandoffEvent.Error("CALLER_NOT_RUNNING"), SyncParse.handoffEvent("""{"event":"error","code":"CALLER_NOT_RUNNING"}"""))
        assertNull(SyncParse.handoffEvent("""{"event":"error","code":"bad code"}"""))
        assertNull(SyncParse.handoffEvent("""{"event":"waiting"}"""))
        assertNull(SyncParse.handoffEvent("not json"))
    }

    @Test
    fun messagesMapCodesWithoutLeakingLauncherText() {
        val running = SyncMessages.launchError("APP_RUNNING", "Mom")
        assertTrue("already running" in running)
        assertTrue("stayed open" in running)
        assertTrue("Mom" in running)
        assertTrue("wrong, expired or already used" in SyncMessages.pairError("INVALID_CODE"))
        assertEquals(SyncMessages.pairError("INVALID_CODE"), SyncMessages.pairError("BAD_CODE"))
        assertTrue("different server" in SyncMessages.pairError("SERVER_MISMATCH"))
        assertEquals("Pairing failed (WEIRD_CODE).", SyncMessages.pairError("weird_code"))
        assertTrue("ERROR" in SyncMessages.pairError("<>"))
        assertTrue("bundled runtime" in SyncMessages.pairError("START_FAILED"))
        assertTrue("not bundled" in SyncMessages.pairError("LAUNCHER_MISSING"))
        assertEquals(SyncMessages.CANCELLED, SyncMessages.pairError("CANCELLED"))
        assertTrue("selection does not include every synced profile" in SyncMessages.pairError("PROFILE_GRANT_MISSING"))
        assertTrue("select all profiles" in SyncMessages.pairError("PROFILE_GRANT_MISSING"))
        assertTrue("previous working setup was restored" in SyncMessages.pairError("RETIRE_REFUSED"))
        assertTrue("previous working setup was restored" in SyncMessages.pairError("DEVICE_REVOKED"))
        assertTrue("kept" in SyncMessages.pairError("CONFIRM_PENDING"))
        assertTrue("new setup" in SyncMessages.pairError("REVOKE_PENDING"))
        assertTrue("already running" in SyncMessages.pairError("ALREADY_CONNECTING"))
        val blocked = SyncMessages.launchError("EXIT_BLOCKED", "Mom")
        assertTrue("could not close cleanly" in blocked)
        assertTrue("left open" in blocked)
        assertTrue("stayed open" in SyncMessages.launchError("PROCEED_FAILED", "Mom"))
        assertTrue("not ready in time" in SyncMessages.launchError("TIMEOUT", "Mom"))
        assertTrue("stayed open" in SyncMessages.launchError("RETIRE_REFUSED", "Mom"))
        assertTrue("select all profiles" in SyncMessages.launchError("PROFILE_GRANT_MISSING", "Mom").lowercase())
        val appImage = SyncMessages.launchError("APPIMAGE_UNSUPPORTED", "Mom")
        assertTrue("AppImage" in appImage)
        assertTrue("temporary AppImage mount" in appImage)
        assertTrue("unchanged" in appImage)
        assertTrue("installed package" in appImage)
        val sourceInvalid = SyncMessages.launchError("SOURCE_SESSION_INVALID", "Mom")
        assertTrue("could not verify the previous session" in sourceInvalid)
        assertTrue("stayed open" in sourceInvalid)
        assertTrue("nothing was switched" in sourceInvalid)
        assertFalse("E_CLOUDSTREAM_SYNC_ACTIVE_PROFILE_ID" in sourceInvalid || "E_CLOUDSTREAM_SYNC_SUPERVISOR_PID" in sourceInvalid)
        assertTrue("could not verify the previous session" in SyncMessages.pairError("SOURCE_SESSION_INVALID"))

        val owner = SyncMessages.OWNER_PAGE_HINT.lowercase()
        assertTrue("one profile" in owner)
        assertTrue("all profiles" in owner)
        assertTrue("create a new one" in owner)
        assertEquals("Close and switch to Mom", SyncMessages.switchAction("Mom"))
        assertEquals("Close and switch to Mom?", SyncMessages.switchTitle("Mom"))
        assertTrue("after saving" in SyncMessages.SWITCH_WARNING)
        assertTrue("Nothing is switched" in SyncMessages.SWITCH_WARNING || "nothing is switched" in SyncMessages.SWITCH_WARNING)
    }

    // ---------------------------------------------------------------- launcher location and command lines

    @Test
    fun windowsLauncherIsNextToTheJpackageExecutable() {
        val root = tempRoot()
        val exe = File(root, "CloudStream.exe").also { write(it, "exe") }
        val node = File(root, "eimon-sync/node.exe").also { write(it, "node") }
        val script = File(root, "eimon-sync/src/launcher.mjs").also { write(it, "//") }
        val local = File(root, "Local").also { it.mkdirs() }
        val env = SyncEnvironment.resolve(
            appPath = exe.absolutePath, isWindows = true,
            env = mapOf("LOCALAPPDATA" to local.absolutePath), userHome = root.absolutePath,
        )
        assertTrue(env.available)
        assertEquals(SyncPlatform.Windows, env.platform)
        assertEquals(exe.absoluteFile, env.appExecutable)
        assertEquals(node.absolutePath, env.nodeExecutable)
        assertEquals(script.absoluteFile, env.scriptFile)
        assertEquals(File(local, "EimonSync/config.json").absoluteFile, env.configFile)
        assertFalse(env.setupPresent())
        write(env.configFile!!, "not even json: the app only checks that the file exists")
        assertTrue(env.setupPresent(), "only existence is checked; the config is never read")

        val commands = SyncCommands.launcherArgs(env, "profile", "list")
        assertEquals(listOf(node.absolutePath, script.absolutePath, "profile", "list"), commands)
    }

    @Test
    fun linuxLauncherIsUnderParentOfBinAndRequiresItsBundledNodeRuntime() {
        val root = tempRoot()
        write(File(root, "bin/CloudStream"), "exe")
        write(File(root, "eimon-sync/src/launcher.mjs"), "//")
        val bundled = File(root, "eimon-sync/node").also { write(it, "node") }
        val dataHome = File(root, "data").also { it.mkdirs() }
        val withBundled = SyncEnvironment.resolve(
            appPath = File(root, "bin/CloudStream").absolutePath, isWindows = false,
            env = mapOf("XDG_DATA_HOME" to dataHome.absolutePath), userHome = root.absolutePath,
        )
        assertTrue(withBundled.available)
        assertEquals(bundled.absolutePath, withBundled.nodeExecutable)
        assertEquals(File(root, "eimon-sync/src/launcher.mjs").absoluteFile, withBundled.scriptFile)
        assertEquals(File(dataHome, "eimon-sync/config.json").absoluteFile, withBundled.configFile)

        val envHome = File(root, "env-home").also { it.mkdirs() }
        val homeFastPath = SyncEnvironment.resolve(
            appPath = File(root, "bin/CloudStream").absolutePath, isWindows = false,
            env = mapOf("HOME" to envHome.absolutePath), userHome = File(root, "different-jvm-home").absolutePath,
        )
        assertEquals(File(envHome, ".local/share/eimon-sync/config.json").absoluteFile, homeFastPath.configFile,
            "Linux defaults must follow Node's HOME-based os.homedir(), not a conflicting JVM user.home")

        // No PATH fallback: without the packaged node next to the script the launcher is unavailable.
        bundled.delete()
        val withoutBundled = SyncEnvironment.resolve(
            appPath = File(root, "bin/CloudStream").absolutePath, isWindows = false,
            env = mapOf("E_CLOUDSTREAM_SYNC_HOME" to File(root, "explicit-home").absolutePath), userHome = root.absolutePath,
        )
        assertFalse(withoutBundled.available)
        assertNull(withoutBundled.nodeExecutable)
        assertEquals(File(root, "explicit-home/config.json").absoluteFile, withoutBundled.configFile)
    }

    @Test
    fun missingBundleNodeRuntimeOrExecutableMakesTheLauncherUnavailable() {
        val root = tempRoot()
        val exe = File(root, "CloudStream.exe").also { write(it, "exe") }
        val noBundle = SyncEnvironment.resolve(exe.absolutePath, isWindows = true, env = mapOf("LOCALAPPDATA" to root.absolutePath), userHome = root.absolutePath)
        assertFalse(noBundle.available)
        assertNull(noBundle.nodeExecutable)
        assertNull(noBundle.scriptFile)
        assertTrue(SyncCommands.listArgs(noBundle).isEmpty())

        // Script present but node.exe missing: still unavailable, no PATH lookup.
        write(File(root, "eimon-sync/src/launcher.mjs"), "//")
        val withoutNode = SyncEnvironment.resolve(exe.absolutePath, isWindows = true, env = mapOf("LOCALAPPDATA" to root.absolutePath), userHome = root.absolutePath)
        assertFalse(withoutNode.available)
        assertNull(withoutNode.nodeExecutable)
        assertEquals(File(root, "eimon-sync/src/launcher.mjs").absoluteFile, withoutNode.scriptFile)

        val noExe = SyncEnvironment.resolve(File(root, "missing.exe").absolutePath, isWindows = true, env = mapOf("LOCALAPPDATA" to root.absolutePath), userHome = root.absolutePath)
        assertFalse(noExe.available)
        assertNull(noExe.appExecutable)
        assertNull(noExe.nodeExecutable)
    }

    @Test
    fun commandLinesKeepValuesAsSingleArgumentsAndValidateTheHandoffPid() {
        val root = tempRoot()
        write(File(root, "bin/CloudStream"), "exe")
        write(File(root, "eimon-sync/src/launcher.mjs"), "//")
        val node = File(root, "eimon-sync/node").also { write(it, "node") }
        val env = SyncEnvironment.resolve(File(root, "bin/CloudStream").absolutePath, isWindows = false, env = mapOf("E_CLOUDSTREAM_SYNC_HOME" to root.absolutePath), userHome = root.absolutePath)
        val target = assertNotNull(SyncServerTarget.parse("192.168.50.10:8444"))

        assertEquals(
            listOf(node.absolutePath, env.scriptFile!!.absolutePath, "connect", "192.168.50.10:8444", "--json"),
            SyncCommands.connectArgs(env, target),
        )
        assertEquals(
            listOf(node.absolutePath, env.scriptFile!!.absolutePath, "open", "Living Room TV", "--after-exit", "4242", "--json"),
            SyncCommands.openHandoffArgs(env, "Living Room TV", tv = false, afterExitPid = 4242L),
        )
        assertEquals(
            listOf(node.absolutePath, env.scriptFile!!.absolutePath, "open", "Living Room TV", "--after-exit", "4242", "--json", "--tv"),
            SyncCommands.openHandoffArgs(env, "Living Room TV", tv = true, afterExitPid = 4242L),
        )
        // A name containing option-like words stays one argument; the pid is always a separate value.
        assertEquals(
            listOf(node.absolutePath, env.scriptFile!!.absolutePath, "open", "Mom --tv", "--after-exit", "77", "--json"),
            SyncCommands.openHandoffArgs(env, "Mom --tv", tv = false, afterExitPid = 77L),
        )
        assertTrue(SyncCommands.openHandoffArgs(env, "Mom", false, 0L).isEmpty())
        assertTrue(SyncCommands.openHandoffArgs(env, "Mom", false, -5L).isEmpty())
        assertEquals(
            listOf(node.absolutePath, env.scriptFile!!.absolutePath, "config", "--app", File(root, "bin/CloudStream").absolutePath),
            SyncCommands.configArgs(env),
        )
        // Launcher-injected profile/supervisor markers are inherited from the environment, never passed as arguments.
        assertTrue(SyncCommands.openHandoffArgs(env, "Mom", false, 42L).none { "EIMON_SYNC" in it || "E_CLOUDSTREAM_SYNC" in it || "ACTIVE_PROFILE" in it || "SUPERVISOR" in it })
    }

    private fun linuxInstallIn(root: File): File {
        val exe = File(root, "usr/opt/cloudstream/bin/CloudStream").also { write(it, "exe") }
        write(File(root, "usr/opt/cloudstream/eimon-sync/src/launcher.mjs"), "//")
        write(File(root, "usr/opt/cloudstream/eimon-sync/node"), "node")
        return exe
    }

    @Test
    fun appImageIsDetectedFromMarkerEnvAndExtractFallbackPaths() {
        val plainRoot = tempRoot()
        val plainExe = linuxInstallIn(plainRoot)
        val plainHome = mapOf("E_CLOUDSTREAM_SYNC_HOME" to File(plainRoot, "home").absolutePath)
        val plain = SyncEnvironment.resolve(plainExe.absolutePath, isWindows = false, env = plainHome, userHome = plainRoot.absolutePath)
        assertFalse(plain.appImage)
        assertTrue(plain.available)
        assertEquals(plainExe.absolutePath, SyncCommands.configArgs(plain).last())

        // Explicit AppRun marker (E_CLOUDSTREAM_SYNC_APPIMAGE=1), APPIMAGE/APPDIR, and extract-and-run fallback env.
        for ((key, value) in listOf(
            "E_CLOUDSTREAM_SYNC_APPIMAGE" to "1",
            "APPIMAGE" to "/home/someone/Apps/CloudStream.AppImage",
            "APPDIR" to "/tmp/.mount_CloudAb12",
            "APPIMAGE_EXTRACT_AND_RUN" to "1",
        )) {
            val env = SyncEnvironment.resolve(plainExe.absolutePath, isWindows = false, env = plainHome + (key to value), userHome = plainRoot.absolutePath)
            assertTrue(env.appImage, "$key must mark a Linux AppImage")
            assertTrue(env.available, "pairing and listing remain available in an AppImage")
            assertTrue(SyncCommands.configArgs(env).isEmpty(), "must never persist an AppImage path: $key")
            assertTrue(SyncCommands.openHandoffArgs(env, "Mom", false, 42L).isEmpty(), "handoff disabled: $key")
        }

        // Path fallbacks when no marker reached this process: FUSE mount, type2 extract folder, manual squashfs-root.
        for (dir in listOf(".mount_CloudAb123", "appimage_extracted_abc123", "squashfs-root")) {
            val root = File(tempRoot(), dir)
            val exe = linuxInstallIn(root)
            val env = SyncEnvironment.resolve(
                exe.absolutePath, isWindows = false,
                env = mapOf("E_CLOUDSTREAM_SYNC_HOME" to File(root, "home").absolutePath), userHome = root.absolutePath,
            )
            assertTrue(env.appImage, "temporary AppImage path must be recognised: $dir")
            assertTrue(SyncCommands.configArgs(env).isEmpty())
            assertTrue(SyncCommands.openHandoffArgs(env, "Mom", true, 42L).isEmpty())
        }

        // A normal installed Linux layout under /opt is not an AppImage, and Windows never gets the Linux rule.
        val normalRoot = tempRoot()
        write(File(normalRoot, "bin/CloudStream"), "exe")
        write(File(normalRoot, "eimon-sync/src/launcher.mjs"), "//")
        write(File(normalRoot, "eimon-sync/node"), "node")
        val normal = SyncEnvironment.resolve(File(normalRoot, "bin/CloudStream").absolutePath, isWindows = false, env = mapOf("E_CLOUDSTREAM_SYNC_HOME" to File(normalRoot, "home").absolutePath), userHome = normalRoot.absolutePath)
        assertFalse(normal.appImage)
        val winRoot = tempRoot()
        write(File(winRoot, "CloudStream.exe"), "exe")
        write(File(winRoot, "eimon-sync/src/launcher.mjs"), "//")
        write(File(winRoot, "eimon-sync/node.exe"), "node")
        val windowsEnv = SyncEnvironment.resolve(File(winRoot, "CloudStream.exe").absolutePath, isWindows = true, env = mapOf("LOCALAPPDATA" to winRoot.absolutePath, "APPIMAGE" to "not-applicable"), userHome = winRoot.absolutePath)
        assertFalse(windowsEnv.appImage)
        assertTrue(windowsEnv.available)
    }
}
