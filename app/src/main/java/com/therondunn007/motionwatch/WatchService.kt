package com.therondunn007.motionwatch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.Surface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Watches the front camera for motion while the phone is locked and the screen is off.
 * Motion starts a video+audio clip; 5 seconds of stillness ends it.
 * Unlocking the phone stops everything.
 */
class WatchService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    private var cameraManager: CameraManager? = null
    private var cameraDevice: CameraDevice? = null
    @Volatile private var session: CameraCaptureSession? = null
    private var imageReader: android.media.ImageReader? = null
    @Volatile private var recorder: MediaRecorder? = null
    @Volatile private var recorderSurface: Surface? = null

    private var detectSize = Size(320, 240)
    private var videoSize = Size(1280, 720)
    private var sensorOrientation = 0

    @Volatile private var recording = false
    @Volatile private var lastMotionAt = 0L
    @Volatile private var recordingStartedAt = 0L
    private var currentFileName: String? = null
    /** Finished clips from this session's motion bursts. Joined into the
     *  one video for the session when it ends. */
    private val clipFiles = mutableListOf<java.io.File>()
    private var clipIndex = 0
    @Volatile private var currentClipFile: java.io.File? = null
    /** True once the recorder actually started for the current clip. */
    @Volatile private var clipStarted = false
    /** A clip start is in flight (session still configuring). */
    @Volatile private var clipStarting = false
    /** Pre-roll: while armed and no motion yet, the recorder runs in
     *  3-second segments so the clip can include the moments BEFORE
     *  motion was seen. The current segment is a rolling buffer; when
     *  motion is detected it keeps recording as the motion clip, and
     *  the previous completed segment is prepended to it. */
    @Volatile private var isPreroll = false
    @Volatile private var prerollStartedAt = 0L
    private var lastPrerollFile: java.io.File? = null
    private val PREROLL_MS = 6000L
    /** Guards the clip state; the session callbacks run on the bg thread
     *  while the session-end path runs on the main thread. */
    private val clipLock = Any()
    /** Each session creation bumps this; a callback from an older session
     *  is ignored, so a superseded configure can never kill the watch. */
    private var sessionGen = 0
    @Volatile private var motionStreak = 0
    @Volatile private var lastFrameAt = 0L
    private var prevFrame: ByteArray? = null

    private val stillnessCheck = object : Runnable {
        override fun run() {
            stillnessCheckRuns++
            // Backstop for the unlock broadcasts: while armed, the lock
            // screen going away means the phone was unlocked — stop on our
            // own even if USER_PRESENT never arrived (it does not fire on
            // some phones). Checked every half second, so it stops fast.
            // Every step is guarded and the check always re-schedules
            // itself, so one failure can never kill the watch.
            try {
                // Only stop when the phone is actually in use: the screen
                // is on AND the keyguard is not locked. The screen being
                // off is not enough — after an auto-lock the keyguard can
                // take a moment to engage (or there may be no PIN/pattern
                // at all, so it is never "locked"), and stopping on that
                // alone killed the watch right after it armed, before it
                // could record anything.
                if (armed && isInteractive() && !isKeyguardLocked()) {
                    // Stop in the background; the service stops itself
                    // once the file is saved.
                    stopWatching()
                    return
                }
            } catch (e: Exception) {
                Log.e(TAG, "stillnessCheck unlock stop failed", e)
            }
            try {
                // Frame watchdog: while armed, if no frame has been
                // analyzed for 3 seconds, the camera has stopped
                // delivering frames. Restarting just the session did not
                // fix it (1.25) — the camera device itself is stuck, so
                // close it and reopen it from scratch. Also fire when no
                // frame has EVER arrived (lastFrameAt == 0) and the
                // camera has been open more than 5 seconds — in 1.28 the
                // watch ran with zero frames from the start and the
                // watchdog never fired because it only watched for frames
                // going stale, not for frames never starting.
                //
                // 1.47: the watchdog used to run only while NOT
                // recording — but while armed the watch is in pre-roll
                // recording almost all the time, so a stall during
                // pre-roll was never caught (Dec 10 session: 668
                // checks, 0 reopens, frames starved). It now also
                // fires during pre-roll. It does NOT fire during a real
                // motion clip: a stalled motion clip ends by itself
                // after 5 seconds of stillness, and interrupting it
                // mid-recording would lose real footage. Not while a
                // clip is starting, either — the camera was just
                // (re)opened, so the stall check can wait one tick.
                val noFrameEver = lastFrameAt == 0L && cameraOpenedMs > 0 &&
                    System.currentTimeMillis() - cameraOpenedMs > 5000
                val framesStale = lastFrameAt > 0 &&
                    System.currentTimeMillis() - lastFrameAt > 3000
                if (armed && !clipStarting && (!recording || isPreroll) &&
                    (noFrameEver || framesStale)) {
                    watchdogFires++
                    if (cameraReopenAttempts < 5) {
                        cameraReopenAttempts++
                        try {
                            // A pre-roll segment is recording on the
                            // stuck camera — finish it first so the
                            // recovery is clean and the next pre-roll
                            // starts on the fresh camera.
                            if (isPreroll) synchronized(clipLock) { finishCurrentClipLocked() }
                            closeCamera()
                            bgHandler?.postDelayed({ openCamera() }, 500)
                        } catch (_: Exception) {}
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "stillnessCheck frame watchdog failed", e)
            }
            try {
                val now = System.currentTimeMillis()
                if (recording && !isPreroll) {
                    if (now - lastMotionAt > STILL_MS) {
                        // Motion stopped — end this clip. Audio and video stop
                        // together, because the recorder is stopped, not paused.
                        stopClip()
                    } else if (now - recordingStartedAt > MAX_CLIP_MS) {
                        // Safety cap: end this clip; a new one starts if motion
                        // continues.
                        stopClip()
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "stillnessCheck clip check failed", e)
            }
            try {
                // Pre-roll: while armed and idle, keep a 6-second rolling
                // buffer recording so the next motion clip opens a few
                // seconds before the motion. (Not before the lock — a
                // pre-roll is a recording.) The buffer rotates every 6
                // seconds: the finished segment becomes the buffer for
                // the next motion and a fresh one starts.
                val now = System.currentTimeMillis()
                if (armed && !recording && !clipStarting) {
                    try { startClip(asPreroll = true) } catch (_: Exception) {}
                } else if (armed && isPreroll && now - prerollStartedAt >= PREROLL_MS) {
                    synchronized(clipLock) { finishCurrentClipLocked() }
                    try { startClip(asPreroll = true) } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                Log.e(TAG, "stillnessCheck preroll failed", e)
            }
            try {
                // Heartbeat: rewrite the session state to Downloads
                // every 30 seconds, so if the service is killed there
                // is still a file saying when it last checked in.
                val now = System.currentTimeMillis()
                if (now - lastHeartbeatMs >= HEARTBEAT_MS) {
                    try { writeHeartbeat() } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                Log.e(TAG, "stillnessCheck heartbeat failed", e)
            }
            bgHandler?.postDelayed(this, 500)
        }
    }

    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // Phone unlocked — stop watching. The save runs in the
            // background and the service stops itself when it is done.
            stopWatching()
        }
    }

    /**
     * True once the phone has locked after START. Motion is ignored until
     * then: tapping START only gets the camera ready — recording starts when
     * the phone is locked, and stops by itself when it is unlocked again.
     */
    @Volatile private var armed = false

    // Session diagnostics — written to Downloads when the session ends,
    // so a "no file" test shows exactly where it stopped (armed? motion
    // seen? clips made? file saved?).
    @Volatile private var sessionStartMs = 0L
    @Volatile private var armedMs = 0L
    @Volatile private var motionClipStarts = 0
    @Volatile private var clipsFinalized = 0
    @Volatile private var publishedName: String? = null
    @Volatile private var framesWhileArmed = 0
    @Volatile private var lastStrongWhileArmed = 0
    // Smoothed scene brightness (mean Y, 0-255) so the motion bar can
    // adapt to the light. -1 means no frame measured yet this session.
    @Volatile private var smoothBrightness = -1.0
    // The pixel-count bar used on the most recent frame (for the report).
    @Volatile private var lastAdaptiveNeed = 50
    // The per-pixel bar used on the most recent frame (for the report).
    @Volatile private var lastAdaptiveDiff = 25
    @Volatile private var cameraReconnectAttempts = 0
    @Volatile private var cameraReopenAttempts = 0
    // Diagnostics for the auto-lock problem — how often the watch
    // actually ran and tried to recover, so the next report shows
    // whether the watchdog fired and the camera reopened.
    @Volatile private var stillnessCheckRuns = 0
    @Volatile private var watchdogFires = 0
    @Volatile private var cameraOpens = 0
    @Volatile private var activeCameraId: String? = null
    @Volatile private var cameraOpenedMs = 0L
    @Volatile private var displayChanges = 0
    @Volatile private var displayChangesWhileArmed = 0
    /** Longest gap between analyzed frames while armed, in ms. Small
     *  (hundreds of ms) means frames kept flowing across display
     *  changes; seconds means a real stall. */
    @Volatile private var longestFrameGapMs = 0L
    @Volatile private var sessionConfigured = false
    @Volatile private var sessionRequestFailures = 0
    // Recording failures: the recorder was prepared, the session
    // failed to configure, the recorder failed to start, or a
    // finished clip turned out to have no video track in it. A
    // clip with no video must never be published as a video.
    @Volatile private var recordFailures = 0
    /** Heartbeat safety net: while the watch is running, the current
     *  session state is rewritten to Downloads every 30 seconds. If
     *  the service is killed before it can save, the heartbeat file
     *  is still there to say when it last checked in and what it was
     *  doing. On a normal session end the heartbeat is deleted — the
     *  real session report replaces it — so a heartbeat file left in
     *  Downloads always means the watch died without saving. */
    private var heartbeatUri: Uri? = null
    @Volatile private var lastHeartbeatMs = 0L
    private val HEARTBEAT_MS = 30000L
    private var displayManager: android.hardware.display.DisplayManager? = null
    private var displayListener: android.hardware.display.DisplayManager.DisplayListener? = null

    private val lockStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    // Phone locked — arm the watch. Motion can start a
                    // recording from here on.
                    armed = true
                    isArmed = true
                    sessionWasArmed = true
                    armedMs = System.currentTimeMillis()
                    // Restart the detection session so the camera is
                    // freshly streaming after the lock. On an auto-lock
                    // the session has been running since START (tens of
                    // seconds with the screen on) and can go stale, so
                    // motion is never seen; a power-button lock arms
                    // almost at once, which is why it worked. Only when
                    // nothing is recording yet.
                    bgHandler?.post {
                        if (!recording) {
                            try { startDetectionSession() } catch (_: Exception) {}
                        }
                    }
                    sendStatus(currentStatusText())
                    updateNotification()
                }
                Intent.ACTION_SCREEN_ON -> {
                    // The screen coming on IS the unlock on a phone with no
                    // lock screen (USER_PRESENT never fires there). With a
                    // lock screen up the keyguard is still locked, so this
                    // does nothing and the unlock broadcast handles it.
                    // Do NOT call stopSelf() here — the save runs on a
                    // background thread and the service stops itself once
                    // the file is written; stopping now would cut the save
                    // short and lose the video.
                    if (armed && !isKeyguardLocked()) {
                        stopWatching()
                    }
                }
            }
        }
    }

    /** True while the lock screen is up. Defaults to locked if the check
     *  fails, so a failed check can never stop the watch by mistake. */
    private fun isKeyguardLocked(): Boolean {
        return try {
            (getSystemService(KEYGUARD_SERVICE) as android.app.KeyguardManager).isKeyguardLocked
        } catch (_: Exception) { true }
    }

    /** True while the screen is on and the phone is in use. Defaults to
     *  not-interactive if the check fails, so a failed check can never
     *  stop the watch by mistake. */
    private fun isInteractive(): Boolean {
        return try {
            (getSystemService(POWER_SERVICE) as android.os.PowerManager).isInteractive
        } catch (_: Exception) { false }
    }

    private fun currentStatusText(): String = when {
        !armed -> getString(R.string.status_lock_phone)
        recording && !isPreroll -> getString(R.string.status_recording)
        else -> getString(R.string.status_watching)
    }

    private fun notifText(): String = when {
        finalizing -> "Saving video…"
        !armed -> getString(R.string.status_lock_phone)
        recording && !isPreroll -> getString(R.string.notif_recording)
        else -> getString(R.string.notif_text)
    }

    private val statusRequestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            sendStatus(currentStatusText())
        }
    }

    private val stopRequestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // The app screen asked the watch to stop (STOP button, or the
            // screen closing on unlock). Save in the background; the
            // service stops itself when the file is written.
            stopWatching()
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        val thread = HandlerThread("MotionWatchBg").apply { start() }
        bgThread = thread
        bgHandler = Handler(thread.looper)

        registerLocalReceiver(unlockReceiver, Intent.ACTION_USER_PRESENT)
        registerLocalReceiver(lockStateReceiver, Intent.ACTION_SCREEN_OFF)
        registerLocalReceiver(lockStateReceiver, Intent.ACTION_SCREEN_ON)
        registerLocalReceiver(statusRequestReceiver, ACTION_REQUEST_STATUS)
        registerLocalReceiver(stopRequestReceiver, ACTION_REQUEST_STOP)

        // The Fold's inner screen can turn on when the phone locks while
        // partly unfolded. That display switch used to break the camera
        // session, so the watch closed and reopened the camera on every
        // display change — but each reopen is a blind gap with no
        // frames, and with the inner screen flickering on and off the
        // gaps stacked up until motion was missed entirely (Dec 10
        // session: 83 display changes, 18 camera opens, 2,309 frames,
        // the return at the end never recorded). A regular app cannot
        // stop the inner screen turning on, and the camera lives in
        // this foreground service with an ImageReader-only session, so
        // a display switch should not need a teardown at all. Now the
        // watch leaves the camera alone on display changes and only
        // reopens it when frames ACTUALLY stop flowing — the frame
        // watchdog is the only recovery path. The changes are still
        // counted, so the session report can prove frames kept flowing
        // across them.
        try {
            val dm = getSystemService(DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            displayManager = dm
            displayListener = object : android.hardware.display.DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) { onDisplayChanged(displayId) }
                override fun onDisplayRemoved(displayId: Int) {}
                override fun onDisplayChanged(displayId: Int) {
                    displayChanges++
                    if (armed) displayChangesWhileArmed++
                }
            }
            dm.registerDisplayListener(displayListener, bgHandler)
        } catch (_: Exception) {}

        // If the service restarts while the phone is already locked, arm
        // at once. Normally false here — START is tapped on an unlocked phone.
        armed = try {
            (getSystemService(KEYGUARD_SERVICE) as android.app.KeyguardManager).isKeyguardLocked
        } catch (_: Exception) { false }
        isArmed = armed
        if (armed) sessionWasArmed = true

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MotionWatch::Watch").apply {
            acquire(12 * 60 * 60 * 1000L) // up to 12 hours; released on stop
        }
    }

    private fun registerLocalReceiver(receiver: BroadcastReceiver, action: String) {
        // Android 13+ requires the export flag on dynamic receivers.
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, IntentFilter(action), RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(receiver, IntentFilter(action))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // The one file name for this session; the motion clips are joined
        // into it when the session ends.
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        currentFileName = "MotionWatch_$stamp.mp4"
        // Fresh session — reset the diagnostics for the report.
        sessionStartMs = System.currentTimeMillis()
        armedMs = 0L
        motionClipStarts = 0
        clipsFinalized = 0
        recordFailures = 0
        publishedName = null
        framesWhileArmed = 0
        lastStrongWhileArmed = 0
        smoothBrightness = -1.0
        lastAdaptiveNeed = STRONG_PIXELS
        lastAdaptiveDiff = STRONG_DIFF
        stillnessCheckRuns = 0
        watchdogFires = 0
        cameraOpens = 0
        cameraOpenedMs = 0L
        displayChanges = 0
        displayChangesWhileArmed = 0
        longestFrameGapMs = 0L
        sessionConfigured = false
        sessionRequestFailures = 0
        val notification = buildNotification(notifText())
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            @Suppress("DEPRECATION")
            startForeground(NOTIFICATION_ID, notification)
        }
        bgHandler?.post { openCamera() }
        bgHandler?.postDelayed(stillnessCheck, 500)
        return START_STICKY
    }

    override fun onDestroy() {
        try { unregisterReceiver(unlockReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(lockStateReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(statusRequestReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(stopRequestReceiver) } catch (_: Exception) {}
        try { displayListener?.let { displayManager?.unregisterDisplayListener(it) } } catch (_: Exception) {}
        displayListener = null
        displayManager = null
        bgHandler?.removeCallbacks(stillnessCheck)
        // The graceful stop already saved the clips on a background thread;
        // only do a last-chance save here if it never ran (for example the
        // system killed the service). If a save is in progress, leave it
        // alone — it finishes on its own thread and stops the service.
        if (!finalizing) {
            try { finalizeSession() } catch (_: Exception) {}
            // The service is being destroyed — leave a report behind
            // even on this last-chance path, and drop the heartbeat
            // (the report replaces it).
            try { writeSessionReport() } catch (_: Exception) {}
            try { deleteHeartbeat() } catch (_: Exception) {}
            closeCamera()
        }
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        bgThread?.quitSafely()
        isRunning = false
        isArmed = false
        isRecording = false
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // The user closed the app (swiped it away) before the phone locked.
        // The watch must stop — otherwise it arms the next time the phone
        // locks and records with no way to stop it. A foreground service
        // is not stopped by swiping the app away, so stop it here.
        stopWatching()
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---------- camera ----------

    private fun frontCameraId(): String? {
        val manager = getSystemService(CAMERA_SERVICE) as CameraManager
        cameraManager = manager
        try {
            // Take the FIRST front camera. The 1.28 change to pick the
            // highest-resolution front camera picked camera 1, which
            // gives zero frames even when the phone is fully folded and
            // leaning up — so camera 1 is the under-display camera on
            // the inner screen (covered and dark when folded), not the
            // cover selfie cam. The first front camera is the one that
            // worked on the power-button lock, so go back to it.
            for (id in manager.cameraIdList) {
                val chars = manager.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT) {
                    activeCameraId = id
                    sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
                    val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    map?.let {
                        detectSize = pickDetectSize(it.getOutputSizes(ImageFormat.YUV_420_888))
                        videoSize = pickVideoSize(it.getOutputSizes(MediaRecorder::class.java))
                    }
                    return id
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "frontCameraId failed", e)
        }
        return null
    }

    private fun pickDetectSize(sizes: Array<Size>?): Size {
        if (sizes.isNullOrEmpty()) return Size(320, 240)
        // Smallest size at least 320 wide, to keep motion analysis cheap.
        val ok = sizes.filter { it.width >= 320 }.minByOrNull { it.width * it.height }
        return ok ?: sizes.minByOrNull { it.width * it.height }!!
    }

    private fun pickVideoSize(sizes: Array<Size>?): Size {
        if (sizes.isNullOrEmpty()) return Size(1280, 720)
        val target = Size(1280, 720)
        if (sizes.contains(target)) return target
        // Same 16:9 aspect ratio as the preview, largest at or below 720p,
        // so the recorded video has the same shape as what the preview shows.
        val wide = sizes.filter { it.width <= 1280 && it.width * 9 == it.height * 16 }
            .maxByOrNull { it.width * it.height }
        if (wide != null) return wide
        return sizes.filter { it.width <= 1280 }.maxByOrNull { it.width * it.height }
            ?: sizes.minByOrNull { it.width * it.height }!!
    }

    /**
     * The rotation to store on the video, from how the phone is held right
     * now. Front camera: the sensor orientation plus the device's rotation.
     * Set when the recorder is prepared (when START is tapped), so place the
     * phone the way you want it first — turning it mid-session does not
     * re-rotate a file that is already recording.
     */
    private fun orientationHintDegrees(): Int {
        val rotation = try {
            // A Service has no display of its own — ask the WindowManager.
            @Suppress("DEPRECATION")
            (getSystemService(WINDOW_SERVICE) as android.view.WindowManager)
                .defaultDisplay.rotation
        } catch (_: Exception) {
            Surface.ROTATION_0
        }
        val degrees = when (rotation) {
            Surface.ROTATION_0 -> 0
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return (sensorOrientation + degrees) % 360
    }

    /** Reopen the camera after a transient open failure, up to 5
     *  tries. Returns true if a retry was scheduled. A single camera
     *  error (another app briefly holding the camera, a display
     *  switch) must not kill the whole watch. */
    private fun retryOpenCamera(): Boolean {
        if (cameraReconnectAttempts < 5) {
            cameraReconnectAttempts++
            bgHandler?.postDelayed({ openCamera() }, 1000)
            return true
        }
        return false
    }

    /** Recover from a detection-session failure by reopening the
     *  camera (which restarts detection). Returns true if a retry
     *  was scheduled. */
    private fun retryDetectionSession(): Boolean {
        if (cameraReopenAttempts < 5) {
            cameraReopenAttempts++
            try { closeCamera() } catch (_: Exception) {}
            bgHandler?.postDelayed({ openCamera() }, 500)
            return true
        }
        return false
    }

    private fun openCamera() {
        val id = frontCameraId()
        if (id == null) {
            sendStatus(getString(R.string.status_no_front_camera))
            stopSelf()
            return
        }
        try {
            @Suppress("MissingPermission")
            cameraManager?.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    cameraDevice = device
                    cameraOpens++
                    cameraOpenedMs = System.currentTimeMillis()
                    startDetectionSession()
                    sendStatus(currentStatusText())
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    cameraDevice = null
                    // The system can disconnect the camera when the
                    // screen turns off. A power-button lock usually does
                    // not disconnect it, but an auto-lock does — and
                    // without a camera the armed watch sees no frames and
                    // records nothing. Reopen it so the watch keeps
                    // working. A few tries, then give up.
                    if (cameraReconnectAttempts < 5) {
                        cameraReconnectAttempts++
                        bgHandler?.postDelayed({ openCamera() }, 1000)
                    } else {
                        sendStatus(getString(R.string.status_camera_error))
                        stopSelf()
                    }
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    cameraDevice = null
                    // A camera error can be transient (another app
                    // briefly holding the camera, a display switch).
                    // Retry instead of killing the watch on the first
                    // error.
                    if (!retryOpenCamera()) {
                        sendStatus(getString(R.string.status_camera_error))
                        stopSelf()
                    }
                }
            }, bgHandler)
        } catch (e: CameraAccessException) {
            Log.e(TAG, "openCamera failed", e)
            if (!retryOpenCamera()) {
                sendStatus(getString(R.string.status_camera_error))
                stopSelf()
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "camera permission missing", e)
            sendStatus(getString(R.string.status_needs_permissions))
            stopSelf()
        } catch (e: Exception) {
            Log.e(TAG, "openCamera unexpected failure", e)
            if (!retryOpenCamera()) {
                sendStatus(getString(R.string.status_camera_error))
                stopSelf()
            }
        }
    }

    /** The motion-analysis reader, created once and reused across the
     *  session reconfigurations (one per clip). */
    private fun ensureImageReader() {
        if (imageReader != null) return
        imageReader = android.media.ImageReader.newInstance(
            detectSize.width, detectSize.height, ImageFormat.YUV_420_888, 2
        ).apply {
            setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try { analyzeFrame(image) } finally { image.close() }
            }, bgHandler)
        }
    }

    /** Detection-only session: the camera feeds motion analysis, and
     *  nothing is recorded. Used whenever no clip is recording. */
    private fun startDetectionSession() {
        val device = cameraDevice ?: return
        val gen = ++sessionGen
        try {
            ensureImageReader()
            val readerSurface = imageReader!!.surface
            device.createCaptureSession(listOf(readerSurface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (gen != sessionGen) return // superseded by a newer session
                    session = s
                    try {
                        val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(readerSurface)
                            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        }
                        s.setRepeatingRequest(req.build(), null, bgHandler)
                        sessionConfigured = true
                    } catch (e: Exception) {
                        // The camera can be closed between the session
                        // being created and onConfigured firing (for
                        // example the phone was unlocked and the watch
                        // stopped). A closed device throws
                        // IllegalStateException here, not
                        // CameraAccessException — catch it and just log it
                        // instead of crashing.
                        sessionRequestFailures++
                        Log.e(TAG, "detection request failed", e)
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (gen != sessionGen) return
                    // A session can fail to configure transiently (the
                    // camera was busy during a display switch). Reopen
                    // the camera instead of killing the watch.
                    if (!retryDetectionSession()) {
                        sendStatus(getString(R.string.status_camera_error))
                        stopSelf()
                    }
                }
            }, bgHandler)
        } catch (e: CameraAccessException) {
            Log.e(TAG, "startDetectionSession failed", e)
            if (!retryDetectionSession()) {
                sendStatus(getString(R.string.status_camera_error))
                stopSelf()
            }
        } catch (e: Exception) {
            Log.e(TAG, "startDetectionSession unexpected failure", e)
            if (!retryDetectionSession()) {
                sendStatus(getString(R.string.status_camera_error))
                stopSelf()
            }
        }
    }

    private fun closeCamera() {
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
    }

    // ---------- motion detection ----------

    private fun analyzeFrame(image: android.media.Image) {
        val now = System.currentTimeMillis()
        if (now - lastFrameAt < 125) return // ~8 fps is plenty for motion
        // Track the longest gap between analyzed frames while armed —
        // the report's proof that frames kept flowing across display
        // changes. (The throttle above means this is the gap between
        // analyzed frames, which is what motion detection sees.)
        if (armed && lastFrameAt > 0) {
            val gap = now - lastFrameAt
            if (gap > longestFrameGapMs) longestFrameGapMs = gap
        }
        lastFrameAt = now
        // Frames are flowing — the camera and session are healthy, so
        // the reopen counters reset here, not when the camera merely
        // opens. (Resetting them on open let a session that opens but
        // never delivers frames retry forever: open → session fails →
        // retry → open resets the counter → session fails again…)
        cameraReconnectAttempts = 0
        cameraReopenAttempts = 0
        if (image.format != ImageFormat.YUV_420_888) return
        val plane = image.planes[0]
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val w = image.width
        val h = image.height
        // Downsample the Y plane to 80x60.
        val sw = 80
        val sh = 60
        val raw = ByteArray(sw * sh)
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        var idx = 0
        for (y in 0 until sh) {
            val sy = y * h / sh
            for (x in 0 until sw) {
                val sx = x * w / sw
                raw[idx++] = bytes[sy * rowStride + sx]
            }
        }
        // 3x3 box blur. Fluorescent lights flicker and sensor noise in dim
        // light both make thin, high-frequency changes that look like
        // motion. Blurring removes them; a real movement is large and
        // survives the blur. This is what makes the detector work under
        // fluorescent and low light.
        val cur = ByteArray(sw * sh)
        for (y in 0 until sh) {
            for (x in 0 until sw) {
                var sum = 0
                var n = 0
                for (dy in -1..1) {
                    val yy = (y + dy).coerceIn(0, sh - 1)
                    for (dx in -1..1) {
                        val xx = (x + dx).coerceIn(0, sw - 1)
                        sum += (raw[yy * sw + xx].toInt() and 0xFF)
                        n++
                    }
                }
                cur[y * sw + x] = (sum / n).toByte()
            }
        }
        val prev = prevFrame
        prevFrame = cur
        if (prev == null) return
        // Not locked yet: keep the reference frame fresh, but never start
        // recording on motion until the phone is locked.
        if (!armed) return
        framesWhileArmed++
        // Compare against the previous frame, ignoring a uniform brightness
        // shift. The camera's auto-exposure constantly retunes the whole
        // frame, and a plain difference reads that as motion — so a still
        // scene fires. Sensor noise in dim light does the same. A real
        // movement changes a cluster of pixels by a lot; exposure and noise
        // change the whole frame a little, so both are filtered here.
        var meanCur = 0L
        var meanPrev = 0L
        for (i in cur.indices) {
            meanCur += (cur[i].toInt() and 0xFF)
            meanPrev += (prev[i].toInt() and 0xFF)
        }
        meanCur /= cur.size
        meanPrev /= cur.size
        // Track the scene brightness so the motion bar can adapt to the
        // light. A slow average normally, so one bright or dark frame
        // does not swing it — but if the light changes suddenly (a lamp
        // on, or the phone moved into daylight), snap to the new level
        // fast so the bar is right for the new light within a frame or
        // two. A sudden jump is a light change, not a person, so it
        // must not start a clip on its own.
        var lightChanged = false
        val mean = meanCur.toDouble()
        if (smoothBrightness < 0) {
            smoothBrightness = mean
        } else {
            val jump = abs(mean - smoothBrightness)
            lightChanged = jump > 40.0
            val w = if (jump > 30.0) 0.5 else 0.1
            smoothBrightness = smoothBrightness * (1.0 - w) + mean * w
        }
        var strong = 0
        val diff = adaptiveDiff()
        lastAdaptiveDiff = diff
        for (i in cur.indices) {
            // Remove each frame's own mean, so a uniform shift cancels out.
            val d = ((cur[i].toInt() and 0xFF) - meanCur.toInt()) -
                ((prev[i].toInt() and 0xFF) - meanPrev.toInt())
            val a = abs(d)
            if (a > diff) strong++
        }
        // Motion needs a real change in part of the frame, not just a
        // little noise or a brightness shift everywhere. Trigger on the
        // COUNT of strongly-changed pixels, not the frame average: the
        // average is diluted by the still background, so a person walking
        // in at normal distance can move hundreds of pixels yet leave
        // the average below the old bar (mean ~7.5 vs a threshold of 8)
        // and never trigger. The strong count is the real signal — a
        // person gives hundreds; exposure, flicker and noise give few.
        // Keep the session MAX, not the latest frame, so the report's
        // "strongest change" really is the strongest seen.
        //
        // The bar adapts to the light (see adaptiveNeed). In bright
        // light the picture is clean, so the bar stays strict. In dim
        // light the signal is weaker, so the bar drops — and one very
        // strong frame is enough on its own, so a brief movement in
        // the dark (a person crossing fast) is not missed just because
        // it only cleared the bar once.
        if (strong > lastStrongWhileArmed) lastStrongWhileArmed = strong
        val need = adaptiveNeed()
        lastAdaptiveNeed = need
        if (lightChanged) {
            // The light itself changed (lamp on/off, moved into
            // daylight). That is not motion — do not start a clip, and
            // drop any half-built streak so it cannot fire on the next
            // frame. Detection resumes normally once the light settles.
            motionStreak = 0
        } else if (strong >= need * 2) {
            // One very strong frame: brief motion that must not be missed.
            lastMotionAt = now
            motionStreak = 2
            if (recording && isPreroll) {
                convertPrerollToMotion()
            } else if (!recording) {
                startClip()
            }
        } else if (strong >= need) {
            motionStreak++
            lastMotionAt = now
            if (motionStreak >= 2) {
                if (recording && isPreroll) {
                    convertPrerollToMotion()
                } else if (!recording) {
                    startClip()
                }
            }
        } else {
            motionStreak = 0
        }
    }

    // Light-adaptive motion bar. In bright light the picture is clean,
    // so keep the strict 50-pixel bar. In dim light the signal is
    // weaker and noisier, so lower the bar (down to 25) so real
    // movement still counts. The bar slides smoothly with the scene's
    // brightness: 50 at brightness 100 or above, 25 in near-darkness.
    private fun adaptiveNeed(): Int {
        val b = smoothBrightness
        if (b < 0) return STRONG_PIXELS
        return (25 + (b * 25.0 / 100.0)).toInt().coerceIn(25, STRONG_PIXELS)
    }

    // Light-adaptive per-pixel bar. In bright light a pixel must move
    // by more than 25 to count. In dim light everything is near-black,
    // so a real movement may only shift a pixel by 10-15 — the fixed
    // bar of 25 would miss it entirely, and a person walking through
    // a dark scene would never trigger. Slide the bar with the
    // brightness: 25 in bright light, down to 10 in near-darkness.
    private fun adaptiveDiff(): Int {
        val b = smoothBrightness
        if (b < 0) return STRONG_DIFF
        return (10 + (b * 15.0 / 100.0)).toInt().coerceIn(10, STRONG_DIFF)
    }

    // ---------- recording ----------
    //
    // Audio and video must start and stop together. MediaRecorder.pause()
    // does not keep them together on this phone — the picture freezes
    // while the sound keeps running — so there is no pause any more.
    // Instead, each motion burst is its own clip: the recorder is
    // stopped when motion ends and a fresh one starts when it resumes.
    // Each clip is one continuous recording, so its audio and video can
    // never drift apart, and the clips are joined into the session's one
    // video when it ends.

    /** Prepare a fresh recorder writing to a new clip file. */
    private fun prepareClipRecorder(asPreroll: Boolean = false): Surface? {
        return try {
            val rec = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
            val prefix = if (asPreroll) "motionwatch_preroll" else "motionwatch_clip"
            val tmp = java.io.File(cacheDir, "${prefix}_${clipIndex++}.mp4").apply {
                if (exists()) delete()
            }
            currentClipFile = tmp
            rec.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                // The audio settings were never set, so the recorder fell
                // back to its default: 8 kHz mono AAC at ~12 kbps —
                // telephone quality, so muffled and quiet that a clip
                // sounds like it has no audio at all. Set them explicitly
                // so the sound is clear and audible.
                setAudioSamplingRate(44100)
                setAudioChannels(1)
                setAudioEncodingBitRate(128_000)
                setVideoSize(videoSize.width, videoSize.height)
                setVideoFrameRate(30)
                setVideoEncodingBitRate(4_000_000)
                setOrientationHint(orientationHintDegrees())
                setOutputFile(java.io.FileOutputStream(tmp).fd)
                prepare()
            }
            recorder = rec
            rec.surface
        } catch (e: Exception) {
            Log.e(TAG, "prepareClipRecorder failed", e)
            null
        }
    }

    /** Start a new clip on motion. Audio and video start together, in one
     *  continuous recording. With asPreroll, it is a 3-second rolling
     *  buffer segment instead: it records while armed with no motion
     *  yet, and motion turns it into the clip (see
     *  convertPrerollToMotion) so the few seconds before the motion
     *  are in the video. */
    private fun startClip(asPreroll: Boolean = false) {
        synchronized(clipLock) {
            if (recording || clipStarting) return
            if (cameraDevice == null) return
            clipStarting = true
        }
        val gen = ++sessionGen
        try {
            ensureImageReader()
            val surface = prepareClipRecorder(asPreroll)
            if (surface == null) {
                recordFailures++
                synchronized(clipLock) { clipStarting = false }
                sendStatus(getString(R.string.status_record_error))
                // The recorder could not be prepared — keep watching
                // (detection) instead of killing the watch. The next
                // motion will try again.
                try { startDetectionSession() } catch (_: Exception) {}
                return
            }
            synchronized(clipLock) { recorderSurface = surface }
            val readerSurface = imageReader!!.surface
            val device = cameraDevice ?: run {
                // The camera went away while the clip was being prepared —
                // drop the prepared recorder and its empty file.
                synchronized(clipLock) {
                    clipStarting = false
                    try { recorder?.release() } catch (_: Exception) {}
                    recorder = null
                    recorderSurface = null
                    try { currentClipFile?.delete() } catch (_: Exception) {}
                    currentClipFile = null
                }
                return
            }
            device.createCaptureSession(listOf(readerSurface, surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (gen != sessionGen) return
                    session = s
                    try {
                        val req = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            addTarget(readerSurface)
                            addTarget(surface)
                            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        }
                        s.setRepeatingRequest(req.build(), null, bgHandler)
                        // The recorder starts only once its surface is live
                        // in the session.
                        val rec = synchronized(clipLock) { recorder }
                        if (rec == null) {
                            synchronized(clipLock) { clipStarting = false }
                            return
                        }
                        try {
                            rec.start()
                            synchronized(clipLock) {
                                recording = true
                                isRecording = true
                                clipStarted = true
                                clipStarting = false
                                recordingStartedAt = System.currentTimeMillis()
                                lastMotionAt = recordingStartedAt
                                isPreroll = asPreroll
                                if (asPreroll) prerollStartedAt = recordingStartedAt
                            }
                            if (asPreroll) {
                                // A pre-roll segment, not a motion clip
                                // yet. It stays silent (still "watching")
                                // until motion turns it into a clip.
                            } else {
                                motionClipStarts++
                                sendStatus(getString(R.string.status_recording))
                            }
                            updateNotification()
                        } catch (e: Exception) {
                            Log.e(TAG, "clip start failed", e)
                            recordFailures++
                            synchronized(clipLock) { clipStarting = false }
                        }
                    } catch (e: Exception) {
                        // Same as the detection session: the camera can
                        // be closed between the session being created and
                        // onConfigured firing. Catch IllegalStateException
                        // too — a closed device must not crash the app.
                        Log.e(TAG, "clip request failed", e)
                        synchronized(clipLock) { clipStarting = false }
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (gen != sessionGen) return
                    recordFailures++
                    synchronized(clipLock) { clipStarting = false }
                    // The recording session failed to configure — keep
                    // watching instead of killing the watch.
                    try { startDetectionSession() } catch (_: Exception) {}
                }
            }, bgHandler)
        } catch (e: Exception) {
            Log.e(TAG, "startClip failed", e)
            synchronized(clipLock) { clipStarting = false }
            try { startDetectionSession() } catch (_: Exception) {}
        }
    }

    /** Does this finished file actually contain a video track? A
     *  recorder can start and still write no video — the surface
     *  never gets frames, or the encoder fails — leaving an
     *  audio-only or empty MP4. Such a file must never be filed
     *  as a clip or published as the session's video. */
    private fun hasVideoTrack(file: java.io.File): Boolean {
        if (!file.exists() || file.length() == 0L) return false
        var ex: android.media.MediaExtractor? = null
        try {
            ex = android.media.MediaExtractor()
            ex.setDataSource(file.absolutePath)
            for (i in 0 until ex.trackCount) {
                val mime = ex.getTrackFormat(i).getString(android.media.MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) return true
            }
            return false
        } catch (_: Exception) {
            return false
        } finally {
            try { ex?.release() } catch (_: Exception) {}
        }
    }

    /** Stop the current clip and file it. Call with clipLock held. Does NOT
     *  restart detection or send status — the caller does that. */
    private fun finishCurrentClipLocked() {
        if (!recording && !clipStarting) return
        val rec = recorder
        val started = clipStarted
        val wasPreroll = isPreroll
        recording = false
        isRecording = false
        clipStarting = false
        clipStarted = false
        isPreroll = false
        recorder = null
        recorderSurface = null
        if (rec != null) {
            try { if (started) rec.stop() } catch (_: Exception) {}
            try { rec.release() } catch (_: Exception) {}
        }
        val clip = currentClipFile
        currentClipFile = null
        if (clip != null && clip.exists() && clip.length() > 0 && hasVideoTrack(clip)) {
            if (wasPreroll) {
                // A finished pre-roll segment: keep it as the buffer
                // for the next motion, and drop the older one.
                try { lastPrerollFile?.delete() } catch (_: Exception) {}
                lastPrerollFile = clip
            } else {
                clipFiles.add(clip)
            }
        } else {
            // No video in the file — the recorder started but the
            // picture never made it in. Drop it and count the
            // failure so the report says so instead of publishing
            // an empty video.
            if (clip != null && clip.exists() && clip.length() > 0) recordFailures++
            try { clip?.delete() } catch (_: Exception) {}
        }
    }

    /** Motion was seen while a pre-roll segment is recording: turn that
     *  segment into the motion clip. The recorder is NOT stopped — it
     *  keeps recording the same file, so there is no gap at the moment
     *  motion starts. The previous completed pre-roll segment is filed
     *  ahead of it, so the video always opens a few seconds before the
     *  motion — the rolling lead-in. The splice between the two segments
     *  falls in the empty scene before the person enters, so it is not
     *  visible; without it, a motion that lands just after a segment
     *  rolls over would open with almost no lead-in and the person
     *  would appear to jump into the frame. Segments stay 6 seconds
     *  (the 3-second rotation in v1.44 starved the frames — the session
     *  was torn down and rebuilt too often to ever deliver frames). */
    private fun convertPrerollToMotion() {
        synchronized(clipLock) {
            if (!isPreroll || !recording) return
            isPreroll = false
            recordingStartedAt = System.currentTimeMillis()
            lastMotionAt = recordingStartedAt
            motionClipStarts++
            val prev = lastPrerollFile
            lastPrerollFile = null
            if (prev != null && prev.exists() && prev.length() > 0) {
                clipFiles.add(prev)
            } else {
                try { prev?.delete() } catch (_: Exception) {}
            }
        }
        sendStatus(getString(R.string.status_recording))
        updateNotification()
    }

    /** End the current clip on stillness (or the 30-minute cap), then go
     *  back to watching. Audio and video stop together, because the
     *  recorder is stopped, not paused. */
    private fun stopClip() {
        synchronized(clipLock) { finishCurrentClipLocked() }
        sendStatus(currentStatusText())
        updateNotification()
        startDetectionSession()
    }

    /** End of session (unlock / STOP): finalize the current clip, then join
     *  all clips into the one video for this session. */
    private fun finalizeSession() {
        synchronized(clipLock) {
            finishCurrentClipLocked()
            // A pre-roll segment that never became a motion clip is
            // just the rolling buffer — drop it, it is not footage.
            try { lastPrerollFile?.delete() } catch (_: Exception) {}
            lastPrerollFile = null
            // Only update the count when there is actually something to
            // file. A redundant second finalize (no clips left) must not
            // clobber the count back to 0.
            if (clipFiles.isNotEmpty()) clipsFinalized = clipFiles.size
            if (clipFiles.isEmpty()) return
            val name = currentFileName ?: return
            if (clipFiles.size == 1) {
                if (publishFile(clipFiles[0], name)) publishedName = name
            } else {
                val joined = java.io.File(cacheDir, "motionwatch_joined.mp4").apply {
                    if (exists()) delete()
                }
                if (joinClips(clipFiles, joined)) {
                    if (publishFile(joined, name)) publishedName = name
                    try { joined.delete() } catch (_: Exception) {}
                } else {
                    // Joining failed — publish the clips separately so no
                    // footage is lost.
                    var anyPart = false
                    clipFiles.forEachIndexed { idx, clip ->
                        if (publishFile(clip, name.replace(".mp4", "_part${idx + 1}.mp4"))) anyPart = true
                    }
                    if (anyPart) publishedName = name.replace(".mp4", "_part1.mp4")
                }
            }
            clipFiles.forEach { try { it.delete() } catch (_: Exception) {} }
            clipFiles.clear()
        }
    }

    /** Copy a finished file into Movies/MotionWatch. Returns true only
     *  when the file actually landed there — the report must not claim
     *  a video was published when the copy never happened. */
    private fun publishFile(source: java.io.File, displayName: String): Boolean {
        if (!source.exists() || source.length() == 0L) return false
        try {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/MotionWatch")
            }
            val uri: Uri? = contentResolver.insert(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values
            )
            if (uri != null) {
                contentResolver.openOutputStream(uri)?.use { out ->
                    java.io.FileInputStream(source).use { input -> input.copyTo(out) }
                }
                return true
            }
            return false
        } catch (e: Exception) {
            Log.e(TAG, "publishFile failed", e)
            return false
        }
    }

    /** Join the session's clips into one video, cutting audio and video
     *  together at each joint so the two tracks can never drift apart.
     *  Returns true when the joined file was written. */
    private fun joinClips(clips: List<java.io.File>, outFile: java.io.File): Boolean {
        if (clips.isEmpty()) return false
        var muxer: android.media.MediaMuxer? = null
        try {
            // All clips share the same encoder settings, so their track
            // formats match — take them from the first clip.
            val first = android.media.MediaExtractor()
            first.setDataSource(clips[0].absolutePath)
            var videoFormat: android.media.MediaFormat? = null
            var audioFormat: android.media.MediaFormat? = null
            for (i in 0 until first.trackCount) {
                val format = first.getTrackFormat(i)
                val mime = format.getString(android.media.MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && videoFormat == null) videoFormat = format
                else if (mime.startsWith("audio/") && audioFormat == null) audioFormat = format
            }
            first.release()
            if (videoFormat == null) return false
            muxer = android.media.MediaMuxer(outFile.absolutePath, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outVideo = muxer.addTrack(videoFormat)
            val outAudio = if (audioFormat != null) muxer.addTrack(audioFormat) else -1
            muxer.start()
            var videoOffsetUs = 0L
            var audioOffsetUs = 0L
            val buffer = java.nio.ByteBuffer.allocate(1024 * 1024)
            val info = android.media.MediaCodec.BufferInfo()
            for (clip in clips) {
                val extractor = android.media.MediaExtractor()
                extractor.setDataSource(clip.absolutePath)
                var videoTrack = -1
                var audioTrack = -1
                var videoDurationUs = 0L
                var audioDurationUs = 0L
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(android.media.MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("video/") && videoTrack < 0) {
                        videoTrack = i
                        videoDurationUs = try { format.getLong(android.media.MediaFormat.KEY_DURATION) } catch (_: Exception) { 0L }
                    } else if (mime.startsWith("audio/") && audioTrack < 0) {
                        audioTrack = i
                        audioDurationUs = try { format.getLong(android.media.MediaFormat.KEY_DURATION) } catch (_: Exception) { 0L }
                    }
                }
                // Copy the video track, then the audio track, shifting
                // timestamps so each clip follows the previous one.
                if (videoTrack >= 0) {
                    extractor.selectTrack(videoTrack)
                    var firstPts = -1L
                    var lastPts = 0L
                    var prevPts = 0L
                    var samples = 0
                    while (true) {
                        buffer.clear()
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) break
                        val pts = extractor.sampleTime
                        if (firstPts < 0) firstPts = pts
                        prevPts = lastPts
                        lastPts = pts
                        info.set(0, size, pts - firstPts + videoOffsetUs, extractor.sampleFlags)
                        muxer.writeSampleData(outVideo, buffer, info)
                        extractor.advance()
                        samples++
                    }
                    extractor.unselectTrack(videoTrack)
                    if (videoDurationUs <= 0 && samples > 0) {
                        videoDurationUs = (lastPts - firstPts) + if (samples > 1) maxOf(1L, lastPts - prevPts) else 33_333L
                    }
                    videoOffsetUs += videoDurationUs
                }
                if (audioTrack >= 0 && outAudio >= 0) {
                    extractor.selectTrack(audioTrack)
                    var firstPts = -1L
                    var lastPts = 0L
                    var prevPts = 0L
                    var samples = 0
                    while (true) {
                        buffer.clear()
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) break
                        val pts = extractor.sampleTime
                        if (firstPts < 0) firstPts = pts
                        prevPts = lastPts
                        lastPts = pts
                        info.set(0, size, pts - firstPts + audioOffsetUs, extractor.sampleFlags)
                        muxer.writeSampleData(outAudio, buffer, info)
                        extractor.advance()
                        samples++
                    }
                    extractor.unselectTrack(audioTrack)
                    if (audioDurationUs <= 0 && samples > 0) {
                        audioDurationUs = (lastPts - firstPts) + if (samples > 1) maxOf(1L, lastPts - prevPts) else 23_220L
                    }
                    audioOffsetUs += audioDurationUs
                }
                // A clip with no samples on a track still spans time — keep
                // that track's offset aligned with the other one.
                val spanUs = maxOf(videoDurationUs, audioDurationUs)
                if (videoTrack < 0) videoOffsetUs += spanUs
                if (audioTrack < 0) audioOffsetUs += spanUs
                extractor.release()
            }
            muxer.stop()
            muxer.release()
            muxer = null
            return true
        } catch (e: Exception) {
            Log.e(TAG, "joinClips failed", e)
            try { muxer?.release() } catch (_: Exception) {}
            try { outFile.delete() } catch (_: Exception) {}
            return false
        }
    }

    /** True while the session's clips are being saved on a background
     *  thread. The service stays alive until the save is done, so the app
     *  screen closing can never cut the file short. */
    @Volatile private var finalizing = false

    /** End the session: save the clips on a background thread, then stop.
     *  The save can take seconds for a long session, and doing it on the
     *  main thread froze the screen so STOP looked dead. The service stays
     *  alive (foreground) until the save is done — the file is fully
     *  written before the service stops itself. */
    private fun stopWatching() {
        armed = false
        isArmed = false
        beginFinalize()
    }

    /** Write a short session report to Downloads, so a "no file" test
     *  shows exactly where it stopped. Overwrites the previous one. */
    private fun writeSessionReport() {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val versionName = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        } catch (_: Exception) { "?" }
        val versionCode = try {
            if (Build.VERSION.SDK_INT >= 28) {
                packageManager.getPackageInfo(packageName, 0).longVersionCode.toString()
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0).versionCode.toString()
            }
        } catch (_: Exception) { "?" }
        val report = buildString {
            appendLine("Motion Watch — last session")
            appendLine("app version: $versionName (code $versionCode)")
            appendLine("started: ${if (sessionStartMs > 0) fmt.format(Date(sessionStartMs)) else "unknown"}")
            appendLine("armed (phone locked): ${if (armedMs > 0) "yes at " + fmt.format(Date(armedMs)) else "NO — the watch never armed"}")
            appendLine("frames analyzed while armed: $framesWhileArmed")
            appendLine("strongest change seen while armed: $lastStrongWhileArmed pixels (needs $lastAdaptiveNeed pixels changing by more than $lastAdaptiveDiff — bars adapt to light)")
            appendLine("scene brightness while armed: ${if (smoothBrightness < 0) "unknown" else smoothBrightness.toInt().toString() + " (0-255, low = dim)"}")
            appendLine("watchdog checks run: $stillnessCheckRuns")
            appendLine("watchdog camera reopens tried: $watchdogFires")
            appendLine("camera opened: $cameraOpens times")
            appendLine("camera in use: ${activeCameraId ?: "unknown"}")
            appendLine("display changes seen: $displayChanges")
            appendLine("display changes while armed: $displayChangesWhileArmed")
            appendLine("longest gap between frames while armed: ${longestFrameGapMs} ms (small = frames kept flowing across display changes)")
            appendLine("session configured: ${if (sessionConfigured) "yes" else "no"}")
            appendLine("session request failures: $sessionRequestFailures")
            appendLine("camera open at end: ${if (cameraDevice != null) "yes" else "no"}")
            appendLine("motion clips started: $motionClipStarts")
            appendLine("clips finalized: $clipsFinalized")
            appendLine("recording failures: $recordFailures")
            appendLine("file published: ${publishedName ?: "NONE"}")
        }
        try {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, "MotionWatch-last-session.txt")
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, "Download")
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            uri?.let {
                contentResolver.openOutputStream(it)?.use { out ->
                    out.write(report.toByteArray())
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "session report failed", e)
        }
    }

    /** Rewrite the heartbeat file in Downloads with the session's
     *  current state. Called every 30 seconds while the watch runs.
     *  If the service is killed, this file is what is left to say
     *  when it last checked in and what it was doing. */
    private fun writeHeartbeat() {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val now = System.currentTimeMillis()
        val text = buildString {
            appendLine("Motion Watch — heartbeat (the watch stopped without saving)")
            appendLine("last heartbeat: ${fmt.format(Date(now))}")
            appendLine("started: ${if (sessionStartMs > 0) fmt.format(Date(sessionStartMs)) else "unknown"}")
            appendLine("armed (phone locked): ${if (armedMs > 0) "yes at " + fmt.format(Date(armedMs)) else "NO — the watch never armed"}")
            appendLine("frames analyzed while armed: $framesWhileArmed")
            appendLine("strongest change seen while armed: $lastStrongWhileArmed pixels (needs $lastAdaptiveNeed pixels changing by more than $lastAdaptiveDiff — bars adapt to light)")
            appendLine("scene brightness while armed: ${if (smoothBrightness < 0) "unknown" else smoothBrightness.toInt().toString() + " (0-255, low = dim)"}")
            appendLine("motion clips started: $motionClipStarts")
            appendLine("clips finalized: $clipsFinalized")
            appendLine("recording failures: $recordFailures")
            appendLine("camera open: ${if (cameraDevice != null) "yes" else "no"}")
            appendLine("session configured: ${if (sessionConfigured) "yes" else "no"}")
            appendLine("If you see this file, the watch was killed before it could save — send it to Muse.")
        }
        try {
            var uri = heartbeatUri
            if (uri == null) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, "MotionWatch-heartbeat.txt")
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, "Download")
                }
                uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                heartbeatUri = uri
            }
            if (uri != null) {
                try {
                    contentResolver.openOutputStream(uri, "wt")?.use { out ->
                        out.write(text.toByteArray())
                    }
                } catch (_: Exception) {
                    // The old file is gone (deleted or moved) — forget
                    // it so the next heartbeat inserts a fresh one.
                    heartbeatUri = null
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "heartbeat failed", e)
        }
        lastHeartbeatMs = now
    }

    /** Remove the heartbeat file. Called when the session ends
     *  normally, so a leftover heartbeat always means a kill. */
    private fun deleteHeartbeat() {
        val uri = heartbeatUri
        heartbeatUri = null
        if (uri != null) {
            try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}
        }
    }

    private fun beginFinalize() {
        if (finalizing) return
        finalizing = true
        updateNotification()
        Thread {
            try {
                finalizeSession()
            } catch (e: Exception) {
                Log.e(TAG, "finalize failed", e)
            }
            try { writeSessionReport() } catch (_: Exception) {}
            try { deleteHeartbeat() } catch (_: Exception) {}
            try { closeCamera() } catch (_: Exception) {}
            // Do NOT reset finalizing here. stopSelf() runs onDestroy()
            // right after this, and onDestroy() only skips its
            // last-chance save when finalizing is still true. Resetting
            // it first made onDestroy() save a second time — and that
            // second save overwrote clipsFinalized to 0 (the clips were
            // already published and cleared) and wrote a duplicate
            // report. The service is being destroyed, so the flag
            // never needs resetting.
            updateNotification()
            try { sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName)) } catch (_: Exception) {}
            try { stopSelf() } catch (_: Exception) {}
        }.start()
    }

    // ---------- notification & status ----------

    private fun buildNotification(text: String): Notification {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID, getString(R.string.notif_channel),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pending = android.app.PendingIntent.getActivity(
            this, 0, openIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(notifText()))
    }

    private fun sendStatus(text: String) {
        // Explicit (same-app) broadcast: an implicit one was not reaching
        // the activity on this phone, so the status stayed "Starting…" and
        // the app never closed on unlock.
        sendBroadcast(Intent(ACTION_STATUS).setPackage(packageName).apply {
            putExtra(EXTRA_STATUS, text)
            putExtra(EXTRA_WATCHING, recording)
            putExtra(EXTRA_ARMED, armed)
        })
    }

    companion object {
        private const val TAG = "MotionWatch"
        private const val CHANNEL_ID = "motion_watch"
        private const val NOTIFICATION_ID = 1
        private const val STRONG_DIFF = 25        // a pixel counts as changed when it moves by more than this
        private const val STRONG_PIXELS = 50      // changed pixels needed (of 4800) to count as motion
        private const val STILL_MS = 5_000L      // pause 5s after motion ends
        private const val MAX_CLIP_MS = 30 * 60 * 1000L // one file per session, capped at 30 min

        const val ACTION_STOPPED = "com.therondunn007.motionwatch.STOPPED"
        const val ACTION_STATUS = "com.therondunn007.motionwatch.STATUS"
        const val ACTION_REQUEST_STATUS = "com.therondunn007.motionwatch.REQUEST_STATUS"
        const val ACTION_REQUEST_STOP = "com.therondunn007.motionwatch.REQUEST_STOP"
        const val EXTRA_STATUS = "status"
        const val EXTRA_WATCHING = "watching"
        const val EXTRA_ARMED = "armed"

        @Volatile var isRunning = false
        /** Current armed state, mirrored for the activity to read directly. */
        @Volatile var isArmed = false
        /** True while a clip is recording, mirrored for the activity. */
        @Volatile var isRecording = false
        /** Sticky: set when the phone locks after START. The activity reads
         *  this on resume to close itself on unlock — it does not depend on
         *  a broadcast arriving. Only the activity clears it (when it
         *  closes, or when a new session starts). */
        @Volatile var sessionWasArmed = false
    }
}
