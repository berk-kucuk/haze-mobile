package com.haze.mobile.net

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Online-guessing brake for the session password — the Kotlin twin of
 * desktop's `_PasswordThrottle` (network/server.py), shared by the native and
 * the browser join paths so they cannot be played against each other.
 *
 * Checks run one at a time: opening many connections at once does not let a
 * guesser try passwords in parallel. After failures, each check first waits
 * 2, 4, 8, 16, then 30 s (failures older than [WINDOW_MS] are forgotten).
 * There is deliberately no hard lock-out: one that refuses everyone after N
 * failures lets anyone who knows the onion address keep the real participants
 * out for good just by guessing wrong.
 */
class PasswordThrottle(
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val gate = Mutex()
    private val fails = ArrayDeque<Long>()

    /** True if [isCorrect] says so; every wrong answer slows the next check. */
    suspend fun check(isCorrect: () -> Boolean): Boolean = gate.withLock {
        val t = now()
        while (fails.isNotEmpty() && t - fails.first() > WINDOW_MS) fails.removeFirst()
        if (fails.isNotEmpty()) sleep(delayFor(fails.size))
        if (isCorrect()) {
            true
        } else {
            fails.addLast(now())
            false
        }
    }

    companion object {
        const val WINDOW_MS = 600_000L

        /** 2, 4, 8, 16, then 30 s — the same steps as desktop. */
        fun delayFor(failures: Int): Long =
            minOf(1L shl minOf(failures, 5), 30L) * 1000L
    }
}
