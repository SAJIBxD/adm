package com.example.browserbridge

import com.example.browserbridge.database.DownloadJobEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the Flud+-style download-row mapping
 * ([downloadRowUi]). The mapping is a pure function of the Room entity, so it
 * runs on the JVM.
 */
class DownloadRowUiTest {

    private fun job(
        status: String,
        phase: String? = null,
        completed: Int = 0,
        total: Int = 0,
        error: String? = null,
        streamUrl: String = "https://cdn.example.com/videos/master.m3u8?ref=x",
        fileName: String = "hls_1234567890abcdef"
    ) = DownloadJobEntity(
        id = "job-1",
        streamUrl = streamUrl,
        pageUrl = "https://page.example.com/watch",
        fileName = fileName,
        status = status,
        phase = phase,
        error = error,
        completedSegments = completed,
        totalSegments = total,
        createdAt = 1L,
        updatedAt = 2L
    )

    @Test
    fun `queued job shows indeterminate bar and is cancellable`() {
        val row = downloadRowUi(job(DownloadManager.STATUS_QUEUED))
        assertEquals(DownloadRowState.QUEUED, row.state)
        assertTrue(row.showProgressBar)
        assertNull(row.progress)
        assertTrue(row.cancelable)
        assertEquals("Queued — waiting for a slot", row.metaLine)
        // Title is the stream URL basename, query string stripped.
        assertEquals("master.m3u8", row.title)
    }

    @Test
    fun `running downloading job shows phase segments and percent`() {
        val row = downloadRowUi(
            job(DownloadManager.STATUS_RUNNING, phase = "DOWNLOADING", completed = 3, total = 12)
        )
        assertEquals(DownloadRowState.RUNNING, row.state)
        assertTrue(row.showProgressBar)
        assertEquals(0.25f, row.progress!!, 0.0001f)
        assertTrue(row.cancelable)
        assertEquals("Downloading · 3/12 · 25%", row.metaLine)
    }

    @Test
    fun `running analyzing job without totals shows preparing only`() {
        val row = downloadRowUi(job(DownloadManager.STATUS_RUNNING, phase = "ANALYZING"))
        assertEquals("Preparing", row.metaLine)
        assertFalse(row.showProgressBar)
        assertNull(row.progress)
        assertTrue(row.cancelable)
    }

    @Test
    fun `running remuxing job shows packaging phase`() {
        val row = downloadRowUi(job(DownloadManager.STATUS_RUNNING, phase = "REMUXING", completed = 4, total = 4))
        assertEquals("Packaging MP4 · 4/4 · 100%", row.metaLine)
    }

    @Test
    fun `completed job is terminal with full bar`() {
        val row = downloadRowUi(job(DownloadManager.STATUS_COMPLETED, completed = 4, total = 4))
        assertEquals(DownloadRowState.COMPLETED, row.state)
        assertFalse(row.cancelable)
        assertFalse(row.showProgressBar)
        assertEquals(1f, row.progress!!, 0.0001f)
        assertEquals("Completed", row.metaLine)
    }

    @Test
    fun `cancelled job is terminal`() {
        val row = downloadRowUi(job(DownloadManager.STATUS_CANCELLED))
        assertEquals(DownloadRowState.CANCELLED, row.state)
        assertFalse(row.cancelable)
        assertEquals("Cancelled", row.metaLine)
    }

    @Test
    fun `failed job is terminal and carries the error detail`() {
        val row = downloadRowUi(
            job(DownloadManager.STATUS_FAILED, error = "Failed to fetch playlist")
        )
        assertEquals(DownloadRowState.FAILED, row.state)
        assertFalse(row.cancelable)
        assertEquals("Failed", row.metaLine)
        assertEquals("Failed to fetch playlist", row.detail)
    }
}
