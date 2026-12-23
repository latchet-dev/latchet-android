package dev.latchet.app

import android.app.*
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.system.Os
import java.io.FileDescriptor
import android.system.OsConstants
import dev.latchet.Latchet
import dev.latchet.LatchetException
import dev.latchet.Node
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.io.File
import java.net.InetAddress

internal object Connection {
    val screen = MutableStateFlow(Screen())
    var key: String? = null
    var requestedName: String? = null
    var networkName: String? = null
    /** The running node, for connection tests from the screen. */
    @Volatile var node: Node? = null
}

class Tunnel : VpnService() {
    private var job: Job? = null
    private var wake: ParcelFileDescriptor? = null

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
        job = CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.UNDISPATCHED) {
            var end = Phase.OFFLINE
            var code: String? = null
            try {
                withContext(Dispatchers.IO) {
                    Latchet.up(key, File(noBackupFilesDir, "node"), name).use { node ->
                        val status = node.status()
                        val prefs = getSharedPreferences("network", MODE_PRIVATE)
                        // A server that keeps no panel name leaves the one browser approval gave, if any.
                        val displayName = status.network?.name
                            ?: if (key == null) prefs.getString("displayName", null) else network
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
                        val monitor = launch {
                            var version = -1L
                            var label = network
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
                                status.network?.name?.takeIf { it != label }?.let {
                                    label = it
                                    getSharedPreferences("network", MODE_PRIVATE).edit().putString("displayName", it).apply()
                                }
                                Connection.screen.value = Screen(next, status.name, label, suffix, status.ip6, status.peers, status.code)
                                delay(3000)
                            }
                        }
                        monitor.invokeOnCompletion { wake?.close() }
                        pump(tun.fileDescriptor, replies.fileDescriptor, stop.fileDescriptor,
                            handle, InetAddress.getByName(dns).address, mtu)
                        monitor.cancel()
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

    override fun onRevoke() = mainExecutor.execute { disconnect() }
    override fun onDestroy() {
        job?.cancel()
        wake?.close()
        super.onDestroy()
    }
}
