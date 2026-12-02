package com.example.browserbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Foreground service that hosts the HTTP server so it keeps running
 * when the app UI is closed or minimized.
 */
class ServerService : Service() {

    companion object {
        const val CHANNEL_ID = "browser_bridge_channel"
        const val NOTIFICATION_ID = 1001
        const val TAG = "BrowserBridge"

        // Exposed for the Activity to call
        @JvmStatic var server: HttpServer? = null
            set

        /** Convenience for MainActivity to stop the running server. */
        fun stopIntegration() {
            val svc = ServerService()
            svc.stopServer()
            server = null
        }
    }

    override fun onCreate() {
        super.onCreate()
        android.util.Log.i(TAG, "ServerService onCreate")
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        android.util.Log.i(TAG, "ServerService onStartCommand")
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        android.util.Log.i(TAG, "ServerService onDestroy")
        stopServer()
    }

    /** Start the HTTP server and promote this service to foreground. */
    fun startServer(port: Int = 8765): String {
        val existing = server
        if (existing != null && existing.isRunning) {
            android.util.Log.w(TAG, "Server already running")
            return existing.authToken
        }

        val httpServer = HttpServer(port)
        httpServer.start()
        server = httpServer

        val notification = buildNotification(httpServer.authToken, port)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            @Suppress("DEPRECATION")
            startForeground(NOTIFICATION_ID, notification)
        }

        android.util.Log.i(TAG, "Server started on port $port, token=${httpServer.authToken.takeLast(8)}…")
        return httpServer.authToken
    }

    /** Stop the HTTP server and demote this service from foreground. */
    fun stopServer() {
        val httpServer = server
        if (httpServer != null && httpServer.isRunning) {
            httpServer.stop()
            server = null
        }
        stopForeground(true)
        stopSelf()
        android.util.Log.i(TAG, "Server and service stopped")
    }

    private fun buildNotification(authToken: String, port: Int): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Browser Bridge Active")
            .setContentText("HTTP server on 127.0.0.1:$port")
            .setSubText("Auth: …${authToken.takeLast(6)}")
            .setSmallIcon(android.R.drawable.ic_menu_manage)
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
