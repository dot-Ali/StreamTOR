package com.app.streamer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.app.streamer.data.CatalogItem
import com.app.streamer.data.Episode
import com.app.streamer.data.MediaMeta
import com.app.streamer.data.StreamSource
import com.app.streamer.data.bestStreams
import com.app.streamer.data.episodeStreams

/**
 * Details screen for one title.
 *
 * Movies show one button per quality. Series show season tabs and an episode
 * list; each episode has one button per matching magnet.
 */
@Composable
fun DetailsScreen(
    item: CatalogItem,
    meta: MediaMeta?,
    onBack: () -> Unit,
    onPlay: (magnet: String, season: Int, episode: Int, isSeasonPack: Boolean, title: String) -> Unit,
) {
    BackHandler(onBack = onBack)

    val title = meta?.name ?: item.imdbId
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Background)
            .padding(horizontal = 32.dp, vertical = 24.dp),
    ) {
        Header(item, meta, title)
        Spacer(Modifier.height(20.dp))

        if (item.type == "series") {
            SeriesContent(item, meta, title, onPlay)
        } else {
            MovieContent(item, title, onPlay)
        }
    }
}

@Composable
private fun Header(item: CatalogItem, meta: MediaMeta?, title: String) {
    val context = LocalContext.current
    Row {
        Box(
            modifier = Modifier
                .size(130.dp, 195.dp)
                .background(Surface, RoundedCornerShape(4.dp)),
        ) {
            AsyncImage(
                model = ImageRequest.Builder(context)
                    .data(meta?.poster)
                    .size(260, 390)
                    .build(),
                contentDescription = title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Spacer(Modifier.width(24.dp))
        Column(modifier = Modifier.width(760.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineMedium,
                color = TextPrimary,
                fontWeight = FontWeight.Bold,
            )
            val facts = buildList {
                meta?.year?.takeIf { it.isNotBlank() }?.let { add(it) }
                meta?.rating?.takeIf { it.isNotBlank() }?.let { add("IMDb $it") }
                add(if (item.type == "series") "TV Series" else "Movie")
                add("${item.streams.size} torrent(s)")
            }
            Text(facts.joinToString("  ·  "), color = TextSecondary)
            Spacer(Modifier.height(10.dp))
            Text(
                text = meta?.description?.takeIf { it.isNotBlank() } ?: "No description yet.",
                color = TextPrimary,
                maxLines = 5,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun MovieContent(
    item: CatalogItem,
    title: String,
    onPlay: (String, Int, Int, Boolean, String) -> Unit,
) {
    val streams = remember(item) { item.bestStreams() }
    if (streams.isEmpty()) {
        Text("No torrent for this title.", color = TextSecondary)
        return
    }
    Column {
        Text("Play", style = MaterialTheme.typography.titleMedium, color = TextPrimary)
        Spacer(Modifier.height(8.dp))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            streams.forEach { stream ->
                FocusButton("Play ${stream.label}") {
                    onPlay(stream.magnet, 0, 0, false, title)
                }
            }
        }
    }
}

@Composable
private fun SeriesContent(
    item: CatalogItem,
    meta: MediaMeta?,
    title: String,
    onPlay: (String, Int, Int, Boolean, String) -> Unit,
) {
    val seasons = remember(item, meta) {
        (meta?.episodes?.map { it.season }.orEmpty() + item.streams.mapNotNull { it.season })
            .filter { it > 0 }
            .distinct()
            .sorted()
    }
    var season by remember(item) { mutableStateOf(seasons.firstOrNull() ?: 1) }
    LaunchedEffect(seasons) {
        if (season !in seasons) season = seasons.firstOrNull() ?: season
    }

    if (seasons.isEmpty()) {
        Text("No season or episode data for this title.", color = TextSecondary)
        return
    }

    Column {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(seasons) { value ->
                SeasonTab("Season $value", value == season) { season = value }
            }
        }
        Spacer(Modifier.height(16.dp))

        val episodes = remember(item, meta, season) { episodesOf(item, meta, season) }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(episodes, key = { it.episode }) { episode ->
                EpisodeRow(item, episode, title, onPlay)
            }
        }
    }
}

private fun episodesOf(item: CatalogItem, meta: MediaMeta?, season: Int): List<Episode> {
    val fromMeta = meta?.episodes?.filter { it.season == season }.orEmpty()
    if (fromMeta.isNotEmpty()) return fromMeta.sortedBy { it.episode }

    return item.streams
        .filter { it.season == season }
        .mapNotNull { it.episode }
        .distinct()
        .sorted()
        .map { Episode(season, it, "Episode $it") }
}

@Composable
private fun SeasonTab(text: String, selected: Boolean, onSelect: () -> Unit) {
    FocusButton(
        text = text,
        modifier = if (selected) {
            Modifier.border(2.dp, Accent, RoundedCornerShape(4.dp))
        } else {
            Modifier
        },
    ) { onSelect() }
}

@Composable
private fun EpisodeRow(
    item: CatalogItem,
    episode: Episode,
    title: String,
    onPlay: (String, Int, Int, Boolean, String) -> Unit,
) {
    val candidates = remember(item, episode) {
        item.episodeStreams(episode.season, episode.episode)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
    ) {
        Text(
            text = "E%02d  %s".format(episode.episode, episode.name),
            color = TextPrimary,
        )
        Spacer(Modifier.height(6.dp))
        if (candidates.isEmpty()) {
            Text("No torrent for this episode.", color = TextSecondary)
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                candidates.forEach { stream ->
                    FocusButton(labelOf(stream)) {
                        onPlay(
                            stream.magnet,
                            episode.season,
                            episode.episode,
                            stream.isSeasonPack,
                            "%s S%02dE%02d".format(title, episode.season, episode.episode),
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(Color(0xFF242424)),
        )
    }
}

private fun labelOf(stream: StreamSource): String =
    if (stream.isSeasonPack) "${stream.label} (pack)" else stream.label
