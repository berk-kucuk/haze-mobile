package com.haze.mobile.net

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Who may join and under which name — the Kotlin side of desktop's
 * tests/test_ownership.py (audit findings HM1, HM2).
 */
class SessionRulesTest {

    // ── nicks: never handed out twice in a session (HM1) ─────────────────────

    @Test
    fun aNickIsNeverHandedOutTwice() {
        val server = ChatServer("host", 0, "") {}
        assertEquals("bob", server.claimNick("bob"))
        assertEquals("bob_2", server.claimNick("bob"))
        assertEquals("bob_3", server.claimNick("bob"))
        assertEquals("host_2", server.claimNick("host"))
    }

    @Test
    fun webAndNativeShareOnePool() {
        val server = ChatServer("host", 0, "") {}
        assertEquals("[web]eve", server.claimNick("[web]eve"))
        assertEquals("[web]eve_2", server.claimNick("[web]eve"))
        assertEquals("eve", server.claimNick("eve"))
    }

    @Test
    fun concurrentClaimsNeverCollide() {
        val server = ChatServer("host", 0, "") {}
        val got = java.util.Collections.synchronizedList(mutableListOf<String>())
        val threads = List(16) { Thread { got += server.claimNick("bob") } }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals("two handshakes got the same nick: $got", 16, got.toSet().size)
    }

    @Test
    fun nickCharactersAreAsciiOnly() {
        // A Cyrillic "а" must not pass for a Latin "a" (homoglyph impersonation).
        assertFalse('а' in ChatServer.NICK_CHARS)
        assertTrue(ChatServer.NICK_CHARS.all { it.code < 128 })
    }

    // ── the password brake: serial, slowing, never a lock-out (HM2) ──────────

    @Test
    fun delaysGrowThenCap() = runBlocking {
        val slept = mutableListOf<Long>()
        val th = PasswordThrottle(sleep = { slept += it })
        repeat(7) { assertFalse(th.check { false }) }
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L), slept)
    }

    @Test
    fun noLockOutAfterManyFailures() = runBlocking {
        val th = PasswordThrottle(sleep = {})
        repeat(50) { th.check { false } }
        assertTrue("the right password was refused after others guessed wrong", th.check { true })
    }

    @Test
    fun checksNeverRunInParallel() = runBlocking {
        var inside = 0
        var peak = 0
        val th = PasswordThrottle(sleep = {
            inside++
            peak = maxOf(peak, inside)
            delay(10)
            inside--
        })
        th.check { false }                       // one failure: later checks wait
        val results = (1..10).map { async { th.check { false } } }.awaitAll()
        assertEquals(List(10) { false }, results)
        assertEquals("guesses were being checked at the same time", 1, peak)
    }

    @Test
    fun failuresAgeOut() = runBlocking {
        var clock = 0L
        val slept = mutableListOf<Long>()
        val th = PasswordThrottle(sleep = { slept += it }, now = { clock })
        th.check { false }
        clock += PasswordThrottle.WINDOW_MS + 1
        assertTrue(th.check { true })
        assertEquals("an old failure still slowed a fresh check", emptyList<Long>(), slept)
    }
}
