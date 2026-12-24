package com.app.streamer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.app.streamer.data.CatalogItem
import com.app.streamer.data.MediaMeta

/**
 * Home screen: two horizontal rows, Movies and TV Shows, like a TV launcher.
 * The focus ring is a red border, so there are no shadows or blur to render.
 */
@Composable
fun HomeScreen(
    movies: List<CatalogItem>,
    series: List<CatalogItem>,
    metas: Map<String, MediaMeta>,
    loading: Boolean,
    error: String?,
    onOpen: (CatalogItem) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Background)
            .padding(horizontal = 32.dp, vertical = 24.dp),
    ) {
        Text(
            text = "StreamTOR",
            style = MaterialTheme.typography.headlineMedium,
            color = Accent,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(20.dp))

        when {
            loading -> Text("Loading catalog...", color = TextSecondary)
            error != null -> Column {
                Text("Cannot load the catalog.", color = TextPrimary)
                Text(error, color = TextSecondary)
                Spacer(Modifier.height(12.dp))
                Text("App version ${com.app.streamer.BuildConfig.VERSION_NAME}", color = TextSecondary)
            }
            movies.isEmpty() && series.isEmpty() -> Text(
                "The catalog is empty. Run the update-catalog action first.",
                color = TextSecondary,
            )
            else -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                if (movies.isNotEmpty()) {
                    item { RowSection("Movies", movies, metas, onOpen) }
                }
                if (series.isNotEmpty()) {
                    item { RowSection("TV Shows", series, metas, onOpen) }
                }
            }
        }
    }
}

@Composable
private fun RowSection(
    title: String,
    items: List<CatalogItem>,
    metas: Map<String, MediaMeta>,
    onOpen: (CatalogItem) -> Unit,
) {
    Column {
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            color = TextPrimary,
        )
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            contentPadding = PaddingValues(vertical = 12.dp),
        ) {
            items(items, key = { it.imdbId }) { item ->
                PosterCard(item, metas[item.imdbId], onOpen)
            }
        }
    }
}

@Composable
private fun PosterCard(
    item: CatalogItem,
    meta: MediaMeta?,
    onOpen: (CatalogItem) -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val name = meta?.name ?: item.imdbId

    Column(
        modifier = Modifier
            .width(130.dp)
            .onFocusChanged { focused = it.isFocused }
            .clickable { onOpen(item) }
            .border(
                width = if (focused) 3.dp else 1.dp,
                color = if (focused) Accent else Color.Transparent,
                shape = RoundedCornerShape(6.dp),
            )
            .padding(3.dp),
    ) {
        Box(
            modifier = Modifier
                .size(124.dp, 186.dp)
                .background(Surface, RoundedCornerShape(4.dp)),
            contentAlignment = Alignment.Center,
        ) {
            AsyncImage(
                model = ImageRequest.Builder(context)
                    .data(meta?.poster)
                    .size(240, 360)
                    .build(),
                contentDescription = name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = name,
            color = if (focused) Color.White else TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}
