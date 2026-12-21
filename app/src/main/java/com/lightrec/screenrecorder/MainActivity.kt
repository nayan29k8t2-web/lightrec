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

class MainActivity : Activity() {

    private val resLabels = arrayOf("Native (device)", "1080p", "720p", "480p", "360p")
    private val resValues = intArrayOf(0, 1080, 720, 480, 360)
    private val brLabels = arrayOf("1 Mbps", "2 Mbps", "4 Mbps", "6 Mbps", "8 Mbps", "12 Mbps", "16 Mbps", "24 Mbps")
    private val brValues = intArrayOf(1, 2, 4, 6, 8, 12, 16, 24)
    private val fpsLabels = arrayOf("10 fps", "15 fps", "24 fps", "30 fps", "60 fps")
    private val fpsValues = intArrayOf(10, 15, 24, 30, 60)

    private lateinit var resSp: Spinner
    private lateinit var brSp: Spinner
    private lateinit var fpsSp: Spinner
    private lateinit var audioSw: Switch
    private lateinit var hideSw: Switch
    private lateinit var status: TextView

    private var ready = false
    private var askedNotif = false
    private var askedOverlay = false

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
            text = "Lightweight screen recorder (hardware encoder)"; textSize = 13f
            setPadding(0, 0, 0, pad / 2)
        })
        status = TextView(this).apply { textSize = 13f; setPadding(0, 0, 0, pad / 2) }
        col.addView(status)

        resSp = spinner(col, "Resolution", resLabels, resValues.indexOf(Prefs.height(this)).coerceAtLeast(0))
        brSp = spinner(col, "Bitrate", brLabels, brValues.indexOf(Prefs.bitrateMbps(this)).coerceAtLeast(0))
        fpsSp = spinner(col, "Frame rate", fpsLabels, fpsValues.indexOf(Prefs.fps(this)).coerceAtLeast(0))

        audioSw = Switch(this).apply {
            text = "Record microphone"; isChecked = Prefs.audio(this@MainActivity)
            setPadding(0, pad / 2, 0, pad / 4)
            setOnCheckedChangeListener { _, on ->
                save()
                if (on && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO)
            }
        }
        hideSw = Switch(this).apply {
            text = "Try to hide floating bar from video"; isChecked = Prefs.hideBar(this@MainActivity)
            setPadding(0, pad / 4, 0, pad / 2)
            setOnCheckedChangeListener { _, _ -> save(); startBarFlow() }
        }
        col.addView(audioSw); col.addView(hideSw)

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
            text = "The bar stays on screen all the time: tap ● to record, ❚❚ / ▶ to pause or resume, ■ to stop. " +
                "Drag it anywhere. Settings above apply to the next recording. Videos go to Movies/ScreenRecorder."
            textSize = 12f; gravity = Gravity.START; setPadding(0, pad, 0, 0)
        })
        setContentView(ScrollView(this).apply { addView(col) })
        ready = true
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

    /** Saved on every change so the floating bar always records with what you see here. */
    private fun save() {
        if (!ready) return
        Prefs.sp(this).edit()
            .putInt("resV", resValues[resSp.selectedItemPosition])
            .putInt("brV", brValues[brSp.selectedItemPosition])
            .putInt("fpsV", fpsValues[fpsSp.selectedItemPosition])
            .putBoolean("audio", audioSw.isChecked)
            .putBoolean("hide", hideSw.isChecked)
            .apply()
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

    companion object {
        private const val REQ_AUDIO = 10
        private const val REQ_NOTIF = 11
    }
}
