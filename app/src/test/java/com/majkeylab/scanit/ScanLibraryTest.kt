package com.majkeylab.scanit

import java.io.File
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanLibraryTest {
    private val first = RecentScan("Scan_1", "Žlutý.pdf", Instant.EPOCH, 4, 800, File("1"),
        imageNames = listOf("Receipt_01.jpg", "Receipt_02.jpg"))
    private val second = RecentScan("Scan_2", "Invoice.pdf", Instant.ofEpochSecond(1), 1, 200, File("2"))
    private val scans = listOf(first, second)

    @Test fun findsBothExportsAndOriginalNameWithoutChangingIdentities() {
        for (term in listOf("žlutý ", " RECEIPT", "Receipt_02.jpg", "scan_1")) {
            assertEquals(listOf(first), scans.visibleScans(term, ScanOrder.Newest))
        }
        assertTrue(scans.visibleScans("missing", ScanOrder.Name).isEmpty())
        assertEquals(scans.reversed(), scans.visibleScans("", ScanOrder.Name))
        assertEquals(scans.reversed(), scans.visibleScans(" ", ScanOrder.Newest))
        assertEquals(scans, scans.reversed().visibleScans("", ScanOrder.Largest))
    }

    @Test fun resultAndHistoryUseTheSameSavedNameWithStableFallbacks() {
        val images = listOf(1 to "Notes_01.jpg", 2 to "Notes_02.png")
        assertEquals("Invoice.pdf", scanDisplayName("Scan_1", "Invoice.pdf", images))
        assertEquals("Notes", scanDisplayName("Scan_1", null, images))
        assertEquals("Scan_1", scanDisplayName("Scan_1", " ", images + (3 to "Other_03.png")))
    }

    @Test fun replacementRetryKeepsTheOldNameForSavingButHidesItFromTheTitle() {
        val scan = SavedScan(
            cached = CachedScan("Scan_1", listOf(File("1.jpg")), File("1.pdf")),
            savedImages = emptyList(),
            savedPdf = null,
            savedPdfDisplayName = "Deleted.pdf",
            savedPdfDeleted = true,
        )
        assertEquals("Scan_1", scan.resultTitle)
        assertEquals("Deleted.pdf", scan.savedPdfDisplayName)
    }

    @Test fun typingWithoutDiacriticsMatchesRecordedNamesAndPageExports() {
        val notes = first.copy(displayName = "Příliš žluťoučký.pdf", imageNames = listOf("Účet_02.jpg"))
        for (query in listOf("prilis", "ZLUTOUCKY", "ucet_02", "ÚČET", "U\u0301c\u030cet")) {
            assertEquals(listOf(notes), listOf(notes, second).visibleScans(query, ScanOrder.Newest))
        }
        assertTrue(listOf(notes.copy(displayName = "は")).visibleScans("ば", ScanOrder.Name).isEmpty())
        assertTrue(listOf(notes.copy(displayName = "ば")).visibleScans("は", ScanOrder.Name).isEmpty())
        val kana = notes.copy(displayName = "ば")
        assertEquals(listOf(kana), listOf(kana).visibleScans("は\u3099", ScanOrder.Name))
    }

    @Test fun onlyListsCanRequestANewPdfInRelease() {
        val lists = "com.majkeylab.sheetset"
        assertTrue(acceptsScanRequest(SCAN_PDF_ACTION, lists, false))
        for (caller in listOf(null, "unrelated", "$lists.studioqa", "$lists.debug", "$lists.other")) {
            assertFalse(acceptsScanRequest(SCAN_PDF_ACTION, caller, false))
        }
        assertFalse(acceptsScanRequest(null, lists, false))
        assertFalse(acceptsScanRequest("android.intent.action.VIEW", lists, true))
        assertTrue(acceptsScanRequest(SCAN_PDF_ACTION, "$lists.studioqa", true))
    }
}
