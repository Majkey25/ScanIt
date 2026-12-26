package com.majkeylab.scanit

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/** How many full-resolution pages may be decoded at the same time. Set once from total device memory. */
@Volatile
internal var maxParallelPages: Int = 1

internal fun parallelPagesForMemory(totalBytes: Long, lowRamDevice: Boolean): Int =
    when {
        lowRamDevice || totalBytes < 3L * GIBIBYTE -> 1
        totalBytes < 5L * GIBIBYTE -> 2
        else -> 3
    }

/** Keeps page order. Returns or throws only after every started page has stopped, so callers can clean up. */
internal fun <T> mapPages(
    pageCount: Int,
    workers: Int = maxParallelPages,
    transform: (Int) -> T,
): List<T> {
    if (pageCount <= 1 || workers <= 1) return List(pageCount, transform)
    return runBlocking {
        val dispatcher = Dispatchers.IO.limitedParallelism(workers)
        List(pageCount) { page -> async(dispatcher) { transform(page) } }.awaitAll()
    }
}

/** One worker's scratch state. [finish] runs on the worker after its last band. */
internal interface BandWorker {
    fun process(band: Int)

    fun finish() = Unit
}

/** Splits CPU work across cores. Only the calling thread polls [isCancelled]. */
internal fun forEachBand(
    bandCount: Int,
    workers: Int,
    isCancelled: () -> Boolean,
    newWorker: () -> BandWorker,
) {
    val nextBand = AtomicInteger()
    val stopped = AtomicBoolean()
    fun checkCancellation() {
        if (isCancelled()) throw CancellationException("Image processing cancelled")
    }

    fun drain(checkCancelled: () -> Unit) {
        try {
            val worker = newWorker()
            while (!stopped.get()) {
                checkCancelled()
                val band = nextBand.getAndIncrement()
                if (band >= bandCount) break
                worker.process(band)
            }
            worker.finish()
        } catch (failure: Throwable) {
            stopped.set(true)
            throw failure
        }
    }
    checkCancellation()
    runBlocking {
        repeat(minOf(workers, bandCount) - 1) { launch(Dispatchers.Default) { drain {} } }
        drain(::checkCancellation)
    }
    // Other workers can claim every band before the caller runs, or finish while it waits.
    checkCancellation()
}

private const val GIBIBYTE = 1024L * 1024L * 1024L
