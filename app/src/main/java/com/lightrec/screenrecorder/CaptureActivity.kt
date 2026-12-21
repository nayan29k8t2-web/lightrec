package com.lightrec.screenrecorder

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Bundle

/**
 * Transparent helper: Android only lets an Activity ask for screen-capture consent.
 * Opened by the floating bar (or the notification) every time you tap record.
 */
class CaptureActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return                       // being recreated: wait for pending result
        if (RecorderService.state != RecState.IDLE) { finish(); return }

        if (Prefs.audio(this) &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO)
        else launchCapture()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        launchCapture() // if mic was denied the service simply records without audio
    }

    private fun launchCapture() {
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE && resultCode == RESULT_OK && data != null) {
            startForegroundService(
                Intent(this, RecorderService::class.java)
                    .setAction(RecorderService.ACTION_START)
                    .putExtra(RecorderService.X_CODE, resultCode)
                    .putExtra(RecorderService.X_DATA, data)
            )
        }
        finish()
    }

    companion object {
        private const val REQ_CAPTURE = 1
        private const val REQ_AUDIO = 2
    }
}
