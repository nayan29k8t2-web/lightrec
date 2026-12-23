package com.lightrec.screenrecorder

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.*
import java.util.Locale

class MainActivity : Activity() {

    private val resLabels = arrayOf("Native (device)", "1080p", "720p", "480p", "360p", "240p", "144p")
    private val resValues = intArrayOf(0, 1080, 720, 480, 360, 240, 144)
    private val fpsLabels = arrayOf("5 fps", "10 fps", "15 fps", "24 fps", "30 fps", "60 fps")
    private val fpsValues = intArrayOf(5, 10, 15, 24, 30, 60)
    private val brLabels = arrayOf(
        "100 kbps", "150 kbps", "200 kbps", "300 kbps", "500 kbps", "1 Mbps",
        "2 Mbps", "4 Mbps", "6 Mbps", "8 Mbps", "12 Mbps", "16 Mbps", "24 Mbps"
    )
    private val brValues = intArrayOf(100, 150, 200, 300, 500, 1000, 2000, 4000, 6000, 8000, 12000, 16000, 24000)
    private val mbLabels = arrayOf("2 MB", "5 MB", "10 MB", "20 MB", "50 MB", "100 MB", "250 MB")
    private val mbValues = intArrayOf(2, 5, 10, 20, 50, 100, 250)
    private val minLabels = arrayOf("1 min", "2 min", "4 min", "10 min", "20 min", "30 min", "60 min")
    private val minValues = intArrayOf(1, 2, 4, 10, 20, 30, 60)

    private lateinit var resSp: Spinner
    private lateinit var fpsSp: Spinner
    private lateinit var brSp: Spinner
    private lateinit var mbSp: Spinner
    private lateinit var minSp: Spinner
    private lateinit var limitSw: Switch
    private lateinit var stopSw: Switch
    private lateinit var hevcSw: Switch
    private lateinit var hideSw: Switch
    private lateinit var status: TextView
    private lateinit var estimate: TextView

    private var ready = false
    private var askedNotif = false
    private var askedOverlay = false

    private fun idx(a: IntArray, v: Int) = a.indexOf(v).coerceAtLeast(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        val pad = (20 * dp).toInt()

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        col.addView(TextView(this).apply { text = "LightRec"; textSize = 28f; setTextColor(Color.BLACK) })
        col.addView(TextView(this).apply {
            text = "Tiny-file screen recorder · video only, no audio"; textSize = 13f
            setPadding(0, 0, 0, pad / 2)
        })
        status = TextView(this).apply { textSize = 13f; setPadding(0, 0, 0, pad / 2) }
        col.addView(status)

        col.addView(Button(this).apply {
            text = "Smallest-file preset (240p · 10 fps · 10 MB per 4 min)"
            setOnClickListener { applySmallestPreset() }
        })

        resSp = spinner(col, "Resolution", resLabels, idx(resValues, Prefs.height(this)))
        fpsSp = spinner(col, "Frame rate", fpsLabels, idx(fpsValues, Prefs.fps(this)))

        limitSw = Switch(this).apply {
            text = "Limit file size (bitrate is worked out for you)"
            isChecked = Prefs.limitOn(this@MainActivity)
            setPadding(0, pad / 2, 0, 0)
            setOnCheckedChangeListener { _, _ -> save() }
        }
        col.addView(limitSw)
        mbSp = spinner(col, "Maximum size", mbLabels, idx(mbValues, Prefs.limitMb(this)))
        minSp = spinner(col, "For a recording of about", minLabels, idx(minValues, Prefs.limitMin(this)))
        stopSw = Switch(this).apply {
            text = "Auto-stop if the size limit is reached"
            isChecked = Prefs.limitStop(this@MainActivity)
            setPadding(0, pad / 4, 0, 0)
            setOnCheckedChangeListener { _, _ -> save() }
        }
        col.addView(stopSw)
        brSp = spinner(col, "Bitrate (used when the size limit is off)", brLabels, idx(brValues, Prefs.bitrateKbps(this)))

        val hevcOk = Codecs.hevcAvailable()
        hevcSw = Switch(this).apply {
            text = if (hevcOk) "Use H.265 (HEVC): usually 20-40% smaller files"
            else "H.265 is not available on this phone's hardware encoder"
            isEnabled = hevcOk
            isChecked = hevcOk && Prefs.hevc(this@MainActivity)
            setPadding(0, pad / 2, 0, 0)
            setOnCheckedChangeListener { _, _ -> save() }
        }
        col.addView(hevcSw)

        estimate = TextView(this).apply { textSize = 13f; setTextColor(Color.BLACK); setPadding(0, pad / 2, 0, pad / 2) }
        col.addView(estimate)

        hideSw = Switch(this).apply {
            text = "Hide floating bar while recording (shake phone to pause)"
            isChecked = Prefs.hideWhileRecording(this@MainActivity)
            setPadding(0, pad / 4, 0, pad / 2)
            setOnCheckedChangeListener { _, _ -> save(); startBarFlow() }
        }
        col.addView(hideSw)

        col.addView(Button(this).apply {
            text = "Start recording now"
            setOnClickListener {
                if (RecorderService.state != RecState.IDLE) {
                    Toast.makeText(this@MainActivity, "Already recording", Toast.LENGTH_SHORT).show()
                } else {
                    save()
                    startActivity(Intent(this@MainActivity, CaptureActivity::class.java))
                    finish() // the floating bar lives in the service, so free the UI
                }
            }
        })
        col.addView(Button(this).apply {
            text = "Show floating bar"
            setOnClickListener { askedOverlay = false; if (!ensureOverlay()) return@setOnClickListener; startBarFlow() }
        })
        col.addView(Button(this).apply {
            text = "Close floating bar"
            setOnClickListener {
                startService(Intent(this@MainActivity, RecorderService::class.java).setAction(RecorderService.ACTION_EXIT))
                status.text = "Floating bar closed. Tap \"Show floating bar\" to bring it back."
            }
        })
        col.addView(TextView(this).apply {
            text = "Tip: for the smallest files use 240p or 144p at 5-10 fps with the size limit on. " +
                "Settings apply to the next recording. Videos go to Movies/ScreenRecorder.\n\n" +
                "The floating bar is on screen whenever you are not recording: tap ● to record. While recording it " +
                "hides itself so it never appears in your video. Shake the phone (or use the notification) to pause; " +
                "the bar comes back while paused."
            textSize = 12f; gravity = Gravity.START; setPadding(0, pad, 0, 0)
        })
        setContentView(ScrollView(this).apply { addView(col) })
        ready = true
        refreshUi()
        ensureOverlay()
    }

    override fun onResume() {
        super.onResume()
        if (Settings.canDrawOverlays(this)) startBarFlow()
        else status.text = "Floating bar needs the \"Display over other apps\" permission."
    }

    private fun spinner(parent: LinearLayout, title: String, items: Array<String>, sel: Int): Spinner {
        parent.addView(TextView(this).apply { text = title; textSize = 13f; setPadding(0, 16, 0, 0) })
        val sp = Spinner(this)
        sp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)
        sp.setSelection(sel)
        sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { save() }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        parent.addView(sp)
        return sp
    }

    private fun applySmallestPreset() {
        resSp.setSelection(idx(resValues, 240))
        fpsSp.setSelection(idx(fpsValues, 10))
        limitSw.isChecked = true
        mbSp.setSelection(idx(mbValues, 10))
        minSp.setSelection(idx(minValues, 4))
        stopSw.isChecked = true
        if (hevcSw.isEnabled) hevcSw.isChecked = true
        save()
        Toast.makeText(this, "Preset applied", Toast.LENGTH_SHORT).show()
    }

    /** Saved on every change so the floating bar always records with what you see here. */
    private fun save() {
        if (!ready) return
        Prefs.sp(this).edit()
            .putInt("resV", resValues[resSp.selectedItemPosition])
            .putInt("fpsV", fpsValues[fpsSp.selectedItemPosition])
            .putInt("brK", brValues[brSp.selectedItemPosition])
            .putBoolean("limitOn", limitSw.isChecked)
            .putInt("limitMb", mbValues[mbSp.selectedItemPosition])
            .putInt("limitMin", minValues[minSp.selectedItemPosition])
            .putBoolean("limitStop", stopSw.isChecked)
            .putBoolean("hevc", hevcSw.isChecked)
            .putBoolean("hideRec", hideSw.isChecked)
            .apply()
        refreshUi()
    }

    private fun refreshUi() {
        val limit = limitSw.isChecked
        brSp.isEnabled = !limit
        mbSp.isEnabled = limit
        minSp.isEnabled = limit
        stopSw.isEnabled = limit
        val kbps = Prefs.computeKbps(
            limit, mbValues[mbSp.selectedItemPosition], minValues[minSp.selectedItemPosition],
            brValues[brSp.selectedItemPosition]
        )
        val perMin = kbps * 60 / 8 / 1000.0
        estimate.text = String.format(
            Locale.US, "Video bitrate: about %d kbps → roughly %.1f MB per minute (%.1f MB per 4 min)",
            kbps, perMin, perMin * 4
        )
    }

    /** Returns true if the overlay permission is already granted; otherwise opens the settings page once. */
    private fun ensureOverlay(): Boolean {
        if (Settings.canDrawOverlays(this)) return true
        if (!askedOverlay) {
            askedOverlay = true
            Toast.makeText(this, "Allow \"Display over other apps\" for the floating bar", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        return false
    }

    private fun startBarFlow() {
        if (!Settings.canDrawOverlays(this)) return
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !askedNotif
        ) {
            askedNotif = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            return // onResume runs again when the dialog closes
        }
        // Idempotent: shows the bar if it's missing, never touches a recording in progress.
        startForegroundService(Intent(this, RecorderService::class.java).setAction(RecorderService.ACTION_SHOW_BAR))
        status.text = "Floating bar is active. Tap ● on it to record."
    }

    companion object { private const val REQ_NOTIF = 11 }
}
