package com.example.xmppserver.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class AudioSignalCodecTest {

    @Test
    fun roundTripsEncodedPayload() {
        val payload = """{"v":1,"s":"alice","r":"bob","b":"hello from test"}"""

        val pcm = AudioSignalEncoder().encode(payload)
        val decoded = AudioSignalDecoder().decodePcm16Mono(pcm)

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
}
