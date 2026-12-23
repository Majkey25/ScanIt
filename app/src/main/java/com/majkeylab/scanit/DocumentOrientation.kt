package com.majkeylab.scanit

import kotlin.math.abs

private const val MIN_ORIENTATION_CHARACTERS = 6
private const val MIN_ORIENTATION_CHARACTER_ADVANTAGE = 4
private const val MIN_ORIENTATION_CHARACTER_RATIO = 0.65f
private const val MAX_LINE_ANGLE_ERROR = 30f
private val PHYSICAL_DOCUMENT_ORIENTATIONS =
    setOf(
        ImageExifOrientation.Normal,
        ImageExifOrientation.Rotate90,
        ImageExifOrientation.Rotate180,
        ImageExifOrientation.Rotate270,
    )

internal data class DocumentLineOrientationEvidence(
    val angleDegrees: Float,
    val readableCharacters: Int,
) {
    init {
        require(angleDegrees.isFinite() && angleDegrees in -180f..180f) {
            "Document line angle is invalid"
        }
        require(readableCharacters >= 0) { "Document character count must not be negative" }
    }
}

internal fun selectDocumentOrientation(
    evidence: List<DocumentLineOrientationEvidence>,
): ImageExifOrientation {
    val votes =
        evidence.mapNotNull { line ->
            lineCorrection(line.angleDegrees)?.let { it to line.readableCharacters }
        }.filter { (_, characters) -> characters > 0 }
            .groupingBy(Pair<ImageExifOrientation, Int>::first)
            .fold(0) { characters, (_, lineCharacters) -> characters + lineCharacters }
    val totalCharacters = votes.values.sum()
    if (totalCharacters >= MIN_ORIENTATION_CHARACTERS) {
        val ranked = votes.entries.sortedByDescending(Map.Entry<ImageExifOrientation, Int>::value)
        val best = ranked.firstOrNull() ?: return ImageExifOrientation.Normal
        val runnerUpCharacters = ranked.getOrNull(1)?.value ?: 0
        return best.key.takeIf {
            best.value - runnerUpCharacters >= MIN_ORIENTATION_CHARACTER_ADVANTAGE &&
                best.value >= totalCharacters * MIN_ORIENTATION_CHARACTER_RATIO
        } ?: ImageExifOrientation.Normal
    }
    return ImageExifOrientation.Normal
}

private fun lineCorrection(angleDegrees: Float): ImageExifOrientation? =
    when {
        abs(angleDegrees) <= MAX_LINE_ANGLE_ERROR -> ImageExifOrientation.Normal
        abs(abs(angleDegrees) - 180f) <= MAX_LINE_ANGLE_ERROR ->
            ImageExifOrientation.Rotate180
        abs(angleDegrees - 90f) <= MAX_LINE_ANGLE_ERROR -> ImageExifOrientation.Rotate270
        abs(angleDegrees + 90f) <= MAX_LINE_ANGLE_ERROR -> ImageExifOrientation.Rotate90
        else -> null
    }

internal fun validatedScannerPageOrientations(
    pageCount: Int,
    orientations: List<ImageExifOrientation>,
): List<ImageExifOrientation> {
    require(pageCount in 1..MAX_SCAN_PAGES) { "Scanner orientation page count is invalid" }
    require(orientations.size == pageCount) { "Scanner orientation count does not match pages" }
    require(orientations.all(PHYSICAL_DOCUMENT_ORIENTATIONS::contains)) {
        "Scanner orientation must not mirror document pixels"
    }
    return orientations.toList()
}
