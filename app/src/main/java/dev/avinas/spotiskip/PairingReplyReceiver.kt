package dev.avinas.spotiskip

import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/** Receives the pairing code typed into the notification's RemoteInput reply box. */
class PairingReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != PairingService.ACTION_REPLY) return
        val results = RemoteInput.getResultsFromIntent(intent) ?: return
        val code = results.getCharSequence(PairingService.KEY_CODE)?.toString()?.trim()
            ?.filter { it.isDigit() }.orEmpty()
        if (code.isEmpty()) {
            Store.log(context, "Pairing notification reply had no digits")
            return
        }
        val svc = Intent(context, PairingService::class.java)
            .setAction(PairingService.ACTION_CODE)
            .putExtra(PairingService.EXTRA_CODE, code)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(svc)
        } else {
            context.startService(svc)
        }
    }
}
