package com.example.xmppserver.audio

import android.content.Context
import android.os.Environment
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

class AudioMessageModule(
    private val context: Context,
    secretKey: String
) {
    private val crypto = AesCrypto(secretKey)
    private val toneSynthesizer = EncryptedToneAudioSynthesizer()
    private val cacheGuard = Any()
    private val cachedMessages = LinkedHashMap<String, AudioMessageEntity>()

    @Volatile
    private var cacheLoaded = false

    /** Fields required to process a single message. */
    private data class MessageInput(
        val sender: String,
        val receiver: String,
        val body: String,
        val direction: String,
        val timestamp: Long = System.currentTimeMillis()
    )

    data class DecodedAudioMessage(
        val sender: String,
        val receiver: String,
        val body: String
    )

    private data class AudioPayload(
        val sender: String,
        val receiver: String,
        val body: String
    )

    private data class AudioFileMeta(
        val messageId: String,
        val direction: String,
        val timestamp: Long
    )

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
        val input = MessageInput(
            sender = normalizeJid(sender),
            receiver = normalizeJid(receiver),
            body = plainText.trim(),
            direction = direction
        )
        require(input.body.isNotEmpty()) { "Message body cannot be empty" }

        val conversationId = conversationIdFor(input.sender, input.receiver)
        val messageId = UUID.randomUUID().toString()
        val payloadJson = buildPayloadJson(
            sender = input.sender,
            receiver = input.receiver,
            body = input.body
        )
        val encryptedText = crypto.encrypt(payloadJson)

        val outputFile = prepareOutputFile(conversationId, input.direction, input.timestamp, messageId)
        val durationMs = toneSynthesizer.synthesizeToWavFromCipher(encryptedText, outputFile)

        val entity = AudioMessageEntity(
            id = messageId,
            conversationId = conversationId,
            sender = input.sender,
            receiver = input.receiver,
            audioPath = outputFile.absolutePath,
            audioDurationMs = durationMs,
            timestamp = input.timestamp,
            direction = input.direction,
            codec = CODEC_ID
        )
        cacheMessage(entity)
        return entity
    }

    fun observeConversation(conversationId: String): Flow<List<AudioMessageEntity>> =
        flow { emit(listConversation(conversationId)) }

    suspend fun listConversation(conversationId: String, limit: Int = 200): List<AudioMessageEntity> =
        listAllCached().filter { it.conversationId == conversationId }.take(limit)

    suspend fun listRecent(limit: Int = 200): List<AudioMessageEntity> =
        listAllCached().sortedByDescending { it.timestamp }.take(limit)

    suspend fun decryptText(messageId: String): String? {
        val entity = getMessageById(messageId) ?: return null
        val cipherText = toneSynthesizer.decodeCipherFromWav(File(entity.audioPath)) ?: return null
        val payload = crypto.decrypt(cipherText) ?: return null
        return parsePayload(payload)?.body ?: payload
    }

    suspend fun decodeMessageFromWav(file: File): DecodedAudioMessage? {
        val payload = decodePayloadFromAudio(file) ?: return null
        return DecodedAudioMessage(
            sender = payload.sender,
            receiver = payload.receiver,
            body = payload.body
        )
    }

    suspend fun decodeCipherText(cipherText: String): DecodedAudioMessage? {
        val payload = decodePayloadFromCipherText(cipherText) ?: return null
        return DecodedAudioMessage(
            sender = payload.sender,
            receiver = payload.receiver,
            body = payload.body
        )
    }

    suspend fun getMessageById(messageId: String): AudioMessageEntity? =
        findMessageById(messageId)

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

    private fun normalizeJid(raw: String): String {
        val value = raw.trim()
        return value.ifEmpty { DEFAULT_JID }
    }

    private fun prepareOutputFile(
        conversationId: String,
        direction: String,
        timestamp: Long,
        messageId: String
    ): File {
        val dir = File(audioBaseDir, conversationId)
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "${direction}_${timestamp}_$messageId.wav")
    }

    private fun cacheMessage(entity: AudioMessageEntity) {
        synchronized(cacheGuard) {
            cachedMessages[entity.id] = entity
        }
    }

    private suspend fun listAllCached(): List<AudioMessageEntity> {
        ensureCacheLoaded()
        return synchronized(cacheGuard) { cachedMessages.values.toList() }
    }

    private suspend fun ensureCacheLoaded() {
        if (cacheLoaded) return
        val loaded = scanAudioFiles()
        synchronized(cacheGuard) {
            loaded.forEach { cachedMessages[it.id] = it }
        }
        cacheLoaded = true
    }

    private suspend fun scanAudioFiles(): List<AudioMessageEntity> {
        val base = audioBaseDir
        if (!base.exists()) return emptyList()
        val items = mutableListOf<AudioMessageEntity>()
        base.walkTopDown()
            .filter { it.isFile && it.extension.equals("wav", ignoreCase = true) }
            .forEach { file ->
                val payload = decodePayloadFromAudio(file) ?: return@forEach
                val meta = parseAudioFileMeta(file)
                val entity = AudioMessageEntity(
                    id = meta?.messageId ?: buildFallbackId(file),
                    conversationId = conversationIdFor(payload.sender, payload.receiver),
                    sender = payload.sender,
                    receiver = payload.receiver,
                    audioPath = file.absolutePath,
                    audioDurationMs = readWavDurationMs(file) ?: 0L,
                    timestamp = meta?.timestamp ?: file.lastModified(),
                    direction = meta?.direction ?: "unknown",
                    codec = CODEC_ID
                )
                items.add(entity)
            }
        return items
    }

    private suspend fun findMessageById(messageId: String): AudioMessageEntity? {
        ensureCacheLoaded()
        synchronized(cacheGuard) {
            cachedMessages[messageId]?.let { return it }
        }

        val file = audioBaseDir.walkTopDown()
            .firstOrNull { it.isFile && it.extension.equals("wav", ignoreCase = true) && it.name.contains(messageId) }
            ?: return null
        val payload = decodePayloadFromAudio(file) ?: return null
        val meta = parseAudioFileMeta(file)
        if (meta != null && meta.messageId != messageId) return null
        val entity = AudioMessageEntity(
            id = meta?.messageId ?: messageId,
            conversationId = conversationIdFor(payload.sender, payload.receiver),
            sender = payload.sender,
            receiver = payload.receiver,
            audioPath = file.absolutePath,
            audioDurationMs = readWavDurationMs(file) ?: 0L,
            timestamp = meta?.timestamp ?: file.lastModified(),
            direction = meta?.direction ?: "unknown",
            codec = CODEC_ID
        )
        cacheMessage(entity)
        return entity
    }

    private fun buildPayloadJson(
        sender: String,
        receiver: String,
        body: String
    ): String {
        val obj = JSONObject()
        obj.put("v", 1)
        obj.put("s", sender)
        obj.put("r", receiver)
        obj.put("b", body)
        return obj.toString()
    }

    private fun parsePayload(raw: String): AudioPayload? {
        return try {
            val obj = JSONObject(raw)
            if (obj.optInt("v", 0) != 1) return null
            val sender = obj.optString("s", obj.optString("sender", ""))
            val receiver = obj.optString("r", obj.optString("receiver", ""))
            val body = obj.optString("b", obj.optString("body", ""))
            AudioPayload(sender = sender, receiver = receiver, body = body)
                .takeIf { it.sender.isNotBlank() && it.receiver.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun decodePayloadFromAudio(file: File): AudioPayload? {
        val cipherText = toneSynthesizer.decodeCipherFromWav(file) ?: return null
        return decodePayloadFromCipherText(cipherText)
    }

    private fun decodePayloadFromCipherText(cipherText: String): AudioPayload? {
        val payload = crypto.decrypt(cipherText) ?: return null
        return parsePayload(payload)
    }

    private fun parseAudioFileMeta(file: File): AudioFileMeta? {
        val match = AUDIO_FILE_REGEX.matchEntire(file.name) ?: return null
        val direction = match.groupValues[1]
        val timestamp = match.groupValues[2].toLongOrNull() ?: return null
        val messageId = match.groupValues[3]
        return AudioFileMeta(messageId = messageId, direction = direction, timestamp = timestamp)
    }

    private fun buildFallbackId(file: File): String {
        val input = file.absolutePath.toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256").digest(input)
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    private fun readWavDurationMs(file: File): Long? {
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (bytes.size < 44) return null
        if (!bytes.startsWithAscii("RIFF", 0) || !bytes.startsWithAscii("WAVE", 8)) return null

        var offset = 12
        var sampleRate = 0
        var channels = 0
        var bitsPerSample = 0
        var dataSize = 0

        while (offset + 8 <= bytes.size) {
            val chunkId = bytes.readAscii(offset, 4)
            val chunkSize = bytes.readIntLe(offset + 4)
            val chunkDataOffset = offset + 8
            if (chunkDataOffset + chunkSize > bytes.size || chunkSize < 0) break

            when (chunkId) {
                "fmt " -> {
                    if (chunkSize >= 16) {
                        channels = bytes.readShortLe(chunkDataOffset + 2).toInt()
                        sampleRate = bytes.readIntLe(chunkDataOffset + 4)
                        bitsPerSample = bytes.readShortLe(chunkDataOffset + 14).toInt()
                    }
                }
                "data" -> {
                    dataSize = chunkSize
                    break
                }
            }
            offset = chunkDataOffset + chunkSize + (chunkSize and 1)
        }

        if (sampleRate <= 0 || channels <= 0 || bitsPerSample <= 0 || dataSize <= 0) return null
        val bytesPerSecond = sampleRate * channels * (bitsPerSample / 8)
        return if (bytesPerSecond > 0) (dataSize * 1000L) / bytesPerSecond else null
    }

    private fun ByteArray.startsWithAscii(value: String, offset: Int): Boolean {
        if (offset < 0 || offset + value.length > size) return false
        for (i in value.indices) {
            if (this[offset + i].toInt() != value[i].code) return false
        }
        return true
    }

    private fun ByteArray.readAscii(offset: Int, count: Int): String {
        return String(this, offset, count, Charsets.US_ASCII)
    }

    private fun ByteArray.readIntLe(offset: Int): Int {
        return (this[offset].toInt() and 0xFF) or
            ((this[offset + 1].toInt() and 0xFF) shl 8) or
            ((this[offset + 2].toInt() and 0xFF) shl 16) or
            ((this[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun ByteArray.readShortLe(offset: Int): Short {
        val value = (this[offset].toInt() and 0xFF) or
            ((this[offset + 1].toInt() and 0xFF) shl 8)
        return value.toShort()
    }

    companion object {
        private const val CODEC_ID = "aux-mfsk-v2"
        private const val DEFAULT_JID = "unknown@localhost"
        private val AUDIO_FILE_REGEX = Regex("^([A-Za-z]+)_(\\d+)_([0-9a-fA-F-]+)\\.wav$")
    }
}
