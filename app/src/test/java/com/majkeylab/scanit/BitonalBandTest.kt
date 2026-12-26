package com.majkeylab.scanit

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BitonalBandTest {
    @Test fun a4ScanUses270BitmapReadsFor3508Rows() {
        var loads = 0
        val band = BitonalBand(2481, 3508) { first, rows, pixels ->
            loads++
            for (i in 0 until rows) pixels[i * 2481] = if ((first + i) % 2 == 0) 0xff7f7f7f.toInt() else 0xff808080.toInt()
        }
        val output = ByteArray(2481)
        repeat(3508) { row ->
            band.read(row, output)
            assertEquals(row % 2, output[0].toInt())
        }
        assertEquals(270, loads)
    }

    @Test fun preservesPixelThresholdAndClipsTheLastBand() {
        for (width in listOf(1, 257, 2048, 6000)) {
            val height = 67
            val pixels = IntArray(width * height) { (it * 0x1357) or 0xff000000.toInt() }
            val row = ByteArray(width)
            var loads = 0
            val band = BitonalBand(width, height) { first, count, buffer ->
                assertTrue(buffer.size <= 32_768)
                pixels.copyInto(buffer, 0, first * width, (first + count) * width)
                loads++
            }
            repeat(height) { y ->
                band.read(y, row)
                assertArrayEquals(ByteArray(width) { if (argbLuma(pixels[y * width + it]) <= 127) 0 else 1 }, row)
            }
            val rows = minOf(32, 32_768 / width)
            assertEquals((height + rows - 1) / rows, loads)
        }
    }
}
