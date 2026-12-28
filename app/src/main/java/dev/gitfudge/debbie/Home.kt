package dev.gitfudge.debbie

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import coil.compose.AsyncImage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale
import javax.inject.Inject

data class ContinueItem(val progress: PlaybackProgress, val item: LibraryItem) {
    val fraction: Float get() = if (progress.durationMs > 0) (progress.positionMs.toFloat() / progress.durationMs).coerceIn(0f, 1f) else 0f
    val label: String get() = parseRelease(progress.title).let { episodeLabel(it) ?: "${(progress.durationMs - progress.positionMs) / 60_000} min left" }
}

fun episodeLabel(release: ReleaseName): String? = when {
    release.season != null && release.episode != null -> "S${release.season} · E${release.episode}"
    release.season != null -> "Season ${release.season}"
    else -> null
}

// One tile per film or series, showing the episode watched last. Entries whose torrent is gone are left out.
fun continueWatching(progress: List<PlaybackProgress>, library: List<LibraryItem>): List<ContinueItem> = progress
    .sortedByDescending { it.updatedAt }
    .mapNotNull { entry ->
        if (entry.fileId == null) return@mapNotNull null
        library.firstOrNull { entry.torrentId in it.torrentIds }?.let { ContinueItem(entry, it) }
    }
    .distinctBy { it.item.key }

data class HomeState(
    val library: List<LibraryItem>? = null,
    val continueWatching: List<ContinueItem> = emptyList(),
    val hasPosterSource: Boolean = true,
    val error: String? = null,
    val preparing: Boolean = false,
)

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val library: LibraryRepository,
    private val repository: DebbieRepository,
    progress: PlaybackProgressRepository,
    store: SecureSessionStore,
) : ViewModel() {
    private val local = MutableStateFlow(HomeState())
    private var refreshJob: Job? = null

    val state = combine(library.items, progress.entries, store.tmdbKey, local) { items, entries, key, local ->
        local.copy(library = items, continueWatching = continueWatching(entries, items.orEmpty()), hasPosterSource = key.isNotBlank())
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), HomeState())

    fun refresh() {
        if (refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch {
            local.update { it.copy(error = null) }
            try {
                library.refresh()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                local.update { it.copy(error = realDebridErrorMessage(error, "Could not load your library.")) }
            }
        }
    }

    fun resume(entry: PlaybackProgress, onReady: (PlaybackRequest) -> Unit) {
        val torrentId = entry.torrentId ?: return
        val fileId = entry.fileId ?: return
        if (local.value.preparing) return
        viewModelScope.launch {
            local.update { it.copy(preparing = true, error = null) }
            try {
                onReady(repository.playback(torrentId, fileId))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                local.update { it.copy(error = realDebridErrorMessage(error, "Could not start this video.")) }
            } finally {
                local.update { it.copy(preparing = false) }
            }
        }
    }
}

fun startPlayer(context: Context, request: PlaybackRequest) = context.startActivity(PlayerActivity.intent(context, request))

@Composable
fun HomeScreen(openTitle: (String) -> Unit, openSearch: () -> Unit, openAccount: () -> Unit, vm: HomeViewModel = hiltViewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val insets = WindowInsets.systemBars.asPaddingValues()
    // Also runs on return from the player or another tab, so new downloads show up.
    LifecycleStartEffect(Unit) {
        vm.refresh()
        onStopOrDispose { }
    }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = insets.calculateTopPadding() + 24.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        item {
            Box(Modifier.padding(horizontal = 20.dp)) {
                ScreenHeader("Home", action = { IconButton(onClick = vm::refresh) { Icon(Icons.Outlined.Refresh, "Refresh") } })
            }
        }
        state.error?.let { item { Box(Modifier.padding(horizontal = 20.dp)) { EmptyState("Notice", it) } } }
        if (!state.hasPosterSource) {
            item {
                Box(Modifier.padding(horizontal = 20.dp)) {
                    DebbieCard {
                        Text("Add posters", style = MaterialTheme.typography.titleMedium)
                        Text("Enter your free TMDB key to see posters and descriptions.", color = MaterialTheme.colorScheme.onSurface.copy(alpha = .72f))
                        DebbieButton("Add key", openAccount)
                    }
                }
            }
        }
        if (state.continueWatching.isNotEmpty()) {
            item {
                PosterRow("Continue watching") {
                    items(state.continueWatching, key = { it.item.key }) { entry ->
                        PosterTile(
                            entry.item,
                            subtitle = entry.label,
                            progress = entry.fraction,
                            onClick = { vm.resume(entry.progress) { startPlayer(context, it) } },
                        )
                    }
                }
            }
        }
        val library = state.library
        when {
            library == null && state.error == null -> item { PosterRow("Loading") { items(4) { PosterPlaceholder() } } }
            library?.isEmpty() == true -> item {
                Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    HomeEmptyState("Nothing to watch yet", "Films and series appear here once Real-Debrid has them ready.")
                    DebbieButton("Search", openSearch)
                }
            }
            library != null -> listOf("Movies" to MediaKind.Movie, "Series" to MediaKind.Series, "Other videos" to MediaKind.Other).forEach { (title, kind) ->
                val titles = library.filter { it.kind == kind }
                if (titles.isNotEmpty()) {
                    item(key = title) {
                        PosterRow(title) {
                            items(titles, key = { it.key }) { PosterTile(it, subtitle = it.year?.toString(), onClick = { openTitle(it.key) }) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PosterRow(title: String, content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(title, Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.titleMedium)
        LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable
private fun PosterPlaceholder() {
    Box(Modifier.width(116.dp).aspectRatio(2f / 3f).clip(CardShape).background(MaterialTheme.colorScheme.surface))
}

@Composable
private fun PosterTile(item: LibraryItem, subtitle: String?, onClick: () -> Unit, progress: Float? = null) {
    Column(Modifier.width(116.dp).clip(CardShape).clickable(onClickLabel = item.title, onClick = onClick), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.fillMaxWidth().aspectRatio(2f / 3f).clip(CardShape).background(MaterialTheme.colorScheme.surface)) {
            // Shown while the poster loads, and instead of it when there is none.
            Text(
                item.title,
                Modifier.align(Alignment.Center).padding(10.dp),
                fontWeight = FontWeight.Bold,
                maxLines = 5,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = .72f),
            )
            AsyncImage(item.info?.posterUrl, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            if (progress != null) {
                Box(Modifier.align(Alignment.Center).background(Color.Black.copy(alpha = .55f), PillShape).padding(8.dp)) {
                    Icon(Icons.Outlined.PlayArrow, "Resume", tint = Color.White)
                }
                Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(4.dp).background(Color.Black.copy(alpha = .55f))) {
                    Box(Modifier.fillMaxWidth(progress).height(4.dp).background(MaterialTheme.colorScheme.primary))
                }
            }
        }
        Column(Modifier.padding(horizontal = 2.dp)) {
            Text(item.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 13.sp)
            Text(subtitle.orEmpty(), maxLines = 1, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .6f))
        }
    }
}

data class TitleState(
    val item: LibraryItem? = null,
    val files: List<PlayableFile>? = null,
    val episodeTitles: Map<Pair<Int, Int>, String> = emptyMap(),
    val progress: Map<Pair<String, Int>, PlaybackProgress> = emptyMap(),
    val preparing: PlayableFile? = null,
    val message: String? = null,
)

@HiltViewModel
class TitleViewModel @Inject constructor(
    private val library: LibraryRepository,
    private val repository: DebbieRepository,
    private val metadata: MetadataRepository,
    progress: PlaybackProgressRepository,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {
    private val key: String = checkNotNull(savedStateHandle["key"])
    private val local = MutableStateFlow(TitleState())

    val state = combine(local, progress.entries) { local, entries ->
        local.copy(progress = entries.filter { it.torrentId != null && it.fileId != null }.associateBy { it.torrentId!! to it.fileId!! })
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TitleState())

    init {
        load()
    }

    fun load() = viewModelScope.launch {
        local.update { it.copy(message = null) }
        try {
            // Empty after Android restarted the app on this screen.
            if (library.items.value == null) library.refresh()
            val item = library.items.filterNotNull().first().firstOrNull { it.key == key }
            if (item == null) {
                local.update { it.copy(files = emptyList(), message = "This title is no longer in your library.") }
                return@launch
            }
            local.update { it.copy(item = item) }
            val files = coroutineScope { item.torrentIds.map { async { playableFiles(repository.torrentInfo(it)) } }.awaitAll() }.flatten()
            local.update { it.copy(files = sortedForPlayback(files)) }
            val info = item.info ?: return@launch
            files.mapNotNull { it.release.season }.distinct().sorted().forEach { season ->
                val titles = metadata.episodes(info, season).mapKeys { (episode, _) -> season to episode }
                local.update { it.copy(episodeTitles = it.episodeTitles + titles) }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            local.update { it.copy(files = it.files.orEmpty(), message = realDebridErrorMessage(error, "Could not load this title.")) }
        }
    }

    fun play(file: PlayableFile, onReady: (PlaybackRequest) -> Unit) {
        if (local.value.preparing != null) return
        viewModelScope.launch {
            local.update { it.copy(preparing = file, message = null) }
            try {
                onReady(repository.playback(file.torrentId, file.fileId))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                local.update { it.copy(message = realDebridErrorMessage(error, "Could not start this video.")) }
            } finally {
                local.update { it.copy(preparing = null) }
            }
        }
    }
}

@Composable
fun TitleScreen(back: () -> Unit, vm: TitleViewModel = hiltViewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val insets = WindowInsets.systemBars.asPaddingValues()
    val item = state.item
    val files = state.files
    val play = { file: PlayableFile -> vm.play(file) { startPlayer(context, it) } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = insets.calculateBottomPadding() + 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Box(Modifier.fillMaxWidth()) {
                val image = item?.info?.backdropUrl ?: item?.info?.posterUrl
                if (image != null) {
                    AsyncImage(image, null, Modifier.fillMaxWidth().aspectRatio(16f / 10f), contentScale = ContentScale.Crop)
                    Box(
                        Modifier.fillMaxWidth().aspectRatio(16f / 10f).background(
                            Brush.verticalGradient(0f to Color.Black.copy(alpha = .45f), .4f to Color.Transparent, 1f to MaterialTheme.colorScheme.background),
                        ),
                    )
                }
                IconButton(onClick = back, modifier = Modifier.padding(start = 8.dp, top = insets.calculateTopPadding() + 8.dp)) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back", tint = if (image != null) Color.White else MaterialTheme.colorScheme.onSurface)
                }
            }
        }
        if (item != null) {
            item {
                Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(item.title, style = MaterialTheme.typography.headlineMedium)
                    val facts = listOfNotNull(item.year?.toString(), item.info?.rating?.let { "★ %.1f".format(Locale.US, it) })
                    if (facts.isNotEmpty()) Text(facts.joinToString("  ·  "), color = MaterialTheme.colorScheme.onSurface.copy(alpha = .72f))
                    nextToPlay(files.orEmpty(), state.progress)?.let { next ->
                        val resumes = (next.torrentId to next.fileId) in state.progress
                        val label = listOfNotNull(if (resumes) "Resume" else "Play", episodeLabel(next.release)).joinToString(" ")
                        DebbieButton(if (state.preparing != null) "Loading" else label, { play(next) }, Modifier.fillMaxWidth(), enabled = state.preparing == null)
                    }
                    item.info?.overview?.takeIf { it.isNotBlank() }?.let { Text(it, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .8f)) }
                }
            }
        }
        state.message?.let { item { Box(Modifier.padding(horizontal = 20.dp)) { EmptyState("Notice", it) } } }
        when {
            files == null -> items(3) { Box(Modifier.padding(horizontal = 20.dp)) { TorrentSkeletonRow(home = true) } }
            files.isEmpty() && state.message == null -> item {
                Box(Modifier.padding(horizontal = 20.dp)) { EmptyState("No videos", "Debbie found no playable video in this torrent. Open it under Torrents.") }
            }
            // A single film needs no list: the Play button above says it all.
            files.size > 1 -> files.groupBy { it.release.season }.forEach { (season, episodes) ->
                item(key = "season-$season") {
                    Text(if (season != null) "Season $season" else "Videos", Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp), style = MaterialTheme.typography.titleMedium)
                }
                items(episodes, key = { "${it.torrentId}-${it.fileId}" }) { file ->
                    FileRow(
                        file,
                        title = file.release.episode?.let { state.episodeTitles[season to it] },
                        progress = state.progress[file.torrentId to file.fileId],
                        loading = state.preparing == file,
                        onClick = { play(file) },
                    )
                }
            }
        }
    }
}

// The file watched last, or else the first one.
fun nextToPlay(files: List<PlayableFile>, progress: Map<Pair<String, Int>, PlaybackProgress>): PlayableFile? =
    files.filter { (it.torrentId to it.fileId) in progress }.maxByOrNull { progress.getValue(it.torrentId to it.fileId).updatedAt } ?: files.firstOrNull()

@Composable
private fun FileRow(file: PlayableFile, title: String?, progress: PlaybackProgress?, loading: Boolean, onClick: () -> Unit) {
    val name = file.path.substringAfterLast('/')
    val episode = file.release.episode
    Column(
        Modifier
            .padding(horizontal = 20.dp)
            .fillMaxWidth()
            .clip(CardShape)
            .background(MaterialTheme.colorScheme.surface)
            .clickable(onClick = onClick),
    ) {
        Row(Modifier.padding(14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(if (episode != null) "$episode. ${title ?: "Episode $episode"}" else name, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(if (loading) "Loading" else fmtSize(file.bytes), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .6f))
            }
            Icon(Icons.Outlined.PlayArrow, "Play", tint = MaterialTheme.colorScheme.primary)
        }
        if (progress != null && progress.durationMs > 0) {
            Box(Modifier.fillMaxWidth((progress.positionMs.toFloat() / progress.durationMs).coerceIn(0f, 1f)).height(3.dp).background(MaterialTheme.colorScheme.primary))
        }
    }
}
