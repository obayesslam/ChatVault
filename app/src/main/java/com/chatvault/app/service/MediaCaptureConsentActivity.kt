package com.chatvault.app.service

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle

/**
 * Transparent trampoline Activity that requests the system MediaProjection
 * screen-capture consent ONCE at session start when the user enables "Capture media".
 */
class MediaCaptureConsentActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CODE_MEDIA_PROJECTION)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CODE_MEDIA_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                MediaCaptureHelper.startProjection(applicationContext, resultCode, data)
                onResultCallback?.invoke(true)
            } else {
                onResultCallback?.invoke(false)
            }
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
            val intent = Intent(context, MediaCaptureConsentActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            context.startActivity(intent)
        }
    }
}
