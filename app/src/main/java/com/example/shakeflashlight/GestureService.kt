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
import kotlin.math.min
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
        // Sensitivity is set with the slider in the app (1-10), not here.
        private const val SNAP_BASE_NS = 8_000_000L  // compare with the reading ~8 ms ago
        private const val NOISE_CAP = 1.5f           // spikes don't inflate the noise estimate
        private const val NOISE_TAU_S = 1.0f
        private const val NOISE_MULTIPLIER = 6f      // tap must beat normal hand jitter x6
        private const val Z_DOMINANCE = 0.6f         // tap on the back = mostly Z axis
        private const val TAP_REFRACTORY_MS = 150L   // ignore ringing right after a tap
        private const val MOTION_TAU_S = 0.2f
        private const val MOTION_BLOCK = 2.5f        // ignore taps while walking / moving a lot
        private const val AFTER_SHAKE_BLOCK_MS = 700L
        private const val MULTI_TAP_WINDOW_MS = 400L // wait this long to see if more taps follow

        private const val BUF = 64
    }

    private lateinit var sensorManager: SensorManager
    private lateinit var cameraManager: CameraManager
    private lateinit var audioManager: AudioManager
    private lateinit var prefs: SharedPreferences
    private val handler = Handler(Looper.getMainLooper())

    private var cameraId: String? = null
    private var torchOn = false
    private lateinit var torchCallback: CameraManager.TorchCallback

    // Settings (cached, updated live when you change them in the app)
    private var shakeEnabled = true
    private var tapEnabled = true
    private var tapThreshold = 2.2f
    private val prefListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> loadPrefs() }

    private val gravity = FloatArray(3)
    private var gravityReady = false
    private var lastTs = 0L

    // Shake state
    private var lastPeakTime = 0L
    private var lastPeakSign = 0
    private var shakeCount = 0
    private var lastToggle = 0L

    // Tap state
    private val bufT = LongArray(BUF)
    private val bufV = FloatArray(BUF * 3)
    private var head = 0
    private var count = 0
    private var noiseFloor = 0.3f
    private var avgMotion = 0f
    private var lastTapTime = 0L
    private var tapCount = 0

    private val tapRunnable = Runnable {
        val taps = tapCount
        tapCount = 0
        when {
            taps == 1 -> screenshot()
            taps >= 2 -> playPause()
        }
    }

    private fun loadPrefs() {
        shakeEnabled = prefs.getBoolean("shake_light", true)
        tapEnabled = prefs.getBoolean("tap_actions", true)
        val s = prefs.getInt("tap_sensitivity", 6).coerceIn(1, 10)
        tapThreshold = (4.0f - 0.3f * s).coerceAtLeast(1.0f)   // s=6 -> 2.2, s=10 -> 1.0
    }

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        loadPrefs()
        prefs.registerOnSharedPreferenceChangeListener(prefListener)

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
        val ts = event.timestamp

        if (!gravityReady) {
            for (i in 0..2) gravity[i] = v[i]
            lastTs = ts
            gravityReady = true
            pushSample(ts, v)
            return
        }

        val dt = (ts - lastTs) / 1e9f
        if (dt <= 0f) return
        lastTs = ts

        // High-pass filter: remove gravity, keep sudden movement
        val a = 0.5f / (0.5f + dt)
        for (i in 0..2) gravity[i] = a * gravity[i] + (1 - a) * v[i]

        val lx = v[0] - gravity[0]
        val ly = v[1] - gravity[1]
        val lz = v[2] - gravity[2]
        val mag = sqrt(lx * lx + ly * ly + lz * lz)
        val now = SystemClock.elapsedRealtime()

        // Slow average of how much the phone is moving overall
        val motionBefore = avgMotion
        avgMotion += (mag - avgMotion) * (dt / (MOTION_TAU_S + dt))

        // ---- Shake -> flashlight (unchanged) ----
        if (mag > SHAKE_MIN && shakeEnabled) {
            val dominant = when {
                abs(lx) >= abs(ly) && abs(lx) >= abs(lz) -> lx
                abs(ly) >= abs(lz) -> ly
                else -> lz
            }
            handleShake(now, if (dominant > 0) 1 else -1)
        }

        // ---- Back tap ----
        if (tapEnabled) detectTap(ts, dt, v, now, motionBefore)

        pushSample(ts, v)
    }

    private fun pushSample(ts: Long, v: FloatArray) {
        bufT[head] = ts
        bufV[head * 3] = v[0]
        bufV[head * 3 + 1] = v[1]
        bufV[head * 3 + 2] = v[2]
        head = (head + 1) % BUF
        if (count < BUF) count++
    }

    private fun detectTap(ts: Long, dt: Float, v: FloatArray, now: Long, motionBefore: Float) {
        // Find the newest stored reading that is at least ~8 ms old
        var ref = -1
        var k = 1
        while (k <= count) {
            val idx = (head - k + BUF) % BUF
            if (ts - bufT[idx] >= SNAP_BASE_NS) {
                ref = idx
                break
            }
            k++
        }
        if (ref < 0) return

        // "Snap" = how much the reading jumped in ~8 ms. A tap is a very sharp jump,
        // normal hand movement and walking are much slower.
        val dx = v[0] - bufV[ref * 3]
        val dy = v[1] - bufV[ref * 3 + 1]
        val dz = v[2] - bufV[ref * 3 + 2]
        val snap = sqrt(dx * dx + dy * dy + dz * dz)

        // Learn how jittery the phone normally is right now
        noiseFloor += (min(snap, NOISE_CAP) - noiseFloor) * (dt / (NOISE_TAU_S + dt))
        val threshold = maxOf(tapThreshold, noiseFloor * NOISE_MULTIPLIER)

        if (snap < threshold) return
        if (abs(dz) < Z_DOMINANCE * snap) return                    // must hit the back/front
        if (now - lastTapTime < TAP_REFRACTORY_MS) return           // same tap still ringing
        if (motionBefore > MOTION_BLOCK) return                     // walking / moving a lot
        if (now - lastToggle < AFTER_SHAKE_BLOCK_MS) return
        if (shakeCount >= 2 && now - lastPeakTime < SHAKE_MAX_GAP_MS) return  // mid-shake

        lastTapTime = now
        tapCount++
        handler.removeCallbacks(tapRunnable)
        handler.postDelayed(tapRunnable, MULTI_TAP_WINDOW_MS)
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
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
        handler.removeCallbacks(tapRunnable)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}