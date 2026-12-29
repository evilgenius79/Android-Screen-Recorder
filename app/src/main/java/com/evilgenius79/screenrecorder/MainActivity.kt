package com.evilgenius79.screenrecorder

import android.app.Activity
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.Toast

/** Settings screen with a start/stop button. */
class MainActivity : Activity() {

    private lateinit var recordButton: Button
    private val refresh: () -> Unit = { updateRecordButton() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        padForSystemBars(findViewById(R.id.content))

        recordButton = findViewById(R.id.record)
        recordButton.setOnClickListener {
            if (RecorderService.isRecording) {
                RecorderService.stop()
            } else {
                startActivity(Intent(this, RecordActivity::class.java))
            }
        }

        bind(R.id.resolution, R.array.resolutions, Settings.KEY_RESOLUTION)
        bind(R.id.fps, R.array.frame_rates, Settings.KEY_FPS)
        bind(R.id.quality, R.array.qualities, Settings.KEY_QUALITY)
        bind(R.id.audio, R.array.audio_sources, Settings.KEY_AUDIO)
        bind(R.id.codec, R.array.codecs, Settings.KEY_CODEC)
        bind(R.id.capture, R.array.capture_modes, Settings.KEY_CAPTURE)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Recording a single app only exists on Android 14+.
            findViewById<View>(R.id.capture).visibility = View.GONE
            findViewById<View>(R.id.capture_label).visibility = View.GONE
        }

        val addTile = findViewById<Button>(R.id.add_tile)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            addTile.setOnClickListener { requestTile() }
        } else {
            // Before Android 13 a tile can only be added by hand from the Quick Settings editor.
            addTile.visibility = View.GONE
        }
    }

    override fun onStart() {
        super.onStart()
        RecorderService.addListener(refresh)
        updateRecordButton()
    }

    override fun onStop() {
        RecorderService.removeListener(refresh)
        super.onStop()
    }

    private fun updateRecordButton() {
        recordButton.setText(if (RecorderService.isRecording) R.string.stop_recording else R.string.start_recording)
    }

    /** Wires a spinner to a stored setting. */
    private fun bind(spinnerId: Int, entries: Int, key: String) {
        val prefs = Settings.prefs(this)
        val spinner = findViewById<Spinner>(spinnerId)
        spinner.adapter = ArrayAdapter.createFromResource(this, entries, android.R.layout.simple_spinner_item).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spinner.setSelection(Settings.index(prefs, key).coerceIn(0, spinner.adapter.count - 1))
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                prefs.edit().putInt(key, position).apply()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    /** Asks the system to offer our tile to the user (Android 13+). */
    private fun requestTile() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        getSystemService(StatusBarManager::class.java).requestAddTileService(
            ComponentName(this, RecordTileService::class.java),
            getString(R.string.tile_label),
            Icon.createWithResource(this, R.drawable.ic_record),
            mainExecutor,
        ) { result ->
            if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) {
                Toast.makeText(this, R.string.toast_tile_exists, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** Apps are drawn edge to edge on Android 15+, so keep the content clear of the system bars. */
    private fun padForSystemBars(content: View) {
        val base = content.paddingLeft
        content.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(base + bars.left, base + bars.top, base + bars.right, base + bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                view.setPadding(
                    base + insets.systemWindowInsetLeft, base + insets.systemWindowInsetTop,
                    base + insets.systemWindowInsetRight, base + insets.systemWindowInsetBottom,
                )
            }
            insets
        }
    }
}
