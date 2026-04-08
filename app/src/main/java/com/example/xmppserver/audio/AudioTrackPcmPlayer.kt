package com.example.xmppserver.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

class AudioTrackPcmPlayer(
    private val defaultConfig: PlaybackConfig = PlaybackConfig()
) {

    data class PlaybackConfig(
        val streamType: Int = AudioManager.STREAM_MUSIC,
        val channelMask: Int = AudioFormat.CHANNEL_OUT_MONO,
        val audioFormat: Int = AudioFormat.ENCODING_PCM_16BIT,
        val retryCount: Int = 1,
        val retryDelayMs: Long = 30L,
        val drainPaddingMs: Long = 50L,
        val playbackTimeoutMs: Long = 2_000L
    )

    @Volatile
    private var activeTrack: AudioTrack? = null

    @Volatile
    private var stopRequested = false

    suspend fun playBlocking(
        samples: ShortArray,
        sampleRate: Int,
        config: PlaybackConfig = defaultConfig
    ): Boolean = withContext(Dispatchers.IO) {
        if (samples.isEmpty()) return@withContext true
        stopRequested = false
        repeat(config.retryCount + 1) { attempt ->
            val played = playOnce(samples, sampleRate, config)
            if (played || stopRequested || attempt >= config.retryCount) {
                return@withContext played
            }
            delay(config.retryDelayMs)
        }
        false
    }

    fun stop() {
        stopRequested = true
        releaseTrack(activeTrack)
        activeTrack = null
    }

    private fun playOnce(
        samples: ShortArray,
        sampleRate: Int,
        config: PlaybackConfig
    ): Boolean {
        val track = buildTrack(sampleRate, config)
        activeTrack = track
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            releaseTrack(track)
            activeTrack = null
            return false
        }

        return try {
            track.play()
            var offset = 0
            while (offset < samples.size && !stopRequested) {
                val written = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    track.write(samples, offset, samples.size - offset, AudioTrack.WRITE_BLOCKING)
                } else {
                    track.write(samples, offset, samples.size - offset)
                }
                if (written <= 0) {
                    return false
                }
                offset += written
            }
            if (offset < samples.size || stopRequested) {
                return false
            }
            waitForPlaybackDrain(track, samples.size, sampleRate, config)
        } finally {
            releaseTrack(track)
            if (activeTrack === track) {
                activeTrack = null
            }
        }
    }

    private fun waitForPlaybackDrain(
        track: AudioTrack,
        frameCount: Int,
        sampleRate: Int,
        config: PlaybackConfig
    ): Boolean {
        val expectedDurationMs = ((frameCount * 1000L) / sampleRate.toLong()).coerceAtLeast(1L)
        val deadline = SystemClock.elapsedRealtime() +
            maxOf(config.playbackTimeoutMs, expectedDurationMs + config.drainPaddingMs + 750L)
        while (!stopRequested && SystemClock.elapsedRealtime() < deadline) {
            if (track.playbackHeadPosition >= frameCount) {
                break
            }
            Thread.sleep(10L)
        }
        if (stopRequested) return false
        Thread.sleep(config.drainPaddingMs)
        return true
    }

    private fun buildTrack(sampleRate: Int, config: PlaybackConfig): AudioTrack {
        val minBufferBytes = AudioTrack.getMinBufferSize(
            sampleRate,
            config.channelMask,
            config.audioFormat
        ).coerceAtLeast(2048)

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setEncoding(config.audioFormat)
                        .setChannelMask(config.channelMask)
                        .build()
                )
                .setBufferSizeInBytes(minBufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } else {
            @Suppress("DEPRECATION")
            AudioTrack(
                config.streamType,
                sampleRate,
                config.channelMask,
                config.audioFormat,
                minBufferBytes,
                AudioTrack.MODE_STREAM
            )
        }
    }

    private fun releaseTrack(track: AudioTrack?) {
        if (track == null) return
        runCatching { track.pause() }
        runCatching { track.flush() }
        runCatching { track.stop() }
        runCatching { track.release() }
    }
}
