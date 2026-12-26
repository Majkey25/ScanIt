package com.majkeylab.scanit

import java.util.Random
import java.util.concurrent.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ScanAppearanceFilterTest {
    @Test
    fun parallelBandsMatchTheReferenceForEveryModeAndPageShape() {
        val shapes = listOf(1 to 1, 5 to 3, 300 to 2, 7 to 200, 97 to 64, 64 to 65, 131 to 193)
        for ((width, height) in shapes) {
            val source = documentPixels(width, height)
            for (mode in ScanColorMode.entries) {
                for (intensity in listOf(0, 37, 100)) {
                    for (shadows in listOf(0, 50, 100)) {
                        val appearance = ScanAppearance(mode, intensity, shadows)
                        val expected = processScanPixels(source, width, height, appearance)
                        for (workers in listOf(1, 4)) {
                            val image = ArrayRows(source.copyOf(), width, height)
                            filterPixelRows(image, appearance, workers) { false }
                            assertArrayEquals(
                                "$width x $height $appearance workers=$workers",
                                expected,
                                image.pixels,
                            )
                        }
                    }
                }
            }
        }
    }

    @Test
    fun cancellationStopsAllWorkersBeforeTheCallReturns() {
        val image = ArrayRows(documentPixels(64, 1_024), 64, 1_024)
        var checks = 0

        assertThrows(CancellationException::class.java) {
            filterPixelRows(image, ScanAppearance(ScanColorMode.Grayscale, 100, 0), workers = 4) {
                ++checks > 1
            }
        }

        val afterReturn = image.pixels.copyOf()
        Thread.sleep(50)
        assertArrayEquals(afterReturn, image.pixels)
    }

    @Test
    fun cancellationBeforeWorkOrDuringFinishIsObservedOnTheCaller() {
        assertThrows(CancellationException::class.java) {
            forEachBand(4, 4, { true }) { error("A cancelled operation started a worker") }
        }

        val caller = Thread.currentThread()
        var finished = false
        assertThrows(CancellationException::class.java) {
            forEachBand(1, 1, {
                assertEquals(caller, Thread.currentThread())
                finished
            }) {
                object : BandWorker {
                    override fun process(band: Int) = Unit

                    override fun finish() {
                        finished = true
                    }
                }
            }
        }
    }

    @Test
    fun pagesKeepTheirOrderAndFailuresWaitForStartedPages() {
        assertEquals(listOf(0, 10, 20, 30, 40), mapPages(5, workers = 3) { it * 10 })

        val active = java.util.concurrent.atomic.AtomicInteger()
        assertThrows(java.io.IOException::class.java) {
            mapPages(6, workers = 3) { page ->
                active.incrementAndGet()
                try {
                    if (page == 1) throw java.io.IOException("Page failed")
                    Thread.sleep(40)
                } finally {
                    active.decrementAndGet()
                }
            }
        }
        assertEquals(0, active.get())
    }

    @Test
    fun parallelPagesFollowDeviceMemory() {
        val gibibyte = 1024L * 1024L * 1024L
        assertEquals(1, parallelPagesForMemory(8 * gibibyte, lowRamDevice = true))
        assertEquals(1, parallelPagesForMemory(2 * gibibyte, lowRamDevice = false))
        assertEquals(2, parallelPagesForMemory(4 * gibibyte, lowRamDevice = false))
        assertEquals(3, parallelPagesForMemory(8 * gibibyte, lowRamDevice = false))
    }

    private fun documentPixels(width: Int, height: Int): IntArray {
        val random = Random(width * 31L + height)
        return IntArray(width * height) { index ->
            val x = index % width
            val paper = 250 - 120 * x / width
            when (random.nextInt(8)) {
                0 -> random.nextInt()
                1 -> 0xFF000000.toInt() or (147 shl 16) or (89 shl 8) or 67
                2, 3 -> 0xFF000000.toInt() or (random.nextInt(60) * 0x010101)
                else ->
                    0xFF000000.toInt() or (paper shl 16) or
                        ((paper - random.nextInt(9)) shl 8) or (paper - random.nextInt(30))
            }
        }
    }

    private class ArrayRows(
        val pixels: IntArray,
        override val width: Int,
        override val height: Int,
    ) : PixelRows {
        override fun read(firstRow: Int, rowCount: Int, pixels: IntArray, offset: Int) {
            this.pixels.copyInto(pixels, offset, firstRow * width, (firstRow + rowCount) * width)
        }

        override fun write(firstRow: Int, rowCount: Int, pixels: IntArray, offset: Int) {
            pixels.copyInto(this.pixels, firstRow * width, offset, offset + rowCount * width)
        }
    }
}
