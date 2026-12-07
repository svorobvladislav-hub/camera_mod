package com.ultracam50x

import android.graphics.Bitmap
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Leica Authentic-inspired offline color grading engine:
 * - Filmic S-curve (deep blacks, smooth highlight roll-off)
 * - Balanced warm-neutral color science (natural skin tones, rich greens)
 * - Subtle optical vignette
 */
object LeicaToneEngine {

    private val toneLut = IntArray(256) { i ->
        val x = i / 255.0
        // Smooth S-curve with gentle shadow lift protection and crisp midtone contrast
        val sCurve = if (x < 0.5) {
            0.5 * (2.0 * x).pow(1.16)
        } else {
            1.0 - 0.5 * (2.0 * (1.0 - x)).pow(1.14)
        }
        (sCurve * 255.0).toInt().coerceIn(0, 255)
    }

    fun applyLeicaLook(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)

        val cx = w * 0.5f
        val cy = h * 0.5f
        val maxDist = sqrt(cx * cx + cy * cy)

        for (y in 0 until h) {
            val dy = y - cy
            val dy2 = dy * dy
            val row = y * w
            for (x in 0 until w) {
                val dx = x - cx
                val distNorm = sqrt(dx * dx + dy2) / maxDist
                // Subtle optical lens vignette (max 14% darkening in far corners)
                val vig = 1f - 0.14f * distNorm * distNorm

                val c = pixels[row + x]
                var r = toneLut[(c shr 16) and 0xFF].toFloat()
                var g = toneLut[(c shr 8) and 0xFF].toFloat()
                var b = toneLut[c and 0xFF].toFloat()

                // Rich micro-saturation boost (+8%) with slight Leica shadow coolness & highlight warmth
                val luma = 0.299f * r + 0.587f * g + 0.114f * b
                val sat = 1.08f
                r = luma + (r - luma) * sat
                g = luma + (g - luma) * sat
                b = luma + (b - luma) * sat

                if (luma > 150f) {
                    r *= 1.015f
                    b *= 0.985f
                } else if (luma < 70f) {
                    b *= 1.02f
                }

                val nr = (r * vig).toInt().coerceIn(0, 255)
                val ng = (g * vig).toInt().coerceIn(0, 255)
                val nb = (b * vig).toInt().coerceIn(0, 255)
                pixels[row + x] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
        }

        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, w, 0, 0, w, h)
        }
    }
}
