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
import androidx.compose.runtime.setValue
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
    val streams: List<DetectedStream> by detectedStreams.streams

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
    val status: String = "analyzing"
)

object DetectedStreamStore {
    private val _streams = ConcurrentLinkedQueue<DetectedStream>()
    private val _state = MutableStateFlow<List<DetectedStream>>(emptyList())

    val streams: StateFlow<List<DetectedStream>> = _state.asStateFlow()

    fun addOrUpdate(stream: DetectedStream) {
        _streams.add(stream)
        _state.value = _streams.toList()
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
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        colors = CardDefaults.colors(
            defaultContainerColor = MaterialTheme.colorScheme.surface,
            pressedContainerColor = MaterialTheme.colorScheme.surface
        )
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
                        .map { r -> "${r.width}x${r.height}" }
                        .distinct()
                    if (resolutions.isNotEmpty()) {
                        Text(
                            text = "Res: ${resolutions.joinToString(", ")}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            textAlign = TextAlign.End
                        )
                    }
                }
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
    var message by remember { mutableStateOf("Tap Start Integration to begin") }

    // Bind to ServerService so startServer() runs on the Service's main thread
    val connection = remember {
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {}
            override fun onServiceDisconnected(name: ComponentName?) {}
        }
    }

    DisposableEffect(Unit) {
        val intent = Intent(context, ServerService::class.java)
        context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        onDispose {
            try {
                context.unbindService(connection)
            } catch (_: Exception) {}
        }
    }

    Button(
        onClick = {
            if (isRunning) {
                try {
                    ServerService.server?.stop()
                    ServerService.server = null
                    isRunning = false
                    authToken = ""
                    message = "Server stopped"
                } catch (e: Exception) {
                    message = "Error stopping: ${e.message}"
                }
            } else {
                try {
                    val httpServer = HttpServer(8765)
                    httpServer.start()
                    ServerService.server = httpServer
                    authToken = httpServer.authToken
                    isRunning = true
                    message = "Server running on 127.0.0.1:8765\nToken: $authToken"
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

    Spacer(modifier = Modifier.height(12.dp))

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(text = message, style = MaterialTheme.typography.bodyMedium)
            if (isRunning && authToken.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Auth Token:\n$authToken",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Use this token in Firefox extension popup.\n" +
                        "Test: GET http://127.0.0.1:8765/health",
                    style = MaterialTheme.typography.labelSmall
                )
                Spacer(modifier = Modifier.height(16.dp))
                DetectedStreamsSection()
            }
        }
    }

    Spacer(modifier = Modifier.height(16.dp))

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
