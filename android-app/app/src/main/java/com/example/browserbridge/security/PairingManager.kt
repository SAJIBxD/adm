package com.example.browserbridge.security

import java.security.MessageDigest
import java.util.UUID

/**
 * Manages pairing nonces for secure browser-extension authentication.
 * Pure Kotlin implementation with no Android dependencies for testability.
 *
 * Features:
 * - Generates cryptographically random nonces (UUID v4)
 * - Tracks nonce state through an explicit finite-state machine:
 *   PENDING_APPROVAL → APPROVED → CONSUMED or EXPIRED
 * - Requires explicit [approveNonce] before a nonce can be exchanged for credentials
 * - Supports single-use nonces (consumed after successful pair)
 * - Thread-safe under concurrent HTTP requests via @Synchronized state transitions
 * - Constant-time token comparisons to prevent timing side-channel attacks
 */
class PairingManager(private val nonceExpiryMs: Long = 5 * 60 * 1000L) {

    /**
     * Possible states for a nonce in its lifecycle.
     */
    enum class NonceState {
        /** Generated but not yet approved — cannot be paired until user/approval confirms. */
        PENDING_APPROVAL,
        /** Approved by user/app — ready for one successful consume. */
        APPROVED,
        /** Successfully consumed and exchanged for a credential. */
        CONSUMED,
        /** Expired past the validity window without being consumed. */
        EXPIRED
    }

    /** The current active nonce value, null if none is issued. */
    private var currentNonce: String? = null

    /** Timestamp when the current nonce was created. */
    private var nonceCreatedAt: Long = 0L

    /** Current state of the nonce. */
    private var nonceState: NonceState = NonceState.EXPIRED

    /** Indicates whether a valid nonce has been issued but not yet consumed. */
    val hasActiveNonce: Boolean get() = currentNonce != null && !isNonceExpired()

    /** Indicates whether a pending approval exists requiring user action. */
    val hasPendingApproval: Boolean get() = nonceState == NonceState.PENDING_APPROVAL

    /** The currently active nonce, or null if none issued. */
    val currentNonceValue: String? get() = currentNonce

    /**
     * Generates a fresh pairing nonce and records its creation time.
     * Any previous uncached nonce is invalidated regardless of state.
     *
     * @return the newly generated nonce string (UUID v4 format)
     */
    @Synchronized
    fun generateNonce(): String {
        currentNonce = UUID.randomUUID().toString()
        nonceCreatedAt = System.currentTimeMillis()
        nonceState = NonceState.PENDING_APPROVAL
        return currentNonce!!
    }

    /**
     * Approves the current pending nonce so it can be exchanged for credentials.
     * This is the OS/user-level gate that prevents silent pairing from untrusted apps.
     *
     * @return true if the nonce was in PENDING_APPROVAL state and is now APPROVED
     */
    @Synchronized
    fun approveNonce(nonce: String): Boolean {
        if (nonceState != NonceState.PENDING_APPROVAL) return false
        if (!constantTimeEquals(currentNonce, nonce)) return false
        if (isNonceExpired()) {
            nonceState = NonceState.EXPIRED
            return false
        }
        nonceState = NonceState.APPROVED
        return true
    }

    /**
     * The nonce currently awaiting user approval, or null if there is none
     * (no nonce issued, already approved/consumed, or expired).
     *
     * Expiry is checked lazily here — same pattern as [approveNonce] and
     * [validateAndConsume] — so an expired nonce is transitioned to EXPIRED
     * and stops presenting as pending (no approval notification for a nonce
     * the user can no longer approve).
     */
    @Synchronized
    fun getPendingNonce(): String? {
        if (nonceState != NonceState.PENDING_APPROVAL) return null
        if (isNonceExpired()) {
            nonceState = NonceState.EXPIRED
            return null
        }
        return currentNonce
    }

    /**
     * Accepts a client-presented nonce as the new pairing candidate when no nonce is
     * currently pending. Called by /pair/init when the client's nonce does not match the
     * pending one (e.g. after an app restart, where the client kept its old nonce).
     *
     * The adopted nonce enters PENDING_APPROVAL — it still requires explicit user approval
     * before /pair succeeds. It is never auto-approved by this call.
     *
     * @return true if the client nonce was adopted as the new pending nonce
     */
    @Synchronized
    fun adoptClientNonce(clientNonce: String): Boolean {
        if (clientNonce.isBlank()) return false
        currentNonce = clientNonce
        nonceCreatedAt = System.currentTimeMillis()
        nonceState = NonceState.PENDING_APPROVAL
        return true
    }

    /**
     * Rejects the current pending nonce, transitioning it to EXPIRED.
     */
    @Synchronized
    fun rejectNonce() {
        nonceState = NonceState.EXPIRED
        currentNonce = null
        nonceCreatedAt = 0L
    }

    /**
     * Validates and atomically consumes the nonce.
     *
     * Returns true only if:
     * - A nonce is currently issued
     * - The provided nonce matches the stored value (constant-time comparison)
     * - The nonce has not expired
     * - The nonce is in APPROVED state (user explicitly approved pairing)
     *
     * On success, transitions to CONSUMED so the nonce cannot be reused.
     *
     * @param clientNonce the nonce value sent by the extension client
     * @return true if valid and consumed successfully
     */
    @Synchronized
    fun validateAndConsume(clientNonce: String): Boolean {
        if (currentNonce == null) return false
        if (!constantTimeEquals(currentNonce, clientNonce)) return false
        if (isNonceExpired()) {
            nonceState = NonceState.EXPIRED
            return false
        }
        if (nonceState != NonceState.APPROVED) return false
        nonceState = NonceState.CONSUMED
        currentNonce = null
        nonceCreatedAt = 0L
        return true
    }

    /** Invalidates the current nonce without consuming it. */
    @Synchronized
    fun invalidateNonce() {
        currentNonce = null
        nonceCreatedAt = 0L
        nonceState = NonceState.EXPIRED
    }

    /** Clears all state for a fresh pairing attempt. */
    @Synchronized
    fun clearAll() {
        currentNonce = null
        nonceCreatedAt = 0L
        nonceState = NonceState.EXPIRED
    }

    /** Returns the number of milliseconds since the nonce was created. */
    @Synchronized
    fun getNonceAgeMs(): Long =
        if (currentNonce != null) System.currentTimeMillis() - nonceCreatedAt else -1L

    /**
     * Constant-time comparison between two strings to prevent timing attacks.
     * MessageDigest.isEqual itself is length-safe — no early length check.
     */
    private fun constantTimeEquals(a: String?, b: String?): Boolean {
        if (a == null || b == null) return false
        return MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8),
            b.toByteArray(Charsets.UTF_8)
        )
    }

    /** Returns true if the current nonce has exceeded the expiry window. */
    private fun isNonceExpired(): Boolean {
        if (currentNonce == null) return true
        return System.currentTimeMillis() - nonceCreatedAt > nonceExpiryMs
    }

    companion object {
        const val DEFAULT_NONCE_EXPIRY_MS = 5 * 60 * 1000L // 5 minutes
    }
}
