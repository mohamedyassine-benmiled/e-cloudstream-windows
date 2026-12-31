package com.lagradost.desktop.iptv

import androidx.compose.runtime.snapshots.Snapshot
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import com.lagradost.desktop.runtime.SharedPreferencesImpl
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.lagradost.desktop.tv.TvFakePanel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The global state of IPTV (the playlist list and the progress of the film/series reads) is touched by background threads (sign-in, list
 * reads) while Compose composes the TV pages: the states must exist before the first composition, background changes must be applied in a
 * snapshot of their own (or not be Compose snapshot state at all), and every change must reach the disk without the app being closed.
 */
class IptvStateTest {
    private lateinit var panel: TvFakePanel
    private var savedAllowed: Set<String> = emptySet()
    private var oldRoot: () -> File = { File(".") }
    private val added = ArrayList<String>()
    private lateinit var dir: File

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized || CloudStreamApp.context == null || ContextImpl.appResourceTable == null) {
            val fresh = File.createTempFile("iptv-state-test-data", "").also { it.delete(); it.mkdirs(); it.deleteOnExit() }
            DesktopBootstrap.init(fresh)
        }
        IptvPlaylists.load()
        savedAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = savedAllowed + "127.0.0.1"
        dir = Files.createTempDirectory("iptv-state-test").toFile().also { it.deleteOnExit() }
        oldRoot = XtreamLists.root
        XtreamLists.root = { File(dir, "iptv") }
        panel = TvFakePanel()
        panel.answer = { hit -> answer(hit) }
    }

    @After
    fun tearDown() {
        added.forEach { runCatching { IptvPlaylists.remove(it) } }
        added.clear()
        runCatching { panel.close() }
        XtreamLists.root = oldRoot
        PrivateNetworkGuard.testAllowedHosts = savedAllowed
    }

    private fun liveOnly(hit: TvFakePanel.Hit): Pair<Int, String> {
        if (hit.path == "/xmltv.php") return 404 to ""
        if (hit.path != "/player_api.php") return 404 to "not found"
        if (hit.query["username"] != panel.user || hit.query["password"] != panel.pass) return 200 to """{"user_info":{"auth":0}}"""
        val live = ((1..35).map { i -> """{"name":"News $i","stream_id":${100 + i},"stream_icon":"","category_id":"1","epg_channel_id":"n$i","tv_archive":0}""" } +
            (1..2).map { i -> """{"name":"Sports $i","stream_id":${200 + i},"stream_icon":"","category_id":"2","epg_channel_id":"s$i","tv_archive":0}""" })
            .joinToString(prefix = "[", postfix = "]")
        return when (hit.query["action"].orEmpty()) {
            "" -> 200 to """{"user_info":{"username":"${panel.user}","password":"${panel.pass}","auth":1,"status":"Active","exp_date":"1893456000","active_cons":"1","max_connections":"2","allowed_output_formats":["m3u8","ts"]}}"""
            "get_live_categories" -> 200 to """[{"category_id":"1","category_name":"News"},{"category_id":"2","category_name":"Sports"}]"""
            "get_live_streams" -> 200 to live
            "get_vod_categories" -> 200 to "[]"
            "get_series_categories" -> 200 to "[]"
            else -> 200 to "[]"
        }
    }

    private fun answer(hit: TvFakePanel.Hit): Pair<Int, String> = liveOnly(hit)

    private fun prefsFile(): File {
        val name = AndroidRuntime.context.packageName + "_preferences"
        return File(AndroidRuntime.dataDir, "${SharedPreferencesImpl.HOST_PREFS_DIR_NAME}/$name.xml")
    }

    @Test
    fun xtreamListsProgressTouchedOnAnotherThreadInsideAnOpenSnapshotIsSafe() {
        // A fresh copy of XtreamLists (as in a freshly started app): its state is created on another thread while a snapshot is open, then
        // read inside that snapshot, as the TV page did when the sign-in thread touched XtreamLists during the composition of the card.
        val location = XtreamLists::class.java.protectionDomain.codeSource.location
        val loader = object : URLClassLoader(arrayOf(location), XtreamLists::class.java.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name.startsWith("com.lagradost.desktop.iptv.XtreamLists")) {
                    synchronized(this) {
                        var c = findLoadedClass(name)
                        if (c == null) c = findClass(name)
                        if (resolve) resolveClass(c)
                        return c
                    }
                }
                return super.loadClass(name, resolve)
            }
        }
        val failure = AtomicReference<Throwable?>(null)
        val ready = CountDownLatch(1)
        val snapshot = Snapshot.takeMutableSnapshot()
        try {
            val other = Thread {
                try {
                    Class.forName("com.lagradost.desktop.iptv.XtreamLists", true, loader).getField("INSTANCE").get(null)
                } catch (t: Throwable) {
                    failure.set(t)
                }
                ready.countDown()
            }
            other.start()
            snapshot.enter {
                ready.await(5, TimeUnit.SECONDS)
                try {
                    val cls = Class.forName("com.lagradost.desktop.iptv.XtreamLists", false, loader)
                    val inst = cls.getField("INSTANCE").get(null)
                    @Suppress("UNCHECKED_CAST")
                    val progress = cls.getMethod("getProgress").invoke(inst) as Map<String, Int>
                    assertNull(progress["missing"], "a state made on another thread after the snapshot was taken must not break the reader")
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }
        } finally {
            snapshot.dispose()
        }
        assertNull(failure.get(), "reading XtreamLists.progress inside an open snapshot after another thread created it: ${failure.get()}")
    }

    @Test
    fun signInReachesTheDiskWithoutClosingTheApp() = runBlocking<Unit> {
        val before = SharedPreferencesImpl(prefsFile()).getString("desktop_iptv_playlists", null)
        val signed = IptvPlaylists.signIn(panel.base, panel.user, panel.pass, wantedName = "Disk Test", prefetch = true).getOrThrow()
        added += signed.playlist.id
        // do not close or flush anything: the change must be on disk within a few seconds on its own
        val until = System.currentTimeMillis() + 5_000L
        var onDisk: String? = null
        while (System.currentTimeMillis() < until) {
            // a new store, reading the files as another process (or the next start) would after a kill
            val text = runCatching { SharedPreferencesImpl(prefsFile()).getString("desktop_iptv_playlists", null) }.getOrNull()
            if (text != null && text.contains(signed.playlist.id) && text != before) { onDisk = text; break }
            delay(50)
        }
        assertNotNull(onDisk, "the new login must be on disk without a normal close (prefs file ${prefsFile().absolutePath})")
        val fresh = SharedPreferencesImpl(prefsFile()).getString("desktop_iptv_playlists", "[]")!!
        val read = IptvPlaylists.read(fresh)
        assertTrue(read.any { it.id == signed.playlist.id && it.user == panel.user }, "a new store reads the login back")
    }

    @Test
    fun aFailedReadLeavesTheStoreUnloadedAndNoSaveOverwritesTheUnreadLogins() = runBlocking<Unit> {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context)
        val key = "desktop_iptv_playlists"
        val before = prefs.getString(key, null)
        val corrupt = "[{\"id\":\"saved1\",\"name\":\"Saved Login\",\"url\":\"http://127.0.0.1:9\""
        try {
            prefs.edit().putString(key, corrupt).commit()
            // a freshly started app: an IptvPlaylists of its own (loaded apart, as at the next start) reads the stored logins; the probe is
            // loaded by the same loader so it calls that IptvPlaylists with plain Kotlin
            val mainRoot = IptvPlaylists::class.java.protectionDomain.codeSource.location
            val testRoot = IptvStateTest::class.java.protectionDomain.codeSource.location
            val loader = object : URLClassLoader(arrayOf(testRoot, mainRoot), IptvPlaylists::class.java.classLoader) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    if (name.startsWith("com.lagradost.desktop.iptv.IptvPlaylists") || name.startsWith("com.lagradost.desktop.iptv.FreshIptvProbe")) {
                        synchronized(this) {
                            var c = findLoadedClass(name)
                            if (c == null) c = findClass(name)
                            if (resolve) resolveClass(c)
                            return c
                        }
                    }
                    return super.loadClass(name, resolve)
                }
            }
            val cls = Class.forName("com.lagradost.desktop.iptv.IptvPlaylists", true, loader)
            val inst = cls.getField("INSTANCE").get(null)
            // the read fails (the text is not a list): the instance must not take itself for loaded
            cls.getMethod("load").invoke(inst)
            // signing in works in memory, and its save must leave the store it could not read alone instead of replacing it with the one new login
            val probeCls = Class.forName("com.lagradost.desktop.iptv.FreshIptvProbe", true, loader)
            val probe = probeCls.getField("INSTANCE").get(null)
            val probeMethod = probeCls.getMethod(
                "signInFresh", Any::class.java, String::class.java, String::class.java, String::class.java, String::class.java,
                kotlin.coroutines.Continuation::class.java,
            )
            val newId = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
                probeMethod.invoke(probe, inst, panel.base, panel.user, panel.pass, "New Login", cont)
            } as String
            assertTrue(newId.isNotBlank(), "the fresh instance signed in (in memory)")
            assertEquals(corrupt, prefs.getString(key, null), "a store whose saved logins could not be read must not be overwritten by a save")
            assertFalse(prefs.getString(key, null).orEmpty().contains(newId), "the new login was not written over the saved ones")
            // a save is written with apply(): give it time to reach the disk, then check what the next start would read
            Thread.sleep(800)
            assertEquals(corrupt, SharedPreferencesImpl(prefsFile()).getString(key, null), "the disk still holds the unread store, not a list with only the new login")
        } finally {
            prefs.edit().putString(key, before ?: "[]").commit()
            Thread.sleep(200)
        }
    }

    @Test
    fun aLoginWithOnlyLiveChannelsOffersNoFilmOrSeriesSources() = runBlocking<Unit> {
        val signed = IptvPlaylists.signIn(panel.base, panel.user, panel.pass, wantedName = "Live Only", prefetch = true).getOrThrow()
        added += signed.playlist.id
        withTimeout(20_000) {
            while (XtreamLists.progress.isNotEmpty() || IptvPlaylists.find(signed.playlist.id)?.let { it.movies == null || it.series == null } != false) delay(25)
        }
        val saved = IptvPlaylists.find(signed.playlist.id)!!
        assertEquals(true, saved.live, "the login has channels")
        assertEquals(false, saved.movies, "the server answered an empty film list: no film source")
        assertEquals(false, saved.series, "the server answered an empty series list: no series source")
        assertEquals("Active", saved.account?.status)
        val names = com.lagradost.cloudstream3.APIHolder.apis.map { it.name }
        assertTrue(names.any { it == saved.name }, "the live source is there")
        assertFalse(names.any { it == saved.name + " · Movies" }, "no Movies source for a live-only login: $names")
        assertFalse(names.any { it == saved.name + " · Series" }, "no Series source for a live-only login: $names")
    }
}
