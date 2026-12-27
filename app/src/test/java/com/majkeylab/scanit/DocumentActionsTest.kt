package com.majkeylab.scanit

import android.content.ClipDescription
import com.google.android.gms.common.moduleinstall.ModuleAvailabilityResponse
import com.google.android.gms.common.moduleinstall.ModuleInstallClient
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.mlkit.common.MlKitException
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.face.FaceDetector
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.ArrayDeque
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DocumentActionsTest {
    @Test
    fun selectedPageSafeShareProcessesOneFileAndKeepsOriginalPageIdentity() = runBlocking {
        val pages = listOf(File("page-0.jpg"), File("unrelated-failure.jpg"), File("page-2.jpg"))
        val analysisPages =
            safeShareAnalysisPages(pages, SafeShareScope.SelectedPage, selectedPage = 2)
        var processedPages = emptyList<File>()

        val snapshot =
            extractSafeShareOcr(analysisPages) { selectedFiles ->
                processedPages = selectedFiles
                if (selectedFiles.any { it.name == "unrelated-failure.jpg" }) {
                    throw IOException("Unrelated page must not be processed")
                }
                DocumentOcrSnapshot(
                    pageTexts = listOf("person@example.com"),
                    elements =
                        listOf(
                            OcrElement(
                                page = 0,
                                value = "person@example.com",
                                bounds = NormalizedRect(0.1f, 0.2f, 0.4f, 0.3f),
                            ),
                        ),
                    truncated = false,
                )
            }
        val suggestion =
            safeShareEntitySuggestion(buildDocumentEntityCandidates(snapshot.elements).single())
                ?.onOriginalSafeSharePage(analysisPages)
        val regions =
            safeShareRegions(
                buildSafeShareAnalysis(pageCount = pages.size, listOfNotNull(suggestion)),
                SafeShareScope.SelectedPage,
                selectedPage = 2,
            )

        assertEquals(listOf(pages[2]), processedPages)
        assertEquals(listOf(IndexedValue(2, pages[2])), analysisPages)
        assertEquals(2, regions.single().page)
        assertEquals("suggestion-2-0", regions.single().id)
        assertEquals(NormalizedRect(0.09f, 0.19f, 0.41f, 0.31f), regions.single().bounds)

        val selectedOwnedSnapshot =
            DocumentOcrSnapshot(
                pageTexts = listOf("first", "unrelated", "person@example.com"),
                elements =
                    listOf(
                        OcrElement(0, "first", NormalizedRect(0f, 0f, 0.1f, 0.1f)),
                        OcrElement(2, "person@example.com", NormalizedRect(0.1f, 0.2f, 0.4f, 0.3f)),
                    ),
                truncated = false,
            ).selectSafeSharePages(analysisPages)
        assertEquals(listOf("person@example.com"), selectedOwnedSnapshot.pageTexts)
        assertEquals(0, selectedOwnedSnapshot.elements.single().page)
    }

    @Test
    fun allPagesSafeShareAnalysisStillProcessesEveryPageInOrder() {
        val pages = listOf(File("page-0.jpg"), File("page-1.jpg"), File("page-2.jpg"))

        assertEquals(
            pages.mapIndexed(::IndexedValue),
            safeShareAnalysisPages(pages, SafeShareScope.AllPages, selectedPage = 1),
        )
    }

    @Test
    fun safeShareConvertsOnlyMechanicalSensitiveEntitiesAndBoundedCodes() {
        val emailBounds = NormalizedRect(0.1f, 0.2f, 0.4f, 0.3f)
        val cardBounds = NormalizedRect(0.2f, 0.4f, 0.6f, 0.5f)
        val codeBounds = NormalizedRect(0.5f, 0.6f, 0.9f, 0.9f)
        val entities =
            listOf(
                DocumentEntityCandidate(0, DocumentEntityKind.Email, "person@example.com", emailBounds),
                DocumentEntityCandidate(0, DocumentEntityKind.PaymentCard, "4111111111111111", cardBounds),
                DocumentEntityCandidate(0, DocumentEntityKind.Money, "EUR 12.00", cardBounds),
                DocumentEntityCandidate(0, DocumentEntityKind.Date, "18.08.2026", cardBounds),
            )
        val codeBoundsCandidates = listOf(codeBounds, null)

        val analysis =
            buildSafeShareAnalysis(
                pageCount = 1,
                candidates =
                    entities.mapNotNull(::safeShareEntitySuggestion) +
                        codeBoundsCandidates.mapNotNull { safeShareCodeSuggestion(0, it) },
                padding = 0f,
            )

        assertEquals(
            listOf(
                RedactionSuggestion(0, SensitiveRegionKind.Email, emailBounds),
                RedactionSuggestion(0, SensitiveRegionKind.PaymentCard, cardBounds),
                RedactionSuggestion(0, SensitiveRegionKind.Code, codeBounds),
            ),
            analysis.suggestions,
        )
    }

    @Test
    fun safeSharePadsClampsAndMergesOnlyOverlappingSameKindOnSamePage() {
        val analysis =
            buildSafeShareAnalysis(
                pageCount = 2,
                candidates =
                    listOf(
                        RedactionSuggestion(
                            0,
                            SensitiveRegionKind.Email,
                            NormalizedRect(0f, 0.25f, 0.5f, 0.5f),
                        ),
                        RedactionSuggestion(
                            0,
                            SensitiveRegionKind.Email,
                            NormalizedRect(0.375f, 0.375f, 0.75f, 0.75f),
                        ),
                        RedactionSuggestion(
                            0,
                            SensitiveRegionKind.Face,
                            NormalizedRect(0.375f, 0.375f, 0.75f, 0.75f),
                        ),
                        RedactionSuggestion(
                            1,
                            SensitiveRegionKind.Email,
                            NormalizedRect(0.375f, 0.375f, 0.75f, 0.75f),
                        ),
                    ),
                padding = 0.125f,
            )

        assertEquals(
            listOf(
                RedactionSuggestion(
                    0,
                    SensitiveRegionKind.Email,
                    NormalizedRect(0f, 0.125f, 0.875f, 0.875f),
                ),
                RedactionSuggestion(
                    0,
                    SensitiveRegionKind.Face,
                    NormalizedRect(0.25f, 0.25f, 0.875f, 0.875f),
                ),
                RedactionSuggestion(
                    1,
                    SensitiveRegionKind.Email,
                    NormalizedRect(0.25f, 0.25f, 0.875f, 0.875f),
                ),
            ),
            analysis.suggestions,
        )
    }

    @Test
    fun safeShareAllowsFullPagesAndRejectsRegionAndPageOverflow() {
        val candidates =
            List(300) { index ->
                val left = index / 600f
                RedactionSuggestion(
                    0,
                    SensitiveRegionKind.Face,
                    NormalizedRect(left, 0f, left + 1f / 1_200f, 1f),
                )
            } +
                RedactionSuggestion(
                    MAX_SCAN_PAGES - 1,
                    SensitiveRegionKind.Code,
                    NormalizedRect(0f, 0f, 1f, 1f),
                )

        expectFailure<IOException> {
            buildSafeShareAnalysis(
                pageCount = MAX_SCAN_PAGES,
                candidates = candidates,
                padding = 0f,
            )
        }
        val analysis =
            buildSafeShareAnalysis(
                pageCount = MAX_SCAN_PAGES,
                candidates = candidates.take(MAX_SAFE_SHARE_SUGGESTIONS_PER_PAGE) + candidates.last(),
                padding = 0f,
            )

        assertEquals(MAX_SCAN_PAGES, analysis.pageCount)
        assertEquals(MAX_SAFE_SHARE_SUGGESTIONS_PER_PAGE, analysis.suggestions.count { it.page == 0 })
        assertEquals(1, analysis.suggestions.count { it.page == MAX_SCAN_PAGES - 1 })
        expectFailure<IllegalArgumentException> {
            buildSafeShareAnalysis(MAX_SCAN_PAGES + 1, emptyList())
        }
    }

    @Test
    fun safeShareRejectsMalformedFaceBounds() {
        assertEquals(
            RedactionSuggestion(
                0,
                SensitiveRegionKind.Face,
                NormalizedRect(0.1f, 0.2f, 0.5f, 0.8f),
            ),
            safeShareFaceSuggestion(0, 10, 20, 50, 80, 100, 100),
        )
        assertNull(safeShareFaceSuggestion(0, -1, 20, 50, 80, 100, 100))
        assertNull(safeShareFaceSuggestion(0, 50, 20, 10, 80, 100, 100))
        assertNull(safeShareFaceSuggestion(0, 10, 20, 101, 80, 100, 100))
        assertNull(safeShareFaceSuggestion(0, 10, 20, 50, 80, 0, 100))
        assertNull(safeShareFaceSuggestion(MAX_SCAN_PAGES, 10, 20, 50, 80, 100, 100))
    }

    @Test
    fun faceModelBoundaryDistinguishesNoFaceFromUnavailableDownload() = runBlocking {
        val availableModule = RecordingSafeShareFaceModule(listOf(true, true))
        val availableBoundary = SafeShareFaceModelBoundary(availableModule)

        availableBoundary.requireAvailable()
        availableBoundary.verifyEmptyResult(isEmpty = true)
        availableBoundary.verifyEmptyResult(isEmpty = false)

        assertTrue(buildSafeShareAnalysis(1, emptyList()).suggestions.isEmpty())
        assertEquals(listOf("available", "available"), availableModule.events)

        val downloadingModule = RecordingSafeShareFaceModule(listOf(true, false))
        val downloadingBoundary = SafeShareFaceModelBoundary(downloadingModule)

        downloadingBoundary.requireAvailable()
        val failure =
            expectSuspendFailure<SafeShareModelUnavailableException> {
                downloadingBoundary.verifyEmptyResult(isEmpty = true)
            }

        assertEquals(
            DocumentActionFailureKind.ModelUnavailable,
            documentActionFailureKind(failure),
        )
        assertEquals(listOf("available", "available", "deferred"), downloadingModule.events)
    }

    @Test
    fun playServicesFaceModuleWiresExactDetectorAndWaitsAvailabilityTerminalOnCancellation() =
        runBlocking {
            val availability = TaskCompletionSource<ModuleAvailabilityResponse>()
            val deferred = TaskCompletionSource<Void?>()
            var availabilityDetector: Any? = null
            var deferredDetector: Any? = null
            val detector =
                Proxy.newProxyInstance(
                    FaceDetector::class.java.classLoader,
                    arrayOf(FaceDetector::class.java),
                ) { _, method, _ ->
                    throw AssertionError("Unexpected FaceDetector call: ${method.name}")
                } as FaceDetector
            val client =
                Proxy.newProxyInstance(
                    ModuleInstallClient::class.java.classLoader,
                    arrayOf(ModuleInstallClient::class.java),
                ) { _, method, arguments ->
                    when (method.name) {
                        "areModulesAvailable" -> {
                            availabilityDetector = (arguments?.single() as Array<*>).single()
                            availability.task
                        }
                        "deferredInstall" -> {
                            deferredDetector = (arguments?.single() as Array<*>).single()
                            deferred.task
                        }
                        else -> throw AssertionError("Unexpected ModuleInstallClient call: ${method.name}")
                    }
                } as ModuleInstallClient
            val module = PlayServicesSafeShareFaceModule(client, detector)
            val availabilityJob =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    module.areModulesAvailable()
                }

            assertSame(detector, availabilityDetector)
            availabilityJob.cancel()
            assertFalse(availabilityJob.isCompleted)
            availability.setException(IOException("terminal availability failure"))
            availabilityJob.join()
            assertTrue(availabilityJob.isCancelled)

            val deferredJob =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    module.deferredInstall()
                }
            assertSame(detector, deferredDetector)
            deferred.setResult(null)
            deferredJob.join()
            assertFalse(deferredJob.isCancelled)
        }

    @Test
    fun taskAwaitKeepsOwnerAliveUntilTaskTerminalAfterCoroutineCancellation() = runBlocking {
        val completion = TaskCompletionSource<String>()
        var ownerReleased = false
        val job =
            launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    completion.task.awaitResult()
                } finally {
                    ownerReleased = true
                }
            }

        job.cancel()

        assertFalse(ownerReleased)
        assertFalse(job.isCompleted)
        completion.setResult("late result")
        job.join()
        assertTrue(ownerReleased)
        assertTrue(job.isCancelled)
    }

    @Test
    fun taskCancellationIsOrdinaryFailureWhileOwnerCoroutineIsActive() {
        val outcome =
            completedTaskResult(
                cancelled = true,
                successful = false,
                result = { error("Cancelled task has no result") },
                exception = { null },
            )

        assertTrue(outcome.exceptionOrNull() is IOException)
    }

    @Test
    fun cancelledNativeOwnerBlocksRetriesUntilTaskTerminalAndCancelledWaitersNeverAcquire() = runBlocking {
        var owners = 0
        var maximumOwners = 0
        var starts = 0
        suspend fun own(task: Task<String>) = withDocumentActionOwner {
            owners += 1
            starts += 1
            maximumOwners = maxOf(maximumOwners, owners)
            try {
                task.awaitResult()
            } finally {
                owners -= 1
            }
        }

        val firstTask = TaskCompletionSource<String>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) { own(firstTask.task) }
        first.cancel()
        val retries = List(8) {
            val task = TaskCompletionSource<String>()
            launch(start = CoroutineStart.UNDISPATCHED) { own(task.task) }.also { it.cancel() }
        }
        val nextTask = TaskCompletionSource<String>()
        var failure: IOException? = null
        val next = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                own(nextTask.task)
            } catch (exception: IOException) {
                failure = exception
            }
        }

        assertEquals(1, owners)
        assertEquals(1, starts)
        assertFalse(first.isCompleted)
        assertFalse(next.isCompleted)
        retries.forEach { it.join() }
        firstTask.setResult("late result")
        first.join()
        kotlinx.coroutines.yield()
        assertTrue(first.isCancelled)
        assertEquals(1, owners)
        assertEquals(2, starts)
        assertEquals(1, maximumOwners)

        nextTask.setException(IOException("recognition failed"))
        next.join()
        assertEquals("recognition failed", failure?.message)
        assertEquals(0, owners)
        val recoveredTask = TaskCompletionSource<String>().also { it.setResult("recovered") }
        assertEquals("recovered", own(recoveredTask.task))
        assertEquals(3, starts)
        assertEquals(0, owners)
        assertEquals(1, maximumOwners)
    }

    @Test
    fun faceModelBoundaryWaitsForDeferredInstallTerminalOnCancellation() = runBlocking {
        val deferred = TaskCompletionSource<Unit>()
        val module = RecordingSafeShareFaceModule(listOf(false), deferred.task)
        val boundary = SafeShareFaceModelBoundary(module)
        val job =
            launch(start = CoroutineStart.UNDISPATCHED) {
                boundary.requireAvailable()
            }

        assertEquals(listOf("available", "deferred"), module.events)
        job.cancel()
        assertFalse(job.isCompleted)
        deferred.setResult(Unit)
        job.join()
        assertTrue(job.isCancelled)
    }

    @Test
    fun safeShareSamplingNeverExceedsTwoMegapixels() {
        assertEquals(2, safeShareSampleSize(4_000, 2_000))
        assertEquals(4, safeShareSampleSize(6_000, 2_000))
        val sample = safeShareSampleSize(6_000, 2_000)
        assertTrue(
            sampledDimensionUpperBound(6_000, sample).toLong() *
                sampledDimensionUpperBound(2_000, sample) <=
                MAX_SAFE_SHARE_ANALYSIS_PIXELS,
        )
    }

    @Test
    fun supportedLargeScannerPagesUseBoundedAnalysisSamples() {
        listOf(3060 to 4080, 5092 to 7146, 16384 to 12288).forEach { (width, height) ->
            assertTrue(validDocumentActionSourceDimensions(width, height))

            val actionSample = documentActionSampleSize(width, height)
            assertTrue(
                sampledDimensionUpperBound(width, actionSample).toLong() *
                    sampledDimensionUpperBound(height, actionSample) <= MAX_IMAGE_EXPORT_PIXELS,
            )

            val safeShareSample = safeShareSampleSize(width, height)
            assertTrue(
                sampledDimensionUpperBound(width, safeShareSample).toLong() *
                    sampledDimensionUpperBound(height, safeShareSample) <=
                    MAX_SAFE_SHARE_ANALYSIS_PIXELS,
            )
        }
        assertEquals(128L * 1024L * 1024L, MAX_SCAN_SOURCE_PAGE_BYTES)
        assertFalse(validDocumentActionSourceDimensions(MAX_ORIGINAL_IMAGE_DIMENSION + 1, 1))
    }

    @Test
    fun findTextValidatesQueryAndMapsUnicodeMatchesToExactPages() {
        val snapshot =
            DocumentOcrSnapshot(
                pageTexts =
                    listOf(
                        "One ŽLUŤOUČKÝ two žluťoučký",
                        "žluťoučký",
                    ),
                elements = emptyList(),
                truncated = false,
            )

        assertEquals(
            listOf(
                TextMatch(page = 0, start = 4, endExclusive = 13),
                TextMatch(page = 0, start = 18, endExclusive = 27),
                TextMatch(page = 1, start = 0, endExclusive = 9),
            ),
            findText(snapshot, "Žluťoučký"),
        )
        assertEquals(
            listOf(TextMatch(0, 0, MAX_FIND_QUERY_CHARACTERS)),
            findText(
                DocumentOcrSnapshot(
                    listOf("a".repeat(MAX_FIND_QUERY_CHARACTERS)),
                    emptyList(),
                    false,
                ),
                "a".repeat(MAX_FIND_QUERY_CHARACTERS),
            ),
        )
        expectFailure<IllegalArgumentException> { findText(snapshot, "") }
        expectFailure<IllegalArgumentException> {
            findText(snapshot, "x".repeat(MAX_FIND_QUERY_CHARACTERS + 1))
        }
        expectFailure<IllegalArgumentException> { findText(snapshot, "\ud800") }
    }

    @Test
    fun accentFallbackShowsTheScannedSpellingAndPreservesUnicodeOffsets() {
        val raw = "🐴 ŽLUTOUČKÝ kůň"
        val snapshot = DocumentOcrSnapshot(listOf(raw, "Dábelské ódy"), emptyList(), false)
        val hit = findText(snapshot, "žluťoučký").single()
        assertEquals(TextMatch(0, 3, 12, "ŽLUTOUČKÝ"), hit)
        assertEquals(hit.alternativeSpelling, raw.substring(hit.start, hit.endExclusive))
        assertEquals(TextMatch(1, 0, 8, "Dábelské"), findText(snapshot, "ďábelské").single())
        assertEquals(listOf(TextMatch(1, 0, 8)), findText(snapshot, "dábelské"))
        assertEquals(
            listOf(TextMatch(1, 0, 3), TextMatch(0, 0, 3, "kun")),
            findText(snapshot.copy(pageTexts = listOf("kun", "KŮŇ")), "kůň"),
        )
        assertEquals(raw, snapshot.pageTexts.first())
    }

    @Test
    fun findTextStopsAtTheBoundedMatchLimit() {
        val matches =
            findText(
                DocumentOcrSnapshot(listOf("a".repeat(2_000)), emptyList(), false),
                "a",
            )

        assertEquals(MAX_TEXT_MATCHES, matches.size)
        assertEquals(TextMatch(0, 0, 1), matches.first())
        assertEquals(TextMatch(0, 999, 1_000), matches.last())
    }

    @Test
    fun preparedSpeechKeepsItsHeadingAndTruncationAtTheVoiceLimit() {
        val pages = listOf("x".repeat(MAX_TTS_CHARACTERS - "第 1 頁\n".length))
        val chinese = buildDocumentText(pages) { "第 $it 頁" }
        val speech = DocumentActionOutput.Speech(OcrScript.Chinese, chinese)
        val english = DocumentActionOutput.Speech(OcrScript.Latin, buildDocumentText(pages))

        assertEquals(MAX_TTS_CHARACTERS, chinese.value.length)
        assertFalse(speech.truncated)
        assertTrue(english.truncated)
        assertEquals(chinese.value, speech.utterance)
        assertEquals(OcrScript.Chinese, speech.script)
    }

    @Test
    fun speechTextIsExplicitNonEmptyStrictUtf8AndBounded() {
        assertNull(validatedSpeechText(" "))
        assertNull(validatedSpeechText("\ud800"))
        assertEquals(
            "x".repeat(MAX_TTS_CHARACTERS),
            validatedSpeechText("x".repeat(MAX_TTS_CHARACTERS + 1)),
        )
        assertEquals(
            "x".repeat(MAX_TTS_CHARACTERS - 1),
            validatedSpeechText("x".repeat(MAX_TTS_CHARACTERS - 1) + "😀"),
        )
    }

    @Test
    fun documentTextTruncationPreservesSupplementaryCharactersForSpeechAndExport() {
        val output = buildDocumentText(listOf("A😀B"), maxCharacters = 9)

        assertEquals(DocumentActionOutput.Text("Page 1\nA", truncated = true), output)
        assertEquals(output.value, validatedSpeechText(output.value))
        val bytes = ByteArrayOutputStream()
        writeDocumentTextUtf8(bytes, output.value)
        assertArrayEquals(output.value.toByteArray(StandardCharsets.UTF_8), bytes.toByteArray())
        assertEquals(
            DocumentActionOutput.Text("Page 1\nA😀", truncated = true),
            buildDocumentText(listOf("A😀B"), maxCharacters = 10),
        )
        assertEquals(
            DocumentActionOutput.Text("Page 1\nA😀B", truncated = false),
            buildDocumentText(listOf("A😀B"), maxCharacters = 11),
        )
        assertEquals(
            DocumentActionOutput.Text("", truncated = true),
            buildDocumentText(listOf("text"), maxCharacters = 1, pageLabel = { "😀" }),
        )
    }

    @Test
    fun phoneActionsRejectReversedParenthesesAndKeepValidFormattedNumbers() {
        assertNull(validatedDialAction("+420 )123( 456 789"))
        assertNull(validatedSmsAction("+420 )123( 456 789", null))
        assertNull(validatedContactAction(null, listOf("+420 )123( 456 789"), emptyList()))
        assertTrue(
            buildDocumentEntityCandidates(
                listOf(OcrElement(0, "123 )456( 789", NormalizedRect(0f, 0f, 1f, 1f))),
            ).none { it.kind == DocumentEntityKind.Phone },
        )
        assertEquals(
            DetectedCodeAction.Dial("+420 (123) 456 789"),
            validatedDialAction("+420 (123) 456 789"),
        )
    }

    @Test
    fun systemActionBoundaryRevalidatesEveryTypedField() {
        val valid =
            listOf(
                DetectedCodeAction.OpenUrl("https://example.com/path"),
                DetectedCodeAction.Dial("+420123456789"),
                DetectedCodeAction.ComposeEmail("person@example.com", "Subject", "Body"),
                DetectedCodeAction.ComposeSms("+420123456789", "Message"),
                DetectedCodeAction.CreateContact(
                    "Person",
                    listOf("+420123456789"),
                    listOf("person@example.com"),
                ),
                DetectedCodeAction.CreateCalendarEvent("Meeting", 1L, 2L),
                DetectedCodeAction.OpenGeo(50.0, 14.0),
                DetectedCodeAction.OpenWifiSettings("School", "secret"),
            )
        assertEquals(valid, valid.mapNotNull(::validatedSystemAction))

        assertNull(validatedSystemAction(DetectedCodeAction.OpenUrl("javascript:alert(1)")))
        assertNull(
            validatedSystemAction(
                DetectedCodeAction.OpenUrl("https://user:password@example.com"),
            ),
        )
        assertNull(validatedSystemAction(DetectedCodeAction.Dial("not a phone")))
        assertNull(
            validatedSystemAction(
                DetectedCodeAction.ComposeEmail("not-an-email", null, null),
            ),
        )
        assertNull(validatedSystemAction(DetectedCodeAction.ComposeSms("123", null)))
        assertNull(
            validatedSystemAction(
                DetectedCodeAction.CreateContact(null, emptyList(), listOf("bad")),
            ),
        )
        assertNull(
            validatedSystemAction(
                DetectedCodeAction.CreateContact(
                    null,
                    List(4) { "+42012345678$it" },
                    emptyList(),
                ),
            ),
        )
        assertNull(
            validatedSystemAction(
                DetectedCodeAction.CreateCalendarEvent("Meeting", 2L, 1L),
            ),
        )
        assertNull(validatedSystemAction(DetectedCodeAction.OpenGeo(Double.NaN, 14.0)))
        assertNull(validatedSystemAction(DetectedCodeAction.OpenWifiSettings("", null)))
    }

    @Test
    fun emailActionsRequireConservativeLocalPartAtEveryBoundary() {
        val malformed =
            listOf(
                "a@b@example.com",
                "person name@example.com",
                "person\r\nBcc:other@example.com",
            )

        malformed.forEach { address ->
            assertNull(validatedEmailAction(address, null, null))
            assertNull(
                validatedSystemAction(
                    DetectedCodeAction.ComposeEmail(address, null, null),
                ),
            )
        }
        assertEquals(
            DetectedCodeAction.ComposeEmail("first.last+tag@example.com", null, null),
            validatedEmailAction("first.last+tag@example.com", null, null),
        )
    }

    @Test
    fun receiptCandidateActionsStayMechanicalAndValidated() {
        val bounds = NormalizedRect(0f, 0f, 1f, 1f)
        assertEquals(
            DetectedCodeAction.ComposeEmail("person@example.com", null, null),
            systemActionForCandidate(
                DocumentEntityCandidate(
                    0,
                    DocumentEntityKind.Email,
                    "person@example.com",
                    bounds,
                ),
            ),
        )
        assertEquals(
            DetectedCodeAction.Dial("+420 123 456 789"),
            systemActionForCandidate(
                DocumentEntityCandidate(0, DocumentEntityKind.Phone, "+420 123 456 789", bounds),
            ),
        )
        assertEquals(
            DetectedCodeAction.OpenUrl("https://example.com"),
            systemActionForCandidate(
                DocumentEntityCandidate(0, DocumentEntityKind.Url, "https://example.com", bounds),
            ),
        )
        assertNull(
            systemActionForCandidate(
                DocumentEntityCandidate(0, DocumentEntityKind.Money, "EUR 12.00", bounds),
            ),
        )
    }

    @Test
    fun clearedOcrOwnershipRejectsLateCompletionForEveryMutationBoundary() {
        val snapshot = DocumentOcrSnapshot(listOf("text"), emptyList(), false)
        val cacheId = "Scan_2026-08-18_12-00-00"
        val entryId = "4de93580-a259-4d3d-a9e0-225a6b150462"
        val boundaries =
            listOf(
                OcrSnapshotInvalidation.RouteMutation,
                OcrSnapshotInvalidation.ResultMutation,
                OcrSnapshotInvalidation.Cancellation,
                OcrSnapshotInvalidation.Replacement,
                OcrSnapshotInvalidation.Cleared,
            )
        assertEquals(boundaries, OcrSnapshotInvalidation.entries)

        boundaries.forEach { boundary ->
            val owner = OcrSnapshotOwner()
            val generation = owner.begin()
            assertTrue(owner.publish(generation, cacheId, entryId, OcrScript.Latin, snapshot))
            assertEquals(snapshot, owner.current(cacheId, entryId, OcrScript.Latin))

            owner.invalidate(boundary)

            assertNull(owner.current(cacheId, entryId, OcrScript.Latin))
            assertFalse(owner.publish(generation, cacheId, entryId, OcrScript.Latin, snapshot))
        }
    }

    @Test
    fun moneyCandidateMatchingBoundsLongGroupedNumberWork() {
        assertEquals(listOf("USD 12.34"), moneyEntityValues("USD 12.34").toList())
        assertTrue(moneyEntityValues("1".repeat(65) + " USD").none())
        assertTrue(moneyEntityValues("1".repeat(8_192)).none())
    }

    @Test
    fun decimalReceiptAmountsStopBeforeAdjacentNumericFieldsWithExactBounds() {
        listOf("12.34", "1,234.56", "1\u00a0234,56").forEach { amount ->
            listOf("2026-08-18", "2.00").forEach { nextField ->
                val value = "USD $amount"
                assertEquals(listOf(value), moneyEntityValues("$value $nextField").toList())
                val candidates =
                    buildDocumentEntityCandidates(entityFixtureWords(listOf("USD", amount, nextField)))
                assertEquals(
                    listOf(
                        DocumentEntityCandidate(
                            0, DocumentEntityKind.Money, value,
                            NormalizedRect(0.02f, 0.2f, 0.13f, 0.24f),
                        ),
                    ),
                    candidates.filter { it.kind == DocumentEntityKind.Money },
                )
                assertTrue(candidates.none { it.kind == DocumentEntityKind.Phone })
            }
        }
        assertEquals(listOf("€12,34"), moneyEntityValues("€12,34 2").toList())
        assertTrue(moneyEntityValues("USD 1 23,45").none())
        assertTrue(moneyEntityValues("USD 12.34.56").none())
    }

    @Test
    fun receiptAmountsKeepNonbreakingThousandsAndCurrencySpaces() {
        val bounds = NormalizedRect(0f, 0f, 1f, 1f)
        listOf("\u00a0", "\u202f").forEach { space ->
            listOf("1${space}234,56 EUR", "CZK${space}1${space}234,56", "¥1${space}234.56").forEach { value ->
                assertEquals(listOf(value), moneyEntityValues(value).toList())
                assertEquals(
                    listOf(DocumentEntityCandidate(0, DocumentEntityKind.Money, value, bounds)),
                    buildDocumentEntityCandidates(listOf(OcrElement(0, value, bounds))),
                )
            }
        }
        assertTrue(moneyEntityValues("1\u00a023,45 EUR").none())
        listOf(" ", "\u00a0", "\u202f", ",", ".", "'").forEach { separator ->
            val oversized = ("123$separator".repeat(20)).trimEnd(separator.single())
            assertTrue("Oversized suffix amount: $separator", moneyEntityValues("$oversized EUR").none())
            assertTrue("Oversized prefix amount: $separator", moneyEntityValues("EUR $oversized").none())
            assertTrue("Oversized symbol suffix amount: $separator", moneyEntityValues("$oversized€").none())
            assertTrue("Oversized symbol prefix amount: $separator", moneyEntityValues("€$oversized").none())
        }
    }

    @Test
    fun financialCandidatesValidateFormatWithoutGuessingMeaning() {
        assertTrue(isValidIban("GB82 WEST 1234 5698 7654 32"))
        assertFalse(isValidIban("GB82 WEST 1234 5698 7654 31"))
        assertTrue(isLuhnValid("4111111111111111"))
        assertFalse(isLuhnValid("4111111111111112"))
    }

    @Test
    fun entityCandidatesUseExactElementBoundsAndMechanicalFormatsOnly() {
        val bounds = NormalizedRect(0.1f, 0.2f, 0.8f, 0.4f)
        val candidates =
            buildDocumentEntityCandidates(
                listOf(
                    OcrElement(0, "person@example.com", bounds),
                    OcrElement(0, "+420 123 456 789", bounds),
                    OcrElement(0, "https://example.com/invoice", bounds),
                    OcrElement(0, "GB82 WEST 1234 5698 7654 32", bounds),
                    OcrElement(0, "4111 1111 1111 1111", bounds),
                    OcrElement(0, "EUR 1,234.56", bounds),
                    OcrElement(0, "18.08.2026", bounds),
                ),
            )

        assertEquals(
            listOf(
                DocumentEntityKind.Email,
                DocumentEntityKind.Phone,
                DocumentEntityKind.Url,
                DocumentEntityKind.Iban,
                DocumentEntityKind.PaymentCard,
                DocumentEntityKind.Money,
                DocumentEntityKind.Date,
            ),
            candidates.map(DocumentEntityCandidate::kind),
        )
        assertTrue(candidates.all { it.bounds == bounds })
        assertEquals(
            listOf("Email", "Phone", "Url", "Iban", "PaymentCard", "Money", "Date"),
            DocumentEntityKind.entries.map(Enum<*>::name),
        )
    }

    @Test
    fun receiptMoneyCandidatesJoinOcrWordsOnBothPagesWithOnlyMatchedBounds() {
        val elements =
            (0..1).flatMap { page ->
                listOf(
                    OcrElement(page, "Invoice", NormalizedRect(0.05f, 0.2f, 0.15f, 0.24f)),
                    OcrElement(page, "total:", NormalizedRect(0.16f, 0.2f, 0.24f, 0.24f)),
                    OcrElement(page, "1234.56", NormalizedRect(0.25f, 0.2f, 0.39f, 0.24f)),
                    OcrElement(page, "CZK", NormalizedRect(0.40f, 0.205f, 0.46f, 0.24f)),
                )
            }

        assertEquals(
            listOf(
                DocumentEntityCandidate(
                    0, DocumentEntityKind.Money, "1234.56 CZK",
                    NormalizedRect(0.25f, 0.2f, 0.46f, 0.24f),
                ),
                DocumentEntityCandidate(
                    1, DocumentEntityKind.Money, "1234.56 CZK",
                    NormalizedRect(0.25f, 0.2f, 0.46f, 0.24f),
                ),
            ),
            buildDocumentEntityCandidates(elements),
        )
    }

    @Test
    fun splitMoneyPreservesSensitiveWordBoundsAndDoesNotCreatePhoneRedactions() {
        val emailBounds = NormalizedRect(0.05f, 0.2f, 0.25f, 0.24f)
        val candidates =
            buildDocumentEntityCandidates(
                listOf(
                    OcrElement(0, "person@example.com", emailBounds),
                    OcrElement(0, "USD", NormalizedRect(0.26f, 0.2f, 0.32f, 0.24f)),
                    OcrElement(0, "1", NormalizedRect(0.33f, 0.2f, 0.35f, 0.24f)),
                    OcrElement(0, "234", NormalizedRect(0.36f, 0.2f, 0.42f, 0.24f)),
                    OcrElement(0, "567", NormalizedRect(0.43f, 0.2f, 0.49f, 0.24f)),
                    OcrElement(0, "paid", NormalizedRect(0.50f, 0.2f, 0.57f, 0.24f)),
                    OcrElement(0, "12.34", NormalizedRect(0.58f, 0.2f, 0.68f, 0.24f)),
                    OcrElement(0, "EUR", NormalizedRect(0.69f, 0.2f, 0.75f, 0.24f)),
                ),
            )

        assertEquals(
            listOf(
                DocumentEntityCandidate(0, DocumentEntityKind.Email, "person@example.com", emailBounds),
                DocumentEntityCandidate(
                    0, DocumentEntityKind.Money, "USD 1 234 567",
                    NormalizedRect(0.26f, 0.2f, 0.49f, 0.24f),
                ),
                DocumentEntityCandidate(
                    0, DocumentEntityKind.Money, "12.34 EUR",
                    NormalizedRect(0.58f, 0.2f, 0.75f, 0.24f),
                ),
            ),
            candidates,
        )
        assertEquals(
            listOf(RedactionSuggestion(0, SensitiveRegionKind.Email, emailBounds)),
            candidates.mapNotNull(::safeShareEntitySuggestion),
        )
    }

    @Test
    fun moneyWordsDoNotJoinAcrossPagesRowsColumnsOrOverlappingElements() {
        val amount = OcrElement(0, "1234.56", NormalizedRect(0.1f, 0.2f, 0.24f, 0.24f))
        val separatedCurrencies =
            listOf(
                OcrElement(1, "CZK", NormalizedRect(0.25f, 0.2f, 0.31f, 0.24f)),
                OcrElement(0, "CZK", NormalizedRect(0.25f, 0.3f, 0.31f, 0.34f)),
                OcrElement(0, "CZK", NormalizedRect(0.75f, 0.2f, 0.81f, 0.24f)),
                OcrElement(0, "CZK", amount.bounds),
                OcrElement(0, "XYZ", NormalizedRect(0.25f, 0.2f, 0.31f, 0.24f)),
            )

        separatedCurrencies.forEach { currency ->
            assertTrue(buildDocumentEntityCandidates(listOf(amount, currency)).isEmpty())
        }
    }

    @Test
    fun splitMoneyCandidatesDeduplicateAndCapEachPage() {
        val amountBounds = NormalizedRect(0.1f, 0.2f, 0.24f, 0.24f)
        val currencyBounds = NormalizedRect(0.25f, 0.2f, 0.31f, 0.24f)
        val elements =
            buildList {
                repeat(300) { number ->
                    repeat(2) {
                        add(OcrElement(0, "$number.56", amountBounds))
                        add(OcrElement(0, "CZK", currencyBounds))
                    }
                }
                add(OcrElement(1, "1234.56", amountBounds))
                add(OcrElement(1, "CZK", currencyBounds))
            }

        val candidates = buildDocumentEntityCandidates(elements)

        assertEquals(MAX_DOCUMENT_ENTITY_CANDIDATES_PER_PAGE, candidates.count { it.page == 0 })
        assertEquals(1, candidates.count { it.page == 1 })
        assertEquals(1, candidates.count { it.value == "0.56 CZK" })
        assertTrue(candidates.all { it.kind == DocumentEntityKind.Money })
    }

    @Test
    fun splitMoneyRespectsSourceCharacterLimitAndKeepsWholeElementCandidates() {
        val amount = OcrElement(0, "1234.56", NormalizedRect(0.1f, 0.2f, 0.24f, 0.24f))
        val currency = OcrElement(0, "CZK", NormalizedRect(0.25f, 0.2f, 0.31f, 0.24f))
        val whole = OcrElement(1, "1234.56 CZK", amount.bounds)

        assertEquals(
            listOf(DocumentEntityCandidate(1, DocumentEntityKind.Money, "1234.56 CZK", whole.bounds)),
            buildDocumentEntityCandidates(listOf(whole)),
        )
        assertTrue(
            buildDocumentEntityCandidates(
                listOf(
                    OcrElement(0, "x".repeat(MAX_DOCUMENT_TEXT_CHARACTERS - amount.value.length), amount.bounds),
                    amount,
                    currency,
                ),
            ).isEmpty(),
        )
    }

    @Test
    fun malformedTextDoesNotBecomeAnEntityCandidate() {
        val bounds = NormalizedRect(0f, 0f, 1f, 1f)

        assertTrue(
            buildDocumentEntityCandidates(
                listOf(
                    OcrElement(0, "person@example", bounds),
                    OcrElement(0, "javascript:alert(1)", bounds),
                    OcrElement(0, "123456", bounds),
                    OcrElement(0, "1234.56", bounds),
                    OcrElement(0, "31.02.2026", bounds),
                ),
            ).isEmpty(),
        )
    }

    @Test
    fun emailCandidatesRejectDoubleAtBoundariesBeforeContactActions() {
        val bounds = NormalizedRect(0.1f, 0.2f, 0.4f, 0.3f)
        listOf("a@b@example.com", "person@example.com@other.example").forEach { value ->
            assertTrue(buildDocumentEntityCandidates(listOf(OcrElement(0, value, bounds))).isEmpty())
        }
        val address = "first.last+tag@example.com"
        val candidate = buildDocumentEntityCandidates(listOf(OcrElement(0, address, bounds))).single()
        assertEquals(DocumentEntityCandidate(0, DocumentEntityKind.Email, address, bounds), candidate)
        assertEquals(
            DetectedCodeAction.ComposeEmail(address, null, null),
            systemActionForCandidate(candidate),
        )
    }

    @Test
    fun splitSensitiveEntitiesKeepMatchedBoundsAndSharedActions() {
        val fixtures = listOf(
            Triple(listOf("+1", "202", "555", "0100"), DocumentEntityKind.Phone, "+1 202 555 0100"),
            Triple(listOf("GB82", "WEST", "1234", "5698", "7654", "32"), DocumentEntityKind.Iban, "GB82 WEST 1234 5698 7654 32"),
            Triple(listOf("4111", "1111", "1111", "1111"), DocumentEntityKind.PaymentCard, "4111 1111 1111 1111"),
        )
        fixtures.forEach { (tokens, kind, value) ->
            val words = entityFixtureWords(listOf("Label:") + tokens + "End")
            val expectedBounds = NormalizedRect(0.08f, 0.2f, (tokens.size * 6 + 7) / 100f, 0.24f)
            val candidate = buildDocumentEntityCandidates(words).single()

            assertEquals(DocumentEntityCandidate(0, kind, value, expectedBounds), candidate)
            assertEquals(expectedBounds, checkNotNull(safeShareEntitySuggestion(candidate)).bounds)
            if (kind == DocumentEntityKind.Phone) {
                assertEquals(DetectedCodeAction.Dial("+1 202 555 0100"), systemActionForCandidate(candidate))
            }
        }
    }

    @Test
    fun moneySpansSuppressFalsePhoneRedactions() {
        listOf(
            listOf("USD", "1", "234", "567"),
            listOf("1", "234", "567", "CZK"),
        ).forEach { tokens ->
            val candidates = buildDocumentEntityCandidates(entityFixtureWords(tokens))

            assertEquals(listOf(DocumentEntityKind.Money), candidates.map { it.kind })
            assertTrue(candidates.mapNotNull(::safeShareEntitySuggestion).isEmpty())
        }
    }

    @Test
    fun validCardsRemainProtectedEvenBesideCurrencyLabels() {
        listOf(
            listOf("4111111111111111", "CZK"),
            listOf("USD", "4111111111111111"),
            listOf("USD 4111111111111111"),
            listOf("USD", "4111", "1111", "1111", "1111"),
        ).forEach { tokens ->
            val candidate = buildDocumentEntityCandidates(entityFixtureWords(tokens)).single()
            assertEquals(DocumentEntityKind.PaymentCard, candidate.kind)
            assertEquals(
                SensitiveRegionKind.PaymentCard,
                checkNotNull(safeShareEntitySuggestion(candidate)).kind,
            )
        }
    }

    @Test
    fun structuredSpansExcludeOverlappingPhoneFragmentsButKeepSeparatePhone() {
        val candidates = buildDocumentEntityCandidates(
            entityFixtureWords(listOf("GB82", "WEST", "1234", "5698", "7654", "32", "Tel:", "+1", "202", "555", "0100")),
        )

        assertEquals(
            listOf(DocumentEntityKind.Iban to "GB82 WEST 1234 5698 7654 32", DocumentEntityKind.Phone to "+1 202 555 0100"),
            candidates.map { it.kind to it.value },
        )
        val moneyAndPhone = buildDocumentEntityCandidates(
            entityFixtureWords(listOf("USD", "1", "234", "567", "Tel:", "+1", "202", "555", "0100")),
        )
        assertEquals(
            listOf(DocumentEntityKind.Money to "USD 1 234 567", DocumentEntityKind.Phone to "+1 202 555 0100"),
            moneyAndPhone.map { it.kind to it.value },
        )
    }

    @Test
    fun splitSensitiveEntitiesRespectPagesRowsColumnsAndInvalidChecksums() {
        listOf(
            listOf("+1", "202", "555", "0100") to DocumentEntityKind.Phone,
            listOf("GB82", "WEST", "1234", "5698", "7654", "32") to DocumentEntityKind.Iban,
            listOf("4111", "1111", "1111", "1111") to DocumentEntityKind.PaymentCard,
        ).forEach { (tokens, kind) ->
            val words = entityFixtureWords(tokens)
            val last = words.last()
            listOf(
                last.copy(page = 1),
                last.copy(bounds = NormalizedRect(last.bounds.left, 0.3f, last.bounds.right, 0.34f)),
                last.copy(bounds = NormalizedRect(0.85f, 0.2f, 0.9f, 0.24f)),
                last.copy(bounds = words[words.lastIndex - 1].bounds),
            ).forEach { separated ->
                assertTrue(
                    buildDocumentEntityCandidates(words.dropLast(1) + separated)
                        .none { it.kind == kind && it.value == tokens.joinToString(" ") },
                )
            }
        }
        assertTrue(
            buildDocumentEntityCandidates(entityFixtureWords(listOf("4111", "1111", "1111", "1112")))
                .none { it.kind == DocumentEntityKind.PaymentCard },
        )
        assertTrue(
            buildDocumentEntityCandidates(entityFixtureWords(listOf("GB82", "WEST", "1234", "5698", "7654", "31")))
                .none { it.kind == DocumentEntityKind.Iban },
        )
    }

    @Test
    fun splitSensitiveCandidatesKeepPageCapsDeduplicationAndSourceLimit() {
        val repeated = entityFixtureWords(listOf("+1", "202", "555", "0100"))
        val elements = buildList {
            addAll(repeated)
            addAll(repeated)
            repeat(300) { number ->
                addAll(entityFixtureWords(listOf("+1", "202", "555", (1000 + number).toString())))
            }
            addAll(repeated.map { it.copy(page = 1) })
        }
        val candidates = buildDocumentEntityCandidates(elements)
        assertEquals(MAX_DOCUMENT_ENTITY_CANDIDATES_PER_PAGE, candidates.count { it.page == 0 })
        assertEquals(1, candidates.count { it.page == 1 })
        assertEquals(1, candidates.count { it.page == 0 && it.value == "+1 202 555 0100" })
        val prefix = OcrElement(
            0, "x".repeat(MAX_DOCUMENT_TEXT_CHARACTERS - repeated.take(2).sumOf { it.value.length }),
            repeated.first().bounds,
        )
        assertTrue(buildDocumentEntityCandidates(listOf(prefix) + repeated).isEmpty())
    }

    private fun entityFixtureWords(tokens: List<String>): List<OcrElement> =
        tokens.mapIndexed { index, value ->
            OcrElement(0, value, NormalizedRect((index * 6 + 2) / 100f, 0.2f, (index * 6 + 7) / 100f, 0.24f))
        }

    @Test
    fun splitPhoneKeepsBoundsOnSquareTallAndWidePages() {
        listOf(1000 to 1000, 1000 to 4000, 4000 to 1000).forEach { (width, height) ->
            val words = listOf("+420", "123", "456", "789").mapIndexed { index, value ->
                val left = 100 + index * 55
                OcrElement(
                    0, value,
                    checkNotNull(normalizedRect(left, 400, left + 40, 420, width, height)),
                    pageAspectRatio = width.toFloat() / height,
                )
            }
            val candidates = buildDocumentEntityCandidates(words)
            assertEquals(
                listOf(
                    DocumentEntityCandidate(
                        0, DocumentEntityKind.Phone, "+420 123 456 789",
                        checkNotNull(normalizedRect(100, 400, 305, 420, width, height)),
                    ),
                ),
                candidates,
            )
        }
    }

    @Test
    fun widePagePhoneWordsDoNotJoinAcrossGapLargerThanWordHeight() {
        val words = listOf("+420", "123", "456", "789").mapIndexed { index, value ->
            val left = 100 + index * 70
            OcrElement(
                0, value,
                checkNotNull(normalizedRect(left, 400, left + 40, 420, 4000, 1000)),
                pageAspectRatio = 4f,
            )
        }

        assertTrue(buildDocumentEntityCandidates(words).isEmpty())
    }

    @Test
    fun ocrPageAspectDefaultsToSquareAndRejectsInvalidValues() {
        val bounds = NormalizedRect(0f, 0f, 1f, 1f)
        assertEquals(1f, OcrElement(0, "text", bounds).pageAspectRatio)
        listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY).forEach { ratio ->
            expectFailure<IllegalArgumentException> { OcrElement(0, "text", bounds, ratio) }
        }
    }

    @Test
    fun entityCandidatesDeduplicateAndCapEachPage() {
        val bounds = NormalizedRect(0f, 0f, 1f, 1f)
        val first = OcrElement(0, "first@example.com", bounds)
        val elements =
            buildList {
                add(first)
                add(first)
                repeat(300) { add(OcrElement(0, "person$it@example.com", bounds)) }
                add(OcrElement(1, "other@example.com", bounds))
            }

        val candidates = buildDocumentEntityCandidates(elements)

        assertEquals(MAX_DOCUMENT_ENTITY_CANDIDATES_PER_PAGE, candidates.count { it.page == 0 })
        assertEquals(1, candidates.count { it.page == 1 })
        assertEquals(1, candidates.count { it.value == "first@example.com" })
    }

    @Test
    fun ocrSnapshotRejectsUnboundedOrMismatchedContent() {
        val bounds = NormalizedRect(0f, 0f, 1f, 1f)
        assertEquals(
            MAX_SCAN_PAGES,
            DocumentOcrSnapshot(List(MAX_SCAN_PAGES) { "page" }, emptyList(), false)
                .pageTexts.size,
        )
        expectFailure<IllegalArgumentException> {
            DocumentOcrSnapshot(List(MAX_SCAN_PAGES + 1) { "page" }, emptyList(), false)
        }
        expectFailure<IllegalArgumentException> {
            DocumentOcrSnapshot(
                listOf("x".repeat(MAX_DOCUMENT_TEXT_CHARACTERS + 1)),
                emptyList(),
                true,
            )
        }
        expectFailure<IllegalArgumentException> {
            DocumentOcrSnapshot(listOf("page"), listOf(OcrElement(1, "text", bounds)), false)
        }
    }

    @Test
    fun normalizedRectRejectsNonFiniteOrInvertedCoordinates() {
        expectFailure<IllegalArgumentException> { NormalizedRect(Float.NaN, 0f, 1f, 1f) }
        expectFailure<IllegalArgumentException> { NormalizedRect(0.8f, 0f, 0.2f, 1f) }
        expectFailure<IllegalArgumentException> { NormalizedRect(-0.1f, 0f, 1f, 1f) }
        assertEquals(
            NormalizedRect(0.25f, 0.2f, 0.75f, 0.8f),
            normalizedRect(25, 10, 75, 40, 100, 50),
        )
        assertNull(normalizedRect(0, 0, 101, 50, 100, 50))
        assertNull(
            normalizedRect(
                Int.MAX_VALUE - 1,
                0,
                Int.MAX_VALUE,
                1,
                Int.MAX_VALUE,
                1,
            ),
        )
    }

    @Test
    fun typedWifiAndContactRequireBoundedFields() {
        assertNull(validatedWifiAction("", "secret"))
        assertEquals(
            DetectedCodeAction.OpenWifiSettings("School", "secret"),
            validatedWifiAction("School", "secret"),
        )
        assertNull(validatedWifiAction("s".repeat(257), null))
        assertNull(validatedWifiAction("School", "p".repeat(4_097)))
        assertNull(validatedContactAction(null, emptyList(), emptyList()))
        assertNull(validatedContactAction("n".repeat(257), emptyList(), emptyList()))
        assertNull(validatedContactAction(null, List(17) { "+420123456789" }, emptyList()))
        assertNull(validatedContactAction(null, listOf("\ud800"), emptyList()))
    }

    @Test
    fun typedActionsRejectInvalidFieldsInsteadOfInterpretingRawText() {
        assertEquals(
            DetectedCodeAction.OpenUrl("https://example.com/path"),
            validatedUrlAction("https://example.com/path"),
        )
        assertNull(validatedUrlAction("javascript:alert(1)"))
        assertEquals(DetectedCodeAction.Dial("+420123456789"), validatedDialAction("+420123456789"))
        assertNull(validatedDialAction("\ud800"))
        assertEquals(
            DetectedCodeAction.ComposeEmail("person@example.com", "Hello", "Body"),
            validatedEmailAction("person@example.com", "Hello", "Body"),
        )
        assertNull(validatedEmailAction("person@example.com", "s".repeat(257), null))
        assertNull(validatedSmsAction("+420123456789", "m".repeat(4_097)))
        assertEquals(
            DetectedCodeAction.CreateCalendarEvent(
                "Appointment",
                Instant.parse("2026-08-18T12:30:45Z").toEpochMilli(),
                null,
            ),
            validatedCalendarAction(
                "Appointment",
                Barcode.CalendarDateTime(2026, 8, 18, 12, 30, 45, true, "ignored"),
                null,
            ),
        )
        assertNull(validatedCalendarEventAction("Appointment", 2L, 1L))
        assertNull(
            validatedCalendarAction(
                "Appointment",
                Barcode.CalendarDateTime(
                    999_999_999,
                    12,
                    31,
                    23,
                    59,
                    59,
                    true,
                    "ignored",
                ),
                null,
            ),
        )
        assertEquals(DetectedCodeAction.OpenGeo(50.0, 14.0), validatedGeoAction(50.0, 14.0))
        assertNull(validatedGeoAction(Double.NaN, 14.0))
        assertNull(validatedGeoAction(91.0, 14.0))
    }

    @Test
    fun calendarBarcodeAcceptsUnsetTimeComponents() {
        for ((time, expected) in listOf(
            Triple(-1, -1, -1) to "2026-10-13T00:00:00Z",
            Triple(-1, 30, 45) to "2026-10-13T00:30:45Z",
            Triple(12, -1, 45) to "2026-10-13T12:00:45Z",
            Triple(12, 30, -1) to "2026-10-13T12:30:00Z",
        )) {
            assertEquals(
                DetectedCodeAction.CreateCalendarEvent("Appointment", Instant.parse(expected).toEpochMilli(), null),
                validatedCalendarAction(
                    "Appointment",
                    Barcode.CalendarDateTime(2026, 10, 13, time.first, time.second, time.third, true, "ignored"),
                    null,
                ),
            )
        }
    }

    @Test
    fun calendarBarcodeRejectsOtherInvalidTimeComponents() {
        for (time in listOf(
            Triple(-2, 0, 0), Triple(0, -2, 0), Triple(0, 0, -2),
            Triple(24, 0, 0), Triple(0, 60, 0), Triple(0, 0, 60),
        )) {
            assertNull(
                validatedCalendarAction(
                    "Appointment",
                    Barcode.CalendarDateTime(2026, 10, 13, time.first, time.second, time.third, true, "ignored"),
                    null,
                ),
            )
        }
        assertNull(
            validatedCalendarAction(
                "Appointment",
                Barcode.CalendarDateTime(2026, 10, 13, 12, 30, 45, true, "ignored"),
                Barcode.CalendarDateTime(2026, 10, 13, 12, 30, -1, true, "ignored"),
            ),
        )
    }

    @Test
    fun detectedCodeCarriesValidatedBoundsAndTypedAction() {
        val bounds = NormalizedRect(0.1f, 0.2f, 0.4f, 0.6f)

        assertEquals(
            DetectedCode(
                kind = DetectedCodeKind.QrCode,
                value = "TEL:+420123456789",
                bounds = bounds,
                action = DetectedCodeAction.Dial("+420123456789"),
            ),
            validatedDetectedCode(
                rawValue = "TEL:+420123456789",
                displayValue = "+420123456789",
                rawBytes = null,
                isQrCode = true,
                typedUrl = null,
                bounds = bounds,
                typedAction = DetectedCodeAction.Dial("+420123456789"),
            ),
        )
    }

    @Test
    fun emptyActionResultsStayEmpty() {
        assertEquals(
            DocumentActionOutput.Text(value = "", truncated = false),
            buildDocumentText(listOf(" ", "\n")),
        )
        assertTrue(buildDetectedCodes(emptySequence()).values.isEmpty())
    }

    @Test
    fun unavailablePlayServicesModelGetsHonestRetryMessage() {
        assertEquals(
            DocumentActionFailureKind.ModelUnavailable,
            documentActionFailureKindForMlKitError(MlKitException.UNAVAILABLE),
        )
        assertEquals(
            DocumentActionFailureKind.Failed,
            documentActionFailureKind(IOException("page unavailable")),
        )
    }

    @Test
    fun extractedTextNeverExceedsProductionCharacterLimit() {
        val output = buildDocumentText(listOf("a".repeat(MAX_DOCUMENT_TEXT_CHARACTERS + 1)))

        assertEquals(MAX_DOCUMENT_TEXT_CHARACTERS, output.value.length)
        assertTrue(output.truncated)
        expectFailure<IllegalArgumentException> {
            buildDocumentText(listOf("text"), MAX_DOCUMENT_TEXT_CHARACTERS + 1)
        }
    }

    @Test
    fun barcodePayloadRequiresStrictUtf8AndBounds() {
        assertNull(
            validatedDetectedCode(
                rawValue = "value",
                displayValue = "value",
                rawBytes = byteArrayOf(0xc3.toByte(), 0x28),
                isQrCode = false,
                typedUrl = null,
            ),
        )
        assertNull(
            validatedDetectedCode(
                rawValue = "x".repeat(MAX_DETECTED_CODE_CHARACTERS + 1),
                displayValue = null,
                rawBytes = null,
                isQrCode = false,
                typedUrl = null,
            ),
        )
    }

    @Test
    fun typedQrHttpUrlIsExplicitlyOpenable() {
        val value = "https://example.com/document?id=1"

        assertEquals(
            DetectedCode(
                kind = DetectedCodeKind.QrCode,
                value = value,
                openableHttpUrl = value,
            ),
            validatedDetectedCode(
                rawValue = value,
                displayValue = value,
                rawBytes = value.toByteArray(StandardCharsets.UTF_8),
                isQrCode = true,
                typedUrl = value,
            ),
        )
    }

    @Test
    fun structuredBookmarkDisplaysRawPayloadButOpensTypedUrl() {
        val rawValue = "MEBKM:TITLE:ScanIt;URL:https://example.com/document;;"
        val typedUrl = "https://example.com/document"

        assertEquals(
            DetectedCode(
                kind = DetectedCodeKind.QrCode,
                value = rawValue,
                openableHttpUrl = typedUrl,
            ),
            validatedDetectedCode(
                rawValue = rawValue,
                displayValue = "ScanIt",
                rawBytes = rawValue.toByteArray(StandardCharsets.UTF_8),
                isQrCode = true,
                typedUrl = typedUrl,
            ),
        )
    }

    @Test
    fun urlLookingUntypedPayloadStaysInert() {
        val value = "https://example.com/document"

        assertNull(
            validatedDetectedCode(
                rawValue = value,
                displayValue = value,
                rawBytes = value.toByteArray(StandardCharsets.UTF_8),
                isQrCode = true,
                typedUrl = null,
            )?.openableHttpUrl,
        )
        assertNull(validatedHttpUrl("javascript:alert(1)"))
        assertNull(validatedHttpUrl("https://user:password@example.com"))
        assertNull(validatedHttpUrl("https://example.com/\u202Ehidden"))
        assertEquals("http://example.com/path", validatedHttpUrl("http://example.com/path"))
    }

    @Test
    fun detectedCodeBuilderCannotPromoteUnvalidatedLinks() {
        val output =
            buildDetectedCodes(
                sequenceOf(
                    DetectedCode(
                        kind = DetectedCodeKind.QrCode,
                        value = "plain text",
                        openableHttpUrl = "javascript:alert(1)",
                    ),
                ),
            )

        assertNull(output.values.single().openableHttpUrl)
    }

    @Test
    fun detectedCodesAreDeduplicatedAndBoundedWithoutDrainingSequence() {
        var produced = 0
        val candidates =
            generateSequence {
                produced += 1
                DetectedCode(
                    kind = DetectedCodeKind.Barcode,
                    value = "code-$produced",
                    openableHttpUrl = null,
                )
            }

        val output = buildDetectedCodes(candidates)

        assertEquals(MAX_DETECTED_CODES, output.values.size)
        assertEquals(MAX_DETECTED_CODES, produced)
        assertEquals("code-1", output.values.first().value)
        assertEquals("code-64", output.values.last().value)
        assertEquals(
            listOf("abc"),
            buildDetectedCodes(
                sequenceOf(
                    DetectedCode(DetectedCodeKind.Barcode, "abc", null),
                    DetectedCode(DetectedCodeKind.Barcode, "def", null),
                ),
                maxCharacters = 4,
            ).values.map(DetectedCode::value),
        )
    }

    @Test
    fun textExportFilenameCannotContainPathsOrControls() {
        assertEquals("My_scan_text.txt", sanitizeTextExportFileName("../../My scan\r\n\u0000"))
        assertEquals("ScanGlint_text.txt", sanitizeTextExportFileName("../.."))
        assertTrue(sanitizeTextExportFileName("a".repeat(500)).length <= MAX_TEXT_EXPORT_FILE_NAME_LENGTH)
    }

    @Test
    fun textExportWritesExactStrictUtf8AndHonorsCancellation() {
        val output = ByteArrayOutputStream()
        val text = "Příliš žluťoučký kůň\n文本"

        writeDocumentTextUtf8(output, text)

        assertArrayEquals(text.toByteArray(StandardCharsets.UTF_8), output.toByteArray())
        expectFailure<CancellationException> {
            writeDocumentTextUtf8(ByteArrayOutputStream(), "text") { true }
        }
        expectFailure<IllegalArgumentException> {
            writeDocumentTextUtf8(ByteArrayOutputStream(), "\ud800")
        }
    }

    @Test
    fun textExportPropagatesDestinationWriteFailure() {
        val failingOutput =
            object : OutputStream() {
                override fun write(value: Int) {
                    throw IOException("provider rejected write")
                }
            }

        expectFailure<IOException> {
            writeDocumentTextUtf8(failingOutput, "text")
        }
    }

    @Test
    fun providerTextExportTruncatesExistingContentAndMapsFailure() {
        val destination = File.createTempFile("scanit-text-export", ".txt")
        try {
            destination.writeText("existing content that is longer than the replacement")
            var openedMode: String? = null

            val saved =
                writeDocumentTextToDestination(
                    text = "short",
                    openOutputStream = { mode ->
                        openedMode = mode
                        FileOutputStream(destination, mode != "wt")
                    },
                )

            assertTrue(saved)
            assertEquals("wt", openedMode)
            assertEquals("short", destination.readText())
            val output = DocumentActionOutput.Text("short", truncated = false)
            assertEquals(
                DocumentTextExportStatus.Saved,
                completedDocumentTextExport(output, saved).textExportStatus,
            )
            assertFalse(
                writeDocumentTextToDestination(
                    text = "short",
                    openOutputStream = { null },
                ),
            )
            assertEquals(
                DocumentTextExportStatus.Failed,
                completedDocumentTextExport(output, saved = false).textExportStatus,
            )
        } finally {
            destination.delete()
        }
    }

    @Test
    fun textExportDestinationRequiresContentWriteGrantAndPlainTextMime() {
        assertTrue(
            isSafeTextExportDestination(
                scheme = "content",
                authority = "com.android.providers.downloads.documents",
                path = "/document/123",
                query = null,
                fragment = null,
                uriLength = 65,
                mimeType = "text/plain",
                writeGranted = true,
                ownedAuthority = "com.majkeylab.scanit.internal.fileprovider",
            ),
        )
        assertTrue(
            isSafeTextExportDestination(
                scheme = "content",
                authority = "provider",
                path = "/document/123",
                query = null,
                fragment = null,
                uriLength = 31,
                mimeType = null,
                writeGranted = true,
                ownedAuthority = "com.majkeylab.scanit.internal.fileprovider",
            ),
        )
        assertFalse(
            isSafeTextExportDestination(
                scheme = "file",
                authority = null,
                path = "/tmp/text.txt",
                query = null,
                fragment = null,
                uriLength = 18,
                mimeType = "text/plain",
                writeGranted = true,
                ownedAuthority = "com.majkeylab.scanit.internal.fileprovider",
            ),
        )
        assertFalse(
            isSafeTextExportDestination(
                scheme = "content",
                authority = "provider",
                path = "/document/123",
                query = null,
                fragment = null,
                uriLength = 31,
                mimeType = "text/plain",
                writeGranted = false,
                ownedAuthority = "com.majkeylab.scanit.internal.fileprovider",
            ),
        )
        assertFalse(
            isSafeTextExportDestination(
                scheme = "content",
                authority = "provider/other",
                path = "/document/123",
                query = null,
                fragment = null,
                uriLength = 37,
                mimeType = "text/plain",
                writeGranted = true,
                ownedAuthority = "com.majkeylab.scanit.internal.fileprovider",
            ),
        )
        assertFalse(
            isSafeTextExportDestination(
                scheme = "content",
                authority = "provider",
                path = "/document/123",
                query = "redirect=other",
                fragment = null,
                uriLength = 46,
                mimeType = "text/plain",
                writeGranted = true,
                ownedAuthority = "com.majkeylab.scanit.internal.fileprovider",
            ),
        )
        assertFalse(
            isSafeTextExportDestination(
                scheme = "content",
                authority = "provider",
                path = "/document/123",
                query = null,
                fragment = null,
                uriLength = 31,
                mimeType = "application/octet-stream",
                writeGranted = true,
                ownedAuthority = "com.majkeylab.scanit.internal.fileprovider",
            ),
        )
    }

    @Test
    fun textExportRejectsItsOwnProviderForEveryDistribution() {
        for (applicationId in listOf("com.majkeylab.scanit", "com.majkeylab.scanit.github", "com.majkeylab.scanit.internal")) {
            val ownedAuthority = "$applicationId.fileprovider"
            for (authority in listOf(ownedAuthority, ownedAuthority.uppercase())) {
                assertFalse(
                    isSafeTextExportDestination(
                        scheme = "content",
                        authority = authority,
                        path = "/scan_share/Scan_fixture/appearance.txt",
                        query = null,
                        fragment = null,
                        uriLength = 100,
                        mimeType = "text/plain",
                        writeGranted = true,
                        ownedAuthority = ownedAuthority,
                    ),
                )
            }
        }
    }

    @Test
    fun documentActionRequestCodecAndMatcherBindSelectedPageAndAction() {
        val request =
            DocumentActionRequest(
                cacheId = "Scan_2026-08-15_12-00-00",
                entryId = "4de93580-a259-4d3d-a9e0-225a6b150462",
                pageIndex = 2,
                action = DocumentAction.ExtractText,
                generation = 7L,
            )

        assertEquals(request, decodeDocumentActionRequest(encodeDocumentActionRequest(request)))
        assertTrue(
            request.matches(
                cacheId = request.cacheId,
                entryId = request.entryId,
                pageIndex = 2,
                action = DocumentAction.ExtractText,
                generation = 7L,
            ),
        )
        assertFalse(
            request.matches(
                cacheId = request.cacheId,
                entryId = request.entryId,
                pageIndex = 1,
                action = DocumentAction.ExtractText,
                generation = 7L,
            ),
        )
        assertFalse(
            request.matches(
                cacheId = request.cacheId,
                entryId = request.entryId,
                pageIndex = 2,
                action = DocumentAction.DetectCodes,
                generation = 7L,
            ),
        )
        assertFalse(
            request.matches(
                cacheId = request.cacheId,
                entryId = request.entryId,
                pageIndex = 2,
                action = DocumentAction.ExtractText,
                generation = 8L,
            ),
        )
        val findRequest = request.copy(action = DocumentAction.FindText, generation = 8L)
        assertEquals(
            findRequest,
            decodeDocumentActionRequest(encodeDocumentActionRequest(findRequest)),
        )
        assertNull(decodeDocumentActionRequest("Scan\tentry\t-1\textract_text\t0"))
        assertNull(decodeDocumentActionRequest("x".repeat(500)))
    }

    @Test
    fun exportStateBlocksOtherResultActions() {
        val result =
            ScreenState.Result(
                scan =
                    SavedScan(
                        cached =
                            CachedScan(
                                baseName = "Scan_A",
                                pages = emptyList(),
                                pdf = File("scan.pdf"),
                                entryId = "4de93580-a259-4d3d-a9e0-225a6b150462",
                            ),
                        savedImages = emptyList(),
                        savedPdf = null,
                    ),
                thumbnail = null,
                documentActionState =
                    DocumentActionState.Exporting(
                        DocumentActionOutput.Text("text", truncated = false),
                    ),
            )

        assertTrue(result.resultActionsBlocked)
    }

    @Test
    fun clipboardPolicyMarksCopiedDocumentContentSensitive() {
        assertEquals(
            SensitiveClipboardExtra(ClipDescription.EXTRA_IS_SENSITIVE, true),
            documentClipboardSensitiveExtra(),
        )
    }

    private inline fun <reified T : Throwable> expectFailure(block: () -> Unit): T {
        try {
            block()
        } catch (failure: Throwable) {
            if (failure is T) return failure
            throw failure
        }
        fail("Expected ${T::class.java.simpleName}")
        throw AssertionError("unreachable")
    }

    private suspend inline fun <reified T : Throwable> expectSuspendFailure(
        block: suspend () -> Unit,
    ): T {
        try {
            block()
        } catch (failure: Throwable) {
            if (failure is T) return failure
            throw failure
        }
        fail("Expected ${T::class.java.simpleName}")
        throw AssertionError("unreachable")
    }

    private class RecordingSafeShareFaceModule(
        availability: List<Boolean>,
        private val deferredTask: Task<Unit>? = null,
    ) : SafeShareFaceModule {
        private val availability = ArrayDeque(availability)
        val events = ArrayList<String>()

        override suspend fun areModulesAvailable(): Boolean {
            events += "available"
            return availability.removeFirst()
        }

        override suspend fun deferredInstall() {
            events += "deferred"
            deferredTask?.awaitResult()
        }
    }
}
