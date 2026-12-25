package com.airplay.streamer.service

import org.junit.Assert.*
import org.junit.Test

class MediaControlPolicyTest {
    private data class Session(val player: String, val token: Int)
    private val proxy = Session("centuryplay", 1)
    private val apple = Session("com.apple.android.music", 2)
    private val other = Session("another.player", 3)

    private fun resolve(current: Session, vararg sessions: Session) =
        MediaControlPolicy.resolve(current, sessions.toList(), proxy.player, { it.player }, { it.token })

    @Test fun onlyTheDisplayedPlayerCanReceiveControls() {
        assertEquals(apple, resolve(apple, proxy, other, apple))
        assertNull(resolve(apple, proxy, other))
        assertNull(resolve(proxy, proxy, apple))
        val replacement = apple.copy(token = 4)
        assertEquals(replacement, resolve(apple, proxy, replacement))
        assertNull(resolve(apple, replacement, apple.copy(token = 5)))
    }

    @Test fun acceptedKeyNeverSkipsTwice() {
        val calls = mutableListOf<String>()
        MediaControlPolicy.route(apple.player, { calls.add("key") }) { calls.add("transport") }
        assertEquals(listOf("key"), calls)
    }

    @Test fun rejectedKeyFallsBackOnceAndOtherPlayersKeepTransport() {
        val calls = mutableListOf<String>()
        MediaControlPolicy.route(apple.player, { calls.add("key"); false }) { calls.add("transport") }
        MediaControlPolicy.route(other.player, { error("unexpected key") }) { calls.add("transport") }
        assertEquals(listOf("key", "transport", "transport"), calls)
    }
}
