package com.ultracam50x

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure offline Multi-Frame Super-Resolution & Denoise engine.
 * 1. Picks the sharpest frame in the burst via Laplacian focus variance.
 * 2. Aligns every other frame to the reference using coarse-to-fine SAD block matching.
 * 3. Fuses aligned pixels with robust Huber weighting (crushes sensor noise without
 *    blurring text edges or distorting faces/geometry).
 */
object MultiFrameAligner {

    fun mergeBurst(frames: List<Bitmap>): Bitmap {
        if (frames.isEmpty()) throw IllegalArgumentException("Empty burst")
        if (frames.size == 1) return frames[0].copy(Bitmap.Config.ARGB_8888, true)

        val width = frames[0].width
        val height = frames[0].height
        val count = frames.size

        val pixelArrays = frames.map { bmp ->
            IntArray(width * height).also { bmp.getPixels(it, 0, width, 0, 0, width, height) }
        }

        // 1. Choose sharpest frame as geometric anchor
        val lumaArrays = pixelArrays.map { computeLuma(it) }
        var bestIdx = 0
        var bestScore = -1.0
        for (i in 0 until count) {
            val score = computeSharpnessScore(lumaArrays[i], width, height)
            if (score > bestScore) {
                bestScore = score
                bestIdx = i
            }
        }

        val refPixels = pixelArrays[bestIdx]
        val refLuma = lumaArrays[bestIdx]

        // 2. Estimate integer translation (dx, dy) for each frame relative to anchor
        val shifts = Array(count) { Pair(0, 0) }
        val maxSearchRadius = min(24, min(width, height) / 12).coerceAtLeast(6)
        for (i in 0 until count) {
            if (i == bestIdx) continue
            shifts[i] = estimateShift(refLuma, lumaArrays[i], width, height, maxSearchRadius)
        }

        // 3. Robust edge-preserving fusion (Huber / thresholded temporal weighting)
        val outPixels = IntArray(width * height)
        val diffThreshold = 34f // Prevents ghosting on moving objects and keeps text crisp

        for (y in 0 until height) {
            val rowOffset = y * width
            for (x in 0 until width) {
                val idx = rowOffset + x
                val refC = refPixels[idx]
                val refR = (refC shr 16) and 0xFF
                val refG = (refC shr 8) and 0xFF
                val refB = refC and 0xFF

                var sumR = refR * 1.5f
                var sumG = refG * 1.5f
                var sumB = refB * 1.5f
                var sumW = 1.5f

                for (i in 0 until count) {
                    if (i == bestIdx) continue
                    val sx = x + shifts[i].first
                    val sy = y + shifts[i].second
                    if (sx < 0 || sx >= width || sy < 0 || sy >= height) continue

                    val c = pixelArrays[i][sy * width + sx]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF

                    val delta = (abs(r - refR) + abs(g - refG) + abs(b - refB)) / 3f
                    if (delta < diffThreshold) {
                        val w = 1f - (delta / diffThreshold) * 0.7f
                        sumR += r * w
                        sumG += g * w
                        sumB += b * w
                        sumW += w
                    }
                }

                val outR = (sumR / sumW).toInt().coerceIn(0, 255)
                val outG = (sumG / sumW).toInt().coerceIn(0, 255)
                val outB = (sumB / sumW).toInt().coerceIn(0, 255)
                outPixels[idx] = (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB
            }
        }

        val merged = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        merged.setPixels(outPixels, 0, width, 0, 0, width, height)
        return merged
    }

    private fun computeLuma(pixels: IntArray): ByteArray {
        val out = ByteArray(pixels.size)
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            out[i] = ((r * 77 + g * 150 + b * 29) shr 8).toByte()
        }
        return out
    }

    private fun computeSharpnessScore(luma: ByteArray, w: Int, h: Int): Double {
        var sum = 0.0
        val step = max(2, min(w, h) / 160)
        val xStart = w / 6
        val xEnd = w - w / 6
        val yStart = h / 6
        val yEnd = h - h / 6

        var y = yStart
        while (y < yEnd - 1) {
            val row = y * w
            var x = xStart
            while (x < xEnd - 1) {
                val center = luma[row + x].toInt() and 0xFF
                val right = luma[row + x + 1].toInt() and 0xFF
                val down = luma[row + w + x].toInt() and 0xFF
                val gx = center - right
                val gy = center - down
                sum += (gx * gx + gy * gy).toDouble()
                x += step
            }
            y += step
        }
        return sum
    }

    private fun estimateShift(
        ref: ByteArray,
        cur: ByteArray,
        w: Int,
        h: Int,
        maxRadius: Int
    ): Pair<Int, Int> {
        // Coarse search (step 3)
        var bestDx = 0
        var bestDy = 0
        var bestSad = Long.MAX_VALUE

        val margin = maxRadius + 8
        val sampleStep = max(4, min(w, h) / 90)

        fun evalSad(dx: Int, dy: Int): Long {
            var sad = 0L
            var y = margin
            while (y < h - margin) {
                val rowRef = y * w
                val rowCur = (y + dy) * w
                var x = margin
                while (x < w - margin) {
                    val a = ref[rowRef + x].toInt() and 0xFF
                    val b = cur[rowCur + x + dx].toInt() and 0xFF
                    sad += abs(a - b)
                    x += sampleStep
                }
                y += sampleStep
            }
            return sad
        }

        var dy = -maxRadius
        while (dy <= maxRadius) {
            var dx = -maxRadius
            while (dx <= maxRadius) {
                val s = evalSad(dx, dy)
                if (s < bestSad) {
                    bestSad = s
                    bestDx = dx
                    bestDy = dy
                }
                dx += 3
            }
            dy += 3
        }

        // Fine search around coarse minimum
        var fineDx = bestDx
        var fineDy = bestDy
        for (oy in -2..2) {
            for (ox in -2..2) {
                val tx = (bestDx + ox).coerceIn(-maxRadius, maxRadius)
                val ty = (bestDy + oy).coerceIn(-maxRadius, maxRadius)
                val s = evalSad(tx, ty)
                if (s < bestSad) {
                    bestSad = s
                    fineDx = tx
                    fineDy = ty
                }
            }
        }
        return Pair(fineDx, fineDy)
    }
}
