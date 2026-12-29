package com.evilgenius79.screenrecorder

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.io.FileDescriptor
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/**
 * The recording pipeline:
 *
 *   screen -> VirtualDisplay -> encoder input Surface -> hardware video encoder -> MP4
 *
 * Frames go from the compositor straight into the encoder on the GPU; the app
 * never copies or touches pixel data, which is what keeps CPU use low.
 */
class ScreenRecorder(
    private val projection: MediaProjection,
    private val settings: Settings,
    private val screenWidth: Int,
    private val screenHeight: Int,
    private val densityDpi: Int,
    private val recordAudio: Boolean,
    output: FileDescriptor,
    /** Called (on an encoder thread) if the video encoder dies mid-recording. */
    private val onError: () -> Unit,
) {
    private val encoderThread = HandlerThread("video-encoder")
    private val endOfStream = CountDownLatch(1)
    private var videoTrack = -1

    // Newest encoded frame, and the smallest gap seen between a frame's timestamp and the
    // moment it came out of the encoder. That gap converts "now" into video time on stop.
    @Volatile private var lastFramePtsUs = -1L
    @Volatile private var lastFrameArrivalNs = 0L
    @Volatile private var minOffsetUs = Long.MAX_VALUE

    private val sink = Mp4Sink(output, expectedTracks = if (recordAudio) 2 else 1)
    private var audio: AudioEncoder? = null
    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var display: VirtualDisplay? = null
    private var videoWidth = 0
    private var videoHeight = 0

    /** What was actually configured, e.g. "1080x2340 30fps 7.6Mbps H.264". */
    var summary = ""
        private set

    /** False if audio was requested but no source could be opened. */
    var hasAudio = false
        private set

    init {
        if (recordAudio) {
            val encoder = AudioEncoder(projection, settings.wantsDeviceAudio, settings.wantsMic, sink)
            if (encoder.prepare()) {
                audio = encoder
                hasAudio = true
            } else {
                // Carry on with video only rather than failing the whole recording.
                sink.dropExpectedTrack()
            }
        }
    }

    fun start() {
        try {
            encoderThread.start()
            val codec = createVideoEncoder()
            this.codec = codec
            val surface = codec.createInputSurface()
            inputSurface = surface
            codec.start()
            display = projection.createVirtualDisplay(
                "ScreenRecorder", videoWidth, videoHeight, densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null,
            ) ?: throw IllegalStateException("Could not create the capture display")
            audio?.start()
        } catch (e: Exception) {
            stop()
            throw e
        }
    }

    /** Stops capture and finalizes the MP4. Blocks briefly. Returns true if the file is playable. */
    fun stop(): Boolean {
        val stopNs = System.nanoTime()
        quietly { display?.release() }
        display = null
        val codec = codec
        this.codec = null
        val flushing = codec != null && quietly { codec.signalEndOfInputStream() }
        audio?.stop()
        if (flushing) awaitEndOfStream()
        if (codec != null) {
            quietly { codec.stop() }
            quietly { codec.release() }
        }
        quietly { inputSurface?.release() }
        inputSurface = null
        encoderThread.quitSafely()

        // A still screen produces no frames, so the last one may be much older than "now".
        // Stretch it to the moment Stop was pressed so the video is as long as the recording.
        if (lastFramePtsUs >= 0 && minOffsetUs != Long.MAX_VALUE) {
            val stopPtsUs = stopNs / 1000 - minOffsetUs
            if (stopPtsUs > lastFramePtsUs) sink.endTrack(videoTrack, stopPtsUs)
        }
        return sink.stop()
    }

    /**
     * Waits for the encoder to hand over its remaining frames. A hardware encoder does this
     * almost instantly; a struggling one may have a backlog, so keep waiting for as long as
     * frames are still arriving (within reason) rather than cutting off the end of the video.
     */
    private fun awaitEndOfStream() {
        val startNs = System.nanoTime()
        while (!endOfStream.await(250, TimeUnit.MILLISECONDS)) {
            val nowNs = System.nanoTime()
            val idleNs = nowNs - max(startNs, lastFrameArrivalNs)
            if (idleNs > 2_000_000_000L || nowNs - startNs > 20_000_000_000L) return
        }
    }

    private fun createVideoEncoder(): MediaCodec {
        // Try the requested setup first, then progressively safer ones.
        val attempts = buildList {
            val mime = if (settings.hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            add(Attempt(mime, settings.shortSide, settings.fps, highProfile = true))
            add(Attempt(mime, settings.shortSide, settings.fps, highProfile = false))
            add(Attempt(MediaFormat.MIMETYPE_VIDEO_AVC, 720, 30, highProfile = false))
        }
        var lastError: Exception? = null
        for (attempt in attempts) {
            var codec: MediaCodec? = null
            try {
                codec = MediaCodec.createEncoderByType(attempt.mime)
                val format = buildFormat(codec, attempt)
                codec.setCallback(videoCallback, Handler(encoderThread.looper))
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return codec
            } catch (e: Exception) {
                Log.w(TAG, "Encoder setup failed for $attempt", e)
                lastError = e
                quietly { codec?.release() }
            }
        }
        throw lastError ?: IllegalStateException("No video encoder available")
    }

    private fun buildFormat(codec: MediaCodec, attempt: Attempt): MediaFormat {
        val caps = codec.codecInfo.getCapabilitiesForType(attempt.mime)
        val video = caps.videoCapabilities ?: throw IllegalStateException("Not a video encoder")

        // Scale so the short side matches the request (never upscale), then make sure
        // the encoder can take it, shrinking to its limits if it can't.
        val screenShort = min(screenWidth, screenHeight)
        var scale = if (attempt.shortSide in 1 until screenShort) attempt.shortSide.toDouble() / screenShort else 1.0
        var width = alignDown(screenWidth * scale, video.widthAlignment)
        var height = alignDown(screenHeight * scale, video.heightAlignment)
        if (!video.isSizeSupported(width, height)) {
            scale = min(
                scale,
                min(
                    video.supportedWidths.upper.toDouble() / screenWidth,
                    video.supportedHeights.upper.toDouble() / screenHeight,
                ),
            )
            width = alignDown(screenWidth * scale, video.widthAlignment)
            height = alignDown(screenHeight * scale, video.heightAlignment)
        }

        var fps = attempt.fps
        if (video.isSizeSupported(width, height)) {
            val maxFps = video.getSupportedFrameRatesFor(width, height).upper.toInt()
            if (maxFps in 1 until fps) fps = maxFps
        }

        // Bitrate from pixel throughput. 60 fps doesn't need double: consecutive frames are more alike.
        val frameFactor = if (fps > 30) 45 else 30
        val codecFactor = if (attempt.mime == MediaFormat.MIMETYPE_VIDEO_HEVC) 0.65f else 1f
        val wanted = (width.toLong() * height * frameFactor * settings.bitsPerPixel * codecFactor).toInt()
        val bitRate = video.bitrateRange.clamp(max(wanted, 500_000))

        videoWidth = width
        videoHeight = height
        val codecName = if (attempt.mime == MediaFormat.MIMETYPE_VIDEO_HEVC) "HEVC" else "H.264"
        summary = String.format(
            Locale.US, "%dx%d %dfps %.1fMbps %s", width, height, fps, bitRate / 1_000_000f, codecName,
        )

        return MediaFormat.createVideoFormat(attempt.mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            // Phones run their screens at 90/120 Hz; don't encode more frames than asked for.
            setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
            // A still screen produces no frames at all; repeat the last one once so the
            // encoder flushes it at full quality instead of sitting on it.
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            if (attempt.highProfile && attempt.mime == MediaFormat.MIMETYPE_VIDEO_AVC) {
                // High profile compresses noticeably better than the Baseline default.
                val high = caps.profileLevels
                    .filter { it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh }
                    .maxByOrNull { it.level }
                if (high != null) {
                    setInteger(MediaFormat.KEY_PROFILE, high.profile)
                    setInteger(MediaFormat.KEY_LEVEL, high.level)
                }
            }
        }
    }

    private val videoCallback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
            // Unused: input arrives through the Surface.
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            if (videoTrack < 0) videoTrack = sink.addTrack(format)
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            try {
                val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                if (!isConfig && info.size > 0) {
                    codec.getOutputBuffer(index)?.let { sink.write(videoTrack, it, info) }
                    val nowNs = System.nanoTime()
                    lastFramePtsUs = info.presentationTimeUs
                    lastFrameArrivalNs = nowNs
                    minOffsetUs = min(minOffsetUs, nowNs / 1000 - info.presentationTimeUs)
                }
                codec.releaseOutputBuffer(index, false)
            } catch (e: IllegalStateException) {
                // The codec was stopped while this callback was in flight.
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) endOfStream.countDown()
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            Log.e(TAG, "Video encoder error", e)
            endOfStream.countDown()
            onError()
        }
    }

    private data class Attempt(val mime: String, val shortSide: Int, val fps: Int, val highProfile: Boolean)

    private companion object {
        const val TAG = "ScreenRecorder"

        /** Rounds down to the encoder's alignment (at least 2: chroma is subsampled). */
        fun alignDown(value: Double, alignment: Int): Int {
            val step = max(2, alignment)
            return max(step, value.toInt() / step * step)
        }

        inline fun quietly(block: () -> Unit): Boolean = try {
            block()
            true
        } catch (e: Exception) {
            Log.w(TAG, "Cleanup step failed", e)
            false
        }
    }
}
