package dev.latchet.app

import android.Manifest
import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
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
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal object Connection {
    val screen = MutableStateFlow(Screen())
    val uiVisible = MutableStateFlow(false)
    var key: String? = null
    var requestedName: String? = null
    var networkName: String? = null
    /** The running node, for connection tests from the screen. */
    @Volatile var node: Node? = null
    /** Applies an exit selection change to the running VPN, returning false if native setExit failed. */
    @Volatile var applyExit: ((ExitSelection) -> Boolean)? = null
    val refreshRequests = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    /** Requests an immediate status refresh from the running monitor. */
    fun requestRefresh() {
        refreshRequests.tryEmit(Unit)
    }
}

class Tunnel : VpnService() {
    companion object {
        private const val NOTIFY_VPN_ID = 1
        private const val NOTIFY_UNENROLLED_ID = 2
        private const val ALWAYS_ON_RETRY_INITIAL_MS = 2_000L
        private const val ALWAYS_ON_RETRY_MAX_MS = 30_000L
    }

    private var job: Job? = null
    private var lastStartId = 0
    @Volatile private var alwaysOnSession = false
    @Volatile private var lockdownSession = false
    @Volatile private var wake: ParcelFileDescriptor? = null
    private val screenInteractive = MutableStateFlow(true)
    private val powerModes = Connection.uiVisible
        .combine(screenInteractive, ::powerMode)
        .delayBackground()
    private var screenReceiver: BroadcastReceiver? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == "stop") {
            disconnect()
            return START_NOT_STICKY
        }
        // VpnService.isAlwaysOn() returns false until Builder.establish() creates a TUN interface;
        // Android's Always-on launcher starts the service with SERVICE_INTERFACE (or null on START_STICKY restart).
        val liveAlwaysOn = isAlwaysOn
        val alwaysOn = liveAlwaysOn ||
            intent == null ||
            intent.action == SERVICE_INTERFACE ||
            (job != null && alwaysOnSession)
        val lockdown = if (liveAlwaysOn) isLockdownEnabled else lockdownSession
        alwaysOnSession = alwaysOn
        lockdownSession = lockdown
        if (job != null) {
            Connection.screen.value = Connection.screen.value.copy(
                alwaysOn = alwaysOn,
                lockdown = lockdown,
            )
            return if (alwaysOn) START_STICKY else START_NOT_STICKY
        }
        val nodeDir = File(noBackupFilesDir, "node")
        if (Connection.key == null && !hasEnrolledNode(nodeDir)) {
            val manager = ensureNotificationChannel()
            // Satisfy startForegroundService if triggered via foreground start, then stop cleanly.
            startForeground(NOTIFY_VPN_ID, notification(R.string.notify_unenrolled, ongoing = false))
            stopForeground(STOP_FOREGROUND_REMOVE)
            notifyIfPermitted(manager, NOTIFY_UNENROLLED_ID, notification(R.string.notify_unenrolled, ongoing = false))
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val manager = ensureNotificationChannel()
        manager.cancel(NOTIFY_UNENROLLED_ID)
        startForeground(NOTIFY_VPN_ID, notification(R.string.notify))
        var key = Connection.key
        val name = Connection.requestedName ?: key?.let { deviceName(android.os.Build.MODEL) }
        val network = Connection.networkName
        Connection.networkName = null
        Connection.key = null
        Connection.requestedName = null
        val ui = Connection.screen
        ui.value = ui.value.copy(
            phase = Phase.CONNECTING,
            code = null,
            alwaysOn = alwaysOn,
            lockdown = lockdown,
        )
        registerScreenReceiver()
        job = CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.UNDISPATCHED) {
            var end = Phase.OFFLINE
            var code: String? = null
            var retryDelayMs = ALWAYS_ON_RETRY_INITIAL_MS
            try {
                while (isActive) {
                    val pipe = ParcelFileDescriptor.createPipe()
                    wake = pipe[1]
                    var serveFailure: String? = null
                    try {
                        withContext(Dispatchers.IO) {
                            Latchet.up(key, nodeDir, name).use { node ->
                                key = null
                                retryDelayMs = ALWAYS_ON_RETRY_INITIAL_MS
                                val initialMode = powerMode(Connection.uiVisible.value, screenInteractive.value)
                                node.setPowerMode(initialMode)
                                val status = node.status()
                                val prefs = networkPrefs()
                                // A server that keeps no panel name leaves the one browser approval gave, if any.
                                val displayName = status.network?.name
                                    ?: if (network == null) prefs.getString(PREF_DISPLAY_NAME, null) else network
                                prefs.edit()
                                    .putString(PREF_NAME, status.name)
                                    .putString(PREF_DISPLAY_NAME, displayName)
                                    .putString(PREF_SUFFIX, status.network?.suffix).apply()
                                serve(node, pipe[0], displayName.orEmpty(), initialMode) { serveFailure = it }
                            }
                        }
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (!isActive) break
                        val errorCode = (e as? LatchetException)?.code ?: serveFailure
                        val alwaysOnNow = isAlwaysOn || alwaysOnSession
                        val lockdownNow = if (isAlwaysOn) isLockdownEnabled else lockdownSession
                        val shouldRetry = alwaysOnNow &&
                            hasEnrolledNode(nodeDir) &&
                            failure(errorCode) == R.string.failure
                        if (!shouldRetry) {
                            end = Phase.ERROR
                            code = errorCode
                            break
                        }
                        ui.value = ui.value.copy(
                            phase = Phase.CONNECTING,
                            code = errorCode ?: "server_unreachable",
                            peers = emptyList(),
                            exits = emptyList(),
                            exiting = false,
                            alwaysOn = alwaysOnNow,
                            lockdown = lockdownNow,
                        )
                        waitBeforeAlwaysOnRetry(retryDelayMs)
                        retryDelayMs = (retryDelayMs * 2).coerceAtMost(ALWAYS_ON_RETRY_MAX_MS)
                    } finally {
                        Connection.node = null
                        pipe[0].close()
                        if (wake === pipe[1]) {
                            wake = null
                        }
                        pipe[1].close()
                    }
                }
            } finally {
                Connection.node = null
                mainExecutor.execute {
                    unregisterScreenReceiver()
                    wake?.close()
                    wake = null
                    job = null
                    ui.value = ui.value.copy(
                        phase = end,
                        code = code,
                        peers = emptyList(),
                        exits = emptyList(),
                        exiting = false,
                        alwaysOn = alwaysOnSession,
                        lockdown = lockdownSession,
                    )
                    // Without the ID this would also stop a connect request that just arrived.
                    stopSelf(lastStartId)
                }
            }
        }
        return if (alwaysOn) START_STICKY else START_NOT_STICKY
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
            val packetLock = Any()
            var detached = false
            val appliedExiting = AtomicBoolean(false)
            val notified = AtomicInteger(R.string.notify)

            fun applyPinnedExit(key: String?): Boolean = synchronized(packetLock) {
                !detached && Packet.setExit(handle, key)
            }

            fun updateNotification(screen: Screen, selection: ExitSelection) {
                val textRes = notificationText(screen, selection)
                if (notified.getAndSet(textRes) != textRes) {
                    // Updates the ongoing foreground VPN service notification (ID 1).
                    notifyIfPermitted(
                        getSystemService(NotificationManager::class.java),
                        NOTIFY_VPN_ID,
                        notification(textRes),
                    )
                }
            }

            try {
                Connection.applyExit = { next ->
                    applyExitSelection(
                        selection = next,
                        currentlyExiting = appliedExiting.get(),
                        applyNative = ::applyPinnedExit,
                        persist = { writeExitSelection(networkPrefs(), it) },
                        reload = ::reload,
                        updateNotification = { updateNotification(Connection.screen.value, it) },
                    )
                }
                var label = network
                var appliedMode = initialMode
                do {
                    val config = Packet.config(node)
                    val data = JSONObject(config)
                    val exits = data.optJSONObject("exit")?.getJSONArray("via")
                        ?.let { via -> List(via.length()) { via.getString(it) } }.orEmpty()
                    val selection = exitSelection()
                    val wanted = selection.enabled
                    appliedExiting.set(wanted)
                    check(applyPinnedExit(selection.pinnedKey))
                    val suffix = data.getString("suffix")
                    val next = builder(data, wanted)
                    currentCoroutineContext().ensureActive()
                    // The new interface takes over before the old one closes, so nothing leaves in between.
                    val dns = InetAddress.getByName(data.getString("dns")).address
                    val current = checkNotNull(next.establish())
                    val previous = tun
                    tun = current
                    Packet.setTarget(handle, current.fd, dns)
                    previous?.close()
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
                            monitorStatus(
                                uiVisible = Connection.uiVisible,
                                screenInteractive = screenInteractive,
                                nativeEvents = node.nativeEvents(),
                                refreshRequests = Connection.refreshRequests,
                            ) {
                                val status = node.status()
                                val phase = phase(status.state)
                                if (phase == Phase.ERROR) failed(status.code)
                                check(phase != Phase.ERROR)
                                if (version != status.mapVersion) {
                                    if (config != Packet.config(node)) reload()
                                    version = status.mapVersion
                                }
                                currentCoroutineContext().ensureActive()
                                status.network?.name?.takeIf { it != label }?.let {
                                    label = it
                                    networkPrefs().edit().putString(PREF_DISPLAY_NAME, it).apply()
                                }
                                val liveAlwaysOn = isAlwaysOn
                                val liveLockdown = isLockdownEnabled
                                alwaysOnSession = liveAlwaysOn
                                lockdownSession = liveLockdown
                                val screen = Screen(
                                    phase = phase,
                                    name = status.name,
                                    network = label,
                                    suffix = suffix,
                                    ip6 = status.ip6,
                                    peers = status.peers,
                                    code = status.code,
                                    exits = exits,
                                    exiting = wanted,
                                    alwaysOn = liveAlwaysOn,
                                    lockdown = liveLockdown,
                                )
                                Connection.screen.value = screen
                                val activeExit = exitSelection()
                                if (activeExit is ExitSelection.Pinned) {
                                    val refreshedName = pinnedDisplayName(screen, activeExit)
                                    if (refreshedName != activeExit.name) {
                                        networkPrefs().edit()
                                            .putString(PREF_EXIT_NAME, refreshedName).apply()
                                    }
                                }
                                updateNotification(screen, activeExit)
                            }
                        }
                        monitor.invokeOnCompletion { if (it != null && it !is CancellationException) wake?.close() }
                        // The exit selection can change while the interface is being set up.
                        val currentSelection = exitSelection()
                        if (currentSelection != selection) {
                            check(applyPinnedExit(currentSelection.pinnedKey))
                            if (wanted != currentSelection.enabled) reload()
                        }
                        pump(current.fileDescriptor, replies.fileDescriptor, stop.fileDescriptor,
                            handle, data.getInt("mtu"))
                            .also {
                                monitor.cancel()
                                power.cancel()
                            }
                    }
                } while (again)
            } finally {
                Connection.applyExit = null
                synchronized(packetLock) {
                    detached = true
                }
                Packet.setTarget(handle, -1, null)
                tun?.close()
                Packet.detach(handle)
            }
        } }
    }

    private suspend fun waitBeforeAlwaysOnRetry(delayMs: Long) {
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val hasNetworkNow = connectivity?.activeNetwork?.let { net ->
            val caps = connectivity.getNetworkCapabilities(net)
            caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        } == true
        if (connectivity == null || hasNetworkNow) {
            delay(delayMs)
            return
        }
        val available = CompletableDeferred<Unit>()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                available.complete(Unit)
            }
        }
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        var registered = false
        try {
            connectivity.registerNetworkCallback(request, callback)
            registered = true
            withTimeoutOrNull(delayMs) { available.await() }
        } catch (_: RuntimeException) {
            delay(delayMs)
        } finally {
            if (registered) {
                try {
                    connectivity.unregisterNetworkCallback(callback)
                } catch (_: IllegalArgumentException) {
                    // Already unregistered.
                }
            }
        }
    }

    private fun notifyIfPermitted(manager: NotificationManager, id: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        ) {
            manager.notify(id, notification)
        }
    }

    private fun ensureNotificationChannel(): NotificationManager {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel("vpn", "Latchet", NotificationManager.IMPORTANCE_LOW)
        manager.createNotificationChannel(channel)
        return manager
    }

    private fun notification(textRes: Int, ongoing: Boolean = true): Notification =
        Notification.Builder(this, "vpn")
            .setSmallIcon(R.drawable.notify)
            .setContentTitle("Latchet")
            .setContentText(getString(textRes))
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0, Intent(this, Main::class.java), PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .build()

    private fun exitSelection() = readExitSelection(networkPrefs())

    private fun reload() {
        try {
            wake?.let { Os.write(it.fileDescriptor, byteArrayOf(1), 0, 1) }
        } catch (_: Exception) {
            // The VPN is already stopping.
        }
    }

    private fun builder(data: JSONObject, exiting: Boolean): Builder {
        val dns = data.getString("dns")
        val routes = data.getJSONArray("routes")
        val addressV6 = if (data.isNull("address_v6")) null else data.getString("address_v6")
        val overlayV6 = if (data.isNull("overlay_v6")) null else data.getString("overlay_v6")
        val plan = vpnPlan(
            addressV4 = data.getString("address"),
            routesV4 = List(routes.length()) { routes.getString(it) },
            addressV6 = addressV6,
            overlayV6 = overlayV6,
            exiting = exiting,
        )
        val builder = Builder().setSession("Latchet").setMtu(data.getInt("mtu"))
            .setBlocking(false)
            .addDnsServer(dns)
            .addDisallowedApplication(packageName)
        val suffix = data.getString("suffix")
        if (suffix.isNotBlank()) builder.addSearchDomain(suffix)
        plan.addresses.forEach { (ip, prefix) -> builder.addAddress(InetAddress.getByName(ip), prefix) }
        plan.routes.forEach { (ip, prefix) -> builder.addRoute(InetAddress.getByName(ip), prefix) }
        // An exit node carries IPv4 only. Left alone, IPv6 would go around it;
        // blocked, apps fall back to IPv4.
        if (plan.allowIpv6) builder.allowFamily(OsConstants.AF_INET6)
        return builder
    }

    private fun disconnect() {
        if (job == null) {
            if (!Connection.screen.value.idle) {
                Connection.screen.value = Connection.screen.value.copy(
                    phase = Phase.OFFLINE,
                    peers = emptyList(),
                    exits = emptyList(),
                    exiting = false,
                )
            }
            stopSelf(lastStartId)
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
