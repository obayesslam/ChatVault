package com.chatvault.app.util

import android.content.Context
import android.content.pm.PackageManager

/**
 * Maps known chat app package names to friendly display names,
 * falling back to the system app label when available.
 */
object AppNameResolver {
    private val KNOWN_APPS = mapOf(
        "com.whatsapp" to "WhatsApp",
        "com.whatsapp.w4b" to "WhatsApp Business",
        "org.telegram.messenger" to "Telegram",
        "org.telegram.plus" to "Telegram Plus",
        "org.thunderdog.challegram" to "Telegram X",
        "com.instagram.android" to "Instagram",
        "com.facebook.orca" to "Messenger",
        "com.discord" to "Discord",
        "com.slack" to "Slack",
        "com.snapchat.android" to "Snapchat",
        "org.thoughtcrime.securesms" to "Signal",
        "com.twitter.android" to "X (Twitter)",
        "com.google.android.apps.messaging" to "Messages",
        "com.openai.chatgpt" to "ChatGPT",
        "com.anthropic.claude" to "Claude",
        "com.google.android.apps.bard" to "Gemini",
        "ai.perplexity.app.android" to "Perplexity",
        "com.deepseek.chat" to "DeepSeek",
        "com.viber.voip" to "Viber",
        "jp.naver.line.android" to "LINE"
    )

    fun resolve(context: Context, packageName: String): String {
        KNOWN_APPS[packageName]?.let { return it }
        return try {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(appInfo).toString()
        } catch (_: PackageManager.NameNotFoundException) {
            packageName.substringAfterLast('.').replaceFirstChar { it.uppercase() }
        }
    }
}
