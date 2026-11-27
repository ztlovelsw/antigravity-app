package com.antigravity.remote

import android.app.Application
import com.antigravity.remote.service.ActiveSessionIslandService

class AntigravityApp : Application() {
    override fun onCreate() {
        super.onCreate()
        ActiveSessionIslandService.ensureChannels(this)
    }
}
