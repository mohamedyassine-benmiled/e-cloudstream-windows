package com.lagradost.desktop.player

import java.io.File
import java.util.Locale

/**
 * Local file paths of the player, compared the way the player reports them: absolute, normalised (no `..`, `.` or mixed slashes), and
 * case-insensitively on Windows (whose paths are not case sensitive). URLs and other non-file strings are left exactly as they are.
 *
 * The app's data folder can be given as `...\app\..\data`; a cached subtitle is then saved under that spelling, while the player reports the
 * cleaned path of the file it opened. Comparing the plain strings never matched and the chosen subtitle was reported as not loadable.
 */
object MediaPath {
    private val windows: Boolean get() = com.lagradost.desktop.DesktopPlatform.isWindows

    fun isUrl(path: String): Boolean = path.contains("://") || path.startsWith("file:", ignoreCase = true) || path.startsWith("memory:", ignoreCase = true)

    /** A local path made absolute and normalised; a URL (http, https, memory, ...) is returned unchanged */
    fun normalise(path: String): String {
        val p = path.trim()
        if (p.isEmpty() || isUrl(p)) return path
        return runCatching { File(p).toPath().toAbsolutePath().normalize().toString() }.getOrDefault(path)
    }

    /** The key two spellings of the same local file share (normalised, lower case on Windows); a URL is its own key */
    fun key(path: String): String {
        val n = normalise(path)
        if (n.contains("://") || n.startsWith("memory:", ignoreCase = true)) return n
        return if (windows) n.lowercase(Locale.ROOT) else n
    }

    /** True for two spellings of the same local file (or the same URL) */
    fun same(a: String, b: String): Boolean = a == b || key(a) == key(b)
}
