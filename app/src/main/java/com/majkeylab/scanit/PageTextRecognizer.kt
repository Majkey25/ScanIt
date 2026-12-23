package com.majkeylab.scanit

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

private const val MAX_REMEMBERED_PAGES = MAX_SCAN_PAGES * 2

/** What one OCR pass learns about a page. Elements use page 0 until a snapshot assigns the real page. */
internal data class RecognizedPage(
    val text: String,
    val elements: List<OcrElement>,
    val orientation: ImageExifOrientation = ImageExifOrientation.Normal,
)

/**
 * Orientation, the PDF text layer and Document Actions share one OCR pass per page image. Results are
 * kept in memory and keyed by file content, so text can only be reused for exactly the same pixels.
 */
internal class PageTextRecognizer {
    private val remembered =
        object : LinkedHashMap<String, RecognizedPage>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, RecognizedPage>): Boolean =
                size > MAX_REMEMBERED_PAGES
        }

    /** Fails when a page cannot be read. */
    suspend fun recognize(pages: List<File>, script: OcrScript): List<RecognizedPage> =
        run(pages, script, isCancelled = { false }) { it.getOrThrow() }

    /** A missing model or an unreadable page yields null, so scanning never depends on OCR. */
    suspend fun recognizeAvailable(
        pages: List<File>,
        script: OcrScript,
        isCancelled: () -> Boolean = { false },
        onPageStarted: (Int) -> Unit = {},
    ): List<RecognizedPage?> {
        val recognized =
            run(pages, script, isCancelled, onPageStarted) { it.getOrNull() }
        return if (script != OcrScript.Latin && recognized.all { it == null }) {
            run(pages, OcrScript.Latin, isCancelled, onPageStarted) { it.getOrNull() }
        } else {
            recognized
        }
    }

    private suspend fun <T> run(
        pages: List<File>,
        script: OcrScript,
        isCancelled: () -> Boolean,
        onPageStarted: (Int) -> Unit = {},
        use: (Result<RecognizedPage>) -> T,
    ): List<T> =
        withDocumentActionOwner {
            require(pages.size in 1..MAX_SCAN_PAGES) { "OCR page count is invalid" }
            val recognizer = lazy(LazyThreadSafetyMode.NONE) { textRecognizer(script) }
            val results = ArrayList<T>(pages.size)
            val prepared = flow { pages.forEach { emit(prepare(it, script)) } }
            try {
                // Decode the next page while the current one is recognized, if memory allows two pages.
                val ordered =
                    if (maxParallelPages > 1) {
                        prepared.buffer(Channel.RENDEZVOUS).flowOn(Dispatchers.IO)
                    } else {
                        prepared
                    }
                ordered.collect { page ->
                    if (isCancelled()) throw CancellationException("Text recognition cancelled")
                    if (page.known == null) onPageStarted(results.size)
                    results += use(page.recognize(recognizer))
                }
            } finally {
                if (recognizer.isInitialized()) recognizer.value.close()
            }
            results
        }

    private fun prepare(file: File, script: OcrScript): PreparedPage =
        try {
            val page = validatedDocumentActionPage(file)
            val key =
                "${script.wireValue}:" +
                    page.inputStream().use { readOutputFingerprint(it, page.length()) }.sha256
            val known = synchronized(remembered) { remembered[key] }
            PreparedPage(key, known, if (known == null) decodeDocumentActionBitmap(page) else null)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            PreparedPage(failure = failure)
        }

    private suspend fun PreparedPage.recognize(
        recognizer: Lazy<TextRecognizer>,
    ): Result<RecognizedPage> {
        known?.let { return Result.success(it) }
        val image = bitmap ?: return Result.failure(checkNotNull(failure))
        return try {
            currentCoroutineContext().ensureActive()
            val text = recognizer.value.process(InputImage.fromBitmap(image, 0)).awaitResult()
            val page = recognizedPage(text, image.width, image.height)
            synchronized(remembered) { remembered[checkNotNull(key)] = page }
            Result.success(page)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            Result.failure(failure)
        } finally {
            image.recycle()
        }
    }

    private class PreparedPage(
        val key: String? = null,
        val known: RecognizedPage? = null,
        val bitmap: Bitmap? = null,
        val failure: Exception? = null,
    )
}

private fun textRecognizer(script: OcrScript): TextRecognizer =
    when (script) {
        OcrScript.Auto -> error("OCR script must be resolved")
        OcrScript.Latin -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        OcrScript.Chinese ->
            TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

private fun recognizedPage(text: Text, width: Int, height: Int): RecognizedPage {
    if (!isValidUnicode(text.text)) throw IOException("OCR text is invalid")
    val lines = text.textBlocks.flatMap(Text.TextBlock::getLines)
    val elements =
        lines.flatMap(Text.Line::getElements).mapNotNull { element ->
            val value = element.text
            if (value.isBlank() || !isValidUnicode(value)) return@mapNotNull null
            val box = element.boundingBox ?: return@mapNotNull null
            // Words touching the page edge can reach a pixel past it.
            normalizedRect(
                box.left.coerceAtLeast(0),
                box.top.coerceAtLeast(0),
                box.right.coerceAtMost(width),
                box.bottom.coerceAtMost(height),
                width,
                height,
            )?.let { OcrElement(0, value, it, width.toFloat() / height) }
        }
    val orientation =
        selectDocumentOrientation(
            lines.mapNotNull { line ->
                line.text.count(Char::isLetterOrDigit).takeIf { it > 0 }?.let { characters ->
                    DocumentLineOrientationEvidence(line.angle, characters)
                }
            },
        )
    return RecognizedPage(text.text, elements, orientation)
}

/** Joins page results under the shared text limits. */
internal fun documentOcrSnapshot(pages: List<RecognizedPage>): DocumentOcrSnapshot {
    val pageTexts = ArrayList<String>(pages.size)
    val elements = ArrayList<OcrElement>()
    var textCharacters = 0
    var elementCharacters = 0
    var truncated = false
    pages.forEachIndexed { index, page ->
        val pageText = boundedTextPrefix(page.text, MAX_DOCUMENT_TEXT_CHARACTERS - textCharacters)
        pageTexts += pageText
        textCharacters += pageText.length
        if (pageText.length != page.text.length) truncated = true
        for (element in page.elements) {
            if (element.value.length > MAX_DOCUMENT_TEXT_CHARACTERS - elementCharacters) {
                truncated = true
                continue
            }
            elements += element.copy(page = index)
            elementCharacters += element.value.length
        }
    }
    return DocumentOcrSnapshot(pageTexts, elements, truncated)
}
