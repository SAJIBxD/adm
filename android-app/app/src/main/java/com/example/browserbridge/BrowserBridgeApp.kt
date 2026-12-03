package com.example.browserbridge

import android.app.Application
import com.example.browserbridge.database.BridgeDatabase

class BrowserBridgeApp : Application() {
    val database: BridgeDatabase by lazy { BridgeDatabase.getDatabase(this) }

    override fun onCreate() {
        super.onCreate()
        android.util.Log.i("BrowserBridge", "BrowserBridge Application started")
    }
}