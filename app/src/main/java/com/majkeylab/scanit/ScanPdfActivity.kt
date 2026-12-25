package com.majkeylab.scanit

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val SCAN_PDF_ACTION = "com.majkeylab.scanit.action.SCAN_PDF"
private const val LISTS_PACKAGE = "com.majkeylab.sheetset"
private const val SCAN_RESULT_DIR = "scan-results"

internal fun acceptsScanRequest(action: String?, caller: String?, debug: Boolean): Boolean =
    action == SCAN_PDF_ACTION && (caller == LISTS_PACKAGE ||
        debug && (caller == "$LISTS_PACKAGE.studioqa" || caller == "$LISTS_PACKAGE.debug"))

// This flow never opens a previous scan or accepts a source URI from the caller.
class ScanPdfActivity : ComponentActivity() {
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
        lifecycleScope.launch {
            try {
                val response = prepareScanResult(applicationContext, pdf.uri)
                if (!isFinishing && !isDestroyed) {
                    setResult(RESULT_OK, response)
                    finish()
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
        if (savedInstanceState != null) {
            waitingForScanner = savedInstanceState.getBoolean("waiting")
            if (!waitingForScanner) finish()
            return
        }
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
                    if (isFinishing || isDestroyed) return@addOnSuccessListener
                    try {
                        waitingForScanner = true
                        scanner.launch(IntentSenderRequest.Builder(sender).build())
                    } catch (_: RuntimeException) {
                        failScan()
                    }
                }
                .addOnFailureListener { failScan() }
        } catch (_: RuntimeException) {
            failScan()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("waiting", waitingForScanner)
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
