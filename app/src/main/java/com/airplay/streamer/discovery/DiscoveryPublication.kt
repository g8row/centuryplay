package com.airplay.streamer.discovery

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Used on the repository's main dispatcher. Auto-connect consumes the first published record. */
internal class DiscoveryPublication(
    private val scope: CoroutineScope,
    private val graceMs: Long = 1500L,
    private val publish: (List<AirPlayDevice>) -> Unit,
) {
    private val waiting = mutableMapOf<String, Job>()
    private var latest = emptyList<AirPlayDevice>()

    fun update(devices: List<AirPlayDevice>) {
        val previous = latest.associateBy { it.identity }
        latest = devices
        val raopOnly = devices.filterNot { it.isAirPlay2 }.mapTo(mutableSetOf()) { it.identity }
        for (id in waiting.keys - raopOnly) waiting.remove(id)?.cancel()
        // _raop can resolve before _airplay. Release each speaker independently as soon
        // as its AirPlay record arrives, or after a bounded wait for legacy receivers.
        for (id in raopOnly) {
            if (previous[id]?.isAirPlay2 == false) continue
            waiting[id] = scope.launch {
                delay(graceMs)
                waiting.remove(id)
                emitReady()
            }
        }
        emitReady()
    }

    private fun emitReady() = publish(latest.filterNot { it.identity in waiting })
}
