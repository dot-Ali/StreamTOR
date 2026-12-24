package com.app.streamer.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Cache
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Reads catalog.json from GitHub Raw and metadata from Cinemeta.
 *
 * The catalog file is copied to the app cache, so the next start is instant and
 * works with no network. Cinemeta answers are cached by OkHttp for 24 hours.
 */
object CatalogRepository {

    /**
     * Catalog written by the crawler workflow. Tried in this order, because some
     * networks block raw.githubusercontent.com. jsDelivr mirrors the same file.
     */
    val CATALOG_URLS = listOf(
        "https://raw.githubusercontent.com/dot-Ali/StreamTOR/main/admin-scraper/catalog.json",
        "https://cdn.jsdelivr.net/gh/dot-Ali/StreamTOR@main/admin-scraper/catalog.json",
    )

    private const val MOVIE_META_URL = "https://v3-cinemeta.strem.io/meta/movie/%s.json"
    private const val SERIES_META_URL = "https://v3-cinemeta.strem.io/meta/series/%s.json"
    private const val CATALOG_FILE = "catalog.json"
    private const val CATALOG_MAX_AGE_MS = 24L * 60 * 60 * 1000

    private val metaMemory = mutableMapOf<String, MediaMeta>()

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    /** Catalog with the OkHttp cache attached to the app cache folder. */
    private fun clientFor(context: Context): OkHttpClient {
        val cacheDir = File(context.cacheDir, "http_cache")
        if (!cacheDir.exists()) cacheDir.mkdirs()
        return client.newBuilder()
            .cache(Cache(cacheDir, 10L * 1024 * 1024))
            .build()
    }

    suspend fun loadCatalog(context: Context): Catalog = withContext(Dispatchers.IO) {
        val cached = File(context.cacheDir, CATALOG_FILE)
        val fresh = cached.exists() &&
            System.currentTimeMillis() - cached.lastModified() < CATALOG_MAX_AGE_MS
        if (fresh) {
            parseCatalog(cached.readText()).let { return@withContext it }
        }

        val text = try {
            fetchCatalog(clientFor(context))
        } catch (error: IOException) {
            if (cached.exists()) return@withContext parseCatalog(cached.readText())
            throw error
        }
        cached.writeText(text)
        parseCatalog(text)
    }

    suspend fun loadMeta(imdbId: String, type: String): MediaMeta? = withContext(Dispatchers.IO) {
        val key = "$type:$imdbId"
        metaMemory[key]?.let { return@withContext it }

        val url = if (type == "series") {
            SERIES_META_URL.format(imdbId)
        } else {
            MOVIE_META_URL.format(imdbId)
        }
        val text = try {
            fetchText(client, url)
        } catch (error: IOException) {
            return@withContext null
        }
        parseMeta(text, imdbId, type)?.also { metaMemory[key] = it }
    }

    /** Tries every catalog URL and reports each failure, so the TV shows why. */
    private fun fetchCatalog(client: OkHttpClient): String {
        val failures = ArrayList<String>()
        for (url in CATALOG_URLS) {
            try {
                return fetchText(client, url)
            } catch (error: IOException) {
                failures.add(error.message ?: "failed: $url")
            }
        }
        throw IOException(failures.joinToString("\n"))
    }

    private fun fetchText(client: OkHttpClient, url: String): String {
        val request = Request.Builder().url(url).header("Accept", "application/json").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} for $url")
            return response.body?.string() ?: throw IOException("empty body for $url")
        }
    }

    private fun parseCatalog(text: String): Catalog {
        val root = JSONObject(text)
        val items = root.optJSONArray("items") ?: return Catalog(emptyList())
        val list = ArrayList<CatalogItem>(items.length())
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            val streamsJson = item.optJSONArray("streams") ?: continue
            val streams = ArrayList<StreamSource>(streamsJson.length())
            for (s in 0 until streamsJson.length()) {
                val stream = streamsJson.optJSONObject(s) ?: continue
                val magnet = stream.optString("magnet")
                if (magnet.isEmpty()) continue
                streams.add(
                    StreamSource(
                        label = stream.optString("label", "Default"),
                        magnet = magnet,
                        season = if (stream.has("season") && !stream.isNull("season")) {
                            stream.optInt("season")
                        } else {
                            null
                        },
                        episode = if (stream.has("episode") && !stream.isNull("episode")) {
                            stream.optInt("episode")
                        } else {
                            null
                        },
                        isSeasonPack = stream.optBoolean("is_season_pack", false),
                    )
                )
            }
            if (streams.isEmpty()) continue
            list.add(
                CatalogItem(
                    imdbId = item.optString("imdb_id"),
                    type = item.optString("type", "movie"),
                    streams = streams,
                )
            )
        }
        return Catalog(list)
    }

    private fun parseMeta(text: String, imdbId: String, type: String): MediaMeta? {
        val meta = JSONObject(text).optJSONObject("meta") ?: return null
        val videos = meta.optJSONArray("videos")
        val episodes = ArrayList<Episode>()
        if (videos != null) {
            for (index in 0 until videos.length()) {
                val video = videos.optJSONObject(index) ?: continue
                val season = video.optInt("season", 0)
                val episode = video.optInt("episode", 0)
                if (season <= 0) continue
                episodes.add(
                    Episode(
                        season = season,
                        episode = episode,
                        name = video.optString("name", "Episode $episode"),
                    )
                )
            }
        }
        return MediaMeta(
            imdbId = imdbId,
            type = meta.optString("type", type),
            name = meta.optString("name", imdbId),
            year = meta.optString("releaseInfo", ""),
            description = meta.optString("description", ""),
            poster = meta.optString("poster", ""),
            rating = meta.optString("imdbRating", ""),
            episodes = episodes,
        )
    }
}
