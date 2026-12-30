package com.majkeylab.scanit

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class PageOverviewDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun swapPagesTwoAndThreeOfTwentyAndKeepTheOrderThroughRecovery() {
        val pages = List(20) { File(context.cacheDir, "sample-$it.jpg") }
        val scan = SavedScan(
            cached = CachedScan("Field_notes", pages, File(context.cacheDir, "notes.pdf"), entryId = "sample"),
            savedImages = emptyList(), savedPdf = null, outputMetadataValid = true,
        )
        val images = pages.mapIndexed { index, page -> page to sample(index) }.toMap()
        val screen = mutableStateOf(ScreenState.Result(scan, images.getValue(pages.first())))
        val copies = mutableListOf<List<Int>>()
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            ScanItTheme(AppAppearanceSettings()) {
                PageOverview(
                    result = screen.value, selected = 0, startOrganizing = true, copyTarget = SaveNowTarget.Pdf,
                    load = { images.getValue(it) }, onClose = {}, onSelect = {},
                    onSavePageCopy = { copies += it.order },
                    onResumePageCopy = { screen.value = screen.value.copy(pageCopyStatus = PageCopyStatus.Idle) },
                )
            }
        }
        fun action(id: Int, page: Int) = compose.onNodeWithContentDescription(context.getString(id, page))
        fun button(id: Int) = compose.onNodeWithText(context.getString(id))
        button(R.string.select_all_pages).performScrollTo().performClick()
        action(R.string.page_move_earlier, 1).assertIsNotEnabled()
        action(R.string.page_move_select, 2).performClick()
        action(R.string.page_move_later, 2).performScrollTo().performClick()
        compose.onNodeWithContentDescription(context.getString(R.string.page_position, 2, 20))
            .assertIsSelected().assert(SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription, context.getString(R.string.page_copy_rank, 3),
            ))
        compose.onNodeWithText(context.getString(R.string.page_copy_order, 2, 3, 20)).performScrollTo().assertIsDisplayed()
        capture("swap")
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithContentDescription(context.getString(R.string.page_position, 2, 20))
            .assertIsSelected().assert(SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription, context.getString(R.string.page_copy_rank, 3),
            ))
        action(R.string.page_move_select, 2).performClick()
        val save = button(R.string.page_copy_pdf)
        save.assertIsDisplayed().performClick()
        compose.runOnIdle { screen.value = screen.value.copy(pageCopyStatus = PageCopyStatus.Stale) }
        button(R.string.page_copy_stale).performScrollTo().assertIsDisplayed()
        save.assertDoesNotExist()
        button(R.string.page_copy_resume).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, copies.size) }
        save.assertIsDisplayed().performClick()
        val swapped = listOf(0, 2, 1) + (3 until 20)
        compose.runOnIdle { assertEquals(listOf(swapped, swapped), copies) }
        button(R.string.page_move_to).performScrollTo().performClick()
        action(R.string.page_copy_rank, 3).assertIsNotEnabled()
        action(R.string.page_copy_rank, 20).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.page_copy_order, 2, 20, 20)).performScrollTo().assertIsDisplayed()
        action(R.string.page_move_later, 2).assertIsNotEnabled()
        save.assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(swapped - 1 + 1, copies.last()) }
        compose.runOnIdle { screen.value = screen.value.copy(pageCopyStatus = PageCopyStatus.Unconfirmed) }
        button(R.string.page_copy_unconfirmed).performScrollTo().assertIsDisplayed()
        save.assertDoesNotExist()
        button(R.string.page_copy_open).assertIsDisplayed().assertIsEnabled()
    }

    @Test
    fun organizeSyntheticPagesInTapOrderAndRetryAfterFailure() {
        val pages = List(6) { File(context.cacheDir, "sample-$it.jpg") }
        val images = pages.mapIndexed { index, page -> page to sample(index) }.toMap()
        val scan = SavedScan(
            cached = CachedScan("Field_notes", pages, File(context.cacheDir, "notes.pdf"), entryId = "sample"),
            savedImages = emptyList(), savedPdf = null, outputMetadataValid = true,
        )
        val screen = mutableStateOf(ScreenState.Result(scan, images.getValue(pages.first())))
        val settings = mutableStateOf(AppSettings(saveImages = false))
        val copies = mutableListOf<List<Int>>()
        compose.setContent {
            ScanItApp(
                state = screen.value, settings = settings.value, language = AppLanguage.System,
                defaultEmailSubjects = emptySet(), onScan = {}, onSaveSettings = { _, _ -> },
                onLanguageChange = {}, onPdfFolderSelected = { _, _, _ -> }, onPdfFolderCleared = {},
                onRecent = {}, onOpenRecent = {}, onShareRecent = { _, _ -> }, onDeleteRecent = {},
                onLoadThumbnail = { images.getValue(it) }, onSelectResultPage = {}, onNavigateBack = {},
                onSavePageCopy = { copies += it.order },
            )
        }
        val allPages = context.getString(R.string.all_pages)
        val verticalList = hasScrollToIndexAction() and
            SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
        compose.onNode(verticalList).performScrollToNode(hasText(allPages))
        capture("result", compose.onRoot())
        compose.onNodeWithText(allPages).performClick()
        fun page(number: Int) = compose.onNodeWithContentDescription(context.getString(R.string.page_position, number, 6))
        page(1).assertIsDisplayed().assertIsSelected()
        capture("overview")

        fun button(id: Int) = compose.onNodeWithText(context.getString(id))
        button(R.string.organize_pages).performClick()
        button(R.string.page_copy_pdf).assertIsNotEnabled()
        button(R.string.select_all_pages).performScrollTo().performClick()
        button(R.string.page_copy_pdf).assertIsNotEnabled()
        button(R.string.reverse_pages).performScrollTo().performClick()
        button(R.string.page_copy_pdf).assertIsEnabled()
        button(R.string.clear_page_selection).performScrollTo().performClick()
        page(3).performClick()
        page(1).performClick()
        page(2).performClick()
        page(2).performClick()
        button(R.string.undo_drawing).performScrollTo().performClick()
        page(2).assertIsSelected().performClick()
        page(3).assertIsSelected()
        page(1).assertIsSelected()
        compose.onNodeWithText(context.getString(R.string.page_copy_order, 3, 1, 2)).performScrollTo().assertIsDisplayed()
        val save = button(R.string.page_copy_pdf)
        save.assertIsDisplayed().assertIsEnabled()
        capture("selection")
        save.performClick()
        compose.runOnIdle { screen.value = screen.value.copy(pageCopyStatus = PageCopyStatus.Saving) }
        button(R.string.saving_document).assertIsNotEnabled()
        compose.runOnIdle { screen.value = screen.value.copy(pageCopyStatus = PageCopyStatus.Failed) }
        button(R.string.page_copy_failed).performScrollTo().assertIsDisplayed()
        save.assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(listOf(listOf(2, 0), listOf(2, 0)), copies)
            // Simulate publication of another entry. It must not inherit the open dialog or selection.
            val copy = scan.copy(cached = scan.cached.copy(entryId = "copy", pages = listOf(pages[2], pages[0])))
            screen.value = ScreenState.Result(copy, images.getValue(pages[2]))
            settings.value = AppSettings(savePdf = false, saveImages = false,
                appAppearance = AppAppearanceSettings(textScalePercent = 150))
        }
        button(R.string.organize_pages).assertDoesNotExist()
        compose.onNode(verticalList).performScrollToNode(hasText(context.getString(R.string.organize_short)))
        button(R.string.organize_short).performClick()
        button(R.string.page_copy_temporary).assertIsNotEnabled()
        compose.onNodeWithContentDescription(context.getString(R.string.page_position, 1, 2)).performClick()
        button(R.string.page_copy_temporary).assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        button(R.string.annotation_keep_editing).performClick()
        button(R.string.page_copy_temporary).assertIsEnabled()
    }

    @Test
    fun searchStillFindsTheOriginalWhenOcrDropsAnAccent() {
        val snapshot = DocumentOcrSnapshot(listOf("Příliš žlutoučký kůň"), emptyList(), false)
        val query = "žluťoučký"
        var selected: TextMatch? = null
        compose.setContent {
            ScanItTheme(AppAppearanceSettings()) {
                DocumentActionStateDialog(
                    state = DocumentActionState.Completed(
                        DocumentActionOutput.FindReady(OcrScript.Latin), action = DocumentAction.FindText,
                    ),
                    onDismiss = {}, onExportText = {}, onFindText = { findText(snapshot, it) },
                    onSelectMatch = { selected = it }, onReadAloud = {}, onStopReadAloud = {},
                    onRunSystemAction = {}, onApplyWhiteboard = {},
                )
            }
        }
        compose.onNode(hasSetTextAction()).performTextReplacement(query)
        compose.waitForIdle()
        capture("find")
        val label = context.getString(R.string.match_without_accents, "žlutoučký")
        compose.onNodeWithText(label).performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle {
            val hit = requireNotNull(selected)
            assertEquals("žlutoučký", snapshot.pageTexts[hit.page].substring(hit.start, hit.endExclusive))
        }
    }

    private fun sample(index: Int): Bitmap {
        val image = Bitmap.createBitmap(240, 312, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = Color.rgb(32, 63 + 13 * (index % 6), 98)
        canvas.drawRect(20f, 20f, 220f, 68f, paint)
        paint.color = Color.WHITE
        paint.textSize = 19f
        val number = (index + 1).toString().padStart(2, '0')
        canvas.drawText("Field notes   $number", 30f, 51f, paint)
        paint.color = Color.DKGRAY
        for (row in 0 until 8 + index % 6) {
            val top = 96f + 14f * row
            canvas.drawRect(20f, top, if ((row + index) % 4 == 3) 150f else 220f, top + 3f, paint)
        }
        return image
    }

    private fun capture(name: String, node: SemanticsNodeInteraction = compose.onNode(isDialog())) {
        if (InstrumentationRegistry.getArguments().getString("capturePageOverview") != "true") return
        val bitmap = node.captureToImage().asAndroidBitmap()
        try {
            File(context.cacheDir, "page-$name.png").outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }
}
