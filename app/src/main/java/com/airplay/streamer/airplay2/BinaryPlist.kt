package com.airplay.streamer.airplay2

import com.dd.plist.BinaryPropertyListWriter
import com.dd.plist.NSArray
import com.dd.plist.NSData
import com.dd.plist.NSDictionary
import com.dd.plist.NSNumber
import com.dd.plist.NSObject
import com.dd.plist.NSString
import com.dd.plist.PropertyListParser

/**
 * Binary plist (bplist00) encode/decode for AirPlay 2 RTSP bodies, backed by dd-plist.
 *
 * AirPlay 2 replaces AirPlay 1's SDP ANNOUNCE with binary plist SETUP / GET /info
 * bodies (Content-Type: application/x-apple-binary-plist).
 */
object BinaryPlist {

    const val CONTENT_TYPE = "application/x-apple-binary-plist"

    /** Encode a Kotlin map (with nested maps/lists/primitives/ByteArray) to a binary plist. */
    fun encode(map: Map<String, Any?>): ByteArray =
        BinaryPropertyListWriter.writeToArray(toNs(map))

    /** Encode a list as a binary plist with an array root (SETPEERS). */
    fun encodeArray(list: List<Any?>): ByteArray =
        BinaryPropertyListWriter.writeToArray(toNs(list))

    /** Parse a binary plist body into an NSDictionary. */
    fun decode(bytes: ByteArray): NSDictionary =
        PropertyListParser.parse(bytes) as NSDictionary

    private fun toNs(value: Any?): NSObject = when (value) {
        is NSObject -> value
        is Map<*, *> -> NSDictionary().apply {
            for ((k, v) in value) put(k.toString(), toNs(v))
        }
        is List<*> -> NSArray(value.size).apply {
            value.forEachIndexed { i, v -> setValue(i, toNs(v)) }
        }
        is ByteArray -> NSData(value)
        is Boolean -> NSNumber(value)
        is Int -> NSNumber(value)
        is Long -> NSNumber(value)
        is Double -> NSNumber(value)
        is String -> NSString(value)
        null -> NSString("")
        else -> NSString(value.toString())
    }

    // --- typed accessors for decoded responses ---

    fun int(dict: NSDictionary, key: String): Int? = (dict[key] as? NSNumber)?.intValue()

    /** Only audioStream applies to type 96. Extended entries are bit indices, not masks. */
    fun realtimeFormats(info: NSDictionary): Int? {
        val extended = info["supportedAudioFormatsExtended"] as? NSDictionary
        val indices = extended?.get("audioStream") as? NSArray
        if (indices != null) {
            // Our codecs all have low IDs. Never wrap high IDs (e.g. 65, 66) on JVM shifts.
            var mask = 0
            for (entry in indices.array) {
                val bit = (entry as? NSNumber)?.longValue() ?: continue
                if (bit in 0L..31L) mask = mask or (1 shl bit.toInt())
            }
            return mask
        }
        val legacy = info["supportedFormats"] as? NSDictionary
        if (legacy != null) int(legacy, "audioStream")?.let { return it }
        val entries = (info["audioFormats"] as? NSArray)?.array.orEmpty()
        val realtime = entries.filterIsInstance<NSDictionary>()
            .filter { int(it, "type") == 0x60 }
            .mapNotNull { int(it, "audioOutputFormats") }
        return realtime.reduceOrNull { a, b -> a or b } ?: int(info, "supportedFormats")
    }

    fun data(dict: NSDictionary, key: String): ByteArray? = (dict[key] as? NSData)?.bytes()

    /** Compact one-line rendering for logs (binary data shown as its size). */
    fun describe(obj: NSObject?, maxLen: Int = 1500): String {
        fun render(o: NSObject?): String = when (o) {
            null -> "null"
            is NSDictionary -> o.keys.sorted().joinToString(", ", "{", "}") { "$it=${render(o[it])}" }
            is NSArray -> o.array.joinToString(", ", "[", "]") { render(it) }
            is NSData -> "<${o.bytes().size} bytes>"
            else -> o.toJavaObject()?.toString() ?: o.toString()
        }
        return render(obj).let { if (it.length > maxLen) it.take(maxLen) + "…" else it }
    }

    fun firstStream(dict: NSDictionary): NSDictionary? =
        (dict["streams"] as? NSArray)?.array?.firstOrNull() as? NSDictionary
}
