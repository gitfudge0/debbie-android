package dev.gitfudge.debbie

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.util.LruCache
import androidx.annotation.OptIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.TimeBar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

private const val PREVIEW_WIDTH_PX = 480
private const val PREVIEW_CACHE_BYTES = 32 * 1024 * 1024
private const val HOLD_STILL_MS = 250L

data class SeekPreview(
    val positionMs: Long,
    // Where the finger is on the seek bar and where the bar starts, in window pixels.
    val centerX: Int,
    val barTop: Int,
    // Null while it loads. An older picture from elsewhere in the video would mislead.
    val frame: Bitmap? = null,
    val hasPictures: Boolean = true,
)

// Reads still frames from the video next to playback. Only runs while the user drags the
// seek bar, so a video that is just being watched costs no extra data.
class SeekPreviewer(private val url: String) {
    // One thread, because the retriever can only do one thing at a time.
    private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val frames = object : LruCache<Long, Bitmap>(PREVIEW_CACHE_BYTES) {
        override fun sizeOf(key: Long, value: Bitmap) = value.byteCount
    }
    private var retriever: MediaMetadataRetriever? = null
    @Volatile
    private var unavailable = false

    private data class Target(val positionMs: Long, val durationMs: Long)

    private val target = MutableStateFlow<Target?>(null)
    private val _preview = MutableStateFlow<SeekPreview?>(null)
    val preview: StateFlow<SeekPreview?> = _preview

    init {
        scope.launch {
            // While a frame loads, newer positions replace each other and only the last one is read.
            target.filterNotNull().collectLatest { (positionMs, durationMs) ->
                val step = previewStepMs(durationMs)
                show(positionMs / step * step, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                // Look closer once the finger rests. This is slower, and some Android versions
                // still answer with the nearest keyframe.
                delay(HOLD_STILL_MS)
                show(positionMs / 1000 * 1000, MediaMetadataRetriever.OPTION_CLOSEST)
            }
        }
    }

    fun move(positionMs: Long, durationMs: Long, centerX: Int, barTop: Int) {
        val nearest = nearestFrame(frames.snapshot().keys, positionMs, previewStepMs(durationMs))?.let { frames.get(it) }
        _preview.value = SeekPreview(positionMs, centerX, barTop, nearest, hasPictures = !unavailable)
        target.value = Target(positionMs, durationMs)
    }

    fun stop() {
        target.value = null
        _preview.value = null
    }

    // The retriever may be in the middle of a read, so it is closed on its own thread.
    fun release() {
        stop()
        scope.cancel()
        dispatcher.executor.execute { runCatching { retriever?.release() } }
        dispatcher.close()
    }

    private fun show(positionMs: Long, option: Int) {
        val frame = frames.get(positionMs) ?: read(positionMs, option)?.also { frames.put(positionMs, it) } ?: return
        _preview.update { it?.copy(frame = frame) }
    }

    // Some files can be played but not read this way. The preview then shows only the time.
    private fun read(positionMs: Long, option: Int): Bitmap? {
        if (unavailable) return null
        val source = retriever ?: try {
            MediaMetadataRetriever().also {
                retriever = it
                it.setDataSource(url, emptyMap())
            }
        } catch (_: RuntimeException) {
            unavailable = true
            _preview.update { it?.copy(hasPictures = false) }
            return null
        }
        return try {
            source.getFrameAtTime(positionMs * 1000, option)?.let { frame ->
                val height = (frame.height * PREVIEW_WIDTH_PX.toFloat() / frame.width).roundToInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(frame, PREVIEW_WIDTH_PX, height, true)
            }
        } catch (_: RuntimeException) {
            null
        }
    }
}

// Coarse enough that dragging across a whole film reads a limited number of frames.
fun previewStepMs(durationMs: Long): Long = (durationMs / 150).coerceIn(2_000L, 30_000L)

fun nearestFrame(frames: Set<Long>, positionMs: Long, stepMs: Long): Long? =
    frames.minByOrNull { abs(it - positionMs) }?.takeIf { abs(it - positionMs) <= stepMs * 2 }

fun fmtPosition(positionMs: Long): String {
    val seconds = positionMs.coerceAtLeast(0) / 1000
    val (hours, minutes) = seconds / 3600 to seconds / 60 % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(Locale.US, hours, minutes, seconds % 60)
    } else {
        "%d:%02d".format(Locale.US, minutes, seconds % 60)
    }
}

@OptIn(UnstableApi::class)
fun DefaultTimeBar.showPreviews(previewer: SeekPreviewer, durationMs: () -> Long, onDragging: (Boolean) -> Unit) {
    addListener(object : TimeBar.OnScrubListener {
        override fun onScrubStart(timeBar: TimeBar, position: Long) {
            onDragging(true)
            move(position)
        }

        override fun onScrubMove(timeBar: TimeBar, position: Long) = move(position)

        override fun onScrubStop(timeBar: TimeBar, position: Long, canceled: Boolean) {
            onDragging(false)
            previewer.stop()
        }

        private fun move(position: Long) {
            val duration = durationMs()
            if (duration <= 0) return
            val location = IntArray(2).also { getLocationInWindow(it) }
            val x = location[0] + paddingLeft + (width - paddingLeft - paddingRight) * position.toFloat() / duration
            previewer.move(position, duration, x.roundToInt(), location[1])
        }
    })
}

// Fills the player and places the picture above the finger, kept inside the screen.
@Composable
fun SeekPreviewOverlay(previewer: SeekPreviewer) {
    val current by previewer.preview.collectAsStateWithLifecycle()
    val preview = current ?: return
    Column(
        Modifier
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
                val margin = 12.dp.roundToPx()
                layout(constraints.maxWidth, constraints.maxHeight) {
                    val maxX = (constraints.maxWidth - placeable.width - margin).coerceAtLeast(margin)
                    placeable.place((preview.centerX - placeable.width / 2).coerceIn(margin, maxX), (preview.barTop - placeable.height).coerceAtLeast(0))
                }
            }
            .width(208.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        PreviewLabel("Swipe up for precise seeking")
        if (preview.hasPictures) {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(CardShape).background(Color.Black).border(2.dp, Color.White, CardShape)) {
                preview.frame?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize()) }
            }
        }
        PreviewLabel(fmtPosition(preview.positionMs))
    }
}

@Composable
private fun PreviewLabel(text: String) {
    Text(
        text,
        Modifier.background(Color.Black.copy(alpha = .6f), PillShape).padding(horizontal = 10.dp, vertical = 2.dp),
        color = Color.White,
        fontWeight = FontWeight.Bold,
        fontSize = 13.sp,
        maxLines = 1,
    )
}
