package com.evilgenius79.screenrecorder

import android.content.Context
import android.content.SharedPreferences

/** Recording options. Each is stored as the selected index of its spinner. */
class Settings(
    /** Short side of the video in pixels, or 0 for the screen's native size. */
    val shortSide: Int,
    val fps: Int,
    /** Bits per pixel per frame; drives the bitrate. */
    val bitsPerPixel: Float,
    val audio: Int,
    val hevc: Boolean,
) {
    val wantsMic get() = audio == AUDIO_MIC || audio == AUDIO_BOTH
    val wantsDeviceAudio get() = audio == AUDIO_DEVICE || audio == AUDIO_BOTH

    companion object {
        const val KEY_RESOLUTION = "resolution"
        const val KEY_FPS = "fps"
        const val KEY_QUALITY = "quality"
        const val KEY_AUDIO = "audio"
        const val KEY_CODEC = "codec"
        const val KEY_CAPTURE = "capture"
        const val KEY_FLOATING = "floating"
        const val KEY_FLOATING_MODE = "floating_mode"
        const val KEY_FLOATING_X = "floating_x"
        const val KEY_FLOATING_Y = "floating_y"

        /** What the floating button does while the screen is being captured. */
        const val FLOATING_BLACKOUT = 0
        const val FLOATING_VISIBLE = 1
        const val FLOATING_HIDDEN = 2

        const val AUDIO_NONE = 0
        const val AUDIO_MIC = 1
        const val AUDIO_DEVICE = 2
        const val AUDIO_BOTH = 3

        // Defaults: native resolution, 30 fps, medium quality, device audio, H.264.
        val DEFAULTS = mapOf(
            KEY_RESOLUTION to 0,
            KEY_FPS to 0,
            KEY_QUALITY to 1,
            KEY_AUDIO to AUDIO_DEVICE,
            KEY_CODEC to 0,
            KEY_CAPTURE to 0,
            KEY_FLOATING_MODE to FLOATING_BLACKOUT,
        )

        private val SHORT_SIDES = intArrayOf(0, 1080, 720, 480)
        private val FRAME_RATES = intArrayOf(30, 60)
        private val BITS_PER_PIXEL = floatArrayOf(0.2f, 0.1f, 0.05f)

        fun prefs(context: Context): SharedPreferences =
            context.getSharedPreferences("settings", Context.MODE_PRIVATE)

        fun index(prefs: SharedPreferences, key: String): Int =
            prefs.getInt(key, DEFAULTS.getValue(key))

        /** True to skip Android 14's "one app or entire screen" chooser and always capture the screen. */
        fun entireScreenOnly(context: Context): Boolean = index(prefs(context), KEY_CAPTURE) == 0

        fun load(context: Context): Settings {
            val p = prefs(context)
            return Settings(
                shortSide = SHORT_SIDES.getOrElse(index(p, KEY_RESOLUTION)) { 0 },
                fps = FRAME_RATES.getOrElse(index(p, KEY_FPS)) { 30 },
                bitsPerPixel = BITS_PER_PIXEL.getOrElse(index(p, KEY_QUALITY)) { 0.1f },
                audio = index(p, KEY_AUDIO).coerceIn(AUDIO_NONE, AUDIO_BOTH),
                hevc = index(p, KEY_CODEC) == 1,
            )
        }
    }
}
