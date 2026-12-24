package dev.latchet.app

import dev.latchet.PowerMode

internal const val FOREGROUND_POLL_MS = 3_000L
internal const val BACKGROUND_POLL_MS = 60_000L

internal fun powerMode(uiVisible: Boolean, screenInteractive: Boolean) =
    if (uiVisible && screenInteractive) PowerMode.FOREGROUND else PowerMode.BACKGROUND

internal fun pollIntervalMs(mode: PowerMode) =
    if (mode == PowerMode.FOREGROUND) FOREGROUND_POLL_MS else BACKGROUND_POLL_MS

internal fun deviceName(model: String) = model.lowercase()
    .replace(Regex("[^a-z0-9]+"), "-").trim('-').take(63).trimEnd('-')
    .ifEmpty { "android" }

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
) {
    val active get() = phase == Phase.CONNECTED || phase == Phase.CONNECTING
}

/** The network's panel name when browser approval gave one, otherwise the suffix its addresses use. */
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
