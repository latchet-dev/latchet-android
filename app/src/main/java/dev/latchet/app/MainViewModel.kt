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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

internal sealed interface Route {
    val depth: Int

    data object Home : Route { override val depth = 0 }
    data class Peer(val key: String) : Route { override val depth = 1 }
    data object ExitNode : Route { override val depth = 1 }
    data object Diagnose : Route { override val depth = 1 }
    data object Sign : Route { override val depth = 1 }
    data object Scan : Route { override val depth = 1 }
}

internal sealed interface SignIn {
    data object Preparing : SignIn
    data class Code(val code: String, val expiresInSeconds: Long = 600L) : SignIn
    data class Ready(val key: String, val name: String, val network: String) : SignIn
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
)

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
    hasPendingJoin || route !is Route.Peer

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
    private val runLogin: suspend (show: (String, Long) -> Unit, wake: ReceiveChannel<Unit>) -> SignIn.Ready = { show, wake ->
        val grant = login(show, wake)
        SignIn.Ready(grant.getString("join_key"), grant.getString("node_name"), grant.getString("network"))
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
    var peerSnapshot by mutableStateOf<PeerStatus?>(null)
        private set
    var peerFilter by mutableStateOf(PeerFilter())
        private set
    var forgetting by mutableStateOf(false)
        private set

    private var loginJob: Job? = null
    private var loginWake: Channel<Unit>? = null
    private var lastSignInWakeMs: Long? = null
    private var loginSeq = 0L
    private var probeJob: Job? = null
    private var probeSeq = 0L
    private var peerLive = false

    private val scope: CoroutineScope
        get() = testScope ?: viewModelScope

    fun go(next: Route) {
        // A sign-in error belongs to that page; other errors follow the user home.
        if (route == Route.Sign && next != Route.Sign) problem = null
        if (next != Route.Sign) {
            loginSeq++
            loginJob?.cancel()
            loginJob = null
            loginWake?.close()
            loginWake = null
            lastSignInWakeMs = null
            signIn = SignIn.Preparing
        }
        if (next !is Route.Peer || next.key != peerProbe.key) {
            probeSeq++
            probeJob?.cancel()
            probeJob = null
            peerProbe = if (next is Route.Peer) PeerProbeState(key = next.key) else PeerProbeState()
            peerSnapshot = null
            peerLive = false
        }
        route = next
    }

    fun openPeer(peer: PeerStatus) {
        go(Route.Peer(peer.peer.key))
        peerSnapshot = peer
        peerLive = true
    }

    fun syncPeerSnapshot(peers: List<PeerStatus>) {
        val active = route as? Route.Peer ?: return
        val live = peers.firstOrNull { it.peer.key == active.key }
        if (live != null) {
            if (!peerLive && peerProbe.outcome == ProbeOutcome.Message(R.string.dial_off)) {
                peerProbe = peerProbe.copy(outcome = null)
            }
            peerLive = true
            if (peerSnapshot != live) peerSnapshot = live
        } else if (peerLive) {
            peerLive = false
            clearPeerProbe()
        }
    }

    private fun clearPeerProbe() {
        probeSeq++
        probeJob?.cancel()
        probeJob = null
        if (peerProbe.testing || peerProbe.outcome != null) {
            peerProbe = peerProbe.copy(testing = false, outcome = null)
        }
    }

    fun startSignIn() {
        problem = null
        signIn = SignIn.Preparing
        go(Route.Sign)
        loginJob?.cancel()
        loginWake?.close()
        val wake = Channel<Unit>(Channel.CONFLATED)
        loginWake = wake
        lastSignInWakeMs = null
        val seq = ++loginSeq
        loginJob = scope.launch(mainDispatcher) {
            try {
                val ready = withContext(ioDispatcher) {
                    runLogin({ code, expiresInSeconds ->
                        scope.launch(mainDispatcher) {
                            if (loginSeq == seq && signIn is SignIn.Preparing) {
                                signIn = SignIn.Code(code, expiresInSeconds)
                            }
                        }
                    }, wake)
                }
                if (loginSeq == seq) {
                    signIn = ready
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (loginSeq == seq) {
                    signIn = SignIn.Failed(loginFailureMessage(e))
                }
            } finally {
                wake.close()
                if (loginSeq == seq) {
                    if (loginWake === wake) loginWake = null
                    loginJob = null
                }
            }
        }
    }

    fun onSignInResume(): Boolean {
        if (route != Route.Sign || signIn !is SignIn.Code) return false
        val wake = loginWake ?: return false
        val now = nowMs()
        val last = lastSignInWakeMs
        if (last != null && now - last < RESUME_WAKE_DEBOUNCE_MS) return false
        lastSignInWakeMs = now
        return wake.trySend(Unit).isSuccess
    }

    fun forgetNetwork(screens: StateFlow<Screen>, stop: () -> Unit, delete: () -> Boolean) {
        if (forgetting) return
        problem = null
        forgetting = true
        scope.launch(mainDispatcher) {
            try {
                if (disconnectAndForget(screens, stop, { delete() })) clearPeerFilter()
                else problem = R.string.forget_failed
            } finally {
                forgetting = false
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

    fun startProbe(key: String, node: Node?): Boolean =
        startProbeWith(key, node?.let { n -> { target, port -> n.dial(target, port, 10.seconds).close() } })

    internal fun startProbeWith(key: String, dial: (suspend (String, Int) -> Unit)?): Boolean {
        if (peerProbe.key != key || peerProbe.testing) return false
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
}
