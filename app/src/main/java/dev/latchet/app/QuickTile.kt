package dev.latchet.app

import android.app.AlertDialog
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
        networkPrefs().registerOnSharedPreferenceChangeListener(prefsListener)
        syncTile()
        collector?.cancel()
        collector = scope.launch {
            Connection.vpn.drop(1).collect { syncTile() }
        }
        Connection.requestRefresh()
    }

    override fun onStopListening() {
        networkPrefs().unregisterOnSharedPreferenceChangeListener(prefsListener)
        collector?.cancel()
        collector = null
        super.onStopListening()
    }

    override fun onDestroy() {
        networkPrefs().unregisterOnSharedPreferenceChangeListener(prefsListener)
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
        val vpn = Connection.vpn.value
        val saved = savedNetworks(networkPrefs())
        val consented = VpnService.prepare(this) == null
        when (tileClickAction(vpn, networkScreens(vpn, saved), enrolled(saved), consented)) {
            TileAction.STOP -> startService(Intent(this, Tunnel::class.java).setAction("stop"))
            TileAction.CONFIRM_STOP -> showDialog(
                AlertDialog.Builder(this)
                    .setTitle(R.string.disconnect_lockdown_title)
                    .setMessage(R.string.disconnect_lockdown_hint)
                    .setPositiveButton(R.string.disconnect) { _, _ ->
                        startService(Intent(this, Tunnel::class.java).setAction("stop"))
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .create(),
            )
            TileAction.START -> startForegroundService(Intent(this, Tunnel::class.java))
            TileAction.OPEN_APP -> openApp()
            TileAction.NONE -> Unit
        }
    }

    private fun enrolled(saved: List<SavedNetwork>) =
        saved.any { it.enabled && hasEnrolledNode(networkDir(noBackupFilesDir, it.id)) }

    private fun openApp() {
        val intent = Intent(this, Main::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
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
        val prefs = networkPrefs()
        val vpn = Connection.vpn.value
        val saved = savedNetworks(prefs)
        val presentation = tilePresentation(
            vpn = vpn,
            enrolled = enrolled(saved),
            networks = networkScreens(vpn, saved),
            vpnConsented = VpnService.prepare(this) == null,
            exit = readExitChoice(prefs),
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
