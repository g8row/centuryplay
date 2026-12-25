package com.airplay.streamer.engine

import com.airplay.streamer.audio.AlacEncoder
import com.airplay.streamer.airplay2.BinaryPlist
import org.junit.Assert.*
import org.junit.Test

class AudioQualityTest {
    @Test fun negotiation() {
        assertFalse(AudioQuality.AUTO.allowsHd(null))
        assertFalse(AudioQuality.HD.allowsHd(null))
        for (mode in AudioQuality.values()) {
            assertFalse(mode.allowsHd(0x40000))
            assertEquals(mode != AudioQuality.STANDARD, mode.allowsHd(0x240000))
        }
        assertEquals(2112, PcmFormat.HD.packetBytes)
        assertEquals(1408, PcmFormat.CD.packetBytes)
    }

    @Test fun realtimeMaskWinsOverBufferedAndGlobalFormats() {
        val info = BinaryPlist.decode(BinaryPlist.encode(mapOf(
            "supportedFormats" to 0x240000,
            "audioFormats" to listOf(
                mapOf("type" to 103, "audioOutputFormats" to 0x200000),
                mapOf("type" to 96, "audioOutputFormats" to 0x40000)
            )
        )))
        assertEquals(0x40000, BinaryPlist.realtimeFormats(info))
    }

    @Test fun signedPeakIncludesLowByte() {
        assertEquals(1, PcmFormat.HD.peak(byteArrayOf(1, 0, 0, -1, -1, -1)))
        assertEquals(8388608, PcmFormat.HD.peak(byteArrayOf(0, 0, -128)))
        assertEquals(32768, PcmFormat.CD.peak(byteArrayOf(0, -128)))
    }

    @Test fun verbatimRetainsEveryBit() {
        for (format in PcmFormat.values()) {
            val pcm = ByteArray(format.packetBytes) { (it * 53 + 7).toByte() }
            val out = ByteArray(AlacEncoder.maxEncodedSize(bits = format.bits))
            val n = AlacEncoder.encodeVerbatim(pcm, 0, AudioPacket.FRAMES, out, bits = format.bits)
            assertEquals(pcm.size + 4, n)
            // Full escape frame has a 23-bit prefix followed by big-endian samples.
            val width = format.bits / 8
            for (i in pcm.indices) {
                val value = ((out[2 + i].toInt() shl 7) or ((out[3 + i].toInt() and 255) ushr 1)).toByte()
                assertEquals(pcm[i / width * width + width - 1 - i % width], value)
            }
        }
    }

    @Test fun compatibilityStreamHasExactRatioAndChannelOrder() {
        val converter = CdConverter()
        val pcm = ByteArray(PcmFormat.HD.packetBytes)
        for (i in pcm.indices step 6) {
            pcm[i + 2] = 64
            pcm[i + 5] = -64
        }
        var count = 0
        repeat(160) {
            converter.push(pcm) { packet ->
                assertEquals(count++ * 352L, packet.frameIndex)
                assertEquals(1408, packet.pcm.size)
                assertFalse(packet.silent)
                assertArrayEquals(byteArrayOf(0, 64, 0, -64), packet.pcm.takeLast(4).toByteArray())
            }
        }
        assertEquals(147, count)
    }

    @Test fun lateJoinRetainsRtpPhaseAndFilterHistory() {
        val continuous = CdConverter()
        val late = CdConverter()
        val pcm = ByteArray(PcmFormat.HD.packetBytes) { (it * 19).toByte() }
        val reference = mutableMapOf<Long, ByteArray>()
        var matches = 0
        repeat(12) { i ->
            continuous.push(pcm) { reference[it.frameIndex] = it.pcm }
            if (i < 8) late.skip(pcm) else late.push(pcm) {
                assertArrayEquals(reference.getValue(it.frameIndex), it.pcm)
                matches++
            }
        }
        assertTrue(matches > 0)
    }

    @Test fun bothRatesTrackTheCaptureClock() {
        val input = CaptureTimeline(48000)
        val cd = CaptureTimeline(44100, input)
        assertFalse(cd.isStarted)
        input.onFramesCaptured(48000, 2_000_000_000L)
        assertTrue(cd.isStarted)
        assertEquals(44100L, cd.frameAt(input.captureNanosOf(48000L - CdConverter.DELAY) + 1))
        assertEquals(input.captureNanosOf(48000L - CdConverter.DELAY), cd.captureNanosOf(44100))
    }
}
