package com.example.xmppserver.audio

data class AudioMessageEntity(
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
