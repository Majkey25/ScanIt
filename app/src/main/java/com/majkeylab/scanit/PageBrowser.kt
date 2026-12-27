package com.majkeylab.scanit

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize

internal const val RESULT_ACTION_MIN_HEIGHT_DP = 48

internal enum class PagePanel { Browse, Organize }

internal enum class PageCopyStatus {
    Idle, Saving, Failed, Stale, Unconfirmed, ReopenCopy, Reconnecting, ReopenOriginal;

    val busy get() = this == Saving || this == Reconnecting
    val awaitingCopy get() = this == Unconfirmed || this == ReopenCopy
    val needsRecovery get() = this == Stale || awaitingCopy || this == ReopenOriginal
}

internal val SavedScan.canOrganizePages: Boolean
    get() = outputMetadataValid && cached.entryId != null && cached.pages.size in 2..MAX_SCAN_PAGES

internal fun toggleCopyPage(order: List<Int>, index: Int): List<Int> =
    if (index in order) order - index else order + index

internal fun moveCopyPage(order: List<Int>, page: Int, step: Int): List<Int> {
    if (step != -1 && step != 1) return order
    return moveCopyPageTo(order, page, order.indexOf(page) + step)
}

internal fun moveCopyPageTo(order: List<Int>, page: Int, destination: Int): List<Int> {
    val from = order.indexOf(page)
    if (from < 0 || destination !in order.indices || destination == from) return order
    return order.toMutableList().apply { add(destination, removeAt(from)) }
}

internal fun canCopyPageOrder(order: List<Int>, pageCount: Int): Boolean =
    pageCount in 2..MAX_SCAN_PAGES &&
        order.size in 1..pageCount &&
        order.all { it in 0 until pageCount } &&
        order.distinct().size == order.size &&
        order != (0 until pageCount).toList()

internal class PageCopyRequest(val cacheId: String, val entryId: String, order: List<Int>) {
    val order = order.toList()

    fun matches(source: CachedScan): Boolean =
        cacheId == source.baseName && entryId == source.entryId &&
            canCopyPageOrder(order, source.pages.size)
}

internal fun appearanceEditorUsesSplitLayout(widthPx: Int, heightPx: Int): Boolean =
    widthPx > heightPx

internal fun resolvedPageIndex(selectedIndex: Int, pageCount: Int): Int {
    require(pageCount > 0) { "Page count must be positive" }
    return selectedIndex.coerceIn(0, pageCount - 1)
}

internal fun resultPageStatus(currentIndex: Int, pageCount: Int): Pair<Int, Int> =
    resolvedPageIndex(currentIndex, pageCount) + 1 to pageCount

internal fun stackResultActions(fontScale: Float, availableWidthDp: Int): Boolean =
    fontScale >= 1.3f || availableWidthDp < 360

internal fun restoredResultPageIndex(
    savedCacheId: String?,
    targetCacheId: String,
    savedPageIndex: Int?,
    pageCount: Int,
): Int =
    resolvedPageIndex(
        selectedIndex = if (savedCacheId == targetCacheId) savedPageIndex ?: 0 else 0,
        pageCount = pageCount,
    )

internal fun manualCleanupAvailable(
    previewLoading: Boolean,
    hasPreview: Boolean,
    sourceEditable: Boolean,
): Boolean = !previewLoading && hasPreview && sourceEditable

internal fun clampFullscreenOffset(
    offset: Offset,
    viewport: IntSize,
    bitmap: IntSize,
    scale: Float,
): Offset {
    if (scale <= 1f || viewport.width <= 0 || viewport.height <= 0 ||
        bitmap.width <= 0 || bitmap.height <= 0) return Offset.Zero
    val fit = minOf(viewport.width.toFloat() / bitmap.width, viewport.height.toFloat() / bitmap.height)
    val maxX = ((bitmap.width * fit * scale - viewport.width) / 2f).coerceAtLeast(0f)
    val maxY = ((bitmap.height * fit * scale - viewport.height) / 2f).coerceAtLeast(0f)
    return Offset(
        if (maxX == 0f) 0f else offset.x.coerceIn(-maxX, maxX),
        if (maxY == 0f) 0f else offset.y.coerceIn(-maxY, maxY),
    )
}

internal data class ResultPageLoad(
    val cacheId: String,
    val entryId: String?,
    val pageIndex: Int,
) {
    fun isCurrent(
        cacheId: String,
        entryId: String?,
        selectedPageIndex: Int,
    ): Boolean =
        this.cacheId == cacheId &&
            this.entryId == entryId &&
            pageIndex == selectedPageIndex
}
