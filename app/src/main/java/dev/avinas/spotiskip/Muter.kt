package dev.avinas.spotiskip

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper

/**
 * Mute fallback: turns the phone's media stream down to 0 and puts it back when the break ends.
 * Only used when the ADB skip is unavailable or failed, and for cases where skipping is not safe
 * (e.g. Spotify is playing on a Connect/Cast device). A safety timeout restores the volume even if
 * the listener dies mid-break.
 */
object Muter {
    private const val SAFETY_TIMEOUT_MS = 120_000L

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var appContext: Context? = null
    private val restoreTask = Runnable {
        appContext?.let { restoreIfNeeded(it, "safety timeout") }
    }

    @Synchronized
    fun mute(ctx: Context, reason: String) {
        val app = ctx.applicationContext
        appContext = app
        val already = Store.savedVolume(app)
        if (already >= 0) {
            scheduleRestore()
            return
        }
        val am = app.getSystemService(AudioManager::class.java)
        if (am == null) {
            Store.log(app, "Mute failed: no AudioManager")
            return
        }
        val current = try { am.getStreamVolume(AudioManager.STREAM_MUSIC) } catch (t: Throwable) { -1 }
        if (current < 0) {
            Store.log(app, "Mute failed: cannot read media volume")
            return
        }
        if (current == 0) {
            Store.log(app, "Mute fallback: media volume already 0 ($reason)")
            return
        }
        try {
            am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            Store.setSavedVolume(app, current)
            scheduleRestore()
            Store.log(app, "Muted ad ($reason, volume was $current)")
        } catch (t: Throwable) {
            Store.log(app, "Mute failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    @Synchronized
    fun restoreIfNeeded(ctx: Context, reason: String = "") {
        val app = ctx.applicationContext
        val saved = Store.savedVolume(app)
        if (saved < 0) return
        main.removeCallbacks(restoreTask)
        try {
            val am = app.getSystemService(AudioManager::class.java)
            am?.setStreamVolume(AudioManager.STREAM_MUSIC, saved, 0)
            Store.log(app, "Volume restored to $saved" + if (reason.isNotEmpty()) " ($reason)" else "")
        } catch (t: Throwable) {
            Store.log(app, "Restore volume failed: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            Store.setSavedVolume(app, -1)
        }
    }

    private fun scheduleRestore() {
        main.removeCallbacks(restoreTask)
        main.postDelayed(restoreTask, SAFETY_TIMEOUT_MS)
    }
}
