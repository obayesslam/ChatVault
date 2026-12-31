package com.chatvault.app.util

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.core.content.ContextCompat
import com.chatvault.app.service.ChatCaptureAccessibilityService

object PermissionUtils {

    fun hasOverlayPermission(context: Context): Boolean {
        return Settings.canDrawOverlays(context)
    }

    /**
     * Checks both AccessibilityManager's active service list AND Settings.Secure
     * so OEM ROMs that format ENABLED_ACCESSIBILITY_SERVICES differently never
     * produce a false negative.
     */
    fun isAccessibilityEnabled(context: Context): Boolean {
        if (ChatCaptureAccessibilityService.instance != null) return true

        val expectedComponent = ComponentName(context, ChatCaptureAccessibilityService::class.java)
        val expectedFlat = expectedComponent.flattenToString()
        val expectedShort = expectedComponent.flattenToShortString()

        // 1. Check active services via AccessibilityManager
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        val enabledList = am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        if (enabledList != null) {
            val found = enabledList.any { info ->
                val svc = info.resolveInfo?.serviceInfo
                svc != null && svc.packageName == context.packageName &&
                    svc.name == ChatCaptureAccessibilityService::class.java.name
            }
            if (found) return true
        }

        // 2. Fallback to Settings.Secure string check
        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabledServices.split(':').any {
            it.equals(expectedFlat, ignoreCase = true) ||
                it.equals(expectedShort, ignoreCase = true)
        }
    }

    fun hasNotificationPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun debugStatusLine(context: Context): String {
        val overlay = hasOverlayPermission(context)
        val accessibility = isAccessibilityEnabled(context)
        val notifications = hasNotificationPermission(context)
        return "overlay=$overlay, accessibility=$accessibility, notifications=$notifications"
    }

    fun openOverlaySettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    fun openAccessibilitySettings(context: Context) {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    fun openNotificationSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
