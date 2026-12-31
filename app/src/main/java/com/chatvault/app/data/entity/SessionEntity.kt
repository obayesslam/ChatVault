package com.chatvault.app.data.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "sessions")
data class SessionEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val title: String,
    val packageName: String,
    val appName: String,
    val startedAt: Long,
    val endedAt: Long? = null,
    val messageCount: Int = 0,
    /** Calibrated side of the screen representing "Me" ("left" or "right"). */
    val userSide: String? = null
)
