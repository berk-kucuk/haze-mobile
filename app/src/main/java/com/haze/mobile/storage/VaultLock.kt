package com.haze.mobile.storage

import java.security.MessageDigest
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Vault app-lock + duress (decoy) password — the Kotlin twin of Haze's
 * `storage/vault.py` make_lock_hash/make_decoy_hash/check_lock/check_decoy.
 *
 * This is separate from [VaultStore]'s per-session encryption password: it
 * gates whether the vault's session *list* can be viewed at all. An optional
 * second "duress" password can be set that instead shows an empty vault and
 * destroys the real saved sessions — for use if someone forces you to open it.
 *
 * Hashes are scrypt (memory-hard) with a random salt of their own, stored in
 * the hash: "scrypt2$<salt hex>$<hash hex>", the same format and parameters as
 * desktop. Older builds used fixed salts — identical on every installation,
 * so one precomputed table attacked every user's lock at once (audit H8).
 * Those hashes ("scrypt$<hex>", and bare PBKDF2 hex before that) still verify;
 * [isLegacyHash] tells the caller to store an upgraded one once the password
 * has been entered.
 */
object VaultLock {
    private const val PBKDF2_ITERATIONS = 200_000
    private const val KEY_BITS = 256

    /** Matches vault.py's _SCRYPT_N / _SCRYPT_R / _SCRYPT_P. */
    private const val SCRYPT_N = 1 shl 15
    private const val SCRYPT_R = 8
    private const val SCRYPT_P = 1

    private const val SALTED_PREFIX = "scrypt2$"
    private const val SCRYPT_PREFIX = "scrypt$"

    private val LOCK_SALT = "haze_vault_lock_v1".toByteArray(Charsets.UTF_8)
    private val DECOY_SALT = "haze_vault_decoy_v1".toByteArray(Charsets.UTF_8)

    fun makeLockHash(password: String): String = saltedHash(password, LOCK_SALT)
    fun makeDecoyHash(password: String): String = saltedHash(password, DECOY_SALT)

    /** The role's fixed salt goes in front of the random one, so a lock hash
     *  can never pass as a decoy hash or the other way round. */
    private fun saltedHash(password: String, role: ByteArray): String {
        val salt = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        return SALTED_PREFIX + salt.hex() + "$" + scrypt(password, role + salt).hex()
    }

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

    /** True if no lock is set OR the password matches the lock hash. */
    fun checkLock(password: String, storedHash: String): Boolean {
        if (storedHash.isEmpty()) return true
        return matches(password, storedHash, LOCK_SALT)
    }

    /** True if the password matches the duress/decoy hash. */
    fun checkDecoy(password: String, storedHash: String): Boolean {
        if (storedHash.isEmpty()) return false
        return matches(password, storedHash, DECOY_SALT)
    }

    /** True for a hash in one of the fixed-salt schemes. */
    fun isLegacyHash(storedHash: String): Boolean =
        storedHash.isNotEmpty() && !storedHash.startsWith(SALTED_PREFIX)

    /** [salt] is the role's fixed salt: the whole salt of the legacy schemes,
     *  the prefix of a current hash's own random one. */
    private fun matches(password: String, storedHash: String, salt: ByteArray): Boolean {
        if (storedHash.startsWith(SALTED_PREFIX)) {
            val parts = storedHash.removePrefix(SALTED_PREFIX).split("$", limit = 2)
            if (parts.size != 2 || parts[0].isEmpty() || parts[0].length % 2 != 0) return false
            val ownSalt = runCatching {
                ByteArray(parts[0].length / 2) { parts[0].substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            }.getOrNull() ?: return false
            return MessageDigest.isEqual(
                scrypt(password, salt + ownSalt).hex().toByteArray(Charsets.UTF_8),
                parts[1].toByteArray(Charsets.UTF_8),
            )
        }
        val computed = if (storedHash.startsWith(SCRYPT_PREFIX)) {
            scryptHex(password, salt)
        } else {
            pbkdf2Hex(password, salt)
        }
        // MessageDigest.isEqual is the platform's constant-time comparison.
        // Kotlin's `==` on strings stops at the first differing character, and
        // that timing difference leaks the stored digest one character at a time.
        return MessageDigest.isEqual(
            computed.toByteArray(Charsets.UTF_8),
            storedHash.toByteArray(Charsets.UTF_8),
        )
    }

    private fun scrypt(password: String, salt: ByteArray): ByteArray =
        org.bouncycastle.crypto.generators.SCrypt.generate(
            password.toByteArray(Charsets.UTF_8), salt, SCRYPT_N, SCRYPT_R, SCRYPT_P, 32,
        )

    private fun scryptHex(password: String, salt: ByteArray): String =
        SCRYPT_PREFIX + scrypt(password, salt).hex()

    private fun pbkdf2Hex(password: String, salt: ByteArray): String {
        val spec = PBEKeySpec(password.toCharArray(), salt, PBKDF2_ITERATIONS, KEY_BITS)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val bytes = factory.generateSecret(spec).encoded
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
