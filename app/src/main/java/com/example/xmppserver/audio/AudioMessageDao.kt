package com.example.xmppserver.audio

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface AudioMessageDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(item: AudioMessageEntity)

    @Query("SELECT * FROM audio_messages WHERE conversationId = :conversationId ORDER BY timestamp DESC")
    fun observeByConversation(conversationId: String): Flow<List<AudioMessageEntity>>

    @Query("SELECT * FROM audio_messages WHERE conversationId = :conversationId ORDER BY timestamp DESC LIMIT :limit")
    suspend fun listByConversation(conversationId: String, limit: Int): List<AudioMessageEntity>

    @Query("SELECT * FROM audio_messages ORDER BY timestamp DESC LIMIT :limit")
    suspend fun listRecent(limit: Int): List<AudioMessageEntity>

    @Query("SELECT * FROM audio_messages WHERE id = :messageId LIMIT 1")
    suspend fun getById(messageId: String): AudioMessageEntity?
}
