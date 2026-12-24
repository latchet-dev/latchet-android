package dev.latchet.app

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import kotlinx.coroutines.flow.distinctUntilChanged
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
}

class Tunnel : VpnService() {
    private var job: Job? = null
    private var wake: ParcelFileDescriptor? = null
    private val screenInteractive = MutableStateFlow(true)
    private val powerModes = Connection.uiVisible
        .combine(screenInteractive, ::powerMode)
        .distinctUntilChanged()
    private var screenReceiver: BroadcastReceiver? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            disconnect()
            return START_NOT_STICKY
        }
        if (job != null) return START_NOT_STICKY
        val channel = NotificationChannel("vpn", "Latchet", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        startForeground(1, Notification.Builder(this, "vpn").setSmallIcon(R.drawable.notify)
            .setContentTitle("Latchet").setContentText(getString(R.string.notify))
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, Main::class.java),
                PendingIntent.FLAG_IMMUTABLE)).setOngoing(true).build())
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
                        node.setPowerMode(powerMode(Connection.uiVisible.value, screenInteractive.value))
                        val status = node.status()
                        val prefs = getSharedPreferences("network", MODE_PRIVATE)
                        // Only browser approval returns the panel name. A bare key leaves the suffix as the label.
                        val displayName = if (key == null) prefs.getString("displayName", null) else network
                        prefs.edit()
                            .putString("name", status.name)
                            .putString("displayName", displayName)
                            .putString("suffix", status.network?.suffix).apply()
                        serve(node, pipe[0], displayName.orEmpty()) { code = it }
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

    private suspend fun serve(node: Node, stop: ParcelFileDescriptor, network: String, failed: (String?) -> Unit) {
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
            try {
                val config = Packet.config(node)
                val data = JSONObject(config)
                val dns = data.getString("dns")
                val mtu = data.getInt("mtu")
                val builder = Builder().setSession("Latchet").setMtu(mtu)
                    .addAddress(data.getString("address"), 32).addDnsServer(dns)
                    .allowFamily(OsConstants.AF_INET6).addDisallowedApplication(packageName)
                val suffix = data.getString("suffix")
                if (suffix.isNotBlank()) builder.addSearchDomain(suffix)
                val routes = data.getJSONArray("routes")
                for (i in 0 until routes.length()) {
                    val (ip, bits) = routes.getString(i).split('/')
                    val address = InetAddress.getByName(ip)
                    val prefix = bits.toInt()
                    if (i == 0 || privateRoute(address.address, prefix)) builder.addRoute(address, prefix)
                }
                currentCoroutineContext().ensureActive()
                checkNotNull(builder.establish()).use { tun ->
                    Connection.node = node
                    coroutineScope {
                        val power = launch {
                            powerModes.collect { mode ->
                                node.setPowerMode(mode)
                            }
                        }
                        val monitor = launch {
                            var version = -1L
                            while (isActive) {
                                val status = node.status()
                                val next = phase(status.state)
                                if (next == Phase.ERROR) failed(status.code)
                                check(next != Phase.ERROR)
                                if (version != status.mapVersion) {
                                    check(config == Packet.config(node))
                                    version = status.mapVersion
                                }
                                ensureActive()
                                Connection.screen.value = Screen(next, status.name, network, suffix, status.ip6, status.peers, status.code)
                                val mode = powerMode(Connection.uiVisible.value, screenInteractive.value)
                                val interval = pollIntervalMs(mode)
                                if (mode == PowerMode.FOREGROUND) {
                                    delay(interval)
                                } else {
                                    withTimeoutOrNull(interval) {
                                        powerModes.first { it == PowerMode.FOREGROUND }
                                    }
                                }
                            }
                        }
                        monitor.invokeOnCompletion { wake?.close() }
                        pump(tun.fileDescriptor, replies.fileDescriptor, stop.fileDescriptor,
                            handle, InetAddress.getByName(dns).address, mtu)
                        monitor.cancel()
                        power.cancel()
                    }
                }
            } finally {
                Packet.detach(handle)
            }
        } }
    }

    private fun disconnect() {
        Connection.screen.value = Connection.screen.value.copy(phase = Phase.STOPPING)
        job?.cancel()
        wake?.close()
        if (job == null) stopSelf()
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
