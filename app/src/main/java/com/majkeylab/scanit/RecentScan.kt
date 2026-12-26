package com.majkeylab.scanit

import java.io.File
import java.time.Instant

internal data class RecentScan(
    val cacheId: String,
    val displayName: String,
    val createdAt: Instant,
    val pageCount: Int,
    val pdfBytes: Long,
    val firstPage: File,
    val entryId: String? = null,
    val hasSavedPdf: Boolean = false,
    val savedImageCount: Int = 0,
    val removeRecentPending: Boolean = false,
    val imageNames: List<String> = emptyList(),
)

internal enum class ScanOrder { Newest, Name, Largest }

internal fun List<RecentScan>.visibleScans(query: String, order: ScanOrder): List<RecentScan> {
    val term = query.trim()
    val matches = if (term.isEmpty()) this else filter {
        it.displayName.contains(term, ignoreCase = true) ||
            it.cacheId.contains(term, ignoreCase = true) ||
            it.imageNames.any { name -> name.contains(term, ignoreCase = true) }
    }
    return when (order) {
        ScanOrder.Newest -> matches.sortedByDescending { it.createdAt }
        ScanOrder.Name -> matches.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.displayName })
        ScanOrder.Largest -> matches.sortedByDescending { it.pdfBytes }
    }
}
