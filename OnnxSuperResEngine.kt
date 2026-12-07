package com.ultracam50x

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 100% Offline 6-Model Flagship Neural Studio (~186 MB baked inside APK):
 * 1. swinir_denoise.onnx    (~45 MB)  - SwinIR-M Vision Transformer color denoiser (fixed 128x128 tiles)
 * 2. exposure_under.onnx    (2.4 MB)  - Neural low-light & shadow recovery
 * 3. exposure_over.onnx     (2.4 MB)  - Neural highlight & glare recovery
 * 4. realesrgan_x2plus.onnx (67.2 MB) - Full RRDBNet Real-ESRGAN x2plus (1x..4.9x photos, faces, text)
 * 5. ultrasharp_4x.onnx     (67.0 MB) - Full 4x-UltraSharp FP32 (5x..50x flagship-grade texture & detail)
 * 6. clear_reality_4x.onnx  (1.7 MB)  - Ultra-fast Tier-1 ClearReality 4x for FAST mode
 *
 * Memory safety: copies model to internal cache on first use (so ORT maps from disk without duplicating
 * byte arrays in Java heap) and keeps only 1 OrtSession open at a time.
 */
class OnnxSuperResEngine(private val context: Context) {

    private val ortEnv: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val availableModels: Set<String> = try {
        (context.assets.list("models") ?: emptyArray()).toSet()
    } catch (_: Throwable) {
        emptySet()
    }

    private var activeModelName: String? = null
    private var activeSession: OrtSession? = null

    val isOnnxModelLoaded: Boolean
        get() = availableModels.any { it.endsWith(".onnx") }

    val loadedCount: Int
        get() = availableModels.count { it.endsWith(".onnx") }

    fun enhance(
        input: Bitmap,
        zoomLevel: Float,
        ultraMode: Boolean,
        onStageUpdate: ((String) -> Unit)? = null
    ): Bitmap {
        var current = input.copy(Bitmap.Config.ARGB_8888, true)

        // Stage 1 (ULTRA mode): SwinIR Vision Transformer Denoiser on heavy zoom or dim light
        val meanLuma = computeMeanLuma(current)
        if (ultraMode && (zoomLevel >= 5.0f || meanLuma < 95f) && availableModels.contains("swinir_denoise.onnx")) {
            onStageUpdate?.invoke("SwinIR Transformer: очистка шума...")
            val capped = capSize(current, 768)
            val denoised = runTiledOnnx(
                src = capped,
                modelName = "swinir_denoise.onnx",
                tileSize = 128,
                overlap = 16,
                fixedTileSize = true
            )
            if (capped !== current) capped.recycle()
            if (denoised != null) {
                current.recycle()
                current = denoised
            }
        }

        // Stage 2: Automatic Neural Lighting & Exposure Rescue
        val exposureModel = when {
            meanLuma < 82f && availableModels.contains("exposure_under.onnx") -> "exposure_under.onnx"
            meanLuma > 188f && availableModels.contains("exposure_over.onnx") -> "exposure_over.onnx"
            else -> null
        }
        if (exposureModel != null) {
            onStageUpdate?.invoke("AI-Свет: выравнивание экспозиции...")
            val capped = capSize(current, 1024)
            val lit = runTiledOnnx(capped, exposureModel, tileSize = 128, overlap = 16, fixedTileSize = false)
            if (capped !== current) capped.recycle()
            if (lit != null) {
                current.recycle()
                current = lit
            }
        }

        // Stage 3: Flagship Neural Super-Resolution (ULTRA vs FAST)
        val srModel = pickSuperResModel(zoomLevel, ultraMode)
        if (srModel != null) {
            val is4x = srModel.contains("4x")
            val label = when (srModel) {
                "ultrasharp_4x.onnx" -> "4x-UltraSharp (67 МБ): прорисовка деталей..."
                "realesrgan_x2plus.onnx" -> "Real-ESRGAN x2plus (67 МБ): чёткость..."
                else -> "ClearReality 4x: быстрый AI-апскейл..."
            }
            onStageUpdate?.invoke(label)

            // Cap input size so 4x output lands crisply at ~2560-3072px without OOM
            val maxInputSide = when {
                srModel == "ultrasharp_4x.onnx" -> 640
                srModel == "realesrgan_x2plus.onnx" -> 1280
                else -> 768
            }
            val prepared = capSize(current, maxInputSide)
            val tileSize = if (srModel == "ultrasharp_4x.onnx" || srModel == "realesrgan_x2plus.onnx") 96 else 128
            val upscaled = runTiledOnnx(prepared, srModel, tileSize = tileSize, overlap = 12, fixedTileSize = false)
            if (prepared !== current) prepared.recycle()
            if (upscaled != null) {
                current.recycle()
                current = upscaled
            }
        } else if (zoomLevel >= 2.5f && current.width < 2048) {
            val scale = (2048f / current.width.toFloat()).coerceIn(1.5f, 4.0f)
            val up = lanczos3Upscale(current, (current.width * scale).toInt(), (current.height * scale).toInt())
            current.recycle()
            current = up
        }

        // Release heavy session RAM immediately after capture completes
        releaseActiveSession()

        // Stage 4: Subtle Fidelity-Preserving Micro-Edge Polish
        val sharpStrength = if (srModel != null) 0.20f else 0.45f
        val sharpened = applyEdgeAwareSharpen(current, sharpStrength)
        current.recycle()
        return sharpened
    }

    private fun pickSuperResModel(zoomLevel: Float, ultraMode: Boolean): String? {
        if (!ultraMode) {
            return firstAvailable("clear_reality_4x.onnx", "realesrgan_x2plus.onnx", "ultrasharp_4x.onnx")
        }
        return when {
            zoomLevel >= 5.0f -> firstAvailable("ultrasharp_4x.onnx", "clear_reality_4x.onnx", "realesrgan_x2plus.onnx")
            else -> firstAvailable("realesrgan_x2plus.onnx", "clear_reality_4x.onnx", "ultrasharp_4x.onnx")
        }
    }

    private fun firstAvailable(vararg candidates: String): String? =
        candidates.firstOrNull { availableModels.contains(it) }

    private fun ensureCachedModelFile(modelFileName: String): File {
        val dir = File(context.cacheDir, "onnx_models").apply { mkdirs() }
        val outFile = File(dir, modelFileName)
        if (!outFile.exists() || outFile.length() < 100_000L) {
            context.assets.open("models/$modelFileName").use { input ->
                outFile.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            }
        }
        return outFile
    }

    private fun getSession(modelFileName: String): OrtSession? {
        if (activeModelName == modelFileName && activeSession != null) {
            return activeSession
        }
        releaseActiveSession()

        return try {
            val modelFile = ensureCachedModelFile(modelFileName)
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(4)
                setMemoryPatternOptimization(true)
                try {
                    addNnapi()
                } catch (_: Throwable) {
                    // Clean CPU fallback
                }
            }
            val sess = ortEnv.createSession(modelFile.absolutePath, opts)
            activeSession = sess
            activeModelName = modelFileName
            sess
        } catch (_: Throwable) {
            null
        }
    }

    private fun releaseActiveSession() {
        try {
            activeSession?.close()
        } catch (_: Throwable) {}
        activeSession = null
        activeModelName = null
    }

    private fun computeMeanLuma(bmp: Bitmap): Float {
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        var sum = 0.0
        var count = 0
        val step = max(1, pixels.size / 10_000)
        var i = 0
        while (i < pixels.size) {
            val c = pixels[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            sum += 0.299 * r + 0.587 * g + 0.114 * b
            count++
            i += step
        }
        return if (count > 0) (sum / count).toFloat() else 128f
    }

    private fun capSize(src: Bitmap, maxDim: Int): Bitmap {
        val longest = max(src.width, src.height)
        if (longest <= maxDim) return src
        val ratio = maxDim.toFloat() / longest.toFloat()
        val nw = (src.width * ratio).toInt().coerceAtLeast(64)
        val nh = (src.height * ratio).toInt().coerceAtLeast(64)
        return Bitmap.createScaledBitmap(src, nw, nh, true)
    }

    private fun padToSize(src: Bitmap, targetW: Int, targetH: Int): Bitmap {
        if (src.width == targetW && src.height == targetH) return src
        val padded = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(padded)
        canvas.drawBitmap(src, 0f, 0f, null)
        // Replicate right/bottom border pixels to prevent dark edge seams
        val rightEdge = Bitmap.createBitmap(src, src.width - 1, 0, 1, src.height)
        for (x in src.width until targetW) {
            canvas.drawBitmap(rightEdge, x.toFloat(), 0f, null)
        }
        rightEdge.recycle()
        val bottomEdge = Bitmap.createBitmap(padded, 0, src.height - 1, targetW, 1)
        for (y in src.height until targetH) {
            canvas.drawBitmap(bottomEdge, 0f, y.toFloat(), null)
        }
        bottomEdge.recycle()
        return padded
    }

    private fun runTiledOnnx(
        src: Bitmap,
        modelName: String,
        tileSize: Int,
        overlap: Int,
        fixedTileSize: Boolean
    ): Bitmap? {
        val session = getSession(modelName) ?: return null
        val inputName = session.inputNames.firstOrNull() ?: "input"
        val step = tileSize - overlap * 2

        val probeRaw = Bitmap.createBitmap(src, 0, 0, min(tileSize, src.width), min(tileSize, src.height))
        val probeIn = if (fixedTileSize) padToSize(probeRaw, tileSize, tileSize) else probeRaw
        val probeOut = inferTile(session, inputName, probeIn)
        val inProbeW = probeIn.width
        if (probeIn !== probeRaw) probeIn.recycle()
        probeRaw.recycle()

        val scale = if (probeOut != null) {
            val s = max(1, probeOut.width / inProbeW)
            probeOut.recycle()
            s
        } else {
            return null
        }

        val outW = src.width * scale
        val outH = src.height * scale
        val result = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)

        var y = 0
        while (y < src.height) {
            var x = 0
            while (x < src.width) {
                val x0 = max(0, x - overlap)
                val y0 = max(0, y - overlap)
                val x1 = min(src.width, x + step + overlap)
                val y1 = min(src.height, y + step + overlap)

                val rawTile = Bitmap.createBitmap(src, x0, y0, x1 - x0, y1 - y0)
                val modelIn = if (fixedTileSize) padToSize(rawTile, tileSize, tileSize) else rawTile
                val upTile = inferTile(session, inputName, modelIn)
                if (modelIn !== rawTile) modelIn.recycle()
                rawTile.recycle()

                if (upTile != null) {
                    val cropLeft = (x - x0) * scale
                    val cropTop = (y - y0) * scale
                    val validW = min(step, src.width - x) * scale
                    val validH = min(step, src.height - y) * scale

                    val validBmp = Bitmap.createBitmap(
                        upTile,
                        cropLeft.coerceIn(0, upTile.width - 1),
                        cropTop.coerceIn(0, upTile.height - 1),
                        validW.coerceAtMost(upTile.width - cropLeft).coerceAtLeast(1),
                        validH.coerceAtMost(upTile.height - cropTop).coerceAtLeast(1)
                    )
                    canvas.drawBitmap(validBmp, (x * scale).toFloat(), (y * scale).toFloat(), paint)
                    validBmp.recycle()
                    upTile.recycle()
                }
                x += step
            }
            y += step
        }
        return result
    }

    private fun inferTile(session: OrtSession, inputName: String, tile: Bitmap): Bitmap? {
        return try {
            val w = tile.width
            val h = tile.height
            val pixels = IntArray(w * h)
            tile.getPixels(pixels, 0, w, 0, 0, w, h)

            val floatData = FloatArray(3 * h * w)
            val planeSize = h * w
            for (i in 0 until planeSize) {
                val c = pixels[i]
                floatData[i] = ((c shr 16) and 0xFF) / 255f
                floatData[planeSize + i] = ((c shr 8) and 0xFF) / 255f
                floatData[planeSize * 2 + i] = (c and 0xFF) / 255f
            }

            val tensor = OnnxTensor.createTensor(
                ortEnv,
                FloatBuffer.wrap(floatData),
                longArrayOf(1, 3, h.toLong(), w.toLong())
            )

            val outputs = session.run(mapOf(inputName to tensor))
            val outTensor = outputs[0] as OnnxTensor
            val shape = outTensor.info.shape
            val outH = shape[2].toInt()
            val outW = shape[3].toInt()
            val outBuf = outTensor.floatBuffer
            val outArr = FloatArray(3 * outH * outW)
            outBuf.get(outArr)

            tensor.close()
            outputs.close()

            val outPlane = outH * outW
            val outPixels = IntArray(outPlane)
            for (i in 0 until outPlane) {
                val r = (outArr[i] * 255f).toInt().coerceIn(0, 255)
                val g = (outArr[outPlane + i] * 255f).toInt().coerceIn(0, 255)
                val b = (outArr[outPlane * 2 + i] * 255f).toInt().coerceIn(0, 255)
                outPixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888).apply {
                setPixels(outPixels, 0, outW, 0, 0, outW, outH)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun lanczosKernel(x: Float): Float {
        val ax = abs(x)
        if (ax < 1e-5f) return 1f
        if (ax >= 3f) return 0f
        val px = (PI * ax).toFloat()
        return (sin(px) / px) * (sin(px / 3f) / (px / 3f))
    }

    private fun lanczos3Upscale(src: Bitmap, dstW: Int, dstH: Int): Bitmap {
        val srcW = src.width
        val srcH = src.height
        val srcPixels = IntArray(srcW * srcH)
        src.getPixels(srcPixels, 0, srcW, 0, 0, srcW, srcH)

        val tempPixels = IntArray(dstW * srcH)
        val scaleX = srcW.toFloat() / dstW.toFloat()
        for (y in 0 until srcH) {
            val sRow = y * srcW
            val tRow = y * dstW
            for (x in 0 until dstW) {
                val cx = (x + 0.5f) * scaleX - 0.5f
                val left = (cx - 3f).toInt().coerceAtLeast(0)
                val right = (cx + 3f).toInt().coerceAtMost(srcW - 1)
                var r = 0f; var g = 0f; var b = 0f; var wSum = 0f
                for (ix in left..right) {
                    val w = lanczosKernel(cx - ix)
                    val c = srcPixels[sRow + ix]
                    r += ((c shr 16) and 0xFF) * w
                    g += ((c shr 8) and 0xFF) * w
                    b += (c and 0xFF) * w
                    wSum += w
                }
                val inv = if (wSum != 0f) 1f / wSum else 1f
                tempPixels[tRow + x] = (0xFF shl 24) or
                    ((r * inv).toInt().coerceIn(0, 255) shl 16) or
                    ((g * inv).toInt().coerceIn(0, 255) shl 8) or
                    (b * inv).toInt().coerceIn(0, 255)
            }
        }

        val dstPixels = IntArray(dstW * dstH)
        val scaleY = srcH.toFloat() / dstH.toFloat()
        for (y in 0 until dstH) {
            val cy = (y + 0.5f) * scaleY - 0.5f
            val top = (cy - 3f).toInt().coerceAtLeast(0)
            val bottom = (cy + 3f).toInt().coerceAtMost(srcH - 1)
            val dRow = y * dstW
            for (x in 0 until dstW) {
                var r = 0f; var g = 0f; var b = 0f; var wSum = 0f
                for (iy in top..bottom) {
                    val w = lanczosKernel(cy - iy)
                    val c = tempPixels[iy * dstW + x]
                    r += ((c shr 16) and 0xFF) * w
                    g += ((c shr 8) and 0xFF) * w
                    b += (c and 0xFF) * w
                    wSum += w
                }
                val inv = if (wSum != 0f) 1f / wSum else 1f
                dstPixels[dRow + x] = (0xFF shl 24) or
                    ((r * inv).toInt().coerceIn(0, 255) shl 16) or
                    ((g * inv).toInt().coerceIn(0, 255) shl 8) or
                    (b * inv).toInt().coerceIn(0, 255)
            }
        }

        return Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888).apply {
            setPixels(dstPixels, 0, dstW, 0, 0, dstW, dstH)
        }
    }

    private fun applyEdgeAwareSharpen(src: Bitmap, amount: Float): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        val out = pixels.copyOf()

        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val c = pixels[row + x]
                val up = pixels[row - w + x]
                val dn = pixels[row + w + x]
                val lt = pixels[row + x - 1]
                val rt = pixels[row + x + 1]

                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF

                val avgR = (((up shr 16) and 0xFF) + ((dn shr 16) and 0xFF) + ((lt shr 16) and 0xFF) + ((rt shr 16) and 0xFF)) / 4f
                val avgG = (((up shr 8) and 0xFF) + ((dn shr 8) and 0xFF) + ((lt shr 8) and 0xFF) + ((rt shr 8) and 0xFF)) / 4f
                val avgB = ((up and 0xFF) + (dn and 0xFF) + (lt and 0xFF) + (rt and 0xFF)) / 4f

                val diffR = r - avgR
                val diffG = g - avgG
                val diffB = b - avgB

                val edgeMag = (abs(diffR) + abs(diffG) + abs(diffB)) / 3f
                val gain = if (edgeMag < 4f) 0f else amount

                val nr = (r + diffR * gain).toInt().coerceIn(0, 255)
                val ng = (g + diffG * gain).toInt().coerceIn(0, 255)
                val nb = (b + diffB * gain).toInt().coerceIn(0, 255)
                out[row + x] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
        }

        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(out, 0, w, 0, 0, w, h)
        }
    }

    fun close() {
        releaseActiveSession()
        ortEnv.close()
    }
}
