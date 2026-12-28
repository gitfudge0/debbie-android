package dev.gitfudge.debbie

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

private const val APIBAY_URL = "https://apibay.org/q.php"

private val TRACKERS = listOf(
    "udp://tracker.opentrackr.org:1337/announce",
    "udp://open.stealth.si:80/announce",
    "udp://tracker.torrent.eu.org:451/announce",
    "udp://exodus.desync.com:6969/announce",
)

// The Pirate Bay's category numbers. The site is asked for the broad group and the
// exact categories are picked from its answer.
enum class SearchFilter(val label: String, val group: Int, val categories: Set<Int>) {
    All("All", 0, emptySet()),
    Movies("Movies", 200, setOf(201, 202, 207, 209, 210, 211)),
    Series("Series", 200, setOf(205, 208, 212)),
}

data class SearchResult(
    val hash: String,
    val name: String,
    val bytes: Long,
    val seeders: Int,
    val category: Int,
    val addedEpochSeconds: Long,
)

fun searchUrl(query: String, filter: SearchFilter): HttpUrl = APIBAY_URL.toHttpUrl().newBuilder()
    .addQueryParameter("q", query.trim())
    .addQueryParameter("cat", filter.group.toString())
    .build()

// Every value arrives as text, and "nothing found" is a single placeholder row with id 0.
fun parseSearchResults(body: String, filter: SearchFilter): List<SearchResult> {
    val rows = Json.parseToJsonElement(body) as? JsonArray ?: throw SerializationException("Expected a list")
    return rows.mapNotNull { row ->
        fun text(key: String) = ((row as? JsonObject)?.get(key) as? JsonPrimitive)?.contentOrNull
        val hash = text("info_hash").orEmpty()
        if (text("id") == "0" || !hash.matches(Regex("[0-9a-fA-F]{40}"))) return@mapNotNull null
        SearchResult(
            hash = hash,
            name = text("name").orEmpty(),
            bytes = text("size")?.toLongOrNull() ?: 0,
            seeders = text("seeders")?.toIntOrNull() ?: 0,
            category = text("category")?.toIntOrNull() ?: 0,
            addedEpochSeconds = text("added")?.toLongOrNull() ?: 0,
        )
    }
        .filter { filter.categories.isEmpty() || it.category in filter.categories }
        .distinctBy { it.hash.lowercase() }
        .sortedByDescending { it.seeders }
}

fun magnetFor(result: SearchResult): String {
    fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    return "magnet:?xt=urn:btih:${result.hash}&dn=${encode(result.name)}" + TRACKERS.joinToString("") { "&tr=${encode(it)}" }
}

@Singleton
class TorrentSearchRepository @Inject constructor(private val client: OkHttpClient) {
    suspend fun search(query: String, filter: SearchFilter): List<SearchResult> = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(searchUrl(query, filter)).build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            parseSearchResults(response.body?.string().orEmpty(), filter)
        }
    }
}

fun searchErrorMessage(error: Throwable): String = when (error) {
    is SerializationException -> "The Pirate Bay sent an answer Debbie can't read. Your provider may block it."
    else -> "Can't reach The Pirate Bay. It may be down, or your provider may block it."
}

data class SearchState(
    val query: String = "",
    val filter: SearchFilter = SearchFilter.All,
    val loading: Boolean = false,
    // Null until the first search, so "nothing found" is not shown too early.
    val results: List<SearchResult>? = null,
    val addingHash: String? = null,
    val message: String? = null,
)

@HiltViewModel
class SearchViewModel @Inject constructor(
    private val search: TorrentSearchRepository,
    private val repository: DebbieRepository,
) : ViewModel() {
    val state = MutableStateFlow(SearchState())
    private var searchJob: Job? = null

    fun setQuery(value: String) = state.update { it.copy(query = value) }

    fun setFilter(filter: SearchFilter) {
        state.update { it.copy(filter = filter) }
        if (state.value.results != null || state.value.loading) search()
    }

    fun search() {
        val query = state.value.query
        val filter = state.value.filter
        if (query.isBlank()) return
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            state.update { it.copy(loading = true, message = null) }
            try {
                val results = search.search(query, filter)
                state.update { it.copy(loading = false, results = results) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                state.update { it.copy(loading = false, results = null, message = searchErrorMessage(error)) }
            }
        }
    }

    fun add(result: SearchResult, onAdded: (String) -> Unit) {
        if (state.value.addingHash != null) return
        viewModelScope.launch {
            state.update { it.copy(addingHash = result.hash, message = null) }
            try {
                val id = repository.addAndStart(magnetFor(result), result.hash)
                state.update { it.copy(addingHash = null) }
                onAdded(id)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                state.update { it.copy(addingHash = null, message = realDebridErrorMessage(error, "Could not add this torrent.")) }
            }
        }
    }
}

@Composable
fun SearchScreen(openDetail: (String) -> Unit, vm: SearchViewModel = hiltViewModel()) {
    val state by vm.state.collectAsState()
    val keyboard = LocalSoftwareKeyboardController.current
    val insets = WindowInsets.systemBars.asPaddingValues()
    val submit = {
        // Focus stays put: clearing it would send a hardware Enter key on to the next control.
        keyboard?.hide()
        vm.search()
    }
    Column(Modifier.fillMaxSize()) {
        // Pinned, so an error about a result far down the list is still visible.
        Column(
            Modifier.padding(start = 20.dp, end = 20.dp, top = insets.calculateTopPadding() + 24.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ScreenHeader("Search")
            DebbieInput(
                state.query,
                vm::setQuery,
                "Search The Pirate Bay",
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { submit() }),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                SearchFilter.entries.forEach { filter ->
                    Pill(filter.label, selected = filter == state.filter, onClick = { vm.setFilter(filter) })
                }
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    DebbieButton(if (state.loading) "Searching" else "Search", submit, enabled = state.query.isNotBlank() && !state.loading)
                }
            }
            state.message?.let { EmptyState("Notice", it) }
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = insets.calculateBottomPadding() + 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val results = state.results
            when {
                state.loading -> items(4) { TorrentSkeletonRow(home = true) }
                results?.isEmpty() == true -> item { HomeEmptyState("Nothing found", "Try fewer or different words.") }
                results != null -> items(results, key = { it.hash }) { result ->
                    SearchResultRow(
                        result,
                        adding = state.addingHash == result.hash,
                        enabled = state.addingHash == null,
                        onAdd = { vm.add(result, openDetail) },
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchResultRow(result: SearchResult, adding: Boolean, enabled: Boolean, onAdd: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface, CardShape)
            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = .72f), CardShape)
            .padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(result.name, fontWeight = FontWeight.Bold, maxLines = 3, overflow = TextOverflow.Ellipsis, lineHeight = 20.sp)
            Text(
                "${fmtSize(result.bytes)} · ${result.seeders} seeders · ${fmtTimeRel(Instant.ofEpochSecond(result.addedEpochSeconds).toString())}",
                fontFamily = AppFont,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = .6f),
            )
        }
        DebbieOutlinedButton(if (adding) "Adding" else "Add", onAdd, enabled = enabled)
    }
}
