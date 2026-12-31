package com.lagradost.desktop.platform

import java.io.File

/**
 * The folders the app is started with (-Dcloudstream.data, -Dcloudstream.keep), made absolute and normalised once at the start: no `..`, no `.`,
 * one slash style. A folder given as `...\app\..\data` otherwise showed up in saved paths (cached subtitle files) in that spelling while the
 * player and the system report the cleaned one.
 */
object AppPaths {
    /** Absolute, normalised path (the path itself when it cannot be resolved) */
    fun normalise(path: String): String =
        runCatching { File(path).toPath().toAbsolutePath().normalize().toString() }.getOrDefault(path)

    /**
     * Normalises -Dcloudstream.data and -Dcloudstream.keep once, at the very start of main() before anything reads them. An empty
     * -Dcloudstream.data= is no data folder: File("") is the folder the app was started from, and the app then wrote its whole profile there
     * (and "Reset app" would delete in it), so it is cleared: every reader falls back to the normal folder once it is gone.
     */
    fun normaliseStartupProperties() {
        val data = System.getProperty("cloudstream.data")
        if (data != null) {
            if (data.isBlank()) System.clearProperty("cloudstream.data") else System.setProperty("cloudstream.data", normalise(data))
        }
        System.getProperty("cloudstream.keep")?.takeIf { it.isNotBlank() }?.let { System.setProperty("cloudstream.keep", normalise(it)) }
    }
}
