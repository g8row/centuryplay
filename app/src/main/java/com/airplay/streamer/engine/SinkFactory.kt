package com.airplay.streamer.engine

import com.airplay.streamer.airplay2.AirPlay2Capabilities
import com.airplay.streamer.airplay2.AirPlay2Sink
import com.airplay.streamer.airplay2.RealtimePolicy
import com.airplay.streamer.discovery.AirPlayDevice
import com.airplay.streamer.raop.RaopCapabilities
import com.airplay.streamer.raop.RaopSink

/** Which wire protocol to use for a device, and why. */
enum class Transport { RAOP, AIRPLAY2, UNSUPPORTED }

/** AUTO uses advertised PTP with NTP fallback. */
enum class ClockMode { AUTO, NTP, PTP }

object SinkFactory {

    /** Honour a supported override, then prefer a paired route over unencrypted RAOP. */
    fun transportFor(device: AirPlayDevice, preferAirPlay2: Boolean = false, override: Transport? = null): Transport {
        val raopOk = raopPossible(device)
        if (override == Transport.RAOP && raopOk) return Transport.RAOP
        if (override == Transport.AIRPLAY2 && airPlay2Possible(device)) return Transport.AIRPLAY2
        val ap2Ok = airPlay2Possible(device)
        val ap2First = preferAirPlay2 || !RaopCapabilities.supportsRsa(device.features)
        return when {
            ap2Ok && (ap2First || !raopOk) -> Transport.AIRPLAY2
            raopOk -> Transport.RAOP
            else -> Transport.UNSUPPORTED
        }
    }

    fun raopPossible(device: AirPlayDevice): Boolean =
        device.raopPort != null && !RaopCapabilities.requiresUnsupportedFairPlay(device.features)

    fun airPlay2Possible(device: AirPlayDevice): Boolean =
        device.protocolVersion == 2 && AirPlay2Capabilities.usesTransientAirPlay2(device.features)

    fun usePtp(device: AirPlayDevice, mode: ClockMode): Boolean =
        RealtimePolicy.preferPtp(mode, AirPlay2Capabilities.supportsPtp(device.features))

    fun alternative(device: AirPlayDevice, failed: Transport): Transport? = when (failed) {
        Transport.AIRPLAY2 -> Transport.RAOP.takeIf { raopPossible(device) }
        Transport.RAOP -> Transport.AIRPLAY2.takeIf { airPlay2Possible(device) }
        Transport.UNSUPPORTED -> null
    }

    fun create(
        device: AirPlayDevice,
        transport: Transport,
        senderName: String,
        preferPcm: Boolean,
        password: String?,
        hapStore: com.airplay.streamer.airplay2.HapCredentialStore? = null,
        pinProvider: ((String) -> String?)? = null,
        forcePin: Boolean = false,
        clockMode: ClockMode = ClockMode.AUTO,
        quality: AudioQuality = AudioQuality.STANDARD,
        hdContext: StreamContext? = null,
    ): AudioSink = when (transport) {
        Transport.AIRPLAY2 -> AirPlay2Sink(
            device.host, device.port, device.displayName, device.features, senderName, preferPcm,
            device.identity, hapStore, pinProvider, forcePin, usePtp(device, clockMode), quality, hdContext,
        )
        Transport.RAOP -> RaopSink(device.host, device.raopPort ?: device.port, device.displayName, device.features, preferPcm, password)
        Transport.UNSUPPORTED -> throw SinkException(SinkError.UNSUPPORTED, "${device.displayName} requires FairPlay, which isn't supported")
    }
}
