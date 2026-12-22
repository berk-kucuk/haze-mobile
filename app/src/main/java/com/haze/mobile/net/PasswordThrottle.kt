package com.haze.mobile.net

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import java.security.SecureRandom

/** This attempt was given up unchecked to make room for another one. */
class ThrottleBusy : Exception("too many password checks waiting")

/**
 * Online-guessing brake for the session password — the Kotlin twin of
 * desktop's `_PasswordThrottle` (network/server.py), shared by the native and
 * the browser join paths so they cannot be played against each other.
 *
 * After failures every check first waits 2, 4, 8, 16, then 30 s — also the one
 * with the right password, or the speed of the answer would give it away;
 * failures older than [WINDOW_MS] are forgotten. At most [MAX_WAITING] checks
 * wait at a time, so opening many connections at once buys a guesser no more
 * than that many answers per wait.
 *
 * There is deliberately no hard lock-out, and no line to stand in: either lets
 * anyone who knows the onion address keep the real participants out by guessing
 * wrong. Nobody waits longer than one delay, and when there is no room one
 * waiting attempt, picked at random, is dropped without an answer (its client
 * simply tries again).
 */
class PasswordThrottle(
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val fails = ArrayDeque<Long>()
    private val waiting = ArrayList<CompletableDeferred<Unit>>()
    private val random = SecureRandom()

    /** True if [isCorrect] says so; every wrong answer slows the next check.
     *  Throws [ThrottleBusy] if the attempt was dropped unchecked. */
    suspend fun check(isCorrect: () -> Boolean): Boolean {
        val wait = synchronized(lock) {
            val t = now()
            while (fails.isNotEmpty() && t - fails.first() > WINDOW_MS) fails.removeFirst()
            // Judged under the lock: a burst of first guesses must not all
            // slip through before the first failure is on record.
            if (fails.isEmpty()) return judge(isCorrect)
            delayFor(fails.size)
        }
        waitFor(wait)
        return synchronized(lock) { judge(isCorrect) }
    }

    private fun judge(isCorrect: () -> Boolean): Boolean {
        if (isCorrect()) return true
        fails.addLast(now())
        return false
    }

    private suspend fun waitFor(ms: Long) = coroutineScope {
        val dropped = CompletableDeferred<Unit>()
        synchronized(lock) {
            waiting += dropped
            if (waiting.size > MAX_WAITING) waiting.removeAt(random.nextInt(waiting.size)).complete(Unit)
        }
        val sleeping = launch { sleep(ms) }
        try {
            val busy = select {
                dropped.onAwait { true }
                sleeping.onJoin { false }
            }
            if (busy) throw ThrottleBusy()
        } finally {
            sleeping.cancel()
            synchronized(lock) { waiting.remove(dropped) }
        }
    }

    companion object {
        const val WINDOW_MS = 600_000L
        const val MAX_WAITING = 8

        /** 2, 4, 8, 16, then 30 s — the same steps as desktop. */
        fun delayFor(failures: Int): Long =
            minOf(1L shl minOf(failures, 5), 30L) * 1000L
    }
}
