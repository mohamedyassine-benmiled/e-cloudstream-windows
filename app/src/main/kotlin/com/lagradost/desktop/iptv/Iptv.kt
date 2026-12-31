package com.lagradost.desktop.iptv

import android.util.Log
import androidx.compose.runtime.mutableStateListOf
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.APIHolder.allProviders
import com.lagradost.cloudstream3.APIHolder.apis
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTMDbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addDate
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream3.newLiveStreamLoadResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.utils.CLEARKEY_UUID
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newDrmExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.desktop.net.PrivateNetworkBlockedException
import com.lagradost.desktop.net.PrivateNetworkHttp
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.LogMask
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * TV playlists (IPTV) without an extension: an M3U playlist (an address or a file) or an Xtream Codes login becomes a source of its own. Its
 * channel groups are rows on Home, search finds channels by name, a channel's page says what is on now and next (from the playlist's XMLTV guide)
 * and Play opens it in the app's player with the headers and ClearKey keys the playlist gives. The films and series of an Xtream login are two
 * more sources ("Name · Movies", "Name · Series"), so that a list of 100,000 films is read only by who opens it. Kept in the app preferences;
 * added and removed in Settings > Extensions and sources > Stremio add-ons, TV playlists and torrents.
 */
/**
 * One old password of an Xtream login, as much as is needed to work out the number an earlier version saved a live channel under: that version
 * put the login of the time into the channel's address (`<server>/live/<user>/<old pass>/<id>.m3u8`) and the app numbers a title by the Java
 * hash of the address with its slashes removed. [prefixHash] is the hash of everything before the channel id (slashes removed); folding
 * `"<id>.<ext>"` into it gives the old number of any channel, for any profile and without the channel list. Nothing of the old password or
 * address is kept.
 */
data class LegacyLive(val prefixHash: Int, val extensions: List<String> = DEFAULT_EXTENSIONS) {
    override fun toString() = "LegacyLive($prefixHash)"

    /** The numbers an earlier version may have saved channel [id] under with this old password */
    fun numbers(id: String): List<Int> = extensions.map { ext ->
        var h = prefixHash
        for (c in "$id.$ext") h = 31 * h + c.code
        h
    }

    companion object {
        val DEFAULT_EXTENSIONS = listOf("m3u8", "ts")

        /** The entry for the password [p] had before it was changed */
        fun of(p: IptvPlaylist): LegacyLive {
            val prefix = "${p.url.trimEnd('/')}/live/${Xtream.pathPart(p.user.orEmpty())}/${Xtream.pathPart(p.pass.orEmpty())}/"
            return LegacyLive(prefix.replace("/", "").hashCode())
        }
    }
}

data class IptvPlaylist(
    val id: String,
    val name: String,
    /** An M3U address or file path; for Xtream the server address */
    val url: String,
    val user: String? = null,
    val pass: String? = null,
    val enabled: Boolean = true,
    /** Xtream: what the server last said about the login */
    val account: XtreamAccount? = null,
    /** Xtream: whether the login has channels, films and series; null for a login saved before the app asked */
    val live: Boolean? = null,
    val movies: Boolean? = null,
    val series: Boolean? = null,
    /**
     * Xtream: one entry for each old password the login has had, so that live channels saved by an earlier version under the number of their
     * address with that password keep it. Holds only a hash prefix and the extensions, never a password or an address.
     */
    val legacyLive: List<LegacyLive> = emptyList(),
) {
    val xtream: Boolean get() = user != null && pass != null

    // a data class prints its values: the login must not end up in a log that way
    override fun toString() = "IptvPlaylist($id, $name)"

    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("url", url).put("enabled", enabled).also { o ->
        user?.let { o.put("user", it) }; pass?.let { o.put("pass", it) }
        account?.let { o.put("account", it.toJson()) }
        live?.let { o.put("live", it) }; movies?.let { o.put("movies", it) }; series?.let { o.put("series", it) }
        if (legacyLive.isNotEmpty()) o.put("legacyLive", JSONArray(legacyLive.map { e ->
            JSONObject().put("prefix", e.prefixHash).put("ext", JSONArray(e.extensions))
        }))
    }

    companion object {
        fun fromJson(o: JSONObject): IptvPlaylist {
            val legacy = ArrayList<LegacyLive>()
            o.optJSONArray("legacyLive")?.let { a ->
                for (i in 0 until a.length()) runCatching {
                    val e = a.getJSONObject(i)
                    val ext = e.optJSONArray("ext")?.let { x -> (0 until x.length()).map { x.getString(it) } }?.filter { it.isNotBlank() }
                    legacy += LegacyLive(e.getInt("prefix"), ext?.takeIf { it.isNotEmpty() } ?: LegacyLive.DEFAULT_EXTENSIONS)
                }
            }
            return IptvPlaylist(
                o.getString("id"), o.optString("name"), o.getString("url"),
                o.optString("user").takeIf { o.has("user") }, o.optString("pass").takeIf { o.has("pass") }, o.optBoolean("enabled", true),
                o.optJSONObject("account")?.let { XtreamAccount.fromJson(it) },
                if (o.has("live")) o.optBoolean("live") else null,
                if (o.has("movies")) o.optBoolean("movies") else null, if (o.has("series")) o.optBoolean("series") else null,
                legacy,
            )
        }
    }
}

/** What a source of a playlist offers. The channels keep the plain name of the playlist, as before there were films. */
enum class IptvSection(internal val suffix: String, internal val kind: XtreamKind?) {
    Live("", null),
    Movies(" · Movies", XtreamKind.Movies),
    Series(" · Series", XtreamKind.Series),
}

/**
 * The address of something of an Xtream login inside the app: `iptv://<playlist>/movie/<id>`. This is what history, bookmarks and share links
 * hold: the real address has the user name and password in it, and would stop working when the password changes.
 */
internal data class IptvAddress(val playlist: String, val kind: String, val id: String, val extension: String? = null) {
    override fun toString() = "iptv://$playlist/$kind/$id" + (extension?.let { ".$it" } ?: "")

    companion object {
        const val LIVE = "live"
        const val MOVIE = "movie"
        const val SERIES = "series"
        const val EPISODE = "episode"
        private val form = Regex("""^([^/]+)/(live|movie|series|episode)/([^/?#]+?)(?:\.([a-z0-9]{2,5}))?$""")

        /** (the engine puts the source's own address in front of one that is not http: the last "iptv://" counts) */
        fun parse(text: String): IptvAddress? {
            if ("iptv://" !in text) return null
            return form.find(text.substringAfterLast("iptv://"))?.destructured?.let { (p, kind, id, ext) -> IptvAddress(p, kind, id, ext.ifEmpty { null }) }
        }

        private val oldLive = Regex("""^https?://.+/live/[^/]+/[^/]+/([^/?#.]+)(?:\.\w+)?(?:[?#].*)?$""", RegexOption.IGNORE_CASE)

        /** The channel of an address saved by an earlier version, which had the login in it */
        fun oldChannel(url: String): String? = oldLive.find(url)?.groupValues?.get(1)
    }
}

/**
 * What an IPTV title or episode is saved under (progress, Continue Watching, downloads). The engine's own episode number is made of the season
 * and the episode's displayed number; for IPTV that would move a saved position to another episode when the provider adds or reorders episodes.
 * An episode of an Xtream login is therefore identified by its playlist and stream id, which the provider never changes.
 */
internal object IptvIds {
    /**
     * The stable saved id of an IPTV episode, or null when [data] is not one (every other provider keeps the engine's own id). It is the first
     * four bytes of the SHA-256 of `playlist|episode|streamId`: adding the title's own number to a stream id let neighbouring title numbers
     * collide (the same saved place, watched mark and download for an episode of one series and an episode of the next).
     */
    fun episodeId(data: String): Int? {
        val a = IptvAddress.parse(data) ?: return null
        if (a.kind != IptvAddress.EPISODE) return null
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest("${a.playlist}|${IptvAddress.EPISODE}|${a.id}".toByteArray(Charsets.UTF_8))
        return ((digest[0].toInt() and 0xFF) shl 24) or ((digest[1].toInt() and 0xFF) shl 16) or
            ((digest[2].toInt() and 0xFF) shl 8) or (digest[3].toInt() and 0xFF)
    }
}

/**
 * Recognises addresses of an Xtream service that have the login written into them. Those are played, never put on the clipboard or shared;
 * ordinary links are still copied as before.
 */
internal object XtreamUrls {
    /** The tooltip of a copy button that is off because the link has the login of an IPTV source in it */
    const val COPY_OFF_TOOLTIP = "Copy is off: an IPTV link contains your user name and password"

    // http://host/live/USER/PASSWORD/123.m3u8, also /movie/ and /series/, with an optional path before the folder
    private val folder = Regex("""(?i)^https?://[^/\s?#]+/(?:[^/\s?#]+/)*(?:live|movie|series)/[^/\s?#]+/[^/\s?#]+/\d+(?:\.\w{2,5})?(?:[?#]\S*)?$""")

    // /timeshift/USER/PASSWORD/123.m3u8 or /timeshift/USER/PASSWORD/123/2026-12-30:20-00.m3u8
    private val timeshift = Regex("""(?i)^https?://[^/\s?#]+/(?:[^/\s?#]+/)*timeshift/[^/\s?#]+/[^/\s?#]+/\d+(?:/\d[\dT:\-]*(?:\.\w{2,5})?|(?:\.\w{2,5})?)(?:[?#]\S*)?$""")

    // the short form panels put in M3U lists: http://host:8080/USER/PASSWORD/123 (the port tells it from ordinary site pages)
    private val short = Regex("""(?i)^https?://[^/\s:?#]+:\d+/[^/\s?#]+/[^/\s?#]+/\d+(?:\.\w{2,5})?(?:[?#]\S*)?$""")
    private val userParam = Regex("""[?&]username=""", RegexOption.IGNORE_CASE)
    private val passParam = Regex("""[?&]password=""", RegexOption.IGNORE_CASE)

    /**
     * The broad shape of a stream address of an Xtream panel or an API call (player_api.php, get.php, xmltv.php) that may carry a login. For
     * logs only: ordinary addresses such as https://example.com/series/breaking-bad/season-1/3 match it too. Copy, share and open decisions use
     * [hasLogin].
     */
    fun looksLikeLogin(url: String): Boolean {
        val u = url.trim()
        if (!u.startsWith("http://", true) && !u.startsWith("https://", true)) return false
        if (folder.matches(u) || timeshift.matches(u) || short.matches(u)) return true
        return userParam.containsMatchIn(u) && passParam.containsMatchIn(u)
    }

    /**
     * True when [url] carries the login of a saved Xtream source and must stay off the clipboard, share links and the browser. [source] is the
     * provider the link was played from, when known. The shape alone is not enough: the address must be on the host of a saved Xtream login, or
     * have a saved login's user name in its path (or its username query), or come from an Xtream source.
     */
    fun hasLogin(url: String, source: String? = null): Boolean {
        if (!source.isNullOrBlank()) {
            val api = runCatching { APIHolder.getApiFromNameNull(source) }.getOrNull() as? IptvApi
            if (api != null && IptvPlaylists.find(api.playlistId)?.xtream == true) return true
        }
        if (!looksLikeLogin(url)) return false
        val logins = savedLogins()
        if (logins.isEmpty()) return false
        val u = url.trim().toHttpUrlOrNull() ?: return false
        if (logins.any { it.url.trim().toHttpUrlOrNull()?.host.equals(u.host, ignoreCase = true) }) return true
        return logins.any { p ->
            val user = p.user?.takeIf { it.isNotEmpty() } ?: return@any false
            u.pathSegments.any { it == user } || u.queryParameter("username") == user
        }
    }

    /** The saved Xtream logins (none before the app runtime is up) */
    private fun savedLogins(): List<IptvPlaylist> {
        if (!AndroidRuntime.isInitialized) return emptyList()
        return runCatching {
            IptvPlaylists.load()
            IptvPlaylists.snapshot().filter { it.xtream }
        }.getOrDefault(emptyList())
    }

    /**
     * A stand-in key whose Java hashCode is [hash]: seven digits of the number in base 31. The app numbers a title by its key, so a channel whose
     * data was saved under the number of an old address (which cannot be written any more after a password change) keeps that number through this.
     * It holds no part of any address or password.
     */
    fun keyWithHash(hash: Int): String {
        var v = hash.toLong() and 0xFFFFFFFFL
        val digits = IntArray(7)
        for (i in 0 until 7) {
            digits[i] = (v % 31).toInt()
            v /= 31
        }
        // the hash of a string is sum(char(j) * 31^(6-j)): digit i belongs at position 6 - i
        return String(CharArray(7) { j -> digits[6 - j].toChar() })
    }
}

/** One channel of a playlist; [licenseKey]: ClearKey "kid:key" (hex or base64), [licenseUrl]: a ClearKey license server */
data class IptvChannel(
    val name: String,
    val url: String,
    val logo: String?,
    val group: String,
    val tvgId: String?,
    val headers: Map<String, String>,
    val licenseKey: String? = null,
    val licenseUrl: String? = null,
    /** Xtream: how many days back the provider keeps the programmes of this channel (0: not at all). For a guide screen; nothing plays them yet. */
    val archiveDays: Int = 0,
) {
    fun toJson(): String = JSONObject().put("name", name).put("url", url).put("logo", logo ?: "").put("group", group).put("tvg", tvgId ?: "")
        .put("headers", JSONObject(headers)).put("key", licenseKey ?: "").put("license", licenseUrl ?: "").toString()

    companion object {
        fun fromJson(s: String): IptvChannel = JSONObject(s).let { o ->
            val h = o.optJSONObject("headers")
            IptvChannel(
                o.getString("name"), o.getString("url"), o.optString("logo").ifBlank { null }, o.optString("group"), o.optString("tvg").ifBlank { null },
                h?.keys()?.asSequence()?.associateWith { h.getString(it) }.orEmpty(), o.optString("key").ifBlank { null }, o.optString("license").ifBlank { null },
            )
        }
    }
}

object IptvPlaylists {
    private const val TAG = "Iptv"
    private const val PREF = "desktop_iptv_playlists"
    /** Playlist servers often answer only IPTV players */
    const val USER_AGENT = "VLC/3.0.21 LibVLC/3.0.21"

    val playlists = mutableStateListOf<IptvPlaylist>()
    @Volatile private var loaded = false
    private val lock = Mutex()
    private val listLock = Any()

    private fun prefs() = androidx.preference.PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context)

    /**
     * Changes the list from any thread (sign-in, refreshes and account updates run on IO threads, while the pages compose): a mutable snapshot
     * of its own applies the change atomically and wakes the composition; touching snapshot state directly on another thread is not safe.
     */
    private inline fun <T> editPlaylists(block: () -> T): T = androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot(block)

    fun load() {
        if (loaded) return
        synchronized(listLock) {
            if (loaded) return
            // (the message of a JSON error quotes the text, which has the logins in it: only its kind is logged)
            runCatching {
                val saved = read(prefs().getString(PREF, "[]") ?: "[]")
                editPlaylists { playlists.addAll(saved) }
                // only a read that worked counts as loaded: a failed read is tried again, and save() never writes over the unread store
                loaded = true
            }.onFailure { Log.w(TAG, "playlists not read: ${it.javaClass.simpleName}") }
            hideLogins()
        }
    }

    /** The saved playlists; one that cannot be read does not take the others with it */
    internal fun read(text: String): List<IptvPlaylist> {
        val a = JSONArray(text)
        return (0 until a.length()).mapNotNull { i -> runCatching { IptvPlaylist.fromJson(a.getJSONObject(i)) }.getOrNull() }
    }

    private fun save() {
        // the saved logins are the base of every save: if they could not be read (loaded stays false) writing now would replace them with
        // only what this session has in memory, so nothing is written until the read works
        if (!loaded) load()
        if (!loaded) {
            Log.w(TAG, "playlists not saved: the saved ones could not be read")
            return
        }
        prefs().edit().putString(PREF, JSONArray(playlists.map { it.toJson() }).toString()).apply()
        hideLogins()
    }

    /** The log masks the user names and passwords wherever they appear: a cut-off address no longer looks like one with a login in it */
    private fun hideLogins() = LogMask.hide(playlists.filter { it.xtream }.flatMap { p -> listOf(p.user!!, p.pass!!) })

    fun find(id: String): IptvPlaylist? = synchronized(listLock) { playlists.firstOrNull { it.id == id } }

    /** A copy of the saved playlists, safe to read from any thread */
    internal fun snapshot(): List<IptvPlaylist> = synchronized(listLock) { playlists.toList() }

    /**
     * True for a source whose login allows only one or two streams at once (or does not say): a second player for the pictures of the seek bar
     * would take the place of the film, or have the server cut it off.
     */
    fun fewStreams(source: String?): Boolean {
        val api = source?.let { APIHolder.getApiFromNameNull(it) } as? IptvApi ?: return false
        val p = find(api.playlistId)?.takeIf { it.xtream } ?: return false
        return (p.account?.max ?: 1).let { it in 1..2 }
    }

    /**
     * True for a stream of an Xtream login: its address has the user name and password written into it, so copying or sharing it would hand
     * the login to whoever reads the clipboard (or the browser it was opened in). [source] is the provider the link was played from, when known.
     */
    fun isXtreamLink(source: String?, url: String): Boolean = XtreamUrls.hasLogin(url, source)

    // ------------------------------------------------------------------ Xtream logins

    /** What signing in found; [channels], [movies] and [series] count channels, film categories and series categories */
    class SignedIn(val playlist: IptvPlaylist, val channels: Int, val movies: Int, val series: Int) {
        val account: XtreamAccount get() = playlist.account!!
        fun found(): String = listOfNotNull(
            count(channels, "channel", "channels"), count(movies, "movie category", "movie categories"), count(series, "series category", "series categories"),
        ).joinToString(", ")

        private fun count(n: Int, one: String, many: String) = if (n <= 0) null else "$n ${if (n == 1) one else many}"
    }

    // ------------------------------------------------------------------ revisions

    /** Changes whenever a login is added, edited (password) or removed: work started for an older revision must not land after it */
    private val revisions = ConcurrentHashMap<String, Long>()
    private val revisionClock = java.util.concurrent.atomic.AtomicLong(0)

    internal fun revision(id: String): Long {
        revisions[id]?.let { return it }
        synchronized(listLock) {
            revisions[id]?.let { return it }
            // a playlist put in the list without going through add or sign-in (restored by hand) still needs a revision of its own
            if (playlists.none { it.id == id }) return 0L
            return bump(id)
        }
    }
    internal fun isCurrent(id: String, rev: Long): Boolean = rev != 0L && revision(id) == rev && find(id) != null

    /** Must be called while holding [listLock], right after the playlists list was changed */
    private fun bump(id: String): Long = revisionClock.incrementAndGet().also { revisions[id] = it }

    /**
     * Signs in to an Xtream server and keeps the login. [editing]: the playlist whose password this replaces. Only the password can change there:
     * its id, name, server and user name stay, and with them its place on Home, bookmarks, history and the lists already read. Another server
     * or user name is another login and is added as one. Nothing is shown or dropped until the whole sign-in has worked, so a failed attempt
     * leaves the working login as it was. [prefetch]: the films and series are read behind it; [forceLists] (the Refresh button): both lists are
     * read again even when they were read before.
     */
    suspend fun signIn(server: String, user: String, pass: String, wantedName: String? = null, editing: String? = null, prefetch: Boolean = true, forceLists: Boolean = false): Result<SignedIn> {
        load()
        val login = XtreamLogin.read(server, user, pass) ?: return Result.failure(XtreamException(XtreamProblem.BadAddress, "That is not a server address. It looks like https://example.com:8443"))
        if (login.user.isEmpty() || login.pass.isEmpty()) return Result.failure(XtreamException(XtreamProblem.WrongLogin, "Enter the user name and the password"))
        val before = editing?.let { find(it) }
        if (editing != null && before == null) return Result.failure(IllegalStateException("This playlist was removed"))
        // editing keeps the identity of a login (bookmarks, history, lists already read, open playback): it is password-only
        if (before != null && before.xtream && (!sameServer(before.url, login.server) || before.user != login.user)) {
            return Result.failure(IllegalStateException("Only the password can be changed here. To use another server or user name, add it as a new login; this one keeps its history and bookmarks."))
        }
        // the same provider, port and user name, whether it was saved as http:// before or is entered without a scheme (https://) now
        val taken = { url: String ->
            synchronized(listLock) { playlists.any { it.id != editing && it.user == login.user && (sameServer(it.url, url) || samePlace(it.url, url)) } }
        }
        val already = IllegalStateException("This login is already added. Use Edit to change its password.")
        if (login.servers().any(taken)) return Result.failure(already)

        val id = before?.id ?: java.util.UUID.randomUUID().toString().take(8)
        val oldRev = before?.let { revision(id) } ?: 0L
        return try {
            var probe = IptvPlaylist(id, before?.name ?: "", login.server, login.user, login.pass, before?.enabled ?: true)
            var account: XtreamAccount? = null
            var problem: XtreamException? = null
            for (address in login.servers()) try {
                probe = probe.copy(url = address)
                account = Xtream.account(probe)
                break
            } catch (e: XtreamException) {
                if (problem == null) problem = e
                // another address is tried only when nothing at this one said anything about the login; a timeout says nothing about it either
                // (and a bare address that timed out over https:// must still get the hint about typing http://)
                if (e.problem != XtreamProblem.Unreachable && e.problem != XtreamProblem.NotXtream &&
                    e.problem != XtreamProblem.ServerError && e.problem != XtreamProblem.Timeout
                ) throw e
            }
            // a bare address is only tried over https://: never quietly again over http:// with the login in plain text
            if (account == null) throw login.httpsOnly(problem!!)
            // one after the other: many logins allow one connection. A part the server does not answer is not known yet, not missing.
            suspend fun categories(kind: XtreamKind) = try { Xtream.categories(probe, kind.categories).size } catch (_: XtreamException) { null }
            val movieCategories = categories(XtreamKind.Movies)
            val seriesCategories = categories(XtreamKind.Series)
            // read on the side: the channels shown now stay until this sign-in has worked (null: could not be read, says nothing about whether there are any)
            val live: Channels.Reading? = try { Channels.probe(probe) } catch (e: XtreamException) {
                if ((movieCategories ?: 0) + (seriesCategories ?: 0) == 0) throw e
                null
            }
            val channels = live?.channels?.size ?: 0
            if (channels == 0 && (movieCategories ?: 0) == 0 && (seriesCategories ?: 0) == 0) {
                return Result.failure(IllegalStateException("The login works, but it has no channels, movies or series"))
            }
            // an empty (or failed) category answer is not proof that a section the login offered before is gone: only a list that was read and
            // came back empty turns films or series off (XtreamLists.offers). A new login keeps them offered until that read.
            val movies = if ((movieCategories ?: 0) > 0) true else before?.movies
            val series = if ((seriesCategories ?: 0) > 0) true else before?.series
            // after a password change the address an earlier version saved channels under cannot be made any more (it had the old password in it):
            // keep, for the old password only, the hash prefix and extensions that give any channel's old number. No password, address, profile or
            // channel list is needed for another channel, another profile or when the channel list could not be read.
            val legacy = if (before != null && before.xtream && before.pass != login.pass) listOf(LegacyLive.of(before)) else emptyList()
            var newRev = 0L
            val saved = synchronized(listLock) {
                // an older sign-in (started before a password edit or another Refresh) must not write its stale password back
                if (editing != null && revision(id) != oldRev) {
                    return Result.failure(IllegalStateException("This login was changed in the meantime. Try again."))
                }
                if (taken(probe.url)) return Result.failure(already)
                val filled = probe.copy(
                    account = account, movies = movies, series = series,
                    live = live?.let { it.channels.isNotEmpty() } ?: before?.live,
                    legacyLive = (before?.legacyLive.orEmpty() + legacy).distinctBy { it.prefixHash },
                )
                val at = playlists.indexOfFirst { it.id == id }
                val kept = if (editing != null) {
                    if (at < 0) return Result.failure(IllegalStateException("This playlist was removed"))
                    // (server, user name and name were checked above; the saved spelling of the address stays too)
                    filled.copy(enabled = playlists[at].enabled, name = playlists[at].name, url = playlists[at].url, user = playlists[at].user).also { filledNow -> editPlaylists { playlists[at] = filledNow } }
                } else filled.copy(name = freeName(wantedName?.trim()?.ifBlank { null } ?: defaultName(probe.url, true))).also { filledNow -> editPlaylists { playlists.add(filledNow) } }
                newRev = bump(id)
                save()
                kept
            }
            // from here on only the new revision counts: reads, guide lookups and updates started before it may not land any more
            if (before != null) {
                com.lagradost.cloudstream3.ui.player.RepoLinkGenerator.invalidateProviders(
                    IptvSection.entries.mapTo(HashSet()) { before.name + it.suffix }
                )
            }
            val cancelled = if (before != null) XtreamLists.onPlaylistEdited(id, oldRev, newRev) else emptySet()
            if (live != null && live.channels.isNotEmpty()) Channels.publish(id, newRev, live)
            syncProviders()
            // a film or series list read the edit stopped goes on with the revised login (it was already being read, so this is not a prefetch)
            for (kind in cancelled) XtreamLists.refresh(saved, kind)
            if (prefetch) {
                for ((kind, some) in listOf(XtreamKind.Movies to saved.movies, XtreamKind.Series to saved.series)) {
                    // Refresh reads both lists again, even when they are here or were found empty before (the server may have changed in between);
                    // a password edit keeps the lists already read for this login
                    if (some == false && !forceLists) continue
                    if (forceLists || XtreamLists.peek(id, kind) == null) XtreamLists.refresh(saved, kind)
                }
            }
            Result.success(SignedIn(saved, channels, movieCategories ?: 0, seriesCategories ?: 0))
        } catch (e: XtreamException) {
            Result.failure(e)
        }
    }

    /** Asks the server about the login again and reads both lists again, even when they were read before (the Refresh button) */
    suspend fun refresh(id: String): Result<SignedIn> {
        val p = find(id)?.takeIf { it.xtream } ?: return Result.failure(IllegalStateException("This playlist was removed"))
        return signIn(p.url, p.user!!, p.pass!!, editing = id, forceLists = true)
    }

    /** The server said something new about the login (its connection count, its expiry); nothing else of the playlist changes. A late answer for an older revision is dropped. */
    internal suspend fun updateAccount(id: String, account: XtreamAccount, rev: Long = revision(id)) {
        val changed = synchronized(listLock) {
            if (!isCurrent(id, rev)) return
            val i = playlists.indexOfFirst { it.id == id }
            if (i < 0) return
            val next = playlists[i].copy(account = account)
            (next != playlists[i]).also { if (it) { editPlaylists { playlists[i] = next }; save() } }
        }
        if (changed) syncProviders()
    }

    private fun sameServer(a: String, b: String): Boolean {
        fun norm(s: String) = s.trim().toHttpUrlOrNull()?.toString()?.trimEnd('/') ?: s.trimEnd('/')
        return norm(a) == norm(b)
    }

    /** The same host, port and path, whether saved as http:// or https:// */
    private fun samePlace(a: String, b: String): Boolean {
        val x = a.trim().toHttpUrlOrNull() ?: return false
        val y = b.trim().toHttpUrlOrNull() ?: return false
        return x.host.equals(y.host, true) && x.port == y.port && x.encodedPath.trimEnd('/') == y.encodedPath.trimEnd('/')
    }

    /** A login turned out to have films or series, or to have none: its sources follow. A late answer for an older revision is dropped. */
    internal suspend fun offers(id: String, kind: XtreamKind, some: Boolean, rev: Long = revision(id)) {
        val changed = synchronized(listLock) {
            if (!isCurrent(id, rev)) return
            val i = playlists.indexOfFirst { it.id == id }
            if (i < 0) return
            val p = playlists[i]
            val next = if (kind == XtreamKind.Movies) p.copy(movies = some) else p.copy(series = some)
            (next != p).also { if (it) { editPlaylists { playlists[i] = next }; save() } }
        }
        if (changed) syncProviders()
    }

    /** [base], or "base (2)" when a source has that name, or would have it for its films or series */
    private fun freeName(base: String): String {
        val used = playlists.mapTo(HashSet()) { it.name } + apis.map { it.name }
        var name = base
        var n = 2
        while (IptvSection.entries.any { name + it.suffix in used }) name = "$base (${n++})"
        return name
    }

    /**
     * Adds what was pasted: an M3U address or file, or an Xtream link (`http://host:port/get.php?username=..&password=..`, the form IPTV services
     * hand out). The channels are read once first, so a wrong address says so at once. Returns the playlist and its channel count.
     */
    suspend fun add(input: String, wantedName: String? = null): Result<Pair<IptvPlaylist, Int>> {
        load()
        val text = input.trim()
        if (text.isBlank()) return Result.failure(IllegalArgumentException("Paste a playlist address"))
        XtreamLogin.fromLink(text)?.let { return signIn(text, it.user, it.pass, wantedName).map { s -> s.playlist to s.channels } }
        val url = text
        synchronized(listLock) {
            if (playlists.any { it.url == url && !it.xtream }) return Result.failure(IllegalStateException("This playlist is already added"))
        }
        val base = wantedName?.trim()?.ifBlank { null } ?: defaultName(url, false)
        val probe = IptvPlaylist(java.util.UUID.randomUUID().toString().take(8), base, url)
        // read on the side; it is put in place only once the playlist is really added
        val reading = runCatching { Channels.probe(probe) }.getOrElse { return Result.failure(IllegalStateException("That address did not give a playlist: ${LogMask.mask(it.message ?: "no answer")}")) }
        val channels = reading.channels
        if (channels.isEmpty()) return Result.failure(IllegalStateException("That playlist has no channels"))
        var rev = 0L
        val p = synchronized(listLock) {
            // Check again after the fetch so a double click or concurrent add cannot append the same playlist twice
            if (playlists.any { it.url == url && !it.xtream }) return Result.failure(IllegalStateException("This playlist is already added"))
            val name = freeName(base)
            val added = if (name == probe.name) probe else probe.copy(name = name)
            editPlaylists { playlists.add(added) }
            rev = bump(added.id)
            save()
            added
        }
        Channels.publish(p.id, rev, reading)
        syncProviders()
        return Result.success(p to channels.size)
    }

    private val genericFiles = setOf("index", "playlist", "playlists", "get", "list", "tv", "iptv", "channels", "channel", "live", "m3u", "play", "stream", "streams")

    /**
     * A name for a pasted address: who publishes it and which list it is. Many lists live on one host (every iptv-org list on iptv-org.github.io,
     * every GitHub file on raw.githubusercontent.com), so the host alone named them all alike: "iptv-org · isl" instead of "iptv-org.github.io (2)".
     */
    internal fun defaultName(url: String, xtream: Boolean): String {
        val uri = runCatching { java.net.URI(url) }.getOrNull()
        val host = uri?.host?.removePrefix("www.") ?: return java.io.File(url).nameWithoutExtension.ifBlank { "TV playlist" }
        if (xtream) return host
        val parts = uri.path.orEmpty().split('/').filter { it.isNotBlank() }
        val owner = when {
            host.endsWith(".github.io") || host.endsWith(".gitlab.io") -> host.substringBefore('.')
            (host == "raw.githubusercontent.com" || host == "gist.githubusercontent.com") && parts.isNotEmpty() -> parts[0]
            else -> host
        }
        val file = parts.lastOrNull()?.substringBeforeLast('.')?.takeIf { it.length >= 2 && it.lowercase() !in genericFiles }
        return if (file != null) "$owner · $file" else owner
    }

    fun remove(id: String) {
        load()
        val changed = synchronized(listLock) {
            editPlaylists { playlists.removeAll { it.id == id } }.also {
                // the revision goes first: reads and guide lookups still on their way find it gone and land nowhere
                revisions.remove(id)
                if (it) save()
            }
        }
        Channels.forget(id)
        com.lagradost.desktop.player.RangeProxy.revokeInactiveIptv()
        ioSafe {
            XtreamLists.forget(id)
            if (changed) syncProviders()
        }
    }

    fun setEnabled(id: String, enabled: Boolean) {
        load()
        val changed = synchronized(listLock) {
            val i = playlists.indexOfFirst { it.id == id }
            if (i < 0) return@synchronized false
            val next = playlists[i].copy(enabled = enabled)
            editPlaylists { playlists[i] = next }
            save()
            true
        }
        if (changed) {
            if (!enabled) com.lagradost.desktop.player.RangeProxy.revokeInactiveIptv()
            ioSafe { syncProviders() }
        }
    }

    /** The playlists that are on, as providers in the engine (again after every change and every load of the extensions) */
    suspend fun syncProviders() {
        load()
        lock.withLock {
            val snapshot = synchronized(listLock) { playlists.toList() }
            allProviders.withLock {
                try {
                    val wanted = snapshot.filter { it.enabled }.flatMap { p -> sectionsOf(p).map { p to it } }
                    for ((p, section) in wanted) {
                        val existing = allProviders.firstOrNull { it is IptvApi && it.playlistId == p.id && it.section == section }
                        if (existing != null && existing.name == p.name + section.suffix) continue
                        if (existing != null) allProviders.remove(existing)
                        allProviders.add(IptvApi(p.id, p.name + section.suffix, section))
                    }
                    val keep = wanted.map { (p, section) -> p.id to section }.toSet()
                    allProviders.filter { it is IptvApi && (it.playlistId to it.section) !in keep }.forEach { allProviders.remove(it) }
                    apis = allProviders.distinctBy { it.lang + it.name + it.mainUrl + it::class.qualifiedName }
                    APIHolder.apiMap = null
                } catch (t: Throwable) {
                    Log.w(TAG, "providers not updated: ${LogMask.mask(t.message ?: t.javaClass.simpleName)}")
                }
            }
        }
    }

    /** The sources a playlist makes. Films and series are offered until the server says there are none (a login saved by an earlier version). */
    internal fun sectionsOf(p: IptvPlaylist): List<IptvSection> = IptvSection.entries.filter {
        when (it) {
            IptvSection.Live -> p.live != false
            IptvSection.Movies -> p.xtream && p.movies != false
            IptvSection.Series -> p.xtream && p.series != false
        }
    }

    fun start() = ioSafe {
        com.lagradost.cloudstream3.plugins.PluginLoadGate.awaitFirstFrame()
        syncProviders()
    }
}

/** The channels of each playlist (read once per run, again after 6 hours) and their guides */
internal object Channels {
    private const val TTL = 6 * 3_600_000L
    private const val MAX_PLAYLISTS = 8
    private val BARE_STREAM_URL = Regex("^(https?|rtmp|rtsp)://", RegexOption.IGNORE_CASE)
    private val HAS_SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")
    /** What reading a playlist gives: its channels and the guide addresses they point to */
    class Reading(channels: List<IptvChannel>, val guides: List<String>) {
        val channels: List<IptvChannel> = channels.toList()
        val byUrl: Map<String, IptvChannel> by lazy { this.channels.associateBy { it.url } }
        val byGroup: Map<String, List<IptvChannel>> by lazy { this.channels.groupBy { it.group } }
    }
    private class Cached(val at: Long, val rev: Long, val read: Reading)
    private val cache = ConcurrentHashMap<String, Cached>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    fun forget(id: String) {
        cache.remove(id)
        locks.remove(id)
        Guide.forget(id)
    }

    fun trimExpired(now: Long = System.currentTimeMillis()) {
        cache.entries.removeIf { now - it.value.at >= TTL || it.value.rev != IptvPlaylists.revision(it.key) }
        while (cache.size > MAX_PLAYLISTS) {
            val oldest = cache.entries.minByOrNull { it.value.at } ?: break
            cache.remove(oldest.key, oldest.value)
        }
    }

    suspend fun of(p: IptvPlaylist): List<IptvChannel> = cached(p).channels
    suspend fun refresh(p: IptvPlaylist): List<IptvChannel> = cached(p, refresh = true).channels
    suspend fun findByUrl(p: IptvPlaylist, url: String): IptvChannel? = cached(p).byUrl[url]
    suspend fun guides(p: IptvPlaylist): List<String> = cached(p).guides
    /** The groups in the playlist's order */
    suspend fun groups(p: IptvPlaylist): Map<String, List<IptvChannel>> = cached(p).byGroup
    /** The names of the groups when the channels are here, for the playlist as it is now and not too old: no network */
    fun peekGroups(id: String): Set<String>? =
        cache[id]?.takeIf { it.rev == IptvPlaylists.revision(id) && System.currentTimeMillis() - it.at < TTL }?.read?.byGroup?.keys

    private suspend fun cached(p: IptvPlaylist, refresh: Boolean = false): Reading = locks.getOrPut(p.id) { Mutex() }.withLock {
        val rev = IptvPlaylists.revision(p.id)
        if (!refresh) {
            cache[p.id]?.takeIf { it.rev == rev && System.currentTimeMillis() - it.at < TTL }?.let { return it.read }
        }
        val (channels, guides) = if (p.xtream) xtream(p) else m3u(p)
        val read = Reading(channels, guides)
        // an empty answer is not kept: the next Home load asks again instead of showing nothing for hours. The playlist changed while reading:
        // what was read with the old login is given to who asked, but not kept.
        if (IptvPlaylists.revision(p.id) == rev) {
            if (read.channels.isNotEmpty()) {
                cache[p.id] = Cached(System.currentTimeMillis(), rev, read)
                trimExpired()
            } else if (refresh) {
                cache.remove(p.id)
            }
        }
        read
    }

    /** Reads the channels on the side, touching nothing that is shown now: a sign-in or add only publishes once it has worked */
    suspend fun probe(p: IptvPlaylist): Reading {
        val (channels, guides) = if (p.xtream) xtream(p) else m3u(p)
        return Reading(channels, guides)
    }

    /** Puts a staged read in place, if the playlist is still the revision it was read for */
    internal fun publish(id: String, rev: Long, read: Reading) {
        if (IptvPlaylists.revision(id) != rev || read.channels.isEmpty()) return
        cache[id] = Cached(System.currentTimeMillis(), rev, read)
        trimExpired()
    }

    private fun openAutoGunzip(raw: InputStream): InputStream {
        val pb = java.io.PushbackInputStream(raw, 2)
        val b0 = pb.read()
        if (b0 < 0) return pb
        val b1 = pb.read()
        if (b1 < 0) {
            pb.unread(b0)
            return pb
        }
        pb.unread(b1)
        pb.unread(b0)
        return if (b0 == 0x1F && b1 == 0x8B) GZIPInputStream(pb) else pb
    }

    private suspend fun m3u(p: IptvPlaylist): Pair<List<IptvChannel>, List<String>> = withContext(Dispatchers.IO) {
        val address = p.url
        if (address.startsWith("http", true)) {
            // an error page (403, 503) read as a playlist gave "no channels", kept for hours
            app.get(address, headers = mapOf("User-Agent" to IptvPlaylists.USER_AGENT), timeout = 60).okhttpResponse.use { r ->
                if (!r.isSuccessful) throw java.io.IOException("The playlist server answered HTTP ${r.code}")
                openAutoGunzip(r.body.byteStream()).bufferedReader(Charsets.UTF_8).use { reader ->
                    parseM3u(reader.lineSequence(), address)
                }
            }
        } else {
            val file = java.io.File(if (address.startsWith("file:", true)) java.net.URI(address).path else address)
            openAutoGunzip(file.inputStream().buffered()).bufferedReader(Charsets.UTF_8).use { reader ->
                parseM3u(reader.lineSequence(), address)
            }
        }
    }

    private val attr = Regex("""([\w-]+)="([^"]*)"""")

    internal fun parseM3u(body: String, address: String? = null): Pair<List<IptvChannel>, List<String>> =
        parseM3u(body.lineSequence(), address)

    internal fun parseM3u(lines: Sequence<String>, address: String? = null): Pair<List<IptvChannel>, List<String>> {
        val base = address?.takeIf { it.startsWith("http", true) }?.let { runCatching { java.net.URI(it.replace(" ", "%20")) }.getOrNull() }
        val out = ArrayList<IptvChannel>()
        val guides = ArrayList<String>()
        val groupPool = HashMap<String, String>()
        var info: String? = null
        val headers = LinkedHashMap<String, String>()
        var key: String? = null
        var licenseUrl: String? = null
        var extGroup: String? = null
        var firstLine = true
        fun reset() { info = null; headers.clear(); key = null; licenseUrl = null; extGroup = null }
        // "User-Agent=..&Referer=.." (the form Kodi reads after "url|" and in inputstream.adaptive.stream_headers)
        fun addHeaders(spec: String) = spec.split('&').forEach { kv ->
            // a lone "%" (User-Agent=.. 100%) made the whole playlist fail to load
            val k = kv.substringBefore('=').trim(); val raw = kv.substringAfter('=', ""); val v = runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
            if (k.isNotBlank() && v.isNotBlank()) headers[if (k.equals("user-agent", true)) "User-Agent" else if (k.equals("referer", true) || k.equals("referrer", true)) "Referer" else k] = v
        }
        for (raw in lines) {
            val cleaned = if (firstLine) { firstLine = false; raw.removePrefix("\uFEFF") } else raw
            val line = cleaned.trim()
            when {
                line.isEmpty() -> {}
                line.startsWith("#EXTM3U", true) -> attr.findAll(line).filter { it.groupValues[1].lowercase() in setOf("url-tvg", "x-tvg-url", "tvg-url") }
                    .forEach { m -> guides += m.groupValues[2].split(',').map { it.trim() }.filter { PrivateNetworkHttp.isAllowedHttpUrl(it) } }
                // options may come before #EXTINF (the usual JioTV-style lists: #KODIPROP keys and #EXTVLCOPT agents first) or after it: both belong to
                // the next address, so they are cleared only once an address has used them
                line.startsWith("#EXTINF", true) -> info = line
                // the group of the next channel in lists that do not write group-title (they were all put under "Channels")
                line.startsWith("#EXTGRP", true) -> extGroup = line.substringAfter(':', "").trim().ifBlank { null }
                line.startsWith("#EXTVLCOPT", true) -> {
                    val (k, v) = line.substringAfter(':').let { it.substringBefore('=').lowercase() to it.substringAfter('=', "") }
                    when (k) {
                        "http-user-agent" -> headers["User-Agent"] = v
                        "http-referrer", "http-referer" -> headers["Referer"] = v
                        "http-origin" -> headers["Origin"] = v
                        "http-cookie" -> headers["Cookie"] = v
                    }
                }
                line.startsWith("#EXTHTTP", true) -> runCatching {
                    val o = JSONObject(line.substringAfter(':'))
                    // a value that is not text (a number) made the whole line fail, and every header of it was lost
                    for (k in o.keys()) o.opt(k)?.takeIf { it != JSONObject.NULL }?.toString()?.takeIf { it.isNotBlank() }
                        ?.let { headers[if (k.equals("cookie", true)) "Cookie" else if (k.equals("user-agent", true)) "User-Agent" else k] = it }
                }
                line.startsWith("#KODIPROP", true) -> {
                    val (k, v) = line.substringAfter(':').let { it.substringBefore('=').lowercase() to it.substringAfter('=', "") }
                    if (k == "inputstream.adaptive.license_key" && v.isNotBlank()) {
                        if (v.startsWith("http", true)) licenseUrl = v.substringBefore('|') else key = v
                    }
                    // the headers the stream needs, Kodi's way: they were dropped and such channels were refused (403)
                    if ((k == "inputstream.adaptive.stream_headers" || k == "inputstream.adaptive.manifest_headers") && v.isNotBlank()) addHeaders(v)
                }
                line.startsWith("#") -> {}
                else -> {
                    // a bare address with no #EXTINF (a plain list of streams) is a channel too: such lists gave "no channels"
                    val i = info ?: if (BARE_STREAM_URL.containsMatchIn(line)) "#EXTINF:-1," else null
                    if (i != null) {
                        // the name follows the first comma after the attributes (a name may hold commas, an attribute value too)
                        // the first comma outside quotes: a quote in the name ("BBC "HD"") no longer hides it
                        val comma = run {
                            var quoted = false
                            var at = -1
                            for (k in i.indices) { val ch = i[k]; if (ch == '"') quoted = !quoted else if (ch == ',' && !quoted) { at = k; break } }
                            if (at < 0) i.indexOf(',') else at // a quote never closed: the first comma, as before
                        }
                        // Single-pass scan for tvg-name, group-title, tvg-logo, tvg-id (avoids 50k LinkedHashMaps + 250k Regex matches)
                        val attrEnd = if (comma < 0) i.length else comma
                        var tvgName: String? = null
                        var groupTitle: String? = null
                        var tvgLogo: String? = null
                        var tvgId: String? = null
                        var pos = 0
                        while (pos < attrEnd) {
                            val eq = i.indexOf('=', pos)
                            if (eq <= 0 || eq >= attrEnd - 1) break
                            if (i[eq + 1] == '"') {
                                val closeQ = i.indexOf('"', eq + 2)
                                if (closeQ < 0 || closeQ >= attrEnd) break
                                var ks = eq - 1
                                while (ks >= pos && (i[ks].isLetterOrDigit() || i[ks] == '-' || i[ks] == '_')) ks--
                                ks++
                                val kLen = eq - ks
                                if (kLen == 8 && i.regionMatches(ks, "tvg-name", 0, 8, ignoreCase = true)) {
                                    tvgName = i.substring(eq + 2, closeQ)
                                } else if (kLen == 11 && i.regionMatches(ks, "group-title", 0, 11, ignoreCase = true)) {
                                    groupTitle = i.substring(eq + 2, closeQ)
                                } else if (kLen == 8 && i.regionMatches(ks, "tvg-logo", 0, 8, ignoreCase = true)) {
                                    tvgLogo = i.substring(eq + 2, closeQ)
                                } else if (kLen == 6 && i.regionMatches(ks, "tvg-id", 0, 6, ignoreCase = true)) {
                                    tvgId = i.substring(eq + 2, closeQ)
                                }
                                pos = closeQ + 1
                            } else {
                                pos = eq + 1
                            }
                        }
                        val title = if (comma < 0) "" else i.substring(comma + 1).trim()
                        // "url|User-Agent=..&Referer=.." (the form Kodi and many players read)
                        // a path without a scheme is relative to the playlist's own address
                        val url = line.substringBefore('|').let { u ->
                            if (base != null && !HAS_SCHEME.containsMatchIn(u)) runCatching { base.resolve(u.replace(" ", "%20")).toString() }.getOrDefault(u) else u
                        }
                        if ('|' in line) addHeaders(line.substringAfter('|'))
                        val name = title.ifBlank { tvgName.orEmpty() }.ifBlank { "Channel ${out.size + 1}" }
                        val rawGroup = groupTitle?.ifBlank { null } ?: extGroup ?: "Channels"
                        val group = groupPool.getOrPut(rawGroup) { rawGroup }
                        val chHeaders = if (headers.isEmpty()) emptyMap() else headers.toMap()
                        out += IptvChannel(name, url, tvgLogo?.ifBlank { null }, group, tvgId?.ifBlank { null }, chHeaders, key, licenseUrl)
                    }
                    reset()
                }
            }
        }
        return out to guides.distinct()
    }

    private val channelFields = setOf("name", "stream_id", "stream_icon", "category_id", "epg_channel_id", "tv_archive", "tv_archive_duration")

    /** Xtream Codes: the live categories and streams from player_api.php (read as they come, never as one 200 MB tree); the guide is its xmltv.php */
    private suspend fun xtream(p: IptvPlaylist): Pair<List<IptvChannel>, List<String>> {
        // without the names of the groups the channels are still worth showing
        val groups = try { Xtream.categories(p, "get_live_categories").toMap() } catch (e: XtreamException) {
            if (e.problem != XtreamProblem.ServerError && e.problem != XtreamProblem.NotXtream) throw e
            emptyMap()
        }
        val list = ArrayList<IptvChannel>()
        Xtream.call(p, mapOf("action" to "get_live_streams"), seconds = 180) { input ->
            Xtream.readRows(input, channelFields) { r ->
                val id = r["stream_id"]?.trim().orEmpty()
                if (id.isNotEmpty()) list += IptvChannel(
                    name = r["name"]?.trim().orEmpty().ifEmpty { "Channel" },
                    url = IptvAddress(p.id, IptvAddress.LIVE, id).toString(),
                    logo = r["stream_icon"]?.takeIf { it.startsWith("http") },
                    group = groups[r["category_id"].orEmpty()] ?: "Channels",
                    tvgId = r["epg_channel_id"]?.ifBlank { null },
                    headers = emptyMap(),
                    archiveDays = if (r["tv_archive"] == "1") r["tv_archive_duration"]?.toIntOrNull()?.coerceIn(0, 60) ?: 0 else 0,
                )
            }
        }
        return list to listOf(Xtream.apiUrl(p, "xmltv.php").toString())
    }
}

/** What is on: the XMLTV guides of a playlist, read when a channel's page is first opened (not for Home), from 2 hours ago to a day ahead */
internal object Guide {
    internal const val MAX_GUIDE_BYTES = 32L shl 20
    internal const val MAX_GUIDE_UNCOMPRESSED_BYTES = 64L shl 20

    class Show(val start: Long, val stop: Long, val title: String, val desc: String?)
    internal data class Loaded(val at: Long, val byId: Map<String, List<Show>>, val idByName: Map<String, String>, val rev: Long = 0L)
    private val cache = ConcurrentHashMap<String, Loaded>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    private val client by lazy {
        val base = app.baseClient
        PrivateNetworkHttp.guard(
            base.newBuilder().callTimeout(90, TimeUnit.SECONDS),
            base.dns,
        ).build()
    }

    private const val GUIDE_TTL = 6 * 3_600_000L
    private const val MAX_GUIDES = 6

    fun forget(id: String) {
        cache.remove(id)
        locks.remove(id)
        // the short "now and next" answers belong to the playlist too: a removed or edited login starts with none of them
        short.keys.removeIf { it.startsWith("$id|") }
    }

    fun trimExpired(now: Long = System.currentTimeMillis()) {
        cache.entries.removeIf { now - it.value.at >= GUIDE_TTL || it.value.rev != IptvPlaylists.revision(it.key) }
        while (cache.size > MAX_GUIDES) {
            val oldest = cache.entries.minByOrNull { it.value.at } ?: break
            cache.remove(oldest.key, oldest.value)
        }
    }

    /** Evicts oldest cached EPG guides down to [keep] entries to reclaim RAM while minimized. */
    fun trimTo(keep: Int) {
        val target = keep.coerceAtLeast(0)
        if (target == 0) {
            cache.clear()
            return
        }
        while (cache.size > target) {
            val oldest = cache.entries.minByOrNull { it.value.at } ?: break
            cache.remove(oldest.key, oldest.value)
        }
    }

    private val NORM_QUALITY = Regex("""\b(hd|fhd|uhd|4k|sd|hevc)\b""")
    private fun norm(s: String) = s.lowercase().replace(NORM_QUALITY, "").filter { it.isLetterOrDigit() }

    private fun sameOriginXtreamUrl(p: IptvPlaylist, url: String): HttpUrl? {
        if (!p.xtream) return null
        val base = p.url.trim().toHttpUrlOrNull() ?: return null
        val target = url.trim().toHttpUrlOrNull() ?: return null
        if ((base.scheme != "http" && base.scheme != "https") || base.scheme != target.scheme) return null
        if (!base.host.equals(target.host, ignoreCase = true) || base.port != target.port) return null
        return target
    }

    private fun sameOriginXtreamClient(origin: HttpUrl): OkHttpClient {
        val base = app.baseClient
        return base.newBuilder()
            .callTimeout(90, TimeUnit.SECONDS)
            .addNetworkInterceptor(Interceptor { chain ->
                val req = chain.request()
                val resp = chain.proceed(req)
                if (resp.isRedirect) {
                    val location = resp.header("Location")
                    val target = location?.takeIf { it.isNotBlank() }?.let { req.url.resolve(it) }
                    if (
                        target == null ||
                        target.scheme != origin.scheme ||
                        !target.host.equals(origin.host, ignoreCase = true) ||
                        target.port != origin.port
                    ) {
                        resp.close()
                        throw PrivateNetworkBlockedException("Blocked cross-origin redirect from LAN Xtream guide")
                    }
                }
                resp
            })
            .build()
    }

    internal fun readBoundedBytes(input: InputStream, maxBytes: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) throw IOException("Guide response exceeds size limit ($maxBytes bytes)")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    internal class BoundedInputStream(
        private val delegate: InputStream,
        private val maxBytes: Long,
    ) : InputStream() {
        private var readTotal = 0L

        override fun read(): Int {
            val b = delegate.read()
            if (b >= 0) advance(1L)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = delegate.read(b, off, len)
            if (n > 0) advance(n.toLong())
            return n
        }

        private fun advance(n: Long) {
            readTotal += n
            if (readTotal > maxBytes) throw IOException("Uncompressed guide exceeds size limit ($maxBytes bytes)")
        }

        override fun close() {
            delegate.close()
        }
    }

    suspend fun shows(p: IptvPlaylist, c: IptvChannel, deadline: Long = Long.MAX_VALUE): List<Show> {
        val rev = IptvPlaylists.revision(p.id)
        val g = locks.getOrPut(p.id) { Mutex() }.withLock {
            val now = System.currentTimeMillis()
            cache[p.id]?.takeIf { it.rev == rev && now - it.at < 6 * 3_600_000L } ?: read(p, deadline = deadline).let { l ->
                // a guide that could not be read (all downloads failed) is asked again in 10 minutes, not in 6 hours
                if (l.byId.isEmpty()) Loaded(now - 6 * 3_600_000L + 10 * 60_000L, l.byId, l.idByName, rev) else l.copy(rev = rev)
            }.also {
                // the login was edited or removed while its guide was downloading: what was read with the old login is not kept
                if (IptvPlaylists.revision(p.id) == rev) {
                    cache[p.id] = it
                    trimExpired()
                }
            }
        }
        return g.of(c)
    }

    private fun Loaded.of(c: IptvChannel): List<Show> {
        val id = c.tvgId?.takeIf { byId.containsKey(it) } ?: idByName[norm(c.name)] ?: return emptyList()
        return byId[id].orEmpty()
    }

    private const val SHORT_TTL = 5 * 60_000L
    private val short = ConcurrentHashMap<String, Pair<Long, List<Show>>>()

    /** How long the short guide request may take (seconds; tests shorten it) */
    internal var shortGuideSeconds: Long = 8
    /** How long guide work may take on a channel's page altogether (seconds; tests shorten it) */
    internal var channelSeconds: Long = 8

    /** How many short "now and next" answers are kept for a playlist (a removed or edited login keeps none for its old revision) */
    internal fun shortEntries(id: String): Int = short.keys.count { it.startsWith("$id|") }

    /**
     * What is on a channel now and next. An Xtream server answers that for one channel with a few lines; its whole guide, often over 100 MB, is
     * only read when it answers the short guide with something unusable. A short guide that stalls gives no guide: the full file would hold the
     * channel page far past its time limit.
     */
    suspend fun nowAndNext(p: IptvPlaylist, c: IptvChannel, deadline: Long = Long.MAX_VALUE): List<Show> {
        val id = IptvAddress.parse(c.url)?.id
        if (!p.xtream || id == null) return shows(p, c, deadline)
        val rev = IptvPlaylists.revision(p.id)
        cache[p.id]?.takeIf { it.rev == rev }?.of(c)?.takeIf { it.isNotEmpty() }?.let { return it }
        val now = System.currentTimeMillis()
        // keyed by playlist and revision: a removed or edited login never sees an answer fetched with the login before
        val key = "${p.id}|$rev|${c.url}"
        short[key]?.takeIf { now - it.first < SHORT_TTL }?.let { return it.second }
        // [deadline] bounds all guide work for the page: the short request gets what is left of it (whole seconds, at least one)
        val left = if (deadline == Long.MAX_VALUE) Long.MAX_VALUE else deadline - now
        if (left <= 0L) return emptyList()
        val budget = if (left == Long.MAX_VALUE) shortGuideSeconds else minOf(shortGuideSeconds, (left + 999L) / 1000L).coerceAtLeast(1L)
        val got = try { Xtream.shortGuide(p, id, budget) } catch (e: XtreamException) {
            if (e.problem == XtreamProblem.Timeout) return emptyList()
            if (c.tvgId == null || (e.problem != XtreamProblem.ServerError && e.problem != XtreamProblem.NotXtream)) return emptyList()
            return shows(p, c, deadline)
        }
        if (IptvPlaylists.revision(p.id) != rev) return got
        if (short.size >= 200) short.entries.removeIf { now - it.value.first >= SHORT_TTL }
        if (short.size >= 200) short.clear()
        short[key] = now to got
        return got
    }

    internal suspend fun read(
        p: IptvPlaylist,
        maxRawBytes: Long = MAX_GUIDE_BYTES,
        maxUncompressedBytes: Long = MAX_GUIDE_UNCOMPRESSED_BYTES,
        deadline: Long = Long.MAX_VALUE,
    ): Loaded {
        val channels = runCatching { Channels.of(p) }.getOrDefault(emptyList())
        val wantedIds = if (channels.isNotEmpty()) channels.mapNotNullTo(HashSet()) { it.tvgId } else null
        val wantedNormNames = if (channels.isNotEmpty()) channels.mapTo(HashSet()) { norm(it.name) } else null
        return readFromUrls(p, Channels.guides(p), maxRawBytes, maxUncompressedBytes, wantedIds, wantedNormNames, deadline)
    }

    internal suspend fun readFromUrls(
        p: IptvPlaylist,
        urls: List<String>,
        maxRawBytes: Long = MAX_GUIDE_BYTES,
        maxUncompressedBytes: Long = MAX_GUIDE_UNCOMPRESSED_BYTES,
        wantedIds: Set<String>? = null,
        wantedNormNames: Set<String>? = null,
        deadline: Long = Long.MAX_VALUE,
    ): Loaded = withContext(Dispatchers.IO) {
        val byId = HashMap<String, MutableList<Show>>()
        val idByName = HashMap<String, String>()
        val zoneCache = HashMap<String, java.time.ZoneOffset>(8)
        val from = System.currentTimeMillis() - 2 * 3_600_000L
        val to = System.currentTimeMillis() + 24 * 3_600_000L
        val filtering = wantedIds != null && wantedNormNames != null
        for (url in urls.take(3)) runCatching {
            // a guide read for a channel page has a deadline: what is left of it bounds this download, and none is started once it passed
            val left = if (deadline == Long.MAX_VALUE) Long.MAX_VALUE else deadline - System.currentTimeMillis()
            if (left <= 0L) throw IOException("guide time limit reached")
            val (fetchClient, targetUrl) = if (PrivateNetworkHttp.isAllowedHttpUrl(url)) {
                client to PrivateNetworkHttp.requireAllowedHttpUrl(url)
            } else {
                val lanXtream = sameOriginXtreamUrl(p, url)
                    ?: throw PrivateNetworkBlockedException("Blocked private-network guide URL")
                sameOriginXtreamClient(lanXtream) to lanXtream
            }
            val timedClient = if (left == Long.MAX_VALUE) fetchClient else fetchClient.newBuilder().callTimeout(left, TimeUnit.MILLISECONDS).build()
            val request = Request.Builder()
                .url(targetUrl)
                .header("User-Agent", IptvPlaylists.USER_AGENT)
                .build()
            val guideById = HashMap<String, MutableList<Show>>()
            val guideIdByName = HashMap<String, String>()
            val matchedIds = if (filtering) HashSet<String>() else null
            timedClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("Guide server answered HTTP ${response.code}")
                val body = response.body
                val declaredLength = body.contentLength()
                if (declaredLength > maxRawBytes) {
                    throw IOException("Guide response exceeds size limit ($declaredLength > $maxRawBytes)")
                }
                val boundedRaw = BoundedInputStream(body.byteStream(), maxRawBytes)
                val pb = java.io.PushbackInputStream(boundedRaw, 2)
                val b0 = pb.read()
                val rawStream: InputStream = if (b0 < 0) {
                    pb
                } else {
                    val b1 = pb.read()
                    if (b1 < 0) {
                        pb.unread(b0)
                        pb
                    } else {
                        pb.unread(b1)
                        pb.unread(b0)
                        if (b0 == 0x1F && b1 == 0x8B) GZIPInputStream(pb) else pb
                    }
                }
                BoundedInputStream(rawStream, maxUncompressedBytes).use { input ->
                    val f = javax.xml.stream.XMLInputFactory.newFactory().apply {
                        setProperty(javax.xml.stream.XMLInputFactory.SUPPORT_DTD, false)
                        setProperty(javax.xml.stream.XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
                    }
                    val r = f.createXMLStreamReader(input)
                    try {
                        var channelId: String? = null
                        var start = 0L; var stop = 0L; var title: String? = null; var desc: String? = null
                        var inProgramme = false
                        var wantProgramme = false
                        while (r.hasNext()) {
                            when (r.next()) {
                                javax.xml.stream.XMLStreamConstants.START_ELEMENT -> when (r.localName) {
                                    "channel" -> channelId = r.getAttributeValue(null, "id")
                                    "display-name" -> if (!inProgramme) channelId?.let { id ->
                                        runCatching { r.elementText }.getOrNull()?.let { rawName ->
                                            val n = norm(rawName)
                                            if (!filtering || n in wantedNormNames!! || id in wantedIds!!) {
                                                guideIdByName.putIfAbsent(n, id)
                                                matchedIds?.add(id)
                                            }
                                        }
                                    }
                                    "programme" -> {
                                        inProgramme = true
                                        channelId = r.getAttributeValue(null, "channel")
                                        val chMatch = channelId != null && (!filtering || channelId in wantedIds!! || channelId in matchedIds!!)
                                        if (chMatch) {
                                            start = time(r.getAttributeValue(null, "start"), zoneCache)
                                            stop = time(r.getAttributeValue(null, "stop"), zoneCache)
                                            wantProgramme = stop > from && start < to
                                        } else {
                                            wantProgramme = false
                                        }
                                        title = null; desc = null
                                    }
                                    "title" -> if (inProgramme && wantProgramme && title == null) title = runCatching { r.elementText }.getOrNull()
                                    "desc" -> if (inProgramme && wantProgramme && desc == null) desc = runCatching { r.elementText }.getOrNull()
                                }
                                javax.xml.stream.XMLStreamConstants.END_ELEMENT -> if (r.localName == "programme") {
                                    val id = channelId
                                    if (wantProgramme && id != null && title != null) guideById.getOrPut(id) { ArrayList() } += Show(start, stop, title!!, desc)
                                    inProgramme = false
                                    wantProgramme = false
                                }
                            }
                        }
                    } finally {
                        runCatching { r.close() }
                    }
                }
            }
            for ((id, list) in guideById) byId.getOrPut(id) { ArrayList() }.addAll(list)
            for ((name, id) in guideIdByName) idByName.putIfAbsent(name, id)
        }
        byId.values.forEach { it.sortBy { s -> s.start } }
        Loaded(System.currentTimeMillis(), byId, idByName)
    }

    /** "20261029190000 +0100" -> epoch ms (direct digit parse + memoized timezone offset across 400k+ EPG entries) */
    private fun time(s: String?, zoneCache: MutableMap<String, java.time.ZoneOffset>): Long = runCatching {
        val t = s?.trim() ?: return@runCatching 0L
        var digitLen = 0
        while (digitLen < t.length && digitLen < 14 && t[digitLen] in '0'..'9') digitLen++
        if (digitLen < 12) return@runCatching 0L
        fun d2(off: Int): Int = (t[off] - '0') * 10 + (t[off + 1] - '0')
        val year = d2(0) * 100 + d2(2)
        val month = d2(4)
        val day = d2(6)
        val hour = d2(8)
        val minute = d2(10)
        val second = if (digitLen >= 14) d2(12) else 0
        val local = java.time.LocalDateTime.of(year, month, day, hour, minute, second)
        val zoneStr = if (digitLen < t.length) t.substring(digitLen).trim() else ""
        val zone = if (zoneStr.isNotEmpty()) zoneCache.getOrPut(zoneStr) { offset(zoneStr) } else java.time.ZoneOffset.UTC
        local.toInstant(zone).toEpochMilli()
    }.getOrDefault(0L)

    /**
     * "+0100", "+01:00", "+01", "Z", "UTC". Only "+HHMM" was read: a guide written with "+05:30" or "Z" gave every programme the time 0, and all
     * of them were dropped as long over
     */
    private fun offset(z: String): java.time.ZoneOffset {
        val s = z.uppercase()
        if (s == "Z" || s == "UTC" || s == "GMT") return java.time.ZoneOffset.UTC
        val sign = when (s.firstOrNull()) { '-' -> -1; '+' -> 1; else -> return java.time.ZoneOffset.UTC }
        val d = s.drop(1).filter { it in '0'..'9' }
        val hours = d.take(2).toIntOrNull() ?: 0
        val minutes = d.drop(2).take(2).toIntOrNull() ?: 0
        return java.time.ZoneOffset.ofHoursMinutes(sign * hours, sign * minutes)
    }
}

/**
 * The channels with their programmes, for a guide screen (there is none yet): a page of channels at a time, so that neither the screen nor the
 * server gets 20,000 of them at once. [IptvChannel.archiveDays] says how far back a channel can be watched.
 */
internal object TvGuide {
    class Line(val channel: IptvChannel, val shows: List<Guide.Show>)

    suspend fun groups(playlistId: String): List<String> = IptvPlaylists.find(playlistId)?.let { Channels.groups(it).keys.toList() }.orEmpty()

    /** The programmes between [from] and [to] (epoch ms) of [limit] channels of [group] (null: all), from the [offset]th on. The guide goes from 2 hours ago to a day ahead. */
    suspend fun lines(playlistId: String, group: String?, from: Long, to: Long, offset: Int = 0, limit: Int = 30): List<Line> {
        val p = IptvPlaylists.find(playlistId) ?: return emptyList()
        val channels = (if (group == null) Channels.of(p) else Channels.groups(p)[group].orEmpty()).drop(offset).take(limit)
        return channels.map { c ->
            val shows = Guide.shows(p, c).ifEmpty { if (p.xtream) Guide.nowAndNext(p, c) else emptyList() }
            Line(c, shows.filter { it.stop > from && it.start < to })
        }
    }
}

private val HH_MM_FORMATTER: java.time.format.DateTimeFormatter = java.time.format.DateTimeFormatter.ofPattern("HH:mm")

/** One [section] of a playlist as a provider of the app */
class IptvApi(val playlistId: String, displayName: String, val section: IptvSection = IptvSection.Live) : MainAPI() {
    override var name: String = displayName
    override var mainUrl: String = "iptv://$playlistId"
    override var lang: String = "en"
    override var canBeOverridden: Boolean = false
    override val hasMainPage: Boolean = true
    override val hasQuickSearch: Boolean = false
    override val hasDownloadSupport: Boolean = section != IptvSection.Live
    override val supportedTypes: Set<TvType> = setOf(
        when (section) {
            IptvSection.Live -> TvType.Live
            IptvSection.Movies -> TvType.Movie
            IptvSection.Series -> TvType.TvSeries
        },
    )

    // the first visit reads the whole list of the provider, which can take minutes on a slow line; after that it comes from the disk
    override val getMainPageTimeoutMs: Long = 330_000L
    override val searchTimeoutMs: Long = 60_000L
    /** The rows come from one list: asked one after the other there is one request, and one error when the server is down */
    override var sequentialMainPage: Boolean = true

    private fun playlist() = IptvPlaylists.find(playlistId) ?: throw com.lagradost.cloudstream3.ErrorLoadingException("This playlist was removed")

    // ------------------------------------------------------------------ home

    /** The names of the rows Home last got: the next page of a row is asked for by its place in [mainPage] */
    @Volatile private var shown: Set<String> = emptySet()
    @Volatile private var failed: Pair<Long, Throwable>? = null

    /**
     * One entry per row, once the list is here. Before that nobody knows the rows: the first entries stand for "row 1, 2, 3" (what "Also show rows
     * from" takes of another source) and "the others", and are answered when the list has come.
     */
    override val mainPage: List<MainPageData>
        get() {
            val ready = section.kind?.let { k -> XtreamLists.peek(playlistId, k)?.rows?.map { it.name } } ?: if (section.kind == null) Channels.peekGroups(playlistId) else null
            val names = LinkedHashSet<String>(ready.orEmpty()).apply { addAll(shown) }.map { MainPageData(it, ROW, section == IptvSection.Live) }
            return if (ready != null) names else FIRST_ROWS + names
        }

    private fun card(c: IptvChannel): SearchResponse = newLiveSearchResponse(c.name, c.url, TvType.Live, false) { posterUrl = c.logo }

    private fun card(i: XtreamItem): SearchResponse =
        if (section == IptvSection.Series) newTvSeriesSearchResponse(i.name, IptvAddress(playlistId, IptvAddress.SERIES, i.id).toString(), TvType.TvSeries, false) {
            posterUrl = i.picture; year = i.year; i.rating?.let { score = Score.from10(it) }
        } else newMovieSearchResponse(i.name, IptvAddress(playlistId, IptvAddress.MOVIE, i.id).toString(), TvType.Movie, false) {
            posterUrl = i.picture; year = i.year; i.rating?.let { score = Score.from10(it) }
        }

    /** All rows by name, each as a function that gives a page of it and says whether another follows */
    private suspend fun rows(): Pair<List<String>, (String, Int) -> Pair<List<SearchResponse>, Boolean>> {
        val kind = section.kind
        if (kind == null) {
            val groups = Channels.groups(playlist())
            return groups.keys.toList() to { name, page ->
                val all = groups[name].orEmpty()
                val from = if (page <= 1) 0 else XtreamCatalog.FIRST_PAGE + (page - 2) * XtreamCatalog.PAGE
                val until = from + if (page <= 1) XtreamCatalog.FIRST_PAGE else XtreamCatalog.PAGE
                (if (from >= all.size) emptyList() else all.subList(from, minOf(until, all.size)).map { card(it) }) to (until < all.size)
            }
        }
        val list = XtreamLists.of(playlist(), kind)
        return list.rows.map { it.name } to { name, page -> list.page(name, page).map { card(it) } to list.hasNext(name, page) }
    }

    /**
     * Every group or category is a row, in the provider's order; Customise Home hides or moves them like any rows. A row starts with
     * [XtreamCatalog.FIRST_PAGE] cards and goes on as it is scrolled; "See all" shows the whole category the same way.
     *
     * Before the list is here the four [FIRST_ROWS] entries stand for the rows: page 1 of one of them gives the first cards of the row(s) it
     * stands for, and page 2, 3... of that same entry go on with those very rows, so a row first reached through a stand-in keeps loading.
     */
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val first = FIRST_ROWS.indexOfFirst { it.data == request.data }
        // the other entries of the same visit: the server just said no, it is not asked four times
        if (first > 0) failed?.takeIf { System.currentTimeMillis() - it.first < 30_000L }?.let { throw it.second }
        return withContext(Dispatchers.IO) {
            val (names, read) = try { rows().also { failed = null } } catch (e: XtreamException) { failed = System.currentTimeMillis() to e; throw e }
            val wide = section == IptvSection.Live
            if (first < 0) {
                val (cards, more) = read(request.name, page)
                newHomePageResponse(HomePageList(request.name, cards, isHorizontalImages = wide), hasNext = more)
            } else {
                if (page == 1) shown = LinkedHashSet(names)
                val mine = if (first < FIRST_ROWS.lastIndex) names.drop(first).take(1) else names.drop(first)
                val pages = mine.map { it to read(it, page) }
                newHomePageResponse(pages.map { (n, p) -> HomePageList(n, p.first, isHorizontalImages = wide) }, hasNext = pages.any { it.second.second })
            }
        }
    }

    // ------------------------------------------------------------------ search

    override suspend fun search(query: String): List<SearchResponse> = withContext(Dispatchers.IO) {
        val q = query.trim()
        val kind = section.kind
        if (q.isEmpty()) emptyList()
        else if (kind != null) {
            // the list goes on being read when this gives up waiting: the next search has it
            val list = withTimeoutOrNull(50_000L) { XtreamLists.of(playlist(), kind) }
                ?: throw com.lagradost.cloudstream3.ErrorLoadingException("The list of this provider is still being read. Search again in a minute.")
            list.search(q, 200).map { card(it) }
        } else Channels.of(playlist()).asSequence()
            .filter { it.name.contains(q, ignoreCase = true) || it.group.contains(q, ignoreCase = true) }
            .take(200)
            .map { card(it) }
            .toList()
    }

    // ------------------------------------------------------------------ title pages

    private fun gone() = com.lagradost.cloudstream3.ErrorLoadingException("This title is not in this source")

    /**
     * The address belongs to this source only: it names this playlist and the kind of title this source offers. An open player holding an address
     * of another source, or of a film while playing series, gets nothing: titles of another login are never loaded or played with this login.
     */
    private fun belongs(p: IptvPlaylist, a: IptvAddress, kind: String): Boolean {
        if (a.playlist != p.id || a.playlist != playlistId || a.kind != kind) return false
        return when (section) {
            IptvSection.Live -> kind == IptvAddress.LIVE
            IptvSection.Movies -> kind == IptvAddress.MOVIE
            IptvSection.Series -> kind == IptvAddress.SERIES || kind == IptvAddress.EPISODE
        }
    }

    /**
     * An address of an earlier version (with the login of the time in its path) belongs to this login only when it is on this login's own server
     * and under its address: scheme, host, port and path must be the ones saved for the login.
     */
    private fun onOwnServer(p: IptvPlaylist, url: String, folder: String): Boolean {
        val base = p.url.trim().toHttpUrlOrNull() ?: return false
        val target = url.trim().toHttpUrlOrNull() ?: return false
        if ((base.scheme != "http" && base.scheme != "https") || base.scheme != target.scheme) return false
        if (!base.host.equals(target.host, true) || base.port != target.port) return false
        return target.encodedPath.startsWith(base.encodedPath.trimEnd('/') + "/$folder/")
    }

    override suspend fun load(url: String): LoadResponse {
        val p = playlist()
        // (the engine puts mainUrl in front of an address that is not http, for example rtmp://)
        val own = url.removePrefix("$mainUrl/")
        if (!p.xtream) {
            if (IptvAddress.parse(url) != null) throw gone()
            return channel(p, Channels.findByUrl(p, own) ?: IptvChannel(own.substringAfterLast('/').substringBefore('?'), own, null, "", null, emptyMap()), own)
        }
        val address = IptvAddress.parse(url)
        if (address != null) {
            return when (address.kind) {
                IptvAddress.MOVIE -> if (belongs(p, address, IptvAddress.MOVIE)) movie(p, address) else throw gone()
                IptvAddress.SERIES -> if (belongs(p, address, IptvAddress.SERIES)) series(p, address) else throw gone()
                IptvAddress.LIVE -> if (belongs(p, address, IptvAddress.LIVE)) liveChannel(p, address, savedBefore(p, address) ?: uniqueKey(address)) else throw gone()
                else -> throw gone()
            }
        }
        // an address saved by an earlier version (the real address with the login in it): only a live channel, only on this login's own server
        val old = IptvAddress.oldChannel(url)
        if (old != null && section == IptvSection.Live && onOwnServer(p, url, "live")) return liveChannel(p, IptvAddress(p.id, IptvAddress.LIVE, old), url)
        throw gone()
    }

    private suspend fun liveChannel(p: IptvPlaylist, live: IptvAddress, key: String): LoadResponse {
        val c = Channels.findByUrl(p, live.toString()) ?: IptvChannel("Channel ${live.id}", live.toString(), null, "", null, emptyMap())
        return channel(p, c, key)
    }

    /**
     * What the app keeps bookmarks and progress under. The number of a film is the same at every provider: the playlist is part of the key (the
     * engine cuts [mainUrl] out of an address before it makes the key).
     */
    private fun uniqueKey(a: IptvAddress) = "iptv-${a.playlist}-${a.kind}-${a.id}"

    /**
     * The key an earlier version kept this channel under (its real address, with the login of the time in it), when something was saved there: a
     * bookmark stays one. With the password it was made with the address can still be written; after a password change the login keeps a hash
     * prefix per old password ([IptvPlaylist.legacyLive], no old password) that gives the number the data was saved under for any channel, and a
     * key hashing to that number stands in for the old address.
     */
    private fun savedBefore(p: IptvPlaylist, a: IptvAddress): String? {
        // an old password's prefix hash and the channel id give the number the earlier version saved it under, for any channel and profile
        for (e in p.legacyLive) for (n in e.numbers(a.id)) if (savedLiveNumber(n)) return XtreamUrls.keyWithHash(n)
        val today = Xtream.streamUrl(p, "live", a.id, "m3u8")
        return today.takeIf { savedLive(today) }
    }

    /** True when the app has a bookmark, library entry, favourite or progress saved under the title number a [key] makes */
    private fun savedLive(key: String): Boolean = savedLiveNumber(key.replace("/", "").hashCode())

    private fun savedLiveNumber(id: Int): Boolean = runCatching {
        DataStoreHelper.getResultWatchState(id) != WatchType.NONE || DataStoreHelper.getFavoritesData(id) != null || DataStoreHelper.getLastWatched(id) != null ||
            DataStoreHelper.getViewPos(id) != null || DataStoreHelper.getBookmarkedData(id) != null
    }.getOrDefault(false)

    private suspend fun channel(p: IptvPlaylist, c: IptvChannel, key: String): LoadResponse {
        val now = System.currentTimeMillis()
        // the guide is a nicety: what is on now and next gets a short, bounded time (its own downloads are cut at the deadline) and must never
        // keep the channel from opening
        val budgetMs = Guide.channelSeconds.coerceAtLeast(1L) * 1000L
        val shows = try {
            withTimeoutOrNull(budgetMs + 250L) { Guide.nowAndNext(p, c, now + budgetMs) }.orEmpty().filter { it.stop > now }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }
        val clock = HH_MM_FORMATTER.withZone(java.time.ZoneId.systemDefault())
        fun at(ms: Long) = clock.format(java.time.Instant.ofEpochMilli(ms))
        val plot = shows.take(4).mapIndexed { i, s ->
            (if (i == 0 && s.start <= now) "Now" else at(s.start)) + " · " + s.title + (if (i == 0 && s.start <= now) " (until ${at(s.stop)})" else "") +
                (if (i == 0) s.desc?.takeIf { it.isNotBlank() }?.let { "\n" + it.take(300) }.orEmpty() else "")
        }.joinToString("\n").ifBlank { null }
        return newLiveStreamLoadResponse(c.name, c.url, if (p.xtream) c.url else c.toJson()) {
            uniqueUrl = key
            posterUrl = c.logo
            // the group is already the tag: as the plot too it showed twice ("General" under "General")
            this.plot = plot
            tags = listOfNotNull(c.group.takeIf { it.isNotBlank() })
        }
    }

    /** What the server says about a title; null when it does not say it (the page then shows what the list knows, and Play still works) */
    private suspend fun details(p: IptvPlaylist, action: String, idName: String, id: String): com.fasterxml.jackson.databind.JsonNode? = try {
        Xtream.tree(p, mapOf("action" to action, idName to id))
    } catch (e: XtreamException) {
        if (e.problem != XtreamProblem.ServerError && e.problem != XtreamProblem.NotXtream) throw e
        null
    }

    private suspend fun listed(p: IptvPlaylist, kind: XtreamKind, id: String): XtreamItem? =
        withContext(Dispatchers.IO) { runCatching { XtreamLists.stored(p, kind)?.find(id) }.getOrNull() }

    private suspend fun LoadResponse.fill(d: XtreamDetails, i: XtreamItem?) {
        posterUrl = d.poster ?: i?.picture
        backgroundPosterUrl = d.backdrop
        plot = d.plot
        year = d.year ?: i?.year
        tags = d.genres.ifEmpty { null }
        duration = d.minutes
        (d.rating ?: i?.rating)?.let { score = Score.from10(it) }
        if (d.cast.isNotEmpty()) addActors(d.cast.map { Actor(it) })
        d.tmdb?.let { addTMDbId(it) }
        d.trailer?.let { addTrailer(it) }
    }

    private suspend fun movie(p: IptvPlaylist, a: IptvAddress): LoadResponse {
        val d = XtreamTitles.movie(details(p, "get_vod_info", "vod_id", a.id))
        val i = if (d.name == null || d.poster == null || d.extension == null) listed(p, XtreamKind.Movies, a.id) else null
        val title = d.name ?: i?.name ?: throw com.lagradost.cloudstream3.ErrorLoadingException("This title is not in the playlist any more")
        val address = a.copy(playlist = p.id, extension = null)
        val file = address.copy(extension = d.extension ?: XtreamTitles.extension(i?.extension) ?: "mp4")
        return newMovieLoadResponse(title, address.toString(), TvType.Movie, file.toString()) {
            uniqueUrl = uniqueKey(address)
            fill(d, i)
        }
    }

    private suspend fun series(p: IptvPlaylist, a: IptvAddress): LoadResponse {
        val (d, episodes) = XtreamTitles.series(details(p, "get_series_info", "series_id", a.id))
        val i = if (d.name == null || d.poster == null) listed(p, XtreamKind.Series, a.id) else null
        val title = d.name ?: i?.name ?: throw com.lagradost.cloudstream3.ErrorLoadingException("This title is not in the playlist any more")
        val address = a.copy(playlist = p.id, extension = null)
        val list = episodes.map { e ->
            newEpisode(IptvAddress(p.id, IptvAddress.EPISODE, e.id, e.extension ?: "mp4").toString(), {
                name = e.name
                season = e.season
                episode = e.number
                posterUrl = e.picture
                description = e.plot
                runTime = e.minutes
                e.rating?.let { score = Score.from10(it) }
                e.date?.takeIf { it.length >= 10 }?.let { addDate(it.take(10)) }
            }, fix = false)
        }
        return newTvSeriesLoadResponse(title, address.toString(), TvType.TvSeries, list) {
            uniqueUrl = uniqueKey(address)
            fill(d, i)
        }
    }

    // ------------------------------------------------------------------ playing

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val p = playlist()
        if (!p.enabled) return false
        val emit: (ExtractorLink) -> Unit = { link ->
            val scope = PrivateNetworkHttp.PlaybackOrigin(p.url, {
                val saved = IptvPlaylists.find(p.id)
                saved?.enabled == true && saved.url == p.url && saved.user == p.user && saved.pass == p.pass
            }, live = section == IptvSection.Live)
            playbackOrigins[link] = scope
            callback(link)
        }
        val address = IptvAddress.parse(data)
        if (address != null) {
            val kind = when (section) {
                IptvSection.Live -> IptvAddress.LIVE
                IptvSection.Movies -> IptvAddress.MOVIE
                IptvSection.Series -> IptvAddress.EPISODE
            }
            // only what this source offers, of this playlist: data of a film is not played by the series source, nor anything of another login
            return if (p.xtream && belongs(p, address, kind)) xtreamLink(p, address, emit) else false
        }
        val c = runCatching { IptvChannel.fromJson(data) }.getOrNull() ?: return false
        if (p.xtream) {
            // data saved by an earlier version for this login: the channel as JSON with the real address of the time in it. It is played from this
            // login as it is now (today's password), and only when that address was on this login's own server
            val id = IptvAddress.oldChannel(c.url) ?: return false
            if (section != IptvSection.Live || !onOwnServer(p, c.url, "live")) return false
            return xtreamLink(p, IptvAddress(p.id, IptvAddress.LIVE, id), emit)
        }
        val lower = c.url.lowercase().substringBefore('?')
        val type = when {
            lower.endsWith(".mpd") || "/dash/" in lower || "format=mpd" in c.url -> ExtractorLinkType.DASH
            lower.endsWith(".m3u8") || ".m3u8" in lower || "/hls/" in lower -> ExtractorLinkType.M3U8
            else -> ExtractorLinkType.VIDEO
        }
        val referer = c.headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value.orEmpty()
        // "kid:key" (hex) or Kodi's JSON form {"keys":[{"kty":"oct","kid":"..","k":".."}]} (base64url; the player reads both)
        val keyParts = c.licenseKey?.trim()?.let { k ->
            if (k.startsWith("{")) runCatching { JSONObject(k).getJSONArray("keys").getJSONObject(0).let { listOf(it.getString("kid"), it.getString("k")) } }.getOrNull()
            else k.substringBefore(',').takeIf { ':' in it }?.split(':')
        }
        if (keyParts != null || c.licenseUrl != null) {
            emit(newDrmExtractorLink(name, c.name, c.url, type, CLEARKEY_UUID) {
                this.referer = referer; headers = c.headers
                if (keyParts != null) { kid = keyParts[0].trim(); key = keyParts[1].trim() }
                licenseUrl = c.licenseUrl
            })
        } else {
            emit(newExtractorLink(name, c.name, c.url, type) { this.referer = referer; headers = c.headers })
        }
        return true
    }

    /** The real address, made only now: with the password of today */
    private suspend fun xtreamLink(p: IptvPlaylist, a: IptvAddress, callback: (ExtractorLink) -> Unit): Boolean {
        if (!p.xtream) return false
        val url = when (a.kind) {
            // a login saved by an earlier version has not been asked about its stream formats yet
            IptvAddress.LIVE -> Xtream.streamUrl(p, "live", a.id, Xtream.liveExtension(p.account ?: askedAccount(p)))
            IptvAddress.MOVIE -> Xtream.streamUrl(p, "movie", a.id, a.extension ?: XtreamTitles.extension(listed(p, XtreamKind.Movies, a.id)?.extension) ?: "mp4")
            IptvAddress.EPISODE -> Xtream.streamUrl(p, "series", a.id, a.extension ?: "mp4")
            else -> return false
        }
        val type = if (url.endsWith(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        callback(newExtractorLink(name, name, url, type) { headers = mapOf("User-Agent" to IptvPlaylists.USER_AGENT) })
        return true
    }

    /** The account of a login that has none on record yet; null when the server cannot be asked now */
    private suspend fun askedAccount(p: IptvPlaylist): XtreamAccount? = try {
        val rev = IptvPlaylists.revision(p.id)
        Xtream.account(p).also { IptvPlaylists.updateAccount(p.id, it, rev) }
    } catch (_: XtreamException) {
        null
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    }

    companion object {
        private const val ROW = "row"
        private val FIRST_ROWS = listOf("first", "second", "third", "others").map { MainPageData(it, "list:$it", false) }
        private val playbackOrigins = java.util.Collections.synchronizedMap(
            java.util.WeakHashMap<ExtractorLink, PrivateNetworkHttp.PlaybackOrigin>()
        )

        // These two concrete link classes use object identity; don't consult a plugin's equals/hashCode.
        internal fun playbackOrigin(link: ExtractorLink): PrivateNetworkHttp.PlaybackOrigin? =
            when (link.javaClass) {
                ExtractorLink::class.java, com.lagradost.cloudstream3.utils.DrmExtractorLink::class.java -> playbackOrigins[link]
                else -> null
            }
    }
}
