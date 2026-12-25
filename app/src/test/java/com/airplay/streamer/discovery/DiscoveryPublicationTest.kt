package com.airplay.streamer.discovery

import com.airplay.streamer.engine.SinkFactory
import com.airplay.streamer.engine.Transport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class DiscoveryPublicationTest {
    private val raop = AirPlayDevice("Receiver", "speaker", 5000, "id", protocolVersion = 1,
        raopPort = 5000, features = mapOf("et" to "0"))
    private val merged = raop.copy(port = 7000, protocolVersion = 2,
        features = raop.features + ("features" to "0x0,0x10200"))

    @Test fun raopFirstPublishesOnlyMergedSpeaker() = runBlocking {
        val seen = mutableListOf<AirPlayDevice>()
        val publication = DiscoveryPublication(this) { seen.addAll(it) }
        publication.update(listOf(raop))
        publication.update(listOf(merged))
        assertEquals(listOf(merged), seen)
        assertEquals(Transport.AIRPLAY2, SinkFactory.transportFor(seen.single()))
        assertEquals(Transport.RAOP, SinkFactory.transportFor(merged, override = Transport.RAOP))
    }

    @Test fun legacyTimeoutUsesLatestRecordAndDropsLostDevices() = runBlocking {
        val ready = CompletableDeferred<List<AirPlayDevice>>()
        val publication = DiscoveryPublication(this, 10L) {
            if (it.any { d -> !d.isAirPlay2 }) ready.complete(it)
        }
        val other = merged.copy(identity = "other")
        val updated = raop.copy(name = "updated")
        publication.update(listOf(raop, raop.copy(identity = "lost"), other))
        publication.update(listOf(updated, other))
        assertEquals(listOf(updated, other), withTimeout(2000) { ready.await() })
        assertEquals(Transport.RAOP, SinkFactory.transportFor(updated))
    }

    @Test fun routeAndClockDependOnlyOnCapabilities() {
        val paired = merged.copy(features = mapOf("features" to "0x0,0x10000", "et" to "0"))
        val rsa = paired.copy(features = paired.features + ("et" to "0,1"))
        for (model in listOf("Shairport", "Sonos", "Unknown")) {
            val labels = mapOf("manufacturer" to model, "am" to model, "model" to model)
            val device = paired.copy(name = model, features = paired.features + labels)
            assertEquals(Transport.AIRPLAY2, SinkFactory.transportFor(device))
            assertEquals(Transport.AIRPLAY2, SinkFactory.alternative(device, Transport.RAOP))
            assertFalse(SinkFactory.usePtp(device, com.airplay.streamer.engine.ClockMode.AUTO))
            assertEquals(Transport.RAOP, SinkFactory.transportFor(rsa.copy(features = rsa.features + labels)))
        }
    }

    @Test fun airPlayFirstIsImmediateAndPreservesRsaPreference() = runBlocking {
        val seen = mutableListOf<AirPlayDevice>()
        val publication = DiscoveryPublication(this) { seen.addAll(it) }
        val ap = merged.copy(raopPort = null)
        publication.update(listOf(ap))
        assertEquals(listOf(ap), seen)
        val rsa = merged.copy(features = merged.features + ("et" to "0,1"))
        assertEquals(Transport.RAOP, SinkFactory.transportFor(rsa))
    }
}
