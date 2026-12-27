package com.majkeylab.scanit

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.net.toUri
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.time.Clock
import java.time.Instant
import java.util.concurrent.CancellationException
import java.util.concurrent.locks.ReentrantLock
import java.util.UUID
import kotlin.concurrent.withLock
import kotlin.math.min
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive

private const val DEFAULT_THUMBNAIL_SIZE = 1024
private const val PDF_MAX_BITMAP_SIDE = 3508
private const val PDF_MIME_TYPE = "application/pdf"
private const val JPEG_MIME_TYPE = "image/jpeg"
private const val PNG_MIME_TYPE = "image/png"
private const val MAX_SHARE_CACHE_SCANS = 8
internal const val MAX_SCAN_SOURCE_PAGE_BYTES = 128L * 1024L * 1024L
private const val MAX_SCAN_SOURCE_TOTAL_BYTES = 512L * 1024L * 1024L
private const val RECOVERY_PENDING_PREFIX = ".pending-recovery-"
private const val DELETE_PENDING_PREFIX = ".pending-delete-"
private const val REMOVE_PENDING_PREFIX = ".pending-remove-"
private const val COMMITTED_PRUNE_PREFIX = ".committed-prune-"
internal val storageTransactionLock = ReentrantLock()

internal data class AppearanceVariantPagePlan(
    val applyToSource: Boolean,
    val applyToRendered: Boolean,
)

internal fun appearanceVariantPagePlan(
    pageCount: Int,
    selectedPageIndex: Int?,
): List<AppearanceVariantPagePlan> {
    require(pageCount in 1..MAX_SCAN_PAGES) { "Appearance page count is invalid" }
    require(selectedPageIndex == null || selectedPageIndex in 0 until pageCount) {
        "Appearance page is invalid"
    }
    return List(pageCount) { pageIndex ->
        when {
            selectedPageIndex == null -> AppearanceVariantPagePlan(false, true)
            pageIndex == selectedPageIndex -> AppearanceVariantPagePlan(true, false)
            else -> AppearanceVariantPagePlan(false, false)
        }
    }
}

internal fun appearanceVariantStoredSettings(
    current: ScanAppearanceSettings,
    requested: ScanAppearanceSettings,
    selectedPageIndex: Int?,
): ScanAppearanceSettings =
    if (selectedPageIndex == null) {
        requested
    } else {
        current.copy(
            colorMode = ScanColorMode.Natural,
            naturalIntensity = 0,
            colorIntensity = 0,
            lightTextIntensity = 0,
            grayscaleIntensity = 0,
            blackWhiteIntensity = 0,
            whiteboardIntensity = 0,
            shadows = 0,
        )
    }

internal inline fun <T> withStorageTransaction(operation: () -> T): T =
    storageTransactionLock.withLock(operation)

internal inline fun <T> tryStorageTransaction(operation: () -> T): T? {
    if (!storageTransactionLock.tryLock()) return null
    return try {
        operation()
    } finally {
        storageTransactionLock.unlock()
    }
}

internal fun requireCanonicalOutputTreeUri(tree: Uri): Uri {
    val authority = tree.authority
    val rootId =
        try {
            DocumentsContract.getTreeDocumentId(tree)
        } catch (failure: Exception) {
            throw IOException("SAF output tree is invalid", failure)
        }
    val canonical =
        try {
            !authority.isNullOrBlank() &&
                DocumentsContract.isTreeUri(tree) &&
                DocumentsContract.buildTreeDocumentUri(authority, rootId) == tree
        } catch (failure: Exception) {
            throw IOException("SAF output tree is invalid", failure)
        }
    if (
        tree.scheme != ContentResolver.SCHEME_CONTENT ||
            rootId.isBlank() ||
            tree.query != null ||
            tree.fragment != null ||
            !canonical
    ) {
        throw IOException("SAF output tree is invalid")
    }
    return tree
}

private const val PROVISIONAL_CACHE_MARKER = ".provisional"
internal const val PRESERVE_PARENT_CACHE_MARKER = ".preserve-parent"
private const val ACTIVATION_ROLLBACK_MARKER = ".activation-rollback"
private val MEDIA_IDENTITY_PROJECTION =
    arrayOf(
        MediaStore.MediaColumns._ID,
        MediaStore.MediaColumns.DISPLAY_NAME,
        MediaStore.MediaColumns.MIME_TYPE,
        MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
        MediaStore.MediaColumns.IS_PENDING,
    )
private val MEDIA_LOCATION_PROJECTION = arrayOf(MediaStore.MediaColumns.RELATIVE_PATH)

internal fun <T> pendingMediaWrite(
    rollback: (Exception) -> Boolean,
    operation: () -> T,
): T =
    try {
        operation()
    } catch (cancellation: CancellationException) {
        rollback(cancellation)
        throw cancellation
    } catch (exception: Exception) {
        throw PendingMediaFailure(!rollback(exception), exception)
    }

internal fun existingCompleteImagesForSave(
    metadata: OutputMetadata,
    pageCount: Int,
): List<ImageOutputRef>? =
    when {
        pageCount <= 0 -> throw IOException("Scan has no pages")
        metadata.images.isEmpty() -> null
        metadata.images.map(ImageOutputRef::page) == (1..pageCount).toList() &&
            metadata.images.none(ImageOutputRef::pending) -> metadata.images
        else -> throw IOException("Cached image output metadata is incomplete")
    }

private fun SavedMediaOutput.toPdfOutputRef(): PdfOutputRef =
    PdfOutputRef(
        uri = uri.toString(),
        treeUri = null,
        displayName = displayName,
        mimeType = mimeType,
        ownerPackageName = ownerPackageName,
        byteLength = byteLength,
        sha256 = sha256,
        pending = pending,
    )

private fun SavedMediaOutput.toImageOutputRef(
    page: Int,
    rendered: RenderedImageExport,
    intent: PersistedImageExportIntent,
): ImageOutputRef =
    toImageOutputRef(
        page,
        rendered.width,
        rendered.height,
        intent.format,
        intent.sizePreset,
        intent.customMaxDimension,
    )

private fun SavedMediaOutput.toImageOutputRef(
    page: Int,
    width: Int,
    height: Int,
    format: ImageExportFormat,
    sizePreset: ImageSizePreset?,
    customMaxDimension: Int?,
): ImageOutputRef =
    ImageOutputRef(
        page = page,
        uri = uri.toString(),
        displayName = displayName,
        mimeType = mimeType,
        ownerPackageName = ownerPackageName,
        byteLength = byteLength,
        sha256 = sha256,
        pending = pending,
        width = width,
        height = height,
        format = format,
        sizePreset = sizePreset,
        customMaxDimension = customMaxDimension,
    )

private fun PdfOutputRef.toSavedMediaOutput(): SavedMediaOutput =
    SavedMediaOutput(
        uri = uri.toUri(),
        displayName = requireNotNull(displayName),
        mimeType = requireNotNull(mimeType),
        ownerPackageName = requireNotNull(ownerPackageName),
        byteLength = requireNotNull(byteLength),
        sha256 = requireNotNull(sha256),
        pending = pending,
    )

private fun ImageOutputRef.toSavedMediaOutput(): SavedMediaOutput =
    SavedMediaOutput(
        uri = uri.toUri(),
        displayName = requireNotNull(displayName),
        mimeType = requireNotNull(mimeType),
        ownerPackageName = requireNotNull(ownerPackageName),
        byteLength = requireNotNull(byteLength),
        sha256 = requireNotNull(sha256),
        pending = pending,
    )

internal fun mediaPublishResultIsAcceptable(
    updateCount: Int,
    observedPending: Boolean,
    sameIdentity: Boolean,
): Boolean =
    updateCount in 0..1 && !observedPending && sameIdentity

internal fun publishedMediaIdentityIsAcceptable(
    sameUri: Boolean,
    safeDisplayName: Boolean,
    sameMimeType: Boolean,
    sameOwner: Boolean,
    sameByteLength: Boolean,
    sameSha256: Boolean,
): Boolean =
    sameUri &&
        safeDisplayName &&
        sameMimeType &&
        sameOwner &&
        sameByteLength &&
        sameSha256

internal fun pendingMediaReconciliationIdentityIsAcceptable(
    observedPending: Boolean,
    sameUri: Boolean,
    sameDisplayName: Boolean,
    safeDisplayName: Boolean,
    sameMimeType: Boolean,
    sameOwner: Boolean,
    sameByteLength: Boolean,
    sameSha256: Boolean,
): Boolean =
    publishedMediaIdentityIsAcceptable(
        sameUri = sameUri,
        safeDisplayName = if (observedPending) sameDisplayName else safeDisplayName,
        sameMimeType = sameMimeType,
        sameOwner = sameOwner,
        sameByteLength = sameByteLength,
        sameSha256 = sameSha256,
    )

internal fun replacementWithScratchCleanupWarning(
    result: OutputReplacementResult,
    cleanupFailed: Boolean,
): OutputReplacementResult {
    if (!cleanupFailed) return result
    val warning = UiMessage(R.string.output_scratch_cleanup_failed)
    return result.copy(
        scan = result.scan.copy(warnings = (result.scan.warnings + warning).distinct()),
        warnings = (result.warnings + warning).distinct(),
    )
}

private fun OutputMetadata.hasReplacementCleanupPending(): Boolean =
    stagedPdf != null || stagedImages.isNotEmpty() ||
        retiredPdf != null || retiredImages.isNotEmpty()

private data class VerifiedSafOutput(
    val uri: Uri,
    val treeUri: Uri,
    val displayName: String,
    val mimeType: String,
    val fingerprint: OutputFingerprint,
) {
    fun toSavedPdfOutput(warning: UiMessage? = null): SavedPdfOutput =
        SavedPdfOutput(
            uri = uri,
            treeUri = treeUri,
            warning = warning,
            displayName = displayName,
            mimeType = mimeType,
            byteLength = fingerprint.byteLength,
            sha256 = fingerprint.sha256,
        )

    fun toPdfOutputRef(): PdfOutputRef =
        PdfOutputRef(
            uri = uri.toString(),
            treeUri = treeUri.toString(),
            displayName = displayName,
            mimeType = mimeType,
            byteLength = fingerprint.byteLength,
            sha256 = fingerprint.sha256,
        )

    fun toImageOutputRef(
        page: Int,
        rendered: RenderedImageExport,
        intent: PersistedImageExportIntent,
    ): ImageOutputRef =
        ImageOutputRef(
            page = page,
            uri = uri.toString(),
            treeUri = treeUri.toString(),
            displayName = displayName,
            mimeType = mimeType,
            byteLength = fingerprint.byteLength,
            sha256 = fingerprint.sha256,
            width = rendered.width,
            height = rendered.height,
            format = intent.format,
            sizePreset = intent.sizePreset,
            customMaxDimension = intent.customMaxDimension,
        )
}

private data class PersistedImageExportIntent(
    val format: ImageExportFormat,
    val sizePreset: ImageSizePreset?,
    val customMaxDimension: Int?,
    val treeUri: String?,
)

private data class StagedImageOutput(
    val rendered: RenderedImageExport,
    val intent: PersistedImageExportIntent,
)

private class SafOutputCreationFailure(
    val outputCreated: Boolean,
    cause: Throwable,
) : IOException("SAF output creation failed", cause)

internal data class FitRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
)

internal data class CachedScanBuild(
    val cached: CachedScan,
    val pdf: ScanPdfBuildResult,
)

internal data class ProtectedScanPages(
    val sourcePages: List<File>,
    val renderedPages: List<File>,
    val dimensions: List<JpegDimensions>,
)

internal fun scanPageFileName(
    baseName: String,
    pageNumber: Int,
): String {
    require(baseName.isNotBlank()) { "Scan base name must not be blank" }
    require(pageNumber > 0) { "Page number must be positive" }
    val page = pageNumber.toString().padStart(2, '0')
    return "${baseName}_${page}.jpg"
}

internal fun scanSourcePageFileName(
    baseName: String,
    pageNumber: Int,
): String {
    require(baseName.isNotBlank()) { "Scan base name must not be blank" }
    require(pageNumber > 0) { "Page number must be positive" }
    val page = pageNumber.toString().padStart(2, '0')
    return "${baseName}_source_${page}.jpg"
}

internal fun scanPdfFileName(baseName: String): String {
    require(baseName.isNotBlank()) { "Scan base name must not be blank" }
    return "$baseName.pdf"
}

internal fun fitRect(
    sourceWidth: Int,
    sourceHeight: Int,
    targetWidth: Int,
    targetHeight: Int,
): FitRect {
    require(sourceWidth > 0 && sourceHeight > 0) { "Source dimensions must be positive" }
    require(targetWidth > 0 && targetHeight > 0) { "Target dimensions must be positive" }
    val scale = min(targetWidth.toFloat() / sourceWidth, targetHeight.toFloat() / sourceHeight)
    val width = sourceWidth * scale
    val height = sourceHeight * scale
    val left = (targetWidth - width) / 2f
    val top = (targetHeight - height) / 2f
    return FitRect(left, top, left + width, top + height)
}

internal fun thumbnailSampleSize(width: Int, height: Int, maxSize: Int): Int {
    require(width > 0 && height > 0) { "Image dimensions must be positive" }
    require(maxSize > 0) { "Maximum thumbnail size must be positive" }
    val longestSide = maxOf(width, height).toLong()
    var sampleSize = 1L
    while ((longestSide + sampleSize - 1L) / sampleSize > maxSize.toLong()) {
        require(sampleSize <= Int.MAX_VALUE / 2L) { "Required sample size is too large" }
        sampleSize *= 2
    }
    return sampleSize.toInt()
}

internal fun pdfPageSampleSize(width: Int, height: Int): Int =
    thumbnailSampleSize(width, height, PDF_MAX_BITMAP_SIDE)

internal fun shareCacheEntriesToPrune(children: List<File>, keep: Int): List<File> {
    require(keep >= 0) { "Share cache retention must not be negative" }
    return children
        .sortedWith(
            compareByDescending<File> { it.lastModified() }
                .thenBy { it.name },
        ).drop(keep)
}

internal fun writeMarkedSourcePages(
    sourcePages: List<File>,
    workDirectory: File,
    derivedBaseName: String,
    selectedPageIndex: Int,
    isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
    renderSelectedPage: (File, File) -> Unit,
): List<File> {
    require(sourcePages.isNotEmpty()) { "Marked scan has no source pages" }
    require(selectedPageIndex in sourcePages.indices) { "Marked scan page is invalid" }
    require(isSafeCacheId(derivedBaseName)) { "Marked scan name is unsafe" }
    if (!workDirectory.isDirectory) throw IOException("Marked scan work directory is unavailable")
    val created = mutableListOf<File>()
    try {
        return sourcePages.mapIndexed { index, source ->
            if (isCancelled()) throw CancellationException("Page editing cancelled")
            if (!source.isFile) throw IOException("Marked scan source page is unavailable")
            File(workDirectory, scanSourcePageFileName(derivedBaseName, index + 1)).also { target ->
                if (target.exists()) throw IOException("Marked scan source target already exists")
                created += target
                if (index == selectedPageIndex) {
                    renderSelectedPage(source, target)
                } else {
                    copyDerivedSourcePage(source, target, isCancelled)
                }
                if (!target.isFile || target.length() <= 0L) {
                    throw IOException("Marked scan source page is incomplete")
                }
            }
        }
    } catch (failure: Throwable) {
        created.asReversed().forEach { file ->
            try {
                Files.deleteIfExists(file.toPath())
            } catch (cleanupFailure: Exception) {
                failure.addSuppressed(cleanupFailure)
            }
        }
        throw failure
    }
}

internal fun writeRedactedPages(
    renderedPages: List<File>,
    workDirectory: File,
    derivedBaseName: String,
    regionsByPage: Map<Int, List<NormalizedRect>>,
    isCancelled: () -> Boolean,
    renderPage: (File, File, List<NormalizedRect>, () -> Boolean) -> JpegDimensions =
        ::renderRedactedJpeg,
): ProtectedScanPages =
    writeRedactedPages(
        renderedPages = renderedPages,
        workDirectory = workDirectory,
        derivedBaseName = derivedBaseName,
        regionsByPage = regionsByPage,
        strokesByPage = emptyMap(),
        isCancelled = isCancelled,
    ) { source, destination, regions, _, cancelled ->
        renderPage(source, destination, regions, cancelled)
    }

internal fun writeRedactedPages(
    renderedPages: List<File>,
    workDirectory: File,
    derivedBaseName: String,
    regionsByPage: Map<Int, List<NormalizedRect>>,
    strokesByPage: Map<Int, List<RedactionStroke>>,
    isCancelled: () -> Boolean,
    renderPage: (
        File,
        File,
        List<NormalizedRect>,
        List<RedactionStroke>,
        () -> Boolean,
    ) -> JpegDimensions = ::renderRedactedJpeg,
): ProtectedScanPages {
    require(renderedPages.size in 1..MAX_SCAN_PAGES) { "Protected scan page count is invalid" }
    require(isSafeCacheId(derivedBaseName)) { "Protected scan name is unsafe" }
    require(
        regionsByPage.isNotEmpty() || strokesByPage.isNotEmpty(),
    ) { "Protected scan has no redactions" }
    require(
            regionsByPage.all { (page, regions) ->
                page in renderedPages.indices &&
                    regions.isNotEmpty() &&
                    regions.size <= MAX_SAFE_SHARE_SUGGESTIONS_PER_PAGE
            } &&
            strokesByPage.all { (page, strokes) ->
                page in renderedPages.indices && strokes.isNotEmpty()
            },
    ) { "Protected scan regions are invalid" }
    validateRedactionStrokes(strokesByPage.values.flatten())
    if (!workDirectory.isDirectory) throw IOException("Protected scan work directory is unavailable")
    renderedPages.forEach { page ->
        if (!page.isFile || page.length() <= 0L) {
            throw IOException("Protected scan rendered page is unavailable")
        }
    }
    val sources = ArrayList<File>(renderedPages.size)
    val rendered = ArrayList<File>(renderedPages.size)
    val dimensions = ArrayList<JpegDimensions>(renderedPages.size)
    val created = ArrayList<File>(renderedPages.size * 2)
    try {
        renderedPages.forEachIndexed { index, page ->
            if (isCancelled()) throw CancellationException("Protected scan creation cancelled")
            val source = File(workDirectory, scanSourcePageFileName(derivedBaseName, index + 1))
            if (source.exists()) throw IOException("Protected scan source target already exists")
            created += source
            val bounds =
                renderPage(
                    page,
                    source,
                    regionsByPage[index].orEmpty(),
                    strokesByPage[index].orEmpty(),
                    isCancelled,
                )
            if (
                bounds.width <= 0 ||
                    bounds.height <= 0 ||
                    !source.isFile ||
                    source.length() <= 0L
            ) {
                throw IOException("Protected scan source page is incomplete")
            }
            if (isCancelled()) throw CancellationException("Protected scan creation cancelled")
            val output = File(workDirectory, scanPageFileName(derivedBaseName, index + 1))
            copyDerivedSourcePage(source, output, isCancelled)
            created += output
            if (isCancelled()) throw CancellationException("Protected scan creation cancelled")
            sources += source
            rendered += output
            dimensions += bounds
        }
        return ProtectedScanPages(sources, rendered, dimensions)
    } catch (failure: Throwable) {
        created.asReversed().forEach { file ->
            try {
                Files.deleteIfExists(file.toPath())
            } catch (cleanupFailure: Exception) {
                failure.addSuppressed(cleanupFailure)
            }
        }
        throw failure
    }
}

internal fun buildProtectedScanPdf(
    output: File,
    pages: List<File>,
    dimensions: List<JpegDimensions>,
    target: PdfSizeTarget,
    isCancelled: () -> Boolean,
    renderSampledPage: ((File, File, PdfProfile) -> RenderedJpeg)? = null,
    pageWords: List<List<OcrElement>> = emptyList(),
): ScanPdfBuildResult {
    require(pages.isNotEmpty() && pages.size == dimensions.size) {
        "Protected PDF pages are incomplete"
    }
    val buildPages =
        pages.mapIndexed { index, page ->
            val bounds = dimensions[index]
            require(bounds.width > 0 && bounds.height > 0) {
                "Protected PDF page dimensions are invalid"
            }
            ScanPdfBuildPage(
                longestEdge = maxOf(bounds.width, bounds.height),
                renderJpeg = { workingDirectory, profile ->
                    if (profile.sampleMultiplier == 1 && profile.jpegQuality == null) {
                        JpegPdfPage(page, bounds.width, bounds.height)
                    } else {
                        val destination = File(workingDirectory, "page-${index + 1}.jpg")
                        val rendered =
                            renderSampledPage?.invoke(page, destination, profile)
                                ?: ScanAppearanceRenderer.renderJpeg(
                                    source = page,
                                    destination = destination,
                                    appearance =
                                        ScanAppearance(
                                            ScanColorMode.Natural,
                                            intensity = 0,
                                            shadows = 0,
                                        ),
                                    minimumSampleSize = profile.sampleMultiplier,
                                    jpegQuality = profile.jpegQuality,
                                    isCancelled = isCancelled,
                                )
                        JpegPdfPage(
                            destination,
                            rendered.width,
                            rendered.height,
                            physicalWidthPixels = bounds.width,
                            physicalHeightPixels = bounds.height,
                        )
                    }
                },
                createBitonal = { error("Protected PDF does not use bitonal encoding") },
            )
        }
    return buildScanPdf(
        output, buildPages, target, bitonalEligible = false, isCancelled, pageWords,
    )
}

internal fun buildAppearanceVariantPdf(
    output: File,
    sourcePages: List<File>,
    renderedPages: List<File>,
    renderedDimensions: List<JpegDimensions>,
    appearance: ScanAppearance,
    target: PdfSizeTarget,
    selectedPageIndex: Int?,
    isCancelled: () -> Boolean,
    renderFlattenedSampledPage: ((File, File, PdfProfile) -> RenderedJpeg)? = null,
    pageWords: List<List<OcrElement>> = emptyList(),
): ScanPdfBuildResult =
    if (selectedPageIndex == null) {
        buildScanPdfFromPages(
            output = output,
            sourcePages = sourcePages,
            renderedPages = renderedPages,
            appearance = appearance,
            target = target,
            isCancelled = isCancelled,
            pageWords = pageWords,
        )
    } else {
        buildProtectedScanPdf(
            output = output,
            pages = renderedPages,
            dimensions = renderedDimensions,
            target = target,
            isCancelled = isCancelled,
            pageWords = pageWords,
            renderSampledPage = renderFlattenedSampledPage,
        )
    }

internal fun buildReplacementScanPdf(
    output: File,
    sourcePages: List<File>,
    renderedPages: List<File>,
    renderedDimensions: List<JpegDimensions>,
    appearance: ScanAppearance,
    target: PdfSizeTarget,
    isCancelled: () -> Boolean,
    renderFlattenedSampledPage: ((File, File, PdfProfile) -> RenderedJpeg)? = null,
    pageWords: List<List<OcrElement>> = emptyList(),
): ScanPdfBuildResult =
    if (appearance == googleScannerAppearanceSettings().selected()) {
        buildProtectedScanPdf(
            output = output,
            pages = renderedPages,
            dimensions = renderedDimensions,
            target = target,
            isCancelled = isCancelled,
            pageWords = pageWords,
            renderSampledPage = renderFlattenedSampledPage,
        )
    } else {
        buildScanPdfFromPages(
            output = output,
            sourcePages = sourcePages,
            renderedPages = renderedPages,
            appearance = appearance,
            target = target,
            isCancelled = isCancelled,
            pageWords = pageWords,
        )
    }

internal fun copyDerivedSourcePage(
    source: File,
    target: File,
    isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
) {
    val sourceBytes = source.length()
    if (!source.isFile || sourceBytes <= 0L) {
        throw IOException("Derived scan source page is unavailable")
    }
    if (target.exists()) throw IOException("Derived scan source target already exists")
    if (isCancelled()) throw CancellationException("Page copy cancelled")
    try {
        scanCacheOutput(target).use { output ->
            source.inputStream().use { copyBoundedInput(it, output, sourceBytes, isCancelled) }
            output.fd.sync()
        }
        if (isCancelled()) throw CancellationException("Page copy cancelled")
        if (!target.isFile || target.length() != sourceBytes || source.length() != sourceBytes) {
            throw IOException("Derived scan source page is incomplete")
        }
    } catch (failure: Throwable) {
        try {
            Files.deleteIfExists(target.toPath())
        } catch (cleanupFailure: Exception) {
            failure.addSuppressed(cleanupFailure)
        }
        throw failure
    }
}

private fun normalizeScannerPageOrientation(
    page: File,
    orientation: ImageExifOrientation,
    isCancelled: () -> Boolean,
) {
    if (orientation == ImageExifOrientation.Normal) return
    val sourceDimensions = readJpegDimensions(page)
    if (
        !canNormalizeScannerOrientationWithoutDownsampling(
            sourceDimensions.width,
            sourceDimensions.height,
        )
    ) return
    val rotated = File(requireNotNull(page.parentFile), ".${page.name}.orientation.jpg")
    if (rotated.exists()) throw IOException("Scanner orientation target already exists")
    try {
        val rendered =
            renderImageExport(
                source = page,
                destination = rotated,
                options = ResolvedImageExport(ImageExportFormat.Jpeg, null, null),
                isCancelled = isCancelled,
                orientationOverride = orientation,
            )
        moveScanCacheFile(
            rotated.toPath(),
            page.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
        val dimensions = readJpegDimensions(page)
        if (dimensions.width != rendered.width || dimensions.height != rendered.height) {
            throw IOException("Scanner orientation output dimensions changed")
        }
    } finally {
        Files.deleteIfExists(rotated.toPath())
    }
}

internal fun canNormalizeScannerOrientationWithoutDownsampling(
    width: Int,
    height: Int,
): Boolean =
    width in 1..MAX_IMAGE_EXPORT_DIMENSION &&
        height in 1..MAX_IMAGE_EXPORT_DIMENSION &&
        width.toLong() * height <= MAX_IMAGE_EXPORT_PIXELS

private data class ParsedCacheEntry(
    val directory: File,
    val recent: RecentScan,
    val cached: CachedScan,
    val outputs: OutputMetadata?,
    val outputMetadataReadResult: OutputMetadataReadResult,
    val provisional: Boolean,
    val preserveParent: Boolean,
)

private fun readCacheOutputMetadata(
    directory: File,
    cacheId: String,
    pageCount: Int,
): OutputMetadataReadResult = readOutputMetadataResult(directory, cacheId, pageCount)

private fun cacheEntryHasUnresolvedDurableState(entry: ParsedCacheEntry): Boolean {
    if (
        Files.isRegularFile(
            File(entry.directory, PROVISIONAL_OUTPUT_CREATE_FILE_NAME).toPath(),
            LinkOption.NOFOLLOW_LINKS,
        )
    ) {
        return true
    }
    val metadata =
        when (val result = entry.outputMetadataReadResult) {
            is OutputMetadataReadResult.Valid -> result.metadata
            OutputMetadataReadResult.Invalid,
            OutputMetadataReadResult.Failed,
            -> return true
        }
    return metadata.pdf?.pending == true ||
        metadata.images.any(ImageOutputRef::pending) ||
        metadata.stagedPdf != null ||
        metadata.stagedImages.isNotEmpty() ||
        metadata.retiredPdf != null ||
        metadata.retiredImages.isNotEmpty()
}

internal fun nextDerivedCacheId(
    sourceCacheId: String,
    suffix: String,
    existingCacheIds: Set<String>,
): String {
    require(isSafeCacheId(sourceCacheId)) { "Source cache ID is unsafe" }
    require(isSafeCacheId(suffix)) { "Derived cache suffix is unsafe" }
    val base = "${sourceCacheId}_$suffix"
    require(isSafeCacheId(base)) { "Derived cache ID is unsafe" }
    if (base !in existingCacheIds) return base
    var number = 2
    while (number < Int.MAX_VALUE) {
        val candidate = "${base}_$number"
        if (candidate !in existingCacheIds) return candidate
        number++
    }
    throw IOException("No derived cache ID is available")
}

internal fun openCachedScanInRoot(root: File, cacheId: String): CachedScan? {
    if (!isSafeCacheId(cacheId)) return null
    val safeRoot = ensureShareRoot(root)
    maintainPendingDirectories(safeRoot)
    val directory = File(safeRoot, cacheId).absoluteFile
    return readCacheEntry(safeRoot, directory, cacheId)?.cached
}

internal fun deleteRecentScanInRoot(
    root: File,
    cacheId: String,
    moveEntry: (Path, Path) -> Unit = ::moveCacheEntryAtomically,
    deleteTree: (File) -> Boolean = ::deleteTreeWithoutFollowingLinks,
): Boolean {
    if (!isSafeCacheId(cacheId)) return false
    val safeRoot = ensureShareRoot(root)
    try {
        maintainPendingDirectories(safeRoot)
    } catch (_: IOException) {
        return false
    } catch (_: SecurityException) {
        return false
    }
    val directory = File(safeRoot, cacheId).absoluteFile
    if (readCacheEntry(safeRoot, directory, cacheId) == null) {
        return !Files.exists(directory.toPath(), LinkOption.NOFOLLOW_LINKS)
    }
    val pending = File(safeRoot, "$REMOVE_PENDING_PREFIX${UUID.randomUUID()}").absoluteFile
    if (!isDirectChild(safeRoot, pending) || pending.exists()) return false
    return try {
        moveEntry(directory.toPath(), pending.toPath())
        deleteTree(pending)
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

internal fun listRecentScansInRoot(
    root: File,
    protectedCacheIds: Set<String> = emptySet(),
    maxEntries: Int = MAX_SHARE_CACHE_SCANS,
    maxBytes: Long = MAX_RETAINED_SCAN_BYTES,
    readOutputMetadata: (File, String, Int) -> OutputMetadataReadResult =
        ::readCacheOutputMetadata,
): List<RecentScan> {
    require(maxEntries >= 0) { "Recent scan retention must not be negative" }
    require(protectedCacheIds.all(::isSafeCacheId)) { "Protected cache ID is unsafe" }
    val safeRoot = ensureShareRoot(root)
    maintainPendingDirectories(safeRoot)
    return pruneRecentEntries(
        safeRoot,
        protectedCacheIds,
        maxEntries,
        maxBytes,
        readOutputMetadata,
    ).map(ParsedCacheEntry::recent)
}

internal fun recoverPendingRecentRemovalsInRoot(
    root: File,
    deleteTree: (File) -> Boolean = ::deleteTreeWithoutFollowingLinks,
): Boolean {
    val safeRoot = ensureShareRoot(root)
    if (!recoverPendingRemovalDirectories(safeRoot, deleteTree)) return false
    maintainPendingDirectories(safeRoot, recoverRemovals = false)
    var recoveredAll = true
    readCacheEntries(safeRoot)
        .filter { it.outputs?.removeRecentPending == true }
        .forEach { entry ->
            val outputs = checkNotNull(entry.outputs)
            if (outputs.pdf != null || outputs.images.isNotEmpty()) {
                try {
                    rewriteOutputMetadata(
                        entry.directory, entry.recent.cacheId, outputs.entryId, entry.recent.pageCount,
                    ) { it.copy(removeRecentPending = false) }
                } catch (_: IOException) {
                    recoveredAll = false
                } catch (_: SecurityException) {
                    recoveredAll = false
                }
                return@forEach
            }
            if (
                !deleteRecentScanInRoot(
                    safeRoot,
                    entry.recent.cacheId,
                    deleteTree = deleteTree,
                )
            ) {
                recoveredAll = false
            }
        }
    return recoveredAll
}

private fun publishCacheEntryInRoot(
    root: File,
    workDir: File,
    finalDir: File,
    protectedCacheIds: Set<String> = emptySet(),
    maxEntries: Int = MAX_SHARE_CACHE_SCANS,
    moveEntry: (Path, Path) -> Unit,
    maxBytes: Long = MAX_RETAINED_SCAN_BYTES,
    readOutputMetadata: (File, String, Int) -> OutputMetadataReadResult =
        ::readCacheOutputMetadata,
): CachedScan {
    require(maxEntries > 0) { "Recent scan retention must be positive for publishing" }
    require(protectedCacheIds.all(::isSafeCacheId)) { "Protected cache ID is unsafe" }
    val safeRoot = ensureShareRoot(root)
    val work = workDir.absoluteFile
    val final = finalDir.absoluteFile
    val cacheId = final.name
    if (
        !isSafeCacheId(cacheId) ||
            !isDirectChild(safeRoot, final) ||
            final.exists() ||
            !isCreatePendingDirectory(safeRoot, work)
    ) {
        throw IOException("Cache publication path is unsafe")
    }

    var published = false
    try {
        maintainPendingDirectories(safeRoot, work)
        val pending =
            readCacheEntry(safeRoot, work, cacheId, readOutputMetadata)
                ?: throw IOException("Pending cache entry is incomplete")
        ensureOutputMetadata(
            directory = work,
            cacheId = cacheId,
            pageCount = pending.cached.pages.size,
            createdAtEpochMs = System.currentTimeMillis(),
        )
        readCacheEntry(safeRoot, work, cacheId, readOutputMetadata)
            ?: throw IOException("Pending cache metadata is incomplete")
        val candidateBytes = cacheDirectoryBytes(work)
        if (candidateBytes > maxBytes) {
            throw IOException("Scan exceeds the retained cache byte limit")
        }
        val entries = readCacheEntries(safeRoot, readOutputMetadata = readOutputMetadata)
        val removals = when {
            !pending.provisional ->
                entriesToPrune(entries, protectedCacheIds, maxEntries - 1, maxBytes - candidateBytes)
            // Legacy entries without appearance settings cannot become checkpoints.
            pending.cached.appearanceSettings == null -> emptyList()
            else -> {
                // Check capacity before handing off the checkpoint. Activation rechecks and prunes.
                val parent = checkpointParent(pending) { entries }
                entriesToPrune(entries, parent.protectedCacheIds, maxEntries - 1, maxBytes - candidateBytes)
                emptyList()
            }
        }
        cleanDisposablePendingDirectories(safeRoot, work)
        moveEntry(work.toPath(), final.toPath())
        published = true
        val cached = readCacheEntry(safeRoot, final, cacheId, readOutputMetadata)?.cached
            ?: throw IOException("Published cache entry is incomplete")
        commitCacheEntryRemovals(safeRoot, cacheId, removals, moveEntry)
        return cached
    } catch (failure: Throwable) {
        var reportedFailure = failure
        val cleanupTarget = if (published || (!work.exists() && final.exists())) final else work
        if (
            isDirectChild(safeRoot, cleanupTarget) &&
                cleanupTarget.exists() &&
                !deleteTreeWithoutFollowingLinks(cleanupTarget)
        ) {
            reportedFailure.addSuppressed(
                IOException("Incomplete cache publication could not be deleted"),
            )
        }
        throw reportedFailure
    }
}

private fun publishProvisionalCacheEntryInRoot(
    root: File,
    workDir: File,
    finalDir: File,
    moveEntry: (Path, Path) -> Unit,
    maxBytes: Long,
    readOutputMetadata: (File, String, Int) -> OutputMetadataReadResult,
): CachedScan {
    val safeRoot = ensureShareRoot(root)
    val work = workDir.absoluteFile
    if (!isCreatePendingDirectory(safeRoot, work)) {
        throw IOException("Provisional cache publication path is unsafe")
    }
    try {
        val marker = File(work, PROVISIONAL_CACHE_MARKER)
        if (!marker.createNewFile()) {
            throw IOException("Reserved provisional cache marker already exists")
        }
        return publishCacheEntryInRoot(
            root = safeRoot,
            workDir = work,
            finalDir = finalDir,
            moveEntry = moveEntry,
            maxBytes = maxBytes,
            readOutputMetadata = readOutputMetadata,
        )
    } catch (failure: Throwable) {
        if (work.exists() && !deleteTreeWithoutFollowingLinks(work)) {
            failure.addSuppressed(IOException("Failed provisional cache could not be deleted"))
        }
        throw failure
    }
}

private fun activateProvisionalCacheEntryInRoot(
    root: File,
    candidateCacheId: String,
    retireCacheId: String?,
    protectedCacheIds: Set<String>,
    maxEntries: Int,
    moveEntry: (Path, Path) -> Unit,
    maxBytes: Long,
    readOutputMetadata: (File, String, Int) -> OutputMetadataReadResult =
        ::readCacheOutputMetadata,
): CachedScan {
    require(maxEntries > 0) { "Recent scan retention must be positive for activation" }
    require(protectedCacheIds.all(::isSafeCacheId)) { "Protected cache ID is unsafe" }
    val safeRoot = ensureShareRoot(root)
    maintainPendingDirectories(safeRoot)
    if (!isSafeCacheId(candidateCacheId)) throw IOException("Candidate cache ID is unsafe")
    val candidateDirectory = File(safeRoot, candidateCacheId).absoluteFile
    val candidate = readCacheEntry(safeRoot, candidateDirectory, candidateCacheId, readOutputMetadata)
        ?.takeIf(ParsedCacheEntry::provisional)
        ?: throw IOException("Provisional cache entry is unavailable")
    var activated: CachedScan? = null
    try {
        val candidateBytes = cacheDirectoryBytes(candidateDirectory)
        if (candidateBytes > maxBytes) {
            throw IOException("Scan exceeds the retained cache byte limit")
        }
        val entriesToRemove =
            activationEntriesToRemove(
                safeRoot,
                retireCacheId,
                candidate.cached.lineageCacheId,
                protectedCacheIds,
                maxEntries - 1,
                maxBytes - candidateBytes,
                readOutputMetadata,
            )
        commitCacheEntryRemovals(
            root = safeRoot,
            publishedCacheId = candidateCacheId,
            entries = entriesToRemove,
            moveEntry = moveEntry,
            preservePublishedOnRollback = true,
        ) {
            Files.delete(File(candidateDirectory, PROVISIONAL_CACHE_MARKER).toPath())
            activated =
                readCacheEntry(
                    safeRoot,
                    candidateDirectory,
                    candidateCacheId,
                    readOutputMetadata,
                )
                    ?.takeUnless(ParsedCacheEntry::provisional)
                    ?.cached
                    ?: throw IOException("Activated cache entry is incomplete")
        }
        return checkNotNull(activated)
    } catch (failure: Throwable) {
        try {
            ensureProvisionalCacheMarker(safeRoot, candidateCacheId)
        } catch (restoreFailure: Exception) {
            failure.addSuppressed(restoreFailure)
        }
        throw failure
    }
}

private fun isProvisionalCacheEntryInRoot(root: File, cacheId: String): Boolean {
    if (!isSafeCacheId(cacheId)) return false
    val safeRoot = ensureShareRoot(root)
    maintainPendingDirectories(safeRoot)
    return readCacheEntry(safeRoot, File(safeRoot, cacheId).absoluteFile, cacheId)?.provisional == true
}

private fun reconcileProvisionalCacheEntriesInRoot(
    root: File,
    authoritativeCacheId: String?,
) {
    val safeRoot = ensureShareRoot(root)
    maintainPendingDirectories(safeRoot)
    val entries = readCacheEntries(safeRoot, includeProvisional = true)
    if (authoritativeCacheId != null) {
        if (
            !isSafeCacheId(authoritativeCacheId) ||
                entries.none {
                    it.provisional && it.recent.cacheId == authoritativeCacheId
                }
        ) {
            throw IOException("Authoritative provisional cache entry is unavailable")
        }
    }
    entries
        .filter {
            it.provisional && it.recent.cacheId != authoritativeCacheId
        }.forEach { entry ->
            if (!deleteTreeWithoutFollowingLinks(entry.directory)) {
                throw IOException("Orphaned provisional cache entry could not be deleted")
            }
        }
}

private fun activateCheckpointProvisionalCacheEntryInRoot(
    root: File,
    candidateCacheId: String,
    maxEntries: Int,
    moveEntry: (Path, Path) -> Unit,
    maxBytes: Long,
    readOutputMetadata: (File, String, Int) -> OutputMetadataReadResult =
        ::readCacheOutputMetadata,
): CachedScan {
    val safeRoot = ensureShareRoot(root)
    maintainPendingDirectories(safeRoot)
    if (!isSafeCacheId(candidateCacheId)) throw IOException("Candidate cache ID is unsafe")
    val candidate =
        readCacheEntry(
            safeRoot,
            File(safeRoot, candidateCacheId).absoluteFile,
            candidateCacheId,
            readOutputMetadata,
    ) ?: throw IOException("Checkpoint cache entry is unavailable")
    if (!candidate.provisional) return candidate.cached
    if (candidate.cached.appearanceSettings == null) {
        throw IOException("Provisional cache appearance authority is unavailable")
    }
    val parent = checkpointParent(candidate) {
        readCacheEntries(safeRoot, readOutputMetadata = readOutputMetadata)
    }
    return activateProvisionalCacheEntryInRoot(
        root = safeRoot,
        candidateCacheId = candidateCacheId,
        retireCacheId = parent.retireCacheId,
        protectedCacheIds = parent.protectedCacheIds,
        maxEntries = maxEntries,
        moveEntry = moveEntry,
        maxBytes = maxBytes,
        readOutputMetadata = readOutputMetadata,
    )
}

private data class CheckpointParent(
    val retireCacheId: String? = null,
    val protectedCacheIds: Set<String> = emptySet(),
)

private fun checkpointParent(
    candidate: ParsedCacheEntry,
    entries: () -> List<ParsedCacheEntry>,
): CheckpointParent {
    val parentCacheId = candidate.cached.parentCacheId
    val parentEntryId = candidate.cached.parentEntryId
    if (candidate.preserveParent && (parentCacheId == null || parentEntryId == null)) {
        throw IOException("Preserved provisional cache parent is unavailable")
    }
    if (parentCacheId == null && parentEntryId == null) return CheckpointParent()
    if (parentCacheId == null || parentEntryId == null) {
        throw IOException("Provisional cache parent generation is incomplete")
    }
    val parent = entries().singleOrNull { it.recent.cacheId == parentCacheId } ?: return CheckpointParent()
    val sameGeneration = parent.cached.entryId == parentEntryId
    if (sameGeneration && parent.cached.lineageCacheId != candidate.cached.lineageCacheId) {
        throw IOException("Provisional cache parent belongs to another lineage")
    }
    return if (
        sameGeneration && !candidate.preserveParent &&
            parent.outputs?.let { it.pdf == null && it.images.isEmpty() } == true &&
            !cacheEntryHasUnresolvedDurableState(parent)
    ) {
        CheckpointParent(retireCacheId = parentCacheId)
    } else {
        CheckpointParent(protectedCacheIds = setOf(parentCacheId))
    }
}

private fun activationEntriesToRemove(
    root: File,
    retireCacheId: String?,
    candidateLineageCacheId: String,
    protectedCacheIds: Set<String>,
    activeCapacity: Int,
    maxBytes: Long,
    readOutputMetadata: (File, String, Int) -> OutputMetadataReadResult,
): List<ParsedCacheEntry> {
    require(activeCapacity >= 0) { "Active cache capacity must not be negative" }
    if (retireCacheId != null && !isSafeCacheId(retireCacheId)) {
        throw IOException("Retired cache ID is unsafe")
    }
    if (retireCacheId != null && retireCacheId in protectedCacheIds) {
        throw IOException("Retired cache entry cannot also be protected")
    }
    val entries = readCacheEntries(root, readOutputMetadata = readOutputMetadata)
    val retired =
        retireCacheId?.let { id ->
            val entry =
                entries.singleOrNull { it.recent.cacheId == id }
                    ?: throw IOException("Retired cache entry is unavailable")
            if (entry.cached.lineageCacheId != candidateLineageCacheId) {
                throw IOException("Retired cache entry belongs to another lineage")
            }
            if (cacheEntryHasUnresolvedDurableState(entry)) {
                throw IOException("Retired cache entry has unresolved durable state")
            }
            entry
        }
    val remaining = entries.filterNot { it === retired }
    return listOfNotNull(retired) +
        entriesToPrune(remaining, protectedCacheIds, activeCapacity, maxBytes)
}

private fun commitCacheEntryRemovals(
    root: File,
    publishedCacheId: String,
    entries: List<ParsedCacheEntry>,
    moveEntry: (Path, Path) -> Unit,
    preservePublishedOnRollback: Boolean = false,
    beforeCommit: () -> Unit = {},
) {
    if (entries.isEmpty()) {
        beforeCommit()
        return
    }
    val recoveryDirectory = File(root, "$RECOVERY_PENDING_PREFIX$publishedCacheId")
    val deleteDirectory = File(root, "$DELETE_PENDING_PREFIX$publishedCacheId")
    val commitMarker = File(root, "$COMMITTED_PRUNE_PREFIX$publishedCacheId")
    if (
        recoveryDirectory.exists() ||
            deleteDirectory.exists() ||
            commitMarker.exists() ||
            !recoveryDirectory.mkdir()
    ) {
        throw IOException("Recent scan recovery directory could not be created")
    }
    if (
        preservePublishedOnRollback &&
            !File(recoveryDirectory, ACTIVATION_ROLLBACK_MARKER).createNewFile()
    ) {
        deleteTreeWithoutFollowingLinks(recoveryDirectory)
        throw IOException("Activation recovery marker could not be created")
    }
    var committed = false
    try {
        entries.forEach { entry ->
            if (readCacheEntry(root, entry.directory, entry.recent.cacheId) == null) {
                if (!entry.directory.exists()) return@forEach
                throw IOException("Recent scan changed before pruning")
            }
            moveEntry(
                entry.directory.toPath(),
                File(recoveryDirectory, entry.recent.cacheId).toPath(),
            )
        }
        beforeCommit()
        moveEntry(recoveryDirectory.toPath(), deleteDirectory.toPath())
        if (!commitMarker.createNewFile()) {
            throw IOException("Recent scan prune could not be committed")
        }
        committed = true
        deleteCommittedPrune(deleteDirectory, commitMarker)
    } catch (failure: Throwable) {
        if (committed) throw failure
        val recoverySource =
            when {
                recoveryDirectory.exists() -> recoveryDirectory
                deleteDirectory.exists() -> deleteDirectory
                else -> null
            }
        try {
            recoverySource?.let {
                restoreRecoveryDirectory(root, it, publishedCacheId, moveEntry)
            }
        } catch (restoreFailure: Exception) {
            throw IOException("Recent scan recovery is pending", restoreFailure).also {
                it.addSuppressed(failure)
            }
        }
        throw failure
    }
}

private fun pruneRecentEntries(
    root: File,
    protectedCacheIds: Set<String>,
    maxEntries: Int,
    maxBytes: Long,
    readOutputMetadata: (File, String, Int) -> OutputMetadataReadResult,
): List<ParsedCacheEntry> {
    val entries = readCacheEntries(root, readOutputMetadata = readOutputMetadata)
    val entriesToPrune = entriesToPrune(entries, protectedCacheIds, maxEntries, maxBytes)
    if (entriesToPrune.isEmpty()) return entries
    entriesToPrune.forEach { entry ->
        if (!deleteRecentScanInRoot(root, entry.recent.cacheId)) {
            throw IOException("Old recent scan could not be deleted")
        }
    }
    return readCacheEntries(root, readOutputMetadata = readOutputMetadata)
}

private fun entriesToPrune(
    entries: List<ParsedCacheEntry>,
    protectedCacheIds: Set<String>,
    maxEntries: Int,
    maxBytes: Long,
): List<ParsedCacheEntry> {
    require(maxBytes >= 0) { "Recent scan byte retention must not be negative" }
    val protectedEntries =
        entries.filter { entry ->
            entry.recent.cacheId in protectedCacheIds ||
                cacheEntryHasUnresolvedDurableState(entry)
        }
    if (protectedEntries.size > maxEntries) {
        throw IOException("Protected recent scans exceed cache capacity")
    }
    val sizes = entries.associate { it.directory to cacheDirectoryBytes(it.directory) }
    val protectedBytes = protectedEntries.fold(0L) { total, entry ->
        Math.addExact(total, sizes.getValue(entry.directory))
    }
    if (protectedBytes > maxBytes) {
        throw IOException("Protected recent scans exceed the cache byte limit")
    }
    val protectedDirectories = protectedEntries.mapTo(mutableSetOf(), ParsedCacheEntry::directory)
    val unprotected = entries.filterNot { it.directory in protectedDirectories }
    var retainedBytes = sizes.values.fold(0L, Math::addExact)
    var retainedCount = entries.size
    val directoriesToDelete = mutableSetOf<File>()
    for (directory in shareCacheEntriesToPrune(unprotected.map(ParsedCacheEntry::directory), 0).asReversed()) {
        if (retainedCount <= maxEntries && retainedBytes <= maxBytes) break
        directoriesToDelete += directory
        retainedCount--
        retainedBytes -= sizes.getValue(directory)
    }
    return entries.filter { it.directory in directoriesToDelete }
}

private fun moveCacheEntryAtomically(source: Path, target: Path) {
    moveScanCacheFile(source, target, StandardCopyOption.ATOMIC_MOVE)
}

private fun readCacheEntries(
    root: File,
    includeProvisional: Boolean = false,
    readOutputMetadata: (File, String, Int) -> OutputMetadataReadResult =
        ::readCacheOutputMetadata,
): List<ParsedCacheEntry> {
    val children = root.listFiles() ?: throw IOException("Share cache could not be listed")
    return children
        .mapNotNull { child ->
            readCacheEntry(root, child.absoluteFile, child.name, readOutputMetadata)
        }
        .filter { includeProvisional || !it.provisional }
        .sortedWith(
            compareByDescending<ParsedCacheEntry> { it.recent.createdAt }
                .thenBy { it.recent.cacheId },
        )
}

private fun outputSidecarExists(directory: File): Boolean {
    val directoryAttributes =
        Files.readAttributes(
            directory.toPath(),
            BasicFileAttributes::class.java,
            LinkOption.NOFOLLOW_LINKS,
        )
    if (!directoryAttributes.isDirectory) return false
    val sidecar = File(directory, OUTPUT_METADATA_FILE_NAME)
    return try {
        Files.readAttributes(
            sidecar.toPath(),
            BasicFileAttributes::class.java,
            LinkOption.NOFOLLOW_LINKS,
        )
        true
    } catch (_: NoSuchFileException) {
        false
    }
}

private fun readCacheEntry(
    root: File,
    directory: File,
    cacheId: String,
    readOutputMetadata: (File, String, Int) -> OutputMetadataReadResult =
        ::readCacheOutputMetadata,
    reconcileLocalPdf: Boolean = true,
): ParsedCacheEntry? {
    if (
        !isSafeCacheId(cacheId) ||
            !isDirectChild(root, directory) ||
            !Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)
    ) {
        return null
    }
    val children = directory.listFiles() ?: return null
    val pagePattern = Regex("${Regex.escape(cacheId)}_([0-9]+)\\.jpg")
    val sourcePagePattern = Regex("${Regex.escape(cacheId)}_source_([0-9]+)\\.jpg")
    val pagesByNumber = mutableMapOf<Int, File>()
    val sourcePagesByNumber = mutableMapOf<Int, File>()
    var pdf: File? = null
    var provisional = false
    var preserveParent = false
    var hasLocalPdfReplacement = false
    children.forEach { child ->
        val file = child.absoluteFile
        if (
            !isDirectChild(directory, file) ||
                !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        ) {
            return null
        }
        when (file.name) {
            OUTPUT_METADATA_FILE_NAME,
            OUTPUT_METADATA_TEMP_FILE_NAME,
            PROVISIONAL_OUTPUT_CREATE_FILE_NAME,
            PROVISIONAL_OUTPUT_CREATE_TEMP_FILE_NAME,
            -> Unit
            LOCAL_PDF_REPLACEMENT_FILE_NAME,
            LOCAL_PDF_REPLACEMENT_TEMP_FILE_NAME,
            LOCAL_PDF_REPLACEMENT_OLD_FILE_NAME,
            LOCAL_PDF_REPLACEMENT_NEW_FILE_NAME,
            -> hasLocalPdfReplacement = true
            SCAN_APPEARANCE_FILE_NAME -> Unit
            PROVISIONAL_CACHE_MARKER -> {
                if (file.length() != 0L) return null
                provisional = true
            }
            PRESERVE_PARENT_CACHE_MARKER -> {
                if (file.length() != 0L) return null
                preserveParent = true
            }
            scanPdfFileName(cacheId) -> {
                if (file.length() <= 0L) return null
                if (pdf != null) return null
                pdf = file
            }
            else -> {
                if (file.length() <= 0L) return null
                val sourceMatch = sourcePagePattern.matchEntire(file.name)
                if (sourceMatch != null) {
                    val pageNumber = sourceMatch.groupValues[1].toIntOrNull() ?: return null
                    if (
                        pageNumber <= 0 ||
                            file.name != scanSourcePageFileName(cacheId, pageNumber) ||
                            sourcePagesByNumber.put(pageNumber, file) != null
                    ) {
                        return null
                    }
                    return@forEach
                }
                val match = pagePattern.matchEntire(file.name) ?: return null
                val pageNumber = match.groupValues[1].toIntOrNull() ?: return null
                if (
                    pageNumber <= 0 ||
                        file.name != scanPageFileName(cacheId, pageNumber) ||
                        pagesByNumber.put(pageNumber, file) != null
                ) {
                    return null
                }
            }
        }
    }
    val orderedPages = pagesByNumber.toSortedMap().values.toList()
    val orderedSourcePages = sourcePagesByNumber.toSortedMap().values.toList()
    if (
        pdf == null ||
            orderedPages.isEmpty() ||
            pagesByNumber.keys.sorted() != (1..orderedPages.size).toList() ||
            orderedSourcePages.isNotEmpty() &&
            (
                orderedSourcePages.size != orderedPages.size ||
                    sourcePagesByNumber.keys.sorted() != (1..orderedSourcePages.size).toList()
            )
    ) {
        return null
    }
    val exactPdf = pdf
    if (hasLocalPdfReplacement && reconcileLocalPdf) {
        reconcileLocalPdfReplacement(
            directory = directory,
            cacheId = cacheId,
            pageCount = orderedPages.size,
            cachedPdf = exactPdf,
        )
    }
    val appearanceMetadata = readScanAppearanceMetadata(directory, cacheId)
    if (orderedSourcePages.isNotEmpty() && appearanceMetadata == null) return null
    val outputMetadataReadResult =
        readOutputMetadata(directory, cacheId, orderedPages.size)
    val outputs =
        (outputMetadataReadResult as? OutputMetadataReadResult.Valid)?.metadata
    val exportedPdf = outputs?.pdf?.takeIf { !it.pending && it.outputFingerprint() != null }
    val exportedImages = outputs?.images.orEmpty().takeIf { images ->
        images.all { !it.pending && it.outputFingerprint() != null }
    }.orEmpty()
    val recent =
        RecentScan(
            cacheId = cacheId,
            displayName = scanDisplayName(cacheId, exportedPdf?.displayName, exportedImages.map { it.page to it.displayName }),
            imageNames = exportedImages.mapNotNull { it.displayName },
            createdAt = Instant.ofEpochMilli(outputs?.createdAtEpochMs ?: directory.lastModified()),
            pageCount = orderedPages.size,
            pdfBytes = exactPdf.length(),
            firstPage = orderedPages.first(),
            entryId = outputs?.entryId,
            hasSavedPdf = exportedPdf != null,
            savedImageCount = exportedImages.size,
            removeRecentPending = outputs?.removeRecentPending == true,
        )
    return ParsedCacheEntry(
        directory = directory,
        recent = recent,
        cached =
            CachedScan(
                cacheId,
                orderedPages,
                exactPdf,
                entryId = outputs?.entryId,
                sourcePages = orderedSourcePages,
                appearance = appearanceMetadata?.appearance,
                appearanceSettings = appearanceMetadata?.appearanceSettings,
                pdfSizeTarget =
                    outputs?.pdfSizeTarget ?: appearanceMetadata?.pdfSizeTarget
                        ?: PdfSizeTarget.Original,
                lineageCacheId = appearanceMetadata?.lineageCacheId ?: cacheId,
                parentCacheId = appearanceMetadata?.parentCacheId,
                parentEntryId = appearanceMetadata?.parentEntryId,
                restoreAppearanceSettings =
                    appearanceMetadata?.restoreSettingsOnActivation ?: true,
            ),
        outputs = outputs,
        outputMetadataReadResult = outputMetadataReadResult,
        provisional = provisional,
        preserveParent = preserveParent,
    )
}

private fun maintainPendingDirectories(
    root: File,
    keepCreate: File? = null,
    recoverRemovals: Boolean = true,
) {
    if (recoverRemovals && !recoverPendingRemovalDirectories(root)) {
        throw IOException("Pending recent scan removal could not be completed")
    }
    recoverPendingDirectories(root)
    cleanDisposablePendingDirectories(root, keepCreate)
}

private fun recoverPendingRemovalDirectories(
    root: File,
    deleteTree: (File) -> Boolean = ::deleteTreeWithoutFollowingLinks,
): Boolean {
    val children = root.listFiles() ?: throw IOException("Share cache could not be listed")
    var recoveredAll = true
    children.filter { it.name.startsWith(REMOVE_PENDING_PREFIX) }.forEach { child ->
        val directory = child.absoluteFile
        val id = directory.name.removePrefix(REMOVE_PENDING_PREFIX)
        if (
            !isCanonicalUuid(id) ||
                !isDirectChild(root, directory) ||
                !Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)
        ) {
            throw IOException("Pending recent scan removal directory is unsafe")
        }
        if (!deleteTree(directory)) recoveredAll = false
    }
    return recoveredAll
}

private fun recoverPendingDirectories(root: File) {
    val children = root.listFiles() ?: throw IOException("Share cache could not be listed")
    children.filter { child ->
        child.name.startsWith(RECOVERY_PENDING_PREFIX) ||
            child.name.startsWith(DELETE_PENDING_PREFIX)
    }.forEach { child ->
        val recovery = child.absoluteFile
        val prefix =
            if (recovery.name.startsWith(RECOVERY_PENDING_PREFIX)) {
                RECOVERY_PENDING_PREFIX
            } else {
                DELETE_PENDING_PREFIX
            }
        val cacheId = recovery.name.removePrefix(prefix)
        if (
            !isSafeCacheId(cacheId) ||
                !isDirectChild(root, recovery) ||
                !Files.isDirectory(recovery.toPath(), LinkOption.NOFOLLOW_LINKS)
        ) {
            throw IOException("Recent scan recovery directory is unsafe")
        }
        val commitMarker = File(root, "$COMMITTED_PRUNE_PREFIX$cacheId").absoluteFile
        if (prefix == DELETE_PENDING_PREFIX && commitMarker.exists()) {
            if (
                !isDirectChild(root, commitMarker) ||
                    !Files.isRegularFile(commitMarker.toPath(), LinkOption.NOFOLLOW_LINKS)
            ) {
                throw IOException("Recent scan commit marker is unsafe")
            }
            return@forEach
        }
        restoreRecoveryDirectory(root, recovery, cacheId, ::moveCacheEntryAtomically)
    }
}

private fun restoreRecoveryDirectory(
    root: File,
    recovery: File,
    publishedCacheId: String,
    moveEntry: (Path, Path) -> Unit,
) {
    val staged = recovery.listFiles() ?: throw IOException("Recent scan recovery could not be listed")
    val activationMarker = staged.singleOrNull { it.name == ACTIVATION_ROLLBACK_MARKER }
    if (
        activationMarker != null &&
            (
                !isDirectChild(recovery, activationMarker.absoluteFile) ||
                    !Files.isRegularFile(
                        activationMarker.toPath(),
                        LinkOption.NOFOLLOW_LINKS,
                    ) ||
                    activationMarker.length() != 0L
            )
    ) {
        throw IOException("Activation recovery marker is unsafe")
    }
    val entries =
        staged.filterNot { it.name == ACTIVATION_ROLLBACK_MARKER }.map { child ->
            val cacheId = child.name
            readCacheEntry(recovery, child.absoluteFile, cacheId)
                ?: throw IOException("Recent scan recovery entry is incomplete")
        }
    val published = File(root, publishedCacheId).absoluteFile
    val publishedIsProvisional =
        readCacheEntry(root, published, publishedCacheId)?.provisional == true
    if (activationMarker != null || publishedIsProvisional) {
        ensureProvisionalCacheMarker(root, publishedCacheId)
    } else if (published.exists()) {
        if (!deleteTreeWithoutFollowingLinks(published)) {
            throw IOException("Rolled-back recent scan could not be deleted")
        }
    }
    entries.forEach { entry ->
        val original = File(root, entry.recent.cacheId).absoluteFile
        if (original.exists()) {
            throw IOException("Recent scan recovery destination already exists")
        }
        try {
            moveEntry(entry.directory.toPath(), original.toPath())
        } catch (failure: Exception) {
            throw IOException("Recent scan recovery move failed", failure)
        }
    }
    if (!deleteTreeWithoutFollowingLinks(recovery)) {
        throw IOException("Recent scan recovery directory could not be removed")
    }
}

private fun ensureProvisionalCacheMarker(root: File, cacheId: String) {
    val directory = File(root, cacheId).absoluteFile
    if (!directory.exists()) return
    val current = readCacheEntry(root, directory, cacheId)
        ?: throw IOException("Provisional cache recovery entry is incomplete")
    if (current.provisional) return
    val marker = File(directory, PROVISIONAL_CACHE_MARKER)
    if (!marker.createNewFile()) {
        throw IOException("Provisional cache marker could not be restored")
    }
    if (readCacheEntry(root, directory, cacheId)?.provisional != true) {
        Files.deleteIfExists(marker.toPath())
        throw IOException("Restored provisional cache entry is incomplete")
    }
}

private fun cleanDisposablePendingDirectories(root: File, keepCreate: File? = null) {
    val children = root.listFiles() ?: throw IOException("Share cache could not be listed")
    children.filter { child ->
        val directory = child.absoluteFile
        val isRecovery = directory.name.startsWith(RECOVERY_PENDING_PREFIX)
        val isDelete = directory.name.startsWith(DELETE_PENDING_PREFIX)
        val isRemove = directory.name.startsWith(REMOVE_PENDING_PREFIX)
        directory != keepCreate?.absoluteFile &&
            directory.name.startsWith(".pending-") &&
            !isRecovery &&
            !isDelete &&
            !isRemove &&
            isDirectChild(root, directory) &&
            Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)
    }.forEach { directory ->
        if (!deleteTreeWithoutFollowingLinks(directory)) {
            throw IOException("Stale disposable cache entry could not be deleted")
        }
    }
    children.filter { it.name.startsWith(DELETE_PENDING_PREFIX) }.forEach { child ->
        val directory = child.absoluteFile
        val cacheId = directory.name.removePrefix(DELETE_PENDING_PREFIX)
        val commitMarker = File(root, "$COMMITTED_PRUNE_PREFIX$cacheId").absoluteFile
        if (commitMarker.exists() && !deleteCommittedPrune(directory, commitMarker)) {
            throw IOException("Committed recent scan prune could not be deleted")
        }
    }
    val remaining = root.listFiles() ?: throw IOException("Share cache could not be listed")
    remaining.filter { it.name.startsWith(COMMITTED_PRUNE_PREFIX) }.forEach { child ->
        val marker = child.absoluteFile
        val cacheId = marker.name.removePrefix(COMMITTED_PRUNE_PREFIX)
        val deleteDirectory = File(root, "$DELETE_PENDING_PREFIX$cacheId").absoluteFile
        if (
            !isSafeCacheId(cacheId) ||
                !isDirectChild(root, marker) ||
                !Files.isRegularFile(marker.toPath(), LinkOption.NOFOLLOW_LINKS)
        ) {
            throw IOException("Recent scan commit marker is unsafe")
        }
        if (!deleteDirectory.exists()) {
            try {
                Files.delete(marker.toPath())
            } catch (failure: Exception) {
                throw IOException("Stale recent scan commit marker could not be deleted", failure)
            }
        }
    }
}

private fun deleteCommittedPrune(directory: File, commitMarker: File): Boolean =
    try {
        if (directory.exists() && !deleteTreeWithoutFollowingLinks(directory)) return false
        Files.deleteIfExists(commitMarker.toPath())
        true
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

private fun isCreatePendingDirectory(root: File, directory: File): Boolean =
    directory.name.startsWith(".pending-") &&
        !directory.name.startsWith(RECOVERY_PENDING_PREFIX) &&
        !directory.name.startsWith(DELETE_PENDING_PREFIX) &&
        !directory.name.startsWith(REMOVE_PENDING_PREFIX) &&
        directory.name.length > ".pending-".length &&
        isDirectChild(root, directory) &&
        Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)

internal fun isSafeCacheId(cacheId: String): Boolean =
    cacheId.isNotBlank() &&
        cacheId != "." &&
        cacheId != ".." &&
        !cacheId.startsWith('.') &&
        !File(cacheId).isAbsolute &&
        cacheId.none { character ->
            character == '/' ||
                character == '\\' ||
                character == ':' ||
                character.isISOControl()
        }

private fun ensureShareRoot(root: File): File {
    val absoluteRoot = root.absoluteFile
    if (absoluteRoot.exists()) {
        if (
            absoluteRoot.canonicalFile != absoluteRoot ||
                !Files.isDirectory(absoluteRoot.toPath(), LinkOption.NOFOLLOW_LINKS)
        ) {
            throw IOException("Share cache path is unsafe")
        }
    } else if (!absoluteRoot.mkdirs()) {
        throw IOException("Share cache directory could not be created")
    }
    if (absoluteRoot.canonicalFile != absoluteRoot) {
        throw IOException("Share cache path is unsafe")
    }
    return absoluteRoot
}

private fun isDirectChild(parent: File, child: File): Boolean =
    try {
        val absoluteChild = child.absoluteFile
        absoluteChild.parentFile == parent && absoluteChild.canonicalFile == absoluteChild
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

internal fun deleteTreeWithoutFollowingLinks(directory: File): Boolean =
    try {
        Files.walkFileTree(
            directory.toPath(),
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(directory: Path, failure: IOException?): FileVisitResult {
                    if (failure != null) throw failure
                    Files.delete(directory)
                    return FileVisitResult.CONTINUE
                }
            },
        )
        !Files.exists(directory.toPath(), LinkOption.NOFOLLOW_LINKS)
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

internal class RecentScanCache(
    private val root: File,
    private val lock: ReentrantLock = ReentrantLock(),
    private val moveEntry: (Path, Path) -> Unit = ::moveCacheEntryAtomically,
    private val maxBytes: Long = MAX_RETAINED_SCAN_BYTES,
    private val readOutputMetadata: (File, String, Int) -> OutputMetadataReadResult =
        ::readCacheOutputMetadata,
) {
    fun list(
        protectedCacheIds: Set<String> = emptySet(),
        maxEntries: Int = MAX_SHARE_CACHE_SCANS,
    ): List<RecentScan> =
        lock.withLock {
            listRecentScansInRoot(root, protectedCacheIds, maxEntries, maxBytes, readOutputMetadata)
        }

    fun open(cacheId: String): CachedScan? =
        lock.withLock {
            openCachedScanInRoot(root, cacheId)
        }

    fun delete(cacheId: String): Boolean =
        lock.withLock {
            deleteRecentScanInRoot(root, cacheId)
        }

    fun deleteExact(cacheId: String, entryId: String): Boolean =
        lock.withLock {
            if (!isSafeCacheId(cacheId) || !isCanonicalUuid(entryId)) return@withLock false
            val current = openCachedScanInRoot(root, cacheId) ?: return@withLock false
            if (current.entryId != entryId) return@withLock false
            deleteRecentScanInRoot(root, cacheId)
        }

    fun recoverPendingRemovals(): Boolean =
        lock.withLock {
            recoverPendingRecentRemovalsInRoot(root)
        }

    fun nextDerivedCacheId(sourceCacheId: String, suffix: String): String =
        lock.withLock {
            val safeRoot = ensureShareRoot(root)
            maintainPendingDirectories(safeRoot)
            val children = safeRoot.listFiles() ?: throw IOException("Share cache could not be listed")
            nextDerivedCacheId(sourceCacheId, suffix, children.mapTo(mutableSetOf(), File::getName))
        }

    fun publish(
        workDir: File,
        finalDir: File,
        protectedCacheIds: Set<String> = emptySet(),
        maxEntries: Int = MAX_SHARE_CACHE_SCANS,
    ): CachedScan =
        lock.withLock {
            publishCacheEntryInRoot(
                root,
                workDir,
                finalDir,
                protectedCacheIds,
                maxEntries,
                moveEntry,
                maxBytes = maxBytes,
                readOutputMetadata = readOutputMetadata,
            )
        }

    fun publishProvisional(
        workDir: File,
        finalDir: File,
    ): CachedScan =
        synchronized(lock) {
            publishProvisionalCacheEntryInRoot(root, workDir, finalDir, moveEntry, maxBytes, readOutputMetadata)
        }

    fun activateProvisional(
        candidateCacheId: String,
        retireCacheId: String? = null,
        protectedCacheIds: Set<String> = emptySet(),
        maxEntries: Int = MAX_SHARE_CACHE_SCANS,
    ): CachedScan =
        synchronized(lock) {
            activateProvisionalCacheEntryInRoot(
                root,
                candidateCacheId,
                retireCacheId,
                protectedCacheIds,
                maxEntries,
                moveEntry,
                maxBytes,
                readOutputMetadata,
            )
        }

    fun isProvisional(cacheId: String): Boolean =
        synchronized(lock) {
            isProvisionalCacheEntryInRoot(root, cacheId)
        }

    fun deleteProvisional(cacheId: String, entryId: String): Boolean =
        synchronized(lock) {
            if (!isSafeCacheId(cacheId) || !isCanonicalUuid(entryId)) return@synchronized false
            val safeRoot = ensureShareRoot(root)
            maintainPendingDirectories(safeRoot)
            val current =
                readCacheEntry(
                    safeRoot,
                    File(safeRoot, cacheId).absoluteFile,
                    cacheId,
                ) ?: return@synchronized false
            if (!current.provisional || current.cached.entryId != entryId) {
                return@synchronized false
            }
            deleteRecentScanInRoot(safeRoot, cacheId)
        }

    fun reconcileProvisionals(authoritativeCacheId: String?) =
        synchronized(lock) {
            reconcileProvisionalCacheEntriesInRoot(
                root,
                authoritativeCacheId,
            )
        }

    fun activateCheckpointProvisional(
        candidateCacheId: String,
        maxEntries: Int = MAX_SHARE_CACHE_SCANS,
    ): CachedScan =
        synchronized(lock) {
            activateCheckpointProvisionalCacheEntryInRoot(
                root,
                candidateCacheId,
                maxEntries,
                moveEntry,
                maxBytes,
                readOutputMetadata,
            )
        }
}

internal fun ScanStorage.createRedactedVariant(
    source: CachedScan,
    regionsByPage: Map<Int, List<NormalizedRect>>,
    strokesByPage: Map<Int, List<RedactionStroke>> = emptyMap(),
    isCancelled: () -> Boolean,
): CachedScanBuild =
    withStorageTransaction {
        val selectedRegions = regionsByPage.mapValues { (_, regions) -> regions.toList() }.toMap()
        val selectedStrokes = strokesByPage.mapValues { (_, strokes) -> strokes.toList() }.toMap()
        val current = openCachedScan(source.baseName)
        if (
            current?.entryId == null ||
                current.entryId != source.entryId ||
                current.appearanceSettings == null
        ) {
            throw IOException("Cached scan has no current protected-revision source")
        }
        val sourceDirectory = current.pdf.canonicalFile.parentFile
            ?: throw IOException("Cached scan directory is unavailable")
        val shareRoot = sourceDirectory.parentFile?.let(::ensureShareRoot)
            ?: throw IOException("Cached scan root is unavailable")
        if (
            sourceDirectory.name != current.baseName ||
                !isDirectChild(shareRoot, sourceDirectory) ||
                current.pages.any { page -> page.canonicalFile.parentFile != sourceDirectory }
        ) {
            throw IOException("Cached scan source path is unsafe")
        }
        val baseName = nextDerivedCacheId(current.lineageCacheId, "protected")
        val finalDirectory = File(shareRoot, baseName)
        val workDirectory = File(shareRoot, ".pending-create-${UUID.randomUUID()}")
        if (!workDirectory.mkdir()) {
            throw IOException("Pending protected cache directory could not be created")
        }
        try {
            val protected =
                writeRedactedPages(
                    renderedPages = current.pages,
                    workDirectory = workDirectory,
                    derivedBaseName = baseName,
                    regionsByPage = selectedRegions,
                    strokesByPage = selectedStrokes,
                    isCancelled = isCancelled,
                )
            val pdfBuild =
                buildProtectedScanPdf(
                    output = File(workDirectory, scanPdfFileName(baseName)),
                    pages = protected.renderedPages,
                    dimensions = protected.dimensions,
                    target = current.pdfSizeTarget,
                    isCancelled = isCancelled,
                    pageWords = recognizeWords(protected.renderedPages, isCancelled),
                )
            scanCacheOutput(File(workDirectory, scanPdfFileName(baseName)), true).use { output ->
                output.fd.sync()
            }
            writeScanAppearanceMetadata(
                directory = workDirectory,
                appearanceSettings = current.appearanceSettings,
                pdfSizeTarget = current.pdfSizeTarget,
                lineageCacheId = current.lineageCacheId,
                parentCacheId = current.baseName,
                parentEntryId = current.entryId,
                restoreSettingsOnActivation = false,
            )
            initializeOutputMetadata(
                directory = workDirectory,
                cacheId = baseName,
                pageCount = protected.renderedPages.size,
                createdAtEpochMs = System.currentTimeMillis(),
                pdfSizeTarget = current.pdfSizeTarget,
            )
            scanCacheOutput(File(workDirectory, PRESERVE_PARENT_CACHE_MARKER)).use { output ->
                output.fd.sync()
            }
            CachedScanBuild(
                cached = publishCacheEntry(workDirectory, finalDirectory),
                pdf = pdfBuild,
            )
        } catch (failure: Throwable) {
            if (workDirectory.exists() && !deleteTreeWithoutFollowingLinks(workDirectory)) {
                failure.addSuppressed(
                    IOException("Failed protected cache could not be deleted"),
                )
            }
            throw failure
        }
    }

internal class ScanStorage(
    private val context: Context,
    private val clock: Clock = Clock.systemDefaultZone(),
    /** Words for the invisible PDF text layer, always read from the exact pages the PDF will show. */
    internal val recognizeWords: (pages: List<File>, isCancelled: () -> Boolean) -> List<List<OcrElement>> =
        { _, _ -> emptyList() },
) {
    private val resolver = context.contentResolver
    private val recentScanCache by lazy { RecentScanCache(shareCacheRoot(), storageTransactionLock) }
    private val outputDeleter by lazy { ExactOutputDeleter(context) }

    suspend fun cacheScannerResult(
        pageUris: List<Uri>,
        appearanceSettings: ScanAppearanceSettings,
        pdfSizeTarget: PdfSizeTarget,
        detectOrientations: suspend (List<File>) -> List<ImageExifOrientation>,
    ): CachedScanBuild {
        require(isAcceptedScanPageCount(pageUris.size)) { "Scanner page count is invalid" }
        val snapshots = Files.createTempDirectory(
            providerInputStagingDirectory(context.cacheDir).toPath(), ".scanner_",
        ).toFile()
        return try {
            var remainingBytes = MAX_SCAN_SOURCE_TOTAL_BYTES
            val pages = pageUris.mapIndexed { index, uri ->
                File(snapshots, "$index.jpg").also { file ->
                    if (remainingBytes <= 0L) throw IOException("Scanner input is too large")
                    remainingBytes -= copyProviderInput(
                        resolver, uri, file, minOf(MAX_SCAN_SOURCE_PAGE_BYTES, remainingBytes),
                    )
                }
            }
            val orientations = detectOrientations(pages)
            val operation = currentCoroutineContext()
            operation.ensureActive()
            cacheStagedScan(
                pages, appearanceSettings, pdfSizeTarget, orientations,
                isCancelled = { !operation.isActive },
            )
        } finally {
            deleteTreeWithoutFollowingLinks(snapshots)
        }
    }

    fun cacheScan(
        pageUris: List<Uri>,
        appearanceSettings: ScanAppearanceSettings,
        pdfSizeTarget: PdfSizeTarget,
        pageOrientations: List<ImageExifOrientation> =
            List(pageUris.size) { ImageExifOrientation.Normal },
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
    ): CachedScanBuild =
        cacheScanPages(
            pageUris.size, appearanceSettings, pdfSizeTarget, pageOrientations, isCancelled,
        ) { index, target, maxBytes -> copyUriToFile(pageUris[index], target, maxBytes, isCancelled) }

    /** Takes ownership of [stagedPages], which must be private files on the cache file system. */
    fun cacheStagedScan(
        stagedPages: List<File>,
        appearanceSettings: ScanAppearanceSettings,
        pdfSizeTarget: PdfSizeTarget,
        pageOrientations: List<ImageExifOrientation> =
            List(stagedPages.size) { ImageExifOrientation.Normal },
        recognizeText: Boolean = true,
        isCancelled: () -> Boolean,
    ): CachedScanBuild =
        cacheScanPages(
            stagedPages.size, appearanceSettings, pdfSizeTarget, pageOrientations, isCancelled,
            recognizeText,
        ) { index, target, maxBytes ->
            val staged = stagedPages[index]
            requireReadableFile(staged)
            val bytes = staged.length()
            if (bytes > maxBytes) throw IOException("Scanner input is too large")
            moveScanCacheFile(staged.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            bytes
        }

    private fun cacheScanPages(
        pageCount: Int,
        appearanceSettings: ScanAppearanceSettings,
        pdfSizeTarget: PdfSizeTarget,
        pageOrientations: List<ImageExifOrientation>,
        isCancelled: () -> Boolean,
        recognizeText: Boolean = true,
        writeSource: (index: Int, target: File, maxBytes: Long) -> Long,
    ): CachedScanBuild =
        storageTransactionLock.withLock {
            require(pageCount > 0) { "Scanner returned no pages" }
            require(isAcceptedScanPageCount(pageCount)) { "Scanner returned too many pages" }
            val orientations = validatedScannerPageOrientations(pageCount, pageOrientations)
            val appearance = appearanceSettings.selected()
            val shareRoot = ensureShareRoot(shareCacheRoot())
            val requestedBaseName = scanBaseName(clock)
            val baseName =
                if (File(shareRoot, requestedBaseName).exists()) {
                    recentScanCache.nextDerivedCacheId(requestedBaseName, "scan")
                } else requestedBaseName
            val finalDirectory = File(shareRoot, baseName)
            val workDirectory = File(shareRoot, ".pending-create-${UUID.randomUUID()}")
            if (!workDirectory.mkdir()) {
                throw IOException("Pending scan cache directory could not be created")
            }

            try {
                var remainingSourceBytes = MAX_SCAN_SOURCE_TOTAL_BYTES
                val sourcePages =
                    List(pageCount) { index ->
                        if (isCancelled()) throw CancellationException("Scan creation cancelled")
                        val copyLimit = minOf(MAX_SCAN_SOURCE_PAGE_BYTES, remainingSourceBytes)
                        if (copyLimit <= 0L) throw IOException("Scanner input is too large")
                        File(workDirectory, scanSourcePageFileName(baseName, index + 1)).also {
                            remainingSourceBytes -= writeSource(index, it, copyLimit)
                        }
                    }
                val renderedPages =
                    mapPages(pageCount) { index ->
                        val source = sourcePages[index]
                        normalizeScannerPageOrientation(source, orientations[index], isCancelled)
                        FileOutputStream(source, true).use { it.fd.sync() }
                        File(workDirectory, scanPageFileName(baseName, index + 1)).also { destination ->
                            copyDerivedSourcePage(source, destination, isCancelled)
                        }
                    }
                val pdfBuild =
                    buildScanPdfFromPages(
                        output = File(workDirectory, scanPdfFileName(baseName)),
                        sourcePages = sourcePages,
                        renderedPages = renderedPages,
                        appearance = appearance,
                        target = pdfSizeTarget,
                        isCancelled = isCancelled,
                        pageWords =
                            if (recognizeText) {
                                recognizeWords(renderedPages, isCancelled)
                            } else {
                                emptyList()
                            },
                    )
                writeScanAppearanceMetadata(
                    workDirectory,
                    appearanceSettings,
                    pdfSizeTarget,
                    baseName,
                )
                initializeOutputMetadata(
                    directory = workDirectory,
                    cacheId = baseName,
                    pageCount = pageCount,
                    createdAtEpochMs = clock.millis(),
                    pdfSizeTarget = pdfSizeTarget,
                )
                CachedScanBuild(
                    cached = recentScanCache.publishProvisional(workDirectory, finalDirectory),
                    pdf = pdfBuild,
                )
            } catch (failure: Throwable) {
                deleteRecursivelyOrSuppress(workDirectory, failure)
                throw failure
            }
        }

    fun createAppearanceVariant(
        source: CachedScan,
        appearanceSettings: ScanAppearanceSettings,
        pdfSizeTarget: PdfSizeTarget,
        selectedPageIndex: Int? = null,
        restoreSettingsOnActivation: Boolean = true,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
    ): CachedScanBuild =
        storageTransactionLock.withLock {
            requireCurrentOutputMetadata(source)
            if (
                source.sourcePages.size != source.pages.size ||
                    source.sourcePages.isEmpty() ||
                    source.appearance == null ||
                    source.entryId == null
            ) {
                throw IOException("Cached scan has no immutable appearance sources")
            }
            val appearance = appearanceSettings.selected()
            val pagePlan = appearanceVariantPagePlan(source.sourcePages.size, selectedPageIndex)
            val currentAppearanceSettings = source.appearanceSettings
                ?: throw IOException("Cached scan appearance settings are unavailable")
            val storedAppearanceSettings =
                appearanceVariantStoredSettings(
                    currentAppearanceSettings,
                    appearanceSettings,
                    selectedPageIndex,
                )
            val shareRoot = ensureShareRoot(shareCacheRoot())
            val baseName =
                recentScanCache.nextDerivedCacheId(source.lineageCacheId, "appearance")
            val finalDirectory = File(shareRoot, baseName)
            val workDirectory = File(shareRoot, ".pending-create-${UUID.randomUUID()}")
            if (!workDirectory.mkdir()) {
                throw IOException("Pending appearance cache directory could not be created")
            }
            try {
                val sourcePages =
                    mapPages(source.sourcePages.size) { index ->
                        val page = source.sourcePages[index]
                        File(workDirectory, scanSourcePageFileName(baseName, index + 1)).also {
                            if (pagePlan[index].applyToSource) {
                                ScanAppearanceRenderer.renderJpeg(
                                    page,
                                    it,
                                    appearance,
                                    isCancelled = isCancelled,
                                )
                            } else if (selectedPageIndex == null) {
                                copyDerivedSourcePage(page, it, isCancelled)
                            } else {
                                copyDerivedSourcePage(source.pages[index], it, isCancelled)
                            }
                        }
                    }
                val renderedPages =
                    mapPages(sourcePages.size) { index ->
                        val page = sourcePages[index]
                        File(workDirectory, scanPageFileName(baseName, index + 1)).also { destination ->
                            if (selectedPageIndex == null) {
                                ScanAppearanceRenderer.renderJpeg(
                                    page,
                                    destination,
                                    appearance,
                                    isCancelled = isCancelled,
                                )
                            } else {
                                copyDerivedSourcePage(page, destination, isCancelled)
                            }
                        }
                    }
                val pdfBuild =
                    buildAppearanceVariantPdf(
                        output = File(workDirectory, scanPdfFileName(baseName)),
                        sourcePages = sourcePages,
                        renderedPages = renderedPages,
                        renderedDimensions = renderedPages.map(::readJpegDimensions),
                        appearance = storedAppearanceSettings.selected(),
                        target = pdfSizeTarget,
                        selectedPageIndex = selectedPageIndex,
                        isCancelled = isCancelled,
                        pageWords = recognizeWords(renderedPages, isCancelled),
                    )
                writeScanAppearanceMetadata(
                    workDirectory,
                    storedAppearanceSettings,
                    pdfSizeTarget,
                    source.lineageCacheId,
                    parentCacheId = source.baseName,
                    parentEntryId = source.entryId,
                    restoreSettingsOnActivation = restoreSettingsOnActivation,
                )
                initializeOutputMetadata(
                    directory = workDirectory,
                    cacheId = baseName,
                    pageCount = renderedPages.size,
                    createdAtEpochMs = clock.millis(),
                    pdfSizeTarget = pdfSizeTarget,
                )
                scanCacheOutput(File(workDirectory, PRESERVE_PARENT_CACHE_MARKER)).use { output ->
                    output.fd.sync()
                }
                CachedScanBuild(
                    cached =
                        recentScanCache.publishProvisional(workDirectory, finalDirectory),
                    pdf = pdfBuild,
                )
            } catch (failure: Throwable) {
                deleteRecursivelyOrSuppress(workDirectory, failure)
                throw failure
            }
        }

    fun createMarkedVariant(
        source: CachedScan,
        selectedPageIndex: Int,
        mark: Bitmap,
        placement: MarkPlacement,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
    ): CachedScanBuild =
        storageTransactionLock.withLock {
            requireCurrentOutputMetadata(source)
            val appearanceSettings = source.appearanceSettings
                ?: throw IOException("Cached scan appearance settings are unavailable")
            if (
                source.sourcePages.size != source.pages.size ||
                    source.sourcePages.isEmpty() ||
                    selectedPageIndex !in source.sourcePages.indices ||
                    source.entryId == null
            ) {
                throw IOException("Cached scan has no immutable mark sources")
            }
            val appearance = appearanceSettings.selected()
            val shareRoot = ensureShareRoot(shareCacheRoot())
            val baseName = recentScanCache.nextDerivedCacheId(source.lineageCacheId, "mark")
            val finalDirectory = File(shareRoot, baseName)
            val workDirectory = File(shareRoot, ".pending-create-${UUID.randomUUID()}")
            if (!workDirectory.mkdir()) {
                throw IOException("Pending marked cache directory could not be created")
            }
            try {
                val sourcePages =
                    writeMarkedSourcePages(
                        sourcePages = source.sourcePages,
                        workDirectory = workDirectory,
                        derivedBaseName = baseName,
                        selectedPageIndex = selectedPageIndex,
                        isCancelled = isCancelled,
                        renderSelectedPage = { input, output ->
                            renderMarkedSourceJpeg(
                                source = input,
                                destination = output,
                                mark = mark,
                                placement = placement,
                                isCancelled = isCancelled,
                            )
                        },
                    )
                val renderedPages =
                    mapPages(sourcePages.size) { index ->
                        val page = sourcePages[index]
                        File(workDirectory, scanPageFileName(baseName, index + 1)).also { destination ->
                            ScanAppearanceRenderer.renderJpeg(
                                page,
                                destination,
                                appearance,
                                isCancelled = isCancelled,
                            )
                        }
                    }
                val pdfBuild =
                    buildScanPdfFromPages(
                        output = File(workDirectory, scanPdfFileName(baseName)),
                        sourcePages = sourcePages,
                        renderedPages = renderedPages,
                        appearance = appearance,
                        target = source.pdfSizeTarget,
                        isCancelled = isCancelled,
                        pageWords = recognizeWords(renderedPages, isCancelled),
                    )
                writeScanAppearanceMetadata(
                    directory = workDirectory,
                    appearanceSettings = appearanceSettings,
                    pdfSizeTarget = source.pdfSizeTarget,
                    lineageCacheId = source.lineageCacheId,
                    parentCacheId = source.baseName,
                    parentEntryId = source.entryId,
                    restoreSettingsOnActivation = false,
                )
                initializeOutputMetadata(
                    directory = workDirectory,
                    cacheId = baseName,
                    pageCount = renderedPages.size,
                    createdAtEpochMs = clock.millis(),
                    pdfSizeTarget = source.pdfSizeTarget,
                )
                CachedScanBuild(
                    cached = recentScanCache.publishProvisional(workDirectory, finalDirectory),
                    pdf = pdfBuild,
                )
            } catch (failure: Throwable) {
                deleteRecursivelyOrSuppress(workDirectory, failure)
                throw failure
            }
        }

    fun createAnnotatedVariant(
        source: CachedScan,
        selectedPageIndex: Int,
        annotations: List<PageAnnotation>,
        mark: Bitmap?,
        placement: MarkPlacement,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
    ): CachedScanBuild = createEditedCopy(source, isCancelled) { workDirectory, baseName ->
        require(source.entryId != null && selectedPageIndex in source.pages.indices) {
            "Annotation source is unavailable"
        }
        validatePageAnnotations(annotations)
        require(annotations.isNotEmpty() || mark != null) { "No annotations to apply" }
        writeMarkedSourcePages(
            sourcePages = source.pages,
            workDirectory = workDirectory,
            derivedBaseName = baseName,
            selectedPageIndex = selectedPageIndex,
            isCancelled = isCancelled,
            renderSelectedPage = { input, output ->
                renderMarkedSourceJpeg(input, output, mark, placement, isCancelled, annotations)
            },
        )
    }

    fun createPageCopy(
        source: CachedScan,
        request: PageCopyRequest,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
    ): CachedScanBuild = createEditedCopy(source, isCancelled) { workDirectory, baseName ->
        require(request.matches(source)) { "Invalid page selection" }
        request.order.mapIndexed { position, index ->
            File(workDirectory, scanSourcePageFileName(baseName, position + 1)).also {
                copyDerivedSourcePage(source.pages[index], it, isCancelled)
            }
        }
    }

    private fun createEditedCopy(
        source: CachedScan,
        isCancelled: () -> Boolean,
        writeSources: (File, String) -> List<File>,
    ): CachedScanBuild = storageTransactionLock.withLock {
        requireCurrentOutputMetadata(source)
        val shareRoot = ensureShareRoot(shareCacheRoot())
        val baseName = recentScanCache.nextDerivedCacheId(source.lineageCacheId, "edit")
        val workDirectory = File(shareRoot, ".pending-create-${UUID.randomUUID()}")
        if (!workDirectory.mkdir()) throw IOException("Pending editor cache directory could not be created")
        try {
            // Freeze visible pixels so later filters cannot reveal earlier content or recolor ink.
            val appearanceSettings = googleScannerAppearanceSettings()
            val sources = writeSources(workDirectory, baseName)
            val pages = mapPages(sources.size) { index ->
                if (isCancelled()) throw CancellationException("Document editing cancelled")
                File(workDirectory, scanPageFileName(baseName, index + 1)).also {
                    copyDerivedSourcePage(sources[index], it, isCancelled)
                }
            }
            val pdf = buildScanPdfFromPages(
                output = File(workDirectory, scanPdfFileName(baseName)),
                sourcePages = sources,
                renderedPages = pages,
                appearance = appearanceSettings.selected(),
                target = source.pdfSizeTarget,
                isCancelled = isCancelled,
                pageWords = recognizeWords(pages, isCancelled),
            )
            writeScanAppearanceMetadata(
                directory = workDirectory,
                appearanceSettings = appearanceSettings,
                pdfSizeTarget = source.pdfSizeTarget,
                lineageCacheId = source.lineageCacheId,
                parentCacheId = source.baseName,
                parentEntryId = source.entryId,
                restoreSettingsOnActivation = false,
            )
            initializeOutputMetadata(
                directory = workDirectory,
                cacheId = baseName,
                pageCount = pages.size,
                createdAtEpochMs = clock.millis(),
                pdfSizeTarget = source.pdfSizeTarget,
            )
            scanCacheOutput(File(workDirectory, PRESERVE_PARENT_CACHE_MARKER)).use { it.fd.sync() }
            CachedScanBuild(
                recentScanCache.publishProvisional(workDirectory, File(shareRoot, baseName)), pdf,
            )
        } catch (failure: Throwable) {
            deleteRecursivelyOrSuppress(workDirectory, failure)
            throw failure
        }
    }

    fun createManualCleanupVariant(
        source: CachedScan,
        selectedPageIndex: Int,
        strokes: List<MarkStroke>,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
    ): CachedScanBuild =
        storageTransactionLock.withLock {
            requireCurrentOutputMetadata(source)
            val appearanceSettings = source.appearanceSettings
                ?: throw IOException("Cached scan appearance settings are unavailable")
            if (
                source.sourcePages.size != source.pages.size ||
                    source.sourcePages.isEmpty() ||
                    selectedPageIndex !in source.sourcePages.indices ||
                    source.entryId == null
            ) {
                throw IOException("Cached scan has no immutable cleanup sources")
            }
            validateNormalizedMarkStrokes(strokes)
            if (strokes.any { it.points.size < 3 }) {
                throw IOException("Manual cleanup lasso is incomplete")
            }
            val appearance = appearanceSettings.selected()
            val shareRoot = ensureShareRoot(shareCacheRoot())
            val baseName = recentScanCache.nextDerivedCacheId(source.lineageCacheId, "cleanup")
            val finalDirectory = File(shareRoot, baseName)
            val workDirectory = File(shareRoot, ".pending-create-${UUID.randomUUID()}")
            if (!workDirectory.mkdir()) {
                throw IOException("Pending cleanup cache directory could not be created")
            }
            try {
                val sourcePages =
                    writeMarkedSourcePages(
                        sourcePages = source.sourcePages,
                        workDirectory = workDirectory,
                        derivedBaseName = baseName,
                        selectedPageIndex = selectedPageIndex,
                        isCancelled = isCancelled,
                        renderSelectedPage = { input, output ->
                            renderManualCleanupJpeg(
                                source = input,
                                destination = output,
                                strokes = strokes,
                                isCancelled = isCancelled,
                            )
                        },
                    )
                val renderedPages =
                    mapPages(sourcePages.size) { index ->
                        val page = sourcePages[index]
                        if (isCancelled()) throw CancellationException("Manual cleanup cancelled")
                        File(workDirectory, scanPageFileName(baseName, index + 1)).also { destination ->
                            if (index == selectedPageIndex) {
                                ScanAppearanceRenderer.renderJpeg(
                                    page,
                                    destination,
                                    appearance,
                                    isCancelled = isCancelled,
                                )
                            } else {
                                copyDerivedSourcePage(source.pages[index], destination, isCancelled)
                            }
                        }
                    }
                val pdfBuild =
                    buildScanPdfFromPages(
                        output = File(workDirectory, scanPdfFileName(baseName)),
                        sourcePages = sourcePages,
                        renderedPages = renderedPages,
                        appearance = appearance,
                        target = source.pdfSizeTarget,
                        isCancelled = isCancelled,
                        pageWords = recognizeWords(renderedPages, isCancelled),
                    )
                writeScanAppearanceMetadata(
                    directory = workDirectory,
                    appearanceSettings = appearanceSettings,
                    pdfSizeTarget = source.pdfSizeTarget,
                    lineageCacheId = source.lineageCacheId,
                    parentCacheId = source.baseName,
                    parentEntryId = source.entryId,
                    restoreSettingsOnActivation = false,
                )
                initializeOutputMetadata(
                    directory = workDirectory,
                    cacheId = baseName,
                    pageCount = renderedPages.size,
                    createdAtEpochMs = clock.millis(),
                    pdfSizeTarget = source.pdfSizeTarget,
                )
                scanCacheOutput(File(workDirectory, PRESERVE_PARENT_CACHE_MARKER)).use { output ->
                    output.fd.sync()
                }
                CachedScanBuild(
                    cached = recentScanCache.publishProvisional(workDirectory, finalDirectory),
                    pdf = pdfBuild,
                )
            } catch (failure: Throwable) {
                deleteRecursivelyOrSuppress(workDirectory, failure)
                throw failure
            }
        }

    fun listRecentScans(protectedCacheIds: Set<String> = emptySet()): List<RecentScan> =
        storageTransactionLock.withLock {
            if (!recentScanCache.recoverPendingRemovals()) {
                throw IOException("Pending recent scan removal could not be completed")
            }
            recentScanCache.list(protectedCacheIds).map { scan ->
                val metadata =
                    readOutputMetadata(
                        File(shareCacheRoot(), scan.cacheId),
                        scan.cacheId,
                        scan.pageCount,
                    )
                if (metadata?.hasCompleteExactDeleteInventory(context.packageName) == true) {
                    if (File(shareCacheRoot(), "${scan.cacheId}/$PROVISIONAL_OUTPUT_CREATE_FILE_NAME").exists()) {
                        scan.copy(hasSavedPdf = false, savedImageCount = 0)
                    } else {
                        scan
                    }
                } else {
                    scan.copy(hasSavedPdf = false, savedImageCount = 0)
                }
            }
        }

    fun openCachedScan(cacheId: String): CachedScan? =
        storageTransactionLock.withLock { recentScanCache.open(cacheId) }

    fun openSavedScan(cacheId: String): SavedScan? =
        storageTransactionLock.withLock {
            val cached = recentScanCache.open(cacheId) ?: return@withLock null
            val warnings = mutableListOf<UiMessage>()
            try {
                reconcilePendingMediaOutputs(cached)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                // Keep exact pending ownership for a later retry.
            }
            var outputs =
                cached.entryId?.let { entryId ->
                    readOutputMetadata(
                        File(shareCacheRoot(), cacheId),
                        cacheId,
                        cached.pages.size,
                    )?.takeIf { it.entryId == entryId }
                }
            if (outputs != null) {
                val provisional = reconcileProvisionalOutputCreate(cached, outputs)
                warnings += provisional.warnings
                if (provisional.blocking) {
                    return@withLock savedScan(
                        cached,
                        outputs,
                        warnings,
                        mutationBlocked = true,
                        unknownOutputCreateAcknowledgement = provisional.acknowledgement,
                    )
                }
                try {
                    val reconciled = replacementFor(cached).reconcile()
                    outputs = reconciled.metadata
                    warnings += reconciled.warnings
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    warnings += UiMessage(R.string.shared_output_delete_failed)
                }
            }
            savedScan(
                cached,
                outputs,
                warnings,
            )
        }

    fun acknowledgeUnknownOutputCreate(
        cached: CachedScan,
        acknowledgement: UnknownOutputCreateAcknowledgement,
    ): UnknownOutputAcknowledgementResult =
        storageTransactionLock.withLock {
            if (
                acknowledgement.cacheId != cached.baseName ||
                    acknowledgement.entryId != cached.entryId
            ) return@withLock UnknownOutputAcknowledgementResult.Stale
            val metadata =
                try {
                    requireCurrentOutputMetadata(cached)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    val currentEntryId =
                        try {
                            recentScanCache.open(cached.baseName)?.entryId
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (_: Exception) {
                            return@withLock UnknownOutputAcknowledgementResult.Failed
                        }
                    return@withLock if (currentEntryId != acknowledgement.entryId) {
                        UnknownOutputAcknowledgementResult.Stale
                    } else {
                        UnknownOutputAcknowledgementResult.Failed
                    }
                }
            if (acknowledgement.entryId != metadata.entryId) {
                return@withLock UnknownOutputAcknowledgementResult.Stale
            }
            acknowledgeUnknownProvisionalOutput(
                directory = File(shareCacheRoot(), cached.baseName),
                acknowledgement = acknowledgement,
                pageCount = cached.pages.size,
            )
        }

    fun deleteRecentScan(cacheId: String): Boolean =
        storageTransactionLock.withLock {
            val cached = recentScanCache.open(cacheId) ?: return@withLock false
            try {
                requireResolvedProvisionalOutputCreate(cached)
                if (replacementFor(cached).reconcile().metadata.hasReplacementCleanupPending()) {
                    return@withLock false
                }
            } catch (_: IOException) {
                return@withLock false
            } catch (_: SecurityException) {
                return@withLock false
            }
            recentScanCache.delete(cacheId)
        }

    fun removeRecentPreview(request: OutputDeleteRequest): Boolean =
        storageTransactionLock.withLock {
            if (request.target != RecentDeleteTarget.RemoveFromRecent) return@withLock false
            val cached = recentScanCache.open(request.cacheId) ?: return@withLock false
            if (cached.entryId != request.entryId) return@withLock false
            try {
                requireResolvedProvisionalOutputCreate(cached)
                if (replacementFor(cached).reconcile().metadata.hasReplacementCleanupPending()) {
                    return@withLock false
                }
            } catch (_: IOException) {
                return@withLock false
            } catch (_: SecurityException) {
                return@withLock false
            }
            recentScanCache.delete(request.cacheId)
        }

    fun deleteDurableOutputs(
        request: OutputDeleteRequest,
        deleteRecentCache: Boolean,
    ): OutputDeleteOperationResult =
        deleteDurableOutputsLocked(request, deleteRecentCache)

    private fun deleteDurableOutputsLocked(
        request: OutputDeleteRequest,
        deleteRecentCache: Boolean,
    ): OutputDeleteOperationResult =
        storageTransactionLock.withLock {
            val cached = recentScanCache.open(request.cacheId)
                ?: return@withLock OutputDeleteOperationResult.Stale
            val entryId = cached.entryId
                ?: return@withLock OutputDeleteOperationResult.Stale
            if (entryId != request.entryId) return@withLock OutputDeleteOperationResult.Stale
            val directory = File(shareCacheRoot(), cached.baseName)
            val metadataRead =
                readOutputMetadataResult(directory, cached.baseName, cached.pages.size)
            val decoded =
                when (metadataRead) {
                    is OutputMetadataReadResult.Valid -> metadataRead.metadata
                    OutputMetadataReadResult.Invalid ->
                        return@withLock OutputDeleteOperationResult.IdentityMismatch
                    OutputMetadataReadResult.Failed ->
                        return@withLock OutputDeleteOperationResult.Failed
                }
            var current =
                matchingOutputMetadata(
                    decoded,
                    request.cacheId,
                    entryId,
                ) ?: return@withLock OutputDeleteOperationResult.IdentityMismatch
            if (reconcileProvisionalOutputCreate(cached, current).blocking) {
                return@withLock OutputDeleteOperationResult.IdentityMismatch
            }
            val replacement = replacementFor(cached).reconcile()
            if (replacement.metadata.hasReplacementCleanupPending()) {
                return@withLock OutputDeleteOperationResult.Failed
            }
            current = replacement.metadata
            if (!deleteRecentCache && outputDeleteTargetIsAbsent(current, request.target)) {
                return@withLock OutputDeleteOperationResult.Stale
            }
            val metadata =
                matchingDeleteMetadata(
                    current,
                    request,
                    context.packageName,
                ) ?: return@withLock OutputDeleteOperationResult.IdentityMismatch
            val selected =
                buildList<Pair<String, () -> OutputDeleteStatus>> {
                    if (
                        request.target == RecentDeleteTarget.Pdf ||
                            request.target == RecentDeleteTarget.Both
                    ) {
                        val pdf = metadata.pdf
                            ?: return@withLock OutputDeleteOperationResult.Failed
                        add(pdf.uri to { outputDeleter.deletePdf(pdf) })
                    }
                    if (
                        request.target == RecentDeleteTarget.Images ||
                            request.target == RecentDeleteTarget.Both
                    ) {
                        if (metadata.images.isEmpty()) {
                            return@withLock OutputDeleteOperationResult.Failed
                        }
                        metadata.images.forEach { image ->
                            add(image.uri to { outputDeleter.deleteImage(cached, image) })
                        }
                    }
                }
            if (
                request.target == RecentDeleteTarget.RemoveFromRecent ||
                    selected.isEmpty() ||
                    selected.map { it.first }.distinct().size != selected.size
            ) {
                return@withLock OutputDeleteOperationResult.Failed
            }
            val outcomes = selected.associate { (uri, delete) -> uri to delete() }
            val reduction = reduceOutputDeletion(metadata, request.target, outcomes)
            val removeRecent =
                deleteRecentCache && reduction.allRequestedRemoved &&
                    reduction.metadata.pdf == null && reduction.metadata.images.isEmpty()
            val committed =
                try {
                    rewriteOutputMetadata(
                        directory = directory,
                        expectedCacheId = request.cacheId,
                        expectedEntryId = entryId,
                        pageCount = cached.pages.size,
                    ) {
                        reduction.metadata.copy(
                            removeRecentPending =
                                metadata.removeRecentPending ||
                                    removeRecent,
                        )
                    }
                    true
                } catch (_: IOException) {
                    false
                } catch (_: SecurityException) {
                    false
                }
            if (!committed) {
                return@withLock outputDeleteOperationResult(
                    outcomes = outcomes.values,
                    metadataCommitted = false,
                    cacheDeletionRequested = removeRecent,
                    cacheDeleted = false,
                )
            }
            val cacheDeleted =
                removeRecent && recentScanCache.delete(request.cacheId)
            outputDeleteOperationResult(
                outcomes = outcomes.values,
                metadataCommitted = true,
                cacheDeletionRequested = removeRecent,
                cacheDeleted = cacheDeleted,
            )
        }

    fun livePdfTreeUris(): Set<String> = liveOutputTreeUris()

    fun liveOutputTreeUris(): Set<String> =
        storageTransactionLock.withLock {
            val root = ensureShareRoot(shareCacheRoot())
            maintainPendingDirectories(root)
            val entries =
                readCacheEntries(root, includeProvisional = true)
                    .associateBy(ParsedCacheEntry::directory)
            val children = root.listFiles() ?: throw IOException("Share cache could not be listed")
            val metadataTrees = completeOutputTreeGrantInventory(
                children.map { child ->
                    val directory = child.absoluteFile
                    OutputMetadataInventoryEntry(
                        sidecarPresent = outputSidecarExists(directory),
                        metadata =
                            entries[directory]?.outputs?.takeIf {
                                it.hasCompleteExactDeleteInventory(context.packageName)
                            },
                    )
                },
            ) ?: throw IOException("Output tree grant inventory is incomplete")
            val markerTrees =
                entries.values.mapNotNull { entry ->
                    val metadata = entry.outputs
                        ?: throw IOException("Output tree grant inventory is incomplete")
                    when (
                        val marker = readProvisionalOutputCreate(
                            entry.directory,
                            entry.recent.cacheId,
                            metadata.entryId,
                            entry.recent.pageCount,
                        )
                    ) {
                        ProvisionalOutputCreateReadResult.Absent -> null
                        is ProvisionalOutputCreateReadResult.Valid -> marker.marker.treeUri
                        ProvisionalOutputCreateReadResult.Invalid,
                        ProvisionalOutputCreateReadResult.Failed,
                        -> throw IOException("Provisional output marker inventory is incomplete")
                    }
                }
            metadataTrees + markerTrees
        }

    fun nextDerivedCacheId(sourceCacheId: String, suffix: String): String =
        recentScanCache.nextDerivedCacheId(sourceCacheId, suffix)

    fun publishCacheEntry(
        workDir: File,
        finalDir: File,
    ): CachedScan =
        recentScanCache.publishProvisional(workDir, finalDir)

    fun activateProvisionalCacheEntry(
        candidate: CachedScan,
        retireCacheId: String? = null,
        protectedCacheIds: Set<String> = emptySet(),
    ): CachedScan =
        storageTransactionLock.withLock {
            requireCurrentOutputMetadata(candidate)
            recentScanCache.activateProvisional(
                candidate.baseName,
                retireCacheId,
                protectedCacheIds,
            )
        }

    fun isProvisionalCacheEntry(candidate: CachedScan): Boolean =
        storageTransactionLock.withLock {
            requireCurrentOutputMetadata(candidate)
            recentScanCache.isProvisional(candidate.baseName)
        }

    fun reconcileProvisionalCacheEntries(authoritative: CachedScan?) =
        storageTransactionLock.withLock {
            val authoritativeCacheId =
                authoritative?.let { candidate ->
                    requireCurrentOutputMetadata(candidate)
                    candidate.baseName.takeIf { recentScanCache.isProvisional(it) }
                }
            recentScanCache.reconcileProvisionals(authoritativeCacheId)
        }

    fun deleteProvisionalCacheEntry(candidate: CachedScan): Boolean =
        storageTransactionLock.withLock {
            val metadata = requireCurrentOutputMetadata(candidate)
            recentScanCache.deleteProvisional(candidate.baseName, metadata.entryId)
        }

    fun activateCheckpointProvisional(candidate: CachedScan): CachedScan =
        storageTransactionLock.withLock {
            requireCurrentOutputMetadata(candidate)
            recentScanCache.activateCheckpointProvisional(candidate.baseName)
        }

    fun deleteCachedScan(cached: CachedScan): Boolean =
        storageTransactionLock.withLock {
            try {
                requireResolvedProvisionalOutputCreate(cached)
                if (replacementFor(cached).reconcile().metadata.hasReplacementCleanupPending()) {
                    return@withLock false
                }
                val entryId = cached.entryId ?: return@withLock false
                recentScanCache.deleteExact(cached.baseName, entryId)
            } catch (_: IOException) {
                false
            } catch (_: SecurityException) {
                false
            }
        }

    fun replacePdfOutput(cached: CachedScan, treeUri: String?): OutputReplacementResult =
        storageTransactionLock.withLock {
            requireReadableFile(cached.pdf)
            requireResolvedProvisionalOutputCreate(cached)
            val replacement = replacementFor(cached)
            val reconciled = upgradeImagesForV3(cached, replacement.reconcile())
            replacePdfOutputLocked(cached, cached.pdf, treeUri, reconciled)
        }

    fun renamePdfOutput(
        cached: CachedScan,
        baseName: String,
    ): OutputReplacementResult =
        storageTransactionLock.withLock {
            val normalized = normalizeOutputBaseName(baseName)
                ?: throw IllegalArgumentException("PDF output name is invalid")
            requireReadableFile(cached.pdf)
            requireResolvedProvisionalOutputCreate(cached)
            val reconciled = upgradeImagesForV3(cached, replacementFor(cached).reconcile())
            val active = reconciled.metadata.pdf?.takeUnless(PdfOutputRef::pending)
                ?: throw IOException("Saved PDF is unavailable")
            replacePdfOutputLocked(
                cached = cached,
                sourcePdf = cached.pdf,
                treeUri = active.treeUri,
                current = reconciled,
                requestedDisplayName = pdfOutputDisplayName(normalized),
            )
        }

    private fun replacePdfOutputLocked(
        cached: CachedScan,
        sourcePdf: File,
        treeUri: String?,
        current: OutputReplacementJournalResult,
        pdfSizeTarget: PdfSizeTarget? = null,
        reconcileLocalPdf: Boolean = true,
        requestedDisplayName: String? = null,
        album: String = DEFAULT_ALBUM_NAME,
    ): OutputReplacementResult {
        requireReadableFile(sourcePdf)
        val fingerprint = fingerprintFile(sourcePdf)
        val displayName =
            requestedDisplayName
                ?: current.metadata.pdf?.displayName
                ?: current.metadata.retryPdfDisplayName
                ?: scanPdfFileName(cached.baseName)
        if (
            pdfReplacementIsUnchanged(
                current.metadata.pdf,
                treeUri,
                fingerprint,
                desiredDisplayName = displayName,
            ) &&
                verifyExistingPdf(requireNotNull(current.metadata.pdf), fingerprint)
        ) {
            val activated =
                if (pdfSizeTarget == null) {
                    current.metadata
                } else {
                    current.metadata.copy(
                        pdfSizeTarget = pdfSizeTarget,
                        version = OUTPUT_METADATA_VERSION,
                    )
                }
            val metadata =
                if (activated == current.metadata) {
                    current.metadata
                } else {
                    rewriteCachedOutputMetadata(cached, reconcileLocalPdf) { observed ->
                        exactReplacementMetadataUpdate(observed, current.metadata, activated)
                    }
                }
            val scan = savedScan(cached, metadata, current.warnings)
            return OutputReplacementResult(scan, current.warnings)
        }
        var marker =
            newProvisionalOutputCreate(
                cached,
                ProvisionalOutputKind.Pdf,
                page = null,
                provider =
                    if (treeUri == null) ProvisionalOutputProvider.MediaStore
                    else ProvisionalOutputProvider.Saf,
                displayName = displayName,
                mimeType = PDF_MIME_TYPE,
                treeUri = treeUri,
                fingerprint = fingerprint.takeIf { treeUri != null },
            )
        val result =
            replacementFor(cached, reconcileLocalPdf).replacePdf(
                create = { missingPdf ->
                    if (treeUri == null) {
                        try {
                            savePdfToDownloads(
                                sourcePdf,
                                displayName,
                                album,
                                beforeCreate = { writeProvisionalOutputCreate(cached, marker) },
                                onCreated = {
                                    marker = updateProvisionalOutputCreate(cached, marker, it, missingPdf)
                                },
                                onIdentified = { uri, providerName ->
                                    marker =
                                        updateProvisionalOutputCreateIdentity(
                                            cached,
                                            marker,
                                            uri,
                                            providerName,
                                        )
                                },
                            ).toPdfOutputRef()
                        } catch (failure: PendingMediaFailure) {
                            clearResolvedProvisionalOutputCreateAfterFailure(
                                cached,
                                marker,
                                failure,
                                outputMayRemain = failure.rollbackFailed,
                            )
                            throw failure
                        }
                    } else {
                        try {
                            createSafOutput(
                                provisional = marker,
                                source = sourcePdf,
                                displayName = displayName,
                                mimeType = PDF_MIME_TYPE,
                                treeUriValue = treeUri,
                                beforeCreate = { writeProvisionalOutputCreate(cached, marker) },
                                onCreated = {
                                    marker = updateProvisionalOutputCreate(cached, marker, it, missingPdf)
                                },
                                onIdentified = { uri, providerName ->
                                    marker =
                                        updateProvisionalOutputCreateIdentity(
                                            cached,
                                            marker,
                                            uri,
                                            providerName,
                                        )
                                },
                            ).toPdfOutputRef()
                        } catch (failure: SafOutputCreationFailure) {
                            clearResolvedProvisionalOutputCreateAfterFailure(
                                cached,
                                marker,
                                failure,
                                outputMayRemain = failure.outputCreated,
                            )
                            throw failure
                        }
                    }
                },
                onStaged = { clearProvisionalOutputCreate(cached, marker) },
                publish = { output ->
                    if (output.treeUri != null) {
                        verifySafOutput(
                            output.treeUri.toUri(), output.uri.toUri(), PDF_MIME_TYPE,
                            output.outputFingerprint() ?: throw IOException("SAF PDF fingerprint is unavailable"),
                        ).toPdfOutputRef()
                    } else if (!output.pending) {
                        output
                    } else {
                        publishPendingFile(
                            output.toSavedMediaOutput(),
                            MediaOutputCollection.Downloads,
                        ).toPdfOutputRef()
                    }
                },
                activePdfSizeTarget = pdfSizeTarget,
            )
        val warnings = (current.warnings + result.warnings).distinct()
        return OutputReplacementResult(savedScan(cached, result.metadata, warnings), warnings)
    }

    fun replacePdfSize(
        cached: CachedScan,
        target: PdfSizeTarget,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
    ): OutputReplacementResult {
        val appearance = cached.appearance ?: throw IOException("Scan appearance is unavailable")
        if (
            cached.sourcePages.isEmpty() ||
                cached.sourcePages.size != cached.pages.size ||
                cached.appearanceSettings == null
        ) {
            throw IOException("Scan appearance sources are incomplete")
        }
        storageTransactionLock.withLock { requireCurrentOutputMetadata(cached) }
        val workDirectory = createOutputStagingDirectory()
        val candidate = File(workDirectory, "replacement.pdf")
        var operationFailure: Throwable? = null
        var cleanupFailed = false
        var replacementResult: OutputReplacementResult? = null
        var localJournal: LocalPdfReplacementJournal? = null
        try {
            val build =
                buildReplacementScanPdf(
                    output = candidate,
                    sourcePages = cached.sourcePages,
                    renderedPages = cached.pages,
                    renderedDimensions = cached.pages.map(::readJpegDimensions),
                    appearance = appearance,
                    target = target,
                    isCancelled = isCancelled,
                    pageWords = recognizeWords(cached.pages, isCancelled),
                )
            replacementResult = storageTransactionLock.withLock {
                requireResolvedProvisionalOutputCreate(cached)
                var current = replacementFor(cached).reconcile()
                current = upgradeImagesForV3(cached, current)
                localJournal =
                    prepareLocalPdfReplacement(
                        directory = File(shareCacheRoot(), cached.baseName),
                        cacheId = cached.baseName,
                        entryId = current.metadata.entryId,
                        pageCount = cached.pages.size,
                        cachedPdf = cached.pdf,
                        candidatePdf = candidate,
                        oldTarget = cached.pdfSizeTarget,
                        newTarget = target,
                        isCancelled = isCancelled,
                    )
                localJournal = publishLocalPdfReplacement(
                    directory = File(shareCacheRoot(), cached.baseName),
                    expected = checkNotNull(localJournal),
                    cachedPdf = cached.pdf,
                    isCancelled = isCancelled,
                )
                val result =
                    if (current.metadata.pdf == null) {
                        val updated =
                            current.metadata.copy(
                                pdfSizeTarget = target,
                                version = OUTPUT_METADATA_VERSION,
                            )
                        val stored =
                            rewriteCachedOutputMetadata(cached, reconcileLocalPdf = false) { observed ->
                                exactReplacementMetadataUpdate(observed, current.metadata, updated)
                            }
                        OutputReplacementResult(
                            savedScan(cached, stored, current.warnings),
                            current.warnings,
                        )
                    } else {
                        replacePdfOutputLocked(
                            cached = cached,
                            sourcePdf = cached.pdf,
                            treeUri = current.metadata.pdf.treeUri,
                            current = current,
                            pdfSizeTarget = target,
                            reconcileLocalPdf = false,
                        )
                    }
                localJournal =
                    markLocalPdfReplacementOutputsCommitted(
                        directory = File(shareCacheRoot(), cached.baseName),
                        expected = checkNotNull(localJournal),
                        pageCount = cached.pages.size,
                    )
                reconcileLocalPdfReplacement(
                    directory = File(shareCacheRoot(), cached.baseName),
                    cacheId = cached.baseName,
                    pageCount = cached.pages.size,
                    cachedPdf = cached.pdf,
                )
                val warnings =
                    (result.warnings + listOfNotNull(pdfSizeTargetWarning(target, build.bytes)))
                        .distinct()
                result.copy(
                    scan =
                        result.scan.copy(
                            cached = cached.copy(pdfSizeTarget = target),
                            warnings = (result.scan.warnings + warnings).distinct(),
                        ),
                    warnings = warnings,
                )
            }
        } catch (failure: Throwable) {
            operationFailure = failure
            if (localJournal != null) {
                try {
                    storageTransactionLock.withLock {
                        reconcileLocalPdfReplacement(
                            directory = File(shareCacheRoot(), cached.baseName),
                            cacheId = cached.baseName,
                            pageCount = cached.pages.size,
                            cachedPdf = cached.pdf,
                        )
                    }
                } catch (rollbackFailure: Throwable) {
                    if (rollbackFailure !== failure) failure.addSuppressed(rollbackFailure)
                }
            }
            throw failure
        } finally {
            val cleanupFailure =
                try {
                    IOException("PDF output staging could not be cleaned")
                        .takeIf {
                            workDirectory.exists() &&
                                !deleteTreeWithoutFollowingLinks(workDirectory)
                        }
                } catch (failure: Exception) {
                    IOException("PDF output staging could not be cleaned", failure)
                }
            if (cleanupFailure != null) {
                if (operationFailure == null) cleanupFailed = true
                else operationFailure.addSuppressed(cleanupFailure)
            }
        }
        return replacementWithScratchCleanupWarning(
            checkNotNull(replacementResult),
            cleanupFailed,
        )
    }

    fun relocateImageOutputs(
        cached: CachedScan,
        treeUri: String,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
    ): OutputReplacementResult {
        requireCanonicalOutputTreeUri(treeUri.toUri())
        require(cached.pages.isNotEmpty()) { "Scan has no pages" }
        val workDirectory = createOutputStagingDirectory()
        var operationFailure: Throwable? = null
        var cleanupFailed = false
        var replacementResult: OutputReplacementResult? = null
        try {
            replacementResult = storageTransactionLock.withLock {
                requireResolvedProvisionalOutputCreate(cached)
                var current = replacementFor(cached).reconcile()
                current = upgradeImagesForV3(cached, current)
                val active = existingCompleteImagesForSave(current.metadata, cached.pages.size)
                val staged =
                    if (active == null) {
                        cached.pages.mapIndexed { index, page ->
                            val destination = File(workDirectory, "page-${index + 1}.jpg")
                            val options =
                                ImageExportOptions(
                                    ImageExportFormat.Original,
                                    ImageSizePreset.Original,
                                    treeUri = treeUri,
                                )
                            StagedImageOutput(
                                renderImageExport(
                                    page,
                                    destination,
                                    resolveImageExport(options),
                                    isCancelled,
                                ),
                                PersistedImageExportIntent(
                                    format = options.format,
                                    sizePreset = options.sizePreset,
                                    customMaxDimension = options.customMaxDimension,
                                    treeUri = treeUri,
                                ),
                            )
                        }
                    } else {
                        stageExistingImageOutputs(
                            active,
                            treeUri,
                            workDirectory,
                            isCancelled,
                        )
                    }
                replaceStagedImageOutputs(cached, current, staged)
            }
        } catch (failure: Throwable) {
            operationFailure = failure
            throw failure
        } finally {
            val cleanupFailure =
                try {
                    IOException("Image output staging could not be cleaned")
                        .takeIf {
                            workDirectory.exists() &&
                                !deleteTreeWithoutFollowingLinks(workDirectory)
                        }
                } catch (failure: Exception) {
                    IOException("Image output staging could not be cleaned", failure)
                }
            if (cleanupFailure != null) {
                if (operationFailure == null) cleanupFailed = true
                else operationFailure.addSuppressed(cleanupFailure)
            }
        }
        return replacementWithScratchCleanupWarning(
            checkNotNull(replacementResult),
            cleanupFailed,
        )
    }

    fun renameImageOutputs(
        cached: CachedScan,
        baseName: String,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
    ): OutputReplacementResult {
        val normalized = normalizeOutputBaseName(baseName)
            ?: throw IllegalArgumentException("Image output name is invalid")
        require(cached.pages.isNotEmpty()) { "Scan has no pages" }
        val workDirectory = createOutputStagingDirectory()
        var operationFailure: Throwable? = null
        var cleanupFailed = false
        var replacementResult: OutputReplacementResult? = null
        try {
            replacementResult = storageTransactionLock.withLock {
                requireResolvedProvisionalOutputCreate(cached)
                var current = replacementFor(cached).reconcile()
                current = upgradeImagesForV3(cached, current)
                val active = existingCompleteImagesForSave(current.metadata, cached.pages.size)
                    ?: throw IOException("Saved images are unavailable")
                val destinations = active.map(ImageOutputRef::treeUri).distinct()
                if (destinations.size != 1) throw IOException("Image destinations do not match")
                val staged =
                    stageExistingImageOutputs(
                        active,
                        destinations.single(),
                        workDirectory,
                        isCancelled,
                    )
                replaceStagedImageOutputs(cached, current, staged, normalized)
            }
        } catch (failure: Throwable) {
            operationFailure = failure
            throw failure
        } finally {
            val cleanupFailure =
                try {
                    IOException("Image output staging could not be cleaned")
                        .takeIf {
                            workDirectory.exists() &&
                                !deleteTreeWithoutFollowingLinks(workDirectory)
                        }
                } catch (failure: Exception) {
                    IOException("Image output staging could not be cleaned", failure)
                }
            if (cleanupFailure != null) {
                if (operationFailure == null) cleanupFailed = true
                else operationFailure.addSuppressed(cleanupFailure)
            }
        }
        return replacementWithScratchCleanupWarning(
            checkNotNull(replacementResult),
            cleanupFailed,
        )
    }

    private fun stageExistingImageOutputs(
        active: List<ImageOutputRef>,
        treeUri: String?,
        workDirectory: File,
        isCancelled: () -> Boolean,
    ): List<StagedImageOutput> =
        active.map { output ->
            if (isCancelled()) throw CancellationException("Image output copy cancelled")
            val fingerprint = output.outputFingerprint()
                ?: throw IOException("Saved image fingerprint is unavailable")
            val mimeType = output.mimeType
                ?: throw IOException("Saved image MIME type is unavailable")
            val extension =
                when (mimeType) {
                    JPEG_MIME_TYPE -> "jpg"
                    PNG_MIME_TYPE -> "png"
                    else -> throw IOException("Saved image MIME type is unsupported")
                }
            val destination = File(workDirectory, "page-${output.page}.$extension")
            val input = resolver.openInputStream(output.uri.toUri())
                ?: throw IOException("Saved image could not be opened")
            copyExactOutput(input, destination, fingerprint, isCancelled)
            val format = output.format
                ?: throw IOException("Saved image format is unavailable")
            StagedImageOutput(
                RenderedImageExport(
                    file = destination,
                    mimeType = mimeType,
                    extension = extension,
                    width = requireNotNull(output.width),
                    height = requireNotNull(output.height),
                    exactSourceCopy = true,
                ),
                PersistedImageExportIntent(
                    format = format,
                    sizePreset = output.sizePreset,
                    customMaxDimension = output.customMaxDimension,
                    treeUri = treeUri,
                ),
            )
        }

    fun replaceImageOutputs(
        cached: CachedScan,
        options: ImageExportOptions,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
    ): OutputReplacementResult {
        val resolved = resolveImageExport(options)
        require(cached.pages.isNotEmpty()) { "Scan has no pages" }
        val workDirectory = createOutputStagingDirectory()
        var operationFailure: Throwable? = null
        var cleanupFailed = false
        var replacementResult: OutputReplacementResult? = null
        try {
            val rendered =
                cached.pages.mapIndexed { index, source ->
                    val page = index + 1
                    val requestedExtension =
                        when (resolved.format) {
                            ImageExportFormat.Png -> "png"
                            ImageExportFormat.Original,
                            ImageExportFormat.Jpeg,
                            -> "jpg"
                        }
                    val output = renderImageExport(
                        source = source,
                        destination =
                            File(
                                workDirectory,
                                "${cached.baseName}_${page.toString().padStart(2, '0')}.$requestedExtension",
                            ),
                        options = resolved,
                        isCancelled = isCancelled,
                    )
                    StagedImageOutput(
                        output,
                        PersistedImageExportIntent(
                            format = options.format,
                            sizePreset = options.sizePreset,
                            customMaxDimension = options.customMaxDimension,
                            treeUri = resolved.treeUri,
                        ),
                    )
                }
            replacementResult = storageTransactionLock.withLock {
                requireResolvedProvisionalOutputCreate(cached)
                var current = replacementFor(cached).reconcile()
                current = upgradeImagesForV3(cached, current)
                replaceStagedImageOutputs(cached, current, rendered)
            }
        } catch (failure: Throwable) {
            operationFailure = failure
            throw failure
        } finally {
            val cleanupFailure =
                try {
                    IOException("Image output staging could not be cleaned")
                        .takeIf {
                            workDirectory.exists() &&
                                !deleteTreeWithoutFollowingLinks(workDirectory)
                        }
                } catch (failure: Exception) {
                    IOException("Image output staging could not be cleaned", failure)
                }
            if (cleanupFailure != null) {
                if (operationFailure == null) cleanupFailed = true
                else operationFailure.addSuppressed(cleanupFailure)
            }
        }
        return replacementWithScratchCleanupWarning(
            checkNotNull(replacementResult),
            cleanupFailed,
        )
    }

    private fun replaceStagedImageOutputs(
        cached: CachedScan,
        current: OutputReplacementJournalResult,
        staged: List<StagedImageOutput>,
        requestedBaseName: String? = null,
        album: String = DEFAULT_ALBUM_NAME,
        missingImages: List<ImageOutputRef> = emptyList(),
    ): OutputReplacementResult {
        require(staged.isNotEmpty()) { "Image replacement is empty" }
        val treeUris = staged.map { it.intent.treeUri }.distinct()
        if (treeUris.size != 1) throw IOException("Image destinations do not match")
        val treeUri = treeUris.single()
        val outputBaseName =
            requestedBaseName
                ?: imageOutputBaseName(current.metadata.images.map { it.page to it.displayName })
                ?: cached.baseName
        if (
            missingImages.isEmpty() && current.metadata.images.size == staged.size &&
                current.metadata.images.zip(staged).all { (saved, replacement) ->
                    val output = replacement.rendered
                    val intent = replacement.intent
                    imageReplacementIsUnchanged(
                        current = saved,
                        treeUri = treeUri,
                        mimeType = output.mimeType,
                        width = output.width,
                        height = output.height,
                        format = intent.format,
                        sizePreset = intent.sizePreset,
                        customMaxDimension = intent.customMaxDimension,
                        fingerprint = fingerprintFile(output.file),
                        desiredDisplayName =
                            imageOutputDisplayName(outputBaseName, saved.page, output.extension),
                    ) && verifyExistingImage(saved)
                }
        ) {
            val scan = savedScan(cached, current.metadata, current.warnings)
            return OutputReplacementResult(scan, current.warnings)
        }
        val replacement = replacementFor(cached)
        val markers = mutableMapOf<String, ProvisionalOutputCreate>()
        val result =
            replacement.replaceImages(
                pageCount = staged.size,
                missingImages = missingImages,
                create = { page ->
                    val source = staged[page - 1]
                    val output = source.rendered
                    val displayName = imageOutputDisplayName(outputBaseName, page, output.extension)
                    var marker =
                        newProvisionalOutputCreate(
                            cached,
                            ProvisionalOutputKind.Image,
                            page,
                            if (treeUri == null) ProvisionalOutputProvider.MediaStore
                            else ProvisionalOutputProvider.Saf,
                            displayName,
                            output.mimeType,
                            treeUri,
                            fingerprint = if (treeUri == null) null else fingerprintFile(output.file),
                        )
                    if (treeUri == null) {
                        val values =
                            pendingValues(
                                displayName,
                                output.mimeType,
                                "${Environment.DIRECTORY_PICTURES}/${normalizeAlbumName(album)}",
                            )
                        try {
                            insertPendingFile(
                                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                                values,
                                output.file,
                                MediaOutputCollection.Images,
                                output.mimeType,
                                beforeCreate = { writeProvisionalOutputCreate(cached, marker) },
                                onCreated = {
                                    marker = updateProvisionalOutputCreate(cached, marker, it, missingImages = missingImages)
                                },
                                onIdentified = { uri, providerName ->
                                    marker =
                                        updateProvisionalOutputCreateIdentity(
                                            cached,
                                            marker,
                                            uri,
                                            providerName,
                                        )
                                },
                            ).toImageOutputRef(page, output, source.intent)
                        } catch (failure: PendingMediaFailure) {
                            clearResolvedProvisionalOutputCreateAfterFailure(
                                cached,
                                marker,
                                failure,
                                outputMayRemain = failure.rollbackFailed,
                            )
                            throw failure
                        }
                    } else {
                        try {
                            createSafOutput(
                                provisional = marker,
                                source = output.file,
                                displayName = displayName,
                                mimeType = output.mimeType,
                                treeUriValue = treeUri,
                                expectedWidth = output.width,
                                expectedHeight = output.height,
                                beforeCreate = { writeProvisionalOutputCreate(cached, marker) },
                                onCreated = {
                                    marker = updateProvisionalOutputCreate(cached, marker, it)
                                },
                                onIdentified = { uri, providerName ->
                                    marker =
                                        updateProvisionalOutputCreateIdentity(
                                            cached,
                                            marker,
                                            uri,
                                            providerName,
                                        )
                                },
                            ).toImageOutputRef(page, output, source.intent)
                        } catch (failure: SafOutputCreationFailure) {
                            clearResolvedProvisionalOutputCreateAfterFailure(
                                cached,
                                marker,
                                failure,
                                outputMayRemain = failure.outputCreated,
                            )
                            throw failure
                        }
                    }.also { markers[it.uri] = marker }
                },
                onStaged = { output ->
                    val marker = markers.remove(output.uri)
                        ?: throw IOException("Provisional image marker is unavailable")
                    clearProvisionalOutputCreate(cached, marker)
                },
                publish = { output ->
                    if (output.treeUri != null) {
                        verifySafImageOutput(output)
                    } else if (!output.pending) {
                        output
                    } else {
                        publishPendingFile(
                            output.toSavedMediaOutput(),
                            MediaOutputCollection.Images,
                        ).toImageOutputRef(
                            page = output.page,
                            width = requireNotNull(output.width),
                            height = requireNotNull(output.height),
                            format = requireNotNull(output.format),
                            sizePreset = output.sizePreset,
                            customMaxDimension = output.customMaxDimension,
                        )
                    }
                },
                validatePublished = { outputs, accept ->
                    if (treeUri == null) {
                        outputs.forEach(accept)
                    } else {
                        val verified = outputs.map { verifySafImageOutput(it).also(accept) }
                        verified.forEach { output ->
                            val row = readSafOutputIdentity(
                                requireNotNull(output.treeUri).toUri(), output.uri.toUri(),
                                requireNotNull(output.mimeType),
                            )
                            accept(output.copy(displayName = row.displayName, mimeType = row.mimeType))
                        }
                    }
                },
            )
        val warnings = (current.warnings + result.warnings).distinct()
        return OutputReplacementResult(savedScan(cached, result.metadata, warnings), warnings)
    }

    fun reconcileRetiredOutputs(cached: CachedScan): OutputReplacementResult =
        storageTransactionLock.withLock {
            val metadata = requireCurrentOutputMetadata(cached)
            val provisional = reconcileProvisionalOutputCreate(cached, metadata)
            if (provisional.blocking) {
                return@withLock OutputReplacementResult(
                    savedScan(
                        cached,
                        metadata,
                        provisional.warnings,
                        mutationBlocked = true,
                        unknownOutputCreateAcknowledgement = provisional.acknowledgement,
                    ),
                    provisional.warnings,
                )
            }
            val result = replacementFor(cached).reconcile()
            val scan = savedScan(cached, result.metadata, result.warnings)
            OutputReplacementResult(scan, result.warnings)
        }

    fun saveImages(
        cached: CachedScan,
        album: String,
    ): List<Uri> =
        storageTransactionLock.withLock {
            try {
                require(cached.pages.isNotEmpty()) { "Scan has no pages" }
                reconcilePendingMediaOutputs(cached)
                requireResolvedProvisionalOutputCreate(cached)
                val initial = requireCurrentOutputMetadata(cached)
                val missing =
                    existingCompleteImagesForSave(initial, cached.pages.size)?.let { existing ->
                        when (imageOutputPresence(existing.map { outputDeleter.queryImage(cached, it) })) {
                            ImageOutputPresence.Present ->
                                return@withLock existing.map { it.uri.toUri() }
                            ImageOutputPresence.Deleted -> existing
                            ImageOutputPresence.Uncertain ->
                                throw IOException("Saved image identity could not be verified")
                        }
                    }
                val current = replacementFor(cached).reconcile()
                val staged =
                    cached.pages.map { source ->
                        val bounds = readJpegDimensions(source)
                        val orientation =
                            imageExifOrientation(
                                ExifInterface(source).getAttributeInt(
                                    ExifInterface.TAG_ORIENTATION,
                                    ExifInterface.ORIENTATION_NORMAL,
                                ),
                            )
                        val dimensions =
                            orientedImageExportDimensions(
                                bounds.width,
                                bounds.height,
                                orientation,
                            )
                        StagedImageOutput(
                            rendered =
                                RenderedImageExport(
                                    file = source,
                                    mimeType = JPEG_MIME_TYPE,
                                    extension = "jpg",
                                    width = dimensions.width,
                                    height = dimensions.height,
                                    exactSourceCopy = true,
                                ),
                            intent =
                                PersistedImageExportIntent(
                                    format = ImageExportFormat.Jpeg,
                                    sizePreset = ImageSizePreset.Original,
                                    customMaxDimension = null,
                                    treeUri = null,
                                ),
                        )
                    }
                replaceStagedImageOutputs(cached, current, staged, album = album, missingImages = missing.orEmpty())
                    .scan.galleryPages
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (exception: Exception) {
                throw ImageSaveFailure(exception)
            }
        }

    fun savePdf(
        cached: CachedScan,
        album: String,
        pdfTreeUri: String?,
    ): SavedPdfOutput =
        storageTransactionLock.withLock {
            var failureWarning: UiMessage? = null
            try {
                requireReadableFile(cached.pdf)
                reconcilePendingMediaOutputs(cached)
                requireResolvedProvisionalOutputCreate(cached)
                val current =
                    upgradeImagesForV3(
                        cached,
                        replacementFor(cached).reconcile(),
                    )
                if (pdfTreeUri != null) {
                    try {
                        replacePdfOutputLocked(
                            cached,
                            cached.pdf,
                            pdfTreeUri,
                            current,
                            album = album,
                        )
                    } catch (failure: SafOutputCreationFailure) {
                        if (failure.outputCreated) {
                            failureWarning =
                                safFallbackWarning(cleanupFailed = true, savedToDownloads = false)
                            throw failure
                        }
                        replacePdfOutputLocked(
                            cached,
                            cached.pdf,
                            treeUri = null,
                            current,
                            album = album,
                        ).also {
                            failureWarning =
                                safFallbackWarning(
                                    cleanupFailed = false,
                                    savedToDownloads = true,
                                )
                        }
                    }
                } else {
                    replacePdfOutputLocked(
                        cached,
                        cached.pdf,
                        treeUri = null,
                        current,
                        album = album,
                    )
                }
                val output = requireCurrentOutputMetadata(cached).pdf
                    ?: throw IOException("Saved PDF metadata is unavailable")
                SavedPdfOutput(
                    uri = output.uri.toUri(),
                    treeUri = output.treeUri?.toUri(),
                    warning = failureWarning,
                    displayName = output.displayName,
                    mimeType = output.mimeType,
                    ownerPackageName = output.ownerPackageName,
                    byteLength = output.byteLength,
                    sha256 = output.sha256,
                )
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (exception: Exception) {
                throw PdfSaveFailure(
                    failureWarning,
                    exception,
                    rollbackFailed =
                        (exception as? SafOutputCreationFailure)?.outputCreated == true,
                )
            }
        }

    fun loadThumbnail(firstPage: File, maxSize: Int = DEFAULT_THUMBNAIL_SIZE): Bitmap? {
        if (!firstPage.isFile || firstPage.length() <= 0L) {
            return null
        }
        require(maxSize > 0) { "Maximum thumbnail size must be positive" }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(firstPage.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return null
        }
        val options =
            BitmapFactory.Options().apply {
                inSampleSize = thumbnailSampleSize(bounds.outWidth, bounds.outHeight, maxSize)
            }
        return BitmapFactory.decodeFile(firstPage.path, options)
    }

    private fun shareCacheRoot(): File {
        val cacheRoot = context.cacheDir.canonicalFile
        val root = File(cacheRoot, "share").absoluteFile
        if (root.canonicalFile != root || root.parentFile != cacheRoot) {
            throw IOException("Share cache path is unsafe")
        }
        return root
    }

    private fun rewriteCachedOutputMetadata(
        cached: CachedScan,
        reconcileLocalPdf: Boolean = true,
        update: (OutputMetadata) -> OutputMetadata,
    ): OutputMetadata {
        val current = requireCurrentOutputMetadata(cached, reconcileLocalPdf)
        return rewriteOutputMetadata(
            directory = File(shareCacheRoot(), cached.baseName),
            expectedCacheId = cached.baseName,
            expectedEntryId = current.entryId,
            pageCount = cached.pages.size,
            update = update,
        )
    }

    private fun replacementFor(
        cached: CachedScan,
        reconcileLocalPdf: Boolean = true,
    ): DurableOutputReplacement =
        DurableOutputReplacement(
            readMetadata = { requireCurrentOutputMetadata(cached, reconcileLocalPdf) },
            writeMetadata = { expected, updated ->
                rewriteCachedOutputMetadata(cached, reconcileLocalPdf) { current ->
                    exactReplacementMetadataUpdate(current, expected, updated)
                }
            },
            queryPdf = outputDeleter::queryPdf,
            deletePdf = outputDeleter::deletePdf,
            deleteImage = { outputDeleter.deleteImage(cached, it) },
            reconcileStagedPdf = ::reconcileStagedPdf,
            reconcileStagedImage = ::reconcileStagedImage,
        )

    private fun reconcileStagedPdf(reference: PdfOutputRef): PdfOutputRef {
        if (reference.treeUri != null) {
            return try {
                verifySafOutput(
                    reference.treeUri.toUri(), reference.uri.toUri(), PDF_MIME_TYPE,
                    reference.outputFingerprint() ?: return reference,
                ).toPdfOutputRef()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                reference
            }
        }
        if (!reference.pending) return reference
        val observed = reconcilePublishedMediaOutput(
            uri = reference.uri,
            displayName = reference.displayName,
            mimeType = reference.mimeType,
            ownerPackageName = reference.ownerPackageName,
            fingerprint = reference.outputFingerprint(),
            collection = MediaOutputCollection.Downloads,
        ) ?: return reference
        return mergePublishedPdfIdentity(reference, observed.toPdfOutputRef())
    }

    private fun reconcileStagedImage(reference: ImageOutputRef): ImageOutputRef {
        if (reference.treeUri != null) {
            return try {
                verifySafImageOutput(reference)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                reference
            }
        }
        if (!reference.pending) return reference
        val observed = reconcilePublishedMediaOutput(
            uri = reference.uri,
            displayName = reference.displayName,
            mimeType = reference.mimeType,
            ownerPackageName = reference.ownerPackageName,
            fingerprint = reference.outputFingerprint(),
            collection = MediaOutputCollection.Images,
        ) ?: return reference
        return mergePublishedImageIdentity(
            reference,
            reference.copy(
                displayName = observed.displayName,
                mimeType = observed.mimeType,
                ownerPackageName = observed.ownerPackageName,
                byteLength = observed.byteLength,
                sha256 = observed.sha256,
                pending = false,
            ),
        )
    }

    private fun reconcilePublishedMediaOutput(
        uri: String,
        displayName: String?,
        mimeType: String?,
        ownerPackageName: String?,
        fingerprint: OutputFingerprint?,
        collection: MediaOutputCollection,
    ): SavedMediaOutput? {
        val expected = fingerprint ?: return null
        if (
            !isProviderDisplayName(displayName) ||
                mimeType == null ||
                ownerPackageName != context.packageName
        ) {
            return null
        }
        return try {
            val observed = readSavedMediaOutput(uri.toUri(), collection, mimeType, expected)
            observed.takeIf {
                !it.pending &&
                    pendingMediaReconciliationIdentityIsAcceptable(
                        observedPending = false,
                        sameUri = it.uri.toString() == uri,
                        sameDisplayName = it.displayName == displayName,
                        safeDisplayName = isProviderDisplayName(it.displayName),
                        sameMimeType = it.mimeType == mimeType,
                        sameOwner = it.ownerPackageName == ownerPackageName,
                        sameByteLength = it.byteLength == expected.byteLength,
                        sameSha256 = it.sha256 == expected.sha256,
                    )
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        }
    }

    private fun savedScan(
        cached: CachedScan,
        metadata: OutputMetadata?,
        warnings: List<UiMessage>,
        mutationBlocked: Boolean = false,
        unknownOutputCreateAcknowledgement: UnknownOutputCreateAcknowledgement? = null,
    ): SavedScan {
        val activePdf = metadata?.pdf?.takeUnless(PdfOutputRef::pending)
        val visiblePdf = visiblePdfOutput(activePdf, outputDeleter::queryPdf)
        val activeImages = metadata?.images?.filterNot(ImageOutputRef::pending).orEmpty()
        val imagePresence =
            imageOutputPresence(activeImages.map { outputDeleter.queryImage(cached, it) })
        val visibleImages =
            if (imagePresence == ImageOutputPresence.Deleted) emptyList() else activeImages
        val exact = metadata?.takeIf { it.hasCompleteExactDeleteInventory(context.packageName) }
        return SavedScan(
            cached = cached,
            savedImages =
                visibleImages.map { image ->
                    SavedImageOutput(
                        page = image.page,
                        uri = image.uri.toUri(),
                        treeUri = image.treeUri?.toUri(),
                        displayName = image.displayName,
                        mimeType = image.mimeType,
                        ownerPackageName = image.ownerPackageName,
                        byteLength = image.byteLength,
                        sha256 = image.sha256,
                        width = image.width,
                        height = image.height,
                        format = image.format,
                        sizePreset = image.sizePreset,
                        customMaxDimension = image.customMaxDimension,
                        location =
                            savedOutputLocation(
                                treeUri = image.treeUri,
                                uri = image.uri,
                                displayName = image.displayName,
                                collection = MediaOutputCollection.Images,
                            ),
                    )
                },
            savedPdf = visiblePdf.reference?.uri?.toUri(),
            savedPdfTree = visiblePdf.reference?.treeUri?.toUri(),
            savedPdfDisplayName = activePdf?.displayName ?: metadata?.retryPdfDisplayName,
            savedPdfLocation =
                visiblePdf.reference?.let {
                    savedOutputLocation(
                        treeUri = it.treeUri,
                        uri = it.uri,
                        displayName = it.displayName,
                        collection = MediaOutputCollection.Downloads,
                    )
                },
            savedPdfDeleted = visiblePdf.deleted || metadata?.retryPdfDisplayName != null,
            savedImagesDeleted = imagePresence == ImageOutputPresence.Deleted,
            warnings =
                (warnings + listOfNotNull(pdfSizeTargetWarning(cached.pdfSizeTarget, cached.pdf.length())))
                    .distinct(),
            outputMetadataValid = metadata != null && !mutationBlocked,
            savedPdfDeleteVerified =
                !mutationBlocked && exact?.pdf == visiblePdf.reference && visiblePdf.reference != null,
            savedImagesDeleteVerified =
                !mutationBlocked && visibleImages.isNotEmpty() &&
                    exact?.images == visibleImages,
            unknownOutputCreateAcknowledgement = unknownOutputCreateAcknowledgement,
        )
    }

    private fun savedOutputLocation(
        treeUri: String?,
        uri: String,
        displayName: String?,
        collection: MediaOutputCollection,
    ): String? {
        if (treeUri != null) {
            val tree = treeUri.toUri()
            if (tree.authority == "com.android.externalstorage.documents") {
                val directory =
                    try {
                        externalStorageDirectoryPath(DocumentsContract.getTreeDocumentId(tree))
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (_: Exception) {
                        null
                    }
                directory?.let { outputLocationPath(it, displayName) }?.let { return it }
            }
            return null
        }
        val address = parseMediaItemAddress(uri)
        if (address?.collection != collection) return null
        val relativePath = readMediaRelativePath(uri.toUri()) ?: return null
        val directory = mediaStoreDirectoryPath(address.volume, relativePath) ?: return null
        return outputLocationPath(directory, displayName)
    }

    private fun readMediaRelativePath(uri: Uri): String? =
        try {
            resolver.query(uri, MEDIA_LOCATION_PROJECTION, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val index = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                if (index < 0 || cursor.isNull(index)) return@use null
                cursor.getString(index).takeUnless { cursor.moveToNext() }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        }

    private fun requireResolvedProvisionalOutputCreate(cached: CachedScan) {
        val metadata = requireCurrentOutputMetadata(cached)
        if (reconcileProvisionalOutputCreate(cached, metadata).blocking) {
            throw IOException("Provisional output cleanup is required")
        }
    }

    private fun reconcileProvisionalOutputCreate(
        cached: CachedScan,
        metadata: OutputMetadata,
    ): ProvisionalOutputCreateReconciliation {
        val directory = File(shareCacheRoot(), cached.baseName)
        return when (
            val read = readProvisionalOutputCreate(
                directory,
                cached.baseName,
                metadata.entryId,
                cached.pages.size,
            )
        ) {
            ProvisionalOutputCreateReadResult.Absent -> ProvisionalOutputCreateReconciliation(false)
            ProvisionalOutputCreateReadResult.Invalid,
            ProvisionalOutputCreateReadResult.Failed,
            -> ProvisionalOutputCreateReconciliation(
                true,
                listOf(UiMessage(R.string.output_create_cleanup_required)),
                acknowledgement =
                    readUnknownOutputCreateAcknowledgement(
                        directory,
                        cached.baseName,
                        metadata.entryId,
                    ),
            )
            is ProvisionalOutputCreateReadResult.Valid ->
                reconcileProvisionalOutputCreate(
                    marker = read.marker,
                    metadata = metadata,
                    delete = outputDeleter::deleteProvisional,
                    queryPendingMediaRow = outputDeleter::queryPendingMediaRow,
                    clear = {
                        clearProvisionalOutputCreate(
                            directory,
                            read.marker,
                            cached.pages.size,
                        )
                    },
                )
        }
    }

    private fun newProvisionalOutputCreate(
        cached: CachedScan,
        kind: ProvisionalOutputKind,
        page: Int?,
        provider: ProvisionalOutputProvider,
        displayName: String,
        mimeType: String,
        treeUri: String?,
        fingerprint: OutputFingerprint? = null,
    ): ProvisionalOutputCreate =
        ProvisionalOutputCreate(
            operationId = UUID.randomUUID().toString(),
            cacheId = cached.baseName,
            entryId = cached.entryId
                ?: throw IOException("Cached scan output metadata is unavailable"),
            kind = kind,
            page = page,
            provider = provider,
            displayName = displayName,
            mimeType = mimeType,
            treeUri = treeUri,
            returnedUri = null,
            fingerprint = fingerprint,
        )

    private fun writeProvisionalOutputCreate(
        cached: CachedScan,
        marker: ProvisionalOutputCreate,
    ) {
        writeProvisionalOutputCreate(
            File(shareCacheRoot(), cached.baseName),
            marker,
            cached.pages.size,
        )
    }

    private fun updateProvisionalOutputCreate(
        cached: CachedScan,
        marker: ProvisionalOutputCreate,
        uri: Uri,
        missingPdf: PdfOutputRef? = null,
        missingImages: List<ImageOutputRef> = emptyList(),
    ): ProvisionalOutputCreate =
        updateProvisionalOutputCreateUri(
            File(shareCacheRoot(), cached.baseName),
            marker,
            uri.toString(),
            cached.pages.size,
            missingPdf,
            missingImages,
        )

    private fun updateProvisionalOutputCreateIdentity(
        cached: CachedScan,
        marker: ProvisionalOutputCreate,
        uri: Uri,
        displayName: String,
    ): ProvisionalOutputCreate =
        updateProvisionalOutputCreateIdentity(
            File(shareCacheRoot(), cached.baseName),
            marker,
            uri.toString(),
            displayName,
            cached.pages.size,
        )

    private fun clearProvisionalOutputCreate(
        cached: CachedScan,
        marker: ProvisionalOutputCreate,
    ) {
        clearProvisionalOutputCreate(
            File(shareCacheRoot(), cached.baseName),
            marker,
            cached.pages.size,
        )
    }

    private fun clearResolvedProvisionalOutputCreateAfterFailure(
        cached: CachedScan,
        marker: ProvisionalOutputCreate,
        failure: Exception,
        outputMayRemain: Boolean,
    ) {
        if (outputMayRemain) return
        try {
            clearProvisionalOutputCreate(cached, marker)
        } catch (cleanupFailure: Exception) {
            failure.addSuppressed(cleanupFailure)
        }
    }

    private fun upgradeImagesForV3(
        cached: CachedScan,
        reconciled: OutputReplacementJournalResult,
    ): OutputReplacementJournalResult {
        val metadata = reconciled.metadata
        if (metadata.version == OUTPUT_METADATA_VERSION || metadata.images.isEmpty()) {
            return reconciled
        }
        val upgraded =
            metadata.images.map { image ->
                if (image.treeUri != null) {
                    throw IOException("Legacy SAF image identity is unsupported")
                }
                val fingerprint = fingerprintFile(cached.pages[image.page - 1])
                val observed =
                    readSavedMediaOutput(
                        image.uri.toUri(),
                        MediaOutputCollection.Images,
                        JPEG_MIME_TYPE,
                        fingerprint,
                    )
                if (observed.pending) throw IOException("Saved image is still pending")
                val dimensions = readImageDimensions(observed.uri)
                upgradeLegacyImageReference(
                    reference = image,
                    observedUri = observed.uri.toString(),
                    observedDisplayName = observed.displayName,
                    observedMimeType = observed.mimeType,
                    observedOwnerPackageName = observed.ownerPackageName,
                    expectedOwnerPackageName = context.packageName,
                    fingerprint = fingerprint,
                    width = dimensions.first,
                    height = dimensions.second,
                ) ?: throw IOException("Saved image provider identity changed")
            }
        val stored =
            rewriteCachedOutputMetadata(cached) { current ->
                if (current != metadata) {
                    throw IOException("Output metadata changed during image upgrade")
                }
                current.copy(images = upgraded, version = OUTPUT_METADATA_VERSION)
            }
        return reconciled.copy(metadata = stored)
    }

    private fun verifyExistingPdf(
        reference: PdfOutputRef,
        fingerprint: OutputFingerprint,
    ): Boolean =
        try {
            if (reference.treeUri == null) {
                val observed =
                    readSavedMediaOutput(
                        reference.uri.toUri(),
                        MediaOutputCollection.Downloads,
                        PDF_MIME_TYPE,
                        fingerprint,
                    )
                !observed.pending &&
                    observed.displayName == reference.displayName &&
                    observed.ownerPackageName == reference.ownerPackageName
            } else {
                val tree = reference.treeUri.toUri()
                val document = reference.uri.toUri()
                val row = readSafOutputIdentity(tree, document, PDF_MIME_TYPE)
                row.displayName == reference.displayName &&
                    fingerprintUri(document, fingerprint.byteLength) == fingerprint
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            false
        }

    private fun verifyExistingImage(reference: ImageOutputRef): Boolean =
        try {
            val fingerprint = reference.outputFingerprint() ?: return false
            val mimeType = reference.mimeType ?: return false
            val uri = reference.uri.toUri()
            if (reference.treeUri == null) {
                val observed =
                    readSavedMediaOutput(
                        uri,
                        MediaOutputCollection.Images,
                        mimeType,
                        fingerprint,
                    )
                if (
                    observed.pending ||
                        observed.displayName != reference.displayName ||
                        observed.ownerPackageName != reference.ownerPackageName
                ) {
                    return false
                }
            } else {
                val row = readSafOutputIdentity(reference.treeUri.toUri(), uri, mimeType)
                if (
                    row.displayName != reference.displayName ||
                        fingerprintUri(uri, fingerprint.byteLength) != fingerprint
                ) {
                    return false
                }
            }
            readImageDimensions(uri) ==
                (requireNotNull(reference.width) to requireNotNull(reference.height))
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            false
        }

    private fun createOutputStagingDirectory(): File {
        val cacheRoot = context.cacheDir.canonicalFile
        val root = File(cacheRoot, "output-staging").absoluteFile
        if (root.canonicalFile != root || root.parentFile != cacheRoot) {
            throw IOException("Image output staging path is unsafe")
        }
        if (!root.isDirectory && !root.mkdir()) {
            throw IOException("Image output staging directory could not be created")
        }
        return Files.createTempDirectory(root.toPath(), "replace-").toFile()
    }

    private fun reconcilePendingMediaOutputs(cached: CachedScan) {
        val current = requireCurrentOutputMetadata(cached)
        var pdf = current.pdf
        var images = current.images
        var changed = false
        val pendingPdf = pdf?.takeIf(PdfOutputRef::pending)
        if (pendingPdf != null) {
            val completed =
                try {
                    reconcilePendingMediaOutput(
                        uri = pendingPdf.uri,
                        displayName = pendingPdf.displayName,
                        mimeType = pendingPdf.mimeType,
                        ownerPackageName = pendingPdf.ownerPackageName,
                        fingerprint = pendingPdf.outputFingerprint(),
                        source = cached.pdf,
                        collection = MediaOutputCollection.Downloads,
                    )
                } catch (_: NoSuchFileException) {
                    pdf = null
                    changed = true
                    null
                }
            if (completed != null) {
                pdf =
                    pendingPdf.copy(
                        displayName = completed.displayName,
                        mimeType = completed.mimeType,
                        ownerPackageName = completed.ownerPackageName,
                        byteLength = completed.byteLength,
                        sha256 = completed.sha256,
                        pending = false,
                    )
                changed = true
            }
        }
        images =
            images.mapNotNull { image ->
                if (!image.pending) return@mapNotNull image
                val page = cached.pages.getOrNull(image.page - 1) ?: return@mapNotNull image
                try {
                    val completed =
                        reconcilePendingMediaOutput(
                            uri = image.uri,
                            displayName = image.displayName,
                            mimeType = image.mimeType,
                            ownerPackageName = image.ownerPackageName,
                            fingerprint = image.outputFingerprint(),
                            source = page,
                            collection = MediaOutputCollection.Images,
                        ) ?: return@mapNotNull image
                    changed = true
                    image.copy(
                        displayName = completed.displayName,
                        mimeType = completed.mimeType,
                        ownerPackageName = completed.ownerPackageName,
                        byteLength = completed.byteLength,
                        sha256 = completed.sha256,
                        pending = false,
                    )
                } catch (_: NoSuchFileException) {
                    changed = true
                    null
                }
            }
        if (changed) {
            rewriteCachedOutputMetadata(cached) { metadata ->
                metadata.copy(pdf = pdf, images = images)
            }
        }
    }

    private fun reconcilePendingMediaOutput(
        uri: String,
        displayName: String?,
        mimeType: String?,
        ownerPackageName: String?,
        fingerprint: OutputFingerprint?,
        source: File,
        collection: MediaOutputCollection,
    ): SavedMediaOutput? {
        val expected = fingerprint ?: return null
        if (
            !isProviderDisplayName(displayName) ||
                mimeType == null ||
                ownerPackageName != context.packageName ||
                fingerprintFile(source) != expected
        ) {
            return null
        }
        val observed =
            readSavedMediaOutput(
                uri.toUri(),
                collection,
                mimeType,
                expected,
            )
        if (
            !pendingMediaReconciliationIdentityIsAcceptable(
                observedPending = observed.pending,
                sameUri = observed.uri.toString() == uri,
                sameDisplayName = observed.displayName == displayName,
                safeDisplayName = isProviderDisplayName(observed.displayName),
                sameMimeType = observed.mimeType == mimeType,
                sameOwner = observed.ownerPackageName == ownerPackageName,
                sameByteLength = observed.byteLength == expected.byteLength,
                sameSha256 = observed.sha256 == expected.sha256,
            )
        ) {
            return null
        }
        return publishPendingFile(observed, collection).takeUnless(SavedMediaOutput::pending)
    }

    private fun requireCurrentOutputMetadata(
        cached: CachedScan,
        reconcileLocalPdf: Boolean = true,
    ): OutputMetadata {
        val entryId = cached.entryId ?: throw IOException("Cached scan output metadata is unavailable")
        val root = shareCacheRoot()
        val current =
            if (reconcileLocalPdf) {
                openCachedScanInRoot(root, cached.baseName)
            } else {
                val directory = File(root, cached.baseName).absoluteFile
                readCacheEntry(
                    root,
                    directory,
                    cached.baseName,
                    reconcileLocalPdf = false,
                )?.cached
            }
            ?: throw IOException("Cached scan is unavailable")
        if (
            current.entryId != entryId ||
                current.pdf != cached.pdf ||
                current.pages != cached.pages ||
                current.sourcePages != cached.sourcePages ||
                current.appearance != cached.appearance ||
                current.appearanceSettings != cached.appearanceSettings ||
                current.lineageCacheId != cached.lineageCacheId ||
                current.parentCacheId != cached.parentCacheId ||
                current.parentEntryId != cached.parentEntryId ||
                current.restoreAppearanceSettings != cached.restoreAppearanceSettings
        ) {
            throw IOException("Cached scan belongs to another generation")
        }
        val metadata =
            readOutputMetadata(File(root, cached.baseName), cached.baseName, cached.pages.size)
        return matchingOutputMetadata(metadata, cached.baseName, entryId)
            ?: throw IOException("Cached scan output metadata is incomplete")
    }

    private fun deleteRecursivelyOrSuppress(target: File, failure: Throwable) {
        try {
            if (target.exists() && !deleteTreeWithoutFollowingLinks(target)) {
                failure.addSuppressed(IOException("Incomplete scan cache could not be deleted"))
            }
        } catch (cleanupFailure: Exception) {
            failure.addSuppressed(cleanupFailure)
        }
    }

    private fun savePdfToDownloads(
        source: File,
        displayName: String,
        album: String,
        beforeCreate: () -> Unit,
        onCreated: (Uri) -> Unit,
        onIdentified: (Uri, String) -> Unit,
    ): SavedMediaOutput {
        val values =
            pendingValues(
                displayName,
                PDF_MIME_TYPE,
                "${Environment.DIRECTORY_DOWNLOADS}/${normalizeAlbumName(album)}",
            )
        return insertPendingFile(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            values,
            source,
            MediaOutputCollection.Downloads,
            PDF_MIME_TYPE,
            beforeCreate,
            onCreated,
            onIdentified,
        )
    }

    private fun createSafOutput(
        provisional: ProvisionalOutputCreate,
        source: File,
        displayName: String,
        mimeType: String,
        treeUriValue: String,
        expectedWidth: Int? = null,
        expectedHeight: Int? = null,
        beforeCreate: () -> Unit,
        onCreated: (Uri) -> Unit,
        onIdentified: (Uri, String) -> Unit,
    ): VerifiedSafOutput {
        requireReadableFile(source)
        if (!isProviderDisplayName(displayName)) {
            throw IOException("SAF output name is unsafe")
        }
        val tree = requireCanonicalOutputTreeUri(treeUriValue.toUri())
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        if (
            resolver.persistedUriPermissions.none {
                    it.uri == tree && it.isReadPermission && it.isWritePermission
                }
        ) {
            throw SafOutputCreationFailure(
                outputCreated = false,
                cause = IOException("SAF output tree permission is unavailable"),
            )
        }
        val sourceFingerprint = fingerprintFile(source)
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, rootId)
        if (provisional.fingerprint != sourceFingerprint) {
            throw IOException("SAF source fingerprint changed before creation")
        }
        var document: Uri? = null
        var createAttempted = false
        var observedIdentity = provisional
        try {
            // Only a URI accepted by the marker can be written or rolled back.
            document =
                createProviderOutputWithMarker(
                    beforeCreate = beforeCreate,
                    create = {
                        createAttempted = true
                        DocumentsContract.createDocument(resolver, parent, mimeType, displayName)
                    },
                    onCreated = onCreated,
                )
            val createdDocument = checkNotNull(document)
            if (!isCreatedSafChild(tree, createdDocument)) {
                throw IOException("Created SAF output is outside its selected tree")
            }
            val row = readSafOutputIdentity(tree, createdDocument, mimeType)
            if (!isProviderDisplayName(row.displayName)) {
                throw IOException("SAF provider returned an unsafe output name")
            }
            observedIdentity = provisional.copy(returnedUri = createdDocument.toString(), displayName = row.displayName)
            onIdentified(createdDocument, row.displayName)
            copyFileToUri(source, createdDocument)
            if (fingerprintFile(source) != sourceFingerprint) {
                throw IOException("Source file changed while it was copied")
            }
            val verified = verifySafOutput(
                tree, createdDocument, mimeType, sourceFingerprint, expectedWidth, expectedHeight,
            )
            observedIdentity = observedIdentity.copy(displayName = verified.displayName)
            if (verified.displayName != row.displayName) onIdentified(createdDocument, verified.displayName)
            return verified
        } catch (cancellation: CancellationException) {
            if (!deleteCreatedSafOutput(observedIdentity, document, createAttempted)) {
                cancellation.addSuppressed(
                    IOException("An unverified SAF output may require manual cleanup"),
                )
            }
            throw cancellation
        } catch (failure: Exception) {
            val outputCreated = !deleteCreatedSafOutput(observedIdentity, document, createAttempted)
            if (outputCreated) {
                failure.addSuppressed(
                    IOException("An unverified SAF output may require manual cleanup"),
                )
            }
            throw SafOutputCreationFailure(outputCreated, failure)
        }
    }

    private fun deleteCreatedSafOutput(
        provisional: ProvisionalOutputCreate,
        document: Uri?,
        createAttempted: Boolean,
    ): Boolean {
        if (document == null) return !createAttempted
        val exact =
            provisional.copy(
                returnedUri = document.toString(),
            )
        return outputDeleter.deleteProvisional(exact) in
            setOf(OutputDeleteStatus.Deleted, OutputDeleteStatus.Absent)
    }

    private fun readSafOutputIdentity(
        tree: Uri,
        document: Uri,
        expectedMimeType: String,
    ): SafDocumentRow {
        requireCanonicalOutputTreeUri(tree)
        if (resolver.persistedUriPermissions.none { it.uri == tree && it.isReadPermission && it.isWritePermission }) {
            throw IOException("SAF output tree permission is unavailable")
        }
        if (!isCreatedSafChild(tree, document)) {
            throw IOException("Created SAF output identity is unsafe")
        }
        val documentId = DocumentsContract.getDocumentId(document)
        val cursor =
            resolver.query(
                document,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_FLAGS,
                ),
                null,
                null,
                null,
            ) ?: throw IOException("Created SAF output identity is unavailable")
        return cursor.use {
            if (!it.moveToFirst()) throw IOException("Created SAF output is unavailable")
            val idIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val flagsIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)
            if (
                idIndex < 0 || nameIndex < 0 || mimeIndex < 0 || flagsIndex < 0 ||
                    it.isNull(idIndex) || it.isNull(nameIndex) || it.isNull(mimeIndex) ||
                    it.isNull(flagsIndex)
            ) {
                throw IOException("Created SAF output identity is incomplete")
            }
            val row =
                SafDocumentRow(
                    documentId = it.getString(idIndex),
                    displayName = it.getString(nameIndex),
                    mimeType = it.getString(mimeIndex),
                    flags = it.getInt(flagsIndex),
                )
            if (
                !isExactSafDocument(
                    row,
                    expectedDocumentId = documentId,
                    expectedDisplayName = row.displayName,
                    expectedMimeType = expectedMimeType,
                ) || !isProviderDisplayName(row.displayName) ||
                    it.moveToNext() || !isCreatedSafChild(tree, document) ||
                    resolver.persistedUriPermissions.none { grant ->
                        grant.uri == tree && grant.isReadPermission && grant.isWritePermission
                    }
            ) {
                throw IOException("Created SAF output identity changed")
            }
            row
        }
    }

    private fun verifySafOutput(
        tree: Uri,
        document: Uri,
        mimeType: String,
        expectedFingerprint: OutputFingerprint,
        expectedWidth: Int? = null,
        expectedHeight: Int? = null,
    ): VerifiedSafOutput {
        readSafOutputIdentity(tree, document, mimeType)
        val fingerprint = fingerprintUri(document, expectedFingerprint.byteLength)
        if (!savedOutputMatchesSource(expectedFingerprint, fingerprint)) {
            throw IOException("Saved SAF output differs from its source")
        }
        if (expectedWidth != null || expectedHeight != null) {
            if (expectedWidth == null || expectedHeight == null) {
                throw IOException("Expected SAF image dimensions are incomplete")
            }
            if (readImageDimensions(document) != (expectedWidth to expectedHeight)) {
                throw IOException("Saved SAF image dimensions changed")
            }
        }
        val row = readSafOutputIdentity(tree, document, mimeType)
        return VerifiedSafOutput(document, tree, row.displayName, row.mimeType, fingerprint)
    }

    private fun verifySafImageOutput(output: ImageOutputRef): ImageOutputRef {
        val verified = verifySafOutput(
            output.treeUri?.toUri() ?: throw IOException("SAF image tree is unavailable"),
            output.uri.toUri(),
            output.mimeType ?: throw IOException("SAF image MIME type is unavailable"),
            output.outputFingerprint() ?: throw IOException("SAF image fingerprint is unavailable"),
            output.width ?: throw IOException("SAF image width is unavailable"),
            output.height ?: throw IOException("SAF image height is unavailable"),
        )
        return output.copy(
            displayName = verified.displayName, mimeType = verified.mimeType,
            byteLength = verified.fingerprint.byteLength, sha256 = verified.fingerprint.sha256,
        )
    }

    private fun readImageDimensions(uri: Uri): Pair<Int, Int> {
        val input = resolver.openInputStream(uri)
            ?: throw IOException("Saved image could not be reopened")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        input.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (
            !validOriginalImageDimensions(bounds.outWidth, bounds.outHeight)
        ) {
            throw IOException("Saved image dimensions are invalid")
        }
        val orientationInput = resolver.openInputStream(uri)
            ?: throw IOException("Saved image orientation could not be reopened")
        val orientation =
            orientationInput.use {
                imageExifOrientation(
                    ExifInterface(it).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL,
                    ),
                )
            }
        val dimensions = orientedImageExportDimensions(bounds.outWidth, bounds.outHeight, orientation)
        return dimensions.width to dimensions.height
    }

    private fun isCreatedSafChild(tree: Uri, document: Uri): Boolean =
        guardedSafChildCheck {
            val rootId = DocumentsContract.getTreeDocumentId(tree)
            val documentId = DocumentsContract.getDocumentId(document)
            val rootDocument = DocumentsContract.buildDocumentUriUsingTree(tree, rootId)
            safChildStructureIsValid(
                sameAuthority =
                    document.scheme == ContentResolver.SCHEME_CONTENT &&
                        tree.authority != null &&
                        tree.authority == document.authority,
                rootDocumentId = rootId,
                returnedTreeDocumentId = DocumentsContract.getTreeDocumentId(document),
                returnedDocumentId = documentId,
                returnedUriIsCanonical =
                    document.query == null &&
                        document.fragment == null &&
                        DocumentsContract.buildDocumentUriUsingTree(tree, documentId) == document,
            ) && DocumentsContract.isChildDocument(resolver, rootDocument, document)
        }

    private fun pendingValues(displayName: String, mimeType: String, relativePath: String) =
        ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

    private fun insertPendingFile(
        collection: Uri,
        values: ContentValues,
        source: File,
        expectedCollection: MediaOutputCollection,
        expectedMimeType: String,
        beforeCreate: () -> Unit,
        onCreated: (Uri) -> Unit,
        onIdentified: (Uri, String) -> Unit,
    ): SavedMediaOutput {
        requireReadableFile(source)
        values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)
            ?.takeIf(::isProviderDisplayName)
            ?: throw IOException("MediaStore output name is unavailable")
        val sourceFingerprint = fingerprintFile(source)
        val destination =
            createProviderOutputWithMarker(
                beforeCreate = beforeCreate,
                create = { resolver.insert(collection, values) },
                onCreated = onCreated,
            )
        var verifiedOutput: SavedMediaOutput? = null
        return pendingMediaWrite(
            rollback = { failure ->
                val verified =
                    verifiedOutput
                        ?: try {
                            readSavedMediaOutput(
                                destination,
                                expectedCollection,
                                expectedMimeType,
                                sourceFingerprint,
                            )
                        } catch (verificationFailure: Exception) {
                            failure.addSuppressed(verificationFailure)
                            null
                        }
                verified != null && rollbackMediaOutput(verified, expectedCollection, failure)
            },
        ) {
            copyFileToUri(source, destination)
            if (fingerprintFile(source) != sourceFingerprint) {
                throw IOException("Source file changed while it was copied")
            }
            val pendingOutput =
                readSavedMediaOutput(
                    destination,
                    expectedCollection,
                    expectedMimeType,
                    sourceFingerprint,
                )
            if (!pendingOutput.pending) {
                throw IOException("MediaStore row was published before ownership was recorded")
            }
            onIdentified(destination, pendingOutput.displayName)
            verifiedOutput = pendingOutput
            pendingOutput
        }
    }

    private fun publishPendingFile(
        output: SavedMediaOutput,
        expectedCollection: MediaOutputCollection,
    ): SavedMediaOutput {
        val fingerprint = OutputFingerprint(output.byteLength, output.sha256)
        val current =
            readSavedMediaOutput(
                output.uri,
                expectedCollection,
                output.mimeType,
                fingerprint,
            )
        if (!sameMediaOutput(current, output)) {
            throw IOException("MediaStore item identity changed before publication")
        }
        if (!current.pending) return current
        val address = parseMediaItemAddress(output.uri.toString())
            ?: throw IOException("MediaStore item URI is invalid")
        val published =
            resolver.update(
                output.uri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                MEDIA_PUBLISH_SELECTION,
                mediaDeleteSelectionArgs(
                    ExpectedMediaItem(
                        id = address.id,
                        displayName = output.displayName,
                        mimeType = output.mimeType,
                        ownerPackageName = output.ownerPackageName,
                    ),
                ),
            )
        if (published > 1 || published < 0) {
            throw IOException("MediaStore row publication affected multiple rows")
        }
        val observed =
            readSavedMediaOutput(
                output.uri,
                expectedCollection,
                output.mimeType,
                fingerprint,
            )
        if (
            !mediaPublishResultIsAcceptable(
                published,
                observed.pending,
                samePublishedMediaOutput(output, observed),
            )
        ) {
            throw IOException("MediaStore row could not be published")
        }
        return observed
    }

    private fun sameMediaOutput(left: SavedMediaOutput, right: SavedMediaOutput): Boolean =
        left.uri == right.uri &&
            left.displayName == right.displayName &&
            left.mimeType == right.mimeType &&
            left.ownerPackageName == right.ownerPackageName &&
            left.byteLength == right.byteLength &&
            left.sha256 == right.sha256

    private fun samePublishedMediaOutput(
        expected: SavedMediaOutput,
        observed: SavedMediaOutput,
    ): Boolean =
        publishedMediaIdentityIsAcceptable(
            sameUri = expected.uri == observed.uri,
            safeDisplayName = isProviderDisplayName(observed.displayName),
            sameMimeType = expected.mimeType == observed.mimeType,
            sameOwner = expected.ownerPackageName == observed.ownerPackageName,
            sameByteLength = expected.byteLength == observed.byteLength,
            sameSha256 = expected.sha256 == observed.sha256,
        )

    private fun readSavedMediaOutput(
        uri: Uri,
        expectedCollection: MediaOutputCollection,
        expectedMimeType: String,
        sourceFingerprint: OutputFingerprint,
    ): SavedMediaOutput {
        val address = parseMediaItemAddress(uri.toString())
            ?: throw IOException("MediaStore item URI is invalid")
        if (address.collection != expectedCollection) {
            throw IOException("MediaStore item belongs to the wrong collection")
        }
        val canonical = mediaItemContentUri(address)
        if (canonical != uri) throw IOException("MediaStore item URI is not canonical")
        val cursor =
            resolver.query(uri, MEDIA_IDENTITY_PROJECTION, null, null, null)
                ?: throw IOException("MediaStore item identity is unavailable")
        return cursor.use {
            if (!it.moveToFirst()) throw NoSuchFileException("MediaStore item is unavailable")
            val idIndex = it.getColumnIndex(MediaStore.MediaColumns._ID)
            val nameIndex = it.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            val mimeIndex = it.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
            val ownerIndex = it.getColumnIndex(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
            val pendingIndex = it.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
            if (
                idIndex < 0 ||
                    nameIndex < 0 ||
                    mimeIndex < 0 ||
                    ownerIndex < 0 ||
                    pendingIndex < 0 ||
                    it.isNull(idIndex) ||
                    it.isNull(nameIndex) ||
                    it.isNull(mimeIndex)
            ) {
                throw IOException("MediaStore item identity is incomplete")
            }
            val displayName = it.getString(nameIndex)
            val mimeType = it.getString(mimeIndex)
            val ownerPackageName =
                if (it.isNull(ownerIndex)) null else it.getString(ownerIndex)
            val pendingValue =
                if (it.isNull(pendingIndex)) -1 else it.getInt(pendingIndex)
            if (
                it.getLong(idIndex) != address.id ||
                    !isProviderDisplayName(displayName) ||
                    mimeType != expectedMimeType ||
                    ownerPackageName != context.packageName ||
                    pendingValue !in 0..1 ||
                    it.moveToNext()
            ) {
                throw IOException("MediaStore item identity changed")
            }
            val fingerprint = fingerprintUri(uri, sourceFingerprint.byteLength)
            if (!savedOutputMatchesSource(sourceFingerprint, fingerprint)) {
                throw IOException("Saved output differs from its source")
            }
            SavedMediaOutput(
                uri,
                displayName,
                mimeType,
                context.packageName,
                fingerprint.byteLength,
                fingerprint.sha256,
                pending = pendingValue == 1,
            )
        }
    }

    private fun fingerprintUri(uri: Uri, expectedLength: Long): OutputFingerprint {
        val input = resolver.openInputStream(uri)
            ?: throw IOException("Saved output could not be reopened")
        return input.use { readOutputFingerprint(it, expectedLength) }
    }

    private fun fingerprintFile(file: File): OutputFingerprint {
        requireReadableFile(file)
        val expectedLength = file.length()
        return file.inputStream().use { readOutputFingerprint(it, expectedLength) }
    }

    private fun copyUriToFile(
        source: Uri,
        destination: File,
        maxBytes: Long,
        isCancelled: () -> Boolean,
    ): Long {
        require(maxBytes > 0L) { "Source limit must be positive" }
        val reportedSourceLength = querySize(source)?.takeIf { it >= 0L }
        if (reportedSourceLength == 0L) {
            throw IOException("Source URI is empty")
        }
        if (reportedSourceLength != null && reportedSourceLength > maxBytes) {
            throw IOException("Source URI is too large")
        }
        val input =
            resolver.openInputStream(source)
                ?: throw IOException("Source URI could not be opened")
        val copied =
            input.use { stream ->
                scanCacheOutput(destination).use { output ->
                    copyBoundedInput(stream, output, maxBytes, isCancelled)
                        .also { output.fd.sync() }
                }
            }
        requireExactProviderCopy(
            expectedLength = reportedSourceLength ?: copied,
            copiedLength = copied,
            reportedLength = destination.length(),
        ) {
            destination.length()
        }
        return copied
    }

    private fun copyFileToUri(source: File, destination: Uri) {
        requireReadableFile(source)
        val expectedLength = source.length()
        val output =
            resolver.openOutputStream(destination, "w")
                ?: throw IOException("Destination URI could not be opened")
        val copied = output.use { stream -> source.inputStream().use { it.copyTo(stream) } }
        if (source.length() != expectedLength) {
            throw IOException("Source file changed while it was copied")
        }
        requireExactProviderCopy(
            expectedLength = expectedLength,
            copiedLength = copied,
            reportedLength = querySize(destination),
        ) {
            countDestinationBytes(destination, expectedLength)
        }
    }

    private fun querySize(uri: Uri): Long? =
        try {
            resolver
                .query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (!cursor.moveToFirst() || cursor.isNull(0)) null else cursor.getLong(0)
                }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        }

    private fun countDestinationBytes(uri: Uri, expectedLength: Long): Long {
        if (expectedLength >= Long.MAX_VALUE) {
            throw IOException("Destination is too large to verify")
        }
        val input = resolver.openInputStream(uri) ?: throw IOException("Destination URI could not be reopened")
        return input.use { countBytesAtMost(it, expectedLength + 1L) }
    }

    private fun requireReadableFile(file: File) {
        if (!file.isFile || file.length() <= 0L) {
            throw IOException("Source file is missing or empty")
        }
    }

    private fun rollbackMediaOutput(
        output: SavedMediaOutput,
        collection: MediaOutputCollection,
        failure: Exception,
    ): Boolean =
        try {
            val status = outputDeleter.deleteMediaOutput(output, collection)
            if (status == OutputDeleteStatus.Deleted || status == OutputDeleteStatus.Absent) {
                true
            } else {
                failure.addSuppressed(IOException("Verified MediaStore rollback failed"))
                false
            }
        } catch (cleanupFailure: Exception) {
            if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
            false
        }

}
