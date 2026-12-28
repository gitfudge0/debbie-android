package dev.gitfudge.debbie

import org.junit.Assert.assertEquals
import org.junit.Test

class SeekPreviewTest {
    @Test
    fun formatsPositions() {
        assertEquals("0:00", fmtPosition(-1))
        assertEquals("0:50", fmtPosition(50_999))
        assertEquals("1:02:05", fmtPosition(3_725_000))
    }

    @Test
    fun readsFewerFramesFromLongVideos() {
        assertEquals(2_000, previewStepMs(218_000))
        assertEquals(24_000, previewStepMs(3_600_000))
        assertEquals(30_000, previewStepMs(10_800_000))
    }

    @Test
    fun reusesOnlyFramesCloseToTheFinger() {
        val frames = setOf(0L, 10_000L, 60_000L)
        assertEquals(10_000L, nearestFrame(frames, 14_000, 5_000))
        assertEquals(null, nearestFrame(frames, 35_000, 5_000))
        assertEquals(null, nearestFrame(emptySet(), 0, 5_000))
    }
}
