package com.example.xmppserver.audio

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

class AudioMessageRepository(context: Context) {

    private val dao = AudioMessageDatabase.getInstance(context).audioMessageDao()

    suspend fun insert(item: AudioMessageEntity) {
        withContext(Dispatchers.IO) {
            dao.insert(item)
        }
    }

    fun observeConversation(conversationId: String): Flow<List<AudioMessageEntity>> {
        return dao.observeByConversation(conversationId)
    }

    suspend fun listConversation(conversationId: String, limit: Int = 200): List<AudioMessageEntity> {
        return withContext(Dispatchers.IO) {
            dao.listByConversation(conversationId, limit)
        }
    }

    suspend fun listRecent(limit: Int = 200): List<AudioMessageEntity> {
        return withContext(Dispatchers.IO) {
            dao.listRecent(limit)
        }
    }

    suspend fun getById(messageId: String): AudioMessageEntity? {
        return withContext(Dispatchers.IO) {
            dao.getById(messageId)
        }
    }
}
