package com.airplay.streamer.engine

import android.os.Process
import com.airplay.streamer.util.LogServer
import com.airplay.streamer.util.NtpClock
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Captures PCM from a [PcmSource] on a dedicated audio-priority thread, cuts it into
 * 352-frame packets and hands every packet to all attached [AudioSink]s.
 *
 * All sinks share one frame timeline ([CaptureTimeline]) and one latency, and every
 * receiver syncs to the same NtpClock, so several speakers play in sync (multi-room).
 */
class StreamEngine(latencyMs: Int, val format: PcmFormat = PcmFormat.CD) {
    private val rate = format.rate
    private val converter = if (format == PcmFormat.HD) CdConverter() else null
    val timeline = CaptureTimeline(rate)
    val context = StreamContext(timeline, latencyMs.toLong() * rate / 1000, format)
    val standard = if (converter == null) context else StreamContext(
        CaptureTimeline(PcmFormat.CD.rate, timeline), latencyMs.toLong() * PcmFormat.CD.rate / 1000
    )

    private val sinks = CopyOnWriteArrayList<AudioSink>()
    @Volatile private var running = false
    private var thread: Thread? = null
    private var source: PcmSource? = null

    /** Peak level of the most recent packet, 0..1 (for a UI level meter). */
    @Volatile var level: Float = 0f
        private set

    /** Milliseconds of continuous digital silence so far. */
    @Volatile var silenceMs: Long = 0
        private set

    @Volatile var packetsCaptured: Long = 0
        private set
    @Volatile var gapsFilled: Long = 0
        private set

    var onSourceEnded: (() -> Unit)? = null

    val attachedSinks: List<AudioSink> get() = sinks.toList()

    fun addSink(sink: AudioSink) {
        sinks.addIfAbsent(sink)
    }

    fun removeSink(sink: AudioSink) {
        sinks.remove(sink)
    }

    val isRunning: Boolean get() = running

    fun start(pcmSource: PcmSource) {
        check(!running) { "already running" }
        source = pcmSource
        running = true
        thread = Thread({ captureLoop(pcmSource) }, "AudioCapture").apply { start() }
    }

    fun stop() {
        running = false
        source?.stop()
        thread?.join(1000)
        thread = null
        source = null
    }

    private fun captureLoop(src: PcmSource) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        LogServer.log("Capture started (${src.method}, ${format.label})")
        try {
            src.start()
        } catch (e: Exception) {
            LogServer.log("Capture source failed to start: ${e.message}")
            running = false
            onSourceEnded?.invoke()
            return
        }
        var buffer = ByteArray(format.packetBytes)
        var filled = 0
        var frameIndex = 0L
        var silentFrames = 0L
        while (running) {
            val n = try {
                src.read(buffer, filled, format.packetBytes - filled)
            } catch (e: Exception) {
                if (running) LogServer.log("Capture read failed: ${e.message}")
                -1
            }
            if (n < 0) {
                if (running) {
                    LogServer.log("Capture source ended ($n)")
                    running = false
                    onSourceEnded?.invoke()
                }
                break
            }
            filled += n
            if (filled < format.packetBytes) continue
            filled = 0

            val now = NtpClock.nowNanos()
            // A stall in the source (e.g. the capture pipeline restarting) leaves a hole in
            // time. Fill it with silence so RTP time keeps matching real time.
            val lag = timeline.lagFrames(frameIndex + AudioPacket.FRAMES, now)
            if (timeline.isStarted && lag > rate / 5L) {
                val missing = (lag / AudioPacket.FRAMES).toInt().coerceAtMost(rate * 2 / AudioPacket.FRAMES)
                repeat(missing) {
                    dispatch(AudioPacket(ByteArray(format.packetBytes), frameIndex, true))
                    frameIndex += AudioPacket.FRAMES
                }
                gapsFilled += missing
                LogServer.log("Capture stall: filled $missing silent packets")
            }
            timeline.onFramesCaptured(frameIndex + AudioPacket.FRAMES, now)

            val peak = format.peak(buffer)
            level = peak / (1 shl (format.bits - 1)).toFloat()
            silentFrames = if (peak == 0) silentFrames + AudioPacket.FRAMES else 0L
            silenceMs = silentFrames * 1000 / rate
            dispatch(AudioPacket(buffer, frameIndex, peak == 0))
            frameIndex += AudioPacket.FRAMES
            packetsCaptured++
            buffer = ByteArray(format.packetBytes) // sinks may keep the old one for resends
        }
        LogServer.log("Capture stopped")
    }

    private fun dispatch(packet: AudioPacket) {
        deliver(packet, format)
        val cd = converter ?: return
        if (sinks.any { it.wireFormat == PcmFormat.CD }) {
            cd.push(packet.pcm) { deliver(it, PcmFormat.CD) }
        } else {
            cd.skip(packet.pcm)
        }
    }

    private fun deliver(packet: AudioPacket, target: PcmFormat) {
        for (sink in sinks) {
            if (sink.wireFormat != target) continue
            try {
                sink.send(packet)
            } catch (e: Exception) {
                LogServer.log("Sink ${sink.displayName} send failed: ${e.message}")
            }
        }
    }
}
