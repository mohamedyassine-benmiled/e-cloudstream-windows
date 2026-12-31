package com.lagradost.desktop.player

import com.lagradost.desktop.DesktopPlatform
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Saved subtitle paths are compared the way the player reports them: absolute, normalised (no "..", "." or mixed slashes) and
 * case-insensitively on Windows; a URL is left as it is. A data folder given with ".." saved its subtitles under that spelling and the
 * chosen subtitle was reported as unloadable.
 */
class MediaPathTest {
    private fun props(reported: String): (String) -> String? = mapOf(
        "track-list/count" to "3",
        "track-list/0/type" to "sub", "track-list/0/id" to "1", "track-list/0/external-filename" to "embedded/path.vtt",
        "track-list/1/type" to "sub", "track-list/1/id" to "4", "track-list/1/external-filename" to reported,
        "track-list/2/type" to "audio", "track-list/2/id" to "2", "track-list/2/external-filename" to reported,
    )::get

    @Test
    fun localSubtitlePathsWithDotDotMixedSlashesSpacesAndCaseMatchWhatThePlayerReports() {
        val dir = Files.createTempDirectory("mpv sub path test").toFile()
        val cache = File(dir, "cache").path
        val cleaned = File(cache, "English 1.vtt").path
        val raw = cache + File.separator + "tmp" + File.separator + ".." + File.separator + "English 1.vtt"
        assertNotEquals(raw, cleaned, "the saved path has a '..' the player's report does not")
        val reported = cleaned.replace('\\', '/').replace(':', ':')

        // the raw spelling (data folder with "..") finds the track mpv reported cleaned (mixed slashes)
        assertEquals(4, MpvPlayer.Companion.findAddedSubtitleTrackId(raw, props(reported)), "the '..' path finds the clean track mpv reports")
        // mixed slashes on the saved side too
        assertEquals(4, MpvPlayer.Companion.findAddedSubtitleTrackId(raw.replace('\\', '/'), props(cleaned)))
        if (DesktopPlatform.isWindows) {
            // Windows paths are case-insensitive: another case is the same file
            assertEquals(4, MpvPlayer.Companion.findAddedSubtitleTrackId(raw, props(reported.uppercase())), "case must not hide a subtitle on Windows")
        }
        // another file is not found
        assertNull(MpvPlayer.Companion.findAddedSubtitleTrackId(File(cache, "French.vtt").path, props(reported)))

        // the set of files mpv has holds the normalised key: the same file is not added a second time
        val existing = MpvPlayer.Companion.existingSubtitleFiles(props(reported))
        assertEquals(setOf(MediaPath.key("embedded/path.vtt"), MediaPath.key(cleaned)), existing)
        var added = 0
        val ok = MpvPlayer.Companion.addStreamSubtitleIfAbsent(raw, existing, HashSet(), props(reported), { added++; 0 })
        assertFalse(ok, "the subtitle is already there under its cleaned spelling")
        assertEquals(0, added, "it is not added again")
        // and a new one is added and its track found through the cleaned report
        val ok2 = MpvPlayer.Companion.addStreamSubtitleIfAbsent(File(cache, "German 2.vtt").path, existing, HashSet(), props(reported), { added++; 0 })
        assertFalse(ok2, "the fake player only reports English 1, so the new one is not found (reported as a failure)")
        assertEquals(1, added)
    }

    @Test
    fun urlsAreLeftUnchanged() {
        val url = "https://cdn.example.test/subs/a/../English%201.vtt"
        val cleaned = "https://cdn.example.test/subs/English%201.vtt"
        assertTrue(MediaPath.same(url, url), "the same URL is the same")
        assertFalse(MediaPath.same(url, cleaned), "a URL is not path-normalised: it is compared as it was given")
        assertEquals(4, MpvPlayer.Companion.findAddedSubtitleTrackId(url, props(url)), "a track added by URL is found by the same URL")
        assertNull(MpvPlayer.Companion.findAddedSubtitleTrackId(url, props(cleaned)), "a different URL is not the same track")
        assertEquals(url, MediaPath.normalise(url))
        assertEquals(url, MediaPath.key(url))
    }
}
