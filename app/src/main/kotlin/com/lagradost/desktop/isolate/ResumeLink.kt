package com.lagradost.desktop.isolate

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.resume.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * Account rows of extensions that run in the sandbox. The extension registers its [ContinueWatchingSource] there, where the app cannot see it: the sandbox
 * tells the app which providers have one ([WorkerResume]) and the app registers a stand-in for each ([HostResume]) whose calls go over the pipe. An
 * extension that registers nothing sends nothing, and an older one is not affected.
 */
internal object WorkerResume {
    /** What the extensions here registered (all of them, or those of one file) */
    fun sources(path: String? = null): ArrayNode = mapper.createArrayNode().also { out ->
        for (owner in NativeResumeBridge.registeredSources()) {
            if (path != null && owner.pluginId != path) continue
            val entry = mapper.createObjectNode().put("path", owner.pluginId).put("provider", owner.providerId)
            val caps = entry.putArray("caps")
            ResumeCapability.entries.filter { NativeResumeBridge.supports(owner, it) }.forEach { caps.add(it.name) }
            out.add(entry)
        }
    }

    /** A login, logout or account setting of an extension: the app has to ask again. Loading an extension is not one. */
    suspend fun watch(tell: suspend (JsonNode) -> Unit) {
        NativeResumeBridge.accountChanges.drop(1).collect {
            runCatching { tell(mapper.createObjectNode().also { n -> n.set<JsonNode>("sources", sources()) }) }
        }
    }

    suspend fun handle(b: JsonNode): JsonNode {
        val owner = ResumeSourceKey(b.get("path").asText(), b.get("api").asText())
        fun <T> arg(name: String, type: Class<T>): T = mapper.treeToValue(b.get(name), type)
        return when (val fn = b.get("fn").asText()) {
            "account" -> reply(NativeResumeBridge.getAccountId(owner, b.get("profile").asText()))
            "list" -> reply(NativeResumeBridge.getContinueWatching(owner, arg("request", ResumeListRequest::class.java)))
            "new" -> reply(NativeResumeBridge.getNewEpisodes(owner, arg("request", ResumeListRequest::class.java)))
            "title" -> reply(NativeResumeBridge.getTitleProgress(owner, arg("context", ResumeContext::class.java), b.get("url").asText()))
            "resolve" -> reply(NativeResumeBridge.resolveResume(owner, arg("request", ResumeResolveRequest::class.java)))
            "progress" -> reply(NativeResumeBridge.reportProgress(owner, arg("event", ResumePlaybackEvent::class.java)))
            else -> error("unknown resume call $fn")
        }
    }

    private fun reply(result: ResumeCallResult<*>): JsonNode = mapper.createObjectNode().also { n ->
        when (result) {
            is ResumeCallResult.Success -> n.set<JsonNode>("value", mapper.valueToTree(result.value))
            is ResumeCallResult.Failure -> n.put("failure", result.reason.name)
        }
    }
}

data class SandboxedResumeInfo(val path: String, val provider: String, val capabilities: Set<ResumeCapability>) {
    companion object {
        /** The sandbox is untrusted: only known capabilities and a bounded number of entries are read. */
        fun read(node: JsonNode?): List<SandboxedResumeInfo> = node?.takeIf { it.isArray }?.take(256)?.mapNotNull { n ->
            val path = n.get("path")?.asText()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val provider = n.get("provider")?.asText()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val caps = n.get("caps")?.mapNotNull { c -> ResumeCapability.entries.firstOrNull { it.name == c.asText() } }.orEmpty().toSet()
            if (ResumeCapability.READ_LIST in caps) SandboxedResumeInfo(path, provider, caps) else null
        }.orEmpty()
    }
}

/** The stand-in for a source in the sandbox. The answers are checked by [ResumeProviderRegistry] exactly like those of an extension in the app. */
internal class SandboxedResumeSource(
    private val info: SandboxedResumeInfo,
    private val rpc: RemoteCall = IsolatedHost::call,
) : ContinueWatchingExtras {
    override val capabilities get() = info.capabilities

    private suspend fun call(fn: String, vararg args: Pair<String, Any>): JsonNode? {
        val body = mapper.createObjectNode().put("path", info.path).put("api", info.provider).put("fn", fn)
        for ((name, value) in args) body.set<JsonNode>(name, mapper.valueToTree(value))
        val reply = rpc("resume", body, TIMEOUT_MS, null)
        // a reason only, never the extension's own message: it can hold parts of an account page
        reply.get("failure")?.let { throw IllegalStateException("sandbox: ${it.asText().take(40)}") }
        return reply.get("value")?.takeIf { !it.isNull }
    }

    /** What does not fit the contract is an invalid answer; the parser's message quotes the data, so it goes no further */
    private fun <T> JsonNode?.to(type: Class<T>): T? = this?.let {
        try { mapper.treeToValue(it, type) } catch (_: JsonProcessingException) { throw IllegalArgumentException("sandbox: invalid answer") }
    }

    override suspend fun getAccountId(profileId: String): String? = call("account", "profile" to profileId)?.asText()
    override suspend fun getContinueWatching(request: ResumeListRequest): ResumeListPage =
        requireNotNull(call("list", "request" to request).to(ResumeListPage::class.java))
    override suspend fun getNewEpisodes(request: ResumeListRequest): ResumeListPage =
        requireNotNull(call("new", "request" to request).to(ResumeListPage::class.java))
    override suspend fun getTitleProgress(context: ResumeContext, detailUrl: String): RemoteResumeEntry? =
        call("title", "context" to context, "url" to detailUrl).to(RemoteResumeEntry::class.java)
    override suspend fun resolveResume(request: ResumeResolveRequest): ResolvedResume? =
        call("resolve", "request" to request).to(ResolvedResume::class.java)
    override suspend fun reportProgress(event: ResumePlaybackEvent): ResumeProgressReceipt =
        call("progress", "event" to event).to(ResumeProgressReceipt::class.java) ?: ResumeProgressReceipt.UNSUPPORTED

    /** The registry gives a call 20 s on both sides of the pipe and cancels it there; this only ends one that nobody is waiting for */
    private companion object { const val TIMEOUT_MS = 25_000L }
}

internal object HostResume {
    private val registered = HashMap<ResumeSourceKey, Pair<Set<ResumeCapability>, ResumeRegistration>>()

    /** The sandbox loaded (or loaded again) the extension of [path]: its sources take the place of the ones known for it. */
    @Synchronized
    fun update(path: String, sources: List<SandboxedResumeInfo>) {
        val wanted = sources.filter { info ->
            info.path == path && APIHolder.allProviders.toList().any { it.name == info.provider && it.sourcePlugin == path }
        }.associateBy { ResumeSourceKey(path, it.provider) }
        for (key in registered.keys.filter { it.pluginId == path && registered[it]?.first != wanted[it]?.capabilities }) registered.remove(key)?.second?.close()
        if (ResumeCapability.READ_LIST !in NativeResumeBridge.getCapabilities().capabilities) return
        for ((key, info) in wanted) if (key !in registered) {
            runCatching { NativeResumeBridge.register(key, SandboxedResumeSource(info)) }
                .onSuccess { registered[key] = info.capabilities to it }
                .onFailure { android.util.Log.w("HostResume", "${info.provider}: account row not registered: ${it.message}") }
        }
    }

    /** The extension left the app: registrations are gone from the bridge too. */
    @Synchronized
    fun remove(path: String) {
        for (key in registered.keys.filter { it.pluginId == path }) registered.remove(key)?.second?.close()
    }

    /** The settings page of an extension was closed: a login or a logout, perhaps. Nothing to do while no extension has an account row. */
    fun settingsClosed() {
        if (synchronized(this) { registered.isNotEmpty() }) NativeResumeBridge.invalidate()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var changedAt: Long? = null
    private var waiting = false

    /** An account changed in the sandbox. An extension that says so all the time does not keep the app loading: once in [CHANGE_EVERY_MS], the last one counts. */
    fun accountChanged(sources: List<SandboxedResumeInfo>, owns: (String) -> Boolean) {
        val wait = synchronized(this) {
            if (waiting || sources.none { ResumeSourceKey(it.path, it.provider) in registered && owns(it.path) }) return
            val left = changedAt?.let { CHANGE_EVERY_MS - (System.nanoTime() - it) / 1_000_000 } ?: 0L
            if (left > 0) waiting = true else changedAt = System.nanoTime()
            left
        }
        if (wait <= 0) return NativeResumeBridge.invalidate()
        scope.launch {
            delay(wait)
            synchronized(this@HostResume) { waiting = false; changedAt = System.nanoTime() }
            NativeResumeBridge.invalidate()
        }
    }

    internal const val CHANGE_EVERY_MS = 3_000L
}
