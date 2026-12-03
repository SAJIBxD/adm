package com.example.browserbridge

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.Binder
import android.os.IBinder
import android.app.NotificationChannel
import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import java.util.UUID

/**
 * Android Service that hosts the NanoHTTPD server for the Browser Bridge.
 * - Bound exclusively to 127.0.0.1:8765
 * - Foreground service with dataSync type (API 34+) for persistence
 * - Handles pairing flow with Firefox Android extension
 * - Provides accessor methods for auth token and server port
 */
class ServerService : Service() {

    companion object {
        const val CHANNEL_ID = "browser_bridge_channel"
        const val NOTIFICATION_ID = 1001
        const val TAG = "BrowserBridge"
        const val ACTION_START_SERVER = "com.example.browserbridge.action.START_SERVER"
        const val ACTION_STOP_SERVER = "com.example.browserbridge.action.STOP_SERVER"
        const val ACTION_PAIRING_REQUEST = "com.example.browserbridge.action.PAIRING_REQUEST"
        const val ACTION_PAIRING_RESULT = "com.example.browserbridge.action.PAIRING_RESULT"
        const val EXTRA_CREDENTIAL = "com.example.browserbridge.extra.CREDENTIAL"
        const val EXTRA_PAIRING_NONCE = "com.example.browserbridge.extra.PAIRING_NONCE"
        const val ACTION_PAIRING_APPROVE = "com.example.browserbridge.action.PAIRING_APPROVE"
        const val ACTION_PAIRING_REJECT = "com.example.browserbridge.action.PAIRING_REJECT"
    }

    /** Binder for clients to interact with the service. */
    inner class LocalBinder : Binder() {
        fun getService(): ServerService = this@ServerService
    }

    private val binder = LocalBinder()

    /** The HTTP server instance, owned entirely by this service. */
    private var httpServer: HttpServer? = null

    /** The stored credential from pairing flow. */
    private var storedCredential: String = ""

    override fun onCreate() {
        super.onCreate()
        android.util.Log.i(TAG, "ServerService onCreate")
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        android.util.Log.i(TAG, "ServerService onStartCommand")
        when {
            intent?.action == ACTION_START_SERVER -> {
                val port = intent?.getIntExtra("port", 8765) ?: 8765
                startServer(port)
            }
            intent?.action == ACTION_STOP_SERVER -> {
                stopServer()
            }
            intent?.action == ACTION_PAIRING_REQUEST -> {
                // New pairing request — show approval notification
                val nonce = intent?.getStringExtra(EXTRA_PAIRING_NONCE)
                if (nonce != null) {
                    showPairingNotification(nonce)
                } else {
                    // Legacy path: direct credential provision
                    val credential = intent?.getStringExtra(EXTRA_CREDENTIAL)
                    if (credential != null) {
                        storeProvisionedCredential(credential)
                        val broadcast = Intent(ACTION_PAIRING_RESULT).apply {
                            putExtra(EXTRA_CREDENTIAL, credential)
                        }
                        LocalBroadcastManager.getInstance(this).sendBroadcast(broadcast)
                    }
                }
            }
            intent?.action == ACTION_PAIRING_APPROVE -> {
                val nonce = intent.getStringExtra(EXTRA_PAIRING_NONCE)
                if (nonce != null) {
                    httpServer?.approvePairingNonce(nonce)
                    android.util.Log.i(TAG, "Pairing approved for nonce: $nonce")
                }
            }
            intent?.action == ACTION_PAIRING_REJECT -> {
                httpServer?.invalidatePairingNonce()
                android.util.Log.i(TAG, "Pairing rejected")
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
        stopServer()
    }

    /** Start the HTTP server and promote this service to foreground. */
    fun startServer(port: Int = 8765): String {
        if (httpServer != null && httpServer!!.isRunning) {
            android.util.Log.w(TAG, "Server already running")
            return ""
        }

        val server = HttpServer(this, port)
        server.start()
        httpServer = server

        val notification = buildNotification(server.authToken, server.serverPort)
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
        stopForeground(true)
        stopSelf()
        android.util.Log.i(TAG, "Server and service stopped")
    }

    /** Returns the running server, or null if not started. */
    fun getServer(): HttpServer? = httpServer

    /** Returns true if the server is currently running. */
    fun isServerRunning(): Boolean = httpServer != null && httpServer!!.isRunning

    /** Start the pairing flow by delegating to the server's PairingManager. */
    fun startPairingFlow(): String {
        return httpServer?.generatePairingNonce() ?: UUID.randomUUID().toString()
    }

    /** Store the credential that the extension obtains after successful pairing. */
    fun storeProvisionedCredential(credential: String) {
        // Store credential reference via HttpServer's method
        httpServer?.credentialStore(credential)
        // Also update our local store
        storedCredential = credential
        android.util.Log.i(TAG, "Credential provisioned via pairing flow")
    }

    /** Get the current auth token (for UI display). */
    fun getAuthToken(): String {
        return if (storedCredential.isNotEmpty()) storedCredential else ""
    }

    /** Get port from the server. */
    fun getServerPort(): Int {
        return httpServer?.serverPort ?: 8765
    }

    private fun buildNotification(authToken: String, port: Int): android.app.Notification {
        val intent = Intent(this, android.app.Activity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = android.app.PendingIntent.getActivity(this, 0, intent,
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Browser Bridge Active")
            .setContentText("HTTP server on 127.0.0.1:$port")
            .setSubText("Auth: …${authToken.takeLast(6)}")
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    /** Show a pairing approval notification with approve/reject action buttons. */
    fun showPairingNotification(nonce: String) {
        // Approve action
        val approveIntent = Intent(ACTION_PAIRING_APPROVE).apply {
            putExtra(EXTRA_PAIRING_NONCE, nonce)
        }
        val approvePendingIntent = android.app.PendingIntent.getBroadcast(
            this,
            nonce.hashCode(),
            approveIntent,
            android.app.PendingIntent.FLAG_IMMUTABLE
        )

        // Reject action
        val rejectIntent = Intent(ACTION_PAIRING_REJECT).apply {
            putExtra(EXTRA_PAIRING_NONCE, nonce)
        }
        val rejectPendingIntent = android.app.PendingIntent.getBroadcast(
            this,
            (nonce.hashCode() + 1),
            rejectIntent,
            android.app.PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Browser Bridge — Pairing Request")
            .setContentText("A Firefox extension is requesting access. Tap to approve or reject.")
            .setSmallIcon(android.R.drawable.ic_menu_agenda)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(false)
            .addAction(android.R.drawable.ic_menu_compass, "Approve", approvePendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Reject", rejectPendingIntent)
            .build()

        val nm = getSystemService(NotificationManager::class.java) as NotificationManager
        nm.notify(NOTIFICATION_ID + 1, notification)
        android.util.Log.i(TAG, "Pairing notification shown for nonce: $nonce")
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Browser Bridge",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps the local HTTP server alive"
        }
        val nm = getSystemService(NotificationManager::class.java) as NotificationManager
        nm.createNotificationChannel(channel)
    }
}