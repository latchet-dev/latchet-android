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
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.system.Os
import java.io.FileDescriptor
import android.system.OsConstants
import android.util.Log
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
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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
    /** Adds a previously paused saved network back onto the running VPN. */
    @Volatile var resume: (suspend (String) -> Unit)? = null
    /** Reposts the ongoing VPN notification after POST_NOTIFICATIONS is granted. */
    @Volatile var repostNotification: (() -> Unit)? = null
    val refreshRequests = MutableSharedFlow<String?>(
        extraBufferCapacity = MAX_NETWORKS,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    /** Requests an immediate status refresh from all running monitors, or only [networkId] when non-null. */
    fun requestRefresh(networkId: String? = null) {
        refreshRequests.tryEmit(networkId)
    }
}

private const val RETRY_MS = 15_000L
private const val RETRY_LONGEST_MS = 300_000L
/**
 * How far apart two interfaces are at least. A new one interrupts the traffic of every network, and a
 * network can send new maps as often as it likes.
 */
private const val REBUILD_MS = 3_000L
/** The same for a network that goes on changing. */
private const val REBUILD_LONGEST_MS = 60_000L
/** After this long without a new interface the next ones come quickly again. */
private const val CALM_MS = 120_000L
/** How long the last interface stays in use before one the system refused is tried again. */
private const val REFUSED_MS = 30_000L

/** The longest pause between two looks at what the networks have. */
private const val LONGEST_PAUSE_MS = 5_000L

/** Codes of failures that only the app knows. */
internal const val ALREADY_JOINED = "already_joined"
internal const val UNENROLLED = "unenrolled"
internal const val UNKNOWN_FAILURE = "unknown"

/** Whether only somebody else can remove what stands in the way, so there is no use in trying often. */
internal fun rests(code: String?) = code == "name_taken" || code == "node_key_in_use"

/** How long a network waits after its [failures]th failure in a row. */
internal fun retryPause(failures: Int, code: String?): Long =
    if (rests(code)) RETRY_LONGEST_MS
    else (RETRY_MS shl (failures - 1).coerceIn(0, 10)).coerceAtMost(RETRY_LONGEST_MS)

/**
 * How long an interface that is [ageMs] old stays before the next one, zero when there can be one now.
 * It is the last of [repeats] in a row: the networks that come up at the start need a few, but one that
 * goes on changing must not keep interrupting the others.
 */
internal fun rebuildWait(ageMs: Long, refused: Boolean, repeats: Int): Long {
    val spacing = (REBUILD_MS shl (repeats - 3).coerceIn(0, 10)).coerceAtMost(REBUILD_LONGEST_MS)
    return ((if (refused) REFUSED_MS else spacing) - ageMs).coerceAtLeast(0)
}

/**
 * The native calls that start a node. They cannot be interrupted, and until one has ended it can still
 * write to the directory of its network.
 */
internal object Starting {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val calls = ConcurrentHashMap<String, Job>()

    /** The networks the user is leaving. A VPN that starts meanwhile goes without them. */
    val leaving: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Returns as soon as it is cancelled; the node that comes up later is closed. */
    suspend fun <T : AutoCloseable> start(id: String, up: suspend () -> T): T {
        ended(id)
        val call = scope.async { up() }
        calls[id] = call
        try {
            return call.await().also { calls.remove(id, call) }
        } catch (e: CancellationException) {
            calls[id] = scope.launch { runCatching { call.await().close() } }
            throw e
        }
    }

    /** Waits until nothing that was started for the network uses its directory. */
    suspend fun ended(id: String) {
        calls[id]?.join()
    }
}

/** Outcome of removing a member from a running group. */
internal enum class LeaveOutcome {
    ABSENT,
    CONTINUE,
    STOP_CLEAN,
    END_ERROR,
}

internal suspend fun <M> pauseGroupMember(
    find: () -> M?,
    cancelAndWait: suspend (M) -> Unit,
    removeAndRelease: (M) -> LeaveOutcome,
    onStopClean: () -> Unit,
    onEndError: () -> Unit,
    onContinue: () -> Unit,
): LeaveOutcome {
    val member = find() ?: return LeaveOutcome.ABSENT
    cancelAndWait(member)
    return when (val outcome = removeAndRelease(member)) {
        LeaveOutcome.STOP_CLEAN -> {
            onStopClean()
            outcome
        }
        LeaveOutcome.END_ERROR -> {
            onEndError()
            outcome
        }
        LeaveOutcome.CONTINUE -> {
            onContinue()
            outcome
        }
        LeaveOutcome.ABSENT -> outcome
    }
}

internal fun <M> resumeGroupMember(
    saved: SavedNetwork?,
    isActive: () -> Boolean,
    hasMember: () -> Boolean,
    createAndReserve: (SavedNetwork) -> M,
    onStart: (M) -> Unit,
): Boolean {
    if (saved == null || !saved.enabled || !isActive() || hasMember()) return false
    val member = createAndReserve(saved)
    onStart(member)
    return true
}

/** A network ended for [code]; it cannot go on by itself. */
private class Ended(val code: String?) : Exception()

class Tunnel : VpnService() {
    companion object {
        private const val NOTIFY_VPN_ID = 1
        private const val NOTIFY_UNENROLLED_ID = 2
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
    /** The device got another connection. The app is outside its own VPN, so this is about the network below it. */
    /** How often the device came online, so that one during an attempt counts too. */
    private val reachable = MutableStateFlow(0)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private var group: Group? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == "stop") {
            disconnect()
            return START_NOT_STICKY
        }
        if (intent?.action == "disable_exit") {
            if (job == null) {
                stopSelf(lastStartId)
                return START_NOT_STICKY
            }
            val apply = Connection.applyExit
            if (apply != null) {
                apply(ExitChoice())
            } else {
                writeExitChoice(networkPrefs(), ExitChoice())
            }
            return if (alwaysOnSession) START_STICKY else START_NOT_STICKY
        }
        // VpnService.isAlwaysOn() returns false until Builder.establish() creates a TUN interface;
        // Android's Always-on launcher starts the service with SERVICE_INTERFACE (or null on START_STICKY restart).
        val liveAlwaysOn = isAlwaysOn
        val alwaysOn = liveAlwaysOn ||
            intent == null ||
            intent.action == SERVICE_INTERFACE ||
            (job != null && alwaysOnSession)
        val lockdown = if (liveAlwaysOn) isLockdownEnabled else (job != null && lockdownSession)
        alwaysOnSession = alwaysOn
        lockdownSession = lockdown
        // One that arrives while the VPN is stopping waits for the next start.
        if (job != null && Connection.vpn.value.phase == Phase.STOPPING) return START_NOT_STICKY
        val join = Connection.join
        Connection.join = null
        if (job != null) {
            // One that ends just now takes no more. Its end starts the service again.
            if (join != null && group?.join(join) != true) Connection.join = join
            Connection.vpn.update { it.copy(alwaysOn = alwaysOn, lockdown = lockdown) }
            return if (alwaysOn) START_STICKY else START_NOT_STICKY
        }
        val saved = savedNetworks(networkPrefs()).filter { it.id !in Starting.leaving }
        val enabled = saved.filter { it.enabled }
        val hasEnrolled = enabled.any { hasEnrolledNode(networkDir(noBackupFilesDir, it.id)) }
        if (join == null && !hasEnrolled) {
            val allPaused = enabled.isEmpty() && saved.any { hasEnrolledNode(networkDir(noBackupFilesDir, it.id)) }
            alwaysOnSession = false
            lockdownSession = false
            val manager = ensureNotificationChannel()
            if (allPaused) {
                Connection.vpn.value = Vpn()
                startForeground(NOTIFY_VPN_ID, notification(R.string.offline, ongoing = false))
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                Connection.vpn.value = Vpn(phase = Phase.ERROR, code = UNENROLLED)
                // Satisfy startForegroundService if triggered via foreground start, then stop cleanly.
                startForeground(NOTIFY_VPN_ID, notification(R.string.notify_unenrolled, ongoing = false))
                stopForeground(STOP_FOREGROUND_REMOVE)
                notifyIfPermitted(manager, NOTIFY_UNENROLLED_ID, notification(R.string.notify_unenrolled, ongoing = false))
            }
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val manager = ensureNotificationChannel()
        manager.cancel(NOTIFY_UNENROLLED_ID)
        startForeground(NOTIFY_VPN_ID, notification(NotificationState(R.string.connecting, showDisconnect = !alwaysOn)))
        val pipe = ParcelFileDescriptor.createPipe()
        wake = pipe[1]
        registerScreenReceiver()
        watchNetwork()
        val current = Group(pipe[0], join)
        group = current
        current.publish()
        job = CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.UNDISPATCHED) {
            var end = Phase.OFFLINE
            var code: String? = null
            try {
                // Off the main thread, where the start above leaves it.
                yield()
                current.run()
            } catch (e: Exception) {
                if (isActive) {
                    Log.w("Latchet", "The VPN ended", e)
                    end = Phase.ERROR
                    code = (e as? Ended)?.code
                }
            } finally {
                pipe[0].close()
                mainExecutor.execute {
                    unregisterScreenReceiver()
                    unwatchNetwork()
                    wake?.close()
                    wake = null
                    job = null
                    group = null
                    alwaysOnSession = false
                    lockdownSession = false
                    val networks = Connection.vpn.value.networks.filter { it.phase == Phase.ERROR }
                    Connection.vpn.value = if (end == Phase.ERROR) Vpn(end, code, networks) else Vpn()
                    if (Connection.join != null) startForegroundService(Intent(this@Tunnel, Tunnel::class.java))
                    // Without the ID this would also stop a connect request that just arrived.
                    stopSelf(lastStartId)
                }
            }
        }
        return if (alwaysOn) START_STICKY else START_NOT_STICKY
    }

    /** A network on the VPN, or one that is trying to get there. */
    private class Member(val id: String, val pending: PendingJoin?) {
        var node: Node? = null
        /** The interface was asked for once with what only a running node knows. */
        var shown = false
        /** The network's own id, which names it in the interface's description. */
        var network: String? = null
        var job: Job? = null
        /** The failures since it was last connected. */
        var failures = 0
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
        private val members: MutableList<Member> = savedNetworks(prefs)
            .filter { it.enabled && it.id !in Starting.leaving }
            .map { saved -> Member(saved.id, null).apply { label = memberLabel(saved.displayName, saved.suffix) } }.toMutableList()
        private val joins = Channel<PendingJoin>(Channel.UNLIMITED)
        /** Completes once a network is on the interface, or fails when none can be. */
        private val started = CompletableDeferred<Unit>()
        private var handle = 0L
        @Volatile private var nodeScope: CoroutineScope? = null
        /** The user changed something, which does not wait for what the networks did before. */
        private val asked = AtomicBoolean()
        /** A network came up for the first time in this run. */
        private val arrived = AtomicBoolean()
        private var exiting = false
        private var ended: Ended? = null
        private val notified = AtomicReference(NotificationState(R.string.connecting, showDisconnect = !alwaysOnSession))
        @Volatile private var established = false

        init {
            first?.let { members += Member(freeId(), it) }
        }

        /** The directory of a network that is being forgotten is still in use. */
        private fun freeId() = freeNetwork(members.map(Member::id) + Starting.leaving) { dir(it).exists() }

        private fun dir(id: String) = networkDir(noBackupFilesDir, id)

        fun join(pending: PendingJoin): Boolean = joins.trySend(pending).isSuccess

        /** Takes no more networks. One that came too late is left for the next start. */
        private fun joinLater() {
            joins.close()
            joins.tryReceive().getOrNull()?.let { Connection.join = it }
        }

        private val interfaceDir get() = File(noBackupFilesDir, "interface")

        suspend fun run() {
            // The only network is being forgotten.
            if (synchronized(lock) { members.isEmpty() }) return joinLater()
            clearLeftovers()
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
                val dir = interfaceDir.apply { mkdirs() }
                val opened = Packet.open(dir.path, output.fd)
                check(opened != 0L)
                synchronized(lock) { handle = opened }
                var tun: ParcelFileDescriptor? = null
                var forwarder: Forwarder? = null
                val nodes = CoroutineScope(currentCoroutineContext() + SupervisorJob())
                try {
                    // All of them before the first node starts: what two networks ask for belongs to the one
                    // joined first, also while that one cannot be reached.
                    synchronized(lock) { members.filter { it.pending == null }.forEach(::reserve) }
                    // What is known of a saved network is enough for the interface. Without it, traffic for that
                    // network would leave directly until a server answers. With an exit node on, all traffic is
                    // held even when nothing is known.
                    val held = readExitChoice(prefs).selection.enabled
                    if (synchronized(lock) { members.any { it.network != null || held && it.pending == null } }) started.complete(Unit)
                    synchronized(lock) { members.toList() }.forEach { start(nodes, it) }
                    nodes.launch { for (pending in joins) add(nodes, pending) }
                    // Forgetting another network must not stop the VPN, also before the first one is ready.
                    nodeScope = nodes
                    Connection.leave = ::leave
                    Connection.resume = ::resume
                    Connection.repostNotification = ::repostNotification
                    started.await()
                    Connection.applyExit = { choice ->
                        applyExitSelection(
                            choice = choice,
                            applyNative = ::applyExit,
                            persist = { writeExitChoice(prefs, it) },
                            reload = ::reloadNow,
                        )
                    }
                    var applied: VpnInterface? = null
                    var builtAt = 0L
                    var repeats = 0
                    var refused = false
                    var again: Boolean
                    // A network can send one map after the other. Looking at them gets a tenth of the time, the
                    // packets the rest.
                    var nextLook = 0L
                    do {
                        val rest = nextLook - SystemClock.elapsedRealtime()
                        if (rest > 0 && !asked.get() && !arrived.get()) {
                            again = pump(checkNotNull(tun).fileDescriptor, replies.fileDescriptor, stop.fileDescriptor,
                                opened, checkNotNull(forwarder), checkNotNull(applied).mtu, rest)
                            synchronized(lock) { ended }?.let { throw it }
                            continue
                        }
                        val choice = readExitChoice(prefs)
                        // Traffic is held back when the choice cannot be followed.
                        if (!applyExit(choice)) check(Packet.chooseExit(opened, dir(FORGOTTEN_NETWORK).path, null))
                        val wanted = choice.selection.enabled
                        val first = arrived.getAndSet(false)
                        if (asked.getAndSet(false)) {
                            repeats = 0
                            refused = false
                        }
                        val began = SystemClock.elapsedRealtime()
                        val data = JSONObject(Packet.describe(opened))
                        val planned = vpnInterface(data, wanted)
                        val looked = SystemClock.elapsedRealtime()
                        nextLook = looked + ((looked - began) * 9).coerceAtMost(LONGEST_PAUSE_MS)
                        val urgent = tun == null || first || wanted != synchronized(lock) { exiting } && !refused
                        val age = SystemClock.elapsedRealtime() - builtAt
                        var wait = if (urgent || planned == applied) 0 else rebuildWait(age, refused, repeats)
                        if (planned != applied && wait == 0L) {
                            currentCoroutineContext().ensureActive()
                            if (!urgent) repeats = if (age > CALM_MS) 1 else repeats + 1
                            // Flush TCP resets to the live TUN descriptor before withdrawing routes.
                            val current = applied
                            if (tun != null && current != null) {
                                val withdrawn = withdrawnRoutes(current.plan, planned.plan)
                                if (withdrawn.isNotEmpty()) {
                                    // Too many prefixes for one call: reset everything instead of nothing.
                                    if (!Packet.resetRoutes(opened, withdrawn.toTypedArray())) Packet.resetAll(opened)
                                }
                            }
                            val next = try {
                                builder(planned).establish()
                            } catch (_: RuntimeException) {
                                null
                            }
                            builtAt = SystemClock.elapsedRealtime()
                            // What one network asked for must not end the others, so the last interface stays.
                            refused = next == null
                            if (next == null) {
                                checkNotNull(tun)
                                wait = REFUSED_MS
                            } else {
                                // The new interface takes over before the old one closes, so nothing leaves in between.
                                val previous = tun
                                tun = next
                                established = true
                                alwaysOnSession = isAlwaysOn
                                lockdownSession = isLockdownEnabled
                                forwarder?.close()
                                forwarder = Forwarder(next.fileDescriptor, opened)
                                applied = planned
                                synchronized(lock) { exiting = wanted }
                                Packet.setTarget(opened, next.fd, InetAddress.getByName(planned.dns).address)
                                previous?.close()
                            }
                        }
                        read(data, inForce = planned == applied)
                        publish()
                        // The exit choice can change while the interface is being set up.
                        again = readExitChoice(prefs) != choice || pump(checkNotNull(tun).fileDescriptor, replies.fileDescriptor,
                            stop.fileDescriptor, opened, checkNotNull(forwarder), checkNotNull(applied).mtu, wait.takeIf { it > 0 })
                        synchronized(lock) { ended }?.let { throw it }
                    } while (again)
                } finally {
                    Connection.repostNotification = null
                    Connection.applyExit = null
                    Connection.resume = null
                    Connection.leave = null
                    nodeScope = null
                    joinLater()
                    if (tun != null) {
                        Packet.resetAll(opened)
                    }
                    Packet.setTarget(opened, -1, null)
                    forwarder?.close()
                    established = false
                    tun?.close()
                    withContext(NonCancellable) { nodes.coroutineContext.job.cancelAndJoin() }
                    synchronized(lock) { handle = 0 }
                    Packet.detach(opened)
                    clearLeftovers()
                }
            } }
        }

        /** The last saved network can be forgotten during a join that then fails, or that ends with the app. */
        private fun clearLeftovers() {
            if (savedNetworks(prefs).isNotEmpty()) return
            interfaceDir.deleteRecursively()
            if (readExitChoice(prefs).network == FORGOTTEN_NETWORK) writeExitChoice(prefs, ExitChoice())
        }

        private fun reserve(member: Member) {
            if (!Packet.reserve(handle, dir(member.id).path)) return
            val networks = JSONObject(Packet.describe(handle)).getJSONArray("networks")
            member.network = networks.getJSONObject(networks.length() - 1).getString("id")
        }

        private fun start(scope: CoroutineScope, member: Member) {
            member.job = scope.launch {
                while (true) {
                    val before = reachable.value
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
                    if (settle(member, code)) return@launch
                    // Someone who opens the app and a device that is online again get another attempt at once.
                    val opened = Connection.uiVisible.drop(1).filter { it }.map { }
                    withTimeoutOrNull(retryPause(synchronized(lock) { member.failures }, code)) {
                        merge(opened, if (rests(code)) emptyFlow() else reachable.filter { it != before }.map { }).first()
                        synchronized(lock) { member.failures = 0 }
                    }
                }
            }
        }

        private suspend fun add(scope: CoroutineScope, pending: PendingJoin) {
            val member = synchronized(lock) {
                Member(freeId(), pending).also { members += it }
            }
            publish()
            start(scope, member)
        }

        /** Runs the node of a network until it ends. */
        private suspend fun attempt(member: Member) {
            val dir = dir(member.id)
            val name = member.pending?.let { it.name ?: deviceName(Build.MODEL) }
            // Once it is saved, the network goes on with the identity in its directory.
            val key = member.pending?.key?.takeIf { savedNetworks(prefs).none { it.id == member.id } }
            Starting.start(member.id) { Latchet.up(key, dir, name) }.use { node ->
                var mode = powerMode(Connection.uiVisible.value, screenInteractive.value)
                node.setPowerMode(mode)
                val first = node.status()
                synchronized(lock) {
                    val network = first.network?.id
                    if (members.any { it !== member && it.network == network }) throw Ended(ALREADY_JOINED)
                    if (!Packet.add(handle, node)) throw Ended(null)
                    member.network = network
                    member.node = node
                    member.lost = false
                    Connection.nodes += member.id to node
                }
                try {
                    save(member, first)
                    Packet.reserve(handle, dir.path)
                    update(member, first)
                    applyExit(readExitChoice(prefs))
                    started.complete(Unit)
                    if (!member.shown) arrived.set(true)
                    member.shown = true
                    if (key != null) reloadNow() else reload()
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
                                refreshRequests = Connection.refreshRequests.forNetwork(member.id),
                            ) {
                                val status = node.status()
                                if (phase(status.state) == Phase.ERROR) throw Ended(status.code)
                                currentCoroutineContext().ensureActive()
                                if (version != status.mapVersion) {
                                    reload()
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
            val suffix = status.network?.suffix ?: before?.suffix
            val now = SavedNetwork(member.id, status.name, label, suffix, before?.enabled ?: true)
            if (now != before) saveNetwork(prefs, now)
            synchronized(lock) { member.label = memberLabel(now.displayName, now.suffix) }
        }

        private fun update(member: Member, status: Status) {
            synchronized(lock) {
                member.status = status
                member.code = status.code
                if (phase(status.state) == Phase.CONNECTED) member.failures = 0
            }
            publish()
        }

        /** Records that a network went down. True when it stays down. */
        private fun settle(member: Member, code: String?): Boolean {
            val saved = savedNetworks(prefs).any { it.id == member.id }
            val rejected = failure(code) != R.string.failure
            synchronized(lock) {
                member.code = code
                member.failures++
                member.lost = true
                member.failed = rejected || !saved
                if (!saved && members.size > 1) {
                    members.remove(member)
                    Connection.joinCode.value = code ?: UNKNOWN_FAILURE
                }
                if (members.all(Member::failed)) end(members.firstOrNull()?.code ?: code)
                // Its server ended the membership, so what it had is free for the others.
                if (code == "node_removed" || code == "node_expired") {
                    Packet.release(handle, dir(member.id).path)
                    reload()
                }
            }
            // The key in it was refused, so nothing on a server belongs to this directory.
            if (!saved && rejected) dir(member.id).deleteRecursively()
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
            pauseGroupMember(
                find = { synchronized(lock) { members.firstOrNull { it.id == id } } },
                cancelAndWait = { member ->
                    member.job?.cancelAndJoin()
                    Starting.ended(id)
                },
                removeAndRelease = { member ->
                    synchronized(lock) {
                        members.remove(member)
                        if (handle != 0L) Packet.release(handle, dir(id).path)
                        when {
                            members.isEmpty() -> LeaveOutcome.STOP_CLEAN
                            members.all(Member::failed) -> {
                                end(members.firstOrNull()?.code)
                                LeaveOutcome.END_ERROR
                            }
                            else -> LeaveOutcome.CONTINUE
                        }
                    }
                },
                onStopClean = { mainExecutor.execute { disconnect() } },
                onEndError = {
                    reloadNow()
                    publish()
                },
                onContinue = {
                    reloadNow()
                    publish()
                },
            )
        }

        private suspend fun resume(id: String) {
            val scope = nodeScope ?: return
            val saved = savedNetworks(prefs).firstOrNull { it.id == id }
            var startedMember: Member? = null
            synchronized(lock) {
                resumeGroupMember(
                    saved = saved,
                    isActive = { handle != 0L && ended == null },
                    hasMember = { members.any { it.id == id } },
                    createAndReserve = { net ->
                        Member(net.id, null).apply {
                            label = memberLabel(net.displayName, net.suffix)
                        }.also {
                            members += it
                            reserve(it)
                        }
                    },
                    onStart = { startedMember = it },
                )
            }
            startedMember?.let { member ->
                publish()
                start(scope, member)
            }
        }

        /** For what the user did: the interface follows at once, however often the networks changed it. */
        private fun reloadNow() {
            asked.set(true)
            reload()
        }

        /**
         * Points the default route at the chosen network. While that network is not there, nothing
         * may leave through the exit node of another one.
         *
         * Without an exit node it points at no network. The interface keeps its default route for a
         * moment, and no other network may get that traffic. None of them carries public addresses here.
         */
        private fun applyExit(choice: ExitChoice): Boolean = synchronized(lock) {
            val network = choice.network.takeIf { choice.selection.enabled } ?: FORGOTTEN_NETWORK
            handle != 0L && Packet.chooseExit(handle, dir(network).path, choice.selection.pinnedKey)
        }

        /** Takes over what the description of the interface says about each network. */
        private fun read(data: JSONObject, inForce: Boolean) = synchronized(lock) {
            val networks = data.getJSONArray("networks")
            for (index in 0 until networks.length()) {
                val network = networks.getJSONObject(index)
                val member = members.firstOrNull { it.network == network.getString("id") } ?: continue
                // One whose node is not there yet has its place, but no suffix.
                if (inForce) member.carried = !network.isNull("suffix")
                member.exits = network.optJSONObject("exit")?.getJSONArray("via")
                    ?.let { via -> List(via.length()) { via.getString(it) } }.orEmpty()
                member.refused = refusals(
                    network = network,
                    exiting = exiting,
                    ownerId = { id -> members.firstOrNull { it.network == id }?.id },
                ) { id -> members.firstOrNull { it.network == id }?.label?.ifEmpty { null } }
            }
        }

        fun publish() {
            // Posted under the lock too: an older state must not come after a newer one.
            synchronized(lock) {
                if (established) {
                    alwaysOnSession = isAlwaysOn
                    lockdownSession = isLockdownEnabled
                }
                val choice = readExitChoice(prefs)
                val networks = members.map { screen(it, choice) }
                val phase = if (ended != null) Phase.ERROR else overallPhase(networks)
                val vpn = Vpn(phase, ended?.code, networks, alwaysOn = alwaysOnSession, lockdown = lockdownSession)
                mainExecutor.execute {
                    if (group !== this || Connection.vpn.value.phase == Phase.STOPPING) return@execute
                    Connection.vpn.value = vpn
                    refreshPinnedName(vpn, choice)
                    updateNotification(vpn, readExitChoice(prefs))
                }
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

        private fun postNotification(state: NotificationState) {
            notifyIfPermitted(
                getSystemService(NotificationManager::class.java),
                NOTIFY_VPN_ID,
                notification(state),
            )
        }

        fun repostNotification() {
            postNotification(notified.get())
        }

        fun updateNotification(vpn: Vpn, choice: ExitChoice) {
            val state = notificationState(
                vpn = vpn,
                choice = choice,
                alwaysOn = alwaysOnSession,
                sdkInt = Build.VERSION.SDK_INT,
            )
            if (notified.getAndSet(state) != state) {
                postNotification(state)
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
        notification(NotificationState(textRes, showDisconnect = false), ongoing = ongoing)

    private fun notification(state: NotificationState, ongoing: Boolean = true): Notification {
        val builder = Notification.Builder(this, "vpn")
            .setSmallIcon(R.drawable.notify)
            .setContentTitle("Latchet")
            .setContentText(getString(state.textRes))
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0, Intent(this, Main::class.java), PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
        if (state.showDisconnect) {
            val stopIntent = PendingIntent.getService(
                this,
                1,
                Intent(this, Tunnel::class.java).setAction("stop"),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(notificationAction(getString(R.string.disconnect), stopIntent))
        }
        if (state.showDisableExit) {
            val disableExitIntent = PendingIntent.getService(
                this,
                2,
                Intent(this, Tunnel::class.java).setAction("disable_exit"),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(notificationAction(getString(R.string.exit_turn_off), disableExitIntent))
        }
        return builder.build()
    }

    private fun notificationAction(title: String, intent: PendingIntent): Notification.Action {
        val action = Notification.Action.Builder(null, title, intent)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            action.setAuthenticationRequired(true)
        }
        return action.build()
    }

    private fun reload() {
        try {
            wake?.let { Os.write(it.fileDescriptor, byteArrayOf(1), 0, 1) }
        } catch (_: Exception) {
            // The VPN is already stopping.
        }
    }

    private fun builder(planned: VpnInterface): Builder {
        val plan = planned.plan
        val builder = Builder().setSession("Latchet").setMtu(planned.mtu)
            .setBlocking(false)
            .addDnsServer(planned.dns)
            .addDisallowedApplication(packageName)
        planned.search?.let(builder::addSearchDomain)
        plan.addresses.forEach { (ip, prefix) -> builder.addAddress(InetAddress.getByName(ip), prefix) }
        plan.routes.forEach { (ip, prefix) -> builder.addRoute(InetAddress.getByName(ip), prefix) }
        // An exit node carries IPv4 only. Left alone, IPv6 would go around it;
        // blocked, apps fall back to IPv4.
        if (plan.allowIpv6) builder.allowFamily(OsConstants.AF_INET6)
        return builder
    }

    private fun disconnect() {
        if (job == null) {
            alwaysOnSession = false
            lockdownSession = false
            if (!Connection.vpn.value.idle) {
                Connection.vpn.value = Vpn()
            }
            stopSelf(lastStartId)
            return
        }
        val vpn = Connection.vpn.value
        val stopping = vpn.copy(
            phase = Phase.STOPPING,
            networks = vpn.networks.map { it.copy(phase = Phase.STOPPING) },
        )
        Connection.vpn.value = stopping
        group?.updateNotification(stopping, readExitChoice(networkPrefs()))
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

    private fun watchNetwork() {
        if (networkCallback != null) return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                reachable.update { it + 1 }
            }
        }
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(callback)
        networkCallback = callback
    }

    private fun unwatchNetwork() {
        networkCallback?.let { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) }
        networkCallback = null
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
        unwatchNetwork()
        job?.cancel()
        wake?.close()
        super.onDestroy()
    }
}
