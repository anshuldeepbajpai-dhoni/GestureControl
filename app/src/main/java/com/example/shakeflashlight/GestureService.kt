package com.example.shakeflashlight

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.widget.Toast
import androidx.core.app.NotificationCompat
import kotlin.math.abs
import kotlin.math.sqrt

class GestureService : Service(), SensorEventListener {

    companion object {
        // ---- Shake (flashlight) ----
        private const val SHAKE_MIN = 13f          // m/s^2, lower = more sensitive
        private const val SHAKE_WINDOW_MS = 800L   // two shakes must happen within this
        private const val SHAKE_GAP_MS = 150L
        private const val SHAKE_COOLDOWN_MS = 1000L

        // ---- Back tap (music + screenshot) ----
        private const val TAP_MIN = 5f             // lower = more sensitive
        private const val QUIET_LIMIT = 2.5f       // phone must be still before a tap
        private const val QUIET_MS = 120L
        private const val AFTER_SHAKE_BLOCK_MS = 700L
        private const val MULTI_TAP_WINDOW_MS = 450L
    }

    private lateinit var sensorManager: SensorManager
    private lateinit var cameraManager: CameraManager
    private lateinit var audioManager: AudioManager
    private lateinit var prefs: SharedPreferences
    private val handler = Handler(Looper.getMainLooper())

    private var cameraId: String? = null
    private var torchOn = false
    private lateinit var torchCallback: CameraManager.TorchCallback

    private val gravity = FloatArray(3)
    private var gravityReady = false
    private var lastTs = 0L

    private var lastShakeTime = 0L
    private var shakeCount = 0
    private var lastToggle = 0L

    private var lastMotion = 0L
    private var lastStrongMotion = 0L
    private var tapCount = 0

    private val tapRunnable = Runnable {
        val taps = tapCount
        tapCount = 0
        when {
            taps == 1 -> playPause()
            taps >= 2 -> screenshot()
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager

        cameraId = cameraManager.cameraIdList.firstOrNull {
            cameraManager.getCameraCharacteristics(it)
                .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }
        torchCallback = object : CameraManager.TorchCallback() {
            override fun onTorchModeChanged(id: String, enabled: Boolean) {
                if (id == cameraId) torchOn = enabled
            }
        }
        cameraManager.registerTorchCallback(torchCallback, null)

        sensorManager.registerListener(
            this,
            sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER),
            SensorManager.SENSOR_DELAY_FASTEST
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val channelId = "gesture_control"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channelId, "Gesture Control", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Gesture Control is running")
            .setContentText("Shake = light, tap = play/pause, double tap = screenshot")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, notification)
        }
        return START_STICKY
    }

    override fun onSensorChanged(event: SensorEvent) {
        val v = event.values
        if (!gravityReady) {
            for (i in 0..2) gravity[i] = v[i]
            lastTs = event.timestamp
            gravityReady = true
            return
        }

        // High-pass filter: remove gravity, keep sudden movement
        val dt = (event.timestamp - lastTs) / 1e9f
        lastTs = event.timestamp
        val a = 0.5f / (0.5f + dt)
        for (i in 0..2) gravity[i] = a * gravity[i] + (1 - a) * v[i]

        val lx = v[0] - gravity[0]
        val ly = v[1] - gravity[1]
        val lz = v[2] - gravity[2]
        val mag = sqrt(lx * lx + ly * ly + lz * lz)
        val now = SystemClock.elapsedRealtime()

        if (mag > SHAKE_MIN) {
            lastStrongMotion = now
            if (prefs.getBoolean("shake_light", true)) handleShake(now)
        } else if (prefs.getBoolean("tap_actions", true)) {
            handleTap(now, mag, abs(lz))
        }

        if (mag > QUIET_LIMIT) lastMotion = now
    }

    private fun handleShake(now: Long) {
        if (now - lastToggle < SHAKE_COOLDOWN_MS) return
        if (now - lastShakeTime > SHAKE_WINDOW_MS) shakeCount = 0
        if (now - lastShakeTime > SHAKE_GAP_MS) {
            shakeCount++
            lastShakeTime = now
        }
        if (shakeCount >= 2) {
            shakeCount = 0
            lastToggle = now
            toggleTorch()
        }
    }

    private fun handleTap(now: Long, mag: Float, absZ: Float) {
        if (mag < TAP_MIN) return
        if (absZ < 0.7f * mag) return                       // tap on the back = mostly Z axis
        if (now - lastStrongMotion < AFTER_SHAKE_BLOCK_MS) return
        if (now - lastMotion < QUIET_MS) return             // phone was moving, not a tap

        tapCount++
        handler.removeCallbacks(tapRunnable)
        handler.postDelayed(tapRunnable, MULTI_TAP_WINDOW_MS)
    }

    private fun toggleTorch() {
        val id = cameraId ?: return
        try {
            cameraManager.setTorchMode(id, !torchOn)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun playPause() {
        audioManager.dispatchMediaKeyEvent(
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        )
        audioManager.dispatchMediaKeyEvent(
            KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        )
    }

    private fun screenshot() {
        if (!ScreenshotAccessibilityService.takeScreenshot()) {
            Toast.makeText(
                this,
                "Enable Gesture Control in Accessibility settings for screenshots",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onDestroy() {
        sensorManager.unregisterListener(this)
        cameraManager.unregisterTorchCallback(torchCallback)
        handler.removeCallbacks(tapRunnable)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
