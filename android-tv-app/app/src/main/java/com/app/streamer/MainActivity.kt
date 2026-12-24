package com.app.streamer

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.app.streamer.data.Catalog
import com.app.streamer.data.CatalogItem
import com.app.streamer.data.CatalogRepository
import com.app.streamer.data.MediaMeta
import com.app.streamer.ui.DetailsScreen
import com.app.streamer.ui.HomeScreen
import com.app.streamer.ui.PlayerActivity
import com.app.streamer.ui.StreamTorTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            StreamTorTheme {
                StreamTorRoot()
            }
        }
    }
}

/**
 * Two screens: the browse grid and one details page.
 * Metadata loads in small chunks, so the posters fill in slowly on a slow TV
 * without blocking the UI.
 */
@Composable
private fun StreamTorRoot() {
    val context = LocalContext.current
    var catalog by remember { mutableStateOf<Catalog?>(null) }
    var metas by remember { mutableStateOf<Map<String, MediaMeta>>(emptyMap()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<CatalogItem?>(null) }

    LaunchedEffect(Unit) {
        try {
            catalog = CatalogRepository.loadCatalog(context)
        } catch (failure: Throwable) {
            error = failure.message ?: "cannot load catalog.json"
        }
        loading = false
    }

    LaunchedEffect(catalog) {
        val items = catalog?.items ?: return@LaunchedEffect
        items.chunked(8).forEach { chunk ->
            val loaded = coroutineScope {
                chunk.map { item ->
                    async(Dispatchers.IO) {
                        item.imdbId to CatalogRepository.loadMeta(item.imdbId, item.type)
                    }
                }.awaitAll()
            }
            val found = loaded.mapNotNull { (id, meta) -> meta?.let { id to it } }.toMap()
            if (found.isNotEmpty()) metas = metas + found
        }
    }

    val openItem = selected
    if (openItem == null) {
        HomeScreen(
            movies = catalog?.movies.orEmpty(),
            series = catalog?.series.orEmpty(),
            metas = metas,
            loading = loading,
            error = error,
            onOpen = { selected = it },
        )
    } else {
        DetailsScreen(
            item = openItem,
            meta = metas[openItem.imdbId],
            onBack = { selected = null },
            onPlay = { magnet, season, episode, isPack, title ->
                context.startActivity(
                    PlayerActivity.intent(context, magnet, title, season, episode, isPack),
                )
            },
        )
    }
}
