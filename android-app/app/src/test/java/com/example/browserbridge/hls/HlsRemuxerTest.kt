package com.example.browserbridge.hls

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Unit tests for [HlsRemuxer]'s pure file-assembly logic. The MediaExtractor/
 * MediaMuxer remux itself requires the Android framework, so it is verified
 * in the on-device integration pass; here we cover argument validation,
 * missing-segment detection, and byte-exact concatenation ordering.
 */
class HlsRemuxerTest {

    @get:Rule
    val tmp = org.junit.rules.TemporaryFolder()

    @Test
    fun `concatenate writes init segment first then segments in order`() {
        val segA = tmp.newFile("a.ts")
        val segB = tmp.newFile("b.ts")
        val segC = tmp.newFile("c.ts")
        segA.writeBytes(byteArrayOf(1, 2, 3))
        segB.writeBytes(byteArrayOf(4, 5))
        segC.writeBytes(byteArrayOf(6))

        val init = tmp.newFile("init.mp4")
        init.writeBytes(byteArrayOf(0, 0, 0, 0))

        val out = File(tmp.root, "concat.bin")
        HlsRemuxer().concatenate(listOf(segA, segB, segC), init, out)

        assertEquals(
            byteArrayOf(0, 0, 0, 0, 1, 2, 3, 4, 5, 6).toList(),
            out.readBytes().toList()
        )
    }

    @Test
    fun `concatenate without init segment writes segments only`() {
        val segA = tmp.newFile("a.ts")
        segA.writeBytes(byteArrayOf(9, 9))
        val out = File(tmp.root, "concat.bin")
        HlsRemuxer().concatenate(listOf(segA), null, out)
        assertEquals(byteArrayOf(9, 9).toList(), out.readBytes().toList())
    }

    @Test
    fun `concatenate overwrites a previous output`() {
        val out = File(tmp.root, "concat.bin")
        out.writeBytes(ByteArray(500))

        val segA = tmp.newFile("a.ts")
        segA.writeBytes(byteArrayOf(1))
        HlsRemuxer().concatenate(listOf(segA), null, out)
        assertEquals(1, out.length())
    }

    @Test
    fun `remux rejects empty segment list`() {
        val out = File(tmp.root, "out.mp4")
        val result = HlsRemuxer().remux(emptyList(), null, out)
        assertFalse(result.success)
        assertTrue(result.reason!!.contains("No segment files"))
        assertNull(result.output)
    }

    @Test
    fun `remux rejects missing segment files`() {
        val out = File(tmp.root, "out.mp4")
        val present = tmp.newFile("present.ts")
        present.writeBytes(ByteArray(10))
        val missing = File(tmp.root, "missing.ts")

        val result = HlsRemuxer().remux(listOf(present, missing), null, out)
        assertFalse(result.success)
        assertTrue(result.reason!!.contains("missing.ts"))
        // No output file should have been produced.
        assertFalse(out.exists())
    }

    @Test
    fun `remux rejects empty segment files`() {
        val out = File(tmp.root, "out.mp4")
        val empty = tmp.newFile("empty.ts") // zero bytes

        val result = HlsRemuxer().remux(listOf(empty), null, out)
        assertFalse(result.success)
        assertTrue(result.reason!!.contains("empty.ts"))
    }
}
