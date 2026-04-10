package com.example.xmppserver.audio

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class AudioSignalDecoder(
    private val sampleRate: Int = AudioSignalProtocol.SAMPLE_RATE,
    private val onDebugEvent: ((String) -> Unit)? = null
) {

    companion object {
        const val DEFAULT_SAMPLE_RATE: Int = AudioSignalProtocol.SAMPLE_RATE
        private const val MIN_SIGNAL_ENERGY = 1e-7
        private const val WAKE_THRESHOLD = 0.16
        private const val WAKE_HALF_THRESHOLD = 0.11
        private const val EOT_THRESHOLD = 0.11
        private const val SYMBOL_THRESHOLD = 0.10
        private const val SYMBOL_SEPARATION_RATIO = 1.12
        private const val MIN_ADAPTIVE_SYMBOL_THRESHOLD = 0.075
        private const val MIN_ADAPTIVE_SYMBOL_RATIO = 1.06
        private const val ADAPTIVE_SYMBOL_SCORE_ALPHA = 0.12
        private const val ADAPTIVE_SYMBOL_RATIO_ALPHA = 0.12
        private const val ADAPTIVE_SYMBOL_SCORE_FACTOR = 0.42
        private const val ADAPTIVE_SYMBOL_RATIO_FACTOR = 0.95
        private const val ADAPTIVE_SYMBOL_LOG_SCORE_DELTA = 0.004
        private const val ADAPTIVE_SYMBOL_LOG_RATIO_DELTA = 0.008
        private const val SYNC_WAIT_THRESHOLD = 0.19
        private const val SYNC_THRESHOLD = 0.22
        private const val MAX_SYNC_WAIT_EXTENSIONS = 2
        private const val RECORD_BUFFER_CHUNKS = 4
    }

    private enum class State {
        SEARCH_WAKE,
        SEARCH_SYNC,
        READ_FRAME,
        WAIT_EOT
    }

    private data class SymbolDetection(
        val value: Int,
        val nextCursor: Int
    )

    private data class ByteDetection(
        val value: Int,
        val nextCursor: Int
    )

    private data class SyncCandidate(
        val cursor: Int,
        val correlation: Double
    )

    private data class SymbolWindowScores(
        val bestValue: Int,
        val bestScore: Double,
        val secondScore: Double
    )

    private data class SymbolTimingCandidate(
        val offset: Int,
        val value: Int,
        val bestScore: Double,
        val secondScore: Double,
        val nextCursor: Int
    )

    private val wakeSamples = AudioSignalProtocol.msToSamples(AudioSignalProtocol.WAKE_MS, sampleRate)
    private val wakeHalfSamples = (wakeSamples / 2).coerceAtLeast(1)
    private val syncSamples = AudioSignalProtocol.msToSamples(AudioSignalProtocol.SYNC_MS, sampleRate)
    private val symbolSamples = AudioSignalProtocol.msToSamples(AudioSignalProtocol.SYMBOL_MS, sampleRate)
    private val eotSamples = AudioSignalProtocol.msToSamples(AudioSignalProtocol.EOT_MS, sampleRate)
    private val searchHopSamples = (symbolSamples / 4).coerceAtLeast(1)
    private val syncSearchStepSamples = (symbolSamples / 8).coerceAtLeast(1)
    private val footerSearchStepSamples = (symbolSamples / 8).coerceAtLeast(1)
    private val syncSearchPaddingSamples = maxOf(syncSamples * 8, symbolSamples * 4)
    private val footerSearchPaddingSamples = maxOf(eotSamples * 8, symbolSamples * 8)
    private val wakeToSyncBacktrackSamples = wakeSamples
    private val frameStartBacktrackSamples = (symbolSamples / 2).coerceAtLeast(1)
    private val frameStartSearchSamples = maxOf(symbolSamples * 4, syncSamples * 2)
    private val frameStartSearchStepSamples = (symbolSamples / 16).coerceAtLeast(1)
    private val frameHeaderProbeSamples = frameStartSearchSamples + (symbolSamples * 10)
    private val minimumFrameLockSamples = symbolSamples * 6
    private val syncWaitExtensionSamples = maxOf(syncSamples * 6, symbolSamples * 6)
    private val syncCandidateWaitBudgetSamples = maxOf(syncSamples * 8, symbolSamples * 12)
    private val eotSearchBacktrackSamples = maxOf(symbolSamples * 2, eotSamples)
    private val jitterSamples = (symbolSamples / 2).coerceAtLeast(1)
    private val jitterStepSamples = (symbolSamples / 16).coerceAtLeast(1)
    private val coarseJitterStepSamples = (jitterStepSamples * 4).coerceAtLeast(jitterStepSamples)
    private val coarseRefineRadiusSamples = coarseJitterStepSamples
    private val syncReference = buildSyncReference()
    private val syncReferenceEnergy = syncReference.sumOf { it * it }.coerceAtLeast(1e-12)
    private val syncReferenceCompressed = DoubleArray(syncReference.size) { index ->
        compressForCorrelation(syncReference[index])
    }
    private val syncReferenceCompressedEnergy =
        syncReferenceCompressed.sumOf { it * it }.coerceAtLeast(1e-12)
    private val wakeCoeff = goertzelCoeff(AudioSignalProtocol.WAKE_FREQ_HZ)
    private val eotCoeff = goertzelCoeff(AudioSignalProtocol.EOT_FREQ_HZ)
    private val symbolCoefficients = DoubleArray(AudioSignalProtocol.SYMBOL_FREQS_HZ.size) { index ->
        goertzelCoeff(AudioSignalProtocol.SYMBOL_FREQS_HZ[index])
    }

    private var state = State.SEARCH_WAKE
    private val sampleBuffer = SlidingFloatBuffer()
    private val bandPassFilter = BandPassFilter(sampleRate)
    private val frameBytes = ByteArray(AudioSignalProtocol.MAX_FRAME_BYTES)
    private var frameSize = 0
    private var cursor = 0
    private var syncSearchLimit = 0
    private var footerSearchLimit = 0
    private var expectedFrameBytes = -1
    private var pendingText: String? = null
    private var lastSyncCursor = -1
    private var pendingSyncCandidateCursor = -1
    private var pendingSyncCandidateBestCorrelation = Double.NEGATIVE_INFINITY
    private var pendingSyncCandidateStartSampleCount = 0L
    private var syncWaitExtensions = 0
    private var totalSamplesFed = 0L
    private var autoPaddedEot = false
    private var adaptiveAcceptedSymbolScore = Double.NaN
    private var adaptiveAcceptedSymbolRatio = Double.NaN
    private var lastLoggedAdaptiveSymbolThreshold = Double.NaN
    private var lastLoggedAdaptiveSymbolRatio = Double.NaN
    private val symbolScoreCache = HashMap<Int, SymbolWindowScores?>()

    data class AudioCaptureHandle(
        val record: AudioRecord,
        val sourceLabel: String
    )

    val recommendedReadSizeSamples: Int = maxOf(symbolSamples * 4, wakeSamples)

    fun reset() {
        state = State.SEARCH_WAKE
        cursor = 0
        syncSearchLimit = 0
        footerSearchLimit = 0
        expectedFrameBytes = -1
        pendingText = null
        lastSyncCursor = -1
        clearPendingSyncCandidate()
        syncWaitExtensions = 0
        totalSamplesFed = 0L
        autoPaddedEot = false
        adaptiveAcceptedSymbolScore = Double.NaN
        adaptiveAcceptedSymbolRatio = Double.NaN
        lastLoggedAdaptiveSymbolThreshold = Double.NaN
        lastLoggedAdaptiveSymbolRatio = Double.NaN
        frameSize = 0
        symbolScoreCache.clear()
        sampleBuffer.clear()
        bandPassFilter.reset()
    }

    fun createAudioRecord(): AudioCaptureHandle {
        val minBufferBytes = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(recommendedReadSizeSamples * 2 * RECORD_BUFFER_CHUNKS)

        val sources = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                add(MediaRecorder.AudioSource.UNPROCESSED to "UNPROCESSED")
            }
            add(MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION")
            add(MediaRecorder.AudioSource.MIC to "MIC")
        }.distinctBy { it.first }

        var fallbackHandle: AudioCaptureHandle? = null
        for ((source, label) in sources) {
            val record = buildAudioRecord(source, minBufferBytes)
            if (fallbackHandle == null) {
                fallbackHandle = AudioCaptureHandle(record, label)
            }
            if (record.state == AudioRecord.STATE_INITIALIZED) {
                val fallbackRecord = fallbackHandle?.record
                if (fallbackRecord !== null && fallbackRecord !== record) {
                    runCatching { fallbackRecord.release() }
                }
                return AudioCaptureHandle(record, label)
            }
            if (fallbackHandle?.record !== record) {
                runCatching { record.release() }
            }
        }

        return fallbackHandle ?: AudioCaptureHandle(
            buildAudioRecord(MediaRecorder.AudioSource.MIC, minBufferBytes),
            "MIC"
        )
    }

    suspend fun listen(
        record: AudioRecord,
        shouldContinue: () -> Boolean = { true },
        onPcmChunk: ((ShortArray, Int) -> Unit)? = null,
        onDecoded: (String) -> Unit
    ) {
        val buffer = ShortArray(recommendedReadSizeSamples)
        record.startRecording()
        try {
            while (currentCoroutineContext().isActive && shouldContinue()) {
                val read = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                } else {
                    record.read(buffer, 0, buffer.size)
                }
                if (read > 0) {
                    onPcmChunk?.invoke(buffer, read)
                    val decodedFrames = offerPcm16(buffer, read)
                    for (decoded in decodedFrames) {
                        onDecoded(decoded)
                    }
                }
            }
        } finally {
            runCatching { record.stop() }
        }
    }

    fun decodePcm16Mono(samples: ShortArray, inputSampleRate: Int = sampleRate): String? {
        reset()
        val prepared = if (inputSampleRate == sampleRate) {
            samples
        } else {
            resampleLinear(samples, inputSampleRate, sampleRate)
        }
        return offerPcm16(prepared, prepared.size).firstOrNull()
    }

    fun offerPcm16(samples: ShortArray, count: Int = samples.size): List<String> {
        val boundedCount = count.coerceIn(0, samples.size)
        for (index in 0 until boundedCount) {
            val normalised = samples[index] / Short.MAX_VALUE.toFloat()
            sampleBuffer.append(bandPassFilter.process(normalised))
        }
        totalSamplesFed += boundedCount.toLong()
        return processAvailableFrames()
    }

    fun flush(paddingSamples: Int = eotSamples): List<String> {
        val boundedPadding = paddingSamples.coerceAtLeast(0)
        if (boundedPadding > 0) {
            appendPaddingSilence(boundedPadding)
        }
        return processAvailableFrames()
    }

    private fun processAvailableFrames(): List<String> {
        val results = mutableListOf<String>()
        var progressed: Boolean
        do {
            progressed = when (state) {
                State.SEARCH_WAKE -> searchWakeTone()
                State.SEARCH_SYNC -> searchSyncWord()
                State.READ_FRAME -> readFrameBytes()
                State.WAIT_EOT -> searchEndOfTransmission(results)
            }
        } while (progressed)
        trimBuffer()
        return results
    }

    private fun searchWakeTone(): Boolean {
        val startCursor = cursor
        var weakEnergy: Double? = null
        while (cursor + wakeSamples <= sampleBuffer.size) {
            val energy = windowEnergy(cursor, wakeSamples)
            weakEnergy = trackWeakSignalEnergy(weakEnergy, energy)
            val score = goertzelNormalisedScore(cursor, wakeSamples, wakeCoeff, energy)
            val firstHalfEnergy = windowEnergy(cursor, wakeHalfSamples)
            val secondHalfLength = (wakeSamples - wakeHalfSamples).coerceAtLeast(1)
            val secondHalfStart = cursor + wakeHalfSamples
            val secondHalfEnergy = windowEnergy(secondHalfStart, secondHalfLength)
            val firstHalfScore = goertzelNormalisedScore(cursor, wakeHalfSamples, wakeCoeff, firstHalfEnergy)
            val secondHalfScore = goertzelNormalisedScore(
                secondHalfStart,
                secondHalfLength,
                wakeCoeff,
                secondHalfEnergy
            )
            if (
                energy >= MIN_SIGNAL_ENERGY &&
                score >= WAKE_THRESHOLD &&
                firstHalfScore >= WAKE_HALF_THRESHOLD &&
                secondHalfScore >= WAKE_HALF_THRESHOLD
            ) {
                val detectedWakeStart = cursor
                emitWeakEnergy("Wake", weakEnergy)
                emitDebug("Wake detected")
                cursor = (detectedWakeStart + wakeSamples - wakeToSyncBacktrackSamples).coerceAtLeast(0)
                syncSearchLimit = detectedWakeStart + wakeSamples + syncSearchPaddingSamples
                clearPendingSyncCandidate()
                syncWaitExtensions = 0
                state = State.SEARCH_SYNC
                return true
            }
            cursor += searchHopSamples
        }
        emitWeakEnergy("Wake", weakEnergy)
        return cursor != startCursor
    }

    private fun searchSyncWord(): Boolean {
        val startCursor = cursor
        var bestCorrelation = Double.NEGATIVE_INFINITY
        var weakEnergy: Double? = null
        if (cursor > syncSearchLimit) {
            emitSyncDiagnostics(bestCorrelation, weakEnergy)
            clearPendingSyncCandidate()
            emitDebug("Sync timeout")
            resetForNextSearch((cursor - syncSamples).coerceAtLeast(0))
            return true
        }
        if (cursor + syncSamples > sampleBuffer.size) {
            emitSyncDiagnostics(bestCorrelation, weakEnergy)
            return false
        }

        val scanEnd = minOf(syncSearchLimit, sampleBuffer.size - syncSamples)
        val syncCandidates = mutableListOf<SyncCandidate>()
        var scanCursor = cursor
        while (scanCursor <= scanEnd) {
            val energy = windowEnergy(scanCursor, syncSamples)
            weakEnergy = trackWeakSignalEnergy(weakEnergy, energy)
            val correlation = chirpCorrelation(scanCursor)
            if (correlation > bestCorrelation) {
                bestCorrelation = correlation
            }
            if (correlation >= SYNC_WAIT_THRESHOLD) {
                appendSyncCandidate(syncCandidates, scanCursor, correlation)
            }
            scanCursor += syncSearchStepSamples
        }

        val thresholdCandidates = syncCandidates.filter { it.correlation >= SYNC_THRESHOLD }
        for (candidate in thresholdCandidates) {
            val estimatedFrameStart = (candidate.cursor + syncSamples - frameStartBacktrackSamples).coerceAtLeast(0)
            val minimumHeaderSamplesEnd = estimatedFrameStart + minimumFrameLockSamples
            if (sampleBuffer.size < minimumHeaderSamplesEnd) {
                emitSyncDiagnostics(bestCorrelation, weakEnergy)
                clearPendingSyncCandidate()
                maybeExtendSyncWindow(minimumHeaderSamplesEnd + syncSearchStepSamples, candidate.correlation)
                cursor = candidate.cursor
                emitDebug("Sync waiting for header")
                return false
            }
            val alignedFrameStart = locateFrameStart(estimatedFrameStart)
            val headerProbeEnd = estimatedFrameStart + frameHeaderProbeSamples
            if (alignedFrameStart != null) {
                emitSyncDiagnostics(bestCorrelation, weakEnergy)
                emitDebug("Sync locked")
                lastSyncCursor = candidate.cursor
                clearPendingSyncCandidate()
                cursor = alignedFrameStart
                frameSize = 0
                expectedFrameBytes = -1
                pendingText = null
                state = State.READ_FRAME
                return true
            }

            emitSyncDiagnostics(bestCorrelation, weakEnergy)
            emitDebug("Sync hit ${formatCorrelation(candidate.correlation)}, but Header Search failed")
            if (sampleBuffer.size < headerProbeEnd) {
                clearPendingSyncCandidate()
                maybeExtendSyncWindow(headerProbeEnd + syncSearchStepSamples, candidate.correlation)
                cursor = candidate.cursor
                emitDebug("Sync waiting for header")
                return false
            }
        }

        if (thresholdCandidates.isNotEmpty()) {
            val firstThresholdCandidate = thresholdCandidates.first()
            cursor = (firstThresholdCandidate.cursor + syncSearchStepSamples).coerceAtLeast(startCursor + 1)
            return true
        }

        val waitCandidate = syncCandidates.firstOrNull()
        if (waitCandidate != null && scanEnd < syncSearchLimit) {
            emitSyncDiagnostics(bestCorrelation, weakEnergy)
            if (!continuePendingSyncCandidate(waitCandidate.cursor, waitCandidate.correlation)) {
                expirePendingSyncCandidate(waitCandidate.cursor, waitCandidate.correlation, startCursor)
                return true
            }
            cursor = waitCandidate.cursor.coerceAtLeast(startCursor)
            emitDebug("Sync candidate ${formatCorrelation(waitCandidate.correlation)} waiting")
            return false
        }

        if (waitCandidate != null && scanEnd >= syncSearchLimit) {
            emitSyncDiagnostics(bestCorrelation, weakEnergy)
            if (!continuePendingSyncCandidate(waitCandidate.cursor, waitCandidate.correlation)) {
                expirePendingSyncCandidate(waitCandidate.cursor, waitCandidate.correlation, startCursor)
                return true
            }
            maybeExtendSyncWindow(syncSearchLimit + syncWaitExtensionSamples, waitCandidate.correlation)
            cursor = waitCandidate.cursor.coerceAtLeast(startCursor)
            emitDebug("Sync candidate ${formatCorrelation(waitCandidate.correlation)} waiting")
            return false
        }

        if (scanEnd < syncSearchLimit) {
            emitSyncDiagnostics(bestCorrelation, weakEnergy)
            clearPendingSyncCandidate()
            cursor = scanEnd.coerceAtLeast(startCursor)
            return cursor != startCursor
        }

        if (scanCursor > syncSearchLimit) {
            emitSyncDiagnostics(bestCorrelation, weakEnergy)
            clearPendingSyncCandidate()
            emitDebug("Sync timeout")
            resetForNextSearch((scanEnd - syncSamples).coerceAtLeast(0))
            return true
        }
        emitSyncDiagnostics(bestCorrelation, weakEnergy)
        clearPendingSyncCandidate()
        return cursor != startCursor
    }

    private fun appendSyncCandidate(
        candidates: MutableList<SyncCandidate>,
        candidateCursor: Int,
        correlation: Double
    ) {
        val last = candidates.lastOrNull()
        if (last != null && abs(candidateCursor - last.cursor) <= syncSearchStepSamples * 2) {
            if (correlation > last.correlation) {
                candidates[candidates.lastIndex] = SyncCandidate(candidateCursor, correlation)
            }
            return
        }
        candidates += SyncCandidate(candidateCursor, correlation)
    }

    private fun readFrameBytes(): Boolean {
        val startCursor = cursor
        while (cursor + symbolSamples * 2 <= sampleBuffer.size) {
            val byteValue = decodeNextByte() ?: run {
                if (frameSize < AudioSignalProtocol.FRAME_HEADER_SIZE) {
                    restartAfterFalseSync()
                } else {
                    resetForNextSearch((cursor - symbolSamples).coerceAtLeast(0))
                }
                return true
            }
            frameBytes[frameSize] = byteValue.toByte()
            frameSize++
            when (frameSize) {
                1 -> if ((frameBytes[0].toInt() and 0xFF) != AudioSignalProtocol.FRAME_MAGIC_0) {
                    restartAfterFalseSync()
                    return true
                }

                2 -> if ((frameBytes[1].toInt() and 0xFF) != AudioSignalProtocol.FRAME_MAGIC_1) {
                    restartAfterFalseSync()
                    return true
                }

                3 -> if ((frameBytes[2].toInt() and 0xFF) != AudioSignalProtocol.FRAME_VERSION) {
                    restartAfterFalseSync()
                    return true
                }

                AudioSignalProtocol.FRAME_HEADER_SIZE -> {
                    val payloadLength = ((frameBytes[3].toInt() and 0xFF) shl 8) or
                        (frameBytes[4].toInt() and 0xFF)
                    if (payloadLength <= 0 || payloadLength > AudioSignalProtocol.MAX_PAYLOAD_BYTES) {
                        restartAfterFalseSync()
                        return true
                    }
                    expectedFrameBytes = AudioSignalProtocol.FRAME_HEADER_SIZE +
                        payloadLength +
                        AudioSignalProtocol.FRAME_CRC_SIZE
                }
            }

            if (expectedFrameBytes > 0 && frameSize >= expectedFrameBytes) {
                val payload = AudioSignalProtocol.validateFrame(frameBytes, expectedFrameBytes)
                    ?: run {
                        resetForNextSearch((cursor - symbolSamples).coerceAtLeast(0))
                        return true
                    }
                emitDebug("Frame decoded (${payload.size} bytes)")
                pendingText = payload.toString(Charsets.UTF_8)
                cursor = (cursor - eotSearchBacktrackSamples).coerceAtLeast(0)
                footerSearchLimit = cursor + eotSearchBacktrackSamples + footerSearchPaddingSamples
                autoPaddedEot = false
                state = State.WAIT_EOT
                return true
            }
        }
        return cursor != startCursor
    }

    private fun searchEndOfTransmission(results: MutableList<String>): Boolean {
        val message = pendingText ?: run {
            resetForNextSearch(cursor)
            return true
        }
        val startCursor = cursor
        if (cursor > footerSearchLimit) {
            emitDebug("EOT inferred")
            results += message
            resetForNextSearch(cursor)
            return true
        }
        if (cursor + eotSamples > sampleBuffer.size) {
            val missingSamples = cursor + eotSamples - sampleBuffer.size
            if (!autoPaddedEot && missingSamples > 0) {
                autoPaddedEot = true
                appendPaddingSilence(missingSamples)
                emitDebug("EOT flush")
                return true
            }
            if (autoPaddedEot) {
                emitDebug("EOT inferred")
                results += message
                resetForNextSearch(sampleBuffer.size)
                return true
            }
            return false
        }

        val scanEnd = minOf(footerSearchLimit, sampleBuffer.size - eotSamples)
        var bestScore = Double.NEGATIVE_INFINITY
        var bestCursor = -1
        var scanCursor = cursor
        while (scanCursor <= scanEnd) {
            val energy = windowEnergy(scanCursor, eotSamples)
            val score = goertzelNormalisedScore(scanCursor, eotSamples, eotCoeff, energy)
            if (score > bestScore) {
                bestScore = score
                bestCursor = scanCursor
            }
            scanCursor += footerSearchStepSamples
        }

        if (bestCursor >= 0 && bestScore >= EOT_THRESHOLD) {
            emitDebug("EOT detected")
            results += message
            resetForNextSearch(bestCursor + eotSamples)
            return true
        }

        if (scanEnd < footerSearchLimit) {
            cursor = scanEnd.coerceAtLeast(startCursor)
            if (cursor == startCursor && autoPaddedEot) {
                emitDebug("EOT inferred")
                results += message
                resetForNextSearch(scanEnd)
                return true
            }
            return cursor != startCursor
        }

        if (scanCursor > footerSearchLimit) {
            emitDebug("EOT inferred")
            results += message
            resetForNextSearch(scanEnd)
            return true
        }
        return cursor != startCursor
    }

    private fun decodeNextByte(): Int? {
        val detection = decodeByteAt(cursor) ?: return null
        cursor = detection.nextCursor
        return detection.value
    }

    private fun decodeByteAt(startCursor: Int): ByteDetection? {
        val first = decodeNibbleAt(startCursor) ?: return null
        val second = decodeNibbleAt(first.nextCursor) ?: return null
        return ByteDetection(
            value = (first.value shl AudioSignalProtocol.BITS_PER_SYMBOL) or second.value,
            nextCursor = second.nextCursor
        )
    }

    private fun decodeNibbleAt(expectedCursor: Int): SymbolDetection? {
        val coarseCandidate = coarseScanSymbolTiming(expectedCursor)
        var candidate = coarseCandidate?.let { refineSymbolTiming(expectedCursor, it.offset) } ?: coarseCandidate
        if (!isUsableSymbolTimingCandidate(candidate)) {
            candidate = scanSymbolTimingRange(
                expectedCursor = expectedCursor,
                offsetStart = -jitterSamples,
                offsetEnd = jitterSamples,
                offsetStep = jitterStepSamples
            )
        }

        candidate ?: return null
        val adaptiveScoreThreshold = currentAdaptiveSymbolScoreThreshold()
        if (candidate.bestScore < adaptiveScoreThreshold) return null
        val second = if (candidate.secondScore.isFinite()) candidate.secondScore else 0.0
        val ratio = candidate.bestScore / (second + 1e-9)
        val adaptiveRatioThreshold = currentAdaptiveSymbolRatioThreshold()
        if (ratio < adaptiveRatioThreshold) return null
        updateAdaptiveSymbolThresholds(candidate.bestScore, ratio)
        return SymbolDetection(candidate.value, candidate.nextCursor)
    }

    private fun computeSymbolWindowScores(start: Int): SymbolWindowScores? {
        val energy = windowEnergy(start, symbolSamples)
        if (energy < MIN_SIGNAL_ENERGY) return null

        var localBest = Double.NEGATIVE_INFINITY
        var localSecond = Double.NEGATIVE_INFINITY
        var localBestIndex = -1
        for (index in symbolCoefficients.indices) {
            val score = goertzelNormalisedScore(start, symbolSamples, symbolCoefficients[index], energy)
            if (score > localBest) {
                localSecond = localBest
                localBest = score
                localBestIndex = index
            } else if (score > localSecond) {
                localSecond = score
            }
        }
        if (localBestIndex < 0) return null
        return SymbolWindowScores(
            bestValue = localBestIndex,
            bestScore = localBest,
            secondScore = localSecond
        )
    }

    private fun coarseScanSymbolTiming(expectedCursor: Int): SymbolTimingCandidate? {
        var best: SymbolTimingCandidate? = evaluateSymbolTimingOffset(expectedCursor, 0)
        var delta = coarseJitterStepSamples
        while (delta <= jitterSamples) {
            best = selectBetterSymbolCandidate(best, evaluateSymbolTimingOffset(expectedCursor, -delta))
            best = selectBetterSymbolCandidate(best, evaluateSymbolTimingOffset(expectedCursor, delta))
            delta += coarseJitterStepSamples
        }
        return best
    }

    private fun refineSymbolTiming(expectedCursor: Int, coarseOffset: Int): SymbolTimingCandidate? {
        val offsetStart = (coarseOffset - coarseRefineRadiusSamples).coerceAtLeast(-jitterSamples)
        val offsetEnd = (coarseOffset + coarseRefineRadiusSamples).coerceAtMost(jitterSamples)
        return scanSymbolTimingRange(
            expectedCursor = expectedCursor,
            offsetStart = offsetStart,
            offsetEnd = offsetEnd,
            offsetStep = jitterStepSamples
        )
    }

    private fun scanSymbolTimingRange(
        expectedCursor: Int,
        offsetStart: Int,
        offsetEnd: Int,
        offsetStep: Int
    ): SymbolTimingCandidate? {
        if (offsetStep <= 0) return null
        var best: SymbolTimingCandidate? = null
        var offset = offsetStart
        while (offset <= offsetEnd) {
            best = selectBetterSymbolCandidate(best, evaluateSymbolTimingOffset(expectedCursor, offset))
            offset += offsetStep
        }
        return best
    }

    private fun evaluateSymbolTimingOffset(expectedCursor: Int, offset: Int): SymbolTimingCandidate? {
        val start = expectedCursor + offset
        if (start < 0 || start + symbolSamples > sampleBuffer.size) return null
        val scores = symbolScoreCache.getOrPut(start) { computeSymbolWindowScores(start) } ?: return null
        return SymbolTimingCandidate(
            offset = offset,
            value = scores.bestValue,
            bestScore = scores.bestScore,
            secondScore = scores.secondScore,
            nextCursor = start + symbolSamples
        )
    }

    private fun selectBetterSymbolCandidate(
        current: SymbolTimingCandidate?,
        candidate: SymbolTimingCandidate?
    ): SymbolTimingCandidate? {
        if (candidate == null) return current
        if (current == null) return candidate
        return if (candidate.bestScore > current.bestScore) candidate else current
    }

    private fun isUsableSymbolTimingCandidate(candidate: SymbolTimingCandidate?): Boolean {
        candidate ?: return false
        if (candidate.bestScore < currentAdaptiveSymbolScoreThreshold()) return false
        val second = if (candidate.secondScore.isFinite()) candidate.secondScore else 0.0
        val ratio = candidate.bestScore / (second + 1e-9)
        return ratio >= currentAdaptiveSymbolRatioThreshold()
    }

    private fun currentAdaptiveSymbolScoreThreshold(): Double {
        if (!adaptiveAcceptedSymbolScore.isFinite()) return SYMBOL_THRESHOLD
        val adaptiveThreshold = adaptiveAcceptedSymbolScore * ADAPTIVE_SYMBOL_SCORE_FACTOR
        return adaptiveThreshold.coerceIn(MIN_ADAPTIVE_SYMBOL_THRESHOLD, SYMBOL_THRESHOLD)
    }

    private fun currentAdaptiveSymbolRatioThreshold(): Double {
        if (!adaptiveAcceptedSymbolRatio.isFinite()) return SYMBOL_SEPARATION_RATIO
        val adaptiveRatio = adaptiveAcceptedSymbolRatio * ADAPTIVE_SYMBOL_RATIO_FACTOR
        return adaptiveRatio.coerceIn(MIN_ADAPTIVE_SYMBOL_RATIO, SYMBOL_SEPARATION_RATIO)
    }

    private fun updateAdaptiveSymbolThresholds(bestScore: Double, ratio: Double) {
        adaptiveAcceptedSymbolScore = if (adaptiveAcceptedSymbolScore.isFinite()) {
            lerp(adaptiveAcceptedSymbolScore, bestScore, ADAPTIVE_SYMBOL_SCORE_ALPHA)
        } else {
            bestScore
        }
        adaptiveAcceptedSymbolRatio = if (adaptiveAcceptedSymbolRatio.isFinite()) {
            lerp(adaptiveAcceptedSymbolRatio, ratio, ADAPTIVE_SYMBOL_RATIO_ALPHA)
        } else {
            ratio
        }
        emitAdaptiveSymbolDebugIfNeeded()
    }

    private fun lerp(current: Double, target: Double, alpha: Double): Double {
        return current + (target - current) * alpha
    }

    private fun emitAdaptiveSymbolDebugIfNeeded() {
        val scoreThreshold = currentAdaptiveSymbolScoreThreshold()
        val ratioThreshold = currentAdaptiveSymbolRatioThreshold()
        if (!scoreThreshold.isFinite() || !ratioThreshold.isFinite()) return

        val shouldLog = !lastLoggedAdaptiveSymbolThreshold.isFinite() ||
            abs(scoreThreshold - lastLoggedAdaptiveSymbolThreshold) >= ADAPTIVE_SYMBOL_LOG_SCORE_DELTA ||
            !lastLoggedAdaptiveSymbolRatio.isFinite() ||
            abs(ratioThreshold - lastLoggedAdaptiveSymbolRatio) >= ADAPTIVE_SYMBOL_LOG_RATIO_DELTA

        if (!shouldLog) return

        emitDebug(
            "Symbol adapt threshold=${formatCorrelation(scoreThreshold)} ratio=${formatRatio(ratioThreshold)}"
        )
        lastLoggedAdaptiveSymbolThreshold = scoreThreshold
        lastLoggedAdaptiveSymbolRatio = ratioThreshold
    }

    private fun locateFrameStart(estimatedCursor: Int): Int? {
        val searchStart = (estimatedCursor - frameStartSearchSamples).coerceAtLeast(0)
        val latestCandidateStart = sampleBuffer.size - (symbolSamples * 10)
        if (latestCandidateStart < searchStart) return null
        val searchEnd = (estimatedCursor + frameStartSearchSamples)
            .coerceAtMost(latestCandidateStart)
        val byteCache = HashMap<Int, ByteDetection?>()
        var candidateCursor = searchStart
        while (candidateCursor <= searchEnd) {
            val first = decodeByteAtCached(candidateCursor, byteCache)
            if (first != null && first.value == AudioSignalProtocol.FRAME_MAGIC_0) {
                val second = decodeByteAtCached(first.nextCursor, byteCache)
                if (second != null && second.value == AudioSignalProtocol.FRAME_MAGIC_1) {
                    val third = decodeByteAtCached(second.nextCursor, byteCache)
                    if (third != null && third.value == AudioSignalProtocol.FRAME_VERSION) {
                        val lengthHigh = decodeByteAtCached(third.nextCursor, byteCache)
                        if (lengthHigh != null) {
                            val lengthLow = decodeByteAtCached(lengthHigh.nextCursor, byteCache)
                            if (lengthLow != null) {
                                val payloadLength = (lengthHigh.value shl 8) or lengthLow.value
                                if (payloadLength in 1..AudioSignalProtocol.MAX_PAYLOAD_BYTES) {
                                    return candidateCursor
                                }
                            }
                        }
                    }
                }
            }
            candidateCursor += frameStartSearchStepSamples
        }
        return null
    }

    private fun decodeByteAtCached(
        startCursor: Int,
        cache: MutableMap<Int, ByteDetection?>
    ): ByteDetection? {
        return cache.getOrPut(startCursor) { decodeByteAt(startCursor) }
    }

    private fun chirpCorrelation(start: Int): Double {
        var dot = 0.0
        var energy = 0.0
        var compressedDot = 0.0
        var compressedEnergy = 0.0
        for (i in 0 until syncSamples) {
            val sample = sampleBuffer[start + i].toDouble()
            val reference = syncReference[i]
            dot += sample * reference
            energy += sample * sample
            val compressedSample = compressForCorrelation(sample)
            compressedDot += compressedSample * syncReferenceCompressed[i]
            compressedEnergy += compressedSample * compressedSample
        }
        val classicCorrelation = if (energy >= MIN_SIGNAL_ENERGY) {
            abs(dot) / sqrt(energy * syncReferenceEnergy)
        } else {
            0.0
        }
        val compressedCorrelation = if (compressedEnergy >= MIN_SIGNAL_ENERGY) {
            abs(compressedDot) / sqrt(compressedEnergy * syncReferenceCompressedEnergy)
        } else {
            0.0
        }
        return maxOf(classicCorrelation, compressedCorrelation)
    }

    private fun goertzelCoeff(targetHz: Double): Double {
        val omega = (2.0 * PI * targetHz) / sampleRate.toDouble()
        return 2.0 * cos(omega)
    }

    private fun goertzelNormalisedScore(start: Int, length: Int, coeff: Double, energy: Double): Double {
        if (energy < MIN_SIGNAL_ENERGY) return 0.0
        var sPrev = 0.0
        var sPrev2 = 0.0
        val end = (start + length).coerceAtMost(sampleBuffer.size)
        for (i in start until end) {
            val value = sampleBuffer[i].toDouble()
            val s = value + coeff * sPrev - sPrev2
            sPrev2 = sPrev
            sPrev = s
        }
        val power = sPrev2 * sPrev2 + sPrev * sPrev - coeff * sPrev * sPrev2
        return power / (energy * length.toDouble() + 1e-12)
    }

    private fun windowEnergy(start: Int, length: Int): Double {
        return sampleBuffer.windowEnergy(start, length)
    }

    private fun buildSyncReference(): DoubleArray {
        val reference = DoubleArray(syncSamples)
        val durationSeconds = syncSamples / sampleRate.toDouble()
        val sweepRate = (AudioSignalProtocol.SYNC_END_HZ - AudioSignalProtocol.SYNC_START_HZ) /
            durationSeconds.coerceAtLeast(1e-6)
        for (i in reference.indices) {
            val t = i / sampleRate.toDouble()
            val phase = 2.0 * PI * (
                AudioSignalProtocol.SYNC_START_HZ * t +
                    0.5 * sweepRate * t * t
                )
            val envelope = 0.5 - 0.5 * cos((2.0 * PI * i) / (reference.size - 1).coerceAtLeast(1))
            reference[i] = sin(phase) * envelope
        }
        return reference
    }

    private fun trimBuffer() {
        if (state == State.WAIT_EOT && pendingText != null) return
        val retainSamples = maxOf(wakeSamples, syncSamples * 3, symbolSamples * 8, eotSamples * 2)
        val dropSamples = (cursor - retainSamples).coerceAtLeast(0)
        if (dropSamples <= 0) return
        sampleBuffer.discardPrefix(dropSamples)
        symbolScoreCache.clear()
        cursor -= dropSamples
        syncSearchLimit = (syncSearchLimit - dropSamples).coerceAtLeast(0)
        footerSearchLimit = (footerSearchLimit - dropSamples).coerceAtLeast(0)
        if (lastSyncCursor >= 0) {
            lastSyncCursor -= dropSamples
            if (lastSyncCursor < 0) {
                lastSyncCursor = -1
            }
        }
        if (pendingSyncCandidateCursor >= 0) {
            pendingSyncCandidateCursor -= dropSamples
            if (pendingSyncCandidateCursor < 0) {
                clearPendingSyncCandidate()
            }
        }
    }

    private fun resetForNextSearch(nextCursor: Int) {
        state = State.SEARCH_WAKE
        cursor = nextCursor.coerceAtLeast(0)
        syncSearchLimit = 0
        footerSearchLimit = 0
        expectedFrameBytes = -1
        pendingText = null
        lastSyncCursor = -1
        clearPendingSyncCandidate()
        syncWaitExtensions = 0
        autoPaddedEot = false
        frameSize = 0
    }

    private fun restartAfterFalseSync() {
        val nextCursor = if (lastSyncCursor >= 0) {
            (lastSyncCursor + syncSearchStepSamples).coerceAtLeast(0)
        } else {
            (cursor - symbolSamples).coerceAtLeast(0)
        }
        if (nextCursor <= syncSearchLimit) {
            emitDebug("Resyncing")
            state = State.SEARCH_SYNC
            cursor = nextCursor
            expectedFrameBytes = -1
            pendingText = null
            clearPendingSyncCandidate()
            syncWaitExtensions = 0
            autoPaddedEot = false
            frameSize = 0
        } else {
            resetForNextSearch(nextCursor)
        }
    }

    private fun buildAudioRecord(source: Int, bufferBytes: Int): AudioRecord {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            AudioRecord.Builder()
                .setAudioSource(source)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(bufferBytes)
                .build()
        } else {
            AudioRecord(
                source,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferBytes
            )
        }
    }

    private fun emitDebug(message: String) {
        onDebugEvent?.invoke(message)
    }

    private fun maybeExtendSyncWindow(targetLimit: Int, correlation: Double) {
        if (syncWaitExtensions >= MAX_SYNC_WAIT_EXTENSIONS) return
        val nextLimit = maxOf(syncSearchLimit, targetLimit)
        if (nextLimit <= syncSearchLimit) return
        syncSearchLimit = nextLimit
        syncWaitExtensions++
        emitDebug("Sync window extended to ${formatCorrelation(correlation)}")
    }

    private fun continuePendingSyncCandidate(candidateCursor: Int, correlation: Double): Boolean {
        val isSameCandidate = pendingSyncCandidateCursor >= 0 &&
            abs(candidateCursor - pendingSyncCandidateCursor) <= syncSearchStepSamples * 2
        val isImproved = correlation > pendingSyncCandidateBestCorrelation + 0.01

        if (!isSameCandidate || isImproved) {
            pendingSyncCandidateCursor = candidateCursor
            pendingSyncCandidateBestCorrelation = correlation
            pendingSyncCandidateStartSampleCount = totalSamplesFed
            return true
        }

        val waitedSamples = totalSamplesFed - pendingSyncCandidateStartSampleCount
        if (waitedSamples >= syncCandidateWaitBudgetSamples.toLong()) {
            clearPendingSyncCandidate()
            return false
        }
        return true
    }

    private fun expirePendingSyncCandidate(bestCursor: Int, correlation: Double, startCursor: Int) {
        clearPendingSyncCandidate()
        emitDebug("Sync candidate expired ${formatCorrelation(correlation)}")
        emitDebug("Sync timeout")
        resetForNextSearch((bestCursor + syncSearchStepSamples).coerceAtLeast(startCursor + 1))
    }

    private fun emitSyncDiagnostics(bestCorrelation: Double, weakEnergy: Double?) {
        emitDebug("Sync bestCorrelation=${formatCorrelation(bestCorrelation)}")
        emitWeakEnergy("Sync", weakEnergy)
    }

    private fun emitWeakEnergy(label: String, weakEnergy: Double?) {
        weakEnergy ?: return
        emitDebug("$label near floor energy=${formatEnergy(weakEnergy)}")
    }

    private fun trackWeakSignalEnergy(currentBest: Double?, energy: Double): Double? {
        val nearFloorUpperBound = MIN_SIGNAL_ENERGY * 8.0
        if (energy < MIN_SIGNAL_ENERGY || energy > nearFloorUpperBound) return currentBest
        return maxOf(currentBest ?: energy, energy)
    }

    private fun formatCorrelation(value: Double): String {
        if (!value.isFinite()) return "n/a"
        return String.format(Locale.US, "%.4f", value)
    }

    private fun formatRatio(value: Double): String {
        if (!value.isFinite()) return "n/a"
        return String.format(Locale.US, "%.3f", value)
    }

    private fun formatEnergy(value: Double): String {
        if (!value.isFinite()) return "n/a"
        return String.format(Locale.US, "%.3e", value)
    }

    private fun appendPaddingSilence(sampleCount: Int) {
        val boundedCount = sampleCount.coerceAtLeast(0)
        repeat(boundedCount) {
            sampleBuffer.append(bandPassFilter.process(0f))
        }
        totalSamplesFed += boundedCount.toLong()
    }

    private fun compressForCorrelation(sample: Double): Double {
        return sample / (0.12 + abs(sample))
    }

    private fun clearPendingSyncCandidate() {
        pendingSyncCandidateCursor = -1
        pendingSyncCandidateBestCorrelation = Double.NEGATIVE_INFINITY
        pendingSyncCandidateStartSampleCount = 0L
    }

    private fun resampleLinear(samples: ShortArray, srcRate: Int, dstRate: Int): ShortArray {
        if (srcRate <= 0 || srcRate == dstRate) return samples
        val outCount = ((samples.size.toLong() * dstRate) / srcRate).toInt().coerceAtLeast(1)
        val out = ShortArray(outCount)
        val scale = srcRate.toDouble() / dstRate.toDouble()
        for (i in 0 until outCount) {
            val srcPos = i * scale
            val index = srcPos.toInt().coerceAtMost(samples.lastIndex)
            val fraction = srcPos - index
            val s0 = samples[index].toInt()
            val s1 = samples.getOrElse(index + 1) { samples[index] }.toInt()
            out[i] = (s0 * (1.0 - fraction) + s1 * fraction).toInt().toShort()
        }
        return out
    }
}

private class SlidingFloatBuffer(initialCapacity: Int = 16_384) {
    private var data = FloatArray(initialCapacity)
    private var energyPrefix = DoubleArray(initialCapacity + 1)
    var size: Int = 0
        private set

    operator fun get(index: Int): Float {
        return data[index]
    }

    fun append(value: Float) {
        ensureCapacity(size + 1)
        data[size] = value
        val sample = value.toDouble()
        energyPrefix[size + 1] = energyPrefix[size] + (sample * sample)
        size++
    }

    fun windowEnergy(start: Int, length: Int): Double {
        if (length <= 0 || size <= 0) return 0.0
        val boundedStart = start.coerceAtLeast(0).coerceAtMost(size)
        val boundedEnd = (boundedStart + length).coerceAtMost(size)
        return energyPrefix[boundedEnd] - energyPrefix[boundedStart]
    }

    fun discardPrefix(count: Int) {
        if (count <= 0) return
        if (count >= size) {
            clear()
            return
        }
        val remaining = size - count
        val baseline = energyPrefix[count]
        System.arraycopy(data, count, data, 0, remaining)
        System.arraycopy(energyPrefix, count, energyPrefix, 0, remaining + 1)
        for (index in 0..remaining) {
            energyPrefix[index] -= baseline
        }
        size = remaining
    }

    fun clear() {
        size = 0
        energyPrefix[0] = 0.0
    }

    private fun ensureCapacity(target: Int) {
        if (target <= data.size) return
        var nextSize = data.size
        while (nextSize < target) {
            nextSize *= 2
        }
        data = data.copyOf(nextSize)
        energyPrefix = energyPrefix.copyOf(nextSize + 1)
    }
}

private class BandPassFilter(sampleRate: Int) {
    private val highPass1 = BiquadFilter.highPass(sampleRate, AudioSignalProtocol.BANDPASS_LOW_HZ)
    private val highPass2 = BiquadFilter.highPass(sampleRate, AudioSignalProtocol.BANDPASS_LOW_HZ)
    private val lowPass1 = BiquadFilter.lowPass(sampleRate, AudioSignalProtocol.BANDPASS_HIGH_HZ)
    private val lowPass2 = BiquadFilter.lowPass(sampleRate, AudioSignalProtocol.BANDPASS_HIGH_HZ)

    fun process(input: Float): Float {
        var value = highPass1.process(input)
        value = highPass2.process(value)
        value = lowPass1.process(value)
        value = lowPass2.process(value)
        return value
    }

    fun reset() {
        highPass1.reset()
        highPass2.reset()
        lowPass1.reset()
        lowPass2.reset()
    }
}

private class BiquadFilter(
    private val b0: Double,
    private val b1: Double,
    private val b2: Double,
    private val a1: Double,
    private val a2: Double
) {
    private var x1 = 0.0
    private var x2 = 0.0
    private var y1 = 0.0
    private var y2 = 0.0

    fun process(input: Float): Float {
        val x0 = input.toDouble()
        val y0 = b0 * x0 + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
        x2 = x1
        x1 = x0
        y2 = y1
        y1 = y0
        return y0.toFloat()
    }

    fun reset() {
        x1 = 0.0
        x2 = 0.0
        y1 = 0.0
        y2 = 0.0
    }

    companion object {
        private const val BUTTERWORTH_Q = 0.7071067811865476

        fun lowPass(sampleRate: Int, cutoffHz: Double): BiquadFilter {
            val omega = 2.0 * PI * cutoffHz / sampleRate.toDouble()
            val sinOmega = sin(omega)
            val cosOmega = cos(omega)
            val alpha = sinOmega / (2.0 * BUTTERWORTH_Q)
            val a0 = 1.0 + alpha
            val b0 = (1.0 - cosOmega) / 2.0 / a0
            val b1 = (1.0 - cosOmega) / a0
            val b2 = (1.0 - cosOmega) / 2.0 / a0
            val a1 = -2.0 * cosOmega / a0
            val a2 = (1.0 - alpha) / a0
            return BiquadFilter(b0, b1, b2, a1, a2)
        }

        fun highPass(sampleRate: Int, cutoffHz: Double): BiquadFilter {
            val omega = 2.0 * PI * cutoffHz / sampleRate.toDouble()
            val sinOmega = sin(omega)
            val cosOmega = cos(omega)
            val alpha = sinOmega / (2.0 * BUTTERWORTH_Q)
            val a0 = 1.0 + alpha
            val b0 = (1.0 + cosOmega) / 2.0 / a0
            val b1 = -(1.0 + cosOmega) / a0
            val b2 = (1.0 + cosOmega) / 2.0 / a0
            val a1 = -2.0 * cosOmega / a0
            val a2 = (1.0 - alpha) / a0
            return BiquadFilter(b0, b1, b2, a1, a2)
        }
    }
}
