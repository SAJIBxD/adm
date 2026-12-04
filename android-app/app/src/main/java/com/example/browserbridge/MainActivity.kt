package com.example.browserbridge

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.browserbridge.database.BridgeDatabase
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
            // No heads-up notification can appear without it, but pairing is not
            // blocked: the pending request surfaces in-app (Approve/Reject card on
            // the downloads screen). Re-granting later via
            // Android Settings → Apps → Browser Bridge → Notifications restores
            // the notification.
            android.util.Log.w(
                "BrowserBridge",
                "Notification permission denied — pairing approval will appear in-app instead of as a notification. " +
                    "Re-grant via Android Settings → Apps → Browser Bridge → Notifications to restore notifications."
            )
        }
    }
}

// ── Download list (main UI) ──────────────────────────────────────────────────────

/** Job filter rendered as a TabRow on the downloads screen (Flud+-style). */
private enum class JobFilter(val label: String) {
    ALL("All"),
    QUEUED("Queued"),
    RUNNING("Running"),
    FINISHED("Finished")
}

private fun DownloadJobEntity.matchesFilter(filter: JobFilter): Boolean = when (filter) {
    JobFilter.ALL -> true
    JobFilter.QUEUED -> status == DownloadManager.STATUS_QUEUED
    JobFilter.RUNNING -> status == DownloadManager.STATUS_RUNNING
    JobFilter.FINISHED -> status in
        setOf(
            DownloadManager.STATUS_COMPLETED,
            DownloadManager.STATUS_CANCELLED,
            DownloadManager.STATUS_FAILED
        )
}

/**
 * Main screen: a minimal Flud+-style download list (left: circular state button,
 * right: title + progress bar + status line). The All/Queued/Running/Finished
 * job filters are a TabRow, and the integration/diagnostics Log view is reached
 * from a "Log" action on the top bar.
 */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun BridgeApp() {
    val context = LocalContext.current
    var isRunning by remember { mutableStateOf(false) }
    var authToken by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("Initializing...") }
    var showLog by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf(JobFilter.ALL) }
    // The bound service, kept in state so the UI can query pending pairings.
    var pairingService by remember { mutableStateOf<ServerService?>(null) }
    // A pairing nonce awaiting the user's decision (the in-app fallback when the
    // POST_NOTIFICATIONS prompt was denied and no notification can appear).
    var pendingPairingNonce by remember { mutableStateOf<String?>(null) }

    // Room-backed job state; recomposes the download list as jobs progress.
    val downloadManager = remember { DownloadManager.getInstance(context) }
    val downloadJobs by downloadManager.jobs.collectAsState(initial = emptyList())

    // Android 13+ requires a runtime grant for POST_NOTIFICATIONS. Without it the
    // pairing approval notification never appears. Pairing still works when it is
    // denied: a pending approval surfaces in-app (Approve/Reject card on the
    // downloads screen), so the user is never locked out. Re-granting the
    // permission (Android Settings → Apps → Browser Bridge → Notifications)
    // restores the heads-up notification.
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
                pairingService = serviceInstance
                if (serviceInstance.isServerRunning()) {
                    isRunning = true
                    authToken = serviceInstance.getServer()?.authToken ?: ""
                    message = "Server running on 127.0.0.1:8765"
                }
            }
            override fun onServiceDisconnected(name: ComponentName?) {
                pairingService = null
            }
        }
        context.bindService(intent, connection, Context.BIND_AUTO_CREATE)

        onDispose {
            try {
                context.unbindService(connection)
            } catch (_: Exception) {}
        }
    }

    // Poll for a pairing that is awaiting the user's decision. This is the only
    // approval channel when POST_NOTIFICATIONS was denied (no notification can
    // appear), so a pending nonce surfaces as the in-app Approve/Reject card.
    // Approving/rejecting stays an explicit user act — nothing auto-approves.
    LaunchedEffect(pairingService) {
        val service = pairingService ?: return@LaunchedEffect
        while (true) {
            pendingPairingNonce = service.getServer()?.pairingManager?.getPendingNonce()
            delay(1500L)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (showLog) "Browser Bridge · Log" else "Browser Bridge") },
                actions = {
                    Text(
                        text = if (showLog) "Downloads" else "Log",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .clickable { showLog = !showLog }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            )
        }
    ) { padding ->
        if (showLog) {
            BridgeLogTab(
                modifier = Modifier.padding(padding),
                isRunning = isRunning,
                message = message,
                downloadJobs = downloadJobs
            )
        } else {
            val visibleJobs = downloadJobs.filter { it.matchesFilter(filter) }
            Column(modifier = Modifier.fillMaxSize().padding(padding)) {
                pendingPairingNonce?.let { nonce ->
                    PairingRequestCard(
                        nonce = nonce,
                        onApprove = {
                            val server = pairingService?.getServer()
                            val ok = server?.approvePairingNonce(nonce) ?: false
                            pairingService?.dismissPairingNotification()
                            pendingPairingNonce = null
                            message = if (ok) {
                                "Pairing approved — the extension can now connect."
                            } else {
                                "Pairing request expired. Open the extension and try pairing again."
                            }
                        },
                        onReject = {
                            pairingService?.getServer()?.rejectPairingNonce()
                            pairingService?.dismissPairingNotification()
                            pendingPairingNonce = null
                            message = "Pairing request rejected."
                        }
                    )
                }
                TabRow(
                    modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 4.dp),
                    selectedTabIndex = JobFilter.entries.indexOf(filter)
                ) {
                    for (f in JobFilter.entries) {
                        Tab(
                            text = { Text(f.label) },
                            selected = filter == f,
                            onClick = { filter = f }
                        )
                    }
                }
                if (visibleJobs.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxSize().padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (downloadJobs.isEmpty()) {
                                "No downloads yet.\nPlay a video on a paired browser tab — the detected streams appear under Log, and queued downloads land here."
                            } else {
                                "No downloads in this view."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        items(visibleJobs, key = { it.id }) { job ->
                            DownloadRow(job) { downloadManager.cancel(it) }
                        }
                    }
                }
            }
        }
    }
}

/**
 * In-app fallback for approving a pending pairing request: shown on the
 * downloads screen while the server holds a nonce in PENDING_APPROVAL. It is
 * the decision point when notification permission was denied (the approval
 * notification can never appear) — but the user still decides explicitly, so
 * /pair/init is never auto-approving.
 */
@Composable
private fun PairingRequestCard(nonce: String, onApprove: () -> Unit, onReject: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(text = "Pairing request", style = MaterialTheme.typography.titleSmall)
            Text(
                text = "A browser is waiting to connect to this device. Approve it here — " +
                    "or reject it and ask the browser to pair again.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onApprove) { Text("Approve") }
                OutlinedButton(onClick = onReject) { Text("Reject") }
            }
        }
    }
}

/** One Flud+-style row: circular state button, title, progress, metadata line. */
@Composable
private fun DownloadRow(job: DownloadJobEntity, onCancel: (String) -> Unit) {
    val row = remember(job) { downloadRowUi(job) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Tap the circle to cancel active jobs; terminal states are inert.
        Box(
            modifier = Modifier.size(48.dp),
            contentAlignment = Alignment.Center
        ) {
            StateCircle(
                state = row.state,
                enabled = row.cancelable,
                onClick = { onCancel(job.id) }
            )
        }
        Spacer(modifier = Modifier.size(12.dp))
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(
                text = row.title,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (row.showProgressBar) {
                val fraction = row.progress
                if (fraction != null) {
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    // Indeterminate (queued, total unknown yet)
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            } else {
                Spacer(modifier = Modifier.height(4.dp))
            }
            Text(
                text = row.metaLine,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            row.detail?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/**
 * The circular state button: queued (filled, play), running (filled, pause
 * bars), completed (check), failed (filled, cross), cancelled (cross).
 * Drawn with a Canvas — the project has no material-icons dependency.
 */
@Composable
private fun StateCircle(
    state: DownloadRowState,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val modifier = when {
        enabled -> Modifier.clickable(onClick = onClick)
        else -> Modifier
    }
    Canvas(modifier = modifier.size(40.dp)) {
        val d = size.minDimension
        val c = d / 2f
        when (state) {
            DownloadRowState.QUEUED -> {
                drawCircle(color = colors.surfaceVariant, radius = c)
                drawPath(
                    Path().apply {
                        moveTo(c - 0.18f * d, c - 0.30f * d)
                        lineTo(c - 0.18f * d, c + 0.30f * d)
                        lineTo(c + 0.34f * d, c)
                        close()
                    },
                    colors.primary
                )
            }
            DownloadRowState.RUNNING -> {
                drawCircle(color = colors.primary, radius = c)
                val barW = 0.12f * d
                val barH = 0.44f * d
                val gap = 0.10f * d
                drawRect(Color.White, Offset(c - gap / 2 - barW, c - barH / 2), Size(barW, barH))
                drawRect(Color.White, Offset(c + gap / 2, c - barH / 2), Size(barW, barH))
            }
            DownloadRowState.COMPLETED -> {
                drawCircle(color = Color(0xFF2E7D32), radius = c)
                drawLine(
                    Color.White,
                    Offset(c - 0.26f * d, c),
                    Offset(c - 0.06f * d, c + 0.22f * d),
                    strokeWidth = 0.09f * d
                )
                drawLine(
                    Color.White,
                    Offset(c - 0.06f * d, c + 0.22f * d),
                    Offset(c + 0.28f * d, c - 0.20f * d),
                    strokeWidth = 0.09f * d
                )
            }
            DownloadRowState.FAILED -> {
                drawCircle(color = colors.error, radius = c)
                drawCross(d, c, Color.White)
            }
            DownloadRowState.CANCELLED -> {
                drawCircle(color = colors.surfaceVariant, radius = c)
                drawCross(d, c, colors.onSurfaceVariant)
            }
        }
    }
}

/** An "×" centered on the circle (used by the failed / cancelled states). */
private fun DrawScope.drawCross(size: Float, c: Float, color: Color) {
    val half = 0.20f * size
    drawLine(
        color,
        Offset(c - half, c - half),
        Offset(c + half, c + half),
        strokeWidth = 0.09f * size
    )
    drawLine(
        color,
        Offset(c + half, c - half),
        Offset(c - half, c + half),
        strokeWidth = 0.09f * size
    )
}

// ── Log tab (integration, server and diagnostics) ──────────────────────────────

/**
 * The Log tab: a read-only text view of integration/server status and the
 * detected-stream diagnostics. No controls — this screen is temporary and is
 * expected to be removed once the download list matures.
 */
@Composable
private fun BridgeLogTab(
    modifier: Modifier = Modifier,
    isRunning: Boolean,
    message: String,
    downloadJobs: List<DownloadJobEntity>
) {
    Column(
        modifier = modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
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
                }
            }
        }

        DetectedStreamsSection(
            downloadJobs = downloadJobs,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
fun DetectedStreamsSection(
    downloadJobs: List<DownloadJobEntity>,
    modifier: Modifier = Modifier
) {
    val detectedStreams = remember { DetectedStreamStore }
    val streams by detectedStreams.streams.collectAsState()

    if (streams.isEmpty() && downloadJobs.isEmpty()) {
        Card(modifier = modifier.fillMaxWidth()) {
            Text(
                text = "No detected streams yet.\n" +
                    "Streams appear here when a paired browser tab plays an HLS video.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(12.dp)
            )
        }
        return
    }

    Card(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "Detected HLS Streams (${streams.size})",
                style = MaterialTheme.typography.titleSmall
            )
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(streams) { stream ->
                    val job = downloadJobs.firstOrNull { it.streamUrl == stream.url && it.isActive() }
                    DetectedStreamCard(stream = stream, activeJob = job)
                }
                // Orphaned jobs (stream no longer in the detected list) stay
                // visible until they finish so their outcome is never dropped.
                val orphanJobs = downloadJobs.filter { job ->
                    job.isActive() && streams.none { it.url == job.streamUrl }
                }
                items(orphanJobs) { job ->
                    DownloadJobCard(job = job)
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
    activeJob: DownloadJobEntity? = null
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
                DownloadProgressRow(job = activeJob)
            } else if (stream.status == "analyzed" && stream.variants.isNotEmpty()) {
                Text(
                    text = "Ready to download",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * Inline progress row on a stream card while its download is queued/running.
 * Shows the pipeline phase and segment counts as plain text (no controls).
 */
@Composable
private fun DownloadProgressRow(job: DownloadJobEntity) {
    val phaseLabel = when (job.phase) {
        "ANALYZING" -> "Preparing"
        "DOWNLOADING" -> "Downloading"
        "REMUXING" -> "Packaging MP4"
        else -> "Queued"
    }
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = if (job.totalSegments > 0) "$phaseLabel ${job.completedSegments}/${job.totalSegments}"
            else if (job.status == DownloadManager.STATUS_QUEUED) "Queued — waiting for a slot"
            else phaseLabel,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary
        )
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
private fun DownloadJobCard(job: DownloadJobEntity) {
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
            DownloadProgressRow(job = job)
        }
    }
}
