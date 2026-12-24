package com.app.streamer.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.app.streamer.data.EngineStats
import com.app.streamer.data.filenameMatchesEpisode
import com.app.streamer.engine.StreamEngine
import com.app.streamer.engine.StreamService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.URLDecoder
import java.util.Locale

/**
 * Plays one magnet inside the app.
 *
 * The Rust engine serves the video file over `http://127.0.0.1:<port>`, so
 * ExoPlayer reads a normal progressive HTTP stream. Season packs are inspected
 * first, and only the file of the chosen episode is downloaded.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class PlayerActivity : ComponentActivity() {

    private var leaving = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val magnet = intent.getStringExtra(EXTRA_MAGNET)
        if (magnet.isNullOrBlank()) {
            finish()
            return
        }
        val title = intent.getStringExtra(EXTRA_TITLE) ?: "StreamTOR"
        val season = intent.getIntExtra(EXTRA_SEASON, 0)
        val episode = intent.getIntExtra(EXTRA_EPISODE, 0)
        val isPack = intent.getBooleanExtra(EXTRA_IS_PACK, false)

        StreamService.start(this)
        setContent {
            StreamTorTheme {
                PlayerScreen(
                    title = title,
                    magnet = magnet,
                    season = season,
                    episode = episode,
                    isPack = isPack,
                    onExit = ::leave,
                )
            }
        }
    }

    /** Stop the torrent, clear the cache and close the screen. */
    private fun leave() {
        if (leaving) return
        leaving = true
        StreamService.stop(this)
        CoroutineScope(Dispatchers.IO).launch { StreamEngine.stop() }
        finish()
    }

    companion object {
        private const val EXTRA_MAGNET = "magnet"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_SEASON = "season"
        private const val EXTRA_EPISODE = "episode"
        private const val EXTRA_IS_PACK = "is_season_pack"

        fun intent(
            context: Context,
            magnet: String,
            title: String,
            season: Int,
            episode: Int,
            isSeasonPack: Boolean,
        ): Intent = Intent(context, PlayerActivity::class.java)
            .putExtra(EXTRA_MAGNET, magnet)
            .putExtra(EXTRA_TITLE, title)
            .putExtra(EXTRA_SEASON, season)
            .putExtra(EXTRA_EPISODE, episode)
            .putExtra(EXTRA_IS_PACK, isSeasonPack)
    }
}

private data class TrackChoice(
    val label: String,
    val group: Tracks.Group,
    val index: Int,
    val type: Int,
)

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun PlayerScreen(
    title: String,
    magnet: String,
    season: Int,
    episode: Int,
    isPack: Boolean,
    onExit: () -> Unit,
) {
    val context = LocalContext.current
    var player by remember { mutableStateOf<ExoPlayer?>(null) }
    var url by remember { mutableStateOf<String?>(null) }
    var mime by remember { mutableStateOf("video/x-matroska") }
    var error by remember { mutableStateOf<String?>(null) }
    var stats by remember { mutableStateOf(EngineStats()) }
    var panelOpen by remember { mutableStateOf(false) }
    var choices by remember { mutableStateOf<List<TrackChoice>>(emptyList()) }

    // 1. Find the episode file, then start the torrent and the local server.
    LaunchedEffect(magnet) {
        try {
            var fileIndex = 0
            var name = filenameFromMagnet(magnet) ?: title
            if (isPack && season > 0 && episode > 0) {
                val files = StreamEngine.inspect(context, magnet).filter { isVideo(it.filename) }
                val chosen = files.firstOrNull { filenameMatchesEpisode(it.filename, season, episode) }
                    ?: files.maxByOrNull { it.sizeBytes }
                    ?: throw IOException("No video file in this torrent")
                fileIndex = chosen.fileIndex
                name = chosen.filename
            }
            mime = mimeOf(name)
            url = StreamEngine.start(context, magnet, fileIndex)
        } catch (failure: Throwable) {
            error = failure.message ?: "Cannot start the stream"
        }
    }

    // 2. Poll the engine for peers and speed while the buffer fills.
    LaunchedEffect(Unit) {
        while (isActive) {
            stats = StreamEngine.stats()
            delay(1000)
        }
    }

    // 3. Build ExoPlayer when the local URL is ready.
    LaunchedEffect(url) {
        val streamUrl = url ?: return@LaunchedEffect
        val exo = ExoPlayer.Builder(context)
            .setRenderersFactory(
                DefaultRenderersFactory(context)
                    .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF),
            )
            .setLoadControl(
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(15_000, 30_000, 3_000, 5_000)
                    .build(),
            )
            .build()
        exo.addListener(object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                choices = buildChoices(tracks)
            }
        })
        exo.setMediaItem(MediaItem.Builder().setUri(streamUrl).setMimeType(mime).build())
        exo.prepare()
        exo.playWhenReady = true
        player = exo
    }

    DisposableEffect(player) {
        val current = player
        onDispose { current?.release() }
    }

    BackHandler {
        if (panelOpen) panelOpen = false else onExit()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Background),
    ) {
        player?.let { exo ->
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        useController = true
                        setBackgroundColor(android.graphics.Color.BLACK)
                    }
                },
                update = { view -> view.player = exo },
                modifier = Modifier.fillMaxSize(),
            )
        }

        if (error == null && !stats.bufferReady) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Background.copy(alpha = 0.86f)),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = Accent)
                    Spacer(Modifier.height(16.dp))
                    Text(title, color = TextPrimary, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Peers: ${stats.peers}    ${formatSpeed(stats.downloadKbps)}",
                        color = TextSecondary,
                    )
                }
            }
        }

        error?.let { message ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Background),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Playback failed", color = TextPrimary, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                    Text(message, color = TextSecondary)
                    Spacer(Modifier.height(16.dp))
                    FocusButton("Close") { onExit() }
                }
            }
        }

        if (player != null && error == null && !panelOpen) {
            FocusButton(
                text = "Audio & Subtitles",
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(24.dp),
            ) { panelOpen = true }
        }

        if (panelOpen) {
            TrackPanel(
                choices = choices,
                onSelect = { choice -> applyChoice(player, choice) },
                onSubtitlesOff = {
                    player?.let { exo ->
                        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                            .build()
                    }
                },
                onClose = { panelOpen = false },
            )
        }
    }
}

@Composable
private fun TrackPanel(
    choices: List<TrackChoice>,
    onSelect: (TrackChoice) -> Unit,
    onSubtitlesOff: () -> Unit,
    onClose: () -> Unit,
) {
    val audio = choices.filter { it.type == C.TRACK_TYPE_AUDIO }
    val subtitles = choices.filter { it.type == C.TRACK_TYPE_TEXT }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.72f)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .width(520.dp)
                .background(Surface, RoundedCornerShape(8.dp))
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text("Audio", color = TextPrimary, style = MaterialTheme.typography.titleMedium)
            if (audio.isEmpty()) {
                Text("No audio tracks listed yet.", color = TextSecondary)
            } else {
                audio.forEach { choice ->
                    FocusButton(choice.label, Modifier.fillMaxWidth()) { onSelect(choice) }
                }
            }

            Spacer(Modifier.height(10.dp))
            Text("Subtitles", color = TextPrimary, style = MaterialTheme.typography.titleMedium)
            FocusButton("Off", Modifier.fillMaxWidth()) { onSubtitlesOff() }
            subtitles.forEach { choice ->
                FocusButton(choice.label, Modifier.fillMaxWidth()) { onSelect(choice) }
            }

            Spacer(Modifier.height(14.dp))
            FocusButton("Close", Modifier.fillMaxWidth()) { onClose() }
        }
    }
}

private fun applyChoice(player: ExoPlayer?, choice: TrackChoice) {
    val exo = player ?: return
    exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
        .setOverrideForType(TrackSelectionOverride(choice.group.mediaTrackGroup, choice.index))
        .setTrackTypeDisabled(choice.type, false)
        .build()
}

private fun buildChoices(tracks: Tracks): List<TrackChoice> =
    tracks.groups
        .filter { it.type == C.TRACK_TYPE_AUDIO || it.type == C.TRACK_TYPE_TEXT }
        .flatMap { group ->
            (0 until group.length).map { index ->
                TrackChoice(
                    label = trackLabelOf(group.getTrackFormat(index), index),
                    group = group,
                    index = index,
                    type = group.type,
                )
            }
        }

private fun trackLabelOf(format: Format, index: Int): String {
    val language = format.language?.takeIf { it.isNotBlank() && it != "und" }
    val name = format.label?.takeIf { it.isNotBlank() }
        ?: language?.let { Locale.forLanguageTag(it).displayLanguage.ifBlank { it } }
    val parts = ArrayList<String>()
    if (name != null) parts.add(name)
    if (format.channelCount > 2) parts.add("${format.channelCount}ch")
    if (format.selectionFlags and C.SELECTION_FLAG_FORCED != 0) parts.add("forced")
    return parts.joinToString(" · ").ifBlank { "Track ${index + 1}" }
}

private val VIDEO_EXTENSIONS = listOf(
    ".mp4", ".m4v", ".mkv", ".avi", ".mov", ".webm", ".ts", ".mpg", ".mpeg", ".wmv", ".flv",
)

private fun isVideo(name: String): Boolean {
    val lower = name.lowercase()
    return VIDEO_EXTENSIONS.any { lower.endsWith(it) }
}

private fun mimeOf(name: String): String {
    val lower = name.lowercase()
    return when {
        lower.endsWith(".mp4") || lower.endsWith(".m4v") -> "video/mp4"
        lower.endsWith(".webm") -> "video/webm"
        lower.endsWith(".ts") -> "video/mp2t"
        lower.endsWith(".avi") -> "video/avi"
        lower.endsWith(".mov") -> "video/quicktime"
        else -> "video/x-matroska"
    }
}

private fun filenameFromMagnet(magnet: String): String? {
    val match = Regex("""[?&]dn=([^&]+)""").find(magnet) ?: return null
    return try {
        URLDecoder.decode(match.groupValues[1], "UTF-8")
    } catch (failure: IllegalArgumentException) {
        null
    }
}

private fun formatSpeed(kbps: Long): String =
    if (kbps >= 1024) "%.1f MB/s".format(kbps / 1024.0) else "$kbps KB/s"
