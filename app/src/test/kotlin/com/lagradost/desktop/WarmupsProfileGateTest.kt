package com.lagradost.desktop

import com.lagradost.desktop.platform.StartupPolicy
import com.lagradost.desktop.ui.fluent.Upscaler
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Startup warmups must not touch the local profile, data folder or engine activity while the normal-startup
 * Sync profile chooser is still open (the packaged 25 s adoptUnlistedPlugins reproduction), while the
 * no-chooser path keeps running every warmup once the engine is ready.
 */
class WarmupsProfileGateTest {
    private class FakeHost(
        override val policy: StartupPolicy,
        override val usesWebView2: Boolean = true,
        override val multiInstanceNumber: Int = 1,
        val engineReady: CompletableDeferred<Unit> = CompletableDeferred(),
    ) : WarmupHost {
        val events = mutableListOf<String>()
        val delays = mutableListOf<Long>()
        private val jobs = mutableListOf<Job>()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

        override fun schedule(block: suspend () -> Unit) {
            jobs += scope.launch { block() }
        }

        override suspend fun delay(ms: Long) {
            delays += ms
        }

        override suspend fun awaitEngineReady() {
            engineReady.await()
        }

        override suspend fun awaitRevealed() {
            events += "await_revealed"
        }

        override fun warmNativeVideo() {
            events += "native_video"
        }

        override fun prepareSubtitleFonts() {
            events += "subtitle_fonts"
        }

        override fun warmUpscalingShaders(mode: Upscaler) {
            events += "upscaling_shaders:${mode.name}"
        }

        override fun warmResources() {
            events += "resources"
        }

        override fun warmSavedData() {
            events += "saved_data"
        }

        override suspend fun removeLegacyBrowserFolders() {
            events += "legacy_cleanup"
        }

        override suspend fun adoptUnlistedPlugins(): Int {
            events += "adopt"
            return 2
        }

        override fun startUpdateNotices(aniListDelayMs: Long) {
            events += "notices:$aniListDelayMs"
        }

        suspend fun join() {
            jobs.toList().forEach { it.join() }
        }
    }

    private fun standardPolicy() = StartupPolicy.evaluate(
        lowEndDetected = false,
        light = false,
        gpuVideoAllowed = true,
        nativePlayer = true,
        upscaler = Upscaler.Fsr,
        appLockEnabled = false,
        isWindows = true,
        availableProcessors = 8,
    )

    private fun lightPolicy() = StartupPolicy.evaluate(
        lowEndDetected = true,
        light = true,
        gpuVideoAllowed = false,
        nativePlayer = true,
        upscaler = Upscaler.Anime4kAHq,
        appLockEnabled = false,
        isWindows = true,
        availableProcessors = 8,
    )

    @Test
    fun chooserLeftOpenDoesNotRunProfileDependentWarmupsUntilEngineReady() = runBlocking {
        val host = FakeHost(standardPolicy())
        runWarmupWork(host)

        // Profile-independent warmups still start after the frame, as before.
        assertTrue("native_video" in host.events, "events=${host.events}")
        assertTrue("resources" in host.events, "events=${host.events}")
        // The 20 s cleanup and 25 s adopt timers elapse, but both wait for the selected local engine.
        assertTrue(host.delays.containsAll(listOf(2_500L, 20_000L, 25_000L)), "delays=${host.delays}")
        listOf("subtitle_fonts", "upscaling_shaders:Fsr", "saved_data", "legacy_cleanup", "adopt").forEach {
            assertFalse(it in host.events, "$it must wait while the chooser is open; events=${host.events}")
        }
        assertFalse(host.events.any { it.startsWith("notices") }, "notices must wait; events=${host.events}")

        // Default chosen (or no chooser): the engine becomes ready, then deferred profile work runs once.
        host.engineReady.complete(Unit)
        host.join()
        listOf("saved_data", "legacy_cleanup", "adopt", "notices:0").forEach {
            assertEquals(1, host.events.count { event -> event == it }, "$it events=${host.events}")
        }
    }

    @Test
    fun noChooserPreservesEveryWarmupWhenEngineIsReady() = runBlocking {
        val host = FakeHost(standardPolicy(), engineReady = CompletableDeferred(Unit).apply { complete(Unit) })
        runWarmupWork(host)
        host.join()

        listOf(
            "native_video",
            "subtitle_fonts",
            "upscaling_shaders:Fsr",
            "resources",
            "saved_data",
            "legacy_cleanup",
            "adopt",
            "notices:0",
        ).forEach { expected ->
            assertEquals(1, host.events.count { it == expected }, "$expected events=${host.events}")
        }
        assertTrue(host.delays.containsAll(listOf(2_500L, 20_000L, 25_000L)), "delays=${host.delays}")
    }

    @Test
    fun lightPolicyDefersResourceAndDataWarmupUntilEngineReady() = runBlocking {
        val host = FakeHost(lightPolicy())
        runWarmupWork(host)

        assertFalse("resources" in host.events, "resources must wait; events=${host.events}")
        assertFalse("saved_data" in host.events, "saved data must wait; events=${host.events}")
        assertFalse(host.events.any { it.startsWith("notices") }, "notices must wait; events=${host.events}")
        assertFalse(4_000L in host.delays, "deferred timer must not run before the engine is selected; delays=${host.delays}")

        host.engineReady.complete(Unit)
        host.join()
        val resourcesAt = host.events.indexOf("resources")
        val savedAt = host.events.indexOf("saved_data")
        assertTrue(resourcesAt >= 0 && savedAt > resourcesAt, "events=${host.events}")
        assertTrue(host.delays.containsAll(listOf(4_000L, 1_500L)), "delays=${host.delays}")
        assertEquals(1, host.events.count { it == "adopt" }, "events=${host.events}")
        assertEquals(1, host.events.count { it == "notices:8000" }, "events=${host.events}")
    }
}
