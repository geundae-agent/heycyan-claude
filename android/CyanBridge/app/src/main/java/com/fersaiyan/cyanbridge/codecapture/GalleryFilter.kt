package com.fersaiyan.cyanbridge.codecapture

import java.util.Locale

/**
 * Pure (Android-free) selection logic for gallery watch mode: which MediaStore rows are "new",
 * which buckets match the user's filter, and which buckets to suggest (HeyCyan/glasses sync folders).
 */
object GalleryFilter {
    data class MediaItem(
        val id: Long,
        /** MediaStore DATE_ADDED in seconds. */
        val dateAddedSec: Long,
        val bucket: String?,
        val mime: String? = "image/jpeg",
        val pending: Boolean = false,
        val size: Long = 1,
    )

    /** Watermark: last processed (DATE_ADDED, _ID). Same-second ties are broken by id. */
    data class Mark(val dateAddedSec: Long, val id: Long) {
        fun isBefore(item: MediaItem) = item.dateAddedSec > dateAddedSec ||
            (item.dateAddedSec == dateAddedSec && item.id > id)
    }

    val SUGGEST_KEYWORDS = listOf("heycyan", "glasses", "cyan", "안경")

    fun matchesBucket(bucket: String?, selected: Set<String>): Boolean {
        if (selected.isEmpty()) return true
        val b = bucket?.trim()?.lowercase(Locale.ROOT) ?: return false
        return selected.any { it.trim().lowercase(Locale.ROOT) == b }
    }

    fun isSuggested(bucket: String?): Boolean {
        val b = bucket?.lowercase(Locale.ROOT) ?: return false
        return SUGGEST_KEYWORDS.any { b.contains(it) }
    }

    /** Distinct non-blank bucket names, suggested ones first, then alphabetical. */
    fun orderBuckets(names: Collection<String?>): List<String> =
        names.filterNotNull().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            .sortedWith(compareBy<String>({ !isSuggested(it) }, { it.lowercase(Locale.ROOT) }))

    fun suggestBuckets(names: Collection<String?>): List<String> = orderBuckets(names).filter { isSuggested(it) }

    /** Rows that finish writing late keep their (older) DATE_ADDED; ids within this window are rechecked. */
    const val GRACE_SEC = 120L

    /**
     * New, complete images in the selected buckets, oldest first: after [mark], or within [GRACE_SEC] before it
     * and not in [seenIds] (late-completing pending rows).
     */
    fun selectNew(items: List<MediaItem>, mark: Mark, selected: Set<String>, seenIds: Set<Long> = emptySet()): List<MediaItem> =
        items.asSequence()
            .filter { it.id !in seenIds && (mark.isBefore(it) || it.dateAddedSec >= mark.dateAddedSec - GRACE_SEC && seenIds.isNotEmpty()) }
            .filter { !it.pending && it.size > 0 }
            .filter { it.mime == null || it.mime.startsWith("image/") }
            .filter { matchesBucket(it.bucket, selected) }
            .distinctBy { it.id }
            .sortedWith(compareBy({ it.dateAddedSec }, { it.id }))
            .toList()

    /** Watermark after scanning [items]: advances past everything seen (also filtered-out rows), never backwards. */
    fun advance(mark: Mark, items: List<MediaItem>): Mark {
        val order = compareBy<MediaItem>({ it.dateAddedSec }, { it.id })
        // Stop before the earliest still-pending row so it is picked up once it is complete.
        val firstPending = items.filter { it.pending && mark.isBefore(it) }.minWithOrNull(order)
        val done = items.filter { !it.pending && mark.isBefore(it) && (firstPending == null || order.compare(it, firstPending) < 0) }
        val max = done.maxWithOrNull(compareBy({ it.dateAddedSec }, { it.id })) ?: return mark
        return Mark(max.dateAddedSec, max.id)
    }
}
