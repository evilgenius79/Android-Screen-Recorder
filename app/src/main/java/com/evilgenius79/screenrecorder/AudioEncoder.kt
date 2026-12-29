package com.evilgenius79.screenrecorder

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.util.Log
import java.nio.ByteOrder
import kotlin.concurrent.thread

/**
 * Captures device audio and/or the microphone, mixes them to 16-bit stereo and
 * encodes AAC into the [Mp4Sink]. Runs on its own thread.
 */
class AudioEncoder(
    private val projection: MediaProjection,
    private val captureDevice: Boolean,
    private val captureMic: Boolean,
    private val sink: Mp4Sink,
) {
    private var deviceRecord: AudioRecord? = null
    private var micRecord: AudioRecord? = null
    private var codec: MediaCodec? = null
    private var worker: Thread? = null
    private val info = MediaCodec.BufferInfo()
    private var track = -1

    @Volatile
    private var running = false

    /** Opens the audio sources. Returns false if none could be opened. */
    @SuppressLint("MissingPermission") // RECORD_AUDIO is checked by RecorderService before we get here.
    fun prepare(): Boolean {
        if (captureDevice) {
            deviceRecord = open("device audio") {
                // Media, games and "unknown" are the only usages Android lets apps capture.
                val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()
                AudioRecord.Builder()
                    .setAudioFormat(pcmFormat(AudioFormat.CHANNEL_IN_STEREO))
                    .setBufferSizeInBytes(bufferBytes(AudioFormat.CHANNEL_IN_STEREO))
                    .setAudioPlaybackCaptureConfig(config)
                    .build()
            }
        }
        if (captureMic) {
            // Mono is the only mic layout every device guarantees; it is duplicated to both channels.
            micRecord = open("microphone") {
                AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setAudioFormat(pcmFormat(AudioFormat.CHANNEL_IN_MONO))
                    .setBufferSizeInBytes(bufferBytes(AudioFormat.CHANNEL_IN_MONO))
                    .build()
            }
        }
        if (deviceRecord == null && micRecord == null) return false

        return try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 2).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK_FRAMES * 4 * 2)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "AAC encoder unavailable", e)
            release()
            false
        }
    }

    fun start() {
        running = true
        worker = thread(name = "audio-encoder") { run() }
    }

    /** Stops capturing, flushes the encoder and waits for the thread to finish. Safe to call if never started. */
    fun stop() {
        running = false
        val thread = worker
        worker = null
        if (thread != null) thread.join(3000) else release()
    }

    private fun run() {
        val codec = codec ?: return
        try {
            codec.start()
            deviceRecord?.startRecording()
            micRecord?.startRecording()

            val stereo = ShortArray(CHUNK_FRAMES * 2)
            val mono = ShortArray(CHUNK_FRAMES)
            // Timestamps are derived from the sample count so they can never go backwards,
            // and re-anchored to the clock if capture ever falls behind.
            var anchorUs = 0L
            var framesSinceAnchor = -1L

            while (running) {
                val frames = readChunk(stereo, mono)
                if (frames < 0) break
                if (frames == 0) continue

                val chunkStartUs = System.nanoTime() / 1000 - frames * 1_000_000L / SAMPLE_RATE
                var ptsUs = anchorUs + framesSinceAnchor * 1_000_000L / SAMPLE_RATE
                if (framesSinceAnchor < 0 || chunkStartUs - ptsUs > MAX_DRIFT_US) {
                    anchorUs = chunkStartUs
                    framesSinceAnchor = 0
                    ptsUs = chunkStartUs
                }
                framesSinceAnchor += frames

                val index = codec.dequeueInputBuffer(20_000)
                if (index >= 0) {
                    val buffer = codec.getInputBuffer(index)!!
                    buffer.clear()
                    val shorts = minOf(frames * 2, buffer.capacity() / 2)
                    buffer.order(ByteOrder.nativeOrder()).asShortBuffer().put(stereo, 0, shorts)
                    codec.queueInputBuffer(index, 0, shorts * 2, ptsUs, 0)
                }
                drain(codec, endOfStream = false)
            }

            val index = codec.dequeueInputBuffer(100_000)
            if (index >= 0) {
                codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                drain(codec, endOfStream = true)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Audio capture stopped early", e)
        } finally {
            // If no audio ever reached the muxer, let the video start without it.
            if (track < 0) sink.dropExpectedTrack()
            release()
        }
    }

    /** Fills [stereo] with one chunk. Returns frames read, 0 to retry, or -1 on a fatal error. */
    private fun readChunk(stereo: ShortArray, mono: ShortArray): Int {
        var frames = CHUNK_FRAMES
        deviceRecord?.let { device ->
            val n = device.read(stereo, 0, CHUNK_FRAMES * 2)
            if (n < 0) return -1
            frames = n / 2
            if (frames == 0) return 0
        }
        micRecord?.let { mic ->
            val n = mic.read(mono, 0, frames)
            if (n < 0) return -1
            if (deviceRecord == null) {
                frames = n
                for (i in 0 until n) {
                    stereo[2 * i] = mono[i]
                    stereo[2 * i + 1] = mono[i]
                }
            } else {
                for (i in 0 until n) {
                    val m = mono[i].toInt()
                    stereo[2 * i] = clip(stereo[2 * i] + m)
                    stereo[2 * i + 1] = clip(stereo[2 * i + 1] + m)
                }
            }
        }
        return frames
    }

    private fun drain(codec: MediaCodec, endOfStream: Boolean) {
        var idleTries = 0
        while (true) {
            val index = codec.dequeueOutputBuffer(info, if (endOfStream) 10_000 else 0)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream || ++idleTries > 100) return
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (track < 0) track = sink.addTrack(codec.outputFormat)
                }
                index >= 0 -> {
                    val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (!isConfig && info.size > 0) {
                        sink.write(track, codec.getOutputBuffer(index)!!, info)
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    private fun release() {
        for (record in listOf(deviceRecord, micRecord)) {
            try {
                record?.stop()
            } catch (_: Exception) {
            }
            record?.release()
        }
        deviceRecord = null
        micRecord = null
        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        codec?.release()
        codec = null
    }

    private fun open(name: String, build: () -> AudioRecord): AudioRecord? = try {
        build().takeIf { it.state == AudioRecord.STATE_INITIALIZED }
            ?: null.also { Log.w(TAG, "Could not initialize $name") }
    } catch (e: Exception) {
        Log.w(TAG, "Could not open $name", e)
        null
    }

    private fun pcmFormat(channelMask: Int) = AudioFormat.Builder()
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setSampleRate(SAMPLE_RATE)
        .setChannelMask(channelMask)
        .build()

    private fun bufferBytes(channelMask: Int): Int {
        val channels = if (channelMask == AudioFormat.CHANNEL_IN_STEREO) 2 else 1
        val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        return maxOf(min * 2, CHUNK_FRAMES * channels * 2 * 4)
    }

    private fun clip(value: Int): Short =
        value.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()

    private companion object {
        const val TAG = "AudioEncoder"
        const val SAMPLE_RATE = 44_100
        const val BIT_RATE = 128_000
        const val CHUNK_FRAMES = 1024
        const val MAX_DRIFT_US = 200_000L
    }
}
