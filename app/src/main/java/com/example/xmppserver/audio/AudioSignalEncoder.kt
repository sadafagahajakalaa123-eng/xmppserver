package com.example.xmppserver.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class AudioSignalEncoder(
    private val sampleRate: Int = AudioSignalProtocol.SAMPLE_RATE
) {

    companion object {
        const val DEFAULT_SAMPLE_RATE: Int = AudioSignalProtocol.SAMPLE_RATE
        private const val TRAILING_SILENCE_MS = 100
    }

    fun encode(text: String): ShortArray {
        require(text.isNotEmpty()) { "Text cannot be empty" }
        return encodeBytes(text.toByteArray(Charsets.UTF_8))
    }

    fun encodeBytes(payload: ByteArray): ShortArray {
        val frame = AudioSignalProtocol.buildFrame(payload)
        val wakeSamples = AudioSignalProtocol.msToSamples(AudioSignalProtocol.WAKE_MS, sampleRate)
        val syncSamples = AudioSignalProtocol.msToSamples(AudioSignalProtocol.SYNC_MS, sampleRate)
        val syncGuardSamples = AudioSignalProtocol.msToSamples(AudioSignalProtocol.SYNC_GUARD_MS, sampleRate)
        val symbolSamples = AudioSignalProtocol.msToSamples(AudioSignalProtocol.SYMBOL_MS, sampleRate)
        val eotSamples = AudioSignalProtocol.msToSamples(AudioSignalProtocol.EOT_MS, sampleRate)
        val trailingSilenceSamples = AudioSignalProtocol.msToSamples(TRAILING_SILENCE_MS, sampleRate)
        val totalSamples = wakeSamples + syncSamples + syncGuardSamples + eotSamples + trailingSilenceSamples +
            (frame.size * 2 * symbolSamples)
        val pcm = ShortArray(totalSamples)

        var cursor = 0
        cursor = appendTone(
            destination = pcm,
            startIndex = cursor,
            sampleCount = wakeSamples,
            frequencyHz = AudioSignalProtocol.WAKE_FREQ_HZ
        )
        cursor = appendChirp(
            destination = pcm,
            startIndex = cursor,
            sampleCount = syncSamples,
            startHz = AudioSignalProtocol.SYNC_START_HZ,
            endHz = AudioSignalProtocol.SYNC_END_HZ
        )
        cursor = appendSilence(
            destination = pcm,
            startIndex = cursor,
            sampleCount = syncGuardSamples
        )

        for (byte in frame) {
            cursor = appendNibble(
                destination = pcm,
                startIndex = cursor,
                sampleCount = symbolSamples,
                nibble = (byte.toInt() ushr 4) and 0x0F
            )
            cursor = appendNibble(
                destination = pcm,
                startIndex = cursor,
                sampleCount = symbolSamples,
                nibble = byte.toInt() and 0x0F
            )
        }

        cursor = appendTone(
            destination = pcm,
            startIndex = cursor,
            sampleCount = eotSamples,
            frequencyHz = AudioSignalProtocol.EOT_FREQ_HZ
        )
        cursor = appendSilence(
            destination = pcm,
            startIndex = cursor,
            sampleCount = trailingSilenceSamples
        )
        return if (cursor == pcm.size) pcm else pcm.copyOf(cursor)
    }

    private fun appendNibble(
        destination: ShortArray,
        startIndex: Int,
        sampleCount: Int,
        nibble: Int
    ): Int {
        return appendTone(
            destination = destination,
            startIndex = startIndex,
            sampleCount = sampleCount,
            frequencyHz = AudioSignalProtocol.SYMBOL_FREQS_HZ[nibble]
        )
    }

    private fun appendTone(
        destination: ShortArray,
        startIndex: Int,
        sampleCount: Int,
        frequencyHz: Double
    ): Int {
        val amplitude = (Short.MAX_VALUE * 0.58).toInt()
        val edgeSamples = (sampleCount * 0.08).toInt().coerceAtLeast(1)
        val angularStep = (2.0 * PI * frequencyHz) / sampleRate.toDouble()
        for (i in 0 until sampleCount) {
            val envelope = when {
                i < edgeSamples -> i.toDouble() / edgeSamples.toDouble()
                i >= sampleCount - edgeSamples -> (sampleCount - i).toDouble() / edgeSamples.toDouble()
                else -> 1.0
            }.coerceIn(0.0, 1.0)
            val angle = angularStep * i
            destination[startIndex + i] = (sin(angle) * amplitude * envelope).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
        return startIndex + sampleCount
    }

    private fun appendChirp(
        destination: ShortArray,
        startIndex: Int,
        sampleCount: Int,
        startHz: Double,
        endHz: Double
    ): Int {
        val amplitude = (Short.MAX_VALUE * 0.58).toInt()
        val durationSeconds = sampleCount / sampleRate.toDouble()
        val sweepRate = (endHz - startHz) / durationSeconds.coerceAtLeast(1e-6)
        for (i in 0 until sampleCount) {
            val t = i / sampleRate.toDouble()
            val phase = 2.0 * PI * (startHz * t + 0.5 * sweepRate * t * t)
            val envelope = 0.5 - 0.5 * cos((2.0 * PI * i) / (sampleCount - 1).coerceAtLeast(1))
            destination[startIndex + i] = (sin(phase) * amplitude * envelope).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
        return startIndex + sampleCount
    }

    private fun appendSilence(
        destination: ShortArray,
        startIndex: Int,
        sampleCount: Int
    ): Int {
        for (i in 0 until sampleCount) {
            destination[startIndex + i] = 0
        }
        return startIndex + sampleCount
    }
}
