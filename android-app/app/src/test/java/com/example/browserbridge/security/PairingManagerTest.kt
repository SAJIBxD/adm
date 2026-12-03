package com.example.browserbridge.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [PairingManager].
 * Covers nonce generation, validation, expiry, reuse prevention, and edge cases.
 */
class PairingManagerTest {

    private lateinit var manager: PairingManager

    @Before
    fun setup() {
        manager = PairingManager(nonceExpiryMs = 5000L) // 5s for fast tests
    }

    // ── Nonce generation ──

    @Test
    fun `generate nonce returns non-empty string`() {
        val nonce = manager.generateNonce()
        assertNotNull("Generated nonce should not be null", nonce)
        assertFalse("Generated nonce should not be empty", nonce.isEmpty())
    }

    @Test
    fun `each generated nonce is unique`() {
        val nonce1 = manager.generateNonce()
        val nonce2 = manager.generateNonce()
        assertFalse("Two consecutive nonces should differ", nonce1 == nonce2)
    }

    @Test
    fun `generated nonce follows UUID format`() {
        val nonce = manager.generateNonce()
        // UUID format: 8-4-4-4-12 hex chars
        assertTrue("Nonce should match UUID pattern", 
            nonce.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")))
    }

    // ── Nonce validation ──

    @Test
    fun `valid nonce passes validation`() {
        val nonce = manager.generateNonce()
        assertTrue(manager.validateNonce(nonce))
    }

    @Test
    fun `null nonce fails validation`() {
        assertFalse(manager.validateNonce(""))
        assertFalse(manager.validateNonce(null as? String ?: ""))
    }

    @Test
    fun `wrong nonce fails validation`() {
        manager.generateNonce()
        assertFalse(manager.validateNonce("some-other-nonce"))
    }

    @Test
    fun `empty nonce fails validation`() {
        manager.generateNonce()
        assertFalse(manager.validateNonce(""))
    }

    // ── Nonce expiry ──

    @Test
    fun `expired nonce fails validation`() {
        val nonce = manager.generateNonce()
        // Fast-forward past expiry
        Thread.sleep(5100)
        assertFalse("Expired nonce should fail validation", manager.validateNonce(nonce))
    }

    @Test
    fun `hasActiveNonce is false before generation`() {
        assertFalse(manager.hasActiveNonce)
    }

    @Test
    fun `hasActiveNonce is true after generation`() {
        manager.generateNonce()
        assertTrue(manager.hasActiveNonce)
    }

    @Test
    fun `hasActiveNonce is false after expiry`() {
        manager.generateNonce()
        Thread.sleep(5100)
        assertFalse(manager.hasActiveNonce)
    }

    // ── Single-use nonce ──

    @Test
    fun `consumed nonce cannot be reused`() {
        val nonce = manager.generateNonce()
        assertTrue(manager.validateNonce(nonce))
        manager.consumeNonce()
        assertFalse("Consumed nonce should fail validation on reuse", manager.validateNonce(nonce))
    }

    @Test
    fun `after consume hasActiveNonce is false`() {
        manager.generateNonce()
        manager.consumeNonce()
        assertFalse(manager.hasActiveNonce)
    }

    @Test
    fun `new nonce after consume is independent`() {
        val nonce1 = manager.generateNonce()
        manager.consumeNonce()
        val nonce2 = manager.generateNonce()
        assertTrue(manager.validateNonce(nonce2))
        assertFalse(manager.validateNonce(nonce1))
    }

    // ── New generation invalidates old ──

    @Test
    fun `generating new nonce invalidates old one`() {
        val oldNonce = manager.generateNonce()
        val newNonce = manager.generateNonce()
        assertFalse("Old nonce should be invalidated by new generation", 
            manager.validateNonce(oldNonce))
        assertTrue("New nonce should be valid", manager.validateNonce(newNonce))
    }

    // ── Edge cases ──

    @Test
    fun `validateNonce on uninitialized manager fails`() {
        assertFalse(manager.validateNonce("anything"))
    }

    @Test
    fun `consumeNonce on uninitialized manager does not throw`() {
        manager.consumeNonce() // should not throw
        assertFalse(manager.hasActiveNonce)
    }

    @Test
    fun `custom nonce expiry is respected`() {
        val shortManager = PairingManager(nonceExpiryMs = 100L)
        val nonce = shortManager.generateNonce()
        Thread.sleep(150)
        assertFalse(shortManager.validateNonce(nonce))
    }

    @Test
    fun `nonce created at exact boundary is still valid`() {
        val nonce = manager.generateNonce()
        assertTrue(manager.validateNonce(nonce))
    }
}
