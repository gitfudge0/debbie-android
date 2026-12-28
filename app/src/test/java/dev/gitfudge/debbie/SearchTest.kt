package dev.gitfudge.debbie

import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchTest {
    private val hashA = "a".repeat(40)
    private val hashB = "B".repeat(40)

    @Test
    fun listsResultsWithMostSeedersFirst() {
        val results = parseSearchResults("[${row("1", hashA, 201, 5)},${row("2", hashB, 208, 90)}]", SearchFilter.All)
        assertEquals(listOf(hashB, hashA), results.map { it.hash })
        assertEquals(1_073_741_824L, results.first().bytes)
    }

    @Test
    fun treatsPlaceholderRowAsNothingFound() {
        val body = """[{"id":"0","name":"No results returned","info_hash":"${"0".repeat(40)}","seeders":"0","size":"0"}]"""
        assertTrue(parseSearchResults(body, SearchFilter.All).isEmpty())
    }

    @Test
    fun keepsOnlyTheChosenKind() {
        val body = "[${row("1", hashA, 201, 5)},${row("2", hashB, 208, 90)}]"
        assertEquals(listOf(hashA), parseSearchResults(body, SearchFilter.Movies).map { it.hash })
        assertEquals(listOf(hashB), parseSearchResults(body, SearchFilter.Series).map { it.hash })
    }

    @Test
    fun rejectsAProviderBlockPage() {
        assertThrows(SerializationException::class.java) { parseSearchResults("<html>Blocked</html>", SearchFilter.All) }
        assertThrows(SerializationException::class.java) { parseSearchResults("{}", SearchFilter.All) }
    }

    @Test
    fun escapesNamesInMagnetsAndQueries() {
        val magnet = magnetFor(SearchResult(hashA, "Tom & Jerry", 1, 1, 201, 0))
        assertTrue(validateMagnet(magnet))
        assertTrue("&dn=Tom%20%26%20Jerry&tr=udp%3A%2F%2F" in magnet)
        assertEquals("Tom & Jerry", searchUrl(" Tom & Jerry ", SearchFilter.All).queryParameter("q"))
    }

    @Test
    fun startsVideosAndSubtitlesWithoutSamples() {
        val files = listOf("/Movie.mkv", "/Sample/movie-sample.mkv", "/Subs/2_English.srt", "/readme.txt")
            .mapIndexed { index, path -> RealDebridTorrentFile(index + 1, path, 1, 0) }
        assertEquals("1,3", playableFileIds(files))
        assertEquals("all", playableFileIds(files.takeLast(1)))
    }

    @Test
    fun explainsRealDebridErrors() {
        assertEquals("Real-Debrid blocks this torrent for copyright reasons.", realDebridErrorMessage("""{"error":"infringing_file","error_code":35}""", "x"))
        assertEquals("x", realDebridErrorMessage("<html>", "x"))
    }

    private fun row(id: String, hash: String, category: Int, seeders: Int) =
        """{"id":"$id","name":"Name $id","info_hash":"$hash","leechers":"1","seeders":"$seeders","num_files":"1","size":"1073741824","added":"1700000000","category":"$category"}"""
}
