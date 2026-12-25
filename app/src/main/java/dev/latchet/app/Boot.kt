package dev.latchet.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService

/** Reconnects after a restart when the user asked for it and still has VPN permission. */
class Boot : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val store = ProfileStore.from(context)
        store.migrateLegacyIfNeeded()
        val active = store.activeProfile() ?: return
        if (!active.autostart || active.name.isBlank()) return
        if (VpnService.prepare(context) != null) return
        context.startForegroundService(
            Intent(context, Tunnel::class.java).putExtra(Tunnel.EXTRA_PROFILE_ID, active.id),
        )
    }
}
