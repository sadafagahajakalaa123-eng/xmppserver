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
        private const val AMPLITUDE = (Short.MAX_VALUE * 0.58).toInt()
    }

    // --- ذاكرة التخزين المؤقت (Cache / LUTs) ---
    // سنقوم بتخزين الموجات الجاهزة هنا لتجنب حسابها في كل مرة
    private val wakeTone: ShortArray
    private val syncChirp: ShortArray
    private val eotTone: ShortArray
    private val symbolTones: Array<ShortArray> // مصفوفة تحمل 16 نغمة تمثل الـ 16 Hex Nibbles

    // عدد العينات المحسوب مسبقاً
    private val wakeSamples: Int
    private val syncSamples: Int
    private val syncGuardSamples: Int
    private val symbolSamples: Int
    private val eotSamples: Int
    private val trailingSilenceSamples: Int

    init {
        // 1. حساب عدد العينات لكل جزء مرة واحدة فقط
        wakeSamples = AudioSignalProtocol.msToSamples(AudioSignalProtocol.WAKE_MS, sampleRate)
        syncSamples = AudioSignalProtocol.msToSamples(AudioSignalProtocol.SYNC_MS, sampleRate)
        syncGuardSamples = AudioSignalProtocol.msToSamples(AudioSignalProtocol.SYNC_GUARD_MS, sampleRate)
        symbolSamples = AudioSignalProtocol.msToSamples(AudioSignalProtocol.SYMBOL_MS, sampleRate)
        eotSamples = AudioSignalProtocol.msToSamples(AudioSignalProtocol.EOT_MS, sampleRate)
        trailingSilenceSamples = AudioSignalProtocol.msToSamples(TRAILING_SILENCE_MS, sampleRate)

        // 2. التوليد المسبق للموجات (العملية الحسابية الثقيلة تتم هنا مرة واحدة فقط)
        wakeTone = generateTone(wakeSamples, AudioSignalProtocol.WAKE_FREQ_HZ)
        syncChirp = generateChirp(syncSamples, AudioSignalProtocol.SYNC_START_HZ, AudioSignalProtocol.SYNC_END_HZ)
        eotTone = generateTone(eotSamples, AudioSignalProtocol.EOT_FREQ_HZ)

        // توليد الـ 16 نغمة الممكنة للبيانات
        symbolTones = Array(16) { nibble ->
            generateTone(symbolSamples, AudioSignalProtocol.SYMBOL_FREQS_HZ[nibble])
        }
    }

    fun encode(text: String): ShortArray {
        require(text.isNotEmpty()) { "Text cannot be empty" }
        return encodeBytes(text.toByteArray(Charsets.UTF_8))
    }

    fun encodeBytes(payload: ByteArray): ShortArray {
        val frame = AudioSignalProtocol.buildFrame(payload)

        // حساب الطول الإجمالي للمصفوفة النهائية
        val totalSamples = wakeSamples + syncSamples + syncGuardSamples + eotSamples + trailingSilenceSamples +
                (frame.size * 2 * symbolSamples)

        val pcm = ShortArray(totalSamples)
        var cursor = 0

        // استخدام System.arraycopy لنقل البيانات بسرعة فائقة في الذاكرة بدلاً من حلقات for

        // 1. Wake
        System.arraycopy(wakeTone, 0, pcm, cursor, wakeSamples)
        cursor += wakeSamples

        // 2. Sync Chirp
        System.arraycopy(syncChirp, 0, pcm, cursor, syncSamples)
        cursor += syncSamples

        // 3. Sync Guard (الصمت)
        // المصفوفة pcm تهيأ أوتوماتيكياً بـ 0، لذا كل ما علينا هو تحريك المؤشر للأمام لتخطي هذه الفترة
        cursor += syncGuardSamples

        // 4. Data Frame
        for (byte in frame) {
            val b = byte.toInt()

            // High Nibble
            val high = (b ushr 4) and 0x0F
            System.arraycopy(symbolTones[high], 0, pcm, cursor, symbolSamples)
            cursor += symbolSamples

            // Low Nibble
            val low = b and 0x0F
            System.arraycopy(symbolTones[low], 0, pcm, cursor, symbolSamples)
            cursor += symbolSamples
        }

        // 5. EOT
        System.arraycopy(eotTone, 0, pcm, cursor, eotSamples)
        cursor += eotSamples

        // 6. Trailing Silence
        // المؤشر يتحرك، والقيم مسبقاً صفر
        cursor += trailingSilenceSamples

        return pcm
    }

    // --- دوال التوليد (Generator Functions) ---
    // هذه الدوال تعمل فقط عند بدء تشغيل الكلاس، لذا تم تحسين بنيتها لتقليل استهلاك الـ CPU

    private fun generateTone(sampleCount: Int, frequencyHz: Double): ShortArray {
        val buffer = ShortArray(sampleCount)
        val edgeSamples = (sampleCount * 0.08).toInt().coerceAtLeast(1)
        val angularStep = (2.0 * PI * frequencyHz) / sampleRate.toDouble()

        // تم فصل الـ when loop إلى 3 حلقات منفصلة لتسريع أداء المعالج (Loop Unrolling)

        // Attack (Fade-in)
        for (i in 0 until edgeSamples) {
            val envelope = i.toDouble() / edgeSamples
            val angle = angularStep * i
            buffer[i] = (sin(angle) * AMPLITUDE * envelope).toInt().toShort()
        }

        // Sustain (Full volume)
        for (i in edgeSamples until sampleCount - edgeSamples) {
            val angle = angularStep * i
            buffer[i] = (sin(angle) * AMPLITUDE).toInt().toShort()
        }

        // Release (Fade-out)
        for (i in sampleCount - edgeSamples until sampleCount) {
            val envelope = (sampleCount - i).toDouble() / edgeSamples
            val angle = angularStep * i
            buffer[i] = (sin(angle) * AMPLITUDE * envelope).toInt().toShort()
        }

        return buffer
    }

    private fun generateChirp(sampleCount: Int, startHz: Double, endHz: Double): ShortArray {
        val buffer = ShortArray(sampleCount)
        val durationSeconds = sampleCount / sampleRate.toDouble()
        val sweepRate = (endHz - startHz) / durationSeconds.coerceAtLeast(1e-6)

        for (i in 0 until sampleCount) {
            val t = i / sampleRate.toDouble()
            val phase = 2.0 * PI * (startHz * t + 0.5 * sweepRate * t * t)
            val envelope = 0.5 - 0.5 * cos((2.0 * PI * i) / (sampleCount - 1).coerceAtLeast(1))
            buffer[i] = (sin(phase) * AMPLITUDE * envelope).toInt().toShort()
        }

        return buffer
    }
}