package com.lagradost.desktop.iptv

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mapper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Why an Xtream server did not let the user in, or did not answer as one. [Timeout]: the server was reached and accepted the connection, but did
 * not finish answering in time (a long list, a stalled panel) - different from [Unreachable], where there is no working connection at all.
 */
internal enum class XtreamProblem { BadAddress, WrongLogin, Refused, Expired, Banned, Disabled, Unreachable, Timeout, NotXtream, ServerError, UnsafeRedirect }

/** A message for the person using the app. It never holds an address with the login in it, nor the exception it came from (whose text may). */
internal class XtreamException(val problem: XtreamProblem, message: String) : IOException(message)

/**
 * What the user typed in the login form, tidied up: [server] has a scheme, no trailing slash and no login in it. A bare "host:port" is taken as
 * https:// ([schemeTyped] false); only an explicit http:// the user typed or pasted makes the login travel unencrypted.
 */
internal data class XtreamLogin(val server: String, val user: String, val pass: String, val schemeTyped: Boolean = true) {
    // a data class prints its values: a password must not end up in a log that way
    override fun toString() = "XtreamLogin(${server.toHttpUrlOrNull()?.host})"

    /**
     * The addresses signing in may contact: always the one [server] names, https:// for a bare host. There is no plain http:// fallback after
     * https:// fails: that would hand the user name and password to the network unencrypted without the user having chosen it.
     */
    fun servers(): List<String> = listOf(server)

    /** True only when the user asked for http:// themselves (or saved such a playlist earlier): the login is sent unencrypted */
    val unencrypted: Boolean get() = server.startsWith("http://", ignoreCase = true)

    /**
     * After a bare address could not be used over https://: says so, that http:// was not tried, and how to allow it knowingly. A server that
     * answered about the login (wrong password, expired, banned...) keeps its own message.
     */
    fun httpsOnly(cause: XtreamException): XtreamException {
        if (schemeTyped) return cause
        if (cause.problem != XtreamProblem.Unreachable && cause.problem != XtreamProblem.NotXtream && cause.problem != XtreamProblem.Timeout) return cause
        return XtreamException(
            cause.problem,
            "${cause.message} Only https:// was tried, so your login is never sent unencrypted. " +
                "If your provider only supports http://, start the server address with http:// to allow an unencrypted connection.",
        )
    }

    companion object {
        private val address = Regex("""^(?:(https?)://)?([^/?#\s]+)([^?#]*)(?:\?([^#]*))?.*$""", RegexOption.IGNORE_CASE)
        private val script = Regex("""/[^/]*\.php$""", RegexOption.IGNORE_CASE)

        private fun decode(v: String) = runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)

        /**
         * Reads what people really type or paste: "host:port", "http://host:port/", or the whole get.php / player_api.php link, whose user name and
         * password are then used. Null when there is no server address in it.
         */
        fun read(server: String, user: String = "", pass: String = ""): XtreamLogin? {
            val m = address.find(server.trim()) ?: return null
            val (scheme, host, path, query) = m.destructured
            // "http://" with nothing after it, or "ftp://host": the scheme was taken for the host
            if (host.endsWith(":") || path.startsWith("//")) return null
            // a trailing slash and a script name (/player_api.php) are not part of the server address. No scheme typed: https://, never plain http://
            val url = "${scheme.lowercase().ifEmpty { "https" }}://$host${path.trim().trimEnd('/').replace(script, "")}".toHttpUrlOrNull() ?: return null
            val base = url.newBuilder().username("").password("").query(null).fragment(null).build().toString().trimEnd('/')
            val q = query.split('&').associate { it.substringBefore('=').lowercase() to decode(it.substringAfter('=', "")) }
            val linkUser = q["username"].orEmpty()
            val linkPass = q["password"].orEmpty()
            val fromLink = linkUser.isNotBlank() && linkPass.isNotBlank()
            // the user name is trimmed (a copied one often has a space at the end); a password is taken as it is, spaces may be part of it
            return XtreamLogin(base, if (fromLink) linkUser else user.trim(), if (fromLink) linkPass else pass, scheme.isNotEmpty())
        }

        /** A pasted Xtream link with the login in it (…/get.php?username=…&password=…); null for any other text */
        fun fromLink(text: String): XtreamLogin? =
            if (!Regex("""/(get|player_api|panel_api|xmltv)\.php\?""", RegexOption.IGNORE_CASE).containsMatchIn(text)) null
            else read(text)?.takeIf { it.user.isNotEmpty() && it.pass.isNotEmpty() }
    }
}

/** What the server says about the login (user_info). [expires] in epoch ms, null: never. Holds no user name or password. */
data class XtreamAccount(
    val status: String,
    val expires: Long?,
    val active: Int?,
    val max: Int?,
    val formats: List<String>,
) {
    fun toJson(): JSONObject = JSONObject().put("status", status).put("formats", JSONArray(formats)).also { o ->
        expires?.let { o.put("expires", it) }; active?.let { o.put("active", it) }; max?.let { o.put("max", it) }
    }

    /** "Active · valid until 12 Mar 2027 · 1 of 2 connections in use" */
    fun summary(): String = listOfNotNull(
        status.ifBlank { "Active" },
        expires?.let { "valid until ${Xtream.day(it)}" } ?: "no end date",
        max?.takeIf { it > 0 }?.let { "${active ?: 0} of $it connections in use" },
    ).joinToString(" · ")

    companion object {
        fun fromJson(o: JSONObject) = XtreamAccount(
            o.optString("status"), if (o.has("expires")) o.optLong("expires") else null, if (o.has("active")) o.optInt("active") else null,
            if (o.has("max")) o.optInt("max") else null, o.optJSONArray("formats")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty(),
        )
    }
}

/** The Xtream Codes player API: the requests, and reading answers that every panel writes a little differently */
internal object Xtream {
    /** Two requests at a time per login: a page can still open while a long list is read, and no panel sees a flood */
    private const val MAX_REQUESTS = 2
    private val gates = ConcurrentHashMap<String, Semaphore>()

    fun day(ms: Long): String = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(ms))

    // ------------------------------------------------------------------ addresses

    /** For a path: a space is %20 there ("+" stays a plus), and "/" or "?" in a password must not split it */
    fun pathPart(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    fun apiUrl(p: IptvPlaylist, script: String, params: Map<String, String> = emptyMap()): HttpUrl {
        val base = "${p.url.trimEnd('/')}/$script".toHttpUrlOrNull() ?: throw XtreamException(XtreamProblem.BadAddress, "That is not a server address")
        fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        val query = (mapOf("username" to p.user.orEmpty(), "password" to p.pass.orEmpty()) + params).entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
        return base.newBuilder().encodedQuery(query).build()
    }

    /** The address the player opens; [folder]: live, movie or series */
    fun streamUrl(p: IptvPlaylist, folder: String, id: String, extension: String): String =
        "${p.url.trimEnd('/')}/$folder/${pathPart(p.user.orEmpty())}/${pathPart(p.pass.orEmpty())}/${pathPart(id)}.$extension"

    /** HLS (.m3u8) unless the server says this login gets only MPEG-TS */
    fun liveExtension(account: XtreamAccount?): String {
        val formats = account?.formats.orEmpty()
        return if (formats.isEmpty() || "m3u8" in formats) "m3u8" else "ts"
    }

    // ------------------------------------------------------------------ requests

    private fun hostOf(p: IptvPlaylist) = p.url.toHttpUrlOrNull()?.host ?: "The server"

    /** Asks player_api.php and hands the answer to [read]. Every failure comes out as an [XtreamException] that is safe to show and to log. */
    suspend fun <T> call(p: IptvPlaylist, params: Map<String, String> = emptyMap(), seconds: Long = 60, read: (InputStream) -> T): T {
        val url = apiUrl(p, "player_api.php", params)
        return gates.getOrPut(p.id) { Semaphore(MAX_REQUESTS) }.withPermit {
            runInterruptible(Dispatchers.IO) {
                // [seconds] bounds the whole request; a read that goes quiet for 60 s already counts as stalled, so a hung list goes to the
                // slower category read early instead of holding a slot for the whole time
                val client = app.baseClient.newBuilder()
                    .connectTimeout(minOf(15L, seconds).coerceAtLeast(1L), TimeUnit.SECONDS)
                    .readTimeout(minOf(60L, seconds).coerceAtLeast(1L), TimeUnit.SECONDS)
                    .callTimeout(seconds.coerceAtLeast(1L), TimeUnit.SECONDS)
                    // redirects are followed by readFollowing, not by OkHttp: an https:// request must never be sent on to http:// with the
                    // login in it, and another host must not be given the login either
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build()
                try {
                    readFollowing(client, p, url, read)
                } catch (e: XtreamException) {
                    throw e
                } catch (_: JsonProcessingException) {
                    throw notXtream(p)
                } catch (_: LinkageError) {
                    // the TLS stack could not start (a missing or broken security provider): nothing was sent
                    throw unreachable(p)
                } catch (e: java.io.InterruptedIOException) {
                    // an interrupted request is a cancelled one (another source was picked), not a server that is slow
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    val message = e.message.orEmpty()
                    // no connection was made at all (connect timeout): that server is unreachable, not busy with a long answer
                    if (message.startsWith("failed to connect", true) || message.startsWith("connect timed out", true)) throw unreachable(p)
                    throw timeout(p)
                } catch (e: IOException) {
                    // an interrupted request is a cancelled one (another source was picked), not a server that is down
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    throw unreachable(p)
                }
            }
        }
    }

    /** How many redirects one request may follow */
    private const val MAX_REDIRECTS = 5

    /**
     * Where a redirect of an Xtream request may go: another address with the same scheme, or an upgrade from http:// to https://, on the same
     * host. Null when it must not be followed: an https:// request is never sent on to http:// (the login would travel unencrypted there),
     * another host is not given the login (the user name and password are in the address), and anything but http/https is no server address.
     */
    internal fun redirectTarget(from: HttpUrl, location: String?): HttpUrl? {
        val target = location?.trim()?.takeIf { it.isNotEmpty() }?.let { from.resolve(it) } ?: return null
        if (target.scheme != "http" && target.scheme != "https") return null
        if (from.scheme == "https" && target.scheme == "http") return null
        if (!target.host.equals(from.host, true)) return null
        return target
    }

    /** Why a redirect that [redirectTarget] refused was refused, as a message for the person (null: it may be followed) */
    internal fun redirectRefusal(from: HttpUrl, location: String?): XtreamException? {
        val target = location?.trim()?.takeIf { it.isNotEmpty() }?.let { from.resolve(it) }
        if (target != null && from.scheme == "https" && target.scheme == "http") {
            return XtreamException(
                XtreamProblem.UnsafeRedirect,
                "The server tried to send the login on from https:// to an unencrypted http:// address. That was not followed, so your user name " +
                    "and password are never sent unencrypted. Use a server address that works with https://; if your provider only offers http://, " +
                    "start the address with http:// to allow an unencrypted connection.",
            )
        }
        if (target != null && (target.scheme == "http" || target.scheme == "https") && !target.host.equals(from.host, true)) {
            return XtreamException(XtreamProblem.UnsafeRedirect, "The server redirected the login to another host (${target.host}), which was not followed.")
        }
        return null
    }

    /**
     * One player_api.php request, following redirects by hand: same-scheme redirects and an http:// to https:// upgrade on the same host are
     * followed (a few at most); an https:// to http:// redirect, another host, or too many redirects stop the request with an [XtreamException].
     */
    private fun <T> readFollowing(client: OkHttpClient, p: IptvPlaylist, start: HttpUrl, read: (InputStream) -> T): T {
        var url = start
        var redirects = 0
        while (true) {
            client.newCall(Request.Builder().url(url).header("User-Agent", IptvPlaylists.USER_AGENT).build()).execute().use { r ->
                if (!r.isRedirect) {
                    if (!r.isSuccessful) throw httpProblem(p, r.code)
                    return read(r.body.byteStream())
                }
                val location = r.header("Location")
                val target = redirectTarget(url, location)
                if (target == null) throw redirectRefusal(url, location) ?: notXtream(p)
                if (++redirects > MAX_REDIRECTS) throw XtreamException(XtreamProblem.ServerError, "The server redirected the login too many times.")
                url = target
            }
        }
    }

    private fun notXtream(p: IptvPlaylist) =
        XtreamException(XtreamProblem.NotXtream, "${hostOf(p)} answered, but not as an Xtream server. Check the address and the port your provider gave you.")

    private fun unreachable(p: IptvPlaylist) =
        XtreamException(XtreamProblem.Unreachable, "${hostOf(p)} could not be reached. Check the server address and port; the server may also be down or blocked on this network.")

    /** The server accepted the connection but did not finish its answer in time */
    private fun timeout(p: IptvPlaylist) =
        XtreamException(XtreamProblem.Timeout, "${hostOf(p)} took too long to answer. The connection or the list may be too large for it right now.")

    private fun wrongLogin() = XtreamException(XtreamProblem.WrongLogin, "The user name or password is wrong")

    private fun httpProblem(p: IptvPlaylist, code: Int): XtreamException = when (code) {
        401 -> wrongLogin()
        403 -> XtreamException(XtreamProblem.Refused, "The server refused the login. Check the user name and password; some providers also block VPNs or other countries.")
        404, 405 -> notXtream(p)
        else -> XtreamException(XtreamProblem.ServerError, "The server has a problem right now (code $code). Try again later.")
    }

    suspend fun tree(p: IptvPlaylist, params: Map<String, String>, seconds: Long = 60): JsonNode = call(p, params, seconds = seconds) { mapper.readTree(it) }

    // ------------------------------------------------------------------ the account

    /** How long checking the login (signing in) may take (seconds; tests shorten it) */
    internal var accountSeconds: Long = 60

    suspend fun account(p: IptvPlaylist, seconds: Long = accountSeconds): XtreamAccount = parseAccount(p, call(p, seconds = seconds) { mapper.readTree(it) })

    internal fun parseAccount(p: IptvPlaylist, root: JsonNode?, now: Long = System.currentTimeMillis()): XtreamAccount {
        // a few panels answer a wrong login with nothing or an empty list
        if (root == null || root.isMissingNode || root.isNull || (root.isArray && root.isEmpty)) throw wrongLogin()
        val user = root.get("user_info")?.takeIf { it.isObject } ?: throw notXtream(p)
        val status = user.text("status").orEmpty()
        val expires = user.text("exp_date")?.let { time(it) }
        fun expired() = XtreamException(XtreamProblem.Expired, if (expires != null) "This subscription ended on ${day(expires)}. Renew it with your provider." else "This subscription has ended. Renew it with your provider.")
        when (status.lowercase()) {
            "expired" -> throw expired()
            "banned" -> throw XtreamException(XtreamProblem.Banned, "This login is banned by the provider")
            "disabled", "suspended", "blocked", "inactive" -> throw XtreamException(XtreamProblem.Disabled, "This login is turned off by the provider")
        }
        val auth = user.text("auth")
        if (auth == "0" || auth.equals("false", true) || (auth == null && status.isEmpty())) throw wrongLogin()
        if (expires != null && expires < now) throw expired()
        val formats = user.get("allowed_output_formats")?.takeIf { it.isArray }?.mapNotNull { it.asText()?.trim()?.lowercase()?.ifEmpty { null } }.orEmpty()
        return XtreamAccount(status, expires, user.text("active_cons")?.toIntOrNull(), user.text("max_connections")?.toIntOrNull(), formats)
    }

    /** Seconds since 1970, as a number or text ("0": never), or a date */
    internal fun time(s: String): Long? {
        s.toLongOrNull()?.let { n -> return if (n <= 0) null else if (n > 100_000_000_000L) n else n * 1000 }
        val t = s.trim().replace(' ', 'T')
        val iso = if (t.length == 10 && t[4] == '-') "${t}T00:00:00" else t.take(19)
        return runCatching { LocalDateTime.parse(iso).toInstant(ZoneOffset.UTC).toEpochMilli() }.getOrNull()
    }

    // ------------------------------------------------------------------ lists

    /**
     * Reads a list of objects without holding it: [row] gets the [wanted] fields as text, in a map that is used again for the next row. A list sent
     * as an object keyed by number is read too; false, null and an empty answer are an empty list.
     */
    fun readRows(input: InputStream, wanted: Set<String>, row: (Map<String, String>) -> Unit) {
        mapper.factory.createParser(input).use { jp ->
            val fields = HashMap<String, String>()
            fun one() {
                fields.clear()
                while (jp.nextToken().let { it != null && it != JsonToken.END_OBJECT }) {
                    val name = jp.currentName()
                    jp.nextToken()
                    if (name in wanted) scalar(jp)?.let { fields[name] = it } else jp.skipChildren()
                }
                row(fields)
            }
            when (jp.nextToken()) {
                JsonToken.START_ARRAY -> while (true) when (jp.nextToken()) {
                    null, JsonToken.END_ARRAY -> break
                    JsonToken.START_OBJECT -> one()
                    else -> jp.skipChildren()
                }
                JsonToken.START_OBJECT -> while (jp.nextToken().let { it != null && it != JsonToken.END_OBJECT }) {
                    // the answer of a login that no longer works is its user_info, whatever was asked
                    if (jp.currentName() == "user_info") throw wrongLogin()
                    if (jp.nextToken() == JsonToken.START_OBJECT) one() else jp.skipChildren()
                }
                else -> {}
            }
        }
    }

    private fun scalar(jp: JsonParser): String? {
        val token = jp.currentToken()
        if (token.isStructStart) { jp.skipChildren(); return null }
        return when (token) {
            JsonToken.VALUE_NULL -> null
            // panels write tv_archive as 1, "1" or true
            JsonToken.VALUE_TRUE -> "1"
            JsonToken.VALUE_FALSE -> "0"
            else -> jp.text
        }
    }

    /** The categories in the provider's order: id and name (an unnamed one is left out) */
    suspend fun categories(p: IptvPlaylist, action: String): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        call(p, mapOf("action" to action)) { input ->
            readRows(input, setOf("category_id", "category_name")) { r ->
                val id = r["category_id"].orEmpty()
                val name = r["category_name"].orEmpty().trim()
                if (id.isNotEmpty() && name.isNotEmpty()) out += id to name
            }
        }
        return out
    }

    // ------------------------------------------------------------------ the guide of one channel

    /** What is on now and next on a channel, from the small get_short_epg answer (the whole XMLTV guide is often over 100 MB) */
    suspend fun shortGuide(p: IptvPlaylist, streamId: String, seconds: Long = 60): List<Guide.Show> =
        parseShortGuide(tree(p, mapOf("action" to "get_short_epg", "stream_id" to streamId, "limit" to "6"), seconds))

    internal fun parseShortGuide(root: JsonNode?): List<Guide.Show> =
        root?.get("epg_listings")?.takeIf { it.isContainerNode }?.mapNotNull { e ->
            val start = (e.text("start_timestamp") ?: e.text("start"))?.let { time(it) } ?: return@mapNotNull null
            val stop = (e.text("stop_timestamp") ?: e.text("end") ?: e.text("stop"))?.let { time(it) } ?: return@mapNotNull null
            Guide.Show(start, stop, plain(e.text("title")) ?: return@mapNotNull null, plain(e.text("description")))
        }?.sortedBy { it.start }.orEmpty()

    /** Guide texts are base64 on most panels and plain on some: decoded only when that gives clean text ("News" is base64 by accident) */
    internal fun plain(s: String?): String? {
        val text = s?.trim()?.ifEmpty { null } ?: return null
        val decoded = runCatching {
            Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(java.util.Base64.getMimeDecoder().decode(text))).toString()
        }.getOrNull()
        val clean = decoded != null && text.length % 4 == 0 && ' ' !in text && decoded.none { it.isISOControl() && it != '\n' && it != '\r' && it != '\t' }
        return (if (clean) decoded!! else text).trim().ifEmpty { null }
    }
}

/** The first of [names] that holds a value, as text (panels send numbers as text and text as numbers; null, "", "null" and "N/A" are no value) */
internal fun JsonNode.text(vararg names: String): String? {
    for (n in names) {
        val v = get(n)?.takeIf { it.isValueNode && !it.isNull }?.asText()?.trim() ?: continue
        if (v.isNotEmpty() && !v.equals("null", true) && !v.equals("n/a", true)) return v
    }
    return null
}

/** A picture address, or the first of a list of them */
internal fun JsonNode.picture(vararg names: String): String? {
    for (n in names) {
        val v = get(n) ?: continue
        val found = (if (v.isArray) v.map { it.asText() } else listOf(v.asText())).firstOrNull { it != null && it.trim().startsWith("http", true) }
        if (found != null) return found.trim()
    }
    return null
}
