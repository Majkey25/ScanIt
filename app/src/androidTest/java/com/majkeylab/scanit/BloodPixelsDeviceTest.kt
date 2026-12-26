package com.majkeylab.scanit

import android.os.Build
import android.os.Bundle
import android.os.Process
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Random
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.measureNanoTime
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class BloodPixelsDeviceTest {
    private val arm64 = Build.SUPPORTED_ABIS.first() == "arm64-v8a" && Process.is64Bit()
    private val deviceBackend = if (arm64) PixelBackend.Blood else PixelBackend.Automatic

    @Test
    fun nativeBandsRunOnArm64AndRejectShortBuffers() {
        assertEquals(arm64, BloodPixels.available)
        if (!arm64) return
        val pixels = intArrayOf(0xFF010203.toInt(), 0x7FCC8822)
        val original = pixels.copyOf()
        val bins = IntArray(256)
        assertTrue(BloodPixels.band(pixels, bins, null, null, null, 2, 1, 0, 1, BloodPixels.HISTOGRAM, 0, 0))
        assertEquals(2, bins.sum())
        assertEquals(1, bins[argbLuma(pixels[0])])
        assertEquals(1, bins[argbLuma(pixels[1])])
        val output = IntArray(2)
        val mode = BloodPixels.operation(ScanColorMode.Grayscale)
        assertTrue(BloodPixels.band(pixels, output, null, null, null, 2, 1, 0, 1, mode, 100, 0))
        assertArrayEquals(processScanPixels(pixels, 2, 1, ScanAppearance(ScanColorMode.Grayscale, 100, 0)), output)
        assertFalse(BloodPixels.band(pixels, output, null, null, null, 3, 1, 0, 1, mode, 100, 0))
        assertArrayEquals(original, pixels)
    }

    @Test
    fun onlyAutomaticModeCanRetryARejectedNativeBand() {
        assumeTrue(arm64)
        assertTrue(BloodPixels.available)
        // The native renderer rejects widths above the production limit of 6000.
        val source = IntArray(6001) { 0xFF00FF00.toInt() }
        val page = Page(source.size, 1, source.copyOf())
        val filter = ScanAppearance(ScanColorMode.Grayscale, 100, 0)
        assertThrows(IllegalStateException::class.java) {
            filterPixelRows(page, filter, workers = 1, backend = PixelBackend.Blood) { false }
        }
        assertEquals(0, page.writes.get())
        filterPixelRows(page, filter, workers = 1) { false }
        assertArrayEquals(processScanPixels(source, source.size, 1, filter), page.data)
    }

    @Test
    fun allFiltersMatchReferenceAcrossBandEdgesAndPartialTiles() {
        val random = Random(42)
        for ((width, height) in listOf(1 to 1, 7 to 3, 53 to 64, 71 to 65, 131 to 193)) {
            val source = IntArray(width * height) {
                if (random.nextBoolean()) 0xFFD59E79.toInt() else random.nextInt()
            }
            for (mode in ScanColorMode.entries) {
                for ((intensity, shadows) in listOf(0 to 50, 37 to 20, 100 to 0, 100 to 100)) {
                    val filter = ScanAppearance(mode, intensity, shadows)
                    val page = Page(width, height, source.copyOf())
                    filterPixelRows(page, filter, workers = 3, backend = deviceBackend) { false }
                    assertArrayEquals(
                        "$width x $height $filter",
                        processScanPixels(source, width, height, filter),
                        page.data,
                    )
                }
            }
        }
    }

    @Test
    fun cancellationBetweenBandsStopsWrites() {
        val page = Page(96, 193, IntArray(96 * 193) { 0xFF00FF00.toInt() })
        assertThrows(CancellationException::class.java) {
            filterPixelRows(page, ScanAppearance(ScanColorMode.Grayscale, 100, 0), workers = 1, backend = deviceBackend) {
                page.writes.get() > 0
            }
        }
        assertEquals(1, page.writes.get())
    }

    @Test
    fun compareSamePageWithKotlinAndBlood() {
        assumeTrue(arm64)
        assertTrue(BloodPixels.available)
        val width = 848
        val height = 1200
        val random = Random(42)
        val source = IntArray(width * height) {
            val gray = if (random.nextInt(7) == 0) 22 else 250 - (it % width) / 8
            0xFF000000.toInt() or (gray * 0x010101)
        }
        val page = Page(width, height, source.copyOf())
        for (mode in listOf(ScanColorMode.Grayscale, ScanColorMode.BlackWhite, ScanColorMode.Whiteboard)) {
            val filter = ScanAppearance(mode)
            val expected = source.copyOf()
            val elapsed = Array(2) { mutableListOf<Long>() }
            repeat(7) { round ->
                for (index in listOf(round % 2, 1 - round % 2)) {
                    source.copyInto(page.data)
                    val backend = if (index == 0) PixelBackend.Kotlin else PixelBackend.Blood
                    val ns = measureNanoTime {
                        filterPixelRows(page, filter, workers = 1, backend = backend) { false }
                    }
                    if (round == 0 && index == 0) page.data.copyInto(expected)
                    assertArrayEquals(expected, page.data)
                    if (round >= 2) elapsed[index].add(ns)
                }
            }
            val medians = elapsed.map { it.sorted()[2] / 1e6 }
            val message = "$mode single worker median ms Kotlin/Blood $medians"
            Log.i("BloodPixels", message)
            InstrumentationRegistry.getInstrumentation().sendStatus(
                2,
                Bundle().apply { putString("bloodTiming", message) },
            )
        }
    }

    private class Page(
        override val width: Int,
        override val height: Int,
        val data: IntArray,
    ) : PixelRows {
        val writes = AtomicInteger()

        override fun read(firstRow: Int, rowCount: Int, pixels: IntArray, offset: Int) {
            data.copyInto(pixels, offset, firstRow * width, (firstRow + rowCount) * width)
        }

        override fun write(firstRow: Int, rowCount: Int, pixels: IntArray, offset: Int) {
            pixels.copyInto(data, firstRow * width, offset, offset + rowCount * width)
            writes.incrementAndGet()
        }
    }
}
