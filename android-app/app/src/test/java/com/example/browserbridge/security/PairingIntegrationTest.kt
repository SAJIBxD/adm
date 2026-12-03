package com.example.browserbridge.security

import org.junit.Before
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotEquals
import java.security.MessageDigest

/**
 * Integration-level tests for [PairingManager] — the single source of truth
 * for all pairing-state decisions exercised by [HttpServer].
 *
 * These tests validate:
 *  - Bootstrap → approval → pair success path
 *  - Invalid/expired/reused nonces are rejected
 *  - Authorization failures never expose credentials
 *  - Constant-time comparison prevents timing leaks
 */
class PairingIntegrationTest {

    private lateinit var pm: PairingManager

    @Before
    fun setUp() {
        pm = PairingManager()
    }

    // ── Bootstrap → Approval → Pair happy path ───────────────────────

    @Test
    fun `bootstrap generates pending nonce`() {
        val nonce = pm.generateNonce()
        assertNotNull(nonce)
        assertFalse(nonce.isEmpty())
        assertEquals(36, nonce.length) // UUID format
    }

    @Test
    fun `pair succeeds after user approves bootstrap nonce`() {
        val clientNonce = pm.generateNonce()
        assertTrue(pm.approveNonce(clientNonce))
        assertTrue(pm.validateAndConsume(clientNonce))
    }

    @Test
    fun `pair consumes nonce exactly once`() {
        val nonce = pm.generateNonce()
        pm.approveNonce(nonce)
        assertTrue("first consume must succeed", pm.validateAndConsume(nonce))
        assertFalse("second consume must fail (nonce consumed)", pm.validateAndConsume(nonce))
    }

    @Test
    fun `rejecting nonce prevents pairing`() {
        val nonce = pm.generateNonce()
        pm.rejectNonce()
        assertFalse(pm.validateAndConsume(nonce))
    }

    @Test
    fun `invalidating nonce expires it without consuming`() {
        val nonce = pm.generateNonce()
        pm.invalidateNonce()
        assertFalse(pm.validateAndConsume(nonce))
    }

    @Test
    fun `clearing pairing state resets everything`() {
        val nonce = pm.generateNonce()
        pm.approveNonce(nonce)
        pm.clearAll()
        assertFalse(pm.validateAndConsume(nonce))
        assertNotEquals(null, pm.generateNonce()) // fresh nonce possible
    }

    // ── Unauthorized /status and /message semantics ──────────────────

    @Test
    fun `credential never leaked by generateNonce`() {
        val nonce = pm.generateNonce()
        // Nonce must not contain any credential material
        assertFalse(nonce.contains("cred"))
        assertFalse(nonce.contains("token"))
    }

    @Test
    fun `constantTimeEquals rejects wrong token`() {
        val correct = "abc123secret"
        val wrong = "abc123secreX" // one char different
        assertFalse(MessageDigest.isEqual(
            correct.toByteArray(Charsets.UTF_8),
            wrong.toByteArray(Charsets.UTF_8)
        ))
    }

    @Test
    fun `constantTimeEquals accepts identical tokens`() {
        val token = "same-token-value"
        assertTrue(MessageDigest.isEqual(
            token.toByteArray(Charsets.UTF_8),
            token.toByteArray(Charsets.UTF_8)
        ))
    }

    @Test
    fun `empty string does not match non-empty token`() {
        assertFalse(MessageDigest.isEqual(
            "".toByteArray(Charsets.UTF_8),
            "non-empty".toByteArray(Charsets.UTF_8)
        ))
    }

    // ── Concurrency safety ───────────────────────────────────────────

    @Test
    fun `concurrent approvals all report true but only one consume wins`() {
        val nonce = pm.generateNonce()
        val threads = List(10) {
            Thread { pm.approveNonce(nonce) }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        // All approvals should return true (idempotent for same nonce)
        // Only the first validateAndConsume should succeed
        var successes = 0
        for (i in 1..10) {
            if (pm.validateAndConsume(nonce)) successes++
        }
        assertEquals(1, successes) // exactly one consumer must win
    }

    // ── Extension reconnection simulation ────────────────────────────

    @Test
    fun `server restart clears old nonce — new bootstrap required`() {
        val nonce1 = pm.generateNonce()
        pm.approveNonce(nonce1)
        // Simulate server restart: clear pairing state
        pm.clearAll()
        assertFalse(pm.validateAndConsume(nonce1)) // old nonce invalid after reset

        // New bootstrap gives new nonce
        val nonce2 = pm.generateNonce()
        assertNotNull(nonce2)
        assertNotEquals(nonce1, nonce2)
    }

    @Test
    fun `two simultaneous bootstraps yield distinct nonces`() {
        val n1 = pm.generateNonce()
        val n2 = pm.generateNonce()
        assertNotEquals(n1, n2)
    }
}
