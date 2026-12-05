package de.alaze.haextendedalarmclock.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WebAuthManagerTest {

    @Test
    fun hashAndVerifyPasswordUsesUniqueSalt() {
        val auth = WebAuthManager()
        val rec1 = auth.hashPassword("geheim123")
        val rec2 = auth.hashPassword("geheim123")

        assertNotEquals(rec1.saltHex, rec2.saltHex)
        assertNotEquals(rec1.hashHex, rec2.hashHex)
        assertTrue(auth.verifyPassword("geheim123", rec1.hashHex, rec1.saltHex))
        assertFalse(auth.verifyPassword("falsch123", rec1.hashHex, rec1.saltHex))
    }

    @Test
    fun bearerSessionsAndInvalidationWork() {
        var now = 1_000_000L
        val auth = WebAuthManager { now }
        val token = auth.createSession()

        assertTrue(auth.validateBearerToken("Bearer $token"))
        assertFalse(auth.validateBearerToken("Bearer ${"0".repeat(64)}"))
        assertFalse(auth.validateBearerToken(null))

        auth.revokeBearerToken("Bearer $token")
        assertFalse(auth.validateBearerToken("Bearer $token"))

        val t2 = auth.createSession()
        assertTrue(auth.validateBearerToken("Bearer $t2"))
        auth.invalidateAllSessions()
        assertFalse(auth.validateBearerToken("Bearer $t2"))
    }

    @Test
    fun rateLimitLocksOutAfterFiveFailedAttempts() {
        var now = 10_000L
        val auth = WebAuthManager { now }
        val ip = "192.168.42.99"

        repeat(4) {
            auth.recordLoginFailure(ip)
            assertEquals(0L, auth.checkRateLimitRemainingSec(ip))
        }
        auth.recordLoginFailure(ip)
        assertTrue(auth.checkRateLimitRemainingSec(ip) in 29L..30L)

        // After 31 seconds cooldown expires
        now += 31_000L
        assertEquals(0L, auth.checkRateLimitRemainingSec(ip))
    }
}
