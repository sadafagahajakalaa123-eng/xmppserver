package com.example.xmppserver.audio

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

class EncryptedToneAudioSynthesizer {

    data class Pcm16Mono(
        val sampleRate: Int,
        val samples: ShortArray
    )

    private val encoder = AudioSignalEncoder()
    private val decoder = AudioSignalDecoder()

    suspend fun synthesizeToWavFromCipher(cipherText: String, outputFile: File): Long {
        val pcm = synthesizeToPcm16FromCipher(cipherText)
        outputFile.parentFile?.mkdirs()
        return withContext(Dispatchers.IO) {
            writeWav(outputFile, pcm.samples, pcm.sampleRate)
            (pcm.samples.size * 1000L) / pcm.sampleRate
        }
    }

    suspend fun synthesizeToPcm16FromCipher(cipherText: String): Pcm16Mono {
        val payload = cipherText.trim()
        require(payload.isNotEmpty()) { "Cipher text cannot be empty" }
        return withContext(Dispatchers.Default) {
            Pcm16Mono(
                sampleRate = AudioSignalEncoder.DEFAULT_SAMPLE_RATE,
                samples = encoder.encode(payload)
            )
        }
    }

    suspend fun decodeCipherFromWav(audioFile: File): String? {
        if (!audioFile.exists() || !audioFile.isFile) return null
        return withContext(Dispatchers.IO) {
            val parsed = parseWavPcm16Mono(audioFile) ?: return@withContext null
            decoder.decodePcm16Mono(parsed.samples, parsed.sampleRate)
        }
    }

    suspend fun decodeCipherFromPcm16Mono(samples: ShortArray, sampleRate: Int): String? {
        return withContext(Dispatchers.Default) {
            decoder.decodePcm16Mono(samples, sampleRate)
        }
    }

    suspend fun readPcm16Mono(audioFile: File): Pcm16Mono? {
        if (!audioFile.exists() || !audioFile.isFile) return null
        return withContext(Dispatchers.IO) {
            val parsed = parseWavPcm16Mono(audioFile) ?: return@withContext null
            Pcm16Mono(parsed.sampleRate, parsed.samples)
        }
    }

    fun createLiveDecoder(): AudioSignalDecoder = AudioSignalDecoder()

    suspend fun shutdown() = Unit

    fun shutdownNow() = Unit

    private data class ParsedWav(
        val sampleRate: Int,
        val samples: ShortArray
    )

    private fun parseWavPcm16Mono(file: File): ParsedWav? {
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (bytes.size < 44) return null
        if (!bytes.startsWithAscii("RIFF", 0) || !bytes.startsWithAscii("WAVE", 8)) return null

        var offset = 12
        var sampleRate = AudioSignalEncoder.DEFAULT_SAMPLE_RATE
        var channels = 1
        var bitsPerSample = 16
        var dataOffset = -1
        var dataSize = 0

        while (offset + 8 <= bytes.size) {
            val chunkId = bytes.readAscii(offset, 4)
            val chunkSize = bytes.readIntLe(offset + 4)
            val chunkDataOffset = offset + 8
            if (chunkSize < 0 || chunkDataOffset + chunkSize > bytes.size) break

            when (chunkId) {
                "fmt " -> {
                    if (chunkSize >= 16) {
                        channels = bytes.readShortLe(chunkDataOffset + 2).toInt()
                        sampleRate = bytes.readIntLe(chunkDataOffset + 4)
                        bitsPerSample = bytes.readShortLe(chunkDataOffset + 14).toInt()
                    }
                }

                "data" -> {
                    dataOffset = chunkDataOffset
                    dataSize = chunkSize
                    break
                }
            }

            offset = chunkDataOffset + chunkSize + (chunkSize and 1)
        }

        if (dataOffset < 0 || dataSize <= 0) return null
        if (channels != 1 || bitsPerSample != 16 || sampleRate <= 0) return null

        val sampleCount = dataSize / 2
        val samples = ShortArray(sampleCount)
        var readIndex = 0
        var cursor = dataOffset
        while (readIndex < sampleCount && cursor + 1 < bytes.size) {
            samples[readIndex] = bytes.readShortLe(cursor)
            readIndex++
            cursor += 2
        }
        return ParsedWav(sampleRate = sampleRate, samples = samples.copyOf(readIndex))
    }

    private fun writeWav(file: File, samples: ShortArray, sampleRate: Int) {
        val channels = 1
        val bitsPerSample = 16
        val blockAlign = channels * (bitsPerSample / 8)
        val byteRate = sampleRate * blockAlign
        val pcmBytes = samples.size * 2
        val chunkSize = 36 + pcmBytes

        FileOutputStream(file).use { fos ->
            fos.write("RIFF".toByteArray(Charsets.US_ASCII))
            writeIntLe(fos, chunkSize)
            fos.write("WAVE".toByteArray(Charsets.US_ASCII))

            fos.write("fmt ".toByteArray(Charsets.US_ASCII))
            writeIntLe(fos, 16)
            writeShortLe(fos, 1)
            writeShortLe(fos, channels.toShort())
            writeIntLe(fos, sampleRate)
            writeIntLe(fos, byteRate)
            writeShortLe(fos, blockAlign.toShort())
            writeShortLe(fos, bitsPerSample.toShort())

            fos.write("data".toByteArray(Charsets.US_ASCII))
            writeIntLe(fos, pcmBytes)
            samples.forEach { writeShortLe(fos, it) }
        }
    }

    private fun writeIntLe(out: FileOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 24) and 0xFF)
    }

    private fun writeShortLe(out: FileOutputStream, value: Short) {
        out.write(value.toInt() and 0xFF)
        out.write((value.toInt() ushr 8) and 0xFF)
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
}
