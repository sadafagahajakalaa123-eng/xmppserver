package com.example.xmppserver.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sqrt

data class MicSpectrumFrame(
    val bars: FloatArray,
    val rms: Float,
    val peak: Float,
    val active: Boolean
) {
    companion object {
        const val DEFAULT_BAR_COUNT = 24
        val EMPTY = MicSpectrumFrame(
            bars = FloatArray(DEFAULT_BAR_COUNT),
            rms = 0f,
            peak = 0f,
            active = false
        )
    }
}

class MicSignalAnalyzer(
    private val sampleRate: Int,
    private val barCount: Int = MicSpectrumFrame.DEFAULT_BAR_COUNT,
    private val minHz: Double = 900.0,
    private val maxHz: Double = 3_900.0,
    private val windowSize: Int = 1_024,
    updateIntervalMs: Int = 70
) {
    private val ringBuffer = FloatArray(windowSize)
    private val analysisWindow = FloatArray(windowSize)
    private val windowEnvelope = FloatArray(windowSize) { index ->
        (0.5 - 0.5 * cos((2.0 * PI * index) / (windowSize - 1).coerceAtLeast(1))).toFloat()
    }
    private val barCoefficients = DoubleArray(barCount) { index ->
        val t = if (barCount <= 1) 0.0 else index / (barCount - 1.0)
        val frequency = minHz + ((maxHz - minHz) * t)
        goertzelCoeff(frequency)
    }
    private val smoothedBars = FloatArray(barCount)
    private val hopSamples = AudioSignalProtocol.msToSamples(updateIntervalMs, sampleRate)
        .coerceAtLeast(windowSize / 4)

    private var writeIndex = 0
    private var bufferedSamples = 0
    private var samplesSinceLastFrame = 0

    fun offer(samples: ShortArray, count: Int = samples.size): MicSpectrumFrame? {
        val boundedCount = count.coerceIn(0, samples.size)
        if (boundedCount == 0) return null

        for (index in 0 until boundedCount) {
            ringBuffer[writeIndex] = samples[index] / Short.MAX_VALUE.toFloat()
            writeIndex = (writeIndex + 1) % windowSize
            if (bufferedSamples < windowSize) {
                bufferedSamples++
            }
        }

        samplesSinceLastFrame += boundedCount
        if (bufferedSamples < windowSize || samplesSinceLastFrame < hopSamples) return null
        samplesSinceLastFrame %= hopSamples

        copyLatestWindow()

        var rmsSum = 0.0
        var peak = 0f
        for (index in analysisWindow.indices) {
            val windowed = analysisWindow[index] * windowEnvelope[index]
            analysisWindow[index] = windowed
            rmsSum += windowed * windowed
            peak = max(peak, abs(windowed))
        }
        val rms = sqrt(rmsSum / windowSize).toFloat()

        val powers = DoubleArray(barCount)
        var maxPower = 1e-9
        for (index in powers.indices) {
            val power = goertzelPower(barCoefficients[index])
            powers[index] = power
            if (power > maxPower) {
                maxPower = power
            }
        }

        val signalGate = ((rms - 0.004f) / 0.06f).coerceIn(0f, 1f)
        val bars = FloatArray(barCount)
        for (index in bars.indices) {
            val relative = sqrt((powers[index] / maxPower).coerceAtLeast(0.0)).toFloat()
            val target = (relative * signalGate).coerceIn(0f, 1f)
            smoothedBars[index] = max(target, smoothedBars[index] * if (signalGate > 0.08f) 0.78f else 0.62f)
            bars[index] = smoothedBars[index]
        }

        return MicSpectrumFrame(
            bars = bars,
            rms = rms,
            peak = peak,
            active = signalGate > 0.05f || peak > 0.04f
        )
    }

    fun reset(): MicSpectrumFrame {
        writeIndex = 0
        bufferedSamples = 0
        samplesSinceLastFrame = 0
        smoothedBars.fill(0f)
        ringBuffer.fill(0f)
        analysisWindow.fill(0f)
        return MicSpectrumFrame.EMPTY
    }

    private fun copyLatestWindow() {
        var sourceIndex = writeIndex
        for (index in analysisWindow.indices) {
            analysisWindow[index] = ringBuffer[sourceIndex]
            sourceIndex++
            if (sourceIndex == windowSize) {
                sourceIndex = 0
            }
        }
    }

    private fun goertzelPower(coeff: Double): Double {
        var sPrev = 0.0
        var sPrev2 = 0.0
        for (value in analysisWindow) {
            val s = value + coeff * sPrev - sPrev2
            sPrev2 = sPrev
            sPrev = s
        }
        return sPrev2 * sPrev2 + sPrev * sPrev - coeff * sPrev * sPrev2
    }

    private fun goertzelCoeff(targetHz: Double): Double {
        val omega = (2.0 * PI * targetHz) / sampleRate.toDouble()
        return 2.0 * cos(omega)
    }
}
