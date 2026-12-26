package dev.avinas.spotiskip

import android.content.Context
import android.util.Log

/**
 * The one place the ADB skip recipe lives.
 *
 * `am force-stop` kills the ad break with Spotify's process. Spotify is then woken again in the
 * background by dispatching a media PLAY key: Android's MediaSessionService delivers it to
 * Spotify's last media-button receiver (MediaButtonReceiver), which starts the app as a broadcast
 * receiver instead of opening a window. Spotify resumes playback and recreates its media session.
 * tempwhitelist keeps the restarted service alive long enough with the screen off on MIUI.
 *
 * The whole recipe runs as one adbd shell script so there are no extra round-trips while the ad
 * break is playing. Total time from detection to a fresh session is typically under 1 second.
 */
object SkipEngine {
    private const val TAG = "Spotiskip"
    private const val SPOTIFY = "com.spotify.music"

    // Single shell script: whitelist, kill ad process, wake it, wait for its new media session,
    // then dispatch PLAY once more so playback actually starts. Prints SPOTISKIP_UP=<0|1>.
    // The wake PLAY is retried because the dying ad session can linger briefly after force-stop;
    // dispatching during that window can miss. Retrying after it disappears wakes Spotify reliably.
    //
    // Timing: short post-force-stop delay, then up to 8 tries x ~1.8s polling (30 x 0.06s) to
    // catch the new session as soon as Spotify restarts.
    private val SKIP_SCRIPT = """
        cmd deviceidle tempwhitelist -d 30000 $SPOTIFY
        am force-stop $SPOTIFY
        # Give the process time to exit and the old media session to lapse.
        sleep 0.2
        up=0; tries=0
        while [ ${'$'}tries -lt 8 ]; do
            tries=${'$'}((tries+1))
            cmd media_session dispatch play 2>/dev/null
            k=0
            while [ ${'$'}k -lt 30 ]; do
                if cmd media_session list-sessions 2>/dev/null | grep -q $SPOTIFY; then up=1; break; fi
                sleep 0.06; k=${'$'}((k+1))
            done
            if [ ${'$'}up -eq 1 ]; then break; fi
        done
        echo "SPOTISKIP_UP=${'$'}up tries=${'$'}tries"
        if [ ${'$'}up -eq 1 ]; then
            # Nudge playback a few times; Spotify sometimes creates session before actually playing.
            sleep 0.15
            cmd media_session dispatch play 2>/dev/null
            sleep 0.35
            cmd media_session dispatch play 2>/dev/null
            sleep 0.6
            cmd media_session dispatch play 2>/dev/null
            input keyevent 126 2>/dev/null
        fi
        echo "SPOTISKIP_DONE"
    """.trimIndent()

    data class Result(val ok: Boolean, val detail: String)

    /** Blocking: call from a background thread. Must not be called if [AdbClient.open] returns null. */
    fun skip(ctx: Context): Result {
        val app = ctx.applicationContext
        if (!AdbClient.isPaired(app)) return Result(false, "not paired (open app and complete setup)")
        val t0 = System.nanoTime()
        var lastErr = "no ADB connection"
        repeat(2) { attempt ->
            val k = try {
                AdbClient.open(app, verify = false)
            } catch (t: Throwable) {
                lastErr = "ADB connect: ${t.javaClass.simpleName}: ${t.message}"
                null
            }
            if (k == null) {
                // null usually means wireless debugging off/not discoverable or not paired.
                // Don't repeat slow mDNS discovery twice.
                if (lastErr == "no ADB connection") lastErr = "no ADB connection (is Wireless debugging ON?)"
                return@repeat
            }
            val tOpen = (System.nanoTime() - t0) / 1_000_000
            try {
                val r = shell(k, SKIP_SCRIPT)
                val ms = (System.nanoTime() - t0) / 1_000_000
                val up = r.allOutput.contains("SPOTISKIP_UP=1")
                val upLine = r.allOutput.lineSequence().firstOrNull { it.startsWith("SPOTISKIP_UP=") }?.trim()
                Log.d(TAG, "Skip timing: open=${tOpen}ms total=${ms}ms $upLine attempt=${attempt + 1}")
                if (!up) return Result(false, "restart failed, no session (exit=${r.exitCode})")
                return Result(true, "skipped ($upLine, ${ms}ms)")
            } catch (t: Throwable) {
                lastErr = "${t.javaClass.simpleName}: ${t.message}"
                // Connection refused/reset usually means stale cached port or wireless debugging toggled.
                Store.clearConnectEndpoint(app)
                if (attempt == 0) Thread.sleep(300) else return Result(false, lastErr)
            } finally {
                runCatching { k.close() }
            }
        }
        return Result(false, lastErr)
    }

    private fun shell(k: com.flyfishxu.kadb.Kadb, cmd: String) =
        k.shell(cmd)
}
