package dev.avinas.spotiskip

import android.content.ComponentName
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.provider.Settings
import java.util.concurrent.Executors

/**
 * Watches Spotify's media session. Notification access (the permission the user grants to this
 * listener) is also what makes getActiveSessions() allowed on Android 11.
 *
 * When an ad break starts playing: try the ADB skip; if the skip fails or the ad survives it
 * (or the phone is offline / not paired), mute the media stream until the ad marker goes away.
 */
class AdWatcherService : NotificationListenerService() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "spotiskip-worker").apply { isDaemon = true }
    }

    private var sessionManager: MediaSessionManager? = null
    private lateinit var listenerComponent: ComponentName
    private val tracked = mutableListOf<Tracked>()
    private var wifiDebugObserver: android.database.ContentObserver? = null
    private var lastWifiDebugWarnAt = 0L
    private var lastWatcherLogAt = 0L

    @Volatile private var skipInFlight = false
    @Volatile private var lastSkipAt = 0L
    private var lastAdState = false
    private var lastAdKey: String? = null
    private var lastMuteLoggedForAd = false
    private var lastLogKey: String? = null
    private var lastLogAt = 0L
    private var lastMetaSignature: String? = null
    private var resyncTick = 0
    @Volatile private var spotifyActive = false
    @Volatile private var dirty = true

    private data class Tracked(val controller: MediaController, val callback: MediaController.Callback)

    private val activeListener = MediaSessionManager.OnActiveSessionsChangedListener {
        syncControllers()
        dirty = true
        evaluate("sessions changed")
    }

    private val heartbeat = object : Runnable {
        override fun run() {
            // When Spotify is not active, poll slowly to save battery.
            // Session callbacks/onActiveSessionsChanged will wake evaluation when Spotify starts.
            if (!spotifyActive) {
                syncControllers()
                if (dirty) evaluate("idle tick")
                main.postDelayed(this, IDLE_POLL_MS)
                return
            }
            // Resync the controller list every ~4s in case a callback was missed.
            if (++resyncTick >= RESYNC_TICKS) {
                resyncTick = 0
                syncControllers()
                dirty = true
            }
            // Evaluate on callbacks (dirty) or periodic fallback; avoids constant parsing.
            if (dirty) evaluate("tick")
            else if (resyncTick % 4 == 0) evaluate("tick") // 1s fallback while active
            main.postDelayed(this, POLL_MS)
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        val sm = getSystemService(MediaSessionManager::class.java)
        sessionManager = sm
        listenerComponent = ComponentName(this, AdWatcherService::class.java)
        try {
            sm?.addOnActiveSessionsChangedListener(activeListener, listenerComponent, main)
        } catch (t: Throwable) {
            Store.log(this, "Watcher start failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        try {
            syncControllers()
        } catch (t: Throwable) {
            Store.log(this, "Watcher sync failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        startWifiDebugObserver()
        main.removeCallbacks(heartbeat)
        evaluate("connected")
        main.post(heartbeat)
        val now = System.currentTimeMillis()
        if (now - lastWatcherLogAt > 60_000L) {
            Store.log(this, "Watcher connected")
            lastWatcherLogAt = now
        }
        checkWifiDebugging("watcher connected")
    }

    override fun onListenerDisconnected() {
        main.removeCallbacks(heartbeat)
        stopWifiDebugObserver()
        teardownControllers()
        Muter.restoreIfNeeded(this, "watcher disconnected")
        val now = System.currentTimeMillis()
        if (now - lastWatcherLogAt > 60_000L) {
            Store.log(this, "Watcher disconnected")
            lastWatcherLogAt = now
        }
        // Ask system to rebind (helps after transient kills).
        runCatching { requestRebind(ComponentName(this, AdWatcherService::class.java)) }
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        main.removeCallbacks(heartbeat)
        stopWifiDebugObserver()
        sessionManager?.let { sm ->
            runCatching { sm.removeOnActiveSessionsChangedListener(activeListener) }
        }
        teardownControllers()
        Muter.restoreIfNeeded(this, "watcher destroyed")
        worker.shutdownNow()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        // Deliberately no-op: media session callbacks carry everything we use.
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {}

    private fun syncControllers() {
        val sm = sessionManager ?: return
        val sessions = try {
            sm.getActiveSessions(listenerComponent)
        } catch (t: Throwable) {
            return
        }
        val spotify = sessions.filter { it.packageName == AdbClient.SPOTIFY }
        val existing = tracked.map { it.controller.sessionToken }.toSet()
        val wanted = spotify.map { it.sessionToken }.toSet()
        if (existing == wanted && tracked.size == wanted.size) {
            spotifyActive = spotify.isNotEmpty()
            return
        }

        teardownControllers()
        spotifyActive = spotify.isNotEmpty()
        for (c in spotify) {
            val cb = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) { dirty = true; evaluate("state") }
                override fun onMetadataChanged(metadata: MediaMetadata?) { dirty = true; evaluate("metadata") }
                override fun onSessionDestroyed() {
                    main.post { dirty = true; syncControllers(); evaluate("destroyed") }
                }
            }
            runCatching {
                c.registerCallback(cb, main)
                tracked += Tracked(c, cb)
            }
        }
    }

    private fun teardownControllers() {
        for (t in tracked) {
            runCatching { t.controller.unregisterCallback(t.callback) }
        }
        tracked.clear()
    }

    private fun evaluate(trigger: String) {
        dirty = false
        val app = applicationContext
        if (!Store.isEnabled(app)) {
            if (lastAdState) {
                lastAdState = false
                lastAdKey = null
                Muter.restoreIfNeeded(app, "disabled")
            }
            return
        }

        var playingAd: AdInfo? = null
        var anyAd = false
        if (tracked.isEmpty()) {
            if (lastAdState) {
                lastAdState = false
                lastAdKey = null
                lastMuteLoggedForAd = false
                Muter.restoreIfNeeded(app, "no session")
            }
            return
        }
        for (t in tracked) {
            val c = t.controller
            val state = c.playbackState?.state ?: PlaybackState.STATE_NONE
            val md = c.metadata
            val ad = isAd(md)
            if (ad != null) anyAd = true
            val playing = state == PlaybackState.STATE_PLAYING ||
                state == PlaybackState.STATE_BUFFERING ||
                state == PlaybackState.STATE_CONNECTING
            if (ad != null && playing && playingAd == null) playingAd = ad
        }

        if (playingAd == null) {
            if (lastAdState) {
                Store.log(app, "Ad marker gone")
            }
            lastAdState = false
            lastAdKey = null
            lastMuteLoggedForAd = false
            // Only restore once no ad marker is present at all; if paused on an ad we keep the
            // mute so resuming cannot leak a few seconds of ad audio.
            if (!anyAd) Muter.restoreIfNeeded(app, "ad ended")
            return
        }

        val ad = playingAd
        val adKey = ad.key
        val now = System.currentTimeMillis()
        if (!lastAdState || lastAdKey != adKey) {
            Store.log(app, "Ad playing: ${ad.describe}")
        }
        lastAdState = true
        lastAdKey = adKey

        // Keep logs from spamming every poll while an ad sits there.
        fun logOnce(msg: String) {
            if (lastLogKey != msg || now - lastLogAt > 15_000) {
                Store.log(app, msg)
                lastLogKey = msg
                lastLogAt = now
            }
        }

        if (ad.remote) {
            logOnce("Ad is on remote playback — not force-stopping Spotify")
            if (!lastMuteLoggedForAd) {
                lastMuteLoggedForAd = true
                Muter.mute(app, "remote playback ad")
            }
            return
        }

        if (!Store.isSkipMode(app)) {
            if (!lastMuteLoggedForAd) {
                lastMuteLoggedForAd = true
                Muter.mute(app, "ad detected (mute-only mode)")
            }
            return
        }

        if (skipInFlight) {
            // Don't leave the ad audible while the skip is still running.
            val sinceSkip = now - lastSkipAt
            if (sinceSkip > 1200 && !lastMuteLoggedForAd) {
                lastMuteLoggedForAd = true
                Muter.mute(app, "mute guard while skip in progress")
            }
            return
        }

        val sinceSkip = now - lastSkipAt
        if (lastSkipAt > 0 && sinceSkip < SKIP_COOLDOWN_MS) {
            // The skip ran recently but an ad is still on screen/playing. Wait a moment for the
            // restart to settle, then fall back to mute if it is still an ad.
            if (sinceSkip > SKIP_SETTLE_MS && !lastMuteLoggedForAd) {
                lastMuteLoggedForAd = true
                Muter.mute(app, "ad remained after skip")
            }
            return
        }

        // Skip first.
        skipInFlight = true
        lastSkipAt = now
        Store.log(app, "Skipping ad via ADB (${ad.short})")
        worker.execute {
            val result = SkipEngine.skip(app)
            main.post {
                skipInFlight = false
                Store.log(app, if (result.ok) "Skip: ${result.detail}" else "Skip failed: ${result.detail}")
                if (!result.ok) {
                    // The skip did not happen; mute right away while the ad is still playing.
                    if (lastAdState) Muter.mute(app, "skip unavailable")
                } else {
                    lastMuteLoggedForAd = false
                }
                evaluate("after skip")
            }
        }
    }

    private data class AdInfo(val key: String, val describe: String, val short: String, val remote: Boolean)

    private fun isAd(md: MediaMetadata?): AdInfo? {
        if (md == null) return null
        val keysSig = md.keySet().joinToString(",")
        val titleNow = md.getString(MediaMetadata.METADATA_KEY_TITLE)
        val adFlag = if (md.containsKey(ADVERTISEMENT_KEY)) md.getLong(ADVERTISEMENT_KEY) else -1L
        val debugSig = "$titleNow|$adFlag"
        if (debugSig != lastMetaSignature) {
            lastMetaSignature = debugSig
            Log.d(TAG, "Meta title=$titleNow $ADVERTISEMENT_KEY=$adFlag keys=$keysSig")
        }
        var marker = false
        val strings = ArrayList<String>()

        fun inspect(key: String?, value: Any?) {
            if (key == null) return
            val k = key.lowercase()
            if (value == null) return
            if (value is Bundle) return
            val text = value.toString()
            if (text.contains("spotify:ad:", ignoreCase = true) ||
                text.contains("spotify%3Aad", ignoreCase = true)
            ) marker = true
            if (k.contains("advert") || k.contains("is_ad") || k.endsWith(".ad")) {
                if (value == true || text.equals("true", true) || text == "1" ||
                    (value is Number && value.toInt() != 0)
                ) marker = true
            }
            if (k.contains("active_playback_local") && (value == false || text.equals("false", true))) {
                // Handled separately below.
            }
            strings += "$key=$text"
        }

        inspect(MediaMetadata.METADATA_KEY_TITLE, md.getString(MediaMetadata.METADATA_KEY_TITLE))
        inspect(MediaMetadata.METADATA_KEY_ALBUM, md.getString(MediaMetadata.METADATA_KEY_ALBUM))
        inspect(MediaMetadata.METADATA_KEY_ARTIST, md.getString(MediaMetadata.METADATA_KEY_ARTIST))
        inspect(MediaMetadata.METADATA_KEY_ALBUM_ARTIST, md.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST))
        inspect(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, md.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE))
        inspect(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, md.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE))
        inspect(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION, md.getString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION))
        inspect(MediaMetadata.METADATA_KEY_MEDIA_ID, md.getString(MediaMetadata.METADATA_KEY_MEDIA_ID))
        // Android's framework ad flag (Long, present on every Spotify track: 0 = content, 1 = ad).
        if (md.containsKey(ADVERTISEMENT_KEY)) {
            inspect(ADVERTISEMENT_KEY, md.getLong(ADVERTISEMENT_KEY))
        }
        val numericKeys = setOf(
            MediaMetadata.METADATA_KEY_DURATION,
            MediaMetadata.METADATA_KEY_TRACK_NUMBER,
            MediaMetadata.METADATA_KEY_NUM_TRACKS,
            MediaMetadata.METADATA_KEY_YEAR,
            MediaMetadata.METADATA_KEY_DISC_NUMBER,
            MediaMetadata.METADATA_KEY_BT_FOLDER_TYPE,
            MediaMetadata.METADATA_KEY_ART,
            MediaMetadata.METADATA_KEY_ALBUM_ART,
            MediaMetadata.METADATA_KEY_DISPLAY_ICON,
            MediaMetadata.METADATA_KEY_RATING,
            MediaMetadata.METADATA_KEY_USER_RATING
        )
        for (key in md.keySet()) {
            if (key == ADVERTISEMENT_KEY) continue
            val k = key.lowercase()
            val adNamed = k.contains("advert") || k.contains("is_ad") || k.endsWith(".ad") ||
                k.contains("spotify:") || k.contains("ad_id")
            if (!adNamed || key in numericKeys) continue
            val text = runCatching { md.getString(key) }.getOrNull()
            if (text != null) {
                inspect(key, text)
            } else {
                val num = runCatching { md.getLong(key) }.getOrNull()
                if (num != null && (num != 0L || adNamed)) inspect(key, num)
            }
        }
        inspect("description", md.description?.toString())

        var remote = false
        val descriptionExtras = md.description?.extras
        if (descriptionExtras != null) {
            for (key in descriptionExtras.keySet()) {
                val value = runCatching { descriptionExtras.get(key) }.getOrNull()
                if (key.contains("ACTIVE_PLAYBACK_LOCAL", ignoreCase = true) &&
                    (value == false || value?.toString().equals("false", true))
                ) {
                    remote = true
                }
                inspect(key, value)
            }
        }

        // Localized ad titles/notifications. Keep these conservative: only exact "Advertisement"
        // or the "Advertisement • n of m" style prefix, never a substring of a song title.
        for (s in strings) {
            val v = s.substringAfter('=', "")
            val trimmed = v.trim()
            if (trimmed.equals("Advertisement", ignoreCase = true) ||
                trimmed.startsWith("Advertisement •", ignoreCase = true) ||
                trimmed.startsWith("Advertisement ·", ignoreCase = true) ||
                trimmed.startsWith("Advertisement -", ignoreCase = true)
            ) marker = true
        }
        if (!marker) return null

        val title = md.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: md.description?.title?.toString().orEmpty()
        val artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: md.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: md.description?.subtitle?.toString().orEmpty()
        val desc = md.description?.toString().orEmpty()
        val key = listOf(title, artist, desc).joinToString("|")
        val label = listOf(title, artist).filter { it.isNotBlank() }.joinToString(" — ").ifBlank { desc }
        return AdInfo(
            key = key,
            describe = label.take(120),
            short = label.take(48),
            remote = remote
        )
    }

    private fun startWifiDebugObserver() {
        if (wifiDebugObserver != null) return
        val uri = Settings.Global.getUriFor("adb_wifi_enabled") ?: return
        val obs = object : android.database.ContentObserver(main) {
            override fun onChange(selfChange: Boolean) {
                checkWifiDebugging("setting changed")
            }
        }
        try {
            contentResolver.registerContentObserver(uri, false, obs)
            wifiDebugObserver = obs
        } catch (t: Throwable) {
            Log.w(TAG, "Could not observe adb_wifi_enabled: ${t.message}")
        }
    }

    private fun stopWifiDebugObserver() {
        val obs = wifiDebugObserver ?: return
        runCatching { contentResolver.unregisterContentObserver(obs) }
        wifiDebugObserver = null
    }

    private fun isWirelessDebuggingEnabled(): Boolean {
        return try { Settings.Global.getInt(contentResolver, "adb_wifi_enabled", 0) == 1 }
        catch (_: Throwable) { false }
    }

    private fun checkWifiDebugging(reason: String) {
        if (isWirelessDebuggingEnabled()) return
        // Notify only when both watcher and Spotify are active (avoid noise).
        if (!spotifyActive) {
            Store.log(this, "Wireless debugging is OFF ($reason) — Spotify not active, skipping alert")
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastWifiDebugWarnAt < 60_000) return
        lastWifiDebugWarnAt = now
        Store.log(this, "Wireless debugging is OFF ($reason) — enable it for ad skipping")
        showWirelessDebuggingNotification()
    }

    private fun wirelessDebuggingSettingsIntent(): Intent {
        val devOptions = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
        if (!isWirelessDebuggingEnabled()) {
            // When OFF, the WirelessDebuggingFragment can be empty on MIUI; open Developer options.
            return devOptions
        }
        val direct = Intent().setClassName(
            "com.android.settings", "com.android.settings.SubSettings"
        ).putExtra(
            ":settings:show_fragment",
            "com.android.settings.development.WirelessDebuggingFragment"
        )
        return if (direct.resolveActivity(packageManager) != null) direct else devOptions
    }

    private fun showWirelessDebuggingNotification() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channelId = "wireless_debugging"
        val ch = NotificationChannel(channelId, "Wireless debugging warning", NotificationManager.IMPORTANCE_HIGH)
        ch.description = "Alerts when Wireless debugging is turned off"
        nm.createNotificationChannel(ch)

        val target = wirelessDebuggingSettingsIntent()
        val pi = PendingIntent.getActivity(
            this, 100, target,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val n = Notification.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_stat_skip)
            .setContentTitle("Wireless debugging is OFF")
            .setContentText("Turn it ON for Spotiskip ad skipping. Enable \"Always allow on this network\" when prompted.")
            .setStyle(Notification.BigTextStyle().bigText(
                "Turn Wireless debugging ON for Spotiskip to skip ads. " +
                "Open Developer options > Wireless debugging, turn it ON, then tick \"Always allow on this network\" when prompted."
            ))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIF_WIFI_DEBUG, n)
    }

    companion object {
        private const val TAG = "Spotiskip"
        private const val ADVERTISEMENT_KEY = "android.media.metadata.ADVERTISEMENT"
        private const val POLL_MS = 250L
        private const val IDLE_POLL_MS = 15_000L
        private const val RESYNC_TICKS = 16 // ~4s
        private const val SKIP_COOLDOWN_MS = 20_000L
        private const val SKIP_SETTLE_MS = 3_000L
        private const val NOTIF_WIFI_DEBUG = 2001
    }
}
