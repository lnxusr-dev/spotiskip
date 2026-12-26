package dev.avinas.spotiskip

import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

object Updater {
    // Public repo for source + releases.
    private const val REPO = "lnxusr-dev/spotiskip"
    private const val API = "https://api.github.com/repos/$REPO/releases/latest"

    data class Update(
        val tag: String,
        val name: String,
        val body: String,
        val apkUrl: String,
        val htmlUrl: String
    )

    fun checkAsync(ctx: Context, manual: Boolean, onDone: (Update?) -> Unit = {}) {
        Thread {
            val result = runCatching { check() }.getOrNull()
            (ctx as? android.app.Activity)?.runOnUiThread {
                if (result != null) showUpdateDialog(ctx, result)
                else if (manual) Toast.makeText(ctx, "No update available", Toast.LENGTH_SHORT).show()
                onDone(result)
            } ?: onDone(result)
        }.start()
    }

    private fun check(): Update? {
        val conn = (URL(API).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 8000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "Spotiskip-Updater")
        }
        conn.inputStream.bufferedReader().use { br ->
            val json = JSONObject(br.readText())
            val tag = json.optString("tag_name").ifBlank { json.optString("name") }
            val name = json.optString("name", tag)
            val body = json.optString("body", "")
            val htmlUrl = json.optString("html_url", "https://github.com/$REPO/releases")
            val assets = json.optJSONArray("assets") ?: return null
            var apkUrl = ""
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val u = a.optString("browser_download_url")
                if (u.endsWith(".apk")) { apkUrl = u; break }
            }
            if (apkUrl.isBlank()) return null
            if (!isNewer(tag)) return null
            return Update(tag = tag, name = name, body = body.take(800), apkUrl = apkUrl, htmlUrl = htmlUrl)
        }
    }

    private fun isNewer(tag: String): Boolean {
        val latest = tag.trim().removePrefix("v").removePrefix("V")
        val current = BuildConfig.VERSION_NAME.trim()
        if (latest == current) return false
        val l = latest.split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val c = current.split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val n = maxOf(l.size, c.size)
        for (i in 0 until n) {
            val lv = l.getOrElse(i) { 0 }
            val cv = c.getOrElse(i) { 0 }
            if (lv != cv) return lv > cv
        }
        return false
    }

    private fun showUpdateDialog(ctx: Context, update: Update) {
        val activity = ctx as? android.app.Activity ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        AlertDialog.Builder(activity)
            .setTitle("Update available: ${update.name}")
            .setMessage("Current: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\nLatest: ${update.tag}\n\n${update.body}".trim())
            .setPositiveButton("Download & install") { d, _ ->
                d.dismiss()
                downloadAndInstall(activity, update)
            }
            .setNeutralButton("Open release") { d, _ ->
                d.dismiss()
                runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(update.htmlUrl))) }
            }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun downloadAndInstall(ctx: Context, update: Update) {
        try {
            val fileName = "spotiskip-${update.tag}.apk"
            val req = DownloadManager.Request(Uri.parse(update.apkUrl))
                .setTitle("Spotiskip update ${update.tag}")
                .setDescription("Downloading update")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalFilesDir(ctx, Environment.DIRECTORY_DOWNLOADS, fileName)
                .setMimeType("application/vnd.android.package-archive")
            val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val id = dm.enqueue(req)
            Toast.makeText(ctx, "Downloading update…", Toast.LENGTH_SHORT).show()

            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, i: Intent?) {
                    val doneId = i?.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L) ?: return
                    if (doneId != id) return
                    runCatching { ctx.unregisterReceiver(this) }
                    val uri = runCatching { dm.getUriForDownloadedFile(id) }.getOrNull()
                    if (uri == null) {
                        Toast.makeText(ctx, "Download failed", Toast.LENGTH_LONG).show()
                        return
                    }
                    val install = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    runCatching { ctx.startActivity(install) }.onFailure {
                        Toast.makeText(ctx, "Open Downloads to install the update", Toast.LENGTH_LONG).show()
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(receiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                ctx.registerReceiver(receiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE))
            }
        } catch (t: Throwable) {
            Toast.makeText(ctx, "Update failed: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }
}
