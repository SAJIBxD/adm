package com.example.browserbridge.hls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Unit tests for [HlsQualitySelector] — pure policy, no network.
 */
class HlsQualitySelectorTest {

    private fun variant(bandwidth: Int, resolution: String? = null, url: String = "v$bandwidth.m3u8") =
        HlsVariant(url = url, bandwidth = bandwidth, resolution = resolution)

    @Test
    fun `selects highest bandwidth by default`() {
        val variants = listOf(
            variant(2_000_000, "640x360"),
            variant(5_000_000, "1920x1080"),
            variant(3_000_000, "1280x720")
        )
        assertEquals("v5000000.m3u8", HlsQualitySelector.select(variants).url)
        assertEquals("v5000000.m3u8", HlsQualitySelector.best(variants).url)
    }

    @Test
    fun `selects lowest bandwidth for LOWEST policy`() {
        val variants = listOf(
            variant(5_000_000, "1920x1080"),
            variant(2_000_000, "640x360"),
            variant(3_000_000, "1280x720")
        )
        assertEquals(
            "v2000000.m3u8",
            HlsQualitySelector.select(variants, HlsQualitySelector.Policy.LOWEST).url
        )
    }

    @Test
    fun `selects variant closest to target height`() {
        val variants = listOf(
            variant(2_000_000, "640x360"),
            variant(3_000_000, "1280x720"),
            variant(5_000_000, "1920x1080")
        )
        // 720 is exact.
        assertEquals(
            "v3000000.m3u8",
            HlsQualitySelector.select(variants, HlsQualitySelector.Policy.MATCH_HEIGHT, 720).url
        )
        // 500 sits between 360 (d=140) and 720 (d=220) → picks 360.
        assertEquals(
            "v2000000.m3u8",
            HlsQualitySelector.select(variants, HlsQualitySelector.Policy.MATCH_HEIGHT, 500).url
        )
    }

    @Test
    fun `ties broken toward higher bandwidth at equal height distance`() {
        val variants = listOf(
            variant(2_000_000, "640x360"),
            variant(4_000_000, "704x360") // same height, higher bandwidth
        )
        assertEquals(
            "v4000000.m3u8",
            HlsQualitySelector.select(variants, HlsQualitySelector.Policy.MATCH_HEIGHT, 360).url
        )
    }

    @Test
    fun `bandwidth tie broken by resolution then url`() {
        val a = variant(3_000_000, "1280x720", url = "a.m3u8")
        val b = variant(3_000_000, "1920x1080", url = "b.m3u8")
        assertEquals("b.m3u8", HlsQualitySelector.select(listOf(b, a)).url)
    }

    @Test
    fun `missing resolution treated as zero height`() {
        val noRes = variant(5_000_000, null)
        val withRes = variant(4_000_000, "1280x720")
        // HIGHEST still wins on bandwidth alone.
        assertEquals(noRes.url, HlsQualitySelector.select(listOf(noRes, withRes)).url)
    }

    @Test
    fun `single variant returned as-is`() {
        val only = variant(1_000_000)
        assertEquals(only, HlsQualitySelector.select(listOf(only)))
    }

    @Test
    fun `empty variant list throws`() {
        assertThrows(IllegalArgumentException::class.java) {
            HlsQualitySelector.select(emptyList())
        }
    }

    @Test
    fun `MATCH_HEIGHT without target throws`() {
        assertThrows(IllegalArgumentException::class.java) {
            HlsQualitySelector.select(listOf(variant(1_000_000)), HlsQualitySelector.Policy.MATCH_HEIGHT)
        }
    }
}
