package com.example.browserbridge

import com.example.browserbridge.database.DownloadJobEntity

/** Row states shown by the circular state button in the download list. */
enum class DownloadRowState { QUEUED, RUNNING, COMPLETED, FAILED, CANCELLED }

/**
 * Flud+-style view model for one row of the download list: the state circle,
 * the title, the progress fraction and the metadata line. Pure function of the
 * Room entity — unit-testable on the JVM.
 */
data class DownloadRowUi(
    val state: DownloadRowState,
    val title: String,
    val progress: Float?,
    val showProgressBar: Boolean,
    val metaLine: String,
    val detail: String?,
    val cancelable: Boolean
)

/**
 * Maps a [DownloadJobEntity] to its row view-model.
 *
 * - QUEUED: indeterminate bar, "Queued — waiting for a slot", tappable to cancel.
 * - RUNNING: phase + segment counts + percent (e.g. "Downloading 3/12 · 25%").
 * - COMPLETED / CANCELLED / FAILED: terminal rows, no bar, FAILED carries the
 *   error detail.
 */
fun downloadRowUi(job: DownloadJobEntity): DownloadRowUi {
    val base = job.streamUrl.substringAfterLast('/').substringBefore('?')
    val title = base.takeIf { it.isNotEmpty() } ?: job.fileName
    val total = job.totalSegments
    val completed = job.completedSegments
    val progress: Float? = when (job.status) {
        DownloadManager.STATUS_COMPLETED -> if (total > 0) 1f else null
        else -> if (total > 0) completed.coerceIn(0, total).toFloat() / total else null
    }
    val percent = progress?.let { "${(it * 100f).toInt()}%" }

    return when (job.status) {
        DownloadManager.STATUS_QUEUED ->
            DownloadRowUi(
                state = DownloadRowState.QUEUED,
                title = title,
                progress = progress,
                showProgressBar = true,
                metaLine = "Queued — waiting for a slot",
                detail = null,
                cancelable = true
            )
        DownloadManager.STATUS_RUNNING -> {
            val phaseLabel = when (job.phase) {
                "ANALYZING" -> "Preparing"
                "REMUXING" -> "Packaging MP4"
                else -> "Downloading"
            }
            val parts = mutableListOf(phaseLabel)
            if (total > 0) parts.add("$completed/$total")
            if (percent != null) parts.add(percent)
            DownloadRowUi(
                state = DownloadRowState.RUNNING,
                title = title,
                progress = progress,
                showProgressBar = progress != null,
                metaLine = parts.joinToString(" · "),
                detail = null,
                cancelable = true
            )
        }
        DownloadManager.STATUS_COMPLETED ->
            DownloadRowUi(DownloadRowState.COMPLETED, title, progress, false, "Completed", null, false)
        DownloadManager.STATUS_CANCELLED ->
            DownloadRowUi(DownloadRowState.CANCELLED, title, progress, false, "Cancelled", null, false)
        else ->
            DownloadRowUi(DownloadRowState.FAILED, title, progress, false, "Failed", job.error, false)
    }
}
