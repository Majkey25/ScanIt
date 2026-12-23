package com.majkeylab.scanit

import java.io.File
import java.nio.file.Files
import java.util.zip.InflaterInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfTextLayerTest {
    @Test
    fun wordsAreInvisibleAndPlacedOverTheirImageArea() {
        val operators =
            pdfTextOperators(
                listOf(OcrElement(0, "Kč", NormalizedRect(0.25f, 0.5f, 0.75f, 0.75f))),
                pageWidthPoints = 400.0,
                pageHeightPoints = 200.0,
            )

        assertTrue(operators.contains("3 Tr"))
        // 50 pt high, so two half-em glyphs are 50 pt wide and stretch to the 200 pt box.
        assertTrue(operators.contains("/F0 50.00 Tf 400.00 Tz"))
        assertTrue(operators.contains("1 0 0 1 100.00 60.00 Tm <004B010D0020> Tj"))
    }

    @Test
    fun bothWritersEmbedTheSameSearchableTextWithValidOffsets() =
        withDirectory { directory ->
            val words = listOf(listOf(word("Faktura"), word("číslo")), emptyList())
            val jpeg = File(directory, "page.jpg").apply { writeBytes(ByteArray(64) { 1 }) }
            val jpegPdf = File(directory, "jpeg.pdf")
            val bitonalPdf = File(directory, "bitonal.pdf")

            JpegPdfWriter.write(jpegPdf, List(2) { JpegPdfPage(jpeg, 100, 200) }, { false }, words)
            BitonalPdfWriter.write(
                bitonalPdf, List(2) { BitonalPdfPage(100, 200) { _, _ -> } }, { false }, words,
            )

            listOf(jpegPdf, bitonalPdf).forEach { file ->
                val pdf = file.readText(Charsets.ISO_8859_1)
                assertEquals(1, Regex("/Font << /F0 13 0 R >>").findAll(pdf).count())
                assertTrue(pdf.contains("/Subtype /Type0"))
                assertTrue(inflatedStreams(file).any { it.contains("<00460061006B00740075007200610020> Tj") })
                assertXrefPointsAtObjects(pdf, expectedObjects = 18)
            }
        }

    @Test
    fun documentsWithoutWordsStayFreeOfFontObjects() =
        withDirectory { directory ->
            val jpeg = File(directory, "page.jpg").apply { writeBytes(ByteArray(64) { 1 }) }
            val pdf = File(directory, "plain.pdf")

            JpegPdfWriter.write(pdf, listOf(JpegPdfPage(jpeg, 100, 200)), { false }, listOf(emptyList()))

            assertFalse(pdf.readText(Charsets.ISO_8859_1).contains("/Font"))
            assertXrefPointsAtObjects(pdf.readText(Charsets.ISO_8859_1), expectedObjects = 7)
            assertThrows(IllegalArgumentException::class.java) {
                JpegPdfWriter.write(
                    File(directory, "mismatch.pdf"),
                    listOf(JpegPdfPage(jpeg, 100, 200)),
                    { false },
                    listOf(emptyList(), emptyList()),
                )
            }
        }

    @Test
    fun snapshotAssignsPagesAndStopsAtTheSharedTextLimit() {
        val snapshot =
            documentOcrSnapshot(
                listOf(
                    RecognizedPage("first", listOf(word("first"))),
                    RecognizedPage(
                        "x".repeat(MAX_DOCUMENT_TEXT_CHARACTERS),
                        listOf(word("x".repeat(MAX_DOCUMENT_TEXT_CHARACTERS)), word("end")),
                    ),
                ),
            )

        assertEquals(listOf(0 to "first", 1 to "end"), snapshot.elements.map { it.page to it.value })
        assertEquals(MAX_DOCUMENT_TEXT_CHARACTERS - 5, snapshot.pageTexts[1].length)
        assertTrue(snapshot.truncated)
    }

    private fun word(value: String) = OcrElement(0, value, NormalizedRect(0.1f, 0.1f, 0.4f, 0.2f))

    private fun assertXrefPointsAtObjects(pdf: String, expectedObjects: Int) {
        val xref = pdf.substringAfterLast("startxref\n").substringBefore("\n").toInt()
        val lines = pdf.substring(xref).lines()
        assertEquals("0 ${expectedObjects + 1}", lines[1])
        (1..expectedObjects).forEach { number ->
            val offset = lines[number + 2].take(10).toInt()
            assertTrue("object $number", pdf.startsWith("$number 0 obj\n", offset))
        }
    }

    private fun inflatedStreams(file: File): List<String> {
        val bytes = file.readBytes()
        val text = bytes.toString(Charsets.ISO_8859_1)
        return Regex("/FlateDecode[^>]*>>\nstream\n").findAll(text).map { match ->
            InflaterInputStream(bytes.inputStream(match.range.last + 1, bytes.size - match.range.last - 1))
                .readBytes().toString(Charsets.ISO_8859_1)
        }.toList()
    }

    private fun withDirectory(block: (File) -> Unit) {
        val directory = Files.createTempDirectory("scanit-text-layer-").toFile()
        try {
            block(directory)
        } finally {
            directory.deleteRecursively()
        }
    }
}
