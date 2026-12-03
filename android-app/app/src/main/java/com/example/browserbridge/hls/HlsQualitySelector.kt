package com.example.browserbridge.hls

/**
 * Picks which master-playlist variant to download.
 *
 * Pure function over the variant list — no network — so quality policy is
 * unit-testable in isolation from manifest fetching.
 */
object HlsQualitySelector {

    /**
     * Selection policy applied when no explicit variant is given.
     */
    enum class Policy {
        /** Highest declared bandwidth; ties broken by resolution, then URL. */
        HIGHEST,
        /** Lowest declared bandwidth (data-saver); ties broken by resolution, then URL. */
        LOWEST,
        /** Closest to a target vertical resolution (see [selectByHeight]). */
        MATCH_HEIGHT
    }

    /**
     * Selects a variant from a master playlist's variants.
     *
     * @param variants variants parsed from the master playlist (non-empty)
     * @param policy see [Policy]; default HIGHEST (best quality download)
     * @param targetHeight target vertical resolution for [Policy.MATCH_HEIGHT]
     * @return the chosen variant
     * @throws IllegalArgumentException when [variants] is empty or the policy
     *   is MATCH_HEIGHT with no target height
     */
    fun select(
        variants: List<HlsVariant>,
        policy: Policy = Policy.HIGHEST,
        targetHeight: Int? = null
    ): HlsVariant {
        require(variants.isNotEmpty()) { "Cannot select quality from an empty variant list" }
        // Validate policy arguments even for a single variant, so a
        // misconfigured call fails loudly instead of silently "working".
        if (policy == Policy.MATCH_HEIGHT) {
            requireNotNull(targetHeight) { "MATCH_HEIGHT policy requires a targetHeight" }
        }
        if (variants.size == 1) return variants[0]
        return when (policy) {
            Policy.HIGHEST ->
                variants.maxWithOrNull(
                    compareBy({ it.bandwidth }, { it.height ?: 0 }, { it.url })
                )!!
            Policy.LOWEST ->
                variants.minWithOrNull(
                    compareBy({ it.bandwidth }, { it.height ?: Int.MAX_VALUE }, { it.url })
                )!!
            Policy.MATCH_HEIGHT -> {
                val target = requireNotNull(targetHeight) {
                    "MATCH_HEIGHT policy requires a targetHeight"
                }
                // Closest declared height; ties resolved toward the higher
                // bandwidth (a bigger stream beats a smaller one at equal
                // distance from the requested quality).
                variants.minWithOrNull(
                    compareBy(
                        { kotlin.math.abs((it.height ?: 0) - target) },
                        { -it.bandwidth },
                        { it.url }
                    )
                )!!
            }
        }
    }

    /**
     * Convenience for the common "download best quality" path. Returns the
     * single variant directly for media-playlist-only (single-variant) input.
     */
    fun best(variants: List<HlsVariant>): HlsVariant = select(variants, Policy.HIGHEST)
}
