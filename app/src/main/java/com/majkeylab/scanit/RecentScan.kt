package com.majkeylab.scanit

import java.io.File
import java.text.Normalizer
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
) {
    // Normalize once per entry, only after the user starts a search.
    private val searchNames by lazy {
        (listOf(displayName, cacheId) + imageNames).map { it.searchKey() }
    }

    fun matches(term: String): Boolean = searchNames.any { it.contains(term, ignoreCase = true) }
}

// Ignore decomposed accents on Latin letters without stripping marks from other scripts.
private val latinAccents = Regex("(?<=\\p{IsLatin})\\p{M}+")
private fun String.searchKey(): String {
    val decomposed = Normalizer.normalize(this, Normalizer.Form.NFD)
    return Normalizer.normalize(decomposed.replace(latinAccents, ""), Normalizer.Form.NFC)
}

internal enum class ScanOrder { Newest, Name, Largest }

internal fun List<RecentScan>.visibleScans(query: String, order: ScanOrder): List<RecentScan> {
    val term = query.trim().searchKey()
    val matches = if (term.isEmpty()) this else filter { it.matches(term) }
    return when (order) {
        ScanOrder.Newest -> matches.sortedByDescending { it.createdAt }
        ScanOrder.Name -> matches.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.displayName })
        ScanOrder.Largest -> matches.sortedByDescending { it.pdfBytes }
    }
}
