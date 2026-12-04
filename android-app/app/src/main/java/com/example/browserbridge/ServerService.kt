package com.example.browserbridge

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.example.browserbridge.database.DownloadJobEntity
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Android Service that hosts the NanoHTTPD server for the Browser Bridge.
 * - Bound exclusively to 127.0.0.1:8765
 * - Foreground service with dataSync type (API 34+) for persistence
 * - Handles pairing flow with Firefox Android extension
 * - Provides accessor methods for auth token and server port
 */
class ServerService : Service() {

    /** Application-scoped download manager (Room-backed); owned by the app singleton. */
    private val downloadManager: DownloadManager by lazy {
        DownloadManager.getInstance(this)
    }

    /** Collects job-state changes while any download is active to drive the notification. */
    private var jobsObserver: Job? = null

    /** Job ids already rendered at their current progress — avoids notification spam. */
    private var lastNotifiedSnapshot: Map<String, Pair<String, Int>> = emptyMap()

    companion object {
        const val CHANNEL_ID = "browser_bridge_channel"
        const val PAIRING_CHANNEL_ID = "browser_bridge_pairing_channel"
        const val NOTIFICATION_ID = 1001
        const val PAIRING_NOTIFICATION_ID = 1002
        const val TAG = "BrowserBridge"
        const val ACTION_START_SERVER = "com.example.browserbridge.action.START_SERVER"
        const val ACTION_STOP_SERVER = "com.example.browserbridge.action.STOP_SERVER"
        const val ACTION_PAIRING_REQUEST = "com.example.browserbridge.action.PAIRING_REQUEST"
        const val EXTRA_PAIRING_NONCE = "com.example.browserbridge.extra.PAIRING_NONCE"
        const val ACTION_PAIRING_APPROVE = "com.example.browserbridge.action.PAIRING_APPROVE"
        const val ACTION_PAIRING_REJECT = "com.example.browserbridge.action.PAIRING_REJECT"

        /** Job statuses that render as active in the foreground notification. */
        val ACTIVE_JOB_STATUSES = setOf(DownloadManager.STATUS_QUEUED, DownloadManager.STATUS_RUNNING)
    }

    /** Binder for clients to interact with the service. */
    inner class LocalBinder : Binder() {
        fun getService(): ServerService = this@ServerService
    }

    private val binder = LocalBinder()

    /** Service-lifetime coroutine scope for observing job state. */
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** The HTTP server instance, owned entirely by this service. */
    private var httpServer: HttpServer? = null

    override fun onCreate() {
        super.onCreate()
        android.util.Log.i(TAG, "ServerService onCreate")
        createNotificationChannel()
        observeDownloadJobs()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        android.util.Log.i(TAG, "ServerService onStartCommand")
        when (intent?.action) {
            ACTION_START_SERVER -> {
                val port = intent.getIntExtra("port", 8765)
                startServer(port)
            }
            ACTION_STOP_SERVER -> stopServer()
            ACTION_PAIRING_REQUEST -> {
                // Pairing request path kept for explicit startService callers
                // (tests, UI). The normal HTTP path invokes the callback directly.
                intent.getStringExtra(EXTRA_PAIRING_NONCE)?.let { showPairingNotification(it) }
            }
            ACTION_PAIRING_APPROVE -> {
                val nonce = intent.getStringExtra(EXTRA_PAIRING_NONCE)
                if (nonce != null && httpServer?.approvePairingNonce(nonce) == true) {
                    android.util.Log.i(TAG, "Pairing approved by user for nonce: $nonce")
                } else {
                    android.util.Log.w(TAG, "Pairing approve ignored — nonce missing, expired, or not pending")
                }
                dismissPairingNotification()
            }
            ACTION_PAIRING_REJECT -> {
                httpServer?.invalidatePairingNonce()
                android.util.Log.i(TAG, "Pairing rejected by user")
                dismissPairingNotification()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder {
        android.util.Log.i(TAG, "ServerService onBind")
        return binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        android.util.Log.i(TAG, "ServerService onUnbind")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        android.util.Log.i(TAG, "ServerService onDestroy")
        serviceScope.cancel()
        stopServer()
    }

    /** Start the HTTP server and promote this service to foreground. */
    fun startServer(port: Int = 8765): String {
        if (httpServer != null && httpServer!!.isRunning) {
            android.util.Log.w(TAG, "Server already running")
            return ""
        }

        val server = HttpServer(
            context = this,
            port = port,
            onPairingRequested = { nonce -> showPairingNotification(nonce) }
        )
        server.start()
        httpServer = server

        // Recovery: re-enqueue jobs left QUEUED/RUNNING by process death.
        // Room rows persisted before the workers launched make this safe.
        serviceScope.launch {
            try {
                downloadManager.restorePendingJobs()
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Download job restore failed", e)
            }
        }

        val notification = buildNotification(server.serverPort)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        android.util.Log.i(TAG, "Server started on port $port")
        return server.authToken
    }

    /** Stop the HTTP server and demote this service from foreground. */
    fun stopServer() {
        httpServer?.stop()
        httpServer = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        android.util.Log.i(TAG, "Server and service stopped")
    }

    /** Returns the running server, or null if not started. */
    fun getServer(): HttpServer? = httpServer

    /** Returns true if the server is currently running. */
    fun isServerRunning(): Boolean = httpServer != null && httpServer!!.isRunning

    /** Get port from the server. */
    fun getServerPort(): Int {
        return httpServer?.serverPort ?: 8765
    }

    private fun buildNotification(port: Int, activeJobs: List<DownloadJobEntity> = emptyList()): android.app.Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = android.app.PendingIntent.getActivity(this, 0, intent,
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Browser Bridge Active")
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOnlyAlertOnce(true)

        val running = activeJobs.filter { it.status == DownloadManager.STATUS_RUNNING }
        if (running.isEmpty()) {
            builder.setContentText("HTTP server on 127.0.0.1:$port")
        } else {
            // Determinate bar for the first running job; header counts the rest.
            val first = running.first()
            val total = first.totalSegments
            if (total > 0) {
                builder.setProgress(total, first.completedSegments.coerceAtMost(total), false)
            } else {
                builder.setProgress(0, 0, true)
            }
            val label = when (first.phase) {
                "REMUXING" -> "Remuxing"
                "ANALYZING" -> "Preparing"
                else -> "Downloading"
            }
            val detail = if (total > 0) " (${first.completedSegments}/$total)" else ""
            val extra = if (running.size > 1) " +${running.size - 1} more" else ""
            builder.setContentText("$label$detail$extra")
        }
        return builder.build()
    }

    /**
     * Reposts the foreground notification whenever active download jobs change
     * (status or segment progress). Emits only when the visible summary
     * actually differs — segment callbacks arrive frequently.
     */
    private fun observeDownloadJobs() {
        jobsObserver = serviceScope.launch {
            downloadManager.jobs.collect { jobs ->
                val active = jobs.filter { it.status in ACTIVE_JOB_STATUSES }
                val summary = active.associate { job ->
                    job.id to (job.status to job.completedSegments)
                }
                if (summary == lastNotifiedSnapshot) return@collect
                lastNotifiedSnapshot = summary
                if (httpServer?.isRunning == true) {
                    val nm = getSystemService(NotificationManager::class.java)
                    nm.notify(NOTIFICATION_ID, buildNotification(getServerPort(), active))
                }
            }
        }
    }

    /**
     * Show a pairing approval notification with Approve/Reject action buttons.
     * Buttons deliver startService intents to this service (explicit component) —
     * there is no BroadcastReceiver, so getBroadcast would be silently dead.
     * Safe to call from the NanoHTTPD worker thread that handled /pair/init.
     */
    fun showPairingNotification(nonce: String) {
        // Approve action
        val approveIntent = Intent(this, ServerService::class.java).apply {
            action = ACTION_PAIRING_APPROVE
            putExtra(EXTRA_PAIRING_NONCE, nonce)
        }
        val approvePendingIntent = android.app.PendingIntent.getService(
            this,
            nonce.hashCode(),
            approveIntent,
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
        )

        // Reject action
        val rejectIntent = Intent(this, ServerService::class.java).apply {
            action = ACTION_PAIRING_REJECT
            putExtra(EXTRA_PAIRING_NONCE, nonce)
        }
        val rejectPendingIntent = android.app.PendingIntent.getService(
            this,
            nonce.hashCode() + 1,
            rejectIntent,
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
        )

        // Tapping the notification body opens the app (fallback if buttons are cramped)
        val contentIntent = Intent(this, MainActivity::class.java)
        val contentPendingIntent = android.app.PendingIntent.getActivity(
            this,
            nonce.hashCode() + 2,
            contentIntent,
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(this, PAIRING_CHANNEL_ID)
            .setContentTitle("Browser Bridge — Pairing Request")
            .setContentText("A Firefox extension is requesting access. Approve or reject?")
            .setSmallIcon(android.R.drawable.ic_menu_agenda)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(contentPendingIntent)
            .setAutoCancel(true)
            .addAction(android.R.drawable.ic_menu_compass, "Approve", approvePendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Reject", rejectPendingIntent)
            .build()

        val nm = getSystemService(NotificationManager::class.java) as NotificationManager
        nm.notify(PAIRING_NOTIFICATION_ID, notification)
        android.util.Log.i(TAG, "Pairing notification shown for nonce: $nonce")
    }

    /** Cancel the pairing notification (used after an in-app Approve/Reject). */
    fun dismissPairingNotification() {
        val nm = getSystemService(NotificationManager::class.java) as NotificationManager
        nm.cancel(PAIRING_NOTIFICATION_ID)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Browser Bridge",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps the local HTTP server alive"
        }
        // High importance so the pairing prompt presents as a heads-up on Android 8+
        val pairingChannel = NotificationChannel(
            PAIRING_CHANNEL_ID,
            "Pairing Requests",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Prompts to approve or reject browser pairing requests"
        }
        nm.createNotificationChannel(channel)
        nm.createNotificationChannel(pairingChannel)
    }
}
