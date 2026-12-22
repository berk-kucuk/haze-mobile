package com.haze.mobile.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * One recipient's outgoing frames: ordered, bounded, sent by one coroutine —
 * the Kotlin twin of desktop's `network/outbox.py`.
 *
 * Putting never waits, so a guest who stops reading holds up neither the
 * others nor its own kick, and chat/control frames jump ahead of file chunks
 * still waiting. What piles up is bounded: file frames past the budget are
 * dropped for that recipient only (its copy of the transfer fails); one that
 * does not even take control frames is gone, and is disconnected.
 *
 * The file budget is smaller than desktop's, a phone's heap being what it is;
 * [ChatServer] slows the sender of a file down before it is reached.
 *
 * @param onDead runs once, if sending failed or the recipient stopped reading.
 */
internal class Outbox(
    private val scope: CoroutineScope,
    private val maxFileBacklog: Int = MAX_FILE_BACKLOG,
    private val onDead: suspend () -> Unit,
    private val send: suspend (JsonObject) -> Unit,
) {
    /** [payload] null: a marker that completes [reached] when it is its turn. */
    private class Item(val payload: JsonObject?, val size: Int = 0, val reached: CompletableDeferred<Unit>? = null)

    private val lock = Any()
    private val control = ArrayDeque<Item>()
    private val files = ArrayDeque<Item>()
    private val skipped = HashSet<String>()      // file_ids given up on here
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var closed = false

    @Volatile var fileBacklog = 0
        private set
    @Volatile var controlBacklog = 0
        private set

    /** Files are no longer held back for this one ([ChatServer.pace]). */
    @Volatile var stalled = false

    private val job = scope.launch { run() }

    fun put(payload: JsonObject) {
        val size = sizeOf(payload)
        val kind = payload.text("type")
        synchronized(lock) {
            if (closed) return
            if (kind in FILE_TYPES) {
                val id = payload.text("file_id")
                if (id in skipped) {
                    if (kind != "file_end") return
                    skipped -= id                 // the end lets the receiver give up
                } else if (kind == "file_chunk" && fileBacklog + size > maxFileBacklog) {
                    skipped += id
                    return
                }
                fileBacklog += size
                files += Item(payload, size)
            } else {
                // Typing notices are worthless once late: never let them pile up.
                if (kind == "typing" && controlBacklog > MAX_TYPING_BACKLOG) return
                controlBacklog += size
                control += Item(payload, size)
                if (controlBacklog > MAX_CONTROL_BACKLOG) {
                    die()
                    return
                }
            }
        }
        wake.trySend(Unit)
    }

    /** Send the control frames queued so far, then stop. */
    suspend fun finish(timeoutMs: Long) {
        val reached = CompletableDeferred<Unit>()
        synchronized(lock) {
            if (closed) return
            control += Item(null, reached = reached)
        }
        wake.trySend(Unit)
        withTimeoutOrNull(timeoutMs) { reached.await() }
        close()
    }

    fun close() {
        synchronized(lock) { shut() }
    }

    /** Call with [lock] held. */
    private fun shut() {
        closed = true
        (control + files).forEach { it.reached?.complete(Unit) }
        control.clear()
        files.clear()
        job.cancel()
    }

    /** Call with [lock] held. */
    private fun die() {
        if (closed) return
        shut()
        // Not in [job], which has just been cancelled.
        scope.launch { onDead() }
    }

    private suspend fun run() {
        while (true) {
            val (item, isFile) = synchronized(lock) {
                val c = control.removeFirstOrNull()
                if (c != null) c to false else files.removeFirstOrNull() to true
            }
            if (item == null) {
                wake.receive()
                continue
            }
            if (item.payload == null) {
                item.reached?.complete(Unit)
                continue
            }
            try {
                send(item.payload)
            } catch (e: CancellationException) {
                // Our own cancellation, or the recipient's connection was.
                synchronized(lock) { die() }
                throw e
            } catch (_: FrameTooLarge) {
                // The frame's fault, not the recipient's: skip the frame.
            } catch (_: Exception) {
                synchronized(lock) { die() }
                return
            } finally {
                synchronized(lock) {
                    if (isFile) fileBacklog -= item.size else controlBacklog -= item.size
                }
            }
        }
    }

    companion object {
        private val FILE_TYPES = setOf("file_start", "file_chunk", "file_end")
        const val MAX_FILE_BACKLOG = 32 * 1024 * 1024
        const val MAX_CONTROL_BACKLOG = 8 * 1024 * 1024
        const val MAX_TYPING_BACKLOG = 64 * 1024

        /** Roughly what a frame costs to hold; exact counting is not needed. */
        private fun sizeOf(payload: JsonObject): Int = 200 + payload.values.sumOf {
            when (it) {
                is JsonPrimitive -> it.content.length
                is JsonArray -> it.size * Protocol.MAX_NICK_CHARS
                else -> 0
            }
        }
    }
}
