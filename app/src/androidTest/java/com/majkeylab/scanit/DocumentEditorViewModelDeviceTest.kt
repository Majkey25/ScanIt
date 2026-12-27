package com.majkeylab.scanit

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class DocumentEditorViewModelDeviceTest {
    @Test(timeout = 30_000)
    fun activeSelectionRestoresItsResultWithoutSafeShareAndDiscardClearsTheMarker() = runBlocking {
        withFixture { fixture ->
            val original = fixture.first
            lateinit var handle: SavedStateHandle
            val first = fixture.restore(original) { handle = it }
            act(first) { first.onPageSelectionChange(original.entryId) }
            val entryId = withContext(Dispatchers.Main) { handle.get<String>("page_selection_entry") }
            assertEquals(original.entryId, entryId)
            val restored = fixture.restore(original) {
                it.remove<Boolean>("safe_share_active")
                it["page_selection_entry"] = entryId
                handle = it
            }
            assertEquals(original.entryId, result(restored).scan.cached.entryId)
            act(restored) { restored.onPageSelectionChange(null) }
            withContext(Dispatchers.Main) { assertNull(handle.get<String>("page_selection_entry")) }
        }
    }

    @Test(timeout = 60_000)
    fun committedPageCopyRestoresAndExportsOnlyOnceAfterInterruption() = runBlocking {
        withFixture { fixture ->
            val original = fixture.first
            val request = PageCopyRequest(original.baseName, checkNotNull(original.entryId), listOf(1))
            val copy = fixture.storage.createPageCopy(original, request).cached
            val pending = PendingAutomaticSave(copy.baseName, checkNotNull(copy.entryId), SaveNowTarget.Pdf)
            val owner = fixture.settings.authoritySnapshot().owner
            assertEquals(AuthorityMutationResult.Applied, fixture.settings.saveActiveResult(copy.baseName, owner, pending))
            try {
                val restored = fixture.restore(copy) {
                    it.remove<Boolean>("safe_share_active")
                    it["screen_route_cache_id"] = original.baseName
                    it["page_selection_entry"] = original.entryId
                }
                val saved = withTimeout(20_000) {
                    restored.state.first { it is ScreenState.Result && it.scan.savedPdf != null && !it.outputSaveInProgress }
                        as ScreenState.Result
                }
                assertEquals(copy.entryId, saved.scan.cached.entryId)
                assertEquals(original.entryId, saved.scan.cached.parentEntryId)
                assertNull(fixture.settings.pendingAutomaticSave())
                val pdf = checkNotNull(saved.scan.savedPdf)
                // Simulate process loss after output metadata publication but before the record was cleared.
                fixture.settings.rememberAutomaticSave(pending)
                val reopened = fixture.restore(copy)
                withTimeout(10_000) { while (fixture.settings.pendingAutomaticSave() != null) delay(50) }
                assertEquals(pdf, result(reopened).scan.savedPdf)
                assertEquals(pdf, fixture.storage.openSavedScan(copy.baseName)?.savedPdf)
            } finally {
                fixture.deleteSavedPdf(copy)
            }
        }
    }

    @Test(timeout = 30_000)
    fun unconfirmedCopyReopensTheCommittedEntryWithoutCreatingAnother() = runBlocking {
        withFixture { fixture ->
            val original = fixture.first
            fixture.settings.save(fixture.settings.load().copy(searchablePdf = false))
            val viewModel = fixture.restore(original)
            val request = PageCopyRequest(original.baseName, checkNotNull(original.entryId), listOf(1))
            // A second window observes the committed checkpoint before this window can activate it.
            fixture.checkpointRead = { cacheId ->
                if (cacheId != null && cacheId != original.baseName) {
                    fixture.checkpointRead = null
                    fixture.settings.authoritySnapshot()
                }
            }
            act(viewModel) { viewModel.savePageCopy(request) }
            val committed = checkNotNull(fixture.settings.activeResultCacheId())
            assertNotEquals(original.baseName, committed)
            assertEquals(PageCopyStatus.Unconfirmed, result(viewModel).pageCopyStatus)
            val other = fixture.settings.authoritySnapshot().owner
            assertEquals(AuthorityMutationResult.Applied, fixture.settings.saveActiveResult(fixture.second.baseName, other))
            val newer = other.withCheckpoint(ActiveResultCheckpoint(fixture.second.baseName))
            act(viewModel) { viewModel.resumePageCopy() }
            assertEquals(PageCopyStatus.ReopenCopy, result(viewModel).pageCopyStatus)
            act(viewModel) { viewModel.savePageCopy(request) }
            assertEquals(PageCopyStatus.ReopenCopy, result(viewModel).pageCopyStatus)
            assertTrue(fixture.settings.ownsActiveResult(newer))
            assertEquals(AuthorityMutationResult.Applied, fixture.settings.saveActiveResult(committed, newer))
            act(viewModel) { viewModel.resumePageCopy() }
            val copy = result(viewModel)
            assertEquals(PageCopyStatus.Idle, copy.pageCopyStatus)
            assertEquals(committed, copy.scan.cached.baseName)
            assertEquals(original.entryId, copy.scan.cached.parentEntryId)
            assertArrayEquals(original.pages[1].readBytes(), copy.scan.cached.pages.single().readBytes())
            assertFalse(fixture.storage.isProvisionalCacheEntry(copy.scan.cached))
        }
    }

    @Test(timeout = 30_000)
    fun stalePageCopyCanResumeOnlyOnTheOriginalAndRequiresAnotherSave() = runBlocking {
        withFixture { fixture ->
            val original = fixture.first
            fixture.settings.save(fixture.settings.load().copy(searchablePdf = false))
            val viewModel = fixture.restore(original)
            val request = PageCopyRequest(original.baseName, checkNotNull(original.entryId), listOf(1))
            val other = fixture.settings.authoritySnapshot().owner
            act(viewModel) { viewModel.savePageCopy(request) }
            assertEquals(PageCopyStatus.Stale, result(viewModel).pageCopyStatus)
            assertTrue(fixture.settings.ownsActiveResult(other))
            assertEquals(AuthorityMutationResult.Applied, fixture.settings.saveActiveResult(fixture.second.baseName, other))
            val newer = other.withCheckpoint(ActiveResultCheckpoint(fixture.second.baseName))
            act(viewModel) { viewModel.savePageCopy(request) }
            assertEquals(PageCopyStatus.Stale, result(viewModel).pageCopyStatus)
            act(viewModel) { viewModel.resumePageCopy() }
            assertEquals(PageCopyStatus.ReopenOriginal, result(viewModel).pageCopyStatus)
            assertTrue(fixture.settings.ownsActiveResult(newer))
            assertEquals(fixture.second.baseName, fixture.settings.activeResultCacheId())
            assertEquals(AuthorityMutationResult.Applied, fixture.settings.saveActiveResult(original.baseName, newer))
            act(viewModel) { viewModel.resumePageCopy() }
            assertEquals(PageCopyStatus.Idle, result(viewModel).pageCopyStatus)
            assertEquals(original.entryId, result(viewModel).scan.cached.entryId)
            assertEquals(original.baseName, fixture.settings.activeResultCacheId())
            act(viewModel) { viewModel.savePageCopy(request) }
            val copy = result(viewModel).scan.cached
            assertEquals(original.entryId, copy.parentEntryId)
            assertArrayEquals(original.pages[1].readBytes(), copy.pages.single().readBytes())
        }
    }

    @Test(timeout = 30_000)
    fun incompleteSelectionKeepsOriginalActiveAndAllowsRetry() = runBlocking {
        withFixture { fixture ->
            val original = fixture.first
            fixture.settings.save(fixture.settings.load().copy(searchablePdf = false))
            val viewModel = fixture.restore(original)
            val request = PageCopyRequest(original.baseName, checkNotNull(original.entryId), listOf(1))
            val page = original.pages[1]
            val bytes = page.readBytes()
            try {
                page.writeBytes(byteArrayOf())
                act(viewModel) { viewModel.savePageCopy(request) }
            } finally {
                page.writeBytes(bytes)
            }
            val failed = result(viewModel)
            assertEquals(PageCopyStatus.Failed, failed.pageCopyStatus)
            assertFalse(failed.resultActionsBlocked)
            assertEquals(original.baseName, fixture.settings.activeResultCacheId())
            assertEquals(original.entryId, failed.scan.cached.entryId)
            act(viewModel) { viewModel.savePageCopy(request) }
            val copy = result(viewModel).scan.cached
            assertEquals(original.entryId, copy.parentEntryId)
            assertArrayEquals(bytes, copy.pages.single().readBytes())
        }
    }

    @Test(timeout = 30_000)
    fun pageCopyRejectsStaleAndRepeatedRequestsAndKeepsTheOriginal() = runBlocking {
        withFixture { fixture ->
            val original = fixture.first
            fixture.settings.save(fixture.settings.load().copy(searchablePdf = false))
            val viewModel = fixture.restore(original, selectedPageIndex = 1)
            val before = (original.pages + original.sourcePages + original.pdf).associateWith(File::readBytes)
            val request = PageCopyRequest(original.baseName, checkNotNull(original.entryId), listOf(1, 0))
            act(viewModel) {
                viewModel.savePageCopy(PageCopyRequest(original.baseName, "stale", listOf(1)))
                assertEquals(PageCopyStatus.Idle, result(viewModel).pageCopyStatus)
                viewModel.savePageCopy(request)
                assertTrue(result(viewModel).resultActionsBlocked)
                viewModel.savePageCopy(request)
            }
            val updated = result(viewModel)
            val copy = updated.scan.cached
            assertFalse(updated.resultActionsBlocked)
            assertEquals(0, updated.selectedPageIndex)
            assertNotEquals(original.entryId, copy.entryId)
            assertEquals(original.entryId, copy.parentEntryId)
            assertEquals(copy.baseName, fixture.settings.activeResultCacheId())
            assertEquals(2, copy.pages.size)
            assertArrayEquals(before.getValue(original.pages[1]), copy.pages[0].readBytes())
            assertArrayEquals(before.getValue(original.pages[0]), copy.pages[1].readBytes())
            assertNull(updated.scan.savedPdf)
            assertTrue(updated.scan.savedImages.isEmpty())
            assertEquals(original.entryId, fixture.storage.openCachedScan(original.baseName)?.entryId)
            before.forEach { (file, bytes) -> assertArrayEquals(file.name, bytes, file.readBytes()) }
        }
    }

    @Test(timeout = 30_000)
    fun closingBeforeDraftLoadingFinishesCannotDiscardUnseenAnnotations() = runBlocking {
        withFixture { fixture ->
            val viewModel = fixture.restore(fixture.first)
            val expected = draft(fixture.first)
            withContext(Dispatchers.IO) { fixture.drafts.save(expected) }
            act(viewModel) {
                viewModel.openDocumentEditor()
                viewModel.closeDocumentEditor()
            }
            assertEquals(expected.annotations, editor(viewModel).pageAnnotations)
            assertEquals(expected, fixture.readDraft())
        }
    }

    @Test(timeout = 30_000)
    fun dirtyAnnotationsPersistAndReopenAfterViewModelStoreIsCleared() = runBlocking {
        withFixture { fixture ->
            val viewModel = fixture.restore(fixture.first)
            act(viewModel) { viewModel.openDocumentEditor() }
            val expected = draft(fixture.first)

            act(viewModel) { viewModel.updateDocumentAnnotations(expected.annotations) }
            assertEquals(expected.annotations, editor(viewModel).pageAnnotations)
            assertEquals(expected, fixture.readDraft())

            val reopened = fixture.restore(fixture.first)
            assertEquals(expected.source, editor(reopened).source)
            assertEquals(expected.annotations, editor(reopened).pageAnnotations)
            assertEquals(expected, fixture.readDraft())
        }
    }

    @Test(timeout = 30_000)
    fun openingAndClosingAnotherDocumentKeepsTheFirstDocumentsDraft() = runBlocking {
        withFixture { fixture ->
            val first = fixture.restore(fixture.first)
            act(first) { first.openDocumentEditor() }
            val expected = draft(fixture.first)
            act(first) { first.updateDocumentAnnotations(expected.annotations) }
            assertEquals(expected, fixture.readDraft())

            val second = fixture.restore(fixture.second)
            assertNull(result(second).visualMarkEditor)
            act(second) { second.openDocumentEditor() }
            assertTrue(checkNotNull(editor(second).pageAnnotations).isEmpty())
            assertEquals(expected, fixture.readDraft())
            act(second) { second.closeDocumentEditor() }
            assertNull(result(second).visualMarkEditor)
            assertEquals(expected, fixture.readDraft())

            val reopened = fixture.restore(fixture.first)
            assertEquals(expected.source, editor(reopened).source)
            assertEquals(expected.annotations, editor(reopened).pageAnnotations)
        }
    }

    @Test(timeout = 30_000)
    fun secondPageDraftRestoresItsPageAndThumbnailWithoutSavedPageSelection() = runBlocking {
        withFixture { fixture ->
            val viewModel = fixture.restore(fixture.first, selectedPageIndex = 1)
            act(viewModel) { viewModel.openDocumentEditor() }
            val expected = draft(fixture.first, pageIndex = 1)
            act(viewModel) { viewModel.updateDocumentAnnotations(expected.annotations) }
            assertEquals(expected, fixture.readDraft())

            val reopened = fixture.restore(fixture.first, selectedPageIndex = null)
            assertSecondPageDraftRestored(reopened, expected)
        }
    }

    @Test(timeout = 30_000)
    fun retryingMissingPreviewPreservesUnsavedAnnotationsAndOriginalCache() = runBlocking {
        withFixture { fixture ->
            val parent = fixture.first
            val viewModel = fixture.restore(parent, selectedPageIndex = 1)
            act(viewModel) { viewModel.openDocumentEditor() }
            val expected = draft(parent, pageIndex = 1)
            act(viewModel) { viewModel.updateDocumentAnnotations(expected.annotations) }
            assertEquals(expected, fixture.readDraft())
            val originals = withContext(Dispatchers.IO) {
                (parent.sourcePages + parent.pages + parent.pdf).associateWith(File::readBytes)
            }
            val previewPage = parent.pages[1]
            val reopened = try {
                withContext(Dispatchers.IO) {
                    previewPage.writeBytes("Unreadable preview fixture".toByteArray(Charsets.UTF_8))
                    assertNull(fixture.storage.loadThumbnail(previewPage))
                }
                fixture.restore(parent, selectedPageIndex = 1)
            } finally {
                withContext(Dispatchers.IO) { previewPage.writeBytes(originals.getValue(previewPage)) }
            }
            val missingPreview = result(reopened)
            val pendingEditor = editor(reopened)
            assertEquals(parent.baseName, missingPreview.scan.cached.baseName)
            assertEquals(parent.entryId, missingPreview.scan.cached.entryId)
            assertEquals(1, missingPreview.selectedPageIndex)
            assertNull(missingPreview.thumbnail)
            assertFalse(missingPreview.pagePreviewLoading)
            assertEquals(expected.source, pendingEditor.source)
            assertEquals(expected.annotations, pendingEditor.pageAnnotations)
            assertNull(pendingEditor.pageAspectRatio)
            assertEquals(expected, fixture.readDraft())
            val filesBefore = withContext(Dispatchers.IO) {
                fixture.application.cacheDir.walkTopDown().filter(File::isFile).toSet()
            }

            act(reopened) { reopened.switchDocumentEditorPage(missingPreview.selectedPageIndex) }

            val restored = result(reopened)
            val restoredEditor = editor(reopened)
            assertEquals(missingPreview.scan.cached, restored.scan.cached)
            assertEquals(pendingEditor.copy(pageAspectRatio = restoredEditor.pageAspectRatio), restoredEditor)
            assertEquals(0.8f, checkNotNull(restoredEditor.pageAspectRatio), 0.0001f)
            assertFalse(restored.pagePreviewLoading)
            assertSecondPageDraftRestored(reopened, expected)
            assertEquals(expected, fixture.readDraft())
            assertEquals(parent.baseName, fixture.settings.activeResultCacheId())
            withContext(Dispatchers.IO) {
                assertEquals("Retry must not create derived files", filesBefore,
                    fixture.application.cacheDir.walkTopDown().filter(File::isFile).toSet())
                originals.forEach { (file, bytes) -> assertArrayEquals(file.name, bytes, file.readBytes()) }
                assertEquals(parent.entryId, checkNotNull(fixture.storage.openCachedScan(parent.baseName)).entryId)
            }
        }
    }

    @Test(timeout = 30_000)
    fun staleOtherDocumentMarkRequestCannotHideSecondPageDraft() = runBlocking {
        withFixture { fixture ->
            val viewModel = fixture.restore(fixture.first, selectedPageIndex = 1)
            act(viewModel) { viewModel.openDocumentEditor() }
            val expected = draft(fixture.first, pageIndex = 1)
            act(viewModel) { viewModel.updateDocumentAnnotations(expected.annotations) }
            assertEquals(expected, fixture.readDraft())

            lateinit var pendingMark: VisualMarkScanSavedState
            val reopened = fixture.restore(fixture.first, selectedPageIndex = null) { handle ->
                val staleSource = MarkEditorSource(fixture.second.baseName, checkNotNull(fixture.second.entryId), 0)
                pendingMark = VisualMarkScanSavedState(handle)
                assertTrue(pendingMark.save(staleSource))
                assertTrue(pendingMark.markLaunched(staleSource))
                assertEquals(staleSource, pendingMark.activeSource())
            }

            assertSecondPageDraftRestored(reopened, expected)
            assertEquals(expected, fixture.readDraft())
            withContext(Dispatchers.Main) { assertNull(pendingMark.activeSource()) }
        }
    }

    @Test(timeout = 30_000)
    fun missingOcrPayloadCannotHideSecondPageDraft() = runBlocking {
        withFixture { fixture ->
            val viewModel = fixture.restore(fixture.first, selectedPageIndex = 1)
            act(viewModel) { viewModel.openDocumentEditor() }
            val expected = draft(fixture.first, pageIndex = 1)
            act(viewModel) { viewModel.updateDocumentAnnotations(expected.annotations) }
            assertEquals(expected, fixture.readDraft())

            lateinit var pendingText: DocumentTextExportSavedState
            val reopened = fixture.restore(fixture.first, selectedPageIndex = null) { handle ->
                val request = DocumentActionRequest(
                    fixture.first.baseName, checkNotNull(fixture.first.entryId), 0, DocumentAction.ExtractText, 1L,
                )
                val textRoot = File(fixture.application.cacheDir, "text-export")
                pendingText = DocumentTextExportSavedState(handle, textRoot)
                assertTrue(pendingText.saveLaunch(request, DocumentActionOutput.Text("OCR fixture payload", false)))
                assertEquals(request, checkNotNull(pendingText.pendingExport()).request)
                withContext(Dispatchers.IO) {
                    val payload = checkNotNull(textRoot.listFiles()).single()
                    check(payload.canonicalFile.parentFile == textRoot.canonicalFile)
                    assertTrue(payload.isFile)
                    assertTrue(payload.delete())
                }
                assertEquals(request, pendingText.activeRequest())
                assertNull(pendingText.pendingExport())
            }

            assertSecondPageDraftRestored(reopened, expected)
            assertNull(result(reopened).documentActionState)
            assertEquals(expected, fixture.readDraft())
            withContext(Dispatchers.Main) { assertNull(pendingText.activeRequest()) }
        }
    }

    @Test(timeout = 60_000)
    fun applyingCreatesACopyAndClearsOnlyItsMatchingDraft() = runBlocking {
        for (retainOtherDraft in listOf(false, true)) {
            withFixture { fixture ->
                val parent = fixture.first
                val originals = (parent.sourcePages + parent.pages + parent.pdf).associateWith(File::readBytes)
                val viewModel = fixture.restore(parent)
                act(viewModel) { viewModel.openDocumentEditor() }
                val expected = draft(parent)
                act(viewModel) { viewModel.updateDocumentAnnotations(expected.annotations) }
                assertEquals(expected, fixture.readDraft())
                val retained = if (retainOtherDraft) draft(fixture.second) else null
                if (retained != null) {
                    withContext(Dispatchers.IO) { fixture.drafts.save(retained) }
                }

                act(viewModel) { viewModel.applyVisualMark() }

                val state = result(viewModel)
                val edited = state.scan.cached
                assertNotEquals(parent.baseName, edited.baseName)
                assertNotEquals(parent.entryId, edited.entryId)
                assertEquals(parent.baseName, edited.parentCacheId)
                assertEquals(parent.entryId, edited.parentEntryId)
                assertEquals(parent.pages.size, edited.pages.size)
                assertTrue(edited.pdf.isFile)
                assertFalse(fixture.storage.isProvisionalCacheEntry(edited))
                assertNull(state.visualMarkEditor)
                assertEquals(edited.baseName, fixture.settings.activeResultCacheId())
                assertEquals(retained, fixture.readDraft())
                assertArrayEquals(parent.pages[1].readBytes(), edited.pages[1].readBytes())
                originals.forEach { (file, bytes) -> assertArrayEquals(file.name, bytes, file.readBytes()) }
                assertEquals(parent.entryId, checkNotNull(fixture.storage.openCachedScan(parent.baseName)).entryId)
                val thumbnail = checkNotNull(state.thumbnail)
                val center = thumbnail.getPixel(thumbnail.width / 2, thumbnail.height / 2)
                assertTrue("Applied copy must contain the red ink", Color.red(center) > Color.green(center) + 100)
            }
        }
    }

    @Test(timeout = 60_000)
    fun newScanIsShownBeforeItsAutomaticSaveFinishes() = runBlocking {
        withFixture { fixture ->
            val viewModel = fixture.restore(fixture.first)
            withContext(Dispatchers.Main) {
                viewModel.saveSettings(viewModel.currentSettings().copy(savePdf = true)) { assertTrue(it) }
            }
            withTimeout(10_000) { viewModel.settings.first { it.savePdf } }
            val states = mutableListOf<ScreenState>()
            val observer = launch(Dispatchers.Main.immediate) { viewModel.state.collect(states::add) }
            withContext(Dispatchers.Main) {
                assertTrue(viewModel.processScan(listOf(Uri.fromFile(fixture.first.pages[1]))))
            }
            val saved = withTimeout(40_000) {
                viewModel.state.first {
                    it is ScreenState.Result && it.scan.cached.baseName != fixture.first.baseName &&
                        it.scan.savedPdf != null && !it.outputSaveInProgress
                } as ScreenState.Result
            }
            observer.cancel()
            try {
                assertTrue(
                    "The document must be visible while it is still being saved",
                    states.any { it is ScreenState.Result && it.outputSaveInProgress && it.scan.savedPdf == null },
                )
                assertTrue(states.any { it is ScreenState.Processing && it.preview != null })
                assertNull(fixture.settings.pendingAutomaticSave())
            } finally {
                fixture.deleteSavedPdf(saved.scan.cached)
            }
        }
    }

    @Test(timeout = 60_000)
    fun automaticSaveInterruptedByProcessDeathFinishesOnTheNextStart() = runBlocking {
        withFixture { fixture ->
            for (shown in listOf(fixture.second, fixture.first)) {
                val target = fixture.first
                fixture.settings.rememberAutomaticSave(
                    PendingAutomaticSave(target.baseName, checkNotNull(target.entryId), SaveNowTarget.Pdf),
                )
                fixture.restore(shown)
                try {
                    withTimeout(20_000) {
                        while (fixture.settings.pendingAutomaticSave() != null) delay(50)
                    }
                    val saved = withContext(Dispatchers.IO) { fixture.storage.openSavedScan(target.baseName) }
                    assertNotNull("Shown: ${shown.baseName}", saved?.savedPdf)
                } finally {
                    fixture.deleteSavedPdf(target)
                }
            }
        }
    }

    private fun draft(cached: CachedScan, pageIndex: Int = 0) = AnnotationDraft(
        MarkEditorSource(cached.baseName, checkNotNull(cached.entryId), pageIndex),
        listOf(
            PageAnnotation.Ink(listOf(AnnotationPoint(0.2f, 0.5f), AnnotationPoint(0.8f, 0.5f)), Color.RED, 0.04f),
            PageAnnotation.Text("Žluťoučký kůň", 0.1f, 0.15f, 0.06f, Color.BLACK),
        ),
    )

    private fun result(viewModel: ScanViewModel): ScreenState.Result =
        checkNotNull(viewModel.state.value as? ScreenState.Result)

    private fun editor(viewModel: ScanViewModel): VisualMarkEditorState =
        checkNotNull(result(viewModel).visualMarkEditor).also { assertFalse("Editor is still busy", it.busy) }

    private fun assertSecondPageDraftRestored(viewModel: ScanViewModel, expected: AnnotationDraft) {
        val state = result(viewModel)
        assertEquals(1, state.selectedPageIndex)
        assertEquals(expected.source, editor(viewModel).source)
        assertEquals(expected.annotations, editor(viewModel).pageAnnotations)
        val thumbnail = checkNotNull(state.thumbnail)
        val center = thumbnail.getPixel(thumbnail.width / 2, thumbnail.height / 2)
        assertTrue("Restored thumbnail must show the blue second page", Color.blue(center) > Color.red(center) + 150)
        assertTrue("Restored thumbnail must not show the white first page", Color.blue(center) > Color.green(center) + 150)
    }

    private suspend fun act(viewModel: ScanViewModel, action: () -> Unit) {
        val scope = checkNotNull(viewModel.viewModelScope.coroutineContext[Job])
        val existing = withContext(Dispatchers.Main) { scope.children.toSet().also { action() } }
        // Await spawned saves and apply cleanup without joining the ViewModel's permanent collectors.
        withTimeout(10_000) {
            while (true) {
                val pending = withContext(Dispatchers.Main) { scope.children.filter { it !in existing }.toList() }
                if (pending.isEmpty()) break
                pending.forEach { it.join() }
            }
        }
    }

    private class Fixture(
        val application: Application,
        val storage: ScanStorage,
        val settings: SettingsStore,
        val first: CachedScan,
        val second: CachedScan,
    ) {
        val drafts = AnnotationDraftStore(File(application.filesDir.canonicalFile, "document-editor"))
        @Volatile var checkpointRead: ((String?) -> Unit)? = null
        private var store: ViewModelStore? = null
        private var scopeJob: Job? = null

        suspend fun restore(
            cached: CachedScan,
            selectedPageIndex: Int? = 0,
            prepare: suspend (SavedStateHandle) -> Unit = {},
        ): ScanViewModel {
            clear()
            withContext(Dispatchers.IO) {
                assertEquals(AuthorityMutationResult.Applied,
                    settings.saveActiveResult(cached.baseName, settings.authoritySnapshot().owner))
            }
            val handle = SavedStateHandle(mapOf(
                "screen_route" to "result",
                "screen_route_cache_id" to cached.baseName,
                "safe_share_active" to true,
            ))
            if (selectedPageIndex != null) handle["result_page_index"] = selectedPageIndex
            else assertNull(handle.get<Int>("result_page_index"))
            withContext(Dispatchers.Main) { prepare(handle) }
            val viewModel = withContext(Dispatchers.Main) {
                val currentStore = ViewModelStore().also { store = it }
                val factory = object : ViewModelProvider.Factory {
                    override fun <T : ViewModel> create(modelClass: Class<T>): T =
                        checkNotNull(modelClass.cast(ScanViewModel(application, handle).also {
                            scopeJob = it.viewModelScope.coroutineContext[Job]
                        }))
                }
                ViewModelProvider(currentStore, factory)[ScanViewModel::class.java]
            }
            val state = withTimeout(5_000) {
                viewModel.state.first { it !is ScreenState.Processing || it.canNavigateBack }
            }
            assertTrue("Expected a restored Result, got $state", state is ScreenState.Result)
            withContext(Dispatchers.Main) { }
            return viewModel
        }

        suspend fun deleteSavedPdf(cached: CachedScan) {
            clear()
            withContext(Dispatchers.IO) {
                storage.deleteDurableOutputs(
                    OutputDeleteRequest(cached.baseName, cached.entryId, RecentDeleteTarget.Pdf),
                    deleteRecentCache = false,
                )
            }
        }

        suspend fun readDraft(): AnnotationDraft? = withContext(Dispatchers.IO) { drafts.load() }

        suspend fun clear() {
            withContext(Dispatchers.Main) { store?.clear(); store = null }
            withTimeout(10_000) { scopeJob?.join() }
            scopeJob = null
        }
    }

    private suspend fun withFixture(test: suspend (Fixture) -> Unit) {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        check(base.packageName == "com.majkeylab.scanit.internal")
        assumeTrue("Requires an internal app without persisted grants", base.contentResolver.persistedUriPermissions.isEmpty())
        val root = Files.createTempDirectory(base.filesDir.toPath(), "document-editor-vm-").toFile()
        var fixture: Fixture? = null
        try {
            val application = object : Application() {
                init { attachBaseContext(base) }
                override fun getApplicationContext(): Context = this
                override fun getCacheDir(): File = root
                override fun getFilesDir(): File = root
                override fun getNoBackupFilesDir(): File = root
                override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                    val preferences = base.getSharedPreferences("${root.name}_$name", mode)
                    return object : SharedPreferences by preferences {
                        override fun getString(key: String?, defValue: String?): String? {
                            val value = preferences.getString(key, defValue)
                            if (key == "active_result_checkpoint") {
                                fixture?.checkpointRead?.invoke(decodeActiveResultCheckpoint(value))
                            }
                            return value
                        }
                    }
                }
            }
            val pages = listOf(Color.WHITE, Color.BLUE).mapIndexed { index, color ->
                File(root, "source-$index.jpg").also { file ->
                    val bitmap = Bitmap.createBitmap(160, 200, Bitmap.Config.ARGB_8888)
                    try {
                        bitmap.eraseColor(color)
                        file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
                    } finally {
                        bitmap.recycle()
                    }
                }
            }
            val storage = ScanStorage(application)
            val settings = SettingsStore(application)
            settings.save(settings.load().copy(savePdf = false, saveImages = false))
            val first = storage.activateProvisionalCacheEntry(
                storage.cacheScan(pages.map(Uri::fromFile), googleScannerAppearanceSettings(), PdfSizeTarget.Original).cached,
            )
            val second = storage.activateProvisionalCacheEntry(
                storage.cacheScan(listOf(Uri.fromFile(pages[0])), googleScannerAppearanceSettings(), PdfSizeTarget.Original).cached,
            )
            val created = Fixture(application, storage, settings, first, second)
            fixture = created
            test(created)
        } finally {
            fixture?.clear()
            check(root.canonicalFile.parentFile == base.filesDir.canonicalFile)
            check(base.deleteSharedPreferences("${root.name}_settings"))
            assertTrue(deleteTreeWithoutFollowingLinks(root))
        }
    }
}
