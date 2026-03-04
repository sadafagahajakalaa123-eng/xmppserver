package com.example.xmppserver.audio

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "audio_messages",
    indices = [
        Index("conversationId"),
        Index("timestamp"),
        Index("sender"),
        Index("receiver")
    ]
)
data class AudioMessageEntity(
    @PrimaryKey
    val id: String,
    val conversationId: String,
    val sender: String,
    val receiver: String,
    val audioPath: String,
    val audioDurationMs: Long,
    val timestamp: Long,
    val direction: String,
    val codec: String
)
