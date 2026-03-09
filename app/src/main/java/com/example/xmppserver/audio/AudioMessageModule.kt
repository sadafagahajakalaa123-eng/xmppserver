package com.example.xmppserver.audio

import android.content.Context
import android.os.Environment
import kotlinx.coroutines.flow.Flow
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

class AudioMessageModule(
    private val context: Context,
    secretKey: String
) {
    private val crypto = AesCrypto(secretKey)
    private val repository = AudioMessageRepository(context)
    private val toneSynthesizer = EncryptedToneAudioSynthesizer()

    /** Base directory for audio files (external storage when available). */
    private val audioBaseDir: File
        get() {
            val external = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC)
            return File(external ?: context.filesDir, "XMPPServer/messages")
        }

    suspend fun processMessage(
        sender: String,
        receiver: String,
        plainText: String,
        direction: String
    ): AudioMessageEntity {
        val safeSender = sender.trim().ifEmpty { "unknown@localhost" }
        val safeReceiver = receiver.trim().ifEmpty { "unknown@localhost" }
        val body = plainText.trim()
        require(body.isNotEmpty()) { "Message body cannot be empty" }

        val timestamp = System.currentTimeMillis()
        val conversationId = conversationIdFor(safeSender, safeReceiver)
        val messageId = UUID.randomUUID().toString()
        val encryptedText = crypto.encrypt(body)

        val outputFile = File(
            audioBaseDir,
            "$conversationId/${direction}_${timestamp}.wav"
        )
        val durationMs = toneSynthesizer.synthesizeToWavFromCipher(encryptedText, outputFile)

        val entity = AudioMessageEntity(
            id = messageId,
            conversationId = conversationId,
            sender = safeSender,
            receiver = safeReceiver,
            audioPath = outputFile.absolutePath,
            audioDurationMs = durationMs,
            timestamp = timestamp,
            direction = direction,
            codec = "tone-fsk-v1"
        )
        repository.insert(entity)
        return entity
    }

    fun observeConversation(conversationId: String): Flow<List<AudioMessageEntity>> {
        return repository.observeConversation(conversationId)
    }

    suspend fun listConversation(conversationId: String, limit: Int = 200): List<AudioMessageEntity> {
        return repository.listConversation(conversationId, limit)
    }

    suspend fun listRecent(limit: Int = 200): List<AudioMessageEntity> {
        return repository.listRecent(limit)
    }

    suspend fun decryptText(messageId: String): String? {
        val entity = repository.getById(messageId) ?: return null
        val cipherText = toneSynthesizer.decodeCipherFromWav(File(entity.audioPath)) ?: return null
        return crypto.decrypt(cipherText)
    }

    suspend fun getMessageById(messageId: String): AudioMessageEntity? {
        return repository.getById(messageId)
    }

    suspend fun shutdown() {
        toneSynthesizer.shutdown()
    }

    fun shutdownNow() {
        toneSynthesizer.shutdownNow()
    }

    fun conversationIdFor(leftJid: String, rightJid: String): String {
        val left = leftJid.trim().lowercase(Locale.US)
        val right = rightJid.trim().lowercase(Locale.US)
        val key = listOf(left, right).sorted().joinToString("|")
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }
}
