package com.chatvault.app.util

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.chatvault.app.data.entity.MessageEntity

/**
 * Extracts visible chat messages, voice transcripts, media bounds, chat title,
 * and multi-signal sender direction from an [AccessibilityNodeInfo] window tree (v4).
 */
object NodeTextExtractor {

    data class ExtractedMessage(
        val text: String,
        val topY: Int,
        val bottomY: Int,
        val leftX: Int,
        val rightX: Int,
        val sender: String = MessageEntity.SENDER_UNKNOWN,
        val mediaPlaceholder: String? = null
    )

    data class ExtractionResult(
        val chatTitle: String?,
        val messages: List<ExtractedMessage>
    )

    private val TIME_ONLY_REGEX = Regex(
        """^\s*(\d{1,2}:\d{2}(\s*[APap][Mm])?|\d{1,2}/\d{1,2}(/\d{2,4})?)\s*$"""
    )

    private val DURATION_REGEX = Regex("""\b\d{1,2}:\d{2}\b""")

    private val STANDALONE_NUMBER_REGEX = Regex(
        """^\s*[(\[#]?\d{1,4}[.):/\-]?(\s*\d{1,4})?[)\]]?\s*$"""
    )

    // Matches "You replied to Muse", "You replied to ...", "Replied to ..."
    private val REPLIED_TO_CHROME_REGEX = Regex(
        """^\s*(you\s+)?replied\s+to\s+.{1,40}\s*$""",
        RegexOption.IGNORE_CASE
    )

    // Matches bare domain names like "muse.ai", "chatgpt.com", "www.example.com"
    private val BARE_DOMAIN_REGEX = Regex(
        """^\s*(https?://)?(www\.)?[a-z0-9\-]+\.(com|ai|io|org|net|app|co|dev|me)(/\S*)?\s*$""",
        RegexOption.IGNORE_CASE
    )

    private val AI_SENDER_LABELS = setOf(
        "muse", "chatgpt", "claude", "gemini", "assistant", "perplexity", "deepseek", "copilot", "ai"
    )

    private val USER_SENDER_LABELS = setOf("you", "me", "أنت", "انا", "أنا")

    private val NOISE_EXACT = setOf(
        "type a message",
        "message",
        "write a message",
        "ask anything",
        "send",
        "reply",
        "copy",
        "share",
        "edit",
        "delete",
        "forward",
        "regenerate",
        "retry",
        "new chat",
        "online",
        "typing...",
        "typing…",
        "today",
        "yesterday",
        "unread messages",
        "read",
        "delivered",
        "seen",
        "back",
        "menu",
        "more options",
        "search",
        "invite",
        "call",
        "video call",
        "voice call",
        "audio call",
        "chatvault",
        "cv",
        "اكتب رسالة",
        "رسالة",
        "إرسال",
        "متصل الآن",
        "يكتب الآن...",
        "يكتب الآن…",
        "اليوم",
        "أمس",
        "نسخ",
        "مشاركة",
        "رد",
        "تعديل",
        "حذف",
        "دعوة"
    )

    private val MEDIA_KEYWORDS = listOf(
        listOf("voice message", "voice note", "ptt", "audio", "waveform", "transcript", "رسالة صوتية", "مقطع صوتي", "تسجيل صوتي") to "[voice message]",
        listOf("photo", "image", "picture", "صورة") to "[image]",
        listOf("video", "فيديو") to "[video]",
        listOf("sticker", "ملصق") to "[sticker]",
        listOf("gif") to "[GIF]",
        listOf("document", "file", "pdf", "مستند", "ملف") to "[document]"
    )

    private val VOICE_NODE_HINTS = listOf(
        "play", "pause", "voice", "audio", "waveform", "seek", "ptt", "transcript", "تشغيل", "صوت"
    )

    /**
     * @param userSide Calibrated screen half representing "Me" ("left" or "right").
     */
    fun extract(
        root: AccessibilityNodeInfo?,
        screenWidth: Int,
        screenHeight: Int,
        userSide: String? = null
    ): ExtractionResult {
        if (root == null) return ExtractionResult(null, emptyList())

        val safeWidth = if (screenWidth > 0) screenWidth else 1080
        val safeHeight = if (screenHeight > 0) screenHeight else 2200
        val topBarCutoff = (safeHeight * 0.12f).toInt()
        val bottomBarCutoff = (safeHeight * 0.89f).toInt()

        val titleCandidates = mutableListOf<Pair<Int, String>>()
        val rawNodes = mutableListOf<ExtractedMessage>()
        val voiceHints = mutableListOf<Pair<Rect, String?>>() // rect, optional duration
        val rect = Rect()

        fun walk(node: AccessibilityNodeInfo?, parentRoleHint: String?) {
            if (node == null) return
            if (!node.isVisibleToUser) return
            if (node.isEditable) return

            val className = node.className?.toString().orEmpty()
            val viewId = node.viewIdResourceName?.lowercase().orEmpty()
            val isButton = className.endsWith("Button") || className.endsWith("ImageButton")

            node.getBoundsInScreen(rect)
            if (rect.width() <= 0 || rect.height() <= 0) return

            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val descLower = desc.lowercase()

            // Skip app chrome subtrees (nav bars, invite buttons, composer)
            if (viewId.contains("invite") || viewId.contains("fixed-nav") ||
                viewId.contains("fixed-tab") || viewId.contains("message-input")
            ) return

            // Role hint: explicit message container ids win (verified from a
            // real Muse node dump: hatch-message-user / hatch-message-assistant),
            // then sender labels, then inherited parent hint.
            val nodeRoleHint = when {
                viewId.contains("message-user") || viewId.contains("message_user") ||
                    viewId.contains("outgoing") || viewId.contains("user_message") ->
                    MessageEntity.SENDER_ME
                viewId.contains("message-assistant") || viewId.contains("message_assistant") ||
                    viewId.contains("assistant") || viewId.contains("incoming") ||
                    viewId.contains("bot") -> MessageEntity.SENDER_THEM
                text.lowercase() in AI_SENDER_LABELS || descLower in AI_SENDER_LABELS -> MessageEntity.SENDER_THEM
                text.lowercase() in USER_SENDER_LABELS || descLower in USER_SENDER_LABELS -> MessageEntity.SENDER_ME
                else -> parentRoleHint
            }

            // Top bar area -> candidate chat title
            if (rect.top in 0..topBarCutoff && !isButton && text.length in 2..60 && !isNoise(text)) {
                titleCandidates.add(rect.top to text)
            }

            // Main scrollable chat area
            if (rect.bottom > topBarCutoff && rect.top < bottomBarCutoff) {
                val looksLikeVoiceControl =
                    className.contains("SeekBar", ignoreCase = true) ||
                        VOICE_NODE_HINTS.any { hint ->
                            descLower.contains(hint) || viewId.contains(hint)
                        }
                if (looksLikeVoiceControl) {
                    val dur = DURATION_REGEX.find(desc)?.value ?: DURATION_REGEX.find(text)?.value
                    voiceHints.add(Rect(rect) to dur)
                }

                // Prefer real text; if missing on a voice/media node, check contentDescription for transcript.
                if (!isButton && text.isNotEmpty() && !isNoise(text)) {
                    val media = detectMediaPlaceholder(desc)
                    val finalText = if (media == "[document]" && text.isNotBlank()) {
                        "[document: $text]"
                    } else {
                        text
                    }
                    val sender = guessSenderMultiSignal(
                        leftX = rect.left,
                        rightX = rect.right,
                        screenWidth = safeWidth,
                        roleHint = nodeRoleHint,
                        userSide = userSide
                    )
                    rawNodes.add(
                        ExtractedMessage(
                            text = finalText,
                            topY = rect.top,
                            bottomY = rect.bottom,
                            leftX = rect.left,
                            rightX = rect.right,
                            sender = sender,
                            mediaPlaceholder = media
                        )
                    )
                } else if (text.isEmpty() && desc.isNotEmpty()) {
                    val media = detectMediaPlaceholder(desc)
                    if (media != null) {
                        val dur = if (media == "[voice message]") DURATION_REGEX.find(desc)?.value else null
                        // If a voice node's contentDescription contains a long transcript, preserve it!
                        val label = when {
                            media == "[voice message]" && desc.length > 28 && !desc.lowercase().startsWith("voice message") ->
                                "[voice] $desc"
                            dur != null -> "[voice message $dur]"
                            else -> media
                        }
                        val sender = guessSenderMultiSignal(
                            leftX = rect.left,
                            rightX = rect.right,
                            screenWidth = safeWidth,
                            roleHint = nodeRoleHint,
                            userSide = userSide
                        )
                        rawNodes.add(
                            ExtractedMessage(
                                text = label,
                                topY = rect.top,
                                bottomY = rect.bottom,
                                leftX = rect.left,
                                rightX = rect.right,
                                sender = sender,
                                mediaPlaceholder = label
                            )
                        )
                    }
                }
            }

            val childCount = node.childCount
            for (i in 0 until childCount) {
                val child = node.getChild(i)
                if (child != null) {
                    walk(child, nodeRoleHint)
                    @Suppress("DEPRECATION")
                    child.recycle()
                }
            }
        }

        walk(root, null)

        // Add "[voice message]" placeholder for voice controls without an explicit text node nearby.
        val addedVoiceTops = rawNodes
            .filter { it.mediaPlaceholder?.startsWith("[voice") == true }
            .map { it.topY }
            .toMutableList()

        for ((hintRect, dur) in voiceHints) {
            val alreadyRepresented = addedVoiceTops.any { kotlin.math.abs(it - hintRect.top) < 120 }
            if (!alreadyRepresented) {
                val label = if (dur != null) "[voice message $dur]" else "[voice message]"
                rawNodes.add(
                    ExtractedMessage(
                        text = label,
                        topY = hintRect.top,
                        bottomY = hintRect.bottom,
                        leftX = hintRect.left,
                        rightX = hintRect.right,
                        sender = guessSenderMultiSignal(
                            leftX = hintRect.left,
                            rightX = hintRect.right,
                            screenWidth = safeWidth,
                            roleHint = null,
                            userSide = userSide
                        ),
                        mediaPlaceholder = label
                    )
                )
                addedVoiceTops.add(hintRect.top)
            }
        }

        // Filter short single-word labels repeating 3+ times on screen (e.g. "Muse").
        val frequency = rawNodes.groupingBy { it.text.trim().lowercase() }.eachCount()
        val filtered = rawNodes.filter { msg ->
            if (msg.mediaPlaceholder != null) return@filter true
            val t = msg.text.trim()
            val count = frequency[t.lowercase()] ?: 1
            val isRepeatedShortLabel = t.length <= 20 && !t.contains(' ') && count >= 3
            !isRepeatedShortLabel
        }

        val sorted = filtered.sortedWith(compareBy<ExtractedMessage> { it.topY }.thenBy { it.leftX })
        val merged = mergeAdjacentLines(sorted, safeHeight)

        val chatTitle = titleCandidates
            .sortedBy { it.first }
            .firstOrNull { !isNoise(it.second) }
            ?.second

        return ExtractionResult(chatTitle = chatTitle, messages = merged)
    }

    /**
     * Multi-signal sender detection:
     * 1. Explicit role/sender hint (e.g. "Muse"/"assistant" -> them, "You" -> me).
     * 2. Calibrated bubble side (`userSide`: "left" / "right") when bubble is clearly aligned.
     * 3. Full-width/ambiguous -> "unknown" (never lazily guesses "me").
     */
    private fun guessSenderMultiSignal(
        leftX: Int,
        rightX: Int,
        screenWidth: Int,
        roleHint: String?,
        userSide: String?
    ): String {
        if (roleHint != null) return roleHint

        val leftMargin = leftX.coerceAtLeast(0).toFloat() / screenWidth
        val rightMargin = (screenWidth - rightX).coerceAtLeast(0).toFloat() / screenWidth
        val widthRatio = (rightX - leftX).coerceAtLeast(0).toFloat() / screenWidth
        val centerRatio = ((leftX + rightX) * 0.5f) / screenWidth

        if (widthRatio > 0.86f) return MessageEntity.SENDER_UNKNOWN

        val bubbleSide = when {
            leftMargin > rightMargin + 0.08f || centerRatio > 0.58f -> "right"
            rightMargin > leftMargin + 0.08f || centerRatio < 0.42f -> "left"
            else -> return MessageEntity.SENDER_UNKNOWN
        }

        val mySide = userSide ?: "right"
        return if (bubbleSide == mySide) MessageEntity.SENDER_ME else MessageEntity.SENDER_THEM
    }

    private fun mergeAdjacentLines(
        sorted: List<ExtractedMessage>,
        screenHeight: Int
    ): List<ExtractedMessage> {
        if (sorted.size <= 1) return sorted

        val maxGapPx = (screenHeight * 0.018f).toInt().coerceAtLeast(22)
        val result = mutableListOf<ExtractedMessage>()
        var current = sorted.first()

        for (i in 1 until sorted.size) {
            val next = sorted[i]
            val verticalGap = next.topY - current.bottomY
            val sameSender = next.sender == current.sender
            val alignedLeft = kotlin.math.abs(next.leftX - current.leftX) < 72
            val alignedRight = kotlin.math.abs(next.rightX - current.rightX) < 72
            val bothText = current.mediaPlaceholder == null && next.mediaPlaceholder == null

            if (bothText && sameSender && verticalGap in -10..maxGapPx && (alignedLeft || alignedRight)) {
                current = current.copy(
                    text = "${current.text}\n${next.text}",
                    bottomY = maxOf(current.bottomY, next.bottomY),
                    leftX = minOf(current.leftX, next.leftX),
                    rightX = maxOf(current.rightX, next.rightX)
                )
            } else {
                result.add(current)
                current = next
            }
        }
        result.add(current)
        return result
    }

    private fun isNoise(text: String): Boolean {
        val trimmed = text.trim()
        val lower = trimmed.lowercase()
        if (lower.isEmpty()) return true
        if (lower in NOISE_EXACT) return true
        if (TIME_ONLY_REGEX.matches(trimmed)) return true
        if (STANDALONE_NUMBER_REGEX.matches(trimmed)) return true
        if (REPLIED_TO_CHROME_REGEX.matches(trimmed)) return true
        if (BARE_DOMAIN_REGEX.matches(trimmed)) return true
        if (trimmed.all { !it.isLetterOrDigit() }) return true
        return false
    }

    private fun detectMediaPlaceholder(desc: String): String? {
        if (desc.isBlank()) return null
        val lower = desc.lowercase()
        for ((keywords, placeholder) in MEDIA_KEYWORDS) {
            if (keywords.any { lower.contains(it) }) {
                return placeholder
            }
        }
        return null
    }

    /**
     * Diagnostic helper: dumps the raw accessibility node tree (class, viewId, text,
     * contentDescription, bounds) for debugging voice notes & AI chat layouts.
     */
    fun dumpNodeTree(root: AccessibilityNodeInfo?): String {
        if (root == null) return "(no active window)"
        val sb = StringBuilder()
        val rect = Rect()

        fun dump(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null) return
            node.getBoundsInScreen(rect)
            val indent = "  ".repeat(depth.coerceAtMost(20))
            val cls = node.className?.toString()?.substringAfterLast('.').orEmpty()
            val id = node.viewIdResourceName?.substringAfterLast('/').orEmpty()
            val txt = node.text?.toString()?.replace("\n", "\\n").orEmpty()
            val desc = node.contentDescription?.toString()?.replace("\n", "\\n").orEmpty()
            if (txt.isNotEmpty() || desc.isNotEmpty() || id.isNotEmpty() || cls.contains("SeekBar")) {
                sb.appendLine(
                    "$indent$cls id=$id bounds=[${rect.left},${rect.top},${rect.right},${rect.bottom}] text=\"$txt\" desc=\"$desc\""
                )
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i)
                if (child != null) {
                    dump(child, depth + 1)
                    @Suppress("DEPRECATION")
                    child.recycle()
                }
            }
        }

        dump(root, 0)
        return sb.toString()
    }
}
