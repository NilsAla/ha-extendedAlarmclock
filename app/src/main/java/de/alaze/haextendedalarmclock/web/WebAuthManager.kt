package de.alaze.haextendedalarmclock.web

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Pure Kotlin authentication and session manager for the local LAN Web-UI.
 * Uses PBKDF2WithHmacSHA256 with random 16-byte salts, constant-time comparisons,
 * in-memory Bearer session tokens, and per-IP failed-login rate limiting.
 */
class WebAuthManager(
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() }
) {

    data class PasswordRecord(val hashHex: String, val saltHex: String)

    private data class SessionEntry(val tokenBytes: ByteArray, var expiresAtMs: Long)

    private data class FailureBucket(var failedCount: Int, var lockedUntilMs: Long)

    private val secureRandom = SecureRandom()
    private val sessions = ConcurrentHashMap<String, SessionEntry>()
    private val failuresByIp = ConcurrentHashMap<String, FailureBucket>()

    fun hashPassword(password: String): PasswordRecord {
        require(password.length >= MIN_PASSWORD_LENGTH) {
            "Passwort muss mindestens $MIN_PASSWORD_LENGTH Zeichen lang sein"
        }
        val salt = ByteArray(SALT_BYTES).also { secureRandom.nextBytes(it) }
        val hash = pbkdf2(password.toCharArray(), salt)
        return PasswordRecord(hashHex = hash.toHex(), saltHex = salt.toHex())
    }

    fun verifyPassword(password: String, expectedHashHex: String, saltHex: String): Boolean {
        if (expectedHashHex.isBlank() || saltHex.isBlank()) return false
        val salt = hexToBytes(saltHex) ?: return false
        val expected = hexToBytes(expectedHashHex) ?: return false
        val actual = pbkdf2(password.toCharArray(), salt)
        return MessageDigest.isEqual(actual, expected)
    }

    fun checkRateLimitRemainingSec(remoteIp: String): Long {
        val bucket = failuresByIp[remoteIp] ?: return 0L
        val now = nowMsProvider()
        if (bucket.lockedUntilMs <= now) return 0L
        return ((bucket.lockedUntilMs - now) + 999L) / 1000L
    }

    fun recordLoginFailure(remoteIp: String) {
        val now = nowMsProvider()
        failuresByIp.compute(remoteIp) { _, existing ->
            val bucket = if (existing == null || (existing.lockedUntilMs in 1..now)) {
                FailureBucket(0, 0L)
            } else {
                existing
            }
            bucket.failedCount += 1
            if (bucket.failedCount >= MAX_FAILED_ATTEMPTS) {
                bucket.lockedUntilMs = now + LOCKOUT_MS
                bucket.failedCount = 0
            }
            bucket
        }
    }

    fun clearLoginFailures(remoteIp: String) {
        failuresByIp.remove(remoteIp)
    }

    fun createSession(): String {
        pruneExpiredSessions()
        val tokenBytes = ByteArray(TOKEN_BYTES).also { secureRandom.nextBytes(it) }
        val token = tokenBytes.toHex()
        sessions[token] = SessionEntry(tokenBytes, nowMsProvider() + SESSION_TTL_MS)
        return token
    }

    fun validateBearerToken(authHeader: String?): Boolean {
        if (authHeader.isNullOrBlank()) return false
        val prefix = "Bearer "
        if (!authHeader.startsWith(prefix, ignoreCase = true)) return false
        val token = authHeader.substring(prefix.length).trim()
        if (token.length != TOKEN_BYTES * 2) return false

        val candidateBytes = hexToBytes(token) ?: return false
        val now = nowMsProvider()
        val entry = sessions[token] ?: return false
        if (entry.expiresAtMs <= now) {
            sessions.remove(token)
            return false
        }
        if (!MessageDigest.isEqual(entry.tokenBytes, candidateBytes)) {
            return false
        }
        entry.expiresAtMs = now + SESSION_TTL_MS
        return true
    }

    fun revokeBearerToken(authHeader: String?) {
        if (authHeader.isNullOrBlank()) return
        val prefix = "Bearer "
        if (!authHeader.startsWith(prefix, ignoreCase = true)) return
        val token = authHeader.substring(prefix.length).trim()
        sessions.remove(token)
    }

    fun invalidateAllSessions() {
        sessions.clear()
    }

    private fun pruneExpiredSessions() {
        val now = nowMsProvider()
        val it = sessions.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value.expiresAtMs <= now) {
                it.remove()
            }
        }
    }

    private fun pbkdf2(password: CharArray, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(password, salt, PBKDF2_ITERATIONS, HASH_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    companion object {
        const val MIN_PASSWORD_LENGTH = 4
        private const val PBKDF2_ITERATIONS = 120_000
        private const val HASH_BITS = 256
        private const val SALT_BYTES = 16
        private const val TOKEN_BYTES = 32
        private const val SESSION_TTL_MS = 24L * 60L * 60L * 1000L
        private const val MAX_FAILED_ATTEMPTS = 5
        private const val LOCKOUT_MS = 30_000L

        private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

        private fun hexToBytes(hex: String): ByteArray? {
            if (hex.length % 2 != 0) return null
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                val hi = Character.digit(hex[i * 2], 16)
                val lo = Character.digit(hex[i * 2 + 1], 16)
                if (hi < 0 || lo < 0) return null
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }
    }
}
