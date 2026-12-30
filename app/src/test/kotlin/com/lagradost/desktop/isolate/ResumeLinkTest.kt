package com.lagradost.desktop.isolate

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.resume.*
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*

/** Account rows of an extension in the sandbox: the source there, its stand-in in the app and what goes between them */
class ResumeLinkTest {
    private val path = "/tmp/resume-link-${System.nanoTime()}.cs3"
    private val inSandbox = ResumeSourceKey(path, "Provider")
    private val context = ResumeContext("0", "account")
    private val entry = RemoteResumeEntry("item", "account", "Title \u00e9\u4e2d", "https://example.invalid/title",
        ResumeEpisode("series", "episode-sub", "12.5", 1, "sub", "Name"), ResumeProgress(59_123, 120_000), "token",
        posterUrl = "https://example.invalid/p.jpg", lastWatchedAtEpochMs = 1_700_000_000_000, completed = true, mediaType = "Anime")
    private val latest = entry.copy(itemId = "new", progress = ResumeProgress(0), resumeToken = "latest-v1:1")
    private val closing = ArrayList<() -> Unit>()

    private open inner class Source : ContinueWatchingExtras {
        val seen = CopyOnWriteArrayList<Any>()
        override val capabilities = ResumeCapability.entries.toSet()
        override suspend fun getAccountId(profileId: String): String? = "account".also { seen += profileId }
        override suspend fun getContinueWatching(request: ResumeListRequest) = ResumeListPage(listOf(entry), "next").also { seen += request }
        override suspend fun getNewEpisodes(request: ResumeListRequest) = ResumeListPage(listOf(latest)).also { seen += request }
        override suspend fun getTitleProgress(context: ResumeContext, detailUrl: String): RemoteResumeEntry? = entry.also { seen += context to detailUrl }
        override suspend fun resolveResume(request: ResumeResolveRequest): ResolvedResume? =
            ResolvedResume(request.item.episode.copy(episodeId = "episode-dub", audio = "dub"), request.item.detailUrl, request.item.progress!!, "data",
                request.item.episode.episodeId).also { seen += request }
        override suspend fun reportProgress(event: ResumePlaybackEvent) = ResumeProgressReceipt.RETRY_LATER.also { seen += event }
    }

    @BeforeTest fun setUp() {
        if (!AndroidRuntime.isInitialized || ContextImpl.appResourceTable == null) DesktopBootstrap.init(
            if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir else File.createTempFile("resume-link", "").also { it.delete(); it.mkdirs() })
        NativeResumeBridge.installHostUi(reportsProgress = true)
        IsolatedHost.resetIdleStateForTest()
    }

    @AfterTest fun tearDown() {
        closing.asReversed().forEach { it() }
        HostResume.remove(path)
        NativeResumeBridge.unregisterPlugin(path)
        IsolatedHost.resetIdleStateForTest()
    }

    private fun json(value: Any): JsonNode = mapper.readTree(mapper.writeValueAsBytes(value))

    /** The app's side: a registry of its own, since both sides are one program here. Everything crosses as bytes, as it does on the pipe. */
    private fun app(rpc: RemoteCall = { op, body, _, _ -> assertEquals("resume", op); json(WorkerResume.handle(json(body))) }): ResumeProviderRegistry {
        val all = ResumeCapability.entries.toSet()
        return ResumeProviderRegistry(ResumeHostCapabilities(1, all)).also {
            it.register(inSandbox, SandboxedResumeSource(SandboxedResumeInfo(path, "Provider", all), rpc))
        }
    }

    private fun <T> value(result: ResumeCallResult<T>): T = assertIs<ResumeCallResult.Success<T>>(result).value

    @Test fun everyCallAndAnswerSurvivesThePipe(): Unit = runBlocking {
        val source = Source()
        NativeResumeBridge.register(inSandbox, source)
        val app = app()
        assertEquals("account", value(app.getAccountId(inSandbox, "0")))
        val request = ResumeListRequest(context, "cursor", 7)
        assertEquals(ResumeListPage(listOf(entry), "next"), value(app.getContinueWatching(inSandbox, request)))
        assertEquals(ResumeListPage(listOf(latest)), value(app.getNewEpisodes(inSandbox, request)))
        assertEquals(entry, value(app.getTitleProgress(inSandbox, context, entry.detailUrl)))
        val resolve = ResumeResolveRequest(context, entry)
        val resolved = assertNotNull(value(app.resolveResume(inSandbox, resolve)))
        assertEquals("episode-dub", resolved.episode.episodeId)
        assertEquals("episode-sub", resolved.requestedEpisodeId)
        assertEquals(entry.progress, resolved.progress)
        val event = ResumePlaybackEvent(context, "item", entry.episode, "session", 3, ResumeProgress(60_000, 120_000), ResumePlaybackReason.EXIT)
        assertEquals(ResumeProgressReceipt.RETRY_LATER, value(app.reportProgress(inSandbox, event)))
        assertEquals(listOf("0", request, request, context to entry.detailUrl, resolve, event), source.seen.toList())
    }

    @Test fun signedOutAndNothingFoundAreAnswersNotFailures(): Unit = runBlocking {
        NativeResumeBridge.register(inSandbox, object : Source() {
            override suspend fun getAccountId(profileId: String): String? = null
            override suspend fun getContinueWatching(request: ResumeListRequest) = ResumeListPage(emptyList(), state = ResumeListState.SIGNED_OUT)
            override suspend fun getTitleProgress(context: ResumeContext, detailUrl: String): RemoteResumeEntry? = null
            override suspend fun resolveResume(request: ResumeResolveRequest): ResolvedResume? = null
        })
        val app = app()
        assertNull(value(app.getAccountId(inSandbox, "0")))
        assertEquals(ResumeListState.SIGNED_OUT, value(app.getContinueWatching(inSandbox, ResumeListRequest(context))).state)
        assertNull(value(app.getTitleProgress(inSandbox, context, entry.detailUrl)))
        assertNull(value(app.resolveResume(inSandbox, ResumeResolveRequest(context, entry))))
    }

    @Test fun failureCrossesAsAReasonWithoutTheExtensionsMessage(): Unit = runBlocking {
        NativeResumeBridge.register(inSandbox, object : Source() {
            override suspend fun getContinueWatching(request: ResumeListRequest): ResumeListPage = error("secret-cookie")
        })
        val replies = ArrayList<String>()
        val app = app { _, body, _, _ -> json(WorkerResume.handle(json(body))).also { replies += it.toString() } }
        assertEquals(ResumeCallResult.Failure(ResumeFailure.PROVIDER_ERROR), app.getContinueWatching(inSandbox, ResumeListRequest(context)))
        assertEquals(listOf("""{"failure":"PROVIDER_ERROR"}"""), replies)
        val dead = app { _, _, _, _ -> throw IllegalStateException("the sandbox is not running") }
        assertEquals(ResumeCallResult.Failure(ResumeFailure.PROVIDER_ERROR), dead.getAccountId(inSandbox, "0"))
    }

    @Test fun answersOfTheSandboxAreNotTrusted(): Unit = runBlocking {
        suspend fun list(answer: String) =
            app { _, _, _, _ -> mapper.readTree(answer) }.getContinueWatching(inSandbox, ResumeListRequest(context, limit = 2))
        val invalid = ResumeCallResult.Failure(ResumeFailure.INVALID_RESPONSE)
        fun page(vararg entries: RemoteResumeEntry, cursor: String? = null) = """{"value":${mapper.writeValueAsString(ResumeListPage(entries.toList(), cursor))}}"""
        assertIs<ResumeCallResult.Success<*>>(list(page(entry)))
        for (answer in listOf(
            "{}", """{"value":null}""", """{"value":"text"}""", """{"value":[1]}""", """{"value":{"entries":5}}""", """{"value":{"state":"NO_SUCH_STATE","entries":[]}}""",
            """{"value":{"entries":[{"itemId":"only"}]}}""",
            page(entry).replace("59123", "-5"), // a progress before the start
            page(entry.copy(accountId = "another-account")),
            page(entry, entry), // twice the same
            page(entry, entry.copy(itemId = "b"), entry.copy(itemId = "c")), // more than asked for
        )) assertEquals(invalid, list(answer), answer)
        assertIs<ResumeCallResult.Failure>(list("""{"value":{"entries":[null]}}"""))
        assertEquals(invalid, app { _, _, _, _ -> mapper.readTree("""{"value":{"id":1}}""") }.getAccountId(inSandbox, "0"))
        val anotherEpisode = ResolvedResume(entry.episode.copy(number = "13"), entry.detailUrl, entry.progress!!)
        assertEquals(invalid, app { _, _, _, _ -> json(mapOf("value" to anotherEpisode)) }.resolveResume(inSandbox, ResumeResolveRequest(context, entry)))
    }

    @Test fun onlyKnownAndCompleteDescriptionsAreRead() {
        assertTrue(SandboxedResumeInfo.read(null).isEmpty())
        assertTrue(SandboxedResumeInfo.read(mapper.readTree("""{"path":"a"}""")).isEmpty())
        val read = SandboxedResumeInfo.read(mapper.readTree("""[
            {"path":"a","provider":"P","caps":["READ_LIST","FORMAT_DISK",7]},
            {"path":"a","provider":"no list","caps":["RESOLVE_RESUME"]},
            {"path":"a","provider":"no caps"}, {"path":"","provider":"P","caps":["READ_LIST"]}, {"provider":"P","caps":["READ_LIST"]}, 5, null]"""))
        assertEquals(listOf(SandboxedResumeInfo("a", "P", setOf(ResumeCapability.READ_LIST))), read)
        val many = mapper.createArrayNode().also { a -> repeat(1_000) { a.add(mapper.readTree("""{"path":"a","provider":"P$it","caps":["READ_LIST"]}""")) } }
        assertEquals(256, SandboxedResumeInfo.read(many).size)
    }

    @Test fun sandboxTellsWhatItsExtensionsRegistered() {
        assertEquals(0, WorkerResume.sources(path).size())
        NativeResumeBridge.register(inSandbox, Source())
        val info = SandboxedResumeInfo.read(json(WorkerResume.sources(path))).single()
        assertEquals(path to "Provider", info.path to info.provider)
        // what this app cannot do is not offered
        assertEquals(ResumeCapability.entries.toSet() - ResumeCapability.REMOVE_REMOTE_ITEM, info.capabilities)
        assertEquals(0, WorkerResume.sources("/another.cs3").size())
    }

    private fun provider(name: String, plugin: String = path) = object : MainAPI() {
        override var name = name
        override var mainUrl = "https://example.invalid"
    }.also { api ->
        api.sourcePlugin = plugin
        APIHolder.allProviders.add(api)
        closing += { APIHolder.allProviders.withLock { APIHolder.allProviders.removeAll { it === api } } }
    }

    private fun info(name: String, file: String = path, caps: Set<ResumeCapability> = setOf(ResumeCapability.READ_LIST)) = SandboxedResumeInfo(file, name, caps)

    @Test fun standInExistsOnlyForAProviderOfThatExtension() {
        provider("Mine"); provider("Other", "/another.cs3")
        fun registered() = NativeResumeBridge.registeredSources().filter { it.pluginId == path || it.pluginId == "/another.cs3" }
        HostResume.update(path, emptyList())
        assertTrue(registered().isEmpty())
        HostResume.update(path, listOf(info("Mine"), info("Other"), info("Nobody"), info("Other", "/another.cs3")))
        assertEquals(listOf(ResumeSourceKey(path, "Mine")), registered())
        assertFalse(NativeResumeBridge.supports(ResumeSourceKey(path, "Mine"), ResumeCapability.REPORT_PROGRESS))
        // loaded again after an update that offers more, then one that offers nothing
        HostResume.update(path, listOf(info("Mine", caps = setOf(ResumeCapability.READ_LIST, ResumeCapability.REPORT_PROGRESS))))
        assertTrue(NativeResumeBridge.supports(ResumeSourceKey(path, "Mine"), ResumeCapability.REPORT_PROGRESS))
        HostResume.update(path, emptyList())
        assertTrue(registered().isEmpty())
        HostResume.update(path, listOf(info("Mine")))
        HostResume.remove(path)
        assertTrue(registered().isEmpty())
    }

    @Test fun accountChangesReloadTheRowsButNotWithoutEnd() {
        provider("Mine")
        val changes = NativeResumeBridge.changes
        val before = changes.value
        HostResume.settingsClosed()
        HostResume.accountChanged(listOf(info("Mine"))) { true }
        assertEquals(before, changes.value, "an extension without an account row changes nothing")

        HostResume.update(path, listOf(info("Mine")))
        val registered = changes.value
        HostResume.accountChanged(listOf(info("Mine"))) { false }
        assertEquals(registered, changes.value, "not an extension of the sandbox")
        Thread.sleep(HostResume.CHANGE_EVERY_MS) // whatever another test of this program announced is over
        val start = changes.value
        repeat(50) { HostResume.accountChanged(listOf(info("Mine"))) { true } }
        assertEquals(start + 1, changes.value)
        Thread.sleep(HostResume.CHANGE_EVERY_MS + 1_000)
        assertEquals(start + 2, changes.value, "the last change still counts")
        HostResume.settingsClosed()
        assertEquals(start + 3, changes.value)
    }

    @Test fun savingAPreferenceIsNotALogin() {
        provider("Mine")
        HostResume.update(path, listOf(info("Mine")))
        val before = NativeResumeBridge.changes.value
        // extensions save things while they answer (a new token): reloading for that would ask them again, for ever
        IsolatedHost.notifySettingsChanged()
        Thread.sleep(300)
        assertEquals(before, NativeResumeBridge.changes.value)
    }

    @Test fun unloadingAnOrdinaryExtensionChangesNothing() {
        val before = NativeResumeBridge.changes.value
        NativeResumeBridge.unregisterPlugin("/ordinary.cs3")
        assertEquals(before, NativeResumeBridge.changes.value)
    }

    @Test fun copyMadeForTheSettingsPageRegistersNothingAndStillReportsALogin() {
        val plugin = object : BasePlugin() {}
        plugin.filename = path
        val api = object : MainAPI() { override var name = "Mine"; override var mainUrl = "https://example.invalid" }
        val previous = BasePlugin.registrationSuppressed
        BasePlugin.registrationSuppressed = true
        val registration = try {
            plugin.registerMainAPI(api)
            plugin.registerContinueWatchingSource(api, Source())
        } finally { BasePlugin.registrationSuppressed = previous }
        assertTrue(NativeResumeBridge.registeredSources().none { it.pluginId == path })
        val before = NativeResumeBridge.changes.value
        registration.invalidate()
        assertEquals(before + 1, NativeResumeBridge.changes.value)
        registration.close()
    }

    @Test fun workerFollowsTheAppsSwitch() {
        fun options() = File("x").let { IsolatedHost.buildWorkerJvmOptions(it, it, it, it, listOf("app.jar")) }
        val flag = "cloudstream.nativeResume.experimental"
        val previous = System.getProperty(flag)
        try {
            System.clearProperty(flag)
            assertTrue(options().none { flag in it })
            System.setProperty(flag, "false")
            assertTrue("-D$flag=false" in options())
        } finally { if (previous != null) System.setProperty(flag, previous) else System.clearProperty(flag) }
    }

    @Test fun restartedSandboxAnswersTheSameStandInAgain(): Unit = runBlocking {
        val now = AtomicLong(1_000_000)
        val loads = CopyOnWriteArrayList<String>()
        val peers = CopyOnWriteArrayList<RpcPeer>()
        IsolatedHost.clock = { now.get() }
        IsolatedHost.idleTimeoutMs = 300_000L
        IsolatedHost.idleCheckIntervalMs = 0L
        IsolatedHost.startWorkerOverride = {
            val toWorker = PipedInputStream(64 * 1024); val fromHost = PipedOutputStream(toWorker)
            val toHost = PipedInputStream(64 * 1024); val fromWorker = PipedOutputStream(toHost)
            // a program of its own: it knows a source only after the extension was loaded in it
            var registered = false
            peers += RpcPeer("worker", toWorker, fromWorker) { req ->
                when (req.op) {
                    "loadPlugin" -> {
                        loads += req.body.get("path").asText(); registered = true
                        mapper.readTree("""{"loaded":true,"providers":[],"extractors":[],"resume":[
                            {"path":"$path","provider":"Mine","caps":["READ_LIST"]},{"path":"/another.cs3","provider":"Mine","caps":["READ_LIST"]}]}""")
                    }
                    "resume" -> mapper.readTree(if (registered) """{"value":"account"}""" else """{"failure":"NOT_REGISTERED"}""")
                    else -> null
                }
            }.also { it.start() }
            RpcPeer("host", toHost, fromHost) { null }.also { it.start(); peers += it }
        }
        try {
            val loaded = assertIs<IsolatedHost.Loaded.Providers>(IsolatedHost.loadPlugin(IsolatedHost.Spec(path, "Test", null)))
            assertEquals(listOf(info("Mine")), loaded.resume, "an extension speaks for its own file only")
            provider("Mine")
            HostResume.update(path, loaded.resume)
            val key = ResumeSourceKey(path, "Mine")
            assertEquals("account", value(NativeResumeBridge.getAccountId(key, "0")))
            assertFalse(IsolatedHost.isAsleep(path))

            now.addAndGet(400_000L)
            assertTrue(IsolatedHost.maybeEvictIdle())
            assertTrue(IsolatedHost.isAsleep(path))
            assertFalse(IsolatedHost.isAsleep("/in-the-app.cs3"))
            assertEquals("account", value(NativeResumeBridge.getAccountId(key, "0")))
            assertEquals(listOf(path, path), loads.toList())
        } finally {
            IsolatedHost.unloadPlugin(path)
            peers.forEach { runCatching { it.close("test done") } }
        }
    }
}
