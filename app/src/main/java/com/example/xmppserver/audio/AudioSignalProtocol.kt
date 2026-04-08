package com.example.xmppserver.audio

internal object AudioSignalProtocol {
    const val SAMPLE_RATE = 44_100
    const val BITS_PER_SYMBOL = 4
    const val SYMBOL_MS = 10
    const val WAKE_FREQ_HZ = 3_000.0
    const val WAKE_MS = 50
    const val SYNC_MS = 10
    const val SYNC_START_HZ = 2_200.0
    const val SYNC_END_HZ = 2_800.0
    const val SYNC_GUARD_MS = 5
    const val EOT_FREQ_HZ = 1_000.0
    const val EOT_MS = 30
    const val BANDPASS_LOW_HZ = 1_200.0
    const val BANDPASS_HIGH_HZ = 3_800.0
    const val MAX_PAYLOAD_BYTES = 4_096
    const val FRAME_MAGIC_0 = 0x41
    const val FRAME_MAGIC_1 = 0x58
    const val FRAME_VERSION = 0x01
    const val FRAME_HEADER_SIZE = 5
    const val FRAME_CRC_SIZE = 2
    const val MAX_FRAME_BYTES = FRAME_HEADER_SIZE + MAX_PAYLOAD_BYTES + FRAME_CRC_SIZE

    val SYMBOL_FREQS_HZ = doubleArrayOf(
        1320.0, 1450.0, 1580.0, 1710.0,
        1840.0, 1970.0, 2100.0, 2230.0,
        2360.0, 2490.0, 2620.0, 2750.0,
        3180.0, 3310.0, 3440.0, 3570.0
    )

    fun msToSamples(ms: Int, sampleRate: Int = SAMPLE_RATE): Int {
        return ((ms / 1000.0) * sampleRate).toInt().coerceAtLeast(1)
    }

    fun buildFrame(payload: ByteArray): ByteArray {
        require(payload.isNotEmpty()) { "Payload cannot be empty" }
        require(payload.size <= MAX_PAYLOAD_BYTES) { "Payload too large" }
        val frame = ByteArray(FRAME_HEADER_SIZE + payload.size + FRAME_CRC_SIZE)
        frame[0] = FRAME_MAGIC_0.toByte()
        frame[1] = FRAME_MAGIC_1.toByte()
        frame[2] = FRAME_VERSION.toByte()
        frame[3] = ((payload.size ushr 8) and 0xFF).toByte()
        frame[4] = (payload.size and 0xFF).toByte()
        System.arraycopy(payload, 0, frame, FRAME_HEADER_SIZE, payload.size)
        val crc = crc16(frame, 0, FRAME_HEADER_SIZE + payload.size)
        val crcOffset = FRAME_HEADER_SIZE + payload.size
        frame[crcOffset] = ((crc ushr 8) and 0xFF).toByte()
        frame[crcOffset + 1] = (crc and 0xFF).toByte()
        return frame
    }

    fun validateFrame(frame: ByteArray): ByteArray? {
        return validateFrame(frame, frame.size)
    }

    fun validateFrame(frame: ByteArray, frameSize: Int): ByteArray? {
        if (frameSize < FRAME_HEADER_SIZE + FRAME_CRC_SIZE) return null
        if ((frame[0].toInt() and 0xFF) != FRAME_MAGIC_0) return null
        if ((frame[1].toInt() and 0xFF) != FRAME_MAGIC_1) return null
        if ((frame[2].toInt() and 0xFF) != FRAME_VERSION) return null
        val payloadLength = ((frame[3].toInt() and 0xFF) shl 8) or
            (frame[4].toInt() and 0xFF)
        if (payloadLength <= 0 || payloadLength > MAX_PAYLOAD_BYTES) return null
        val expectedSize = FRAME_HEADER_SIZE + payloadLength + FRAME_CRC_SIZE
        if (frameSize != expectedSize) return null
        val expectedCrc = ((frame[expectedSize - 2].toInt() and 0xFF) shl 8) or
            (frame[expectedSize - 1].toInt() and 0xFF)
        val actualCrc = crc16(frame, 0, expectedSize - FRAME_CRC_SIZE)
        if (expectedCrc != actualCrc) return null
        return frame.copyOfRange(FRAME_HEADER_SIZE, expectedSize - FRAME_CRC_SIZE)
    }

    fun crc16(bytes: ByteArray, offset: Int, length: Int): Int {
        var crc = 0xFFFF
        val end = (offset + length).coerceAtMost(bytes.size)
        for (index in offset until end) {
            crc = crc xor ((bytes[index].toInt() and 0xFF) shl 8)
            repeat(8) {
                crc = if ((crc and 0x8000) != 0) {
                    (crc shl 1) xor 0x1021
                } else {
                    crc shl 1
                }
                crc = crc and 0xFFFF
            }
        }
        return crc and 0xFFFF
    }
}
