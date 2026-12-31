package com.chatvault.app.util

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.chatvault.app.R
import com.chatvault.app.data.entity.MessageEntity
import com.chatvault.app.data.entity.SessionEntity
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ExportHelper {

    enum class Format(val extension: String, val mimeType: String) {
        TXT("txt", "text/plain"),
        MD("md", "text/markdown")
    }

    fun exportAndShare(
        context: Context,
        session: SessionEntity,
        messages: List<MessageEntity>,
        format: Format
    ) {
        val content = when (format) {
            Format.TXT -> buildTxt(session, messages)
            Format.MD -> buildMarkdown(session, messages)
        }

        val exportsDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val safeName = session.title.replace(Regex("[^a-zA-Z0-9\\u0600-\\u06FF_-]"), "_").take(40)
            .ifBlank { "chatvault_session" }
        val file = File(exportsDir, "${safeName}_${session.id}.${format.extension}")
        file.writeText(content, Charsets.UTF_8)

        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )

        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = format.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, session.title)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        val chooser = Intent.createChooser(shareIntent, context.getString(R.string.share_chooser_title))
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(chooser)
    }

    private fun senderPrefixTxt(sender: String): String = when (sender) {
        MessageEntity.SENDER_ME -> "Me: "
        MessageEntity.SENDER_THEM -> "Them: "
        else -> ""
    }

    private fun senderPrefixMd(sender: String): String = when (sender) {
        MessageEntity.SENDER_ME -> "**Me:** "
        MessageEntity.SENDER_THEM -> "**Them:** "
        else -> ""
    }

    private fun buildTxt(session: SessionEntity, messages: List<MessageEntity>): String {
        val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        return buildString {
            appendLine("=== ${session.title} ===")
            appendLine("App: ${session.appName} (${session.packageName})")
            appendLine("Captured: ${dateFmt.format(Date(session.startedAt))}")
            appendLine("Messages: ${messages.size}")
            appendLine("----------------------------------------")
            appendLine()
            for (msg in messages) {
                val time = timeFmt.format(Date(msg.capturedAt))
                appendLine("[$time] ${senderPrefixTxt(msg.sender)}${msg.text}")
            }
        }
    }

    private fun buildMarkdown(session: SessionEntity, messages: List<MessageEntity>): String {
        val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        return buildString {
            appendLine("# ${session.title}")
            appendLine()
            appendLine("- **App:** ${session.appName} (`${session.packageName}`)")
            appendLine("- **Captured:** ${dateFmt.format(Date(session.startedAt))}")
            appendLine("- **Messages:** ${messages.size}")
            appendLine()
            appendLine("---")
            appendLine()
            for (msg in messages) {
                val time = timeFmt.format(Date(msg.capturedAt))
                appendLine("**[$time]** ${senderPrefixMd(msg.sender)}${msg.text}")
                appendLine()
            }
        }
    }
}
