package dev.avinas.spotiskip

import android.app.Application

class SpotiskipApp : Application() {
    override fun onCreate() {
        super.onCreate()
        PairingService.createChannel(this)
        // If a previous process died while the mute fallback was active, do not leave the phone
        // silent. The watcher re-mutes if an ad is still running.
        Muter.restoreIfNeeded(this, "app start")
        runCatching { AdbClient.ensureConfigured(this) }
            .onFailure { Store.log(this, "ADB key init failed: ${it.javaClass.simpleName}: ${it.message}") }
    }
}
