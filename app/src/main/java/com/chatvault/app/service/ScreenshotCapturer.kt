package com.chatvault.app.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.abs

/**
 * Phase A Screenshot mode capturer.
 *
 * Captures frames as a numbered sequence (`filesDir/screenshots/<sessionId>/frame_XXXX.jpg`)
 * with background-thread overlap detection and duplicate skipping.
 *
 * We intentionally save a numbered sequence with high-confidence overlap cropping
 * rather than stitching into a single giant multi-megapixel bitmap, which avoids
 * OOM crashes and broken seams on long chats.
 */
class ScreenshotCapturer {

    private var frameCounter = 0
    private var totalBytes = 0L
    private var lastRowFingerprints: IntArray? = null
    private var lastHeight = 0

    data class CaptureResult(
        val frameNumber: Int,
        val filePath: String,
        val bytesSaved: Long,
        val totalSessionBytes: Long,
        val overlapCroppedPx: Int
    )

    fun reset() {
        frameCounter = 0
        totalBytes = 0L
        lastRowFingerprints = null
        lastHeight = 0
    }

    fun getTotalBytes(): Long = totalBytes

    /**
     * Processes a raw full-screen [bitmap] on a background thread.
     * Always recycles [bitmap] before returning.
     * Returns null if the frame is a duplicate / too similar to the previous saved frame.
     */
    fun processAndSave(context: Context, sessionId: Long, rawBitmap: Bitmap): CaptureResult? {
        var croppedSystemBars: Bitmap? = null
        var finalBitmap: Bitmap? = null
        return try {
            // 1. Crop status bar (~4%) and bottom nav bar (~5%) so clock/battery don't break matching.
            val topInset = (rawBitmap.height * 0.04f).toInt().coerceAtLeast(0)
            val bottomInset = (rawBitmap.height * 0.05f).toInt().coerceAtLeast(0)
            val usableHeight = (rawBitmap.height - topInset - bottomInset).coerceAtLeast(100)
            croppedSystemBars = Bitmap.createBitmap(
                rawBitmap,
                0,
                topInset,
                rawBitmap.width,
                usableHeight
            )

            // 2. Downscale width to MAX_WIDTH to keep storage reasonable on 2K/QHD phones.
            val scaled = if (croppedSystemBars.width > MAX_WIDTH) {
                val targetH = (croppedSystemBars.height * (MAX_WIDTH.toFloat() / croppedSystemBars.width)).toInt()
                    .coerceAtLeast(1)
                Bitmap.createScaledBitmap(croppedSystemBars, MAX_WIDTH, targetH, true)
            } else {
                croppedSystemBars
            }

            val fingerprints = computeRowFingerprints(scaled)
            val prev = lastRowFingerprints

            // 3. Skip near-identical duplicate frames.
            if (prev != null && isNearDuplicate(prev, fingerprints)) {
                return null
            }

            // 4. Detect overlap between bottom of previous frame and top of new frame.
            var cropTopPx = 0
            if (prev != null && lastHeight > 0) {
                val overlapRows = findOverlapRows(prev, fingerprints)
                if (overlapRows > 0) {
                    val rawCropY = overlapRows * ROW_STEP
                    // Keep at least 20% of the frame so we never emit a tiny sliver.
                    val maxCropY = (scaled.height * 0.80f).toInt()
                    if (rawCropY in 40..maxCropY) {
                        cropTopPx = snapToUniformRow(scaled, rawCropY, searchRadius = 24)
                    }
                }
            }

            finalBitmap = if (cropTopPx > 0) {
                Bitmap.createBitmap(scaled, 0, cropTopPx, scaled.width, scaled.height - cropTopPx)
            } else {
                scaled
            }

            // Skip tiny slivers after cropping.
            if (finalBitmap.height < 80) {
                return null
            }

            // 5. Save JPEG to filesDir/screenshots/<sessionId>/frame_XXXX.jpg
            val dir = File(context.filesDir, "screenshots/$sessionId")
            if (!dir.exists()) dir.mkdirs()

            frameCounter++
            val file = File(dir, "frame_%04d.jpg".format(frameCounter))
            val baos = ByteArrayOutputStream()
            finalBitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, baos)
            val bytes = baos.toByteArray()
            file.writeBytes(bytes)

            totalBytes += bytes.size
            // Remember the FULL uncropped scaled frame fingerprints for matching the next scroll step.
            lastRowFingerprints = fingerprints
            lastHeight = scaled.height

            CaptureResult(
                frameNumber = frameCounter,
                filePath = file.absolutePath,
                bytesSaved = bytes.size.toLong(),
                totalSessionBytes = totalBytes,
                overlapCroppedPx = cropTopPx
            )
        } catch (_: Throwable) {
            null
        } finally {
            if (finalBitmap != null && finalBitmap !== croppedSystemBars && finalBitmap !== rawBitmap) {
                finalBitmap.recycle()
            }
            if (croppedSystemBars != null && croppedSystemBars !== rawBitmap) {
                croppedSystemBars.recycle()
            }
            if (!rawBitmap.isRecycled) {
                rawBitmap.recycle()
            }
        }
    }

    /**
     * Computes a compact 1D luminance fingerprint per sampled row (every [ROW_STEP] px).
     * Each entry is the average luminance across [SAMPLE_COLS] horizontal points, packed as 0..255.
     */
    private fun computeRowFingerprints(bitmap: Bitmap): IntArray {
        val h = bitmap.height
        val w = bitmap.width
        val count = h / ROW_STEP
        val out = IntArray(count)
        val colStep = (w / SAMPLE_COLS).coerceAtLeast(1)
        for (i in 0 until count) {
            val y = i * ROW_STEP
            var sum = 0
            var samples = 0
            var x = colStep / 2
            while (x < w) {
                val p = bitmap.getPixel(x, y)
                val lum = (Color.red(p) * 30 + Color.green(p) * 59 + Color.blue(p) * 11) / 100
                sum += lum
                samples++
                x += colStep
            }
            out[i] = if (samples > 0) sum / samples else 0
        }
        return out
    }

    private fun isNearDuplicate(prev: IntArray, curr: IntArray): Boolean {
        val n = minOf(prev.size, curr.size)
        if (n < 10) return false
        var same = 0
        for (i in 0 until n) {
            if (abs(prev[i] - curr[i]) <= 3) same++
        }
        return (same.toFloat() / n) >= 0.96f
    }

    /**
     * Returns the number of sampled rows at the bottom of [prev] that match the top of [curr].
     * Uses a strict threshold so we never falsely crop non-overlapping messages.
     */
    private fun findOverlapRows(prev: IntArray, curr: IntArray): Int {
        val maxOverlap = minOf(prev.size, curr.size, (curr.size * 0.78f).toInt())
        val minOverlap = (curr.size * 0.08f).toInt().coerceAtLeast(8)

        var bestOverlap = 0
        var bestScore = Float.MAX_VALUE

        for (overlap in maxOverlap downTo minOverlap) {
            val prevStart = prev.size - overlap
            var diffSum = 0L
            for (i in 0 until overlap) {
                diffSum += abs(prev[prevStart + i] - curr[i])
            }
            val avgDiff = diffSum.toFloat() / overlap
            if (avgDiff < bestScore && avgDiff <= OVERLAP_MAX_AVG_DIFF) {
                bestScore = avgDiff
                bestOverlap = overlap
            }
        }
        return bestOverlap
    }

    /**
     * Nudges [targetY] slightly up/down to land on a uniform (low-variance) horizontal row
     * so we avoid cutting a message bubble in half at a seam.
     */
    private fun snapToUniformRow(bitmap: Bitmap, targetY: Int, searchRadius: Int): Int {
        val minY = (targetY - searchRadius).coerceAtLeast(1)
        val maxY = (targetY + searchRadius).coerceAtMost(bitmap.height - 2)
        val w = bitmap.width
        val step = (w / 24).coerceAtLeast(1)

        var bestY = targetY
        var bestVariance = Int.MAX_VALUE

        for (y in minY..maxY step 2) {
            var minLum = 255
            var maxLum = 0
            var x = step / 2
            while (x < w) {
                val p = bitmap.getPixel(x, y)
                val lum = (Color.red(p) * 30 + Color.green(p) * 59 + Color.blue(p) * 11) / 100
                if (lum < minLum) minLum = lum
                if (lum > maxLum) maxLum = lum
                x += step
            }
            val variance = maxLum - minLum
            if (variance < bestVariance) {
                bestVariance = variance
                bestY = y
                if (variance <= 4) break // perfectly flat background row found
            }
        }
        return bestY
    }

    companion object {
        private const val MAX_WIDTH = 1080
        private const val JPEG_QUALITY = 82
        private const val ROW_STEP = 4
        private const val SAMPLE_COLS = 32
        private const val OVERLAP_MAX_AVG_DIFF = 3.5f
        const val STORAGE_WARNING_BYTES = 25L * 1024L * 1024L // 25 MB warning threshold
    }
}
