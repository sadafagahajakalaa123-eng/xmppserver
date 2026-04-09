package com.example.xmppserver.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import kotlin.math.min

class AudioSignalCodecTest {

    @Test
    fun roundTripsEncodedPayload() {
        val payload = """{"v":1,"s":"alice","r":"bob","b":"hello from test"}"""

        val pcm = AudioSignalEncoder().encode(payload)
        val decoded = AudioSignalDecoder().decodePcm16Mono(pcm)

        assertEquals(payload, decoded)
    }

    @Test
    fun roundTripsWithInvertedPolarity() {
        val payload = """{"v":1,"s":"alice","r":"bob","b":"inverted"}"""

        val pcm = AudioSignalEncoder().encode(payload)
        val inverted = ShortArray(pcm.size) { index -> (-pcm[index].toInt()).toShort() }
        val decoded = AudioSignalDecoder().decodePcm16Mono(inverted)

        assertEquals(payload, decoded)
    }

    @Test
    fun roundTripsWithHeavilyClippedWaveform() {
        val payload = """{"v":1,"s":"alice","r":"bob","b":"clipped"}"""

        val pcm = AudioSignalEncoder().encode(payload)
        val clippedLimit = (Short.MAX_VALUE * 0.18f).toInt()
        val clipped = ShortArray(pcm.size) { index ->
            pcm[index].toInt().coerceIn(-clippedLimit, clippedLimit).toShort()
        }
        val decoded = AudioSignalDecoder().decodePcm16Mono(clipped)

        assertEquals(payload, decoded)
    }

    @Test
    fun validatesFrameUsingExplicitFrameSize() {
        val payload = "codec-test".toByteArray(Charsets.UTF_8)
        val frame = AudioSignalProtocol.buildFrame(payload)

        val validated = AudioSignalProtocol.validateFrame(frame, frame.size)

        assertNotNull(validated)
        assertArrayEquals(payload, validated)
    }

    @Test
    fun decodesContinuousChunkedStream() {
        val firstPayload = """{"v":1,"s":"alice","r":"bob","b":"first"}"""
        val secondPayload = """{"v":1,"s":"alice","r":"bob","b":"second"}"""
        val encoder = AudioSignalEncoder()
        val debugEvents = mutableListOf<String>()
        val decoder = AudioSignalDecoder(onDebugEvent = debugEvents::add)

        val first = encoder.encode(firstPayload)
        val second = encoder.encode(secondPayload)
        val gap = ShortArray(AudioSignalProtocol.msToSamples(120))
        val tail = ShortArray(AudioSignalProtocol.msToSamples(120))
        val stream = concat(first, gap, second, tail)

        val results = mutableListOf<String>()
        var offset = 0
        while (offset < stream.size) {
            val chunkSize = min(257, stream.size - offset)
            val chunk = stream.copyOfRange(offset, offset + chunkSize)
            results += decoder.offerPcm16(chunk)
            offset += chunkSize
        }

        assertEquals(debugEvents.joinToString(" | "), listOf(firstPayload, secondPayload), results)
    }

    @Test
    fun decodesWhenWakeStartsMidRunningStream() {
        val payload = """{"v":1,"s":"alice","r":"bob","b":"offset"}"""
        val encoder = AudioSignalEncoder()
        val debugEvents = mutableListOf<String>()
        val decoder = AudioSignalDecoder(onDebugEvent = debugEvents::add)

        val prefixSilence = ShortArray(AudioSignalProtocol.msToSamples(18))
        val suffixSilence = ShortArray(AudioSignalProtocol.msToSamples(140))
        val stream = concat(prefixSilence, encoder.encode(payload), suffixSilence)

        val results = mutableListOf<String>()
        var offset = 0
        while (offset < stream.size) {
            val chunkSize = min(173, stream.size - offset)
            val chunk = stream.copyOfRange(offset, offset + chunkSize)
            results += decoder.offerPcm16(chunk)
            offset += chunkSize
        }

        assertEquals(debugEvents.joinToString(" | "), listOf(payload), results)
    }

    @Test
    fun emitsDebugEventsForDecodeStages() {
        val debugEvents = mutableListOf<String>()
        val payload = """{"v":1,"s":"alice","r":"bob","b":"debug"}"""
        val pcm = AudioSignalEncoder().encode(payload)
        val decoder = AudioSignalDecoder(onDebugEvent = debugEvents::add)

        val decoded = decoder.decodePcm16Mono(pcm)

        assertEquals(payload, decoded)
        assertTrue(debugEvents.any { it.startsWith("Wake detected") })
        assertTrue(debugEvents.any { it.startsWith("Sync locked") })
        assertTrue(debugEvents.any { it.startsWith("Frame decoded") })
        assertTrue(debugEvents.any { it.startsWith("EOT") })
    }

    @Test
    fun decodesTailWithoutNeedingSecondPlayback() {
        val payload = """{"v":1,"s":"alice","r":"bob","b":"tail"}"""
        val encoder = AudioSignalEncoder()
        val debugEvents = mutableListOf<String>()
        val decoder = AudioSignalDecoder(onDebugEvent = debugEvents::add)

        val full = encoder.encode(payload)
        val missingTailSamples = AudioSignalProtocol.msToSamples(70)
        val truncated = full.copyOf(full.size - missingTailSamples)

        val results = mutableListOf<String>()
        var offset = 0
        while (offset < truncated.size) {
            val chunkSize = min(211, truncated.size - offset)
            val chunk = truncated.copyOfRange(offset, offset + chunkSize)
            results += decoder.offerPcm16(chunk)
            offset += chunkSize
        }

        assertEquals(debugEvents.joinToString(" | "), listOf(payload), results)
        assertTrue(debugEvents.any { it.startsWith("EOT") })
    }

    private fun concat(vararg chunks: ShortArray): ShortArray {
        val totalSize = chunks.sumOf { it.size }
        val result = ShortArray(totalSize)
        var offset = 0
        for (chunk in chunks) {
            System.arraycopy(chunk, 0, result, offset, chunk.size)
            offset += chunk.size
        }
        return result
    }
}
