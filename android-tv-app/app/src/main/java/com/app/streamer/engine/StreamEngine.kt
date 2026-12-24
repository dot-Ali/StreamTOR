package com.app.streamer.engine

import android.content.Context
import com.app.streamer.data.EngineStats
import com.app.streamer.data.TorrentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * Thin coroutine layer around [RustBridge].
 *
 * Only one torrent is active at a time; the native side enforces that and
 * deletes the old cache before it starts a new torrent.
 */
object StreamEngine {

    private val mutex = Mutex()
    private var initialized = false

    /** Start the Rust engine once. Returns "" on success, or an error message. */
    suspend fun init(context: Context): String = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (initialized) return@withLock ""
            val dir = File(context.cacheDir, "torrent_cache")
            if (!dir.exists()) dir.mkdirs()
            val error = try {
                RustBridge.initEngine(dir.absolutePath)
            } catch (error: Throwable) {
                "cannot load rust_engine: ${error.message}"
            }
            if (error.isEmpty()) initialized = true
            error
        }
    }

    /** Video files inside a torrent: used to find the episode in a season pack. */
    suspend fun inspect(context: Context, magnet: String): List<TorrentFile> =
        withContext(Dispatchers.IO) {
            val initError = init(context)
            if (initError.isNotEmpty()) throw IOException(initError)

            mutex.withLock {
                val raw = RustBridge.inspectTorrentFiles(magnet).trim()
                if (raw.startsWith("[")) {
                    val array = JSONArray(raw)
                    val files = ArrayList<TorrentFile>(array.length())
                    for (index in 0 until array.length()) {
                        val file = array.optJSONObject(index) ?: continue
                        files.add(
                            TorrentFile(
                                fileIndex = file.optInt("file_index"),
                                filename = file.optString("filename"),
                                sizeBytes = file.optLong("size_bytes"),
                            )
                        )
                    }
                    files
                } else {
                    throw IOException(errorOf(raw))
                }
            }
        }

    /** Start playback and return the local http URL for ExoPlayer. */
    suspend fun start(context: Context, magnet: String, fileIndex: Int): String =
        withContext(Dispatchers.IO) {
            val initError = init(context)
            if (initError.isNotEmpty()) throw IOException(initError)

            mutex.withLock {
                val raw = RustBridge.startStream(magnet, fileIndex).trim()
                if (raw.startsWith("http://")) raw else throw IOException(raw.ifEmpty { "engine returned no URL" })
            }
        }

    suspend fun stats(): EngineStats = withContext(Dispatchers.IO) {
        mutex.withLock {
            val raw = try {
                RustBridge.getStreamStats()
            } catch (error: Throwable) {
                return@withLock EngineStats()
            }
            val json = try {
                JSONObject(raw)
            } catch (error: Exception) {
                return@withLock EngineStats()
            }
            EngineStats(
                peers = json.optInt("peers", 0),
                downloadKbps = json.optLong("download_kbps", 0),
                bufferReady = json.optBoolean("buffer_ready", false),
            )
        }
    }

    /** Stop the torrent and delete the cached bytes. */
    suspend fun stop() = withContext(Dispatchers.IO) {
        if (!initialized) return@withContext
        mutex.withLock {
            try {
                RustBridge.stopStream()
            } catch (error: Throwable) {
                // Nothing to do: the process is going away anyway.
            }
        }
    }

    private fun errorOf(raw: String): String = try {
        JSONObject(raw).optString("error", raw)
    } catch (error: Exception) {
        raw.ifEmpty { "engine error" }
    }
}
