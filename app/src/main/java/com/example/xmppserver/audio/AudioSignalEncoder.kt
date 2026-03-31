package com.example.xmppserver.audio

import kotlin.math.PI
import kotlin.math.sin

class AudioSignalEncoder(
    private val sampleRate: Int = AudioSignalProtocol.SAMPLE_RATE
) {

    companion object {
        const val DEFAULT_SAMPLE_RATE: Int = AudioSignalProtocol.SAMPLE_RATE
    }

    fun encode(text: String): ShortArray {
        require(text.isNotEmpty()) { "Text cannot be empty" }
        return encodeBytes(text.toByteArray(Charsets.UTF_8))
    }

    fun encodeBytes(payload: ByteArray): ShortArray {
        val frame = AudioSignalProtocol.buildFrame(payload)
        val pcm = ArrayList<Short>(
            AudioSignalProtocol.msToSamples(
                AudioSignalProtocol.WAKE_MS +
                    AudioSignalProtocol.SYNC_MS +
                    AudioSignalProtocol.EOT_MS +
                    frame.size * 2 * AudioSignalProtocol.SYMBOL_MS,
                sampleRate
            )
        )

        appendTone(
            destination = pcm,
            frequencyHz = AudioSignalProtocol.WAKE_FREQ_HZ,
            durationMs = AudioSignalProtocol.WAKE_MS
        )
        appendChirp(
            destination = pcm,
            startHz = AudioSignalProtocol.SYNC_START_HZ,
            endHz = AudioSignalProtocol.SYNC_END_HZ,
            durationMs = AudioSignalProtocol.SYNC_MS
        )

        frame.forEach { byte ->
            appendNibble(destination = pcm, nibble = (byte.toInt() ushr 4) and 0x0F)
            appendNibble(destination = pcm, nibble = byte.toInt() and 0x0F)
        }

        appendTone(
            destination = pcm,
            frequencyHz = AudioSignalProtocol.EOT_FREQ_HZ,
            durationMs = AudioSignalProtocol.EOT_MS
        )

        val out = ShortArray(pcm.size)
        pcm.forEachIndexed { index, sample -> out[index] = sample }
        return out
    }

    private fun appendNibble(destination: MutableList<Short>, nibble: Int) {
        appendTone(
            destination = destination,
            frequencyHz = AudioSignalProtocol.SYMBOL_FREQS_HZ[nibble],
            durationMs = AudioSignalProtocol.SYMBOL_MS
        )
    }

    private fun appendTone(
        destination: MutableList<Short>,
        frequencyHz: Double,
        durationMs: Int
    ) {
        val sampleCount = AudioSignalProtocol.msToSamples(durationMs, sampleRate)
        val amplitude = (Short.MAX_VALUE * 0.58).toInt()
        val edgeSamples = (sampleCount * 0.08).toInt().coerceAtLeast(1)
        for (i in 0 until sampleCount) {
            val envelope = when {
                i < edgeSamples -> i.toDouble() / edgeSamples.toDouble()
                i >= sampleCount - edgeSamples -> (sampleCount - i).toDouble() / edgeSamples.toDouble()
                else -> 1.0
            }.coerceIn(0.0, 1.0)
            val angle = (2.0 * PI * frequencyHz * i) / sampleRate.toDouble()
            destination += (sin(angle) * amplitude * envelope).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
    }

    private fun appendChirp(
        destination: MutableList<Short>,
        startHz: Double,
        endHz: Double,
        durationMs: Int
    ) {
        val sampleCount = AudioSignalProtocol.msToSamples(durationMs, sampleRate)
        val amplitude = (Short.MAX_VALUE * 0.58).toInt()
        val durationSeconds = sampleCount / sampleRate.toDouble()
        val sweepRate = (endHz - startHz) / durationSeconds.coerceAtLeast(1e-6)
        for (i in 0 until sampleCount) {
            val t = i / sampleRate.toDouble()
            val phase = 2.0 * PI * (startHz * t + 0.5 * sweepRate * t * t)
            val envelope = 0.5 - 0.5 * kotlin.math.cos((2.0 * PI * i) / (sampleCount - 1).coerceAtLeast(1))
            destination += (sin(phase) * amplitude * envelope).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
    }
}
