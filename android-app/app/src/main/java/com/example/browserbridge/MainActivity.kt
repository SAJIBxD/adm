package com.example.browserbridge

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.browserbridge.database.BridgeDatabase
import com.example.browserbridge.database.DetectedStreamDao
import com.example.browserbridge.database.DetectedStreamEntity
import com.example.browserbridge.database.DownloadJobEntity
import com.example.browserbridge.hls.HlsAudioTrack
import com.example.browserbridge.hls.HlsSubtitleTrack
import com.example.browserbridge.hls.HlsVariant
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** Request code for the POST_NOTIFICATIONS runtime grant (used by BridgeApp). */
private const val REQUEST_POST_NOTIFICATIONS = 4001

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    BridgeApp()
                }
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_POST_NOTIFICATIONS &&
            (grantResults.isEmpty() || grantResults[0] != android.content.pm.PackageManager.PERMISSION_GRANTED)
        ) {
            // Surface the consequence — pairing approval arrives via notification.
            android.util.Log.w(
                "BrowserBridge",
                "Notification permission denied — pairing approval prompts will not appear"
            )
        }
    }
}

@Composable
fun DetectedStreamsSection(
    downloadJobs: List<DownloadJobEntity>,
    onDownload: (DetectedStream) -> Unit,
    onCancelDownload: (String) -> Unit
) {
    val detectedStreams = remember { DetectedStreamStore }
    val streams by detectedStreams.streams.collectAsState()

    if (streams.isEmpty() && downloadJobs.isEmpty()) return

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "Detected HLS Streams (${streams.size})",
                style = MaterialTheme.typography.titleSmall
            )
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(streams) { stream ->
                    val job = downloadJobs.firstOrNull { it.streamUrl == stream.url && it.isActive() }
                    DetectedStreamCard(
                        stream = stream,
                        activeJob = job,
                        onDownload = onDownload,
                        onCancelDownload = onCancelDownload
                    )
                }
                // Orphaned jobs (stream no longer in the detected list) stay
                // visible until they finish so their outcome is never dropped.
                val orphanJobs = downloadJobs.filter { job ->
                    job.isActive() && streams.none { it.url == job.streamUrl }
                }
                items(orphanJobs) { job ->
                    DownloadJobCard(job = job, onCancel = onCancelDownload)
                }
            }
        }
    }
}

/** A job is active while queued or running — the states a card can act on. */
private fun DownloadJobEntity.isActive(): Boolean =
    status == DownloadManager.STATUS_QUEUED || status == DownloadManager.STATUS_RUNNING

data class DetectedStream(
    val id: String,
    val url: String,
    val pageUrl: String,
    val detectedAt: Long,
    val variants: List<HlsVariant> = emptyList(),
    val audioTracks: List<HlsAudioTrack> = emptyList(),
    val subtitleTracks: List<HlsSubtitleTrack> = emptyList(),
    val status: String = "analyzing",
    val error: String? = null
)

object DetectedStreamStore {
    private const val MAX_STREAMS = 50
    private val _state = MutableStateFlow<List<DetectedStream>>(emptyList())

    @JvmField
    val streams: StateFlow<List<DetectedStream>> = _state

    private var _dbDatabase: BridgeDatabase? = null

    fun initDatabase(database: BridgeDatabase) {
        _dbDatabase = database
        loadFromDatabase()
    }

    private fun loadFromDatabase() {
        CoroutineScope(Dispatchers.IO).launch {
            val dao = _dbDatabase?.detectedStreamDao() ?: return@launch
            dao.getAll().collect { entities ->
                val streams = entities.map { it.toDomain() }.take(MAX_STREAMS)
                _state.value = streams
            }
        }
    }

    /** Add or update a stream by URL. Avoids duplicate entries. */
    fun addOrUpdate(stream: DetectedStream) {
        val entity = stream.toEntity()
        CoroutineScope(Dispatchers.IO).launch {
            val dao = _dbDatabase?.detectedStreamDao() ?: run { _state.value += stream; return@launch }
            dao.insertOrReplace(entity)
            // Reload after insert (debounced by Room)
            val fresh = dao.getAll().first() ?: emptyList()
            _state.value = fresh.map { it.toDomain() }.take(MAX_STREAMS)
        }
    }

    fun updateStatus(url: String, status: String, error: String? = null) {
        CoroutineScope(Dispatchers.IO).launch {
            val dao = _dbDatabase?.detectedStreamDao() ?: return@launch
            val existing = dao.getByUrl(url) ?: return@launch
            val updated = existing.copy(status = status, error = error)
            dao.update(updated)
            val fresh = dao.getAll().first() ?: emptyList()
            _state.value = fresh.map { it.toDomain() }.take(MAX_STREAMS)
        }
    }

    fun clearOld(maxAgeMs: Long = 5 * 60 * 1000L) {
        val cutoff = System.currentTimeMillis() - maxAgeMs
        CoroutineScope(Dispatchers.IO).launch {
            val dao = _dbDatabase?.detectedStreamDao() ?: return@launch
            dao.deleteOlderThan(cutoff)
            val fresh = dao.getAll().first() ?: emptyList()
            _state.value = fresh.map { it.toDomain() }.take(MAX_STREAMS)
        }
    }
}

/** Convert entity → domain model. */
private fun DetectedStreamEntity.toDomain(): DetectedStream = DetectedStream(
    id = id,
    url = url,
    pageUrl = pageUrl,
    detectedAt = detectedAt,
    variants = parseJson(variantsJson) { json ->
        val arr = JSONArray(json)
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            HlsVariant(
                url = o.optString("url"),
                bandwidth = o.getInt("bandwidth"),
                averageBandwidth = if (o.has("averageBandwidth")) o.optInt("averageBandwidth") else null,
                resolution = if (o.has("resolution")) o.optString("resolution") else null,
                videoCodec = if (o.has("videoCodec")) o.optString("videoCodec") else null,
                audioCodec = if (o.has("audioCodec")) o.optString("audioCodec") else null,
                framesPerSecond = if (o.has("framesPerSecond")) o.optDouble("framesPerSecond").toFloat() else null,
                videoRange = if (o.has("videoRange")) o.optString("videoRange") else null,
                audioGroup = if (o.has("audioGroup")) o.optString("audioGroup") else null,
                subtitleGroup = if (o.has("subtitleGroup")) o.optString("subtitleGroup") else null,
            )
        }
    },
    audioTracks = parseJson(audioTracksJson) { json ->
        val arr = JSONArray(json)
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            HlsAudioTrack(
                url = if (o.has("url")) o.optString("url") else null,
                name = o.getString("name"),
                language = if (o.has("language")) o.optString("language") else null,
                characteristics = if (o.has("characteristics")) o.optString("characteristics") else null,
                intrinsic = o.getBoolean("intrinsic"),
                groupId = if (o.has("groupId")) o.optString("groupId") else null,
                isDefault = o.getBoolean("isDefault"),
                isAutoselect = o.getBoolean("isAutoselect"),
                isForced = o.getBoolean("isForced"),
                instreamId = if (o.has("instreamId")) o.optString("instreamId") else null
            )
        }
    },
    subtitleTracks = parseJson(subtitleTracksJson) { json ->
        val arr = JSONArray(json)
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            HlsSubtitleTrack(
                url = if (o.has("url")) o.optString("url") else null,
                name = o.getString("name"),
                language = if (o.has("language")) o.optString("language") else null,
                characteristics = if (o.has("characteristics")) o.optString("characteristics") else null,
                intrinsic = o.getBoolean("intrinsic"),
                groupId = if (o.has("groupId")) o.optString("groupId") else null,
                isDefault = o.getBoolean("isDefault"),
                isAutoselect = o.getBoolean("isAutoselect"),
                isForced = o.getBoolean("isForced"),
                instreamId = if (o.has("instreamId")) o.optString("instreamId") else null
            )
        }
    },
    status = status,
    error = error
)

/** Convert domain model → entity. */
private fun DetectedStream.toEntity(): DetectedStreamEntity = DetectedStreamEntity(
    id = id,
    url = url,
    pageUrl = pageUrl,
    detectedAt = detectedAt,
    status = status,
    error = error,
    variantsJson = serializeJson(variants) { v ->
        JSONObject().apply {
            put("url", v.url ?: "")
            put("bandwidth", v.bandwidth)
            v.averageBandwidth?.let { put("averageBandwidth", it) }
            v.resolution?.let { put("resolution", it) }
            v.videoCodec?.let { put("videoCodec", it) }
            v.audioCodec?.let { put("audioCodec", it) }
            v.framesPerSecond?.let { put("framesPerSecond", it) }
            v.videoRange?.let { put("videoRange", it) }
            v.audioGroup?.let { put("audioGroup", it) }
            v.subtitleGroup?.let { put("subtitleGroup", it) }
        }
    },
    audioTracksJson = serializeJson(audioTracks) { t ->
        JSONObject().apply {
            put("name", t.name)
            t.url?.let { put("url", it) }
            t.language?.let { put("language", it) }
            t.characteristics?.let { put("characteristics", it) }
            put("intrinsic", t.intrinsic)
            t.groupId?.let { put("groupId", it) }
            put("isDefault", t.isDefault)
            put("isAutoselect", t.isAutoselect)
            put("isForced", t.isForced)
            t.instreamId?.let { put("instreamId", it) }
        }
    },
    subtitleTracksJson = serializeJson(subtitleTracks) { t ->
        JSONObject().apply {
            put("name", t.name)
            t.url?.let { put("url", it) }
            t.language?.let { put("language", it) }
            t.characteristics?.let { put("characteristics", it) }
            put("intrinsic", t.intrinsic)
            t.groupId?.let { put("groupId", it) }
            put("isDefault", t.isDefault)
            put("isAutoselect", t.isAutoselect)
            put("isForced", t.isForced)
            t.instreamId?.let { put("instreamId", it) }
        }
    }
)

private fun <T : Any> parseJson(json: String, parser: (String) -> List<T>): List<T> = try {
    val arr = JSONArray(json)
    if (arr.length() == 0) emptyList() else parser(json)
} catch (_: Exception) { emptyList() }

private fun <T : Any> serializeJson(items: List<T>, serializer: (T) -> JSONObject): String =
    JSONArray(items.map { serializer(it) }).toString()

@Composable
fun DetectedStreamCard(
    stream: DetectedStream,
    activeJob: DownloadJobEntity? = null,
    onDownload: (DetectedStream) -> Unit = {},
    onCancelDownload: (String) -> Unit = {}
) {
    val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(stream.detectedAt))
    val baseName = stream.url.substringAfterLast('/').takeIf { it.isNotEmpty() } ?: stream.url

    Card(
        modifier = Modifier.fillMaxWidth(),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            modifier = Modifier.padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            horizontalAlignment = Alignment.Start
        ) {
            Text(
                text = baseName,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
            )
            Row(
                modifier = Modifier.padding(top = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Time: $timeStr | Status: ${stream.status}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (stream.status == "analyzed" && stream.variants.isNotEmpty()) {
                    val resolutions = stream.variants.mapNotNull { it.resolution }
                        .distinct()
                    if (resolutions.isNotEmpty()) {
                        Text(
                            text = "Res: ${resolutions.joinToString(", ")}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
            if (!stream.error.isNullOrEmpty()) {
                Text(
                    text = "Error: ${stream.error}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            if (stream.audioTracks.isNotEmpty()) {
                Text(
                    text = "Audio: ${stream.audioTracks.joinToString { "${it.language ?: it.name ?: "?"}" }}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (stream.subtitleTracks.isNotEmpty()) {
                Text(
                    text = "Subs: ${stream.subtitleTracks.joinToString { "${it.language ?: it.name ?: "?"}" }}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (activeJob != null) {
                DownloadProgressRow(job = activeJob, onCancel = { onCancelDownload(activeJob.id) })
            } else if (stream.status == "analyzed" && stream.variants.isNotEmpty()) {
                Button(
                    onClick = { onDownload(stream) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Download")
                }
            }
        }
    }
}

/**
 * Inline progress row on a stream card while its download is queued/running.
 * Shows the pipeline phase and segment counts; tapping Cancel cancels the job.
 */
@Composable
private fun DownloadProgressRow(job: DownloadJobEntity, onCancel: () -> Unit) {
    val phaseLabel = when (job.phase) {
        "ANALYZING" -> "Preparing"
        "DOWNLOADING" -> "Downloading"
        "REMUXING" -> "Packaging MP4"
        else -> "Queued"
    }
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (job.totalSegments > 0) "$phaseLabel ${job.completedSegments}/${job.totalSegments}"
                else if (job.status == DownloadManager.STATUS_QUEUED) "Queued — waiting for a slot"
                else phaseLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary
            )
            Button(onClick = onCancel) {
                Text("Cancel", style = MaterialTheme.typography.labelSmall)
            }
        }
        if (job.totalSegments > 0 && job.status == DownloadManager.STATUS_RUNNING) {
            androidx.compose.material3.LinearProgressIndicator(
                progress = { job.completedSegments.toFloat() / job.totalSegments },
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

/** Standalone card for a job whose stream is no longer in the detected list. */
@Composable
private fun DownloadJobCard(job: DownloadJobEntity, onCancel: (String) -> Unit) {
    val baseName = job.streamUrl.substringAfterLast('/').takeIf { it.isNotEmpty() } ?: job.streamUrl
    Card(
        modifier = Modifier.fillMaxWidth(),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            modifier = Modifier.padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = baseName,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
            )
            DownloadProgressRow(job = job, onCancel = { onCancel(job.id) })
        }
    }
}

@Composable
fun BridgeApp() {
    val context = LocalContext.current
    var isRunning by remember { mutableStateOf(false) }
    var authToken by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("Initializing...") }

    // Room-backed job state; recomposes the stream cards as downloads progress.
    val downloadManager = remember { DownloadManager.getInstance(context) }
    val downloadJobs by downloadManager.jobs.collectAsState(initial = emptyList())
    val coroutineScope = rememberCoroutineScope()

    // Android 13+ requires a runtime grant for POST_NOTIFICATIONS. Without it the
    // pairing approval notification never appears and pairing cannot complete.
    // Ask on first launch; pairing still works if the user denies (they can approve
    // from the in-app prompt once notification permission is granted later).
    DisposableEffect(context) {
        val activity = context as? ComponentActivity
        if (activity != null &&
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
            activity.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            activity.requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_POST_NOTIFICATIONS
            )
        }
        onDispose { }
    }

    // Auto-start the foreground service when the app launches
    DisposableEffect(Unit) {
        val app = context.applicationContext as BrowserBridgeApp
        DetectedStreamStore.initDatabase(app.database)

        // Start the server immediately on app launch
        try {
            val intent = Intent(context, ServerService::class.java)
            intent.action = ServerService.ACTION_START_SERVER
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            message = "Server starting..."
        } catch (e: Exception) {
            message = "Error: ${e.message}"
            e.printStackTrace()
        }

        // Bind to service to monitor status
        val intent = Intent(context, ServerService::class.java)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val binder = service as? ServerService.LocalBinder ?: return
                val serviceInstance = binder.getService()
                if (serviceInstance.isServerRunning()) {
                    isRunning = true
                    authToken = serviceInstance.getServer()?.authToken ?: ""
                    message = "Server running on 127.0.0.1:8765"
                }
            }
            override fun onServiceDisconnected(name: ComponentName?) {}
        }
        context.bindService(intent, connection, Context.BIND_AUTO_CREATE)

        onDispose {
            try {
                context.unbindService(connection)
            } catch (_: Exception) {}
        }
    }

    // Single root Column with vertical scroll to contain all content
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.Start
    ) {
        Button(
            onClick = {
                if (isRunning) {
                    try {
                        // Stop via service: stops the server and the service
                        val intent = Intent(context, ServerService::class.java)
                        intent.action = ServerService.ACTION_STOP_SERVER
                        context.startService(intent)
                        isRunning = false
                        message = "Server stopped"
                    } catch (e: Exception) {
                        message = "Error stopping: ${e.message}"
                    }
                } else {
                    try {
                        // Start the foreground service (promotes to foreground, starts HTTP server inside)
                        val intent = Intent(context, ServerService::class.java)
                        intent.action = ServerService.ACTION_START_SERVER
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                            context.startForegroundService(intent)
                        } else {
                            context.startService(intent)
                        }
                        isRunning = true
                        message = "Server starting on 127.0.0.1:8765"
                        // Poll briefly for the auth token
                        // The service connection callback will update isRunning/authToken once bound
                    } catch (e: Exception) {
                        message = "Error starting: ${e.message}"
                        e.printStackTrace()
                    }
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (isRunning) "Stop Integration" else "Start Integration")
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(text = message, style = MaterialTheme.typography.bodyMedium)
                if (isRunning) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Integration active - HTTP server running on 127.0.0.1:8765",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Browser Bridge is auto-paired with the Firefox extension.\n" +
                            "Auth is managed automatically via bootstrap mechanism.",
                        style = MaterialTheme.typography.labelSmall
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    DetectedStreamsSection(
                        downloadJobs = downloadJobs,
                        onDownload = { stream ->
                            coroutineScope.launch {
                                try {
                                    downloadManager.enqueue(stream.url, stream.pageUrl, emptyMap())
                                } catch (e: Exception) {
                                    DetectedStreamStore.updateStatus(
                                        stream.url, "error", "Download failed: ${e.message}"
                                    )
                                }
                            }
                        },
                        onCancelDownload = { jobId -> downloadManager.cancel(jobId) }
                    )
                }
            }
        }

        Button(
            onClick = {
                if (isRunning) {
                    message += "\n→ Test /health via adb"
                } else {
                    message += "\nStart integration first"
                }
            },
            enabled = isRunning,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Check /health Endpoint")
        }
    }
}
