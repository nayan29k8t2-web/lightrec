package com.lightrec.screenrecorder

import android.annotation.SuppressLint
import android.app.*
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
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

enum class RecState { IDLE, REC, PAUSED }

/**
 * Owns the always-on floating bar and the recording itself.
 * The bar is shown as soon as the service starts and stays through idle / recording / paused.
 */
class RecorderService : Service() {

    private var projection: MediaProjection? = null
    private var recorder: MediaRecorder? = null
    private var vDisplay: VirtualDisplay? = null

    private var wm: WindowManager? = null
    private var bar: View? = null
    private var barHide = true
    private var timerText: TextView? = null
    private var mainBtn: TextView? = null
    private var stopBtn: TextView? = null

    private var outUri: Uri? = null
    private var outPfd: ParcelFileDescriptor? = null
    private var outFile: File? = null

    private var micActive = false
    private var accumMs = 0L
    private var resumedAt = 0L
    private val handler = Handler(Looper.getMainLooper())

    // Ticks once per second, and only while actively recording.
    private val tick = object : Runnable {
        override fun run() {
            updateTimer()
            handler.postDelayed(this, 1000)
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() { stopRecording() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SHOW_BAR -> { applyForeground(); ensureBar(); refresh() }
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
        val audioGranted = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val wantAudio = Prefs.audio(this) && audioGranted
        micActive = wantAudio
        state = RecState.REC            // makes the foreground type "mediaProjection" (needed before getMediaProjection)

        try {
            applyForeground()

            val code = i.getIntExtra(X_CODE, Activity.RESULT_CANCELED)
            @Suppress("DEPRECATION")
            val data = i.getParcelableExtra<Intent>(X_DATA) ?: throw IllegalStateException("no projection data")
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = mpm.getMediaProjection(code, data)
            projection!!.registerCallback(projectionCallback, handler) // required on Android 14+

            // ---- size
            val dm = DisplayMetrics()
            (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
                .getDisplay(android.view.Display.DEFAULT_DISPLAY).getRealMetrics(dm)
            var w = dm.widthPixels
            var h = dm.heightPixels
            val target = Prefs.height(this)               // target for the SHORT side, 0 = native
            val short = minOf(w, h)
            if (target in 1 until short) {
                val f = target.toFloat() / short
                w = even((w * f).toInt()); h = even((h * f).toInt())
            } else { w = even(w); h = even(h) }

            // ---- recorder (hardware H.264 encoder => very low CPU)
            val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
            if (wantAudio) r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            openOutput(r)
            r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            if (wantAudio) {
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                r.setAudioEncodingBitRate(96_000)
                r.setAudioSamplingRate(44_100)
            }
            r.setVideoSize(w, h)
            r.setVideoFrameRate(Prefs.fps(this))
            r.setVideoEncodingBitRate(Prefs.bitrateMbps(this) * 1_000_000)
            r.prepare()
            recorder = r

            vDisplay = projection!!.createVirtualDisplay(
                "LightRec", w, h, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null
            )
            r.start()

            accumMs = 0
            resumedAt = SystemClock.elapsedRealtime()
            ensureBar()
            handler.removeCallbacks(tick)
            handler.post(tick)
            refresh()
        } catch (e: Exception) {
            Toast.makeText(this, "Could not start: ${e.message}", Toast.LENGTH_LONG).show()
            releaseRecording(deleteOutput = true)
            state = RecState.IDLE
            micActive = false
            try { applyForeground() } catch (_: Exception) { }
            ensureBar()
            refresh()
        }
    }

    private fun even(v: Int) = v and 1.inv()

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
        if (state == RecState.IDLE) return
        try {
            val now = SystemClock.elapsedRealtime()
            if (state == RecState.REC) {
                r.pause()
                accumMs += now - resumedAt
                state = RecState.PAUSED
                handler.removeCallbacks(tick)
            } else {
                r.resume()
                resumedAt = now
                state = RecState.REC
                handler.removeCallbacks(tick)
                handler.post(tick)
            }
        } catch (_: Exception) { }
        refresh()
    }

    /** Ends the recording but KEEPS the service and the floating bar alive. */
    private fun stopRecording() {
        if (state == RecState.IDLE) return
        handler.removeCallbacks(tick)
        var ok = true
        try { recorder?.stop() } catch (_: RuntimeException) { ok = false } // e.g. stopped too quickly
        releaseRecording(deleteOutput = !ok)
        state = RecState.IDLE
        micActive = false
        if (ok) Toast.makeText(this, "Saved to Movies/ScreenRecorder", Toast.LENGTH_SHORT).show()
        try { applyForeground() } catch (_: Exception) { }
        ensureBar()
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
        handler.removeCallbacks(tick)
        if (state != RecState.IDLE) {
            var ok = true
            try { recorder?.stop() } catch (_: RuntimeException) { ok = false }
            releaseRecording(deleteOutput = !ok)
            state = RecState.IDLE
        }
        removeBar()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- floating bar
    private fun ensureBar() {
        val hide = Prefs.hideBar(this)
        if (bar != null && hide == barHide) return
        removeBar()
        if (!Settings.canDrawOverlays(this)) return
        addBar(hide)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addBar(hideFromVideo: Boolean) {
        val dp = resources.displayMetrics.density
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        barHide = hideFromVideo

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
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (hideFromVideo) flags = flags or WindowManager.LayoutParams.FLAG_SECURE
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
        state != RecState.IDLE ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                (if (micActive) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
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
                    .addAction(
                        act(
                            if (paused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause,
                            if (paused) "Resume" else "Pause", svcPi(ACTION_TOGGLE, 1)
                        )
                    )
                    .addAction(act(android.R.drawable.ic_menu_close_clear_cancel, "Stop", svcPi(ACTION_STOP, 2)))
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

        @Volatile var state = RecState.IDLE
    }
}
