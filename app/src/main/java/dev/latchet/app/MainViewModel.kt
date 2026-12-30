package dev.latchet.app

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.latchet.LatchetException
import dev.latchet.Node
import dev.latchet.PeerStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

internal sealed interface Route {
    val depth: Int
    val parent: Route get() = Home

    data object Home : Route { override val depth = 0 }
    /** One of several networks; a single one is the home page itself. */
    data class Network(val id: String) : Route { override val depth = 1 }
    data class Peer(
        val key: String,
        val network: String = FIRST_NETWORK,
        override val parent: Route = Home,
    ) : Route { override val depth = 2 }
    data object ExitNode : Route { override val depth = 1 }
    data object Diagnose : Route { override val depth = 1 }
    /** The ways to join a further network. */
    data object Add : Route { override val depth = 1 }
    data class Sign(override val parent: Route = Home) : Route { override val depth = 2 }
    data class Scan(override val parent: Route = Home) : Route { override val depth = 2 }
}

internal sealed interface SignIn {
    data object Preparing : SignIn
    data class Code(val code: String) : SignIn
    data class Ready(val key: String, val name: String, val network: String, val suffix: String? = null) : SignIn
    data class Failed(val messageRes: Int) : SignIn
}

internal fun loginFailureMessage(error: Throwable): Int = when (error) {
    is LoginException -> when (error.reason) {
        LoginFailure.DENIED -> R.string.login_denied
        LoginFailure.EXPIRED -> R.string.login_expired
        LoginFailure.NETWORK -> R.string.login_network
        LoginFailure.UNKNOWN -> R.string.login_error
    }
    is IOException -> R.string.login_network
    else -> R.string.login_error
}

internal sealed interface ProbeOutcome {
    val good: Boolean

    data class Reachable(val port: Int, val elapsedMs: Long) : ProbeOutcome {
        override val good = true
    }

    data class Message(val messageRes: Int) : ProbeOutcome {
        override val good = false
    }
}

internal data class PeerProbeState(
    val key: String = "",
    val port: String = "",
    val testing: Boolean = false,
    val outcome: ProbeOutcome? = null,
    val testingServicePort: Int? = null,
    val serviceOutcomes: Map<Int, ProbeOutcome> = emptyMap(),
) {
    val anyTesting: Boolean get() = testing || testingServicePort != null
}

internal const val PING_COUNT = 10
internal const val PING_INTERVAL_MS = 1_000L
internal val PING_TIMEOUT = 10.seconds

internal data class PeerPingProbe(
    val index: Int,
    val elapsedMs: Long? = null,
    val path: String? = null,
    val errorRes: Int? = null,
) {
    val ok: Boolean get() = errorRes == null && elapsedMs != null
}

internal data class PeerPingState(
    val key: String = "",
    val open: Boolean = false,
    val running: Boolean = false,
    val sent: Int = 0,
    val total: Int = PING_COUNT,
    val probes: List<PeerPingProbe> = emptyList(),
    val errorRes: Int? = null,
) {
    val latestMs: Long? get() = probes.firstOrNull { it.ok }?.elapsedMs
    val avgMs: Long? get() {
        val values = probes.mapNotNull { if (it.ok) it.elapsedMs else null }
        return if (values.isEmpty()) null else values.sum() / values.size
    }
    val progress: Float get() = if (total <= 0) 0f else (sent.toFloat() / total).coerceIn(0f, 1f)
}

internal fun pingErrorMessage(error: Throwable): Int = when (error) {
    is LatchetException -> when (error.code) {
        "peer_paused" -> R.string.dial_paused
        "peer_unreachable" -> R.string.dial_unreachable
        "timeout" -> R.string.ping_timeout
        "not_running", "cancelled", "closed" -> R.string.dial_off
        else -> R.string.dial_failed
    }
    is CancellationException -> throw error
    else -> R.string.dial_off
}

internal enum class PeerFallbackKind {
    DISCONNECTED,
    RECONNECTING,
    UNAVAILABLE,
}

internal sealed interface PeerPageState {
    val snapshot: PeerStatus?

    data class Live(val peer: PeerStatus) : PeerPageState {
        override val snapshot: PeerStatus = peer
    }

    data class Fallback(
        override val snapshot: PeerStatus?,
        val kind: PeerFallbackKind,
        val canReconnect: Boolean,
    ) : PeerPageState
}

internal fun resolvePeerPageState(
    key: String,
    screen: Screen,
    snapshot: PeerStatus?,
    hasSavedNetwork: Boolean,
): PeerPageState {
    val live = screen.peers.firstOrNull { it.peer.key == key }
    if (live != null) return PeerPageState.Live(live)
    val cached = snapshot?.takeIf { it.peer.key == key }
    val kind = when (screen.phase) {
        Phase.CONNECTED -> PeerFallbackKind.UNAVAILABLE
        Phase.CONNECTING -> PeerFallbackKind.RECONNECTING
        Phase.OFFLINE, Phase.STOPPING, Phase.ERROR -> PeerFallbackKind.DISCONNECTED
    }
    val canReconnect = kind == PeerFallbackKind.DISCONNECTED &&
        screen.idle &&
        hasSavedNetwork &&
        !requiresForget(screen)
    return PeerPageState.Fallback(snapshot = cached, kind = kind, canReconnect = canReconnect)
}

internal fun peerFallbackError(kind: PeerFallbackKind, screen: Screen, problem: Int?): Int? =
    if (kind != PeerFallbackKind.DISCONNECTED) null
    else problem ?: if (screen.phase == Phase.ERROR) failure(screen.code) else null

internal fun peerTitle(state: PeerPageState, fallbackTitle: String): String =
    state.snapshot?.peer?.name?.takeIf { it.isNotBlank() } ?: fallbackTitle

internal fun shouldReturnHomeOnConnect(route: Route, hasPendingJoin: Boolean): Boolean =
    hasPendingJoin || (route !is Route.Peer && route !is Route.ExitNode)

internal suspend fun probePort(
    dial: suspend (String, Int) -> Unit,
    key: String,
    port: Int,
    nowMs: () -> Long = SystemClock::elapsedRealtime,
): ProbeOutcome {
    val started = nowMs()
    return try {
        dial(key, port)
        ProbeOutcome.Reachable(port, (nowMs() - started).coerceAtLeast(0L))
    } catch (e: LatchetException) {
        when (e.code) {
            "port_not_published" -> ProbeOutcome.Message(R.string.dial_not_published)
            "service_unavailable" -> ProbeOutcome.Message(R.string.dial_unavailable)
            "policy_denied" -> ProbeOutcome.Message(R.string.dial_denied)
            "peer_paused" -> ProbeOutcome.Message(R.string.dial_paused)
            "peer_unreachable", "timeout" -> ProbeOutcome.Message(R.string.dial_unreachable)
            "not_running" -> ProbeOutcome.Message(R.string.dial_off)
            else -> ProbeOutcome.Message(R.string.dial_failed)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // The tunnel closed the node while the test was running.
        ProbeOutcome.Message(R.string.dial_off)
    }
}

/** Holds navigation, error, sign-in, peer probe, and forget state in memory across configuration changes. */
internal class MainViewModel internal constructor(
    private val testScope: CoroutineScope? = null,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val runLogin: suspend (show: (String) -> Unit) -> SignIn.Ready = { show ->
        val grant = login(show)
        val key = grant.getString("join_key")
        SignIn.Ready(key, grant.getString("node_name"), grant.getString("network"), suffixOf(key))
    },
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
) : ViewModel() {
    constructor() : this(testScope = null)

    var route by mutableStateOf<Route>(Route.Home)
        private set
    var problem by mutableStateOf<Int?>(null)
    var signIn by mutableStateOf<SignIn>(SignIn.Preparing)
        private set
    var peerProbe by mutableStateOf(PeerProbeState())
        private set
    var peerPing by mutableStateOf(PeerPingState())
        private set
    var peerSnapshot by mutableStateOf<PeerStatus?>(null)
        private set
    var peerFilter by mutableStateOf(PeerFilter())
        private set
    var forgetting by mutableStateOf(false)
        private set
    var togglingNetworks by mutableStateOf<Set<String>>(emptySet())
        private set

    private val toggleMutex = Mutex()

    private var loginJob: Job? = null
    private var loginSeq = 0L
    private var probeJob: Job? = null
    private var probeSeq = 0L
    private var pingJob: Job? = null
    private var pingSeq = 0L
    private var peerLive = false
    /** The network whose page the filter was typed on. */
    private var filtered: String? = null

    private val scope: CoroutineScope
        get() = testScope ?: viewModelScope

    fun go(next: Route) {
        // A sign-in error belongs to that page; other errors follow the user home.
        if (route is Route.Sign && next !is Route.Sign) problem = null
        if (next !is Route.Sign) {
            loginSeq++
            loginJob?.cancel()
            loginJob = null
            signIn = SignIn.Preparing
        }
        if (next !is Route.Peer || next.key != peerProbe.key) {
            probeSeq++
            probeJob?.cancel()
            probeJob = null
            peerProbe = if (next is Route.Peer) PeerProbeState(key = next.key) else PeerProbeState()
            pingSeq++
            pingJob?.cancel()
            pingJob = null
            peerPing = if (next is Route.Peer) PeerPingState(key = next.key) else PeerPingState()
            peerSnapshot = null
            peerLive = false
        }
        if (next is Route.Network && next.id != filtered) clearPeerFilter()
        if (next is Route.Network) filtered = next.id
        route = next
    }

    fun back() = go(route.parent)

    fun openPeer(peer: PeerStatus, network: String = FIRST_NETWORK) {
        go(Route.Peer(peer.peer.key, network, route.takeIf { it is Route.Network } ?: Route.Home))
        peerSnapshot = peer
        peerLive = true
    }

    fun syncPeerSnapshot(peers: List<PeerStatus>) {
        val active = route as? Route.Peer ?: return
        val live = peers.firstOrNull { it.peer.key == active.key }
        if (live != null) {
            if (!peerLive) {
                val clearManual = peerProbe.outcome == ProbeOutcome.Message(R.string.dial_off)
                val cleanedServices = peerProbe.serviceOutcomes.filterValues {
                    it != ProbeOutcome.Message(R.string.dial_off)
                }
                if (clearManual || cleanedServices.size != peerProbe.serviceOutcomes.size) {
                    peerProbe = peerProbe.copy(
                        outcome = if (clearManual) null else peerProbe.outcome,
                        serviceOutcomes = cleanedServices,
                    )
                }
            }
            peerLive = true
            if (peerSnapshot != live) peerSnapshot = live
        } else if (peerLive) {
            peerLive = false
            clearPeerProbe()
            clearPeerPing()
        }
    }

    private fun clearPeerProbe() {
        probeSeq++
        probeJob?.cancel()
        probeJob = null
        if (
            peerProbe.testing ||
            peerProbe.outcome != null ||
            peerProbe.testingServicePort != null ||
            peerProbe.serviceOutcomes.isNotEmpty()
        ) {
            peerProbe = peerProbe.copy(
                testing = false,
                outcome = null,
                testingServicePort = null,
                serviceOutcomes = emptyMap(),
            )
        }
    }

    private fun clearPeerPing() {
        pingSeq++
        pingJob?.cancel()
        pingJob = null
        if (peerPing.open || peerPing.running || peerPing.probes.isNotEmpty() || peerPing.errorRes != null) {
            peerPing = PeerPingState(key = peerPing.key)
        }
    }

    fun startSignIn() {
        problem = null
        signIn = SignIn.Preparing
        go(Route.Sign(if (route is Route.Sign) route.parent else route))
        loginJob?.cancel()
        val seq = ++loginSeq
        loginJob = scope.launch(mainDispatcher) {
            try {
                val ready = withContext(ioDispatcher) {
                    runLogin { code ->
                        scope.launch(mainDispatcher) {
                            if (loginSeq == seq && signIn is SignIn.Preparing) {
                                signIn = SignIn.Code(code)
                            }
                        }
                    }
                }
                if (loginSeq == seq) {
                    signIn = ready
                    loginJob = null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (loginSeq == seq) {
                    signIn = SignIn.Failed(loginFailureMessage(e))
                    loginJob = null
                }
            }
        }
    }

    fun toggleNetwork(
        id: String,
        enabled: Boolean,
        vpn: StateFlow<Vpn>,
        persist: () -> Unit,
        leave: (suspend () -> Unit)? = null,
        resume: (suspend () -> Unit)? = null,
    ) {
        if (forgetting || id in togglingNetworks) return
        problem = null
        togglingNetworks = togglingNetworks + id
        scope.launch(mainDispatcher) {
            try {
                toggleMutex.withLock {
                    persist()
                    if (vpn.value.active) {
                        withContext(NonCancellable) {
                            if (enabled) resume?.invoke() else leave?.invoke()
                        }
                    }
                }
            } finally {
                togglingNetworks = togglingNetworks - id
            }
        }
    }

    /** With [leave], only that network goes and the VPN carries on with the others. */
    fun forgetNetwork(
        vpn: StateFlow<Vpn>,
        stop: () -> Unit,
        leave: (suspend () -> Unit)? = null,
        done: () -> Unit = {},
        delete: suspend () -> Boolean,
    ) {
        if (forgetting) return
        problem = null
        forgetting = true
        scope.launch(mainDispatcher) {
            try {
                val forgotten = if (leave != null && vpn.value.active) {
                    // Stopped halfway, the network would stay listed and never connect again.
                    withContext(NonCancellable) {
                        leave()
                        delete()
                    }
                } else {
                    disconnectAndForget(vpn, stop) { delete() }
                }
                if (forgotten) clearPeerFilter()
                else problem = R.string.forget_failed
            } finally {
                forgetting = false
                done()
            }
        }
    }

    fun updatePeerQuery(query: String) {
        peerFilter = peerFilter.copy(query = query)
    }

    fun toggleOnlineOnly() {
        peerFilter = peerFilter.copy(onlineOnly = !peerFilter.onlineOnly)
    }

    fun clearPeerFilter() {
        peerFilter = PeerFilter()
    }

    fun updatePort(key: String, value: String) {
        if (peerProbe.key != key) return
        peerProbe = peerProbe.copy(port = value.filter(Char::isDigit).take(5))
    }

    fun testServicePort(key: String, port: Int, node: Node?): Boolean =
        testServicePortWith(key, port, node?.let { n -> { target, p -> n.dial(target, p, 10.seconds).close() } })

    internal fun testServicePortWith(key: String, port: Int, dial: (suspend (String, Int) -> Unit)?): Boolean {
        if (peerProbe.key != key || peerProbe.anyTesting) return false
        if (port !in 1..65535) {
            peerProbe = peerProbe.copy(
                serviceOutcomes = peerProbe.serviceOutcomes + (port to ProbeOutcome.Message(R.string.port_invalid)),
            )
            return false
        }
        if (dial == null) {
            peerProbe = peerProbe.copy(
                serviceOutcomes = peerProbe.serviceOutcomes + (port to ProbeOutcome.Message(R.string.dial_off)),
            )
            return false
        }
        probeJob?.cancel()
        val seq = ++probeSeq
        peerProbe = peerProbe.copy(
            testingServicePort = port,
            serviceOutcomes = peerProbe.serviceOutcomes - port,
        )
        probeJob = scope.launch(mainDispatcher) {
            val result = withContext(ioDispatcher) {
                probePort(dial, key, port, nowMs)
            }
            if (probeSeq == seq && peerProbe.key == key) {
                peerProbe = peerProbe.copy(
                    testingServicePort = null,
                    serviceOutcomes = peerProbe.serviceOutcomes + (port to result),
                )
                probeJob = null
            }
        }
        return true
    }

    fun startProbe(key: String, node: Node?): Boolean =
        startProbeWith(key, node?.let { n -> { target, port -> n.dial(target, port, 10.seconds).close() } })

    internal fun startProbeWith(key: String, dial: (suspend (String, Int) -> Unit)?): Boolean {
        if (peerProbe.key != key || peerProbe.anyTesting) return false
        val number = peerProbe.port.toIntOrNull()
        if (number == null || number !in 1..65535) {
            peerProbe = peerProbe.copy(outcome = ProbeOutcome.Message(R.string.port_invalid))
            return false
        }
        if (dial == null) {
            peerProbe = peerProbe.copy(outcome = ProbeOutcome.Message(R.string.dial_off))
            return false
        }
        probeJob?.cancel()
        val seq = ++probeSeq
        peerProbe = peerProbe.copy(testing = true, outcome = null)
        probeJob = scope.launch(mainDispatcher) {
            val result = withContext(ioDispatcher) {
                probePort(dial, key, number, nowMs)
            }
            if (probeSeq == seq && peerProbe.key == key) {
                peerProbe = peerProbe.copy(testing = false, outcome = result)
                probeJob = null
            }
        }
        return true
    }

    fun startPing(
        key: String,
        node: Node?,
        networkId: String,
        refresh: () -> Unit = { Connection.requestRefresh(networkId) },
    ): Boolean = startPingWith(
        key = key,
        ping = node?.let { n -> { target -> n.ping(target, PING_TIMEOUT) } },
        pathOf = node?.let { n -> { target -> n.status().peers.firstOrNull { it.peer.key == target }?.path } } ?: { null },
        refresh = refresh,
    )

    internal fun startPingWith(
        key: String,
        ping: (suspend (String) -> Unit)?,
        pathOf: suspend (String) -> String? = { null },
        refresh: () -> Unit = {},
        wait: suspend (Long) -> Unit = { delay(it) },
    ): Boolean {
        if (peerPing.key != key) return false
        pingJob?.cancel()
        pingJob = null
        val seq = ++pingSeq
        if (ping == null) {
            peerPing = PeerPingState(
                key = key,
                open = true,
                running = false,
                errorRes = R.string.dial_off,
            )
            return false
        }
        peerPing = PeerPingState(
            key = key,
            open = true,
            running = true,
            sent = 0,
            total = PING_COUNT,
            probes = emptyList(),
            errorRes = null,
        )
        pingJob = scope.launch(mainDispatcher) {
            try {
                for (index in 1..PING_COUNT) {
                    if (pingSeq != seq || peerPing.key != key || !peerPing.open) break
                    val probe = withContext(ioDispatcher) {
                        val started = nowMs()
                        try {
                            ping(key)
                            val elapsed = (nowMs() - started).coerceAtLeast(0L)
                            val path = try {
                                pathOf(key)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Throwable) {
                                null
                            }
                            PeerPingProbe(index = index, elapsedMs = elapsed, path = path)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            PeerPingProbe(index = index, errorRes = pingErrorMessage(e))
                        }
                    }
                    if (pingSeq != seq || peerPing.key != key || !peerPing.open) break
                    refresh()
                    peerPing = peerPing.copy(
                        sent = index,
                        probes = listOf(probe) + peerPing.probes,
                        errorRes = probe.errorRes,
                    )
                    if (probe.errorRes == R.string.dial_off) break
                    if (index < PING_COUNT) wait(PING_INTERVAL_MS)
                }
            } finally {
                if (pingSeq == seq && peerPing.key == key) {
                    peerPing = peerPing.copy(running = false)
                    pingJob = null
                }
            }
        }
        return true
    }

    fun stopPing() {
        pingSeq++
        pingJob?.cancel()
        pingJob = null
        if (peerPing.running) {
            peerPing = peerPing.copy(running = false)
        }
    }

    fun dismissPing() {
        pingSeq++
        pingJob?.cancel()
        pingJob = null
        if (peerPing.open || peerPing.running) {
            peerPing = peerPing.copy(open = false, running = false)
        }
    }
}
