package com.airplay.streamer.engine

import android.media.AudioRecord
import android.media.AudioFormat
import java.io.InputStream

internal val PcmFormat.encoding: Int
    get() = if (this == PcmFormat.HD) AudioFormat.ENCODING_PCM_24BIT_PACKED else AudioFormat.ENCODING_PCM_16BIT

/** Verify the client-side PCM format, not the original track or hardware precision. */
internal fun AudioRecord.startChecked(format: PcmFormat) {
    check(state == AudioRecord.STATE_INITIALIZED)
    startRecording()
    check(recordingState == AudioRecord.RECORDSTATE_RECORDING &&
        sampleRate == format.rate && audioFormat == format.encoding && channelCount == 2) {
        "Unexpected capture format: $sampleRate Hz, encoding $audioFormat, $channelCount channels"
    }
}

enum class CaptureMethod { SHIZUKU, REROUTE, PROJECTION }

/** Blocking source of little-endian stereo PCM. */
interface PcmSource {
    val format: PcmFormat
    val method: CaptureMethod
    fun start()
    /** Blocking read; returns bytes read or a negative value when the source is gone. */
    fun read(buffer: ByteArray, offset: Int, length: Int): Int
    fun stop()
}

/** MediaProjection playback capture (or any other AudioRecord). */
class AudioRecordSource(private val record: AudioRecord, override val method: CaptureMethod,
                        override val format: PcmFormat) : PcmSource {
    override fun start() {} // Already started during format negotiation.
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        record.read(buffer, offset, length, AudioRecord.READ_BLOCKING)
    override fun stop() {
        runCatching { record.stop() }
        runCatching { record.release() }
    }
}

/** PCM delivered over a pipe (e.g. from the Shizuku capture service running as shell). */
class StreamPcmSource(
    private val input: InputStream,
    override val method: CaptureMethod,
    override val format: PcmFormat,
    private val onStop: () -> Unit = {},
) : PcmSource {
    override fun start() {}
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = input.read(buffer, offset, length)
    override fun stop() {
        runCatching { input.close() }
        onStop()
    }
}
