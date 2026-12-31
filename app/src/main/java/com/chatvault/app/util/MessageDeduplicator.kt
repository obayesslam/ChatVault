package com.chatvault.app.util

import java.security.MessageDigest

/**
 * LCS-based message sequencer & occurrence-aware deduplicator (v3).
 *
 * Uses Longest Common Subsequence (LCS) alignment between the current
 * visible top-to-bottom snapshot and the session's `ordered` sequence:
 * - Guaranteed monotonic anchor matches prevent scrambling.
 * - New messages BEFORE the first anchor are inserted before it (scrolling UP).
 * - New messages BETWEEN two anchors are inserted in top-to-bottom order between them.
 * - New messages AFTER the last anchor are appended after it (scrolling DOWN).
 * - If a huge scroll jump produces zero anchors, [scrollDirection] decides whether
 *   the batch goes at the beginning (UP) or the end (DOWN).
 */
class MessageDeduplicator {

    enum class ScrollDirection { UP, DOWN, UNKNOWN }

    data class SequencedItem(
        var dbId: Long = -1L,
        val text: String,
        val hash: String,
        val sender: String,
        val mediaPlaceholder: String? = null,
        var orderIndex: Int
    )

    data class MergeResult(
        val insertedItems: List<SequencedItem>,
        val rebalancedExisting: List<Pair<Long, Int>>,
        val totalCount: Int
    )

    private val ordered = mutableListOf<SequencedItem>()
    private val seenMaxCounts = mutableMapOf<String, Int>()
    private var previousWindowHashes = emptyList<String>()

    fun reset() {
        ordered.clear()
        seenMaxCounts.clear()
        previousWindowHashes = emptyList()
    }

    /** Returns a snapshot of the current ordered texts (used for diagnostics/self-checks). */
    fun currentTexts(): List<String> = ordered.map { it.text }

    fun merge(
        visibleMessages: List<NodeTextExtractor.ExtractedMessage>,
        scrollDirection: ScrollDirection = ScrollDirection.UNKNOWN
    ): MergeResult {
        if (visibleMessages.isEmpty()) {
            return MergeResult(emptyList(), emptyList(), ordered.size)
        }

        // Deduplicate substring fragments within this single window before sequencing.
        val cleaned = dropContainedFragments(visibleMessages)
        val currentHashes = cleaned.map { msg ->
            val key = if (msg.mediaPlaceholder != null) {
                "MEDIA|${normalize(msg.text)}|${msg.sender}"
            } else {
                normalize(msg.text)
            }
            sha256Short(key)
        }

        // Fast path: exact same snapshot as last scan.
        if (currentHashes == previousWindowHashes) {
            return MergeResult(emptyList(), emptyList(), ordered.size)
        }

        // First scan of the session.
        if (ordered.isEmpty()) {
            val created = mutableListOf<SequencedItem>()
            val counts = mutableMapOf<String, Int>()
            cleaned.forEachIndexed { idx, msg ->
                val hash = currentHashes[idx]
                counts[hash] = (counts[hash] ?: 0) + 1
                val item = SequencedItem(
                    text = msg.text,
                    hash = hash,
                    sender = msg.sender,
                    mediaPlaceholder = msg.mediaPlaceholder,
                    orderIndex = (idx + 1) * ORDER_STEP
                )
                ordered.add(item)
                created.add(item)
            }
            for ((h, c) in counts) seenMaxCounts[h] = c
            previousWindowHashes = currentHashes
            return MergeResult(created, emptyList(), ordered.size)
        }

        // Compute LCS anchor pairs: List of (orderedIndex, visibleIndex)
        val existingHashes = ordered.map { it.hash }
        val lcsPairs = computeLcsPairs(existingHashes, currentHashes)

        val anchorForVisible = IntArray(cleaned.size) { -1 }
        val matchedOrdered = HashSet<Int>()
        for ((oIdx, vIdx) in lcsPairs) {
            anchorForVisible[vIdx] = oIdx
            matchedOrdered.add(oIdx)
        }

        // Occurrence-aware check for non-anchored visible messages.
        val windowCounts = mutableMapOf<String, Int>()
        val isNewVisible = BooleanArray(cleaned.size) { false }
        var newCount = 0

        for (vIdx in cleaned.indices) {
            val hash = currentHashes[vIdx]
            val occ = (windowCounts[hash] ?: 0) + 1
            windowCounts[hash] = occ

            if (anchorForVisible[vIdx] == -1) {
                val prevMax = seenMaxCounts[hash] ?: 0
                if (occ > prevMax) {
                    isNewVisible[vIdx] = true
                    newCount++
                }
            }
        }

        for ((h, c) in windowCounts) {
            val prev = seenMaxCounts[h] ?: 0
            if (c > prev) seenMaxCounts[h] = c
        }

        previousWindowHashes = currentHashes

        if (newCount == 0) {
            return MergeResult(emptyList(), emptyList(), ordered.size)
        }

        val insertedItems = mutableListOf<SequencedItem>()
        var vIdx = 0
        while (vIdx < cleaned.size) {
            if (!isNewVisible[vIdx]) {
                vIdx++
                continue
            }
            val groupStart = vIdx
            while (vIdx < cleaned.size && isNewVisible[vIdx]) vIdx++
            val groupEnd = vIdx

            val prevAnchorIdx = (groupStart - 1 downTo 0)
                .firstOrNull { anchorForVisible[it] != -1 }
                ?.let { anchorForVisible[it] }
            val nextAnchorIdx = (groupEnd until cleaned.size)
                .firstOrNull { anchorForVisible[it] != -1 }
                ?.let { anchorForVisible[it] }

            val insertPos = when {
                nextAnchorIdx != null && prevAnchorIdx == null -> nextAnchorIdx.coerceIn(0, ordered.size)
                prevAnchorIdx != null -> (prevAnchorIdx + 1).coerceAtMost(ordered.size)
                scrollDirection == ScrollDirection.UP -> 0
                else -> ordered.size
            }

            val groupItems = mutableListOf<SequencedItem>()
            for (k in groupStart until groupEnd) {
                val msg = cleaned[k]
                groupItems.add(
                    SequencedItem(
                        text = msg.text,
                        hash = currentHashes[k],
                        sender = msg.sender,
                        mediaPlaceholder = msg.mediaPlaceholder,
                        orderIndex = 0
                    )
                )
            }

            ordered.addAll(insertPos, groupItems)
            insertedItems.addAll(groupItems)

            val shift = groupItems.size
            for (m in groupEnd until cleaned.size) {
                if (anchorForVisible[m] >= insertPos) {
                    anchorForVisible[m] += shift
                }
            }
        }

        // Reassign clean spaced orderIndex values and record any existing DB rows that shifted.
        val rebalancedExisting = mutableListOf<Pair<Long, Int>>()
        ordered.forEachIndexed { idx, item ->
            val desiredOrder = (idx + 1) * ORDER_STEP
            if (item.dbId > 0L && item.orderIndex != desiredOrder) {
                item.orderIndex = desiredOrder
                rebalancedExisting.add(item.dbId to desiredOrder)
            } else if (item.dbId <= 0L) {
                item.orderIndex = desiredOrder
            }
        }

        return MergeResult(insertedItems, rebalancedExisting, ordered.size)
    }

    fun bindInsertedIds(items: List<SequencedItem>, ids: List<Long>) {
        val count = minOf(items.size, ids.size)
        for (i in 0 until count) {
            items[i].dbId = ids[i]
        }
    }

    /**
     * Drops short text fragments that are strictly contained inside a longer message
     * captured in the same window (e.g., partial code block line inside full code block).
     */
    private fun dropContainedFragments(
        messages: List<NodeTextExtractor.ExtractedMessage>
    ): List<NodeTextExtractor.ExtractedMessage> {
        if (messages.size <= 1) return messages
        val normalized = messages.map { normalize(it.text) }
        return messages.filterIndexed { i, msg ->
            if (msg.mediaPlaceholder != null) return@filterIndexed true
            val candidate = normalized[i]
            if (candidate.length < 4) return@filterIndexed false
            val isContainedInAnother = normalized.indices.any { j ->
                j != i &&
                    normalized[j].length > candidate.length &&
                    normalized[j].contains(candidate)
            }
            !isContainedInAnother
        }
    }

    /**
     * Standard DP Longest Common Subsequence returning matched index pairs
     * (existingIndex, visibleIndex) in strictly increasing order.
     */
    private fun computeLcsPairs(a: List<String>, b: List<String>): List<Pair<Int, Int>> {
        val n = a.size
        val m = b.size
        if (n == 0 || m == 0) return emptyList()

        // Cap DP window to the last 400 existing items to stay O(1)-fast on huge chats.
        val offset = (n - 400).coerceAtLeast(0)
        val aSlice = if (offset > 0) a.subList(offset, n) else a
        val sn = aSlice.size

        val dp = Array(sn + 1) { IntArray(m + 1) }
        for (i in sn - 1 downTo 0) {
            for (j in m - 1 downTo 0) {
                dp[i][j] = if (aSlice[i] == b[j]) {
                    1 + dp[i + 1][j + 1]
                } else {
                    maxOf(dp[i + 1][j], dp[i][j + 1])
                }
            }
        }

        val pairs = mutableListOf<Pair<Int, Int>>()
        var i = 0
        var j = 0
        while (i < sn && j < m) {
            when {
                aSlice[i] == b[j] -> {
                    pairs.add((i + offset) to j)
                    i++
                    j++
                }
                dp[i + 1][j] >= dp[i][j + 1] -> i++
                else -> j++
            }
        }
        return pairs
    }

    companion object {
        private const val ORDER_STEP = 1024

        fun normalize(text: String): String =
            text.trim().replace(Regex("\\s+"), " ")

        fun sha256Short(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }

        /**
         * Self-check verifying the required ordering scenario:
         * capture [C,D,E], scroll up [A,B,C], scroll down [E,F,G] -> [A,B,C,D,E,F,G].
         */
        fun runOrderingSelfCheck(): Boolean {
            fun msg(t: String) = NodeTextExtractor.ExtractedMessage(
                text = t, topY = 0, bottomY = 10, leftX = 0, rightX = 100
            )
            val dedup = MessageDeduplicator()
            dedup.merge(listOf(msg("C"), msg("D"), msg("E")))
            dedup.merge(listOf(msg("A"), msg("B"), msg("C")), ScrollDirection.UP)
            dedup.merge(listOf(msg("E"), msg("F"), msg("G")), ScrollDirection.DOWN)
            val expected = listOf("A", "B", "C", "D", "E", "F", "G")
            return dedup.currentTexts() == expected
        }
    }
}
