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
import dev.latchet.Status
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger

internal object Connection {
    val vpn = MutableStateFlow(Vpn())
    val uiVisible = MutableStateFlow(false)
    /** The network to join with the next start of the service. */
    var join: PendingJoin? = null
    /** Why the last attempt to join a further network failed, until the user moves on. */
    val joinCode = MutableStateFlow<String?>(null)
    /** The running nodes by network, for connection tests from the screen. */
    @Volatile var nodes: Map<String, Node> = emptyMap()
    /** Applies an exit choice to the running VPN; false when the library refused it. */
    @Volatile var applyExit: ((ExitChoice) -> Boolean)? = null
    /** Takes one network off the running VPN and stops its node. */
    @Volatile var leave: (suspend (String) -> Unit)? = null
    val refreshRequests = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    /** Requests an immediate status refresh from the running monitors. */
    fun requestRefresh() {
        refreshRequests.tryEmit(Unit)
    }
}

/** How long the networks get to come up together before the VPN starts with those that did. */
private const val SETTLE_MS = 5_000L
private const val RETRY_MS = 15_000L
private const val RETRY_BACKGROUND_MS = 300_000L
/** No router has this key, so nothing leaves through the default route. */
private val NO_ROUTER = "0".repeat(64)

/** Codes of failures that only the app knows. */
internal const val ALREADY_JOINED = "already_joined"
internal const val UNKNOWN_FAILURE = "unknown"

/** A network ended for [code]; it cannot go on by itself. */
private class Ended(val code: String?) : Exception()

class Tunnel : VpnService() {
    private var job: Job? = null
    private var lastStartId = 0
    private var wake: ParcelFileDescriptor? = null
    private val screenInteractive = MutableStateFlow(true)
    private val powerModes = Connection.uiVisible
        .combine(screenInteractive, ::powerMode)
        .delayBackground()
    private var screenReceiver: BroadcastReceiver? = null

    private var group: Group? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == "stop") {
            disconnect()
            return START_NOT_STICKY
        }
        // One that arrives while the VPN is stopping waits for the next start.
        if (job != null && Connection.vpn.value.phase == Phase.STOPPING) return START_NOT_STICKY
        val join = Connection.join
        Connection.join = null
        if (job != null) {
            join?.let { group?.join(it) }
            return START_NOT_STICKY
        }
        val channel = NotificationChannel("vpn", "Latchet", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        startForeground(1, notification(R.string.notify))
        val pipe = ParcelFileDescriptor.createPipe()
        wake = pipe[1]
        registerScreenReceiver()
        val current = Group(pipe[0], join)
        group = current
        current.publish()
        job = CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.UNDISPATCHED) {
            var end = Phase.OFFLINE
            var code: String? = null
            try {
                withContext(Dispatchers.IO) { current.run() }
            } catch (e: Exception) {
                if (isActive) {
                    end = Phase.ERROR
                    code = (e as? Ended)?.code
                }
            } finally {
                pipe[0].close()
                mainExecutor.execute {
                    unregisterScreenReceiver()
                    wake?.close()
                    wake = null
                    job = null
                    group = null
                    val networks = Connection.vpn.value.networks.filter { it.phase == Phase.ERROR }
                    Connection.vpn.value = if (end == Phase.ERROR) Vpn(end, code, networks) else Vpn()
                    if (Connection.join != null) startForegroundService(Intent(this@Tunnel, Tunnel::class.java))
                    // Without the ID this would also stop a connect request that just arrived.
                    stopSelf(lastStartId)
                }
            }
        }
        return START_NOT_STICKY
    }

    /** A network on the VPN, or one that is trying to get there. */
    private class Member(val id: String, val pending: PendingJoin?) {
        var node: Node? = null
        /** The network's own id, which names it in the interface's description. */
        var network: String? = null
        /** Completes with the first outcome, good or bad. */
        val settled = CompletableDeferred<Unit>()
        var job: Job? = null
        /** Set between two attempts, and after the last one. */
        var down = false
        /** Set from a failure until the network is on the interface again. */
        var lost = false
        /** Set once the system sends the network's traffic to the interface. */
        var carried = false
        var status: Status? = null
        var label = pending?.network.orEmpty()
        var code: String? = null
        var failed = false
        var exits: List<String> = emptyList()
        var refused: List<Refused> = emptyList()
    }

    /** The networks of this device on one interface. */
    private inner class Group(private val stop: ParcelFileDescriptor, first: PendingJoin?) {
        private val prefs = networkPrefs()
        private val lock = Any()
        private val members: MutableList<Member> = savedNetworks(prefs).map { Member(it.id, null) }.toMutableList()
        private val joins = Channel<PendingJoin>(Channel.UNLIMITED)
        /** Completes once a network is on the interface, or fails when none can be. */
        private val started = CompletableDeferred<Unit>()
        private var handle = 0L
        private var applied = ""
        private var exiting = false
        private var ended: Ended? = null
        private val notified = AtomicInteger(R.string.notify)

        init {
            first?.let { members += Member(freeNetwork(members.map(Member::id)), it) }
        }

        fun join(pending: PendingJoin) {
            joins.trySend(pending)
        }

        suspend fun run() {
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
                // Not the directory of a network, so leaving one does not take the interface's addresses along.
                val dir = File(noBackupFilesDir, "interface").apply { mkdirs() }
                val opened = Packet.open(dir.path, output.fd)
                check(opened != 0L)
                synchronized(lock) { handle = opened }
                var tun: ParcelFileDescriptor? = null
                val nodes = CoroutineScope(currentCoroutineContext() + SupervisorJob())
                try {
                    synchronized(lock) { members.toList() }.forEach { start(nodes, it) }
                    nodes.launch { for (pending in joins) add(nodes, pending) }
                    withTimeoutOrNull(SETTLE_MS) {
                        synchronized(lock) { members.toList() }.forEach { it.settled.await() }
                    }
                    started.await()
                    Connection.applyExit = { choice ->
                        applyExitSelection(
                            choice = choice,
                            currentlyExiting = synchronized(lock) { exiting },
                            applyNative = ::applyExit,
                            persist = { writeExitChoice(prefs, it) },
                            reload = ::reload,
                            refresh = ::publish,
                        )
                    }
                    Connection.leave = ::leave
                    var data = JSONObject()
                    var again: Boolean
                    do {
                        val choice = readExitChoice(prefs)
                        check(applyExit(choice))
                        val config = Packet.describe(opened)
                        val wanted = choice.selection.enabled
                        val changed = synchronized(lock) {
                            (config != applied || wanted != exiting || tun == null).also {
                                applied = config
                                exiting = wanted
                            }
                        }
                        if (changed) {
                            data = JSONObject(config)
                            val next = builder(data, wanted)
                            currentCoroutineContext().ensureActive()
                            // The new interface takes over before the old one closes, so nothing leaves in between.
                            val dns = InetAddress.getByName(data.getString("dns")).address
                            val current = checkNotNull(next.establish())
                            val previous = tun
                            tun = current
                            Packet.setTarget(opened, current.fd, dns)
                            previous?.close()
                        }
                        read(data)
                        publish()
                        // The exit choice can change while the interface is being set up.
                        again = readExitChoice(prefs) != choice || pump(checkNotNull(tun).fileDescriptor, replies.fileDescriptor,
                            stop.fileDescriptor, opened, data.getInt("mtu"))
                        synchronized(lock) { ended }?.let { throw it }
                    } while (again)
                } finally {
                    Connection.applyExit = null
                    Connection.leave = null
                    Packet.setTarget(opened, -1, null)
                    tun?.close()
                    withContext(NonCancellable) { nodes.coroutineContext.job.cancelAndJoin() }
                    synchronized(lock) { handle = 0 }
                    Packet.detach(opened)
                }
            } }
        }

        private fun start(scope: CoroutineScope, member: Member) {
            member.job = scope.launch {
                while (true) {
                    val code: String? = try {
                        attempt(member)
                        null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        when (e) {
                            is Ended -> e.code
                            is LatchetException -> e.code
                            else -> null
                        }
                    }
                    val lost = settle(member, code)
                    if (lost) return@launch
                    // Someone who is looking at the screen gets another attempt soon.
                    withTimeoutOrNull(RETRY_BACKGROUND_MS) { Connection.uiVisible.first { it } }
                    delay(RETRY_MS)
                    synchronized(lock) { member.down = false }
                }
            }
        }

        private suspend fun add(scope: CoroutineScope, pending: PendingJoin) {
            val member = synchronized(lock) {
                Member(freeNetwork(members.map(Member::id)), pending).also { members += it }
            }
            publish()
            start(scope, member)
        }

        /** Runs the node of a network until it ends. */
        private suspend fun attempt(member: Member) {
            val dir = networkDir(noBackupFilesDir, member.id)
            val name = member.pending?.let { it.name ?: deviceName(Build.MODEL) }
            // Once it is saved, the network goes on with the identity in its directory.
            val key = member.pending?.key?.takeIf { savedNetworks(prefs).none { it.id == member.id } }
            Latchet.up(key, dir, name).use { node ->
                var mode = powerMode(Connection.uiVisible.value, screenInteractive.value)
                node.setPowerMode(mode)
                // Two networks can ask for the same name; the one this device joined first gets it.
                val earlier = synchronized(lock) { members.takeWhile { it !== member } }
                withTimeoutOrNull(SETTLE_MS) { earlier.forEach { it.settled.await() } }
                val first = node.status()
                synchronized(lock) {
                    member.network = first.network?.id
                    if (members.any { it !== member && it.network == member.network }) throw Ended(ALREADY_JOINED)
                    if (!Packet.add(handle, node)) throw Ended(null)
                    member.node = node
                    member.lost = false
                    Connection.nodes += member.id to node
                }
                try {
                    save(member, first)
                    update(member, first)
                    applyExit(readExitChoice(prefs))
                    member.settled.complete(Unit)
                    started.complete(Unit)
                    reload()
                    coroutineScope {
                        val power = launch {
                            powerModes.collect { next ->
                                if (next != mode) {
                                    node.setPowerMode(next)
                                    mode = next
                                }
                            }
                        }
                        try {
                            var version = first.mapVersion
                            monitorStatus(
                                uiVisible = Connection.uiVisible,
                                screenInteractive = screenInteractive,
                                nativeEvents = node.nativeEvents(),
                                refreshRequests = Connection.refreshRequests,
                            ) {
                                val status = node.status()
                                if (phase(status.state) == Phase.ERROR) throw Ended(status.code)
                                currentCoroutineContext().ensureActive()
                                if (version != status.mapVersion) {
                                    if (synchronized(lock) { applied } != Packet.describe(handle)) reload()
                                    version = status.mapVersion
                                }
                                save(member, status)
                                update(member, status)
                            }
                        } finally {
                            power.cancel()
                        }
                    }
                } finally {
                    synchronized(lock) {
                        member.node = null
                        member.status = null
                        member.carried = false
                        member.exits = emptyList()
                        Connection.nodes -= member.id
                        Packet.remove(handle, node)
                    }
                    reload()
                }
            }
        }

        private fun save(member: Member, status: Status) {
            val before = savedNetworks(prefs).firstOrNull { it.id == member.id }
            // A server that keeps no panel name leaves the one browser approval gave, if any.
            val label = status.network?.name ?: before?.displayName ?: member.pending?.network
            val now = SavedNetwork(member.id, status.name, label, status.network?.suffix ?: before?.suffix)
            if (now != before) saveNetwork(prefs, now)
            synchronized(lock) { member.label = label.orEmpty() }
        }

        private fun update(member: Member, status: Status) {
            synchronized(lock) {
                member.status = status
                member.code = status.code
            }
            publish()
        }

        /** Records that a network went down. True when it stays down. */
        private fun settle(member: Member, code: String?): Boolean {
            val saved = savedNetworks(prefs).any { it.id == member.id }
            val rejected = failure(code) != R.string.failure
            synchronized(lock) {
                member.code = code
                member.down = true
                member.lost = true
                member.failed = rejected || !saved
                if (!saved && members.size > 1) {
                    members.remove(member)
                    Connection.joinCode.value = code ?: UNKNOWN_FAILURE
                }
                if (members.all(Member::failed)) end(members.firstOrNull()?.code ?: code)
            }
            // The key in it was refused, so nothing on a server belongs to this directory.
            if (!saved && rejected) networkDir(noBackupFilesDir, member.id).deleteRecursively()
            member.settled.complete(Unit)
            publish()
            return member.failed
        }

        /** Ends the VPN because no network is left on it. Called with the lock held. */
        private fun end(code: String?) {
            val reason = Ended(code)
            ended = reason
            for (member in members) member.failed = true
            started.completeExceptionally(reason)
            reload()
        }

        private suspend fun leave(id: String) {
            val member = synchronized(lock) { members.firstOrNull { it.id == id } } ?: return
            if (readExitChoice(prefs).network == id) writeExitChoice(prefs, ExitChoice())
            member.job?.cancelAndJoin()
            synchronized(lock) { members.remove(member) }
            member.settled.complete(Unit)
            publish()
        }

        /**
         * Points the default route at the chosen network. While that network is not there, nothing
         * may leave through the exit node of another one.
         */
        private fun applyExit(choice: ExitChoice): Boolean = synchronized(lock) {
            val node = members.firstOrNull { it.id == choice.network }?.node
            when {
                handle == 0L -> false
                !choice.selection.enabled -> Packet.chooseExit(handle, null, null)
                node != null -> Packet.chooseExit(handle, node, choice.selection.pinnedKey)
                else -> Packet.chooseExit(handle, null, NO_ROUTER)
            }
        }

        /** Takes over what the interface says about each network. */
        private fun read(data: JSONObject) = synchronized(lock) {
            val networks = data.getJSONArray("networks")
            for (index in 0 until networks.length()) {
                val network = networks.getJSONObject(index)
                val member = members.firstOrNull { it.network == network.getString("id") } ?: continue
                member.carried = true
                member.exits = network.optJSONObject("exit")?.getJSONArray("via")
                    ?.let { via -> List(via.length()) { via.getString(it) } }.orEmpty()
                val refused = network.getJSONArray("refused")
                member.refused = List(refused.length()) { refused.getJSONObject(it) }.map { item ->
                    val owner = members.firstOrNull { it.network == item.optString("owner") }
                    Refused(item.getString("value"), owner?.label?.ifEmpty { null })
                }
            }
        }

        fun publish() {
            val (vpn, choice) = synchronized(lock) {
                val choice = readExitChoice(prefs)
                val networks = members.map { screen(it, choice) }
                val phase = if (ended != null) Phase.ERROR else overallPhase(networks)
                Vpn(phase, ended?.code, networks) to choice
            }
            mainExecutor.execute {
                if (group !== this || Connection.vpn.value.phase == Phase.STOPPING) return@execute
                Connection.vpn.value = vpn
                refreshPinnedName(vpn, choice)
                updateNotification(vpn, readExitChoice(prefs))
            }
        }

        private fun screen(member: Member, choice: ExitChoice): Screen {
            val status = member.status
            val phase = when {
                member.failed -> Phase.ERROR
                status == null -> Phase.CONNECTING
                else -> phase(status.state).takeIf { it != Phase.CONNECTED || member.carried } ?: Phase.CONNECTING
            }
            return Screen(
                phase = phase,
                name = status?.name ?: member.pending?.name.orEmpty(),
                network = member.label,
                suffix = status?.network?.suffix.orEmpty(),
                ip6 = status?.ip6.orEmpty(),
                peers = status?.peers.orEmpty(),
                code = member.code,
                exits = member.exits,
                exiting = exiting && choice.selection.enabled && choice.network == member.id,
                id = member.id,
                lost = member.lost,
                refused = if (status == null) emptyList() else member.refused,
            )
        }

        /** Keeps the name of the chosen router current for when it is gone. */
        private fun refreshPinnedName(vpn: Vpn, choice: ExitChoice) {
            val pinned = choice.selection as? ExitSelection.Pinned ?: return
            val screen = vpn.networks.firstOrNull { it.id == choice.network } ?: return
            val name = pinnedDisplayName(screen, pinned)
            if (name != pinned.name) prefs.edit().putString(PREF_EXIT_NAME, name).apply()
        }

        private fun updateNotification(vpn: Vpn, choice: ExitChoice) {
            val text = notificationText(vpn.networks, choice)
            if (notified.getAndSet(text) != text) {
                // Updates the ongoing foreground VPN service notification (ID 1).
                @Suppress("NotificationPermission")
                getSystemService(NotificationManager::class.java).notify(1, notification(text))
            }
        }
    }

    private fun notification(textRes: Int): Notification =
        Notification.Builder(this, "vpn")
            .setSmallIcon(R.drawable.notify)
            .setContentTitle("Latchet")
            .setContentText(getString(textRes))
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0, Intent(this, Main::class.java), PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .setOngoing(true)
            .build()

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
        val networks = data.getJSONArray("networks").let { all -> List(all.length()) { all.getJSONObject(it) } }
        val plan = vpnPlan(
            addressV4 = data.getString("address"),
            routesV4 = List(routes.length()) { routes.getString(it) },
            overlaysV6 = networks.filter { !it.isNull("address_v6") && !it.isNull("overlay_v6") }
                .map { it.getString("address_v6") to it.getString("overlay_v6") },
            exiting = exiting,
        )
        val builder = Builder().setSession("Latchet").setMtu(data.getInt("mtu"))
            .setBlocking(false)
            .addDnsServer(dns)
            .addDisallowedApplication(packageName)
        networks.filter { !it.isNull("suffix") }.map { it.getString("suffix") }.filter(String::isNotBlank)
            .forEach(builder::addSearchDomain)
        plan.addresses.forEach { (ip, prefix) -> builder.addAddress(InetAddress.getByName(ip), prefix) }
        plan.routes.forEach { (ip, prefix) -> builder.addRoute(InetAddress.getByName(ip), prefix) }
        // An exit node carries IPv4 only. Left alone, IPv6 would go around it;
        // blocked, apps fall back to IPv4.
        if (plan.allowIpv6) builder.allowFamily(OsConstants.AF_INET6)
        return builder
    }

    private fun disconnect() {
        if (job == null) {
            if (!Connection.vpn.value.idle) Connection.vpn.value = Vpn()
            stopSelf(lastStartId)
            return
        }
        val vpn = Connection.vpn.value
        Connection.vpn.value = vpn.copy(
            phase = Phase.STOPPING,
            networks = vpn.networks.map { it.copy(phase = Phase.STOPPING) },
        )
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
