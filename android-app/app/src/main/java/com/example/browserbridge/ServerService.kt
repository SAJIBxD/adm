package com.example.browserbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Foreground service that hosts the HTTP server so it keeps running
 * when the app UI is closed or minimized.
 *
 * All HTTP server creation and lifecycle management lives here.
 * Clients (MainActivity) bind via the local Binder to start/stop the server.
 */
class ServerService : Service() {

    companion object {
        const val CHANNEL_ID = "browser_bridge_channel"
        const val NOTIFICATION_ID = 1001
        const val TAG = "BrowserBridge"
        const val ACTION_START_SERVER = "com.example.browserbridge.action.START_SERVER"
        const val ACTION_STOP_SERVER = "com.example.browserbridge.action.STOP_SERVER"
    }

    /** Binder for clients to interact with the service. */
    inner class LocalBinder : Binder() {
        fun getService(): ServerService = this@ServerService
    }

    private val binder = LocalBinder()

    /** The HTTP server instance, owned entirely by this service. */
    private var httpServer: HttpServer? = null

    override fun onCreate() {
        super.onCreate()
        android.util.Log.i(TAG, "ServerService onCreate")
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        android.util.Log.i(TAG, "ServerService onStartCommand")
        when {
            intent?.action == ACTION_START_SERVER -> {
                val port = intent.getIntExtra("port", 8765)
                startServer(port)
            }
            intent?.action == ACTION_STOP_SERVER -> {
                stopServer()
            }
            else -> {
                // No explicit action: ensure service stays running (START_STICKY)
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
            return httpServer!!.authToken
        }

        val server = HttpServer(this, port)
        server.start()
        httpServer = server

        val notification = buildNotification(server.authToken, port)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            @Suppress("DEPRECATION")
            startForeground(NOTIFICATION_ID, notification)
        }

        android.util.Log.i(TAG, "Server started on port $port, token=${server.authToken.takeLast(8)}…")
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

    private fun buildNotification(authToken: String, port: Int): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(this, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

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

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Browser Bridge",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps the local HTTP server alive"
        }
        val nm = ContextCompat.getSystemService(this, NotificationManager::class.java)
        nm?.createNotificationChannel(channel)
    }
}
