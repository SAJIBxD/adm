package com.example.browserbridge

import android.app.Application

class BrowserBridgeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Initialize any components here
        android.util.Log.i("BrowserBridge", "BrowserBridge Application started")
    }
}