package com.fersaiyan.cyanbridge.codecapture

import com.fersaiyan.cyanbridge.codecapture.GalleryFilter.Mark
import com.fersaiyan.cyanbridge.codecapture.GalleryFilter.MediaItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GalleryFilterTest {
    @Test
    fun onlyItemsAfterWatermarkWithIdTieBreak() {
        val items = listOf(
            MediaItem(5, 100, "Camera"), MediaItem(6, 100, "Camera"),
            MediaItem(4, 99, "Camera"), MediaItem(9, 101, "Camera"),
        )
        val out = GalleryFilter.selectNew(items, Mark(100, 5), emptySet())
        assertEquals(listOf(6L, 9L), out.map { it.id })
    }

    @Test
    fun skipsPendingEmptyAndNonImages() {
        val items = listOf(
            MediaItem(1, 10, "A", pending = true), MediaItem(2, 10, "A", size = 0),
            MediaItem(3, 10, "A", mime = "video/mp4"), MediaItem(4, 10, "A"),
        )
        assertEquals(listOf(4L), GalleryFilter.selectNew(items, Mark(0, 0), emptySet()).map { it.id })
    }

    @Test
    fun bucketFilterIsCaseInsensitiveAndEmptyMeansAll() {
        val items = listOf(MediaItem(1, 10, "HeyCyan"), MediaItem(2, 11, "Screenshots"), MediaItem(3, 12, null))
        assertEquals(listOf(1L), GalleryFilter.selectNew(items, Mark(0, 0), setOf("heycyan")).map { it.id })
        assertEquals(3, GalleryFilter.selectNew(items, Mark(0, 0), emptySet()).size)
        assertFalse(GalleryFilter.matchesBucket(null, setOf("x")))
    }

    @Test
    fun suggestionsAndOrdering() {
        val names = listOf("Camera", "HeyCyan", "Screenshots", "my_glasses", null, " ", "Camera", "CyanBridge")
        assertEquals(listOf("CyanBridge", "HeyCyan", "my_glasses"), GalleryFilter.suggestBuckets(names))
        assertEquals(listOf("CyanBridge", "HeyCyan", "my_glasses", "Camera", "Screenshots"), GalleryFilter.orderBuckets(names))
        assertTrue(GalleryFilter.isSuggested("안경 사진"))
    }

    @Test
    fun advanceCoversFilteredOutButNotPendingAndNeverGoesBack() {
        val m = Mark(100, 5)
        val items = listOf(MediaItem(7, 105, "Other"), MediaItem(8, 106, "A", pending = true), MediaItem(3, 90, "A"))
        assertEquals(Mark(105, 7), GalleryFilter.advance(m, items))
        assertEquals(m, GalleryFilter.advance(m, listOf(MediaItem(3, 90, "A"))))
    }

    @Test
    fun lateRowWithinGraceIsPickedUpOnceWhenSeenTracked() {
        val m = Mark(1000, 50)
        val items = listOf(MediaItem(40, 950, "A"), MediaItem(41, 950, "A"), MediaItem(42, 800, "A"))
        assertEquals(listOf(41L), GalleryFilter.selectNew(items, m, emptySet(), seenIds = setOf(40L, 50L)).map { it.id })
        assertTrue(GalleryFilter.selectNew(items, m, emptySet()).isEmpty())
    }
}
