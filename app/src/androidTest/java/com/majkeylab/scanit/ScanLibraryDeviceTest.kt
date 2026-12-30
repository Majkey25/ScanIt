package com.majkeylab.scanit

import android.content.Intent
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModelProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.time.Instant
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ScanLibraryDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun filteredShareUsesTheMatchingEntryAndOverviewSkipsIntermediatePages() {
        val pages = List(12) { File(context.cacheDir, "test-$it.jpg") }
        val commonPrefix = "a".repeat(250)
        val scans = listOf("Notes", "Invoice").mapIndexed { index, name ->
            RecentScan("Scan_$index", name, Instant.EPOCH, 1, 200, pages[index],
                entryId = "entry-$index", imageNames = listOf("$commonPrefix$index.jpg"))
        }
        val screen = mutableStateOf<ScreenState>(ScreenState.Recent(scans))
        val shared = mutableListOf<Pair<RecentScan, ShareFormat>>()
        val selected = mutableListOf<Int>()
        var reads = 0
        compose.setContent {
            ScanItApp(
                state = screen.value, settings = AppSettings(), language = AppLanguage.System,
                defaultEmailSubjects = emptySet(), onScan = {}, onSaveSettings = { _, _ -> },
                onLanguageChange = {}, onPdfFolderSelected = { _, _, _ -> }, onPdfFolderCleared = {},
                onRecent = {}, onOpenRecent = {}, onDeleteRecent = {},
                onShareRecent = { scan, format -> shared += scan to format },
                onLoadThumbnail = { null }, onSelectResultPage = { selected += it }, onNavigateBack = {},
                onLoadResultImageDimensions = { reads += it.size; null },
            )
        }
        compose.onNodeWithContentDescription(context.getString(R.string.search_scans)).performClick()
        compose.onNodeWithText(context.getString(R.string.search_scans)).performTextInput("${commonPrefix}1.jpg")
        compose.onNodeWithText("Notes").assertDoesNotExist()
        val share = compose.onNodeWithContentDescription(context.getString(R.string.share_named_scan, "Invoice"))
        share.performClick()
        compose.runOnIdle {
            screen.value = ScreenState.Recent(listOf(scans[1].copy(entryId = "replacement")))
        }
        compose.onNodeWithText(context.getString(R.string.send_pdf)).assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(shared.isEmpty())
            screen.value = ScreenState.Recent(scans)
        }
        share.performClick()
        compose.onNodeWithText(context.getString(R.string.send_pdf)).performClick()
        share.performClick()
        compose.onNodeWithText(context.getString(R.string.send_images)).performClick()
        compose.runOnIdle {
            assertEquals(listOf(scans[1] to ShareFormat.Pdf, scans[1] to ShareFormat.Images), shared)
            screen.value = ScreenState.Result(
                scan = SavedScan(CachedScan("Scan_1", pages, File(context.cacheDir, "test.pdf")),
                    savedImages = emptyList(), savedPdf = null),
                thumbnail = null,
            )
        }
        compose.onNodeWithText(context.getString(R.string.all_pages)).performClick()
        compose.onNodeWithContentDescription(context.getString(R.string.page_position, 3, 12))
            .assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(listOf(2), selected)
            assertEquals(0, reads)
        }
    }

    @Test fun choosingAnotherScanCancelsPendingShareEvenWhenTheNewDialogIsDismissed() {
        val scans = listOf("Notes", "Invoice").map { name ->
            RecentScan(name, name, Instant.EPOCH, 1, 200, File(context.cacheDir, "$name.jpg"), entryId = name)
        }
        var started = false
        var cancelled = false
        compose.setContent {
            ScanItApp(
                state = ScreenState.Recent(scans), settings = AppSettings(), language = AppLanguage.System,
                defaultEmailSubjects = emptySet(), onScan = {}, onSaveSettings = { _, _ -> },
                onLanguageChange = {}, onPdfFolderSelected = { _, _, _ -> }, onPdfFolderCleared = {},
                onRecent = {}, onOpenRecent = {}, onDeleteRecent = {},
                onLoadThumbnail = { null }, onSelectResultPage = {}, onNavigateBack = {},
                onShareRecent = { scan, format ->
                    assertEquals("Notes", scan.cacheId)
                    assertEquals(ShareFormat.Images, format)
                    started = true
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled = true
                    }
                },
            )
        }
        compose.onNodeWithContentDescription(context.getString(R.string.share_named_scan, "Notes")).performClick()
        compose.onNodeWithText(context.getString(R.string.send_images)).performClick()
        compose.runOnIdle { assertTrue(started) }
        compose.onNodeWithContentDescription(context.getString(R.string.share_named_scan, "Invoice")).performClick()
        compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
        compose.runOnIdle { assertTrue(cancelled) }
    }

    @Test fun aFreshPdfIsReadableThroughAReadOnlyGrantAndInvalidInputIsRejected() = runBlocking {
        val source = File.createTempFile("example", ".pdf", context.cacheDir)
        try {
            val document = PdfDocument()
            try {
                val page = document.startPage(PdfDocument.PageInfo.Builder(100, 100, 1).create())
                document.finishPage(page)
                source.outputStream().use(document::writeTo)
            } finally {
                document.close()
            }
            val transfer = compose.runOnIdle {
                ViewModelProvider(compose.activity)[ScanPdfTransfer::class.java].prepare(Uri.fromFile(source))
            }
            compose.activityRule.scenario.recreate()
            compose.runOnIdle {
                assertSame(transfer, ViewModelProvider(compose.activity)[ScanPdfTransfer::class.java].pending)
            }
            val result = transfer.await()
            val uri = requireNotNull(result.data)
            try {
                assertEquals("content", uri.scheme)
                assertEquals(context.packageName + ".fileprovider", uri.authority)
                assertEquals("application/pdf", result.type)
                assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, result.flags)
                assertArrayEquals(source.readBytes(), context.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
                source.writeText("not a PDF")
                assertTrue(runCatching { prepareScanResult(context, Uri.fromFile(source)) }.isFailure)
            } finally {
                context.contentResolver.delete(uri, null, null)
            }
        } finally {
            source.delete()
        }
        Unit
    }
}
