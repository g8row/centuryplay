package com.airplay.streamer.service

import org.junit.Assert.*
import org.junit.Test

class VolumeKeyPolicyTest {
    @Test fun reroutedSliderTracksRapidKeysAndMergedBroadcastsWithoutReset() {
        val mirror = ReroutedVolumeMirror(150)
        var phone = 75
        var group = 0.6f
        val changes = mutableListOf<Float>()
        fun sync() = mirror.sync(group, { phone }, { phone = it }, { group = it; changes.add(it) })
        sync()
        assertEquals(90, phone)
        for (value in listOf(100, 110, 50, 0, 150)) {
            phone = value
            sync()
            sync() // delayed broadcast after polling
            assertEquals(value, phone)
            assertEquals(value / 150f, group, 0.0001f)
        }
        assertEquals(5, changes.size)
        group = 0.35f
        sync()
        sync()
        assertEquals(53, phone)
        assertEquals(5, changes.size)
    }

    @Test fun clampedPhoneWriteDoesNotChangeSpeakerLevel() {
        val mirror = ReroutedVolumeMirror(15)
        var phone = 2
        var writes = 0
        repeat(3) {
            mirror.sync(1f, { phone }, { phone = 11; writes++ }, { fail("feedback") })
        }
        assertEquals(1, writes)
    }

    @Test fun tvDownCanRegisterAndPhonesRemainSilent() {
        assertEquals(1, VolumeKeyPolicy.parkedIndex(100))
        assertEquals(1, VolumeKeyPolicy.parkedIndex(50))
        assertEquals(0, VolumeKeyPolicy.parkedIndex(15))
    }
    @Test fun tvVolumeChangesAtLeastFivePercent() {
        assertEquals(0.05f, VolumeKeyPolicy.stepFraction(100), 0.0001f)
        assertEquals(0.05f, VolumeKeyPolicy.stepFraction(50), 0.0001f)
        assertEquals(1f / 15, VolumeKeyPolicy.stepFraction(15), 0.0001f)
    }
    @Test fun onlyRapidSameDirectionBroadcastsAreIgnored() {
        assertTrue(VolumeKeyPolicy.isDuplicate(1, 1, 1025, 1000))
        assertFalse(VolumeKeyPolicy.isDuplicate(-1, 1, 1025, 1000))
        assertFalse(VolumeKeyPolicy.isDuplicate(1, 1, 1150, 1000))
    }
}
