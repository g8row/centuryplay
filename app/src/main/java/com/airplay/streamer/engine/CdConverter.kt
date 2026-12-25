package com.airplay.streamer.engine

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * One streaming 48 -> 44.1 kHz converter shared by all compatibility sinks.
 * 147 rational phases, Blackman-windowed sinc, 21 kHz cutoff. Accumulate
 * exactly 160 input frames per 147 outputs, including across RTP boundaries.
 */
internal class CdConverter {
    private val ring = IntArray(TAPS * 2)
    private var inputFrames = 0L
    private var outputFrames = 0L
    private var pending = ByteArray(AudioPacket.BYTES)
    private var used = 0
    private var silent = true

    /** Preserve filter history and RTP phase without filtering when only HD sinks are active. */
    fun skip(pcm: ByteArray) {
        val frames = pcm.size / 6
        for (i in maxOf(0, frames - TAPS) until frames) {
            val j = ((inputFrames + i) % TAPS).toInt() * 2
            ring[j] = read24(pcm, i * 6)
            ring[j + 1] = read24(pcm, i * 6 + 3)
        }
        inputFrames += frames
        outputFrames = (inputFrames * 147 + 159) / 160
        // Start a fresh, aligned RTP packet when a standard speaker joins.
        outputFrames = (outputFrames + AudioPacket.FRAMES - 1) / AudioPacket.FRAMES * AudioPacket.FRAMES
        used = 0
        silent = true
    }

    fun push(pcm: ByteArray, emit: (AudioPacket) -> Unit) {
        for (offset in pcm.indices step 6) {
            val pos = (inputFrames % TAPS).toInt()
            ring[pos * 2] = read24(pcm, offset)
            ring[pos * 2 + 1] = read24(pcm, offset + 3)
            inputFrames++
            if (outputFrames * 160 / 147 >= inputFrames) continue
            val kernel = kernels[(outputFrames * 160 % 147).toInt()]
            var left = 0.0
            var right = 0.0
            var j = pos * 2
            for (weight in kernel) {
                left += weight * ring[j]
                right += weight * ring[j + 1]
                j = if (j == 0) ring.size - 2 else j - 2
            }
            write16(left)
            write16(right)
            outputFrames++
            if (used == pending.size) {
                emit(AudioPacket(pending, outputFrames - AudioPacket.FRAMES, silent))
                pending = ByteArray(AudioPacket.BYTES)
                used = 0
                silent = true
            }
        }
    }

    private fun read24(data: ByteArray, i: Int) = (data[i].toInt() and 255) or
        ((data[i + 1].toInt() and 255) shl 8) or (data[i + 2].toInt() shl 16)

    private fun write16(sample: Double) {
        val v = (sample / 256).roundToInt().coerceIn(-32768, 32767)
        if (v != 0) silent = false
        pending[used++] = v.toByte()
        pending[used++] = (v shr 8).toByte()
    }

    companion object {
        const val DELAY = 64
        private const val TAPS = DELAY * 2 + 1
        private val kernels = Array(147) { phase ->
            val taps = DoubleArray(TAPS) { i ->
                val x = i - DELAY + phase / 147.0
                val a = PI * i / DELAY
                val window = 0.42 - 0.5 * cos(a) + 0.08 * cos(2 * a)
                window * if (x == 0.0) 0.875 else sin(PI * x * 0.875) / (PI * x)
            }
            val sum = taps.sum()
            DoubleArray(TAPS) { taps[it] / sum }
        }
    }
}
