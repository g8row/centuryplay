package com.airplay.streamer.engine

import org.junit.Assert.*
import org.junit.Test

class AudioBitrateTest {
    @Test fun measuresActualIntervalAndResetsWhenIdle() {
        val meter = AudioBitrate()
        assertNull(meter.sampleKbps(0))
        repeat(250) { meter.record(1400) }
        assertEquals(1120, meter.sampleKbps(2_500_000_000L))
        assertEquals(0, meter.sampleKbps(4_500_000_000L))
    }

    @Test fun independentSpeakersKeepBytesAcrossEarlyRefresh() {
        val pcm = AudioBitrate()
        val alac = AudioBitrate()
        pcm.sampleKbps(0)
        alac.sampleKbps(0)
        pcm.record(176400)
        alac.record(80000)
        assertNull(alac.sampleKbps(10_000_000))
        assertEquals(1411, pcm.sampleKbps(1_000_000_000))
        assertEquals(640, alac.sampleKbps(1_000_000_000))
    }
}
