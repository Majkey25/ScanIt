package com.majkeylab.scanit

import android.graphics.Bitmap

private const val ROWS_PER_BAND = 64
private const val OPAQUE_ALPHA_MASK = 0xFF000000.toInt()
private const val GRAY_TO_RGB = 0x010101

/** ARGB rows. Workers may read and write concurrently as long as their row ranges do not overlap. */
internal interface PixelRows {
    val width: Int
    val height: Int

    fun read(firstRow: Int, rowCount: Int, pixels: IntArray, offset: Int)

    fun write(firstRow: Int, rowCount: Int, pixels: IntArray, offset: Int)
}

private class BitmapRows(private val bitmap: Bitmap) : PixelRows {
    override val width = bitmap.width
    override val height = bitmap.height

    override fun read(firstRow: Int, rowCount: Int, pixels: IntArray, offset: Int) =
        bitmap.getPixels(pixels, offset, width, 0, firstRow, width, rowCount)

    override fun write(firstRow: Int, rowCount: Int, pixels: IntArray, offset: Int) =
        bitmap.setPixels(pixels, offset, width, 0, firstRow, width, rowCount)
}

internal fun applyScanAppearance(
    bitmap: Bitmap,
    appearance: ScanAppearance,
    isCancelled: () -> Boolean,
) = filterPixelRows(BitmapRows(bitmap), appearance, isCancelled = isCancelled)

/** Only Automatic may retry a rejected native band using Kotlin. */
internal enum class PixelBackend { Automatic, Kotlin, Blood }

/** Same output as [processScanPixels], computed in bands so no second full-page copy is needed. */
internal fun filterPixelRows(
    image: PixelRows,
    appearance: ScanAppearance,
    workers: Int = Runtime.getRuntime().availableProcessors(),
    backend: PixelBackend = PixelBackend.Automatic,
    isCancelled: () -> Boolean,
) {
    val intensity = clampAppearancePercent(appearance.intensity)
    val shadowStrength = clampAppearancePercent(appearance.shadows)
    if (intensity == 0 && shadowStrength == 0) return
    val bands = RowBands(image, workers, backend, isCancelled)
    val shadows = if (shadowStrength > 0) bands.measureShadows(shadowStrength) else null
    val smartCleanup = appearance.colorMode == ScanColorMode.Whiteboard && intensity > 0
    // Neighbouring bands overwrite their rows, so smart cleanup keeps the original edge rows.
    val edges = if (smartCleanup) IntArray(bands.count * 2 * image.width) else null
    val threshold =
        if (smartCleanup || appearance.colorMode == ScanColorMode.BlackWhite && intensity > 0) {
            val measured = otsuThresholdFromHistogram(bands.measureLuma(shadows, edges))
            if (smartCleanup) whiteboardThreshold(measured) else measured
        } else {
            127
        }
    val filter = PixelFilter(appearance.copy(intensity = intensity), threshold)
    if (edges == null) bands.recolor(shadows, filter) else bands.cleanUp(shadows, filter, edges)
}

/** Full-strength grayscale modes depend only on luma, so they skip per-channel colour scaling. */
private class PixelFilter(private val appearance: ScanAppearance, private val threshold: Int) {
    fun processBand(
        pixels: IntArray,
        output: IntArray,
        scratch: IntArray?,
        shadows: ShadowMap?,
        image: PixelRows,
        first: Int,
        rows: Int,
    ) = BloodPixels.band(
        pixels, output, scratch, shadows?.backgroundByColumn, shadows?.correctedLuma,
        image.width, image.height, first, rows,
        BloodPixels.operation(appearance.colorMode), appearance.intensity, threshold,
    )

    private val grayByLuma: IntArray? =
        if (
            appearance.intensity < 100 ||
                appearance.colorMode == ScanColorMode.Natural ||
                appearance.colorMode == ScanColorMode.Color
        ) {
            null
        } else {
            IntArray(256) { luma ->
                processAppearancePixel(luma * GRAY_TO_RGB, luma, appearance, threshold)
            }
        }

    fun apply(pixels: IntArray, luma: IntArray, offset: Int, count: Int) {
        val gray = grayByLuma
        if (gray == null) {
            for (index in offset until offset + count) {
                pixels[index] =
                    processAppearancePixel(pixels[index], luma[index], appearance, threshold)
            }
        } else {
            for (index in offset until offset + count) {
                pixels[index] = (pixels[index] and OPAQUE_ALPHA_MASK) or gray[luma[index]]
            }
        }
    }
}

/** Interpolated paper brightness and the resulting luma correction, both precomputed per page. */
private class ShadowMap(
    private val width: Int,
    private val height: Int,
    private val rows: Int,
    columns: Int,
    backgrounds: IntArray,
    strength: Int,
) {
    val backgroundByColumn =
        IntArray(rows * width) { index ->
            localShadowRowBackground(backgrounds, columns, index / width, index % width, width)
        }
    val correctedLuma =
        ByteArray(256 * 256) { index ->
            correctShadowLuma(index and 0xFF, index ushr 8, strength).toByte()
        }

    fun correct(row: Int, luma: IntArray, offset: Int) {
        val top = tileCoordinate(row, height, rows)
        val start = tileStart(top, height, rows)
        val span = (tileStart(top + 1, height, rows) - start).coerceAtLeast(1)
        val below = row - start
        val above = span - below
        // Values stay below 256 * page height, so Int arithmetic matches the Long reference.
        val topOffset = top * width
        val bottomOffset = minOf(top + 1, rows - 1) * width
        for (x in 0 until width) {
            val background =
                (backgroundByColumn[topOffset + x] * above +
                    backgroundByColumn[bottomOffset + x] * below + span / 2) / span
            luma[offset + x] =
                correctedLuma[(background shl 8) or luma[offset + x]].toInt() and 0xFF
        }
    }
}

private class RowBands(
    private val image: PixelRows,
    private val workers: Int,
    private val backend: PixelBackend,
    private val isCancelled: () -> Boolean,
) {
    private val width = image.width
    private val height = image.height
    private val useBlood = backend != PixelBackend.Kotlin && BloodPixels.available
    val count = (height + ROWS_PER_BAND - 1) / ROWS_PER_BAND

    private fun allowKotlin(operation: String, band: Int) {
        check(backend != PixelBackend.Blood) {
            "Blood did not process $operation for band $band on a $width x $height page"
        }
    }

    private fun firstRow(band: Int) = band * ROWS_PER_BAND

    private fun rowCount(band: Int) = minOf(ROWS_PER_BAND, height - firstRow(band))

    fun measureShadows(strength: Int): ShadowMap {
        val columns = minOf(LOCAL_SHADOW_GRID_SIZE, width)
        val rows = minOf(LOCAL_SHADOW_GRID_SIZE, height)
        val tileColumn = IntArray(width) { tileCoordinate(it, width, columns) }
        val backgrounds = IntArray(columns * rows)
        forEachBand(count, workers, isCancelled) {
            object : BandWorker {
                val pixels = IntArray(ROWS_PER_BAND * width)
                val brightest = IntArray(backgrounds.size)
                val maxima = if (useBlood) IntArray(backgrounds.size) else null

                override fun process(band: Int) {
                    image.read(firstRow(band), rowCount(band), pixels, 0)
                    if (maxima != null && BloodPixels.band(
                            pixels, maxima, null, tileColumn, null, width, height,
                            firstRow(band), rowCount(band), BloodPixels.BRIGHTEST, 0, 0,
                        )
                    ) {
                        for (tile in maxima.indices) brightest[tile] = maxOf(brightest[tile], maxima[tile])
                        return
                    }
                    allowKotlin("shadows", band)
                    for (row in 0 until rowCount(band)) {
                        val tiles = tileCoordinate(firstRow(band) + row, height, rows) * columns
                        for (x in 0 until width) {
                            val tile = tiles + tileColumn[x]
                            val luma = argbLuma(pixels[row * width + x])
                            if (luma > brightest[tile]) brightest[tile] = luma
                        }
                    }
                }

                override fun finish() =
                    synchronized(backgrounds) {
                        for (tile in backgrounds.indices) {
                            backgrounds[tile] = maxOf(backgrounds[tile], brightest[tile])
                        }
                    }
            }
        }
        return ShadowMap(width, height, rows, columns, backgrounds, strength)
    }

    fun measureLuma(shadows: ShadowMap?, edges: IntArray?): IntArray {
        val histogram = IntArray(256)
        forEachBand(count, workers, isCancelled) {
            object : BandWorker {
                val pixels = IntArray(ROWS_PER_BAND * width)
                val luma = IntArray(ROWS_PER_BAND * width)
                val counts = IntArray(256)
                val bins = if (useBlood) IntArray(256) else null

                override fun process(band: Int) {
                    val rows = rowCount(band)
                    image.read(firstRow(band), rows, pixels, 0)
                    if (edges != null) {
                        val offset = band * 2 * width
                        pixels.copyInto(edges, offset, 0, width)
                        pixels.copyInto(edges, offset + width, (rows - 1) * width, rows * width)
                    }
                    if (bins != null && BloodPixels.band(
                            pixels, bins, null, shadows?.backgroundByColumn, shadows?.correctedLuma,
                            width, height, firstRow(band), rows, BloodPixels.HISTOGRAM, 0, 0,
                        )
                    ) {
                        for (value in bins.indices) counts[value] += bins[value]
                        return
                    }
                    allowKotlin("histogram", band)
                    readLuma(firstRow(band), rows, pixels, luma, shadows)
                    for (index in 0 until rows * width) counts[luma[index]]++
                }

                override fun finish() =
                    synchronized(histogram) {
                        for (value in histogram.indices) histogram[value] += counts[value]
                    }
            }
        }
        return histogram
    }

    fun recolor(shadows: ShadowMap?, filter: PixelFilter) =
        forEachBand(count, workers, isCancelled) {
            object : BandWorker {
                val pixels = IntArray(ROWS_PER_BAND * width)
                val luma = IntArray(ROWS_PER_BAND * width)

                override fun process(band: Int) {
                    val rows = rowCount(band)
                    image.read(firstRow(band), rows, pixels, 0)
                    if (useBlood && filter.processBand(pixels, luma, null, shadows, image, firstRow(band), rows)) {
                        image.write(firstRow(band), rows, luma, 0)
                        return
                    }
                    allowKotlin("recolor", band)
                    readLuma(firstRow(band), rows, pixels, luma, shadows)
                    filter.apply(pixels, luma, 0, rows * width)
                    image.write(firstRow(band), rows, pixels, 0)
                }
            }
        }

    /** Sharpens text and whitens fingers at the page edge. Both need the rows around each pixel. */
    fun cleanUp(shadows: ShadowMap?, filter: PixelFilter, edges: IntArray) =
        forEachBand(count, workers, isCancelled) {
            object : BandWorker {
                // Row 0 and the last row hold the neighbouring bands' original pixels.
                val pixels = IntArray((ROWS_PER_BAND + 2) * width)
                val luma = IntArray((ROWS_PER_BAND + 2) * width)
                val prepared = IntArray((ROWS_PER_BAND + 2) * width)

                override fun process(band: Int) {
                    val first = firstRow(band)
                    val rows = rowCount(band)
                    val hasPrevious = band > 0
                    val hasNext = band < count - 1
                    if (hasPrevious) {
                        val previousLastRow = ((band - 1) * 2 + 1) * width
                        edges.copyInto(pixels, 0, previousLastRow, previousLastRow + width)
                    }
                    image.read(first, rows, pixels, width)
                    if (hasNext) {
                        val nextFirstRow = (band + 1) * 2 * width
                        edges.copyInto(pixels, (rows + 1) * width, nextFirstRow, nextFirstRow + width)
                    }
                    if (useBlood && filter.processBand(pixels, prepared, luma, shadows, image, first, rows)) {
                        image.write(first, rows, prepared, width)
                        return
                    }
                    allowKotlin("smart cleanup", band)
                    val skippedRows = if (hasPrevious) 0 else 1
                    readLuma(
                        firstRow = first - 1 + skippedRows,
                        rowCount = rows + 2 - skippedRows - if (hasNext) 0 else 1,
                        pixels = pixels,
                        luma = luma,
                        shadows = shadows,
                        offset = skippedRows * width,
                    )
                    for (row in 1..rows) prepareRow(first + row - 1, row * width)
                    filter.apply(pixels, prepared, width, rows * width)
                    image.write(first, rows, pixels, width)
                }

                private fun prepareRow(y: Int, offset: Int) {
                    val above = if (y > 0) offset - width else offset
                    val below = if (y < height - 1) offset + width else offset
                    for (x in 0 until width) {
                        prepared[offset + x] =
                            if (isEdgeFinger(x, y, above, offset, below)) {
                                255
                            } else {
                                sharpenCrossLuma(
                                    center = luma[offset + x],
                                    left = luma[offset + maxOf(0, x - 1)],
                                    right = luma[offset + minOf(width - 1, x + 1)],
                                    top = luma[above + x],
                                    bottom = luma[below + x],
                                )
                            }
                    }
                }

                private fun isEdgeFinger(x: Int, y: Int, above: Int, offset: Int, below: Int): Boolean {
                    if (!isSmartCleanupMarginPixel(x, y, width, height)) return false
                    if (!isLikelySkinTone(pixels[offset + x])) return false
                    var skinPixels = 0
                    var samples = 0
                    for (row in above..below step width) {
                        for (neighbor in maxOf(0, x - 1)..minOf(width - 1, x + 1)) {
                            samples++
                            if (isLikelySkinTone(pixels[row + neighbor])) skinPixels++
                        }
                    }
                    return hasDenseSmartCleanupSkinNeighborhood(skinPixels, samples)
                }
            }
        }

    private fun readLuma(
        firstRow: Int,
        rowCount: Int,
        pixels: IntArray,
        luma: IntArray,
        shadows: ShadowMap?,
        offset: Int = 0,
    ) {
        for (index in offset until offset + rowCount * width) luma[index] = argbLuma(pixels[index])
        if (shadows == null) return
        for (row in 0 until rowCount) shadows.correct(firstRow + row, luma, offset + row * width)
    }
}
