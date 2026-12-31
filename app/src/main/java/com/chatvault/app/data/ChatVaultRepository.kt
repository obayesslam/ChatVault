package com.chatvault.app.data

import androidx.room.withTransaction
import com.chatvault.app.data.entity.MessageEntity
import com.chatvault.app.data.entity.SessionEntity
import kotlinx.coroutines.flow.Flow

class ChatVaultRepository(private val database: ChatVaultDatabase) {
    private val sessionDao = database.sessionDao()
    private val messageDao = database.messageDao()

    fun observeSessions(query: String = ""): Flow<List<SessionEntity>> {
        return if (query.isBlank()) {
            sessionDao.observeAll()
        } else {
            sessionDao.search(query.trim())
        }
    }

    fun observeSession(sessionId: Long): Flow<SessionEntity?> =
        sessionDao.observeById(sessionId)

    suspend fun getSession(sessionId: Long): SessionEntity? =
        sessionDao.getById(sessionId)

    fun observeMessages(sessionId: Long, query: String = ""): Flow<List<MessageEntity>> {
        return if (query.isBlank()) {
            messageDao.observeBySession(sessionId)
        } else {
            messageDao.searchInSession(sessionId, query.trim())
        }
    }

    suspend fun getMessages(sessionId: Long): List<MessageEntity> =
        messageDao.getBySession(sessionId)

    suspend fun startSession(
        title: String,
        packageName: String,
        appName: String,
        userSide: String? = null
    ): Long {
        val entity = SessionEntity(
            title = title,
            packageName = packageName,
            appName = appName,
            startedAt = System.currentTimeMillis(),
            userSide = userSide
        )
        return sessionDao.insert(entity)
    }

    suspend fun updateMediaPath(messageId: Long, mediaPath: String) {
        messageDao.updateMediaPath(messageId, mediaPath)
    }

    /**
     * Atomically inserts new messages and optionally applies orderIndex rebalances
     * inside a single Room transaction so the UI never observes half-ordered states.
     */
    suspend fun saveMessagesBatch(
        sessionId: Long,
        newMessages: List<MessageEntity>,
        rebalancedOrders: List<Pair<Long, Int>> = emptyList(),
        newTotalCount: Int
    ): List<Long> {
        return database.withTransaction {
            val insertedIds = if (newMessages.isNotEmpty()) {
                messageDao.insertAll(newMessages)
            } else {
                emptyList()
            }
            for ((id, order) in rebalancedOrders) {
                messageDao.updateOrderIndex(id, order)
            }
            sessionDao.updateMessageCount(sessionId, newTotalCount)
            insertedIds
        }
    }

    suspend fun updateSessionTitleIfDefault(sessionId: Long, newTitle: String, defaultTitle: String) {
        val current = sessionDao.getById(sessionId) ?: return
        if (current.title == defaultTitle && newTitle.isNotBlank()) {
            sessionDao.rename(sessionId, newTitle)
        }
    }

    suspend fun finishSession(sessionId: Long) {
        val count = messageDao.countForSession(sessionId)
        sessionDao.finishSession(sessionId, System.currentTimeMillis(), count)
    }

    suspend fun renameSession(sessionId: Long, newTitle: String) {
        if (newTitle.isNotBlank()) {
            sessionDao.rename(sessionId, newTitle.trim())
        }
    }

    suspend fun deleteSession(sessionId: Long) {
        sessionDao.deleteById(sessionId)
    }
}
