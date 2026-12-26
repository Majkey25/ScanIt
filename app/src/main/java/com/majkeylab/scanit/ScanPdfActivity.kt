package com.majkeylab.scanit

import android.app.Application
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.withStarted
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val SCAN_PDF_ACTION = "com.majkeylab.scanit.action.SCAN_PDF"
private const val LISTS_PACKAGE = "com.majkeylab.sheetset"
private const val SCAN_RESULT_DIR = "scan-results"

internal fun acceptsScanRequest(action: String?, caller: String?, debug: Boolean): Boolean =
    action == SCAN_PDF_ACTION && (caller == LISTS_PACKAGE ||
        debug && (caller == "$LISTS_PACKAGE.studioqa" || caller == "$LISTS_PACKAGE.debug"))

// The recipient must get one result even if the scanner rotates during a long copy.
internal class ScanPdfTransfer(application: Application) : AndroidViewModel(application) {
    var pending: Deferred<Intent>? = null
        private set

    fun prepare(source: Uri): Deferred<Intent> =
        pending ?: viewModelScope.async { prepareScanResult(getApplication(), source) }
            .also { pending = it }
}

// This flow never opens a previous scan or accepts a source URI from the caller.
class ScanPdfActivity : ComponentActivity() {
    private val transfer by viewModels<ScanPdfTransfer>()
    private var waitingForScanner = false
    private val scanner = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        waitingForScanner = false
        if (result.resultCode != RESULT_OK) {
            finish()
            return@registerForActivityResult
        }
        val pdf = try {
            result.data?.let { GmsDocumentScanningResult.fromActivityResultIntent(it)?.pdf }
        } catch (_: RuntimeException) {
            null
        }
        if (pdf == null || !isAcceptedScanPageCount(pdf.pageCount)) {
            failScan()
            return@registerForActivityResult
        }
        returnWhenReady(transfer.prepare(pdf.uri))
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(localizedLegacyContext(newBase))
    }

    private fun returnWhenReady(copy: Deferred<Intent>) {
        lifecycleScope.launch {
            try {
                val response = copy.await()
                lifecycle.withStarted {
                    if (!isFinishing) {
                        setResult(RESULT_OK, response)
                        finish()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failScan()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        if (!acceptsScanRequest(intent.action, callingPackage, BuildConfig.DEBUG)) {
            finish()
            return
        }
        transfer.pending?.let {
            returnWhenReady(it)
            return
        }
        if (savedInstanceState?.getBoolean("copying") == true) {
            // The process died. Never reopen the camera or recover an unrelated scan.
            failScan()
            return
        }
        waitingForScanner = savedInstanceState?.getBoolean("waiting") == true
        if (waitingForScanner) return
        if (BuildConfig.FLAVOR == "play") {
            checkPlayAgeSignalsOnLaunch(::startScanner)
        } else {
            startScanner()
        }
    }

    private fun startScanner() {
        try {
            val settings = SettingsStore(this).load()
            val options = GmsDocumentScannerOptions.Builder()
                .setGalleryImportAllowed(settings.allowGallery)
                .setPageLimit(scannerPageLimit(settings.multipage))
                .setScannerMode(scannerMode(ScannerPurpose.Document))
                .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_PDF)
                .build()
            GmsDocumentScanning.getClient(options).getStartScanIntent(this)
                .addOnSuccessListener { sender ->
                    lifecycleScope.launch {
                        lifecycle.withStarted {
                            if (!isFinishing) {
                                try {
                                    waitingForScanner = true
                                    scanner.launch(IntentSenderRequest.Builder(sender).build())
                                } catch (_: RuntimeException) {
                                    failScan()
                                }
                            }
                        }
                    }
                }
                .addOnFailureListener { failScan() }
        } catch (_: RuntimeException) {
            failScan()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("waiting", waitingForScanner)
        outState.putBoolean("copying", transfer.pending != null)
        super.onSaveInstanceState(outState)
    }

    private fun failScan() {
        if (isFinishing || isDestroyed) return
        Toast.makeText(this, R.string.scanner_result_error, Toast.LENGTH_SHORT).show()
        finish()
    }
}

internal fun pruneScanResults(cacheDir: File, now: Long) {
    val directory = File(cacheDir, SCAN_RESULT_DIR)
    val cutoff = now - TimeUnit.HOURS.toMillis(1)
    directory.listFiles()?.forEach { file ->
        if (file.name.startsWith("scan-") && file.extension == "pdf" && file.lastModified() < cutoff) {
            file.delete()
        }
    }
}

internal suspend fun prepareScanResult(context: Context, source: Uri): Intent = withContext(Dispatchers.IO) {
    val directory = File(context.cacheDir, SCAN_RESULT_DIR)
    if (!directory.mkdirs() && !directory.isDirectory) throw IOException("Cannot create scan directory")
    pruneScanResults(context.cacheDir, System.currentTimeMillis())
    val copy = File.createTempFile("scan-", ".pdf", directory)
    try {
        copyProviderInput(context.contentResolver, source, copy, MAX_SCAN_SOURCE_PAGE_BYTES)
        val header = ByteArray(5)
        copy.inputStream().use { java.io.DataInputStream(it).readFully(header) }
        if (!header.contentEquals("%PDF-".toByteArray())) {
            throw IOException("Missing PDF header")
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", copy)
        Intent().apply {
            setDataAndType(uri, "application/pdf")
            clipData = ClipData.newRawUri("PDF", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    } catch (failure: Throwable) {
        copy.delete()
        throw failure
    }
}
