package com.airplay.streamer.airplay2

import com.airplay.streamer.engine.AudioQuality
import com.airplay.streamer.engine.ClockMode
import org.junit.Assert.*
import org.junit.Test

class RealtimePolicyTest {
    private fun mask(vararg pairs: Pair<String, Any>) =
        BinaryPlist.realtimeFormats(BinaryPlist.decode(BinaryPlist.encode(mapOf(*pairs))))

    @Test fun authentics500ActualInfoSelectsCdEvenWithHdCapture() {
        val formats = listOf(18, 22, 23, 65, 66)
        val advertised = mask("supportedAudioFormatsExtended" to mapOf(
            "bufferStream" to formats, "audioStream" to formats
        ))
        assertEquals(0xc40000, advertised)
        for (quality in AudioQuality.values()) {
            assertEquals(0x40000, RealtimePolicy.select(quality, advertised, true, false))
        }
    }

    @Test fun bufferedHdAndHighIndicesCannotEnableRealtimeHd() {
        val advertised = mask("supportedAudioFormatsExtended" to mapOf(
            "bufferStream" to listOf(21), "audioStream" to listOf(18, 53, 85)
        ), "supportedFormats" to 0x240000)
        assertEquals(0x40000, advertised)
        assertNull(mask("supportedAudioFormatsExtended" to mapOf("bufferStream" to listOf(21))))
    }

    @Test fun realtimeHdRequiresCaptureAndPermissionFromBothSides() {
        val extended = mask("supportedAudioFormatsExtended" to mapOf("audioStream" to listOf(18, 21)))
        val legacy = mask("supportedFormats" to mapOf("audioStream" to 0x240000, "bufferStream" to 0))
        assertEquals(0x240000, extended)
        assertEquals(extended, legacy)
        assertEquals(0x200000, RealtimePolicy.select(AudioQuality.AUTO, legacy, true, false))
        assertEquals(0x40000, RealtimePolicy.select(AudioQuality.HD, extended, false, false))
        assertEquals(0x40000, RealtimePolicy.select(AudioQuality.STANDARD, extended, true, false))
        assertEquals(0x40000, RealtimePolicy.select(AudioQuality.HD, null, true, false))
    }

    @Test fun unsupportedCodecsAreNotRequested() {
        assertNull(RealtimePolicy.select(AudioQuality.AUTO, 1 shl 22, true, false))
        assertEquals(0x800, RealtimePolicy.select(AudioQuality.HD, 0x800, true, false))
        assertEquals(0x40000, RealtimePolicy.select(AudioQuality.AUTO, 0x40000, false, true))
    }

    @Test fun autoUsesAdvertisedPtpButHonoursManualClock() {
        val advertised = AirPlay2Capabilities.supportsPtp(mapOf("features" to "0x0,0x200"))
        assertTrue(advertised)
        assertTrue(RealtimePolicy.preferPtp(ClockMode.AUTO, advertised))
        assertFalse(RealtimePolicy.preferPtp(ClockMode.NTP, advertised))
        assertFalse(RealtimePolicy.preferPtp(ClockMode.AUTO, false))
        assertFalse(RealtimePolicy.preferPtp(ClockMode.PTP, false))
    }
}
