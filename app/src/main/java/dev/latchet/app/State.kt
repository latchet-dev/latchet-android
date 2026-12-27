package dev.latchet.app

import android.content.Context
import android.content.SharedPreferences
import android.view.Surface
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

/**
 * Computes the VPN interface addresses, routes, and IPv6 bypass flag from packet config.
 *
 * - Normal mode adds the `/128` overlay IPv6 address and `/48` overlay route when present,
 *   allowing public IPv6 to keep using the physical network.
 * - Exit-node mode adds no IPv6 address or route and withholds `AF_INET6` bypass, so Android
 *   blocks IPv6 and apps fall back to IPv4 through the exit node.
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
    if (exiting) {
        internetRoutes.forEach { (ip, bits) -> routes += Cidr(ip, bits) }
    } else if (addressV6 != null && overlayV6 != null) {
        val (ip, bits) = overlayV6.split('/')
        addresses += Cidr(addressV6, 128)
        routes += Cidr(ip, bits.toInt())
    }
    return VpnPlan(addresses = addresses, routes = routes, allowIpv6 = !exiting)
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

internal fun readExitSelection(prefs: SharedPreferences): ExitSelection = parseExitSelection(
    mode = prefs.getString(PREF_EXIT_MODE, null),
    key = prefs.getString(PREF_EXIT_KEY, null),
    name = prefs.getString(PREF_EXIT_NAME, null),
    legacyExit = prefs.getBoolean(PREF_EXIT_LEGACY, false),
)

internal fun writeExitSelection(prefs: SharedPreferences, selection: ExitSelection) {
    prefs.edit().apply {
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

/** Applies a new exit selection to a running tunnel; persists and reloads only if native setExit succeeds. */
internal fun applyExitSelection(
    selection: ExitSelection,
    currentlyExiting: Boolean,
    applyNative: (String?) -> Boolean,
    persist: (ExitSelection) -> Unit,
    reload: () -> Unit,
    updateNotification: (ExitSelection) -> Unit,
): Boolean {
    if (!applyNative(selection.pinnedKey)) return false
    persist(selection)
    if (selection.enabled != currentlyExiting) {
        reload()
    } else {
        updateNotification(selection)
    }
    return true
}

/**
 * Single-pass O(N + E) index of local-network (non-shared) peers matching [exits] by name
 * and an optional [pinnedKey] by key, preserving first-match order without O(N) map allocations.
 */
private class LocalPeerIndex(
    private val byName: Map<String, PeerStatus?>,
    private val pinnedPeer: PeerStatus?,
) {
    fun exitPeer(name: String): PeerStatus? = byName[name]

    fun peerByKey(key: String): PeerStatus? = pinnedPeer?.takeIf { it.peer.key == key }

    fun offeredExitPeer(exits: List<String>, key: String): PeerStatus? =
        exits.firstNotNullOfOrNull { name -> byName[name]?.takeIf { it.peer.key == key } }

    fun firstOnlineExit(exits: List<String>): String? =
        exits.firstOrNull { name -> byName[name]?.online == true }

    fun pinnedDisplayName(selection: ExitSelection.Pinned): String =
        peerByKey(selection.key)?.peer?.name?.takeIf { it.isNotBlank() } ?: selection.name

    companion object {
        fun build(
            peers: List<PeerStatus>,
            exits: List<String>,
            pinnedKey: String? = null,
        ): LocalPeerIndex {
            val byName = if (exits.isEmpty()) null else HashMap<String, PeerStatus?>(exits.size * 2).apply {
                for (name in exits) put(name, null)
            }
            var pinned: PeerStatus? = null
            var remainingNames = byName?.size ?: 0
            for (status in peers) {
                if (status.peer.shared) continue
                if (remainingNames > 0 && byName != null) {
                    val name = status.peer.name
                    if (byName.containsKey(name) && byName[name] == null) {
                        byName[name] = status
                        remainingNames--
                    }
                }
                if (pinnedKey != null && pinned == null && status.peer.key == pinnedKey) {
                    pinned = status
                }
                if (remainingNames == 0 && (pinnedKey == null || pinned != null)) break
            }
            return LocalPeerIndex(byName ?: emptyMap(), pinned)
        }
    }
}

/** Finds the local-network peer in [screen.peers] matching an offered exit name. */
internal fun exitPeer(screen: Screen, name: String): PeerStatus? =
    screen.peers.firstOrNull { !it.peer.shared && it.peer.name == name }

/** Finds the local-network peer for [key] if it is currently offered in [screen.exits]. */
internal fun offeredExitPeer(screen: Screen, key: String): PeerStatus? {
    if (screen.exits.isEmpty()) return null
    return LocalPeerIndex.build(screen.peers, screen.exits, pinnedKey = key).offeredExitPeer(screen.exits, key)
}

/** Best display name for a pinned exit: current peer name if known, otherwise last saved name. */
internal fun pinnedDisplayName(screen: Screen, selection: ExitSelection.Pinned): String =
    screen.peers.firstOrNull { !it.peer.shared && it.peer.key == selection.key }
        ?.peer?.name?.takeIf { it.isNotBlank() }
        ?: selection.name

/** Opens the exit picker only when the network offers several exits (or a pinned exit was withdrawn while another remains). */
internal fun useExitPicker(screen: Screen, selection: ExitSelection): Boolean =
    screen.exits.size > 1 ||
        (selection is ExitSelection.Pinned && screen.exits.isNotEmpty() && offeredExitPeer(screen, selection.key) == null)

/** One router row in the exit node picker. */
internal data class ExitRow(
    val key: String?,
    val name: String,
    val peer: PeerStatus?,
    val offered: Boolean,
    val selected: Boolean,
)

/** Builds picker rows for all offered exits plus any withdrawn pinned exit, matching selection by node key. */
internal fun exitRows(screen: Screen, selection: ExitSelection): List<ExitRow> = buildList {
    if (screen.exits.isEmpty() && selection !is ExitSelection.Pinned) return@buildList
    val index = LocalPeerIndex.build(screen.peers, screen.exits, selection.pinnedKey)
    for (name in screen.exits) {
        val peer = index.exitPeer(name)
        val key = peer?.peer?.key?.takeIf { it.isNotBlank() }
        val selected = selection is ExitSelection.Pinned && key != null && selection.key == key
        add(ExitRow(key = key, name = name, peer = peer, offered = true, selected = selected))
    }
    if (selection is ExitSelection.Pinned && none { it.selected }) {
        val peer = index.peerByKey(selection.key)
        add(
            ExitRow(
                key = selection.key,
                name = index.pinnedDisplayName(selection),
                peer = peer,
                offered = false,
                selected = true,
            ),
        )
    }
}

/** Subtitle for an exit row in the picker: withdrawn exits must not display live peer path/latency. */
internal fun exitRowSubtitle(
    offered: Boolean,
    peer: dev.latchet.PeerStatus?,
    peerSummary: (dev.latchet.PeerStatus) -> String,
    withdrawn: () -> String,
    offline: () -> String,
): String = when {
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
    data object Waiting : ExitState
}

private fun needsExitPeerIndex(screen: Screen, selection: ExitSelection): Boolean = when (selection) {
    ExitSelection.None -> screen.exits.isNotEmpty()
    ExitSelection.Auto, is ExitSelection.Pinned ->
        screen.phase == Phase.CONNECTED && screen.exits.isNotEmpty() && screen.exiting
}

internal fun exitState(screen: Screen, selection: ExitSelection): ExitState? =
    exitState(screen, selection, index = null)

private fun exitState(screen: Screen, selection: ExitSelection, index: LocalPeerIndex?): ExitState? = when (selection) {
    ExitSelection.None -> {
        val fallback = screen.exits.firstOrNull() ?: return null
        val resolved = index ?: LocalPeerIndex.build(screen.peers, screen.exits)
        ExitState.Offered(resolved.firstOnlineExit(screen.exits) ?: fallback)
    }
    ExitSelection.Auto -> when {
        screen.phase != Phase.CONNECTED -> ExitState.Waiting
        screen.exits.isEmpty() -> ExitState.Missing
        !screen.exiting -> ExitState.Waiting
        else -> {
            val resolved = index ?: LocalPeerIndex.build(screen.peers, screen.exits)
            val firstOnline = resolved.firstOnlineExit(screen.exits)
            if (firstOnline == null) ExitState.Unreachable(screen.exits.first())
            else ExitState.Through(firstOnline)
        }
    }
    is ExitSelection.Pinned -> when {
        screen.phase != Phase.CONNECTED -> ExitState.Waiting
        screen.exits.isEmpty() -> ExitState.Missing
        !screen.exiting -> ExitState.Waiting
        else -> {
            val resolved = index ?: LocalPeerIndex.build(screen.peers, screen.exits, selection.key)
            val offered = resolved.offeredExitPeer(screen.exits, selection.key)
            val displayName = offered?.peer?.name?.takeIf { it.isNotBlank() } ?: resolved.pinnedDisplayName(selection)
            when {
                offered == null -> ExitState.Withdrawn(displayName)
                !offered.online -> ExitState.Unreachable(displayName)
                else -> ExitState.Through(displayName)
            }
        }
    }
}

internal fun isExitBlocked(screen: Screen, selection: ExitSelection): Boolean =
    isExitBlocked(exitState(screen, selection))

private fun isExitBlocked(state: ExitState?): Boolean = when (state) {
    ExitState.Missing, is ExitState.Unreachable, is ExitState.Withdrawn -> true
    else -> false
}

internal fun notificationText(screen: Screen, selection: ExitSelection): Int =
    if (isExitBlocked(screen, selection)) R.string.notify_exit_blocked else R.string.notify

internal enum class CheckLevel { PASS, WARN, FAIL, IDLE }

internal data class ExitDiagnostic(
    val level: CheckLevel,
    val valueRes: Int,
    val valueArg: String? = null,
    val hintRes: Int? = null,
    val hintArg: String? = null,
    val canTurnOff: Boolean = false,
)

internal fun exitDiagnostic(screen: Screen, selection: ExitSelection): ExitDiagnostic? =
    exitDiagnostic(screen, selection, index = null)

private fun exitDiagnostic(screen: Screen, selection: ExitSelection, index: LocalPeerIndex?): ExitDiagnostic? {
    val state = exitState(screen, selection, index) ?: return null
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

internal data class DiagnoseSummary(
    val online: Int,
    val direct: Int,
    val exitCheck: ExitDiagnostic?,
)

/** Computes peer counts and exit diagnostic for the Diagnose screen in a single pass over [screen.peers]. */
internal fun diagnoseSummary(screen: Screen, selection: ExitSelection): DiagnoseSummary {
    var online = 0
    var direct = 0
    val buildIndex = needsExitPeerIndex(screen, selection)
    val byName = if (buildIndex && screen.exits.isNotEmpty()) {
        HashMap<String, PeerStatus?>(screen.exits.size * 2).apply {
            for (name in screen.exits) put(name, null)
        }
    } else null
    val pinnedKey = if (buildIndex) selection.pinnedKey else null
    var pinnedPeer: PeerStatus? = null
    var remainingNames = byName?.size ?: 0
    for (status in screen.peers) {
        if (status.online) {
            online++
            if (status.path == "direct") direct++
        }
        if (buildIndex && !status.peer.shared) {
            if (remainingNames > 0 && byName != null) {
                val name = status.peer.name
                if (byName.containsKey(name) && byName[name] == null) {
                    byName[name] = status
                    remainingNames--
                }
            }
            if (pinnedKey != null && pinnedPeer == null && status.peer.key == pinnedKey) {
                pinnedPeer = status
            }
        }
    }
    val index = if (buildIndex) LocalPeerIndex(byName ?: emptyMap(), pinnedPeer) else null
    return DiagnoseSummary(
        online = online,
        direct = direct,
        exitCheck = exitDiagnostic(screen, selection, index),
    )
}

/** Sanitized diagnostics report line for exit routing, omitting all device names, keys, and addresses. */
internal fun exitReportLine(screen: Screen, selection: ExitSelection): String {
    val exit = exitState(screen, selection)
    val state = when (exit) {
        null -> "off"
        is ExitState.Offered -> "offered"
        ExitState.Waiting -> "waiting"
        is ExitState.Through -> "through"
        is ExitState.Unreachable -> "unreachable"
        is ExitState.Withdrawn -> "withdrawn"
        ExitState.Missing -> "missing"
    }
    val mode = when (selection) {
        ExitSelection.None -> "none"
        ExitSelection.Auto -> "auto"
        is ExitSelection.Pinned -> "pinned"
    }
    return "exit: wanted=${selection.enabled}, mode=$mode, active=${screen.exiting}, blocked=${isExitBlocked(exit)}, state=$state, offered=${screen.exits.size}"
}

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
    exitSelection: ExitSelection = ExitSelection.None,
): TilePresentation = when (screen.phase) {
    Phase.CONNECTED -> {
        if (isExitBlocked(screen, exitSelection)) {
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

