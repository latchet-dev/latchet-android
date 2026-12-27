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
import kotlinx.coroutines.launch
import java.io.File

class QuickTile : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collector: Job? = null
    private val tileUpdater = TileUpdater()
    private val tileIcon: Icon by lazy(LazyThreadSafetyMode.NONE) {
        Icon.createWithResource(this, R.drawable.notify)
    }
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        if (collector?.isActive == true) {
            startCollector()
        } else {
            syncTile()
        }
    }

    override fun onTileAdded() {
        super.onTileAdded()
        tileUpdater.reset()
        syncTile()
    }

    override fun onStartListening() {
        super.onStartListening()
        tileUpdater.reset()
        networkPrefs().registerOnSharedPreferenceChangeListener(prefsListener)
        startCollector()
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
        val action = tileClickAction(
            screen = Connection.screen.value,
            isEnrolled = { hasEnrolledNode(File(noBackupFilesDir, "node")) },
            isVpnConsented = { VpnService.prepare(this) == null },
        )
        when (action) {
            TileAction.STOP -> startService(Intent(this, Tunnel::class.java).setAction("stop"))
            TileAction.START -> startForegroundService(Intent(this, Tunnel::class.java))
            TileAction.OPEN_APP -> openApp()
            TileAction.NONE -> Unit
        }
    }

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

    private fun startCollector() {
        collector?.cancel()
        collector = scope.launch {
            Connection.screen
                .tileSnapshots(exitSelection = { readExitSelection(networkPrefs()) })
                .collect(::syncTile)
        }
    }

    private fun syncTile(
        snapshot: TileSnapshot = tileSnapshot(Connection.screen.value, readExitSelection(networkPrefs())),
    ) {
        val tile = qsTile ?: return
        val prefs = networkPrefs()
        val presentation = tilePresentation(
            snapshot = snapshot,
            savedName = prefs.getString(PREF_DISPLAY_NAME, null),
            savedSuffix = prefs.getString(PREF_SUFFIX, null),
            isEnrolled = { hasEnrolledNode(File(noBackupFilesDir, "node")) },
            isVpnConsented = { VpnService.prepare(this) == null },
        )
        tileUpdater.applyIfChanged(presentation) { next ->
            tile.icon = tileIcon
            tile.label = getString(R.string.tile_label)
            tile.subtitle = next.subtitleText ?: next.subtitleRes?.let(::getString)
            tile.state = when (next.status) {
                TileStatus.ACTIVE -> Tile.STATE_ACTIVE
                TileStatus.INACTIVE -> Tile.STATE_INACTIVE
            }
            tile.updateTile()
        }
    }
}
