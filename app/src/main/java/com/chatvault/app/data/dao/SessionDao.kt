package com.chatvault.app.data.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import com.chatvault.app.data.entity.SessionEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface SessionDao {

    @Query("SELECT * FROM sessions ORDER BY startedAt DESC")
    fun observeAll(): Flow<List<SessionEntity>>

    @Query(
        """
        SELECT DISTINCT s.* FROM sessions s
        LEFT JOIN messages m ON m.sessionId = s.id
        WHERE s.title LIKE '%' || :query || '%'
           OR s.appName LIKE '%' || :query || '%'
           OR m.text LIKE '%' || :query || '%'
        ORDER BY s.startedAt DESC
        """
    )
    fun search(query: String): Flow<List<SessionEntity>>

    @Query("SELECT * FROM sessions WHERE id = :sessionId")
    fun observeById(sessionId: Long): Flow<SessionEntity?>

    @Query("SELECT * FROM sessions WHERE id = :sessionId")
    suspend fun getById(sessionId: Long): SessionEntity?

    @Insert
    suspend fun insert(session: SessionEntity): Long

    @Update
    suspend fun update(session: SessionEntity)

    @Query("UPDATE sessions SET title = :title WHERE id = :sessionId")
    suspend fun rename(sessionId: Long, title: String)

    @Query("UPDATE sessions SET endedAt = :endedAt, messageCount = :count WHERE id = :sessionId")
    suspend fun finishSession(sessionId: Long, endedAt: Long, count: Int)

    @Query("UPDATE sessions SET messageCount = :count WHERE id = :sessionId")
    suspend fun updateMessageCount(sessionId: Long, count: Int)

    @Delete
    suspend fun delete(session: SessionEntity)

    @Query("DELETE FROM sessions WHERE id = :sessionId")
    suspend fun deleteById(sessionId: Long)
}
