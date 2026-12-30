package com.lagradost.desktop.runtime

/**
 * Hides secrets in text that leaves the app as a bug report: query/path secrets, JSON and URL-encoded tokens (such as Stremio add-on configs), URL
 * credentials, Authorization / Cookie / API-key headers and the one-time code of a sign-in that comes back to the app.
 *
 * It was applied only to the summary of Settings > About > Copy diagnostics, while app.log and crash.log, which the same page offers for a bug
 * report, were written as they were: an extension that prints its stream addresses, or a sign-in redirect, left keys in them. Every log line is
 * masked now (see [LogBuffer.add]), so the files and the in-app log hold the masked text.
 */
object LogMask {
    private const val SECRET_NAMES = "(?:auth_?token|access_?token|refresh_?token|id_?token|token|api_?key|username|key|authorization|auth|signature|sig|password|passwd|pass|secret|client_?secret|cookie|session|realdebrid|alldebrid|torbox|premiumize|debridlink|offcloud|easydebrid|putio|rd_key|ad_key|tb_key|pm_key)"
    private val secretParam = Regex("""(?i)(\b$SECRET_NAMES=)[^&|/\s"'}\]]+""")
    private val secretJson = Regex("""(?i)("$SECRET_NAMES"\s*:\s*")[^"]+""")
    private val secretEncodedJson = Regex("""(?i)(%22$SECRET_NAMES%22\s*%3A\s*%22)[^%&/\s"']+""")
    private val basicAuthUrl = Regex("""(https?://)([^/\s@:]+):([^/\s@]+)@""")
    private val authHeader = Regex("""(?i)\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=-]{8,}""")
    /** An OAuth redirect (?code=…): only in a query, so "exit code=1" and "response code=200" stay readable */
    private val oauthCode = Regex("""(?i)([?&#]code=)[^&\s"']+""")
    /** A header line as OkHttp and the extensions log it: "Cookie: a=b; c=d", "Set-Cookie: …", "X-Api-Key: …" */
    private val secretHeader = Regex("""(?i)\b((?:set-)?cookie|x-api-key|api-key|x-auth-token|proxy-authorization)(\s*:\s*)[^\r\n]+""")

    /**
     * Xtream (IPTV) stream addresses have the login in their path: http://host/live/USER/PASSWORD/123.m3u8, also /movie/, /series/ and
     * /timeshift/, and http://host:8080/USER/PASSWORD/123 in playlists. The number at the end tells them from ordinary pages (/movie/the-matrix/).
     */
    private val xtreamPath = Regex("""(?i)(/(?:live|movie|series|timeshift)/)[^/\s"']+/[^/\s"']+(?=/\d)""")
    private val xtreamShortPath = Regex("""(?i)(https?://[^/\s"']+:\d+/)[^/\s"'?]+/[^/\s"'?]+(?=/\d+(?:\.\w{2,4})?(?:[\s"',;)|?]|$))""")

    /** Texts that are never logged, wherever they stand (see [hide]) */
    @Volatile
    private var hidden: List<String> = emptyList()

    /**
     * The user names and passwords of the IPTV logins: an address that was cut off in a message no longer looks like one with a login in it. Very
     * short ones are left to the patterns ("1234" is also a part of half the numbers in a log).
     */
    fun hide(secrets: Collection<String>) {
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
        hidden = secrets.filter { it.length >= 5 }.flatMap { listOf(it, enc(it), enc(it).replace("+", "%20")) }.distinct().sortedByDescending { it.length }
    }

    /** Words one of the patterns needs: a line without any of them (most lines) is returned without running the patterns */
    private val hints = listOf("=", "\"", "%22", "@", "bearer", "basic", "cookie", "api-key", "auth", "://", "/live/", "/movie/", "/series/", "/timeshift/")

    fun mask(text: String): String {
        val shown = hidden.fold(text) { t, s -> if (s in t) t.replace(s, "…") else t }
        return maskPatterns(shown)
    }

    private fun maskPatterns(text: String): String {
        if (hints.none { text.contains(it, ignoreCase = true) }) return text
        return text
            .let { secretParam.replace(it) { m -> m.groupValues[1] + "…" } }
            .let { secretJson.replace(it) { m -> m.groupValues[1] + "…" } }
            .let { secretEncodedJson.replace(it) { m -> m.groupValues[1] + "…" } }
            .let { basicAuthUrl.replace(it) { m -> m.groupValues[1] + "…:…@" } }
            .let { authHeader.replace(it) { m -> m.groupValues[1] + " …" } }
            .let { oauthCode.replace(it) { m -> m.groupValues[1] + "…" } }
            .let { secretHeader.replace(it) { m -> m.groupValues[1] + m.groupValues[2] + "…" } }
            .let { xtreamPath.replace(it) { m -> m.groupValues[1] + "…/…" } }
            .let { xtreamShortPath.replace(it) { m -> m.groupValues[1] + "…/…" } }
    }
}
