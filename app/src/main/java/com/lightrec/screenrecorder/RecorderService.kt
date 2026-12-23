package com.lightrec.screenrecorder

import android.annotation.SuppressLint
import android.app.*
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.sqrt

enum class RecState { IDLE, REC, PAUSED }

/**
 * Owns the floating bar and the recording itself.
 *
 * Android gives an app no way to exclude its own overlay from a full-screen recording
 * (FLAG_SECURE only turns it into a black box), so the bar is simply NOT on screen while
 * frames are being recorded. It is visible when idle and when paused (nothing is recorded then).
 * While recording, pause with a phone shake or the notification.
 */
class RecorderService : Service() {

    private var projection: MediaProjection? = null
    private var recorder: MediaRecorder? = null
    private var vDisplay: VirtualDisplay? = null
    private var capW = 0
    private var capH = 0
    private var capDpi = 0

    private var wm: WindowManager? = null
    private var bar: View? = null
    private var timerText: TextView? = null
    private var mainBtn: TextView? = null
    private var stopBtn: TextView? = null

    private var outUri: Uri? = null
    private var outPfd: ParcelFileDescriptor? = null
    private var outFile: File? = null

    private var resumePending = false
    private var accumMs = 0L
    private var resumedAt = 0L
    private val handler = Handler(Looper.getMainLooper())

    // shake detection (registered only while actively recording with the bar hidden)
    private var sensorMgr: SensorManager? = null
    private var shakeListener: SensorEventListener? = null
    private var lastSpike = 0L
    private var lastTrigger = 0L

    // Ticks once per second, only while the bar is visible AND recording (i.e. "show during recording" mode).
    private val tick = object : Runnable {
        override fun run() {
            updateTimer()
            handler.postDelayed(this, 1000)
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() { stopRecording() }
    }

    /** Runs a moment after the bar was removed, so not a single frame of it reaches the video. */
    private val beginCapture = Runnable {
        val r = recorder
        val p = projection
        if (r == null || p == null) return@Runnable
        try {
            vDisplay = p.createVirtualDisplay(
                "LightRec", capW, capH, capDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null
            )
            r.start()
            accumMs = 0
            resumedAt = SystemClock.elapsedRealtime()
            startTick()
            startShake()
            refresh()
        } catch (e: Exception) {
            failStart(e)
        }
    }

    private val doResume = Runnable {
        resumePending = false
        val r = recorder ?: return@Runnable
        try {
            r.resume()
            resumedAt = SystemClock.elapsedRealtime()
            state = RecState.REC
            startTick()
            startShake()
        } catch (_: Exception) { }
        refresh()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SHOW_BAR -> { applyForeground(); syncBar(); refresh() }
            ACTION_START -> if (state == RecState.IDLE) startRecording(intent!!) else applyForeground()
            ACTION_TOGGLE -> togglePause()
            ACTION_STOP -> stopRecording()
            ACTION_EXIT -> exit()
            else -> if (state == RecState.IDLE && bar == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    // ---------------------------------------------------------------- recording
    private fun startRecording(i: Intent) {
        state = RecState.REC            // makes the foreground type "mediaProjection" (needed before getMediaProjection)

        try {
            applyForeground()

            val code = i.getIntExtra(X_CODE, Activity.RESULT_CANCELED)
            @Suppress("DEPRECATION")
            val data = i.getParcelableExtra<Intent>(X_DATA) ?: throw IllegalStateException("no projection data")
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = mpm.getMediaProjection(code, data)
            projection!!.registerCallback(projectionCallback, handler) // required on Android 14+

            // ---- size (short side = chosen resolution, 0 = native)
            val dm = DisplayMetrics()
            (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
                .getDisplay(android.view.Display.DEFAULT_DISPLAY).getRealMetrics(dm)
            var w = dm.widthPixels
            var h = dm.heightPixels
            val target = Prefs.height(this)
            val short = minOf(w, h)
            if (target in 1 until short) {
                val f = target.toFloat() / short
                w = (w * f).toInt(); h = (h * f).toInt()
            }
            capDpi = dm.densityDpi

            // ---- recorder: hardware encoder, video only. Try H.265 first (smaller), fall back to H.264.
            val wantHevc = Prefs.hevc(this) && Codecs.hevcAvailable()
            val r = try {
                buildRecorder(wantHevc, w, h)
            } catch (e: Exception) {
                if (!wantHevc) throw e
                discardOutput()
                buildRecorder(false, w, h)
            }
            recorder = r

            // Take the bar off screen FIRST, then start capturing after the compositor has dropped it.
            val hide = Prefs.hideWhileRecording(this)
            if (hide) removeBar()
            refresh()
            handler.postDelayed(beginCapture, if (hide) HIDE_DELAY_MS else 0L)
        } catch (e: Exception) {
            failStart(e)
        }
    }

    /** Builds and prepares a video-only MediaRecorder; sets capW/capH to the size the encoder accepts. */
    private fun buildRecorder(hevc: Boolean, baseW: Int, baseH: Int): MediaRecorder {
        val mime = if (hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        val (w, h) = Codecs.fit(mime, baseW, baseH)
        val bps = Codecs.clampBitrate(mime, Prefs.effectiveKbps(this) * 1000)

        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
        try {
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            openOutput(r)
            r.setVideoEncoder(if (hevc) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264)
            r.setVideoSize(w, h)
            r.setVideoFrameRate(Prefs.fps(this))
            r.setVideoEncodingBitRate(bps)
            if (Prefs.limitOn(this) && Prefs.limitStop(this)) {
                // Hard guarantee: the file can never grow past the chosen size.
                r.setMaxFileSize(Prefs.limitMb(this) * 1_000_000L)
                r.setOnInfoListener { _, what, _ ->
                    if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED)
                        stopRecording(keepOnError = true, message = "Size limit reached - video saved")
                }
            }
            r.prepare()
        } catch (e: Exception) {
            try { r.release() } catch (_: Exception) { }
            throw e
        }
        capW = w; capH = h
        return r
    }

    /** Throws away the output of a recorder that failed to prepare (used before retrying with H.264). */
    private fun discardOutput() {
        try { outPfd?.close() } catch (_: Exception) { }
        outPfd = null
        outUri?.let { try { contentResolver.delete(it, null, null) } catch (_: Exception) { } }
        outUri = null
        outFile?.delete()
        outFile = null
    }

    private fun failStart(e: Exception) {
        Toast.makeText(this, "Could not start: ${e.message}", Toast.LENGTH_LONG).show()
        handler.removeCallbacks(beginCapture)
        handler.removeCallbacks(tick)
        stopShake()
        releaseRecording(deleteOutput = true)
        state = RecState.IDLE
        try { applyForeground() } catch (_: Exception) { }
        syncBar()
        refresh()
    }

    private fun openOutput(r: MediaRecorder) {
        val name = "REC_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        if (Build.VERSION.SDK_INT >= 29) {
            val cv = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ScreenRecorder")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            outUri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv)
            outPfd = contentResolver.openFileDescriptor(outUri!!, "w")
            r.setOutputFile(outPfd!!.fileDescriptor)
        } else {
            val dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES)!!.also { it.mkdirs() }
            outFile = File(dir, name)
            r.setOutputFile(outFile!!.absolutePath)
        }
    }

    private fun togglePause() {
        val r = recorder ?: return
        if (state == RecState.IDLE || resumePending) return
        try {
            if (state == RecState.REC) {
                r.pause()
                accumMs += SystemClock.elapsedRealtime() - resumedAt
                state = RecState.PAUSED
                handler.removeCallbacks(tick)
                stopShake()
                syncBar()          // paused => nothing is being recorded, so the bar may show again
                refresh()
            } else if (Prefs.hideWhileRecording(this)) {
                resumePending = true
                removeBar()        // hide first, resume only after it is really gone
                handler.postDelayed(doResume, HIDE_DELAY_MS)
            } else {
                doResume.run()
            }
        } catch (_: Exception) { refresh() }
    }

    /** Ends the recording but KEEPS the service and the floating bar alive. */
    private fun stopRecording(keepOnError: Boolean = false, message: String = "Saved to Movies/ScreenRecorder") {
        if (state == RecState.IDLE) return
        handler.removeCallbacks(tick)
        handler.removeCallbacks(beginCapture)
        handler.removeCallbacks(doResume)
        resumePending = false
        stopShake()
        var ok = true
        // stop() throws if almost nothing was recorded; after a size-limit stop the file is still good.
        try { recorder?.stop() } catch (_: RuntimeException) { ok = keepOnError }
        releaseRecording(deleteOutput = !ok)
        state = RecState.IDLE
        if (ok) Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        try { applyForeground() } catch (_: Exception) { }
        syncBar()
        refresh()
    }

    private fun releaseRecording(deleteOutput: Boolean) {
        try { recorder?.release() } catch (_: Exception) { }
        recorder = null
        try { vDisplay?.release() } catch (_: Exception) { }
        vDisplay = null
        try { projection?.unregisterCallback(projectionCallback); projection?.stop() } catch (_: Exception) { }
        projection = null
        try { outPfd?.close() } catch (_: Exception) { }
        outPfd = null
        outUri?.let {
            if (deleteOutput) contentResolver.delete(it, null, null)
            else contentResolver.update(it, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        }
        outUri = null
        if (deleteOutput) outFile?.delete()
        outFile = null
    }

    /** Full shutdown: only from the notification's Exit or the app's "Close floating bar". */
    private fun exit() {
        if (state != RecState.IDLE) stopRecording()
        removeBar()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        stopShake()
        if (state != RecState.IDLE) {
            var ok = true
            try { recorder?.stop() } catch (_: RuntimeException) { ok = false }
            releaseRecording(deleteOutput = !ok)
            state = RecState.IDLE
        }
        removeBar()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- shake to pause
    private fun startShake() {
        if (!Prefs.hideWhileRecording(this) || shakeListener != null) return
        val mgr = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val acc = mgr.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        val l = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                val g = sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]) /
                    SensorManager.GRAVITY_EARTH
                if (g < SHAKE_G) return
                val now = SystemClock.elapsedRealtime()
                if (now - lastTrigger < 1500) return
                val dt = now - lastSpike
                when {
                    dt < 120 -> { }                                   // same swing
                    lastSpike != 0L && dt <= 900 -> {                 // a second swing right after: that's a shake
                        lastSpike = 0
                        lastTrigger = now
                        togglePause()
                    }
                    else -> lastSpike = now
                }
            }
            override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        }
        lastSpike = 0
        sensorMgr = mgr
        shakeListener = l
        mgr.registerListener(l, acc, SensorManager.SENSOR_DELAY_UI)
    }

    private fun stopShake() {
        shakeListener?.let { sensorMgr?.unregisterListener(it) }
        shakeListener = null
        sensorMgr = null
    }

    // ---------------------------------------------------------------- floating bar
    private fun startTick() {
        handler.removeCallbacks(tick)
        if (!Prefs.hideWhileRecording(this)) handler.post(tick)   // no wake-ups needed while the bar is hidden
    }

    /** Bar is shown when idle or paused, and while recording only if the user chose "show". */
    private fun syncBar() {
        val show = state != RecState.REC || !Prefs.hideWhileRecording(this)
        if (show) ensureBar() else removeBar()
    }

    private fun ensureBar() {
        if (bar != null) return
        if (!Settings.canDrawOverlays(this)) return
        addBar()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addBar() {
        val dp = resources.displayMetrics.density
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        fun btn(label: String, color: Int, click: () -> Unit) = TextView(this).apply {
            text = label; textSize = 16f; setTextColor(color); gravity = Gravity.CENTER
            setPadding((14 * dp).toInt(), (8 * dp).toInt(), (14 * dp).toInt(), (8 * dp).toInt())
            setOnClickListener { click() }
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((12 * dp).toInt(), (2 * dp).toInt(), (6 * dp).toInt(), (2 * dp).toInt())
            background = GradientDrawable().apply { setColor(0xE6212121.toInt()); cornerRadius = 28 * dp }
        }
        timerText = TextView(this).apply { textSize = 14f; setTextColor(Color.WHITE) }
        mainBtn = btn("●", 0xFFFF5252.toInt()) {
            if (state == RecState.IDLE) openCapture() else togglePause()
        }
        stopBtn = btn("■", 0xFFFF5252.toInt()) { stopRecording() }
        row.addView(timerText); row.addView(mainBtn); row.addView(stopBtn)

        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            type, flags, PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = Prefs.barX(this@RecorderService, (16 * dp).toInt())
            y = Prefs.barY(this@RecorderService, (90 * dp).toInt())
        }

        // drag by holding the bar (timer / padding area); position is remembered
        val drag = object : View.OnTouchListener {
            var sx = 0; var sy = 0; var tx = 0f; var ty = 0f
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> { sx = lp.x; sy = lp.y; tx = e.rawX; ty = e.rawY }
                    MotionEvent.ACTION_MOVE -> {
                        lp.x = sx + (e.rawX - tx).toInt(); lp.y = sy + (e.rawY - ty).toInt()
                        try { wm?.updateViewLayout(row, lp) } catch (_: Exception) { }
                    }
                    MotionEvent.ACTION_UP ->
                        Prefs.sp(this@RecorderService).edit().putInt("barX", lp.x).putInt("barY", lp.y).apply()
                }
                return true
            }
        }
        row.setOnTouchListener(drag)
        timerText!!.setOnTouchListener(drag)

        try { wm!!.addView(row, lp); bar = row } catch (_: Exception) { bar = null }
        refresh()
    }

    private fun removeBar() {
        bar?.let { try { wm?.removeView(it) } catch (_: Exception) { } }
        bar = null; timerText = null; mainBtn = null; stopBtn = null
    }

    private fun openCapture() {
        try {
            startActivity(Intent(this, CaptureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Toast.makeText(this, "Open LightRec once and try again", Toast.LENGTH_LONG).show()
        }
    }

    /** Syncs bar + notification with the current state. */
    private fun refresh() {
        mainBtn?.apply {
            text = when (state) { RecState.IDLE -> "●"; RecState.REC -> "❚❚"; RecState.PAUSED -> "▶" }
            setTextColor(if (state == RecState.IDLE) 0xFFFF5252.toInt() else Color.WHITE)
        }
        stopBtn?.visibility = if (state == RecState.IDLE) View.GONE else View.VISIBLE
        updateTimer()
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_ID, buildNotification())
    }

    private fun updateTimer() {
        val t = timerText ?: return
        if (state == RecState.IDLE) { t.text = "Ready"; return }
        val ms = accumMs + if (state == RecState.REC) SystemClock.elapsedRealtime() - resumedAt else 0L
        val s = ms / 1000
        val txt = if (s >= 3600) String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
        else String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
        t.text = if (state == RecState.PAUSED) "$txt ⏸" else txt
    }

    // ---------------------------------------------------------------- foreground + notification
    private fun fgType(): Int = when {
        Build.VERSION.SDK_INT < 29 -> 0
        state != RecState.IDLE -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        // idle: only the floating bar is running, no screen capture yet
        Build.VERSION.SDK_INT >= 34 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        else -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
    }

    private fun applyForeground() {
        createChannel()
        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, fgType()) else startForeground(NOTIF_ID, n)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Recorder", NotificationManager.IMPORTANCE_LOW))
        }
    }

    private fun svcPi(action: String, req: Int) = PendingIntent.getService(
        this, req, Intent(this, RecorderService::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun act(icon: Int, title: String, pi: PendingIntent) =
        Notification.Action.Builder(Icon.createWithResource(this, icon), title, pi).build()

    private fun buildNotification(): Notification {
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        b.setSmallIcon(android.R.drawable.ic_media_play).setOngoing(true)

        when (state) {
            RecState.IDLE -> {
                val rec = PendingIntent.getActivity(
                    this, 3, Intent(this, CaptureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                b.setContentTitle("LightRec is ready").setContentText("Tap ● on the floating bar to record")
                    .addAction(act(android.R.drawable.ic_media_play, "Record", rec))
                    .addAction(act(android.R.drawable.ic_menu_close_clear_cancel, "Exit", svcPi(ACTION_EXIT, 4)))
            }
            RecState.REC, RecState.PAUSED -> {
                val paused = state == RecState.PAUSED
                b.setContentTitle(if (paused) "Recording paused" else "Recording screen")
                if (!paused && Prefs.hideWhileRecording(this)) b.setContentText("Shake the phone to pause")
                b.addAction(
                    act(
                        if (paused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause,
                        if (paused) "Resume" else "Pause", svcPi(ACTION_TOGGLE, 1)
                    )
                ).addAction(act(android.R.drawable.ic_menu_close_clear_cancel, "Stop", svcPi(ACTION_STOP, 2)))
            }
        }
        return b.build()
    }

    companion object {
        const val ACTION_SHOW_BAR = "com.lightrec.SHOW_BAR"
        const val ACTION_START = "com.lightrec.START"
        const val ACTION_TOGGLE = "com.lightrec.TOGGLE"
        const val ACTION_STOP = "com.lightrec.STOP"
        const val ACTION_EXIT = "com.lightrec.EXIT"
        const val X_CODE = "code"
        const val X_DATA = "data"
        private const val CHANNEL = "rec"
        private const val NOTIF_ID = 42
        private const val HIDE_DELAY_MS = 400L     // time for the removed bar to leave the screen before capture starts
        private const val SHAKE_G = 2.6f

        @Volatile var state = RecState.IDLE
    }
}
