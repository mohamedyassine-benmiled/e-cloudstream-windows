package com.lagradost.desktop.platform

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Every way the Linux app starts carries --add-opens=java.desktop/java.awt.event=ALL-UNNAMED (the TV remote's raw X11 key codes are read from
 * java.awt.event.KeyEvent): the jvmArgs of the app image, the jpackage-style cfg and Compose's bin/CloudStream script patched by linuxImage,
 * the AppImage AppRun and the desktop entries written by install-desktop-entry.sh (deb/rpm/Arch entries use the patched /opt launcher).
 */
class LinuxLauncherOptionsTest {
    private val flag = "--add-opens=java.desktop/java.awt.event=ALL-UNNAMED"

    private fun projectFile(name: String): File =
        listOf(File(name), File("../$name"), File("app/$name")).firstOrNull { it.isFile } ?: error("cannot find $name from ${File(".").absolutePath}")

    @Test
    fun everyLinuxLauncherCarriesTheAwtEventOpen() {
        val build = projectFile("build.gradle.kts").readText()
        // the app image's own jvmArgs
        assertTrue(build.contains("\"--add-opens=java.desktop/java.awt.event=ALL-UNNAMED\""), "the app's jvmArgs carry the option")
        // the Linux image patcher: cfg line for jpackage-style images and JAVA_TOOL_OPTIONS for Compose's bin/CloudStream shell launcher
        assertTrue(build.contains("fun patchLinuxLauncherOptions(root: File)"), "linuxImage patches the launcher options")
        assertTrue(build.contains("java-options=\$option"), "a jpackage cfg gets the option as a java-options line")
        assertTrue(build.contains("JAVA_TOOL_OPTIONS="), "the Linux launcher script exports JAVA_TOOL_OPTIONS (read by every java launcher)")
        // the line written into bin/CloudStream must be real shell: the old form had a backslash before the dollar ("\${'$'}{JAVA_TOOL_OPTIONS..."),
        // which bash rejects (bad substitution) or which exports a literal backslash. It is built with a plain dollar variable now.
        assertTrue(build.contains("val dollar = \"${'$'}\""), "the launcher line is written with a plain dollar variable")
        assertFalse(build.contains("\\${'$'}{JAVA_TOOL_OPTIONS"), "no backslash before the dollar template: the generated line must be valid shell")
        assertTrue(
            build.contains("JAVA_TOOL_OPTIONS=\\\"${'$'}{dollar}{JAVA_TOOL_OPTIONS:+${'$'}{dollar}JAVA_TOOL_OPTIONS }${'$'}option\\\"; export JAVA_TOOL_OPTIONS"),
            "the generated line is JAVA_TOOL_OPTIONS=\"\${JAVA_TOOL_OPTIONS:+\$JAVA_TOOL_OPTIONS }<option>\"; export JAVA_TOOL_OPTIONS",
        )
        assertTrue(build.contains("patchLinuxLauncherOptions(root)"), "linuxImage calls the patcher on the staged app image")
        // the AppImage AppRun exports it too (covers AppImage even without the patched script)
        assertTrue(build.contains("export JAVA_TOOL_OPTIONS"), "AppRun exports JAVA_TOOL_OPTIONS")
        // the desktop entry installer: both entries (CloudStream and CloudStream TV) pass it through env
        val installer = projectFile("tools/linux/install-desktop-entry.sh").readText()
        val execs = installer.lines().filter { it.startsWith("Exec=") }
        assertTrue(execs.size == 2, "the installer writes the app entry and the TV entry: $execs")
        assertTrue(execs.all { it.contains("JAVA_TOOL_OPTIONS=$flag") }, "both desktop entries carry the option: $execs")
        assertTrue(execs.all { it.contains("bin/CloudStream") }, "both desktop entries start the app image's own (patched) launcher")
        // deb / rpm / Arch entries start /opt/cloudstream/bin/CloudStream, the launcher of the same patched Linux image
        assertTrue(build.contains("\"/opt/cloudstream/bin/CloudStream %u\"") && build.contains("linuxTvDesktopEntry(\"/opt/cloudstream/bin/CloudStream\""), "packages start the patched image launcher")
    }
}
