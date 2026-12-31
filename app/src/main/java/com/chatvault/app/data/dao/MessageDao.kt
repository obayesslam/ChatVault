package com.chatvault.app.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import com.chatvault.app.data.entity.MessageEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface MessageDao {

    @Query("SELECT * FROM messages WHERE sessionId = :sessionId ORDER BY orderIndex ASC, id ASC")
    fun observeBySession(sessionId: Long): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE sessionId = :sessionId ORDER BY orderIndex ASC, id ASC")
    suspend fun getBySession(sessionId: Long): List<MessageEntity>

    @Query(
        """
        SELECT * FROM messages
        WHERE sessionId = :sessionId AND text LIKE '%' || :query || '%'
        ORDER BY orderIndex ASC, id ASC
        """
    )
    fun searchInSession(sessionId: Long, query: String): Flow<List<MessageEntity>>

    @Insert
    suspend fun insert(message: MessageEntity): Long

    @Insert
    suspend fun insertAll(messages: List<MessageEntity>): List<Long>

    @Query("UPDATE messages SET orderIndex = :orderIndex WHERE id = :id")
    suspend fun updateOrderIndex(id: Long, orderIndex: Int)

    @Query("UPDATE messages SET mediaPath = :mediaPath WHERE id = :id")
    suspend fun updateMediaPath(id: Long, mediaPath: String)

    @Query("SELECT COUNT(*) FROM messages WHERE sessionId = :sessionId")
    suspend fun countForSession(sessionId: Long): Int
}
