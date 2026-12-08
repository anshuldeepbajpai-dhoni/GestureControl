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
            text = "Shake twice: flashlight\n" +
                "Tap back once: play / pause music\n" +
                "Tap back twice: screenshot"
            textSize = 16f
            setPadding(0, 0, 0, pad(16))
        }

        val shakeSwitch = SwitchCompat(this).apply {
            text = "Shake for flashlight"
            isChecked = prefs.getBoolean("shake_light", true)
            setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("shake_light", on).apply() }
        }
        val tapSwitch = SwitchCompat(this).apply {
            text = "Back tap (music + screenshot)"
            isChecked = prefs.getBoolean("tap_actions", true)
            setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("tap_actions", on).apply() }
        }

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
