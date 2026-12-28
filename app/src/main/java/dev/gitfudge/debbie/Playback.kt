package dev.gitfudge.debbie

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

private val Context.playbackStore: DataStore<Preferences> by preferencesDataStore("playback")

private const val MAX_PROGRESS_ENTRIES = 200
private const val MIN_RESUME_MS = 10_000L
private const val FINISHED_FRACTION = 0.95

@Serializable
data class SubtitleSource(val url: String, val label: String, val mimeType: String, val language: String? = null)

@Serializable
data class PlaybackRequest(
    // Stable across sessions: direct URLs are regenerated, the hoster link is not.
    val key: String,
    val title: String,
    val url: String,
    val contentType: String,
    val sourceId: String? = null,
    val subtitles: List<SubtitleSource> = emptyList(),
    // Where the file lives in the library. Null when it was played from a bare link.
    val torrentId: String? = null,
    val fileId: Int? = null,
)

@Serializable
data class PlaybackProgress(
    val key: String,
    val title: String,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long,
    val torrentId: String? = null,
    val fileId: Int? = null,
)

fun playbackRequest(download: RealDebridDownload, media: CastableMedia, siblings: List<RealDebridDownload>) = PlaybackRequest(
    key = "${download.link}#${download.filename}",
    title = media.title,
    url = media.url,
    contentType = media.contentType,
    sourceId = media.sourceId,
    subtitles = subtitlesFor(download, siblings),
)

// With a single video every subtitle file belongs to it. In a season pack only files
// named after the episode do, so episode 2 never offers the subtitles of episode 1.
fun subtitlesFor(video: RealDebridDownload, siblings: List<RealDebridDownload>): List<SubtitleSource> {
    val videoCount = siblings.filter { it.asCastableMedia()?.kind == CastMediaKind.Video }.distinctBy { it.link }.size
    return siblings.mapNotNull { file ->
        val mimeType = subtitleMimeType(file.filename) ?: return@mapNotNull null
        if (videoCount > 1 && !subtitleMatches(video.filename, file.filename)) return@mapNotNull null
        SubtitleSource(file.download, file.filename, mimeType, subtitleLanguage(file.filename.substringBeforeLast('.')))
    }
}

fun subtitleMatches(videoFilename: String, subtitleFilename: String): Boolean {
    val video = videoFilename.substringBeforeLast('.')
    val subtitle = subtitleFilename.substringBeforeLast('.')
    return subtitle.equals(video, ignoreCase = true) || (subtitle.startsWith(video, ignoreCase = true) && !subtitle[video.length].isLetterOrDigit())
}

fun subtitleMimeType(filename: String): String? = when (filename.substringAfterLast('.', "").lowercase(Locale.US)) {
    "srt" -> "application/x-subrip"
    "vtt" -> "text/vtt"
    "ass", "ssa" -> "text/x-ssa"
    else -> null
}

// Reads the language from the end of a name such as "Movie.nl" or "2_English".
fun subtitleLanguage(nameWithoutExtension: String): String? {
    val tokens = nameWithoutExtension.split('.', '_', '-', ' ')
    if (tokens.size < 2) return null
    val token = tokens.last().lowercase(Locale.US)
    return Locale.getISOLanguages().firstOrNull { code ->
        val locale = Locale.forLanguageTag(code)
        token == code || token == locale.isO3Language || token == locale.getDisplayLanguage(Locale.ENGLISH).lowercase(Locale.US)
    }
}

fun isFinished(positionMs: Long, durationMs: Long) = durationMs > 0 && positionMs >= durationMs * FINISHED_FRACTION

// Replaces the entry for this video. Barely started and finished videos are dropped, so
// they start from the beginning next time.
fun List<PlaybackProgress>.withProgress(entry: PlaybackProgress): List<PlaybackProgress> {
    val others = filter { it.key != entry.key }
    if (entry.positionMs < MIN_RESUME_MS || isFinished(entry.positionMs, entry.durationMs)) return others
    return (listOf(entry) + others).sortedByDescending { it.updatedAt }.take(MAX_PROGRESS_ENTRIES)
}

@Singleton
class PlaybackProgressRepository @Inject constructor(
    @ApplicationContext context: Context,
    private val json: Json,
) {
    private val store = context.playbackStore
    private val entriesKey = stringPreferencesKey("progress")

    // Outlives the player, so the last position is still written while its screen closes.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val entries: Flow<List<PlaybackProgress>> = store.data.map { read(it) }

    suspend fun positionFor(key: String): Long = entries.first().firstOrNull { it.key == key }?.positionMs ?: 0L

    fun save(entry: PlaybackProgress) {
        scope.launch {
            store.edit { it[entriesKey] = json.encodeToString(read(it).withProgress(entry)) }
        }
    }

    fun clear() {
        scope.launch { store.edit { it.clear() } }
    }

    private fun read(preferences: Preferences): List<PlaybackProgress> =
        preferences[entriesKey]?.let { stored ->
            runCatching { json.decodeFromString<List<PlaybackProgress>>(stored) }.getOrNull()
        }.orEmpty()
}
