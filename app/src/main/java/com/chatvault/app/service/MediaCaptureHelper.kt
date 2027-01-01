package com.chatvault.app.service

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

/**
 * On-demand single-frame MediaProjection capturer (v4).
 *
 * - Requests consent ONCE per session via [MediaCaptureConsentActivity].
 * - Never records continuous video: captures a single frame only when
 *   [captureRegion] is called for a detected media bubble whose bounds are stable.
 * - Crops to the exact bubble [Rect], downscales to max 960px wide, JPEG-compresses
 *   at quality 72, deduplicates by SHA-256 of the compressed bytes, and saves under
 *   `filesDir/media/<sessionId>/<hash>.jpg`.
 */
object MediaCaptureHelper {

    private const val MAX_WIDTH = 960
    private const val JPEG_QUALITY = 72

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var screenWidth = 1080
    private var screenHeight = 2200
    private var screenDensity = 320

    private val savedHashes = HashSet<String>()

    fun isActive(): Boolean = mediaProjection != null

    fun startProjection(context: Context, resultCode: Int, data: Intent): Boolean {
        return try {
            stopProjection()
            val dm = context.resources.displayMetrics
            screenWidth = dm.widthPixels
            screenHeight = dm.heightPixels
            screenDensity = dm.densityDpi

            val thread = HandlerThread("ChatVaultMediaCapture").also { it.start() }
            handlerThread = thread
            val handler = Handler(thread.looper)
            bgHandler = handler

            val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = mgr.getMediaProjection(resultCode, data) ?: return false
            mediaProjection = projection

            // Android 14+ (API 34+) requires registering a callback before createVirtualDisplay()
            projection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    stopProjection()
                    FloatingBubbleService.instance?.setMediaProjectionForeground(false)
                }
            }, handler)

            val reader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
            imageReader = reader

            virtualDisplay = projection.createVirtualDisplay(
                "ChatVaultMediaFrame",
                screenWidth,
                screenHeight,
                screenDensity,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler
            )
            savedHashes.clear()
            true
        } catch (t: Throwable) {
            com.chatvault.app.util.CrashLogger.log(
                context,
                "MediaCaptureHelper",
                "startProjection failed",
                t
            )
            stopProjection()
            false
        }
    }

    fun captureRegion(
        context: Context,
        sessionId: Long,
        bounds: Rect,
        onSaved: (String?) -> Unit
    ) {
        val reader = imageReader ?: run {
            onSaved(null)
            return
        }
        val handler = bgHandler ?: run {
            onSaved(null)
            return
        }

        handler.post {
            val image = try {
                reader.acquireLatestImage()
            } catch (_: Throwable) {
                null
            } ?: run {
                onSaved(null)
                return@post
            }

            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * image.width

                val fullBitmap = Bitmap.createBitmap(
                    image.width + rowPadding / pixelStride,
                    image.height,
                    Bitmap.Config.ARGB_8888
                )
                fullBitmap.copyPixelsFromBuffer(buffer)

                val left = bounds.left.coerceIn(0, image.width - 1)
                val top = bounds.top.coerceIn(0, image.height - 1)
                val right = bounds.right.coerceIn(left + 1, image.width)
                val bottom = bounds.bottom.coerceIn(top + 1, image.height)

                val cropped = Bitmap.createBitmap(fullBitmap, left, top, right - left, bottom - top)
                fullBitmap.recycle()

                val finalBitmap = if (cropped.width > MAX_WIDTH) {
                    val ratio = MAX_WIDTH.toFloat() / cropped.width
                    val targetH = (cropped.height * ratio).toInt().coerceAtLeast(1)
                    Bitmap.createScaledBitmap(cropped, MAX_WIDTH, targetH, true).also {
                        if (it !== cropped) cropped.recycle()
                    }
                } else {
                    cropped
                }

                val out = ByteArrayOutputStream()
                finalBitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                finalBitmap.recycle()
                val bytes = out.toByteArray()

                val hash = sha256Short(bytes)
                val dir = File(context.filesDir, "media/$sessionId").apply { mkdirs() }
                val file = File(dir, "$hash.jpg")

                if (hash in savedHashes && file.exists()) {
                    onSaved(file.absolutePath)
                    return@post
                }

                file.writeBytes(bytes)
                savedHashes.add(hash)
                onSaved(file.absolutePath)
            } catch (_: Throwable) {
                onSaved(null)
            } finally {
                image.close()
            }
        }
    }

    /**
     * Captures the latest full-screen frame on the background HandlerThread for Screenshot mode.
     * Caller owns recycling the returned [Bitmap] once processed.
     */
    fun captureFullFrame(onFrame: (Bitmap?) -> Unit) {
        val reader = imageReader ?: run {
            onFrame(null)
            return
        }
        val handler = bgHandler ?: run {
            onFrame(null)
            return
        }

        handler.post {
            val image = try {
                reader.acquireLatestImage()
            } catch (_: Throwable) {
                null
            } ?: run {
                onFrame(null)
                return@post
            }

            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * image.width

                val full = Bitmap.createBitmap(
                    image.width + rowPadding / pixelStride,
                    image.height,
                    Bitmap.Config.ARGB_8888
                )
                full.copyPixelsFromBuffer(buffer)

                val cropped = if (rowPadding > 0) {
                    val c = Bitmap.createBitmap(full, 0, 0, image.width, image.height)
                    full.recycle()
                    c
                } else {
                    full
                }
                onFrame(cropped)
            } catch (_: Throwable) {
                onFrame(null)
            } finally {
                image.close()
            }
        }
    }

    fun stopProjection() {
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (_: Throwable) {
        }
        imageReader = null

        try {
            mediaProjection?.stop()
        } catch (_: Throwable) {
        }
        mediaProjection = null

        try {
            handlerThread?.quitSafely()
        } catch (_: Throwable) {
        }
        handlerThread = null
        bgHandler = null
        savedHashes.clear()
    }

    fun sessionMediaSizeBytes(context: Context, sessionId: Long): Long {
        val dir = File(context.filesDir, "media/$sessionId")
        if (!dir.exists()) return 0L
        return dir.listFiles()?.sumOf { it.length() } ?: 0L
    }

    private fun sha256Short(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.take(10).joinToString("") { "%02x".format(it) }
    }
}
