package com.haze.mobile.net

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** One recipient's queue — desktop's OutboxTests. */
class OutboxTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After fun tearDown() = scope.cancel()

    @Test
    fun aRecipientThatStopsReadingIsBounded() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val sent = CopyOnWriteArrayList<String>()
        val dead = CompletableDeferred<Unit>()
        val chunk = "A".repeat(Protocol.MAX_CHUNK_B64)
        val box = Outbox(scope, maxFileBacklog = 5 * chunk.length, onDead = { dead.complete(Unit) }) {
            gate.await(); sent += it.type
        }
        box.put(Protocol.fileStart("n", "f", "x", "m", 1, 50))
        repeat(50) { box.put(Protocol.fileChunk("n", "f", it, chunk)) }
        box.put(Protocol.fileEnd("n", "f"))
        assertTrue("${box.fileBacklog}", box.fileBacklog < 6 * chunk.length)
        repeat(5_000) { box.put(Protocol.typing("n", true)) }
        box.put(Protocol.chat("n", "hi", "m"))
        assertTrue("${box.controlBacklog}", box.controlBacklog < 200_000)
        gate.complete(Unit)
        box.finish(5_000)
        assertTrue("a chat was held up by file data", "chat" in sent)
        assertTrue(!dead.isCompleted)
        assertEquals(0, box.controlBacklog)
    }

    @Test
    fun controlOverflowDisconnects() = runBlocking {
        val dead = CompletableDeferred<Unit>()
        val box = Outbox(scope, onDead = { dead.complete(Unit) }) { awaitCancellation() }
        repeat(400) { box.put(Protocol.chat("n", "x".repeat(32_000), "m")) }
        withTimeout(2_000) { dead.await() }
        assertTrue(box.controlBacklog < Outbox.MAX_CONTROL_BACKLOG + 40_000)
    }

    @Test
    fun anOversizedFrameIsSkippedNotFatal() = runBlocking {
        val sent = CopyOnWriteArrayList<String>()
        val dead = CompletableDeferred<Unit>()
        val box = Outbox(scope, onDead = { dead.complete(Unit) }) {
            if (it.str("content") == "big") throw FrameTooLarge()
            sent += it.str("content")
        }
        box.put(Protocol.chat("n", "big", "1"))
        box.put(Protocol.chat("n", "after", "2"))
        box.finish(5_000)
        assertEquals(listOf("after"), sent)
        assertTrue(!dead.isCompleted)
    }
}
