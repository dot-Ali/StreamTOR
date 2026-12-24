package com.app.streamer.data

/** One playable torrent inside a catalog item. */
data class StreamSource(
    val label: String,
    val magnet: String,
    val season: Int? = null,
    val episode: Int? = null,
    val isSeasonPack: Boolean = false,
)

/** One IMDb title from catalog.json. */
data class CatalogItem(
    val imdbId: String,
    val type: String,
    val streams: List<StreamSource>,
)

data class Catalog(val items: List<CatalogItem>) {
    fun find(imdbId: String): CatalogItem? = items.firstOrNull { it.imdbId == imdbId }

    val movies: List<CatalogItem> get() = items.filter { it.type == "movie" }
    val series: List<CatalogItem> get() = items.filter { it.type == "series" }
}

/** One episode from the Cinemeta `videos` list. */
data class Episode(val season: Int, val episode: Int, val name: String)

/** Metadata from Cinemeta. */
data class MediaMeta(
    val imdbId: String,
    val type: String,
    val name: String,
    val year: String,
    val description: String,
    val poster: String,
    val rating: String,
    val episodes: List<Episode>,
)

/** One video file inside a torrent, returned by the Rust engine. */
data class TorrentFile(val fileIndex: Int, val filename: String, val sizeBytes: Long)

/** Live engine numbers shown in the loading overlay. */
data class EngineStats(
    val peers: Int = 0,
    val downloadKbps: Long = 0,
    val bufferReady: Boolean = false,
)

fun qualityRank(label: String): Int = when {
    label.contains("2160p", true) -> 4
    label.contains("1080p", true) -> 3
    label.contains("720p", true) -> 2
    label.contains("480p", true) -> 1
    else -> 0
}

/** Movie streams, best quality first. */
fun CatalogItem.bestStreams(): List<StreamSource> =
    streams.sortedByDescending { qualityRank(it.label) }

/**
 * Streams that can play one episode, best first.
 * Single-episode torrents come before season packs.
 */
fun CatalogItem.episodeStreams(season: Int, episode: Int): List<StreamSource> {
    val singles = streams.filter { it.season == season && it.episode == episode && !it.isSeasonPack }
    val packs = streams.filter { it.season == season && it.isSeasonPack }
    return (singles.sortedByDescending { qualityRank(it.label) } +
        packs.sortedByDescending { qualityRank(it.label) })
}

/** True when this string looks like the wanted episode ("S01E02", "1x02", "E02"). */
fun filenameMatchesEpisode(filename: String, season: Int, episode: Int): Boolean {
    val upper = filename.uppercase()
    val padded = "S%02dE%02d".format(season, episode)
    if (upper.contains(padded)) return true
    if (upper.contains("%dx%02d".format(season, episode))) return true
    if (upper.contains("S%02d".format(season))) {
        val pattern = Regex("""(?:^|[^A-Z0-9])E(\d{1,3})(?:[^0-9]|$)""")
        val match = pattern.find(upper) ?: return false
        return match.groupValues[1].toIntOrNull() == episode
    }
    return false
}
