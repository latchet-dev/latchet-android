package dev.latchet.app

import dev.latchet.NativeEvent
import dev.latchet.PeerStatus
import dev.latchet.PowerMode
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import java.io.File
import java.security.MessageDigest
import java.util.Base64

internal const val MAX_JOIN_KEY_INPUT = 16384

internal fun validJoinKey(key: String) = key.startsWith("latchet1.") || key.startsWith("latchet1_")

internal fun joinKeyClipboardInput(text: CharSequence?): String? =
    text?.toString()?.take(MAX_JOIN_KEY_INPUT)?.takeIf { it.isNotEmpty() }

internal fun scanProblem(outcome: ScanResult): Int? = when (outcome) {
    ScanResult.Unavailable -> R.string.camera_unavailable
    is ScanResult.Decoded -> if (validJoinKey(outcome.text.trim())) null else R.string.invalid
}

internal fun showCameraSettings(error: Int?): Boolean = error == R.string.camera

internal fun deviceName(model: String) = model.lowercase()
    .replace(Regex("[^a-z0-9]+"), "-").trim('-').take(63).trimEnd('-')
    .ifEmpty { "android" }

/** Where a join key leads. [hash] is set only for keys of the hosted service, which can be looked up. */
internal data class KeyTarget(val server: String, val hash: String? = null)

/** Null while [text] is not a whole key. [read] returns the server and secret fields of the key's JSON. */
internal fun keyTarget(text: String, read: (String) -> Pair<String, String>?): KeyTarget? {
    val key = text.trim()
    if (key.toByteArray().size > 3584) return null
    if (key.startsWith("latchet1_")) {
        val parts = key.removePrefix("latchet1_").split('.', limit = 3)
        if (parts.size != 3 || parts[0].length != 26 || parts[1].length != 26 || '.' !in parts[2]) return null
        return KeyTarget(parts[2])
    }
    if (!key.startsWith("latchet1.")) return null
    val json = try {
        String(Base64.getUrlDecoder().decode(key.removePrefix("latchet1.")))
    } catch (_: IllegalArgumentException) { return null }
    val (server, secret) = read(json) ?: return null
    // Only a hash leaves the device, and only to the service that issued the key.
    if (server != "control.latchet.dev:7300") return KeyTarget(server)
    val hash = MessageDigest.getInstance("SHA-256").digest("latchet1.$secret".toByteArray())
    return KeyTarget("latchet.dev", hash.joinToString("") { "%02x".format(it) })
}

internal enum class Phase { OFFLINE, CONNECTING, CONNECTED, STOPPING, ERROR }

internal fun phase(state: String) = when (state) {
    "registered" -> Phase.CONNECTED
    "connecting", "reconnecting", "paused" -> Phase.CONNECTING
    else -> Phase.ERROR
}

internal data class Screen(
    val phase: Phase = Phase.OFFLINE,
    val name: String = "",
    val network: String = "",
    val suffix: String = "",
    val ip6: String = "",
    val peers: List<dev.latchet.PeerStatus> = emptyList(),
    /** The error code behind the last failure or the current reconnect attempt. */
    val code: String? = null,
    /** The exit nodes the network offers this device, preferred first. */
    val exits: List<String> = emptyList(),
    /** Whether the running VPN sends all traffic to them. */
    val exiting: Boolean = false,
) {
    val active get() = phase == Phase.CONNECTED || phase == Phase.CONNECTING
    val idle get() = !active && phase != Phase.STOPPING
}

private val GROUPED_TROUBLESHOOTING_ANCHORS = mapOf(
    "join_secret_invalid" to "join_secret_invalid-invalid_join_token",
    "invalid_join_token" to "join_secret_invalid-invalid_join_token",
    "join_secret_expired" to "join_secret_expired-join_secret_revoked-join_secret_exhausted",
    "join_secret_revoked" to "join_secret_expired-join_secret_revoked-join_secret_exhausted",
    "join_secret_exhausted" to "join_secret_expired-join_secret_revoked-join_secret_exhausted",
)

/** Maps a node error code to its troubleshooting page anchor, matching latchet-cli's docs_link.rs. */
internal fun troubleshootingUrl(baseUrl: String, code: String?): String {
    val base = baseUrl.trimEnd('/')
    val normalized = code?.trim()?.takeIf { it.isNotEmpty() } ?: return base
    val anchor = GROUPED_TROUBLESHOOTING_ANCHORS[normalized] ?: normalized
    return "$base#$anchor"
}

internal fun failure(code: String?) = when (code) {
    "node_removed" -> R.string.removed
    "node_expired" -> R.string.expired
    "join_secret_required", "join_secret_invalid", "join_secret_expired", "join_secret_revoked",
    "join_secret_exhausted" -> R.string.key_dead
    "invalid_join_token" -> R.string.key_unreadable
    "node_limit" -> R.string.full
    "version_unsupported" -> R.string.outdated
    else -> R.string.failure
}

/** Concise cause shown during a reconnect attempt, or null when connecting without an error code. */
internal fun reconnectCause(code: String?): Int? {
    val key = code ?: return null
    val mapped = failure(key)
    return if (mapped == R.string.failure) R.string.server_unreachable else mapped
}

internal fun requiresForget(screen: Screen): Boolean =
    screen.phase == Phase.ERROR && (screen.code == "node_removed" || screen.code == "node_expired")

/** Stops an active VPN and waits until [screens] reaches an idle phase before running [delete]. */
internal suspend fun disconnectAndForget(
    screens: StateFlow<Screen>,
    stop: () -> Unit,
    delete: suspend () -> Boolean,
): Boolean {
    if (!screens.value.idle) {
        if (screens.value.active) stop()
        screens.first { it.idle }
    }
    return delete()
}

/** The network's name in the panel, otherwise the suffix its addresses use. */
internal fun networkLabel(screen: Screen, savedName: String?, savedSuffix: String?) =
    listOf(screen.network, savedName, screen.suffix, savedSuffix).firstOrNull { !it.isNullOrBlank() }.orEmpty()

internal fun privateRoute(ip: ByteArray, prefix: Int): Boolean {
    val a = ip[0].toInt() and 255
    val b = ip[1].toInt() and 255
    return when (a) {
        10 -> prefix >= 8
        172 -> b in 16..31 && prefix >= 12
        192 -> b == 168 && prefix >= 16
        100 -> b in 64..127 && prefix >= 10
        else -> false
    }
}

/** What a full tunnel captures: every IPv4 address except the local network's and the ones that never leave a link. */
internal val internetRoutes: List<Pair<String, Int>> by lazy {
    val kept = listOf(0L to 8, 0x0a000000L to 8, 0x64400000L to 10, 0x7f000000L to 8, 0xa9fe0000L to 16,
        0xac100000L to 12, 0xc0a80000L to 16, 0xe0000000L to 3)
    fun split(base: Long, bits: Int): List<Pair<Long, Int>> = when {
        kept.any { (net, size) -> bits >= size && base shr (32 - size) == net shr (32 - size) } -> emptyList()
        kept.none { (net, size) -> size > bits && (bits == 0 || net shr (32 - bits) == base shr (32 - bits)) } ->
            listOf(base to bits)
        else -> split(base, bits + 1) + split(base or (1L shl (31 - bits)), bits + 1)
    }
    split(0, 0).map { (base, bits) ->
        listOf(24, 16, 8, 0).joinToString(".") { (base shr it and 255).toString() } to bits
    }
}

internal data class Cidr(val address: String, val prefix: Int)

internal data class VpnPlan(
    val addresses: List<Cidr>,
    val routes: List<Cidr>,
    val allowIpv6: Boolean,
)

private fun parseOverlayV6(addressV6: String?, overlayV6: String?): Pair<String, Cidr>? {
    val addr = addressV6?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val cidr = overlayV6?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val parts = cidr.split('/')
    if (parts.size != 2) return null
    val prefix = parts[1].toIntOrNull() ?: return null
    if (prefix !in 8..128) return null
    val addrBytes = try {
        java.net.InetAddress.getByName(addr).address
    } catch (_: Exception) {
        return null
    }
    val netBytes = try {
        java.net.InetAddress.getByName(parts[0]).address
    } catch (_: Exception) {
        return null
    }
    if (addrBytes.size != 16 || netBytes.size != 16) return null
    if (addrBytes[0] != 0xfd.toByte() || netBytes[0] != 0xfd.toByte()) return null
    return addr to Cidr(parts[0], prefix)
}

/**
 * Computes the VPN interface addresses, routes, and IPv6 bypass flag from packet config.
 *
 * When overlay IPv6 is present:
 * - Normal mode routes only the `/48` overlay prefix into the VPN and allows public IPv6
 *   to keep using the physical network.
 * - Exit-node mode captures `::/0` into the VPN so the packet stack immediately rejects
 *   non-overlay IPv6 packets with ICMPv6 administratively prohibited instead of leaking.
 */
internal fun vpnPlan(
    addressV4: String,
    routesV4: List<String>,
    addressV6: String?,
    overlayV6: String?,
    exiting: Boolean,
): VpnPlan {
    val addresses = mutableListOf(Cidr(addressV4, 32))
    val routes = mutableListOf<Cidr>()
    routesV4.forEachIndexed { index, entry ->
        val (ip, bits) = entry.split('/')
        val address = java.net.InetAddress.getByName(ip)
        val prefix = bits.toInt()
        if (index == 0 || privateRoute(address.address, prefix)) {
            routes += Cidr(ip, prefix)
        }
    }
    val v6 = parseOverlayV6(addressV6, overlayV6)
    if (v6 != null) {
        addresses += Cidr(v6.first, 128)
        routes += v6.second
    }
    if (exiting) {
        internetRoutes.forEach { (ip, bits) -> routes += Cidr(ip, bits) }
        if (v6 != null) routes += Cidr("::", 0)
    }
    return VpnPlan(addresses = addresses, routes = routes, allowIpv6 = !exiting)
}

/** What the exit node switch has to say. */
internal sealed interface ExitState {
    data class Offered(val name: String) : ExitState
    data class Through(val name: String) : ExitState
    /** The switch is on and every exit node is offline, so nothing reaches the internet. */
    data class Unreachable(val name: String) : ExitState
    /** The switch is on and the network offers no exit node any more. */
    data object Missing : ExitState
    data object Waiting : ExitState
}

internal fun exitState(screen: Screen, on: Boolean): ExitState? {
    val online = screen.exits.firstOrNull { name -> screen.peers.any { it.peer.name == name && it.online } }
    val name = online ?: screen.exits.firstOrNull()
    return when {
        !on -> name?.let { ExitState.Offered(it) }
        screen.phase != Phase.CONNECTED -> ExitState.Waiting
        name == null -> ExitState.Missing
        !screen.exiting -> ExitState.Waiting
        online == null -> ExitState.Unreachable(name)
        else -> ExitState.Through(online)
    }
}

internal fun isExitBlocked(screen: Screen, exitWanted: Boolean): Boolean =
    when (exitState(screen, exitWanted)) {
        ExitState.Missing, is ExitState.Unreachable -> true
        else -> false
    }

internal fun notificationText(screen: Screen, wanted: Boolean): Int =
    if (isExitBlocked(screen, wanted)) R.string.notify_exit_blocked else R.string.notify

internal const val FOREGROUND_POLL_MS = 3_000L
internal const val BACKGROUND_DELAY_MS = 30_000L

internal fun powerMode(uiVisible: Boolean, screenInteractive: Boolean): PowerMode =
    if (uiVisible && screenInteractive) PowerMode.FOREGROUND else PowerMode.BACKGROUND

internal fun pollIntervalMs(uiVisible: Boolean, screenInteractive: Boolean): Long? =
    if (uiVisible && screenInteractive) FOREGROUND_POLL_MS else null

internal fun shouldRefreshOnEvent(event: NativeEvent): Boolean =
    event.kind == "control" || event.kind == "netmap" || event.kind == "lagged"

/**
 * Drives VPN status refreshes from native events in the background and periodic polling only
 * while the UI is visible with the screen on, coalescing rapid bursts into a single refresh.
 */
internal suspend fun monitorStatus(
    uiVisible: StateFlow<Boolean>,
    screenInteractive: StateFlow<Boolean>,
    nativeEvents: Flow<NativeEvent>,
    refreshRequests: Flow<Unit>,
    pollInterval: (Boolean, Boolean) -> Long? = ::pollIntervalMs,
    wait: suspend (Long) -> Unit = ::delay,
    refresh: suspend () -> Unit,
) = coroutineScope {
    val triggers = Channel<Unit>(Channel.CONFLATED)
    triggers.trySend(Unit)

    val eventCollector = launch(start = CoroutineStart.UNDISPATCHED) {
        nativeEvents.collect { event ->
            if (shouldRefreshOnEvent(event)) triggers.trySend(Unit)
        }
    }
    val requestCollector = launch(start = CoroutineStart.UNDISPATCHED) {
        refreshRequests.collect {
            triggers.trySend(Unit)
        }
    }
    val poller = launch(start = CoroutineStart.UNDISPATCHED) {
        var previous = pollInterval(uiVisible.value, screenInteractive.value)
        uiVisible.combine(screenInteractive, pollInterval)
            .distinctUntilChanged()
            .collectLatest { interval ->
                val enteredForeground = interval != null && previous == null
                previous = interval
                if (interval == null) return@collectLatest
                if (enteredForeground) triggers.trySend(Unit)
                while (true) {
                    wait(interval)
                    triggers.trySend(Unit)
                }
            }
    }
    try {
        for (trigger in triggers) {
            refresh()
        }
    } finally {
        eventCollector.cancel()
        requestCollector.cancel()
        poller.cancel()
    }
}

/** Delays transitions into [PowerMode.BACKGROUND] so screen rotations or brief app switches do not trigger a relay reconnect. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun Flow<PowerMode>.delayBackground(delayMs: Long = BACKGROUND_DELAY_MS): Flow<PowerMode> =
    distinctUntilChanged()
        .transformLatest { mode ->
            if (mode == PowerMode.BACKGROUND) delay(delayMs)
            emit(mode)
        }
        .distinctUntilChanged()

/** Whether [nodeDir] holds a saved node identity that can reconnect without a join key. */
internal fun hasEnrolledNode(nodeDir: File): Boolean =
    File(nodeDir, "state.json").isFile && File(nodeDir, "node.key").isFile

internal enum class TileStatus { ACTIVE, INACTIVE }

internal data class TilePresentation(
    val status: TileStatus,
    val subtitleRes: Int? = null,
    val subtitleText: String? = null,
)

internal enum class TileAction { START, STOP, OPEN_APP, NONE }

internal fun tilePresentation(
    screen: Screen,
    enrolled: Boolean,
    savedName: String?,
    savedSuffix: String?,
    vpnConsented: Boolean = true,
    exitWanted: Boolean = false,
): TilePresentation = when (screen.phase) {
    Phase.CONNECTED -> {
        if (isExitBlocked(screen, exitWanted)) {
            TilePresentation(TileStatus.ACTIVE, subtitleRes = R.string.tile_exit_blocked)
        } else {
            val label = networkLabel(screen, savedName, savedSuffix)
            if (label.isNotBlank()) TilePresentation(TileStatus.ACTIVE, subtitleText = label)
            else TilePresentation(TileStatus.ACTIVE, subtitleRes = R.string.tile_connected)
        }
    }
    Phase.CONNECTING -> TilePresentation(TileStatus.ACTIVE, subtitleRes = R.string.tile_connecting)
    Phase.STOPPING -> TilePresentation(TileStatus.INACTIVE, subtitleRes = R.string.tile_stopping)
    Phase.ERROR -> TilePresentation(TileStatus.INACTIVE, subtitleRes = R.string.tile_error)
    Phase.OFFLINE -> TilePresentation(
        TileStatus.INACTIVE,
        subtitleRes = when {
            !enrolled -> R.string.tile_setup
            !vpnConsented -> R.string.tile_permission
            else -> R.string.tile_offline
        },
    )
}

internal fun tileClickAction(
    screen: Screen,
    enrolled: Boolean,
    vpnConsented: Boolean,
): TileAction = when {
    screen.phase == Phase.STOPPING -> TileAction.NONE
    screen.active -> TileAction.STOP
    requiresForget(screen) -> TileAction.OPEN_APP
    enrolled && vpnConsented -> TileAction.START
    else -> TileAction.OPEN_APP
}

internal data class ObservedNetwork(
    val kind: String,
    val validated: Boolean,
    val privateDnsServer: String?,
)

internal data class NetworkSnapshot(
    val kind: String? = null,
    val validated: Boolean = false,
    val privateDnsServer: String? = null,
)

internal fun summarizeNetworks(networks: Collection<ObservedNetwork>): NetworkSnapshot {
    val uplink = networks.firstOrNull { it.validated } ?: networks.firstOrNull()
    val privateDns = networks.firstNotNullOfOrNull { it.privateDnsServer?.takeIf(String::isNotBlank) }
    return NetworkSnapshot(
        kind = uplink?.kind,
        validated = uplink?.validated == true,
        privateDnsServer = privateDns,
    )
}

internal const val PEER_SEARCH_THRESHOLD = 8

internal data class PeerFilter(
    val query: String = "",
    val onlineOnly: Boolean = false,
)

internal data class FilteredPeers(
    val peers: List<PeerStatus>,
    val totalCount: Int,
    val onlineCount: Int,
    val hasActiveFilters: Boolean,
    val showSearch: Boolean,
)

internal fun sortPeers(peers: List<PeerStatus>): List<PeerStatus> =
    peers.sortedWith(compareBy({ !it.online }, { it.peer.name }))

internal fun filterPeers(peers: List<PeerStatus>, filter: PeerFilter): FilteredPeers {
    val needle = filter.query.trim()
    val hasActiveFilters = needle.isNotEmpty() || filter.onlineOnly
    val showSearch = peers.size >= PEER_SEARCH_THRESHOLD || hasActiveFilters || filter.query.isNotEmpty()
    val matched = peers.filter { status ->
        val onlineMatch = !filter.onlineOnly || (status.online && !status.paused)
        val queryMatch = needle.isEmpty() ||
            status.peer.name.contains(needle, ignoreCase = true) ||
            status.peer.ip6.contains(needle, ignoreCase = true) ||
            status.peer.tags.any { it.contains(needle, ignoreCase = true) }
        onlineMatch && queryMatch
    }
    return FilteredPeers(
        peers = sortPeers(matched),
        totalCount = peers.size,
        onlineCount = peers.count { it.online && !it.paused },
        hasActiveFilters = hasActiveFilters,
        showSearch = showSearch,
    )
}

