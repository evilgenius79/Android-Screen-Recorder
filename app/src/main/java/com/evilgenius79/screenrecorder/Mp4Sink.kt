package com.evilgenius79.screenrecorder

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.FileDescriptor
import java.nio.ByteBuffer

/**
 * Thread-safe wrapper around [MediaMuxer].
 *
 * MediaMuxer can only start once every track has been added, but the encoders
 * announce their formats at different times. Samples that arrive before the
 * muxer has started are copied and held, then flushed in order.
 */
class Mp4Sink(fd: FileDescriptor, private var expectedTracks: Int) {

    private class Pending(val track: Int, val data: ByteBuffer, val info: MediaCodec.BufferInfo)

    private val muxer = MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val pending = ArrayList<Pending>()
    private var addedTracks = 0
    private var started = false
    private var stopped = false
    private var wroteSamples = false

    @Synchronized
    fun addTrack(format: MediaFormat): Int {
        if (started || stopped) return -1
        val track = muxer.addTrack(format)
        addedTracks++
        startIfReady()
        return track
    }

    /** Call when a track that was planned will never arrive (e.g. audio failed to start). */
    @Synchronized
    fun dropExpectedTrack() {
        if (started || stopped) return
        expectedTracks--
        startIfReady()
    }

    @Synchronized
    fun write(track: Int, data: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (stopped || track < 0 || info.size <= 0) return
        if (!started) {
            val copy = ByteBuffer.allocate(info.size)
            data.limit(info.offset + info.size)
            data.position(info.offset)
            copy.put(data).flip()
            val copyInfo = MediaCodec.BufferInfo()
            copyInfo.set(0, info.size, info.presentationTimeUs, info.flags)
            pending += Pending(track, copy, copyInfo)
            return
        }
        muxer.writeSampleData(track, data, info)
        wroteSamples = true
    }

    /**
     * Makes a track's last sample last until [endTimeUs]. Without this, MP4 gives the final
     * frame the same duration as the one before it, so a recording that ends on a still
     * screen would come out shorter than it really was.
     */
    @Synchronized
    fun endTrack(track: Int, endTimeUs: Long) {
        if (!started || stopped || track < 0) return
        val info = MediaCodec.BufferInfo()
        info.set(0, 0, endTimeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        try {
            muxer.writeSampleData(track, ByteBuffer.allocate(0), info)
        } catch (e: Exception) {
            Log.w(TAG, "Could not mark the end of track $track", e)
        }
    }

    /** Finalizes the file. Returns true if a playable file was written. */
    @Synchronized
    fun stop(): Boolean {
        if (stopped) return false
        stopped = true
        pending.clear()
        var ok = false
        try {
            if (started) {
                muxer.stop()
                ok = wroteSamples
            }
        } catch (e: Exception) {
            Log.w(TAG, "Muxer stop failed", e)
        }
        try {
            muxer.release()
        } catch (e: Exception) {
            Log.w(TAG, "Muxer release failed", e)
        }
        return ok
    }

    private fun startIfReady() {
        if (started || addedTracks == 0 || addedTracks < expectedTracks) return
        muxer.start()
        started = true
        for (p in pending) {
            muxer.writeSampleData(p.track, p.data, p.info)
            wroteSamples = true
        }
        pending.clear()
    }

    private companion object {
        const val TAG = "Mp4Sink"
    }
}
