package dev.latchet.app

import android.content.SharedPreferences
import dev.latchet.Network
import dev.latchet.NodeStats
import dev.latchet.Peer
import dev.latchet.PeerStatus
import dev.latchet.Status
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class TunnelPublishSaveTest {

    @Test fun publishReadsBinderFlagsAndPrefsOutsideLockAndEnqueuesUnderLock() {
        val lock = Any()
        val prefs = CountingPrefs()
        val initialChoice = ExitChoice(FIRST_NETWORK, ExitSelection.Pinned("aa", "gw-old"))
        writeExitChoice(prefs, initialChoice)
        prefs.resetCounts()

        var established = true
        var alwaysOnSession = false
        var lockdownSession = false
        var alwaysOnQueries = 0
        var lockdownQueries = 0
        var flagsUpdatedUnderLock = false
        var snapshotUnderLock = false
        var enqueuedUnderLock = false
        val mainTasks = mutableListOf<() -> Unit>()
        var notifiedChoice: ExitChoice? = null

        val renamedPeer = PeerStatus(Peer(name = "gw-new", key = "aa", ip6 = "", tags = emptyList()), true, null, null)
        val screen = Screen(Phase.CONNECTED, id = FIRST_NETWORK, peers = listOf(renamedPeer), exits = listOf("gw-new"))

        publishGroupState(
            lock = lock,
            isEstablished = { established },
            readAlwaysOn = {
                assertFalse("isAlwaysOn must not run while holding Group.lock", Thread.holdsLock(lock))
                alwaysOnQueries++
                true
            },
            readLockdown = {
                assertFalse("isLockdownEnabled must not run while holding Group.lock", Thread.holdsLock(lock))
                lockdownQueries++
                true
            },
            readChoice = {
                assertFalse("readExitChoice must not run while holding Group.lock", Thread.holdsLock(lock))
                readExitChoice(prefs)
            },
            updateSessionFlags = { alwaysOn, lockdown ->
                assertTrue("session flags must be written under Group.lock", Thread.holdsLock(lock))
                flagsUpdatedUnderLock = true
                alwaysOnSession = alwaysOn
                lockdownSession = lockdown
            },
            snapshotVpn = { choice ->
                assertTrue("VPN snapshot must be built under Group.lock", Thread.holdsLock(lock))
                snapshotUnderLock = true
                assertEquals(initialChoice, choice)
                Vpn(Phase.CONNECTED, networks = listOf(screen), alwaysOn = alwaysOnSession, lockdown = lockdownSession)
            },
            enqueueMain = { task ->
                assertTrue("mainExecutor.execute must be enqueued under Group.lock", Thread.holdsLock(lock))
                enqueuedUnderLock = true
                mainTasks += task
            },
            onMain = { vpn, choice ->
                assertFalse("mainExecutor callback must not hold Group.lock", Thread.holdsLock(lock))
                val updatedChoice = refreshPinnedExitName(prefs, vpn, choice)
                notifiedChoice = updatedChoice
            },
        )

        assertEquals(1, alwaysOnQueries)
        assertEquals(1, lockdownQueries)
        assertTrue(flagsUpdatedUnderLock)
        assertTrue(snapshotUnderLock)
        assertTrue(enqueuedUnderLock)
        assertTrue(alwaysOnSession)
        assertTrue(lockdownSession)
        assertEquals(1, prefs.allCalls.get())

        // Execute main-thread callback and verify zero extra prefs.all calls.
        assertEquals(1, mainTasks.size)
        mainTasks.single().invoke()

        assertEquals(
            ExitChoice(FIRST_NETWORK, ExitSelection.Pinned("aa", "gw-new")),
            notifiedChoice,
        )
        assertEquals("gw-new", prefs.getString(PREF_EXIT_NAME, null))
        assertEquals(1, prefs.allCalls.get())
    }

    @Test fun publishSkipsBinderQueriesWhenNotEstablishedAndGuardsRaceBeforeLock() {
        val lock = Any()
        val prefs = CountingPrefs()
        var established = false
        var alwaysOnQueries = 0
        var lockdownQueries = 0
        var sessionUpdates = 0

        publishGroupState(
            lock = lock,
            isEstablished = { established },
            readAlwaysOn = { alwaysOnQueries++; true },
            readLockdown = { lockdownQueries++; true },
            readChoice = { readExitChoice(prefs) },
            updateSessionFlags = { _, _ -> sessionUpdates++ },
            snapshotVpn = { Vpn(Phase.CONNECTING) },
            enqueueMain = { it() },
            onMain = { _, _ -> },
        )

        assertEquals(0, alwaysOnQueries)
        assertEquals(0, lockdownQueries)
        assertEquals(0, sessionUpdates)

        // If established transitions from true to false between sampling and acquiring lock, do not write flags.
        established = true
        publishGroupState(
            lock = lock,
            isEstablished = { established },
            readAlwaysOn = {
                alwaysOnQueries++
                true
            },
            readLockdown = {
                lockdownQueries++
                established = false
                true
            },
            readChoice = { readExitChoice(prefs) },
            updateSessionFlags = { _, _ -> sessionUpdates++ },
            snapshotVpn = { Vpn(Phase.CONNECTING) },
            enqueueMain = { it() },
            onMain = { _, _ -> },
        )

        assertEquals(1, alwaysOnQueries)
        assertEquals(1, lockdownQueries)
        assertEquals(0, sessionUpdates)
    }

    @Test fun refreshPinnedExitNameReusesChoiceWhenUnchangedAndUpdatesWithoutReadingAllPrefs() {
        val prefs = CountingPrefs()
        val gateway = PeerStatus(Peer(name = "gw-alpha", key = "aa", ip6 = "", tags = emptyList()), true, null, null)
        val screen = Screen(Phase.CONNECTED, id = FIRST_NETWORK, peers = listOf(gateway), exits = listOf("gw-alpha"))
        val vpn = Vpn(Phase.CONNECTED, networks = listOf(screen))

        // Unchanged pinned name returns the exact same ExitChoice with zero prefs reads or writes.
        val unchanged = ExitChoice(FIRST_NETWORK, ExitSelection.Pinned("aa", "gw-alpha"))
        val unchangedResult = refreshPinnedExitName(prefs, vpn, unchanged)
        assertSame(unchanged, unchangedResult)
        assertEquals(0, prefs.allCalls.get())
        assertEquals(0, prefs.editCalls.get())

        // Non-pinned selection returns the exact same ExitChoice with zero prefs reads or writes.
        val autoChoice = ExitChoice(FIRST_NETWORK, ExitSelection.Auto)
        assertSame(autoChoice, refreshPinnedExitName(prefs, vpn, autoChoice))
        assertEquals(0, prefs.allCalls.get())
        assertEquals(0, prefs.editCalls.get())

        // Changed pinned name writes PREF_EXIT_NAME and returns updated ExitChoice without calling prefs.all.
        val stale = ExitChoice(FIRST_NETWORK, ExitSelection.Pinned("aa", "gw-old"))
        val updated = refreshPinnedExitName(prefs, vpn, stale)
        assertEquals(ExitChoice(FIRST_NETWORK, ExitSelection.Pinned("aa", "gw-alpha")), updated)
        assertEquals("gw-alpha", prefs.getString(PREF_EXIT_NAME, null))
        assertEquals(0, prefs.allCalls.get())
        assertEquals(1, prefs.editCalls.get())
    }

    @Test fun saveMemberMetadataPerformsZeroPrefsLookupsAcrossEightActiveNetworksOnUnchangedTicks() {
        val prefs = CountingPrefs()
        val ids = listOf(FIRST_NETWORK) + (2..MAX_NETWORKS).map(Int::toString)
        val initialNetworks = ids.mapIndexed { idx, id ->
            SavedNetwork(id, "pixel-$idx", "Network $idx", "net-$idx.internal")
        }
        initialNetworks.forEach { saveNetwork(prefs, it) }

        // Simulate Group initialization caching SavedNetwork per Member.
        val cached = savedNetworks(prefs).associateBy { it.id }.toMutableMap()
        assertEquals(MAX_NETWORKS, cached.size)
        prefs.resetCounts()

        // Simulate 5 steady-state 3-second poll ticks across all K = 8 networks with unchanged metadata.
        repeat(5) {
            for (saved in initialNetworks) {
                val status = statusFor(saved.name, saved.displayName, saved.suffix)
                val before = cached[saved.id]
                val now = saveMemberMetadata(prefs, saved.id, before, pendingNetwork = null, status = status)
                if (now != before) cached[saved.id] = now
            }
        }

        // Regression check: zero savedNetworks(prefs) reads (vs 8 * (1 + 24) = 200 per tick before fix).
        assertEquals(0, prefs.getStringCalls.get())
        assertEquals(0, prefs.allCalls.get())
        assertEquals(0, prefs.editCalls.get())

        // When one network's display name changes, only that save writes to prefs; subsequent ticks do 0 lookups.
        val renamed = initialNetworks[3].copy(displayName = "Renamed 3")
        val changedStatus = statusFor(renamed.name, renamed.displayName, renamed.suffix)
        val beforeChange = cached[renamed.id]
        val afterChange = saveMemberMetadata(prefs, renamed.id, beforeChange, pendingNetwork = null, status = changedStatus)
        assertEquals(renamed, afterChange)
        cached[renamed.id] = afterChange
        assertEquals(1, prefs.editCalls.get())
        assertEquals(renamed, savedNetworks(prefs).first { it.id == renamed.id })

        prefs.resetCounts()
        val repeatAfterChange = saveMemberMetadata(prefs, renamed.id, cached[renamed.id], pendingNetwork = null, status = changedStatus)
        assertEquals(renamed, repeatAfterChange)
        assertEquals(0, prefs.getStringCalls.get())
        assertEquals(0, prefs.editCalls.get())
    }

    @Test fun saveMemberMetadataPersistsPendingJoinOnceAndPreservesBrowserApprovalLabel() {
        val prefs = CountingPrefs()
        var cached: SavedNetwork? = null

        // Newly joined PendingJoin member starts with saved = null and falls back to pendingNetwork when server has no name.
        val firstStatus = statusFor(name = "pixel-9", displayName = null, suffix = "lab.internal")
        val saved = saveMemberMetadata(prefs, FIRST_NETWORK, cached, pendingNetwork = "Lab", status = firstStatus)
        assertEquals(SavedNetwork(FIRST_NETWORK, "pixel-9", "Lab", "lab.internal"), saved)
        cached = saved
        assertEquals(1, prefs.editCalls.get())
        assertEquals(listOf(saved), savedNetworks(prefs))

        // Subsequent unchanged tick does zero preference reads or writes.
        prefs.resetCounts()
        val next = saveMemberMetadata(prefs, FIRST_NETWORK, cached, pendingNetwork = "Lab", status = firstStatus)
        assertEquals(saved, next)
        assertEquals(0, prefs.getStringCalls.get())
        assertEquals(0, prefs.allCalls.get())
        assertEquals(0, prefs.editCalls.get())
    }

    private fun statusFor(name: String, displayName: String?, suffix: String?): Status = Status(
        state = "registered",
        nodeId = "node-key",
        name = name,
        ip6 = "fd88::1",
        network = suffix?.let { Network(id = "net-id", suffix = it, name = displayName) },
        mapVersion = 1L,
        peers = emptyList(),
        stats = NodeStats(0L, 0L, 0L, 0L, 0L),
        attempt = 0L,
        delayMs = 0L,
        code = null,
    )
}

private class CountingPrefs : SharedPreferences {
    private val values = ConcurrentHashMap<String, Any>()
    val allCalls = AtomicInteger()
    val getStringCalls = AtomicInteger()
    val editCalls = AtomicInteger()

    fun resetCounts() {
        allCalls.set(0)
        getStringCalls.set(0)
        editCalls.set(0)
    }

    override fun getAll(): Map<String, *> {
        allCalls.incrementAndGet()
        return values.toMap()
    }

    override fun getString(key: String, default: String?): String? {
        getStringCalls.incrementAndGet()
        return values[key] as String? ?: default
    }

    override fun getStringSet(key: String, default: Set<String>?): Set<String>? = error("unused")
    override fun getInt(key: String, default: Int) = values[key] as Int? ?: default
    override fun getLong(key: String, default: Long) = values[key] as Long? ?: default
    override fun getFloat(key: String, default: Float) = values[key] as Float? ?: default
    override fun getBoolean(key: String, default: Boolean) = values[key] as Boolean? ?: default
    override fun contains(key: String) = values.containsKey(key)
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    override fun edit(): SharedPreferences.Editor {
        editCalls.incrementAndGet()
        return object : SharedPreferences.Editor {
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
}
