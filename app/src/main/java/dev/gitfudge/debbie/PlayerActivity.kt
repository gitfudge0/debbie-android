package dev.gitfudge.debbie

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerView
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.util.Locale
import javax.inject.Inject

private const val EXTRA_REQUEST = "request"
private const val SAVE_INTERVAL_MS = 5_000L

data class PlayerProblem(val message: String, val canContinue: Boolean = false)

data class PlayerState(
    // Null until the saved position is known, so playback never starts at the wrong spot.
    val source: StreamLink? = null,
    val converted: Boolean = false,
    val converting: Boolean = false,
    val problem: PlayerProblem? = null,
)

@HiltViewModel
class PlayerViewModel @Inject constructor(
    private val repository: DebbieRepository,
    private val progress: PlaybackProgressRepository,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {
    val request: PlaybackRequest = Json.decodeFromString(checkNotNull(savedStateHandle.get<String>(EXTRA_REQUEST)))
    val state = MutableStateFlow(PlayerState())
    val canConvert = request.sourceId != null
    var positionMs = 0L
        private set

    init {
        viewModelScope.launch {
            positionMs = progress.positionFor(request.key)
            state.update { it.copy(source = StreamLink(request.url, request.contentType)) }
        }
    }

    fun savePosition(positionMs: Long, durationMs: Long) {
        this.positionMs = if (isFinished(positionMs, durationMs)) 0L else positionMs
        progress.save(
            PlaybackProgress(request.key, request.title, positionMs, durationMs, System.currentTimeMillis(), request.torrentId, request.fileId),
        )
    }

    fun report(problem: PlayerProblem?) = state.update { it.copy(problem = problem) }

    // Swap the original file for Real-Debrid's transcoded copy, whose codecs every phone plays.
    fun useConverted() = viewModelScope.launch {
        val id = request.sourceId ?: return@launch
        state.update { it.copy(converting = true) }
        val link = try {
            repository.streamLink(id, preferHls = true)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        state.update {
            if (link == null) {
                it.copy(converting = false, problem = PlayerProblem("Real-Debrid has no converted version of this file."))
            } else {
                it.copy(source = link, converted = true, converting = false, problem = null)
            }
        }
    }
}

@AndroidEntryPoint
class PlayerActivity : FragmentActivity() {
    private val vm: PlayerViewModel by viewModels()
    private var player by mutableStateOf<ExoPlayer?>(null)
    private var playbackJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        setContent {
            DebbieTheme(darkTheme = true) {
                val state by vm.state.collectAsState()
                PlayerScreen(
                    title = vm.request.title,
                    url = vm.request.url,
                    player = player,
                    state = state,
                    canConvert = vm.canConvert && !state.converted,
                    onBack = ::finish,
                    onRetry = {
                        vm.report(null)
                        player?.prepare()
                        player?.play()
                    },
                    onConvert = { vm.useConverted() },
                    onOpenElsewhere = { openInPlayer(this, vm.request.url, vm.request.contentType) },
                    onContinue = {
                        vm.report(null)
                        player?.play()
                    },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val exoPlayer = createPlayer()
        player = exoPlayer
        playbackJob = lifecycleScope.launch {
            launch {
                var loaded: StreamLink? = null
                vm.state.collect { state ->
                    val source = state.source
                    if (source != null && source != loaded) {
                        loaded = source
                        exoPlayer.setMediaItem(mediaItem(source, vm.request.subtitles), vm.positionMs)
                        exoPlayer.prepare()
                        exoPlayer.play()
                    }
                }
            }
            while (true) {
                delay(SAVE_INTERVAL_MS)
                if (exoPlayer.isPlaying) savePosition(exoPlayer)
            }
        }
    }

    override fun onStop() {
        playbackJob?.cancel()
        player?.let {
            savePosition(it)
            it.release()
        }
        player = null
        super.onStop()
    }

    // A live transcode can't be seeked and always starts at zero; saving that position
    // would overwrite how far the user really got.
    private fun savePosition(player: Player) {
        val duration = player.duration
        if (duration == C.TIME_UNSET || !player.isCurrentMediaItemSeekable) return
        vm.savePosition(player.currentPosition, duration)
    }

    private fun createPlayer(): ExoPlayer = ExoPlayer.Builder(this)
        .setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
            true,
        )
        .setHandleAudioBecomingNoisy(true)
        .build()
        .apply {
            trackSelectionParameters = trackSelectionParameters.buildUpon()
                .setPreferredTextLanguage(Locale.getDefault().language)
                .build()
            addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    vm.report(PlayerProblem(playbackErrorMessage(error.errorCode)))
                }

                override fun onTracksChanged(tracks: Tracks) {
                    val problem = unsupportedTrackProblem(tracks) ?: return
                    pause()
                    vm.report(problem)
                }
            })
        }

    companion object {
        fun intent(context: Context, request: PlaybackRequest): Intent =
            Intent(context, PlayerActivity::class.java)
                .putExtra(EXTRA_REQUEST, Json.encodeToString(PlaybackRequest.serializer(), request))
    }
}

private fun mediaItem(source: StreamLink, subtitles: List<SubtitleSource>): MediaItem = MediaItem.Builder()
    .setUri(source.url)
    // Other containers are recognised from their contents, which is safer than the reported type.
    .setMimeType(source.contentType.takeIf { it == HLS_CONTENT_TYPE })
    .setSubtitleConfigurations(
        subtitles.map {
            MediaItem.SubtitleConfiguration.Builder(Uri.parse(it.url))
                .setMimeType(it.mimeType)
                .setLanguage(it.language)
                .setLabel(it.label)
                .build()
        },
    )
    .build()

private fun unsupportedTrackProblem(tracks: Tracks): PlayerProblem? {
    fun unsupported(type: Int) = tracks.containsType(type) && !tracks.isTypeSupported(type)
    return when {
        unsupported(C.TRACK_TYPE_VIDEO) -> PlayerProblem("This phone can't show this video format.")
        unsupported(C.TRACK_TYPE_AUDIO) -> PlayerProblem("This phone can't play this file's audio format.", canContinue = true)
        else -> null
    }
}

fun playbackErrorMessage(errorCode: Int): String = when (errorCode) {
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
    -> "No connection. Check your network and try again."
    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
    PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
    -> "Real-Debrid refused this link. Go back and generate the links again."
    in 3000..4999 -> "This phone can't play this file format."
    else -> "Playback failed."
}

@OptIn(UnstableApi::class)
@Composable
private fun PlayerScreen(
    title: String,
    url: String,
    player: Player?,
    state: PlayerState,
    canConvert: Boolean,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onConvert: () -> Unit,
    onOpenElsewhere: () -> Unit,
    onContinue: () -> Unit,
) {
    var controlsVisible by remember { mutableStateOf(true) }
    val previewer = remember(url) { SeekPreviewer(url) }
    DisposableEffect(previewer) { onDispose { previewer.release() } }
    val problem = state.problem
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { context ->
                PlayerView(context).apply {
                    setShowSubtitleButton(true)
                    setShowNextButton(false)
                    setShowPreviousButton(false)
                    setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                    setControllerVisibilityListener(
                        PlayerView.ControllerVisibilityListener { controlsVisible = it == View.VISIBLE },
                    )
                    findViewById<DefaultTimeBar>(androidx.media3.ui.R.id.exo_progress)
                        ?.showPreviews(
                            previewer,
                            durationMs = { this.player?.duration ?: 0L },
                            // The picture can cover the play and skip buttons, so they step aside.
                            onDragging = { dragging ->
                                findViewById<View>(androidx.media3.ui.R.id.exo_center_controls)?.visibility = if (dragging) View.INVISIBLE else View.VISIBLE
                            },
                        )
                }
            },
            update = {
                it.player = player
                it.useController = problem == null
            },
            modifier = Modifier.fillMaxSize(),
        )
        if (controlsVisible || problem != null) {
            Row(
                Modifier.fillMaxWidth().background(Color.Black.copy(alpha = .6f)).padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back", tint = Color.White) }
                Text(title, color = Color.White, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        SeekPreviewOverlay(previewer)
        if (problem != null) {
            Box(Modifier.align(Alignment.Center).widthIn(max = 420.dp).padding(top = 48.dp)) {
                DebbieCard {
                    Text(problem.message, fontWeight = FontWeight.Bold)
                    if (canConvert) {
                        DebbieButton(
                            if (state.converting) "Preparing" else "Play converted version",
                            onConvert,
                            Modifier.fillMaxWidth(),
                            enabled = !state.converting,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (problem.canContinue) {
                            DebbieOutlinedButton("Play without sound", onContinue, Modifier.weight(1f))
                        } else {
                            DebbieOutlinedButton("Try again", onRetry, Modifier.weight(1f))
                        }
                        DebbieOutlinedButton("Other app", onOpenElsewhere, Modifier.weight(1f))
                    }
                }
            }
        }
    }
}
