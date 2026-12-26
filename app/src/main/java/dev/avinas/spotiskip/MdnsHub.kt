package dev.avinas.spotiskip

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.flyfishxu.kadb.mdns.KadbMdnsAndroid
import com.flyfishxu.kadb.mdns.MdnsConfig
import com.flyfishxu.kadb.mdns.MdnsEndpoint
import com.flyfishxu.kadb.mdns.MdnsServiceType

/**
 * Shared mDNS discovery, one discoverer per service type.
 *
 * Android 11's NsdManager can only resolve one service at a time; discovering several types in
 * parallel (as Kadb's default config does) makes the second resolve fail with
 * FAILURE_ALREADY_ACTIVE. So each lookup enables exactly the one type it needs.
 */
object MdnsHub {
    private const val IDLE_STOP_MS = 8_000L

    private class Slot(val mdns: KadbMdnsAndroid) {
        var started = false
        var waiters = 0
    }

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val slots = mutableMapOf<MdnsServiceType, Slot>()

    /** Blocks the calling (background) thread until a service of [type] is discovered or time runs out. */
    fun find(ctx: Context, type: MdnsServiceType, timeoutMs: Long): MdnsEndpoint? {
        val app = ctx.applicationContext
        val end = SystemClock.elapsedRealtime() + timeoutMs
        val slot = synchronized(lock) {
            val s = slots.getOrPut(type) {
                Slot(KadbMdnsAndroid(app, MdnsConfig(serviceTypes = setOf(type))))
            }
            s.waiters++
            if (!s.started) {
                s.started = true
                main.post {
                    val stillWanted = synchronized(lock) { s.started }
                    if (stillWanted) runCatching { s.mdns.start() }
                }
            }
            s
        }
        try {
            while (SystemClock.elapsedRealtime() < end) {
                Thread.sleep(100)
                val state = slot.mdns.state.value
                val list = when (type) {
                    MdnsServiceType.TLS_CONNECT -> state.connectDevices
                    MdnsServiceType.TLS_PAIRING -> state.pairDevices
                    else -> state.connectDevices
                }
                val found = list.firstOrNull { it.serviceType == type }
                if (found != null) return found
            }
            return null
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        } finally {
            synchronized(lock) {
                slot.waiters--
                if (slot.waiters == 0) {
                    main.postDelayed({
                        val stop = synchronized(lock) {
                            if (slot.waiters > 0 || !slot.started) {
                                false
                            } else {
                                slot.started = false
                                true
                            }
                        }
                        if (stop) runCatching { slot.mdns.stop() }
                    }, IDLE_STOP_MS)
                }
            }
        }
    }
}
