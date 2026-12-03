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
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.example.browserbridge.hls.HlsAudioTrack
import com.example.browserbridge.hls.HlsSubtitleTrack
import com.example.browserbridge.hls.HlsVariant
import java.util.concurrent.ConcurrentLinkedQueue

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
}

@Composable
fun DetectedStreamsSection() {
    val detectedStreams = remember { DetectedStreamStore }
    val streams by detectedStreams.streams.collectAsState()

    if (streams.isEmpty()) return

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
                    DetectedStreamCard(stream = stream)
                }
            }
        }
    }
}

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
    private val MAX_STREAMS = 50
    private val _streams = ConcurrentLinkedQueue<DetectedStream>()
    private val _state = MutableStateFlow<List<DetectedStream>>(emptyList())

    val streams: StateFlow<List<DetectedStream>> = _state

    /** Add or update a stream by URL. Avoids duplicate entries. */
    fun addOrUpdate(stream: DetectedStream) {
        val existingIndex = _streams.toList().indexOfFirst { it.url == stream.url }
        val updated = if (existingIndex >= 0) {
            // Update existing entry rather than appending
            val list = _streams.toList()
            val updatedStream = stream.copy(detectedAt = System.currentTimeMillis())
            val newList = list.toMutableList()
            newList[existingIndex] = updatedStream
            _streams.clear()
            _streams.addAll(newList)
            updatedStream
        } else {
            _streams.add(stream)
            stream
        }

        // Limit retained stream history
        val all = _streams.toList()
        if (all.size > MAX_STREAMS) {
            _streams.clear()
            _streams.addAll(all.takeLast(MAX_STREAMS))
        }

        _state.value = _streams.toList()
    }

    fun updateStatus(url: String, status: String, error: String? = null) {
        val list = _streams.toList()
        val index = list.indexOfFirst { it.url == url }
        if (index >= 0) {
            val updated = list[index].copy(status = status, error = error)
            _streams.clear()
            list.forEachIndexed { idx, s ->
                _streams.add(if (idx == index) updated else s)
            }
            _state.value = _streams.toList()
        }
    }

    fun clearOld(maxAgeMs: Long = 5 * 60 * 1000L) {
        val now = System.currentTimeMillis()
        val recent = _streams.filter { now - it.detectedAt < maxAgeMs }
        _streams.clear()
        recent.forEach { _streams.add(it) }
        _state.value = recent
    }
}

@Composable
fun DetectedStreamCard(stream: DetectedStream) {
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
        }
    }
}

@Composable
fun BridgeApp() {
    val context = LocalContext.current
    var isRunning by remember { mutableStateOf(false) }
    var authToken by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("Initializing...") }

    // Auto-start the foreground service when the app launches
    DisposableEffect(Unit) {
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
            .verticalScroll(rememberScrollState())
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
                    DetectedStreamsSection()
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
