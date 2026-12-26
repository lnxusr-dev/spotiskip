package dev.avinas.spotiskip

import android.content.Context
import android.content.SharedPreferences
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Tiny persistent state + rolling event log. No network, no analytics. */
object Store {
    private const val PREFS = "spotiskip"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PAIRED = "paired"
    private const val KEY_SETUP_COMPLETE = "setup_complete"  // Mark when full setup is done
    private const val KEY_FIRST_RUN = "first_run"  // Track if user has seen autostart guidance
    private const val KEY_AUTOSTART_ACK = "autostart_ack" // User confirmed autostart/battery setup
    private const val KEY_SKIP_MODE = "skip_mode" // true = force-stop+restart skip, false = mute only
    private const val KEY_CONNECT_PORT = "connect_port"
    private const val KEY_CONNECT_HOST = "connect_host"
    private const val KEY_LOG = "log"
    private const val KEY_SAVED_VOLUME = "saved_volume"
    private const val MAX_LOG_CHARS = 7000

    fun prefs(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ENABLED, true)

    fun setEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ENABLED, on).apply()
    }

    fun isFirstRun(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_FIRST_RUN, true)

    fun setFirstRun(ctx: Context, first: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_FIRST_RUN, first).apply()
    }

    fun isSetupComplete(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_SETUP_COMPLETE, false)

    fun setSetupComplete(ctx: Context, complete: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_SETUP_COMPLETE, complete).apply()
    }

    fun isAutostartAck(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_AUTOSTART_ACK, false)

    fun setAutostartAck(ctx: Context, ack: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_AUTOSTART_ACK, ack).apply()
    }

    fun isSkipMode(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_SKIP_MODE, true)

    fun setSkipMode(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_SKIP_MODE, on).apply()
    }

    fun isPaired(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_PAIRED, false)

    fun setPaired(ctx: Context, paired: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_PAIRED, paired).apply()
    }

    fun connectHost(ctx: Context): String? = prefs(ctx).getString(KEY_CONNECT_HOST, null)

    fun connectPort(ctx: Context): Int = prefs(ctx).getInt(KEY_CONNECT_PORT, 0)

    fun setConnectEndpoint(ctx: Context, host: String, port: Int) {
        prefs(ctx).edit().putString(KEY_CONNECT_HOST, host).putInt(KEY_CONNECT_PORT, port).apply()
    }

    fun clearConnectEndpoint(ctx: Context) {
        prefs(ctx).edit().remove(KEY_CONNECT_HOST).remove(KEY_CONNECT_PORT).apply()
    }

    fun savedVolume(ctx: Context): Int = prefs(ctx).getInt(KEY_SAVED_VOLUME, -1)

    fun setSavedVolume(ctx: Context, index: Int) {
        val e = prefs(ctx).edit()
        if (index < 0) e.remove(KEY_SAVED_VOLUME) else e.putInt(KEY_SAVED_VOLUME, index)
        e.apply()
    }

    fun logs(ctx: Context): String = prefs(ctx).getString(KEY_LOG, "").orEmpty()

    fun clearLogs(ctx: Context) {
        prefs(ctx).edit().remove(KEY_LOG).apply()
    }

    fun log(ctx: Context, message: String) {
        val app = ctx.applicationContext
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        synchronized(this) {
            val old = prefs(app).getString(KEY_LOG, "").orEmpty()
            val next = "$stamp $message\n$old"
            val capped = if (next.length > MAX_LOG_CHARS) next.substring(0, MAX_LOG_CHARS) else next
            prefs(app).edit().putString(KEY_LOG, capped).apply()
        }
    }
}
