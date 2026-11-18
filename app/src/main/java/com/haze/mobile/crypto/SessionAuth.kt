package com.haze.mobile.crypto

import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Session-password proof for native joins (auth v2, audit H6) — the Kotlin
 * twin of desktop's crypto/session_auth.py; both must agree byte for byte.
 *
 * v1 sent SHA-256("haze-session-v1:" + password), which opened the session by
 * itself — and went to whatever address the client was given, so a lookalike
 * .onion collected a working credential. v2 answers a one-time challenge:
 *
 *   key   = PBKDF2-HMAC-SHA256(password, "haze-auth-v2:" + host onion, 200 000)
 *   proof = HMAC-SHA256(key, "haze-auth-v2|" + challenge + "|" + client public key)
 *
 * An answer given to a lookalike address is worthless at the real one, every
 * answer is single-use, and what a fake host collects costs 200 000 rounds per
 * guess offline.
 */
object SessionAuth {
    const val VERSION = 2
    const val ITERATIONS = 200_000
    private const val SALT_PREFIX = "haze-auth-v2:"
    private const val PROOF_PREFIX = "haze-auth-v2|"

    /** "<56 chars>.onion", lowercase, whatever form the address was typed in. */
    fun onionId(address: String): String {
        var a = address.trim().lowercase()
        a.indexOf("://").let { if (it >= 0) a = a.substring(it + 3) }
        for (sep in charArrayOf('/', '?', '#')) a = a.substringBefore(sep)
        a = a.substringBefore(':').removeSuffix(".onion")
        return if (a.isEmpty()) "" else "$a.onion"
    }

    /**
     * PBKDF2 written out rather than SecretKeyFactory("PBKDF2WithHmacSHA256"):
     * providers differ in how they turn the password's chars into bytes, and
     * this must match the desktop's UTF-8 exactly. One SHA-256 block = 32 bytes.
     */
    fun authKey(password: String, onion: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        mac.update((SALT_PREFIX + onionId(onion)).toByteArray(Charsets.UTF_8))
        var u = mac.doFinal(byteArrayOf(0, 0, 0, 1))
        val t = u.copyOf()
        repeat(ITERATIONS - 1) {
            u = mac.doFinal(u)
            for (i in t.indices) t[i] = (t[i].toInt() xor u[i].toInt()).toByte()
        }
        return t
    }

    fun newChallenge(): String {
        val b = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return java.util.Base64.getEncoder().encodeToString(b)
    }

    fun proof(key: ByteArray, challenge: String, clientPubB64: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        val d = mac.doFinal("$PROOF_PREFIX$challenge|$clientPubB64".toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }
    }
}
