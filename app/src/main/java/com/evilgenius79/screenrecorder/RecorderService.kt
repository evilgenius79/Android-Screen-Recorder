package com.evilgenius79.screenrecorder

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

/**
 * Foreground service that owns a recording from start to finish.
 *
 * Android requires screen capture to run inside a foreground service of type
 * `mediaProjection`, started only after the user has accepted the capture prompt.
 */
class RecorderService : Service() {

    private enum class State { IDLE, STARTING, RECORDING, STOPPING }

    /** Everything that belongs to one recording. */
    private class Session(
        val projection: MediaProjection,
        val recorder: ScreenRecorder,
        val uri: Uri,
        val file: ParcelFileDescriptor,
        val name: String,
    )

    private val mainHandler = Handler(Looper.getMainLooper())

    // Encoder setup and MP4 finalizing can take a moment on slow phones, so they run here
    // instead of on the main thread. One thread keeps start and stop strictly in order.
    private val worker = Executors.newSingleThreadExecutor()

    // Main thread only.
    private var state = State.IDLE
    private var session: Session? = null
    private var stopRequested = false

    private val projectionCallback = object : MediaProjection.Callback() {
        // The system ended the capture: status-bar chip, screen lock, another app casting, ...
        override fun onStop() = stopRecording()
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_RECORDING, getString(R.string.channel_recording), NotificationManager.IMPORTANCE_LOW),
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_SAVED, getString(R.string.channel_saved), NotificationManager.IMPORTANCE_LOW),
        )
    }

    override fun onDestroy() {
        instance = null
        setRecording(false)
        setActive(false)
        worker.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startRecording(intent)
            ACTION_STOP -> stopRecording()
            ACTION_DELETE -> {
                intent.data?.let { uri ->
                    try {
                        contentResolver.delete(uri, null, null)
                    } catch (e: Exception) {
                        Log.w(TAG, "Could not delete $uri", e)
                    }
                }
                getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_SAVED)
                stopIfIdle()
            }
            else -> stopIfIdle()
        }
        return START_NOT_STICKY
    }

    // ---- start ----

    private fun startRecording(intent: Intent) {
        val settings = Settings.load(this)
        val canRecordAudio = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        var useMic = settings.wantsMic && canRecordAudio

        // Must become a foreground service before touching MediaProjection (and within 5 s of launch).
        val notification = recordingNotification()
        try {
            startForeground(NOTIFICATION_RECORDING, notification, serviceTypes(useMic))
        } catch (e: Exception) {
            if (!useMic) return failToStart(e)
            // The microphone type can be refused (e.g. started from the background); record without it.
            Log.w(TAG, "Microphone foreground type refused", e)
            useMic = false
            try {
                startForeground(NOTIFICATION_RECORDING, notification, serviceTypes(false))
            } catch (e2: Exception) {
                return failToStart(e2)
            }
        }

        if (state != State.IDLE) return // Already busy; the extra consent token is simply unused.

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val resultData = intent.parcelable<Intent>(EXTRA_RESULT_DATA)
            ?: return failToStart(IllegalStateException("Missing screen capture permission"))
        val effective = Settings(
            settings.shortSide, settings.fps, settings.bitsPerPixel,
            audio = when {
                !canRecordAudio -> Settings.AUDIO_NONE
                settings.audio == Settings.AUDIO_BOTH && !useMic -> Settings.AUDIO_DEVICE
                settings.audio == Settings.AUDIO_MIC && !useMic -> Settings.AUDIO_NONE
                else -> settings.audio
            },
            hevc = settings.hevc,
        )

        state = State.STARTING
        stopRequested = false
        setRecording(true)
        worker.execute {
            try {
                val opened = openSession(resultCode, resultData, effective)
                mainHandler.post {
                    session = opened
                    state = State.RECORDING
                    Log.i(TAG, "Recording ${opened.recorder.summary}, audio=${opened.recorder.hasAudio} -> ${opened.name}")
                    if (settings.audio != Settings.AUDIO_NONE && !opened.recorder.hasAudio) toast(R.string.toast_no_audio)
                    if (stopRequested) stopRecording()
                }
            } catch (e: Exception) {
                mainHandler.post { failToStart(e) }
            }
        }
    }

    /** Worker thread: sets up capture and starts encoding. Cleans up after itself on failure. */
    private fun openSession(resultCode: Int, resultData: Intent, settings: Settings): Session {
        var projection: MediaProjection? = null
        var uri: Uri? = null
        var file: ParcelFileDescriptor? = null
        try {
            projection = getSystemService(MediaProjectionManager::class.java)
                .getMediaProjection(resultCode, resultData)
                ?: throw IllegalStateException("Screen capture was not granted")
            // Required before createVirtualDisplay() on Android 14+.
            projection.registerCallback(projectionCallback, mainHandler)

            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION") // Still the simplest way to get the full display size from a Service.
            getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(metrics)

            // New video in Movies/ScreenRecorder, hidden from other apps until it is finished.
            val name = "Screen_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ScreenRecorder")
                put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            uri = contentResolver.insert(collection, values)
                ?: throw IllegalStateException("Could not create the video file")
            file = contentResolver.openFileDescriptor(uri, "rw")
                ?: throw IllegalStateException("Could not open the video file")

            val recorder = ScreenRecorder(
                projection, settings, metrics.widthPixels, metrics.heightPixels, metrics.densityDpi,
                recordAudio = settings.audio != Settings.AUDIO_NONE,
                output = file.fileDescriptor,
                onError = { mainHandler.post { stopRecording() } },
            )
            recorder.start()
            return Session(projection, recorder, uri, file, name)
        } catch (e: Exception) {
            closeSession(projection, file, uri, keep = false)
            throw e
        }
    }

    private fun serviceTypes(withMic: Boolean): Int {
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (withMic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        return types
    }

    private fun failToStart(error: Exception) {
        Log.e(TAG, "Could not start recording", error)
        Toast.makeText(
            this, getString(R.string.toast_start_failed, error.message ?: error.javaClass.simpleName), Toast.LENGTH_LONG,
        ).show()
        if (state == State.STARTING) state = State.IDLE
        if (state == State.IDLE) becomeIdle()
    }

    // ---- stop ----

    private fun stopRecording() {
        when (state) {
            State.IDLE -> stopIfIdle()
            State.STARTING -> stopRequested = true // Finish starting first, then stop cleanly.
            State.STOPPING -> Unit
            State.RECORDING -> {
                val current = session ?: return
                state = State.STOPPING
                setRecording(false)
                worker.execute {
                    val saved = current.recorder.stop()
                    closeSession(current.projection, current.file, current.uri, keep = saved)
                    mainHandler.post {
                        if (saved) showSavedNotification(current.uri, current.name) else toast(R.string.toast_failed)
                        session = null
                        state = State.IDLE
                        becomeIdle()
                    }
                }
            }
        }
    }

    /** Releases capture and either publishes the finished video or removes the unusable file. */
    private fun closeSession(projection: MediaProjection?, file: ParcelFileDescriptor?, uri: Uri?, keep: Boolean) {
        if (projection != null) {
            projection.unregisterCallback(projectionCallback)
            try {
                projection.stop()
            } catch (e: Exception) {
                Log.w(TAG, "Projection stop failed", e)
            }
        }
        try {
            file?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Closing output failed", e)
        }
        if (uri == null) return
        try {
            if (keep) {
                val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                contentResolver.update(uri, values, null, null)
            } else {
                contentResolver.delete(uri, null, null)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Updating MediaStore failed", e)
        }
    }

    private fun becomeIdle() {
        setRecording(false)
        setActive(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stopIfIdle() {
        if (state == State.IDLE) stopSelf()
    }

    // ---- notifications ----

    private fun recordingNotification(): Notification {
        val stop = PendingIntent.getService(
            this, 0, Intent(this, RecorderService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = Notification.Builder(this, CHANNEL_RECORDING)
            .setSmallIcon(R.drawable.ic_record)
            .setColor(getColor(R.color.record_red))
            .setContentTitle(getString(R.string.notification_recording))
            .setContentText(getString(R.string.notification_tap_to_stop))
            .setContentIntent(stop)
            .setOngoing(true)
            .setUsesChronometer(true)
            .setWhen(System.currentTimeMillis())
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_stop), getString(R.string.action_stop), stop,
                ).build(),
            )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Show right away instead of after the default 10 s foreground-service delay.
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    private fun showSavedNotification(uri: Uri, name: String) {
        val immutable = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "video/mp4")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        val send = Intent(Intent.ACTION_SEND)
            .setType("video/mp4")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(null, uri)
        val share = Intent.createChooser(send, getString(R.string.action_share))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val delete = Intent(this, RecorderService::class.java).setAction(ACTION_DELETE).setData(uri)

        val notification = Notification.Builder(this, CHANNEL_SAVED)
            .setSmallIcon(R.drawable.ic_record)
            .setContentTitle(getString(R.string.notification_saved))
            .setContentText(name)
            .setContentIntent(PendingIntent.getActivity(this, 1, view, immutable))
            .setAutoCancel(true)
            .addAction(action(R.string.action_share, PendingIntent.getActivity(this, 2, share, immutable)))
            .addAction(action(R.string.action_delete, PendingIntent.getService(this, 3, delete, immutable)))
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_SAVED, notification)
    }

    private fun action(label: Int, intent: PendingIntent) =
        Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_record), getString(label), intent).build()

    private fun toast(message: Int) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private inline fun <reified T> Intent.parcelable(key: String): T? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(key, T::class.java)
        } else {
            @Suppress("DEPRECATION")
            getParcelableExtra(key)
        }

    companion object {
        private const val TAG = "RecorderService"
        private const val ACTION_START = "com.evilgenius79.screenrecorder.START"
        private const val ACTION_STOP = "com.evilgenius79.screenrecorder.STOP"
        private const val ACTION_DELETE = "com.evilgenius79.screenrecorder.DELETE"
        private const val EXTRA_RESULT_CODE = "resultCode"
        private const val EXTRA_RESULT_DATA = "resultData"
        private const val CHANNEL_RECORDING = "recording"
        private const val CHANNEL_SAVED = "saved"
        private const val NOTIFICATION_RECORDING = 1
        private const val NOTIFICATION_SAVED = 2

        private var instance: RecorderService? = null
        private val listeners = CopyOnWriteArraySet<() -> Unit>()

        /** True from the moment a recording is starting until Stop is requested. */
        @Volatile
        var isRecording = false
            private set

        /**
         * True from the moment a recording is handed to the service until capture has completely
         * shut down. Wider than [isRecording] on both ends: it covers encoder start-up and the
         * final flush, when the screen is (or may still be) being captured.
         */
        @Volatile
        var isActive = false
            private set

        /** True while [RecordActivity] is showing the permission / capture prompts. */
        @Volatile
        var isRequesting = false
            private set

        /** Listeners are called on the main thread whenever any of the state above changes. */
        fun addListener(listener: () -> Unit) = listeners.add(listener)
        fun removeListener(listener: () -> Unit) = listeners.remove(listener)

        /** Starts recording with the result of the system's screen-capture prompt. */
        fun start(context: Context, resultCode: Int, resultData: Intent) {
            // Marked active before the service even launches, so the floating button can get
            // out of the picture with no gap between the prompt closing and capture starting.
            setActive(true)
            try {
                context.startForegroundService(
                    Intent(context, RecorderService::class.java)
                        .setAction(ACTION_START)
                        .putExtra(EXTRA_RESULT_CODE, resultCode)
                        .putExtra(EXTRA_RESULT_DATA, resultData),
                )
            } catch (e: Exception) {
                Log.e(TAG, "Could not launch the recorder service", e)
                setActive(false)
            }
        }

        /** Called by [RecordActivity] as its prompts open and close. Main thread. */
        fun setRequesting(requesting: Boolean) {
            if (isRequesting == requesting) return
            isRequesting = requesting
            listeners.forEach { it() }
        }

        /** Stops the current recording, if any. Call on the main thread. */
        fun stop() {
            instance?.stopRecording()
        }

        private fun setRecording(recording: Boolean) {
            if (isRecording == recording) return
            isRecording = recording
            listeners.forEach { it() }
        }

        private fun setActive(active: Boolean) {
            if (isActive == active) return
            isActive = active
            listeners.forEach { it() }
        }
    }
}
