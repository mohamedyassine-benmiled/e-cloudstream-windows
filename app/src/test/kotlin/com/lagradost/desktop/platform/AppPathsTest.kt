package com.lagradost.desktop.platform

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * -Dcloudstream.data and -Dcloudstream.keep are made absolute and normalised once at the start (no "..", no mixed slashes); an empty data
 * folder is cleared. The player compares saved subtitle paths with the cleaned paths it reports, so the data folder must have one spelling.
 */
class AppPathsTest {
    @Test
    fun startupPropertiesAreMadeAbsoluteAndNormalisedAndAnEmptyDataFolderIsCleared() {
        val dir = Files.createTempDirectory("ecs app paths").toFile()
        val mixed = dir.path + "/app/../data"
        val keepRaw = dir.path + File.separator + "keep" + File.separator + ".." + File.separator + "keep2"
        val oldData = System.getProperty("cloudstream.data")
        val oldKeep = System.getProperty("cloudstream.keep")
        try {
            System.setProperty("cloudstream.data", mixed)
            System.setProperty("cloudstream.keep", keepRaw)
            AppPaths.normaliseStartupProperties()
            assertEquals(File(dir, "data").path, System.getProperty("cloudstream.data"), "data folder without '..' and with one slash style")
            assertEquals(File(dir, "keep2").path, System.getProperty("cloudstream.keep"))
            assertEquals(File(dir, "keep2").path, DataKeep.folder?.path, "the keep folder of DataKeep is normalised too")
            assertEquals(File(dir, "data").path, AppPaths.normalise(mixed))

            System.setProperty("cloudstream.data", "   ")
            AppPaths.normaliseStartupProperties()
            assertNull(System.getProperty("cloudstream.data"), "an empty data folder is no folder: the property is cleared")
        } finally {
            if (oldData == null) System.clearProperty("cloudstream.data") else System.setProperty("cloudstream.data", oldData)
            if (oldKeep == null) System.clearProperty("cloudstream.keep") else System.setProperty("cloudstream.keep", oldKeep)
        }
    }
}
