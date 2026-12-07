package org.mindtime.app

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import org.mindtime.app.core.Role
import org.mindtime.app.core.observationSpan
import kotlin.math.log10
import kotlin.math.sqrt

/** Enforces parent rules and focus sessions, measures live foreground time, and evaluates optional warnings. */
class MonitorService : AccessibilityService(), SensorEventListener {
    companion object {
        @Volatile private var heartbeat = 0L
        @Volatile var interrupted = false
            private set
        @Volatile var problem: String? = null
            private set

        fun isAlive() = heartbeat != 0L && SystemClock.elapsedRealtime() - heartbeat < 4_000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var repo: MindTimeRepository
    private var foreground: String? = null
    private var overlay: View? = null
    private var overlayReason: String? = null
    private var lastWall = 0L
    private var lastElapsed = 0L
    private var observed = false
    private var counting = false
    private var lastHistoryRefresh = 0L
    private var lastRemoteSync = 0L
    private var connected = false
    private var eventGeneration = 0L

    private var lastScrollElapsed = 0L
    private var scrollStartElapsed = 0L
    private var lastWarningAt = 0L
    private var lastSoundSampleAt = 0L
    @Volatile private var latestLux: Float? = null
    @Volatile private var latestSoundDb: Double? = null
    private var sensorRegistered = false
    private val audioWorker = java.util.concurrent.Executors.newSingleThreadExecutor()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            tick()
            if (intent.action == Intent.ACTION_USER_PRESENT) recoverForeground()
            if (intent.action == Intent.ACTION_SCREEN_OFF) {
                scrollStartElapsed = 0L
                repo.flushUsage()
            }
        }
    }

    private val loop = object : Runnable {
        override fun run() {
            tick()
            if (connected) handler.postDelayed(this, 500L)
        }
    }

    override fun onServiceConnected() {
        if (connected) return
        repo = MindTimeRepository.get(this)
        connected = true
        interrupted = false
        recoverForeground()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT); addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED); addAction(Intent.ACTION_DATE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(receiver, filter)
        handler.post(loop)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!connected || event == null) return
        val pkg = event.packageName?.toString() ?: return
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED && pkg == foreground) {
            val elapsed = SystemClock.elapsedRealtime()
            if (scrollStartElapsed == 0L || elapsed - lastScrollElapsed > 5_000L) scrollStartElapsed = elapsed
            lastScrollElapsed = elapsed
            return
        }
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val keyboard = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)?.substringBefore('/')
        if (pkg == keyboard) return
        if (overlay != null && pkg == packageName && event.className?.toString() != MainActivity::class.java.name) return
        tick()
        eventGeneration++
        if (pkg != foreground) {
            scrollStartElapsed = 0L
        }
        foreground = pkg
        interrupted = false
        tick()
    }

    private fun recoverForeground() {
        val gen = eventGeneration
        repo.refreshHistory {
            if (connected && eventGeneration == gen) {
                foreground = repo.foregroundFromHistory
                tick()
            }
        }
    }

    private fun tick() {
        if (!connected) return
        val now = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        if (lastWall != 0L && observed) {
            observationSpan(lastWall, now, lastElapsed, elapsed)?.let {
                repo.observe(foreground, it.start, it.end, counting)
            }
        }
        lastWall = now
        lastElapsed = elapsed

        val hasUsage = repo.hasUsageAccess()
        if (elapsed - lastHistoryRefresh > 15_000L || !hasUsage) {
            repo.refreshHistory(now)
            lastHistoryRefresh = elapsed
        }
        if (elapsed - lastRemoteSync > 3_000L && repo.currentUser?.role == Role.STUDENT) {
            repo.syncStudentDeviceAsync()
            lastRemoteSync = elapsed
        }

        val unlocked = repo.isUnlocked()
        val fg = foreground
        val blockReason = if (fg != null && unlocked && !interrupted) {
            repo.policyAgent.effectiveBlockReason(fg, now, repo.dynamicProtectedPackages())
        } else null

        if (blockReason != null && fg != null) {
            showBlock(repo.appDisplayName(fg), blockReason)
        } else {
            hideBlock()
        }

        observed = hasUsage && !interrupted
        counting = observed && fg != null && unlocked && overlay == null

        syncLightSensor()
        evaluateEnvironmentalWarnings(now, fg, unlocked)

        problem = when {
            interrupted -> "Monitoring interrupted. Re-enable MindTime in Accessibility settings."
            !hasUsage -> "Usage access is disabled. Enable Usage Access in settings."
            repo.queryFailed -> "Usage history unavailable. Recheck Usage Access."
            blockReason != null && overlay == null -> "Blocking overlay failed to open. Re-enable accessibility access."
            else -> null
        }
        heartbeat = elapsed
    }

    private fun syncLightSensor() {
        val wantLight = repo.brightnessWarningEnabled
        if (wantLight && !sensorRegistered) {
            val sm = getSystemService(SensorManager::class.java)
            val sensor = sm?.getDefaultSensor(Sensor.TYPE_LIGHT)
            if (sensor != null) {
                sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL)
                sensorRegistered = true
            }
        } else if (!wantLight && sensorRegistered) {
            getSystemService(SensorManager::class.java)?.unregisterListener(this)
            sensorRegistered = false
            latestLux = null
        }
    }

    private fun evaluateEnvironmentalWarnings(now: Long, fg: String?, unlocked: Boolean) {
        if (!unlocked || fg == null || fg == packageName || overlay != null) return
        val perms = repo.permissionState()
        if (perms.soundWarningEnabled && perms.microphone && now - lastSoundSampleAt >= 30_000L) {
            lastSoundSampleAt = now
            audioWorker.execute {
                latestSoundDb = sampleInstantSoundDb()
            }
        } else if (!perms.soundWarningEnabled || !perms.microphone) {
            latestSoundDb = null
        }
        if (now - lastWarningAt < 120_000L) return
        val scrollMs = if (scrollStartElapsed > 0L && SystemClock.elapsedRealtime() - lastScrollElapsed <= 5_000L) lastScrollElapsed - scrollStartElapsed else 0L
        val warnings = repo.monitor.evaluateWarnings(scrollMs, latestLux, latestSoundDb, perms)
        if (warnings.isNotEmpty()) {
            lastWarningAt = now
            Toast.makeText(this, "MindTime: ${warnings.first().message}", Toast.LENGTH_LONG).show()
        }
    }

    /** Samples instantaneous RMS sound level in memory only; never stores or uploads raw audio (NFR-02). */
    private fun sampleInstantSoundDb(): Double? {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return null
        val rate = 8000
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return null
        return runCatching {
            val rec = AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf)
            if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return null }
            val buf = ShortArray(minBuf / 2)
            rec.startRecording()
            val read = rec.read(buf, 0, buf.size)
            rec.stop()
            rec.release()
            if (read <= 0) return null
            var sumSq = 0.0
            for (i in 0 until read) {
                val s = buf[i].toDouble()
                sumSq += s * s
            }
            val rms = sqrt(sumSq / read)
            if (rms <= 1.0) 0.0 else 20.0 * log10(rms)
        }.getOrNull()
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type == Sensor.TYPE_LIGHT) {
            latestLux = event.values.firstOrNull()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun showBlock(appName: String, reason: String) {
        if (overlay != null && overlayReason == reason) return
        hideBlock()
        val view = NativeUi.blockScreen(this, appName, reason) { performGlobalAction(GLOBAL_ACTION_HOME) }
        view.isFocusableInTouchMode = true
        view.setOnKeyListener { _, key, event ->
            if (key == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_UP) performGlobalAction(GLOBAL_ACTION_HOME)
                true
            } else false
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.OPAQUE
        ).apply { title = "MindTime restriction" }
        try {
            getSystemService(WindowManager::class.java).addView(view, params)
            overlay = view
            overlayReason = reason
            view.requestFocus()
            view.announceForAccessibility("$appName is restricted. $reason")
        } catch (_: RuntimeException) {
            overlay = null
            overlayReason = null
        }
    }

    private fun hideBlock() {
        overlay?.let { runCatching { getSystemService(WindowManager::class.java).removeView(it) } }
        overlay = null
        overlayReason = null
    }

    override fun onInterrupt() {
        interrupted = true
        if (connected) tick()
    }

    override fun onUnbind(intent: Intent?): Boolean { stop(); return super.onUnbind(intent) }
    override fun onDestroy() { stop(); super.onDestroy() }

    private fun stop() {
        if (!connected) return
        tick()
        connected = false
        observed = false
        counting = false
        handler.removeCallbacksAndMessages(null)
        runCatching { unregisterReceiver(receiver) }
        if (sensorRegistered) {
            runCatching { getSystemService(SensorManager::class.java)?.unregisterListener(this) }
            sensorRegistered = false
        }
        repo.flushUsage()
        audioWorker.shutdownNow()
        hideBlock()
        heartbeat = 0L
        problem = null
    }
}
