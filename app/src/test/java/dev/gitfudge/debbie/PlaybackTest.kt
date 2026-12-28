package dev.gitfudge.debbie

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackTest {
    @Test
    fun keepsOnePositionPerVideoWithNewestFirst() {
        val saved = listOf(progress("a", 60_000, updatedAt = 1), progress("b", 60_000, updatedAt = 2))
            .withProgress(progress("a", 90_000, updatedAt = 3))
        assertEquals(listOf("a", "b"), saved.map { it.key })
        assertEquals(90_000L, saved.first().positionMs)
    }

    @Test
    fun forgetsFinishedAndBarelyStartedVideos() {
        val saved = listOf(progress("a", 60_000, updatedAt = 1))
        assertTrue(saved.withProgress(progress("a", 96_000, updatedAt = 2)).isEmpty())
        assertTrue(saved.withProgress(progress("a", 5_000, updatedAt = 2)).isEmpty())
    }

    @Test
    fun givesASingleVideoEverySubtitleFile() {
        val video = download("Movie.2020.mkv")
        val subtitles = subtitlesFor(video, listOf(video, download("2_English.srt"), download("Movie.2020.nl.vtt"), download("info.txt")))
        assertEquals(listOf("en", "nl"), subtitles.map { it.language })
        assertEquals(listOf("application/x-subrip", "text/vtt"), subtitles.map { it.mimeType })
    }

    @Test
    fun matchesSubtitlesToTheirOwnEpisode() {
        val first = download("Show.E1.mkv")
        val files = listOf(first, download("Show.E10.mkv"), download("Show.E1.srt"), download("Show.E1.nl.srt"), download("Show.E10.srt"))
        assertEquals(listOf("Show.E1.srt", "Show.E1.nl.srt"), subtitlesFor(first, files).map { it.label })
    }

    @Test
    fun readsNoLanguageFromOrdinaryNames() {
        assertEquals(null, subtitleLanguage("Movie.2020"))
        assertEquals(null, subtitleLanguage("English"))
        assertEquals("nl", subtitleLanguage("Movie.nld"))
    }

    @Test
    fun progressKeySurvivesRegeneratedLinks() {
        val old = download("Movie.mkv").copy(download = "https://a/1")
        val new = download("Movie.mkv").copy(download = "https://b/2")
        fun key(file: RealDebridDownload) = playbackRequest(file, file.asCastableMedia()!!, listOf(file)).key
        assertEquals(key(old), key(new))
    }

    private fun progress(key: String, positionMs: Long, updatedAt: Long) =
        PlaybackProgress(key, key, positionMs, durationMs = 100_000, updatedAt = updatedAt)

    private fun download(filename: String) = RealDebridDownload(
        id = filename,
        filename = filename,
        filesize = 1,
        link = "https://real-debrid.com/d/$filename",
        host = "real-debrid.com",
        download = "https://download/$filename",
    )
}
