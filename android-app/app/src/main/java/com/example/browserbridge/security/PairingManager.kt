package com.example.browserbridge.security

/**
 * Manages pairing nonces for secure browser-extension authentication.
 * Pure Kotlin implementation with no Android dependencies for testability.
 *
 * Features:
 * - Generates cryptographically random nonces (UUID v4)
 * - Tracks nonce creation timestamps for expiry enforcement
 * - Supports single-use nonces (consumed after successful pair)
 * - Nonce expiry time configurable via [nonceExpiryMs]
 */
class PairingManager(private val nonceExpiryMs: Long = 5 * 60 * 1000L) {

    /** Stores the current active nonce and its creation timestamp. */
    private var currentNonce: String? = null
    private var nonceCreatedAt: Long = 0L

    /** Indicates whether a valid nonce has been issued but not yet consumed. */
    val hasActiveNonce: Boolean get() = currentNonce != null && !isNonceExpired()

    /**
     * Generates a fresh pairing nonce and records its creation time.
     * Any previous uncached nonce is invalidated.
     */
    fun generateNonce(): String {
        currentNonce = java.util.UUID.randomUUID().toString()
        nonceCreatedAt = System.currentTimeMillis()
        return currentNonce!!
    }

    /**
     * Validates a client-provided nonce against the stored value.
     *
     * @return true if the nonce is valid and not expired; false otherwise
     */
    fun validateNonce(clientNonce: String): Boolean {
        if (currentNonce == null) return false
        if (clientNonce != currentNonce) return false
        if (isNonceExpired()) return false
        return true
    }

    /**
     * Marks the current nonce as consumed (single-use).
     * Call this after successfully authenticating a pairing request.
     */
    fun consumeNonce() {
        currentNonce = null
        nonceCreatedAt = 0L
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
