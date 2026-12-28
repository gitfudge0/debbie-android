package dev.gitfudge.debbie

import org.junit.Assert.assertEquals
import org.junit.Test

class LibraryTest {
    @Test
    fun readsFilmNames() {
        assertEquals(ReleaseName("Sintel", MediaKind.Movie, 2010), parseRelease("Sintel.2010.1080p.WEB.H264-GROUP.mkv"))
        assertEquals(ReleaseName("Blade Runner 2049", MediaKind.Movie, 2017), parseRelease("Blade Runner 2049 (2017) [1080p]"))
        assertEquals(ReleaseName("2001 A Space Odyssey", MediaKind.Movie, 1968), parseRelease("2001.A.Space.Odyssey.1968.2160p"))
        assertEquals(ReleaseName("1917", MediaKind.Movie, 2019), parseRelease("1917.2019.BluRay"))
        assertEquals(ReleaseName("Charlotte's Web", MediaKind.Movie, 2006), parseRelease("Charlotte's.Web.2006.720p"))
        assertEquals(ReleaseName("Big Buck Bunny", MediaKind.Movie), parseRelease("[Group] Big_Buck_Bunny_720p"))
        assertEquals(ReleaseName("Sintel", MediaKind.Movie, 2010), parseRelease("www.example.org - Sintel (2010) BRRip"))
    }

    @Test
    fun readsSeriesNames() {
        assertEquals(ReleaseName("Open Show", MediaKind.Series, null, 1, 2), parseRelease("/Open.Show/Open.Show.S01E02.Pilot.1080p.mkv"))
        assertEquals(ReleaseName("Open Show", MediaKind.Series, 2022, 3), parseRelease("Open Show 2022 S03 COMPLETE 1080p"))
        assertEquals(ReleaseName("Open Show", MediaKind.Series, null, 2, 11), parseRelease("Open Show - 2x11.avi"))
        assertEquals(ReleaseName("Open Show", MediaKind.Series, null, 4), parseRelease("Open Show Season 4"))
    }

    @Test
    fun leavesOtherNamesAlone() {
        assertEquals(ReleaseName("Holiday clips", MediaKind.Other), parseRelease("Holiday clips"))
        assertEquals("1080p", parseRelease("1080p").title)
    }

    @Test
    fun groupsSeasonsOfOneSeriesAndSkipsUnfinishedTorrents() {
        val library = groupLibrary(
            listOf(
                torrent("1", "Open.Show.S01.1080p", "2026-01-01"),
                torrent("2", "Open.Show.S02.1080p", "2026-02-01"),
                torrent("3", "Sintel.2010.1080p", "2026-03-01"),
                torrent("4", "Cosmos.2015.1080p", "2026-04-01", status = "downloading"),
            ),
        ) { null }
        assertEquals(listOf("Sintel", "Open Show"), library.map { it.title })
        assertEquals(listOf("2", "1"), library.last().torrentIds)
    }

    @Test
    fun ordersEpisodes() {
        val files = listOf("S02E01", "S01E10", "S01E02").mapIndexed { index, tag -> PlayableFile("t", index, "Show.$tag.mkv", 1, parseRelease("Show.$tag.mkv")) }
        assertEquals(listOf(2, 1, 0), sortedForPlayback(files).map { it.fileId })
    }

    @Test
    fun matchesTmdbTitlesByYear() {
        val results = listOf(TmdbTitle(1, "Remake", releaseDate = "2020-01-01"), TmdbTitle(2, "Original", releaseDate = "1980-05-05"))
        fun pick(year: Int?, kind: MediaKind = MediaKind.Movie) = pickTmdbTitle(results, ReleaseName("x", kind, year))?.id
        assertEquals(1L, pick(null))
        assertEquals(2L, pick(1980))
        assertEquals(2L, pick(1981))
        assertEquals(null, pick(1999))
        assertEquals(1L, pick(1999, MediaKind.Series))
    }

    private fun torrent(id: String, name: String, added: String, status: String = "downloaded") =
        RealDebridTorrent(id, name, id, 1, "real-debrid.com", progress = 100.0, status = status, added = added)

    @Test
    fun continueWatchingShowsLastEpisodePerTitle() {
        val show = LibraryItem("show", "Show", MediaKind.Series, null, null, listOf("s1", "s2"))
        fun watched(torrentId: String?, fileId: Int?, at: Long) =
            PlaybackProgress("$torrentId-$fileId", "Show.S01E0$fileId.mkv", 60_000, 120_000, at, torrentId, fileId)

        val items = continueWatching(listOf(watched("s1", 1, 10), watched("s2", 2, 20), watched("gone", 3, 30), watched(null, null, 40)), listOf(show))

        assertEquals(listOf("s2"), items.map { it.progress.torrentId })
        assertEquals("S1 · E2", items.single().label)
        assertEquals(.5f, items.single().fraction)
    }

    @Test
    fun playStartsAtLastWatchedFileOrElseTheFirst() {
        val files = listOf(1, 2, 3).map { PlayableFile("t", it, "/$it.mkv", 1, parseRelease("$it.mkv")) }
        val progress = mapOf(("t" to 2) to PlaybackProgress("k", "2", 60_000, 120_000, 1, "t", 2))

        assertEquals(1, nextToPlay(files, emptyMap())?.fileId)
        assertEquals(2, nextToPlay(files, progress)?.fileId)
        assertEquals(null, nextToPlay(emptyList(), progress))
    }
}
