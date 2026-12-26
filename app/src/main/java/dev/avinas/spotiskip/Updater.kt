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
import java.net.HttpURLConnection
import java.net.URL

object Updater {
    // Public repo for source + releases.
    private const val REPO = "lnxusr-dev/spotiskip"
    private const val CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L // 6 hours
    @Volatile private var lastCheckAt: Long = 0L
    @Volatile private var showing: Boolean = false

    data class Update(
        val tag: String,
        val name: String,
        val body: String,
        val apkUrl: String,
        val htmlUrl: String
    )

    fun checkAsync(ctx: Context, manual: Boolean, onDone: (Update?) -> Unit = {}) {
        val now = System.currentTimeMillis()
        if (!manual && (showing || now - lastCheckAt < CHECK_INTERVAL_MS)) {
            onDone(null)
            return
        }
        Thread {
            lastCheckAt = System.currentTimeMillis()
            val result = runCatching { check() }.getOrNull()
            (ctx as? android.app.Activity)?.runOnUiThread {
                if (result != null) showUpdateDialog(ctx, result)
                else if (manual) Toast.makeText(ctx, "No update available", Toast.LENGTH_SHORT).show()
                onDone(result)
            } ?: onDone(result)
        }.start()
    }

    private fun check(): Update? {
        // Use releases/latest redirect (no API rate limit).
        val conn = (URL("https://github.com/$REPO/releases/latest").openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 8000
            readTimeout = 8000
            setRequestProperty("User-Agent", "Spotiskip-Updater")
        }
        val location = conn.getHeaderField("Location").orEmpty()
        conn.disconnect()
        val tag = location.substringAfterLast("/tag/", "").trim()
        if (tag.isBlank()) return null
        if (!isNewer(tag)) return null
        val htmlUrl = "https://github.com/$REPO/releases/tag/$tag"
        val apkUrl = "https://github.com/$REPO/releases/download/$tag/app-release.apk"
        return Update(tag = tag, name = tag, body = "A newer version of Spotiskip is available.", apkUrl = apkUrl, htmlUrl = htmlUrl)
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
        if (activity.isFinishing || activity.isDestroyed || showing) return
        showing = true
        AlertDialog.Builder(activity)
            .setTitle("Update available: ${update.name}")
            .setMessage(("Current: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\nLatest: ${update.tag}\n\n${update.body}\n\nIf install fails due to signature mismatch (one-time key migration), use 'Uninstall & reinstall'.").trim())
            .setPositiveButton("Download & install") { d, _ ->
                showing = false
                d.dismiss()
                downloadAndInstall(activity, update, reinstall = false)
            }
            .setNeutralButton("Uninstall & reinstall") { d, _ ->
                showing = false
                d.dismiss()
                downloadAndInstall(activity, update, reinstall = true)
            }
            .setNegativeButton("Later") { d, _ -> showing = false; d.dismiss() }
            .setOnDismissListener { showing = false }
            .show()
    }

    private fun downloadAndInstall(ctx: Context, update: Update, reinstall: Boolean = false) {
        try {
            val prefs = ctx.getSharedPreferences("spotiskip_update", Context.MODE_PRIVATE)
            val existingTag = prefs.getString("apk_tag", null)
            val existingId = prefs.getLong("download_id", -1L)
            if (existingTag == update.tag && existingId > 0) {
                val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                val uri = runCatching { dm.getUriForDownloadedFile(existingId) }.getOrNull()
                val local = java.io.File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "spotiskip-${update.tag}.apk")
                if (uri != null && local.exists()) {
                    if (reinstall) {
                        Toast.makeText(ctx, "APK already downloaded. Uninstall Spotiskip now, then tap the downloaded update to install.", Toast.LENGTH_LONG).show()
                        val uninstall = Intent(Intent.ACTION_DELETE, Uri.parse("package:${ctx.packageName}"))
                        uninstall.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        runCatching { ctx.startActivity(uninstall) }
                    } else {
                        Toast.makeText(ctx, "Update already downloaded — installing", Toast.LENGTH_SHORT).show()
                        installApk(ctx, uri)
                    }
                    return
                }
            }

            val fileName = "spotiskip-${update.tag}.apk"
            // Remove old downloaded APKs for previous versions.
            cleanupOldDownloads(ctx, keepTag = null)

            val req = DownloadManager.Request(Uri.parse(update.apkUrl))
                .setTitle("Spotiskip update ${update.tag}")
                .setDescription("Downloading update")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalFilesDir(ctx, Environment.DIRECTORY_DOWNLOADS, fileName)
                .setMimeType("application/vnd.android.package-archive")
            val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val id = dm.enqueue(req)
            prefs.edit().putLong("download_id", id).putString("apk_tag", update.tag).apply()

            val activity = ctx as? android.app.Activity
            val progress = android.app.ProgressDialog(activity).apply {
                setTitle("Downloading update")
                setMessage("Downloading ${update.tag}…")
                setProgressStyle(android.app.ProgressDialog.STYLE_HORIZONTAL)
                isIndeterminate = false
                max = 100
                progress = 0
                setCancelable(true)
                setButton(AlertDialog.BUTTON_NEGATIVE, "Background") { d, _ -> d.dismiss() }
                show()
            }

            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            val poll = object : Runnable {
                override fun run() {
                    val q = DownloadManager.Query().setFilterById(id)
                    val c = runCatching { dm.query(q) }.getOrNull()
                    if (c != null && c.moveToFirst()) {
                        val soFar = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                        val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                        val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                        if (total > 0) {
                            progress.isIndeterminate = false
                            progress.max = 100
                            progress.progress = ((soFar * 100) / total).toInt().coerceIn(0, 100)
                            progress.setMessage("Downloading ${update.tag}… ${soFar / 1024 / 1024}MB / ${total / 1024 / 1024}MB")
                        } else {
                            progress.isIndeterminate = true
                            progress.setMessage("Downloading ${update.tag}…")
                        }
                        if (status == DownloadManager.STATUS_SUCCESSFUL || status == DownloadManager.STATUS_FAILED) {
                            c.close()
                            return
                        }
                    }
                    c?.close()
                    if (progress.isShowing) handler.postDelayed(this, 500)
                }
            }
            handler.post(poll)

            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, i: Intent?) {
                    val doneId = i?.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L) ?: return
                    if (doneId != id) return
                    runCatching { ctx.unregisterReceiver(this) }
                    handler.removeCallbacks(poll)
                    runCatching { if (progress.isShowing) progress.dismiss() }
                    val uri = runCatching { dm.getUriForDownloadedFile(id) }.getOrNull()
                    val local = java.io.File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), fileName)
                    if (local.exists()) {
                        prefs.edit().putString("apk_path", local.absolutePath).putString("apk_tag", update.tag).putLong("download_id", id).apply()
                    }
                    if (uri == null) {
                        Toast.makeText(ctx, "Download failed", Toast.LENGTH_LONG).show()
                        return
                    }
                    if (reinstall) {
                        Toast.makeText(ctx, "APK downloaded. Uninstall Spotiskip now, then tap the downloaded update to install.", Toast.LENGTH_LONG).show()
                        val uninstall = Intent(Intent.ACTION_DELETE, Uri.parse("package:${ctx.packageName}"))
                        uninstall.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        runCatching { ctx.startActivity(uninstall) }.onFailure {
                            Toast.makeText(ctx, "Uninstall Spotiskip manually, then install the downloaded APK.", Toast.LENGTH_LONG).show()
                        }
                    } else {
                        installApk(ctx, uri)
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

    private fun installApk(ctx: Context, uri: Uri) {
        val install = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { ctx.startActivity(install) }.onFailure {
            Toast.makeText(ctx, "Open Downloads to install the update", Toast.LENGTH_LONG).show()
        }
    }

    fun cleanupAfterUpdate(ctx: Context) {
        val prefs = ctx.getSharedPreferences("spotiskip_update", Context.MODE_PRIVATE)
        val tag = prefs.getString("apk_tag", null) ?: return
        // If installed version is >= downloaded tag, remove the APK.
        if (!isNewer(tag)) {
            val path = prefs.getString("apk_path", null)
            if (!path.isNullOrBlank()) runCatching { java.io.File(path).delete() }
            cleanupOldDownloads(ctx, keepTag = null)
            prefs.edit().clear().apply()
        }
    }

    private fun cleanupOldDownloads(ctx: Context, keepTag: String?) {
        val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return
        dir.listFiles()?.forEach { f ->
            if (f.name.startsWith("spotiskip-") && f.name.endsWith(".apk")) {
                if (keepTag != null && f.name.contains(keepTag)) return@forEach
                runCatching { f.delete() }
            }
        }
    }
}
