package com.haze.mobile.net

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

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

    @Test
    fun theWelcomeSaysWhichNickItGave() {
        val w = Protocol.welcome("pk", "n", "ct", "bob_2")
        assertEquals("bob_2", ChatClient.assignedNick(w))
        // An older host does not say; nonsense is not taken over.
        assertEquals(null, ChatClient.assignedNick(kotlinx.serialization.json.JsonObject(w - "nick")))
        assertEquals(null, ChatClient.assignedNick(Protocol.welcome("pk", "n", "ct", "x".repeat(41))))
    }

    // ── the password brake: slowing, bounded, never a lock-out (HM2) ──────────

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
    fun wrongGuessesDoNotHoldUpTheRightPassword() = runBlocking {
        val asleep = AtomicInteger()
        val wake = CompletableDeferred<Unit>()
        val th = PasswordThrottle(sleep = { asleep.incrementAndGet(); wake.await() })
        th.check { false }                       // one failure: later checks wait
        val wrong = List(6) { async { th.check { false } } }
        val right = async { th.check { true } }
        // All of them wait the same single delay, not one after the other.
        withTimeout(5_000) { while (asleep.get() < 7) delay(5) }
        wake.complete(Unit)
        assertTrue(right.await())
        assertEquals(List(6) { false }, wrong.awaitAll())
    }

    @Test
    fun onlySoManyChecksWaitAtOnce() = runBlocking {
        val wake = CompletableDeferred<Unit>()
        val th = PasswordThrottle(sleep = { wake.await() })
        th.check { false }
        val busy = AtomicInteger()
        val tries = List(PasswordThrottle.MAX_WAITING + 5) {
            async { try { th.check { false } } catch (_: ThrottleBusy) { busy.incrementAndGet() } }
        }
        withTimeout(5_000) { while (busy.get() < 5) delay(5) }
        wake.complete(Unit)
        tries.awaitAll()
        assertEquals("only the surplus is dropped", 5, busy.get())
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
