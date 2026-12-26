package dev.latchet.app

import android.app.PendingIntent
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import java.io.File

class QuickTile : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collector: Job? = null
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        syncTile()
    }

    override fun onTileAdded() {
        super.onTileAdded()
        syncTile()
    }

    override fun onStartListening() {
        super.onStartListening()
        getSharedPreferences("network", MODE_PRIVATE).registerOnSharedPreferenceChangeListener(prefsListener)
        syncTile()
        collector?.cancel()
        collector = scope.launch {
            Connection.screen.drop(1).collect { syncTile() }
        }
    }

    override fun onStopListening() {
        getSharedPreferences("network", MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(prefsListener)
        collector?.cancel()
        collector = null
        super.onStopListening()
    }

    override fun onDestroy() {
        getSharedPreferences("network", MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(prefsListener)
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        if (isLocked) {
            unlockAndRun { handleClick() }
        } else {
            handleClick()
        }
    }

    private fun handleClick() {
        val screen = Connection.screen.value
        val enrolled = hasEnrolledNode(File(noBackupFilesDir, "node"))
        val consented = VpnService.prepare(this) == null
        val exitWanted = getSharedPreferences("network", MODE_PRIVATE).getBoolean("exit", false)
        when (tileClickAction(screen, enrolled, consented, exitWanted)) {
            TileAction.STOP -> startService(Intent(this, Tunnel::class.java).setAction(Tunnel.ACTION_STOP))
            TileAction.START -> startForegroundService(Intent(this, Tunnel::class.java))
            TileAction.OPEN_APP -> openApp(
                requestVpnConsent = enrolled && !consented && !requiresForget(screen) && !isExitBlocked(screen, exitWanted),
            )
            TileAction.NONE -> Unit
        }
    }

    private fun openApp(requestVpnConsent: Boolean) {
        val intent = Intent(this, Main::class.java)
            .setAction(if (requestVpnConsent) ACTION_REQUEST_VPN_CONSENT else ACTION_OPEN_HOME)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pending = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pending)
        } else {
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }

    private fun syncTile() {
        val tile = qsTile ?: return
        val prefs = getSharedPreferences("network", MODE_PRIVATE)
        val presentation = tilePresentation(
            screen = Connection.screen.value,
            enrolled = hasEnrolledNode(File(noBackupFilesDir, "node")),
            savedName = prefs.getString("displayName", null),
            savedSuffix = prefs.getString("suffix", null),
            vpnConsented = VpnService.prepare(this) == null,
            exitWanted = prefs.getBoolean("exit", false),
        )
        tile.icon = Icon.createWithResource(this, R.drawable.notify)
        tile.label = getString(R.string.tile_label)
        tile.subtitle = presentation.subtitleText ?: presentation.subtitleRes?.let(::getString)
        tile.state = when (presentation.status) {
            TileStatus.ACTIVE -> Tile.STATE_ACTIVE
            TileStatus.INACTIVE -> Tile.STATE_INACTIVE
        }
        tile.updateTile()
    }
}
