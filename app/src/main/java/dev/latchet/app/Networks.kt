package dev.latchet.app

import android.content.SharedPreferences
import org.json.JSONObject
import java.io.File

/** The network that has the directory every release looks in. */
internal const val FIRST_NETWORK = "node"
internal const val MAX_NETWORKS = 8
private const val PREF_NETWORKS = "networks"

/** A network this device joined. [id] names its directory and never changes. */
internal data class SavedNetwork(
    val id: String,
    val name: String,
    val displayName: String? = null,
    val suffix: String? = null,
    val enabled: Boolean = true,
) {
    val label get() = listOf(displayName, suffix).firstOrNull { !it.isNullOrBlank() } ?: name
}

/** The first network keeps the setting names it always had. */
private fun setting(id: String, name: String) = if (id == FIRST_NETWORK) name else "$id.$name"

/** The networks this device joined, oldest first. */
internal fun savedNetworks(prefs: SharedPreferences): List<SavedNetwork> =
    (prefs.getString(PREF_NETWORKS, null) ?: FIRST_NETWORK).split(',').mapNotNull { id ->
        val name = prefs.getString(setting(id, PREF_NAME), null) ?: return@mapNotNull null
        SavedNetwork(
            id,
            name,
            prefs.getString(setting(id, PREF_DISPLAY_NAME), null),
            prefs.getString(setting(id, PREF_SUFFIX), null),
            prefs.getBoolean(setting(id, PREF_ENABLED), true),
        )
    }

/** The nodes of several networks save at the same time as the user forgets one, and all of them write one list. */
private val listLock = Any()

internal fun saveNetwork(prefs: SharedPreferences, network: SavedNetwork): Unit = synchronized(listLock) {
    val ids = savedNetworks(prefs).map { it.id }
    prefs.edit()
        .putString(PREF_NETWORKS, (if (network.id in ids) ids else ids + network.id).joinToString(","))
        .putString(setting(network.id, PREF_NAME), network.name)
        .putString(setting(network.id, PREF_DISPLAY_NAME), network.displayName)
        .putString(setting(network.id, PREF_SUFFIX), network.suffix)
        .putBoolean(setting(network.id, PREF_ENABLED), network.enabled)
        .apply()
}

internal fun setNetworkEnabled(prefs: SharedPreferences, id: String, enabled: Boolean): Unit = synchronized(listLock) {
    if (savedNetworks(prefs).none { it.id == id }) return
    prefs.edit().putBoolean(setting(id, PREF_ENABLED), enabled).apply()
}

/**
 * Without any network left, the other settings go too. An exit node stays switched on without its network:
 * only the user decides that traffic goes out another way. [othersRun] says that the VPN goes on with
 * a network that is not saved yet.
 */
internal fun removeNetwork(prefs: SharedPreferences, id: String, othersRun: Boolean = false): Unit = synchronized(listLock) {
    val left = savedNetworks(prefs).map { it.id } - id
    val last = left.isEmpty() && !othersRun
    // First: the next network can get the id.
    val exit = readExitChoice(prefs)
    if (!last && exit.network == id) {
        writeExitChoice(prefs, if (exit.selection.enabled) ExitChoice(FORGOTTEN_NETWORK, ExitSelection.Auto) else ExitChoice())
    }
    prefs.edit().apply {
        if (last) {
            // Before Android 11, clear() does not tell listeners about the change.
            prefs.all.keys.forEach(::remove)
        } else {
            putString(PREF_NETWORKS, left.joinToString(",").ifEmpty { null })
            for (name in listOf(PREF_NAME, PREF_DISPLAY_NAME, PREF_SUFFIX, PREF_ENABLED)) remove(setting(id, name))
            // Single-network mode has no per-network switch, so the sole remaining network must stay enabled.
            if (left.size == 1 && !othersRun) putBoolean(setting(left.single(), PREF_ENABLED), true)
        }
    }.apply()
}

/**
 * The id for a network about to be joined. A directory that is [used] without being listed is left alone:
 * a join that was cut short can have left the key of a registered node in it.
 */
internal fun freeNetwork(taken: Collection<String>, used: (String) -> Boolean): String =
    if (FIRST_NETWORK !in taken && (taken.isEmpty() || !used(FIRST_NETWORK))) FIRST_NETWORK
    else generateSequence(2) { it + 1 }.map(Int::toString).first { it !in taken && !used(it) }

internal fun networkDir(base: File, id: String): File =
    if (id == FIRST_NETWORK) File(base, "node") else File(File(base, "networks"), id)

/** Something a network does not get because another one on this device has it. */
internal data class Refused(
    /** The name or route, or null for the network's IPv6 addresses as a whole. */
    val value: String?,
    val owner: String?,
    /** The local saved network id of the owning network, when known. */
    val ownerId: String? = null,
)

/** Raw refusal entry parsed from the interface description JSON. */
internal data class RefusalEntry(
    val kind: String = "",
    val value: String = "",
    val reason: String = "",
    val owner: String = "",
)

/**
 * What [network] of the interface's description does not get. An item this version does not know is left out.
 * Without an exit node that is also what an exit node would carry: this app never routes it to a network.
 */
internal fun refusals(
    network: JSONObject,
    exiting: Boolean = true,
    ownerId: (String) -> String? = { null },
    label: (String) -> String?,
): List<Refused> {
    val items = network.optJSONArray("refused") ?: return emptyList()
    val entries = List(items.length(), items::optJSONObject).filterNotNull().map { item ->
        RefusalEntry(
            kind = item.optString("kind"),
            value = item.optString("value"),
            reason = item.optString("reason"),
            owner = item.optString("owner"),
        )
    }
    return refusals(entries, exiting, ownerId, label)
}

internal fun refusals(
    items: List<RefusalEntry>,
    exiting: Boolean = true,
    ownerId: (String) -> String? = { null },
    label: (String) -> String?,
): List<Refused> =
    items.mapNotNull { item ->
        val value = item.value.ifEmpty { null }
        if (value == null && item.kind != "ipv6" || !exiting && item.reason == "exit") null
        else Refused(value, label(item.owner), ownerId(item.owner))
    }

/** The network's name in the panel, otherwise its DNS suffix. */
internal fun memberLabel(displayName: String?, suffix: String?): String =
    displayName?.takeIf(String::isNotBlank) ?: suffix?.takeIf(String::isNotBlank).orEmpty()

/** Refused items attributed to the same owning network (or null when the owner is unknown). */
internal data class RefusalGroup(
    val owner: String?,
    val values: List<String?>,
    val ownerId: String? = null,
) {
    val ipv6Only: Boolean get() = values.isNotEmpty() && values.all { it == null }
}

/** Groups refused items by owning network while preserving first-seen order. */
internal fun groupRefusals(refused: List<Refused>): List<RefusalGroup> =
    refused.groupBy { it.owner?.takeIf(String::isNotBlank) to it.ownerId }
        .map { (key, items) -> RefusalGroup(key.first, items.map { it.value }, key.second) }

/** Distinct non-blank owning network labels from [refused], in order of first appearance. */
internal fun refusalOwners(refused: List<Refused>): List<String> =
    refused.mapNotNull { it.owner?.takeIf(String::isNotBlank) }.distinct()

/** Whether [screen] is connected and has one or more refused names, routes, or addresses. */
internal fun hasNetworkConflicts(screen: Screen): Boolean =
    screen.phase == Phase.CONNECTED && screen.refused.isNotEmpty()

/** Formats the Diagnostics conflict hint for [refused], or null when there are no conflicts. */
internal fun formatDiagnoseConflicts(
    refused: List<Refused>,
    countText: (Int) -> String,
    withOwners: (count: String, owners: String) -> String,
    withoutOwners: (count: String) -> String,
): String? {
    if (refused.isEmpty()) return null
    val count = countText(refused.size)
    val owners = refusalOwners(refused)
    return if (owners.isNotEmpty()) withOwners(count, owners.joinToString(", "))
    else withoutOwners(count)
}

/** The VPN and the networks it carries, in the order this device joined them. */
internal data class Vpn(
    val phase: Phase = Phase.OFFLINE,
    /** The error code that ended the VPN. */
    val code: String? = null,
    val networks: List<Screen> = emptyList(),
    /** Whether Android Always-on VPN is active for this service. */
    val alwaysOn: Boolean = false,
    /** Whether Android Block connections without VPN (lockdown) is active for this service. */
    val lockdown: Boolean = false,
) {
    val active get() = phase == Phase.CONNECTED || phase == Phase.CONNECTING
    val idle get() = !active && phase != Phase.STOPPING

    /** Whether it runs with another network, which may be one that is being joined and not saved yet. */
    fun hasOthers(id: String) = active && networks.any { it.id != id }
}

/** One network is enough for the VPN to count as connected. */
internal fun overallPhase(networks: List<Screen>): Phase = when {
    networks.any { it.phase == Phase.CONNECTED } -> Phase.CONNECTED
    networks.any { it.phase == Phase.CONNECTING } -> Phase.CONNECTING
    else -> Phase.ERROR
}

/** Every joined network as the screen shows it, followed by one that is being joined. */
internal fun networkScreens(vpn: Vpn, saved: List<SavedNetwork>): List<Screen> {
    val known = saved.map { network ->
        val screen = if (network.enabled) {
            vpn.networks.firstOrNull { it.id == network.id }
                ?: Screen(id = network.id, phase = if (vpn.phase == Phase.ERROR) Phase.OFFLINE else vpn.phase)
        } else {
            Screen(id = network.id, phase = Phase.OFFLINE, enabled = false)
        }
        screen.copy(
            name = screen.name.ifEmpty { network.name },
            network = screen.network.ifEmpty { network.displayName.orEmpty() },
            suffix = screen.suffix.ifEmpty { network.suffix.orEmpty() },
            enabled = network.enabled,
        )
    }
    val ids = saved.map { it.id }
    return known + if (vpn.active) vpn.networks.filter { it.id !in ids } else emptyList()
}

/** Which network's exit node carries the internet traffic, and which of its routers. */
internal data class ExitChoice(
    val network: String = FIRST_NETWORK,
    val selection: ExitSelection = ExitSelection.None,
) {
    /** The selection as far as the network [id] is concerned. */
    fun on(id: String): ExitSelection = if (id == network) selection else ExitSelection.None
}

internal const val PREF_EXIT_NETWORK = "exit_network"

/** Stands for the network of the exit node after it was forgotten. Its own id can be given to the next one. */
internal const val FORGOTTEN_NETWORK = "forgotten"

internal fun readExitChoice(prefs: SharedPreferences): ExitChoice {
    val settings = prefs.all
    return ExitChoice(settings[PREF_EXIT_NETWORK] as String? ?: FIRST_NETWORK, readExitSelection(settings))
}

internal fun writeExitChoice(prefs: SharedPreferences, choice: ExitChoice) {
    writeExitSelection(prefs, choice.selection, choice.network)
}

/** The network the exit node row speaks about: the chosen one, or the first that offers an exit. */
internal fun exitScreen(networks: List<Screen>, choice: ExitChoice): Screen? =
    if (choice.selection.enabled) {
        if (choice.network == FORGOTTEN_NETWORK) {
            Screen(id = FORGOTTEN_NETWORK, phase = overallPhase(networks))
        } else {
            val chosen = networks.firstOrNull { it.id == choice.network }
            when {
                chosen != null -> if (!chosen.enabled && networks.any { it.phase == Phase.CONNECTED }) {
                    chosen.copy(phase = Phase.CONNECTED)
                } else {
                    chosen
                }
                networks.any { it.phase == Phase.CONNECTED } ->
                    Screen(id = choice.network, phase = Phase.CONNECTED, enabled = false)
                else -> null
            }
        }
    } else {
        networks.firstOrNull { it.phase == Phase.CONNECTED && it.exits.isNotEmpty() }
    }

internal fun vpnExitBlocked(networks: List<Screen>, choice: ExitChoice): Boolean =
    exitScreen(networks, choice)?.let { isExitBlocked(it, choice.on(it.id)) } == true
