package com.lagradost.desktop.iptv

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newLiveStreamLoadResponse
import com.lagradost.cloudstream3.ui.player.RepoLinkGenerator
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.buildResultEpisode
import com.lagradost.cloudstream3.ui.result.getId

/**
 * Changing channel while a live channel of an IPTV login plays (TV's channel up/down and the episode list of the player). Only the live source of
 * the same playlist is ever used: the channels are that playlist's live channels (Xtream or M3U, all of them, not only the first page of thirty),
 * and each channel's data is the one the live source builds. A film or series source, or a channel of another playlist, never gives a list.
 */
internal object IptvLiveChannels {
    /** One channel of the list: the channel, its page address, the data the live source plays, and its episode for the player */
    class Item(val channel: IptvChannel, val url: String, val data: String, val episode: ResultEpisode)

    /** The channels of one live IPTV source, the one playing at [current] */
    class Listing(val source: String, val playlistId: String, val items: List<Item>, override val current: Int) : LiveChannelQueue {
        override val size: Int get() = items.size
        override fun at(index: Int) = Listing(source, playlistId, items, index)
        override fun episode(index: Int): ResultEpisode = items[index].episode
        override suspend fun tune(): RepoLinkGenerator? =
            page(this, current)?.let { RepoLinkGenerator(listOf(episode(current)), page = it) }
    }

    private fun liveApi(name: String, playlistId: String? = null): IptvApi? {
        val api = runCatching { APIHolder.getApiFromNameNull(name) }.getOrNull() as? IptvApi ?: return null
        if (api.section != IptvSection.Live) return null
        if (playlistId != null && api.playlistId != playlistId) return null
        return api
    }

    /** Whether [response] is the page of a live channel of an IPTV login (cheap enough to ask before loading the channels) */
    fun isLiveChannel(response: LoadResponse?): Boolean = response != null && liveApi(response.apiName) != null

    /**
     * The live channels of the IPTV source [response] belongs to, with the one [response] is about as the current. Null when [response] is not a
     * live channel of an IPTV login: another provider, a film/series source, an address of another playlist, or a channel not in its list.
     */
    suspend fun of(response: LoadResponse?): Listing? {
        response ?: return null
        val api = liveApi(response.apiName) ?: return null
        val p = IptvPlaylists.find(api.playlistId) ?: return null
        val channels = runCatching { Channels.of(p) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        // an internal address has to name this very playlist and be a live one; the page address is what the channel was opened as
        val address = IptvAddress.parse(response.url)
        if (address != null && (address.kind != IptvAddress.LIVE || address.playlist != p.id)) return null
        val current = channels.indexOfFirst { it.url == response.url }
        if (current < 0) return null
        val titleId = runCatching { response.getId() }.getOrDefault(0)
        val items = channels.mapIndexed { i, c ->
            // Xtream plays through the internal address (the real one is made with today's login only when played); an M3U channel plays its own URL
            val data = if (p.xtream) c.url else c.toJson()
            // the episode number is only for the player's list; the live picture never depends on it, and the id keeps each channel apart
            val episode = buildResultEpisode(
                headerName = c.name, name = c.name, poster = c.logo, episode = i + 1, seasonIndex = null, season = null, data = data,
                apiName = api.name, id = "${api.name}|${c.url}".hashCode(), index = i, tvType = TvType.Live, parentId = titleId,
            )
            Item(c, c.url, data, episode)
        }
        return Listing(api.name, p.id, items, current)
    }

    /** A page for the channel at [index] (its name, logo, group and live address), built here without asking the provider anything */
    suspend fun page(listing: Listing, index: Int): LoadResponse? {
        val item = listing.items.getOrNull(index) ?: return null
        val api = liveApi(listing.source, listing.playlistId) ?: return null
        return with(api) {
            newLiveStreamLoadResponse(item.channel.name, item.url, item.data) {
                posterUrl = item.channel.logo
                tags = listOfNotNull(item.channel.group.takeIf { it.isNotBlank() })
            }
        }
    }
}
