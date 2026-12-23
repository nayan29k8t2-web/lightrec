package com.lightrec.screenrecorder

import android.content.Context
import android.content.SharedPreferences

/** Settings shared by the UI (writes) and the service (reads at the moment recording starts). */
object Prefs {
    const val MIN_KBPS = 50
    /** Encoders can overshoot their target a little, so aim below the requested size. */
    private const val SAFETY = 0.85

    fun sp(c: Context): SharedPreferences = c.getSharedPreferences("lightrec", Context.MODE_PRIVATE)

    fun height(c: Context) = sp(c).getInt("resV", 720)            // short side in px, 0 = native
    fun fps(c: Context) = sp(c).getInt("fpsV", 30)
    fun bitrateKbps(c: Context) = sp(c).getInt("brK", sp(c).getInt("brV", 4) * 1000)

    fun limitOn(c: Context) = sp(c).getBoolean("limitOn", false)
    fun limitMb(c: Context) = sp(c).getInt("limitMb", 10)
    fun limitMin(c: Context) = sp(c).getInt("limitMin", 4)
    fun limitStop(c: Context) = sp(c).getBoolean("limitStop", true)
    fun hevc(c: Context) = sp(c).getBoolean("hevc", true)

    fun hideWhileRecording(c: Context) = sp(c).getBoolean("hideRec", true)
    fun barX(c: Context, def: Int) = sp(c).getInt("barX", def)
    fun barY(c: Context, def: Int) = sp(c).getInt("barY", def)

    /** Bitrate actually used: fixed by the user, or worked out from "X MB for Y minutes". */
    fun computeKbps(limitOn: Boolean, mb: Int, minutes: Int, manualKbps: Int): Int =
        if (!limitOn) manualKbps
        else maxOf(MIN_KBPS, (mb * 8_000_000.0 * SAFETY / (minutes * 60.0) / 1000.0).toInt())

    fun effectiveKbps(c: Context) = computeKbps(limitOn(c), limitMb(c), limitMin(c), bitrateKbps(c))
}
