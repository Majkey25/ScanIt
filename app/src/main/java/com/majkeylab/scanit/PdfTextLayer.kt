package com.majkeylab.scanit

import java.io.ByteArrayOutputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.math.RoundingMode
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

/** Counts bytes so both PDF writers can record object offsets while streaming. */
internal class PdfOutput(output: OutputStream) : FilterOutputStream(output) {
    var bytesWritten: Long = 0
        private set

    override fun write(value: Int) {
        out.write(value)
        bytesWritten++
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        out.write(bytes, offset, length)
        bytesWritten += length.toLong()
    }

    fun ascii(value: String) {
        write(value.toByteArray(StandardCharsets.US_ASCII))
    }

    fun objectStart(objectNumber: Int, offsets: LongArray) {
        offsets[objectNumber] = bytesWritten
        ascii("$objectNumber 0 obj\n")
    }

    fun numberObject(objectNumber: Int, value: Long, offsets: LongArray) {
        objectStart(objectNumber, offsets)
        ascii("$value\nendobj\n")
    }
}

/**
 * Invisible words over the page image. Codes are UTF-16 units and every code maps to one invisible glyph,
 * so any script can be searched and copied without embedding a real font.
 */
internal fun pdfTextOperators(
    words: List<OcrElement>,
    pageWidthPoints: Double,
    pageHeightPoints: Double,
): String =
    buildString {
        append("BT\n3 Tr\n")
        for (word in words) {
            // The trailing space keeps neighbouring words apart in copied text.
            val text = word.value + " "
            val height = (word.bounds.bottom - word.bounds.top) * pageHeightPoints
            val width = (word.bounds.right - word.bounds.left) * pageWidthPoints
            val naturalWidth = word.value.length * height * GLYPH_WIDTH / FONT_UNITS
            val scale = width / naturalWidth * 100.0
            if (!scale.isFinite() || scale <= 0.0) continue
            val left = word.bounds.left * pageWidthPoints
            val baseline =
                pageHeightPoints - word.bounds.bottom * pageHeightPoints -
                    height * FONT_DESCENT / FONT_UNITS
            append("/F0 ").append(pdfNumber(height)).append(" Tf ")
            append(pdfNumber(scale)).append(" Tz ")
            append("1 0 0 1 ").append(pdfNumber(left)).append(' ')
            append(pdfNumber(baseline)).append(" Tm <")
            text.forEach { append("%04X".format(Locale.ROOT, it.code)) }
            append("> Tj\n")
        }
        append("ET\n")
    }

/** Writes the shared font as [PDF_TEXT_FONT_OBJECTS] objects starting at [firstObject]. */
internal fun writePdfTextFont(output: PdfOutput, firstObject: Int, offsets: LongArray) {
    val descendant = firstObject + 1
    val descriptor = firstObject + 2
    val fontFile = firstObject + 3
    val glyphMap = firstObject + 4
    val unicodeMap = firstObject + 5
    output.objectStart(firstObject, offsets)
    output.ascii(
        "<< /Type /Font /Subtype /Type0 /BaseFont /$FONT_NAME /Encoding /Identity-H " +
            "/DescendantFonts [$descendant 0 R] /ToUnicode $unicodeMap 0 R >>\nendobj\n",
    )
    output.objectStart(descendant, offsets)
    output.ascii(
        "<< /Type /Font /Subtype /CIDFontType2 /BaseFont /$FONT_NAME " +
            "/CIDSystemInfo << /Registry (Adobe) /Ordering (Identity) /Supplement 0 >> " +
            "/FontDescriptor $descriptor 0 R /CIDToGIDMap $glyphMap 0 R /DW $GLYPH_WIDTH >>\nendobj\n",
    )
    output.objectStart(descriptor, offsets)
    output.ascii(
        "<< /Type /FontDescriptor /FontName /$FONT_NAME /Flags 5 " +
            "/FontBBox [0 $FONT_DESCENT $GLYPH_WIDTH $FONT_ASCENT] /Ascent $FONT_ASCENT " +
            "/Descent $FONT_DESCENT /CapHeight $FONT_ASCENT /ItalicAngle 0 /StemV 80 " +
            "/FontFile2 $fontFile 0 R >>\nendobj\n",
    )
    val font = Base64.getDecoder().decode(BLANK_FONT_BASE64)
    output.deflatedStream(fontFile, offsets, font, "/Length1 ${font.size} ")
    // Every code uses glyph 1.
    output.deflatedStream(glyphMap, offsets, ByteArray(2 * 65_536) { (it and 1).toByte() })
    output.deflatedStream(unicodeMap, offsets, UNICODE_MAP.toByteArray(StandardCharsets.US_ASCII))
}

internal fun requirePageWords(pageWords: List<List<OcrElement>>, pageCount: Int) {
    require(pageWords.isEmpty() || pageWords.size == pageCount) { "PDF text does not match its pages" }
}

/** The font is written after all page objects, and only when some page has text. */
internal fun pdfTextFontObject(pageWords: List<List<OcrElement>>, pageObjectCount: Int): Int? =
    if (pageWords.any { it.isNotEmpty() }) pageObjectCount + 1 else null

internal fun pdfFontResource(words: List<OcrElement>, fontObject: Int?): String =
    if (words.isEmpty() || fontObject == null) "" else " /Font << /F0 $fontObject 0 R >>"

internal fun writePdfPageContent(
    output: PdfOutput,
    contentObject: Int,
    lengthObject: Int,
    offsets: LongArray,
    drawing: String,
    words: List<OcrElement>,
    pageWidthPoints: Double,
    pageHeightPoints: Double,
) {
    if (words.isNotEmpty()) {
        val text = pdfTextOperators(words, pageWidthPoints, pageHeightPoints)
        // Deflated here, but the length object keeps object numbers the same for pages without text.
        val content = deflatePdfStream((drawing + text).toByteArray(StandardCharsets.US_ASCII))
        output.objectStart(contentObject, offsets)
        output.ascii("<< /Filter /FlateDecode /Length $lengthObject 0 R >>\nstream\n")
        output.write(content)
        output.ascii("\nendstream\nendobj\n")
        output.numberObject(lengthObject, content.size.toLong(), offsets)
        return
    }
    output.objectStart(contentObject, offsets)
    output.ascii("<< /Length $lengthObject 0 R >>\nstream\n")
    val start = output.bytesWritten
    output.ascii(drawing)
    val length = output.bytesWritten - start
    output.ascii("endstream\nendobj\n")
    output.numberObject(lengthObject, length, offsets)
}

internal fun deflatePdfStream(data: ByteArray): ByteArray {
    val deflater = Deflater(Deflater.BEST_COMPRESSION)
    return try {
        ByteArrayOutputStream().also { buffer ->
            DeflaterOutputStream(buffer, deflater).use { it.write(data) }
        }.toByteArray()
    } finally {
        deflater.end()
    }
}

private fun PdfOutput.deflatedStream(
    objectNumber: Int,
    offsets: LongArray,
    data: ByteArray,
    extraEntries: String = "",
) {
    val compressed = deflatePdfStream(data)
    objectStart(objectNumber, offsets)
    ascii("<< $extraEntries/Filter /FlateDecode /Length ${compressed.size} >>\nstream\n")
    write(compressed)
    ascii("\nendstream\nendobj\n")
}

private fun pdfNumber(value: Double): String =
    value.toBigDecimal().setScale(2, RoundingMode.HALF_UP).toPlainString()

internal const val PDF_TEXT_FONT_OBJECTS = 6
private const val FONT_NAME = "SeliaScanText"
private const val FONT_UNITS = 1_000
private const val GLYPH_WIDTH = 500
private const val FONT_ASCENT = 800
private const val FONT_DESCENT = -200

/**
 * A 272-byte TrueType font made for this app. Its glyph is a zero-area line across the em box: nothing
 * is painted even if a viewer ignores invisible mode, but search highlights still get the word height.
 */
private const val BLANK_FONT_BASE64 =
    "AAEAAAAGAEAAAgAgZ2x5ZuxN3vkAAAD4AAAAFmhlYWRhC0M4AAAAbAAAADZoaGVhBRYBLgAAAKQAAAAkaG10eAH0AAAA" +
        "AADoAAAABmxvY2EACwAAAAAA8AAAAAZtYXhwAAQABAAAAMgAAAAgAAEAAAABAACOStLcXw889QADA+gAAAAAAAAAAAAA" +
        "AAAAAAAAAAD/OAH0AyAAAAADAAIAAAAAAAAAAQAAAyD/OAAAAfQAAAAAAfQAAQAAAAAAAAAAAAAAAAAAAAEAAQAAAAIA" +
        "AgABAAAAAAACAAAAAAAAAAAAAAAAAAAAAAH0AAAAAAAAAAAAAAALAAAAAQAA/zgB9AMgAAEAABUBAfTIA+gAAAA="

/** Maps every UTF-16 unit to itself. A range may only vary its last byte, and a block holds 100 ranges. */
private val UNICODE_MAP =
    buildString {
        append("/CIDInit /ProcSet findresource begin\n12 dict begin\nbegincmap\n")
        append("/CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def\n")
        append("/CMapName /Adobe-Identity-UCS def\n/CMapType 2 def\n")
        append("1 begincodespacerange\n<0000> <FFFF>\nendcodespacerange\n")
        (0..255).chunked(100).forEach { block ->
            append("${block.size} beginbfrange\n")
            block.forEach { high ->
                val prefix = "%02X".format(Locale.ROOT, high)
                append("<${prefix}00> <${prefix}FF> <${prefix}00>\n")
            }
            append("endbfrange\n")
        }
        append("endcmap\nCMapName currentdict /CMap defineresource pop\nend\nend\n")
    }
