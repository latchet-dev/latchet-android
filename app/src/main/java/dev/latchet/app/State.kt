package dev.latchet.app

import android.content.Context
import android.content.SharedPreferences
import android.view.Surface
import dev.latchet.NativeEvent
import dev.latchet.PeerService
import dev.latchet.PeerStatus
import dev.latchet.PowerMode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.math.BigInteger
import java.net.InetAddress
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal const val MAX_JOIN_KEY_INPUT = 16384
internal const val INVALID_SCAN_COOLDOWN_MS = 1_500L
internal const val INVALID_SCAN_HINT_MS = 2_500L

internal fun validJoinKey(key: String) = key.startsWith("latchet1.") || key.startsWith("latchet1_")

internal fun joinKeyClipboardInput(text: CharSequence?): String? =
    text?.toString()?.take(MAX_JOIN_KEY_INPUT)?.takeIf { it.isNotEmpty() }

internal sealed interface ScanAction {
    data class Accept(val key: String) : ScanAction
    data class Stay(val hintRes: Int) : ScanAction
    data class ExitWithError(val errorRes: Int) : ScanAction
}

internal fun scanAction(outcome: ScanResult): ScanAction = when (outcome) {
    ScanResult.Unavailable -> ScanAction.ExitWithError(R.string.camera_unavailable)
    is ScanResult.Decoded -> {
        val key = outcome.text.trim()
        if (validJoinKey(key)) ScanAction.Accept(key)
        else ScanAction.Stay(R.string.scan_not_join_qr)
    }
}

internal fun shouldNotifyInvalidScan(
    nowMs: Long,
    lastNotifiedMs: Long?,
    cooldownMs: Long = INVALID_SCAN_COOLDOWN_MS,
): Boolean = lastNotifiedMs == null || nowMs - lastNotifiedMs >= cooldownMs

@Suppress("DEPRECATION")
internal fun supportsTorch(supportedFlashModes: List<String>?): Boolean =
    supportedFlashModes != null && android.hardware.Camera.Parameters.FLASH_MODE_TORCH in supportedFlashModes

@Suppress("DEPRECATION")
internal fun nextFlashMode(enabled: Boolean, supportedFlashModes: List<String>?): String? {
    if (!supportsTorch(supportedFlashModes)) return null
    return if (enabled) android.hardware.Camera.Parameters.FLASH_MODE_TORCH else android.hardware.Camera.Parameters.FLASH_MODE_OFF
}

internal data class PreviewSize(val width: Int, val height: Int)

internal fun displayRotationDegrees(surfaceRotation: Int): Int = when (surfaceRotation) {
    Surface.ROTATION_90 -> 90
    Surface.ROTATION_180 -> 180
    Surface.ROTATION_270 -> 270
    else -> 0
}

internal fun cameraDisplayOrientation(
    sensorOrientation: Int,
    displayRotationDegrees: Int,
    frontFacing: Boolean = false,
): Int = if (frontFacing) {
    (360 - (sensorOrientation + displayRotationDegrees) % 360) % 360
} else {
    (sensorOrientation - displayRotationDegrees + 360) % 360
}

internal fun choosePreviewSize(
    supported: List<PreviewSize>,
    viewportWidth: Int,
    viewportHeight: Int,
    displayOrientation: Int,
): PreviewSize? {
    val valid = supported.filter { it.width > 0 && it.height > 0 }
    if (valid.isEmpty()) return null
    if (viewportWidth <= 0 || viewportHeight <= 0) return valid.first()

    val rotated = displayOrientation % 180 != 0
    val targetRatio = viewportWidth.toDouble() / viewportHeight.toDouble()
    val preferred = valid.filter { min(it.width, it.height) >= 480 && max(it.width, it.height) <= 1280 }
    val pool = preferred.ifEmpty { valid }

    fun aspectError(size: PreviewSize): Double {
        val orientedWidth = if (rotated) size.height else size.width
        val orientedHeight = if (rotated) size.width else size.height
        return abs(orientedWidth.toDouble() / orientedHeight.toDouble() - targetRatio)
    }

    val bestError = pool.minOf(::aspectError)
    return pool
        .filter { aspectError(it) <= bestError + 0.05 }
        .maxWithOrNull(compareBy<PreviewSize> { it.width.toLong() * it.height.toLong() }.thenBy { -aspectError(it) })
}

internal fun previewLayoutSize(
    viewportWidth: Int,
    viewportHeight: Int,
    previewWidth: Int,
    previewHeight: Int,
    displayOrientation: Int,
): PreviewSize {
    if (viewportWidth <= 0 || viewportHeight <= 0) {
        return PreviewSize(viewportWidth.coerceAtLeast(0), viewportHeight.coerceAtLeast(0))
    }
    if (previewWidth <= 0 || previewHeight <= 0) {
        return PreviewSize(viewportWidth, viewportHeight)
    }
    val rotated = displayOrientation % 180 != 0
    val orientedWidth = if (rotated) previewHeight else previewWidth
    val orientedHeight = if (rotated) previewWidth else previewHeight
    return if (viewportWidth.toLong() * orientedHeight.toLong() > viewportHeight.toLong() * orientedWidth.toLong()) {
        val scaledHeight = ((viewportWidth.toDouble() * orientedHeight) / orientedWidth)
            .roundToInt()
            .coerceAtLeast(viewportHeight)
        PreviewSize(viewportWidth, scaledHeight)
    } else {
        val scaledWidth = ((viewportHeight.toDouble() * orientedWidth) / orientedHeight)
            .roundToInt()
            .coerceAtLeast(viewportWidth)
        PreviewSize(scaledWidth, viewportHeight)
    }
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

/** One network as the screen shows it. */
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
    val id: String = FIRST_NETWORK,
    /** The network failed and is not back on the VPN yet. */
    val lost: Boolean = false,
    /** What another network on this device has already. */
    val refused: List<Refused> = emptyList(),
) {
    val active get() = phase == Phase.CONNECTED || phase == Phase.CONNECTING
    val idle get() = !active && phase != Phase.STOPPING
    /** The network's name in the panel, otherwise the suffix its addresses use. */
    val label get() = network.ifBlank { suffix }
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
    // A node without a registration was removed from its network earlier.
    "node_removed", "join_secret_required" -> R.string.removed
    "node_expired" -> R.string.expired
    "join_secret_invalid", "join_secret_expired", "join_secret_revoked",
    "join_secret_exhausted" -> R.string.key_dead
    "invalid_join_token" -> R.string.key_unreadable
    "node_limit" -> R.string.full
    "version_unsupported" -> R.string.outdated
    ALREADY_JOINED -> R.string.already_joined
    UNENROLLED -> R.string.always_on_unenrolled
    else -> R.string.failure
}

/** Why a further network could not be joined while the VPN went on with the others. */
internal fun joinFailure(code: String): Int = failure(code).let { if (it == R.string.failure) R.string.join_failed else it }

/** Concise cause shown during a reconnect attempt, or null when connecting without an error code. */
internal fun reconnectCause(code: String?): Int? {
    val key = code ?: return null
    val mapped = failure(key)
    return if (mapped == R.string.failure) R.string.server_unreachable else mapped
}

internal fun requiresForget(screen: Screen): Boolean =
    screen.phase == Phase.ERROR && failure(screen.code) in listOf(R.string.removed, R.string.expired)

/** Reconnect status across all networks currently connecting. */
internal data class ReconnectSummary(
    val reconnecting: Boolean = false,
    val cause: Int? = null,
)

internal fun reconnectSummary(vpn: Vpn, networks: List<Screen>): ReconnectSummary {
    if (vpn.phase != Phase.CONNECTING) return ReconnectSummary()
    val causes = networks
        .filter { it.phase == Phase.CONNECTING }
        .mapNotNull { reconnectCause(it.code) }
        .distinct()
    return ReconnectSummary(
        reconnecting = causes.isNotEmpty(),
        cause = causes.singleOrNull(),
    )
}

/** Error message shown on the Switchboard card, decoupled from additional-network join failures. */
internal fun switchboardError(vpn: Vpn, networks: List<Screen>, problem: Int?): Int? {
    if (problem != null) return problem
    if (vpn.phase != Phase.ERROR) return null
    if (networks.size > 1) {
        val failed = networks.filter { it.phase == Phase.ERROR }
        if (failed.isNotEmpty() && failed.all(::requiresForget)) {
            return R.string.networks_require_forget
        }
    }
    return failure(vpn.code)
}

/** Stops an active VPN and waits until [screens] reaches an idle phase before running [delete]. */
internal suspend fun disconnectAndForget(
    screens: StateFlow<Vpn>,
    stop: () -> Unit,
    delete: suspend () -> Boolean,
): Boolean {
    if (!screens.value.idle) {
        if (screens.value.active) stop()
        screens.first { it.idle }
    }
    return delete()
}

/** The name other devices in the same network use for a device. A shared one has no name there. */
internal fun peerDnsName(name: String, suffix: String, shared: Boolean = false): String? =
    if (shared || name.isBlank() || suffix.isBlank()) null else "$name.$suffix"

internal data class PeerCopyTarget(
    val value: String,
    val isDnsName: Boolean,
)

/** The primary address to copy for a peer: its DNS name when available, otherwise its IPv6 address. */
internal fun peerCopyTarget(peer: PeerStatus, suffix: String): PeerCopyTarget? {
    val dnsName = peerDnsName(peer.peer.name, suffix, shared = peer.peer.shared)
    return when {
        dnsName != null -> PeerCopyTarget(value = dnsName, isDnsName = true)
        peer.peer.ip6.isNotBlank() -> PeerCopyTarget(value = peer.peer.ip6, isDnsName = false)
        else -> null
    }
}

internal fun peerServiceLabel(service: PeerService): String = "${service.proto}:${service.port}"

internal fun peerServiceEndpoint(dnsName: String?, ip6: String, port: Int): String? = when {
    !dnsName.isNullOrBlank() -> "$dnsName:$port"
    ip6.isNotBlank() -> "[$ip6]:$port"
    else -> null
}

internal fun isTcpService(service: PeerService): Boolean = service.proto.equals("tcp", ignoreCase = true)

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

/**
 * Computes the VPN interface addresses, routes, and IPv6 bypass flag from packet config.
 *
 * - Normal mode adds the `/128` overlay IPv6 address and `/48` overlay route of every network,
 *   allowing public IPv6 to keep using the physical network. A network that is away has no address,
 *   but its route stays, so that nothing sent to it goes another way.
 * - Exit-node mode adds no IPv6 address or route and withholds `AF_INET6` bypass, so Android
 *   blocks IPv6 and apps fall back to IPv4 through the exit node.
 */
internal fun vpnPlan(
    addressV4: String,
    routesV4: List<String>,
    overlaysV6: List<Pair<String?, String>>,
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
    if (exiting) {
        internetRoutes.forEach { (ip, bits) -> routes += Cidr(ip, bits) }
    } else {
        for ((address, overlay) in overlaysV6) {
            val (ip, bits) = overlay.split('/')
            if (address != null) addresses += Cidr(address, 128)
            routes += Cidr(ip, bits.toInt())
        }
    }
    return VpnPlan(addresses = addresses, routes = routes, allowIpv6 = !exiting)
}

private data class IpPrefix(val network: BigInteger, val bits: Int, val width: Int) {
    fun contains(other: IpPrefix): Boolean {
        if (width != other.width || bits > other.bits) return false
        val shift = width - bits
        return network.shiftRight(shift) == other.network.shiftRight(shift)
    }

    fun format(): String {
        val byteLen = width / 8
        val raw = network.toByteArray()
        val fixed = ByteArray(byteLen)
        val srcOffset = (raw.size - byteLen).coerceAtLeast(0)
        val copyLen = raw.size - srcOffset
        raw.copyInto(fixed, destinationOffset = byteLen - copyLen, startIndex = srcOffset)
        return "${InetAddress.getByAddress(fixed).hostAddress}/$bits"
    }
}

private fun parseIpPrefix(cidr: Cidr): IpPrefix? {
    val bytes = try {
        InetAddress.getByName(cidr.address).address
    } catch (_: Exception) {
        return null
    }
    val width = bytes.size * 8
    if (cidr.prefix !in 0..width) return null
    val shift = width - cidr.prefix
    val value = BigInteger(1, bytes)
    val network = if (cidr.prefix == 0) BigInteger.ZERO else value.shiftRight(shift).shiftLeft(shift)
    return IpPrefix(network = network, bits = cidr.prefix, width = width)
}

/**
 * Computes all IPv4 and IPv6 CIDR prefixes covered by [previous] that are no longer covered by [next].
 *
 * Narrowed prefixes are split into exact non-overlapping sub-prefixes so active flows on retained
 * sub-ranges are not reset.
 */
internal fun withdrawnRoutes(previous: VpnPlan, next: VpnPlan): List<String> {
    val prev = previous.routes.mapNotNull(::parseIpPrefix).distinct()
    val kept = next.routes.mapNotNull(::parseIpPrefix).distinct()
    val keptByWidth = kept.groupBy(IpPrefix::width)

    fun subtract(prefix: IpPrefix, retained: List<IpPrefix>): List<IpPrefix> {
        if (retained.any { it.contains(prefix) }) return emptyList()
        if (retained.none { prefix.contains(it) }) return listOf(prefix)
        val nextBits = prefix.bits + 1
        val bit = BigInteger.ONE.shiftLeft(prefix.width - nextBits)
        val lower = IpPrefix(prefix.network, nextBits, prefix.width)
        val upper = IpPrefix(prefix.network.or(bit), nextBits, prefix.width)
        return subtract(lower, retained) + subtract(upper, retained)
    }

    return prev
        .flatMap { prefix -> subtract(prefix, keptByWidth[prefix.width].orEmpty()) }
        .distinct()
        .map(IpPrefix::format)
}

/**
 * What the VPN interface is made of. Building another one interrupts the traffic of every network, which
 * refused items or the names of exit routers are no reason for.
 */
internal data class VpnInterface(
    val plan: VpnPlan,
    val dns: String,
    val mtu: Int,
    /** The domain that completes short names. */
    val search: String?,
)

/** Takes what the interface is made of from the library's description [data]. */
internal fun vpnInterface(data: JSONObject, exiting: Boolean): VpnInterface {
    val routes = data.getJSONArray("routes")
    val networks = data.getJSONArray("networks").let { all -> List(all.length()) { all.getJSONObject(it) } }
    fun JSONObject.text(key: String) = if (isNull(key)) null else getString(key)
    return VpnInterface(
        plan = vpnPlan(
            addressV4 = data.getString("address"),
            routesV4 = List(routes.length()) { routes.getString(it) },
            overlaysV6 = networks.mapNotNull { network -> network.text("overlay_v6")?.let { network.text("address_v6") to it } },
            exiting = exiting,
        ),
        dns = data.getString("dns"),
        mtu = data.getInt("mtu"),
        // Only the network joined first has short names. While its suffix is not known nobody has them:
        // the system would find the same name in another network.
        search = networks.firstOrNull()?.takeUnless(::suffixRefused)?.text("suffix")?.ifBlank { null },
    )
}

private fun suffixRefused(network: JSONObject): Boolean {
    val items = network.optJSONArray("refused") ?: return false
    return (0 until items.length()).any { items.optJSONObject(it)?.optString("kind") == "suffix" }
}

internal const val PREF_NETWORK_STORE = "network"
internal const val PREF_NAME = "name"
internal const val PREF_DISPLAY_NAME = "displayName"
internal const val PREF_SUFFIX = "suffix"
internal const val PREF_AUTOSTART = "autostart"
internal const val PREF_EXIT_LEGACY = "exit"
internal const val PREF_EXIT_MODE = "exit_mode"
internal const val PREF_EXIT_KEY = "exit_key"
internal const val PREF_EXIT_NAME = "exit_name"
internal const val PREF_ASKED_NOTIFICATIONS = "asked_notifications"

internal fun Context.networkPrefs(): SharedPreferences =
    getSharedPreferences(PREF_NETWORK_STORE, Context.MODE_PRIVATE)

/** User's exit routing selection persisted in SharedPreferences. */
internal sealed interface ExitSelection {
    /** Direct internet connection (no exit node). */
    data object None : ExitSelection
    /** Automatic failover through the first online offered exit node. */
    data object Auto : ExitSelection
    /** Pinned to a specific exit router by its node key, with the last known name for display. */
    data class Pinned(val key: String, val name: String) : ExitSelection

    val enabled: Boolean get() = this !is None
    val pinnedKey: String? get() = (this as? Pinned)?.key
}

internal fun parseExitSelection(
    mode: String?,
    key: String?,
    name: String?,
    legacyExit: Boolean,
): ExitSelection = when (mode) {
    "none" -> ExitSelection.None
    "auto" -> ExitSelection.Auto
    "pinned" -> key?.takeIf { it.isNotBlank() }?.let { k ->
        ExitSelection.Pinned(k, name?.takeIf { it.isNotBlank() } ?: k)
    } ?: ExitSelection.Auto
    else -> if (legacyExit) ExitSelection.Auto else ExitSelection.None
}

/** [settings] is one reading of all of them: one by one, half of another choice could be among them. */
internal fun readExitSelection(settings: Map<String, *>): ExitSelection = parseExitSelection(
    mode = settings[PREF_EXIT_MODE] as String?,
    key = settings[PREF_EXIT_KEY] as String?,
    name = settings[PREF_EXIT_NAME] as String?,
    legacyExit = settings[PREF_EXIT_LEGACY] == true,
)

/** Written together with its [network], or the tunnel could see the choice for another one in between. */
internal fun writeExitSelection(prefs: SharedPreferences, selection: ExitSelection, network: String? = null) {
    prefs.edit().apply {
        if (network != null) putString(PREF_EXIT_NETWORK, network)
        when (selection) {
            ExitSelection.None -> {
                putString(PREF_EXIT_MODE, "none")
                remove(PREF_EXIT_KEY)
                remove(PREF_EXIT_NAME)
            }
            ExitSelection.Auto -> {
                putString(PREF_EXIT_MODE, "auto")
                remove(PREF_EXIT_KEY)
                remove(PREF_EXIT_NAME)
            }
            is ExitSelection.Pinned -> {
                putString(PREF_EXIT_MODE, "pinned")
                putString(PREF_EXIT_KEY, selection.key)
                putString(PREF_EXIT_NAME, selection.name)
            }
        }
    }.apply()
}

/**
 * Applies a new exit selection to a running tunnel; persists and reloads only if native setExit succeeds.
 *
 * The reload is always needed: between the first two steps the tunnel can have read the old choice and
 * put it back.
 */
internal fun applyExitSelection(
    choice: ExitChoice,
    applyNative: (ExitChoice) -> Boolean,
    persist: (ExitChoice) -> Unit,
    reload: () -> Unit,
): Boolean {
    if (!applyNative(choice)) return false
    persist(choice)
    reload()
    return true
}

/** Finds the local-network peer in [screen.peers] matching an offered exit name. */
internal fun exitPeer(screen: Screen, name: String): PeerStatus? =
    screen.peers.firstOrNull { !it.peer.shared && it.peer.name == name }

/** Finds the local-network peer for [key] if it is currently offered in [screen.exits]. */
internal fun offeredExitPeer(screen: Screen, key: String): PeerStatus? =
    screen.exits.firstNotNullOfOrNull { name ->
        exitPeer(screen, name)?.takeIf { it.peer.key == key }
    }

/** Best display name for a pinned exit: current peer name if known, otherwise last saved name. */
internal fun pinnedDisplayName(screen: Screen, selection: ExitSelection.Pinned): String =
    screen.peers.firstOrNull { !it.peer.shared && it.peer.key == selection.key }
        ?.peer?.name?.takeIf { it.isNotBlank() }
        ?: selection.name

/** Opens the exit picker when the network offers several exits or a specific exit is pinned. */
internal fun useExitPicker(screen: Screen, selection: ExitSelection): Boolean =
    screen.exits.size > 1 || selection is ExitSelection.Pinned

/** One router row in the exit node picker. */
internal data class ExitRow(
    val key: String?,
    val name: String,
    val peer: PeerStatus?,
    val offered: Boolean,
    val selected: Boolean,
    val waiting: Boolean = false,
)

/** Builds picker rows for all offered exits plus any saved pinned exit, matching selection by node key. */
internal fun exitRows(screen: Screen, selection: ExitSelection): List<ExitRow> = buildList {
    val disconnected = screen.idle || screen.phase == Phase.STOPPING
    if (!disconnected) {
        for (name in screen.exits) {
            val peer = exitPeer(screen, name)
            val key = peer?.peer?.key?.takeIf { it.isNotBlank() }
            val selected = selection is ExitSelection.Pinned && key != null && selection.key == key
            add(ExitRow(key = key, name = name, peer = peer, offered = true, selected = selected))
        }
    }
    if (selection is ExitSelection.Pinned && none { it.selected }) {
        // Traffic is held for an exit whose network dropped: that is an offline exit, not one about to start.
        val lost = screen.exiting && screen.lost
        val peer = if (!disconnected && !lost) {
            screen.peers.firstOrNull { !it.peer.shared && it.peer.key == selection.key }
        } else {
            null
        }
        add(
            ExitRow(
                key = selection.key,
                name = pinnedDisplayName(screen, selection),
                peer = peer,
                offered = lost,
                selected = true,
                waiting = screen.phase != Phase.CONNECTED && !lost,
            ),
        )
    }
}

/** Subtitle for an exit row in the picker: waiting and withdrawn exits must not display live peer path/latency. */
internal fun exitRowSubtitle(
    offered: Boolean,
    peer: dev.latchet.PeerStatus?,
    peerSummary: (dev.latchet.PeerStatus) -> String,
    withdrawn: () -> String,
    offline: () -> String,
    waiting: Boolean = false,
    waitingText: () -> String = { "" },
): String = when {
    waiting -> waitingText()
    !offered -> withdrawn()
    peer != null -> peerSummary(peer)
    else -> offline()
}

/** What the exit node row has to say. */
internal sealed interface ExitState {
    data class Offered(val name: String) : ExitState
    data class Through(val name: String) : ExitState
    /** Exit routing is on and the chosen router (or every router in Auto mode) is offline, so nothing reaches the internet. */
    data class Unreachable(val name: String) : ExitState
    /** Exit routing is on and the chosen device is no longer offered as an exit node, so nothing reaches the internet. */
    data class Withdrawn(val name: String) : ExitState
    /** Exit routing is on and the network offers no exit node any more. */
    data object Missing : ExitState
    /** Exit routing is on through a network this device can no longer use, while the VPN carries others. */
    data object Lost : ExitState
    /** Exit routing is on and its network was forgotten, so nothing reaches the internet until the user chooses. */
    data object Forgotten : ExitState
    data object Waiting : ExitState
}

internal fun exitState(screen: Screen, selection: ExitSelection): ExitState? {
    if (selection.enabled && screen.id == FORGOTTEN_NETWORK) {
        return if (screen.phase == Phase.CONNECTED) ExitState.Forgotten else ExitState.Waiting
    }
    if (selection.enabled && screen.exiting && screen.lost) return ExitState.Lost
    val firstOnline = screen.exits.firstOrNull { name -> exitPeer(screen, name)?.online == true }
    val firstOffered = firstOnline ?: screen.exits.firstOrNull()
    return when (selection) {
        ExitSelection.None -> firstOffered?.let { ExitState.Offered(it) }
        ExitSelection.Auto -> when {
            screen.phase != Phase.CONNECTED -> ExitState.Waiting
            firstOffered == null -> ExitState.Missing
            !screen.exiting -> ExitState.Waiting
            firstOnline == null -> ExitState.Unreachable(firstOffered)
            else -> ExitState.Through(firstOnline)
        }
        is ExitSelection.Pinned -> {
            val offered = offeredExitPeer(screen, selection.key)
            val displayName = offered?.peer?.name?.takeIf { it.isNotBlank() } ?: pinnedDisplayName(screen, selection)
            when {
                screen.phase != Phase.CONNECTED -> ExitState.Waiting
                screen.exits.isEmpty() -> ExitState.Missing
                !screen.exiting -> ExitState.Waiting
                offered == null -> ExitState.Withdrawn(displayName)
                !offered.online -> ExitState.Unreachable(displayName)
                else -> ExitState.Through(displayName)
            }
        }
    }
}

internal fun isExitBlocked(screen: Screen, selection: ExitSelection): Boolean =
    when (exitState(screen, selection)) {
        ExitState.Missing, ExitState.Lost, ExitState.Forgotten, is ExitState.Unreachable, is ExitState.Withdrawn -> true
        else -> false
    }

internal fun shouldRequestNotificationPermission(
    sdkInt: Int,
    phase: Phase,
    alreadyGranted: Boolean,
    alreadyAsked: Boolean,
): Boolean = sdkInt >= 33 && phase == Phase.CONNECTED && !alreadyGranted && !alreadyAsked

internal data class NotificationState(
    val textRes: Int,
    val showDisconnect: Boolean = true,
    val showDisableExit: Boolean = false,
)

internal fun notificationState(
    vpn: Vpn,
    choice: ExitChoice,
    alwaysOn: Boolean = false,
    sdkInt: Int = 31,
): NotificationState {
    val showDisconnect = !alwaysOn
    if (vpn.phase != Phase.STOPPING && vpnExitBlocked(vpn.networks, choice)) {
        return NotificationState(
            textRes = R.string.notify_exit_blocked,
            showDisconnect = showDisconnect,
            showDisableExit = sdkInt >= 31,
        )
    }
    return when (vpn.phase) {
        Phase.CONNECTING -> {
            val reconnecting = vpn.networks.any { it.phase == Phase.CONNECTING && reconnectCause(it.code) != null } ||
                reconnectCause(vpn.code) != null
            NotificationState(
                textRes = if (reconnecting) R.string.reconnecting else R.string.connecting,
                showDisconnect = showDisconnect,
            )
        }
        Phase.CONNECTED -> {
            val exit = exitScreen(vpn.networks, choice)?.let { exitState(it, choice.on(it.id)) }
            NotificationState(
                textRes = if (exit is ExitState.Through) R.string.notify_exit_on else R.string.notify,
                showDisconnect = showDisconnect,
            )
        }
        Phase.STOPPING -> NotificationState(
            textRes = R.string.stopping,
            showDisconnect = showDisconnect,
        )
        else -> NotificationState(
            textRes = R.string.notify,
            showDisconnect = showDisconnect,
        )
    }
}

internal enum class CheckLevel { PASS, WARN, FAIL, IDLE }

internal data class ExitDiagnostic(
    val level: CheckLevel,
    val valueRes: Int,
    val valueArg: String? = null,
    val hintRes: Int? = null,
    val hintArg: String? = null,
    val canTurnOff: Boolean = false,
)

internal fun exitDiagnostic(screen: Screen, selection: ExitSelection): ExitDiagnostic? {
    val state = exitState(screen, selection) ?: return null
    return when (state) {
        is ExitState.Unreachable -> ExitDiagnostic(
            level = CheckLevel.FAIL,
            valueRes = R.string.exit_check_unavailable,
            hintRes = R.string.exit_unreachable,
            hintArg = state.name,
            canTurnOff = true,
        )
        is ExitState.Withdrawn -> ExitDiagnostic(
            level = CheckLevel.FAIL,
            valueRes = R.string.exit_check_unavailable,
            hintRes = R.string.exit_withdrawn_status,
            hintArg = state.name,
            canTurnOff = true,
        )
        ExitState.Missing -> ExitDiagnostic(
            level = CheckLevel.FAIL,
            valueRes = R.string.exit_check_unavailable,
            hintRes = R.string.exit_missing,
            canTurnOff = true,
        )
        ExitState.Lost -> ExitDiagnostic(
            level = CheckLevel.FAIL,
            valueRes = R.string.exit_check_unavailable,
            hintRes = R.string.exit_lost,
            canTurnOff = true,
        )
        ExitState.Forgotten -> ExitDiagnostic(
            level = CheckLevel.FAIL,
            valueRes = R.string.exit_check_unavailable,
            hintRes = R.string.exit_forgotten,
            canTurnOff = true,
        )
        ExitState.Waiting -> ExitDiagnostic(
            level = if (screen.active) CheckLevel.WARN else CheckLevel.IDLE,
            valueRes = R.string.exit_check_waiting,
            hintRes = R.string.exit_waiting,
            canTurnOff = true,
        )
        is ExitState.Through -> ExitDiagnostic(
            level = CheckLevel.PASS,
            valueRes = R.string.exit_on,
            valueArg = state.name,
            canTurnOff = false,
        )
        is ExitState.Offered -> ExitDiagnostic(
            level = CheckLevel.IDLE,
            valueRes = R.string.exit_check_off,
            canTurnOff = false,
        )
    }
}

/** Sanitized diagnostics report line for Android Always-on VPN state. */
internal fun alwaysOnReportLine(vpn: Vpn): String =
    "always_on: ${vpn.alwaysOn}, lockdown=${vpn.lockdown}"

/** Whether Android lockdown is blocking ordinary internet traffic because no exit node is selected. */
internal fun isLockdownWithoutExit(vpn: Vpn, exitSelection: ExitSelection): Boolean =
    vpn.alwaysOn && vpn.lockdown && !exitSelection.enabled

internal enum class AlwaysOnAction { CHOOSE_EXIT, OPEN_VPN_SETTINGS }

internal data class AlwaysOnDiagnostic(
    val level: CheckLevel,
    val valueRes: Int,
    val hintRes: Int,
    val actionLabelRes: Int,
    val action: AlwaysOnAction,
)

internal data class AlwaysOnStatus(
    val supportingRes: Int,
    val action: AlwaysOnAction,
    val warning: Boolean = false,
)

private fun hasOfferedExit(networks: List<Screen>): Boolean =
    networks.any { it.active && it.exits.isNotEmpty() }

/** Diagnostic check for Android Always-on VPN lockdown blocking internet traffic without an exit node. */
internal fun alwaysOnDiagnostic(vpn: Vpn, networks: List<Screen>, exit: ExitChoice): AlwaysOnDiagnostic? {
    if (!isLockdownWithoutExit(vpn, exit.selection)) return null
    return if (hasOfferedExit(networks)) {
        AlwaysOnDiagnostic(
            level = CheckLevel.FAIL,
            valueRes = R.string.always_on_lockdown,
            hintRes = R.string.always_on_lockdown_no_exit,
            actionLabelRes = R.string.always_on_choose_exit,
            action = AlwaysOnAction.CHOOSE_EXIT,
        )
    } else {
        AlwaysOnDiagnostic(
            level = CheckLevel.FAIL,
            valueRes = R.string.always_on_lockdown,
            hintRes = R.string.always_on_lockdown_no_exit_settings,
            actionLabelRes = R.string.open_settings,
            action = AlwaysOnAction.OPEN_VPN_SETTINGS,
        )
    }
}

/** Supporting text, warning state, and tap action for the Always-on VPN row on the Status screen. */
internal fun alwaysOnStatus(
    vpn: Vpn,
    networks: List<Screen> = emptyList(),
    exitSelection: ExitSelection = ExitSelection.None,
): AlwaysOnStatus {
    if (vpn.code == UNENROLLED) {
        return AlwaysOnStatus(
            supportingRes = R.string.always_on_unenrolled,
            action = AlwaysOnAction.OPEN_VPN_SETTINGS,
            warning = true,
        )
    }
    if (isLockdownWithoutExit(vpn, exitSelection)) {
        val hasExit = hasOfferedExit(networks)
        return AlwaysOnStatus(
            supportingRes = if (hasExit) R.string.always_on_lockdown_no_exit else R.string.always_on_lockdown_no_exit_settings,
            action = if (hasExit) AlwaysOnAction.CHOOSE_EXIT else AlwaysOnAction.OPEN_VPN_SETTINGS,
            warning = true,
        )
    }
    val res = when {
        vpn.alwaysOn && vpn.lockdown -> R.string.always_on_lockdown
        vpn.alwaysOn -> R.string.always_on_active
        else -> R.string.always_on_manage
    }
    return AlwaysOnStatus(
        supportingRes = res,
        action = AlwaysOnAction.OPEN_VPN_SETTINGS,
        warning = false,
    )
}

/** Supporting text resource for the Always-on VPN row on the Status screen. */
internal fun alwaysOnStatusRes(
    vpn: Vpn,
    exitSelection: ExitSelection = ExitSelection.None,
    networks: List<Screen> = emptyList(),
): Int = alwaysOnStatus(vpn, networks, exitSelection).supportingRes

/** Sanitized diagnostics report line for exit routing, omitting all device names, keys, and addresses. */
internal fun exitReportLine(screen: Screen, selection: ExitSelection): String {
    val state = when (exitState(screen, selection)) {
        null -> "off"
        is ExitState.Offered -> "offered"
        ExitState.Waiting -> "waiting"
        is ExitState.Through -> "through"
        is ExitState.Unreachable -> "unreachable"
        is ExitState.Withdrawn -> "withdrawn"
        ExitState.Missing -> "missing"
        ExitState.Lost -> "lost"
        ExitState.Forgotten -> "forgotten"
    }
    val mode = when (selection) {
        ExitSelection.None -> "none"
        ExitSelection.Auto -> "auto"
        is ExitSelection.Pinned -> "pinned"
    }
    return "exit: wanted=${selection.enabled}, mode=$mode, active=${screen.exiting}, blocked=${isExitBlocked(screen, selection)}, state=$state, offered=${screen.exits.size}"
}

/** What the diagnostics report says about one network, without any name, key or address. */
internal fun networkReport(number: Int, screen: Screen, selection: ExitSelection): List<String> {
    val online = screen.peers.count { it.online }
    val direct = screen.peers.count { it.online && it.path == "direct" }
    val relay = screen.peers.count { it.online && it.path == "relay" }
    return listOf(
        "network $number: ${screen.phase.name.lowercase()}, code=${screen.code ?: "-"}, refused=${screen.refused.size}",
        "  peers: ${screen.peers.size} visible, $online online, $direct direct, $relay relay",
        "  " + exitReportLine(screen, selection),
    )
}

/** Builds the redacted multi-line plaintext diagnostics report for copying or sharing. */
internal fun formatDiagnosticsReport(
    version: String,
    commit: String,
    androidRelease: String,
    sdkInt: Int,
    manufacturer: String,
    model: String,
    network: NetworkSnapshot,
    vpn: Vpn,
    networkCount: Int,
    autostart: Boolean,
    shown: List<Screen>,
    exit: ExitChoice,
): String = listOf(
    "Latchet $version ($commit) Android app",
    "Android $androidRelease (API $sdkInt), $manufacturer $model",
    "network: ${network.kind ?: "none"}, validated=${network.validated}",
    "vpn: ${vpn.phase.name.lowercase()}, code=${vpn.code ?: "-"}, networks=$networkCount",
    "private_dns: ${if (network.privateDnsServer != null) "strict" else "off_or_automatic"}",
    "autostart: $autostart",
    alwaysOnReportLine(vpn),
).plus(shown.flatMapIndexed { index, screen -> networkReport(index + 1, screen, exit.on(screen.id)) })
    .joinToString("\n")

internal const val FOREGROUND_POLL_MS = 3_000L
internal const val BACKGROUND_DELAY_MS = 30_000L

internal fun powerMode(uiVisible: Boolean, screenInteractive: Boolean): PowerMode =
    if (uiVisible && screenInteractive) PowerMode.FOREGROUND else PowerMode.BACKGROUND

internal fun pollIntervalMs(uiVisible: Boolean, screenInteractive: Boolean): Long? =
    if (uiVisible && screenInteractive) FOREGROUND_POLL_MS else null

internal fun shouldRefreshOnEvent(event: NativeEvent): Boolean =
    event.kind == "control" || event.kind == "netmap" || event.kind == "lagged"

/** Filters refresh requests for [networkId]; `null` targets every active network. */
internal fun Flow<String?>.forNetwork(networkId: String): Flow<Unit> =
    filter { target -> target == null || target == networkId }.map { }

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

internal enum class TileAction { START, STOP, CONFIRM_STOP, OPEN_APP, NONE }

internal fun tilePresentation(
    vpn: Vpn,
    enrolled: Boolean,
    networks: List<Screen>,
    vpnConsented: Boolean = true,
    exit: ExitChoice = ExitChoice(),
): TilePresentation = when (vpn.phase) {
    Phase.CONNECTED -> {
        if (vpnExitBlocked(networks, exit)) {
            TilePresentation(TileStatus.ACTIVE, subtitleRes = R.string.tile_exit_blocked)
        } else {
            val label = networks.filter { it.phase == Phase.CONNECTED }.map { it.label }
                .filter(String::isNotBlank).joinToString(", ")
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
    vpn: Vpn,
    networks: List<Screen>,
    enrolled: Boolean,
    vpnConsented: Boolean,
): TileAction = when {
    vpn.phase == Phase.STOPPING -> TileAction.NONE
    vpn.active && vpn.lockdown -> TileAction.CONFIRM_STOP
    vpn.active -> TileAction.STOP
    networks.isNotEmpty() && networks.all(::requiresForget) -> TileAction.OPEN_APP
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

internal data class NetworkCapabilitiesInfo(
    val kind: String,
    val validated: Boolean,
)

/**
 * Pure per-network state tracker that stores capabilities and Private DNS link properties
 * separately so network callback updates compute [NetworkSnapshot] in memory without
 * synchronous ConnectivityManager getters.
 */
internal class NetworkTracker<K> {
    private data class Entry(
        val capabilities: NetworkCapabilitiesInfo? = null,
        val privateDnsServer: String? = null,
    )

    private val entries = LinkedHashMap<K, Entry>()

    @Synchronized
    fun onCapabilitiesChanged(network: K, capabilities: NetworkCapabilitiesInfo?): NetworkSnapshot {
        val current = entries[network]
        if (capabilities == null) {
            if (current != null) {
                entries[network] = current.copy(capabilities = null)
            }
        } else {
            entries[network] = (current ?: Entry()).copy(capabilities = capabilities)
        }
        return snapshot()
    }

    @Synchronized
    fun onLinkPropertiesChanged(network: K, privateDnsServer: String?): NetworkSnapshot {
        val normalized = privateDnsServer?.takeIf(String::isNotBlank)
        val current = entries[network] ?: Entry()
        entries[network] = current.copy(privateDnsServer = normalized)
        return snapshot()
    }

    @Synchronized
    fun onLost(network: K): NetworkSnapshot {
        entries.remove(network)
        return snapshot()
    }

    @Synchronized
    fun snapshot(): NetworkSnapshot = summarizeNetworks(
        entries.values.mapNotNull { entry ->
            val caps = entry.capabilities ?: return@mapNotNull null
            ObservedNetwork(
                kind = caps.kind,
                validated = caps.validated,
                privateDnsServer = entry.privateDnsServer,
            )
        }
    )
}

internal interface NetworkMonitorListener<K> {
    fun onAvailable(network: K)
    fun onCapabilitiesChanged(network: K, capabilities: NetworkCapabilitiesInfo?)
    fun onLinkPropertiesChanged(network: K, privateDnsServer: String?)
    fun onLost(network: K)
}

internal fun interface NetworkMonitorRegistration {
    fun unregister()
}

internal interface NetworkMonitorSource<K> {
    fun registerCallback(listener: NetworkMonitorListener<K>): NetworkMonitorRegistration
    fun readActiveNetworkFallback(): NetworkSnapshot
}

internal const val NETWORK_OFFLINE_INITIAL_DELAY_MS = 300L

/**
 * Observes device network state off the main thread. Registration, fallback reads, and
 * unregistration execute on [ioDispatcher], while callback updates compute [NetworkSnapshot]
 * from cached per-network payloads without synchronous ConnectivityManager getters.
 */
internal fun <K> networkSnapshotFlow(
    source: NetworkMonitorSource<K>,
    resumeEvents: Flow<Unit>,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    initialOfflineTimeoutMs: Long = NETWORK_OFFLINE_INITIAL_DELAY_MS,
): Flow<NetworkSnapshot> = callbackFlow {
    val tracker = NetworkTracker<K>()
    val emittedInitial = AtomicBoolean(false)

    val listener = object : NetworkMonitorListener<K> {
        override fun onAvailable(network: K) {
            // On Android API 29+, onCapabilitiesChanged and onLinkPropertiesChanged follow
            // immediately with full payloads, so no synchronous getters are needed here.
        }

        override fun onCapabilitiesChanged(network: K, capabilities: NetworkCapabilitiesInfo?) {
            val next = tracker.onCapabilitiesChanged(network, capabilities)
            if (next.kind != null || emittedInitial.get()) {
                emittedInitial.set(true)
                trySend(next)
            }
        }

        override fun onLinkPropertiesChanged(network: K, privateDnsServer: String?) {
            val next = tracker.onLinkPropertiesChanged(network, privateDnsServer)
            if (next.kind != null || emittedInitial.get()) {
                emittedInitial.set(true)
                trySend(next)
            }
        }

        override fun onLost(network: K) {
            emittedInitial.set(true)
            trySend(tracker.onLost(network))
        }
    }

    var registration: NetworkMonitorRegistration? = null
    val registered = try {
        registration = source.registerCallback(listener)
        true
    } catch (_: RuntimeException) {
        false
    }

    val backgroundJob = if (registered) {
        launch {
            delay(initialOfflineTimeoutMs)
            if (emittedInitial.compareAndSet(false, true)) {
                trySend(tracker.snapshot())
            }
        }
    } else {
        // Fallback when callback registration is rejected: subscribe before emitting the initial
        // snapshot so ON_RESUME events arriving right after mount are never missed.
        val resumeJob = launch(start = CoroutineStart.UNDISPATCHED) {
            resumeEvents.collect {
                trySend(source.readActiveNetworkFallback())
            }
        }
        trySend(source.readActiveNetworkFallback())
        resumeJob
    }

    awaitClose {
        backgroundJob.cancel()
        registration?.unregister()
    }
}.distinctUntilChanged().flowOn(ioDispatcher)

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

