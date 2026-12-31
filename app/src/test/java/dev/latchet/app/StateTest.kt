package dev.latchet.app

import android.view.Surface
import dev.latchet.NativeEvent
import dev.latchet.Peer
import dev.latchet.PeerService
import dev.latchet.PeerStatus
import dev.latchet.PowerMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64

class StateTest {
    @Test fun modelBecomesADnsLabel() {
        assertEquals("pixel-9-pro", deviceName(" Pixel 9 (Pro) "))
        assertEquals("android", deviceName("手机"))
        assertEquals("a".repeat(62), deviceName("a".repeat(62) + " Pro"))
    }

    @Test fun reconnectKeepsTheSwitchOnUntilTheNodeStops() {
        assertFalse(Screen().active)
        assertEquals(Phase.CONNECTED, phase("registered"))
        val retry = Screen(phase("reconnecting"))
        assertEquals(Phase.CONNECTING, retry.phase)
        assertTrue(retry.active)
        assertFalse(Screen(phase("failed")).active)
        assertFalse(Screen(phase("stopped")).active)
    }

    @Test fun aNetworkWithoutAPanelNameIsCalledByItsSuffix() {
        assertEquals("Studio", Screen(network = "Studio", suffix = "studio-2").label)
        assertEquals("studio-2", Screen(suffix = "studio-2").label)
        assertEquals("", Screen().label)
        // What was saved fills in while the network is not running.
        fun label(name: String?, suffix: String?) =
            networkScreens(Vpn(), listOf(SavedNetwork(FIRST_NETWORK, "pixel-9", name, suffix))).single().label
        assertEquals("Studio", label("Studio", "studio-2"))
        assertEquals("studio-2", label(null, "studio-2"))
    }

    @Test fun aDeviceHasADnsNameOnlyInItsOwnNetwork() {
        assertEquals("build-box.home-net", peerDnsName("build-box", "home-net"))
        assertNull(peerDnsName("", "home-net"))
        assertNull(peerDnsName("build-box", ""))
        assertNull(peerDnsName("build-box", "home-net", shared = true))
    }

    @Test fun peerCopyTargetPrefersDnsNameAndFallsBackToIpv6() {
        fun peer(name: String, ip6: String, shared: Boolean = false) =
            PeerStatus(Peer(name = name, key = "k-$name", ip6 = ip6, tags = emptyList(), shared = shared), true, null, null)

        assertEquals(
            PeerCopyTarget("build-box.home-net", isDnsName = true),
            peerCopyTarget(peer("build-box", "fd7a:115c:a1e0::2"), "home-net"),
        )
        assertEquals(
            PeerCopyTarget("fd7a:115c:a1e0::2", isDnsName = false),
            peerCopyTarget(peer("shared-db", "fd7a:115c:a1e0::2", shared = true), "home-net"),
        )
        assertEquals(
            PeerCopyTarget("fd7a:115c:a1e0::2", isDnsName = false),
            peerCopyTarget(peer("build-box", "fd7a:115c:a1e0::2"), ""),
        )
        assertEquals(
            PeerCopyTarget("fd7a:115c:a1e0::2", isDnsName = false),
            peerCopyTarget(peer("", "fd7a:115c:a1e0::2"), "home-net"),
        )
        assertNull(peerCopyTarget(peer("shared-db", "", shared = true), "home-net"))
        assertNull(peerCopyTarget(peer("build-box", "   "), ""))
        assertNull(peerCopyTarget(peer("", ""), "home-net"))
    }

    @Test fun peerServiceFormattingHandlesDnsIpv6AndProtocols() {
        val ssh = PeerService(proto = "tcp", port = 22, available = true)
        val mdns = PeerService(proto = "udp", port = 5353, available = null)
        assertEquals("tcp:22", peerServiceLabel(ssh))
        assertEquals("udp:5353", peerServiceLabel(mdns))
        assertTrue(isTcpService(ssh))
        assertFalse(isTcpService(mdns))
        assertEquals("build-box.home-net:22", peerServiceEndpoint("build-box.home-net", "fd7a:115c:a1e0::2", 22))
        assertEquals("[fd7a:115c:a1e0::2]:22", peerServiceEndpoint(null, "fd7a:115c:a1e0::2", 22))
        assertEquals("[fd7a:115c:a1e0::2]:5353", peerServiceEndpoint("", "fd7a:115c:a1e0::2", 5353))
        assertNull(peerServiceEndpoint(null, "", 22))
    }

    @Test fun onlyHostedKeysAreLookedUpAndOnlyByHash() {
        val secret = "Yk3pQ7rT1mZ9xW2vB4nC6dE8fG0hJ5kL7mN1oP3qR5s"
        fun key(server: String) = "latchet1." + Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"u":"$server","k":"${"9f".repeat(32)}","s":"$secret"}""".toByteArray())
        // org.json is only a stub on the JVM.
        fun read(json: String) = Regex("""^\{"u":"([^"]*)".*"s":"([^"]*)"\}$""").find(json)?.destructured
            ?.let { (u, s) -> u to s }
        fun parse(text: String) = keyTarget(text, ::read)
        assertEquals(KeyTarget("latchet.dev", "0ff2347dde6e2845cc6af8746ae87fc6a69fcd1607224d5e7a1dec9b190574ae"),
            parse(" " + key("control.latchet.dev:7300") + "\n"))
        assertEquals(KeyTarget("control.example.net:7300"), parse(key("control.example.net:7300")))
        assertEquals(KeyTarget("join.example.com"),
            parse("latchet1_aebagbafaydqqcikbmga2dqpca.lropxugvofkmpwcqqufmu5pmde.join.example.com"))
        assertNull(parse("latchet1."))
        assertNull(parse("latchet1.!!"))
        assertNull(parse(key("control.latchet.dev:7300").dropLast(9)))
    }

    @Test fun oversizedDnsReplyInvitesTcpRetryWithOriginalQuestion() {
        val query = byteArrayOf(12, 34, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 2, 0, 1)
        val reply = udpAnswer(query, ByteArray(1600))
        assertArrayEquals(query.copyOfRange(0, 2), reply.copyOfRange(0, 2))
        assertEquals(0x82, reply[2].toInt() and 0x82)
        assertArrayEquals(query.copyOfRange(4, query.size), reply.copyOfRange(4, reply.size))
    }

    @Test fun privateTargetsCannotWidenToAnInternetRoute() {
        fun allows(a: Int, b: Int, bits: Int) = privateRoute(byteArrayOf(a.toByte(), b.toByte(), 0, 0), bits)
        assertTrue(allows(172, 16, 12))
        assertTrue(allows(192, 168, 24))
        assertFalse(allows(172, 16, 11))
        assertFalse(allows(0, 0, 0))
        assertFalse(allows(8, 8, 32))
    }

    @Test fun fullTunnelCoversTheInternetAndLeavesTheLocalNetworkAlone() {
        fun number(ip: String) = ip.split('.').fold(0L) { sum, part -> sum * 256 + part.toLong() }
        fun covered(ip: String) = internetRoutes.count { (net, bits) -> number(ip) shr (32 - bits) == number(net) shr (32 - bits) }
        for (ip in listOf("1.1.1.1", "8.8.8.8", "9.255.255.255", "11.0.0.0", "100.63.255.255", "100.128.0.0",
            "172.15.255.255", "172.32.0.0", "192.167.255.255", "192.169.0.0", "198.19.0.1", "223.255.255.255")) assertEquals(ip, 1, covered(ip))
        for (ip in listOf("0.0.0.0", "10.1.2.3", "100.64.0.1", "127.0.0.1", "169.254.1.1", "172.16.0.1", "172.31.255.255",
            "192.168.1.1", "224.0.0.251", "255.255.255.255")) assertEquals(ip, 0, covered(ip))
    }

    @Test fun withdrawnRoutesComputesRemovedSubnetsNarrowedPrefixesIpv6AndExitDisablement() {
        fun covers(cidrs: List<String>, ip: String): Boolean {
            val target = java.net.InetAddress.getByName(ip).address
            val targetInt = java.math.BigInteger(1, target)
            return cidrs.any { entry ->
                val (net, bitsText) = entry.split('/')
                val bytes = java.net.InetAddress.getByName(net).address
                if (bytes.size != target.size) return@any false
                val bits = bitsText.toInt()
                val shift = bytes.size * 8 - bits
                java.math.BigInteger(1, bytes).shiftRight(shift) == targetInt.shiftRight(shift)
            }
        }

        // 1. Removed subnet is withdrawn; unchanged local block is not.
        val beforeRemoved = vpnPlan("100.64.0.1", listOf("100.64.0.0/16", "10.20.0.0/16"), emptyList(), exiting = false)
        val afterRemoved = vpnPlan("100.64.0.1", listOf("100.64.0.0/16"), emptyList(), exiting = false)
        val removed = withdrawnRoutes(beforeRemoved, afterRemoved)
        assertEquals(listOf("10.20.0.0/16"), removed)

        // 2. Narrowed prefix resets only the dropped portion and keeps the retained sub-prefix open.
        val beforeNarrow = vpnPlan("100.64.0.1", listOf("100.64.0.0/16", "10.20.0.0/16"), emptyList(), exiting = false)
        val afterNarrow = vpnPlan("100.64.0.1", listOf("100.64.0.0/16", "10.20.1.0/24"), emptyList(), exiting = false)
        val narrowed = withdrawnRoutes(beforeNarrow, afterNarrow)
        assertTrue(covers(narrowed, "10.20.0.5"))
        assertTrue(covers(narrowed, "10.20.2.5"))
        assertTrue(covers(narrowed, "10.20.255.254"))
        assertFalse(covers(narrowed, "10.20.1.5"))
        assertFalse(covers(narrowed, "100.64.0.2"))

        // 3. Widened prefix withdraws nothing.
        assertEquals(emptyList<String>(), withdrawnRoutes(afterNarrow, beforeNarrow))

        // 4. IPv6 overlay withdrawal (network removal and exit enablement).
        val withIpv6 = vpnPlan(
            "100.64.0.1",
            listOf("100.64.0.0/16"),
            listOf("fd12:3456:789a::1" to "fd12:3456:789a::/48", "fd98:7654:3210::1" to "fd98:7654:3210::/48"),
            exiting = false,
        )
        val oneIpv6Removed = vpnPlan(
            "100.64.0.1",
            listOf("100.64.0.0/16"),
            listOf("fd12:3456:789a::1" to "fd12:3456:789a::/48"),
            exiting = false,
        )
        val withdrawnOneV6 = withdrawnRoutes(withIpv6, oneIpv6Removed)
        assertTrue(covers(withdrawnOneV6, "fd98:7654:3210::9"))
        assertFalse(covers(withdrawnOneV6, "fd12:3456:789a::9"))

        val exitEnabled = vpnPlan(
            "100.64.0.1",
            listOf("100.64.0.0/16"),
            listOf("fd12:3456:789a::1" to "fd12:3456:789a::/48", "fd98:7654:3210::1" to "fd98:7654:3210::/48"),
            exiting = true,
        )
        val withdrawnOnExitEnable = withdrawnRoutes(withIpv6, exitEnabled)
        assertTrue(covers(withdrawnOnExitEnable, "fd12:3456:789a::9"))
        assertTrue(covers(withdrawnOnExitEnable, "fd98:7654:3210::9"))
        assertFalse(covers(withdrawnOnExitEnable, "100.64.0.2"))

        // 5. Exit node disablement withdraws all public internet routes while preserving local block and private subnets.
        val withExitAndPrivate = vpnPlan("100.64.0.1", listOf("100.64.0.0/16", "10.20.0.0/16"), emptyList(), exiting = true)
        val exitDisabled = vpnPlan("100.64.0.1", listOf("100.64.0.0/16", "10.20.0.0/16"), emptyList(), exiting = false)
        val withdrawnOnExitDisable = withdrawnRoutes(withExitAndPrivate, exitDisabled)
        assertTrue(covers(withdrawnOnExitDisable, "1.1.1.1"))
        assertTrue(covers(withdrawnOnExitDisable, "8.8.8.8"))
        assertTrue(covers(withdrawnOnExitDisable, "93.184.216.34"))
        assertFalse(covers(withdrawnOnExitDisable, "100.64.0.2"))
        assertFalse(covers(withdrawnOnExitDisable, "10.20.1.5"))

        // 6. Unchanged plan withdraws nothing.
        assertEquals(emptyList<String>(), withdrawnRoutes(withExitAndPrivate, withExitAndPrivate))
    }

    @Test fun exitSwitchSaysWhereTrafficGoes() {
        fun peer(name: String, online: Boolean) = PeerStatus(Peer(name = name, key = name, ip6 = "", tags = emptyList()), online, null, null)
        val screen = Screen(Phase.CONNECTED, exits = listOf("gw1", "gw2"), exiting = true)
        val up = screen.copy(peers = listOf(peer("gw1", false), peer("gw2", true)))
        assertEquals(ExitState.Through("gw2"), exitState(up, ExitSelection.Auto))
        assertEquals(ExitState.Offered("gw2"), exitState(up.copy(exiting = false), ExitSelection.None))
        assertEquals(ExitState.Waiting, exitState(up.copy(exiting = false), ExitSelection.Auto))
        assertEquals(ExitState.Unreachable("gw1"), exitState(screen, ExitSelection.Auto))
        assertEquals(ExitState.Missing, exitState(Screen(Phase.CONNECTED), ExitSelection.Auto))
        assertEquals(ExitState.Missing, exitState(Screen(Phase.CONNECTED, exiting = true), ExitSelection.Auto))
        assertEquals(ExitState.Waiting, exitState(Screen(), ExitSelection.Auto))
        assertNull(exitState(Screen(Phase.CONNECTED), ExitSelection.None))
    }

    @Test fun notificationReflectsLiveConnectionAndExitState() {
        fun peer(name: String, online: Boolean) = PeerStatus(Peer(name = name, key = name, ip6 = "", tags = emptyList()), online, null, null)
        val through = Screen(Phase.CONNECTED, exits = listOf("gw1"), exiting = true, peers = listOf(peer("gw1", true)))
        val unreachable = through.copy(peers = listOf(peer("gw1", false)))
        val missing = Screen(Phase.CONNECTED, exits = emptyList(), exiting = true)
        val lostReconnecting = Screen(
            Phase.CONNECTING,
            code = "server_unreachable",
            exits = emptyList(),
            exiting = true,
            lost = true,
        )

        assertEquals(
            NotificationState(R.string.connecting),
            notificationState(Screen(Phase.CONNECTING), ExitSelection.None),
        )
        assertEquals(
            NotificationState(R.string.connecting),
            notificationState(Screen(Phase.CONNECTING, exits = emptyList(), exiting = true), ExitSelection.Auto),
        )
        assertEquals(
            NotificationState(R.string.reconnecting),
            notificationState(Screen(Phase.CONNECTING, code = "server_unreachable"), ExitSelection.None),
        )
        // When the network carrying the exit fails, phase is CONNECTING, yet traffic is blocked.
        assertEquals(
            NotificationState(R.string.notify_exit_blocked, showDisableExit = true),
            notificationState(lostReconnecting, ExitSelection.Auto),
        )
        assertEquals(
            NotificationState(R.string.notify_exit_blocked, showDisableExit = false),
            notificationState(lostReconnecting, ExitSelection.Auto, sdkInt = 30),
        )
        assertEquals(
            NotificationState(R.string.stopping),
            notificationState(Screen(Phase.STOPPING), ExitSelection.None),
        )
        assertEquals(
            NotificationState(R.string.stopping),
            notificationState(lostReconnecting.copy(phase = Phase.STOPPING), ExitSelection.Auto),
        )
        assertEquals(
            NotificationState(R.string.notify),
            notificationState(Screen(Phase.CONNECTED), ExitSelection.None),
        )
        assertEquals(
            NotificationState(R.string.notify_exit_on),
            notificationState(through, ExitSelection.Auto),
        )
        assertEquals(
            NotificationState(R.string.notify_exit_blocked, showDisableExit = true),
            notificationState(missing, ExitSelection.Auto),
        )
        assertEquals(
            NotificationState(R.string.notify_exit_blocked, showDisableExit = true),
            notificationState(unreachable, ExitSelection.Auto),
        )
        // Exit recovery returns to the active exit notification without the blocked-exit action or node name.
        assertEquals(
            NotificationState(R.string.notify_exit_on),
            notificationState(through, ExitSelection.Auto),
        )
        // Turning the exit switch off returns to the normal notification even while no exit exists.
        assertEquals(
            NotificationState(R.string.notify),
            notificationState(missing.copy(exiting = false), ExitSelection.None),
        )
        assertEquals(
            NotificationState(R.string.notify),
            notificationState(unreachable.copy(exiting = false), ExitSelection.None),
        )
    }

    @Test fun notificationHidesDisconnectWhenAlwaysOnAndHidesExitActionBelowApi31() {
        fun peer(name: String, online: Boolean) = PeerStatus(Peer(name = name, key = name, ip6 = "", tags = emptyList()), online, null, null)
        val through = Screen(Phase.CONNECTED, exits = listOf("gw1"), exiting = true, peers = listOf(peer("gw1", true)))
        val unreachable = through.copy(peers = listOf(peer("gw1", false)))

        // Always-on VPN hides Disconnect across all phases.
        assertEquals(
            NotificationState(R.string.connecting, showDisconnect = false),
            notificationState(Screen(Phase.CONNECTING), ExitSelection.None, alwaysOn = true, sdkInt = 34),
        )
        assertEquals(
            NotificationState(R.string.notify, showDisconnect = false),
            notificationState(Screen(Phase.CONNECTED), ExitSelection.None, alwaysOn = true, sdkInt = 34),
        )
        assertEquals(
            NotificationState(R.string.notify_exit_on, showDisconnect = false),
            notificationState(through, ExitSelection.Auto, alwaysOn = true, sdkInt = 34),
        )
        assertEquals(
            NotificationState(R.string.stopping, showDisconnect = false),
            notificationState(Screen(Phase.STOPPING), ExitSelection.None, alwaysOn = true, sdkInt = 34),
        )
        assertEquals(
            NotificationState(R.string.notify_exit_blocked, showDisconnect = false, showDisableExit = true),
            notificationState(unreachable, ExitSelection.Auto, alwaysOn = true, sdkInt = 34),
        )

        // Below API 31 (no setAuthenticationRequired), leave the exit action out even when blocked.
        assertEquals(
            NotificationState(R.string.notify_exit_blocked, showDisconnect = true, showDisableExit = false),
            notificationState(unreachable, ExitSelection.Auto, alwaysOn = false, sdkInt = 29),
        )
        assertEquals(
            NotificationState(R.string.notify_exit_blocked, showDisconnect = true, showDisableExit = false),
            notificationState(unreachable, ExitSelection.Auto, alwaysOn = false, sdkInt = 30),
        )
        assertEquals(
            NotificationState(R.string.notify_exit_blocked, showDisconnect = true, showDisableExit = true),
            notificationState(unreachable, ExitSelection.Auto, alwaysOn = false, sdkInt = 31),
        )
        assertEquals(
            NotificationState(R.string.notify_exit_blocked, showDisconnect = false, showDisableExit = false),
            notificationState(unreachable, ExitSelection.Auto, alwaysOn = true, sdkInt = 30),
        )
    }

    @Test fun notificationPermissionRequestedOnceAfterFirstConnectionOnAndroid13Plus() {
        assertTrue(shouldRequestNotificationPermission(sdkInt = 33, phase = Phase.CONNECTED, alreadyGranted = false, alreadyAsked = false))
        assertTrue(shouldRequestNotificationPermission(sdkInt = 34, phase = Phase.CONNECTED, alreadyGranted = false, alreadyAsked = false))

        // Not needed below Android 13.
        assertFalse(shouldRequestNotificationPermission(sdkInt = 32, phase = Phase.CONNECTED, alreadyGranted = false, alreadyAsked = false))
        assertFalse(shouldRequestNotificationPermission(sdkInt = 29, phase = Phase.CONNECTED, alreadyGranted = false, alreadyAsked = false))

        // Wait until the VPN actually connects.
        assertFalse(shouldRequestNotificationPermission(sdkInt = 34, phase = Phase.OFFLINE, alreadyGranted = false, alreadyAsked = false))
        assertFalse(shouldRequestNotificationPermission(sdkInt = 34, phase = Phase.CONNECTING, alreadyGranted = false, alreadyAsked = false))
        assertFalse(shouldRequestNotificationPermission(sdkInt = 34, phase = Phase.STOPPING, alreadyGranted = false, alreadyAsked = false))
        assertFalse(shouldRequestNotificationPermission(sdkInt = 34, phase = Phase.ERROR, alreadyGranted = false, alreadyAsked = false))

        // Do not prompt if already granted or already asked.
        assertFalse(shouldRequestNotificationPermission(sdkInt = 34, phase = Phase.CONNECTED, alreadyGranted = true, alreadyAsked = false))
        assertFalse(shouldRequestNotificationPermission(sdkInt = 34, phase = Phase.CONNECTED, alreadyGranted = false, alreadyAsked = true))
    }

    @Test fun powerModeIsForegroundOnlyWhenUiIsVisibleAndScreenIsOn() {
        assertEquals(PowerMode.FOREGROUND, powerMode(uiVisible = true, screenInteractive = true))
        assertEquals(PowerMode.BACKGROUND, powerMode(uiVisible = false, screenInteractive = true))
        assertEquals(PowerMode.BACKGROUND, powerMode(uiVisible = true, screenInteractive = false))
        assertEquals(PowerMode.BACKGROUND, powerMode(uiVisible = false, screenInteractive = false))
        for (ui in listOf(true, false)) {
            for (screen in listOf(true, false)) {
                assertNotEquals(PowerMode.SILENT, powerMode(ui, screen))
            }
        }
    }

    @Test fun pollingRunsOnlyWhenUiIsVisibleAndScreenIsOn() {
        assertEquals(FOREGROUND_POLL_MS, pollIntervalMs(uiVisible = true, screenInteractive = true))
        assertNull(pollIntervalMs(uiVisible = false, screenInteractive = true))
        assertNull(pollIntervalMs(uiVisible = true, screenInteractive = false))
        assertNull(pollIntervalMs(uiVisible = false, screenInteractive = false))
    }

    @Test fun nativeEventsFilterToStateChangingKinds() {
        for (kind in listOf("control", "netmap", "lagged")) {
            assertTrue(kind, shouldRefreshOnEvent(NativeEvent(kind = kind)))
        }
        for (kind in listOf("path", "connection", "udp_drop", "ingress", "shutdown_incomplete", "netmap_rejected", "future_kind")) {
            assertFalse(kind, shouldRefreshOnEvent(NativeEvent(kind = kind)))
        }
    }

    @Test fun monitorStatusSubscribesToNativeEventsBeforeFirstRefresh() = runBlocking {
        val uiVisible = MutableStateFlow(false)
        val screenInteractive = MutableStateFlow(true)
        val order = mutableListOf<String>()
        val events = Channel<NativeEvent>(Channel.UNLIMITED)
        val firstRefreshDone = CompletableDeferred<Unit>()
        val secondRefreshDone = CompletableDeferred<Unit>()
        val nativeEvents = flow {
            order += "subscribe"
            for (event in events) {
                emit(event)
            }
        }
        val job = launch {
            monitorStatus(
                uiVisible = uiVisible,
                screenInteractive = screenInteractive,
                nativeEvents = nativeEvents,
                refreshRequests = emptyFlow(),
                wait = { fail("background monitor must not schedule a poll timer") },
            ) {
                order += "refresh"
                when (order.count { it == "refresh" }) {
                    1 -> {
                        // A state change arriving while the first status read is in flight
                        // must be captured by the already-active subscription.
                        events.trySend(NativeEvent(kind = "netmap"))
                        firstRefreshDone.complete(Unit)
                    }
                    2 -> secondRefreshDone.complete(Unit)
                }
            }
        }
        withTimeout(5_000) {
            firstRefreshDone.await()
            secondRefreshDone.await()
        }
        job.cancel()
        assertEquals(listOf("subscribe", "refresh", "refresh"), order)
    }

    @Test fun backgroundMonitorDoesNotPollOnTimerWhenScreenIsOn() = runBlocking {
        val uiVisible = MutableStateFlow(false)
        val screenInteractive = MutableStateFlow(true)
        val refreshes = AtomicInteger(0)
        val firstRefresh = CompletableDeferred<Unit>()
        val job = launch {
            monitorStatus(
                uiVisible = uiVisible,
                screenInteractive = screenInteractive,
                nativeEvents = emptyFlow(),
                refreshRequests = emptyFlow(),
                wait = { fail("background monitor must not schedule a poll timer") },
            ) {
                if (refreshes.incrementAndGet() == 1) firstRefresh.complete(Unit)
            }
        }
        withTimeout(5_000) { firstRefresh.await() }
        yield()
        job.cancel()
        assertEquals(1, refreshes.get())
    }

    @Test fun backgroundMonitorRefreshesOnControlNetmapAndLaggedEventsOnly() = runBlocking {
        val uiVisible = MutableStateFlow(false)
        val screenInteractive = MutableStateFlow(true)
        val events = Channel<NativeEvent>(Channel.RENDEZVOUS)
        val refreshes = AtomicInteger(0)
        var gate = CompletableDeferred<Unit>()
        val job = launch {
            monitorStatus(
                uiVisible = uiVisible,
                screenInteractive = screenInteractive,
                nativeEvents = events.receiveAsFlow(),
                refreshRequests = emptyFlow(),
                wait = { fail("background monitor must not schedule a poll timer") },
            ) {
                refreshes.incrementAndGet()
                gate.complete(Unit)
            }
        }
        withTimeout(5_000) { gate.await() }
        assertEquals(1, refreshes.get())

        // Non-state-changing events are delivered synchronously via RENDEZVOUS and must not trigger refreshes.
        events.send(NativeEvent(kind = "path"))
        events.send(NativeEvent(kind = "connection"))
        events.send(NativeEvent(kind = "udp_drop"))
        yield()
        assertEquals(1, refreshes.get())

        for ((index, kind) in listOf("control", "netmap", "lagged").withIndex()) {
            gate = CompletableDeferred()
            events.send(NativeEvent(kind = kind))
            withTimeout(5_000) { gate.await() }
            assertEquals(index + 2, refreshes.get())
        }
        job.cancel()
    }

    @Test fun rapidBurstOfNativeEventsCoalescesIntoSingleFollowUpRefresh() = runBlocking {
        val uiVisible = MutableStateFlow(false)
        val screenInteractive = MutableStateFlow(true)
        val events = Channel<NativeEvent>(Channel.RENDEZVOUS)
        val refreshes = AtomicInteger(0)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondDone = CompletableDeferred<Unit>()
        val job = launch {
            monitorStatus(
                uiVisible = uiVisible,
                screenInteractive = screenInteractive,
                nativeEvents = events.receiveAsFlow(),
                refreshRequests = emptyFlow(),
                wait = { fail("background monitor must not schedule a poll timer") },
            ) {
                when (refreshes.incrementAndGet()) {
                    1 -> {
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                    }
                    2 -> secondDone.complete(Unit)
                }
            }
        }
        withTimeout(5_000) { firstStarted.await() }
        repeat(20) { i ->
            val kind = when (i % 3) {
                0 -> "netmap"
                1 -> "control"
                else -> "lagged"
            }
            events.send(NativeEvent(kind = kind))
        }
        events.close()
        yield()
        releaseFirst.complete(Unit)
        withTimeout(5_000) { secondDone.await() }
        yield()
        job.cancel()
        assertEquals(2, refreshes.get())
    }

    @Test fun foregroundResumeRefreshesImmediatelyAndPollsOnlyWhileVisible() = runBlocking {
        val uiVisible = MutableStateFlow(false)
        val screenInteractive = MutableStateFlow(true)
        val refreshes = AtomicInteger(0)
        val initialDone = CompletableDeferred<Unit>()
        val resumeDone = CompletableDeferred<Unit>()
        val pollTickDone = CompletableDeferred<Unit>()
        val pollWaits = Channel<Pair<Long, CompletableDeferred<Unit>>>(Channel.UNLIMITED)
        val secondWaitCancelled = CompletableDeferred<Unit>()
        var waitCount = 0
        val job = launch {
            monitorStatus(
                uiVisible = uiVisible,
                screenInteractive = screenInteractive,
                nativeEvents = emptyFlow(),
                refreshRequests = emptyFlow(),
                wait = { intervalMs ->
                    val release = CompletableDeferred<Unit>()
                    val index = ++waitCount
                    pollWaits.trySend(intervalMs to release)
                    try {
                        release.await()
                    } finally {
                        if (index == 2) secondWaitCancelled.complete(Unit)
                    }
                },
            ) {
                when (refreshes.incrementAndGet()) {
                    1 -> initialDone.complete(Unit)
                    2 -> resumeDone.complete(Unit)
                    3 -> pollTickDone.complete(Unit)
                }
            }
        }
        withTimeout(5_000) { initialDone.await() }
        yield()
        assertEquals(1, refreshes.get())
        assertNull(pollWaits.tryReceive().getOrNull())

        // Entering foreground triggers an immediate refresh before the first poll timer completes.
        uiVisible.value = true
        withTimeout(5_000) { resumeDone.await() }
        val (firstInterval, releaseFirstPoll) = withTimeout(5_000) { pollWaits.receive() }
        assertEquals(FOREGROUND_POLL_MS, firstInterval)

        // Completing the poll timer triggers the next refresh and arms the following poll wait.
        releaseFirstPoll.complete(Unit)
        withTimeout(5_000) { pollTickDone.await() }
        val (secondInterval, _) = withTimeout(5_000) { pollWaits.receive() }
        assertEquals(FOREGROUND_POLL_MS, secondInterval)

        // Returning to background cancels the active poll timer and stops further refreshes.
        uiVisible.value = false
        withTimeout(5_000) { secondWaitCancelled.await() }
        yield()
        assertEquals(3, refreshes.get())
        assertNull(pollWaits.tryReceive().getOrNull())
        job.cancel()
    }

    @Test fun explicitRefreshRequestWakesBackgroundMonitorImmediately() = runBlocking {
        val uiVisible = MutableStateFlow(false)
        val screenInteractive = MutableStateFlow(true)
        val refreshRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val refreshes = AtomicInteger(0)
        val initialDone = CompletableDeferred<Unit>()
        val tileRefreshDone = CompletableDeferred<Unit>()
        val job = launch {
            monitorStatus(
                uiVisible = uiVisible,
                screenInteractive = screenInteractive,
                nativeEvents = emptyFlow(),
                refreshRequests = refreshRequests,
                wait = { fail("background monitor must not schedule a poll timer") },
            ) {
                when (refreshes.incrementAndGet()) {
                    1 -> initialDone.complete(Unit)
                    2 -> tileRefreshDone.complete(Unit)
                }
            }
        }
        withTimeout(5_000) { initialDone.await() }
        assertTrue(refreshRequests.tryEmit(Unit))
        withTimeout(5_000) { tileRefreshDone.await() }
        job.cancel()
        assertEquals(2, refreshes.get())
    }

    @Test fun refreshRequestsFilteredByNetworkWakeOnlyTargetedMonitorAndNullWakesAll() = runBlocking {
        val uiVisible = MutableStateFlow(false)
        val screenInteractive = MutableStateFlow(true)
        val refreshRequests = MutableSharedFlow<String?>(
            extraBufferCapacity = MAX_NETWORKS,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
        val refreshesA = AtomicInteger(0)
        val refreshesB = AtomicInteger(0)
        val initialA = CompletableDeferred<Unit>()
        val initialB = CompletableDeferred<Unit>()
        val targetedA = CompletableDeferred<Unit>()
        val targetedB = CompletableDeferred<Unit>()
        val globalA = CompletableDeferred<Unit>()
        val globalB = CompletableDeferred<Unit>()

        val jobA = launch {
            monitorStatus(
                uiVisible = uiVisible,
                screenInteractive = screenInteractive,
                nativeEvents = emptyFlow(),
                refreshRequests = refreshRequests.forNetwork("net-1"),
                wait = { fail("background monitor must not schedule a poll timer") },
            ) {
                when (refreshesA.incrementAndGet()) {
                    1 -> initialA.complete(Unit)
                    2 -> targetedA.complete(Unit)
                    3 -> globalA.complete(Unit)
                }
            }
        }
        val jobB = launch {
            monitorStatus(
                uiVisible = uiVisible,
                screenInteractive = screenInteractive,
                nativeEvents = emptyFlow(),
                refreshRequests = refreshRequests.forNetwork("net-2"),
                wait = { fail("background monitor must not schedule a poll timer") },
            ) {
                when (refreshesB.incrementAndGet()) {
                    1 -> initialB.complete(Unit)
                    2 -> targetedB.complete(Unit)
                    3 -> globalB.complete(Unit)
                }
            }
        }

        try {
            withTimeout(5_000) {
                initialA.await()
                initialB.await()
            }

            assertTrue(refreshRequests.tryEmit("net-1"))
            withTimeout(5_000) { targetedA.await() }
            delay(50)
            assertEquals(2, refreshesA.get())
            assertEquals(1, refreshesB.get())

            assertTrue(refreshRequests.tryEmit("net-2"))
            withTimeout(5_000) { targetedB.await() }
            delay(50)
            assertEquals(2, refreshesA.get())
            assertEquals(2, refreshesB.get())

            assertTrue(refreshRequests.tryEmit(null))
            withTimeout(5_000) {
                globalA.await()
                globalB.await()
            }
            assertEquals(3, refreshesA.get())
            assertEquals(3, refreshesB.get())
        } finally {
            jobA.cancel()
            jobB.cancel()
        }
    }

    @Test fun cancellingMonitorClosesNativeEventSubscriptionCleanly() = runBlocking {
        val uiVisible = MutableStateFlow(false)
        val screenInteractive = MutableStateFlow(true)
        val subscribed = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        val nativeEvents = flow<NativeEvent> {
            subscribed.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                closed.complete(Unit)
            }
        }
        val job = launch {
            monitorStatus(
                uiVisible = uiVisible,
                screenInteractive = screenInteractive,
                nativeEvents = nativeEvents,
                refreshRequests = emptyFlow(),
            ) {}
        }
        withTimeout(5_000) { subscribed.await() }
        job.cancel()
        withTimeout(5_000) { closed.await() }
    }

    @Test fun briefBackgroundDipDoesNotSwitchOutOfForeground() = runBlocking {
        val raw = MutableStateFlow(PowerMode.FOREGROUND)
        val emitted = mutableListOf<PowerMode>()
        val collector = launch {
            raw.delayBackground(delayMs = 150L).collect { emitted += it }
        }
        delay(30)
        raw.value = PowerMode.BACKGROUND
        delay(40)
        raw.value = PowerMode.FOREGROUND
        delay(200)
        collector.cancel()
        assertEquals(listOf(PowerMode.FOREGROUND), emitted)
    }

    @Test fun sustainedBackgroundSwitchesAfterDelayAndReturnsImmediately() = runBlocking {
        val raw = MutableStateFlow(PowerMode.FOREGROUND)
        val emitted = mutableListOf<PowerMode>()
        val collector = launch {
            raw.delayBackground(delayMs = 100L).collect { emitted += it }
        }
        delay(30)
        assertEquals(listOf(PowerMode.FOREGROUND), emitted)
        raw.value = PowerMode.BACKGROUND
        delay(40)
        assertEquals(listOf(PowerMode.FOREGROUND), emitted)
        delay(120)
        assertEquals(listOf(PowerMode.FOREGROUND, PowerMode.BACKGROUND), emitted)
        raw.value = PowerMode.FOREGROUND
        delay(30)
        assertEquals(listOf(PowerMode.FOREGROUND, PowerMode.BACKGROUND, PowerMode.FOREGROUND), emitted)
        collector.cancel()
    }

    @Test fun reconnectCauseMatchesDiagnoseMapping() {
        assertNull(reconnectCause(null))
        assertEquals(R.string.server_unreachable, reconnectCause("timeout"))
        assertEquals(R.string.server_unreachable, reconnectCause("connection_refused"))
        assertEquals(R.string.removed, reconnectCause("node_removed"))
        assertEquals(R.string.expired, reconnectCause("node_expired"))
        assertEquals(R.string.key_dead, reconnectCause("join_secret_expired"))
        assertEquals(R.string.key_unreadable, reconnectCause("invalid_join_token"))
        assertEquals(R.string.full, reconnectCause("node_limit"))
        assertEquals(R.string.outdated, reconnectCause("version_unsupported"))
    }

    @Test fun inlineForgetAppearsOnlyForRemovedOrExpiredErrors() {
        assertTrue(requiresForget(Screen(phase = Phase.ERROR, code = "node_removed")))
        assertTrue(requiresForget(Screen(phase = Phase.ERROR, code = "node_expired")))
        // After a restart a removed node has no registration left.
        assertTrue(requiresForget(Screen(phase = Phase.ERROR, code = "join_secret_required")))
        assertFalse(requiresForget(Screen(phase = Phase.ERROR, code = "node_limit")))
        assertFalse(requiresForget(Screen(phase = Phase.ERROR, code = null)))
        assertFalse(requiresForget(Screen(phase = Phase.CONNECTING, code = "node_removed")))
        assertFalse(requiresForget(Screen(phase = Phase.OFFLINE, code = "node_expired")))
    }

    @Test fun disconnectAndForgetDeletesImmediatelyWhenAlreadyIdle() = runBlocking {
        for (phase in listOf(Phase.OFFLINE, Phase.ERROR)) {
            val screens = MutableStateFlow(Vpn(phase = phase))
            var stopped = 0
            var deleted = 0
            assertTrue(disconnectAndForget(screens, stop = { stopped++ }, delete = { deleted++; true }))
            assertEquals(0, stopped)
            assertEquals(1, deleted)
        }
    }

    @Test fun disconnectAndForgetWaitsForIdleBeforeDeletingWhenActive() = runBlocking {
        val screens = MutableStateFlow(Vpn(phase = Phase.CONNECTED))
        var stopped = 0
        var deleted = 0
        val job = launch {
            assertTrue(disconnectAndForget(screens, stop = {
                stopped++
                screens.value = screens.value.copy(phase = Phase.STOPPING)
            }, delete = {
                assertTrue(screens.value.idle)
                deleted++
                screens.value = Vpn()
                true
            }))
        }
        delay(30)
        assertEquals(1, stopped)
        assertEquals(0, deleted)
        screens.value = screens.value.copy(phase = Phase.OFFLINE)
        job.join()
        assertEquals(1, deleted)
        assertEquals(Vpn(), screens.value)
    }

    @Test fun disconnectAndForgetWaitsWithoutRestoppingWhenAlreadyStopping() = runBlocking {
        val screens = MutableStateFlow(Vpn(phase = Phase.STOPPING))
        var stopped = 0
        var deleted = 0
        val job = launch {
            assertFalse(disconnectAndForget(screens, stop = { stopped++ }, delete = { deleted++; false }))
        }
        delay(30)
        assertEquals(0, stopped)
        assertEquals(0, deleted)
        screens.value = screens.value.copy(phase = Phase.ERROR, code = "node_removed")
        job.join()
        assertEquals(0, stopped)
        assertEquals(1, deleted)
    }

    @Test fun openSettingsActionOnlyAppearsForCameraPermissionDenial() {
        assertTrue(showCameraSettings(R.string.camera))
        assertFalse(showCameraSettings(R.string.camera_unavailable))
        assertFalse(showCameraSettings(R.string.denied))
        assertFalse(showCameraSettings(null))
    }

    @Test fun tilePresentationCoversEveryPhase() {
        assertEquals(
            TilePresentation(TileStatus.INACTIVE, subtitleRes = R.string.tile_setup),
            tilePresentation(Screen(phase = Phase.OFFLINE), enrolled = false, savedName = null, savedSuffix = null),
        )
        assertEquals(
            TilePresentation(TileStatus.INACTIVE, subtitleRes = R.string.tile_offline),
            tilePresentation(Screen(phase = Phase.OFFLINE), enrolled = true, savedName = "Studio", savedSuffix = "studio-2"),
        )
        assertEquals(
            TilePresentation(TileStatus.ACTIVE, subtitleRes = R.string.tile_connecting),
            tilePresentation(Screen(phase = Phase.CONNECTING), enrolled = true, savedName = "Studio", savedSuffix = null),
        )
        assertEquals(
            TilePresentation(TileStatus.ACTIVE, subtitleText = "Studio"),
            tilePresentation(Screen(phase = Phase.CONNECTED, network = "Studio", suffix = "studio-2"), enrolled = true, savedName = null, savedSuffix = null),
        )
        assertEquals(
            TilePresentation(TileStatus.ACTIVE, subtitleText = "studio-2"),
            tilePresentation(Screen(phase = Phase.CONNECTED), enrolled = true, savedName = null, savedSuffix = "studio-2"),
        )
        assertEquals(
            TilePresentation(TileStatus.ACTIVE, subtitleRes = R.string.tile_connected),
            tilePresentation(Screen(phase = Phase.CONNECTED), enrolled = true, savedName = null, savedSuffix = null),
        )
        assertEquals(
            TilePresentation(TileStatus.INACTIVE, subtitleRes = R.string.tile_stopping),
            tilePresentation(Screen(phase = Phase.STOPPING), enrolled = true, savedName = "Studio", savedSuffix = null),
        )
        assertEquals(
            TilePresentation(TileStatus.INACTIVE, subtitleRes = R.string.tile_error),
            tilePresentation(Screen(phase = Phase.ERROR, code = "timeout"), enrolled = true, savedName = "Studio", savedSuffix = null),
        )
    }

    @Test fun tileClickActionRespectsPhaseEnrollmentAndConsent() {
        assertEquals(TileAction.STOP, tileClickAction(Screen(phase = Phase.CONNECTED), enrolled = true, vpnConsented = true))
        assertEquals(TileAction.STOP, tileClickAction(Screen(phase = Phase.CONNECTING), enrolled = true, vpnConsented = false))
        assertEquals(TileAction.NONE, tileClickAction(Screen(phase = Phase.STOPPING), enrolled = true, vpnConsented = true))
        assertEquals(TileAction.START, tileClickAction(Screen(phase = Phase.OFFLINE), enrolled = true, vpnConsented = true))
        assertEquals(TileAction.START, tileClickAction(Screen(phase = Phase.ERROR), enrolled = true, vpnConsented = true))
        assertEquals(TileAction.OPEN_APP, tileClickAction(Screen(phase = Phase.OFFLINE), enrolled = false, vpnConsented = true))
        assertEquals(TileAction.OPEN_APP, tileClickAction(Screen(phase = Phase.OFFLINE), enrolled = true, vpnConsented = false))
        assertEquals(TileAction.OPEN_APP, tileClickAction(Screen(phase = Phase.ERROR), enrolled = false, vpnConsented = false))
    }

    @Test fun tilePresentationReflectsBlockedExitAndMissingConsent() {
        fun peer(name: String, online: Boolean) = PeerStatus(Peer(name = name, key = name, ip6 = "", tags = emptyList()), online, null, null)
        val through = Screen(
            phase = Phase.CONNECTED,
            network = "Studio",
            exits = listOf("gw1"),
            exiting = true,
            peers = listOf(peer("gw1", true)),
        )
        val unreachable = through.copy(peers = listOf(peer("gw1", false)))
        val missing = Screen(phase = Phase.CONNECTED, network = "Studio", exits = emptyList(), exiting = true)

        assertEquals(
            TilePresentation(TileStatus.ACTIVE, subtitleText = "Studio"),
            tilePresentation(through, enrolled = true, savedName = null, savedSuffix = null, vpnConsented = true, exitSelection = ExitSelection.Auto),
        )
        assertEquals(
            TilePresentation(TileStatus.ACTIVE, subtitleRes = R.string.tile_exit_blocked),
            tilePresentation(unreachable, enrolled = true, savedName = null, savedSuffix = null, vpnConsented = true, exitSelection = ExitSelection.Auto),
        )
        assertEquals(
            TilePresentation(TileStatus.ACTIVE, subtitleRes = R.string.tile_exit_blocked),
            tilePresentation(missing, enrolled = true, savedName = null, savedSuffix = null, vpnConsented = true, exitSelection = ExitSelection.Auto),
        )
        // Turning off the exit node restores normal connected tile presentation without disconnecting VPN.
        assertEquals(
            TilePresentation(TileStatus.ACTIVE, subtitleText = "Studio"),
            tilePresentation(unreachable.copy(exiting = false), enrolled = true, savedName = null, savedSuffix = null, vpnConsented = true, exitSelection = ExitSelection.None),
        )
        assertEquals(
            TilePresentation(TileStatus.ACTIVE, subtitleText = "Studio"),
            tilePresentation(missing.copy(exiting = false), enrolled = true, savedName = null, savedSuffix = null, vpnConsented = true, exitSelection = ExitSelection.None),
        )
        // Missing VPN consent on an enrolled offline device shows the permission prompt subtitle.
        assertEquals(
            TilePresentation(TileStatus.INACTIVE, subtitleRes = R.string.tile_permission),
            tilePresentation(Screen(phase = Phase.OFFLINE), enrolled = true, savedName = "Studio", savedSuffix = null, vpnConsented = false),
        )
        assertEquals(
            TilePresentation(TileStatus.INACTIVE, subtitleRes = R.string.tile_setup),
            tilePresentation(Screen(phase = Phase.OFFLINE), enrolled = false, savedName = null, savedSuffix = null, vpnConsented = false),
        )
    }

    @Test fun tileClickActionHandlesTerminalErrorsAndBlockedExit() {
        fun peer(name: String, online: Boolean) = PeerStatus(Peer(name = name, key = name, ip6 = "", tags = emptyList()), online, null, null)
        val through = Screen(
            phase = Phase.CONNECTED,
            exits = listOf("gw1"),
            exiting = true,
            peers = listOf(peer("gw1", true)),
        )
        val unreachable = through.copy(peers = listOf(peer("gw1", false)))
        val missing = Screen(phase = Phase.CONNECTED, exits = emptyList(), exiting = true)

        assertEquals(TileAction.OPEN_APP, tileClickAction(Screen(phase = Phase.ERROR, code = "node_removed"), enrolled = true, vpnConsented = true))
        assertEquals(TileAction.OPEN_APP, tileClickAction(Screen(phase = Phase.ERROR, code = "node_expired"), enrolled = true, vpnConsented = true))
        assertEquals(TileAction.START, tileClickAction(Screen(phase = Phase.ERROR, code = "timeout"), enrolled = true, vpnConsented = true))

        // When the exit node is unavailable, the VPN is still on, so the tile can turn it off.
        assertEquals(TileAction.STOP, tileClickAction(through, enrolled = true, vpnConsented = true))
        assertEquals(TileAction.STOP, tileClickAction(unreachable, enrolled = true, vpnConsented = true))
        assertEquals(TileAction.STOP, tileClickAction(missing, enrolled = true, vpnConsented = true))
    }

    @Test fun freshProcessWithSavedNetworkShowsOfflineTileAndStartsOnTap() {
        val dir = Files.createTempDirectory("latchet-fresh-tile-test").toFile()
        try {
            File(dir, "node.key").writeBytes(ByteArray(32))
            File(dir, "state.json").writeText("{}")

            assertEquals(Vpn(), Connection.vpn.value)
            val screen = Screen()
            assertEquals(Phase.OFFLINE, screen.phase)
            assertTrue(hasEnrolledNode(dir))

            val presentation = tilePresentation(
                screen = screen,
                enrolled = hasEnrolledNode(dir),
                savedName = "Studio",
                savedSuffix = "studio-2",
            )
            assertEquals(TilePresentation(TileStatus.INACTIVE, subtitleRes = R.string.tile_offline), presentation)
            assertEquals(TileAction.START, tileClickAction(screen, enrolled = hasEnrolledNode(dir), vpnConsented = true))
            assertEquals(TileAction.OPEN_APP, tileClickAction(screen, enrolled = hasEnrolledNode(dir), vpnConsented = false))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun hasEnrolledNodeRequiresBothStateAndKeyFiles() {
        val dir = Files.createTempDirectory("latchet-node-test").toFile()
        try {
            assertFalse(hasEnrolledNode(File(dir, "missing")))
            assertFalse(hasEnrolledNode(dir))
            File(dir, "node.key").writeBytes(ByteArray(32))
            assertFalse(hasEnrolledNode(dir))
            File(dir, "state.json").writeText("{}")
            assertTrue(hasEnrolledNode(dir))
            File(dir, "node.key").delete()
            assertFalse(hasEnrolledNode(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun clipboardJoinKeyInputIgnoresEmptyAndCapsLength() {
        assertNull(joinKeyClipboardInput(null))
        assertNull(joinKeyClipboardInput(""))
        assertEquals("latchet1.abc", joinKeyClipboardInput("latchet1.abc"))
        val huge = "a".repeat(MAX_JOIN_KEY_INPUT + 100)
        assertEquals(MAX_JOIN_KEY_INPUT, joinKeyClipboardInput(huge)?.length)
    }

    @Test fun summarizeNetworksPrefersValidatedUplinkAndCapturesPrivateDns() {
        assertEquals(NetworkSnapshot(), summarizeNetworks(emptyList()))

        val unvalidatedWifi = ObservedNetwork(kind = "wifi", validated = false, privateDnsServer = "dns.example")
        val validatedCell = ObservedNetwork(kind = "cellular", validated = true, privateDnsServer = null)
        assertEquals(
            NetworkSnapshot(kind = "cellular", validated = true, privateDnsServer = "dns.example"),
            summarizeNetworks(listOf(unvalidatedWifi, validatedCell)),
        )

        val blankDns = ObservedNetwork(kind = "wifi", validated = true, privateDnsServer = "   ")
        assertEquals(
            NetworkSnapshot(kind = "wifi", validated = true, privateDnsServer = null),
            summarizeNetworks(listOf(blankDns)),
        )
    }

    @Test fun legacyExitPreferenceMigratesToAutoOrNone() {
        val euKey = "11".repeat(32)
        assertEquals(ExitSelection.Auto, parseExitSelection(mode = null, key = null, name = null, legacyExit = true))
        assertEquals(ExitSelection.None, parseExitSelection(mode = null, key = null, name = null, legacyExit = false))
        assertEquals(ExitSelection.None, parseExitSelection(mode = "none", key = euKey, name = "eu-central-1", legacyExit = true))
        assertEquals(ExitSelection.Auto, parseExitSelection(mode = "auto", key = euKey, name = "eu-central-1", legacyExit = false))
        assertEquals(
            ExitSelection.Pinned(euKey, "eu-central-1"),
            parseExitSelection(mode = "pinned", key = euKey, name = "eu-central-1", legacyExit = false),
        )
        assertEquals(
            ExitSelection.Pinned(euKey, euKey),
            parseExitSelection(mode = "pinned", key = euKey, name = null, legacyExit = false),
        )
        assertEquals(ExitSelection.Auto, parseExitSelection(mode = "pinned", key = "   ", name = "eu-central-1", legacyExit = true))
        assertEquals(ExitSelection.Auto, parseExitSelection(mode = "pinned", key = null, name = "eu-central-1", legacyExit = true))
    }

    @Test fun pinnedExitStateMatchesByNodeKeyAcrossRenamesAndDistinguishesWithdrawnFromOffline() {
        val usKey = "aa".repeat(32)
        val euKey = "bb".repeat(32)
        val sharedKey = "cc".repeat(32)
        fun peer(name: String, key: String, online: Boolean, shared: Boolean = false) =
            PeerStatus(Peer(name = name, key = key, ip6 = "", tags = emptyList(), shared = shared), online, null, null)

        val screen = Screen(
            phase = Phase.CONNECTED,
            network = "Studio",
            exits = listOf("us-west-1", "eu-central-1"),
            exiting = true,
            peers = listOf(
                // Shared peer with the same name must be ignored when resolving local exits.
                peer("eu-central-1", sharedKey, online = true, shared = true),
                peer("us-west-1", usKey, online = true),
                peer("eu-central-1", euKey, online = true),
            ),
        )
        val pinnedEu = ExitSelection.Pinned(euKey, "eu-central-1")
        assertEquals(ExitState.Through("eu-central-1"), exitState(screen, pinnedEu))
        assertFalse(isExitBlocked(screen, pinnedEu))
        assertEquals(NotificationState(R.string.notify_exit_on), notificationState(screen, pinnedEu))
        assertEquals(
            TilePresentation(TileStatus.ACTIVE, subtitleText = "Studio"),
            tilePresentation(screen, enrolled = true, savedName = null, savedSuffix = null, exitSelection = pinnedEu),
        )

        // A renamed device stays chosen by node key and displays its new name.
        val renamed = screen.copy(
            exits = listOf("us-west-1", "frankfurt-gw"),
            peers = listOf(
                peer("us-west-1", usKey, online = true),
                peer("frankfurt-gw", euKey, online = true),
            ),
        )
        assertEquals(ExitState.Through("frankfurt-gw"), exitState(renamed, pinnedEu))
        assertFalse(isExitBlocked(renamed, pinnedEu))
        assertEquals(NotificationState(R.string.notify_exit_on), notificationState(renamed, pinnedEu))
        val renamedRows = exitRows(renamed, pinnedEu)
        assertEquals(2, renamedRows.size)
        assertFalse(renamedRows[0].selected)
        assertTrue(renamedRows[1].selected)
        assertEquals("frankfurt-gw", renamedRows[1].name)
        assertEquals(euKey, renamedRows[1].key)

        // When the pinned router goes offline, it reports Unreachable even though us-west-1 is online.
        val euOffline = screen.copy(
            peers = listOf(
                peer("eu-central-1", sharedKey, online = true, shared = true),
                peer("us-west-1", usKey, online = true),
                peer("eu-central-1", euKey, online = false),
            ),
        )
        assertEquals(ExitState.Unreachable("eu-central-1"), exitState(euOffline, pinnedEu))
        assertTrue(isExitBlocked(euOffline, pinnedEu))
        assertEquals(NotificationState(R.string.notify_exit_blocked, showDisableExit = true), notificationState(euOffline, pinnedEu))
        assertEquals(
            TilePresentation(TileStatus.ACTIVE, subtitleRes = R.string.tile_exit_blocked),
            tilePresentation(euOffline, enrolled = true, savedName = null, savedSuffix = null, exitSelection = pinnedEu),
        )

        // Switching to Auto immediately recovers through us-west-1.
        assertEquals(ExitState.Through("us-west-1"), exitState(euOffline, ExitSelection.Auto))
        assertFalse(isExitBlocked(euOffline, ExitSelection.Auto))

        // Online device that is no longer an exit reports Withdrawn (not Unreachable/offline) and stays blocked.
        val euWithdrawn = screen.copy(exits = listOf("us-west-1"))
        assertEquals(ExitState.Withdrawn("eu-central-1"), exitState(euWithdrawn, pinnedEu))
        assertTrue(isExitBlocked(euWithdrawn, pinnedEu))
        assertEquals(NotificationState(R.string.notify_exit_blocked, showDisableExit = true), notificationState(euWithdrawn, pinnedEu))
        val withdrawnRows = exitRows(euWithdrawn, pinnedEu)
        assertEquals(2, withdrawnRows.size)
        assertTrue(withdrawnRows[1].selected)
        assertFalse(withdrawnRows[1].offered)
        assertEquals("eu-central-1", withdrawnRows[1].name)

        // No exits offered at all reports Missing.
        val noExits = screen.copy(exits = emptyList())
        assertEquals(ExitState.Missing, exitState(noExits, pinnedEu))
        assertTrue(isExitBlocked(noExits, pinnedEu))
        assertEquals(NotificationState(R.string.notify_exit_blocked, showDisableExit = true), notificationState(noExits, pinnedEu))
    }

    @Test fun applyExitSelectionPassesNodeKeyAndDoesNotPersistOrReloadOnFailure() {
        val euKey = "bb".repeat(32)
        val pinnedEu = ExitChoice("2", ExitSelection.Pinned(euKey, "eu-central-1"))
        val order = mutableListOf<String>()
        fun apply(choice: ExitChoice, native: (ExitChoice) -> Boolean) = applyExitSelection(
            choice = choice,
            applyNative = { order += "native"; native(it) },
            persist = { order += "persist:$it" },
            reload = { order += "reload" },
        )
        assertFalse(apply(pinnedEu) { false })
        assertEquals(listOf("native"), order)

        // The node key is passed, not the name. The tunnel reads the saved choice again in every case:
        // it can have put the old one back in the meantime.
        order.clear()
        assertTrue(apply(pinnedEu) { it.network == "2" && it.selection.pinnedKey == euKey })
        assertEquals(listOf("native", "persist:$pinnedEu", "reload"), order)
    }

    @Test fun exitPickerOpensForMultipleExitsOrAnyPinnedSelectionAcrossAllPhases() {
        val key1 = "11".repeat(32)
        val key2 = "22".repeat(32)
        fun peer(name: String, key: String) =
            PeerStatus(Peer(name = name, key = key, ip6 = "", tags = emptyList()), true, null, null)

        val oneExit = Screen(Phase.CONNECTED, exits = listOf("gw1"), peers = listOf(peer("gw1", key1)))
        val renamedOneExit = Screen(Phase.CONNECTED, exits = listOf("gw1-new"), peers = listOf(peer("gw1-new", key1)))
        val twoExits = Screen(
            Phase.CONNECTED,
            exits = listOf("gw1", "gw2"),
            peers = listOf(peer("gw1", key1), peer("gw2", key2)),
        )

        for (phase in Phase.entries) {
            val noExits = Screen(phase, exits = emptyList())
            assertFalse("None with no exits in $phase", useExitPicker(noExits, ExitSelection.None))
            assertFalse("Auto with no exits in $phase", useExitPicker(noExits, ExitSelection.Auto))
            assertTrue("Pinned with no exits in $phase", useExitPicker(noExits, ExitSelection.Pinned(key1, "gw1")))
        }

        assertFalse(useExitPicker(oneExit, ExitSelection.None))
        assertFalse(useExitPicker(oneExit, ExitSelection.Auto))
        assertTrue(useExitPicker(oneExit, ExitSelection.Pinned(key1, "gw1")))
        assertTrue(useExitPicker(renamedOneExit, ExitSelection.Pinned(key1, "gw1")))
        assertTrue(useExitPicker(oneExit, ExitSelection.Pinned(key2, "gw2")))
        assertTrue(useExitPicker(twoExits, ExitSelection.None))
        assertTrue(useExitPicker(twoExits, ExitSelection.Auto))
        assertTrue(useExitPicker(twoExits, ExitSelection.Pinned(key1, "gw1")))
    }

    @Test fun exitRowsAndSubtitleReflectPhaseAcrossAllPhases() {
        val key1 = "11".repeat(32)
        val key2 = "22".repeat(32)
        val pinned = ExitSelection.Pinned(key1, "office-gw")
        val onlinePeer1 = PeerStatus(Peer(name = "office-gw", key = key1, ip6 = "", tags = emptyList()), true, "direct", 12)
        val onlinePeer2 = PeerStatus(Peer(name = "home-gw", key = key2, ip6 = "", tags = emptyList()), true, "direct", 18)

        for (phase in Phase.entries) {
            val waiting = phase != Phase.CONNECTED
            val disconnected = phase != Phase.CONNECTED && phase != Phase.CONNECTING

            // With no offered exits: None/Auto have no rows, Pinned keeps its saved row.
            val emptyScreen = Screen(phase = phase, exits = emptyList())
            assertTrue("None has no rows in $phase", exitRows(emptyScreen, ExitSelection.None).isEmpty())
            assertTrue("Auto has no rows in $phase", exitRows(emptyScreen, ExitSelection.Auto).isEmpty())

            val pinnedRows = exitRows(emptyScreen, pinned)
            assertEquals("Pinned keeps saved row in $phase", 1, pinnedRows.size)
            val row = pinnedRows.single()
            assertEquals(key1, row.key)
            assertEquals("office-gw", row.name)
            assertTrue(row.selected)
            assertFalse(row.offered)
            assertEquals(waiting, row.waiting)

            val subtitle = exitRowSubtitle(
                offered = row.offered,
                peer = onlinePeer1,
                peerSummary = { "Direct · ${it.rttMs} ms" },
                withdrawn = { "No longer an exit node" },
                offline = { "Offline" },
                waiting = row.waiting,
                waitingText = { "Takes effect once connected" },
            )
            if (waiting) {
                assertEquals("Takes effect once connected", subtitle)
            } else {
                assertEquals("No longer an exit node", subtitle)
            }

            // With known offered exits (e.g. while connected, reconnecting, or paused):
            // CONNECTING and CONNECTED keep all offered exits visible and switchable.
            val populatedScreen = Screen(
                phase = phase,
                exits = listOf("office-gw", "home-gw"),
                peers = listOf(onlinePeer1, onlinePeer2),
            )
            val populatedRows = exitRows(populatedScreen, pinned)
            if (disconnected) {
                assertEquals("Disconnected hides stale exits in $phase", 1, populatedRows.size)
                assertTrue(populatedRows.single().waiting)
                assertFalse(populatedRows.single().offered)
            } else {
                assertEquals("Active phase keeps offered exits in $phase", 2, populatedRows.size)
                assertTrue(populatedRows.all { it.offered && !it.waiting })
                assertEquals(
                    "Direct · 12 ms",
                    exitRowSubtitle(
                        offered = populatedRows[0].offered,
                        peer = populatedRows[0].peer,
                        peerSummary = { "Direct · ${it.rttMs} ms" },
                        withdrawn = { "No longer an exit node" },
                        offline = { "Offline" },
                        waiting = populatedRows[0].waiting,
                        waitingText = { "Takes effect once connected" },
                    ),
                )
            }
        }

        // While CONNECTING with other exits offered (without the pinned exit),
        // the pinned fallback row still reports waiting = true rather than withdrawn.
        val connectingOtherExits = Screen(
            phase = Phase.CONNECTING,
            exits = listOf("home-gw"),
            peers = listOf(onlinePeer1, onlinePeer2),
        )
        val connectingRows = exitRows(connectingOtherExits, pinned)
        assertEquals(2, connectingRows.size)
        assertEquals("home-gw", connectingRows[0].name)
        assertTrue(connectingRows[0].offered)
        assertFalse(connectingRows[0].selected)
        assertFalse(connectingRows[0].waiting)
        assertEquals("office-gw", connectingRows[1].name)
        assertFalse(connectingRows[1].offered)
        assertTrue(connectingRows[1].selected)
        assertTrue(connectingRows[1].waiting)
        assertEquals(
            "Takes effect once connected",
            exitRowSubtitle(
                offered = connectingRows[1].offered,
                peer = connectingRows[1].peer,
                peerSummary = { "Direct · ${it.rttMs} ms" },
                withdrawn = { "No longer an exit node" },
                offline = { "Offline" },
                waiting = connectingRows[1].waiting,
                waitingText = { "Takes effect once connected" },
            ),
        )
    }

    @Test fun pinnedExitOfALostNetworkIsOfflineNotWaiting() {
        val pinned = ExitSelection.Pinned("aa".repeat(32), "office-gw")
        for (phase in listOf(Phase.CONNECTING, Phase.ERROR)) {
            val row = exitRows(Screen(phase = phase, exiting = true, lost = true), pinned).single()
            assertTrue(row.selected)
            assertEquals(
                "Offline",
                exitRowSubtitle(
                    offered = row.offered,
                    peer = row.peer,
                    peerSummary = { "Direct" },
                    withdrawn = { "No longer an exit node" },
                    offline = { "Offline" },
                    waiting = row.waiting,
                    waitingText = { "Takes effect once connected" },
                ),
            )
        }
    }

    @Test fun withdrawnExitDoesNotShowDirectLatencySubtitle() {
        val onlinePeer = PeerStatus(Peer(name = "eu-central-1", key = "k", ip6 = "", tags = emptyList()), true, "direct", 12)
        val withdrawn = exitRowSubtitle(
            offered = false,
            peer = onlinePeer,
            peerSummary = { "Direct · ${it.rttMs} ms" },
            withdrawn = { "No longer an exit node" },
            offline = { "Offline" },
        )
        assertEquals("No longer an exit node", withdrawn)

        val offeredOnline = exitRowSubtitle(
            offered = true,
            peer = onlinePeer,
            peerSummary = { "Direct · ${it.rttMs} ms" },
            withdrawn = { "No longer an exit node" },
            offline = { "Offline" },
        )
        assertEquals("Direct · 12 ms", offeredOnline)

        val offeredMissingPeer = exitRowSubtitle(
            offered = true,
            peer = null,
            peerSummary = { "Direct · ${it.rttMs} ms" },
            withdrawn = { "No longer an exit node" },
            offline = { "Offline" },
        )
        assertEquals("Offline", offeredMissingPeer)
    }

    @Test fun filterPeersMatchesNameIp6AndTagsCaseInsensitivelyAndPreservesSort() {
        fun status(
            name: String,
            ip6: String,
            tags: List<String> = emptyList(),
            online: Boolean = true,
            paused: Boolean = false,
        ) = PeerStatus(
            peer = Peer(key = name, name = name, ip6 = ip6, tags = tags),
            online = online,
            path = if (online) "direct" else null,
            rttMs = if (online) 12 else null,
            paused = paused,
        )

        val peers = listOf(
            status("zeta-db", "fd7a:115c::20", listOf("prod", "db"), online = false),
            status("prod-api-02", "fd7a:115c::12", listOf("prod"), online = true),
            status("prod-api-01", "fd7a:115c::11", listOf("prod", "edge"), online = true),
            status("staging-web", "fd7a:115c::30", listOf("staging"), online = false, paused = true),
            status("alpha-paused", "fd7a:115c::40", listOf("prod"), online = true, paused = true),
        )

        // Unfiltered (< 8 peers): online first, then alphabetical by name; search controls hidden.
        val unfiltered = filterPeers(peers, PeerFilter())
        assertFalse(unfiltered.hasActiveFilters)
        assertFalse(unfiltered.showSearch)
        assertEquals(5, unfiltered.totalCount)
        assertEquals(2, unfiltered.onlineCount)
        assertEquals(
            listOf("alpha-paused", "prod-api-01", "prod-api-02", "staging-web", "zeta-db"),
            unfiltered.peers.map { it.peer.name },
        )

        // Substring match on name (case-insensitive, trimmed); active filter keeps search visible even with < 8 peers.
        val byName = filterPeers(peers, PeerFilter(query = "  API-0  "))
        assertTrue(byName.hasActiveFilters)
        assertTrue(byName.showSearch)
        assertEquals(listOf("prod-api-01", "prod-api-02"), byName.peers.map { it.peer.name })

        // Substring match on IPv6 address (case-insensitive).
        val byIp6 = filterPeers(peers, PeerFilter(query = "FD7A:115C::20"))
        assertTrue(byIp6.hasActiveFilters)
        assertTrue(byIp6.showSearch)
        assertEquals(listOf("zeta-db"), byIp6.peers.map { it.peer.name })

        // Substring match on tags (case-insensitive).
        val byTagQuery = filterPeers(peers, PeerFilter(query = "STAG"))
        assertTrue(byTagQuery.hasActiveFilters)
        assertTrue(byTagQuery.showSearch)
        assertEquals(listOf("staging-web"), byTagQuery.peers.map { it.peer.name })

        // Online-only hides offline and paused peers, and keeps search controls visible.
        val onlineOnly = filterPeers(peers, PeerFilter(onlineOnly = true))
        assertTrue(onlineOnly.hasActiveFilters)
        assertTrue(onlineOnly.showSearch)
        assertEquals(listOf("prod-api-01", "prod-api-02"), onlineOnly.peers.map { it.peer.name })

        // Combining query and online-only can produce an empty result while keeping totalCount.
        val emptyResult = filterPeers(peers, PeerFilter(query = "db", onlineOnly = true))
        assertTrue(emptyResult.hasActiveFilters)
        assertTrue(emptyResult.showSearch)
        assertEquals(5, emptyResult.totalCount)
        assertTrue(emptyResult.peers.isEmpty())

        // Whitespace-only query does not count as an active filter, but keeps search field visible while non-empty.
        val whitespaceQuery = filterPeers(peers, PeerFilter(query = "   "))
        assertFalse(whitespaceQuery.hasActiveFilters)
        assertTrue(whitespaceQuery.showSearch)
        assertEquals(5, whitespaceQuery.peers.size)
    }

    @Test fun filterPeersShowsSearchAtThresholdOfEightDevices() {
        fun makePeers(count: Int) = (1..count).map { i ->
            PeerStatus(
                peer = Peer(key = "k$i", name = "peer-$i", ip6 = "fd7a:115c::$i"),
                online = true,
                path = "direct",
                rttMs = 10,
            )
        }

        assertFalse(filterPeers(makePeers(7), PeerFilter()).showSearch)
        assertTrue(filterPeers(makePeers(8), PeerFilter()).showSearch)
        assertTrue(filterPeers(makePeers(7), PeerFilter(onlineOnly = true)).showSearch)
        assertTrue(filterPeers(makePeers(7), PeerFilter(query = "peer")).showSearch)
    }

    @Test fun vpnPlanRoutesOverlayIpv6OnlyInNormalMode() {
        val plan = vpnPlan(
            addressV4 = "100.127.0.1",
            routesV4 = listOf("100.127.0.0/16", "10.20.0.0/24", "8.8.8.8/32"),
            overlaysV6 = listOf("fd88:833a:6602:7b4e:61b8:69b4:5cb:a128" to "fd88:833a:6602::/48"),
            exiting = false,
        )
        assertEquals(
            listOf(
                Cidr("100.127.0.1", 32),
                Cidr("fd88:833a:6602:7b4e:61b8:69b4:5cb:a128", 128),
            ),
            plan.addresses,
        )
        assertEquals(
            listOf(
                Cidr("100.127.0.0", 16),
                Cidr("10.20.0.0", 24),
                Cidr("fd88:833a:6602::", 48),
            ),
            plan.routes,
        )
        assertFalse(plan.routes.contains(Cidr("::", 0)))
        assertTrue(plan.allowIpv6)
    }

    @Test fun vpnPlanAddsNoIpv6InExitNodeMode() {
        val plan = vpnPlan(
            addressV4 = "100.127.0.1",
            routesV4 = listOf("100.127.0.0/16"),
            overlaysV6 = listOf("fd88:833a:6602:7b4e:61b8:69b4:5cb:a128" to "fd88:833a:6602::/48"),
            exiting = true,
        )
        assertEquals(listOf(Cidr("100.127.0.1", 32)), plan.addresses)
        assertEquals(
            listOf(Cidr("100.127.0.0", 16)) + internetRoutes.map { (ip, bits) -> Cidr(ip, bits) },
            plan.routes,
        )
        assertFalse(plan.routes.any { ':' in it.address })
        assertFalse(plan.allowIpv6)
    }

    @Test fun vpnPlanFallsBackToIpv4OnlyWhenOverlayIpv6IsAbsent() {
        val normal = vpnPlan(
            addressV4 = "100.127.0.1",
            routesV4 = listOf("100.127.0.0/16"),
            overlaysV6 = emptyList(),
            exiting = false,
        )
        assertEquals(listOf(Cidr("100.127.0.1", 32)), normal.addresses)
        assertEquals(listOf(Cidr("100.127.0.0", 16)), normal.routes)
        assertTrue(normal.allowIpv6)

        val exiting = vpnPlan(
            addressV4 = "100.127.0.1",
            routesV4 = listOf("100.127.0.0/16"),
            overlaysV6 = emptyList(),
            exiting = true,
        )
        assertEquals(listOf(Cidr("100.127.0.1", 32)), exiting.addresses)
        assertFalse(exiting.routes.any { ':' in it.address })
        assertFalse(exiting.allowIpv6)
    }

    @Test fun cameraDisplayOrientationComputesUprightRotationAcrossOrientations() {
        assertEquals(0, displayRotationDegrees(Surface.ROTATION_0))
        assertEquals(90, displayRotationDegrees(Surface.ROTATION_90))
        assertEquals(180, displayRotationDegrees(Surface.ROTATION_180))
        assertEquals(270, displayRotationDegrees(Surface.ROTATION_270))

        // Standard rear phone camera (90-degree sensor orientation).
        assertEquals(90, cameraDisplayOrientation(90, displayRotationDegrees(Surface.ROTATION_0)))
        assertEquals(0, cameraDisplayOrientation(90, displayRotationDegrees(Surface.ROTATION_90)))
        assertEquals(270, cameraDisplayOrientation(90, displayRotationDegrees(Surface.ROTATION_180)))
        assertEquals(180, cameraDisplayOrientation(90, displayRotationDegrees(Surface.ROTATION_270)))

        // Landscape-native tablet rear camera (0-degree sensor orientation).
        assertEquals(0, cameraDisplayOrientation(0, displayRotationDegrees(Surface.ROTATION_0)))
        assertEquals(270, cameraDisplayOrientation(0, displayRotationDegrees(Surface.ROTATION_90)))
        assertEquals(180, cameraDisplayOrientation(0, displayRotationDegrees(Surface.ROTATION_180)))
        assertEquals(90, cameraDisplayOrientation(0, displayRotationDegrees(Surface.ROTATION_270)))

        // Rear camera mounted at 270 degrees (e.g. reverse-mounted sensor).
        assertEquals(270, cameraDisplayOrientation(270, displayRotationDegrees(Surface.ROTATION_0)))
        assertEquals(180, cameraDisplayOrientation(270, displayRotationDegrees(Surface.ROTATION_90)))

        // Front-facing fallback camera mirrors the display rotation.
        assertEquals(90, cameraDisplayOrientation(270, displayRotationDegrees(Surface.ROTATION_0), frontFacing = true))
        assertEquals(0, cameraDisplayOrientation(270, displayRotationDegrees(Surface.ROTATION_90), frontFacing = true))
    }

    @Test fun previewLayoutSizePreservesAspectRatioWithoutStretching() {
        // Tall portrait phone (1080x2400) with 16:9 sensor (1920x1080) rotated 90 degrees -> oriented 1080x1920.
        val tallPortrait = previewLayoutSize(
            viewportWidth = 1080,
            viewportHeight = 2400,
            previewWidth = 1920,
            previewHeight = 1080,
            displayOrientation = 90,
        )
        assertEquals(PreviewSize(1350, 2400), tallPortrait)
        assertEquals(1080.0 / 1920.0, tallPortrait.width.toDouble() / tallPortrait.height.toDouble(), 0.001)

        // Landscape phone (2400x1080) with 16:9 sensor (1920x1080) at 0 degrees -> oriented 1920x1080.
        val landscape = previewLayoutSize(
            viewportWidth = 2400,
            viewportHeight = 1080,
            previewWidth = 1920,
            previewHeight = 1080,
            displayOrientation = 0,
        )
        assertEquals(PreviewSize(2400, 1350), landscape)
        assertEquals(1920.0 / 1080.0, landscape.width.toDouble() / landscape.height.toDouble(), 0.001)

        // Square split-screen window (1200x1200) with 4:3 sensor (1600x1200) at 270 degrees -> oriented 1200x1600.
        val splitScreen = previewLayoutSize(
            viewportWidth = 1200,
            viewportHeight = 1200,
            previewWidth = 1600,
            previewHeight = 1200,
            displayOrientation = 270,
        )
        assertEquals(PreviewSize(1200, 1600), splitScreen)
        assertEquals(1200.0 / 1600.0, splitScreen.width.toDouble() / splitScreen.height.toDouble(), 0.001)

        // Zero preview dimensions fall back safely to the viewport size.
        assertEquals(PreviewSize(1080, 1920), previewLayoutSize(1080, 1920, 0, 0, 90))
    }

    @Test fun choosePreviewSizeMatchesOrientedViewportAspectRatio() {
        val supported = listOf(
            PreviewSize(320, 240),
            PreviewSize(1280, 960),
            PreviewSize(1600, 1200),
            PreviewSize(1280, 720),
            PreviewSize(1920, 1080),
            PreviewSize(3840, 2160),
        )

        // Portrait tall phone (1080x2400) and 9:16 phone (1080x1920) at 90 degrees cap at 1280x720 rather than 1920x1080 or 4K.
        assertEquals(PreviewSize(1280, 720), choosePreviewSize(supported, 1080, 2400, 90))
        assertEquals(PreviewSize(1280, 720), choosePreviewSize(supported, 1080, 1920, 90))

        // Landscape 4:3 tablet (1600x1200) at 0 degrees picks 1280x960 over 1600x1200 and 16:9 sizes.
        assertEquals(PreviewSize(1280, 960), choosePreviewSize(supported, 1600, 1200, 0))

        // Portrait 3:4 split-screen (900x1200) at 270 degrees picks 1280x960 (oriented 960x1280 = 3:4).
        assertEquals(PreviewSize(1280, 960), choosePreviewSize(supported, 900, 1200, 270))

        // Falls back to available sizes when all supported resolutions are small.
        assertEquals(
            PreviewSize(320, 180),
            choosePreviewSize(listOf(PreviewSize(320, 240), PreviewSize(320, 180)), 1080, 1920, 90),
        )

        // Empty list returns null.
        assertNull(choosePreviewSize(emptyList(), 1080, 1920, 90))
    }

    @Test fun scanActionKeepsScannerOpenForStrayQrCodesAndExitsForValidOrUnavailable() {
        assertEquals(
            ScanAction.Accept("latchet1.payload"),
            scanAction(ScanResult.Decoded("  latchet1.payload\n")),
        )
        assertEquals(
            ScanAction.Accept("latchet1_token"),
            scanAction(ScanResult.Decoded("latchet1_token")),
        )
        assertEquals(
            ScanAction.Stay(R.string.scan_not_join_qr),
            scanAction(ScanResult.Decoded("https://example.com/private-secret")),
        )
        assertEquals(
            ScanAction.ExitWithError(R.string.camera_unavailable),
            scanAction(ScanResult.Unavailable),
        )

        // Invalid scan cooldown throttles repeated stray frames for 1.5s.
        assertTrue(shouldNotifyInvalidScan(nowMs = 1_000L, lastNotifiedMs = null))
        assertFalse(shouldNotifyInvalidScan(nowMs = 1_500L, lastNotifiedMs = 1_000L))
        assertFalse(shouldNotifyInvalidScan(nowMs = 2_499L, lastNotifiedMs = 1_000L))
        assertTrue(shouldNotifyInvalidScan(nowMs = 2_500L, lastNotifiedMs = 1_000L))
    }

    @Suppress("DEPRECATION")
    @Test fun torchHelpersHandleNullUnsupportedAndSupportedFlashModes() {
        val flashOff = android.hardware.Camera.Parameters.FLASH_MODE_OFF
        val flashAuto = android.hardware.Camera.Parameters.FLASH_MODE_AUTO
        val flashOn = android.hardware.Camera.Parameters.FLASH_MODE_ON
        val flashTorch = android.hardware.Camera.Parameters.FLASH_MODE_TORCH

        assertFalse(supportsTorch(null))
        assertFalse(supportsTorch(emptyList()))
        assertFalse(supportsTorch(listOf(flashOff, flashAuto)))
        assertTrue(supportsTorch(listOf(flashOff, flashTorch)))

        assertNull(nextFlashMode(enabled = true, supportedFlashModes = null))
        assertNull(nextFlashMode(enabled = false, supportedFlashModes = null))
        assertNull(nextFlashMode(enabled = true, supportedFlashModes = listOf(flashOff, flashOn)))
        assertNull(nextFlashMode(enabled = false, supportedFlashModes = listOf(flashOff, flashOn)))

        val supported = listOf(flashOff, flashAuto, flashTorch)
        assertEquals(flashTorch, nextFlashMode(enabled = true, supportedFlashModes = supported))
        assertEquals(flashOff, nextFlashMode(enabled = false, supportedFlashModes = supported))
    }

    @Test fun exitDiagnosticMapsEveryExitStateVariant() {
        val gwKey = "aa".repeat(32)
        val pinned = ExitSelection.Pinned(gwKey, "home-gw")
        fun peer(name: String, key: String, online: Boolean) =
            PeerStatus(Peer(name = name, key = key, ip6 = "fd7a:115c::1", tags = emptyList()), online, null, null)

        // Hidden when exit routing is off and no exits are offered.
        assertNull(exitDiagnostic(Screen(Phase.CONNECTED), ExitSelection.None))
        assertNull(exitDiagnostic(Screen(Phase.OFFLINE), ExitSelection.None))

        // Offered when exit routing is off and at least one exit is available.
        val offered = Screen(Phase.CONNECTED, exits = listOf("home-gw"), peers = listOf(peer("home-gw", gwKey, true)))
        assertEquals(
            ExitDiagnostic(level = CheckLevel.IDLE, valueRes = R.string.exit_check_off, canTurnOff = false),
            exitDiagnostic(offered, ExitSelection.None),
        )

        // Waiting uses IDLE when the VPN is off, failed, or stopping, and WARN while connecting or activating exit mode.
        for (phase in listOf(Phase.OFFLINE, Phase.ERROR, Phase.STOPPING)) {
            assertEquals(
                ExitDiagnostic(
                    level = CheckLevel.IDLE,
                    valueRes = R.string.exit_check_waiting,
                    hintRes = R.string.exit_waiting,
                    canTurnOff = true,
                ),
                exitDiagnostic(Screen(phase), ExitSelection.Auto),
            )
            assertEquals(
                ExitDiagnostic(
                    level = CheckLevel.IDLE,
                    valueRes = R.string.exit_check_waiting,
                    hintRes = R.string.exit_waiting,
                    canTurnOff = true,
                ),
                exitDiagnostic(Screen(phase), pinned),
            )
        }
        assertEquals(
            ExitDiagnostic(
                level = CheckLevel.WARN,
                valueRes = R.string.exit_check_waiting,
                hintRes = R.string.exit_waiting,
                canTurnOff = true,
            ),
            exitDiagnostic(Screen(Phase.CONNECTING), ExitSelection.Auto),
        )
        assertEquals(
            ExitDiagnostic(
                level = CheckLevel.WARN,
                valueRes = R.string.exit_check_waiting,
                hintRes = R.string.exit_waiting,
                canTurnOff = true,
            ),
            exitDiagnostic(offered.copy(exiting = false), ExitSelection.Auto),
        )

        // Through when routing via an online exit node.
        val through = offered.copy(exiting = true)
        assertEquals(
            ExitDiagnostic(
                level = CheckLevel.PASS,
                valueRes = R.string.exit_on,
                valueArg = "home-gw",
                canTurnOff = false,
            ),
            exitDiagnostic(through, ExitSelection.Auto),
        )

        // Unreachable when the exit node is offline.
        val unreachable = through.copy(peers = listOf(peer("home-gw", gwKey, false)))
        assertEquals(
            ExitDiagnostic(
                level = CheckLevel.FAIL,
                valueRes = R.string.exit_check_unavailable,
                hintRes = R.string.exit_unreachable,
                hintArg = "home-gw",
                canTurnOff = true,
            ),
            exitDiagnostic(unreachable, ExitSelection.Auto),
        )

        // Withdrawn when a pinned exit node is no longer offered while another exit exists.
        val withdrawn = Screen(
            phase = Phase.CONNECTED,
            exits = listOf("backup-gw"),
            exiting = true,
            peers = listOf(
                peer("home-gw", gwKey, true),
                peer("backup-gw", "bb".repeat(32), true),
            ),
        )
        assertEquals(
            ExitDiagnostic(
                level = CheckLevel.FAIL,
                valueRes = R.string.exit_check_unavailable,
                hintRes = R.string.exit_withdrawn_status,
                hintArg = "home-gw",
                canTurnOff = true,
            ),
            exitDiagnostic(withdrawn, pinned),
        )

        // Missing when no exit nodes are offered by the network.
        val missing = Screen(Phase.CONNECTED, exits = emptyList(), exiting = true)
        assertEquals(
            ExitDiagnostic(
                level = CheckLevel.FAIL,
                valueRes = R.string.exit_check_unavailable,
                hintRes = R.string.exit_missing,
                canTurnOff = true,
            ),
            exitDiagnostic(missing, ExitSelection.Auto),
        )
    }

    @Test fun exitReportLineCoversEveryStateAndOmitsSensitiveIdentifiers() {
        val secretKey = "deadbeef".repeat(8)
        val secretName = "secret-home-gw"
        val secretBackup = "secret-backup-gw"
        val secretIp = "fd7a:115c::42"
        val pinned = ExitSelection.Pinned(secretKey, secretName)
        fun peer(name: String, key: String, online: Boolean) =
            PeerStatus(Peer(name = name, key = key, ip6 = secretIp, tags = emptyList()), online, null, null)

        val cases = listOf(
            Triple(
                Screen(Phase.CONNECTED),
                ExitSelection.None,
                "exit: wanted=false, mode=none, active=false, blocked=false, state=off, offered=0",
            ),
            Triple(
                Screen(Phase.CONNECTED, exits = listOf(secretName, secretBackup), exiting = false, peers = listOf(peer(secretName, secretKey, true))),
                ExitSelection.None,
                "exit: wanted=false, mode=none, active=false, blocked=false, state=offered, offered=2",
            ),
            Triple(
                Screen(Phase.CONNECTING, exits = listOf(secretName), exiting = false),
                ExitSelection.Auto,
                "exit: wanted=true, mode=auto, active=false, blocked=false, state=waiting, offered=1",
            ),
            Triple(
                Screen(Phase.CONNECTED, exits = listOf(secretName), exiting = true, peers = listOf(peer(secretName, secretKey, true))),
                ExitSelection.Auto,
                "exit: wanted=true, mode=auto, active=true, blocked=false, state=through, offered=1",
            ),
            Triple(
                Screen(Phase.CONNECTED, exits = listOf(secretName), exiting = true, peers = listOf(peer(secretName, secretKey, false))),
                ExitSelection.Auto,
                "exit: wanted=true, mode=auto, active=true, blocked=true, state=unreachable, offered=1",
            ),
            Triple(
                Screen(Phase.CONNECTED, exits = listOf(secretBackup), exiting = true, peers = listOf(peer(secretName, secretKey, true))),
                pinned,
                "exit: wanted=true, mode=pinned, active=true, blocked=true, state=withdrawn, offered=1",
            ),
            Triple(
                Screen(Phase.CONNECTED, exits = emptyList(), exiting = true),
                ExitSelection.Auto,
                "exit: wanted=true, mode=auto, active=true, blocked=true, state=missing, offered=0",
            ),
        )

        for ((screen, selection, expected) in cases) {
            val line = exitReportLine(screen, selection)
            assertEquals(expected, line)
            assertFalse("report must not contain exit name: $line", line.contains(secretName))
            assertFalse("report must not contain backup name: $line", line.contains(secretBackup))
            assertFalse("report must not contain node key: $line", line.contains(secretKey))
            assertFalse("report must not contain IP address: $line", line.contains(secretIp))
        }
    }

    @Test fun alwaysOnStatusResReflectsActiveAndLockdownStates() {
        val pinned = ExitSelection.Pinned("aa".repeat(32), "home-gw")
        val withExit = Screen(Phase.CONNECTED, exits = listOf("home-gw"))
        val connectingWithExit = Screen(Phase.CONNECTING, exits = listOf("home-gw"))
        val withoutExit = Screen(Phase.CONNECTED, exits = emptyList())
        val offlineWithExit = Screen(Phase.OFFLINE, exits = listOf("home-gw"))

        assertEquals(R.string.always_on_manage, alwaysOnStatusRes(Vpn(), ExitSelection.None))
        assertEquals(R.string.always_on_manage, alwaysOnStatusRes(Vpn(alwaysOn = false, lockdown = true), ExitSelection.None))
        assertEquals(R.string.always_on_active, alwaysOnStatusRes(Vpn(alwaysOn = true, lockdown = false), ExitSelection.None))
        assertEquals(R.string.always_on_active, alwaysOnStatusRes(Vpn(alwaysOn = true, lockdown = false), ExitSelection.Auto))
        assertEquals(
            R.string.always_on_lockdown_no_exit,
            alwaysOnStatusRes(Vpn(alwaysOn = true, lockdown = true), ExitSelection.None, listOf(withExit)),
        )
        assertEquals(
            R.string.always_on_lockdown_no_exit,
            alwaysOnStatusRes(Vpn(alwaysOn = true, lockdown = true), ExitSelection.None, listOf(connectingWithExit)),
        )
        assertEquals(
            R.string.always_on_lockdown_no_exit_settings,
            alwaysOnStatusRes(Vpn(alwaysOn = true, lockdown = true), ExitSelection.None, listOf(withoutExit)),
        )
        assertEquals(
            R.string.always_on_lockdown_no_exit_settings,
            alwaysOnStatusRes(Vpn(alwaysOn = true, lockdown = true), ExitSelection.None, listOf(offlineWithExit)),
        )
        assertEquals(
            R.string.always_on_lockdown_no_exit_settings,
            alwaysOnStatusRes(Vpn(alwaysOn = true, lockdown = true), ExitSelection.None),
        )
        assertTrue(isLockdownWithoutExit(Vpn(alwaysOn = true, lockdown = true), ExitSelection.None))
        assertEquals(R.string.always_on_lockdown, alwaysOnStatusRes(Vpn(alwaysOn = true, lockdown = true), ExitSelection.Auto))
        assertEquals(R.string.always_on_lockdown, alwaysOnStatusRes(Vpn(alwaysOn = true, lockdown = true), pinned))
        assertFalse(isLockdownWithoutExit(Vpn(alwaysOn = true, lockdown = true), ExitSelection.Auto))
        assertEquals(R.string.always_on_unenrolled, alwaysOnStatusRes(Vpn(phase = Phase.ERROR, code = UNENROLLED), ExitSelection.None))
        assertEquals(R.string.always_on_unenrolled, failure(UNENROLLED))
    }

    @Test fun alwaysOnStatusSwitchesCopyAndTapActionBasedOnOfferedExits() {
        val lockdown = Vpn(phase = Phase.CONNECTED, alwaysOn = true, lockdown = true)
        val pinned = ExitSelection.Pinned("aa".repeat(32), "home-gw")
        val withExit = Screen(Phase.CONNECTED, exits = listOf("home-gw"))
        val connectingWithExit = Screen(Phase.CONNECTING, exits = listOf("home-gw"))
        val withoutExit = Screen(Phase.CONNECTED, exits = emptyList())
        val offlineWithExit = Screen(Phase.OFFLINE, exits = listOf("home-gw"))

        // Lockdown without exit and an active offered exit opens the exit picker.
        assertEquals(
            AlwaysOnStatus(
                supportingRes = R.string.always_on_lockdown_no_exit,
                action = AlwaysOnAction.CHOOSE_EXIT,
                warning = true,
            ),
            alwaysOnStatus(lockdown, listOf(withoutExit, withExit), ExitSelection.None),
        )
        assertEquals(
            AlwaysOnStatus(
                supportingRes = R.string.always_on_lockdown_no_exit,
                action = AlwaysOnAction.CHOOSE_EXIT,
                warning = true,
            ),
            alwaysOnStatus(lockdown, listOf(connectingWithExit), ExitSelection.None),
        )

        // Lockdown without exit and no active offered exit routes to Android VPN settings.
        val expectedSettingsLockdown = AlwaysOnStatus(
            supportingRes = R.string.always_on_lockdown_no_exit_settings,
            action = AlwaysOnAction.OPEN_VPN_SETTINGS,
            warning = true,
        )
        assertEquals(expectedSettingsLockdown, alwaysOnStatus(lockdown, listOf(withoutExit), ExitSelection.None))
        assertEquals(expectedSettingsLockdown, alwaysOnStatus(lockdown, listOf(offlineWithExit), ExitSelection.None))
        assertEquals(expectedSettingsLockdown, alwaysOnStatus(lockdown, emptyList(), ExitSelection.None))

        // Non-lockdown and satisfied lockdown states always open Android VPN settings.
        assertEquals(
            AlwaysOnStatus(R.string.always_on_unenrolled, AlwaysOnAction.OPEN_VPN_SETTINGS, warning = true),
            alwaysOnStatus(Vpn(phase = Phase.ERROR, code = UNENROLLED, alwaysOn = true, lockdown = true), listOf(withExit), ExitSelection.None),
        )
        assertEquals(
            AlwaysOnStatus(R.string.always_on_lockdown, AlwaysOnAction.OPEN_VPN_SETTINGS, warning = false),
            alwaysOnStatus(lockdown, listOf(withExit), ExitSelection.Auto),
        )
        assertEquals(
            AlwaysOnStatus(R.string.always_on_lockdown, AlwaysOnAction.OPEN_VPN_SETTINGS, warning = false),
            alwaysOnStatus(lockdown, listOf(withExit), pinned),
        )
        assertEquals(
            AlwaysOnStatus(R.string.always_on_active, AlwaysOnAction.OPEN_VPN_SETTINGS, warning = false),
            alwaysOnStatus(Vpn(alwaysOn = true, lockdown = false), listOf(withExit), ExitSelection.None),
        )
        assertEquals(
            AlwaysOnStatus(R.string.always_on_manage, AlwaysOnAction.OPEN_VPN_SETTINGS, warning = false),
            alwaysOnStatus(Vpn(), listOf(withExit), ExitSelection.None),
        )
    }

    @Test fun alwaysOnDiagnosticFlagsLockdownWithoutExitAndPicksRecoveryAction() {
        val lockdown = Vpn(phase = Phase.CONNECTED, alwaysOn = true, lockdown = true)
        val noLockdown = Vpn(phase = Phase.CONNECTED, alwaysOn = true, lockdown = false)
        val lockdownNotAlwaysOn = Vpn(phase = Phase.CONNECTED, alwaysOn = false, lockdown = true)
        val withExit = Screen(Phase.CONNECTED, exits = listOf("home-gw"))
        val connectingWithExit = Screen(Phase.CONNECTING, exits = listOf("home-gw"))
        val withoutExit = Screen(Phase.CONNECTED, exits = emptyList())
        val offlineWithExit = Screen(Phase.OFFLINE, exits = listOf("home-gw"))
        val pinned = ExitChoice(selection = ExitSelection.Pinned("aa".repeat(32), "home-gw"))

        assertEquals(
            AlwaysOnDiagnostic(
                level = CheckLevel.FAIL,
                valueRes = R.string.always_on_lockdown,
                hintRes = R.string.always_on_lockdown_no_exit,
                actionLabelRes = R.string.always_on_choose_exit,
                action = AlwaysOnAction.CHOOSE_EXIT,
            ),
            alwaysOnDiagnostic(lockdown, listOf(withoutExit, withExit), ExitChoice()),
        )
        assertEquals(
            AlwaysOnAction.CHOOSE_EXIT,
            alwaysOnDiagnostic(lockdown, listOf(connectingWithExit), ExitChoice())?.action,
        )
        assertEquals(
            AlwaysOnDiagnostic(
                level = CheckLevel.FAIL,
                valueRes = R.string.always_on_lockdown,
                hintRes = R.string.always_on_lockdown_no_exit_settings,
                actionLabelRes = R.string.open_settings,
                action = AlwaysOnAction.OPEN_VPN_SETTINGS,
            ),
            alwaysOnDiagnostic(lockdown, listOf(withoutExit), ExitChoice()),
        )
        assertEquals(
            AlwaysOnAction.OPEN_VPN_SETTINGS,
            alwaysOnDiagnostic(lockdown, emptyList(), ExitChoice())?.action,
        )
        assertEquals(
            AlwaysOnAction.OPEN_VPN_SETTINGS,
            alwaysOnDiagnostic(lockdown, listOf(offlineWithExit), ExitChoice())?.action,
        )
        assertNull(alwaysOnDiagnostic(lockdown, listOf(withExit), ExitChoice(selection = ExitSelection.Auto)))
        assertNull(alwaysOnDiagnostic(lockdown, listOf(withExit), pinned))
        assertNull(alwaysOnDiagnostic(noLockdown, listOf(withExit), ExitChoice()))
        assertNull(alwaysOnDiagnostic(lockdownNotAlwaysOn, listOf(withExit), ExitChoice()))
        assertNull(alwaysOnDiagnostic(Vpn(), listOf(withExit), ExitChoice()))
    }

    @Test fun tileClickActionRequiresConfirmationWhenLockdownIsActive() {
        val connected = Vpn(phase = Phase.CONNECTED, alwaysOn = true, lockdown = true)
        val connecting = Vpn(phase = Phase.CONNECTING, alwaysOn = true, lockdown = true)
        val connectedNoLockdown = Vpn(phase = Phase.CONNECTED, alwaysOn = true, lockdown = false)
        assertEquals(TileAction.CONFIRM_STOP, tileClickAction(connected, emptyList(), enrolled = true, vpnConsented = true))
        assertEquals(TileAction.CONFIRM_STOP, tileClickAction(connecting, emptyList(), enrolled = true, vpnConsented = true))
        assertEquals(TileAction.STOP, tileClickAction(connectedNoLockdown, emptyList(), enrolled = true, vpnConsented = true))
    }

    @Test fun alwaysOnReportLineFormatsBooleansWithoutSensitiveData() {
        val secretVpn = Vpn(
            phase = Phase.CONNECTED,
            networks = listOf(
                Screen(
                    phase = Phase.CONNECTED,
                    name = "secret-pixel",
                    network = "secret-net",
                    suffix = "secret.internal",
                    ip6 = "fd7a:115c::42",
                ),
            ),
        )
        val cases = listOf(
            Triple(false, false, "always_on: false, lockdown=false"),
            Triple(true, false, "always_on: true, lockdown=false"),
            Triple(true, true, "always_on: true, lockdown=true"),
            Triple(false, true, "always_on: false, lockdown=true"),
        )
        for ((alwaysOn, lockdown, expected) in cases) {
            val line = alwaysOnReportLine(secretVpn.copy(alwaysOn = alwaysOn, lockdown = lockdown))
            assertEquals(expected, line)
            assertFalse("report must not contain device name: $line", line.contains("secret-pixel"))
            assertFalse("report must not contain network name: $line", line.contains("secret-net"))
            assertFalse("report must not contain IP address: $line", line.contains("fd7a:115c::42"))
        }
    }

    @Test fun reconnectSummaryAggregatesConnectingNetworkCauses() {
        val connecting = Vpn(Phase.CONNECTING)
        val n1Unreachable = Screen(Phase.CONNECTING, code = "server_unreachable", id = FIRST_NETWORK)
        val n2Unreachable = Screen(Phase.CONNECTING, code = "server_unreachable", id = "2")
        val n2Plain = Screen(Phase.CONNECTING, code = null, id = "2")
        val n2Outdated = Screen(Phase.CONNECTING, code = "version_unsupported", id = "2")
        val n2Removed = Screen(Phase.ERROR, code = "node_removed", id = "2")

        // Single network preserves exact cause behavior.
        assertEquals(
            ReconnectSummary(reconnecting = true, cause = R.string.server_unreachable),
            reconnectSummary(connecting, listOf(n1Unreachable)),
        )
        assertEquals(
            ReconnectSummary(reconnecting = false, cause = null),
            reconnectSummary(connecting, listOf(n2Plain)),
        )

        // Multiple networks sharing one reconnect cause show Reconnecting and the shared cause.
        assertEquals(
            ReconnectSummary(reconnecting = true, cause = R.string.server_unreachable),
            reconnectSummary(connecting, listOf(n1Unreachable, n2Unreachable)),
        )
        assertEquals(
            ReconnectSummary(reconnecting = true, cause = R.string.server_unreachable),
            reconnectSummary(connecting, listOf(n1Unreachable, n2Plain)),
        )
        assertEquals(
            ReconnectSummary(reconnecting = true, cause = R.string.server_unreachable),
            reconnectSummary(connecting, listOf(n1Unreachable, n2Removed)),
        )

        // Distinct causes still show Reconnecting without a contradictory single cause.
        assertEquals(
            ReconnectSummary(reconnecting = true, cause = null),
            reconnectSummary(connecting, listOf(n1Unreachable, n2Outdated)),
        )

        // When the VPN is already connected or offline, Switchboard does not show Reconnecting.
        assertEquals(
            ReconnectSummary(reconnecting = false, cause = null),
            reconnectSummary(Vpn(Phase.CONNECTED), listOf(Screen(Phase.CONNECTED, id = FIRST_NETWORK), n2Unreachable)),
        )
        assertEquals(
            ReconnectSummary(reconnecting = false, cause = null),
            reconnectSummary(Vpn(Phase.OFFLINE), listOf(n1Unreachable)),
        )
    }

    @Test fun switchboardErrorMatchesSingleAndMultiNetworkRecovery() {
        val removed1 = Screen(Phase.ERROR, code = "node_removed", id = FIRST_NETWORK)
        val expired2 = Screen(Phase.ERROR, code = "node_expired", id = "2")
        val outdated2 = Screen(Phase.ERROR, code = "version_unsupported", id = "2")

        // Local problem always takes precedence.
        assertEquals(R.string.denied, switchboardError(Vpn(Phase.CONNECTED), listOf(removed1, expired2), R.string.denied))

        // Connected VPN has no Switchboard error (join errors live in JoinErrorBanner).
        assertNull(switchboardError(Vpn(Phase.CONNECTED), listOf(Screen(Phase.CONNECTED, id = FIRST_NETWORK), Screen(Phase.CONNECTED, id = "2")), null))

        // Single-network error preserves its exact failure string.
        assertEquals(
            R.string.removed,
            switchboardError(Vpn(Phase.ERROR, "node_removed"), listOf(removed1), null),
        )

        // Multi-network ERROR where all failed networks require Forget directs users to per-row Forget actions.
        assertEquals(
            R.string.networks_require_forget,
            switchboardError(Vpn(Phase.ERROR, "node_removed"), listOf(removed1, expired2), null),
        )

        // Multi-network ERROR with another failure cause keeps the VPN failure message.
        assertEquals(
            R.string.removed,
            switchboardError(Vpn(Phase.ERROR, "node_removed"), listOf(removed1, outdated2), null),
        )
    }

    @Test fun formatDiagnosticsReportIncludesAllSectionsAndOmitsSensitiveData() {
        val secretKey = "deadbeef".repeat(8)
        val secretPeerKey = "cafebabe".repeat(8)
        val secretDns = "dns.secret-corp.example"
        val secretDeviceName = "secret-pixel-9"
        val secretNetworkName = "secret-office"
        val secretSuffix = "secret.internal"
        val secretIp = "fd7a:115c::42"
        val secretPeerIp = "fd7a:115c::99"
        val secretPeerName = "secret-home-gw"
        val secretRelayPeer = "secret-laptop"

        val screen1 = Screen(
            phase = Phase.CONNECTED,
            id = "net-1",
            name = secretDeviceName,
            network = secretNetworkName,
            suffix = secretSuffix,
            ip6 = secretIp,
            peers = listOf(
                PeerStatus(Peer(name = secretPeerName, key = secretKey, ip6 = secretPeerIp, tags = listOf("exit")), true, "direct", null),
                PeerStatus(Peer(name = secretRelayPeer, key = secretPeerKey, ip6 = "fd7a:115c::100", tags = emptyList()), true, "relay", null),
                PeerStatus(Peer(name = "secret-offline", key = "11".repeat(32), ip6 = "fd7a:115c::101", tags = emptyList()), false, null, null),
            ),
            exits = listOf(secretPeerName),
            exiting = true,
            refused = listOf(Refused("10.0.0.0/8", "secret-owner")),
        )
        val screen2 = Screen(
            phase = Phase.CONNECTING,
            code = "server_unreachable",
            id = "net-2",
            name = "secret-second-device",
            network = "secret-lab",
            suffix = "lab.internal",
            ip6 = "fd7a:115c::43",
        )
        val vpn = Vpn(
            phase = Phase.CONNECTED,
            code = null,
            networks = listOf(screen1, screen2),
            alwaysOn = true,
            lockdown = true,
        )
        val exit = ExitChoice("net-1", ExitSelection.Pinned(secretKey, secretPeerName))

        val report = formatDiagnosticsReport(
            version = "0.14.2",
            commit = "abc1234",
            androidRelease = "14",
            sdkInt = 34,
            manufacturer = "Google",
            model = "Pixel 9",
            network = NetworkSnapshot(kind = "wifi", validated = true, privateDnsServer = secretDns),
            vpn = vpn,
            networkCount = 2,
            autostart = true,
            shown = listOf(screen1, screen2),
            exit = exit,
        )

        assertEquals(
            listOf(
                "Latchet 0.14.2 (abc1234) Android app",
                "Android 14 (API 34), Google Pixel 9",
                "network: wifi, validated=true",
                "vpn: connected, code=-, networks=2",
                "private_dns: strict",
                "autostart: true",
                "always_on: true, lockdown=true",
                "network 1: connected, code=-, refused=1",
                "  peers: 3 visible, 2 online, 1 direct, 1 relay",
                "  exit: wanted=true, mode=pinned, active=true, blocked=false, state=through, offered=1",
                "network 2: connecting, code=server_unreachable, refused=0",
                "  peers: 0 visible, 0 online, 0 direct, 0 relay",
                "  exit: wanted=false, mode=none, active=false, blocked=false, state=off, offered=0",
            ).joinToString("\n"),
            report,
        )

        for (secret in listOf(
            secretKey,
            secretPeerKey,
            secretDns,
            secretDeviceName,
            secretNetworkName,
            secretSuffix,
            secretIp,
            secretPeerIp,
            secretPeerName,
            secretRelayPeer,
            "secret-offline",
            "secret-second-device",
            "secret-lab",
            "10.0.0.0/8",
        )) {
            assertFalse("report must not leak '$secret':\n$report", report.contains(secret))
        }
    }

    @Test fun formatDiagnosticsReportHandlesOfflineAndAutomaticPrivateDns() {
        val vpn = Vpn(phase = Phase.OFFLINE, code = "network_down")
        val shown = listOf(Screen(vpn.phase, code = vpn.code))

        val report = formatDiagnosticsReport(
            version = "0.14.2",
            commit = "abc1234",
            androidRelease = "13",
            sdkInt = 33,
            manufacturer = "Samsung",
            model = "SM-S911B",
            network = NetworkSnapshot(),
            vpn = vpn,
            networkCount = 0,
            autostart = false,
            shown = shown,
            exit = ExitChoice(),
        )

        assertEquals(
            listOf(
                "Latchet 0.14.2 (abc1234) Android app",
                "Android 13 (API 33), Samsung SM-S911B",
                "network: none, validated=false",
                "vpn: offline, code=network_down, networks=0",
                "private_dns: off_or_automatic",
                "autostart: false",
                "always_on: false, lockdown=false",
                "network 1: offline, code=network_down, refused=0",
                "  peers: 0 visible, 0 online, 0 direct, 0 relay",
                "  exit: wanted=false, mode=none, active=false, blocked=false, state=off, offered=0",
            ).joinToString("\n"),
            report,
        )
    }

    @Test fun networkTrackerMergesCapabilitiesAndLinkPropertiesExcludesVpnAndHandlesLoss() {
        val tracker = NetworkTracker<String>()
        assertEquals(NetworkSnapshot(), tracker.snapshot())

        // Capabilities first, then link properties merges both fields in memory.
        assertEquals(
            NetworkSnapshot(kind = "wifi", validated = false, privateDnsServer = null),
            tracker.onCapabilitiesChanged("wifi-1", NetworkCapabilitiesInfo(kind = "wifi", validated = false)),
        )
        assertEquals(
            NetworkSnapshot(kind = "wifi", validated = false, privateDnsServer = "dns.example"),
            tracker.onLinkPropertiesChanged("wifi-1", "dns.example"),
        )

        // Link properties arriving before capabilities does not surface until capabilities arrive.
        assertEquals(
            NetworkSnapshot(kind = "wifi", validated = false, privateDnsServer = "dns.example"),
            tracker.onLinkPropertiesChanged("cell-1", "cell-dns.example"),
        )
        // Validated cellular becomes preferred uplink while preserving wifi's private DNS order.
        assertEquals(
            NetworkSnapshot(kind = "cellular", validated = true, privateDnsServer = "dns.example"),
            tracker.onCapabilitiesChanged("cell-1", NetworkCapabilitiesInfo(kind = "cellular", validated = true)),
        )

        // VPN or non-internet network (capabilities = null) is excluded along with its private DNS.
        assertEquals(
            NetworkSnapshot(kind = "cellular", validated = true, privateDnsServer = "dns.example"),
            tracker.onLinkPropertiesChanged("vpn-1", "vpn-dns.example"),
        )
        assertEquals(
            NetworkSnapshot(kind = "cellular", validated = true, privateDnsServer = "dns.example"),
            tracker.onCapabilitiesChanged("vpn-1", null),
        )

        // Losing wifi leaves cellular with its cached private DNS.
        assertEquals(
            NetworkSnapshot(kind = "cellular", validated = true, privateDnsServer = "cell-dns.example"),
            tracker.onLost("wifi-1"),
        )

        // Blank private DNS clears the strict private DNS warning.
        assertEquals(
            NetworkSnapshot(kind = "cellular", validated = true, privateDnsServer = null),
            tracker.onLinkPropertiesChanged("cell-1", "   "),
        )

        // Losing the last network yields an empty snapshot.
        assertEquals(NetworkSnapshot(), tracker.onLost("cell-1"))
    }

    @Test fun networkSnapshotFlowRunsOffMainThreadAvoidsGettersAndUnregistersOnCancel() = runBlocking {
        val mainThreadId = Thread.currentThread().id
        val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-io") }
        val callbackExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-connectivity") }
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        try {
            val registeredListener = CompletableDeferred<NetworkMonitorListener<String>>()
            val unregistered = CompletableDeferred<Long>()
            val registerThreadId = AtomicReference<Long>()
            val fallbackCalls = AtomicInteger(0)

            val source = object : NetworkMonitorSource<String> {
                override fun registerCallback(listener: NetworkMonitorListener<String>): NetworkMonitorRegistration {
                    registerThreadId.set(Thread.currentThread().id)
                    registeredListener.complete(listener)
                    return NetworkMonitorRegistration {
                        unregistered.complete(Thread.currentThread().id)
                    }
                }

                override fun readActiveNetworkFallback(): NetworkSnapshot {
                    fallbackCalls.incrementAndGet()
                    return NetworkSnapshot(kind = "wifi", validated = true)
                }
            }

            val resumeEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
            val emissions = Channel<NetworkSnapshot>(Channel.UNLIMITED)
            val collectorJob = launch {
                networkSnapshotFlow(
                    source = source,
                    resumeEvents = resumeEvents,
                    ioDispatcher = ioDispatcher,
                    initialOfflineTimeoutMs = 5_000L,
                ).collect { emissions.send(it) }
            }

            val listener = withTimeout(2_000) { registeredListener.await() }
            assertNotEquals("registerCallback must run off main thread", mainThreadId, registerThreadId.get())

            // ON_RESUME does not trigger fallback reads when callback registration succeeded.
            resumeEvents.tryEmit(Unit)
            delay(20)
            assertEquals(0, fallbackCalls.get())

            // Deliver callbacks on background connectivity thread; link properties before capabilities
            // must not emit a premature empty NetworkSnapshot(kind = null) flash.
            callbackExecutor.execute {
                listener.onAvailable("wifi-1")
                listener.onLinkPropertiesChanged("wifi-1", "dns.quad9.net")
                listener.onCapabilitiesChanged("wifi-1", NetworkCapabilitiesInfo(kind = "wifi", validated = true))
            }
            assertEquals(
                NetworkSnapshot(kind = "wifi", validated = true, privateDnsServer = "dns.quad9.net"),
                withTimeout(2_000) { emissions.receive() },
            )

            // Handover to cellular and loss of wifi updates in memory with zero fallback calls.
            callbackExecutor.execute {
                listener.onAvailable("cell-1")
                listener.onCapabilitiesChanged("cell-1", NetworkCapabilitiesInfo(kind = "cellular", validated = true))
                listener.onLinkPropertiesChanged("cell-1", null)
                listener.onLost("wifi-1")
            }
            assertEquals(
                NetworkSnapshot(kind = "cellular", validated = true, privateDnsServer = null),
                withTimeout(2_000) { emissions.receive() },
            )
            assertEquals(0, fallbackCalls.get())

            // Leaving composition cancels collection and unregisters callback off main thread.
            collectorJob.cancelAndJoin()
            val unregisterThreadId = withTimeout(2_000) { unregistered.await() }
            assertNotEquals("unregisterCallback must run off main thread", mainThreadId, unregisterThreadId)
        } finally {
            ioDispatcher.close()
            ioExecutor.shutdownNow()
            callbackExecutor.shutdownNow()
        }
    }

    @Test fun networkSnapshotFlowEmitsOfflineSnapshotAfterInitialTimeoutWhenNoNetworksArrive() = runBlocking {
        val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-io-offline") }
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        try {
            val source = object : NetworkMonitorSource<String> {
                override fun registerCallback(listener: NetworkMonitorListener<String>) =
                    NetworkMonitorRegistration {}

                override fun readActiveNetworkFallback(): NetworkSnapshot {
                    fail("fallback must not be called when registration succeeds")
                    return NetworkSnapshot()
                }
            }
            val first = CompletableDeferred<NetworkSnapshot>()
            val job = launch {
                networkSnapshotFlow(
                    source = source,
                    resumeEvents = emptyFlow(),
                    ioDispatcher = ioDispatcher,
                    initialOfflineTimeoutMs = 20L,
                ).collect { first.complete(it) }
            }
            assertEquals(NetworkSnapshot(), withTimeout(2_000) { first.await() })
            job.cancelAndJoin()
        } finally {
            ioDispatcher.close()
            ioExecutor.shutdownNow()
        }
    }

    @Test fun networkSnapshotFlowFallbackPollsOnIoDispatcherOnMountAndResumeWhenRegistrationFails() = runBlocking {
        val mainThreadId = Thread.currentThread().id
        val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-io-fallback") }
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        try {
            val pollThreads = mutableListOf<Long>()
            val currentSnapshot = AtomicReference(NetworkSnapshot(kind = "wifi", validated = true))
            val source = object : NetworkMonitorSource<String> {
                override fun registerCallback(listener: NetworkMonitorListener<String>): NetworkMonitorRegistration {
                    throw RuntimeException("Too many network callbacks")
                }

                override fun readActiveNetworkFallback(): NetworkSnapshot {
                    synchronized(pollThreads) { pollThreads += Thread.currentThread().id }
                    return currentSnapshot.get()
                }
            }
            val resumeEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
            val emissions = Channel<NetworkSnapshot>(Channel.UNLIMITED)
            val job = launch {
                networkSnapshotFlow(
                    source = source,
                    resumeEvents = resumeEvents,
                    ioDispatcher = ioDispatcher,
                ).collect { emissions.send(it) }
            }

            // Initial fallback snapshot on mount.
            assertEquals(NetworkSnapshot(kind = "wifi", validated = true), withTimeout(2_000) { emissions.receive() })

            // Returning from Settings triggers ON_RESUME fallback refresh on ioDispatcher.
            currentSnapshot.set(NetworkSnapshot(kind = "cellular", validated = true, privateDnsServer = "dns.google"))
            resumeEvents.tryEmit(Unit)
            assertEquals(
                NetworkSnapshot(kind = "cellular", validated = true, privateDnsServer = "dns.google"),
                withTimeout(2_000) { emissions.receive() },
            )

            synchronized(pollThreads) {
                assertEquals(2, pollThreads.size)
                assertTrue("all fallback polls must run off main thread", pollThreads.all { it != mainThreadId })
            }
            job.cancelAndJoin()
        } finally {
            ioDispatcher.close()
            ioExecutor.shutdownNow()
        }
    }

    @Test fun diagnoseNetworkMonitorBenchmarkEliminatesMainThreadIpcAndCallbackGetters() = runBlocking {
        val mainThreadId = Thread.currentThread().id
        val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "bench-io") }
        val callbackExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "bench-connectivity") }
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        try {
            class InstrumentedConnectivity {
                val mainThreadIpcCount = AtomicInteger(0)
                val getterCallCount = AtomicInteger(0)

                private fun recordIpc(isGetter: Boolean) {
                    if (isGetter) getterCallCount.incrementAndGet()
                    if (Thread.currentThread().id == mainThreadId) {
                        mainThreadIpcCount.incrementAndGet()
                    }
                    // Simulate minimal Binder IPC overhead (~100us) for wall-time comparison.
                    val end = System.nanoTime() + 100_000L
                    while (System.nanoTime() < end) { /* spin */ }
                }

                fun activeNetwork(): String {
                    recordIpc(isGetter = false)
                    return "net-1"
                }

                fun getNetworkCapabilities(network: String): NetworkCapabilitiesInfo {
                    recordIpc(isGetter = true)
                    return NetworkCapabilitiesInfo(kind = if (network == "net-1") "wifi" else "cellular", validated = true)
                }

                fun getLinkProperties(@Suppress("UNUSED_PARAMETER") network: String): String? {
                    recordIpc(isGetter = true)
                    return null
                }
            }

            // Baseline: synchronous main-thread remember + mount refreshTracked + ON_RESUME (N=3) + 10 callbacks.
            val baselineConn = InstrumentedConnectivity()
            val baselineStartNs = System.nanoTime()
            // Open: 3 IPCs in remember + 3 IPCs in DisposableEffect mount refreshTracked = 6 IPCs.
            repeat(2) {
                val active = baselineConn.activeNetwork()
                baselineConn.getNetworkCapabilities(active)
                baselineConn.getLinkProperties(active)
            }
            val baselineOpenIpcs = baselineConn.mainThreadIpcCount.get()
            // ON_RESUME with N = 3 tracked networks: 1 activeNetwork + 2*3 getters = 7 IPCs.
            val resumeStartIpcs = baselineConn.mainThreadIpcCount.get()
            baselineConn.activeNetwork()
            for (n in listOf("net-1", "net-2", "net-3")) {
                baselineConn.getNetworkCapabilities(n)
                baselineConn.getLinkProperties(n)
            }
            val baselineResumeIpcs = baselineConn.mainThreadIpcCount.get() - resumeStartIpcs
            // 10 rapid callback updates on main thread: 1-2 synchronous getters per event (15 total).
            val callbackStartIpcs = baselineConn.mainThreadIpcCount.get()
            repeat(10) { i ->
                if (i % 2 == 0) {
                    baselineConn.getLinkProperties("net-1")
                } else {
                    baselineConn.getNetworkCapabilities("net-1")
                    baselineConn.getLinkProperties("net-1")
                }
            }
            val baselineCallbackIpcs = baselineConn.mainThreadIpcCount.get() - callbackStartIpcs
            val baselineMainThreadWallNs = System.nanoTime() - baselineStartNs

            assertEquals(6, baselineOpenIpcs)
            assertEquals(7, baselineResumeIpcs)
            assertTrue(baselineCallbackIpcs in 10..20)

            // Post-fix: off-main-thread callbackFlow with cached per-network capabilities & link properties.
            val postFixConn = InstrumentedConnectivity()
            val registeredListener = CompletableDeferred<NetworkMonitorListener<String>>()
            val source = object : NetworkMonitorSource<String> {
                override fun registerCallback(listener: NetworkMonitorListener<String>): NetworkMonitorRegistration {
                    if (Thread.currentThread().id == mainThreadId) {
                        postFixConn.mainThreadIpcCount.incrementAndGet()
                    }
                    registeredListener.complete(listener)
                    return NetworkMonitorRegistration {
                        if (Thread.currentThread().id == mainThreadId) {
                            postFixConn.mainThreadIpcCount.incrementAndGet()
                        }
                    }
                }

                override fun readActiveNetworkFallback(): NetworkSnapshot {
                    val active = postFixConn.activeNetwork()
                    val caps = postFixConn.getNetworkCapabilities(active)
                    val dns = postFixConn.getLinkProperties(active)
                    return summarizeNetworks(listOf(ObservedNetwork(caps.kind, caps.validated, dns)))
                }
            }

            val resumeEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
            val emissions = Channel<NetworkSnapshot>(Channel.UNLIMITED)
            val postFixMainStartNs = System.nanoTime()
            val job = launch {
                networkSnapshotFlow(
                    source = source,
                    resumeEvents = resumeEvents,
                    ioDispatcher = ioDispatcher,
                    initialOfflineTimeoutMs = 5_000L,
                ).collect { emissions.send(it) }
            }
            val postFixOpenMainWallNs = System.nanoTime() - postFixMainStartNs
            val listener = withTimeout(2_000) { registeredListener.await() }
            val postFixOpenIpcs = postFixConn.mainThreadIpcCount.get()

            // Seed N = 3 tracked networks off the main thread, then trigger ON_RESUME.
            callbackExecutor.execute {
                for (n in listOf("net-1", "net-2", "net-3")) {
                    listener.onAvailable(n)
                    listener.onCapabilitiesChanged(n, NetworkCapabilitiesInfo(kind = if (n == "net-1") "wifi" else "cellular", validated = true))
                    listener.onLinkPropertiesChanged(n, null)
                }
            }
            withTimeout(2_000) { emissions.receive() }

            val postFixResumeStartNs = System.nanoTime()
            resumeEvents.tryEmit(Unit)
            val postFixResumeMainWallNs = System.nanoTime() - postFixResumeStartNs
            val postFixResumeIpcs = postFixConn.mainThreadIpcCount.get()

            // Deliver 10 rapid callback updates off the main thread.
            callbackExecutor.execute {
                repeat(10) { i ->
                    if (i % 2 == 0) {
                        listener.onCapabilitiesChanged("net-1", NetworkCapabilitiesInfo(kind = "wifi", validated = i % 4 == 0))
                    } else {
                        listener.onLinkPropertiesChanged("net-1", if (i == 9) "dns.final" else "dns.$i")
                    }
                }
            }
            withTimeout(2_000) {
                while (true) {
                    val snapshot = emissions.receive()
                    if (snapshot.privateDnsServer == "dns.final") break
                }
            }
            val postFixTotalMainIpcs = postFixConn.mainThreadIpcCount.get()
            val postFixGetterCalls = postFixConn.getterCallCount.get()
            job.cancelAndJoin()

            assertEquals("post-fix open must execute 0 main-thread IPCs", 0, postFixOpenIpcs)
            assertEquals("post-fix ON_RESUME must execute 0 main-thread IPCs", 0, postFixResumeIpcs)
            assertEquals("post-fix callbacks must execute 0 main-thread IPCs", 0, postFixTotalMainIpcs)
            assertEquals("post-fix callbacks must invoke 0 synchronous getters", 0, postFixGetterCalls)
            assertTrue(
                "post-fix main-thread work (${postFixOpenMainWallNs + postFixResumeMainWallNs}ns) should beat baseline (${baselineMainThreadWallNs}ns)",
                postFixOpenMainWallNs + postFixResumeMainWallNs < baselineMainThreadWallNs,
            )
        } finally {
            ioDispatcher.close()
            ioExecutor.shutdownNow()
            callbackExecutor.shutdownNow()
        }
    }

    // A device in one network, as the tile and the notification see it.
    private fun notificationState(
        screen: Screen,
        selection: ExitSelection,
        alwaysOn: Boolean = false,
        sdkInt: Int = 31,
    ) = notificationState(Vpn(screen.phase, screen.code, listOf(screen)), ExitChoice(FIRST_NETWORK, selection), alwaysOn, sdkInt)

    private fun tilePresentation(
        screen: Screen,
        enrolled: Boolean,
        savedName: String?,
        savedSuffix: String?,
        vpnConsented: Boolean = true,
        exitSelection: ExitSelection = ExitSelection.None,
    ): TilePresentation {
        val vpn = Vpn(screen.phase, screen.code, listOf(screen))
        val saved = listOf(SavedNetwork(FIRST_NETWORK, "pixel-9", savedName, savedSuffix))
        return tilePresentation(vpn, enrolled, networkScreens(vpn, saved), vpnConsented, ExitChoice(FIRST_NETWORK, exitSelection))
    }

    private fun tileClickAction(screen: Screen, enrolled: Boolean, vpnConsented: Boolean) =
        tileClickAction(Vpn(screen.phase, screen.code), if (enrolled) listOf(screen) else emptyList(), enrolled, vpnConsented)
}
