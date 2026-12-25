package com.airplay.streamer.airplay2

import com.airplay.streamer.engine.PcmFormat
import com.airplay.streamer.engine.AudioQuality
import com.airplay.streamer.engine.AudioPacket
import com.airplay.streamer.engine.AudioSink
import com.airplay.streamer.engine.PacketStats
import com.airplay.streamer.engine.AudioBitrate
import com.airplay.streamer.engine.SinkError
import com.airplay.streamer.engine.SinkException
import com.airplay.streamer.engine.StreamContext
import com.airplay.streamer.engine.TrackMetadata
import com.airplay.streamer.raop.Dmap
import com.airplay.streamer.raop.RaopSink
import com.airplay.streamer.util.LogServer
import com.airplay.streamer.util.NtpClock
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * AirPlay 2 receiver (HomePod, Apple TV, Mac, Sonos, ...) using realtime audio (type 0x60)
 * with NTP timing and transient HAP pairing (PIN 3939) — no FairPlay/MFi needed.
 *
 * Mirrors pyatv `protocols/raop/protocols/airplayv2.py` + `stream_client.py`:
 * pair → SETUP (timing/event) → event channel → SETUP (stream) → RECORD, then raw PCM
 * (audioFormat 0x800, big-endian) encrypted with ChaCha20-Poly1305 (AAD = RTP bytes 4..12,
 * 8-byte nonce appended), `POST /feedback` every 2 s, sync packets once a second.
 */
class AirPlay2Sink(
    private val host: String,
    private val port: Int,
    override val displayName: String,
    @Suppress("unused") private val txt: Map<String, String>,
    private val senderName: String,
    private val preferPcm: Boolean = false,
    private val identity: String = host,
    private val credentialStore: HapCredentialStore? = null,
    /** Blocks until the user enters the code shown on / set for the receiver; null = cancelled. */
    private val pinProvider: ((String) -> String?)? = null,
    private val forcePin: Boolean = false,
    /**
     * PTP timing instead of NTP (OwnTone airplay.c `use_ptp`): we act as PTP grandmaster
     * ([PtpMaster]) and anchor the stream with 0xD7 time announcements. Needed by receivers
     * that only follow PTP (shairport-sync AP2, likely Sonos: issue #3).
     */
    private val usePtp: Boolean = false,
    private val quality: AudioQuality = AudioQuality.STANDARD,
    private val hdContext: StreamContext? = null,
) : AudioSink {

    /**
     * ALAC (ct=2, 0x200000 for HD or 0x40000 for CD) like OwnTone's airplay.c, which is
     * known to work with Sonos/IKEA Symfonisk and HomePods; raw PCM (ct=1, 0x800) like pyatv.
     */
    override var useAlac = !preferPcm
        private set

    override val key: String = "ap2:$host:$port"
    override var listener: AudioSink.Listener? = null
    @Volatile override var offsetMs: Int = 0

    private val connection = AirPlay2Connection(host, port, senderName)
    private val connectionLock = Any()
    private val address: InetAddress = InetAddress.getByName(host)

    private lateinit var context: StreamContext
    override val wireFormat get() = context.format
    private var eventChannel: AirPlay2EventChannel? = null
    private val timingServer = NtpTimingServer()
    private var controlSocket: DatagramSocket? = null
    private var audioSocket: DatagramSocket? = null
    private var dataPort = 0
    private var serverControlPort = 0
    private var audioCipher: Chacha20Poly1305? = null

    private val streamId = Random.nextInt()
    private val sessionUri get() = "rtsp://${connection.localIp}/${streamId.toLong() and 0xFFFFFFFFL}"

    @Volatile private var running = false
    @Volatile private var intentionalStop = false
    private var paired = false
    private var promptTimedOut = false

    private val rtpBase = Random.nextLong(0, 0xFFFFFFFFL)
    private var seq = Random.nextInt(0, 0xFFFF)
    private var firstPacket = true
    private val backlog = arrayOfNulls<ByteArray>(BACKLOG)

    private val packetsSent = AtomicLong()
    private val bitrate = AudioBitrate()
    private val nonSilentSent = AtomicLong()
    private val packetsResent = AtomicLong()
    @Volatile private var maxPacketBytes = 0
    private val largeSent = AtomicLong()
    private val largeResent = AtomicLong()
    // Diagnostics (issue #3: Sonos accepts the session but stays silent).
    private val resendRequests = AtomicLong()
    private val otherControl = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    private var streamingSince = 0L
    // How far the capture timeline is ahead of the packet being sent (ms): capture pipeline
    // delay, which the configured latency must cover.
    @Volatile private var sendLagMs = 0L
    private var lastTrack: TrackMetadata? = null
    private var ptpPeer: InetAddress? = null

    override fun connect(context: StreamContext) {
        this.context = context
        try {
            if (!usePtp) timingServer.start()
            controlSocket = DatagramSocket()
            startControlListener()

            connection.connect()
            val sharedKey = authenticate()
            paired = true

            // GET /info before SETUP, as pyatv, OwnTone and Apple senders do; Macs don't answer
            // SETUP without it.
            var mask: Int? = null
            runCatching { exchange("GET", "/info") }
                .onSuccess {
                    LogServer.d(TAG, "GET /info -> ${it.statusCode}")
                    if (it.statusCode == 200) runCatching { BinaryPlist.decode(it.body) }.getOrNull()?.let { info ->
                        mask = BinaryPlist.realtimeFormats(info)
                        LogServer.d(TAG, "info: ${infoSummary(info)}")
                    }
                }
                .onFailure { LogServer.d(TAG, "GET /info failed: ${it.message}") }

            val selected = RealtimePolicy.select(quality, mask, hdContext != null, preferPcm)
                ?: throw SinkException(SinkError.UNSUPPORTED, "No compatible realtime audio format (mask=$mask)")
            useAlac = selected != RealtimePolicy.PCM_CD
            if (selected == PcmFormat.HD.alacId) this.context = checkNotNull(hdContext)
            LogServer.d(TAG, "$displayName: realtime mask=$mask, selected=$selected ${wireFormat.label}, " +
                "spf=${AudioPacket.FRAMES} (sender), latency=${this.context.latencyFrames * 1000 / this.context.sampleRate} ms (settings)")
            val eventPort = setupSession()
            eventChannel = AirPlay2EventChannel(host, eventPort, sharedKey).also {
                if (!it.connectWithRetries()) LogServer.d(TAG, "Event channel failed to open (continuing)")
            }
            if (usePtp) {
                // OwnTone's order for PTP sessions: RECORD → SETPEERS → SETUP (stream).
                requireSuccess("RECORD", exchange("RECORD", sessionUri).statusCode)
                setPeers()
                setupStream(sharedKey)
                audioSocket = DatagramSocket()
            } else {
                setupStream(sharedKey)
                audioSocket = DatagramSocket()
                val nowFrame = if (this.context.timeline.isStarted) this.context.timeline.frameAt(NtpClock.nowNanos()) else 0L
                val firstFrame = (nowFrame / AudioPacket.FRAMES + 1) * AudioPacket.FRAMES
                val record = exchange("RECORD", sessionUri, mapOf("Range" to "npt=0-"))
                requireSuccess("RECORD", record.statusCode)
                exchange("FLUSH", sessionUri, mapOf("Range" to "npt=0-", "RTP-Info" to "seq=$seq;rtptime=${rtp(firstFrame)}"))
            }

            running = true
            streamingSince = System.currentTimeMillis()
            startFeedbackLoop()
            startSyncSender()
            LogServer.d(TAG, "$displayName: AirPlay 2 streaming (${if (useAlac) "ALAC" else "PCM"}, ${if (usePtp) "PTP" else "NTP"})")
        } catch (e: SinkException) {
            closeQuietly(); throw e
        } catch (e: ConnectException) {
            closeQuietly(); throw SinkException(SinkError.UNREACHABLE, "Can't reach $displayName", e)
        } catch (e: NoRouteToHostException) {
            closeQuietly(); throw SinkException(SinkError.UNREACHABLE, "Can't reach $displayName", e)
        } catch (e: SocketTimeoutException) {
            closeQuietly()
            // After a successful pairing a timeout is a protocol problem; retrying would only
            // make receivers like Macs prompt the user again.
            throw when {
                // A Mac lets pairing through when its Accept prompt times out (~15 s), then never
                // answers SETUP: the request simply wasn't accepted.
                promptTimedOut -> SinkException(SinkError.NEEDS_ACCEPT, "Accept the request on $displayName within 15 s, then tap again", e)
                paired -> SinkException(SinkError.PROTOCOL, "$displayName stopped answering after pairing", e)
                else -> SinkException(SinkError.UNREACHABLE, "$displayName is not responding", e)
            }
        } catch (e: Exception) {
            closeQuietly()
            val msg = e.message ?: e.javaClass.simpleName
            val error = if (msg.contains("403") || msg.contains("470")) SinkError.AUTH_REQUIRED else SinkError.PROTOCOL
            throw SinkException(error, "AirPlay 2 connection to $displayName failed: $msg", e)
        }
    }

    /**
     * Stored credentials → Pair-Verify; else transient pairing (PIN 3939); if the receiver
     * rejects that (or code pairing was requested) → Pair-Setup with the code shown on /
     * configured for the receiver, stored for next time.
     */
    private fun authenticate(): ByteArray {
        credentialStore?.load(identity)?.let { creds ->
            try {
                LogServer.d(TAG, "$displayName: pair-verify with stored credentials")
                return HapPairing(connection).verify(creds)
            } catch (e: PairingException) {
                LogServer.d(TAG, "$displayName: stored pairing rejected (${e.message}); pairing again")
                credentialStore.clear(identity)
                connection.reopen()
            }
        }
        if (!forcePin) {
            LogServer.d(TAG, "Connected to $host:$port; transient pairing (accept the request on the receiver if asked)")
            val pairing = HapTransientPairing(connection)
            try {
                pairing.pair()
                promptTimedOut = pairing.pinStartMillis >= PROMPT_TIMEOUT_MS
                return pairing.sharedKey
            } catch (e: SocketTimeoutException) {
                throw SinkException(SinkError.NEEDS_ACCEPT, "$displayName didn't answer — accept the AirPlay request on it, then retry", e)
            } catch (e: Exception) {
                if (pinProvider == null) throw e
                LogServer.d(TAG, "$displayName: transient pairing rejected (${e.message}); pairing with a code")
                // Its /pair-pin-start already put a code on screen (Macs). That code belongs to
                // this connection (closing it discards it) and asking again picks a new one, so
                // carry on here with plain pair-setup. An Apple TV's 470 drops that attempt, so
                // its code must come from a fresh system /pair-pin-start, as pyatv does.
                if (pairing.pinStarted && pairing.rejectedStatus != 470) return pairWithCode(showPin = false)
                connection.reopen()
            }
        }
        return pairWithCode()
    }

    private fun pairWithCode(showPin: Boolean = true): ByteArray {
        val setup = HapPairing(connection)
        try {
            setup.startSetup(showPin) // an Apple TV shows the code now
        } catch (e: SocketTimeoutException) {
            throw SinkException(SinkError.NEEDS_ACCEPT, "Accept the request on $displayName, then try pairing again", e)
        }
        val pin = pinProvider?.invoke(displayName)?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw SinkException(SinkError.NEEDS_PIN, "Pairing with $displayName was cancelled")
        val creds = try {
            setup.finishSetup(pin)
        } catch (e: PairingException) {
            throw SinkException(if (e.wrongPin) SinkError.AUTH_FAILED else SinkError.PROTOCOL, "Pairing with $displayName failed: ${e.message}", e)
        }
        credentialStore?.save(identity, creds)
        connection.reopen()
        return HapPairing(connection).verify(creds)
    }

    private fun requireSuccess(method: String, status: Int) {
        if (status !in 200..299) throw SinkException(SinkError.PROTOCOL, "$method rejected: $status")
    }

    private fun setupSession(): Int {
        val body = if (usePtp) ptpSessionBody() else BinaryPlist.encode(
            mapOf(
                "deviceID" to DEVICE_ID,
                "sessionUUID" to UUID.randomUUID().toString().uppercase(),
                "timingPort" to timingServer.port,
                "timingProtocol" to "NTP",
                "isMultiSelectAirPlay" to true,
                "groupContainsGroupLeader" to false,
                "macAddress" to DEVICE_ID,
                "model" to "iPhone14,3",
                "name" to senderName,
                "osBuildVersion" to "20F66",
                "osName" to "iPhone OS",
                "osVersion" to "16.5",
                "senderSupportsRelay" to false,
                "sourceVersion" to "690.7.1",
                "statsCollectionEnabled" to false,
            )
        )
        // A Mac in "anyone on the same network" mode asks to Accept every new session — for
        // paired senders it holds this SETUP until the prompt is answered.
        connection.setReadTimeout(ACCEPT_WAIT_MS)
        val resp = try {
            exchange("SETUP", sessionUri, body = body, contentType = BinaryPlist.CONTENT_TYPE)
        } catch (e: SocketTimeoutException) {
            throw SinkException(SinkError.NEEDS_ACCEPT, "Accept the request on $displayName, then tap again", e)
        } finally {
            connection.setReadTimeout(10_000)
        }
        if (resp.statusCode != 200) throw SinkException(SinkError.PROTOCOL, "SETUP rejected: ${resp.statusCode}")
        val dict = BinaryPlist.decode(resp.body)
        LogServer.d(TAG, "SETUP session -> ${BinaryPlist.describe(dict)}")
        if (usePtp) addPtpPeer(dict)
        return BinaryPlist.int(dict, "eventPort") ?: throw SinkException(SinkError.PROTOCOL, "SETUP missing eventPort")
    }

    /** Session SETUP for PTP, as OwnTone payload_make_setup_session_ptp(). */
    private fun ptpSessionBody(): ByteArray {
        val peerInfo = mapOf(
            "ID" to PtpMaster.clockUuid,
            "DeviceType" to 0,
            "ClockID" to PtpMaster.clockId, // signed in the plist, as iOS
            "SupportsClockPortMatchingOverride" to false,
            "Addresses" to listOf(connection.localIp),
        )
        return BinaryPlist.encode(
            mapOf(
                "name" to senderName,
                "deviceID" to DEVICE_ID,
                "sessionUUID" to UUID.randomUUID().toString().uppercase(),
                "timingProtocol" to "PTP",
                "macAddress" to DEVICE_ID,
                "groupUUID" to UUID.randomUUID().toString().uppercase(),
                "groupContainsGroupLeader" to false,
                "timingPeerInfo" to peerInfo,
                "timingPeerList" to listOf(peerInfo),
            )
        )
    }

    /** Follow the receiver's timingPeerInfo addresses (first IPv4), as OwnTone handle_timingpeerinfo(). */
    private fun addPtpPeer(setupResponse: com.dd.plist.NSDictionary) {
        val info = setupResponse["timingPeerInfo"] as? com.dd.plist.NSDictionary
        val addresses = (info?.get("Addresses") as? com.dd.plist.NSArray)?.array?.mapNotNull { it.toJavaObject() as? String }.orEmpty()
        val peer = addresses.mapNotNull { runCatching { InetAddress.getByName(it) }.getOrNull() }
            .firstOrNull { it is java.net.Inet4Address } ?: address
        if (info == null) LogServer.d(TAG, "$displayName: no timingPeerInfo in SETUP; using ${peer.hostAddress} as PTP peer")
        ptpPeer = peer
        PtpMaster.addPeer(peer)
    }

    /** SETPEERS: the receiver's and our own address (OwnTone payload_make_setpeers()). */
    private fun setPeers() {
        val body = BinaryPlist.encodeArray(listOf(host, connection.localIp))
        runCatching { exchange("SETPEERS", sessionUri, body = body, contentType = "/peer-list-changed") }
            .onSuccess { LogServer.d(TAG, "SETPEERS -> ${it.statusCode}") }
            .onFailure { LogServer.d(TAG, "SETPEERS failed: ${it.message}") }
    }

    private fun setupStream(sharedKey: ByteArray) {
        // pyatv derives the audio key from the event-channel keys; any 32-byte key works.
        val shk = Hkdf.expand(AirPlay2EventChannel.EVENTS_SALT, AirPlay2EventChannel.EVENTS_WRITE_INFO, sharedKey)
        val body = BinaryPlist.encode(
            mapOf(
                "streams" to listOf(
                    mapOf(
                        "audioFormat" to if (useAlac) wireFormat.alacId else RealtimePolicy.PCM_CD,
                        "audioMode" to "default",
                        "controlPort" to controlSocket!!.localPort,
                        "ct" to if (useAlac) 2 else 1,
                        "isMedia" to true,
                        // Must cover our configured latency (settings allow up to 4 s).
                        "latencyMax" to maxOf(2L * context.sampleRate, context.latencyFrames + context.sampleRate / 4).toInt(),
                        "latencyMin" to minOf(context.sampleRate / 4L, context.latencyFrames).toInt(),
                        "shk" to shk,
                        "spf" to AudioPacket.FRAMES,
                        "sr" to context.sampleRate,
                        "type" to 0x60,
                        "supportsDynamicStreamID" to false,
                        "streamConnectionID" to (streamId.toLong() and 0xFFFFFFFFL),
                    )
                )
            )
        )
        val resp = exchange("SETUP", sessionUri, body = body, contentType = BinaryPlist.CONTENT_TYPE)
        if (resp.statusCode != 200) throw SinkException(SinkError.PROTOCOL, "stream SETUP rejected: ${resp.statusCode}")
        val streamDict = BinaryPlist.decode(resp.body)
        LogServer.d(TAG, "SETUP stream -> ${BinaryPlist.describe(streamDict)}")
        val stream = BinaryPlist.firstStream(streamDict)
            ?: throw SinkException(SinkError.PROTOCOL, "stream SETUP missing streams")
        val accepted = BinaryPlist.int(stream, "audioFormat")
        val rate = BinaryPlist.int(stream, "sr")
        if ((accepted != null && accepted != (if (useAlac) wireFormat.alacId else RealtimePolicy.PCM_CD)) ||
            (rate != null && rate != context.sampleRate) ||
            (BinaryPlist.int(stream, "spf") ?: AudioPacket.FRAMES) != AudioPacket.FRAMES) {
            throw SinkException(SinkError.PROTOCOL, "receiver selected a different audio format")
        }
        dataPort = BinaryPlist.int(stream, "dataPort") ?: throw SinkException(SinkError.PROTOCOL, "missing dataPort")
        serverControlPort = BinaryPlist.int(stream, "controlPort") ?: 0
        audioCipher = Chacha20Poly1305(shk, shk)
    }

    private fun rtp(frame: Long): Long = (rtpBase + frame) and 0xFFFFFFFFL

    // ------------------------------------------------------------------ audio (capture thread)

    override fun send(packet: AudioPacket) {
        if (!running) return
        val cipher = audioCipher ?: return
        val header = ByteArray(12)
        header[0] = 0x80.toByte()
        header[1] = if (firstPacket) 0xE0.toByte() else 0x60
        RaopSink.putShort(header, 2, seq)
        RaopSink.putInt(header, 4, rtp(packet.frameIndex))
        RaopSink.putInt(header, 8, streamId.toLong())
        val nonce = cipher.outNonce()
        val payload = if (useAlac) context.alacOf(packet) else packet.bigEndianPcm()
        val encrypted = cipher.encrypt(payload, aad = header.copyOfRange(4, 12))
        val out = ByteArray(12 + encrypted.size + 8)
        System.arraycopy(header, 0, out, 0, 12)
        System.arraycopy(encrypted, 0, out, 12, encrypted.size)
        System.arraycopy(nonce, 4, out, 12 + encrypted.size, 8)
        firstPacket = false
        if (context.timeline.isStarted) {
            sendLagMs = (context.timeline.frameAt(NtpClock.nowNanos()) - packet.frameIndex) * 1000 / context.sampleRate
        }
        if (out.size > maxPacketBytes) maxPacketBytes = out.size
        backlog[seq and (BACKLOG - 1)] = out
        try {
            val socket = audioSocket ?: return
            socket.send(DatagramPacket(out, out.size, address, dataPort))
            bitrate.record(payload.size)
            packetsSent.incrementAndGet()
            if (out.size > IPV4_PAYLOAD) largeSent.incrementAndGet()
            if (!packet.silent && nonSilentSent.incrementAndGet() == 1L) {
                LogServer.d(TAG, "$displayName: first non-silent audio packet sent")
            }
        } catch (e: Exception) {
            if (running) LogServer.d(TAG, "audio send failed: ${e.message}")
        }
        seq = (seq + 1) and 0xFFFF
    }

    // ------------------------------------------------------------------ background loops

    private fun startFeedbackLoop() {
        thread(name = "AirPlay2Feedback", isDaemon = true) {
            var failures = 0
            while (running) {
                try {
                    Thread.sleep(FEEDBACK_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    break
                }
                if (!running) break
                logDiagnostics()
                try {
                    exchangePost("/feedback")
                    failures = 0
                } catch (e: Exception) {
                    failures++
                    if (failures >= 2 && running && !intentionalStop) {
                        LogServer.d(TAG, "$displayName stopped answering feedback: ${e.message}")
                        running = false
                        closeQuietly()
                        listener?.onSinkDisconnected(this, SinkError.DISCONNECTED, "$displayName disconnected")
                        break
                    }
                }
            }
        }
    }

    private fun startSyncSender() {
        val sock = controlSocket ?: return
        if (serverControlPort == 0) return
        thread(name = "AirPlay2Sync", isDaemon = true) {
            var first = true
            while (running && !sock.isClosed) {
                try {
                    if (context.timeline.isStarted) {
                        val p = if (usePtp) ptpSyncPacket(first) else syncPacket(first)
                        sock.send(DatagramPacket(p, p.size, address, serverControlPort))
                        first = false
                    }
                    Thread.sleep(if (first) 20 else 1000L)
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {
                    if (sock.isClosed) break
                }
            }
        }
    }

    /** Same 0xD4 semantics as RAOP (see [RaopSink]): the frame captured now plays `latency` later. */
    private fun syncPacket(first: Boolean): ByteArray {
        val now = NtpClock.nowNanos()
        // Shifting the mapping by the offset makes this speaker play that much later/earlier.
        val current = context.timeline.frameAt(now) - offsetMs.toLong() * context.sampleRate / 1000
        val p = ByteArray(20)
        p[0] = if (first) 0x90.toByte() else 0x80.toByte()
        p[1] = 0xD4.toByte()
        p[2] = 0x00; p[3] = 0x07
        // Use a constant RTP gap: at exactly 250 ms the old fields were equal.
        val (reference, future) = AirPlay2SyncTiming.referenceFrames(current, context.latencyFrames, context.sampleRate)
        RaopSink.putInt(p, 4, rtp(reference))
        NtpClock.writeNtpNanos(p, 8, now)
        RaopSink.putInt(p, 16, rtp(future))
        return p
    }

    /**
     * 0xD7 time announcement (OwnTone sync_packet_ptp_make(), shairport-sync rtp.c case 215):
     * frame at [4] plays at PTP time [8] (ns on [NtpClock]); [16] − [4] is the latency window
     * the receiver accepts packets in; [20] is our PTP clock ID.
     */
    private fun ptpSyncPacket(first: Boolean): ByteArray {
        val now = NtpClock.nowNanos()
        val current = context.timeline.frameAt(now) - offsetMs.toLong() * context.sampleRate / 1000
        val p = ByteArray(28)
        p[0] = if (first) 0x90.toByte() else 0x80.toByte()
        p[1] = 0xD7.toByte()
        p[2] = 0x00; p[3] = 0x06
        // In the time of whichever grandmaster rules the domain (ours, or a receiver's that won).
        val (clock, time) = PtpMaster.timeAnnouncement(now)
        RaopSink.putInt(p, 4, rtp(current - context.latencyFrames))
        for (i in 0 until 8) p[8 + i] = (time ushr (56 - 8 * i)).toByte()
        RaopSink.putInt(p, 16, rtp(current))
        for (i in 0 until 8) p[20 + i] = (clock ushr (56 - 8 * i)).toByte()
        return p
    }

    private fun startControlListener() {
        val sock = controlSocket ?: return
        thread(name = "AirPlay2Control", isDaemon = true) {
            val buf = ByteArray(256)
            val pkt = DatagramPacket(buf, buf.size)
            while (!sock.isClosed) {
                try {
                    sock.receive(pkt)
                    val type = buf[1].toInt() and 0x7F
                    if (type != 0x55) otherControl.merge(type, 1, Int::plus)
                    if (pkt.length >= 8 && type == 0x55) {
                        resendRequests.incrementAndGet()
                        val first = ((buf[4].toInt() and 0xFF) shl 8) or (buf[5].toInt() and 0xFF)
                        val count = ((buf[6].toInt() and 0xFF) shl 8) or (buf[7].toInt() and 0xFF)
                        for (i in 0 until count.coerceAtMost(BACKLOG)) {
                            val s = (first + i) and 0xFFFF
                            val original = backlog[s and (BACKLOG - 1)] ?: continue
                            val origSeq = ((original[2].toInt() and 0xFF) shl 8) or (original[3].toInt() and 0xFF)
                            if (origSeq != s) continue
                            val resp = ByteArray(4 + original.size)
                            resp[0] = 0x80.toByte(); resp[1] = 0xD6.toByte()
                            RaopSink.putShort(resp, 2, s)
                            System.arraycopy(original, 0, resp, 4, original.size)
                            runCatching { sock.send(DatagramPacket(resp, resp.size, pkt.address, pkt.port)) }
                                .onSuccess {
                                    packetsResent.incrementAndGet()
                                    if (original.size > IPV4_PAYLOAD) largeResent.incrementAndGet()
                                }
                        }
                    }
                } catch (_: Exception) {
                    if (sock.isClosed) break
                }
            }
        }
    }

    // ------------------------------------------------------------------ diagnostics

    private var diagnosticsLogged = 0

    /** Summaries 4 s, 10 s and 30 s into the stream: shows whether the receiver syncs to us at all. */
    private fun logDiagnostics(final: Boolean = false) {
        val elapsed = System.currentTimeMillis() - streamingSince
        val due = longArrayOf(4_000, 10_000, 30_000)
        val next = due.getOrNull(diagnosticsLogged) ?: 30_000L * (diagnosticsLogged - due.size + 2)
        if (!final && elapsed < next) return
        diagnosticsLogged++
        val other = otherControl.entries.joinToString { "0x%02X×%d".format(it.key, it.value) }.ifEmpty { "none" }
        val timing = if (usePtp) "${PtpMaster.summary()}${if (PtpMaster.boundStandardPorts) "" else " (ephemeral ports)"}"
            else "timing requests=${timingServer.requests.get()}" +
                (timingServer.firstFrom?.let { " (from $it)" } ?: " (none: receiver isn't using our NTP clock)")
        LogServer.d(
            TAG, "$displayName diag @${elapsed / 1000}s: $timing" +
                ", resend requests=${resendRequests.get()}, other control=$other, audio pkts=${packetsSent.get()}, non-silent=${nonSilentSent.get()}" +
                ", spf=${AudioPacket.FRAMES}, max UDP=$maxPacketBytes B, resent=${packetsResent.get()}" +
                ", over1472 sent=${largeSent.get()} resent=${largeResent.get()}" +
                ", send lag=${sendLagMs} ms of ${context.latencyFrames * 1000 / context.sampleRate} ms latency" +
                ", dataPort=$dataPort, controlPort=$serverControlPort"
        )
    }

    private fun infoSummary(info: com.dd.plist.NSDictionary): String {
        val keys = listOf("model", "manufacturer", "sourceVersion", "features", "statusFlags", "PTPInfo", "protocolVersion", "sdk", "audioLatencies", "audioFormats", "supportedFormats", "supportedAudioFormatsExtended")
        return keys.filter { info.containsKey(it) }.joinToString(", ") { "$it=${BinaryPlist.describe(info[it], 300)}" }
    }

    // ------------------------------------------------------------------ control

    override fun setVolume(volume: Float) {
        if (!running) return
        runCatching {
            exchange(
                "SET_PARAMETER", sessionUri,
                body = "volume: %.6f\r\n".format(java.util.Locale.US, RaopSink.volumeToDb(volume)).toByteArray(Charsets.US_ASCII),
                contentType = "text/parameters",
            )
        }.onFailure { LogServer.d(TAG, "setVolume failed: ${it.message}") }
    }

    override fun setMetadata(metadata: TrackMetadata) {
        if (!running || metadata.sameTrack(lastTrack)) return
        lastTrack = metadata
        // Realtime AirPlay 2 receivers accept the same DMAP track info as RAOP (pyatv
        // stream_client set_metadata); failures are harmless.
        runCatching {
            exchange(
                "SET_PARAMETER", sessionUri,
                body = Dmap.trackInfo(metadata.title, metadata.artist, metadata.album),
                contentType = "application/x-dmap-tagged",
            )
        }
    }

    override fun disconnect() {
        intentionalStop = true
        val wasRunning = running
        running = false
        if (wasRunning) {
            logDiagnostics(final = true)
            runCatching { exchange("TEARDOWN", sessionUri) }
        }
        closeQuietly()
    }

    private fun closeQuietly() {
        running = false
        eventChannel?.close()
        timingServer.stop()
        ptpPeer?.let { PtpMaster.removePeer(it) }
        ptpPeer = null
        runCatching { controlSocket?.close() }
        runCatching { audioSocket?.close() }
        runCatching { connection.close() }
    }

    override fun stats(): PacketStats = PacketStats(
        if (useAlac) "AirPlay 2 ALAC" else "AirPlay 2 PCM", wireFormat,
        packetsSent.get(), packetsResent.get(), bitrate.sampleKbps()
    )

    private fun exchange(
        method: String, uri: String, headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null, contentType: String? = null,
    ): AirPlay2Response = synchronized(connectionLock) { connection.exchange(method, uri, headers, body, contentType) }

    private fun exchangePost(uri: String): AirPlay2Response = synchronized(connectionLock) { connection.post(uri) }

    companion object {
        private const val TAG = "AirPlay2Sink"
        // Diagnostic threshold for a 1500-byte IPv4 path, not an assumed receiver limit.
        private const val IPV4_PAYLOAD = 1500 - 20 - 8
        private const val BACKLOG = 1024
        private const val FEEDBACK_INTERVAL_MS = 2000L
        private const val PROMPT_TIMEOUT_MS = 14_000L
        private const val ACCEPT_WAIT_MS = 60_000
        private const val DEVICE_ID = "AA:BB:CC:DD:EE:FF"
    }
}
