package com.example.shakeflashlight

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)

        fun pad(v: Int) = (v * resources.displayMetrics.density).toInt()

        val info = TextView(this).apply {
            text = "Shake hard 3 times: flashlight\n" +
                "Tap back once: screenshot\n" +
                "Tap back twice: play / pause music"
            textSize = 16f
            setPadding(0, 0, 0, pad(16))
        }

        val shakeSwitch = SwitchCompat(this).apply {
            text = "Shake for flashlight"
            isChecked = prefs.getBoolean("shake_light", true)
            setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("shake_light", on).apply() }
        }
        val tapSwitch = SwitchCompat(this).apply {
            text = "Back tap (screenshot + music)"
            isChecked = prefs.getBoolean("tap_actions", true)
            setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("tap_actions", on).apply() }
        }

        // Tap sensitivity slider: 1 (hard taps only) to 10 (very sensitive)
        val sensLabel = TextView(this).apply {
            setPadding(0, pad(16), 0, 0)
        }
        val sensBar = SeekBar(this).apply {
            max = 9
            progress = prefs.getInt("tap_sensitivity", 6).coerceIn(1, 10) - 1
        }
        fun updateLabel(value: Int) {
            sensLabel.text = "Tap sensitivity: $value / 10  (higher = easier to trigger)"
        }
        updateLabel(sensBar.progress + 1)
        sensBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                val value = progress + 1
                updateLabel(value)
                prefs.edit().putInt("tap_sensitivity", value).apply()
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })

        val start = Button(this).apply { text = "Start" }
        val stop = Button(this).apply { text = "Stop" }
        val access = Button(this).apply { text = "Enable screenshot permission" }

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad(24), pad(24), pad(24), pad(24))
            addView(info)
            addView(shakeSwitch)
            addView(tapSwitch)
            addView(sensLabel)
            addView(sensBar)
            addView(start)
            addView(stop)
            addView(access)
        })

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1
            )
        }

        start.setOnClickListener {
            ContextCompat.startForegroundService(this, Intent(this, GestureService::class.java))
        }
        stop.setOnClickListener {
            stopService(Intent(this, GestureService::class.java))
        }
        access.setOnClickListener {
            // Turn on "Gesture Control" under Installed apps / Downloaded apps
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
    }
}