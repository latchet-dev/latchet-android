package dev.latchet.app

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.system.Os
import java.io.FileDescriptor
import android.system.OsConstants
import dev.latchet.Latchet
import dev.latchet.LatchetException
import dev.latchet.Node
import dev.latchet.PowerMode
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import java.io.File
import java.net.InetAddress

internal object Connection {
    val screen = MutableStateFlow(Screen())
    val uiVisible = MutableStateFlow(false)
    var key: String? = null
    var requestedName: String? = null
    var networkName: String? = null
    /** The running node, for connection tests from the screen. */
    @Volatile var node: Node? = null
    /** Makes the running VPN read the exit node switch again. */
    @Volatile var reload: () -> Unit = {}
}

class Tunnel : VpnService() {
    companion object {
        internal const val ACTION_STOP = "stop"
        internal const val ACTION_DISABLE_EXIT = "disable_exit"
    }

    private var job: Job? = null
    private var wake: ParcelFileDescriptor? = null
    private val screenInteractive = MutableStateFlow(true)
    private val powerModes = Connection.uiVisible
        .combine(screenInteractive, ::powerMode)
        .delayBackground()
    private var screenReceiver: BroadcastReceiver? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                disconnect()
                return START_NOT_STICKY
            }
            ACTION_DISABLE_EXIT -> {
                if (job?.isActive == true) {
                    getSharedPreferences("network", MODE_PRIVATE).edit().putBoolean("exit", false).apply()
                    reload()
                } else if (job == null) {
                    stopSelf(startId)
                }
                return START_NOT_STICKY
            }
        }
        if (job != null) return START_NOT_STICKY
        val channel = NotificationChannel("vpn", "Latchet", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        startForeground(1, notification(R.string.notify))
        val key = Connection.key
        val name = Connection.requestedName ?: key?.let { deviceName(android.os.Build.MODEL) }
        val network = Connection.networkName
        Connection.networkName = null
        Connection.key = null
        Connection.requestedName = null
        val pipe = ParcelFileDescriptor.createPipe()
        wake = pipe[1]
        val ui = Connection.screen
        ui.value = ui.value.copy(phase = Phase.CONNECTING, code = null)
        registerScreenReceiver()
        job = CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.UNDISPATCHED) {
            var end = Phase.OFFLINE
            var code: String? = null
            try {
                withContext(Dispatchers.IO) {
                    Latchet.up(key, File(noBackupFilesDir, "node"), name).use { node ->
                        val initialMode = powerMode(Connection.uiVisible.value, screenInteractive.value)
                        node.setPowerMode(initialMode)
                        val status = node.status()
                        val prefs = getSharedPreferences("network", MODE_PRIVATE)
                        // A server that keeps no panel name leaves the one browser approval gave, if any.
                        val displayName = status.network?.name
                            ?: if (key == null) prefs.getString("displayName", null) else network
                        prefs.edit()
                            .putString("name", status.name)
                            .putString("displayName", displayName)
                            .putString("suffix", status.network?.suffix).apply()
                        serve(node, pipe[0], displayName.orEmpty(), initialMode) { code = it }
                    }
                }
            } catch (e: Exception) {
                if (isActive) {
                    end = Phase.ERROR
                    if (e is LatchetException) code = e.code
                }
            } finally {
                Connection.node = null
                pipe[0].close()
                mainExecutor.execute {
                    unregisterScreenReceiver()
                    wake?.close()
                    wake = null
                    job = null
                    ui.value = ui.value.copy(phase = end, code = code, peers = emptyList())
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun serve(
        node: Node,
        stop: ParcelFileDescriptor,
        network: String,
        initialMode: PowerMode,
        failed: (String?) -> Unit,
    ) {
        val read = FileDescriptor()
        val write = FileDescriptor()
        Os.socketpair(OsConstants.AF_UNIX, OsConstants.SOCK_DGRAM, 0, read, write)
        val pair = try {
            arrayOf(ParcelFileDescriptor.dup(read), ParcelFileDescriptor.dup(write))
        } finally {
            Os.close(read)
            Os.close(write)
        }
        pair[0].use { replies -> pair[1].use { output ->
            val handle = Packet.attach(node, output.fd)
            check(handle != 0L)
            var tun: ParcelFileDescriptor? = null
            try {
                Connection.reload = ::reload
                var label = network
                var appliedMode = initialMode
                var notified = R.string.notify
                do {
                    val config = Packet.config(node)
                    val data = JSONObject(config)
                    val exits = data.optJSONObject("exit")?.getJSONArray("via")
                        ?.let { via -> List(via.length()) { via.getString(it) } }.orEmpty()
                    val wanted = exitWanted()
                    val suffix = data.getString("suffix")
                    val next = builder(data, wanted)
                    currentCoroutineContext().ensureActive()
                    // The new interface takes over before the old one closes, so nothing leaves in between.
                    val current = checkNotNull(next.establish())
                    tun?.close()
                    tun = current
                    Connection.node = node
                    val again = coroutineScope {
                        val power = launch {
                            powerModes.collect { mode ->
                                if (mode != appliedMode) {
                                    node.setPowerMode(mode)
                                    appliedMode = mode
                                }
                            }
                        }
                        val monitor = launch {
                            var version = -1L
                            while (isActive) {
                                val status = node.status()
                                val phase = phase(status.state)
                                if (phase == Phase.ERROR) failed(status.code)
                                check(phase != Phase.ERROR)
                                if (version != status.mapVersion) {
                                    if (config != Packet.config(node)) reload()
                                    version = status.mapVersion
                                }
                                ensureActive()
                                status.network?.name?.takeIf { it != label }?.let {
                                    label = it
                                    getSharedPreferences("network", MODE_PRIVATE).edit().putString("displayName", it).apply()
                                }
                                val screen = Screen(phase, status.name, label, suffix, status.ip6,
                                    status.peers, status.code, exits, wanted)
                                Connection.screen.value = screen
                                val textRes = notificationText(screen, wanted)
                                if (textRes != notified) {
                                    // Updates the ongoing foreground VPN service notification (ID 1).
                                    @Suppress("NotificationPermission")
                                    getSystemService(NotificationManager::class.java).notify(1, notification(textRes))
                                    notified = textRes
                                }
                                val interactive = screenInteractive.value
                                val interval = pollIntervalMs(interactive)
                                if (interactive) delay(interval)
                                else withTimeoutOrNull(interval) { screenInteractive.first { it } }
                            }
                        }
                        monitor.invokeOnCompletion { if (it != null && it !is CancellationException) wake?.close() }
                        // The switch can change while the interface is being set up.
                        if (wanted != exitWanted()) reload()
                        pump(current.fileDescriptor, replies.fileDescriptor, stop.fileDescriptor,
                            handle, InetAddress.getByName(data.getString("dns")).address, data.getInt("mtu"))
                            .also {
                                monitor.cancel()
                                power.cancel()
                            }
                    }
                } while (again)
            } finally {
                Connection.reload = {}
                tun?.close()
                Packet.detach(handle)
            }
        } }
    }

    private fun notification(textRes: Int): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, Main::class.java)
                .setAction(ACTION_OPEN_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(this, "vpn")
            .setSmallIcon(R.drawable.notify)
            .setContentTitle("Latchet")
            .setContentText(getString(textRes))
            .setContentIntent(contentIntent)
            .setOngoing(true)
        if (textRes == R.string.notify_exit_blocked) {
            val disableIntent = PendingIntent.getService(
                this,
                1,
                Intent(this, Tunnel::class.java).setAction(ACTION_DISABLE_EXIT),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(
                Notification.Action.Builder(
                    null as Icon?,
                    getString(R.string.turn_off_exit),
                    disableIntent,
                ).build(),
            )
        }
        return builder.build()
    }

    private fun exitWanted() = getSharedPreferences("network", MODE_PRIVATE).getBoolean("exit", false)

    private fun reload() {
        try {
            wake?.let { Os.write(it.fileDescriptor, byteArrayOf(1), 0, 1) }
        } catch (_: Exception) {
            // The VPN is already stopping.
        }
    }

    private fun builder(data: JSONObject, exiting: Boolean): Builder {
        val dns = data.getString("dns")
        val builder = Builder().setSession("Latchet").setMtu(data.getInt("mtu"))
            .addAddress(data.getString("address"), 32).addDnsServer(dns)
            .addDisallowedApplication(packageName)
        val suffix = data.getString("suffix")
        if (suffix.isNotBlank()) builder.addSearchDomain(suffix)
        val routes = data.getJSONArray("routes")
        for (i in 0 until routes.length()) {
            val (ip, bits) = routes.getString(i).split('/')
            val address = InetAddress.getByName(ip)
            val prefix = bits.toInt()
            if (i == 0 || privateRoute(address.address, prefix)) builder.addRoute(address, prefix)
        }
        // An exit node carries IPv4 only. Left alone, IPv6 would go around it;
        // blocked, apps fall back to IPv4.
        if (exiting) internetRoutes.forEach { (ip, bits) -> builder.addRoute(ip, bits) }
        else builder.allowFamily(OsConstants.AF_INET6)
        return builder
    }

    private fun disconnect() {
        if (job == null) {
            if (!Connection.screen.value.idle) {
                Connection.screen.value = Connection.screen.value.copy(phase = Phase.OFFLINE, peers = emptyList())
            }
            stopSelf()
            return
        }
        Connection.screen.value = Connection.screen.value.copy(phase = Phase.STOPPING)
        job?.cancel()
        wake?.close()
    }

    private fun registerScreenReceiver() {
        if (screenReceiver == null) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    when (intent.action) {
                        Intent.ACTION_SCREEN_ON -> screenInteractive.value = true
                        Intent.ACTION_SCREEN_OFF -> screenInteractive.value = false
                    }
                }
            }
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(receiver, filter)
            }
            screenReceiver = receiver
        }
        screenInteractive.value = getSystemService(PowerManager::class.java)?.isInteractive ?: true
    }

    private fun unregisterScreenReceiver() {
        screenReceiver?.let {
            unregisterReceiver(it)
            screenReceiver = null
        }
    }

    override fun onRevoke() = mainExecutor.execute { disconnect() }
    override fun onDestroy() {
        unregisterScreenReceiver()
        job?.cancel()
        wake?.close()
        super.onDestroy()
    }
}
