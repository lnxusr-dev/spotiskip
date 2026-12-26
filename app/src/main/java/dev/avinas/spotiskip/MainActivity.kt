package dev.avinas.spotiskip

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.flyfishxu.kadb.mdns.MdnsServiceType

/** Single-screen control panel: permissions, pairing, test, on/off, log. */
class MainActivity : Activity() {
    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private lateinit var enabledSwitch: Switch
    private lateinit var codeInput: EditText
    private lateinit var pairCodeButton: Button
    private lateinit var testButton: Button
    private lateinit var helperButton: Button
    private lateinit var notifButton: Button

    private var setupDialog: AlertDialog? = null
    private var setupDialogStep: String? = null
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val uiRefresh = object : Runnable {
        override fun run() {
            if (!isFinishing && !isDestroyed) {
                refresh()
                uiHandler.postDelayed(this, 1500)
            }
        }
    }

    private val resultReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == PairingService.ACTION_RESULT) {
                val msg = intent.getStringExtra(PairingService.EXTRA_MESSAGE).orEmpty()
                if (msg.isNotBlank()) toast(msg)
                refresh()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PairingService.createChannel(this)
        setContentView(buildUi())
        Updater.cleanupAfterUpdate(this)
        Updater.checkAsync(this, manual = false)
    }

    override fun onResume() {
        super.onResume()
        registerReceiver(resultReceiver, IntentFilter(PairingService.ACTION_RESULT))
        refresh()
        uiHandler.removeCallbacks(uiRefresh)
        uiHandler.post(uiRefresh)
        // Show the next required setup dialog in order when returning to the app.
        window.decorView.post { maybeShowSetupWizard() }
        // Check for updates (throttled) so the popup returns on next open / after interval.
        Updater.checkAsync(this, manual = false)
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(uiRefresh)
        runCatching { unregisterReceiver(resultReceiver) }
    }

    override fun onDestroy() {
        setupDialog?.dismiss()
        setupDialog = null
        super.onDestroy()
    }

    private fun buildUi(): ScrollView {
        val pad = dp(18)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(16), pad, dp(24))
            setBackgroundColor(Color.parseColor("#FAFAFA"))
        }

        root.addView(TextView(this).apply {
            text = "Spotiskip"
            textSize = 28f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#143D2A"))
        })
        root.addView(TextView(this).apply {
            text = "Skips Spotify Free ads over local Wireless debugging. Mutes only as fallback."
            textSize = 13f
            setTextColor(Color.parseColor("#5A5A5A"))
            setPadding(0, dp(4), 0, dp(14))
            setLineSpacing(0f, 1.2f)
        })

        statusView = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#1B1B1B"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setBackgroundColor(Color.parseColor("#EEF5F1"))
            setLineSpacing(0f, 1.25f)
        }
        root.addView(statusView)

        enabledSwitch = Switch(this).apply {
            text = "Ad blocking enabled"
            textSize = 16f
            setTextColor(Color.parseColor("#1B1B1B"))
            setPadding(0, dp(12), 0, dp(4))
            setOnCheckedChangeListener { _, checked ->
                if (Store.isEnabled(this@MainActivity) != checked) {
                    Store.setEnabled(this@MainActivity, checked)
                    Store.log(this@MainActivity, if (checked) "Enabled" else "Disabled")
                    refresh()
                }
            }
        }
        root.addView(enabledSwitch)

        val skipModeSwitch = Switch(this).apply {
            text = "Skip ads (restarts Spotify)"
            textSize = 15f
            setTextColor(Color.parseColor("#333333"))
            isChecked = Store.isSkipMode(this@MainActivity)
            setPadding(0, dp(4), 0, dp(4))
            setOnCheckedChangeListener { _, checked ->
                if (Store.isSkipMode(this@MainActivity) != checked) {
                    Store.setSkipMode(this@MainActivity, checked)
                    Store.log(this@MainActivity, if (checked) "Mode: skip (force-stop+restart)" else "Mode: mute only")
                    refresh()
                }
            }
        }
        root.addView(skipModeSwitch)
        root.addView(label("Skip mode removes the ad but restarts Spotify (brief close/reopen). Mute-only keeps Spotify open but the ad plays silently."))

        root.addView(section("Setup"))
        root.addView(label("Do these in order. The app will prompt you automatically for the next missing step."))

        root.addView(button("Step 1 — Grant notification access") {
            showNotificationAccessDialog(manual = true)
        })
        root.addView(label("Lets Spotiskip detect Spotify ad breaks."))

        notifButton = button("Allow pairing prompt notifications (Android 13+)") {
            if (needsNotificationPermission()) requestNotifPermission(REQ_NOTIF_ALLOW) else openNotificationSettings()
        }
        root.addView(notifButton)

        helperButton = button("Step 2 — Pair Wireless debugging") {
            startPairingFlow(manual = true)
        }
        root.addView(helperButton)
        root.addView(label("Turn Wireless debugging ON, tap \"Pair device with pairing code\", then enter the 6-digit code."))

        codeInput = EditText(this).apply {
            hint = "Manual pairing code (6 digits)"
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(6))
            textSize = 16f
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setBackgroundColor(Color.WHITE)
        }
        root.addView(codeInput)
        pairCodeButton = button("Pair with code") { pairWithTypedCode() }
        root.addView(pairCodeButton)

        root.addView(button("Step 3 — Autostart & Battery (MIUI)") {
            showAutostartDialog(manual = true)
        })
        root.addView(label("MIUI/Xiaomi: enable Autostart and set Battery saver to \"No restrictions\". Otherwise background skip may not run."))

        root.addView(section("Test"))
        testButton = button("Test ADB connection") { runAdbTest() }
        root.addView(testButton)
        root.addView(button("Check for updates") { Updater.checkAsync(this, manual = true) })

        root.addView(section("Log"))
        root.addView(button("Clear log") {
            Store.clearLogs(this)
            refresh()
        })
        logView = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#333333"))
            setTextIsSelectable(true)
            setBackgroundColor(Color.parseColor("#F2F4F3"))
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        root.addView(logView)

        return ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(Color.parseColor("#FAFAFA"))
            addView(root)
        }
    }

    // ---------------------- Startup wizard (ordered) ----------------------

    private fun maybeShowSetupWizard() {
        if (isFinishing || isDestroyed) return
        if (setupDialog?.isShowing == true) return

        val notifAccess = hasNotificationAccess()
        val paired = Store.isPaired(this)
        val autostartAck = Store.isAutostartAck(this)

        when {
            !notifAccess -> showNotificationAccessDialog(manual = false)
            !paired -> showPairDialog(manual = false)
            !autostartAck && shouldShowAutostartStep() -> showAutostartDialog(manual = false)
            else -> {
                // Setup is effectively complete; don't nag.
                Store.setFirstRun(this, false)
            }
        }
    }

    private fun shouldShowAutostartStep(): Boolean {
        // We cannot reliably detect MIUI autostart/battery exemption programmatically.
        // Show this once in the guided flow (and on manual tap) for devices where it matters.
        val m = (Build.MANUFACTURER ?: "").lowercase()
        val b = (Build.BRAND ?: "").lowercase()
        return m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") ||
            b.contains("xiaomi") || b.contains("redmi") || b.contains("poco") ||
            isMiui()
    }

    private fun isMiui(): Boolean {
        return try {
            val clazz = Class.forName("android.os.SystemProperties")
            val get = clazz.getMethod("get", String::class.java)
            val v = get.invoke(null, "ro.miui.ui.version.name") as? String
            v?.isNotBlank() == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun showNotificationAccessDialog(manual: Boolean) {
        if (hasNotificationAccess()) {
            if (manual) toast("Notification access is already granted")
            refresh()
            if (manual) maybeShowSetupWizard()
            return
        }
        showSetupDialog(
            step = "notif",
            title = "Step 1/3: Grant notification access",
            message = "Spotiskip needs Notification Access to detect Spotify ad breaks.\n\n" +
                "1. Tap \"Open settings\".\n" +
                "2. Enable Spotiskip.\n" +
                "3. Come back to Spotiskip.\n\n" +
                "After this, the app will show Step 2 (Wireless debugging pairing).",
            positive = "Open settings" to {
                Store.log(this, "Setup: opening notification listener settings")
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            },
            neutral = if (manual) ("Cancel" to {}) else ("Later" to { toast("Setup incomplete: notification access is required") })
        )
    }

    private fun showPairDialog(manual: Boolean) {
        if (Store.isPaired(this)) {
            if (manual) toast("Wireless debugging is already paired")
            refresh()
            if (manual) maybeShowSetupWizard()
            return
        }
        if (!hasNotificationAccess()) {
            showNotificationAccessDialog(manual = manual)
            return
        }
        showSetupDialog(
            step = "pair",
            title = "Step 2/3: Pair Wireless debugging",
            message = "Spotiskip uses your phone's local Wireless debugging (ADB) to skip ads.\n\n" +
                "1. Tap \"Start pairing\".\n" +
                "2. Turn Wireless debugging ON.\n" +
                "3. Tap \"Pair device with pairing code\".\n" +
                "4. Enter the 6-digit code in the Spotiskip prompt.\n\n" +
                "After pairing, come back here. Next: Step 3 (Autostart/Battery).",
            positive = "Start pairing" to {
                startPairingFlow(manual = true)
            },
            neutral = if (manual) ("Cancel" to {}) else ("Later" to { toast("Setup incomplete: pairing is required for ad skipping") })
        )
    }

    private fun showAutostartDialog(manual: Boolean) {
        if (!manual && Store.isAutostartAck(this)) return
        if (!hasNotificationAccess()) {
            showNotificationAccessDialog(manual = manual)
            return
        }
        if (!Store.isPaired(this)) {
            showPairDialog(manual = manual)
            return
        }
        showSetupDialog(
            step = "autostart",
            title = "Step 3/3: Allow Autostart + No battery restrictions",
            message = "On MIUI/Xiaomi, the system can kill background services. If that happens, Spotiskip cannot skip ads in background and will only mute as fallback.\n\n" +
                "Do BOTH:\n" +
                "1. Autostart: enable \"Start automatically\" for Spotiskip.\n" +
                "2. Battery: set Spotiskip battery saver to \"No restrictions\".\n\n" +
                "Then come back to the app.",
            positive = "Open Autostart" to {
                Store.log(this, "Setup: opening autostart/app settings")
                openAutostartSettings()
            },
            neutral = "Open Battery" to {
                Store.log(this, "Setup: opening battery settings")
                openBatterySettings()
            },
            negative = "Done" to {
                Store.setAutostartAck(this, true)
                Store.setFirstRun(this, false)
                toast("Setup saved. If MIUI still kills the service, re-check Autostart/Battery.")
                refresh()
            }
        )
    }

    private fun showSetupDialog(
        step: String,
        title: String,
        message: String,
        positive: Pair<String, () -> Unit>,
        neutral: Pair<String, () -> Unit>? = null,
        negative: Pair<String, () -> Unit>? = null
    ) {
        if (setupDialog?.isShowing == true && setupDialogStep == step) return
        setupDialog?.dismiss()
        val b = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton(positive.first) { d, _ ->
                d.dismiss()
                setupDialogStep = null
                positive.second()
            }
        if (neutral != null) {
            b.setNeutralButton(neutral.first) { d, _ ->
                d.dismiss()
                setupDialogStep = null
                neutral.second()
            }
        }
        if (negative != null) {
            b.setNegativeButton(negative.first) { d, _ ->
                d.dismiss()
                setupDialogStep = null
                negative.second()
            }
        }
        setupDialogStep = step
        setupDialog = b.show()
    }

    // ---------------------- Actions ----------------------

    private fun startPairingFlow(manual: Boolean) {
        if (!hasNotificationAccess()) {
            showNotificationAccessDialog(manual = manual)
            return
        }
        if (!isWirelessDebuggingEnabled()) {
            Store.log(this, "Wireless debugging is OFF — opening settings")
            toast("Turn Wireless debugging ON, then pair")
            openWirelessDebuggingSettings()
            // Continue to pairing helper after user enables it; they can tap pair again.
            if (needsNotificationPermission()) {
                requestNotifPermission(REQ_NOTIF_PAIR)
            } else {
                startPairingHelper()
            }
            return
        }
        if (needsNotificationPermission()) {
            requestNotifPermission(REQ_NOTIF_PAIR)
            return
        }
        startPairingHelper()
    }

    private fun startPairingHelper() {
        val svc = Intent(this, PairingService::class.java).setAction(PairingService.ACTION_SHOW)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc) else startService(svc)
        openWirelessDebuggingSettings()
    }

    private fun openNotificationSettings() {
        val appNotif = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        runCatching { startActivity(appNotif) }.onFailure {
            runCatching {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
        }
    }

    private fun openAutostartSettings() {
        // MIUI-specific autostart screen (common on Xiaomi). Fallback to app details.
        val intents = listOf(
            Intent().setClassName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            Intent("miui.intent.action.APP_PERM_EDITOR").setClassName("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity").putExtra("extra_pkgname", packageName),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        )
        for (i in intents) {
            try {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(i)
                return
            } catch (_: Throwable) {
            }
        }
        toast("Open Settings > Apps > Spotiskip > Autostart and enable it")
    }

    private fun openBatterySettings() {
        val pkgUri = Uri.parse("package:$packageName")
        val intents = listOf(
            // MIUI per-app battery saver page (most direct: "No restrictions" option).
            Intent().setClassName(
                "com.miui.powerkeeper",
                "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"
            ).putExtra("package_name", packageName)
                .putExtra("package_label", getString(applicationInfo.labelRes).ifBlank { "Spotiskip" }),

            // MIUI battery saver list (fallback).
            Intent("miui.intent.action.POWER_HIDE_MODE_APP_LIST").addCategory(Intent.CATEGORY_DEFAULT),

            // App details page: user can tap "Battery saver" / "Battery" -> No restrictions.
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri),

            // AOSP battery optimization screens.
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        )
        for (i in intents) {
            try {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(i)
                return
            } catch (_: Throwable) {
            }
        }
        toast("Open Settings > Apps > Manage apps > Spotiskip > Battery saver > No restrictions")
    }

    private fun isWirelessDebuggingEnabled(): Boolean {
        return try {
            Settings.Global.getInt(contentResolver, "adb_wifi_enabled", 0) == 1
        } catch (_: Throwable) { false }
    }

    private fun openWirelessDebuggingSettings() {
        val devOptions = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
        // When Wireless debugging is OFF, the WirelessDebuggingFragment can be empty on MIUI.
        // Open Developer options so the user can turn Wireless debugging ON.
        if (!isWirelessDebuggingEnabled()) {
            runCatching { startActivity(devOptions) }
                .onFailure { toast("Open Settings > Developer options > Wireless debugging and turn it ON") }
            return
        }
        // When ON, go directly to Wireless debugging page (pairing/toggle).
        val direct = Intent().setClassName(
            "com.android.settings", "com.android.settings.SubSettings"
        ).putExtra(
            ":settings:show_fragment",
            "com.android.settings.development.WirelessDebuggingFragment"
        )
        val target = if (direct.resolveActivity(packageManager) != null) direct else devOptions
        runCatching { startActivity(target) }
            .onFailure { runCatching { startActivity(devOptions) } }
            .onFailure { toast("Open Settings > Developer options > Wireless debugging manually") }
    }

    private fun pairWithTypedCode() {
        val code = codeInput.text?.toString()?.trim().orEmpty()
        if (code.length < 6) {
            toast("Enter the 6-digit code shown in Wireless debugging")
            return
        }
        if (!hasNotificationAccess()) {
            showNotificationAccessDialog(manual = false)
            return
        }
        pairCodeButton.isEnabled = false
        pairCodeButton.text = "Pairing…"
        Store.log(this, "Manual pair: looking for pairing service…")
        refresh()
        Thread {
            val ep = AdbClient.discover(this, MdnsServiceType.TLS_PAIRING, 9_000)
            if (ep == null) {
                Store.log(this, "Manual pair: no pairing service found (keep the pairing dialog open and retry)")
                finishPairUi("Not found — keep pairing dialog open")
                return@Thread
            }
            Store.log(this, "Manual pair: found pairing service at ${ep.host}:${ep.port}")
            var res = AdbClient.pair(this, "127.0.0.1", ep.port, code)
            if (!res.ok) res = AdbClient.pair(this, ep.host, ep.port, code)
            Store.log(this, if (res.ok) "Manual pair: ${res.message}" else "Manual pair failed: ${res.message}")
            finishPairUi(if (res.ok) "Paired" else "Pairing failed")
        }.start()
    }

    private fun finishPairUi(label: String) {
        runOnUiThread {
            pairCodeButton.isEnabled = true
            pairCodeButton.text = label
            refresh()
            if (label != "Paired") {
                codeInput.setText("")
            } else {
                // After pairing, guide to next step.
                window.decorView.postDelayed({ maybeShowSetupWizard() }, 300)
            }
        }
    }

    private fun runAdbTest() {
        testButton.isEnabled = false
        testButton.text = "Testing…"
        Store.log(this, "Testing ADB…")
        refresh()
        Thread {
            val result = AdbClient.test(this)
            Store.log(this, result)
            runOnUiThread {
                testButton.isEnabled = true
                testButton.text = "Test ADB connection"
                toast(result.lineSequence().firstOrNull().orEmpty())
                refresh()
            }
        }.start()
    }

    // ---------------------- UI state ----------------------

    private fun refresh() {
        val notif = hasNotificationAccess()
        val notifPerm = !needsNotificationPermission()
        val paired = Store.isPaired(this)
        val enabled = Store.isEnabled(this)
        val connected = notif // proxy: listener access granted
        val autostartAck = Store.isAutostartAck(this)

        runOnUiThread {
            if (::enabledSwitch.isInitialized) enabledSwitch.isChecked = enabled
            val wifiDebug = isWirelessDebuggingEnabled()
        val lines = buildString {
                append(if (notif) "✓ " else "✗ ").append("Notification access: ")
                append(if (notif) "granted" else "NOT granted").append('\n')

                append(if (notifPerm) "✓ " else "! ").append("Pairing prompt notification permission: ")
                append(if (notifPerm) "ok" else "NOT granted (Android 13+)").append('\n')

                append(if (paired) "✓ " else "✗ ").append("Wireless debugging pairing: ")
                append(if (paired) "done" else "NOT paired").append('\n')

                append(if (wifiDebug) "✓ " else "✗ ").append("Wireless debugging: ")
                append(if (wifiDebug) "ON" else "OFF (turn ON; tick \"Always allow on this network\")").append('\n')

                append(if (autostartAck) "✓ " else "! ").append("Autostart/Battery setup: ")
                append(if (autostartAck) "confirmed" else "not confirmed (required on MIUI)").append('\n')

                append(if (enabled) "● " else "○ ").append("Ad blocking: ")
                append(if (enabled) "enabled" else "disabled").append('\n')
                append(if (Store.isSkipMode(this@MainActivity)) "↻ " else "🔇 ").append("Mode: ")
                append(if (Store.isSkipMode(this@MainActivity)) "Skip (force-stop + restart Spotify)" else "Mute only (no Spotify restart)").append('\n')

                append('\n')
                when {
                    !notif -> append("Next: tap Step 1 and grant notification access.")
                    !paired -> append("Next: tap Step 2 and pair Wireless debugging.")
                    !autostartAck && shouldShowAutostartStep() ->
                        append("Next: tap Step 3 and allow Autostart + No restrictions battery.")
                    else -> append("Ready. Keep Wi-Fi and Wireless debugging ON. Spotify ads should be skipped; if skip fails, audio is muted.")
                }
            }
            statusView.text = lines
            statusView.setTextColor(if (notif && paired) Color.parseColor("#1B5E20") else Color.parseColor("#8B0000"))

            if (::logView.isInitialized) logView.text = Store.logs(this).ifBlank { "(no events yet)" }
        }
    }

    private fun hasNotificationAccess(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners").orEmpty()
        val wanted = ComponentName(this, AdWatcherService::class.java)
        if (flat.split(':').any { ComponentName.unflattenFromString(it) == wanted }) return true
        val nm = getSystemService(NotificationManager::class.java)
        return runCatching { nm?.isNotificationListenerAccessGranted(wanted) == true }.getOrDefault(false)
    }

    private fun needsNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED

    private fun requestNotifPermission(requestCode: Int) {
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), requestCode)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        when (requestCode) {
            REQ_NOTIF_PAIR -> {
                if (!granted) {
                    Store.log(this, "Notifications blocked — pairing prompt may not appear; use manual code entry")
                    toast("Notifications blocked; pairing prompt may not show (manual code still works)")
                }
                refresh()
                // Continue pairing flow anyway (manual entry still works).
                startPairingHelper()
            }
            REQ_NOTIF_ALLOW -> {
                if (!granted) openNotificationSettings()
                refresh()
            }
        }
    }

    // ---------------------- small UI helpers ----------------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun section(text: String) = TextView(this).apply {
        this.text = text
        textSize = 15f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(Color.parseColor("#0B3D24"))
        setPadding(0, dp(22), 0, dp(8))
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(Color.parseColor("#444444"))
        setPadding(0, dp(6), 0, dp(6))
        setLineSpacing(0f, 1.15f)
    }

    private fun button(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        gravity = Gravity.CENTER
        setOnClickListener { onClick() }
    }

    private fun toast(msg: String) {
        if (msg.isBlank()) return
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    companion object {
        private const val REQ_NOTIF_ALLOW = 701
        private const val REQ_NOTIF_PAIR = 702
    }
}
