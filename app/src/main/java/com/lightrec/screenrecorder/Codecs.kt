package com.lightrec.screenrecorder

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build

/** Looks up what this phone's HARDWARE video encoders can do (software encoders would burn CPU). */
object Codecs {

    private fun isHardware(ci: MediaCodecInfo): Boolean =
        if (Build.VERSION.SDK_INT >= 29) ci.isHardwareAccelerated && !ci.isSoftwareOnly
        else !(ci.name.startsWith("OMX.google.") || ci.name.startsWith("c2.android."))

    private fun hardwareEncoder(mime: String): MediaCodecInfo? = try {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { ci ->
            ci.isEncoder && isHardware(ci) && ci.supportedTypes.any { it.equals(mime, ignoreCase = true) }
        }
    } catch (_: Exception) { null }

    fun hevcAvailable(): Boolean = hardwareEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC) != null

    private fun caps(mime: String): MediaCodecInfo.VideoCapabilities? = try {
        hardwareEncoder(mime)?.getCapabilitiesForType(mime)?.videoCapabilities
    } catch (_: Exception) { null }

    /** Rounds a size to what the encoder accepts (alignment, min/max). Matters for tiny sizes like 144p. */
    fun fit(mime: String, w: Int, h: Int): Pair<Int, Int> {
        val vc = caps(mime) ?: return Pair(w and 1.inv(), h and 1.inv())
        var ww = w - w % vc.widthAlignment
        var hh = h - h % vc.heightAlignment
        ww = ww.coerceIn(vc.supportedWidths.lower, vc.supportedWidths.upper)
        hh = hh.coerceIn(vc.supportedHeights.lower, vc.supportedHeights.upper)
        return Pair(ww, hh)
    }

    fun clampBitrate(mime: String, bps: Int): Int {
        val vc = caps(mime) ?: return bps
        return vc.bitrateRange.clamp(bps)
    }
}
