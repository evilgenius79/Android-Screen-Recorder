package com.evilgenius79.screenrecorder

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.ImageView
import kotlin.math.abs

/**
 * Shows a small draggable button on top of other apps: tap to start recording, tap to stop.
 *
 * Android has no way for a normal app to leave one of its windows out of a screen capture,
 * so while the screen is being captured the button does one of three things (user's choice):
 * marks its window "secure", which makes the system paint it black in the video while it
 * stays visible on the screen; stays as it is and gets recorded; or hides until the end.
 */
class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private var button: ImageView? = null
    private lateinit var params: WindowManager.LayoutParams
    private val refresh: () -> Unit = { update() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        becomeForeground()
        if (!android.provider.Settings.canDrawOverlays(this)) {
            Log.w(TAG, "No permission to draw over other apps")
            stopSelf()
            return
        }
        showButton()
        RecorderService.addListener(refresh)
        update()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_TURN_OFF) {
            Settings.prefs(this).edit().putBoolean(Settings.KEY_FLOATING, false).apply()
            stopSelf()
            return START_NOT_STICKY
        }
        if (button == null) return START_NOT_STICKY // No permission; already stopping.
        update() // Settings may have changed.
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        RecorderService.removeListener(refresh)
        button?.let {
            try {
                windowManager.removeView(it)
            } catch (e: Exception) {
                Log.w(TAG, "Removing the button failed", e)
            }
        }
        button = null
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // The screen may have rotated: keep the button on it.
        val view = button ?: return
        clampToScreen()
        windowManager.updateViewLayout(view, params)
    }

    // ---- the button ----

    @SuppressLint("ClickableViewAccessibility") // performClick() is called from the touch handler.
    private fun showButton() {
        // Windows should be created from a window context on Android 11+, not from the Service itself.
        val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val windowContext: Context = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        } else {
            this
        }
        windowManager = windowContext.getSystemService(WindowManager::class.java)

        val size = resources.getDimensionPixelSize(R.dimen.floating_button)
        val prefs = Settings.prefs(this)
        params = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // Never takes keyboard focus, and touches outside it go to the app underneath.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            // Position in whole-display coordinates: don't shift for system bars or a camera cutout.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            gravity = Gravity.TOP or Gravity.START
            val screen = screenSize()
            x = prefs.getInt(Settings.KEY_FLOATING_X, screen.x - size)
            y = prefs.getInt(Settings.KEY_FLOATING_Y, screen.y / 3)
            title = "Screen Recorder button"
        }
        clampToScreen()

        val view = ImageView(windowContext).apply {
            val padding = size / 4
            setPadding(padding, padding, padding, padding)
            contentDescription = getString(R.string.start_recording)
        }
        view.setOnClickListener { toggleRecording() }
        view.setOnTouchListener(DragListener())
        windowManager.addView(view, params)
        button = view
    }

    private fun toggleRecording() {
        when {
            RecorderService.isRecording -> RecorderService.stop()
            // Ignore taps while a start is already under way or the last recording is still saving.
            RecorderService.isActive || RecorderService.isRequesting -> Unit
            else -> startActivity(Intent(this, RecordActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    /** Applies the current recording state and the user's chosen mode to the button. */
    private fun update() {
        val view = button ?: return
        val recording = RecorderService.isRecording
        view.setImageResource(if (recording) R.drawable.ic_stop else R.drawable.ic_record)
        view.setBackgroundResource(if (recording) R.drawable.floating_button_recording else R.drawable.floating_button)
        view.contentDescription = getString(if (recording) R.string.stop_recording else R.string.start_recording)

        // "Capturing" starts with the prompt and ends only once capture has fully shut down,
        // so the button is already out of the picture for the very first and last frames.
        val capturing = RecorderService.isActive || RecorderService.isRequesting
        val mode = Settings.index(Settings.prefs(this), Settings.KEY_FLOATING_MODE)

        view.visibility = if (capturing && mode == Settings.FLOATING_HIDDEN) View.GONE else View.VISIBLE

        val secure = capturing && mode == Settings.FLOATING_BLACKOUT
        val flags = if (secure) {
            params.flags or WindowManager.LayoutParams.FLAG_SECURE
        } else {
            params.flags and WindowManager.LayoutParams.FLAG_SECURE.inv()
        }
        if (flags != params.flags) {
            params.flags = flags
            windowManager.updateViewLayout(view, params)
        }
    }

    /** Drag to move, tap to click. */
    private inner class DragListener : View.OnTouchListener {
        private val slop = ViewConfiguration.get(this@OverlayService).scaledTouchSlop
        private var downRawX = 0f
        private var downRawY = 0f
        private var startX = 0
        private var startY = 0
        private var dragging = false

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) dragging = true
                    if (dragging) {
                        params.x = startX + dx.toInt()
                        params.y = startY + dy.toInt()
                        clampToScreen()
                        windowManager.updateViewLayout(view, params)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        Settings.prefs(this@OverlayService).edit()
                            .putInt(Settings.KEY_FLOATING_X, params.x)
                            .putInt(Settings.KEY_FLOATING_Y, params.y)
                            .apply()
                    } else {
                        view.performClick()
                    }
                }
            }
            return true
        }
    }

    private fun clampToScreen() {
        val screen = screenSize()
        params.x = params.x.coerceIn(0, maxOf(0, screen.x - params.width))
        params.y = params.y.coerceIn(0, maxOf(0, screen.y - params.height))
    }

    private fun screenSize(): Point {
        val size = Point()
        @Suppress("DEPRECATION") // Full display size in its current rotation, on every API level we support.
        getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(size)
        return size
    }

    // ---- staying alive ----

    /** A foreground service keeps the button from being killed in the background. */
    private fun becomeForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel_floating), NotificationManager.IMPORTANCE_MIN),
        )
        val immutable = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), immutable)
        val turnOff = PendingIntent.getService(
            this, 1, Intent(this, OverlayService::class.java).setAction(ACTION_TURN_OFF), immutable,
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_record)
            .setContentTitle(getString(R.string.notification_floating))
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_stop), getString(R.string.action_turn_off), turnOff,
                ).build(),
            )
            .build()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION, notification)
            }
        } catch (e: Exception) {
            // Can be refused when the system restarts us in the background. The button still
            // works; it is just less protected from being cleaned up.
            Log.w(TAG, "Running without foreground status", e)
        }
    }

    companion object {
        private const val TAG = "OverlayService"
        private const val ACTION_TURN_OFF = "com.evilgenius79.screenrecorder.FLOATING_OFF"
        private const val CHANNEL = "floating"
        private const val NOTIFICATION = 3

        /** True while the floating button is showing. */
        @Volatile
        var running = false
            private set

        /** Shows the button, or refreshes it after a settings change. Needs the overlay permission. */
        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, OverlayService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "Could not start the floating button", e)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, OverlayService::class.java))
        }
    }
}
