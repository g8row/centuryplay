package com.airplay.streamer.airplay2

import com.airplay.streamer.engine.AudioQuality
import com.airplay.streamer.engine.ClockMode
import com.airplay.streamer.engine.PcmFormat

internal object RealtimePolicy {
    const val PCM_CD = 0x800

    // No format table: retain the legacy CD baseline. A declared table is authoritative.
    fun select(quality: AudioQuality, mask: Int?, hdCapture: Boolean, preferPcm: Boolean): Int? {
        fun supports(id: Int) = mask == null || (mask and id) != 0
        return when {
            preferPcm && supports(PCM_CD) -> PCM_CD
            hdCapture && quality.allowsHd(mask) -> PcmFormat.HD.alacId
            supports(PcmFormat.CD.alacId) -> PcmFormat.CD.alacId
            supports(PCM_CD) -> PCM_CD
            else -> null
        }
    }

    fun preferPtp(mode: ClockMode, advertised: Boolean) =
        mode != ClockMode.NTP && advertised
}
