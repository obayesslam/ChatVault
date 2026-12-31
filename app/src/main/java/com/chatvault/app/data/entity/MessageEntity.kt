package com.chatvault.app.data.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "messages",
    foreignKeys = [
        ForeignKey(
            entity = SessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("sessionId"), Index("contentHash")]
)
data class MessageEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val sessionId: Long,
    val text: String,
    val capturedAt: Long,
    /** Spaced conversation-order index (smaller = earlier in chat). */
    val orderIndex: Int,
    /** SHA-256 prefix hash of normalized text for fast lookup & dedupe. */
    val contentHash: String,
    /** Optional placeholder tag such as "[image]" or "[voice message 0:12]". */
    val mediaPlaceholder: String? = null,
    /** Best-effort direction guess: "me", "them", or "unknown". */
    val sender: String = SENDER_UNKNOWN,
    /** Optional local path to captured JPEG thumbnail in app-private storage. */
    val mediaPath: String? = null
) {
    companion object {
        const val SENDER_ME = "me"
        const val SENDER_THEM = "them"
        const val SENDER_UNKNOWN = "unknown"
    }
}
