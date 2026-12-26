package com.majkeylab.scanit

import android.app.Activity
import android.app.LocaleManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.IntentSender
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import android.print.PrintManager
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.DocumentsContract
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Toast
import java.util.Locale
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.RequiresApi
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun scannerPageLimit(multipage: Boolean): Int = if (multipage) MAX_SCAN_PAGES else 1

private const val LAUNCHED_OUTPUT_TREE_REQUEST_KEY = "launched_output_tree_request"
private const val LAUNCHED_DOCUMENT_TEXT_EXPORT_REQUEST_KEY =
    "launched_document_text_export_request"
private const val LAUNCHED_DOCUMENT_IMPORT_KEY = "launched_document_import"
private const val PENDING_DOCUMENT_IMPORT_KEY = "pending_document_import"
private const val PENDING_DOCUMENT_IMPORT_ACTION_KEY = "pending_document_import_action"
private const val OUTPUT_TREE_INTENT_FLAGS =
    PDF_TREE_FLAGS or
        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
        Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
private const val LEGACY_APP_LANGUAGE_PREFS = "legacy_app_language"
private const val LEGACY_APP_LANGUAGE = "language_tag"

internal fun localizedLegacyContext(context: Context): Context {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return context
    val languageTag =
        context.getSharedPreferences(LEGACY_APP_LANGUAGE_PREFS, Context.MODE_PRIVATE)
            .getString(LEGACY_APP_LANGUAGE, null)
    val locale =
        languageTag?.let(Locale::forLanguageTag)
            ?: context.resources.configuration.locales.get(0)
    Locale.setDefault(locale)
    if (languageTag == null) return context
    val configuration = Configuration(context.resources.configuration)
    configuration.setLocale(locale)
    return context.createConfigurationContext(configuration)
}

internal fun isAcceptedScanPageCount(pageCount: Int): Boolean = pageCount in 1..MAX_SCAN_PAGES

internal fun scannerIntentSenderFailed(action: String?, hasSendIntentException: Boolean): Boolean =
    action == ActivityResultContracts.StartIntentSenderForResult.ACTION_INTENT_SENDER_REQUEST &&
        hasSendIntentException

internal fun exactOutputTreeGrantFlags(
    scheme: String?,
    isTreeUri: Boolean,
    returnedFlags: Int,
): Int? {
    val grantedFlags = returnedFlags and PDF_TREE_FLAGS
    return grantedFlags.takeIf {
        scheme == "content" &&
            isTreeUri &&
            grantedFlags == PDF_TREE_FLAGS &&
            returnedFlags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0
    }
}

internal enum class ScannerPurpose {
    Document,
    VisualMark,
}

internal fun scannerMode(purpose: ScannerPurpose): Int =
    when (purpose) {
        // Keep gallery imports out of Google's automatic ML cleanup; cleanup remains in Actions.
        ScannerPurpose.Document -> GmsDocumentScannerOptions.SCANNER_MODE_BASE_WITH_FILTER
        ScannerPurpose.VisualMark -> GmsDocumentScannerOptions.SCANNER_MODE_BASE
    }

internal enum class TtsPlayDecision {
    Initialize,
    Queue,
    Speak,
}

internal data class TtsInitializationResult(
    val ready: Boolean,
    val text: String?,
)

internal class TtsInitializationGate {
    private var initializing = false
    private var initializationGeneration = 0L
    private var queuedText: String? = null
    private var utteranceGeneration = 0L
    private var activeUtteranceId: String? = null

    fun play(text: String, engineExists: Boolean): TtsPlayDecision {
        require(text.isNotBlank()) { "Speech text is empty" }
        return when {
            !engineExists -> {
                initializing = true
                queuedText = text
                TtsPlayDecision.Initialize
            }
            initializing -> {
                queuedText = text
                TtsPlayDecision.Queue
            }
            else -> TtsPlayDecision.Speak
        }
    }

    fun stop() {
        queuedText = null
        activeUtteranceId = null
    }

    fun beginUtterance(): String {
        val id = "scanit_document_${++utteranceGeneration}"
        activeUtteranceId = id
        return id
    }

    fun finishUtterance(id: String?): Boolean {
        if (id == null || id != activeUtteranceId) return false
        activeUtteranceId = null
        return true
    }

    fun initializationCallback(
        post: (() -> Unit) -> Unit,
        initialized: (Int) -> Unit,
    ): (Int) -> Unit {
        val generation = ++initializationGeneration
        return { status ->
            post {
                if (generation == initializationGeneration) initialized(status)
            }
        }
    }

    fun initialized(success: Boolean): TtsInitializationResult {
        initializationGeneration += 1L
        val result = TtsInitializationResult(initializing && success, queuedText)
        initializing = false
        queuedText = null
        return result
    }
}

class MainActivity : ComponentActivity(), TextToSpeech.OnInitListener {
    private val viewModel: ScanViewModel by viewModels()
    private var launchedOutputTreeRequest: OutputChangeRequest? = null
    private var launchedDocumentTextExportRequest: DocumentActionRequest? = null
    private var launchedDocumentImport: DocumentImportAction? = null
    private var pendingScannerIntent: Pair<Long, IntentSender>? = null
    private val visualMarkPreparationGate = ScannerLaunchGate()
    private var textToSpeech: TextToSpeech? = null
    private val ttsInitializationGate = TtsInitializationGate()
    private var speechPreparationJob: Job? = null
    private val ttsProgressListener =
        object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit

            override fun onDone(utteranceId: String?) {
                finishReadAloud(utteranceId, failed = false)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                finishReadAloud(utteranceId, failed = true)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                finishReadAloud(utteranceId, failed = true)
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                finishReadAloud(utteranceId, failed = false)
            }
        }
    private val savedOutputsChangedReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == ACTION_SAVED_OUTPUTS_CHANGED) {
                    viewModel.refreshAfterShareCleanup()
                }
            }
        }
    private val scannerLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
            handleScannerResult(it)
        }
    private val visualMarkScannerLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
            handleVisualMarkScannerResult(it)
        }
    private val outputTreeLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            handleOutputTreeResult(it)
        }
    private val documentTextExportLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            handleDocumentTextExportResult(it)
        }
    private val documentImportLauncher =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            val action = launchedDocumentImport ?: DocumentImportAction.Open
            launchedDocumentImport = null
            if (uris.isNotEmpty()) reviewDocumentImport(uris, action)
        }
    private var pendingDocumentImport by mutableStateOf<DocumentImportConfirmation?>(null)

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(localizedLegacyContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && BuildConfig.FLAVOR == "play") {
            checkPlayAgeSignalsOnLaunch()
        }
        enableEdgeToEdge()
        val pendingUris = savedInstanceState?.getStringArrayList(PENDING_DOCUMENT_IMPORT_KEY)
        val pendingAction = DocumentImportAction.entries.firstOrNull {
            it.name == savedInstanceState?.getString(PENDING_DOCUMENT_IMPORT_ACTION_KEY)
        }
        if (pendingUris != null && pendingAction != null) {
            pendingDocumentImport = try {
                DocumentImportConfirmation(pendingUris.map(Uri::parse), pendingAction)
            } catch (_: IllegalArgumentException) { null }
        }
        launchedDocumentImport = DocumentImportAction.entries.firstOrNull {
            it.name == savedInstanceState?.getString(LAUNCHED_DOCUMENT_IMPORT_KEY)
        }
        launchedOutputTreeRequest =
            decodeOutputTreePickerRequest(
                savedInstanceState?.getString(LAUNCHED_OUTPUT_TREE_REQUEST_KEY),
            )
        launchedDocumentTextExportRequest =
            decodeDocumentActionRequest(
                savedInstanceState?.getString(LAUNCHED_DOCUMENT_TEXT_EXPORT_REQUEST_KEY),
            )
        val defaultEmailSubjects = supportedDefaultEmailSubjects()
        viewModel.localizeDefaultEmailSubject(
            targetDefault = getString(R.string.default_email_subject),
            supportedDefaults = defaultEmailSubjects,
        )
        setContent {
            val state by viewModel.state.collectAsState()
            val settings by viewModel.settings.collectAsState()
            ScanItApp(
                state = state,
                settings = settings,
                language = currentAppLanguage(),
                defaultEmailSubjects = defaultEmailSubjects,
                onScan = ::startScan,
                onOpenFiles = ::openDocuments,
                onOpenPdf = ::openCurrentPdf,
                documentImportConfirmation = pendingDocumentImport,
                onDismissDocumentImport = { pendingDocumentImport = null },
                onConfirmDocumentImport = {
                    pendingDocumentImport?.let { request ->
                        pendingDocumentImport = null
                        if (!viewModel.importDocuments(request.uris, request.action)) {
                            showToast(R.string.file_import_failed)
                        }
                    }
                },
                onSaveSettings = viewModel::saveSettings,
                onLanguageChange = ::setAppLanguage,
                onPdfFolderSelected = viewModel::setPdfTreeUri,
                onPdfFolderCleared = viewModel::clearPdfTreeUri,
                onRecent = viewModel::showRecent,
                onOpenRecent = viewModel::openRecentScan,
                onShareRecentPdf = ::shareRecentPdf,
                onDeleteRecent = viewModel::deleteRecentScan,
                onLoadThumbnail = viewModel::loadThumbnail,
                onLoadResultPreview = viewModel::loadResultPreview,
                onLoadResultImageDimensions = viewModel::loadResultImageDimensions,
                onSelectResultPage = viewModel::selectResultPage,
                onNavigateBack = viewModel::navigateBack,
                onSharePdf = ::shareCurrentPdf,
                onShareImages = ::shareCurrentImages,
                onPrint = ::printCurrentScan,
                onSaveNow = viewModel::saveCurrentOutputs,
                onChangePdfSize = viewModel::changeCurrentPdfSize,
                onChangePdfLocation = viewModel::requestPdfLocationChange,
                onChangeImageSize = viewModel::changeCurrentImageSize,
                onChangeImageFormat = viewModel::changeCurrentImageFormat,
                onChangeImageLocation = viewModel::requestImageLocationChange,
                onRenamePdf = viewModel::renameCurrentPdf,
                onRenameImages = viewModel::renameCurrentImages,
                onAcknowledgeUnknownOutput = viewModel::acknowledgeUnknownOutputCreate,
                onRunDocumentAction = viewModel::runDocumentAction,
                onRunSafeShare = viewModel::runSafeShare,
                onRunManualRedaction = viewModel::runManualRedaction,
                onOpenManualCleanup = viewModel::openManualCleanupEditor,
                onCloseManualCleanup = viewModel::closeManualCleanupEditor,
                onUpdateManualCleanup = viewModel::updateManualCleanupStrokes,
                onApplyManualCleanup = viewModel::applyManualCleanup,
                onRunCleanWhiteboard = viewModel::runCleanWhiteboard,
                onApplyCleanWhiteboard = viewModel::beginCleanWhiteboardApply,
                onCancelSafeShare = viewModel::cancelSafeShare,
                onSelectSafeSharePage = viewModel::selectSafeSharePage,
                onAddSafeShareRegion = viewModel::addSafeShareRegion,
                onToggleSafeShareRegion = viewModel::toggleSafeShareRegion,
                onMoveSafeShareRegion = viewModel::moveSafeShareRegion,
                onResizeSafeShareRegion = viewModel::resizeSafeShareRegion,
                onDeleteSafeShareRegion = viewModel::deleteSafeShareRegion,
                onAddManualRedactionStroke = viewModel::addManualRedactionStroke,
                onChangeManualRedactionBrushWidth = viewModel::changeManualRedactionBrushWidth,
                onChangeManualRedactionTool = viewModel::changeManualRedactionTool,
                onUndoManualRedaction = viewModel::undoManualRedaction,
                onRedoManualRedaction = viewModel::redoManualRedaction,
                onClearManualRedactionPage = viewModel::clearManualRedactionPage,
                onApplySafeShare = viewModel::beginSafeShareApply,
                onDismissDocumentAction = ::dismissDocumentAction,
                onExportDocumentText = ::startDocumentTextExport,
                onFindDocumentText = viewModel::findDocumentText,
                onReadAloud = ::startReadAloud,
                onStopReadAloud = ::stopReadAloud,
                onRunSystemAction = ::runSystemAction,
                onOpenVisualMarkEditor = viewModel::openVisualMarkEditor,
                onOpenDocumentEditor = viewModel::openDocumentEditor,
                onCloseDocumentEditor = viewModel::closeDocumentEditor,
                onUpdateDocumentAnnotations = viewModel::updateDocumentAnnotations,
                onUndoDocumentAnnotation = viewModel::undoDocumentAnnotation,
                onRedoDocumentAnnotation = viewModel::redoDocumentAnnotation,
                onOpenEditorMarkTools = viewModel::openEditorMarkTools,
                onSwitchDocumentEditorPage = viewModel::switchDocumentEditorPage,
                onCloseVisualMarkEditor = viewModel::closeVisualMarkEditor,
                onSelectVisualMarkTemplate = viewModel::selectVisualMarkTemplate,
                onUpdateVisualMarkPlacement = viewModel::updateVisualMarkPlacement,
                onBeginVisualMarkDrawing = viewModel::beginVisualMarkDrawing,
                onUpdateVisualMarkDrawing = viewModel::updateVisualMarkDrawing,
                onCancelVisualMarkDrawing = viewModel::cancelVisualMarkDrawing,
                onImportVisualMark = viewModel::importVisualMark,
                onSaveDrawnVisualMark = viewModel::saveDrawnVisualMark,
                onDeleteVisualMarkTemplate = viewModel::deleteVisualMarkTemplate,
                onLoadVisualMarkTemplate = viewModel::loadVisualMarkTemplate,
                onScanVisualMark = ::startVisualMarkScan,
                onApplyVisualMark = viewModel::applyVisualMark,
            )
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.scannerRequest.collect { request ->
                    if (request != null && viewModel.claimScannerRequest(request)) {
                        requestScannerIntent(request)
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.outputTreePickerRequest.collect { request ->
                    if (request != null && viewModel.claimOutputTreePicker(request)) {
                        launchOutputTreePicker(request)
                    }
                }
            }
        }
        viewModel.resumeScannerPreparation()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                visualMarkPreparationGate.complete()
                viewModel.state.collect {
                    launchPendingScannerIntent()
                    val source = viewModel.preparingVisualMarkScanSource()
                    if (source == null) {
                        visualMarkPreparationGate.complete()
                    } else {
                        visualMarkPreparationGate.begin(processing = false)?.let { generation ->
                            requestVisualMarkScannerIntent(source, generation)
                        }
                    }
                }
            }
        }
        lifecycleScope.launch(Dispatchers.IO) {
            retryPendingShareCleanup(applicationContext)
        }
    }

    override fun onStart() {
        super.onStart()
        registerReceiver(
            savedOutputsChangedReceiver,
            IntentFilter(ACTION_SAVED_OUTPUTS_CHANGED),
            Context.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onSaveInstanceState(outState: Bundle) {
        pendingDocumentImport?.let {
            outState.putStringArrayList(PENDING_DOCUMENT_IMPORT_KEY, ArrayList(it.uris.map(Uri::toString)))
            outState.putString(PENDING_DOCUMENT_IMPORT_ACTION_KEY, it.action.name)
        }
        launchedDocumentImport?.let { outState.putString(LAUNCHED_DOCUMENT_IMPORT_KEY, it.name) }
        launchedOutputTreeRequest?.let { request ->
            outState.putString(
                LAUNCHED_OUTPUT_TREE_REQUEST_KEY,
                encodeOutputTreePickerRequest(request),
            )
        }
        launchedDocumentTextExportRequest?.let { request ->
            outState.putString(
                LAUNCHED_DOCUMENT_TEXT_EXPORT_REQUEST_KEY,
                encodeDocumentActionRequest(request),
            )
        }
        super.onSaveInstanceState(outState)
    }

    override fun onStop() {
        stopReadAloud()
        unregisterReceiver(savedOutputsChangedReceiver)
        super.onStop()
    }

    override fun onDestroy() {
        pendingScannerIntent = null
        stopReadAloud()
        ttsInitializationGate.initialized(success = false)
        textToSpeech?.shutdown()
        textToSpeech = null
        super.onDestroy()
    }

    override fun onInit(status: Int) {
        val engine = textToSpeech
        val ready =
            status == TextToSpeech.SUCCESS && engine != null &&
                try {
                    engine.setOnUtteranceProgressListener(ttsProgressListener) == TextToSpeech.SUCCESS
                } catch (_: RuntimeException) {
                    false
                }
        val result =
            ttsInitializationGate.initialized(ready)
        if (!result.ready || engine == null) {
            engine?.shutdown()
            textToSpeech = null
            if (result.text != null) showToast(R.string.tts_reading_failed)
            return
        }
        result.text?.let { speak(engine, it) }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshAfterShareCleanup()
    }

    internal fun startScan() {
        viewModel.beginScannerLaunch()
    }

    private fun openDocuments(action: DocumentImportAction) {
        if (launchedDocumentImport != null || pendingDocumentImport != null || !viewModel.canImportDocuments()) return
        launchedDocumentImport = action
        try {
            documentImportLauncher.launch(action.mimeTypes)
        } catch (_: RuntimeException) {
            launchedDocumentImport = null
            showToast(R.string.file_import_failed)
        }
    }

    private fun reviewDocumentImport(uris: List<Uri>, action: DocumentImportAction) {
        val request = try {
            DocumentImportConfirmation(uris.toList(), action)
        } catch (_: IllegalArgumentException) {
            showToast(R.string.file_import_failed)
            return
        }
        if (action == DocumentImportAction.ImagesToPdf) {
            if (!viewModel.importDocuments(request.uris, action)) showToast(R.string.file_import_failed)
        } else {
            pendingDocumentImport = request
        }
    }

    private fun openCurrentPdf() {
        val result = viewModel.state.value as? ScreenState.Result ?: return
        if (result.resultActionsBlocked) return
        try {
            startActivity(Intent.createChooser(pdfViewIntent(this, result.scan), getString(R.string.open_pdf)))
        } catch (_: RuntimeException) {
            showToast(R.string.pdf_open_failed)
        } catch (_: java.io.IOException) {
            showToast(R.string.pdf_open_failed)
        }
    }

    private fun requestScannerIntent(requestGeneration: Long) {
        try {
            val settings = viewModel.currentSettings()
            val optionsBuilder =
                GmsDocumentScannerOptions.Builder()
                    .setGalleryImportAllowed(settings.allowGallery)
                    .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
                    .setScannerMode(scannerMode(ScannerPurpose.Document))
            optionsBuilder.setPageLimit(scannerPageLimit(settings.multipage))

            GmsDocumentScanning.getClient(optionsBuilder.build())
                .getStartScanIntent(this)
                .addOnSuccessListener { intentSender ->
                    if (isFinishing || isDestroyed) {
                        return@addOnSuccessListener
                    }
                    if (!viewModel.isScannerLaunchCurrent(requestGeneration)) {
                        return@addOnSuccessListener
                    }
                    pendingScannerIntent = requestGeneration to intentSender
                    launchPendingScannerIntent()
                }.addOnFailureListener {
                    viewModel.scannerLaunchFailed(
                        requestGeneration,
                        UiMessage(R.string.scanner_launch_error),
                    )
                }
        } catch (_: RuntimeException) {
            viewModel.scannerLaunchFailed(
                requestGeneration,
                UiMessage(R.string.scanner_launch_error),
            )
        }
    }

    private fun launchPendingScannerIntent() {
        val (requestGeneration, intentSender) = pendingScannerIntent ?: return
        if (isFinishing || isDestroyed || !viewModel.isScannerLaunchCurrent(requestGeneration)) {
            pendingScannerIntent = null
            return
        }
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        pendingScannerIntent = null
        try {
            scannerLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
            viewModel.scannerLaunched(requestGeneration)
        } catch (_: RuntimeException) {
            viewModel.scannerLaunchFailed(
                requestGeneration,
                UiMessage(R.string.scanner_launch_error),
            )
        }
    }

    private fun handleScannerResult(activityResult: ActivityResult) {
        when (activityResult.resultCode) {
            Activity.RESULT_CANCELED -> {
                if (scannerIntentSenderFailed(
                        activityResult.data?.action,
                        activityResult.data?.hasExtra(
                            ActivityResultContracts.StartIntentSenderForResult.EXTRA_SEND_INTENT_EXCEPTION,
                        ) == true,
                    )
                ) {
                    viewModel.scannerResultFailed(UiMessage(R.string.scanner_launch_error))
                } else {
                    viewModel.scannerCancelled()
                }
            }
            Activity.RESULT_OK -> processScannerResult(activityResult.data)
            else ->
                viewModel.scannerResultFailed(
                    UiMessage(R.string.scanner_unexpected_error),
                )
        }
    }

    private fun launchOutputTreePicker(request: OutputChangeRequest) {
        launchedOutputTreeRequest = request
        try {
            outputTreeLauncher.launch(
                Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(OUTPUT_TREE_INTENT_FLAGS),
            )
        } catch (_: RuntimeException) {
            clearLaunchedOutputTreeRequest(
                request,
                viewModel.outputTreePickerCancelled(request),
            )
            showToast(R.string.folder_permission_failed)
        }
    }

    private fun handleOutputTreeResult(activityResult: ActivityResult) {
        val request = launchedOutputTreeRequest ?: return
        if (activityResult.resultCode == Activity.RESULT_CANCELED) {
            clearLaunchedOutputTreeRequest(
                request,
                viewModel.outputTreePickerCancelled(request),
            )
            return
        }
        val data = activityResult.data
        val treeUri = data?.data
        val isTreeUri =
            try {
                treeUri?.let(DocumentsContract::isTreeUri) == true
            } catch (_: RuntimeException) {
                false
            }
        val grantedFlags =
            exactOutputTreeGrantFlags(treeUri?.scheme, isTreeUri, data?.flags ?: 0)
        if (
            activityResult.resultCode != Activity.RESULT_OK ||
                treeUri == null ||
                grantedFlags == null
        ) {
            val disposition = viewModel.outputTreePickerCancelled(request)
            clearLaunchedOutputTreeRequest(request, disposition)
            if (disposition == OutputTreeCallbackDisposition.Accepted) {
                showToast(R.string.folder_permission_missing)
            }
            return
        }
        clearLaunchedOutputTreeRequest(
            request,
            viewModel.outputTreePickerSelected(request, treeUri, grantedFlags),
        )
    }

    private fun clearLaunchedOutputTreeRequest(
        request: OutputChangeRequest,
        disposition: OutputTreeCallbackDisposition,
    ) {
        when (disposition) {
            OutputTreeCallbackDisposition.Accepted,
            OutputTreeCallbackDisposition.DefiniteStale,
            -> if (launchedOutputTreeRequest == request) launchedOutputTreeRequest = null
        }
    }

    private fun startDocumentTextExport() {
        lifecycleScope.launch {
            val request = viewModel.beginDocumentTextExport()
            if (request == null) {
                showToast(R.string.text_export_failed)
                return@launch
            }
            launchedDocumentTextExportRequest = request
            val intent =
                Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("text/plain")
                    .putExtra(
                        Intent.EXTRA_TITLE,
                        sanitizeTextExportFileName(request.cacheId),
                    ).addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            try {
                documentTextExportLauncher.launch(intent)
            } catch (_: RuntimeException) {
                clearLaunchedDocumentTextExportRequest(
                    request,
                    viewModel.documentTextExportDestinationCancelled(request),
                )
                showToast(R.string.text_export_failed)
            }
        }
    }

    private fun handleDocumentTextExportResult(activityResult: ActivityResult) {
        val request = launchedDocumentTextExportRequest ?: return
        if (activityResult.resultCode == Activity.RESULT_CANCELED) {
            clearLaunchedDocumentTextExportRequest(
                request,
                viewModel.documentTextExportDestinationCancelled(request),
            )
            return
        }
        val data = activityResult.data
        val destination = data?.data
        val disposition =
            if (activityResult.resultCode == Activity.RESULT_OK && destination != null) {
                viewModel.exportDocumentText(request, destination, data.flags)
            } else {
                viewModel.documentTextExportDestinationCancelled(request)
            }
        clearLaunchedDocumentTextExportRequest(request, disposition)
        if (
            disposition == DocumentTextExportDisposition.Accepted &&
                (activityResult.resultCode != Activity.RESULT_OK || destination == null)
        ) {
            showToast(R.string.text_export_failed)
        }
    }

    private fun clearLaunchedDocumentTextExportRequest(
        request: DocumentActionRequest,
        disposition: DocumentTextExportDisposition,
    ) {
        when (disposition) {
            DocumentTextExportDisposition.Accepted,
            DocumentTextExportDisposition.DefiniteStale,
            -> if (launchedDocumentTextExportRequest == request) {
                launchedDocumentTextExportRequest = null
            }
        }
    }

    private fun runSystemAction(action: DetectedCodeAction) {
        val validated = validatedSystemAction(action)
        if (validated == null) {
            showToast(R.string.system_action_failed)
            return
        }
        val intent =
            when (validated) {
                is DetectedCodeAction.OpenUrl ->
                    Intent(Intent.ACTION_VIEW, Uri.parse(validated.url))
                        .addCategory(Intent.CATEGORY_BROWSABLE)
                is DetectedCodeAction.Dial ->
                    Intent(
                        Intent.ACTION_DIAL,
                        Uri.fromParts("tel", validated.phone, null),
                    )
                is DetectedCodeAction.ComposeEmail ->
                    Intent(
                        Intent.ACTION_SENDTO,
                        Uri.fromParts("mailto", validated.address, null),
                    ).apply {
                        validated.subject?.let { putExtra(Intent.EXTRA_SUBJECT, it) }
                        validated.body?.let { putExtra(Intent.EXTRA_TEXT, it) }
                    }
                is DetectedCodeAction.ComposeSms ->
                    Intent(
                        Intent.ACTION_SENDTO,
                        Uri.fromParts("smsto", validated.phone, null),
                    ).apply {
                        validated.message?.let { putExtra("sms_body", it) }
                    }
                is DetectedCodeAction.CreateContact ->
                    Intent(Intent.ACTION_INSERT)
                        .setType(ContactsContract.Contacts.CONTENT_TYPE)
                        .apply {
                            validated.name?.let {
                                putExtra(ContactsContract.Intents.Insert.NAME, it)
                            }
                            val phoneKeys =
                                listOf(
                                    ContactsContract.Intents.Insert.PHONE,
                                    ContactsContract.Intents.Insert.SECONDARY_PHONE,
                                    ContactsContract.Intents.Insert.TERTIARY_PHONE,
                                )
                            validated.phones.take(phoneKeys.size).forEachIndexed { index, value ->
                                putExtra(phoneKeys[index], value)
                            }
                            val emailKeys =
                                listOf(
                                    ContactsContract.Intents.Insert.EMAIL,
                                    ContactsContract.Intents.Insert.SECONDARY_EMAIL,
                                    ContactsContract.Intents.Insert.TERTIARY_EMAIL,
                                )
                            validated.emails.take(emailKeys.size).forEachIndexed { index, value ->
                                putExtra(emailKeys[index], value)
                            }
                        }
                is DetectedCodeAction.CreateCalendarEvent ->
                    Intent(Intent.ACTION_INSERT)
                        .setData(CalendarContract.Events.CONTENT_URI)
                        .putExtra(CalendarContract.Events.TITLE, validated.title)
                        .apply {
                            validated.startMillis?.let {
                                putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, it)
                            }
                            validated.endMillis?.let {
                                putExtra(CalendarContract.EXTRA_EVENT_END_TIME, it)
                            }
                        }
                is DetectedCodeAction.OpenGeo ->
                    Intent.createChooser(
                        Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("geo:${validated.latitude},${validated.longitude}"),
                        ),
                        getString(R.string.open_map),
                    )
                is DetectedCodeAction.OpenWifiSettings -> Intent(Settings.ACTION_WIFI_SETTINGS)
            }
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            showToast(R.string.system_action_failed)
        } catch (_: SecurityException) {
            showToast(R.string.system_action_failed)
        }
    }

    private fun startReadAloud() {
        stopReadAloud()
        speechPreparationJob =
            lifecycleScope.launch {
                val text = viewModel.currentReadAloudText()?.let(::validatedSpeechText)
                if (text == null) {
                    speechPreparationJob = null
                    showToast(R.string.tts_reading_failed)
                    return@launch
                }
                val engine = textToSpeech
                when (ttsInitializationGate.play(text, engine != null)) {
                    TtsPlayDecision.Initialize -> {
                        try {
                            val callback =
                                ttsInitializationGate.initializationCallback(
                                    post = { action ->
                                        lifecycleScope.launch(Dispatchers.Main) { action() }
                                    },
                                    initialized = ::onInit,
                                )
                            textToSpeech = TextToSpeech(this@MainActivity, callback)
                        } catch (_: RuntimeException) {
                            ttsInitializationGate.initialized(success = false)
                            showToast(R.string.tts_reading_failed)
                        }
                    }
                    TtsPlayDecision.Queue -> Unit
                    TtsPlayDecision.Speak -> speak(checkNotNull(engine), text)
                }
                speechPreparationJob = null
            }
    }

    private fun speak(engine: TextToSpeech, text: String) {
        val systemLanguageTag =
            LocaleList.getDefault().get(0)?.toLanguageTag() ?: Locale.getDefault().toLanguageTag()
        val languageTag =
            resolveReadAloudLanguageTag(
                viewModel.currentSettings().readAloudLanguage,
                currentAppLanguage().languageTag,
                systemLanguageTag,
            )
        val locale = Locale.forLanguageTag(languageTag)
        val languageReady =
            try {
                engine.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE &&
                    engine.setLanguage(locale) >= TextToSpeech.LANG_AVAILABLE
            } catch (_: RuntimeException) {
                false
            }
        if (!languageReady) {
            showToast(R.string.tts_language_unavailable)
            return
        }
        val utteranceId = ttsInitializationGate.beginUtterance()
        val result =
            try {
                engine.speak(
                    text,
                    TextToSpeech.QUEUE_FLUSH,
                    null,
                    utteranceId,
                )
            } catch (_: RuntimeException) {
                TextToSpeech.ERROR
            }
        if (result == TextToSpeech.ERROR) {
            finishReadAloud(utteranceId, failed = true)
        }
    }

    private fun finishReadAloud(utteranceId: String?, failed: Boolean) {
        runOnUiThread {
            if (ttsInitializationGate.finishUtterance(utteranceId) && failed) {
                showToast(R.string.tts_reading_failed)
            }
        }
    }

    private fun stopReadAloud() {
        speechPreparationJob?.cancel()
        speechPreparationJob = null
        ttsInitializationGate.stop()
        textToSpeech?.stop()
    }

    private fun dismissDocumentAction() {
        stopReadAloud()
        viewModel.dismissDocumentAction()
    }

    private fun processScannerResult(data: Intent?) {
        if (data == null) {
            viewModel.scannerResultFailed(UiMessage(R.string.scanner_result_error))
            return
        }
        try {
            val result = GmsDocumentScanningResult.fromActivityResultIntent(data)
            if (result == null) {
                viewModel.scannerResultFailed(UiMessage(R.string.scanner_result_error))
                return
            }
            val pages = result.pages
            if (pages.isNullOrEmpty()) {
                viewModel.scannerResultFailed(UiMessage(R.string.scanner_result_error))
                return
            }
            viewModel.processScan(pages.map { it.imageUri })
        } catch (_: RuntimeException) {
            viewModel.scannerResultFailed(UiMessage(R.string.scanner_result_error))
        }
    }

    private fun startVisualMarkScan() {
        viewModel.beginVisualMarkScan()
    }

    private fun visualMarkPreparationIsCurrent(source: MarkEditorSource, generation: Long): Boolean =
        !isFinishing && !isDestroyed && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
            visualMarkPreparationGate.isPreparing(generation) &&
            viewModel.preparingVisualMarkScanSource() == source

    private fun requestVisualMarkScannerIntent(source: MarkEditorSource, generation: Long) {
        try {
            val options =
                GmsDocumentScannerOptions.Builder()
                    .setGalleryImportAllowed(false)
                    .setPageLimit(1)
                    .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
                    .setScannerMode(scannerMode(ScannerPurpose.VisualMark))
                    .build()
            GmsDocumentScanning.getClient(options)
                .getStartScanIntent(this)
                .addOnSuccessListener { intentSender ->
                    if (!visualMarkPreparationIsCurrent(source, generation)) return@addOnSuccessListener
                    try {
                        visualMarkScannerLauncher.launch(
                            IntentSenderRequest.Builder(intentSender).build(),
                        )
                        visualMarkPreparationGate.markLaunched(generation)
                        viewModel.visualMarkScannerLaunched(source)
                    } catch (_: RuntimeException) {
                        visualMarkPreparationGate.fail(generation)
                        viewModel.visualMarkScannerFailed(source)
                    }
                }.addOnFailureListener {
                    if (visualMarkPreparationIsCurrent(source, generation)) {
                        visualMarkPreparationGate.fail(generation)
                        viewModel.visualMarkScannerFailed(source)
                    }
                }
        } catch (_: RuntimeException) {
            if (visualMarkPreparationIsCurrent(source, generation)) {
                visualMarkPreparationGate.fail(generation)
                viewModel.visualMarkScannerFailed(source)
            }
        }
    }

    private fun handleVisualMarkScannerResult(activityResult: ActivityResult) {
        val source = viewModel.currentVisualMarkScanSource() ?: return
        when (activityResult.resultCode) {
            Activity.RESULT_CANCELED -> {
                if (scannerIntentSenderFailed(
                        activityResult.data?.action,
                        activityResult.data?.hasExtra(
                            ActivityResultContracts.StartIntentSenderForResult.EXTRA_SEND_INTENT_EXCEPTION,
                        ) == true,
                    )
                ) {
                    viewModel.visualMarkScannerFailed(source)
                } else {
                    viewModel.visualMarkScannerCancelled(source)
                }
            }
            Activity.RESULT_OK -> {
                val uri =
                    try {
                        GmsDocumentScanningResult.fromActivityResultIntent(activityResult.data)
                            ?.pages
                            ?.singleOrNull()
                            ?.imageUri
                    } catch (_: RuntimeException) {
                        null
                    }
                if (uri == null) {
                    viewModel.visualMarkScannerFailed(source)
                } else {
                    viewModel.importScannedVisualMark(source, uri)
                }
            }
            else -> viewModel.visualMarkScannerFailed(source)
        }
    }

    private fun currentAppLanguage(): AppLanguage {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            val languageTag =
                getSharedPreferences(LEGACY_APP_LANGUAGE_PREFS, Context.MODE_PRIVATE)
                    .getString(LEGACY_APP_LANGUAGE, null)
            return appLanguageForTag(languageTag)
        }
        return currentPlatformAppLanguage()
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun currentPlatformAppLanguage(): AppLanguage {
        val localeManager = getSystemService(LocaleManager::class.java) ?: return AppLanguage.System
        return appLanguageForTag(localeManager.applicationLocales.get(0)?.toLanguageTag())
    }

    private fun setAppLanguage(language: AppLanguage) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            if (currentAppLanguage() == language) return
            getSharedPreferences(LEGACY_APP_LANGUAGE_PREFS, Context.MODE_PRIVATE)
                .edit()
                .apply {
                    if (language.languageTag == null) {
                        remove(LEGACY_APP_LANGUAGE)
                    } else {
                        putString(LEGACY_APP_LANGUAGE, language.languageTag)
                    }
                }.apply()
            recreate()
            return
        }
        setPlatformAppLanguage(language)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun setPlatformAppLanguage(language: AppLanguage) {
        val locales =
            language.languageTag?.let(LocaleList::forLanguageTags)
                ?: LocaleList.getEmptyLocaleList()
        val localeManager = getSystemService(LocaleManager::class.java) ?: return
        if (localeManager.applicationLocales != locales) {
            localeManager.applicationLocales = locales
        }
    }

    private fun supportedDefaultEmailSubjects(): Set<String> =
        AppLanguage.entries.mapNotNull { it.languageTag }.mapTo(mutableSetOf()) { languageTag ->
            val configuration = Configuration(resources.configuration)
            configuration.setLocales(LocaleList.forLanguageTags(languageTag))
            createConfigurationContext(configuration).getString(R.string.default_email_subject)
        }

    private fun shareCurrentPdf() {
        shareCurrentScan(::pdfShareIntent)
    }

    private fun shareRecentPdf(cacheId: String) {
        val action = viewModel.beginRecentShare(cacheId)
        if (action == null) {
            showToast(R.string.share_failed)
            return
        }
        val settings = viewModel.currentSettings()
        lifecycleScope.launch {
            val prepared =
                try {
                    withContext(Dispatchers.IO) {
                        val scan = viewModel.recentScanForShare(action) ?: return@withContext null
                        pdfShareIntent(this@MainActivity, scan, settings)
                    }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    null
                }
            if (prepared == null) {
                if (viewModel.recentShareUnavailable(action)) {
                    showToast(R.string.share_failed)
                }
                return@launch
            }
            if (!viewModel.claimRecentShare(action)) {
                return@launch
            }
            try {
                if (!launchShareChooser(prepared)) {
                    showToast(R.string.share_failed)
                }
            } catch (_: RuntimeException) {
                showToast(R.string.share_failed)
            }
        }
    }

    private fun shareCurrentImages() {
        val action = viewModel.beginResultImageShare()
        if (action == null) {
            showToast(R.string.share_failed)
            return
        }
        val settings = viewModel.currentSettings()
        lifecycleScope.launch {
            val prepared =
                try {
                    viewModel.prepareResultImageShare(action)
                } catch (cancellation: CancellationException) {
                    viewModel.resultImageShareFailed(action)
                    throw cancellation
                } catch (_: Exception) {
                    null
                }
            if (prepared == null) {
                viewModel.resultImageShareFailed(action)
                showToast(R.string.share_failed)
                return@launch
            }
            val payload =
                try {
                    withContext(Dispatchers.IO) {
                        val intent =
                            prepared.privateCopies?.let { copies ->
                                imageShareIntent(this@MainActivity, copies, settings)
                            } ?: imageShareIntent(this@MainActivity, prepared.scan.cached, settings)
                        if (
                            prepared.privateCopies != null &&
                                !markPreparedImageShareLaunched(prepared.privateCopies)
                        ) {
                            error("Prepared image share could not be leased")
                        }
                        intent
                    }
                } catch (cancellation: CancellationException) {
                    prepared.privateCopies?.let { copies ->
                        withContext(NonCancellable + Dispatchers.IO) {
                            cleanupPreparedImageShare(copies)
                        }
                    }
                    viewModel.resultImageShareFailed(action)
                    throw cancellation
                } catch (_: Exception) {
                    prepared.privateCopies?.let { copies ->
                        withContext(Dispatchers.IO) { cleanupPreparedImageShare(copies) }
                    }
                    viewModel.resultImageShareFailed(action)
                    showToast(R.string.share_failed)
                    return@launch
                }
            if (!viewModel.claimResultImageShare(action)) {
                prepared.privateCopies?.let { copies ->
                    withContext(Dispatchers.IO) { cleanupPreparedImageShare(copies) }
                }
                return@launch
            }
            val chooserLaunched =
                try {
                    launchShareChooser(payload)
                } catch (_: RuntimeException) {
                    false
                }
            if (!chooserLaunched) {
                prepared.privateCopies?.let { copies ->
                    lifecycleScope.launch(Dispatchers.IO) { cleanupPreparedImageShare(copies) }
                }
                showToast(R.string.share_failed)
            }
        }
    }

    private fun shareCurrentScan(
        createIntent: (Context, SavedScan, AppSettings) -> Intent,
    ) {
        val result = viewModel.state.value as? ScreenState.Result
        val scan = result?.scan
        if (scan == null || result.resultActionsBlocked) {
            showToast(R.string.share_failed)
            return
        }
        val settings = viewModel.currentSettings()
        try {
            val shareIntent = createIntent(this, scan, settings)
            if (!launchShareChooser(shareIntent)) {
                showToast(R.string.share_failed)
            }
        } catch (_: Exception) {
            showToast(R.string.share_failed)
        }
    }

    private fun printCurrentScan() {
        val result = viewModel.state.value as? ScreenState.Result
        val scan = result?.scan?.cached
        if (scan == null || result.resultActionsBlocked) {
            showToast(R.string.print_open_failed)
            return
        }
        try {
            val printManager = getSystemService(PrintManager::class.java)
            if (printManager == null) {
                showToast(R.string.print_open_failed)
                return
            }
            printManager.print(
                scan.pdf.name,
                ScanPrintAdapter(this, scan.pdf.name, scan.pages),
                null,
            )
        } catch (_: RuntimeException) {
            showToast(R.string.print_open_failed)
        }
    }

    private fun showToast(message: Int) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
