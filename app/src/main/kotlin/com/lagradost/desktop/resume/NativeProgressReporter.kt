package com.lagradost.desktop.resume

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.resume.*
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.DataStoreHelper
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * Tells the extension of the playing title where playback is, when that extension asked for it (REPORT_PROGRESS). What it does with it, and whether the
 * user allowed uploads, is the extension's business; nothing happens for any other extension. The app's own history is written as always.
 *
 * One per player. [note] is called on every position tick and only remembers; a report goes out about every [EVERY_MS], and at once on [flush].
 */
internal class NativeProgressReporter(
    private val target: (String) -> ResumeSourceKey? = ::reportingSource,
    private val profile: () -> String = { DataStoreHelper.currentAccount },
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val send: (Report) -> Unit = Delivery::submit,
) {
    /** The account is looked up when the report is delivered. */
    internal data class Report(val owner: ResumeSourceKey, val profileId: String, val itemId: String, val episode: ResumeEpisode,
        val sessionId: String, val sequence: Long, val progress: ResumeProgress, val reason: ResumePlaybackReason)

    private data class Sample(val owner: ResumeSourceKey, val itemId: String, val episode: ResumeEpisode, val progress: ResumeProgress)

    private val session = UUID.randomUUID().toString()
    private var sequence = 0L
    private var latest: Sample? = null
    private var sent: Sample? = null
    private var sentAt = 0L

    @Synchronized
    fun note(response: LoadResponse?, episode: ResultEpisode?, positionMs: Long, durationMs: Long) {
        if (response == null || episode == null || durationMs < MIN_DURATION_MS || positionMs !in 1..durationMs) return
        if (episode.data.isBlank() || response.url.isBlank()) return
        val owner = target(response.apiName) ?: run { latest = null; return }
        val sample = Sample(owner, response.url, ResumeEpisode(response.url, episode.data, episode.episode.toString(), episode.season?.takeIf { it >= 0 },
            title = episode.name), ResumeProgress(positionMs, durationMs))
        // another episode began without a flush: the last place of the one before is not lost
        latest?.takeIf { it.episode.episodeId != sample.episode.episodeId }?.let { submit(it, ResumePlaybackReason.EPISODE_CHANGE) }
        if (latest?.episode?.episodeId != sample.episode.episodeId) sentAt = clock()
        latest = sample
        if (clock() - sentAt >= EVERY_MS) submit(sample, ResumePlaybackReason.PERIODIC)
    }

    @Synchronized
    fun flush(reason: ResumePlaybackReason) {
        latest?.let { submit(it, reason) }
        if (reason == ResumePlaybackReason.EXIT || reason == ResumePlaybackReason.EPISODE_CHANGE) latest = null
    }

    private fun submit(sample: Sample, reason: ResumePlaybackReason) {
        if (sample == sent && reason != ResumePlaybackReason.EXIT && reason != ResumePlaybackReason.ENDED) return
        sent = sample
        sentAt = clock()
        send(Report(sample.owner, profile(), sample.itemId, sample.episode, session, ++sequence, sample.progress, reason))
    }

    companion object {
        const val EVERY_MS = 20_000L
        const val MIN_DURATION_MS = 30_000L

        internal fun reportingSource(apiName: String): ResumeSourceKey? {
            if (ResumeCapability.REPORT_PROGRESS !in NativeResumeBridge.getCapabilities().capabilities) return null
            val plugin = APIHolder.getApiFromNameNull(apiName)?.sourcePlugin ?: return null
            return ResumeSourceKey(plugin, apiName).takeIf { NativeResumeBridge.supports(it, ResumeCapability.REPORT_PROGRESS) }
        }
    }

    /** Outlives the player: the report of a video that was just closed still has to arrive. Nothing is kept on disk. */
    internal object Delivery {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val lock = Mutex()
        internal var pauses = listOf(0L, 10_000L, 30_000L)
        private val newest = HashMap<String, Long>()
        private var account: Triple<ResumeSourceKey, Pair<Long, String>, ResumeCallResult.Success<String?>>? = null

        private fun key(r: Report) = r.sessionId + r.episode.episodeId

        fun submit(report: Report) {
            synchronized(newest) { newest[key(report)] = report.sequence }
            scope.launch {
                try { deliver(report) }
                finally { synchronized(newest) { if (newest[key(report)] == report.sequence) newest.remove(key(report)) } }
            }
        }

        private fun outdated(r: Report) = synchronized(newest) { (newest[key(r)] ?: r.sequence) > r.sequence }

        private suspend fun deliver(report: Report) {
            // during playback the sandbox is stopped to free its memory: only a pause, the end or leaving is worth starting it again
            if (report.reason == ResumePlaybackReason.PERIODIC && com.lagradost.desktop.isolate.IsolatedHost.isAsleep(report.owner.pluginId)) return
            for (pause in pauses) {
                delay(pause)
                val receipt = lock.withLock {
                    if (outdated(report) || report.profileId != DataStoreHelper.currentAccount) return
                    // not knowing who is signed in is a failure like any other (tried again); nobody signed in is not
                    accountOf(report)?.let { account ->
                        val id = account.value ?: return
                        val event = ResumePlaybackEvent(ResumeContext(report.profileId, id), report.itemId, report.episode, report.sessionId,
                            report.sequence, report.progress, report.reason)
                        (NativeResumeBridge.reportProgress(report.owner, event) as? ResumeCallResult.Success)?.value
                    }
                }
                when (receipt) {
                    ResumeProgressReceipt.ACCEPTED -> {
                        // the row and the title page read the account: they are asked again once it knows where the video was left
                        if (report.reason == ResumePlaybackReason.EXIT) {
                            NativeContinueWatching.refresh()
                            java.awt.EventQueue.invokeLater { runCatching { com.lagradost.cloudstream3.ui.result.ResultFragment.updateUI() } }
                        }
                        return
                    }
                    ResumeProgressReceipt.UNSUPPORTED, ResumeProgressReceipt.REAUTHENTICATION_REQUIRED -> return
                    ResumeProgressReceipt.RETRY_LATER, null -> Unit
                }
            }
            android.util.Log.w("NativeProgress", "${report.owner.providerId}: the position could not be reported")
        }

        /** Asking who is signed in is a request of its own: once per login is enough. Null when the extension could not say. */
        private suspend fun accountOf(report: Report): ResumeCallResult.Success<String?>? {
            val state = NativeResumeBridge.changes.value to report.profileId
            account?.takeIf { it.first == report.owner && it.second == state }?.let { return it.third }
            val result = NativeResumeBridge.getAccountId(report.owner, report.profileId) as? ResumeCallResult.Success ?: return null
            account = Triple(report.owner, state, result)
            return result
        }
    }
}
