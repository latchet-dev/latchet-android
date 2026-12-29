package dev.latchet.app

import android.content.SharedPreferences
import dev.latchet.Peer
import dev.latchet.PeerStatus
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

class NetworksTest {
    private val prefs = MemoryPrefs()
    private val studio = SavedNetwork(FIRST_NETWORK, "pixel-9", "Studio", "studio-2")
    private val home = SavedNetwork("2", "pixel", "Home", "home-7")

    @Test fun aNetworkSavedByAnEarlierReleaseIsTheFirstOne() {
        assertTrue(savedNetworks(prefs).isEmpty())
        prefs.edit().putString(PREF_NAME, "pixel-9").putString(PREF_DISPLAY_NAME, "Studio")
            .putString(PREF_SUFFIX, "studio-2").apply()
        assertEquals(listOf(studio), savedNetworks(prefs))

        saveNetwork(prefs, home)
        assertEquals(listOf(studio, home), savedNetworks(prefs))
        saveNetwork(prefs, studio.copy(displayName = "Studio 2"))
        assertEquals(listOf("Studio 2", "Home"), savedNetworks(prefs).map { it.label })
    }

    @Test fun forgettingOneNetworkKeepsTheOthersAndTheSettings() {
        saveNetwork(prefs, studio)
        saveNetwork(prefs, home)
        prefs.edit().putBoolean(PREF_AUTOSTART, true).apply()
        val exit = ExitChoice("2", ExitSelection.Pinned("aa", "gw"))
        writeExitChoice(prefs, exit)

        removeNetwork(prefs, FIRST_NETWORK)
        assertEquals(listOf(home), savedNetworks(prefs))
        assertEquals(exit, readExitChoice(prefs))
        assertTrue(prefs.getBoolean(PREF_AUTOSTART, false))

        // A network joined later comes last, also when it gets the first directory.
        saveNetwork(prefs, studio)
        assertEquals(listOf(home, studio), savedNetworks(prefs))

        // The exit node stays on without its network, and the next one to get its directory does not take it over.
        removeNetwork(prefs, "2")
        assertEquals(ExitChoice(FORGOTTEN_NETWORK, ExitSelection.Auto), readExitChoice(prefs))
        saveNetwork(prefs, home)
        assertEquals(ExitSelection.None, readExitChoice(prefs).on("2"))
        writeExitChoice(prefs, ExitChoice("2"))
        removeNetwork(prefs, "2")
        assertEquals(ExitChoice(), readExitChoice(prefs))
        removeNetwork(prefs, FIRST_NETWORK)
        assertTrue(prefs.all.isEmpty())
    }

    @Test fun forgettingTheOnlySavedNetworkDuringAJoinKeepsTheExitNodeOn() {
        saveNetwork(prefs, studio)
        prefs.edit().putBoolean(PREF_AUTOSTART, true).apply()
        writeExitChoice(prefs, ExitChoice(FIRST_NETWORK, ExitSelection.Auto))

        removeNetwork(prefs, FIRST_NETWORK, othersRun = true)
        assertTrue(savedNetworks(prefs).isEmpty())
        assertEquals(ExitChoice(FORGOTTEN_NETWORK, ExitSelection.Auto), readExitChoice(prefs))
        assertTrue(prefs.getBoolean(PREF_AUTOSTART, false))
        saveNetwork(prefs, home)
        assertEquals(listOf(home), savedNetworks(prefs))
        assertEquals(ExitSelection.None, readExitChoice(prefs).on(home.id))
    }

    @Test fun everyNetworkHasADirectoryOfItsOwn() {
        fun free(vararg taken: String, used: Set<String> = emptySet()) = freeNetwork(taken.toList()) { it in used }
        assertEquals(FIRST_NETWORK, free())
        assertEquals("2", free(FIRST_NETWORK))
        assertEquals("3", free(FIRST_NETWORK, "2", "4"))
        assertEquals(FIRST_NETWORK, free("2"))
        // What an earlier attempt left behind is not used again and does not stop the next one.
        assertEquals("3", free(FIRST_NETWORK, used = setOf("2")))
        assertEquals("3", free("2", used = setOf(FIRST_NETWORK, "2")))
        assertEquals(FIRST_NETWORK, free(used = setOf(FIRST_NETWORK)))
        assertEquals(File("/base/node"), networkDir(File("/base"), FIRST_NETWORK))
        assertEquals(File("/base/networks/2"), networkDir(File("/base"), "2"))
    }

    @Test fun aNetworkInTroubleDoesNotTakeTheVpnDown() {
        fun phases(vararg phases: Phase) = overallPhase(phases.map { Screen(it) })
        assertEquals(Phase.CONNECTED, phases(Phase.ERROR, Phase.CONNECTED))
        assertEquals(Phase.CONNECTED, phases(Phase.CONNECTED, Phase.CONNECTING))
        assertEquals(Phase.CONNECTING, phases(Phase.ERROR, Phase.CONNECTING))
        assertEquals(Phase.ERROR, phases(Phase.ERROR, Phase.ERROR))
    }

    @Test fun savedNetworksAreListedInEveryPhase() {
        val saved = listOf(studio, home)
        assertEquals(listOf("Studio", "Home"), networkScreens(Vpn(), saved).map { it.label })
        assertEquals(listOf(Phase.CONNECTING, Phase.CONNECTING), networkScreens(Vpn(Phase.CONNECTING), saved).map { it.phase })

        // One that is being joined shows only as long as the VPN runs.
        val joining = Screen(Phase.CONNECTING, network = "Lab", id = "3")
        val running = Vpn(Phase.CONNECTED, networks = listOf(Screen(Phase.CONNECTED), joining))
        assertTrue(running.hasOthers(FIRST_NETWORK))
        assertFalse(running.copy(networks = running.networks.take(1)).hasOthers(FIRST_NETWORK))
        assertFalse(running.copy(phase = Phase.OFFLINE).hasOthers(FIRST_NETWORK))
        assertEquals(listOf("Studio", "Home", "Lab"), networkScreens(running, saved).map { it.label })
        assertEquals(2, networkScreens(running.copy(phase = Phase.OFFLINE), saved).size)

        // Only a network with a failure of its own shows one after the VPN ended.
        val ended = Vpn(Phase.ERROR, "node_removed", listOf(Screen(Phase.ERROR, code = "node_removed")))
        assertEquals(listOf(Phase.ERROR, Phase.OFFLINE), networkScreens(ended, saved).map { it.phase })
    }

    @Test fun theExitNodeBelongsToOneNetwork() {
        val gateway = PeerStatus(Peer(name = "gw", key = "aa", ip6 = "", tags = emptyList()), true, null, null)
        val first = Screen(Phase.CONNECTED, peers = listOf(gateway), exits = listOf("gw"))
        val second = first.copy(id = "2", exiting = true)
        val choice = ExitChoice("2", ExitSelection.Auto)

        assertEquals("2", exitScreen(listOf(first, second), choice)?.id)
        assertEquals(FIRST_NETWORK, exitScreen(listOf(first, second), ExitChoice())?.id)
        assertNull(exitScreen(listOf(Screen(Phase.CONNECTED)), ExitChoice()))
        assertEquals(ExitSelection.None, choice.on(FIRST_NETWORK))
        assertFalse(vpnExitBlocked(listOf(first, second), choice))

        // The other network's exit node does not step in.
        val lost = second.copy(phase = Phase.CONNECTING, code = "server_unreachable", exits = emptyList(), lost = true)
        assertEquals(ExitState.Lost, exitState(lost, choice.on("2")))
        assertTrue(vpnExitBlocked(listOf(first, lost), choice))
        assertEquals(
            NotificationState(R.string.notify_exit_blocked, showDisableExit = true),
            notificationState(Vpn(Phase.CONNECTED, networks = listOf(first, lost)), choice),
        )
        assertEquals(
            NotificationState(R.string.notify_exit_blocked, showDisableExit = true),
            notificationState(Vpn(Phase.CONNECTING, networks = listOf(first.copy(phase = Phase.CONNECTING), lost)), choice),
        )
        assertFalse(vpnExitBlocked(listOf(first, lost), ExitChoice()))
    }

    @Test fun theExitNodeOfAForgottenNetworkHoldsTraffic() {
        val gateway = PeerStatus(Peer(name = "gw", key = "aa", ip6 = "", tags = emptyList()), true, null, null)
        val networks = listOf(Screen(Phase.CONNECTED, peers = listOf(gateway), exits = listOf("gw")))
        val choice = ExitChoice(FORGOTTEN_NETWORK, ExitSelection.Auto)
        val screen = checkNotNull(exitScreen(networks, choice))
        assertEquals(ExitState.Forgotten, exitState(screen, choice.on(screen.id)))
        assertTrue(vpnExitBlocked(networks, choice))
        assertEquals(
            NotificationState(R.string.notify_exit_blocked, showDisableExit = true),
            notificationState(Vpn(Phase.CONNECTED, networks = networks), choice),
        )
        assertEquals(R.string.exit_forgotten, exitDiagnostic(screen, choice.on(screen.id))?.hintRes)
        assertTrue(checkNotNull(exitDiagnostic(screen, choice.on(screen.id))).canTurnOff)
        assertFalse(vpnExitBlocked(listOf(Screen()), choice))
    }

    @Test fun networksSavedAtTheSameTimeAreAllKept() = repeat(300) {
        val prefs = MemoryPrefs()
        saveNetwork(prefs, studio)
        val threads = (2..6).map { id -> thread { saveNetwork(prefs, home.copy(id = "$id")) } } +
            thread { removeNetwork(prefs, FIRST_NETWORK) }
        threads.forEach { it.join() }
        assertEquals(setOf("2", "3", "4", "5", "6"), savedNetworks(prefs).map { it.id }.toSet())
    }

    @Test fun aNetworkThatKeepsFailingIsTriedLessAndLessOften() {
        assertEquals(listOf(15L, 30, 60, 120, 240, 300, 300), (1..7).map { retryPause(it, "timeout") / 1000 })
        assertEquals(300_000, retryPause(1, "name_taken"))
        assertEquals(300_000, retryPause(1, "node_key_in_use"))
        assertEquals(300_000, retryPause(1000, null))
    }

    @Test fun theInterfaceIsNotRebuiltForEveryMap() {
        assertEquals(0, rebuildWait(ageMs = 3_000, refused = false, repeats = 0))
        assertEquals(2_500, rebuildWait(ageMs = 500, refused = false, repeats = 3))
        assertEquals(27_000, rebuildWait(ageMs = 3_000, refused = true, repeats = 9))
        // A network that goes on changing gets fewer and fewer.
        assertEquals(listOf(6_000L, 12_000L, 24_000L, 48_000L, 60_000L, 60_000L),
            listOf(4, 5, 6, 7, 8, 1000).map { rebuildWait(0, false, it) })
    }

    @Test fun aDirectoryIsInUseUntilTheNativeCallEnded() = runBlocking {
        class Node : AutoCloseable {
            var closed = false
            override fun close() { closed = true }
        }
        val node = Node()
        val up = CompletableDeferred<Unit>()
        val began = CompletableDeferred<Unit>()
        val attempt = launch {
            Starting.start("x") { began.complete(Unit); up.await(); node }
            fail("The attempt was cancelled")
        }
        began.await()
        // The VPN can stop at once, but the network cannot be deleted yet.
        attempt.cancelAndJoin()
        assertNull(withTimeoutOrNull(200) { Starting.ended("x") })
        assertFalse(node.closed)
        up.complete(Unit)
        withTimeout(5_000) { Starting.ended("x") }
        assertTrue(node.closed)

        val next = Node()
        assertSame(next, Starting.start("x") { next })
        withTimeout(5_000) { Starting.ended("x") }
        assertFalse(next.closed)
    }

    @Test fun theTileNamesTheConnectedNetworks() {
        val vpn = Vpn(Phase.CONNECTED, networks = listOf(Screen(Phase.CONNECTED), Screen(Phase.CONNECTED, id = "2")))
        val networks = networkScreens(vpn, listOf(studio, home))
        assertEquals("Studio, Home", tilePresentation(vpn, true, networks).subtitleText)
        // One removed network is no reason to keep the others off.
        val removed = Screen(Phase.ERROR, code = "node_removed")
        assertEquals(TileAction.START, tileClickAction(Vpn(Phase.ERROR), listOf(removed, Screen(id = "2")), true, true))
        assertEquals(TileAction.OPEN_APP, tileClickAction(Vpn(Phase.ERROR), listOf(removed), true, true))
    }

    @Test fun theInterfaceHasAnIpv6AddressInEveryNetwork() {
        val plan = vpnPlan(
            addressV4 = "100.127.0.1",
            routesV4 = listOf("100.127.0.0/16", "10.20.0.0/24"),
            overlaysV6 = listOf("fd88::1" to "fd88::/48", "fd99::1" to "fd99::/48"),
            exiting = false,
        )
        assertEquals(listOf(Cidr("100.127.0.1", 32), Cidr("fd88::1", 128), Cidr("fd99::1", 128)), plan.addresses)
        assertEquals(
            listOf(Cidr("100.127.0.0", 16), Cidr("10.20.0.0", 24), Cidr("fd88::", 48), Cidr("fd99::", 48)),
            plan.routes,
        )
    }

    @Test fun theInterfaceKeepsTheIpv6RouteOfANetworkThatIsAway() {
        val plan = vpnPlan("100.127.0.1", listOf("100.127.0.0/16"), listOf(null to "fd88::/48"), exiting = false)
        assertEquals(listOf(Cidr("100.127.0.1", 32)), plan.addresses)
        assertEquals(listOf(Cidr("100.127.0.0", 16), Cidr("fd88::", 48)), plan.routes)
    }

    @Test fun theInterfaceHoldsBackTrafficWithoutAnyNetwork() {
        val plan = vpnPlan("100.127.0.1", listOf("100.127.0.0/16"), emptyList(), exiting = true)
        assertEquals(listOf(Cidr("100.127.0.1", 32)), plan.addresses)
        assertEquals(listOf(Cidr("100.127.0.0", 16)) + internetRoutes.map { (ip, bits) -> Cidr(ip, bits) }, plan.routes)
        assertFalse(plan.allowIpv6)
    }

    @Test fun aKeyOfAJoinedNetworkIsRecognized() {
        assertTrue(alreadyJoined(listOf(studio, home), "Home-7."))
        assertFalse(alreadyJoined(listOf(studio, home), "home-8"))
        assertFalse(alreadyJoined(listOf(studio, home), null))
        assertFalse(alreadyJoined(listOf(studio.copy(suffix = null)), ""))
    }

    @Test fun aFailedFurtherJoinDoesNotSoundLikeTheVpnFailed() {
        assertEquals(R.string.join_failed, joinFailure("timeout"))
        assertEquals(R.string.key_dead, joinFailure("join_secret_expired"))
        assertEquals(R.string.already_joined, joinFailure(ALREADY_JOINED))
    }
}

private class MemoryPrefs : SharedPreferences {
    private val values = ConcurrentHashMap<String, Any>()

    override fun getAll(): Map<String, *> = values.toMap()
    override fun getString(key: String, default: String?) = values[key] as String? ?: default
    override fun getStringSet(key: String, default: Set<String>?): Set<String>? = error("unused")
    override fun getInt(key: String, default: Int) = values[key] as Int? ?: default
    override fun getLong(key: String, default: Long) = values[key] as Long? ?: default
    override fun getFloat(key: String, default: Float) = values[key] as Float? ?: default
    override fun getBoolean(key: String, default: Boolean) = values[key] as Boolean? ?: default
    override fun contains(key: String) = values.containsKey(key)
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    override fun edit() = object : SharedPreferences.Editor {
        private val changes = mutableListOf<() -> Unit>()
        private fun set(key: String, value: Any?) = apply {
            changes += { if (value == null) values.remove(key) else values[key] = value }
        }
        override fun putString(key: String, value: String?) = set(key, value)
        override fun putStringSet(key: String, value: Set<String>?) = error("unused")
        override fun putInt(key: String, value: Int) = set(key, value)
        override fun putLong(key: String, value: Long) = set(key, value)
        override fun putFloat(key: String, value: Float) = set(key, value)
        override fun putBoolean(key: String, value: Boolean) = set(key, value)
        override fun remove(key: String) = set(key, null)
        override fun clear() = apply { changes += { values.clear() } }
        override fun commit(): Boolean { changes.forEach { it() }; return true }
        override fun apply() { commit() }
    }
}
