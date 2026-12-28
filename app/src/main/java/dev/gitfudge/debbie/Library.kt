package dev.gitfudge.debbie

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
enum class MediaKind { Movie, Series, Other }

data class ReleaseName(val title: String, val kind: MediaKind, val year: Int? = null, val season: Int? = null, val episode: Int? = null)

private val EPISODE = Regex("""\bS(\d{1,2}) ?E(\d{1,3})\b|\b(\d{1,2})x(\d{2,3})\b""", RegexOption.IGNORE_CASE)
private val SEASON = Regex("""\bS(\d{1,2})\b|\bSeason (\d{1,2})\b""", RegexOption.IGNORE_CASE)
private val YEAR = Regex("""\b(?:19|20)\d{2}\b""")
private val QUALITY = Regex(
    """\b(?:2160p|1080p|1080i|720p|576p|480p|4k|uhd|blu-?ray|b[rd]rip|web-?dl|web-?rip|hdtv|hdrip|dvdrip|dvdscr|remux|xvid|[xh] ?26[45]|hevc)\b""",
    RegexOption.IGNORE_CASE,
)
private val SITE_PREFIX = Regex("""^(?:\[[^]]*]|www [^ ]+ [a-z]{2,6}(?= ))[ -]*""", RegexOption.IGNORE_CASE)

// Release names follow a loose convention: title, then a year or episode, then quality tags.
// Everything before the first of those is the title.
fun parseRelease(name: String): ReleaseName {
    val file = name.substringAfterLast('/')
    val base = if (normalizedCastContentType(null, file) != null) file.substringBeforeLast('.') else file
    val text = base.replace('.', ' ').replace('_', ' ').replace(Regex(" +"), " ").trim().replace(SITE_PREFIX, "")
    val episode = EPISODE.find(text)
    val season = SEASON.find(text)
    val quality = QUALITY.findAll(text).firstOrNull { it.range.first > 0 }
    val marker = listOfNotNull(episode, season).minByOrNull { it.range.first }
    val end = listOfNotNull(marker, quality).minOfOrNull { it.range.first } ?: text.length
    // The last year counts, because titles such as "Blade Runner 2049" hold one too.
    val year = YEAR.findAll(text).lastOrNull { it.range.first in 1 until end }
    val title = text.substring(0, minOf(end, year?.range?.first ?: end)).trim(' ', '-', '(', '[', '{')
    fun number(match: MatchResult?, vararg groups: Int) = groups.toList().firstNotNullOfOrNull { match?.groupValues?.get(it)?.toIntOrNull() }
    return ReleaseName(
        title = title.ifBlank { text },
        kind = when {
            marker != null -> MediaKind.Series
            year != null || quality != null -> MediaKind.Movie
            else -> MediaKind.Other
        },
        year = year?.value?.toInt(),
        season = number(episode, 1, 3) ?: number(season, 1, 2),
        episode = number(episode, 2, 4),
    )
}

data class LibraryItem(
    val key: String,
    val title: String,
    val kind: MediaKind,
    val year: Int?,
    val info: MediaInfo?,
    // Newest first. A series often spans several torrents.
    val torrentIds: List<String>,
)

// Merges torrents of the same film or series into one tile, newest first.
fun groupLibrary(torrents: List<RealDebridTorrent>, infoFor: (ReleaseName) -> MediaInfo?): List<LibraryItem> =
    torrents.filter { isReady(it.status) }
        .sortedByDescending { it.added }
        .map { torrent -> torrent to parseRelease(torrent.filename) }
        .groupBy { (_, release) ->
            // A series is one tile whatever year its files mention; films with one title can differ.
            val year = release.year?.takeIf { release.kind == MediaKind.Movie } ?: ""
            infoFor(release)?.let { "${it.source}:${it.kind}:${it.id}" }
                ?: "${release.kind}:${release.title.lowercase(Locale.US)}:$year"
        }
        .map { (key, group) ->
            val release = group.first().second
            val info = infoFor(release)
            LibraryItem(key, info?.title ?: release.title, info?.kind ?: release.kind, info?.year ?: release.year, info, group.map { it.first.id })
        }

data class PlayableFile(val torrentId: String, val fileId: Int, val path: String, val bytes: Long, val release: ReleaseName)

fun playableFiles(torrent: RealDebridTorrentInfo): List<PlayableFile> = torrent.files
    .filter { it.selected == 1 && normalizedCastContentType(null, it.path)?.startsWith("video/") == true }
    .map { PlayableFile(torrent.id, it.id, it.path, it.bytes, parseRelease(it.path)) }

fun sortedForPlayback(files: List<PlayableFile>): List<PlayableFile> =
    files.sortedWith(compareBy({ it.release.season ?: Int.MAX_VALUE }, { it.release.episode ?: Int.MAX_VALUE }, { it.path }))

@Singleton
class LibraryRepository @Inject constructor(
    private val repository: DebbieRepository,
    private val metadata: MetadataRepository,
) {
    private val _items = MutableStateFlow<List<LibraryItem>?>(null)
    private val refreshLock = Mutex()

    // Null until the first load.
    val items: StateFlow<List<LibraryItem>?> = _items

    suspend fun refresh() = refreshLock.withLock {
        val torrents = repository.torrents(force = true)
        // Titles first, so the library is usable while posters are still being looked up.
        val known = metadata.cached()
        _items.value = groupLibrary(torrents) { known[metadataKey(it)] }
        val releases = torrents.filter { isReady(it.status) }.map { parseRelease(it.filename) }
        val found = metadata.lookup(releases)
        _items.value = groupLibrary(torrents) { found[metadataKey(it)] }
    }
}
