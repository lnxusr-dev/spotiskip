package dev.avinas.spotiskip

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import com.flyfishxu.kadb.mdns.MdnsEndpoint
import com.flyfishxu.kadb.mdns.MdnsServiceType
import java.util.concurrent.Executors

/**
 * Pairing helper.
 *
 * A silent foreground notification keeps the helper alive while the user is in Wireless debugging.
 * As soon as the "Pair device with pairing code" dialog opens, adbd advertises
 * `_adb-tls-pairing._tcp` over mDNS; we detect that and post a high-priority notification so the
 * code box pops up ON SCREEN over Settings (heads-up notification) instead of hiding in the shade.
 * The code is submitted through RemoteInput without leaving the pairing dialog.
 */
class PairingService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "spotiskip-pair").apply { isDaemon = true }
    }

    @Volatile private var discovering = false
    @Volatile private var endpoint: MdnsEndpoint? = null
    @Volatile private var awaitingCode = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_SHOW
        startForeground(FG_ID, statusNotification("Pairing helper running", "Waiting for the Wireless debugging pairing dialog…"))

        when (action) {
            ACTION_CODE -> {
                val code = intent?.getStringExtra(EXTRA_CODE)?.trim().orEmpty()
                if (code.isBlank()) {
                    finish(false, "No pairing code received")
                } else {
                    awaitingCode = false
                    cancelAlert()
                    updateStatus("Pairing…", "Checking the 6-digit code with Wireless debugging")
                    pool.execute { doPair(code) }
                }
            }
            ACTION_STOP -> {
                finish(false, "Pairing cancelled")
            }
            else -> {
                Store.log(this, "Pairing helper started — open Wireless debugging → Pair device with pairing code")
                cancelAlert()
                if (!discovering) startDiscovery()
            }
        }
        return START_NOT_STICKY
    }

    private fun startDiscovery() {
        discovering = true
        pool.execute {
            val app = applicationContext
            val ep = AdbClient.discover(app, MdnsServiceType.TLS_PAIRING, 300_000)
            discovering = false
            if (ep == null) {
                Store.log(app, "Pairing helper: timed out waiting for the pairing dialog")
                return@execute
            }
            endpoint = ep
            Store.log(app, "Pairing dialog detected at ${ep.host}:${ep.port}")
            main.post { showCodePrompt(ep) }
        }
    }

    private fun showCodePrompt(ep: MdnsEndpoint) {
        awaitingCode = true
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (!nm.areNotificationsEnabled()) {
            Store.log(this, "Notifications are blocked — allow notifications to see the pairing code prompt")
        } else {
            Store.log(this, "On-screen code prompt shown — tap Enter code")
        }
        runCatching { nm.notify(ALERT_ID, codePromptNotification(ep)) }
    }

    private fun cancelAlert() {
        awaitingCode = false
        val nm = getSystemService(NotificationManager::class.java)
        runCatching { nm?.cancel(ALERT_ID) }
    }

    private fun doPair(code: String) {
        val app = applicationContext
        var ep = endpoint
        if (ep == null) ep = AdbClient.discover(app, MdnsServiceType.TLS_PAIRING, 9_000)
        if (ep == null) {
            finish(false, "No pairing service found. Keep the 'Pair device with pairing code' dialog open, then retry.")
            return
        }
        // Prefer loopback so the pairing code never leaves the phone. If adbd is bound only to
        // Wi-Fi, fall back to the advertised address.
        var res = AdbClient.pair(app, "127.0.0.1", ep.port, code)
        if (!res.ok) res = AdbClient.pair(app, ep.host, ep.port, code)
        if (res.ok) {
            Store.log(app, "Paired with Wireless debugging (${ep.host}:${ep.port})")
            finish(true, "Paired! You can close Wireless debugging settings.")
        } else {
            Store.log(app, "Pairing failed: ${res.message}")
            finish(false, "Pairing failed: ${res.message}")
        }
    }

    private fun finish(ok: Boolean, message: String) {
        Store.log(this, message)
        cancelAlert()
        val result = Intent(ACTION_RESULT).setPackage(packageName)
            .putExtra(EXTRA_OK, ok)
            .putExtra(EXTRA_MESSAGE, message)
        sendBroadcast(result)
        stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() {
        cancelAlert()
        pool.shutdownNow()
        super.onDestroy()
    }

    private fun updateStatus(title: String, text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(FG_ID, statusNotification(title, text))
    }

    private fun statusNotification(title: String, text: String): Notification {
        return Notification.Builder(this, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat_skip)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openAppIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun codePromptNotification(ep: MdnsEndpoint): Notification {
        val replyIntent = Intent(this, PairingReplyReceiver::class.java).setAction(ACTION_REPLY)
        val replyPi = PendingIntent.getBroadcast(
            this, 1, replyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
        val remoteInput = RemoteInput.Builder(KEY_CODE)
            .setLabel("6-digit pairing code")
            .build()
        val replyAction = Notification.Action.Builder(
            R.drawable.ic_stat_skip, "Enter code", replyPi
        ).addRemoteInput(remoteInput).setAllowGeneratedReplies(false).build()

        // Do NOT open the app on tap — that pulls the user away from the Wireless debugging
        // pairing dialog. The inline RemoteInput action is the intended path.
        val keepHereIntent = PendingIntent.getActivity(
            this, 9,
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return Notification.Builder(this, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_stat_skip)
            .setContentTitle("Enter pairing code")
            .setContentText("Tap Enter code and type the 6-digit code shown in Wireless debugging")
            .setStyle(Notification.BigTextStyle().bigText("Tap Enter code and type the 6-digit code shown in Wireless debugging. Do not leave the pairing dialog."))
            .setContentIntent(keepHereIntent)
            .setPriority(Notification.PRIORITY_HIGH)
            .setCategory(Notification.CATEGORY_EVENT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(false)
            .setAutoCancel(false)
            .setOnlyAlertOnce(false)
            .addAction(replyAction)
            .build()
    }

    private fun openAppIntent(): PendingIntent =
        PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    companion object {
        const val CHANNEL_STATUS = "pairing_status"
        const val CHANNEL_ALERT = "pairing_alert"
        private const val OLD_CHANNEL_ID = "pairing"
        const val ACTION_SHOW = "dev.avinas.spotiskip.action.PAIRING_SHOW"
        const val ACTION_CODE = "dev.avinas.spotiskip.action.PAIRING_CODE"
        const val ACTION_STOP = "dev.avinas.spotiskip.action.PAIRING_STOP"
        const val ACTION_REPLY = "dev.avinas.spotiskip.action.PAIRING_REPLY"
        const val ACTION_RESULT = "dev.avinas.spotiskip.action.PAIRING_RESULT"
        const val EXTRA_CODE = "code"
        const val EXTRA_OK = "ok"
        const val EXTRA_MESSAGE = "message"
        const val KEY_CODE = "pairing_code"
        private const val FG_ID = 4101
        private const val ALERT_ID = 4102

        fun createChannel(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            runCatching { nm.deleteNotificationChannel(OLD_CHANNEL_ID) }
            if (nm.getNotificationChannel(CHANNEL_STATUS) == null) {
                val status = NotificationChannel(
                    CHANNEL_STATUS, "Pairing helper status", NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Silent status while the pairing helper is waiting"
                    setShowBadge(false)
                    setSound(null, null)
                }
                nm.createNotificationChannel(status)
            }
            if (nm.getNotificationChannel(CHANNEL_ALERT) == null) {
                val alert = NotificationChannel(
                    CHANNEL_ALERT, "Pairing code prompt", NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "On-screen prompt to enter the Wireless debugging pairing code"
                    setShowBadge(false)
                    setSound(null, null)
                    enableVibration(false)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
                nm.createNotificationChannel(alert)
            }
        }
    }
}
