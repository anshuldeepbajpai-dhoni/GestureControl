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
        // ---- Shake (flashlight): needs 3 hard back-and-forth shakes ----
        private const val SHAKE_MIN = 16f            // m/s^2, higher = harder shake needed
        private const val SHAKE_REQUIRED = 3         // number of back-and-forth jolts
        private const val SHAKE_MIN_GAP_MS = 120L    // ignore ringing of the same jolt
        private const val SHAKE_MAX_GAP_MS = 500L    // max time between jolts
        private const val SHAKE_COOLDOWN_MS = 1500L

        // ---- Back tap: 1 tap = screenshot, 2 taps = play/pause ----
        private const val TAP_MIN = 5f               // lower = more sensitive
        private const val TAP_MAX = 12f              // harder than this is not a tap
        private const val QUIET_LIMIT = 2.5f         // phone must be still before a tap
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

    private var lastPeakTime = 0L
    private var lastPeakSign = 0
    private var shakeCount = 0
    private var lastToggle = 0L

    private var lastMotion = 0L
    private var lastStrongMotion = 0L
    private var tapCount = 0

    private val tapRunnable = Runnable {
        val taps = tapCount
        tapCount = 0
        when {
            taps == 1 -> screenshot()
            taps >= 2 -> playPause()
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
            .setContentText("Shake 3x = light, tap = screenshot, double tap = play/pause")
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

        if (mag > TAP_MAX) lastStrongMotion = now

        if (mag > SHAKE_MIN) {
            if (prefs.getBoolean("shake_light", true)) {
                // signed value on the axis that moved the most
                val dominant = when {
                    abs(lx) >= abs(ly) && abs(lx) >= abs(lz) -> lx
                    abs(ly) >= abs(lz) -> ly
                    else -> lz
                }
                handleShake(now, if (dominant > 0) 1 else -1)
            }
        } else if (mag <= TAP_MAX && prefs.getBoolean("tap_actions", true)) {
            handleTap(now, mag, abs(lz))
        }

        if (mag > QUIET_LIMIT) lastMotion = now
    }

    private fun handleShake(now: Long, sign: Int) {
        if (now - lastToggle < SHAKE_COOLDOWN_MS) return
        val gap = now - lastPeakTime
        if (gap < SHAKE_MIN_GAP_MS) return                  // same jolt still ringing

        // A real shake goes back and forth: direction must flip each time
        if (gap <= SHAKE_MAX_GAP_MS && sign != lastPeakSign) {
            shakeCount++
        } else {
            shakeCount = 1
        }
        lastPeakTime = now
        lastPeakSign = sign

        if (shakeCount >= SHAKE_REQUIRED) {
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