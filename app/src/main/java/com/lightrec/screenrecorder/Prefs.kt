package com.lightrec.screenrecorder

import android.content.Context
import android.content.SharedPreferences

/** Settings shared by the UI (writes) and the service (reads at the moment recording starts). */
object Prefs {
    fun sp(c: Context): SharedPreferences = c.getSharedPreferences("lightrec", Context.MODE_PRIVATE)

    fun height(c: Context) = sp(c).getInt("resV", 720)        // 0 = native
    fun bitrateMbps(c: Context) = sp(c).getInt("brV", 4)
    fun fps(c: Context) = sp(c).getInt("fpsV", 30)
    fun audio(c: Context) = sp(c).getBoolean("audio", false)
    fun hideBar(c: Context) = sp(c).getBoolean("hide", true)
    fun barX(c: Context, def: Int) = sp(c).getInt("barX", def)
    fun barY(c: Context, def: Int) = sp(c).getInt("barY", def)
}
