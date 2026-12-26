package com.majkeylab.scanit

import android.os.Build
import android.os.Process

internal object BloodPixels {
    const val BRIGHTEST = 6
    const val HISTOGRAM = 7

    fun operation(mode: ScanColorMode): Int =
        when (mode) {
            ScanColorMode.Natural -> 0
            ScanColorMode.Color -> 1
            ScanColorMode.LightText -> 2
            ScanColorMode.Grayscale -> 3
            ScanColorMode.BlackWhite -> 4
            ScanColorMode.Whiteboard -> 5
        }

    val available: Boolean =
        if (Build.SUPPORTED_ABIS?.firstOrNull() == "arm64-v8a" && Process.is64Bit()) {
            try {
                System.loadLibrary("scan_jni")
                true
            } catch (_: UnsatisfiedLinkError) {
                false
            }
        } else {
            false
        }

    external fun band(
        pixels: IntArray,
        output: IntArray,
        scratch: IntArray?,
        columns: IntArray?,
        corrections: ByteArray?,
        width: Int,
        height: Int,
        first: Int,
        rows: Int,
        operation: Int,
        intensity: Int,
        threshold: Int,
    ): Boolean
}
