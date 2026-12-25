package com.airplay.streamer.engine

import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/** One meter per sink. Count original encoded audio only, after a successful send. */
internal class AudioBitrate {
    private val bytes = AtomicLong()
    private var lastTime: Long? = null
    private var lastKbps: Int? = null

    fun record(payloadSize: Int) {
        bytes.addAndGet(payloadSize.toLong())
    }

    @Synchronized
    fun sampleKbps(now: Long = System.nanoTime()): Int? {
        val previous = lastTime
        // Initial connection and session refresh can occur nearly simultaneously.
        if (previous != null && now - previous < 250_000_000L) return lastKbps
        val sent = bytes.getAndSet(0)
        lastTime = now
        if (previous != null) lastKbps = (sent * 8_000_000.0 / (now - previous)).roundToInt()
        return lastKbps
    }
}
