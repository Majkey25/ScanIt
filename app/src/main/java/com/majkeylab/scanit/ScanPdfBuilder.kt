package com.majkeylab.scanit

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CancellationException

internal data class ScanPdfBuildPage(
    val longestEdge: Int,
    val renderJpeg: (workingDirectory: File, profile: PdfProfile) -> JpegPdfPage,
    val createBitonal: (JpegPdfPage) -> BitonalPdfPage,
)

internal data class ScanPdfBuildResult(
    val bytes: Long,
    val target: PdfSizeTarget,
    val targetMet: Boolean,
    val sampleMultiplier: Int,
    val encoding: PdfEncoding,
    val jpegQuality: Int? = null,
)

internal fun buildScanPdf(
    output: File,
    pages: List<ScanPdfBuildPage>,
    target: PdfSizeTarget,
    bitonalEligible: Boolean,
    isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
    pageWords: List<List<OcrElement>> = emptyList(),
): ScanPdfBuildResult {
    require(pages.isNotEmpty() && pages.all { it.longestEdge > 0 }) {
        "PDF build pages must have positive dimensions"
    }
    require(pages.size <= MAX_SCAN_PAGES) {
        "PDF page count exceeds $MAX_SCAN_PAGES"
    }
    val destination = output.absoluteFile
    val parent = requireNotNull(destination.parentFile) { "PDF destination must have a parent" }
    require(parent.isDirectory) { "PDF destination directory does not exist" }
    require(!destination.exists()) { "PDF destination already exists" }
    val workingDirectory =
        Files.createTempDirectory(parent.toPath(), ".scanit-pdf-build-").toFile()
    var publicationStaging: Path? = null
    var failure: Throwable? = null
    try {
        throwIfPdfBuildCancelled(isCancelled)
        val profiles =
            pdfProfiles(target, pages.map(ScanPdfBuildPage::longestEdge), bitonalEligible)
        var originalBytes: Long? = null
        var selected: ScanPdfCandidate? = null
        for ((step, profile) in profiles.withIndex()) {
            if (
                step < profiles.lastIndex &&
                    !pdfProfileIsWorthTrying(profile, originalBytes, target)
            ) {
                continue
            }
            throwIfPdfBuildCancelled(isCancelled)
            val profileDirectory = File(workingDirectory, "profile-$step")
            check(profileDirectory.mkdir()) { "PDF profile directory could not be created" }
            var profileFailure: Throwable? = null
            try {
                val renderedPages =
                    mapPages(pages.size) { index ->
                        val page = pages[index]
                        throwIfPdfBuildCancelled(isCancelled)
                        page.renderJpeg(
                            profileDirectory,
                            profile.copy(
                                sampleMultiplier =
                                    legiblePdfSampleMultiplier(
                                        page.longestEdge,
                                        profile.sampleMultiplier,
                                    ),
                            ),
                        )
                    }
                val jpeg = File(profileDirectory, "jpeg.pdf")
                JpegPdfWriter.write(jpeg, renderedPages, isCancelled, pageWords)
                throwIfPdfBuildCancelled(isCancelled)
                val bitonal =
                    if (bitonalEligible) {
                        writeBitonalCandidate(
                            profileDirectory, renderedPages, pages, isCancelled, pageWords,
                        )
                    } else {
                        null
                    }
                val encoding = selectPdfEncoding(jpeg.length(), bitonal?.length(), bitonalEligible)
                val chosen = if (encoding == PdfEncoding.Bitonal) requireNotNull(bitonal) else jpeg
                val candidateBytes = chosen.length()
                if (originalBytes == null) originalBytes = candidateBytes
                val targetMet = target.maxBytes?.let { candidateBytes <= it } ?: true
                if (selected == null || candidateBytes < selected.bytes) {
                    val retained = File(workingDirectory, "candidate-$step.pdf")
                    publishStagedFileNoReplace(chosen.toPath(), retained.toPath())
                    val previous = selected
                    selected =
                        ScanPdfCandidate(profile, candidateBytes, encoding, retained)
                    if (previous != null && previous.file.exists() && !previous.file.delete()) {
                        throw IOException("Previous PDF candidate could not be deleted")
                    }
                }
                if (targetMet) break
            } catch (throwable: Throwable) {
                profileFailure = throwable
                throw throwable
            } finally {
                try {
                    deletePdfBuildDirectory(profileDirectory)
                } catch (cleanupFailure: Throwable) {
                    profileFailure?.addSuppressed(cleanupFailure) ?: throw cleanupFailure
                }
            }
        }

        val completed = checkNotNull(selected) { "PDF build did not produce a candidate" }
        throwIfPdfBuildCancelled(isCancelled)
        publicationStaging = createPdfPublicationStaging(parent, completed.file)
        deletePdfBuildDirectory(workingDirectory)
        throwIfPdfBuildCancelled(isCancelled)
        publishStagedFileNoReplace(checkNotNull(publicationStaging), destination.toPath())
        publicationStaging = null
        return ScanPdfBuildResult(
            bytes = destination.length(),
            target = target,
            targetMet = target.maxBytes?.let { completed.bytes <= it } ?: true,
            sampleMultiplier = completed.profile.sampleMultiplier,
            encoding = completed.encoding,
            jpegQuality = completed.profile.jpegQuality,
        )
    } catch (throwable: Throwable) {
        failure = throwable
        throw throwable
    } finally {
        var cleanupFailure: Throwable? = null
        try {
            deletePdfBuildDirectory(workingDirectory)
        } catch (throwable: Throwable) {
            cleanupFailure = throwable
        }
        try {
            publicationStaging?.let(Files::deleteIfExists)
        } catch (throwable: Throwable) {
            cleanupFailure?.addSuppressed(throwable) ?: run { cleanupFailure = throwable }
        }
        cleanupFailure?.let { throwable ->
            failure?.addSuppressed(throwable) ?: throw throwable
        }
    }
}

private fun writeBitonalCandidate(
    profileDirectory: File,
    renderedPages: List<JpegPdfPage>,
    pages: List<ScanPdfBuildPage>,
    isCancelled: () -> Boolean,
    pageWords: List<List<OcrElement>>,
): File? {
    if (renderedPages.any { it.width.toLong() * it.height > MAX_BITONAL_PAGE_PIXELS }) {
        return null
    }
    val bitonal = File(profileDirectory, "bitonal.pdf")
    return try {
        val bitonalPages =
            renderedPages.mapIndexed { index, page ->
                throwIfPdfBuildCancelled(isCancelled)
                pages[index].createBitonal(page)
            }
        throwIfPdfBuildCancelled(isCancelled)
        BitonalPdfWriter.write(bitonal, bitonalPages, isCancelled, pageWords)
        bitonal
    } catch (failure: CancellationException) {
        throw failure
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}

private fun createPdfPublicationStaging(parent: File, candidate: File): Path {
    val staging = Files.createTempFile(parent.toPath(), ".scanit-pdf-ready-", ".part")
    try {
        Files.delete(staging)
        publishStagedFileNoReplace(candidate.toPath(), staging)
        return staging
    } catch (failure: Throwable) {
        try {
            Files.deleteIfExists(staging)
        } catch (cleanupFailure: Throwable) {
            failure.addSuppressed(cleanupFailure)
        }
        throw failure
    }
}

private fun deletePdfBuildDirectory(directory: File) {
    directory.walkBottomUp().forEach { file ->
        if (file.exists() && !file.delete()) {
            throw IOException("PDF build working file could not be deleted")
        }
    }
}

private fun throwIfPdfBuildCancelled(isCancelled: () -> Boolean) {
    if (isCancelled()) throw CancellationException("PDF build cancelled")
}

private data class ScanPdfCandidate(
    val profile: PdfProfile,
    val bytes: Long,
    val encoding: PdfEncoding,
    val file: File,
)

private const val MAX_BITONAL_PAGE_PIXELS = 13_000_000L
