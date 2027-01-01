package com.chatvault.app.service

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle

import android.widget.Toast
import com.chatvault.app.util.CrashLogger

/**
 * Transparent trampoline Activity that requests the system MediaProjection
 * screen-capture consent ONCE at session start when the user enables "Capture media".
 */
class MediaCaptureConsentActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            @Suppress("DEPRECATION")
            startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CODE_MEDIA_PROJECTION)
        } catch (t: Throwable) {
            CrashLogger.log(this, "MediaCaptureConsent", "Failed to launch consent dialog", t)
            Toast.makeText(
                this,
                "Media capture unavailable; continuing with text-only capture.",
                Toast.LENGTH_SHORT
            ).show()
            onResultCallback?.invoke(false)
            onResultCallback = null
            finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CODE_MEDIA_PROJECTION) {
            var ok = false
            if (resultCode == RESULT_OK && data != null) {
                try {
                    val fgsOk = FloatingBubbleService.instance?.setMediaProjectionForeground(true) ?: false
                    if (fgsOk) {
                        ok = MediaCaptureHelper.startProjection(applicationContext, resultCode, data)
                    }
                    if (!ok) {
                        FloatingBubbleService.instance?.setMediaProjectionForeground(false)
                        Toast.makeText(
                            applicationContext,
                            "Media capture unavailable on this device; continuing with text-only capture.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                } catch (t: Throwable) {
                    CrashLogger.log(applicationContext, "MediaCaptureConsent", "startProjection failed", t)
                    FloatingBubbleService.instance?.setMediaProjectionForeground(false)
                    ok = false
                }
            }
            onResultCallback?.invoke(ok)
            onResultCallback = null
        }
        finish()
    }

    companion object {
        private const val REQUEST_CODE_MEDIA_PROJECTION = 4401

        @Volatile
        private var onResultCallback: ((Boolean) -> Unit)? = null

        fun request(context: Context, onResult: (Boolean) -> Unit) {
            onResultCallback = onResult
            try {
                val intent = Intent(context, MediaCaptureConsentActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                context.startActivity(intent)
            } catch (t: Throwable) {
                CrashLogger.log(context, "MediaCaptureConsent", "request() failed", t)
                onResultCallback = null
                onResult(false)
            }
        }
    }
}
