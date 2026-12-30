package com.lagradost.cloudstream3.resume

import kotlin.jvm.JvmStatic
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Additive, optional API. Stock hosts need not contain any classes from this package. */
const val NATIVE_RESUME_API_VERSION = 1

enum class ResumeCapability { READ_LIST, RESOLVE_RESUME, REPORT_PROGRESS, REMOVE_REMOTE_ITEM, TITLE_PROGRESS, NEW_EPISODES }

data class ResumeHostCapabilities(
    val apiVersion: Int,
    val capabilities: Set<ResumeCapability>,
) {
    fun supports(version: Int, required: Set<ResumeCapability>): Boolean =
        version == apiVersion && required.isNotEmpty() && capabilities.containsAll(required)
}

/** Host-derived ownership, never a website credential or a provider-chosen global namespace. */
data class ResumeSourceKey(val pluginId: String, val providerId: String) {
    init { require(pluginId.isNotBlank() && providerId.isNotBlank()) }
}

data class ResumeContext(val profileId: String, val accountId: String) {
    init { require(profileId.isNotBlank() && accountId.isNotBlank()) }
}

data class ResumeEpisode(
    val seriesId: String,
    val episodeId: String,
    val number: String? = null,
    val season: Int? = null,
    val audio: String? = null,
    val title: String? = null,
) {
    init {
        require(seriesId.isNotBlank() && episodeId.isNotBlank())
        require(season == null || season >= 0)
    }
}

/** Shared calculation for local/remote cards. Keep raw timestamps separate from visual rounding. */
data class ResumeProgress(val positionMs: Long, val durationMs: Long? = null) {
    init { require(positionMs >= 0 && (durationMs == null || durationMs > 0)) }
    val seekPositionMs: Long get() = durationMs?.let { positionMs.coerceAtMost(it) } ?: positionMs
    val fraction: Double? get() = durationMs?.let { seekPositionMs.toDouble() / it }
    val remainingMs: Long? get() = durationMs?.let { (it - seekPositionMs).coerceAtLeast(0) }
}

data class RemoteResumeEntry(
    val itemId: String,
    val accountId: String,
    val title: String,
    val detailUrl: String,
    val episode: ResumeEpisode,
    val progress: ResumeProgress?,
    val resumeToken: String,
    val posterUrl: String? = null,
    val backgroundUrl: String? = null,
    val episodePosterUrl: String? = null,
    val lastWatchedAtEpochMs: Long? = null,
    val completed: Boolean = false,
    /** Optional existing TvType enum name; unknown names are displayed as Others by the host. */
    val mediaType: String? = null,
) {
    init {
        require(itemId.isNotBlank() && accountId.isNotBlank() && title.isNotBlank() && detailUrl.isNotBlank())
        require(resumeToken.length <= 16_384)
        require(lastWatchedAtEpochMs == null || lastWatchedAtEpochMs >= 0)
    }
}

data class ResumeListRequest(val context: ResumeContext, val cursor: String? = null, val limit: Int = 30) {
    init { require(limit in 1..100) }
}

enum class ResumeListState { READY, SIGNED_OUT, REAUTHENTICATION_REQUIRED }

data class ResumeListPage(
    val entries: List<RemoteResumeEntry>,
    val nextCursor: String? = null,
    val state: ResumeListState = ResumeListState.READY,
) {
    init { require(state == ResumeListState.READY || (entries.isEmpty() && nextCursor == null)) }
}

data class ResumeResolveRequest(val context: ResumeContext, val item: RemoteResumeEntry) {
    init { require(context.accountId == item.accountId) }
}

/** Resolve fresh episode data through the registered provider, never cache an expiring stream URL. */
data class ResolvedResume(
    val episode: ResumeEpisode,
    val detailUrl: String,
    val progress: ResumeProgress,
    val episodeData: String? = null,
    /** Identifies the requested saved episode when the provider chooses another audio edition. */
    val requestedEpisodeId: String = episode.episodeId,
) {
    init { require(detailUrl.isNotBlank() && requestedEpisodeId.isNotBlank()) }
}

enum class ResumePlaybackReason { PERIODIC, PAUSE, EXIT, ENDED, EPISODE_CHANGE, SEEK }

data class ResumePlaybackEvent(
    val context: ResumeContext,
    val itemId: String,
    val episode: ResumeEpisode,
    val sessionId: String,
    val sequence: Long,
    val progress: ResumeProgress,
    val reason: ResumePlaybackReason,
) {
    init { require(itemId.isNotBlank() && sessionId.isNotBlank() && sequence >= 0) }
}

enum class ResumeProgressReceipt { ACCEPTED, RETRY_LATER, REAUTHENTICATION_REQUIRED, UNSUPPORTED }

/** Implement only in an isolated extension adapter after host capability detection succeeds. */
interface ContinueWatchingSource {
    val apiVersion: Int get() = NATIVE_RESUME_API_VERSION
    val capabilities: Set<ResumeCapability>
    /** Null means signed out. Authentication and account preferences remain extension-owned. */
    suspend fun getAccountId(profileId: String): String? = null
    suspend fun getContinueWatching(request: ResumeListRequest): ResumeListPage
    suspend fun resolveResume(request: ResumeResolveRequest): ResolvedResume? = null
    suspend fun reportProgress(event: ResumePlaybackEvent): ResumeProgressReceipt = ResumeProgressReceipt.UNSUPPORTED
}

/** Optional extension of v1: old adapters and all v1 data-class constructors remain binary compatible. */
interface ContinueWatchingExtras : ContinueWatchingSource {
    suspend fun getTitleProgress(context: ResumeContext, detailUrl: String): RemoteResumeEntry?
    suspend fun getNewEpisodes(request: ResumeListRequest): ResumeListPage
}

/**
 * The contract is present, but the host must not promise native UI/player support until wired in.
 * Extensions must check supports(), not merely Class.forName(), before disabling their fallback.
 */
object NativeResumeBridge {
    private val enabled = MutableStateFlow(emptySet<ResumeCapability>())
    private val revision = MutableStateFlow(0L)
    val changes = revision.asStateFlow()
    private val accounts = MutableStateFlow(0L)
    /** Only logins, logouts and account settings reported by extensions, not registrations. */
    val accountChanges = accounts.asStateFlow()
    private val registry = ResumeProviderRegistry(ResumeHostCapabilities(NATIVE_RESUME_API_VERSION,
        setOf(ResumeCapability.READ_LIST, ResumeCapability.RESOLVE_RESUME, ResumeCapability.TITLE_PROGRESS, ResumeCapability.NEW_EPISODES,
            ResumeCapability.REPORT_PROGRESS)))

    /**
     * Host startup only. Call only where native cards and typed resume navigation are installed.
     * [reportsProgress]: the host's player also reports positions; [ResumePlaybackEvent.episode] then carries the extension's own
     * episode data as its episodeId, and the title's URL as itemId and seriesId.
     */
    fun installHostUi(reportsProgress: Boolean = false) {
        enabled.value = setOf(ResumeCapability.READ_LIST, ResumeCapability.RESOLVE_RESUME, ResumeCapability.TITLE_PROGRESS, ResumeCapability.NEW_EPISODES) +
            (if (reportsProgress) setOf(ResumeCapability.REPORT_PROGRESS) else emptySet())
    }

    @JvmStatic
    fun getCapabilities(): ResumeHostCapabilities = ResumeHostCapabilities(NATIVE_RESUME_API_VERSION, enabled.value)

    fun register(owner: ResumeSourceKey, source: ContinueWatchingSource): ResumeRegistration {
        require(ResumeCapability.READ_LIST in enabled.value) { "Native resume UI is not installed" }
        val registration = registry.register(owner, source)
        invalidate()
        return object : ResumeRegistration {
            override fun close() { registration.close(); invalidate() }
            override fun invalidate() { NativeResumeBridge.invalidate(); accounts.update { it + 1 } }
        }
    }

    /** Unloading an extension that registered nothing changes nothing. */
    fun unregisterPlugin(pluginId: String) {
        if (registeredSources().none { it.pluginId == pluginId }) return
        registry.unregisterPlugin(pluginId)
        invalidate()
    }
    fun invalidate() { revision.update { it + 1 } }
    fun registeredSources(): Set<ResumeSourceKey> = registry.registeredSources()
    fun supports(owner: ResumeSourceKey, capability: ResumeCapability): Boolean =
        capability in enabled.value && registry.supports(owner, capability)
    suspend fun getAccountId(owner: ResumeSourceKey, profileId: String) = registry.getAccountId(owner, profileId)
    suspend fun getContinueWatching(owner: ResumeSourceKey, request: ResumeListRequest) = registry.getContinueWatching(owner, request)
    suspend fun resolveResume(owner: ResumeSourceKey, request: ResumeResolveRequest) = registry.resolveResume(owner, request)
    suspend fun getTitleProgress(owner: ResumeSourceKey, context: ResumeContext, detailUrl: String) = registry.getTitleProgress(owner, context, detailUrl)
    suspend fun getNewEpisodes(owner: ResumeSourceKey, request: ResumeListRequest) = registry.getNewEpisodes(owner, request)
    suspend fun reportProgress(owner: ResumeSourceKey, event: ResumePlaybackEvent) = registry.reportProgress(owner, event)
}
