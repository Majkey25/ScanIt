package com.majkeylab.scanit

import kotlin.math.abs
import kotlin.math.hypot

internal const val MAX_PAGE_ANNOTATIONS = 256
internal const val MAX_ANNOTATION_POINTS = 32_768
internal const val MAX_PAGE_ANNOTATION_POINTS = MAX_ANNOTATION_POINTS
internal const val MAX_ANNOTATION_TEXT_LENGTH = 2_000
internal const val MAX_PAGE_ANNOTATION_TEXT_LENGTH = 16_000

internal enum class AnnotationTool { Navigate, Pen, Highlighter, Text, Eraser }

internal data class AnnotationPoint(val x: Float, val y: Float, val pressure: Float = 1f) {
    init {
        requireUnitFraction(x, "Point x")
        requireUnitFraction(y, "Point y")
        requireUnitFraction(pressure, "Pressure")
    }
}

internal sealed interface PageAnnotation {
    data class Ink(
        val points: List<AnnotationPoint>,
        val color: Int,
        val widthFraction: Float,
        val highlighter: Boolean = false,
    ) : PageAnnotation {
        init {
            validateInk(this)
        }
    }

    // x/y locate the top-left text origin; size is relative to the shorter page side.
    data class Text(
        val value: String,
        val x: Float,
        val y: Float,
        val sizeFraction: Float,
        val color: Int,
    ) : PageAnnotation {
        init {
            require(value.isNotBlank() && value.length <= MAX_ANNOTATION_TEXT_LENGTH) {
                "Annotation text must contain 1 to $MAX_ANNOTATION_TEXT_LENGTH characters"
            }
            requireUnitFraction(x, "Text x")
            requireUnitFraction(y, "Text y")
            requireUnitFraction(sizeFraction, "Text size", positive = true)
        }
    }
}

internal fun validatePageAnnotations(items: List<PageAnnotation>) {
    require(items.size <= MAX_PAGE_ANNOTATIONS) { "Too many page annotations" }
    var points = 0
    var characters = 0
    for (item in items) {
        when (item) {
            is PageAnnotation.Ink -> {
                // Recheck caller-owned lists at every boundary, not just at construction.
                validateInk(item)
                points += item.points.size
                require(points <= MAX_PAGE_ANNOTATION_POINTS) { "Too many annotation points" }
            }
            is PageAnnotation.Text -> {
                characters += item.value.length
                require(characters <= MAX_PAGE_ANNOTATION_TEXT_LENGTH) { "Too much annotation text" }
            }
        }
    }
}

internal fun annotationsAtPoint(
    items: List<PageAnnotation>,
    point: AnnotationPoint,
    pageWidth: Float,
    pageHeight: Float,
    toleranceFraction: Float,
    layoutAspectRatio: Float? = null,
): Set<Int> = annotationsAlongSegment(items, point, point, pageWidth, pageHeight, toleranceFraction, layoutAspectRatio)

internal fun annotationsAlongSegment(
    items: List<PageAnnotation>,
    from: AnnotationPoint,
    to: AnnotationPoint,
    pageWidth: Float,
    pageHeight: Float,
    toleranceFraction: Float,
    layoutAspectRatio: Float? = null,
): Set<Int> {
    validatePageAnnotations(items)
    requireAnnotationPageSize(pageWidth, pageHeight)
    requireAnnotationLayoutAspectRatio(layoutAspectRatio)
    requireUnitFraction(toleranceFraction, "Hit tolerance")
    val tolerance = toleranceFraction.toDouble() * minOf(pageWidth, pageHeight)
    val sweep = AnnotationSegment(
        from.x.toDouble() * pageWidth, from.y.toDouble() * pageHeight,
        to.x.toDouble() * pageWidth, to.y.toDouble() * pageHeight,
    )
    return items.indices.filterTo(linkedSetOf()) { index ->
        when (val item = items[index]) {
            is PageAnnotation.Ink -> inkIntersects(item, sweep, pageWidth, pageHeight, tolerance)
            is PageAnnotation.Text -> {
                val bounds = pageAnnotationTextBounds(item, pageWidth, pageHeight, layoutAspectRatio)
                bounds != null && sweep.clippedFractions(
                    bounds.left - tolerance, bounds.top - tolerance, bounds.right + tolerance, bounds.bottom + tolerance,
                ) != null
            }
        }
    }
}

internal class AnnotationSegment(val x: Double, val y: Double, val endX: Double, val endY: Double) {
    val dx = endX - x
    val dy = endY - y

    fun clippedFractions(left: Double, top: Double, right: Double, bottom: Double): ClosedFloatingPointRange<Double>? {
        var start = 0.0
        var end = 1.0
        fun clip(direction: Double, distance: Double): Boolean {
            if (direction == 0.0) return distance >= 0.0
            val fraction = distance / direction
            if (direction < 0.0) start = maxOf(start, fraction) else end = minOf(end, fraction)
            return start <= end
        }
        if (!clip(-dx, x - left) || !clip(dx, right - x) ||
            !clip(-dy, y - top) || !clip(dy, bottom - y)) return null
        return start..end
    }
}

internal fun requireAnnotationPageSize(width: Float, height: Float) {
    require(width.isFinite() && height.isFinite() && width > 0f && height > 0f) {
        "Annotation page dimensions must be finite and positive"
    }
}

internal fun requireAnnotationLayoutAspectRatio(layoutAspectRatio: Float?) {
    require(layoutAspectRatio == null || layoutAspectRatio.isFinite() && layoutAspectRatio > 0f) {
        "Annotation layout aspect ratio must be finite and positive"
    }
}

private fun requireUnitFraction(value: Float, name: String, positive: Boolean = false) {
    require(value.isFinite() && value in 0f..1f && (!positive || value > 0f)) {
        "$name must be finite and ${if (positive) "greater than 0 and at most 1" else "between 0 and 1"}"
    }
}

private fun validateInk(ink: PageAnnotation.Ink) {
    require(ink.points.size in 1..MAX_PAGE_ANNOTATION_POINTS) { "Invalid annotation stroke point count" }
    requireUnitFraction(ink.widthFraction, "Stroke width", positive = true)
}

private fun inkIntersects(
    ink: PageAnnotation.Ink,
    sweep: AnnotationSegment,
    width: Float,
    height: Float,
    tolerance: Double,
): Boolean {
    if (ink.color ushr 24 == 0) return false
    val radius = minOf(width, height).toDouble() * ink.widthFraction / 2
    // Reject distant samples before projecting both sweep endpoints onto each ribbon.
    val margin = radius + tolerance
    val left = minOf(sweep.x, sweep.endX) - margin
    val right = maxOf(sweep.x, sweep.endX) + margin
    val top = minOf(sweep.y, sweep.endY) - margin
    val bottom = maxOf(sweep.y, sweep.endY) + margin
    for (index in ink.points.indices) {
        val end = ink.points[index]
        val endX = end.x.toDouble() * width
        val endY = end.y.toDouble() * height
        val endRadius = radius * end.pressure
        // A zero-pressure tip still belongs to the edge of an adjacent visible ribbon.
        if (endRadius == 0.0 && (index == 0 || ink.points[index - 1].pressure == 0f) &&
            (index == ink.points.lastIndex || ink.points[index + 1].pressure == 0f)) continue
        if (endX in left..right && endY in top..bottom &&
            distanceToSegment(endX - sweep.x, endY - sweep.y, sweep.dx, sweep.dy) <= endRadius + tolerance) return true
        if (index == 0) continue
        val start = ink.points[index - 1]
        val startRadius = radius * start.pressure
        if (startRadius == 0.0 && endRadius == 0.0) continue
        val startX = start.x.toDouble() * width
        val startY = start.y.toDouble() * height
        if (startX < left && endX < left || startX > right && endX > right ||
            startY < top && endY < top || startY > bottom && endY > bottom) continue
        val dx = endX - startX
        val dy = endY - startY
        val length = hypot(dx, dy)
        if (length == 0.0) continue
        // In the stroke's local axes, a sweep missing both caps either touches the
        // ribbon at a sweep endpoint or passes through it across the centre line.
        fun along(x: Double, y: Double) = ((x - startX) * dx + (y - startY) * dy) / length
        fun across(x: Double, y: Double) = ((y - startY) * dx - (x - startX) * dy) / length
        val x0 = along(sweep.x, sweep.y)
        val y0 = across(sweep.x, sweep.y)
        if (touchesRibbon(x0, y0, length, startRadius, endRadius, tolerance)) return true
        if (sweep.dx == 0.0 && sweep.dy == 0.0) continue
        val x1 = along(sweep.endX, sweep.endY)
        val y1 = across(sweep.endX, sweep.endY)
        if (touchesRibbon(x1, y1, length, startRadius, endRadius, tolerance)) return true
        if ((y0 < 0.0) != (y1 < 0.0)) {
            val crossing = x0 + (x1 - x0) * (y0 / (y0 - y1))
            if (crossing in 0.0..length) return true
        }
    }
    return false
}

private fun touchesRibbon(
    along: Double,
    across: Double,
    length: Double,
    startRadius: Double,
    endRadius: Double,
    tolerance: Double,
): Boolean {
    val offset = abs(across)
    if (along in 0.0..length && offset <= startRadius + (endRadius - startRadius) * along / length) return true
    // Test the nearer sloping edge too; nearest centre-line pressure can miss a wide end.
    return distanceToSegment(along, offset - startRadius, length, endRadius - startRadius) <= tolerance
}

private fun distanceToSegment(x: Double, y: Double, dx: Double, dy: Double): Double {
    if (dx == 0.0 && dy == 0.0) return hypot(x, y)
    val fraction = ((x * dx + y * dy) / (dx * dx + dy * dy)).coerceIn(0.0, 1.0)
    return hypot(x - fraction * dx, y - fraction * dy)
}
