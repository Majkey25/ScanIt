package com.majkeylab.scanit

/** Reads a small strip from the bitmap at a time. The PDF writer still cancels between rows. */
internal class BitonalBand(
    private val width: Int,
    private val height: Int,
    private val load: (first: Int, rows: Int, pixels: IntArray) -> Unit,
) {
    // At most 128 KiB per page for validated PDF dimensions.
    private val rows = minOf(height, 32, (32_768 / width).coerceAtLeast(1))
    private val pixels = IntArray(width * rows)
    private var start = -1

    fun read(row: Int, grayscale: ByteArray) {
        if (row < start || start < 0 || row - start >= rows) {
            load(row, minOf(rows, height - row), pixels)
            start = row
        }
        val offset = (row - start) * width
        for (x in 0 until width) {
            grayscale[x] = if (argbLuma(pixels[offset + x]) <= 127) 0 else 1
        }
    }
}
