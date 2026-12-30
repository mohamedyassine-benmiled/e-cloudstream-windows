package com.lagradost.desktop.iptv

import com.fasterxml.jackson.databind.JsonNode

/** What a provider says about a film or a series; anything may be missing */
internal class XtreamDetails(
    val name: String?,
    val poster: String?,
    val backdrop: String?,
    val plot: String?,
    val year: Int?,
    val rating: Double?,
    val genres: List<String>,
    val cast: List<String>,
    val minutes: Int?,
    val tmdb: String?,
    val trailer: String?,
    val extension: String?,
)

internal class XtreamEpisode(
    val id: String,
    val extension: String?,
    val season: Int,
    val number: Int,
    val name: String?,
    val picture: String?,
    val plot: String?,
    val date: String?,
    val minutes: Int?,
    val rating: Double?,
)

/** Reads get_vod_info and get_series_info. Panels leave parts out, send [] or false for an empty object, and lists as objects: none of it may throw. */
internal object XtreamTitles {
    private val yearRegex = Regex("""\b(19\d\d|20\d\d)\b""")
    private val separators = Regex("""\s*[,/|;]\s*""")
    private val youtubeId = Regex("""(?:v=|youtu\.be/|embed/|^)([A-Za-z0-9_-]{11})(?:[?&#].*)?$""")

    private fun JsonNode?.obj(name: String): JsonNode? = this?.get(name)?.takeIf { it.isObject }

    private fun details(info: JsonNode?, more: JsonNode? = null): XtreamDetails {
        fun text(vararg names: String) = info?.text(*names) ?: more?.text(*names)
        fun picture(vararg names: String) = info?.picture(*names) ?: more?.picture(*names)
        val rating = text("rating")?.toDoubleOrNull()?.takeIf { it > 0 && it <= 10 } ?: text("rating_5based", "rating_5_based")?.toDoubleOrNull()?.takeIf { it > 0 && it <= 5 }?.times(2)
        val poster = picture("movie_image", "cover_big", "cover", "stream_icon")
        // the extension of the stream is the one of movie_data (the list the server streams from); info is the fallback
        val container = more?.text("container_extension") ?: info?.text("container_extension")
        return XtreamDetails(
            name = text("name", "title", "o_name"),
            poster = poster,
            backdrop = picture("backdrop_path", "backdrop"),
            plot = text("plot", "description", "overview"),
            year = (text("year") ?: text("releasedate", "releaseDate", "release_date"))?.let { yearRegex.find(it) }?.value?.toInt(),
            rating = rating,
            genres = split(text("genre", "genres")),
            cast = split(text("cast", "actors")).take(30),
            minutes = minutes(info) ?: minutes(more),
            tmdb = text("tmdb_id", "tmdb")?.takeIf { id -> id.all { it.isDigit() } && id != "0" },
            trailer = text("youtube_trailer", "trailer")?.let { youtubeId.find(it)?.groupValues?.get(1) }?.let { "https://www.youtube.com/watch?v=$it" },
            extension = extension(container),
        )
    }

    fun movie(root: JsonNode?): XtreamDetails = details(root.obj("info"), root.obj("movie_data"))

    fun series(root: JsonNode?): Pair<XtreamDetails, List<XtreamEpisode>> = details(root.obj("info")) to episodes(root)

    private fun split(s: String?): List<String> = s?.split(separators)?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct().orEmpty()

    /** Only what may stand after the dot of an address */
    fun extension(s: String?): String? = s?.trim()?.trimStart('.')?.lowercase()?.takeIf { e -> e.length in 2..5 && e.all { it in 'a'..'z' || it in '0'..'9' } }

    /** Seconds, "01:45:00", "105 min" or "105" */
    internal fun minutes(o: JsonNode?): Int? {
        if (o == null) return null
        o.text("duration_secs")?.toDoubleOrNull()?.takeIf { it >= 60 }?.let { return (it / 60).toInt() }
        val t = o.text("duration", "episode_run_time", "runtime") ?: return null
        val parts = t.split(':').map { it.trim().toIntOrNull() }
        val n = if (parts.size == 3 && parts.none { it == null }) parts[0]!! * 60 + parts[1]!! + (if (parts[2]!! >= 30) 1 else 0)
        else if (parts.size == 2 && parts.none { it == null }) parts[0]!! * 60 + parts[1]!!
        else Regex("""\d+""").find(t)?.value?.toIntOrNull()
        return n?.takeIf { it in 1..1200 }
    }

    /**
     * All episodes. They come as {"1":[…],"2":[…]}, as a list of lists, or as one list; the season is the one the episode names, else that of the
     * group it is in. Every episode gets a number of its own in its season: watched marks are kept by season and number, and of two episodes with
     * the same number the page shows only one.
     */
    private fun episodes(root: JsonNode?): List<XtreamEpisode> {
        val all = root?.get("episodes")?.takeIf { it.isContainerNode } ?: return emptyList()
        val seasons = root.get("seasons")?.takeIf { it.isArray }
        val found = ArrayList<Pair<Int, JsonNode>>()
        // an episode is an object with an id: "id" on most panels, "stream_id" on others (a flat list of episodes may only carry stream_id)
        fun isEpisode(node: JsonNode) = node.isObject && (node.has("id") || node.has("stream_id"))
        fun group(node: JsonNode?, season: Int) {
            if (node == null) return
            if (isEpisode(node)) found += (node.text("season")?.toIntOrNull() ?: season) to node
            else if (node.isContainerNode) node.forEach { if (isEpisode(it)) found += (it.text("season")?.toIntOrNull() ?: season) to it }
        }
        if (all.isObject) all.fields().forEach { (key, node) -> group(node, key.trim().toIntOrNull() ?: 1) }
        else all.forEachIndexed { i, node -> group(node, if (node.isArray) seasons?.get(i)?.text("season_number")?.toIntOrNull() ?: (i + 1) else 1) }

        val out = ArrayList<XtreamEpisode>(found.size)
        for ((season, list) in found.groupBy({ it.first }, { it.second })) {
            val taken = HashSet<Int>()
            val numbers = list.map { e -> e.text("episode_num", "episode")?.toIntOrNull()?.takeIf { it >= 0 && taken.add(it) } }
            var next = (taken.maxOrNull() ?: 0) + 1
            list.forEachIndexed { i, e ->
                val id = e.text("id", "stream_id")?.takeIf { it.isNotEmpty() } ?: return@forEachIndexed
                val info = e.obj("info")
                val number = numbers[i] ?: next++
                out += XtreamEpisode(
                    id = id,
                    extension = extension(e.text("container_extension")),
                    season = season,
                    number = number,
                    name = episodeName(e.text("title", "name"), number),
                    picture = info?.picture("movie_image", "cover_big", "still_path"),
                    plot = info?.text("plot", "overview", "description"),
                    date = info?.text("releasedate", "release_date", "air_date", "releaseDate"),
                    minutes = minutes(info),
                    rating = info?.text("rating")?.toDoubleOrNull()?.takeIf { it > 0 && it <= 10 },
                )
            }
        }
        return out.sortedWith(compareBy({ it.season }, { it.number }))
    }

    private val numbered = Regex("""^.*?\bS\d{1,3}\s*[._ -]?\s*E\d{1,4}\b[\s.:_–-]*""", RegexOption.IGNORE_CASE)
    private val onlyNumber = Regex("""^(?:episode|ep\.?|e)?\s*\d+$""", RegexOption.IGNORE_CASE)

    /** "Dark - S01E02 - Lies" -> "Lies"; nothing but a number ("Episode 2", "2"): null, the page writes "Episode 2" itself (the [number] is kept for callers that label it) */
    internal fun episodeName(title: String?, number: Int): String? {
        val t = title?.replace(numbered, "")?.trim() ?: return null
        if (t.isEmpty() || onlyNumber.matches(t)) return null
        return t
    }
}
