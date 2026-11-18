package com.haze.mobile.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Auth v2 must match desktop's crypto/session_auth.py byte for byte (H6). */
class SessionAuthTest {

    @Test
    fun sameProofAsDesktop() {
        // tests/test_session_auth.py OnionIdTests.test_known_vector
        val key = SessionAuth.authKey("pw", "x".repeat(56))
        assertEquals(
            "9b8fd1426b4fa54a4dfedc2e7d524ed5d5bf5c3929b795501b487f9545a91efc",
            SessionAuth.proof(key, "Tk9OQ0U=", "UFVC"),
        )
    }

    @Test
    fun addressTypedAnyWay() {
        val base = "a".repeat(56) + ".onion"
        for (v in listOf("a".repeat(56), base, base.uppercase(), "http://$base/", "$base:5222",
                         "  https://$base/x?y#z ")) {
            assertEquals(v, base, SessionAuth.onionId(v))
        }
        assertEquals("", SessionAuth.onionId(""))
    }

    @Test
    fun keyIsBoundToTheAddress() {
        val real = SessionAuth.authKey("pw", "a".repeat(56))
        val fake = SessionAuth.authKey("pw", "a".repeat(55) + "b")
        assertFalse(real.contentEquals(fake))
    }

    @Test
    fun challengesAreFresh() {
        assertFalse(SessionAuth.newChallenge() == SessionAuth.newChallenge())
    }
}
