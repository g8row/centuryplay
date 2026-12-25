package com.airplay.streamer.engine

import com.airplay.streamer.R

enum class AudioQuality(@androidx.annotation.StringRes val labelRes: Int) {
    AUTO(R.string.quality_auto),
    STANDARD(R.string.pcm_cd),
    HD(R.string.pcm_hd);

    fun allowsHd(mask: Int?): Boolean = when {
        this == STANDARD -> false
        mask == null -> false
        else -> mask and PcmFormat.HD.alacId != 0
    }
}

enum class PcmFormat(val rate: Int, val bits: Int, val alacId: Int, val label: String) {
    CD(44100, 16, 0x40000, "16-bit / 44.1 kHz"),
    HD(48000, 24, 0x200000, "24-bit / 48 kHz");

    val labelRes: Int get() = when (this) {
        CD -> R.string.pcm_cd
        HD -> R.string.pcm_hd
    }

    val frameBytes = 2 * (bits / 8)
    val packetBytes = frameBytes * AudioPacket.FRAMES

    fun peak(pcm: ByteArray): Int {
        var peak = 0
        val step = bits / 8
        var i = 0
        while (i < pcm.size) {
            var sample = pcm[i + step - 1].toInt()
            if (step == 3) sample = (sample shl 8) or (pcm[i + 1].toInt() and 255)
            sample = (sample shl 8) or (pcm[i].toInt() and 255)
            peak = maxOf(peak, kotlin.math.abs(sample))
            i += step
        }
        return peak
    }
}
