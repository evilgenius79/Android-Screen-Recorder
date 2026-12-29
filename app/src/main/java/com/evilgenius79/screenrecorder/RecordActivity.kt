package com.evilgenius79.screenrecorder

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle

/**
 * Invisible activity that toggles recording.
 *
 * Starting a recording needs an Activity: the runtime-permission prompts and the
 * system's "start recording?" dialog can only be shown from one. This one has no
 * UI of its own, so from the Quick Settings tile it feels like the tile did it.
 */
class RecordActivity : Activity() {

    private var requesting = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (RecorderService.isRecording) {
            RecorderService.stop()
            finish()
            return
        }
        requesting = true
        RecorderService.setRequesting(true)
        if (savedInstanceState != null) return // Recreated while a system dialog is still open.

        val missing = buildList {
            if (Settings.load(this@RecordActivity).audio != Settings.AUDIO_NONE && !granted(Manifest.permission.RECORD_AUDIO)) {
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (missing.isEmpty()) requestCapture() else requestPermissions(missing.toTypedArray(), REQUEST_PERMISSIONS)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        // Both permissions are optional: without them we record with no audio / no notification.
        requestCapture()
    }

    private fun requestCapture() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        val prompt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && Settings.entireScreenOnly(this)) {
            // One less step: go straight to "record entire screen" instead of the app/screen chooser.
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        @Suppress("DEPRECATION") // The framework API is fine here; this app has no AndroidX dependency.
        startActivityForResult(prompt, REQUEST_CAPTURE)
    }

    @Deprecated("Deprecated in the framework in favour of the AndroidX Activity Result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQUEST_CAPTURE && resultCode == RESULT_OK && data != null) {
            RecorderService.start(this, resultCode, data)
        }
        finish()
    }

    override fun onDestroy() {
        if (requesting) RecorderService.setRequesting(false)
        super.onDestroy()
    }

    private fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private companion object {
        const val REQUEST_PERMISSIONS = 1
        const val REQUEST_CAPTURE = 2
    }
}
