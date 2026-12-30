package com.lagradost.desktop.resume

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.resume.*
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.test.*

class NativeProgressReporterTest {
    private val api = object : MainAPI() {
        override var name = "Reporting"
        override var mainUrl = "https://example.invalid"
    }
    private val owner = ResumeSourceKey("plugin", "Reporting")
    private val sent = ArrayList<NativeProgressReporter.Report>()
    private var now = 1_000_000L
    private var target: ResumeSourceKey? = owner
    private val reporter = NativeProgressReporter({ target }, { "0" }, { now }, { sent += it })

    private fun response(url: String = "https://example.invalid/title"): LoadResponse =
        runBlocking { api.newMovieLoadResponse("Title", url, TvType.Anime, "data") }
    private val title = response()
    private fun episode(number: Int, data: String = "data-$number") = ResultEpisode(
        headerName = "Title", name = "Episode $number", poster = null, episode = number, seasonIndex = null, season = 1,
        data = data, apiName = "Reporting", id = number, index = number - 1, position = 0, duration = 0, score = null,
        description = null, isFiller = null, tvType = TvType.Anime, parentId = 1, videoWatchState = VideoWatchState.None)
    private val length = 1_400_000L

    /** Plays like the player does: a position every 250 ms */
    private fun play(episode: ResultEpisode, fromMs: Long, forMs: Long): Long {
        var position = fromMs
        while (position < fromMs + forMs) { position += 250; now += 250; reporter.note(title, episode, position, length) }
        return position
    }

    @Test fun reportsAboutEveryTwentySecondsNotOnEveryTick() {
        play(episode(1), 0, 65_000)
        assertEquals(3, sent.size)
        assertTrue(sent.all { it.reason == ResumePlaybackReason.PERIODIC })
        assertEquals(listOf(1L, 2L, 3L), sent.map { it.sequence })
        assertEquals(1, sent.map { it.sessionId }.distinct().size)
        assertTrue(sent.zipWithNext().all { (a, b) -> b.progress.positionMs - a.progress.positionMs == NativeProgressReporter.EVERY_MS })
    }

    @Test fun reportNamesTheTitleAndTheExtensionsOwnEpisodeData() {
        play(episode(3), 0, 5_000)
        reporter.flush(ResumePlaybackReason.PAUSE)
        val report = sent.single()
        assertEquals(owner, report.owner)
        assertEquals(title.url, report.itemId)
        assertEquals(ResumeEpisode(title.url, "data-3", "3", 1, title = "Episode 3"), report.episode)
        assertEquals(ResumeProgress(5_000, length), report.progress)
    }

    @Test fun pauseIsSentAtOnceAndOnlyOnce() {
        play(episode(1), 0, 5_000)
        reporter.flush(ResumePlaybackReason.PAUSE)
        reporter.flush(ResumePlaybackReason.PAUSE)
        assertEquals(listOf(ResumePlaybackReason.PAUSE), sent.map { it.reason })
    }

    @Test fun endAndExitAreSentEvenWhenThePositionIsKnownAlready() {
        play(episode(1), 0, 5_000)
        reporter.flush(ResumePlaybackReason.PAUSE)
        reporter.flush(ResumePlaybackReason.ENDED)
        reporter.flush(ResumePlaybackReason.EXIT)
        reporter.flush(ResumePlaybackReason.EXIT)
        assertEquals(listOf(ResumePlaybackReason.PAUSE, ResumePlaybackReason.ENDED, ResumePlaybackReason.EXIT), sent.map { it.reason })
        assertEquals(listOf(5_000L), sent.map { it.progress.positionMs }.distinct())
    }

    @Test fun nextEpisodeWithoutAFlushStillSendsWhereTheOneBeforeWasLeft() {
        play(episode(1), 0, 5_000)
        play(episode(2), 0, 1_000)
        val report = sent.single()
        assertEquals(ResumePlaybackReason.EPISODE_CHANGE, report.reason)
        assertEquals("data-1", report.episode.episodeId)
        assertEquals(5_000, report.progress.positionMs)
        // the twenty seconds of the next one start with it
        play(episode(2), 1_000, 18_000)
        assertEquals(1, sent.size)
        play(episode(2), 19_000, 2_000)
        assertEquals("data-2", sent.last().episode.episodeId)
        assertEquals(ResumePlaybackReason.PERIODIC, sent.last().reason)
    }

    @Test fun leavingWhileTheNextEpisodeLoadsBelongsToTheEpisodeThatPlayed() {
        play(episode(1), 0, 5_000)
        reporter.flush(ResumePlaybackReason.PAUSE) // the player is emptied for the next episode
        reporter.flush(ResumePlaybackReason.EXIT)
        assertEquals(listOf("data-1", "data-1"), sent.map { it.episode.episodeId })
    }

    @Test fun nothingIsSentForAnExtensionThatDoesNotAsk() {
        target = null
        play(episode(1), 0, 60_000)
        reporter.flush(ResumePlaybackReason.EXIT)
        assertTrue(sent.isEmpty())
        assertNull(NativeProgressReporter.reportingSource("no such extension"))
    }

    @Test fun placesThatCannotBeResumedAreIgnored() {
        val e = episode(1)
        reporter.note(null, e, 5_000, length)
        reporter.note(title, null, 5_000, length)
        reporter.note(title, e, 0, length)
        reporter.note(title, e, length + 1, length)
        reporter.note(title, e, 5_000, NativeProgressReporter.MIN_DURATION_MS - 1)
        reporter.note(title, episode(1, data = ""), 5_000, length)
        reporter.note(response(url = ""), e, 5_000, length)
        reporter.flush(ResumePlaybackReason.EXIT)
        assertTrue(sent.isEmpty())
    }

    // ---- delivery

    private inner class Source(val account: suspend () -> String?) : ContinueWatchingSource {
        val events = Channel<ResumePlaybackEvent>(Channel.UNLIMITED)
        override val capabilities = setOf(ResumeCapability.READ_LIST, ResumeCapability.REPORT_PROGRESS)
        override suspend fun getAccountId(profileId: String) = account()
        override suspend fun getContinueWatching(request: ResumeListRequest) = ResumeListPage(emptyList())
        override suspend fun reportProgress(event: ResumePlaybackEvent): ResumeProgressReceipt { events.send(event); return ResumeProgressReceipt.ACCEPTED }
    }

    private fun delivered(source: Source, waitMs: Long): ResumePlaybackEvent? {
        if (!AndroidRuntime.isInitialized) DesktopBootstrap.init(File.createTempFile("resume-delivery", "").also { it.delete(); it.mkdirs() })
        NativeResumeBridge.installHostUi(reportsProgress = true)
        val key = ResumeSourceKey("delivery-${System.nanoTime()}", "Reporting")
        val registration = NativeResumeBridge.register(key, source)
        val pauses = NativeProgressReporter.Delivery.pauses
        NativeProgressReporter.Delivery.pauses = listOf(0L, 50L, 50L)
        try {
            NativeProgressReporter.Delivery.submit(NativeProgressReporter.Report(key, DataStoreHelper.currentAccount, title.url,
                ResumeEpisode(title.url, "data-1", "1"), "session", 7, ResumeProgress(5_000, length), ResumePlaybackReason.PAUSE))
            return runBlocking { withTimeoutOrNull(waitMs) { source.events.receive() } }
        } finally {
            NativeProgressReporter.Delivery.pauses = pauses
            registration.close()
        }
    }

    @Test fun reportGoesToTheSignedInAccount() {
        val event = assertNotNull(delivered(Source { "account" }, 10_000))
        assertEquals(ResumeContext(DataStoreHelper.currentAccount, "account"), event.context)
        assertEquals(7, event.sequence)
        assertEquals(ResumePlaybackReason.PAUSE, event.reason)
    }

    @Test fun nothingIsReportedWhenNobodyIsSignedIn() = assertNull(delivered(Source { null }, 500))

    @Test fun reportSurvivesAnAccountLookupThatFailsOnce() {
        var asked = 0
        assertNotNull(delivered(Source { if (asked++ == 0) error("no connection") else "account" }, 10_000))
        assertEquals(2, asked)
    }
}
