package dev.gitfudge.debbie

import android.content.Context
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

private const val TMDB_URL = "https://api.themoviedb.org/3"
private const val TMDB_IMAGE_URL = "https://image.tmdb.org/t/p"
private const val MAX_PARALLEL_LOOKUPS = 4
private val MISS_LIFETIME_MS = TimeUnit.DAYS.toMillis(3)

// TMDB asks apps not to keep its data longer than six months.
private val INFO_LIFETIME_MS = TimeUnit.DAYS.toMillis(90)

@Serializable
data class MediaInfo(
    val source: String,
    val id: String,
    val kind: MediaKind,
    val title: String,
    val year: Int? = null,
    val overview: String = "",
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val rating: Double? = null,
)

// A place to look up posters and descriptions. Sources are asked in order of priority.
interface MetadataProvider {
    val source: String
    val priority: Int

    fun isEnabled(): Boolean

    // Null means the source doesn't know this title. A failed request throws, so it is retried later.
    suspend fun find(release: ReleaseName): MediaInfo?

    // Episode titles by number.
    suspend fun episodes(info: MediaInfo, season: Int): Map<Int, String> = emptyMap()
}

@Module
@InstallIn(SingletonComponent::class)
interface MetadataModule {
    @Binds
    @IntoSet
    fun tmdb(provider: TmdbProvider): MetadataProvider
}

@Serializable
data class TmdbSearch(val results: List<TmdbTitle> = emptyList())

@Serializable
data class TmdbTitle(
    val id: Long,
    val title: String? = null,
    val name: String? = null,
    @SerialName("release_date") val releaseDate: String? = null,
    @SerialName("first_air_date") val firstAirDate: String? = null,
    val overview: String? = null,
    @SerialName("poster_path") val posterPath: String? = null,
    @SerialName("backdrop_path") val backdropPath: String? = null,
    @SerialName("vote_average") val rating: Double? = null,
) {
    val year: Int? get() = (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()
}

@Serializable
data class TmdbSeason(val episodes: List<TmdbEpisode> = emptyList())

@Serializable
data class TmdbEpisode(@SerialName("episode_number") val number: Int, val name: String? = null)

// Results come sorted by relevance. A known film year has to agree, give or take one for
// festival releases; a series file may carry the year of its season instead.
fun pickTmdbTitle(results: List<TmdbTitle>, release: ReleaseName): TmdbTitle? {
    val year = release.year ?: return results.firstOrNull()
    val exact = results.firstOrNull { it.year == year }
    if (exact != null) return exact
    return if (release.kind == MediaKind.Series) results.firstOrNull() else results.firstOrNull { it.year?.let { found -> abs(found - year) <= 1 } == true }
}

@Singleton
class TmdbProvider @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
    private val store: SecureSessionStore,
) : MetadataProvider {
    override val source = "tmdb"
    override val priority = 100

    override fun isEnabled() = store.tmdbKey.value.isNotBlank()

    override suspend fun find(release: ReleaseName): MediaInfo? {
        if (release.kind == MediaKind.Other) return null
        val type = if (release.kind == MediaKind.Series) "tv" else "movie"
        val body = get("search/$type", "query" to release.title, "include_adult" to "false")
        val match = pickTmdbTitle(json.decodeFromString<TmdbSearch>(body).results, release) ?: return null
        return MediaInfo(
            source = source,
            id = match.id.toString(),
            kind = release.kind,
            title = match.title ?: match.name ?: release.title,
            year = match.year,
            overview = match.overview.orEmpty(),
            posterUrl = match.posterPath?.let { "$TMDB_IMAGE_URL/w342$it" },
            backdropUrl = match.backdropPath?.let { "$TMDB_IMAGE_URL/w780$it" },
            rating = match.rating?.takeIf { it > 0 },
        )
    }

    override suspend fun episodes(info: MediaInfo, season: Int): Map<Int, String> {
        if (info.kind != MediaKind.Series) return emptyMap()
        val episodes = json.decodeFromString<TmdbSeason>(get("tv/${info.id}/season/$season")).episodes
        return episodes.mapNotNull { episode -> episode.name?.let { episode.number to it } }.toMap()
    }

    suspend fun accepts(key: String): Boolean = withContext(Dispatchers.IO) {
        client.newCall(request("configuration", key.trim())).execute().use { response ->
            if (!response.isSuccessful && response.code != 401) throw IOException("HTTP ${response.code}")
            response.isSuccessful
        }
    }

    private suspend fun get(path: String, vararg parameters: Pair<String, String>): String = withContext(Dispatchers.IO) {
        client.newCall(request(path, store.tmdbKey.value, *parameters)).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            response.body?.string().orEmpty()
        }
    }

    // TMDB hands out a short API key and a long read access token. Either one works.
    private fun request(path: String, key: String, vararg parameters: Pair<String, String>): Request {
        val isToken = key.startsWith("eyJ")
        val url = "$TMDB_URL/$path".toHttpUrl().newBuilder()
        parameters.forEach { (name, value) -> url.addQueryParameter(name, value) }
        url.addQueryParameter("language", Locale.getDefault().toLanguageTag())
        if (!isToken) url.addQueryParameter("api_key", key)
        return Request.Builder().url(url.build()).apply { if (isToken) header("Authorization", "Bearer $key") }.build()
    }
}

fun metadataKey(release: ReleaseName) = "${release.kind}:${release.title.lowercase(Locale.US)}:${release.year ?: ""}"

@Serializable
data class CachedMetadata(val info: MediaInfo? = null, val savedAt: Long)

@Singleton
class MetadataRepository @Inject constructor(
    @ApplicationContext context: Context,
    private val json: Json,
    providers: Set<@JvmSuppressWildcards MetadataProvider>,
) {
    private val providers = providers.sortedBy { it.priority }
    private val file = File(context.filesDir, "metadata.json")
    private val lock = Mutex()
    private var cache: Map<String, CachedMetadata>? = null

    suspend fun cached(): Map<String, MediaInfo> = lock.withLock { read() }.infos()

    suspend fun lookup(releases: List<ReleaseName>): Map<String, MediaInfo> {
        val enabled = providers.filter { it.isEnabled() }
        val now = System.currentTimeMillis()
        val known = lock.withLock { read() }
        val missing = releases.distinctBy { metadataKey(it) }.filter { release ->
            val entry = known[metadataKey(release)]
            entry == null || now - entry.savedAt > if (entry.info == null) MISS_LIFETIME_MS else INFO_LIFETIME_MS
        }
        if (enabled.isEmpty() || missing.isEmpty()) return known.infos()
        val limit = Semaphore(MAX_PARALLEL_LOOKUPS)
        val found = coroutineScope {
            missing.map { release -> async { limit.withPermit { ask(enabled, release)?.let { metadataKey(release) to it } } } }.awaitAll()
        }.filterNotNull()
        return lock.withLock { (read() + found).also { write(it) } }.infos()
    }

    suspend fun episodes(info: MediaInfo, season: Int): Map<Int, String> = try {
        providers.firstOrNull { it.source == info.source && it.isEnabled() }?.episodes(info, season).orEmpty()
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        emptyMap()
    }

    // Called when a key changes, because earlier misses may now be found.
    suspend fun clear() = lock.withLock { write(emptyMap()) }

    // Null when any source failed, so an outage isn't remembered as "no poster exists".
    private suspend fun ask(enabled: List<MetadataProvider>, release: ReleaseName): CachedMetadata? {
        var failed = false
        for (provider in enabled) {
            try {
                provider.find(release)?.let { return CachedMetadata(it, System.currentTimeMillis()) }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                failed = true
            }
        }
        return if (failed) null else CachedMetadata(savedAt = System.currentTimeMillis())
    }

    private fun Map<String, CachedMetadata>.infos() = mapNotNull { (key, entry) -> entry.info?.let { key to it } }.toMap()

    private suspend fun read(): Map<String, CachedMetadata> = cache ?: withContext(Dispatchers.IO) {
        runCatching { json.decodeFromString<Map<String, CachedMetadata>>(file.readText()) }.getOrDefault(emptyMap())
    }.also { cache = it }

    private suspend fun write(entries: Map<String, CachedMetadata>) {
        cache = entries
        withContext(Dispatchers.IO) { runCatching { file.writeText(json.encodeToString(entries)) } }
    }
}
