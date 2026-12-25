package com.airplay.streamer.service

internal object MediaControlPolicy {
    /** Follow a replaced session only within the same player. Never target our volume proxy. */
    fun <T> resolve(
        current: T?, sessions: List<T>?, ownPackage: String,
        packageOf: (T) -> String, tokenOf: (T) -> Any
    ): T? {
        current ?: return null
        val player = packageOf(current)
        if (player == ownPackage) return null
        if (sessions == null) return current
        val matches = sessions.filter { packageOf(it) == player }
        return matches.firstOrNull { tokenOf(it) == tokenOf(current) } ?: matches.singleOrNull()
    }

    /** Never replay a skip or a play command after a key was accepted. */
    fun route(player: String, sendKey: () -> Boolean, transport: () -> Unit): String {
        if (player == "com.apple.android.music" && sendKey()) return "session key"
        transport()
        return "transport"
    }
}
