package com.airplay.streamer.service

import kotlin.math.roundToInt

/** The phone's music slider is available as an absolute control during exclusive rerouting. */
internal class ReroutedVolumeMirror(private val max: Int) {
    private var lastPhone = -1
    private var lastGroup = -1

    fun sync(group: Float, readPhone: () -> Int, writePhone: (Int) -> Unit, writeGroup: (Float) -> Unit) {
        val target = (group * max).roundToInt().coerceIn(0, max)
        val phone = readPhone()
        if (phone !in 0..max) return
        if (target != lastGroup) {
            // Initial connection, in-app slider, remote session or a group membership change.
            if (phone != target) writePhone(target)
            // Some devices clamp the requested index. Never feed that back to the speakers.
            lastPhone = if (phone == target) phone else readPhone()
            lastGroup = target
        } else if (phone != lastPhone) {
            // A delayed broadcast may cover several key presses or a slider drag.
            lastPhone = phone
            lastGroup = phone
            writeGroup(phone.toFloat() / max)
        }
    }
}

/** Pure volume-key policy for MediaProjection capture on high-resolution Android TVs. */
internal object VolumeKeyPolicy {
    const val DUPLICATE_WINDOW_MS = 150L
    fun parkedIndex(maxIndex: Int): Int = if (maxIndex >= 50) 1 else 0
    fun stepFraction(maxIndex: Int): Float = maxOf(1f / maxIndex.coerceAtLeast(1), 0.05f)
    fun isDuplicate(direction: Int, previous: Int, nowMs: Long, previousMs: Long) =
        direction == previous && nowMs >= previousMs && nowMs - previousMs < DUPLICATE_WINDOW_MS
}
