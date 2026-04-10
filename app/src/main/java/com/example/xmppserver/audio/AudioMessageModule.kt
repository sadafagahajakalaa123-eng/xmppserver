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

    private data class StoredAudioMeta(
        val id: String,
        val conversationId: String,
        val sender: String,
        val receiver: String,
        val audioDurationMs: Long,
        val timestamp: Long,
        val direction: String,
        val codec: String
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
        val encryptedText =payloadJson// crypto.encrypt(payloadJson)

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
        writeStoredMeta(outputFile, entity)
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
        val payload = cipherText//crypto.decrypt(cipherText) ?: return null
        return parsePayload(payload)?.body ?: payload
    }

    suspend fun decodeMessageFromWav(file: File): DecodedAudioMessage? {
        val payload = decodePayloadFromAudio(file) ?: return null
        return payload.toDecodedAudioMessage()
    }

    suspend fun decodeMessageFromPcm16Mono(samples: ShortArray, sampleRate: Int): DecodedAudioMessage? {
        val payload = decodePayloadFromPcm16Mono(samples, sampleRate) ?: return null
        return payload.toDecodedAudioMessage()
    }

    suspend fun decodeCipherText(cipherText: String): DecodedAudioMessage? {
        val payload = decodePayloadFromCipherText(cipherText) ?: return null
        return payload.toDecodedAudioMessage()
    }

    fun diagnoseCipherText(cipherText: String): String {
        val payload = cipherText.trim()
        if (payload.isEmpty()) return "empty payload"
        return try {
            val obj = JSONObject(payload)
            val version = obj.optInt("v", 0)
            if (version != 1) {
                return "payload version invalid v=$version"
            }
            val sender = obj.optString("s", obj.optString("sender", ""))
            val receiver = obj.optString("r", obj.optString("receiver", ""))
            val body = obj.optString("b", obj.optString("body", ""))
            val issues = mutableListOf<String>()
            if (sender.isBlank()) issues += "sender missing"
            if (receiver.isBlank()) issues += "receiver missing"
            if (body.isBlank()) issues += "body empty"
            if (issues.isNotEmpty()) {
                issues.joinToString(", ")
            } else {
                "payload parsed"
            }
        } catch (_: Exception) {
            "payload JSON malformed len=${payload.length} preview=${previewForDebug(payload)}"
        }
    }

    private fun AudioPayload.toDecodedAudioMessage(): DecodedAudioMessage {
        return DecodedAudioMessage(
            sender = sender + "@" + "localhost",
            receiver = receiver + "@" + "localhost",
            body = body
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
        synchronized(cacheGuard) {
            if (cacheLoaded) return
        }
        val loaded = scanAudioFiles()
        synchronized(cacheGuard) {
            if (cacheLoaded) return
            loaded.forEach { cachedMessages[it.id] = it }
            cacheLoaded = true
        }
    }

    private suspend fun scanAudioFiles(): List<AudioMessageEntity> {
        val base = audioBaseDir
        if (!base.exists()) return emptyList()
        val items = mutableListOf<AudioMessageEntity>()
        base.walkTopDown()
            .filter { it.isFile && it.extension.equals("wav", ignoreCase = true) }
            .forEach { file ->
                items += readStoredMeta(file)?.toEntity(file.absolutePath) ?: buildIndexedEntity(file)
            }
        return items
    }

    private suspend fun findMessageById(messageId: String): AudioMessageEntity? {
        ensureCacheLoaded()
        val cached = synchronized(cacheGuard) { cachedMessages[messageId] }
        if (cached != null) {
            if (hasResolvedRouting(cached)) return cached
            resolveIndexedEntity(File(cached.audioPath))?.let { resolved ->
                cacheMessage(resolved)
                return resolved
            }
            return cached
        }

        val file = audioBaseDir.walkTopDown()
            .firstOrNull { it.isFile && it.extension.equals("wav", ignoreCase = true) && it.name.contains(messageId) }
            ?: return null
        val entity = resolveIndexedEntity(file) ?: buildIndexedEntity(file)
        if (entity.id != messageId) return null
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

    private suspend fun decodePayloadFromPcm16Mono(samples: ShortArray, sampleRate: Int): AudioPayload? {
        val cipherText = toneSynthesizer.decodeCipherFromPcm16Mono(samples, sampleRate) ?: return null
        return decodePayloadFromCipherText(cipherText)
    }

    private fun decodePayloadFromCipherText(cipherText: String): AudioPayload? {
        val payload = cipherText //crypto.decrypt(cipherText) ?: return null
        return parsePayload(payload)
    }

    private fun previewForDebug(value: String, limit: Int = 48): String {
        val sanitized = value.replace('\n', ' ').replace('\r', ' ').trim()
        if (sanitized.length <= limit) return sanitized
        return sanitized.take(limit) + "..."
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

    private fun buildIndexedEntity(file: File): AudioMessageEntity {
        val meta = parseAudioFileMeta(file)
        return AudioMessageEntity(
            id = meta?.messageId ?: buildFallbackId(file),
            conversationId = file.parentFile?.name?.takeIf { it.isNotBlank() } ?: UNKNOWN_CONVERSATION_ID,
            sender = DEFAULT_JID,
            receiver = DEFAULT_JID,
            audioPath = file.absolutePath,
            audioDurationMs = estimateAudioDurationMs(file),
            timestamp = meta?.timestamp ?: file.lastModified(),
            direction = meta?.direction ?: "unknown",
            codec = CODEC_ID
        )
    }

    private suspend fun resolveIndexedEntity(file: File): AudioMessageEntity? {
        readStoredMeta(file)?.let { return it.toEntity(file.absolutePath) }
        val payload = decodePayloadFromAudio(file) ?: return null
        val meta = parseAudioFileMeta(file)
        val entity = AudioMessageEntity(
            id = meta?.messageId ?: buildFallbackId(file),
            conversationId = conversationIdFor(payload.sender, payload.receiver),
            sender = payload.sender,
            receiver = payload.receiver,
            audioPath = file.absolutePath,
            audioDurationMs = estimateAudioDurationMs(file),
            timestamp = meta?.timestamp ?: file.lastModified(),
            direction = meta?.direction ?: "unknown",
            codec = CODEC_ID
        )
        writeStoredMeta(file, entity)
        return entity
    }

    private fun hasResolvedRouting(entity: AudioMessageEntity): Boolean {
        return entity.sender != DEFAULT_JID && entity.receiver != DEFAULT_JID
    }

    private fun estimateAudioDurationMs(file: File): Long {
        val pcmBytes = (file.length() - WAV_HEADER_BYTES).coerceAtLeast(0L)
        val bytesPerSecond = AudioSignalEncoder.DEFAULT_SAMPLE_RATE * PCM_BYTES_PER_SAMPLE
        return if (bytesPerSecond > 0) (pcmBytes * 1000L) / bytesPerSecond else 0L
    }

    private fun metadataFileFor(audioFile: File): File {
        return File(audioFile.parentFile, "${audioFile.nameWithoutExtension}.meta.json")
    }

    private fun writeStoredMeta(audioFile: File, entity: AudioMessageEntity) {
        val metadata = JSONObject().apply {
            put("id", entity.id)
            put("conversationId", entity.conversationId)
            put("sender", entity.sender)
            put("receiver", entity.receiver)
            put("audioDurationMs", entity.audioDurationMs)
            put("timestamp", entity.timestamp)
            put("direction", entity.direction)
            put("codec", entity.codec)
        }
        runCatching {
            metadataFileFor(audioFile).writeText(metadata.toString(), Charsets.UTF_8)
        }
    }

    private fun readStoredMeta(audioFile: File): StoredAudioMeta? {
        val metadataText = runCatching { metadataFileFor(audioFile).readText(Charsets.UTF_8) }.getOrNull()
            ?: return null
        return try {
            val json = JSONObject(metadataText)
            StoredAudioMeta(
                id = json.optString("id").ifBlank { buildFallbackId(audioFile) },
                conversationId = json.optString("conversationId").ifBlank { UNKNOWN_CONVERSATION_ID },
                sender = json.optString("sender").ifBlank { DEFAULT_JID },
                receiver = json.optString("receiver").ifBlank { DEFAULT_JID },
                audioDurationMs = json.optLong("audioDurationMs", estimateAudioDurationMs(audioFile)),
                timestamp = json.optLong("timestamp", audioFile.lastModified()),
                direction = json.optString("direction").ifBlank { "unknown" },
                codec = json.optString("codec").ifBlank { CODEC_ID }
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun StoredAudioMeta.toEntity(audioPath: String): AudioMessageEntity {
        return AudioMessageEntity(
            id = id,
            conversationId = conversationId,
            sender = sender,
            receiver = receiver,
            audioPath = audioPath,
            audioDurationMs = audioDurationMs,
            timestamp = timestamp,
            direction = direction,
            codec = codec
        )
    }

    companion object {
        private const val CODEC_ID = "aux-mfsk-v2"
        private const val DEFAULT_JID = "unknown@localhost"
        private const val UNKNOWN_CONVERSATION_ID = "unknown"
        private const val WAV_HEADER_BYTES = 44L
        private const val PCM_BYTES_PER_SAMPLE = 2
        private val AUDIO_FILE_REGEX = Regex("^([A-Za-z]+)_(\\d+)_([0-9a-fA-F-]+)\\.wav$")
    }
}
