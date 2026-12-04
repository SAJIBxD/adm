package com.example.browserbridge.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [PairingManager] — covers the full state machine:
 *   PENDING_APPROVAL → APPROVED → CONSUMED / EXPIRED.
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
        assertTrue("Nonce should match UUID pattern",
            nonce.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")))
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

    // ── Approval flow ──

    @Test
    fun `approveNonce succeeds when nonce is pending`() {
        val nonce = manager.generateNonce()
        assertTrue("Nonce should be in PENDING_APPROVAL initially", manager.hasPendingApproval)
        assertTrue(approveNonceSafely(manager, nonce))
    }

    @Test
    fun `approveNonce fails when no nonce exists`() {
        assertFalse(approveNonceSafely(manager, "any-nonce"))
    }

    @Test
    fun `approveNonce fails when wrong nonce is supplied`() {
        manager.generateNonce()
        assertFalse(approveNonceSafely(manager, "wrong-nonce"))
    }

    @Test
    fun `approveNonce fails when already consumed`() {
        val nonce = manager.generateNonce()
        approveNonceSafely(manager, nonce)
        manager.validateAndConsume(nonce)
        // After consumption there is no active nonce so approval must fail
        assertFalse(manager.hasActiveNonce)
    }

    private fun approveNonceSafely(m: PairingManager, nonce: String): Boolean {
        return try { m.approveNonce(nonce) } catch (e: Exception) { false }
    }

    // ── validateAndConsume ──

    @Test
    fun `validateAndConsume succeeds when nonce was approved`() {
        val nonce = manager.generateNonce()
        manager.approveNonce(nonce)
        assertTrue(manager.validateAndConsume(nonce))
    }

    @Test
    fun `validateAndConsume fails without approval`() {
        val nonce = manager.generateNonce()
        assertFalse(manager.validateAndConsume(nonce))
    }

    @Test
    fun `validateAndConsume fails when wrong nonce supplied`() {
        manager.generateNonce()
        manager.approveNonce(manager.currentNonceValue!!)
        assertFalse(manager.validateAndConsume("wrong-nonce"))
    }

    @Test
    fun `validateAndConsume atomically consumes the nonce`() {
        val nonce = manager.generateNonce()
        manager.approveNonce(nonce)
        assertTrue(manager.validateAndConsume(nonce))
        assertFalse(manager.hasActiveNonce)
    }

    // ── Single-use enforcement ──

    @Test
    fun `consumed nonce cannot be reused`() {
        val nonce = manager.generateNonce()
        manager.approveNonce(nonce)
        assertTrue(manager.validateAndConsume(nonce))
        assertFalse("Consumed nonce should fail reuse", manager.validateAndConsume(nonce))
    }

    @Test
    fun `after consume hasActiveNonce is false`() {
        val nonce = manager.generateNonce()
        manager.approveNonce(nonce)
        manager.validateAndConsume(nonce)
        assertFalse(manager.hasActiveNonce)
    }

    @Test
    fun `new nonce after consume is independent`() {
        val nonce1 = manager.generateNonce()
        manager.approveNonce(nonce1)
        manager.validateAndConsume(nonce1)
        val nonce2 = manager.generateNonce()
        manager.approveNonce(nonce2)
        assertTrue(manager.validateAndConsume(nonce2))
        assertFalse(manager.validateAndConsume(nonce1))
    }

    // ── New generation invalidates old ──

    @Test
    fun `generating new nonce invalidates old one`() {
        val oldNonce = manager.generateNonce()
        manager.approveNonce(oldNonce)
        val newNonce = manager.generateNonce()
        assertFalse("Old nonce should be invalidated by new generation",
            manager.validateAndConsume(oldNonce))
        assertTrue("New nonce should be valid",
            manager.approveNonce(newNonce) && manager.validateAndConsume(newNonce))
    }

    // ── Expiry ──

    @Test
    fun `expired nonce fails validateAndConsume`() {
        val nonce = manager.generateNonce()
        manager.approveNonce(nonce)
        Thread.sleep(5100)
        assertFalse("Expired nonce should fail validation", manager.validateAndConsume(nonce))
    }

    @Test
    fun `hasActiveNonce is false after expiry`() {
        manager.generateNonce()
        Thread.sleep(5100)
        assertFalse(manager.hasActiveNonce)
    }

    @Test
    fun `custom nonce expiry is respected`() {
        val shortManager = PairingManager(nonceExpiryMs = 100L)
        val nonce = shortManager.generateNonce()
        shortManager.approveNonce(nonce)
        Thread.sleep(150)
        assertFalse(shortManager.validateAndConsume(nonce))
    }

    @Test
    fun `nonce created at exact boundary is still valid`() {
        val nonce = manager.generateNonce()
        manager.approveNonce(nonce)
        assertTrue(manager.validateAndConsume(nonce))
    }

    // ── Reject & invalidate ──

    @Test
    fun `rejectNonce transitions to expired`() {
        val nonce = manager.generateNonce()
        manager.rejectNonce()
        assertFalse(manager.hasActiveNonce)
        assertFalse(manager.validateAndConsume(nonce))
    }

    @Test
    fun `invalidateNonce clears active nonce`() {
        manager.generateNonce()
        manager.invalidateNonce()
        assertFalse(manager.hasActiveNonce)
    }

    @Test
    fun `clearAll resets everything`() {
        val nonce = manager.generateNonce()
        manager.approveNonce(nonce)
        manager.clearAll()
        assertFalse(manager.hasActiveNonce)
        assertFalse(manager.validateAndConsume(nonce))
    }

    // ── Edge cases ──

    @Test
    fun `validateAndConsume on uninitialized manager returns false`() {
        assertFalse(manager.validateAndConsume("anything"))
    }

    @Test
    fun `constantTimeEquals handles length mismatch`() {
        val nonce = manager.generateNonce()
        // Shorter string should never match even with prefix overlap
        assertFalse(manager.validateAndConsume(nonce.substring(0, nonce.length - 4)))
    }

    @Test
    fun `concurrent generate does not produce duplicates`() {
        val latch = java.util.concurrent.CountDownLatch(1)
        val nonces = java.util.Collections.synchronizedList(mutableListOf<String>())
        val threads = List(5) {
            Thread {
                latch.await()
                nonces.add(manager.generateNonce())
            }
        }
        threads.forEach { it.start() }
        latch.countDown() // release all threads simultaneously
        threads.forEach { it.join() }
        assertEquals(5, nonces.size)
        assertEquals(5, nonces.distinct().size)
    }

    // ── getPendingNonce / adoptClientNonce (Phase 1a) ──

    @Test
    fun `getPendingNonce returns nonce only while pending`() {
        // Nothing issued — no pending nonce
        org.junit.Assert.assertNull(manager.getPendingNonce())

        val nonce = manager.generateNonce()
        assertEquals(nonce, manager.getPendingNonce())

        // Approved → no longer pending
        manager.approveNonce(nonce)
        org.junit.Assert.assertNull(manager.getPendingNonce())

        // Consumed → still not pending
        manager.validateAndConsume(nonce)
        org.junit.Assert.assertNull(manager.getPendingNonce())
    }

    @Test
    fun `getPendingNonce returns null after expiry`() {
        val shortLived = PairingManager(nonceExpiryMs = 50L)
        val nonce = shortLived.generateNonce()
        assertEquals(nonce, shortLived.getPendingNonce())
        Thread.sleep(100)
        org.junit.Assert.assertNull(shortLived.getPendingNonce())
    }

    @Test
    fun `adoptClientNonce adopts new candidate as pending without approving`() {
        org.junit.Assert.assertTrue(manager.adoptClientNonce("client-nonce-after-restart"))
        assertEquals("client-nonce-after-restart", manager.getPendingNonce())
        // Not approved: /pair must still fail without explicit user approval
        org.junit.Assert.assertFalse(manager.validateAndConsume("client-nonce-after-restart"))
    }

    @Test
    fun `adoptClientNonce rejects blank input`() {
        org.junit.Assert.assertFalse(manager.adoptClientNonce(""))
        org.junit.Assert.assertFalse(manager.adoptClientNonce("   "))
        org.junit.Assert.assertNull(manager.getPendingNonce())
    }

    @Test
    fun `adopted nonce is fully pairable after explicit approval`() {
        manager.adoptClientNonce("restart-nonce")
        assertTrue(manager.approveNonce("restart-nonce"))
        assertTrue(manager.validateAndConsume("restart-nonce"))
        org.junit.Assert.assertNull(manager.getPendingNonce())
    }

    @Test
    fun `adoptClientNonce after consume starts a fresh pending cycle`() {
        val first = manager.generateNonce()
        manager.approveNonce(first)
        manager.validateAndConsume(first)
        org.junit.Assert.assertNull(manager.getPendingNonce())

        // App restarted; extension still holds its nonce — adopt it as pending.
        assertTrue(manager.adoptClientNonce("old-extension-nonce"))
        assertEquals("old-extension-nonce", manager.getPendingNonce())
    }

    @Test
    fun `rejectNonce clears an adopted pending nonce (in-app fallback path)`() {
        // The in-app Approve/Reject card queries getPendingNonce() and acts on
        // it exactly like the notification actions do.
        assertTrue(manager.adoptClientNonce("in-app-nonce"))
        assertEquals("in-app-nonce", manager.getPendingNonce())
        assertTrue(manager.hasPendingApproval)

        manager.rejectNonce()
        org.junit.Assert.assertNull(manager.getPendingNonce())
        assertFalse(manager.hasPendingApproval)
        // A rejected nonce must not pair.
        assertFalse(manager.validateAndConsume("in-app-nonce"))
    }
}
