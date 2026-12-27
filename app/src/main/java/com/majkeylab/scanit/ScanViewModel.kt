package com.majkeylab.scanit

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.DocumentsContract
import androidx.annotation.MainThread
import androidx.core.net.toFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val SCANNER_STAGE_KEY = "scanner_launch_stage"
private const val ROUTE_KEY = "screen_route"
private const val ROUTE_CACHE_ID_KEY = "screen_route_cache_id"
private const val ROUTE_SCANNER = "scanner"
private const val ROUTE_RECENT = "recent"
private const val ROUTE_RESULT = "result"
private const val ROUTE_FAILURE = "failure"
private const val RESULT_PAGE_INDEX_KEY = "result_page_index"
private const val PAGE_SELECTION_ENTRY_KEY = "page_selection_entry"
private const val OUTPUT_CHANGE_GENERATION_KEY = "output_change_generation"
private const val OUTPUT_TREE_ACTIVE_KEY = "output_tree_active"
private const val OUTPUT_TREE_PENDING_KEY = "output_tree_pending"
private const val OUTPUT_TREE_SELECTION_REQUEST_KEY = "output_tree_selection_request"
private const val OUTPUT_TREE_SELECTION_URI_KEY = "output_tree_selection_uri"
private const val OUTPUT_TREE_SELECTION_FLAGS_KEY = "output_tree_selection_flags"
private const val SAFE_SHARE_ACTIVE_KEY = "safe_share_active"
private const val DOCUMENT_TEXT_EXPORT_ACTIVE_KEY = "document_text_export_active"
private const val DOCUMENT_TEXT_EXPORT_BYTES_KEY = "document_text_export_bytes"
private const val DOCUMENT_TEXT_EXPORT_TRUNCATED_KEY = "document_text_export_truncated"
private const val DOCUMENT_TEXT_EXPORT_FILE_KEY = "document_text_export_file"
private const val DOCUMENT_TEXT_EXPORT_SELECTION_URI_KEY = "document_text_export_selection_uri"
private const val DOCUMENT_TEXT_EXPORT_SELECTION_FLAGS_KEY = "document_text_export_selection_flags"
internal const val VISUAL_MARK_SCAN_SOURCE_KEY = "visual_mark_scan_source"
internal const val VISUAL_MARK_SCAN_LAUNCHED_KEY = "visual_mark_scan_launched"
private const val DOCUMENT_TEXT_EXPORT_FILE_NAME = ".pending-text-export"
private const val RESULT_PREVIEW_SIZE = 1024
internal const val MAX_RESULT_PREVIEW_SIZE = 4096
private const val PAGE_THUMBNAIL_SIZE = 256
internal const val PDF_TREE_FLAGS =
    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

internal enum class OutputTreeCallbackDisposition {
    Accepted,
    DefiniteStale,
}

internal class OutputTreeSavedState(private val handle: SavedStateHandle) {
    fun activeRequest(): OutputChangeRequest? {
        val active = decodeOutputTreePickerRequest(handle[OUTPUT_TREE_ACTIVE_KEY]) ?: return null
        val pendingValue = handle.get<String>(OUTPUT_TREE_PENDING_KEY)
        val selectionPresent =
            handle.get<String>(OUTPUT_TREE_SELECTION_REQUEST_KEY) != null ||
                handle.get<String>(OUTPUT_TREE_SELECTION_URI_KEY) != null ||
                handle.get<Int>(OUTPUT_TREE_SELECTION_FLAGS_KEY) != null
        if (pendingValue != null) {
            if (selectionPresent || decodeOutputTreePickerRequest(pendingValue) != active) return null
        } else if (selectionPresent && decodedSelection(active) == null) {
            return null
        }
        return active
    }

    fun pendingLaunch(): OutputChangeRequest? {
        val active = activeRequest() ?: return null
        return decodeOutputTreePickerRequest(handle[OUTPUT_TREE_PENDING_KEY])
            ?.takeIf { it == active }
    }

    fun pendingSelection(): OutputTreeSelection? {
        val active = activeRequest() ?: return null
        if (pendingLaunch() != null) return null
        return decodedSelection(active)
    }

    fun saveLaunch(request: OutputChangeRequest): Boolean {
        if (activeRequest() != null) return false
        if (
            request.kind != OutputChangeKind.PdfLocation &&
            request.kind !is OutputChangeKind.ImageLocation
        ) {
            return false
        }
        val encoded = encodeOutputTreePickerRequest(request)
        handle[OUTPUT_TREE_ACTIVE_KEY] = encoded
        handle[OUTPUT_TREE_PENDING_KEY] = encoded
        clearSelection()
        return true
    }

    fun claimLaunch(request: OutputChangeRequest): Boolean {
        if (activeRequest() != request || pendingLaunch() != request) return false
        handle[OUTPUT_TREE_PENDING_KEY] = null
        return true
    }

    fun saveSelection(selection: OutputTreeSelection): Boolean {
        if (activeRequest() != selection.request || pendingLaunch() != null) return false
        handle[OUTPUT_TREE_SELECTION_REQUEST_KEY] =
            encodeOutputTreePickerRequest(selection.request)
        handle[OUTPUT_TREE_SELECTION_URI_KEY] = selection.uri
        handle[OUTPUT_TREE_SELECTION_FLAGS_KEY] = selection.grantFlags
        return true
    }

    fun consumeSelection(request: OutputChangeRequest): OutputTreeSelection? {
        val selection = pendingSelection()?.takeIf { it.request == request } ?: return null
        clear(request)
        return selection
    }

    fun clear(request: OutputChangeRequest): Boolean {
        if (activeRequest() != request) return false
        clearAll()
        return true
    }

    fun clearAll() {
        handle[OUTPUT_TREE_ACTIVE_KEY] = null
        handle[OUTPUT_TREE_PENDING_KEY] = null
        clearSelection()
    }

    private fun clearSelection() {
        handle[OUTPUT_TREE_SELECTION_REQUEST_KEY] = null
        handle[OUTPUT_TREE_SELECTION_URI_KEY] = null
        handle[OUTPUT_TREE_SELECTION_FLAGS_KEY] = null
    }

    private fun decodedSelection(active: OutputChangeRequest): OutputTreeSelection? {
        val request = decodeOutputTreePickerRequest(
            handle[OUTPUT_TREE_SELECTION_REQUEST_KEY],
        ) ?: return null
        val uri = handle.get<String>(OUTPUT_TREE_SELECTION_URI_KEY) ?: return null
        val flags = handle.get<Int>(OUTPUT_TREE_SELECTION_FLAGS_KEY) ?: return null
        return try {
            OutputTreeSelection(request, uri, flags).takeIf { request == active }
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

internal data class PendingDocumentTextExport(
    val request: DocumentActionRequest,
    val output: DocumentActionOutput.Text,
)

internal data class DocumentTextExportSelection(
    val request: DocumentActionRequest,
    val uri: String,
    val grantFlags: Int,
) {
    init {
        require(request.action == DocumentAction.ExtractText) { "Text export action is invalid" }
        require(isContentUri(uri)) { "Text export URI is invalid" }
        require(grantFlags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0) {
            "Text export write grant is missing"
        }
    }
}

internal class DocumentTextExportSavedState(
    private val handle: SavedStateHandle,
    root: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val root = root.canonicalFile
    private var stagingToken: UUID? = null
    private val callbackGate = ScannerCallbackGate()

    fun activeRequest(): DocumentActionRequest? {
        val request = decodeDocumentActionRequest(handle[DOCUMENT_TEXT_EXPORT_ACTIVE_KEY]) ?: return null
        val bytes = handle.get<Long>(DOCUMENT_TEXT_EXPORT_BYTES_KEY) ?: return null
        if (request.action != DocumentAction.ExtractText ||
            bytes !in 1..MAX_DOCUMENT_TEXT_CHARACTERS.toLong() * 4L ||
            handle.get<Boolean>(DOCUMENT_TEXT_EXPORT_TRUNCATED_KEY) == null
        ) return null
        val selectionUri = handle.get<String>(DOCUMENT_TEXT_EXPORT_SELECTION_URI_KEY)
        val selectionFlags = handle.get<Int>(DOCUMENT_TEXT_EXPORT_SELECTION_FLAGS_KEY)
        if ((selectionUri == null) != (selectionFlags == null)) return null
        return request
    }

    @MainThread
    suspend fun pendingExport(): PendingDocumentTextExport? {
        val request = activeRequest() ?: return null
        val expectedBytes = handle.get<Long>(DOCUMENT_TEXT_EXPORT_BYTES_KEY) ?: return null
        val truncated = handle.get<Boolean>(DOCUMENT_TEXT_EXPORT_TRUNCATED_KEY) ?: return null
        val stagedFile = stagedFile() ?: return null
        val bytes = try {
            withContext(ioDispatcher) {
                if (!safeStagedFile(stagedFile) || !stagedFile.isFile || stagedFile.length() != expectedBytes) {
                    return@withContext null
                }
                stagedFile.readBytes()
            } ?: return null
        } catch (_: IOException) {
            return null
        }
        if (activeRequest() != request || stagedFile() != stagedFile || bytes.size.toLong() != expectedBytes) return null
        val text = bytes.toString(Charsets.UTF_8)
        if (text.isEmpty() || text.length > MAX_DOCUMENT_TEXT_CHARACTERS ||
            !text.toByteArray(Charsets.UTF_8).contentEquals(bytes)
        ) return null
        return PendingDocumentTextExport(
            request,
            DocumentActionOutput.Text(
                text,
                truncated = truncated,
            ),
        )
    }

    @MainThread
    suspend fun saveLaunch(request: DocumentActionRequest, output: DocumentActionOutput.Text): Boolean {
        if (activeRequest() != null || request.action != DocumentAction.ExtractText ||
            output.value.isEmpty() || output.value.length > MAX_DOCUMENT_TEXT_CHARACTERS
        ) return false
        val bytes = output.value.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty() || bytes.size.toLong() > MAX_DOCUMENT_TEXT_CHARACTERS.toLong() * 4L) {
            return false
        }
        val token = UUID.randomUUID()
        stagingToken = token
        val stagedFile = File(root, "$DOCUMENT_TEXT_EXPORT_FILE_NAME-$token")
        var created = false
        var committed = false
        return try {
            val written = withContext(ioDispatcher) {
                if (!safeStagedFile(stagedFile)) return@withContext false
                if (!root.isDirectory && !root.mkdir() && !root.isDirectory) return@withContext false
                if (!stagedFile.createNewFile()) return@withContext false
                created = true
                scanCacheOutput(stagedFile).use { target ->
                    target.write(bytes)
                    target.fd.sync()
                }
                stagedFile.length() == bytes.size.toLong()
            }
            if (!written || stagingToken != token || activeRequest() != null) return false
            handle[DOCUMENT_TEXT_EXPORT_ACTIVE_KEY] = encodeDocumentActionRequest(request)
            handle[DOCUMENT_TEXT_EXPORT_BYTES_KEY] = bytes.size.toLong()
            handle[DOCUMENT_TEXT_EXPORT_TRUNCATED_KEY] = output.truncated
            handle[DOCUMENT_TEXT_EXPORT_FILE_KEY] = stagedFile.name
            clearSelection()
            committed = true
            true
        } catch (_: IOException) {
            false
        } finally {
            if (stagingToken == token) stagingToken = null
            if (!committed && created) {
                withContext(NonCancellable + ioDispatcher) { stagedFile.delete() }
            }
        }
    }

    fun submitResult(
        request: DocumentActionRequest,
        callback: () -> DocumentTextExportDisposition,
    ): DocumentTextExportDisposition {
        var disposition = DocumentTextExportDisposition.Accepted
        if (activeRequest() != request || !callbackGate.submit {
                disposition = if (activeRequest() == request) callback() else DocumentTextExportDisposition.DefiniteStale
            }
        ) return DocumentTextExportDisposition.DefiniteStale
        return disposition
    }

    fun completeRestore(deliver: Boolean) {
        callbackGate.complete(deliver)
    }

    fun saveSelection(selection: DocumentTextExportSelection): Boolean {
        if (activeRequest() != selection.request || pendingSelection() != null) return false
        handle[DOCUMENT_TEXT_EXPORT_SELECTION_URI_KEY] = selection.uri
        handle[DOCUMENT_TEXT_EXPORT_SELECTION_FLAGS_KEY] = selection.grantFlags
        return true
    }

    fun pendingSelection(): DocumentTextExportSelection? {
        val request = activeRequest() ?: return null
        val uri = handle.get<String>(DOCUMENT_TEXT_EXPORT_SELECTION_URI_KEY) ?: return null
        val flags = handle.get<Int>(DOCUMENT_TEXT_EXPORT_SELECTION_FLAGS_KEY) ?: return null
        return try {
            DocumentTextExportSelection(request, uri, flags)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun clear(request: DocumentActionRequest): Boolean {
        if (activeRequest() != request) return false
        clearAll()
        return true
    }

    fun clearAll() {
        stagingToken = null
        val stagedFile = stagedFile()
        handle[DOCUMENT_TEXT_EXPORT_ACTIVE_KEY] = null
        handle[DOCUMENT_TEXT_EXPORT_BYTES_KEY] = null
        handle[DOCUMENT_TEXT_EXPORT_TRUNCATED_KEY] = null
        handle[DOCUMENT_TEXT_EXPORT_FILE_KEY] = null
        clearSelection()
        if (stagedFile != null && safeStagedFile(stagedFile)) stagedFile.delete()
    }

    private fun clearSelection() {
        handle[DOCUMENT_TEXT_EXPORT_SELECTION_URI_KEY] = null
        handle[DOCUMENT_TEXT_EXPORT_SELECTION_FLAGS_KEY] = null
    }

    private fun stagedFile(): File? {
        val name = handle.get<String>(DOCUMENT_TEXT_EXPORT_FILE_KEY) ?: DOCUMENT_TEXT_EXPORT_FILE_NAME
        if (name != DOCUMENT_TEXT_EXPORT_FILE_NAME &&
            (!name.startsWith("$DOCUMENT_TEXT_EXPORT_FILE_NAME-") ||
                !isCanonicalUuid(name.removePrefix("$DOCUMENT_TEXT_EXPORT_FILE_NAME-")))
        ) return null
        return File(root, name)
    }

    private fun safeStagedFile(stagedFile: File): Boolean =
        root.canonicalFile == root && stagedFile.parentFile == root && stagedFile.canonicalFile == stagedFile
}

internal class VisualMarkScanSavedState(private val handle: SavedStateHandle) {
    fun activeSource(): MarkEditorSource? = decodeMarkEditorSource(handle[VISUAL_MARK_SCAN_SOURCE_KEY])

    fun preparingSource(): MarkEditorSource? =
        activeSource()?.takeIf { handle.get<Boolean>(VISUAL_MARK_SCAN_LAUNCHED_KEY) == false }

    fun shouldRestoreResult(authoritative: CachedScan?): Boolean {
        val source = activeSource() ?: return false
        val savedCacheId = handle.get<String>(ROUTE_CACHE_ID_KEY)
        if (handle.get<String>(ROUTE_KEY) != ROUTE_RESULT || savedCacheId != source.cacheId ||
            authoritative == null || authoritative.pages.isEmpty()
        ) return false
        return source.isCurrent(
            authoritative.baseName,
            authoritative.entryId,
            restoredResultPageIndex(
                savedCacheId,
                authoritative.baseName,
                handle.get<Int>(RESULT_PAGE_INDEX_KEY),
                authoritative.pages.size,
            ),
        )
    }

    fun markLaunched(source: MarkEditorSource): Boolean {
        if (preparingSource() != source) return false
        handle[VISUAL_MARK_SCAN_LAUNCHED_KEY] = true
        return true
    }

    fun save(source: MarkEditorSource): Boolean {
        if (activeSource() != null || source.pageIndex !in 0 until MAX_SCAN_PAGES) return false
        handle[VISUAL_MARK_SCAN_SOURCE_KEY] = encodeMarkEditorSource(source)
        handle[VISUAL_MARK_SCAN_LAUNCHED_KEY] = false
        return true
    }

    fun clear(source: MarkEditorSource): Boolean {
        if (activeSource() != source) return false
        clearAll()
        return true
    }

    fun clearAll() {
        handle[VISUAL_MARK_SCAN_SOURCE_KEY] = null
        handle[VISUAL_MARK_SCAN_LAUNCHED_KEY] = null
    }
}

private fun encodeMarkEditorSource(source: MarkEditorSource): String =
    listOf(source.cacheId, source.entryId, source.pageIndex.toString()).joinToString("\t")

private fun decodeMarkEditorSource(value: String?): MarkEditorSource? {
    if (value == null || value.length > 512) return null
    val parts = value.split('\t')
    if (parts.size != 3) return null
    val page = parts[2].toIntOrNull()?.takeIf { it in 0 until MAX_SCAN_PAGES } ?: return null
    return try {
        MarkEditorSource(parts[0], parts[1], page)
    } catch (_: IllegalArgumentException) {
        null
    }
}

internal suspend fun <T> runOutputTreeAttempt(
    validate: () -> Unit,
    acquireGrant: () -> Unit,
    replace: suspend () -> T,
    reconcile: () -> Unit,
): T =
    withContext(Dispatchers.IO) {
        var operationFailure: Throwable? = null
        try {
            currentCoroutineContext().ensureActive()
            validate()
            currentCoroutineContext().ensureActive()
            acquireGrant()
            currentCoroutineContext().ensureActive()
            replace()
        } catch (failure: Throwable) {
            operationFailure = failure
            throw failure
        } finally {
            try {
                withContext(NonCancellable + Dispatchers.IO) { reconcile() }
            } catch (reconciliationFailure: Throwable) {
                if (operationFailure == null) throw reconciliationFailure
                if (operationFailure !== reconciliationFailure) {
                    operationFailure.addSuppressed(reconciliationFailure)
                }
            }
        }
    }

internal fun pdfSizeTargetWarning(result: ScanPdfBuildResult): UiMessage {
    require(!result.targetMet && result.bytes > 0L) { "PDF warning requires an unmet target" }
    return requireNotNull(pdfSizeTargetWarning(result.target, result.bytes)) {
        "PDF warning requires an exceeded size target"
    }
}

internal fun settingsSaveAllowed(state: ScreenState): Boolean =
    (state as? ScreenState.Result)?.resultActionsBlocked != true

internal suspend fun <T> withCheckpointHandoff(mutex: Mutex, operation: suspend () -> T): T =
    mutex.withLock {
        currentCoroutineContext().ensureActive()
        // A durable mutation must hand its owner back before cancellation is observed.
        withContext(NonCancellable) { operation() }
    }

internal suspend fun <T : Any> withPreviewHandoff(
    load: suspend () -> T?,
    recycle: (T) -> Unit,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    handoff: (T?) -> Boolean = { true },
): T? {
    // Keep ownership outside IO: cancellation can discard its return value.
    var pending: T? = null
    try {
        withContext(ioDispatcher) { pending = load() }
        currentCoroutineContext().ensureActive()
        return if (handoff(pending)) pending.also { pending = null } else null
    } finally {
        pending?.let(recycle)
    }
}

internal fun ocrScriptChangeInvalidatesAction(
    previous: OcrScript,
    current: OcrScript,
    request: DocumentActionRequest?,
    state: ScreenState.Result,
): Boolean =
    previous != current && request != null && request.action != DocumentAction.DetectCodes &&
        state.documentActionState != null &&
        state.documentActionState !is DocumentActionState.Exporting

internal fun shareCleanupRefreshAllowed(state: ScreenState): Boolean =
    when (state) {
        is ScreenState.Result -> !state.resultActionsBlocked
        is ScreenState.Recent -> !state.deletionInProgress
        else -> true
    }

internal fun refreshResultAfterShareCleanup(
    snapshot: ScreenState.Result,
    latest: ScreenState,
    refreshed: SavedScan?,
    routeIsCurrent: Boolean,
): ScreenState.Result? {
    if (!routeIsCurrent || latest !== snapshot || !shareCleanupRefreshAllowed(snapshot) ||
        refreshed == null || refreshed.cached.baseName != snapshot.scan.cached.baseName ||
        refreshed.cached.entryId != snapshot.scan.cached.entryId
    ) return null
    return snapshot.copy(
        scan = refreshed.copy(warnings = snapshot.scan.warnings),
        documentActionState =
            snapshot.documentActionState.takeIf { refreshed.cached == snapshot.scan.cached },
    )
}

internal fun <T> withPdfGrantChange(operation: () -> T): T {
    val result = tryStorageTransaction { operation() to Unit }
        ?: throw IOException("PDF destination cleanup is still in progress")
    return result.first
}

internal fun scannerPreparationMayResume(
    navigationInitialized: Boolean,
    route: String?,
): Boolean = navigationInitialized && route == ROUTE_SCANNER

internal enum class ScannerLaunchStage {
    Idle,
    Preparing,
    Launched,
}

internal class ScannerLaunchGate(
    initialStage: ScannerLaunchStage = ScannerLaunchStage.Idle,
) {
    var stage: ScannerLaunchStage = initialStage
        private set

    private var generation = 0L

    fun begin(processing: Boolean): Long? {
        if (processing || stage != ScannerLaunchStage.Idle) {
            return null
        }
        stage = ScannerLaunchStage.Preparing
        return nextGeneration()
    }

    fun resumePreparing(processing: Boolean): Long? {
        if (processing || stage != ScannerLaunchStage.Preparing) {
            return null
        }
        return nextGeneration()
    }

    fun isPreparing(requestGeneration: Long): Boolean =
        requestGeneration == generation && stage == ScannerLaunchStage.Preparing

    fun markLaunched(requestGeneration: Long): Boolean {
        if (!isPreparing(requestGeneration)) {
            return false
        }
        stage = ScannerLaunchStage.Launched
        return true
    }

    fun fail(requestGeneration: Long): Boolean {
        if (requestGeneration != generation || stage == ScannerLaunchStage.Idle) {
            return false
        }
        reset()
        return true
    }

    fun complete() {
        if (stage != ScannerLaunchStage.Idle) {
            reset()
        }
    }

    private fun reset() {
        stage = ScannerLaunchStage.Idle
        nextGeneration()
    }

    private fun nextGeneration(): Long {
        check(generation < Long.MAX_VALUE) { "Scanner request generation exhausted" }
        generation += 1L
        return generation
    }
}

internal data class RecentAction(
    val cacheId: String,
    val entryId: String?,
    val generation: Long,
)

internal class RecentActionGate {
    private var generation = 0L

    fun begin(cacheId: String, entryId: String?): RecentAction =
        RecentAction(cacheId, entryId, nextGeneration())

    fun invalidate() {
        nextGeneration()
    }

    fun isCurrent(action: RecentAction, identities: Iterable<Pair<String, String?>>): Boolean =
        action.generation == generation &&
            identities.any { (cacheId, entryId) ->
                cacheId == action.cacheId && entryId == action.entryId
            }

    fun claim(action: RecentAction, identities: Iterable<Pair<String, String?>>): Boolean {
        if (!isCurrent(action, identities)) return false
        invalidate()
        return true
    }

    private fun nextGeneration(): Long {
        check(generation < Long.MAX_VALUE) { "Recent action generation exhausted" }
        generation += 1L
        return generation
    }
}

internal data class RecentDeletion(
    val cacheId: String,
    val generation: Long,
)

internal class RecentDeletionGate {
    private var generation = 0L
    private var current: RecentDeletion? = null

    fun begin(cacheId: String): RecentDeletion {
        val deletion = RecentDeletion(cacheId, nextGeneration())
        current = deletion
        return deletion
    }

    fun isCurrent(deletion: RecentDeletion): Boolean = current == deletion

    fun complete(deletion: RecentDeletion) {
        if (current == deletion) {
            current = null
        }
    }

    fun invalidateCurrent() {
        current = null
    }

    private fun nextGeneration(): Long {
        check(generation < Long.MAX_VALUE) { "Recent deletion generation exhausted" }
        generation += 1L
        return generation
    }
}

internal class RouteMutationGate {
    private var generation = 0L

    val currentGeneration: Long
        get() = generation

    fun begin(): Long = nextGeneration()

    fun isCurrent(requestGeneration: Long): Boolean = requestGeneration == generation

    private fun nextGeneration(): Long {
        check(generation < Long.MAX_VALUE) { "Route mutation generation exhausted" }
        generation += 1L
        return generation
    }
}

private enum class CheckpointMutationResult {
    Applied,
    Failed,
    Stale,
}

private data class CheckpointReadResult(
    val mutation: CheckpointMutationResult,
    val checkpoint: ActiveResultCheckpoint? = null,
    val authoritativeWasProvisional: Boolean = false,
    val authoritative: CachedScan? = null,
)

internal class ActiveResultCleanupException(cause: Exception) :
    IOException("Active result was cleared but provisional cleanup failed", cause)

internal fun clearActiveResultAndReconcileProvisionals(
    clearCheckpoint: () -> AuthorityMutationResult,
    reconcileProvisionals: () -> Unit,
): AuthorityMutationResult =
    withActiveResultAuthority {
        val cleared = clearCheckpoint()
        if (cleared != AuthorityMutationResult.Applied) {
            return@withActiveResultAuthority cleared
        }
        try {
            reconcileProvisionals()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            throw ActiveResultCleanupException(failure)
        }
        AuthorityMutationResult.Applied
    }

internal fun keepCheckpointAfterRestoreFailure(authoritativeWasProvisional: Boolean): Boolean =
    authoritativeWasProvisional

internal fun checkpointRestoreSettings(
    current: AppSettings,
    authoritative: CachedScan?,
    provisional: Boolean,
): AppSettings {
    if (!provisional || authoritative?.restoreAppearanceSettings == false) return current
    val cached = checkNotNull(authoritative)
    return current.copy(
        appearance = checkNotNull(cached.appearanceSettings),
        pdfSizeTarget = cached.pdfSizeTarget,
    )
}

// Different windows can both observe a pending export before either finishes it.
private val automaticSaveMutex = Mutex()

private data class OutputSaveResult(
    val scan: SavedScan?,
    val successful: Set<SavedOutputKind>,
    val warnings: List<UiMessage>,
)

private data class PreparedInitialScan(
    val settings: AppSettings,
    val build: CachedScanBuild,
    val thumbnail: Bitmap?,
)

private fun DocumentActionOutput.WhiteboardPreview.recycle() {
    if (!before.isRecycled) before.recycle()
    if (!after.isRecycled) after.recycle()
}

private fun DocumentActionState?.recycleWhiteboardPreview() {
    ((this as? DocumentActionState.Completed)?.output as? DocumentActionOutput.WhiteboardPreview)
        ?.recycle()
}

private data class OwnedOcrSnapshot(
    val cacheId: String,
    val entryId: String,
    val script: OcrScript,
    val snapshot: DocumentOcrSnapshot,
)

internal enum class OcrSnapshotInvalidation {
    RouteMutation,
    ResultMutation,
    Cancellation,
    Replacement,
    Cleared,
}

internal class OcrSnapshotOwner {
    private var generation = 0L
    private var active: OwnedOcrSnapshot? = null

    fun begin(): Long {
        invalidate(OcrSnapshotInvalidation.Replacement)
        return generation
    }

    fun publish(
        requestGeneration: Long,
        cacheId: String,
        entryId: String,
        script: OcrScript,
        snapshot: DocumentOcrSnapshot,
    ): Boolean {
        if (requestGeneration != generation) return false
        active = OwnedOcrSnapshot(cacheId, entryId, script, snapshot)
        return true
    }

    fun current(cacheId: String, entryId: String, script: OcrScript): DocumentOcrSnapshot? =
        active
            ?.takeIf { it.cacheId == cacheId && it.entryId == entryId && it.script == script }
            ?.snapshot

    fun invalidate(reason: OcrSnapshotInvalidation) {
        active = null
        check(generation < Long.MAX_VALUE) { "OCR snapshot generation exhausted after $reason" }
        generation += 1L
    }
}

internal fun automaticOutputTarget(settings: AppSettings): SaveNowTarget? =
    when {
        settings.savePdf && settings.saveImages -> SaveNowTarget.Both
        settings.savePdf -> SaveNowTarget.Pdf
        settings.saveImages -> SaveNowTarget.Images
        else -> null
    }

internal class ScannerCallbackGate {
    private var complete = false
    private var deliver = false
    private var pending: (() -> Unit)? = null

    fun submit(callback: () -> Unit): Boolean {
        if (!complete) {
            if (pending != null) return false
            pending = callback
            return true
        }
        if (!deliver) return false
        callback()
        return true
    }

    fun complete(deliver: Boolean) {
        check(!complete) { "Scanner callback bootstrap is already complete" }
        complete = true
        this.deliver = deliver
        val callback = pending
        pending = null
        if (deliver) callback?.invoke()
    }
}

private enum class ResultActivation {
    Applied,
    Rejected,
    Stale,
}

internal fun initialScreenState(route: RestoredRoute?): ScreenState =
    when (route) {
        null ->
            ScreenState.Processing(
                UiMessage(R.string.starting_scanit),
                canNavigateBack = false,
            )
        RestoredRoute.Scanner -> ScreenState.Ready
        RestoredRoute.Recent -> ScreenState.Recent(emptyList())
        RestoredRoute.Result ->
            ScreenState.Processing(
                UiMessage(R.string.opening_document),
                canNavigateBack = false,
            )
    }

internal class ScanViewModel(
    application: Application,
    private val savedStateHandle: SavedStateHandle,
) : AndroidViewModel(application) {
    private val settingsStore = SettingsStore(application)
    private val savedRoute = savedStateHandle.get<String>(ROUTE_KEY)
    private val savedCacheId = savedStateHandle.get<String>(ROUTE_CACHE_ID_KEY)
    private val restoredSafeShareActive = savedStateHandle.remove<Boolean>(SAFE_SHARE_ACTIVE_KEY) == true
    private val storage = ScanStorage(application, recognizeWords = ::recognizeWords)
    private val pageTextRecognizer = PageTextRecognizer()
    private val documentActionProcessor = DocumentActionProcessor(application, pageTextRecognizer)
    private val safeShareAnalyzer = SafeShareAnalyzer(application)
    private val markTemplateStore = MarkTemplateStore(application)
    private val annotationDraftStore = AnnotationDraftStore(File(application.filesDir.canonicalFile, "document-editor"))
    private val annotationDraftMutex = Mutex()
    private var annotationDraftJob: Job? = null
    private val scannerLaunchGate =
        ScannerLaunchGate(
            ScannerLaunchStage.entries.firstOrNull {
                it.name == savedStateHandle.get<String>(SCANNER_STAGE_KEY)
            } ?: ScannerLaunchStage.Idle,
        )
    private val scannerCallbackGate = ScannerCallbackGate()
    private val recentActionGate = RecentActionGate()
    private val recentDeletionGate = RecentDeletionGate()
    private val resultSaveGate = ResultSaveGate()
    private val outputTreeSavedState = OutputTreeSavedState(savedStateHandle)
    private val restoredOutputTreeRequest = outputTreeSavedState.activeRequest()
    private val restoredOutputChangeGeneration =
        maxOf(
            savedStateHandle.get<Long>(OUTPUT_CHANGE_GENERATION_KEY) ?: 0L,
            restoredOutputTreeRequest?.generation ?: 0L,
        )
    private val outputChangeGate =
        OutputChangeGate(restoredOutputChangeGeneration, restoredOutputTreeRequest)
    private val outputTreePickerGate =
        OutputTreePickerGate(outputTreeSavedState.pendingLaunch())
    private val documentTextExportSavedState =
        DocumentTextExportSavedState(savedStateHandle, File(application.cacheDir, "text-export"))
    private val visualMarkScanSavedState = VisualMarkScanSavedState(savedStateHandle)
    private val visualMarkScannerCallbackGate = ScannerCallbackGate()
    private val resultImageShareGate = RecentActionGate()
    private val routeMutationGate = RouteMutationGate()
    private val shareRefreshGate = DirtyRefreshGate()
    private val routeMutationMutex = Mutex()
    private val mutableState = MutableStateFlow(initialScreenState(null))
    private val mutableScannerRequest = MutableStateFlow<Long?>(null)
    private val mutableOutputTreePickerRequest = MutableStateFlow<OutputChangeRequest?>(null)
    private val mutableSettings = MutableStateFlow(settingsStore.load())
    private var processingJob: Job? = null
    private var recentJob: Job? = null
    private var cacheRefreshJob: Job? = null
    private var outputSaveJob: Job? = null
    private var outputChangeJob: Job? = null
    private var documentActionJob: Job? = null
    private var documentActionGeneration =
        documentTextExportSavedState.activeRequest()?.generation ?: 0L
    private var activeDocumentActionRequest: DocumentActionRequest? = null
    private var activeSafeShareRequest: SafeShareRequest? = null
    private var activeCleanWhiteboardRequest: CleanWhiteboardRequest? = null
    private val ocrSnapshotOwner = OcrSnapshotOwner()
    private var documentTextExportWriteStarted = false
    private var cleanWhiteboardApplyJob: Job? = null
    private var pageEditJob: Job? = null
    private var unconfirmedPageCopy: CachedScan? = null
    private var visualMarkTemplateJob: Job? = null
    private var visualMarkApplyJob: Job? = null
    private var visualMarkScanSource: MarkEditorSource? = visualMarkScanSavedState.activeSource()
    private var resultPreviewJob: Job? = null
    private var recentScans: List<RecentScan> = emptyList()
    private var navigationInitialized = false
    private var navigationBootstrapComplete = false
    private var activeResultAuthorityKnown = false
    private var activeResultOwner: ActiveResultOwner? = null

    val state: StateFlow<ScreenState> = mutableState.asStateFlow()
    val scannerRequest: StateFlow<Long?> = mutableScannerRequest.asStateFlow()
    val outputTreePickerRequest: StateFlow<OutputChangeRequest?> =
        mutableOutputTreePickerRequest.asStateFlow()
    val settings: StateFlow<AppSettings> = mutableSettings.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                retryPendingPdfTreeGrant()
            } catch (_: IOException) {
                // The single pending grant remains recorded for the next retry.
            } catch (_: RuntimeException) {
                // The single pending grant remains recorded for the next retry.
            }
        }
        restoreNavigation()
    }

    fun currentSettings(): AppSettings = mutableSettings.value

    private fun currentResolvedOcrScript(): OcrScript =
        getApplication<Application>().resolveAppOcrScript(mutableSettings.value.ocrScript)

    fun requestPdfLocationChange() {
        beginOutputTreePicker(OutputChangeKind.PdfLocation)
    }

    fun requestImageLocationChange() {
        beginOutputTreePicker(OutputChangeKind.ImageLocation)
    }

    fun claimOutputTreePicker(request: OutputChangeRequest): Boolean {
        val current = mutableState.value as? ScreenState.Result ?: return false
        val entryId = current.scan.cached.entryId ?: return false
        if (!outputChangeGate.isCurrent(request, current.scan.cached.baseName, entryId) ||
            outputTreePickerGate.pending != request ||
            !outputTreeSavedState.claimLaunch(request) ||
            !outputTreePickerGate.claim(request)
        ) {
            return false
        }
        mutableOutputTreePickerRequest.value = null
        return true
    }

    fun outputTreePickerCancelled(
        request: OutputChangeRequest,
    ): OutputTreeCallbackDisposition {
        if (outputChangeGate.active != request ||
            outputTreeSavedState.activeRequest() != request ||
            outputTreeSavedState.pendingSelection() != null
        ) {
            return OutputTreeCallbackDisposition.DefiniteStale
        }
        finishOutputChange(request)
        return OutputTreeCallbackDisposition.Accepted
    }

    fun outputTreePickerSelected(
        request: OutputChangeRequest,
        treeUri: Uri,
        grantFlags: Int,
    ): OutputTreeCallbackDisposition {
        if (outputChangeGate.active != request ||
            outputTreeSavedState.activeRequest() != request ||
            outputTreeSavedState.pendingSelection() != null
        ) {
            return OutputTreeCallbackDisposition.DefiniteStale
        }
        val selection =
            try {
                OutputTreeSelection(request, treeUri.toString(), grantFlags)
            } catch (_: IllegalArgumentException) {
                null
            }
        if (selection == null || !outputTreeSavedState.saveSelection(selection)) {
            finishOutputChange(request)
            return OutputTreeCallbackDisposition.Accepted
        }
        mutableOutputTreePickerRequest.value = null
        resumePendingOutputTreeSelection()
        return OutputTreeCallbackDisposition.Accepted
    }

    fun changeCurrentImageSize(
        preset: ImageSizePreset,
        customMaxDimension: Int? = null,
    ) {
        val current = mutableState.value as? ScreenState.Result ?: return
        val options = imageExportOptionsForChange(current.scan) ?: return
        val kind =
            try {
                OutputChangeKind.ImageSize(preset, customMaxDimension)
            } catch (_: IllegalArgumentException) {
                return
            }
        runImageOutputChange(
            current,
            kind,
            options.copy(sizePreset = preset, customMaxDimension = customMaxDimension),
        )
    }

    fun changeCurrentImageFormat(format: ImageExportFormat) {
        val current = mutableState.value as? ScreenState.Result ?: return
        val options = imageExportOptionsForChange(current.scan) ?: return
        runImageOutputChange(
            current,
            OutputChangeKind.ImageFormat(format),
            options.copy(format = format),
        )
    }

    fun renameCurrentPdf(value: String) {
        val current = mutableState.value as? ScreenState.Result ?: return
        val baseName = normalizeOutputBaseName(value) ?: return
        runOutputChange(current, OutputChangeKind.PdfName(baseName)) {
            storage.renamePdfOutput(current.scan.cached, baseName)
        }
    }

    fun renameCurrentImages(value: String) {
        val current = mutableState.value as? ScreenState.Result ?: return
        val baseName = normalizeOutputBaseName(value) ?: return
        runOutputChange(current, OutputChangeKind.ImageName(baseName)) {
            val operationContext = currentCoroutineContext()
            storage.renameImageOutputs(
                current.scan.cached,
                baseName,
                isCancelled = { !operationContext.isActive },
            )
        }
    }

    fun acknowledgeUnknownOutputCreate(acknowledgement: UnknownOutputCreateAcknowledgement) {
        val current = mutableState.value as? ScreenState.Result ?: return
        val entryId = current.scan.cached.entryId ?: return
        val request =
            outputChangeGate.begin(
                current.scan.cached.baseName,
                entryId,
                OutputChangeKind.UnknownOutputCreate(acknowledgement.operationId),
            ) ?: return
        if (
            current.resultActionsBlocked ||
            !unknownOutputAcknowledgementMatches(current.scan, acknowledgement, request)
        ) {
            outputChangeGate.complete(request)
            return
        }
        clearOcrSnapshot(OcrSnapshotInvalidation.ResultMutation)
        persistOutputGeneration()
        mutableState.value = current.copy(outputChangeInProgress = true)
        outputChangeJob =
            viewModelScope.launch {
                try {
                    val refreshed =
                        withContext(Dispatchers.IO) {
                            val result =
                                storage.acknowledgeUnknownOutputCreate(
                                    current.scan.cached,
                                    acknowledgement,
                                )
                            if (!unknownOutputAcknowledgementRefreshAllowed(result)) {
                                throw IOException("Output acknowledgement was not applied")
                            }
                            storage.openSavedScan(request.cacheId)
                                ?: throw IOException("Acknowledged output metadata is unavailable")
                        }
                    publishOutputChangeResult(request, refreshed, emptyList())
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    publishOutputChangeFailure(request, recoverOutputChangeScan(request))
                } finally {
                    finishOutputChange(request)
                }
            }
    }

    fun beginResultImageShare(): RecentAction? {
        val current = mutableState.value as? ScreenState.Result ?: return null
        val entryId = current.scan.cached.entryId ?: return null
        if (current.resultActionsBlocked || current.scan.cached.pages.isEmpty()) return null
        val action = resultImageShareGate.begin(current.scan.cached.baseName, entryId)
        mutableState.value = current.copy(imageSharePreparationInProgress = true)
        return action
    }

    suspend fun prepareResultImageShare(action: RecentAction): PreparedResultImageShare? =
        (mutableState.value as? ScreenState.Result)?.let { current ->
            if (!isResultImageShareCurrent(action, current)) return@let null
            withContext(Dispatchers.IO) {
                val operationContext = currentCoroutineContext()
                val mode = resultImageShareMode(current.scan)
                val copies =
                    when (mode) {
                        ResultImageShareMode.PrivateCopies ->
                            prepareImageShareCopies(
                                getApplication<Application>(),
                                current.scan,
                                isCancelled = { !operationContext.isActive },
                            )
                        ResultImageShareMode.CachedPages -> null
                        ResultImageShareMode.Unavailable -> return@withContext null
                    }
                PreparedResultImageShare(current.scan, copies)
            }
        }

    fun claimResultImageShare(action: RecentAction): Boolean {
        val current = mutableState.value as? ScreenState.Result ?: return false
        if (
            !resultImageShareGate.claim(
                action,
                listOf(current.scan.cached.baseName to current.scan.cached.entryId),
            )
        ) {
            return false
        }
        mutableState.value = current.copy(imageSharePreparationInProgress = false)
        return true
    }

    fun resultImageShareFailed(action: RecentAction) {
        val current = mutableState.value as? ScreenState.Result ?: return
        if (!isResultImageShareCurrent(action, current)) return
        resultImageShareGate.invalidate()
        mutableState.value = current.copy(imageSharePreparationInProgress = false)
    }

    private fun beginOutputTreePicker(kind: OutputChangeKind) {
        val current = mutableState.value as? ScreenState.Result ?: return
        val entryId = current.scan.cached.entryId ?: return
        if (current.resultActionsBlocked || !current.scan.outputMetadataValid) return
        val request = outputChangeGate.begin(current.scan.cached.baseName, entryId, kind) ?: return
        if (!outputTreePickerGate.offer(request)) {
            outputChangeGate.complete(request)
            return
        }
        if (!outputTreeSavedState.saveLaunch(request)) {
            outputTreePickerGate.clear()
            outputChangeGate.complete(request)
            return
        }
        persistOutputGeneration()
        mutableState.value = current.copy(outputChangeInProgress = true)
        mutableOutputTreePickerRequest.value = request
    }

    private fun runImageOutputChange(
        current: ScreenState.Result,
        kind: OutputChangeKind,
        options: ImageExportOptions,
    ) {
        runOutputChange(current, kind) {
            val operationContext = currentCoroutineContext()
            storage.replaceImageOutputs(
                current.scan.cached,
                options,
                isCancelled = { !operationContext.isActive },
            )
        }
    }

    private fun runOutputChange(
        current: ScreenState.Result,
        kind: OutputChangeKind,
        operation: suspend () -> OutputReplacementResult,
    ) {
        val entryId = current.scan.cached.entryId ?: return
        if (current.resultActionsBlocked || !current.scan.outputMetadataValid) return
        val request =
            outputChangeGate.begin(current.scan.cached.baseName, entryId, kind) ?: return
        persistOutputGeneration()
        mutableState.value = current.copy(outputChangeInProgress = true)
        startOutputReplacement(request, operation)
    }

    private fun startOutputReplacement(
        request: OutputChangeRequest,
        operation: suspend () -> OutputReplacementResult,
    ) {
        clearOcrSnapshot(OcrSnapshotInvalidation.Replacement)
        outputChangeJob =
            viewModelScope.launch {
                try {
                    val result = withContext(Dispatchers.IO) { operation() }
                    publishOutputChangeResult(request, result.scan, result.warnings)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    publishOutputChangeFailure(request, recoverOutputChangeScan(request))
                } finally {
                    finishOutputChange(request)
                }
            }
    }

    private fun resumePendingOutputTreeSelection() {
        val selection = outputTreeSavedState.pendingSelection() ?: return
        val request = selection.request
        val current = mutableState.value as? ScreenState.Result ?: return
        if (!outputChangeGate.isCurrent(
                request,
                current.scan.cached.baseName,
                current.scan.cached.entryId,
            )
        ) {
            invalidateOutputChange()
            return
        }
        val consumed = outputTreeSavedState.consumeSelection(request) ?: return
        outputTreePickerGate.clear()
        startOutputTreeReplacement(current, consumed)
    }

    private fun startOutputTreeReplacement(
        current: ScreenState.Result,
        selection: OutputTreeSelection,
    ) {
        val request = selection.request
        clearOcrSnapshot(OcrSnapshotInvalidation.Replacement)
        outputChangeJob =
            viewModelScope.launch {
                try {
                    val treeUri = Uri.parse(selection.uri)
                    val result =
                        runOutputTreeAttempt(
                            validate = { requireCanonicalOutputTreeUri(treeUri) },
                            acquireGrant = {
                                getApplication<Application>().contentResolver
                                    .takePersistableUriPermission(
                                        treeUri,
                                        selection.grantFlags,
                                    )
                            },
                            replace = {
                                val operationContext = currentCoroutineContext()
                                when (val kind = request.kind) {
                                    OutputChangeKind.PdfLocation ->
                                        storage.replacePdfOutput(current.scan.cached, selection.uri)
                                    OutputChangeKind.ImageLocation ->
                                        storage.relocateImageOutputs(
                                            current.scan.cached,
                                            selection.uri,
                                            isCancelled = { !operationContext.isActive },
                                        )
                                    else ->
                                        throw IllegalArgumentException(
                                            "Output request is not a tree change",
                                        )
                                }
                            },
                            reconcile = ::reconcilePdfTreeGrantsAfterOutputChange,
                        )
                    publishOutputChangeResult(request, result.scan, result.warnings)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    publishOutputChangeFailure(request, recoverOutputChangeScan(request))
                } finally {
                    finishOutputChange(request)
                }
            }
    }

    private suspend fun recoverOutputChangeScan(request: OutputChangeRequest): SavedScan? =
        try {
            withContext(Dispatchers.IO) { storage.openSavedScan(request.cacheId) }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        }

    private fun publishOutputChangeResult(
        request: OutputChangeRequest,
        refreshed: SavedScan?,
        warnings: List<UiMessage>,
    ) {
        val current = mutableState.value as? ScreenState.Result ?: return
        if (!outputChangeGate.isCurrent(
                request,
                current.scan.cached.baseName,
                current.scan.cached.entryId,
            )
        ) {
            return
        }
        val exact = matchingOutputChangeScan(refreshed, request) ?: return
        mutableState.value =
            current.copy(
                scan =
                    exact.copy(
                        warnings =
                            (current.scan.warnings + exact.warnings + warnings).distinct(),
                    ),
            )
        refreshRecentCache(request.cacheId)
    }

    private fun publishOutputChangeFailure(
        request: OutputChangeRequest,
        recovered: SavedScan? = null,
    ) {
        val current = mutableState.value as? ScreenState.Result ?: return
        if (!outputChangeGate.isCurrent(
                request,
                current.scan.cached.baseName,
                current.scan.cached.entryId,
            )
        ) {
            return
        }
        val scan = replacementFailurePublication(current.scan, recovered, request) ?: return
        mutableState.value =
            current.copy(
                scan =
                    scan.copy(
                        warnings =
                            (current.scan.warnings +
                                scan.warnings +
                                UiMessage(R.string.state_update_failed))
                                .distinct(),
                    ),
            )
    }

    private fun finishOutputChange(request: OutputChangeRequest) {
        if (outputChangeGate.active != request) return
        outputChangeGate.complete(request)
        outputTreePickerGate.clear()
        outputTreeSavedState.clear(request)
        mutableOutputTreePickerRequest.value = null
        persistOutputGeneration()
        outputChangeJob = null
        val current = mutableState.value as? ScreenState.Result ?: return
        mutableState.value = current.copy(outputChangeInProgress = false)
    }

    private fun persistOutputGeneration() {
        savedStateHandle[OUTPUT_CHANGE_GENERATION_KEY] = outputChangeGate.currentGeneration
    }

    private fun invalidateOutputChange() {
        outputChangeJob?.cancel()
        outputChangeJob = null
        outputChangeGate.invalidate()
        outputTreePickerGate.clear()
        outputTreeSavedState.clearAll()
        mutableOutputTreePickerRequest.value = null
        persistOutputGeneration()
        val current = mutableState.value as? ScreenState.Result ?: return
        if (current.outputChangeInProgress) {
            mutableState.value = current.copy(outputChangeInProgress = false)
        }
    }

    private fun isResultImageShareCurrent(
        action: RecentAction,
        current: ScreenState.Result,
    ): Boolean =
        resultImageShareGate.isCurrent(
            action,
            listOf(current.scan.cached.baseName to current.scan.cached.entryId),
        )

    fun refreshAfterShareCleanup() {
        if (mutableState.value !is ScreenState.Result && mutableState.value !is ScreenState.Recent) {
            return
        }
        if (!shareRefreshGate.request()) return
        viewModelScope.launch {
            while (shareRefreshGate.consume()) {
                val snapshot = mutableState.first(::shareCleanupRefreshAllowed)
                val generation = routeMutationGate.currentGeneration
                when (snapshot) {
                    is ScreenState.Result -> {
                        val cacheId = snapshot.scan.cached.baseName
                        val saved =
                            try {
                                withContext(Dispatchers.IO) { storage.openSavedScan(cacheId) }
                            } catch (cancellation: CancellationException) {
                                throw cancellation
                            } catch (_: Exception) {
                                null
                            }
                        routeMutationMutex.withLock {
                            val latest = mutableState.value
                            val current = routeMutationGate.isCurrent(generation)
                            if (!current || latest !== snapshot) {
                                shareRefreshGate.request()
                                return@withLock
                            }
                            val refreshed =
                                refreshResultAfterShareCleanup(snapshot, latest, saved, current)
                                    ?: return@withLock
                            if (refreshed.scan.cached != snapshot.scan.cached) {
                                invalidateDocumentAction(OcrSnapshotInvalidation.ResultMutation)
                            }
                            mutableState.value = refreshed
                            refreshRecentCache(cacheId)
                        }
                    }
                    is ScreenState.Recent -> {
                        val scans = loadRecentScans()
                        routeMutationMutex.withLock {
                            if (!routeMutationGate.isCurrent(generation) || mutableState.value !== snapshot) {
                                shareRefreshGate.request()
                            } else if (scans != null) {
                                recentScans = scans
                                mutableState.value = snapshot.copy(scans = scans)
                            }
                        }
                    }
                    else -> Unit
                }
            }
        }
    }

    fun localizeDefaultEmailSubject(
        targetDefault: String,
        supportedDefaults: Set<String>,
    ) {
        val current = mutableSettings.value
        val localized =
            localizedDefaultEmailSubject(current.emailSubject, targetDefault, supportedDefaults)
        if (localized != current.emailSubject) {
            settingsStore.saveEmailSubject(localized)
            mutableSettings.value = mutableSettings.value.copy(emailSubject = localized)
        }
    }

    private val settingsSaveMutex = Mutex()

    fun saveSettings(settings: AppSettings, onComplete: (Boolean) -> Unit) {
        viewModelScope.launch {
            val saved = settingsSaveMutex.withLock {
                saveSettingsNow(settings)
            }
            onComplete(saved)
        }
    }

    private suspend fun saveSettingsNow(settings: AppSettings): Boolean {
        if (!settingsSaveAllowed(mutableState.value) || !activeResultAuthorityKnown) return false
        val owner = activeResultOwner ?: return false
        val normalized =
            settings.copy(
                albumName = normalizeAlbumName(settings.albumName),
                pdfTreeUri = mutableSettings.value.pdfTreeUri,
            )
        val saved =
            try {
                withContext(Dispatchers.IO) { settingsStore.trySave(normalized, owner) }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: IOException) {
                return false
            } catch (_: RuntimeException) {
                return false
            }
        if (!settingsSaveApplied(saved)) return false
        if (activeResultOwner != owner) return false
        val previousScript = currentResolvedOcrScript()
        mutableSettings.value = normalized
        val current = mutableState.value as? ScreenState.Result
        if (
            current != null &&
                ocrScriptChangeInvalidatesAction(
                    previousScript,
                    currentResolvedOcrScript(),
                    activeDocumentActionRequest,
                    current,
                )
        ) {
            invalidateDocumentAction(OcrSnapshotInvalidation.Replacement)
            mutableState.value =
                current.copy(
                    documentActionState =
                        DocumentActionState.Failed(UiMessage(R.string.document_action_failed)),
                )
        }
        return true
    }

    fun setPdfTreeUri(
        uri: Uri,
        grantedFlags: Int,
        onComplete: (Result<UiMessage?>) -> Unit,
    ) {
        changePdfTreeUri(uri.toString(), onComplete) { accepted ->
            retryPendingPdfTreeGrantOrThrow()
            require(uri.scheme == "content" && DocumentsContract.isTreeUri(uri)) {
                "PDF destination must be a document tree URI"
            }
            require(grantedFlags == PDF_TREE_FLAGS) {
                "PDF destination must grant persisted read/write access"
            }
            val resolver = getApplication<Application>().contentResolver
            val oldUri = canonicalPdfTreeUri(settingsStore)
            val newUri = uri.toString()
            if (oldUri == newUri) {
                resolver.takePersistableUriPermission(uri, PDF_TREE_FLAGS)
                accepted()
                return@changePdfTreeUri null
            }
            settingsStore.savePdfTreeUris(current = oldUri, pending = newUri)
            resolver.takePersistableUriPermission(uri, PDF_TREE_FLAGS)
            settingsStore.savePdfTreeUris(current = newUri, pending = oldUri)
            accepted()
            retryPendingPdfTreeGrant()
        }
    }

    fun clearPdfTreeUri(onComplete: (Result<UiMessage?>) -> Unit) {
        changePdfTreeUri(null, onComplete) { accepted ->
            retryPendingPdfTreeGrantOrThrow()
            val oldUri = canonicalPdfTreeUri(settingsStore)
            if (oldUri != null) settingsStore.savePdfTreeUris(current = null, pending = oldUri)
            accepted()
            if (oldUri == null) null else retryPendingPdfTreeGrant()
        }
    }

    private fun changePdfTreeUri(
        destination: String?,
        onComplete: (Result<UiMessage?>) -> Unit,
        operation: (() -> Unit) -> UiMessage?,
    ) {
        viewModelScope.launch {
            val result = withCheckpointHandoff(settingsSaveMutex) {
                var accepted = false
                val outcome: Result<UiMessage?> =
                    try {
                        withContext(Dispatchers.IO) {
                            Result.success(withPdfGrantChange { operation { accepted = true } })
                        }
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (failure: Exception) {
                        Result.failure(failure)
                    } finally {
                        if (accepted) {
                            mutableSettings.value = mutableSettings.value.copy(pdfTreeUri = destination)
                        }
                    }
                outcome
            }
            currentCoroutineContext().ensureActive()
            onComplete(result)
        }
    }

    fun beginScannerLaunch() {
        if (!navigationBootstrapComplete) return
        if (cleanWhiteboardApplyJob?.isActive == true) return
        if (processingJob?.isActive == true) return
        if ((mutableState.value as? ScreenState.Recent)?.deletionInProgress == true) return
        completeScannerLaunch()
        val generation = beginRouteMutation()
        recentJob =
            viewModelScope.launch {
                clearCheckpointAndPublish(generation) {
                    publishScannerRequest()
                }
            }
    }

    fun resumeScannerPreparation() {
        if (!navigationBootstrapComplete) return
        if (!scannerPreparationMayResume(navigationInitialized, savedStateHandle[ROUTE_KEY])) {
            return
        }
        val request =
            scannerLaunchGate.resumePreparing(processingJob?.isActive == true) ?: return
        persistScannerStage()
        mutableState.value =
            ScreenState.Processing(
                UiMessage(R.string.opening_scanner),
                canNavigateBack = true,
            )
        mutableScannerRequest.value = request
    }

    fun claimScannerRequest(requestGeneration: Long): Boolean {
        if (mutableScannerRequest.value != requestGeneration) return false
        mutableScannerRequest.value = null
        return true
    }

    fun isScannerLaunchCurrent(requestGeneration: Long): Boolean =
        scannerLaunchGate.isPreparing(requestGeneration)

    fun scannerLaunched(requestGeneration: Long) {
        if (scannerLaunchGate.markLaunched(requestGeneration)) {
            persistScannerStage()
        }
    }

    fun scannerLaunchFailed(requestGeneration: Long, message: UiMessage) {
        scannerCallbackGate.submit {
            if (cleanWhiteboardApplyJob?.isActive == true) return@submit
            if (scannerLaunchGate.fail(requestGeneration)) {
                persistScannerStage()
                val generation = beginRouteMutation()
                recentJob =
                    viewModelScope.launch {
                        clearCheckpointAndPublish(generation) {
                            persistRoute(ROUTE_FAILURE)
                            mutableState.value = ScreenState.Failure(message)
                        }
                    }
            }
        }
    }

    fun scannerCancelled() {
        scannerCallbackGate.submit(::handleScannerCancelled)
    }

    private fun handleScannerCancelled() {
        completeScannerLaunch()
        if (processingJob?.isActive != true) {
            refreshRecentScreen()
        }
    }

    fun scannerResultFailed(message: UiMessage) {
        scannerCallbackGate.submit { handleScannerResultFailed(message) }
    }

    private fun handleScannerResultFailed(message: UiMessage) {
        if (cleanWhiteboardApplyJob?.isActive == true) return
        completeScannerLaunch()
        if (processingJob?.isActive != true) {
            val generation = beginRouteMutation()
            recentJob =
                viewModelScope.launch {
                    clearCheckpointAndPublish(generation) {
                        persistRoute(ROUTE_FAILURE)
                        mutableState.value = ScreenState.Failure(message)
                    }
                }
        }
    }

    fun processScan(pageUris: List<Uri>): Boolean {
        val pages = pageUris.toList()
        var accepted = true
        if (!scannerCallbackGate.submit { accepted = processScanNow(pages) }) return false
        return accepted
    }

    fun canImportDocuments(): Boolean =
        navigationBootstrapComplete && processingJob?.isActive != true &&
            when (val current = mutableState.value) {
                is ScreenState.Recent -> !current.deletionInProgress
                is ScreenState.Failure -> true
                else -> false
            }

    fun importDocuments(uris: List<Uri>, action: DocumentImportAction): Boolean {
        val current = mutableState.value
        if (current is ScreenState.Result && current.resultActionsBlocked ||
            current is ScreenState.Recent && current.deletionInProgress
        ) return false
        val pages = uris.toList()
        var accepted = true
        if (!scannerCallbackGate.submit { accepted = processScanNow(pages, action) }) return false
        return accepted
    }

    private fun processScanNow(
        pageUris: List<Uri>,
        importAction: DocumentImportAction? = null,
    ): Boolean {
        if (cleanWhiteboardApplyJob?.isActive == true) return false
        completeScannerLaunch()
        if (!isAcceptedScanPageCount(pageUris.size)) {
            handleScannerResultFailed(
                if (importAction == null) UiMessage(R.string.scanner_result_error)
                else UiMessage(R.string.file_import_page_limit, listOf(MAX_SCAN_PAGES)),
            )
            return false
        }
        if (processingJob?.isActive == true) {
            mutableState.value =
                ScreenState.Processing(
                    UiMessage(R.string.saving_document),
                    canNavigateBack = false,
                )
            return false
        }

        val generation = beginRouteMutation()
        mutableState.value =
            ScreenState.Processing(
                UiMessage(if (importAction == null) R.string.saving_document else R.string.opening_file),
                canNavigateBack = false,
            )
        processingJob =
            viewModelScope.launch {
                var cached: CachedScan? = null
                var authorityCommitted = false
                var retainedResult: ScreenState.Result? = null
                var pendingThumbnail: Bitmap? = null
                try {
                    val prepared =
                        checkNotNull(
                            withPreviewHandoff(
                                load = {
                                    val settings = currentSettings()
                                    val operation = currentCoroutineContext()
                                    val cacheBuild =
                                        if (importAction == null) storage.cacheScannerResult(
                                            pageUris = pageUris,
                                            appearanceSettings = googleScannerAppearanceSettings(),
                                            pdfSizeTarget = settings.pdfSizeTarget,
                                            detectOrientations = ::detectPageOrientations,
                                        ) else withImportedDocumentPages(
                                            getApplication(), pageUris, importAction,
                                        ) { importedPages ->
                                            showProcessingPreview(importedPages.first().toFile())
                                            storage.cacheStagedScan(
                                                importedPages.map(Uri::toFile), googleScannerAppearanceSettings(),
                                                settings.pdfSizeTarget,
                                                // Opened files get their text when an edited copy is saved.
                                                recognizeText =
                                                    importAction == DocumentImportAction.ImagesToPdf,
                                                isCancelled = { !operation.isActive },
                                            )
                                        }
                                    val cachedScan = cacheBuild.cached
                                    cached = cachedScan
                                    currentCoroutineContext().ensureActive()
                                    PreparedInitialScan(
                                        settings = if (importAction == null) settings else settings.copy(
                                            saveImages = importAction.saveTarget == SaveNowTarget.Images,
                                            savePdf = importAction.saveTarget == SaveNowTarget.Pdf,
                                        ),
                                        build = cacheBuild,
                                        thumbnail =
                                            storage.loadThumbnail(
                                                cachedScan.pages.first(),
                                                RESULT_PREVIEW_SIZE,
                                            ),
                                    )
                                },
                                recycle = { it.thumbnail?.recycle() },
                            ),
                        )
                    pendingThumbnail = prepared.thumbnail
                    val baseWarnings =
                        if (prepared.build.pdf.targetMet) {
                            emptyList()
                        } else {
                            listOf(pdfSizeTargetWarning(prepared.build.pdf))
                        }
                    retainedResult =
                        ScreenState.Result(
                            scan =
                                SavedScan(
                                    cached = prepared.build.cached,
                                    galleryPages = emptyList(),
                                    savedPdf = null,
                                    warnings = baseWarnings,
                                    outputMetadataValid = false,
                                ),
                            thumbnail = prepared.thumbnail,
                        )
                    when (
                        persistResultCheckpoint(
                            generation = generation,
                            cacheId = prepared.build.cached.baseName,
                        )
                    ) {
                        ResultActivation.Applied -> authorityCommitted = true
                        ResultActivation.Rejected -> {
                            val cleanupComplete = deleteUncommittedCandidate(prepared.build.cached)
                            if (routeMutationGate.isCurrent(generation)) {
                                mutableState.value =
                                    ScreenState.Failure(
                                        UiMessage(
                                            if (cleanupComplete) {
                                                R.string.document_save_failed
                                            } else {
                                                R.string.document_save_partial_failed
                                            },
                                        ),
                                    )
                                persistRoute(ROUTE_FAILURE)
                            }
                            return@launch
                        }
                        ResultActivation.Stale -> {
                            discardAppearanceVariantUnlessActive(prepared.build.cached)
                            return@launch
                        }
                    }
                    if (!routeMutationGate.isCurrent(generation)) return@launch
                    val result =
                        withContext(Dispatchers.IO) {
                            val activated =
                                storage.activateCheckpointProvisional(prepared.build.cached)
                            val opened =
                                storage.openSavedScan(activated.baseName)
                                    ?: throw IOException(
                                        "Cached scan output metadata is unavailable",
                                    )
                            val target = automaticOutputTarget(prepared.settings)
                            val entryId = opened.cached.entryId
                            if (target != null && entryId != null) {
                                settingsStore.rememberAutomaticSave(
                                    PendingAutomaticSave(opened.cached.baseName, entryId, target),
                                )
                            }
                            ScreenState.Result(
                                scan =
                                    opened.copy(
                                        warnings =
                                            (baseWarnings + opened.warnings).distinct(),
                                    ),
                                thumbnail = prepared.thumbnail,
                            )
                        }
                    retainedResult = result
                    routeMutationMutex.withLock {
                        if (routeMutationGate.isCurrent(generation)) {
                            try {
                                publishResult(result)
                                if (importAction == DocumentImportAction.Open) {
                                    openDocumentEditor()
                                } else {
                                    // The document is already safe in the cache, so show it before exporting.
                                    automaticOutputTarget(prepared.settings)
                                        ?.let { saveOutputs(it, prepared.settings) }
                                }
                            } finally {
                                if ((mutableState.value as? ScreenState.Result)?.thumbnail === pendingThumbnail) {
                                    pendingThumbnail = null
                                }
                            }
                        }
                    }
                } catch (exception: CancellationException) {
                    if (!authorityCommitted) {
                        cached?.let { candidate ->
                            deleteUncommittedCandidate(candidate)
                        }
                    }
                    throw exception
                } catch (failure: Exception) {
                    if (authorityCommitted) {
                        retainedResult?.let { result ->
                            routeMutationMutex.withLock {
                                if (routeMutationGate.isCurrent(generation)) {
                                    try {
                                        publishResult(
                                            result.copy(
                                                scan =
                                                    result.scan.copy(
                                                        warnings =
                                                            (result.scan.warnings +
                                                                UiMessage(R.string.state_update_failed))
                                                                .distinct(),
                                                    ),
                                            ),
                                        )
                                    } finally {
                                        if ((mutableState.value as? ScreenState.Result)?.thumbnail === pendingThumbnail) {
                                            pendingThumbnail = null
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        val cleanupComplete =
                            cached?.let { candidate ->
                                deleteUncommittedCandidate(candidate)
                            } ?: true
                        if (routeMutationGate.isCurrent(generation)) {
                            mutableState.value =
                                ScreenState.Failure(
                                    when {
                                        !cleanupComplete -> UiMessage(R.string.document_save_partial_failed)
                                        importAction != null -> documentImportFailureMessage(failure)
                                        else -> UiMessage(R.string.document_save_failed)
                                    },
                                )
                            persistRoute(ROUTE_FAILURE)
                        }
                    }
                } finally {
                    pendingThumbnail?.recycle()
                    processingJob = null
                }
            }
        return true
    }

    private suspend fun detectPageOrientations(pages: List<File>): List<ImageExifOrientation> {
        showProcessingPreview(pages.first())
        return pageTextRecognizer.recognizeAvailable(
            pages,
            currentResolvedOcrScript(),
            onPageStarted = { reportPageProgress(it, pages.size) },
        ).map { it?.orientation ?: ImageExifOrientation.Normal }
    }

    /** Runs on a worker thread. The preview is optional, so a page that cannot be decoded is ignored. */
    private fun showProcessingPreview(page: File) {
        val preview = storage.loadThumbnail(page, RESULT_PREVIEW_SIZE) ?: return
        mutableState.update { state ->
            if (state is ScreenState.Processing) state.copy(preview = preview) else state
        }
    }

    /** Called by [storage] on its own worker thread. Pages already read for orientation are remembered. */
    private fun recognizeWords(
        pages: List<File>,
        isCancelled: () -> Boolean,
    ): List<List<OcrElement>> {
        if (!currentSettings().searchablePdf) return emptyList()
        return runBlocking {
            pageTextRecognizer.recognizeAvailable(
                pages,
                currentResolvedOcrScript(),
                isCancelled,
                onPageStarted = { reportPageProgress(it, pages.size) },
            )
        }.map { it?.elements.orEmpty() }
    }

    private fun reportPageProgress(pageIndex: Int, pageCount: Int) {
        if (pageCount < 2) return
        mutableState.update { state ->
            if (state is ScreenState.Processing) {
                state.copy(pageProgress = pageIndex + 1 to pageCount)
            } else {
                state
            }
        }
    }

    fun showRecent() {
        if (!navigationBootstrapComplete) return
        val safeShareState = (mutableState.value as? ScreenState.Result)?.safeShareState
        if (safeShareState != null) return
        refreshRecentScreen()
    }

    fun selectResultPage(selectedPageIndex: Int) = loadResultPage(selectedPageIndex, documentEditor = false)

    private fun loadResultPage(selectedPageIndex: Int, documentEditor: Boolean) {
        val current = mutableState.value as? ScreenState.Result ?: return
        val editor = current.visualMarkEditor
        val pageIndex = resolvedPageIndex(selectedPageIndex, current.scan.cached.pages.size)
        val samePage = pageIndex == current.selectedPageIndex
        if (current.resultActionsBlocked && !(documentEditor && editor?.pageAnnotations != null &&
                (editor.pageAnnotations.isEmpty() || samePage) && !editor.busy)) return
        if (
            pageIndex == current.selectedPageIndex &&
                (current.thumbnail != null || current.pagePreviewLoading)
        ) {
            return
        }
        val request =
            ResultPageLoad(
                cacheId = current.scan.cached.baseName,
                entryId = current.scan.cached.entryId,
                pageIndex = pageIndex,
            )
        resultPreviewJob?.cancel()
        savedStateHandle[RESULT_PAGE_INDEX_KEY] = pageIndex
        mutableState.value =
            current.copy(
                thumbnail = null,
                selectedPageIndex = pageIndex,
                pagePreviewLoading = true,
                visualMarkEditor = if (documentEditor && samePage) editor?.copy(busy = true)
                else if (documentEditor) VisualMarkEditorState(
                    source = MarkEditorSource(current.scan.cached.baseName, checkNotNull(current.scan.cached.entryId), pageIndex),
                    pageAnnotations = emptyList(), busy = true,
                ) else current.visualMarkEditor,
            )
        resultPreviewJob =
            viewModelScope.launch {
                val aspect = if (documentEditor) loadPageAspectRatio(current.scan.cached.pages[pageIndex]) else null
                withPreviewHandoff(
                    load = {
                        try {
                            storage.loadThumbnail(
                                current.scan.cached.pages[pageIndex],
                                RESULT_PREVIEW_SIZE,
                            )
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (_: Exception) {
                            null
                        }
                    },
                    recycle = Bitmap::recycle,
                ) { thumbnail ->
                    val latest = mutableState.value as? ScreenState.Result ?: return@withPreviewHandoff false
                    if (
                        request.isCurrent(
                            cacheId = latest.scan.cached.baseName,
                            entryId = latest.scan.cached.entryId,
                            selectedPageIndex = latest.selectedPageIndex,
                        )
                    ) {
                        mutableState.value =
                            latest.copy(
                                thumbnail = thumbnail,
                                pagePreviewLoading = false,
                                visualMarkEditor = if (documentEditor) latest.visualMarkEditor?.copy(busy = false, pageAspectRatio = aspect)
                                    else latest.visualMarkEditor,
                            )
                        true
                    } else {
                        false
                    }
                }
            }
    }

    suspend fun loadResultPreview(
        page: File,
        maxSize: Int,
    ): Bitmap? =
        withPreviewHandoff(
            load = { storage.loadThumbnail(page, maxSize.coerceIn(320, MAX_RESULT_PREVIEW_SIZE)) },
            recycle = Bitmap::recycle,
        )

    suspend fun loadResultImageDimensions(pages: List<File>): List<Pair<Int, Int>> =
        withContext(Dispatchers.IO) {
            pages.map { page ->
                currentCoroutineContext().ensureActive()
                val dimensions = readJpegDimensions(page)
                dimensions.width to dimensions.height
            }
        }

    private suspend fun loadPageAspectRatio(page: File): Float? = try {
        loadResultImageDimensions(listOf(page)).single().let { (width, height) -> width.toFloat() / height }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Exception) { null }

    fun openManualCleanupEditor() {
        val current = mutableState.value as? ScreenState.Result ?: return
        val cached = current.scan.cached
        val entryId = cached.entryId ?: return
        if (
            current.resultActionsBlocked ||
                current.pagePreviewLoading ||
                current.thumbnail == null ||
                cached.sourcePages.size != cached.pages.size ||
                cached.sourcePages.isEmpty() ||
                cached.appearanceSettings == null ||
                !current.scan.outputMetadataValid
        ) {
            return
        }
        mutableState.value =
            current.copy(
                manualCleanupEditor =
                    ManualCleanupEditorState(
                        MarkEditorSource(
                            cacheId = cached.baseName,
                            entryId = entryId,
                            pageIndex = resolvedPageIndex(current.selectedPageIndex, cached.pages.size),
                        ),
                    ),
            )
    }

    fun closeManualCleanupEditor() {
        val current = mutableState.value as? ScreenState.Result ?: return
        if (current.manualCleanupEditor?.applying == true) return
        mutableState.value = current.copy(manualCleanupEditor = null)
    }

    fun updateManualCleanupStrokes(strokes: List<MarkStroke>) {
        val current = mutableState.value as? ScreenState.Result ?: return
        val editor = current.manualCleanupEditor ?: return
        if (editor.applying) return
        if (strokes.isNotEmpty()) validateNormalizedMarkStrokes(strokes)
        mutableState.value =
            current.copy(
                manualCleanupEditor = editor.copy(strokes = strokes, message = null),
            )
    }

    fun applyManualCleanup() {
        val current = mutableState.value as? ScreenState.Result ?: return
        val editor = current.manualCleanupEditor ?: return
        if (
            editor.applying ||
                editor.strokes.isEmpty() ||
                editor.strokes.any { it.points.size < 3 } ||
                !isManualCleanupSourceCurrent(editor.source) ||
                pageEditJob?.isActive == true
        ) {
            return
        }
        try {
            validateNormalizedMarkStrokes(editor.strokes)
        } catch (_: IllegalArgumentException) {
            mutableState.value =
                current.copy(
                    manualCleanupEditor =
                        editor.copy(message = UiMessage(R.string.manual_cleanup_failed)),
                )
            return
        }
        val source = editor.source
        val generation = beginRouteMutation(keepManualCleanupEditor = true)
        mutableState.value =
            current.copy(
                manualCleanupEditor = editor.copy(applying = true, message = null),
            )
        launchPageEdit(
            generation = generation,
            previewPageIndex = source.pageIndex,
            create = { cancelled ->
                storage.createManualCleanupVariant(current.scan.cached, source.pageIndex, editor.strokes, cancelled)
            },
            onFailure = {
                if (isManualCleanupSourceCurrent(source)) {
                    mutableState.value = current.copy(
                        manualCleanupEditor = editor.copy(message = UiMessage(R.string.manual_cleanup_failed)),
                    )
                }
            },
        )
    }

    // Compose saves the order. Only an opaque entry ID is needed to restore its result route.
    fun onPageSelectionChange(entryId: String?) {
        val current = mutableState.value as? ScreenState.Result ?: return
        if (entryId == null || entryId == current.scan.cached.entryId && current.scan.canOrganizePages) {
            savedStateHandle[PAGE_SELECTION_ENTRY_KEY] = entryId
        }
    }

    fun savePageCopy(request: PageCopyRequest) {
        val current = mutableState.value as? ScreenState.Result ?: return
        if (current.resultActionsBlocked || current.pageCopyStatus.needsRecovery ||
            current.pagePreviewLoading || current.documentActionState != null ||
            !current.scan.canOrganizePages || !request.matches(current.scan.cached) || pageEditJob?.isActive == true
        ) return
        val generation = beginRouteMutation()
        mutableState.value = current.copy(pageCopyStatus = PageCopyStatus.Saving)
        launchPageEdit(
            generation = generation,
            previewPageIndex = 0,
            pageCopy = true,
            create = { cancelled -> storage.createPageCopy(current.scan.cached, request, cancelled) },
            onFailure = { status -> mutableState.value = current.copy(pageCopyStatus = status) },
        )
    }

    fun resumePageCopy() {
        val current = mutableState.value as? ScreenState.Result ?: return
        if (!current.pageCopyStatus.needsRecovery || current.resultActionsBlocked || current.pagePreviewLoading) return
        val original = current.scan.cached
        val openCopy = current.pageCopyStatus == PageCopyStatus.Unconfirmed
        val expected = if (openCopy) unconfirmedPageCopy ?: return else original
        val generation = beginRouteMutation()
        mutableState.value = current.copy(pageCopyStatus = PageCopyStatus.Reconnecting)
        pageEditJob = viewModelScope.launch {
            withCheckpointHandoff(routeMutationMutex) {
                if (!routeMutationGate.isCurrent(generation)) return@withCheckpointHandoff
                val resumed = try {
                    withContext(Dispatchers.IO) {
                        withActiveResultAuthority {
                            // A snapshot grants a new lease. Never take it for a different document.
                            if (settingsStore.activeResultCacheId() != expected.baseName) return@withActiveResultAuthority null
                            var saved = storage.openSavedScan(expected.baseName) ?: return@withActiveResultAuthority null
                            if (!saved.outputMetadataValid || saved.cached.entryId != expected.entryId ||
                                saved.cached.pages != expected.pages
                            ) return@withActiveResultAuthority null
                            if (openCopy) {
                                if (saved.cached.parentCacheId != original.baseName ||
                                    saved.cached.parentEntryId != original.entryId
                                ) return@withActiveResultAuthority null
                                if (storage.isProvisionalCacheEntry(saved.cached)) {
                                    storage.activateCheckpointProvisional(saved.cached)
                                    saved = storage.openSavedScan(expected.baseName) ?: return@withActiveResultAuthority null
                                }
                            } else if (!saved.canOrganizePages || storage.isProvisionalCacheEntry(saved.cached)) {
                                return@withActiveResultAuthority null
                            }
                            saved to settingsStore.authoritySnapshot()
                        }
                    }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    null
                }
                if (!routeMutationGate.isCurrent(generation)) return@withCheckpointHandoff
                if (resumed == null) {
                    mutableState.value = current.copy(
                        pageCopyStatus = if (openCopy) PageCopyStatus.Unconfirmed else PageCopyStatus.ReopenOriginal,
                    )
                } else {
                    val (saved, snapshot) = resumed
                    activeResultOwner = snapshot.owner
                    mutableSettings.value = snapshot.settings
                    if (openCopy) {
                        val thumbnail = withContext(Dispatchers.IO) {
                            try {
                                storage.loadThumbnail(saved.cached.pages.first(), RESULT_PREVIEW_SIZE)
                            } catch (_: IOException) {
                                null
                            }
                        }
                        if (!routeMutationGate.isCurrent(generation)) {
                            thumbnail?.recycle()
                            return@withCheckpointHandoff
                        }
                        publishResult(ScreenState.Result(saved, thumbnail))
                        resumeAutomaticSave()
                    } else {
                        mutableState.value = current.copy(scan = saved, pageCopyStatus = PageCopyStatus.Idle)
                    }
                }
            }
        }
    }

    private fun launchPageEdit(
        generation: Long,
        previewPageIndex: Int,
        pageCopy: Boolean = false,
        create: (isCancelled: () -> Boolean) -> CachedScanBuild,
        onFailure: (PageCopyStatus) -> Unit,
    ) {
        pageEditJob =
            viewModelScope.launch {
                val copySettings = if (pageCopy) currentSettings() else null
                val exportTarget = copySettings?.let(::automaticOutputTarget)
                var candidate: CachedScan? = null
                var checkpointCommitted = false
                var thumbnail: Bitmap? = null
                var pendingThumbnail: Bitmap? = null
                var warnings: List<UiMessage> = emptyList()
                suspend fun restoreAfterFailure(status: PageCopyStatus = PageCopyStatus.Failed) {
                    candidate?.let { discardAppearanceVariantUnlessActive(it) }
                    routeMutationMutex.withLock {
                        if (routeMutationGate.isCurrent(generation)) onFailure(status)
                    }
                }
                try {
                    // Avoid rendering and OCR for a stale window. The commit checks ownership again.
                    val owner = activeResultOwner
                    if (owner == null || !withContext(Dispatchers.IO) { settingsStore.ownsActiveResult(owner) }) {
                        return@launch restoreAfterFailure(PageCopyStatus.Stale)
                    }
                    val build =
                        withContext(Dispatchers.IO) {
                            val operationContext = currentCoroutineContext()
                            create { !operationContext.isActive }.also { candidate = it.cached }
                        }
                    if (!build.pdf.targetMet) warnings = listOf(pdfSizeTargetWarning(build.pdf))
                    thumbnail =
                        withPreviewHandoff(
                            load = {
                                storage.loadThumbnail(
                                    build.cached.pages[previewPageIndex],
                                    RESULT_PREVIEW_SIZE,
                                )
                            },
                            recycle = Bitmap::recycle,
                        ).also { pendingThumbnail = it }
                    val pending = exportTarget?.let {
                        PendingAutomaticSave(build.cached.baseName, checkNotNull(build.cached.entryId), it)
                    }
                    when (persistResultCheckpoint(generation, build.cached.baseName, pending)) {
                        ResultActivation.Applied -> checkpointCommitted = true
                        ResultActivation.Rejected -> return@launch restoreAfterFailure()
                        ResultActivation.Stale -> return@launch restoreAfterFailure(PageCopyStatus.Stale)
                    }
                    val saved =
                        withContext(NonCancellable + Dispatchers.IO) {
                            completeDerivedCandidate(build.cached, warnings, deferOutputs = pageCopy)
                        }
                    routeMutationMutex.withLock {
                        if (routeMutationGate.isCurrent(generation)) {
                            try {
                                publishResult(
                                    ScreenState.Result(
                                        scan = saved,
                                        thumbnail = thumbnail,
                                        selectedPageIndex = previewPageIndex,
                                    ),
                                )
                                if (exportTarget != null) saveOutputs(exportTarget, checkNotNull(copySettings), automatic = true)
                            } finally {
                                if ((mutableState.value as? ScreenState.Result)?.thumbnail === pendingThumbnail) {
                                    pendingThumbnail = null
                                }
                            }
                        }
                    }
                } catch (cancellation: CancellationException) {
                    if (!checkpointCommitted) candidate?.let { discardAppearanceVariantUnlessActive(it) }
                    throw cancellation
                } catch (_: Exception) {
                    if (!checkpointCommitted) {
                        restoreAfterFailure()
                    } else {
                        val recovered =
                            try {
                                withContext(NonCancellable + Dispatchers.IO) {
                                    candidate?.let {
                                        completeDerivedCandidate(
                                            it,
                                            warnings + UiMessage(R.string.state_update_failed),
                                            deferOutputs = pageCopy,
                                        )
                                    }
                                }
                            } catch (_: Exception) {
                                null
                            }
                        routeMutationMutex.withLock {
                            if (routeMutationGate.isCurrent(generation) && recovered != null) {
                                try {
                                    publishResult(
                                        ScreenState.Result(
                                            scan = recovered,
                                            thumbnail = thumbnail,
                                            selectedPageIndex = previewPageIndex,
                                        ),
                                    )
                                    if (exportTarget != null) saveOutputs(exportTarget, checkNotNull(copySettings), automatic = true)
                                } finally {
                                    if ((mutableState.value as? ScreenState.Result)?.thumbnail === pendingThumbnail) {
                                        pendingThumbnail = null
                                    }
                                }
                            } else if (routeMutationGate.isCurrent(generation) &&
                                (mutableState.value as? ScreenState.Result)?.pageCopyStatus == PageCopyStatus.Saving
                            ) {
                                // The checkpoint may already be visible in another window. Keep the selection.
                                unconfirmedPageCopy = candidate
                                onFailure(PageCopyStatus.Unconfirmed)
                            } else if (routeMutationGate.isCurrent(generation)) {
                                persistRoute(ROUTE_FAILURE)
                                mutableState.value =
                                    ScreenState.Failure(UiMessage(R.string.state_update_failed))
                            }
                        }
                    }
                } finally {
                    pendingThumbnail?.recycle()
                    if (pageEditJob === currentCoroutineContext()[Job]) pageEditJob = null
                }
            }
    }

    fun openVisualMarkEditor() = openPageEditor(annotations = false)

    fun openDocumentEditor() = openPageEditor(annotations = true)

    private fun openPageEditor(annotations: Boolean) {
        val current = mutableState.value as? ScreenState.Result ?: return
        val cached = current.scan.cached
        val entryId = cached.entryId ?: return
        if (
            current.resultActionsBlocked ||
                current.pagePreviewLoading ||
                current.thumbnail == null ||
                cached.sourcePages.size != cached.pages.size ||
                cached.sourcePages.isEmpty() ||
                cached.appearanceSettings == null ||
                !current.scan.outputMetadataValid
        ) {
            return
        }
        val source =
            MarkEditorSource(
                cacheId = cached.baseName,
                entryId = entryId,
                pageIndex = resolvedPageIndex(current.selectedPageIndex, cached.pages.size),
            )
        mutableState.value =
            current.copy(
                visualMarkEditor = VisualMarkEditorState(
                    source = source, busy = true,
                    pageAnnotations = if (annotations) emptyList() else null,
                ),
            )
        if (annotations) {
            visualMarkTemplateJob?.cancel()
            visualMarkTemplateJob = viewModelScope.launch {
                val draft = try {
                    annotationDraftMutex.withLock {
                        withContext(Dispatchers.IO) { annotationDraftStore.load() }
                    }?.takeIf { it.source == source }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    null
                }
                val aspect = loadPageAspectRatio(current.scan.cached.pages[source.pageIndex])
                val latest = mutableState.value as? ScreenState.Result ?: return@launch
                if (!isVisualMarkSourceCurrent(source)) return@launch
                val editor = latest.visualMarkEditor ?: return@launch
                mutableState.value = latest.copy(visualMarkEditor = editor.copy(
                    busy = false, pageAnnotations = draft?.annotations.orEmpty(), pageAspectRatio = aspect,
                ))
            }
            return
        }
        startVisualMarkTemplateJob(
            source = source,
            failureMessage = UiMessage(R.string.visual_mark_load_failed),
        ) { null }
    }

    fun closeVisualMarkEditor() {
        val current = mutableState.value as? ScreenState.Result ?: return
        if (current.visualMarkEditor?.applying == true) return
        visualMarkTemplateJob?.cancel()
        visualMarkScanSource = null
        visualMarkScanSavedState.clearAll()
        val editor = current.visualMarkEditor
        mutableState.value = current.copy(visualMarkEditor =
            if (editor?.pageAnnotations != null) editor.copy(
                showMarkTools = false, busy = false, drawingStrokes = null, selectedTemplateId = null,
            ) else null,
        )
    }

    fun closeDocumentEditor() {
        val current = mutableState.value as? ScreenState.Result ?: return
        val editor = current.visualMarkEditor ?: return
        if (editor.busy) return
        visualMarkTemplateJob?.cancel()
        mutableState.value = current.copy(visualMarkEditor = null)
        persistAnnotationDraft(null, clearSource = editor.source)
    }

    fun openEditorMarkTools() {
        val current = mutableState.value as? ScreenState.Result ?: return
        val editor = current.visualMarkEditor ?: return
        if (editor.busy || editor.pageAnnotations == null) return
        mutableState.value = current.copy(visualMarkEditor = editor.copy(showMarkTools = true, busy = true))
        startVisualMarkTemplateJob(editor.source, failureMessage = UiMessage(R.string.visual_mark_load_failed)) { null }
    }

    fun updateDocumentAnnotations(annotations: List<PageAnnotation>) {
        val current = mutableState.value as? ScreenState.Result ?: return
        val editor = current.visualMarkEditor ?: return
        val previous = editor.pageAnnotations ?: return
        if (editor.busy || !isVisualMarkSourceCurrent(editor.source) || previous == annotations) return
        validatePageAnnotations(annotations)
        val updated = editor.copy(
            pageAnnotations = annotations.toList(),
            annotationUndo = (editor.annotationUndo + listOf(previous)).takeLast(32),
            annotationRedo = emptyList(), message = null,
        )
        mutableState.value = current.copy(visualMarkEditor = updated)
        persistAnnotationDraft(AnnotationDraft(editor.source, annotations))
    }

    fun undoDocumentAnnotation() = restoreAnnotationHistory(redo = false)

    fun redoDocumentAnnotation() = restoreAnnotationHistory(redo = true)

    private fun restoreAnnotationHistory(redo: Boolean) {
        val current = mutableState.value as? ScreenState.Result ?: return
        val editor = current.visualMarkEditor ?: return
        val annotations = editor.pageAnnotations ?: return
        val history = if (redo) editor.annotationRedo else editor.annotationUndo
        if (editor.busy || history.isEmpty() || !isVisualMarkSourceCurrent(editor.source)) return
        val restored = history.last()
        mutableState.value = current.copy(visualMarkEditor = editor.copy(
            pageAnnotations = restored,
            annotationUndo = if (redo) (editor.annotationUndo + listOf(annotations)).takeLast(32)
                else history.dropLast(1),
            annotationRedo = if (redo) history.dropLast(1)
                else (editor.annotationRedo + listOf(annotations)).takeLast(32),
            message = null,
        ))
        persistAnnotationDraft(AnnotationDraft(editor.source, restored))
    }

    private fun persistAnnotationDraft(draft: AnnotationDraft?, clearSource: MarkEditorSource? = null) {
        annotationDraftJob?.cancel()
        annotationDraftJob = viewModelScope.launch {
            try {
                annotationDraftMutex.withLock {
                    withContext(Dispatchers.IO) {
                        if (draft != null) annotationDraftStore.save(draft)
                        else if (annotationDraftStore.load()?.source == clearSource) annotationDraftStore.clear()
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                val current = mutableState.value as? ScreenState.Result ?: return@launch
                val editor = current.visualMarkEditor ?: return@launch
                if (draft?.source == editor.source) {
                    mutableState.value = current.copy(visualMarkEditor = editor.copy(
                        message = UiMessage(R.string.annotation_draft_failed),
                    ))
                }
            }
        }
    }

    fun selectVisualMarkTemplate(id: String) {
        val current = mutableState.value as? ScreenState.Result ?: return
        val editor = current.visualMarkEditor ?: return
        if (editor.busy || id !in editor.templateIds) return
        mutableState.value =
            current.copy(
                visualMarkEditor = editor.copy(selectedTemplateId = id, message = null),
            )
    }

    fun updateVisualMarkPlacement(placement: MarkPlacement) {
        val current = mutableState.value as? ScreenState.Result ?: return
        val editor = current.visualMarkEditor ?: return
        if (editor.busy) return
        mutableState.value =
            current.copy(visualMarkEditor = editor.copy(placement = placement, message = null))
    }

    fun beginVisualMarkDrawing() {
        val current = mutableState.value as? ScreenState.Result ?: return
        val editor = current.visualMarkEditor ?: return
        if (editor.busy) return
        mutableState.value =
            current.copy(
                visualMarkEditor = editor.copy(drawingStrokes = emptyList(), message = null),
            )
    }

    fun updateVisualMarkDrawing(strokes: List<MarkStroke>) {
        val current = mutableState.value as? ScreenState.Result ?: return
        val editor = current.visualMarkEditor ?: return
        if (editor.busy || editor.drawingStrokes == null) return
        if (strokes.isNotEmpty()) validateNormalizedMarkStrokes(strokes)
        mutableState.value =
            current.copy(visualMarkEditor = editor.copy(drawingStrokes = strokes, message = null))
    }

    fun cancelVisualMarkDrawing() {
        val current = mutableState.value as? ScreenState.Result ?: return
        val editor = current.visualMarkEditor ?: return
        if (editor.busy || editor.drawingStrokes == null) return
        mutableState.value = current.copy(visualMarkEditor = editor.copy(drawingStrokes = null))
    }

    fun importVisualMark(uri: Uri) {
        beginVisualMarkTemplateMutation { markTemplateStore.import(uri) }
    }

    fun saveDrawnVisualMark(strokes: List<MarkStroke>) {
        val current = mutableState.value as? ScreenState.Result ?: return
        val editor = current.visualMarkEditor ?: return
        if (editor.busy || editor.drawingStrokes == null) return
        try {
            validateNormalizedMarkStrokes(strokes)
        } catch (_: IllegalArgumentException) {
            mutableState.value =
                current.copy(
                    visualMarkEditor =
                        editor.copy(message = UiMessage(R.string.visual_mark_template_failed)),
                )
            return
        }
        beginVisualMarkTemplateMutation(clearDrawingOnSuccess = true) {
            val bitmap = renderDrawnMark(strokes)
            try {
                markTemplateStore.save(bitmap)
            } finally {
                bitmap.recycle()
            }
        }
    }

    fun deleteVisualMarkTemplate(id: String) {
        val current = mutableState.value as? ScreenState.Result ?: return
        val editor = current.visualMarkEditor ?: return
        if (editor.busy || editor.selectedTemplateId != id || id !in editor.templateIds) return
        beginVisualMarkTemplateMutation {
            if (!markTemplateStore.delete(id)) {
                throw IOException("Mark template is unavailable")
            }
            null
        }
    }

    suspend fun loadVisualMarkTemplate(
        id: String,
        maxSide: Int,
    ): Bitmap? =
        try {
            withPreviewHandoff(
                load = { markTemplateStore.load(id, maxSide) },
                recycle = Bitmap::recycle,
            )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        }

    fun beginVisualMarkScan(): MarkEditorSource? {
        val current = mutableState.value as? ScreenState.Result ?: return null
        val editor = current.visualMarkEditor ?: return null
        if (editor.busy || !isVisualMarkSourceCurrent(editor.source)) return null
        if (!visualMarkScanSavedState.save(editor.source)) return null
        visualMarkScanSource = editor.source
        mutableState.value =
            current.copy(visualMarkEditor = editor.copy(busy = true, message = null))
        return editor.source
    }

    fun currentVisualMarkScanSource(): MarkEditorSource? = visualMarkScanSource

    fun preparingVisualMarkScanSource(): MarkEditorSource? {
        val current = mutableState.value as? ScreenState.Result ?: return null
        val editor = current.visualMarkEditor ?: return null
        return visualMarkScanSavedState.preparingSource()?.takeIf {
            editor.busy && editor.source == it && visualMarkScanSource == it &&
                isVisualMarkSourceCurrent(it)
        }
    }

    fun visualMarkScannerLaunched(source: MarkEditorSource): Boolean =
        visualMarkScanSavedState.markLaunched(source)

    fun visualMarkScannerCancelled(source: MarkEditorSource) {
        visualMarkScannerCallbackGate.submit { finishVisualMarkScanner(source, null) }
    }

    fun visualMarkScannerFailed(source: MarkEditorSource) {
        visualMarkScannerCallbackGate.submit {
            finishVisualMarkScanner(source, UiMessage(R.string.visual_mark_scanner_failed))
        }
    }

    fun importScannedVisualMark(
        source: MarkEditorSource,
        uri: Uri,
    ) {
        visualMarkScannerCallbackGate.submit { importScannedVisualMarkNow(source, uri) }
    }

    private fun importScannedVisualMarkNow(
        source: MarkEditorSource,
        uri: Uri,
    ) {
        val current = mutableState.value as? ScreenState.Result ?: return
        val editor = current.visualMarkEditor ?: return
        if (
            visualMarkScanSource != source ||
                editor.source != source ||
                !editor.busy ||
                !isVisualMarkSourceCurrent(source)
        ) {
            return
        }
        visualMarkScanSavedState.clear(source)
        visualMarkScanSource = null
        startVisualMarkTemplateJob(source) { markTemplateStore.import(uri) }
    }

    fun switchDocumentEditorPage(pageIndex: Int) {
        val current = mutableState.value as? ScreenState.Result ?: return
        val editor = current.visualMarkEditor ?: return
        if (editor.busy || editor.pageAnnotations == null || pageIndex !in current.scan.cached.pages.indices) return
        if (pageIndex == current.selectedPageIndex) {
            if (current.thumbnail == null && !current.pagePreviewLoading) loadResultPage(pageIndex, documentEditor = true)
            return
        }
        if (editor.pageAnnotations.isEmpty()) loadResultPage(pageIndex, documentEditor = true)
        else applyPageEdits(pageIndex)
    }

    fun applyVisualMark() = applyPageEdits()

    private fun applyPageEdits(nextPageIndex: Int? = null) {
        val current = mutableState.value as? ScreenState.Result ?: return
        val editor = current.visualMarkEditor ?: return
        val annotations = editor.pageAnnotations
        val templateId = editor.selectedTemplateId.takeIf { annotations == null || editor.showMarkTools }
        if (
            editor.busy ||
                (templateId == null && (annotations.isNullOrEmpty() || editor.showMarkTools)) ||
                (templateId != null && templateId !in editor.templateIds) ||
                !isVisualMarkSourceCurrent(editor.source) ||
                visualMarkApplyJob?.isActive == true
        ) {
            return
        }
        val source = editor.source
        val previewPageIndex = nextPageIndex ?: source.pageIndex
        if (previewPageIndex !in current.scan.cached.pages.indices) return
        val generation = beginRouteMutation(keepVisualMarkEditor = true)
        mutableState.value =
            current.copy(
                visualMarkEditor =
                    editor.copy(
                        drawingStrokes = null,
                        busy = true,
                        applying = true,
                        message = null,
                    ),
            )
        visualMarkApplyJob =
            viewModelScope.launch {
                var candidate: CachedScan? = null
                var checkpointCommitted = false
                var thumbnail: Bitmap? = null
                var pendingThumbnail: Bitmap? = null
                var previewAspect: Float? = null
                var warnings: List<UiMessage> = emptyList()
                try {
                    val build =
                        withContext(Dispatchers.IO) {
                            val template = templateId?.let {
                                markTemplateStore.load(it) ?: throw IOException("Mark template is unavailable")
                            }
                            try {
                                val coroutineContext = currentCoroutineContext()
                                (if (annotations != null) storage.createAnnotatedVariant(
                                    source = current.scan.cached,
                                    selectedPageIndex = source.pageIndex,
                                    annotations = annotations,
                                    mark = template,
                                    placement = editor.placement,
                                    isCancelled = { !coroutineContext.isActive },
                                ) else storage.createMarkedVariant(
                                    source = current.scan.cached,
                                    selectedPageIndex = source.pageIndex,
                                    mark = checkNotNull(template),
                                    placement = editor.placement,
                                    isCancelled = { !coroutineContext.isActive },
                                )).also { candidate = it.cached }
                            } finally {
                                template?.recycle()
                            }
                        }
                    if (nextPageIndex != null) previewAspect = loadPageAspectRatio(build.cached.pages[previewPageIndex])
                    if (!build.pdf.targetMet) {
                        warnings = listOf(pdfSizeTargetWarning(build.pdf))
                    }
                    thumbnail =
                        withPreviewHandoff(
                            load = {
                                storage.loadThumbnail(
                                    build.cached.pages[previewPageIndex],
                                    RESULT_PREVIEW_SIZE,
                                )
                            },
                            recycle = Bitmap::recycle,
                        ).also { pendingThumbnail = it }
                    when (persistResultCheckpoint(generation, build.cached.baseName)) {
                        ResultActivation.Applied -> checkpointCommitted = true
                        ResultActivation.Rejected,
                        ResultActivation.Stale,
                        -> return@launch restoreVisualMarkApplyFailure(source, generation, candidate)
                    }
                    val saved =
                        withContext(NonCancellable + Dispatchers.IO) {
                            completeDerivedCandidate(build.cached, warnings)
                        }
                    if (annotations != null) persistAnnotationDraft(null, clearSource = source)
                    routeMutationMutex.withLock {
                        if (routeMutationGate.isCurrent(generation)) {
                            try {
                                publishResult(
                                    ScreenState.Result(
                                        scan = saved,
                                        thumbnail = thumbnail,
                                        selectedPageIndex = previewPageIndex,
                                        visualMarkEditor = nextPageIndex?.let {
                                            VisualMarkEditorState(
                                                MarkEditorSource(build.cached.baseName, checkNotNull(build.cached.entryId), it),
                                                pageAnnotations = emptyList(),
                                                pageAspectRatio = previewAspect,
                                            )
                                        },
                                    ),
                                )
                            } finally {
                                if ((mutableState.value as? ScreenState.Result)?.thumbnail === pendingThumbnail) {
                                    pendingThumbnail = null
                                }
                            }
                        }
                    }
                } catch (cancellation: CancellationException) {
                    if (!checkpointCommitted) candidate?.let { discardAppearanceVariantUnlessActive(it) }
                    throw cancellation
                } catch (_: Exception) {
                    if (!checkpointCommitted) {
                        candidate?.let { discardAppearanceVariantUnlessActive(it) }
                        restoreVisualMarkApplyFailure(source, generation, null)
                    } else {
                        val recovered =
                            try {
                                withContext(NonCancellable + Dispatchers.IO) {
                                    candidate?.let {
                                        completeDerivedCandidate(
                                            it,
                                            warnings + UiMessage(R.string.state_update_failed),
                                        )
                                    }
                                }
                            } catch (_: Exception) {
                                null
                            }
                        if (recovered != null && annotations != null) persistAnnotationDraft(null, clearSource = source)
                        routeMutationMutex.withLock {
                            if (routeMutationGate.isCurrent(generation) && recovered != null) {
                                try {
                                    publishResult(
                                        ScreenState.Result(
                                            scan = recovered,
                                            thumbnail = thumbnail,
                                            selectedPageIndex = previewPageIndex,
                                            visualMarkEditor = nextPageIndex?.let {
                                                VisualMarkEditorState(
                                                    MarkEditorSource(recovered.cached.baseName, checkNotNull(recovered.cached.entryId), it),
                                                    pageAnnotations = emptyList(),
                                                    pageAspectRatio = previewAspect,
                                                )
                                            },
                                        ),
                                    )
                                } finally {
                                    if ((mutableState.value as? ScreenState.Result)?.thumbnail === pendingThumbnail) {
                                        pendingThumbnail = null
                                    }
                                }
                            } else if (routeMutationGate.isCurrent(generation)) {
                                persistRoute(ROUTE_FAILURE)
                                mutableState.value =
                                    ScreenState.Failure(UiMessage(R.string.state_update_failed))
                            }
                        }
                    }
                } finally {
                    pendingThumbnail?.recycle()
                    visualMarkApplyJob = null
                }
            }
    }

    fun changeCurrentPdfSize(target: PdfSizeTarget) {
        val current = mutableState.value as? ScreenState.Result ?: return
        val entryId = current.scan.cached.entryId ?: return
        if (
            current.resultActionsBlocked ||
                !canChangePdfSize(current.scan, target)
        ) {
            return
        }
        val cached = current.scan.cached
        val request =
            outputChangeGate.begin(
                cached.baseName,
                entryId,
                OutputChangeKind.PdfSize(target),
            ) ?: return
        persistOutputGeneration()
        mutableState.value = current.copy(outputChangeInProgress = true)
        startOutputReplacement(request) {
            val operationContext = currentCoroutineContext()
            storage.replacePdfSize(
                cached,
                target,
                isCancelled = { !operationContext.isActive },
            )
        }
    }

    fun runSafeShare(scope: SafeShareScope) =
        runRedaction(scope, RedactionMode.Automatic)

    fun runManualRedaction(scope: SafeShareScope) =
        runRedaction(scope, RedactionMode.Manual)

    private fun runRedaction(scope: SafeShareScope, mode: RedactionMode) {
        val current = mutableState.value as? ScreenState.Result ?: return
        val entryId = current.scan.cached.entryId ?: return
        if (
            current.resultActionsBlocked ||
                current.safeShareState != null ||
                current.scan.cached.pages.size !in 1..MAX_SCAN_PAGES
        ) {
            return
        }
        val selectedPage =
            resolvedPageIndex(current.selectedPageIndex, current.scan.cached.pages.size)
        val request =
            SafeShareRequest(
                cacheId = current.scan.cached.baseName,
                entryId = entryId,
                scope = scope,
                selectedPage = selectedPage,
                generation = nextDocumentActionGeneration(),
                mode = mode,
            )
        activeSafeShareRequest = request
        savedStateHandle[SAFE_SHARE_ACTIVE_KEY] = true
        initialRedactionReview(mode, selectedPage)?.let { review ->
            mutableState.value =
                current.copy(
                    safeShareState = review,
                    safeShareScope = scope,
                )
            return
        }
        val analysisPages =
            safeShareAnalysisPages(current.scan.cached.pages, scope, selectedPage)
        val ocrScript = currentResolvedOcrScript()
        val ownedSnapshot = ocrSnapshotOwner.current(request.cacheId, request.entryId, ocrScript)
        val ocrSnapshotGeneration =
            if (ownedSnapshot == null && scope == SafeShareScope.AllPages) {
                ocrSnapshotOwner.begin()
            } else {
                null
            }
        mutableState.value =
            current.copy(
                safeShareState = SafeShareState.Analyzing,
                safeShareScope = scope,
            )
        documentActionJob =
            viewModelScope.launch {
                var extractedSnapshot: DocumentOcrSnapshot? = null
                val state =
                    try {
                        val analysis =
                            withContext(Dispatchers.IO) {
                                val snapshot =
                                    ownedSnapshot?.let {
                                        if (scope == SafeShareScope.SelectedPage) {
                                            it.selectSafeSharePages(analysisPages)
                                        } else {
                                            it
                                        }
                                    }
                                        ?: extractSafeShareOcr(
                                            analysisPages,
                                            extract = { pages ->
                                                documentActionProcessor.extractOcr(pages, ocrScript)
                                            },
                                        ).also {
                                            if (scope == SafeShareScope.AllPages) {
                                                extractedSnapshot = it
                                            }
                                        }
                                safeShareAnalyzer.analyze(
                                    pages = analysisPages,
                                    pageCount = current.scan.cached.pages.size,
                                    ocr = snapshot,
                                )
                            }
                        SafeShareState.Reviewing(
                            page = selectedPage,
                            regions = safeShareRegions(analysis, scope, selectedPage),
                            mode = mode,
                        )
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (failure: Exception) {
                        val message =
                            when (documentActionFailureKind(failure)) {
                                DocumentActionFailureKind.ModelUnavailable ->
                                    R.string.document_action_model_unavailable
                                DocumentActionFailureKind.Failed -> R.string.document_action_failed
                            }
                        SafeShareState.Failed(UiMessage(message))
                    }
                val latest = mutableState.value as? ScreenState.Result ?: return@launch
                if (isSafeShareRequestCurrent(request, latest)) {
                    if (
                        extractedSnapshot != null &&
                            !ocrSnapshotOwner.publish(
                                checkNotNull(ocrSnapshotGeneration),
                                request.cacheId,
                                request.entryId,
                                ocrScript,
                                checkNotNull(extractedSnapshot),
                            )
                    ) {
                        return@launch
                    }
                    mutableState.value = latest.copy(safeShareState = state)
                }
                if (activeSafeShareRequest == request) documentActionJob = null
            }
    }

    fun selectSafeSharePage(page: Int) {
        val pageCount =
            (mutableState.value as? ScreenState.Result)?.scan?.cached?.pages?.size ?: return
        updateSafeShareReview { request, review ->
            val allowed =
                page in 0 until pageCount &&
                    (request.scope == SafeShareScope.AllPages || page == request.selectedPage)
            if (allowed) review.copy(page = page) else review
        }
    }

    fun addSafeShareRegion() {
        updateSafeShareReview { _, review ->
            val nextIndex = review.regions.count { it.kind == SensitiveRegionKind.Manual }
            var id = "manual-$nextIndex"
            var suffix = nextIndex
            while (review.regions.any { it.id == id }) id = "manual-${++suffix}"
            review.copy(
                regions = addManualRedactionRegion(review.regions, id, review.page),
            )
        }
    }

    fun toggleSafeShareRegion(id: String) {
        updateSafeShareReview { _, review ->
            review.copy(regions = toggleRedactionRegion(review.regions, id))
        }
    }

    fun moveSafeShareRegion(id: String, deltaX: Float, deltaY: Float) {
        updateSafeShareReview { _, review ->
            review.copy(
                regions = moveRedactionRegion(review.regions, id, deltaX, deltaY),
            )
        }
    }

    fun resizeSafeShareRegion(id: String, deltaX: Float, deltaY: Float) {
        updateSafeShareReview { _, review ->
            review.copy(
                regions = resizeRedactionRegion(review.regions, id, deltaX, deltaY),
            )
        }
    }

    fun deleteSafeShareRegion(id: String) {
        updateSafeShareReview { _, review ->
            review.copy(regions = deleteManualRedactionRegion(review.regions, id))
        }
    }

    fun addManualRedactionStroke(stroke: RedactionStroke) {
        updateSafeShareReview { request, review ->
            if (request.mode == RedactionMode.Manual) {
                addManualRedactionStroke(review, stroke)
            } else {
                review
            }
        }
    }

    fun changeManualRedactionBrushWidth(widthFraction: Float) {
        if (
            !widthFraction.isFinite() ||
                widthFraction !in
                MIN_REDACTION_BRUSH_WIDTH_FRACTION..MAX_REDACTION_BRUSH_WIDTH_FRACTION
        ) {
            return
        }
        updateSafeShareReview { request, review ->
            if (request.mode == RedactionMode.Manual) {
                review.copy(brushWidthFraction = widthFraction)
            } else {
                review
            }
        }
    }

    fun changeManualRedactionTool(tool: RedactionTool) {
        updateSafeShareReview { request, review ->
            if (request.mode == RedactionMode.Manual) review.copy(redactionTool = tool) else review
        }
    }

    fun undoManualRedaction() {
        updateSafeShareReview { request, review ->
            if (request.mode == RedactionMode.Manual) undoManualRedactionStroke(review) else review
        }
    }

    fun redoManualRedaction() {
        updateSafeShareReview { request, review ->
            if (request.mode == RedactionMode.Manual) redoManualRedactionStroke(review) else review
        }
    }

    fun clearManualRedactionPage() {
        updateSafeShareReview { request, review ->
            if (request.mode == RedactionMode.Manual) clearManualRedactionPage(review) else review
        }
    }

    fun beginSafeShareApply() {
        val current = mutableState.value as? ScreenState.Result ?: return
        val review = current.safeShareState as? SafeShareState.Reviewing ?: return
        val request = activeSafeShareRequest ?: return
        val selected = review.regions.filter(RedactionRegion::selected)
        val strokesByPage =
            review.strokesByPage.takeIf { request.mode == RedactionMode.Manual }.orEmpty()
        if (
            (request.mode == RedactionMode.Automatic && selected.isEmpty()) ||
                (request.mode == RedactionMode.Manual && strokesByPage.isEmpty()) ||
                !isSafeShareRequestCurrent(request, current)
        ) {
            return
        }
        val regionsByPage =
            selected.groupBy(RedactionRegion::page).mapValues { (_, regions) ->
                regions.map(RedactionRegion::bounds)
            }
        val generation = beginRouteMutation()
        savedStateHandle[SAFE_SHARE_ACTIVE_KEY] = true
        mutableState.value = current.copy(safeShareState = SafeShareState.Applying)
        documentActionJob =
            viewModelScope.launch {
                var candidate: CachedScan? = null
                var checkpointCommitted = false
                var thumbnail: Bitmap? = null
                var pendingThumbnail: Bitmap? = null
                var warnings: List<UiMessage> = emptyList()
                try {
                    val build =
                        withContext(Dispatchers.IO) {
                            val operationContext = currentCoroutineContext()
                            storage.createRedactedVariant(
                                source = current.scan.cached,
                                regionsByPage = regionsByPage,
                                strokesByPage = strokesByPage,
                                isCancelled = { !operationContext.isActive },
                            ).also { candidate = it.cached }
                        }
                    if (!build.pdf.targetMet) {
                        warnings = listOf(pdfSizeTargetWarning(build.pdf))
                    }
                    thumbnail =
                        withPreviewHandoff(
                            load = {
                                storage.loadThumbnail(
                                    build.cached.pages[request.selectedPage],
                                    RESULT_PREVIEW_SIZE,
                                )
                            },
                            recycle = Bitmap::recycle,
                        ).also { pendingThumbnail = it }
                    when (persistResultCheckpoint(generation, build.cached.baseName)) {
                        ResultActivation.Applied -> checkpointCommitted = true
                        ResultActivation.Rejected,
                        ResultActivation.Stale,
                        ->
                            return@launch restoreSafeShareApplyFailure(
                                current.scan.cached,
                                generation,
                                candidate,
                            )
                    }
                    val saved =
                        withContext(NonCancellable + Dispatchers.IO) {
                            completeDerivedCandidate(build.cached, warnings)
                        }
                    routeMutationMutex.withLock {
                        if (routeMutationGate.isCurrent(generation)) {
                            try {
                                publishResult(
                                    ScreenState.Result(
                                        scan = saved,
                                        thumbnail = thumbnail,
                                        selectedPageIndex = request.selectedPage,
                                    ),
                                )
                            } finally {
                                if ((mutableState.value as? ScreenState.Result)?.thumbnail === pendingThumbnail) {
                                    pendingThumbnail = null
                                }
                            }
                            savedStateHandle[SAFE_SHARE_ACTIVE_KEY] = false
                        }
                    }
                } catch (cancellation: CancellationException) {
                    if (!checkpointCommitted) {
                        candidate?.let { discardAppearanceVariantUnlessActive(it) }
                    }
                    throw cancellation
                } catch (_: Exception) {
                    if (!checkpointCommitted) {
                        restoreSafeShareApplyFailure(current.scan.cached, generation, candidate)
                    } else {
                        val recovered =
                            try {
                                withContext(NonCancellable + Dispatchers.IO) {
                                    candidate?.let {
                                        completeDerivedCandidate(
                                            it,
                                            warnings + UiMessage(R.string.state_update_failed),
                                        )
                                    }
                                }
                            } catch (_: Exception) {
                                null
                            }
                        routeMutationMutex.withLock {
                            if (routeMutationGate.isCurrent(generation) && recovered != null) {
                                try {
                                    publishResult(
                                        ScreenState.Result(
                                            scan = recovered,
                                            thumbnail = thumbnail,
                                            selectedPageIndex = request.selectedPage,
                                        ),
                                    )
                                } finally {
                                    if ((mutableState.value as? ScreenState.Result)?.thumbnail === pendingThumbnail) {
                                        pendingThumbnail = null
                                    }
                                }
                                savedStateHandle[SAFE_SHARE_ACTIVE_KEY] = false
                            } else if (routeMutationGate.isCurrent(generation)) {
                                persistRoute(ROUTE_FAILURE)
                                mutableState.value =
                                    ScreenState.Failure(UiMessage(R.string.state_update_failed))
                            }
                        }
                    }
                } finally {
                    pendingThumbnail?.recycle()
                    documentActionJob = null
                }
            }
    }

    fun cancelSafeShare() {
        val current = mutableState.value as? ScreenState.Result ?: return
        val safeShareState = current.safeShareState ?: return
        if (safeShareState == SafeShareState.Applying) return
        invalidateDocumentAction(OcrSnapshotInvalidation.Cancellation)
        mutableState.value = current.copy(safeShareState = null, safeShareScope = null)
    }

    private inline fun updateSafeShareReview(
        update: (SafeShareRequest, SafeShareState.Reviewing) -> SafeShareState.Reviewing,
    ) {
        val current = mutableState.value as? ScreenState.Result ?: return
        val review = current.safeShareState as? SafeShareState.Reviewing ?: return
        val request = activeSafeShareRequest ?: return
        if (!isSafeShareRequestCurrent(request, current)) return
        mutableState.value = current.copy(safeShareState = update(request, review))
    }

    private fun isSafeShareRequestCurrent(
        request: SafeShareRequest,
        current: ScreenState.Result,
    ): Boolean =
        activeSafeShareRequest == request &&
            current.safeShareScope == request.scope &&
            request.matches(
                current.scan.cached.baseName,
                current.scan.cached.entryId,
                request.scope,
                resolvedPageIndex(
                    current.selectedPageIndex,
                    current.scan.cached.pages.size,
                ),
                documentActionGeneration,
                request.mode,
            )

    private fun isCleanWhiteboardRequestCurrent(
        request: CleanWhiteboardRequest,
        current: ScreenState.Result,
    ): Boolean =
        activeCleanWhiteboardRequest == request &&
            request.matches(
                current.scan.cached.baseName,
                current.scan.cached.entryId,
                request.scope,
                resolvedPageIndex(
                    current.selectedPageIndex,
                    current.scan.cached.pages.size,
                ),
                documentActionGeneration,
            )

    fun runDocumentAction(action: DocumentAction) {
        val current = mutableState.value as? ScreenState.Result ?: return
        if (
            action == DocumentAction.SafeShare ||
                action == DocumentAction.RedactDocument ||
                action == DocumentAction.CleanWhiteboard ||
                action == DocumentAction.ManualCleanup
        ) {
            return
        }
        val entryId = current.scan.cached.entryId ?: return
        if (current.resultActionsBlocked || current.documentActionState != null) return
        val pageIndex = resolvedPageIndex(current.selectedPageIndex, current.scan.cached.pages.size)
        val request =
            DocumentActionRequest(
                cacheId = current.scan.cached.baseName,
                entryId = entryId,
                pageIndex = pageIndex,
                action = action,
                generation = nextDocumentActionGeneration(),
            )
        activeDocumentActionRequest = request
        val ocrScript = currentResolvedOcrScript()
        val ownedSnapshot =
            if (action == DocumentAction.DetectCodes) {
                null
            } else {
                ocrSnapshotOwner.current(request.cacheId, request.entryId, ocrScript)
            }
        val ocrSnapshotGeneration =
            if (action != DocumentAction.DetectCodes && ownedSnapshot == null) {
                ocrSnapshotOwner.begin()
            } else {
                null
            }
        documentTextExportWriteStarted = false
        mutableState.value =
            current.copy(documentActionState = DocumentActionState.Processing(action))
        documentActionJob =
            viewModelScope.launch {
                var extractedSnapshot: DocumentOcrSnapshot? = null
                val state =
                    try {
                        val output =
                            withContext(Dispatchers.IO) {
                                when (action) {
                                    DocumentAction.DetectCodes ->
                                        documentActionProcessor.detectCodes(
                                            current.scan.cached.pages[pageIndex],
                                        )
                                    DocumentAction.SafeShare,
                                    DocumentAction.RedactDocument,
                                    DocumentAction.CleanWhiteboard,
                                    DocumentAction.ManualCleanup,
                                    -> error("unreachable")
                                    DocumentAction.ExtractText,
                                    DocumentAction.FindText,
                                    DocumentAction.ReadAloud,
                                    DocumentAction.ReceiptDetails,
                                    DocumentAction.CreateContact,
                                    -> {
                                        val snapshot =
                                            ownedSnapshot
                                                ?: documentActionProcessor.extractOcr(
                                                    current.scan.cached.pages,
                                                    ocrScript,
                                                ).also { extractedSnapshot = it }
                                        when (action) {
                                            DocumentAction.ExtractText -> documentText(snapshot)
                                            DocumentAction.FindText ->
                                                DocumentActionOutput.FindReady(ocrScript)
                                            DocumentAction.ReadAloud ->
                                                DocumentActionOutput.Speech(ocrScript, documentText(snapshot))
                                            DocumentAction.ReceiptDetails ->
                                                EntityCandidates(
                                                    buildDocumentEntityCandidates(snapshot.elements),
                                                )
                                            DocumentAction.CreateContact ->
                                                EntityCandidates(
                                                    buildDocumentEntityCandidates(snapshot.elements)
                                                        .filter { candidate ->
                                                            candidate.kind ==
                                                                DocumentEntityKind.Email ||
                                                                candidate.kind ==
                                                                DocumentEntityKind.Phone
                                                        },
                                                )
                                            DocumentAction.DetectCodes -> error("unreachable")
                                            DocumentAction.SafeShare,
                                            DocumentAction.RedactDocument,
                                            DocumentAction.CleanWhiteboard,
                                            DocumentAction.ManualCleanup,
                                            -> error("unreachable")
                                        }
                                    }
                                }
                            }
                        DocumentActionState.Completed(output, action = action)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (failure: Exception) {
                        val message =
                            when (documentActionFailureKind(failure)) {
                                DocumentActionFailureKind.ModelUnavailable ->
                                    R.string.document_action_model_unavailable
                                DocumentActionFailureKind.Failed -> R.string.document_action_failed
                            }
                        DocumentActionState.Failed(UiMessage(message))
                    }
                val latest = mutableState.value as? ScreenState.Result ?: return@launch
                if (
                    isDocumentActionRequestCurrent(request, latest)
                ) {
                    if (
                        extractedSnapshot != null &&
                            !ocrSnapshotOwner.publish(
                                checkNotNull(ocrSnapshotGeneration),
                                request.cacheId,
                                request.entryId,
                                ocrScript,
                                checkNotNull(extractedSnapshot),
                            )
                    ) {
                        return@launch
                    }
                    mutableState.value = latest.copy(documentActionState = state)
                }
                if (activeDocumentActionRequest == request) documentActionJob = null
            }
    }

    fun runCleanWhiteboard(scope: SafeShareScope) {
        val current = mutableState.value as? ScreenState.Result ?: return
        val entryId = current.scan.cached.entryId ?: return
        if (current.resultActionsBlocked || current.documentActionState != null || !current.canCleanWhiteboard) {
            return
        }
        val selectedPage =
            resolvedPageIndex(current.selectedPageIndex, current.scan.cached.pages.size)
        val request =
            CleanWhiteboardRequest(
                cacheId = current.scan.cached.baseName,
                entryId = entryId,
                scope = scope,
                selectedPage = selectedPage,
                generation = nextDocumentActionGeneration(),
            )
        activeCleanWhiteboardRequest = request
        mutableState.value =
            current.copy(
                documentActionState =
                    DocumentActionState.Processing(DocumentAction.CleanWhiteboard),
            )
        documentActionJob =
            viewModelScope.launch {
                withPreviewHandoff(
                    load = {
                        try {
                            cleanWhiteboardPreview(current, request.selectedPage)
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (_: Exception) {
                            null
                        }
                    },
                    recycle = { it.recycle() },
                ) { output ->
                    val latest = mutableState.value as? ScreenState.Result
                    if (output != null && latest != null && isCleanWhiteboardRequestCurrent(request, latest)) {
                        mutableState.value =
                            latest.copy(
                                documentActionState =
                                    DocumentActionState.Completed(
                                        output,
                                        action = DocumentAction.CleanWhiteboard,
                                    ),
                            )
                        true
                    } else {
                        if (latest != null && isCleanWhiteboardRequestCurrent(request, latest)) {
                            mutableState.value =
                                latest.copy(
                                    documentActionState =
                                        DocumentActionState.Failed(
                                            UiMessage(R.string.document_action_failed),
                                        ),
                                )
                        }
                        false
                    }
                }
                if (activeCleanWhiteboardRequest == request) documentActionJob = null
            }
    }

    private suspend fun cleanWhiteboardPreview(
        current: ScreenState.Result,
        pageIndex: Int,
    ): DocumentActionOutput.WhiteboardPreview {
        val cached = current.scan.cached
        val source = cached.sourcePages.getOrNull(pageIndex)
            ?: throw IOException("Cached scan has no whiteboard source")
        val appearance = cleanWhiteboardAppearanceSettings()
        val operationContext = currentCoroutineContext()
        var before: Bitmap? = null
        var sourcePreview: Bitmap? = null
        var after: Bitmap? = null
        return try {
            before = storage.loadThumbnail(cached.pages[pageIndex], RESULT_PREVIEW_SIZE)
                ?: throw IOException("Whiteboard before preview is unavailable")
            sourcePreview = storage.loadThumbnail(source, RESULT_PREVIEW_SIZE)
                ?: throw IOException("Whiteboard source preview is unavailable")
            after = sourcePreview.copy(Bitmap.Config.ARGB_8888, true)
                ?: throw IOException("Whiteboard after preview is unavailable")
            applyScanAppearance(checkNotNull(after), appearance.selected()) {
                !operationContext.isActive
            }
            DocumentActionOutput.WhiteboardPreview(checkNotNull(before), checkNotNull(after), appearance)
        } catch (failure: Throwable) {
            before?.recycle()
            after?.recycle()
            throw failure
        } finally {
            sourcePreview?.recycle()
        }
    }

    fun beginCleanWhiteboardApply() {
        val current = mutableState.value as? ScreenState.Result ?: return
        val completed = current.documentActionState as? DocumentActionState.Completed ?: return
        val preview = completed.output as? DocumentActionOutput.WhiteboardPreview ?: return
        val request = activeCleanWhiteboardRequest ?: return
        if (
            completed.action != DocumentAction.CleanWhiteboard ||
                current.resultActionsBlocked ||
                current.scan.cached.entryId == null ||
                cleanWhiteboardApplyJob?.isActive == true ||
                !isCleanWhiteboardRequestCurrent(request, current)
        ) {
            return
        }
        applyCleanWhiteboard(current, request, preview.appearance)
    }

    private fun applyCleanWhiteboard(
        current: ScreenState.Result,
        request: CleanWhiteboardRequest,
        appearance: ScanAppearanceSettings,
    ) {
        val source = current.scan.cached
        val generation = beginRouteMutation()
        mutableState.value =
            current.copy(
                documentActionState =
                    DocumentActionState.Processing(DocumentAction.CleanWhiteboard),
            )
        cleanWhiteboardApplyJob =
            viewModelScope.launch {
                var candidate: CachedScan? = null
                var checkpointCommitted = false
                var thumbnail: Bitmap? = null
                var pendingThumbnail: Bitmap? = null
                var warnings: List<UiMessage> = emptyList()
                try {
                    val build =
                        withContext(Dispatchers.IO) {
                            val operationContext = currentCoroutineContext()
                            storage.createAppearanceVariant(
                                source = source,
                                appearanceSettings = appearance,
                                pdfSizeTarget = source.pdfSizeTarget,
                                selectedPageIndex =
                                    request.selectedPage.takeIf {
                                        request.scope == SafeShareScope.SelectedPage
                                    },
                                restoreSettingsOnActivation = false,
                                isCancelled = { !operationContext.isActive },
                            ).also { candidate = it.cached }
                        }
                    if (!build.pdf.targetMet) warnings = listOf(pdfSizeTargetWarning(build.pdf))
                    thumbnail =
                        withPreviewHandoff(
                            load = {
                                storage.loadThumbnail(
                                    build.cached.pages[request.selectedPage],
                                    RESULT_PREVIEW_SIZE,
                                )
                            },
                            recycle = Bitmap::recycle,
                        ).also { pendingThumbnail = it }
                    when (persistResultCheckpoint(generation, build.cached.baseName)) {
                        ResultActivation.Applied -> checkpointCommitted = true
                        ResultActivation.Rejected,
                        ResultActivation.Stale,
                        -> {
                            restoreWhiteboardApplyFailure(source, candidate)
                            return@launch
                        }
                    }
                    withContext(NonCancellable) {
                        val saved =
                            withContext(Dispatchers.IO) {
                                completeEditedAppearanceCandidate(build.cached, warnings)
                            }
                        routeMutationMutex.withLock {
                            try {
                                publishResult(
                                    ScreenState.Result(
                                        scan = saved,
                                        thumbnail = thumbnail,
                                        selectedPageIndex = request.selectedPage,
                                    ),
                                )
                            } finally {
                                if ((mutableState.value as? ScreenState.Result)?.thumbnail === pendingThumbnail) {
                                    pendingThumbnail = null
                                }
                            }
                        }
                    }
                } catch (cancellation: CancellationException) {
                    withContext(NonCancellable) {
                        if (!checkpointCommitted) restoreWhiteboardApplyFailure(source, candidate)
                    }
                    throw cancellation
                } catch (_: Exception) {
                    if (!checkpointCommitted) {
                        restoreWhiteboardApplyFailure(source, candidate)
                    } else {
                        try {
                            recoverCommittedWhiteboardApply(
                                candidate,
                                warnings,
                                thumbnail,
                                request.selectedPage,
                            )
                        } finally {
                            if ((mutableState.value as? ScreenState.Result)?.thumbnail === pendingThumbnail) {
                                pendingThumbnail = null
                            }
                        }
                    }
                } finally {
                    pendingThumbnail?.recycle()
                    if (cleanWhiteboardApplyJob === currentCoroutineContext()[Job]) {
                        cleanWhiteboardApplyJob = null
                    }
                }
            }
    }

    private suspend fun restoreWhiteboardApplyFailure(
        source: CachedScan,
        candidate: CachedScan?,
    ) {
        candidate?.let { discardAppearanceVariantUnlessActive(it) }
        routeMutationMutex.withLock {
            val current = mutableState.value as? ScreenState.Result ?: return@withLock
            if (
                current.scan.cached.baseName != source.baseName ||
                    current.scan.cached.entryId != source.entryId ||
                    current.documentActionState !=
                    DocumentActionState.Processing(DocumentAction.CleanWhiteboard)
            ) {
                return@withLock
            }
            mutableState.value =
                current.copy(
                    documentActionState =
                        DocumentActionState.Failed(UiMessage(R.string.document_action_failed)),
                )
        }
    }

    private suspend fun recoverCommittedWhiteboardApply(
        candidate: CachedScan?,
        warnings: List<UiMessage>,
        thumbnail: Bitmap?,
        selectedPage: Int,
    ) =
        withContext(NonCancellable) {
            val recovered =
                try {
                    withContext(Dispatchers.IO) {
                        candidate?.let {
                            completeEditedAppearanceCandidate(
                                it,
                                warnings + UiMessage(R.string.state_update_failed),
                            )
                        }
                    }
                } catch (_: Exception) {
                    null
                }
            routeMutationMutex.withLock {
                if (recovered != null) {
                    publishResult(
                        ScreenState.Result(
                            scan = recovered,
                            thumbnail = thumbnail,
                            selectedPageIndex = selectedPage,
                        ),
                    )
                } else {
                    persistRoute(ROUTE_FAILURE)
                    mutableState.value =
                        ScreenState.Failure(UiMessage(R.string.state_update_failed))
                }
            }
        }

    suspend fun findDocumentText(query: String): List<TextMatch> {
        if (query.length !in 1..MAX_FIND_QUERY_CHARACTERS) return emptyList()
        val current = mutableState.value as? ScreenState.Result ?: return emptyList()
        val completed = current.documentActionState as? DocumentActionState.Completed
            ?: return emptyList()
        val find = completed.output as? DocumentActionOutput.FindReady ?: return emptyList()
        val request = activeDocumentActionRequest ?: return emptyList()
        if (
            request.action != DocumentAction.FindText ||
                !isDocumentActionRequestCurrent(request, current)
        ) {
            return emptyList()
        }
        val snapshot =
            ocrSnapshotOwner.current(request.cacheId, request.entryId, find.script)
                ?: return emptyList()
        val matches =
            try {
                withContext(Dispatchers.Default) { findText(snapshot, query) }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: IllegalArgumentException) {
                return emptyList()
            }
        val latest = mutableState.value as? ScreenState.Result ?: return emptyList()
        return matches.takeIf {
            activeDocumentActionRequest == request &&
                isDocumentActionRequestCurrent(request, latest) &&
                (latest.documentActionState as? DocumentActionState.Completed)?.output == find &&
                ocrSnapshotOwner.current(request.cacheId, request.entryId, find.script) === snapshot
        } ?: emptyList()
    }

    fun currentReadAloudText(): String? {
        val current = mutableState.value as? ScreenState.Result ?: return null
        val completed = current.documentActionState as? DocumentActionState.Completed ?: return null
        val speech = completed.output as? DocumentActionOutput.Speech ?: return null
        if (!speech.hasText) return null
        val request = activeDocumentActionRequest ?: return null
        if (
            request.action != DocumentAction.ReadAloud ||
                !isDocumentActionRequestCurrent(request, current)
        ) {
            return null
        }
        ocrSnapshotOwner.current(request.cacheId, request.entryId, speech.script) ?: return null
        return speech.utterance
    }

    private fun documentText(snapshot: DocumentOcrSnapshot): DocumentActionOutput.Text {
        val localized = getApplication<Application>().withAppLanguage()
        return buildDocumentText(snapshot.pageTexts) { page ->
            localized.getString(R.string.document_action_page, page)
        }
    }

    suspend fun beginDocumentTextExport(): DocumentActionRequest? {
        val current = mutableState.value as? ScreenState.Result ?: return null
        val completed = current.documentActionState as? DocumentActionState.Completed ?: return null
        val output = completed.output as? DocumentActionOutput.Text ?: return null
        val request = activeDocumentActionRequest ?: return null
        if (
            output.value.isEmpty() ||
                request.action != DocumentAction.ExtractText ||
                !isDocumentActionRequestCurrent(request, current)
        ) {
            return null
        }
        mutableState.value = current.copy(documentActionState = DocumentActionState.Exporting(output))
        val staged =
            try {
                documentTextExportSavedState.saveLaunch(request, output)
            } catch (cancellation: CancellationException) {
                val latest = mutableState.value as? ScreenState.Result
                if (activeDocumentActionRequest == request &&
                    latest?.documentActionState == DocumentActionState.Exporting(output)
                ) {
                    mutableState.value = latest.copy(documentActionState = completed)
                }
                throw cancellation
            }
        val latest = mutableState.value as? ScreenState.Result
        if (!staged || activeDocumentActionRequest != request ||
            latest?.documentActionState != DocumentActionState.Exporting(output)
        ) {
            if (staged) documentTextExportSavedState.clear(request)
            if (activeDocumentActionRequest == request &&
                latest?.documentActionState == DocumentActionState.Exporting(output)
            ) {
                mutableState.value = latest.copy(documentActionState = completed)
            }
            return null
        }
        documentTextExportWriteStarted = false
        return request
    }

    fun documentTextExportDestinationCancelled(
        request: DocumentActionRequest,
    ): DocumentTextExportDisposition = documentTextExportSavedState.submitResult(request) {
        cancelDocumentTextExportNow(request)
    }

    private fun cancelDocumentTextExportNow(
        request: DocumentActionRequest,
    ): DocumentTextExportDisposition {
        val current = mutableState.value as? ScreenState.Result
            ?: return DocumentTextExportDisposition.DefiniteStale
        val exporting = current.documentActionState as? DocumentActionState.Exporting
            ?: return DocumentTextExportDisposition.DefiniteStale
        if (
            activeDocumentActionRequest != request ||
                documentTextExportWriteStarted ||
                !isDocumentActionRequestCurrent(request, current)
        ) {
            return DocumentTextExportDisposition.DefiniteStale
        }
        mutableState.value =
            current.copy(documentActionState = DocumentActionState.Completed(exporting.output))
        documentTextExportSavedState.clear(request)
        clearOcrSnapshot(OcrSnapshotInvalidation.Cancellation)
        return DocumentTextExportDisposition.Accepted
    }

    fun exportDocumentText(
        request: DocumentActionRequest,
        destination: Uri,
        returnedFlags: Int,
    ): DocumentTextExportDisposition = documentTextExportSavedState.submitResult(request) {
        exportDocumentTextNow(request, destination, returnedFlags)
    }

    private fun exportDocumentTextNow(
        request: DocumentActionRequest,
        destination: Uri,
        returnedFlags: Int,
    ): DocumentTextExportDisposition {
        val current = mutableState.value as? ScreenState.Result
            ?: return DocumentTextExportDisposition.DefiniteStale
        val exporting = current.documentActionState as? DocumentActionState.Exporting
            ?: return DocumentTextExportDisposition.DefiniteStale
        if (
            activeDocumentActionRequest != request ||
                documentTextExportWriteStarted ||
                !isDocumentActionRequestCurrent(request, current)
        ) {
            return DocumentTextExportDisposition.DefiniteStale
        }
        val selection =
            try {
                DocumentTextExportSelection(request, destination.toString(), returnedFlags)
            } catch (_: IllegalArgumentException) {
                documentTextExportSavedState.clear(request)
                mutableState.value =
                    current.copy(documentActionState = completedDocumentTextExport(exporting.output, false))
                return DocumentTextExportDisposition.Accepted
            }
        if (!documentTextExportSavedState.saveSelection(selection)) {
            documentTextExportSavedState.clear(request)
            mutableState.value =
                current.copy(documentActionState = completedDocumentTextExport(exporting.output, false))
            return DocumentTextExportDisposition.Accepted
        }
        startDocumentTextExportWrite(PendingDocumentTextExport(request, exporting.output), selection)
        return DocumentTextExportDisposition.Accepted
    }

    private fun resumePendingDocumentTextExportSelection() {
        val selection = documentTextExportSavedState.pendingSelection() ?: return
        val current = mutableState.value as? ScreenState.Result ?: return
        val exporting = current.documentActionState as? DocumentActionState.Exporting ?: return
        val pending = PendingDocumentTextExport(selection.request, exporting.output)
        if (documentTextExportWriteStarted || activeDocumentActionRequest != pending.request ||
            current.documentActionState != DocumentActionState.Exporting(pending.output) ||
            !isDocumentActionRequestCurrent(pending.request, current)
        ) return
        startDocumentTextExportWrite(pending, selection)
    }

    private fun startDocumentTextExportWrite(
        pending: PendingDocumentTextExport,
        selection: DocumentTextExportSelection,
    ) {
        val request = pending.request
        documentTextExportWriteStarted = true
        documentActionJob =
            viewModelScope.launch {
                val saved =
                    try {
                        withContext(Dispatchers.IO) {
                            val resolver = getApplication<Application>().contentResolver
                            val destination = Uri.parse(selection.uri)
                            val ownedAuthority = "${getApplication<Application>().packageName}.fileprovider"
                            if (destination.authority.equals(ownedAuthority, ignoreCase = true)) {
                                return@withContext false
                            }
                            val mimeType = resolver.getType(destination)
                            if (
                                !isSafeTextExportDestination(
                                    scheme = destination.scheme,
                                    authority = destination.authority,
                                    path = destination.path,
                                    query = destination.query,
                                    fragment = destination.fragment,
                                    uriLength = destination.toString().length,
                                    mimeType = mimeType,
                                    writeGranted =
                                        selection.grantFlags and
                                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0,
                                    ownedAuthority = ownedAuthority,
                                )
                            ) {
                                false
                            } else {
                                val operationContext = currentCoroutineContext()
                                writeDocumentTextToDestination(
                                    text = pending.output.value,
                                    openOutputStream = { mode ->
                                        resolver.openOutputStream(destination, mode)
                                    },
                                ) {
                                    !operationContext.isActive
                                }
                            }
                        }
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (_: Exception) {
                        false
                    }
                val latest = mutableState.value as? ScreenState.Result ?: return@launch
                if (
                    isDocumentActionRequestCurrent(request, latest) &&
                        latest.documentActionState is DocumentActionState.Exporting
                ) {
                    mutableState.value =
                        latest.copy(
                            documentActionState = completedDocumentTextExport(pending.output, saved),
                        )
                }
                documentTextExportSavedState.clear(request)
                if (activeDocumentActionRequest == request) documentActionJob = null
            }
    }

    fun dismissDocumentAction() {
        val current = mutableState.value as? ScreenState.Result ?: return
        if (!documentActionDismissAllowed(current.documentActionState)) return
        invalidateDocumentAction(OcrSnapshotInvalidation.Cancellation)
        if (current.documentActionState != null) {
            mutableState.value = current.copy(documentActionState = null)
        }
    }

    private fun nextDocumentActionGeneration(): Long {
        check(documentActionGeneration < Long.MAX_VALUE) {
            "Document action generation exhausted"
        }
        documentActionGeneration += 1L
        return documentActionGeneration
    }

    private fun isDocumentActionRequestCurrent(
        request: DocumentActionRequest,
        current: ScreenState.Result,
    ): Boolean =
        request.matches(
            cacheId = current.scan.cached.baseName,
            entryId = current.scan.cached.entryId,
            pageIndex =
                resolvedPageIndex(
                    current.selectedPageIndex,
                    current.scan.cached.pages.size,
                ),
            action = request.action,
            generation = documentActionGeneration,
        )

    fun saveCurrentOutputs(target: SaveNowTarget) {
        val current = mutableState.value as? ScreenState.Result ?: return
        if (target in saveNowTargets(current.scan)) saveOutputs(target, currentSettings())
    }

    private fun saveOutputs(target: SaveNowTarget, settings: AppSettings, automatic: Boolean = false) {
        val current = mutableState.value as? ScreenState.Result ?: return
        if (current.resultActionsBlocked) return
        val entryId = current.scan.cached.entryId ?: return
        val action = resultSaveGate.begin(current.scan.cached.baseName, entryId) ?: return
        clearOcrSnapshot(OcrSnapshotInvalidation.ResultMutation)
        mutableState.value = current.copy(outputSaveInProgress = true)
        outputSaveJob =
            viewModelScope.launch {
                try {
                    val result =
                        withContext(Dispatchers.IO) {
                            if (automatic) {
                                finishAutomaticSave(PendingAutomaticSave(action.cacheId, entryId, target), settings)
                            } else {
                                saveCurrentOutputs(current.scan, target, settings)
                                    .also { settingsStore.forgetAutomaticSave(action.cacheId) }
                            }
                        }
                    val latest = mutableState.value as? ScreenState.Result ?: return@launch
                    val latestEntryId = latest.scan.cached.entryId ?: return@launch
                    if (
                        !resultSaveGate.isCurrent(
                            action,
                            latest.scan.cached.baseName,
                            latestEntryId,
                        )
                    ) {
                        return@launch
                    }
                    val saved = matchingSavedScan(result.scan, action)
                    val warnings =
                        mergeSaveNowWarnings(
                            latest.scan.warnings,
                            result.successful,
                            reloadSucceeded = saved != null,
                            added =
                                saved?.warnings.orEmpty() + result.warnings +
                                listOfNotNull(
                                    UiMessage(R.string.state_update_failed).takeIf { saved == null },
                                ),
                        )
                    mutableState.value =
                        latest.copy(
                            scan = (saved ?: latest.scan).copy(warnings = warnings),
                            outputSaveInProgress = false,
                        )
                    refreshRecentCache(action.cacheId)
                } finally {
                    val latest = mutableState.value as? ScreenState.Result
                    val latestEntryId = latest?.scan?.cached?.entryId
                    if (
                        latest != null &&
                            latestEntryId != null &&
                            resultSaveGate.isCurrent(
                                action,
                                latest.scan.cached.baseName,
                                latestEntryId,
                            )
                    ) {
                        mutableState.value = latest.copy(outputSaveInProgress = false)
                    }
                    resultSaveGate.complete(action)
                }
            }
    }

    private suspend fun finishAutomaticSave(
        pending: PendingAutomaticSave,
        settings: AppSettings,
        background: Boolean = false,
    ): OutputSaveResult = automaticSaveMutex.withLock {
        val scan = try {
            val saved = storage.openSavedScan(pending.cacheId)?.takeIf { it.cached.entryId == pending.entryId }
            if (saved != null && (!saved.outputMetadataValid || storage.isProvisionalCacheEntry(saved.cached))) {
                return@withLock OutputSaveResult(saved, emptySet(), listOf(UiMessage(R.string.state_update_failed)))
            }
            saved
        } catch (_: IOException) {
            return@withLock OutputSaveResult(null, emptySet(), listOf(UiMessage(R.string.state_update_failed)))
        }
        if (settingsStore.pendingAutomaticSave() != pending) {
            return@withLock OutputSaveResult(scan, emptySet(), emptyList())
        }
        val target = scan?.let { unfinishedAutomaticSave(it, pending.target) }
        val result = if (target == null) {
            OutputSaveResult(scan, emptySet(), emptyList())
        } else {
            saveCurrentOutputs(checkNotNull(scan), target, settings)
        }
        // Keep unseen failures for the next launch. Visible failures offer a manual retry.
        if (!background || result.warnings.isEmpty()) settingsStore.forgetAutomaticSave(pending.cacheId)
        result
    }

    /** Finishes an automatic save that stopped because the app was closed right after a scan. */
    private fun resumeAutomaticSave() {
        viewModelScope.launch {
            val pending =
                withContext(Dispatchers.IO) { settingsStore.pendingAutomaticSave() } ?: return@launch
            val shown = (mutableState.value as? ScreenState.Result)?.scan
            if (
                shown?.cached?.baseName == pending.cacheId &&
                    shown.cached.entryId == pending.entryId
            ) {
                saveOutputs(pending.target, currentSettings(), automatic = true)
                return@launch
            }
            withContext(Dispatchers.IO) {
                finishAutomaticSave(pending, currentSettings(), background = true)
            }
            refreshRecentCache(
                protectedCacheId =
                    (mutableState.value as? ScreenState.Result)?.scan?.cached?.baseName,
            )
        }
    }

    fun navigateBack() {
        if (!navigationBootstrapComplete) return
        if (cleanWhiteboardApplyJob?.isActive == true) return
        recentActionGate.invalidate()
        val current = mutableState.value
        val safeShareState = (current as? ScreenState.Result)?.safeShareState
        if (safeShareState != null) return
        if (current is ScreenState.Recent && current.deletionInProgress) return
        if (current is ScreenState.Processing && !current.canNavigateBack) {
            return
        }
        completeScannerLaunch()
        refreshRecentScreen()
    }

    fun openRecentScan(cacheId: String) {
        val current = mutableState.value as? ScreenState.Recent ?: return
        if (current.deletionInProgress || current.scans.none { it.cacheId == cacheId }) return
        val generation = beginRouteMutation()
        recentJob =
            viewModelScope.launch {
                if (
                    clearCheckpointAndPublish(generation) {
                        persistRoute(ROUTE_RECENT)
                        mutableState.value =
                            ScreenState.Processing(
                                UiMessage(R.string.opening_document),
                                canNavigateBack = true,
                            )
                    } != CheckpointMutationResult.Applied
                ) {
                    return@launch
                }
                val result = loadCachedResult(cacheId)
                val activation =
                    result?.let { activateCachedResult(generation, cacheId, it) }
                if (result == null || activation == ResultActivation.Rejected) {
                    showRecentResult(
                        generation = generation,
                        message = UiMessage(R.string.recent_scan_unavailable),
                    )
                }
            }
    }

    fun deleteRecentScan(request: OutputDeleteRequest) {
        val current = mutableState.value as? ScreenState.Recent ?: return
        val scan = current.scans.firstOrNull { it.cacheId == request.cacheId } ?: return
        if (!recentDeleteRequestAvailable(scan, request) || current.deletionInProgress) return
        val generation = beginRouteMutation()
        val deletion = recentDeletionGate.begin(request.cacheId)
        mutableState.value = current.copy(deletionInProgress = true)
        recentJob =
            viewModelScope.launch {
                try {
                    if (
                        clearCheckpointAndPublish(
                            generation = generation,
                            onFailure = {
                                persistRoute(ROUTE_RECENT)
                                mutableState.value =
                                    current.copy(
                                        message = UiMessage(R.string.state_update_failed),
                                        deletionInProgress = false,
                                    )
                            },
                            onSuccess = { persistRoute(ROUTE_RECENT) },
                        ) != CheckpointMutationResult.Applied
                    ) {
                        return@launch
                    }
                    val result =
                        try {
                            withContext(Dispatchers.IO) {
                                settingsStore.forgetAutomaticSave(request.cacheId)
                                val result =
                                    if (request.target == RecentDeleteTarget.RemoveFromRecent) {
                                        if (storage.removeRecentPreview(request)) {
                                            OutputDeleteOperationResult.Completed
                                        } else {
                                            OutputDeleteOperationResult.Failed
                                        }
                                    } else {
                                        storage.deleteDurableOutputs(
                                            request,
                                            deleteRecentCache = true,
                                        )
                                    }
                                if (request.target != RecentDeleteTarget.RemoveFromRecent) {
                                    reconcilePdfTreeGrantsAfterOutputChange()
                                }
                                result
                            }
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (_: Exception) {
                            OutputDeleteOperationResult.Failed
                        }
                    if (
                        !routeMutationGate.isCurrent(generation) ||
                        !recentDeletionGate.isCurrent(deletion)
                    ) {
                        return@launch
                    }
                    showRecentResult(
                        generation = generation,
                        message = recentDeleteMessage(result),
                    )
                } finally {
                    recentDeletionGate.complete(deletion)
                }
            }
    }

    fun beginRecentShare(cacheId: String): RecentAction? {
        val current = mutableState.value as? ScreenState.Recent ?: return null
        if (current.deletionInProgress) return null
        val scan = current.scans.firstOrNull { it.cacheId == cacheId } ?: return null
        return recentActionGate.begin(cacheId, scan.entryId)
    }

    suspend fun recentScanForShare(action: RecentAction): SavedScan? =
        try {
            withContext(Dispatchers.IO) {
                storage.openSavedScan(action.cacheId)?.takeIf {
                    it.cached.entryId == action.entryId
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        }

    fun claimRecentShare(action: RecentAction): Boolean {
        if (!isRecentShareCurrent(action)) {
            return false
        }
        recentActionGate.invalidate()
        return true
    }

    fun recentShareUnavailable(action: RecentAction): Boolean {
        if (!claimRecentShare(action)) {
            return false
        }
        refreshRecentScreen(message = UiMessage(R.string.recent_scan_unavailable))
        return true
    }

    private fun isRecentShareCurrent(action: RecentAction): Boolean {
        val current = mutableState.value as? ScreenState.Recent ?: return false
        return recentActionGate.isCurrent(
            action,
            current.scans.map { it.cacheId to it.entryId },
        )
    }

    suspend fun loadThumbnail(page: File): Bitmap? =
        withPreviewHandoff(
            load = { storage.loadThumbnail(page, PAGE_THUMBNAIL_SIZE) },
            recycle = Bitmap::recycle,
        )

    private fun restoreNavigation() {
        val generation =
            beginRouteMutation(
                keepOutputChange = true,
                keepExternalActivityState = true,
            )
        recentJob =
            viewModelScope.launch {
                var pendingThumbnail: Bitmap? = null
                var pendingRecent: ScreenState.Recent? = null
                try {
                    val checkpoint = readActiveResultCheckpoint(generation)
                    if (checkpoint.mutation != CheckpointMutationResult.Applied) {
                        invalidateOutputChange()
                        return@launch
                    }
                    val activeCheckpoint = checkpoint.checkpoint
                    val authoritativeWasProvisional = checkpoint.authoritativeWasProvisional
                    val authoritative = checkpoint.authoritative
                    val restoreOutputChange =
                        restoredOutputTreeRequest?.let {
                            it.cacheId == authoritative?.baseName && it.entryId == authoritative?.entryId
                        } == true
                    if (!restoreOutputChange) invalidateOutputChange()
                    val restoreTextExport =
                        documentTextExportSavedState.activeRequest()?.let {
                            it.cacheId == authoritative?.baseName && it.entryId == authoritative?.entryId
                        } == true
                    val selectionEntry = savedStateHandle.get<String>(PAGE_SELECTION_ENTRY_KEY)
                    val restoreSelection = savedRoute == ROUTE_RESULT && selectionEntry != null &&
                        authoritative != null && authoritative.entryId == selectionEntry && authoritative.baseName == savedCacheId
                    if (!restoreSelection) savedStateHandle.remove<String>(PAGE_SELECTION_ENTRY_KEY)
                    val destination =
                        initialNavigation(
                            savedRoute,
                            savedCacheId,
                            activeCheckpoint?.cacheId,
                            restoredSafeShareActive || visualMarkScanSavedState.shouldRestoreResult(authoritative),
                            restoreAuthoritativeResult =
                                authoritativeWasProvisional || restoreOutputChange || restoreTextExport || restoreSelection,
                        )
                    if (destination.route != RestoredRoute.Result) {
                        documentTextExportSavedState.clearAll()
                        visualMarkScanSavedState.clearAll()
                        visualMarkScanSource = null
                    }
                    when (destination.route) {
                    RestoredRoute.Result -> {
                        val cacheId = checkNotNull(destination.cacheId)
                        val result = loadCachedResult(cacheId)
                        pendingThumbnail = result?.thumbnail
                        if (result == null) {
                            documentTextExportSavedState.clearAll()
                            visualMarkScanSavedState.clearAll()
                            visualMarkScanSource = null
                            if (restoreOutputChange) invalidateOutputChange()
                            if (
                                keepCheckpointAfterRestoreFailure(
                                    authoritativeWasProvisional,
                                )
                            ) {
                                routeMutationMutex.withLock {
                                    if (routeMutationGate.isCurrent(generation)) {
                                        navigationInitialized = true
                                        persistRoute(ROUTE_FAILURE)
                                        mutableState.value =
                                            ScreenState.Failure(
                                                UiMessage(R.string.state_update_failed),
                                            )
                                    }
                                }
                                return@launch
                            }
                            clearCheckpointAndPublish(generation) {
                                pendingRecent =
                                    ScreenState.Recent(
                                        emptyList(),
                                        UiMessage(R.string.recent_scan_unavailable),
                                    )
                            }
                        } else {
                            routeMutationMutex.withLock {
                                if (routeMutationGate.isCurrent(generation)) {
                                    navigationInitialized = true
                                    try {
                                        publishResult(result)
                                    } finally {
                                        if ((mutableState.value as? ScreenState.Result)?.thumbnail === pendingThumbnail) {
                                            pendingThumbnail = null
                                        }
                                    }
                                }
                            }
                        }
                    }
                    RestoredRoute.Recent -> {
                        pendingRecent = ScreenState.Recent(emptyList())
                    }
                    RestoredRoute.Scanner -> {
                        if (destination.clearCheckpointBeforeLaunch) {
                            clearCheckpointAndPublish(generation) {
                                publishScannerRequest()
                            }
                        } else {
                            routeMutationMutex.withLock {
                                if (routeMutationGate.isCurrent(generation)) {
                                    publishScannerRequest()
                                }
                            }
                        }
                    }
                    }
                    pendingRecent?.let { recent ->
                        val scans = loadRecentScans()
                        recentScans = scans ?: emptyList()
                        pendingRecent =
                            recent.copy(
                                scans = recentScans,
                                message =
                                    recent.message ?: if (scans == null) UiMessage(R.string.recent_history_unavailable) else null,
                            )
                    }
                } finally {
                    pendingThumbnail?.recycle()
                    if (currentCoroutineContext().isActive) {
                        if (recentJob === currentCoroutineContext()[Job]) recentJob = null
                        if (!activeResultAuthorityKnown) {
                            visualMarkScanSavedState.clearAll()
                            visualMarkScanSource = null
                        }
                        scannerCallbackGate.complete(deliver = activeResultAuthorityKnown)
                        visualMarkScannerCallbackGate.complete(deliver = activeResultAuthorityKnown)
                        documentTextExportSavedState.completeRestore(deliver = activeResultAuthorityKnown)
                        navigationBootstrapComplete = true
                        pendingRecent?.let { recent ->
                            routeMutationMutex.withLock {
                                if (routeMutationGate.isCurrent(generation)) {
                                    navigationInitialized = true
                                    persistRoute(ROUTE_RECENT)
                                    mutableState.value = recent
                                }
                            }
                        }
                        resumeAutomaticSave()
                    }
                }
            }
    }

    private suspend fun loadCachedResult(
        cacheId: String,
    ): ScreenState.Result? {
        if (!isSafeActiveResultCacheId(cacheId)) return null
        val savedResultCacheId = savedStateHandle.get<String>(ROUTE_CACHE_ID_KEY)
        val savedPageIndex = savedStateHandle.get<Int>(RESULT_PAGE_INDEX_KEY)
        var pendingThumbnail: Bitmap? = null
        var annotationDraft: AnnotationDraft? = null
        return try {
            val pendingText = documentTextExportSavedState.pendingExport()
            val pendingMark = visualMarkScanSavedState.activeSource()
            val result = withPreviewHandoff(
                load = {
                    var saved = storage.openSavedScan(cacheId) ?: return@withPreviewHandoff null
                    if (storage.isProvisionalCacheEntry(saved.cached)) {
                        saved =
                            completeAppearanceCandidate(
                                candidate = saved.cached,
                                initialWarnings = saved.warnings,
                            )
                    }
                    annotationDraft = try {
                        annotationDraftMutex.withLock { annotationDraftStore.load() }?.takeIf {
                            it.source.cacheId == saved.cached.baseName && it.source.entryId == saved.cached.entryId &&
                                it.source.pageIndex in saved.cached.pages.indices
                        }
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (_: Exception) { null }
                    val externalPage = pendingText?.request?.takeIf {
                        it.cacheId == saved.cached.baseName && it.entryId == saved.cached.entryId &&
                            it.pageIndex in saved.cached.pages.indices
                    }?.pageIndex ?: pendingMark?.takeIf {
                        it.cacheId == saved.cached.baseName && it.entryId == saved.cached.entryId &&
                            it.pageIndex in saved.cached.pages.indices
                    }?.pageIndex
                    val pageIndex = externalPage ?: annotationDraft?.source?.pageIndex ?: restoredResultPageIndex(
                            savedCacheId = savedResultCacheId,
                            targetCacheId = cacheId,
                            savedPageIndex = savedPageIndex,
                            pageCount = saved.cached.pages.size,
                        )
                    val thumbnail =
                        storage.loadThumbnail(
                            saved.cached.pages[pageIndex],
                            RESULT_PREVIEW_SIZE,
                        )
                    ScreenState.Result(
                        scan = saved,
                        thumbnail = thumbnail,
                        selectedPageIndex = pageIndex,
                    )
                },
                recycle = { it.thumbnail?.recycle() },
            )
            pendingThumbnail = result?.thumbnail
            result?.let { restoreExternalActivityState(it, annotationDraft) }.also { pendingThumbnail = null }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        } finally {
            pendingThumbnail?.recycle()
        }
    }

    private suspend fun restoreExternalActivityState(result: ScreenState.Result, annotationDraft: AnnotationDraft?): ScreenState.Result {
        val pendingText =
            documentTextExportSavedState.pendingExport()?.takeIf { pending ->
                pending.request.matches(
                    result.scan.cached.baseName,
                    result.scan.cached.entryId,
                    result.selectedPageIndex,
                    DocumentAction.ExtractText,
                    pending.request.generation,
                )
            }
        if (documentTextExportSavedState.activeRequest() != null && pendingText == null) {
            documentTextExportSavedState.clearAll()
        }
        val markSource =
            visualMarkScanSavedState.activeSource()?.takeIf { source ->
                source.isCurrent(
                    result.scan.cached.baseName,
                    result.scan.cached.entryId,
                    result.selectedPageIndex,
                )
            }
        if (visualMarkScanSavedState.activeSource() != null && markSource == null) {
            visualMarkScanSavedState.clearAll()
            visualMarkScanSource = null
        }
        if (pendingText != null && markSource != null) {
            visualMarkScanSavedState.clearAll()
            visualMarkScanSource = null
        }
        val draft = annotationDraft?.takeIf {
                pendingText == null &&
                it.source.isCurrent(result.scan.cached.baseName, result.scan.cached.entryId, result.selectedPageIndex) &&
                    it.source.pageIndex in result.scan.cached.pages.indices
            }
        val aspect = if (draft != null) loadPageAspectRatio(result.scan.cached.pages[result.selectedPageIndex]) else null
        return result.copy(
            documentActionState = pendingText?.let { DocumentActionState.Exporting(it.output) },
            visualMarkEditor =
                markSource?.takeIf { pendingText == null }
                    ?.let { VisualMarkEditorState(source = it, busy = true,
                        pageAnnotations = draft?.annotations, showMarkTools = draft != null, pageAspectRatio = aspect) }
                    ?: draft?.let { VisualMarkEditorState(source = it.source, pageAnnotations = it.annotations, pageAspectRatio = aspect) },
        )
    }

    private suspend fun activateCachedResult(
        generation: Long,
        cacheId: String,
        result: ScreenState.Result,
    ): ResultActivation {
        var pendingThumbnail = result.thumbnail
        try {
            val activation = persistResultCheckpoint(generation, cacheId)
            if (activation == ResultActivation.Applied) {
                routeMutationMutex.withLock {
                    if (routeMutationGate.isCurrent(generation)) {
                        try {
                            publishResult(result)
                        } finally {
                            if ((mutableState.value as? ScreenState.Result)?.thumbnail === pendingThumbnail) {
                                pendingThumbnail = null
                            }
                        }
                    }
                }
            }
            return activation
        } finally {
            pendingThumbnail?.recycle()
        }
    }

    private suspend fun persistResultCheckpoint(
        generation: Long,
        cacheId: String,
        pendingSave: PendingAutomaticSave? = null,
    ): ResultActivation =
        withCheckpointHandoff(routeMutationMutex) {
            if (!routeMutationGate.isCurrent(generation)) return@withCheckpointHandoff ResultActivation.Stale
            val owner = activeResultOwner ?: return@withCheckpointHandoff ResultActivation.Stale
            val activation = try {
                val saved =
                    withContext(Dispatchers.IO) {
                        settingsStore.saveActiveResult(
                            cacheId = cacheId,
                            expectedOwner = owner,
                            pendingSave = pendingSave,
                        )
                    }
                if (saved == AuthorityMutationResult.Applied) {
                    activeResultOwner =
                        owner.withCheckpoint(
                            ActiveResultCheckpoint(cacheId),
                        )
                    ResultActivation.Applied
                } else {
                    ResultActivation.Stale
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: IOException) {
                recoverResultCheckpoint(
                    ActiveResultCheckpoint(cacheId),
                    owner,
                )
            } catch (_: IllegalArgumentException) {
                recoverResultCheckpoint(
                    ActiveResultCheckpoint(cacheId),
                    owner,
                )
            }
            if (routeMutationGate.isCurrent(generation)) activation else ResultActivation.Stale
        }

    private suspend fun recoverResultCheckpoint(
        expectedCheckpoint: ActiveResultCheckpoint,
        previousOwner: ActiveResultOwner,
    ): ResultActivation =
        try {
            val snapshot =
                withContext(Dispatchers.IO) {
                    settingsStore.authoritySnapshot()
                }
            activeResultOwner = snapshot.owner
            when (snapshot.checkpoint) {
                expectedCheckpoint -> ResultActivation.Applied
                previousOwner.checkpoint -> ResultActivation.Rejected
                else -> ResultActivation.Stale
            }
        } catch (_: IOException) {
            ResultActivation.Stale
        }

    private fun publishResult(result: ScreenState.Result) {
        clearOcrSnapshot(OcrSnapshotInvalidation.ResultMutation)
        val cacheId = result.scan.cached.baseName
        val restoredTextRequest =
            documentTextExportSavedState.activeRequest()
                ?.takeIf { result.documentActionState is DocumentActionState.Exporting }
        if (restoredTextRequest != null) {
            activeDocumentActionRequest = restoredTextRequest
            documentActionGeneration = maxOf(documentActionGeneration, restoredTextRequest.generation)
            documentTextExportWriteStarted = false
        }
        visualMarkScanSource =
            visualMarkScanSavedState.activeSource()
                ?.takeIf { result.visualMarkEditor?.busy == true && result.visualMarkEditor.source == it }
        val request = outputChangeGate.active
        val outputChangeRestored =
            request != null &&
                outputChangeGate.isCurrent(
                    request,
                    result.scan.cached.baseName,
                    result.scan.cached.entryId,
                )
        if (request != null && !outputChangeRestored) invalidateOutputChange()
        mutableState.value = result.copy(outputChangeInProgress = outputChangeRestored)
        if (outputChangeRestored) {
            if (outputTreeSavedState.pendingSelection() != null) {
                resumePendingOutputTreeSelection()
            } else {
                mutableOutputTreePickerRequest.value = outputTreePickerGate.pending
            }
        }
        if (restoredTextRequest != null && documentTextExportSavedState.pendingSelection() != null) {
            resumePendingDocumentTextExportSelection()
        }
        savedStateHandle[RESULT_PAGE_INDEX_KEY] = result.selectedPageIndex
        persistRoute(ROUTE_RESULT, cacheId)
        refreshRecentCache(cacheId)
    }

    private fun refreshRecentScreen(message: UiMessage? = null) {
        if (cleanWhiteboardApplyJob?.isActive == true) return
        val generation = beginRouteMutation()
        recentJob =
            viewModelScope.launch {
                if (
                    clearCheckpointAndPublish(generation) {
                        navigationInitialized = true
                        persistRoute(ROUTE_RECENT)
                        mutableState.value = ScreenState.Recent(recentScans, message)
                    } != CheckpointMutationResult.Applied
                ) {
                    return@launch
                }
                showRecentResult(generation, message)
            }
    }

    private suspend fun showRecentResult(
        generation: Long,
        message: UiMessage? = null,
    ) {
        val scans = loadRecentScans()
        val effectiveMessage =
            message ?: when {
                scans == null -> UiMessage(R.string.recent_history_unavailable)
                else -> null
            }
        routeMutationMutex.withLock {
            if (!routeMutationGate.isCurrent(generation)) return@withLock
            recentScans = scans ?: emptyList()
            mutableState.value = ScreenState.Recent(recentScans, effectiveMessage)
            persistRoute(ROUTE_RECENT)
        }
    }

    private suspend fun loadRecentScans(protectedCacheId: String? = null): List<RecentScan>? =
        try {
            withContext(Dispatchers.IO) {
                storage.listRecentScans(protectedCacheId?.let(::setOf) ?: emptySet())
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        }

    private fun refreshRecentCache(protectedCacheId: String? = null) {
        cacheRefreshJob?.cancel()
        cacheRefreshJob =
            viewModelScope.launch {
                loadRecentScans(protectedCacheId)?.let { recentScans = it }
            }
    }

    private fun persistRoute(route: String, cacheId: String? = null) {
        if (route != ROUTE_RESULT || cacheId != savedStateHandle.get<String>(ROUTE_CACHE_ID_KEY)) {
            savedStateHandle.remove<String>(PAGE_SELECTION_ENTRY_KEY)
            unconfirmedPageCopy = null
        }
        savedStateHandle[ROUTE_KEY] = route
        savedStateHandle[ROUTE_CACHE_ID_KEY] = cacheId
    }

    private fun beginRouteMutation(
        keepVisualMarkEditor: Boolean = false,
        keepManualCleanupEditor: Boolean = false,
        keepOutputChange: Boolean = false,
        keepExternalActivityState: Boolean = false,
    ): Long {
        invalidateDocumentAction(
            OcrSnapshotInvalidation.RouteMutation,
            keepTextExport = keepExternalActivityState,
        )
        visualMarkTemplateJob?.cancel()
        if (!keepVisualMarkEditor && !keepExternalActivityState) {
            visualMarkApplyJob?.cancel()
            visualMarkScanSource = null
            visualMarkScanSavedState.clearAll()
            val result = mutableState.value as? ScreenState.Result
            if (result?.visualMarkEditor != null) {
                mutableState.value = result.copy(visualMarkEditor = null)
            }
        }
        if (!keepManualCleanupEditor) {
            pageEditJob?.cancel()
            val result = mutableState.value as? ScreenState.Result
            if (result?.manualCleanupEditor != null) {
                mutableState.value = result.copy(manualCleanupEditor = null)
            }
        }
        resultSaveGate.invalidate()
        outputSaveJob?.cancel()
        if (!keepOutputChange) invalidateOutputChange()
        resultImageShareGate.invalidate()
        recentActionGate.invalidate()
        recentDeletionGate.invalidateCurrent()
        recentJob?.cancel()
        resultPreviewJob?.cancel()
        return routeMutationGate.begin()
    }

    private fun invalidateDocumentAction(
        reason: OcrSnapshotInvalidation,
        keepTextExport: Boolean = false,
    ) {
        (mutableState.value as? ScreenState.Result)
            ?.documentActionState
            .recycleWhiteboardPreview()
        documentActionJob?.cancel()
        documentActionJob = null
        activeDocumentActionRequest = null
        activeSafeShareRequest = null
        activeCleanWhiteboardRequest = null
        savedStateHandle[SAFE_SHARE_ACTIVE_KEY] = false
        documentTextExportWriteStarted = false
        if (!keepTextExport) {
            documentTextExportSavedState.clearAll()
            nextDocumentActionGeneration()
        }
        clearOcrSnapshot(reason)
    }

    private fun clearOcrSnapshot(reason: OcrSnapshotInvalidation) {
        ocrSnapshotOwner.invalidate(reason)
    }

    override fun onCleared() {
        invalidateDocumentAction(OcrSnapshotInvalidation.Cleared)
    }

    private fun beginVisualMarkTemplateMutation(
        clearDrawingOnSuccess: Boolean = false,
        operation: suspend () -> String?,
    ) {
        val current = mutableState.value as? ScreenState.Result ?: return
        val editor = current.visualMarkEditor ?: return
        if (editor.busy || !isVisualMarkSourceCurrent(editor.source)) return
        mutableState.value =
            current.copy(visualMarkEditor = editor.copy(busy = true, message = null))
        startVisualMarkTemplateJob(
            source = editor.source,
            clearDrawingOnSuccess = clearDrawingOnSuccess,
            operation = operation,
        )
    }

    private fun startVisualMarkTemplateJob(
        source: MarkEditorSource,
        clearDrawingOnSuccess: Boolean = false,
        failureMessage: UiMessage = UiMessage(R.string.visual_mark_template_failed),
        operation: suspend () -> String?,
    ) {
        visualMarkTemplateJob?.cancel()
        visualMarkTemplateJob =
            viewModelScope.launch {
                val update =
                    try {
                        withContext(Dispatchers.IO) {
                            val preferred = operation()
                            preferred to markTemplateStore.list()
                        }
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (_: Exception) {
                        null
                    }
                val latest = mutableState.value as? ScreenState.Result ?: return@launch
                val editor = latest.visualMarkEditor ?: return@launch
                if (editor.source != source || !isVisualMarkSourceCurrent(source)) return@launch
                if (update == null) {
                    mutableState.value =
                        latest.copy(
                            visualMarkEditor =
                                editor.copy(
                                    busy = false,
                                    applying = false,
                                    message = failureMessage,
                                ),
                        )
                    return@launch
                }
                val (preferred, ids) = update
                val selected =
                    preferred?.takeIf(ids::contains)
                        ?: editor.selectedTemplateId?.takeIf(ids::contains)
                        ?: ids.firstOrNull()
                mutableState.value =
                    latest.copy(
                        visualMarkEditor =
                            editor.copy(
                                templateIds = ids,
                                selectedTemplateId = selected,
                                drawingStrokes =
                                    if (clearDrawingOnSuccess) null else editor.drawingStrokes,
                                busy = false,
                                applying = false,
                                message = null,
                            ),
                    )
            }
    }

    private fun finishVisualMarkScanner(
        source: MarkEditorSource,
        message: UiMessage?,
    ) {
        val current = mutableState.value as? ScreenState.Result ?: return
        val editor = current.visualMarkEditor ?: return
        if (visualMarkScanSource != source || editor.source != source) return
        visualMarkScanSavedState.clear(source)
        visualMarkScanSource = null
        mutableState.value =
            current.copy(visualMarkEditor = editor.copy(busy = false, message = message))
    }

    private fun isVisualMarkSourceCurrent(source: MarkEditorSource): Boolean {
        val current = mutableState.value as? ScreenState.Result ?: return false
        return source.isCurrent(
            cacheId = current.scan.cached.baseName,
            entryId = current.scan.cached.entryId,
            selectedPageIndex = current.selectedPageIndex,
        ) && current.visualMarkEditor?.source == source
    }

    private fun isManualCleanupSourceCurrent(source: MarkEditorSource): Boolean {
        val current = mutableState.value as? ScreenState.Result ?: return false
        return source.isCurrent(
            cacheId = current.scan.cached.baseName,
            entryId = current.scan.cached.entryId,
            selectedPageIndex = current.selectedPageIndex,
        ) && current.manualCleanupEditor?.source == source
    }

    private suspend fun restoreVisualMarkApplyFailure(
        source: MarkEditorSource,
        generation: Long,
        candidate: CachedScan?,
    ) {
        candidate?.let { discardAppearanceVariantUnlessActive(it) }
        routeMutationMutex.withLock {
            if (!routeMutationGate.isCurrent(generation)) return@withLock
            val current = mutableState.value as? ScreenState.Result ?: return@withLock
            val editor = current.visualMarkEditor ?: return@withLock
            if (editor.source != source || !source.isCurrent(
                    current.scan.cached.baseName,
                    current.scan.cached.entryId,
                    current.selectedPageIndex,
                )
            ) {
                return@withLock
            }
            mutableState.value =
                current.copy(
                    visualMarkEditor =
                        editor.copy(
                            busy = false,
                            applying = false,
                            message = UiMessage(if (editor.pageAnnotations == null)
                                R.string.visual_mark_apply_failed else R.string.annotation_apply_failed),
                        ),
                )
        }
    }

    private suspend fun restoreSafeShareApplyFailure(
        source: CachedScan,
        generation: Long,
        candidate: CachedScan?,
    ) {
        candidate?.let { discardAppearanceVariantUnlessActive(it) }
        routeMutationMutex.withLock {
            if (!routeMutationGate.isCurrent(generation)) return@withLock
            val current = mutableState.value as? ScreenState.Result ?: return@withLock
            if (
                current.scan.cached.baseName != source.baseName ||
                    current.scan.cached.entryId != source.entryId ||
                    current.safeShareState != SafeShareState.Applying
            ) {
                return@withLock
            }
            mutableState.value =
                current.copy(
                    safeShareState =
                        SafeShareState.Failed(UiMessage(R.string.document_action_failed)),
                )
        }
    }

    private suspend fun discardAppearanceVariantUnlessActive(variant: CachedScan) {
        withContext(NonCancellable + Dispatchers.IO) {
            val isActive =
                try {
                    settingsStore.activeResultCacheId() == variant.baseName
                } catch (_: IOException) {
                    true
                } catch (_: RuntimeException) {
                    true
                }
            if (!isActive) {
                try {
                    storage.deleteProvisionalCacheEntry(variant)
                } catch (_: IOException) {
                    // Keep an ambiguous candidate for startup reconciliation.
                } catch (_: SecurityException) {
                    // Keep an ambiguous candidate for startup reconciliation.
                } catch (_: IllegalArgumentException) {
                    // Keep an ambiguous candidate for startup reconciliation.
                }
            }
        }
    }

    private suspend fun deleteUncommittedCandidate(candidate: CachedScan): Boolean =
        withContext(NonCancellable + Dispatchers.IO) {
            try {
                storage.deleteProvisionalCacheEntry(candidate)
            } catch (_: IOException) {
                false
            } catch (_: SecurityException) {
                false
            } catch (_: IllegalArgumentException) {
                false
            }
        }

    private suspend fun saveCurrentOutputs(
        scan: SavedScan,
        target: SaveNowTarget,
        settings: AppSettings = currentSettings(),
    ): OutputSaveResult {
        val successful = mutableSetOf<SavedOutputKind>()
        val warnings = mutableListOf<UiMessage>()
        if (target == SaveNowTarget.Images || target == SaveNowTarget.Both) {
            try {
                storage.saveImages(scan.cached, settings.albumName)
                successful += SavedOutputKind.Images
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: ImageSaveFailure) {
                warnings += imageSaveFailureMessages(failure)
            } catch (_: Exception) {
                warnings += UiMessage(R.string.images_save_failed)
            }
        }
        currentCoroutineContext().ensureActive()
        if (target == SaveNowTarget.Pdf || target == SaveNowTarget.Both) {
            try {
                val saved = savePdfToCanonicalDestination(scan.cached, settings.albumName)
                successful += SavedOutputKind.Pdf
                saved.warning?.let(warnings::add)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: PdfSaveFailure) {
                warnings += pdfSaveFailureMessages(failure)
            } catch (_: Exception) {
                warnings += UiMessage(R.string.pdf_save_failed)
            }
        }
        currentCoroutineContext().ensureActive()
        return OutputSaveResult(
            scan =
                try {
                    storage.openSavedScan(scan.cached.baseName)
                } catch (_: Exception) {
                    null
                },
            successful = successful,
            warnings = warnings.distinct(),
        )
    }

    private fun savePdfToCanonicalDestination(
        cached: CachedScan,
        albumName: String,
    ): SavedPdfOutput =
        withStorageTransaction {
            storage.savePdf(cached, albumName, canonicalPdfTreeUri(settingsStore))
        }

    private suspend fun completeAppearanceCandidate(
        candidate: CachedScan,
        initialWarnings: List<UiMessage>,
    ): SavedScan {
        val owner = activeResultOwner
            ?: throw IOException("Active result authority is unavailable")
        val activated =
            withActiveResultAuthority {
                if (!settingsStore.ownsActiveResult(owner)) {
                    throw IOException("Active result checkpoint ownership changed")
                }
                if (storage.isProvisionalCacheEntry(candidate)) {
                    val appearance = candidate.appearanceSettings
                        ?: throw IOException("Appearance authority metadata is unavailable")
                    if (
                        candidate.restoreAppearanceSettings &&
                        settingsStore.restoreAppearanceAuthority(
                            appearance,
                            candidate.pdfSizeTarget,
                            owner,
                        ) != AuthorityMutationResult.Applied
                    ) {
                        throw IOException("Appearance authority could not be repaired")
                    }
                    storage.activateCheckpointProvisional(candidate)
                } else {
                    candidate
                }
            }
        val saved =
            storage.openSavedScan(activated.baseName)
                ?: throw IOException("Cached scan output metadata is unavailable")
        return saved.copy(
            warnings = (initialWarnings + saved.warnings).distinct(),
        )
    }

    private suspend fun completeDerivedCandidate(
        candidate: CachedScan,
        initialWarnings: List<UiMessage>,
        deferOutputs: Boolean = false,
    ): SavedScan {
        val owner = activeResultOwner
            ?: throw IOException("Active result authority is unavailable")
        val activated =
            withActiveResultAuthority {
                if (!settingsStore.ownsActiveResult(owner)) {
                    throw IOException("Active result checkpoint ownership changed")
                }
                if (storage.isProvisionalCacheEntry(candidate)) {
                    storage.activateCheckpointProvisional(candidate)
                } else {
                    candidate
                }
            }
        val saved =
            storage.openSavedScan(activated.baseName)
                ?: throw IOException("Cached marked scan metadata is unavailable")
        val result = saved.copy(warnings = (initialWarnings + saved.warnings).distinct())
        return if (deferOutputs) result else saveEditedReviewOutputs(result)
    }

    private suspend fun completeEditedAppearanceCandidate(
        candidate: CachedScan,
        initialWarnings: List<UiMessage>,
    ): SavedScan =
        saveEditedReviewOutputs(completeAppearanceCandidate(candidate, initialWarnings))

    private suspend fun saveEditedReviewOutputs(
        scan: SavedScan,
        settings: AppSettings = currentSettings(),
    ): SavedScan {
        val target = automaticOutputTarget(settings) ?: return scan
        val result = saveCurrentOutputs(scan, target, settings)
        val refreshed = result.scan
        val warnings =
            mergeSaveNowWarnings(
                existing = scan.warnings,
                successful = result.successful,
                reloadSucceeded = refreshed != null,
                added =
                    refreshed?.warnings.orEmpty() + result.warnings +
                        listOfNotNull(
                            UiMessage(R.string.state_update_failed).takeIf { refreshed == null },
                        ),
            )
        return (refreshed ?: scan).copy(warnings = warnings)
    }

    private suspend fun readActiveResultCheckpoint(generation: Long): CheckpointReadResult =
        withCheckpointHandoff(routeMutationMutex) {
            if (!routeMutationGate.isCurrent(generation)) {
                return@withCheckpointHandoff CheckpointReadResult(CheckpointMutationResult.Stale)
            }
            val restored =
                try {
                    withContext(Dispatchers.IO) {
                        settingsStore.withAuthoritySnapshot { snapshot ->
                            val checkpoint = snapshot.checkpoint
                            val authoritative =
                                checkpoint?.cacheId?.let(storage::openCachedScan)
                            val provisional =
                                authoritative?.let(storage::isProvisionalCacheEntry) == true
                            if (
                                provisional &&
                                    (authoritative.appearanceSettings == null ||
                                        (authoritative.parentCacheId == null) !=
                                        (authoritative.parentEntryId == null))
                            ) {
                                throw IOException(
                                    "Provisional checkpoint metadata is not authoritative",
                                )
                            }
                            val effectiveSettings =
                                checkpointRestoreSettings(
                                    snapshot.settings,
                                    authoritative,
                                    provisional,
                                )
                            if (provisional) {
                                    if (
                                        settingsStore.restoreAppearanceAuthority(
                                            effectiveSettings.appearance,
                                            effectiveSettings.pdfSizeTarget,
                                            snapshot.owner,
                                        ) != AuthorityMutationResult.Applied
                                    ) {
                                        throw IOException("Appearance authority changed")
                                    }
                            }
                            storage.reconcileProvisionalCacheEntries(authoritative)
                            Triple(
                                ActiveResultAuthoritySnapshot(
                                    effectiveSettings,
                                    checkpoint,
                                    snapshot.owner,
                                ),
                                provisional,
                                authoritative,
                            )
                        }
                    }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    if (routeMutationGate.isCurrent(generation)) {
                        persistRoute(ROUTE_FAILURE)
                        mutableState.value =
                            ScreenState.Failure(UiMessage(R.string.state_update_failed))
                    }
                    return@withCheckpointHandoff CheckpointReadResult(CheckpointMutationResult.Failed)
                }
            val (snapshot, provisional, authoritative) = restored
            activeResultOwner = snapshot.owner
            activeResultAuthorityKnown = true
            mutableSettings.value = snapshot.settings
            if (!routeMutationGate.isCurrent(generation)) {
                CheckpointReadResult(CheckpointMutationResult.Stale)
            } else {
                CheckpointReadResult(
                    mutation = CheckpointMutationResult.Applied,
                    checkpoint = snapshot.checkpoint,
                    authoritativeWasProvisional = provisional,
                    authoritative = authoritative,
                )
            }
        }

    private suspend fun clearCheckpointAndPublish(
        generation: Long,
        onFailure: () -> Unit = {
            persistRoute(ROUTE_FAILURE)
            mutableState.value = ScreenState.Failure(UiMessage(R.string.state_update_failed))
        },
        onSuccess: () -> Unit,
    ): CheckpointMutationResult =
        routeMutationMutex.withLock {
            if (!routeMutationGate.isCurrent(generation)) {
                return@withLock CheckpointMutationResult.Stale
            }
            val owner = activeResultOwner
                ?: return@withLock CheckpointMutationResult.Stale
            try {
                val cleanup =
                    withContext(NonCancellable + Dispatchers.IO) {
                        clearActiveResultAndReconcileProvisionals(
                            clearCheckpoint = {
                                val result = settingsStore.clearActiveResult(owner)
                                if (result == AuthorityMutationResult.Applied) {
                                    activeResultOwner = owner.withCheckpoint(null)
                                }
                                result
                            },
                            reconcileProvisionals = {
                                storage.reconcileProvisionalCacheEntries(null)
                            },
                        )
                    }
                if (cleanup != AuthorityMutationResult.Applied) {
                    return@withLock CheckpointMutationResult.Stale
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: ActiveResultCleanupException) {
                if (!routeMutationGate.isCurrent(generation)) {
                    return@withLock CheckpointMutationResult.Stale
                }
                navigationInitialized = true
                persistRoute(ROUTE_FAILURE)
                mutableState.value = ScreenState.Failure(UiMessage(R.string.state_update_failed))
                return@withLock CheckpointMutationResult.Failed
            } catch (_: IOException) {
                if (!routeMutationGate.isCurrent(generation)) {
                    return@withLock CheckpointMutationResult.Stale
                }
                onFailure()
                return@withLock CheckpointMutationResult.Failed
            }
            if (!routeMutationGate.isCurrent(generation)) {
                return@withLock CheckpointMutationResult.Stale
            }
            onSuccess()
            CheckpointMutationResult.Applied
        }

    private fun publishScannerRequest() {
        val request =
            when (scannerLaunchGate.stage) {
                ScannerLaunchStage.Preparing ->
                    scannerLaunchGate.resumePreparing(processingJob?.isActive == true)
                ScannerLaunchStage.Idle -> scannerLaunchGate.begin(processingJob?.isActive == true)
                ScannerLaunchStage.Launched -> null
            } ?: return
        navigationInitialized = true
        persistRoute(ROUTE_SCANNER)
        persistScannerStage()
        mutableState.value =
            ScreenState.Processing(
                UiMessage(R.string.opening_scanner),
                canNavigateBack = true,
            )
        mutableScannerRequest.value = request
    }

    private fun completeScannerLaunch() {
        scannerLaunchGate.complete()
        mutableScannerRequest.value = null
        persistScannerStage()
    }

    private fun persistScannerStage() {
        savedStateHandle[SCANNER_STAGE_KEY] = scannerLaunchGate.stage.name
    }

    private fun retryPendingPdfTreeGrantOrThrow() {
        if (retryPendingPdfTreeGrant() != null) {
            throw IOException("Pending PDF destination grant could not be released")
        }
    }

    private fun retryPendingPdfTreeGrant(): UiMessage? = withStorageTransaction {
        try {
            val current = canonicalPdfTreeUri(settingsStore)
            val live = storage.livePdfTreeUris()
            if (
                !reconcilePdfTreeGrants(
                    context = getApplication(),
                    current = current,
                    live = live,
                )
            ) {
                return@withStorageTransaction UiMessage(R.string.pdf_tree_release_warning)
            }
            if (settingsStore.pendingPdfTreeUri() == null) return@withStorageTransaction null
            settingsStore.savePdfTreeUris(
                current = current,
                pending = null,
            )
            null
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: IOException) {
            UiMessage(R.string.pdf_tree_release_warning)
        } catch (_: RuntimeException) {
            UiMessage(R.string.pdf_tree_release_warning)
        }
    }

    private fun reconcilePdfTreeGrantsAfterOutputChange() {
        retryPendingPdfTreeGrant()
    }

}
