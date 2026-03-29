package com.example.xmppserver.audio

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class EncryptedToneAudioSynthesizer {

    companion object {
        private const val DEFAULT_SAMPLE_RATE = 16_000
        private const val TONE_MS = 24
        private const val GAP_MS = 6
        private const val PREAMBLE_LOW_HZ = 520
        private const val PREAMBLE_HIGH_HZ = 2280
        private const val PREAMBLE_TONE_MS = 40
        private const val PREAMBLE_GAP_MS = 14
        private const val END_HZ = 300
        private const val END_MS = 36
        private const val PREAMBLE_TOLERANCE_HZ = 160
        private const val NIBBLE_TOLERANCE_HZ = 160
        private const val END_TOLERANCE_HZ = 160
        private const val PREAMBLE_SCAN_STEP_MS = 5
        private const val JITTER_MS = 8
        private const val JITTER_STEP_MS = 2
        private const val NORMALIZE_TARGET = 0.6
    }

    private val nibbleFreq = intArrayOf(
        620, 710, 800, 890,
        980, 1070, 1160, 1250,
        1340, 1430, 1520, 1610,
        1700, 1790, 1880, 1970
    )

    suspend fun synthesizeToWavFromCipher(cipherText: String, outputFile: File): Long {
        val payload = cipherText.trim()
        require(payload.isNotEmpty()) { "Cipher text cannot be empty" }
        outputFile.parentFile?.mkdirs()

        return withContext(Dispatchers.IO) {
            val sampleRate = DEFAULT_SAMPLE_RATE
            val pcm = ByteArrayOutputStream()
            var totalSamples = 0

            // Distinct preamble to mark audio packet start.
            totalSamples += appendTone(pcm, PREAMBLE_LOW_HZ, PREAMBLE_TONE_MS, sampleRate)
            totalSamples += appendTone(pcm, PREAMBLE_HIGH_HZ, PREAMBLE_TONE_MS, sampleRate)
            totalSamples += appendGap(pcm, PREAMBLE_GAP_MS, sampleRate)

            payload.toByteArray(Charsets.UTF_8).forEach { byte ->
                val value = byte.toInt() and 0xFF
                val high = (value ushr 4) and 0x0F
                val low = value and 0x0F

                totalSamples += appendTone(pcm, nibbleFreq[high], TONE_MS, sampleRate)
                totalSamples += appendGap(pcm, GAP_MS, sampleRate)
                totalSamples += appendTone(pcm, nibbleFreq[low], TONE_MS, sampleRate)
                totalSamples += appendGap(pcm, GAP_MS, sampleRate)
            }

            // End marker.
            totalSamples += appendTone(pcm, END_HZ, END_MS, sampleRate)

            val pcmBytes = pcm.toByteArray()
            writeWav(outputFile, pcmBytes, sampleRate)
            (totalSamples * 1000L) / sampleRate
        }
    }

    suspend fun decodeCipherFromWav(audioFile: File): String? {
        if (!audioFile.exists() || !audioFile.isFile) return null
        return withContext(Dispatchers.IO) {
            val parsed = parseWavPcm16Mono(audioFile) ?: return@withContext null
            val samples = preprocessSamples(parsed.samples)
            val sampleRate = parsed.sampleRate

            val toneSamples = msToSamples(TONE_MS, sampleRate)
            val gapSamples = msToSamples(GAP_MS, sampleRate)
            val preambleSamples =
                msToSamples(PREAMBLE_TONE_MS * 2 + PREAMBLE_GAP_MS, sampleRate)

            if (samples.size <= preambleSamples + toneSamples) return@withContext null

            val candidateFreqs =
                nibbleFreq + intArrayOf(END_HZ, PREAMBLE_LOW_HZ, PREAMBLE_HIGH_HZ)
            val out = ByteArrayOutputStream()
            val preambleEnd = findPreambleEnd(samples, sampleRate, candidateFreqs) ?: preambleSamples
            var cursor = preambleEnd
            val jitterSamples = msToSamples(JITTER_MS, sampleRate)
            val jitterStep = msToSamples(JITTER_STEP_MS, sampleRate).coerceAtLeast(1)

            while (cursor + toneSamples <= samples.size) {
                val high = dominantFrequencyWithJitter(
                    samples,
                    cursor,
                    toneSamples,
                    sampleRate,
                    candidateFreqs,
                    jitterSamples,
                    jitterStep
                ) ?: break
                if (isEndMarker(high.freq)) break
                cursor += toneSamples

                if (cursor + gapSamples > samples.size) break
                cursor += gapSamples
                if (cursor + toneSamples > samples.size) break

                val low = dominantFrequencyWithJitter(
                    samples,
                    cursor,
                    toneSamples,
                    sampleRate,
                    candidateFreqs,
                    jitterSamples,
                    jitterStep
                ) ?: break
                if (isEndMarker(low.freq)) break
                cursor += toneSamples
                if (cursor + gapSamples <= samples.size) cursor += gapSamples

                val highNibble = nibbleIndexForFrequency(high.freq) ?: break
                val lowNibble = nibbleIndexForFrequency(low.freq) ?: break
                out.write((highNibble shl 4) or lowNibble)
            }

            val decodedBytes = out.toByteArray()
            if (decodedBytes.isEmpty()) return@withContext null
            runCatching { decodedBytes.toString(Charsets.UTF_8) }.getOrNull()
        }
    }

    suspend fun shutdown() = Unit

    fun shutdownNow() = Unit

    private fun isEndMarker(freq: Int): Boolean {
        return abs(freq - END_HZ) <= END_TOLERANCE_HZ
    }

    private fun nibbleIndexForFrequency(freq: Int): Int? {
        var minDiff = Int.MAX_VALUE
        var index = -1
        nibbleFreq.forEachIndexed { i, f ->
            val diff = abs(f - freq)
            if (diff < minDiff) {
                minDiff = diff
                index = i
            }
        }
        return if (index >= 0 && minDiff <= NIBBLE_TOLERANCE_HZ) index else null
    }

    private fun dominantFrequency(
        samples: ShortArray,
        start: Int,
        length: Int,
        sampleRate: Int,
        candidates: IntArray
    ): Int {
        var bestFreq = candidates.first()
        var bestPower = Double.NEGATIVE_INFINITY
        for (freq in candidates) {
            val p = goertzelPower(samples, start, length, sampleRate, freq)
            if (p > bestPower) {
                bestPower = p
                bestFreq = freq
            }
        }
        return bestFreq
    }

    private data class FreqPower(val freq: Int, val power: Double)

    private fun dominantFrequencyWithJitter(
        samples: ShortArray,
        center: Int,
        length: Int,
        sampleRate: Int,
        candidates: IntArray,
        jitterSamples: Int,
        step: Int
    ): FreqPower? {
        var bestFreq = candidates.first()
        var bestPower = Double.NEGATIVE_INFINITY
        var found = false
        var offset = -jitterSamples
        while (offset <= jitterSamples) {
            val start = (center + offset).coerceAtLeast(0)
            if (start + length <= samples.size) {
                for (freq in candidates) {
                    val p = goertzelPower(samples, start, length, sampleRate, freq)
                    if (p > bestPower) {
                        bestPower = p
                        bestFreq = freq
                        found = true
                    }
                }
            }
            offset += step
        }
        return if (found) FreqPower(bestFreq, bestPower) else null
    }

    private fun goertzelPower(
        samples: ShortArray,
        start: Int,
        length: Int,
        sampleRate: Int,
        targetFreq: Int
    ): Double {
        val omega = (2.0 * PI * targetFreq) / sampleRate.toDouble()
        val coeff = 2.0 * cos(omega)
        var sPrev = 0.0
        var sPrev2 = 0.0
        val end = (start + length).coerceAtMost(samples.size)
        for (i in start until end) {
            val x = samples[i].toDouble()
            val s = x + coeff * sPrev - sPrev2
            sPrev2 = sPrev
            sPrev = s
        }
        return sPrev2 * sPrev2 + sPrev * sPrev - coeff * sPrev * sPrev2
    }

    private fun preprocessSamples(input: ShortArray): ShortArray {
        if (input.isEmpty()) return input
        var sum = 0L
        for (s in input) {
            sum += s.toLong()
        }
        val mean = (sum / input.size).toInt()
        var maxAbs = 0
        val centered = ShortArray(input.size)
        for (i in input.indices) {
            val v = input[i].toInt() - mean
            val absV = abs(v)
            if (absV > maxAbs) maxAbs = absV
            centered[i] = v.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        if (maxAbs == 0) return centered
        val target = (Short.MAX_VALUE * NORMALIZE_TARGET).toInt()
        val scale = target.toDouble() / maxAbs.toDouble()
        for (i in centered.indices) {
            val v = (centered[i].toInt() * scale).toInt()
            centered[i] = v.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return centered
    }

    private fun findPreambleEnd(
        samples: ShortArray,
        sampleRate: Int,
        candidates: IntArray
    ): Int? {
        val toneSamples = msToSamples(PREAMBLE_TONE_MS, sampleRate)
        val gapSamples = msToSamples(PREAMBLE_GAP_MS, sampleRate)
        val window = toneSamples * 2 + gapSamples
        val step = msToSamples(PREAMBLE_SCAN_STEP_MS, sampleRate).coerceAtLeast(1)

        var start = 0
        while (start + window <= samples.size) {
            val f1 = dominantFrequency(samples, start, toneSamples, sampleRate, candidates)
            if (abs(f1 - PREAMBLE_LOW_HZ) <= PREAMBLE_TOLERANCE_HZ) {
                val f2 = dominantFrequency(
                    samples,
                    start + toneSamples,
                    toneSamples,
                    sampleRate,
                    candidates
                )
                if (abs(f2 - PREAMBLE_HIGH_HZ) <= PREAMBLE_TOLERANCE_HZ) {
                    return start + window
                }
            }
            start += step
        }
        return null
    }

    private data class ParsedWav(
        val sampleRate: Int,
        val samples: ShortArray
    )

    private fun parseWavPcm16Mono(file: File): ParsedWav? {
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (bytes.size < 44) return null
        if (!bytes.startsWithAscii("RIFF", 0) || !bytes.startsWithAscii("WAVE", 8)) return null

        var offset = 12
        var sampleRate = DEFAULT_SAMPLE_RATE
        var channels = 1
        var bitsPerSample = 16
        var dataOffset = -1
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
        val out = ShortArray(sampleCount)
        var idx = 0
        var p = dataOffset
        while (idx < sampleCount && p + 1 < bytes.size) {
            out[idx] = bytes.readShortLe(p)
            idx++
            p += 2
        }
        return ParsedWav(sampleRate = sampleRate, samples = out.copyOf(idx))
    }

    private fun msToSamples(ms: Int, sampleRate: Int): Int {
        return (ms * sampleRate) / 1000
    }

    private fun appendTone(
        out: ByteArrayOutputStream,
        frequencyHz: Int,
        durationMs: Int,
        sampleRate: Int
    ): Int {
        val sampleCount = (durationMs * sampleRate) / 1000
        val amplitude = (Short.MAX_VALUE * 0.55).toInt()
        val attack = (sampleCount * 0.08).toInt().coerceAtLeast(1)
        val release = attack

        for (i in 0 until sampleCount) {
            val env = when {
                i < attack -> i.toDouble() / attack.toDouble()
                i > sampleCount - release -> (sampleCount - i).toDouble() / release.toDouble()
                else -> 1.0
            }.coerceIn(0.0, 1.0)

            val angle = (2.0 * PI * frequencyHz * i) / sampleRate
            val sample = (sin(angle) * amplitude * env).toInt().toShort()
            writeShortLe(out, sample)
        }
        return sampleCount
    }

    private fun appendGap(out: ByteArrayOutputStream, durationMs: Int, sampleRate: Int): Int {
        val sampleCount = (durationMs * sampleRate) / 1000
        repeat(sampleCount) {
            writeShortLe(out, 0)
        }
        return sampleCount
    }

    private fun writeWav(file: File, pcmData: ByteArray, sampleRate: Int) {
        val channels = 1
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = channels * (bitsPerSample / 8)
        val subchunk2Size = pcmData.size
        val chunkSize = 36 + subchunk2Size

        FileOutputStream(file).use { fos ->
            fos.write("RIFF".toByteArray(Charsets.US_ASCII))
            writeIntLe(fos, chunkSize)
            fos.write("WAVE".toByteArray(Charsets.US_ASCII))

            fos.write("fmt ".toByteArray(Charsets.US_ASCII))
            writeIntLe(fos, 16) // PCM fmt chunk size
            writeShortLe(fos, 1) // PCM
            writeShortLe(fos, channels.toShort())
            writeIntLe(fos, sampleRate)
            writeIntLe(fos, byteRate)
            writeShortLe(fos, blockAlign.toShort())
            writeShortLe(fos, bitsPerSample.toShort())

            fos.write("data".toByteArray(Charsets.US_ASCII))
            writeIntLe(fos, subchunk2Size)
            fos.write(pcmData)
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

    private fun writeShortLe(out: ByteArrayOutputStream, value: Short) {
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
