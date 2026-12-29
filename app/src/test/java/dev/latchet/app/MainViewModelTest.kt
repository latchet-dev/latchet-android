package dev.latchet.app

import android.app.Activity
import android.content.Context
import dev.latchet.LatchetException
import dev.latchet.Network
import dev.latchet.NodeStats
import dev.latchet.Peer
import dev.latchet.PeerStatus
import dev.latchet.Status
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class MainViewModelTest {

    @Test fun hasNoArgConstructorAndHoldsNoAndroidContextOrActivityFields() {
        val model = MainViewModel()
        assertEquals(Route.Home, model.route)
        assertNull(model.problem)
        assertEquals(SignIn.Preparing, model.signIn)

        for (field in MainViewModel::class.java.declaredFields) {
            assertFalse(
                "MainViewModel must not hold a Context field: ${field.name}",
                Context::class.java.isAssignableFrom(field.type),
            )
            assertFalse(
                "MainViewModel must not hold an Activity field: ${field.name}",
                Activity::class.java.isAssignableFrom(field.type),
            )
        }
    }

    @Test fun signInTransitionsFromPreparingToCodeToReady() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val approve = CompletableDeferred<SignIn.Ready>()
        val codeShown = CompletableDeferred<Unit>()
        val model = MainViewModel(
            testScope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Default,
            runLogin = { show ->
                show("ABCD-1234")
                codeShown.complete(Unit)
                approve.await()
            },
        )
        try {
            model.problem = R.string.failure
            model.startSignIn()

            assertEquals(Route.Sign(), model.route)
            assertNull(model.problem)
            withTimeout(2000) { codeShown.await() }
            assertEquals(SignIn.Code("ABCD-1234"), model.signIn)

            val grant = SignIn.Ready("latchet1.secret", "pixel-9", "Studio")
            approve.complete(grant)
            withTimeout(2000) {
                while (model.signIn != grant) kotlinx.coroutines.delay(5)
            }
            assertEquals(Route.Sign(), model.route)
            assertEquals(grant, model.signIn)
            assertNull(model.problem)
        } finally {
            scope.cancel()
        }
    }

    @Test fun signInFailureStaysOnSignWithTypedErrorAndSupportsRetry() = runBlocking {
        val cases = listOf(
            LoginException(LoginFailure.DENIED) to R.string.login_denied,
            LoginException(LoginFailure.EXPIRED) to R.string.login_expired,
            LoginException(LoginFailure.NETWORK) to R.string.login_network,
            LoginException(LoginFailure.UNKNOWN) to R.string.login_error,
            IOException("offline") to R.string.login_network,
            IllegalStateException("unexpected") to R.string.login_error,
        )
        for ((error, expectedRes) in cases) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            var attempt = 0
            val grant = SignIn.Ready("latchet1.secret", "pixel-9", "Studio")
            val model = MainViewModel(
                testScope = scope,
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
                runLogin = { show ->
                    if (++attempt == 1) throw error
                    show("ABCD-1234")
                    grant
                },
            )
            try {
                model.startSignIn()
                assertEquals(Route.Sign(), model.route)
                assertNull(model.problem)
                assertEquals(SignIn.Failed(expectedRes), model.signIn)

                // Retrying from SignIn.Failed stays on Route.Sign() and can succeed.
                model.startSignIn()
                assertEquals(Route.Sign(), model.route)
                assertNull(model.problem)
                assertEquals(grant, model.signIn)
            } finally {
                scope.cancel()
            }
        }
    }

    @Test fun tokenErrorReasonClassifiesDeviceAuthErrors() {
        assertEquals(LoginFailure.DENIED, tokenErrorReason("access_denied"))
        assertEquals(LoginFailure.EXPIRED, tokenErrorReason("expired_token"))
        assertEquals(LoginFailure.UNKNOWN, tokenErrorReason("invalid_grant"))
        assertEquals(LoginFailure.UNKNOWN, tokenErrorReason(null))
    }

    @Test fun navigatingAwayFromSignCancelsLoginJobAndResetsState() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val model = MainViewModel(
            testScope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Default,
            runLogin = { show ->
                show("WXYZ-9876")
                started.complete(Unit)
                try {
                    CompletableDeferred<SignIn.Ready>().await()
                } catch (e: CancellationException) {
                    cancelled.complete(Unit)
                    throw e
                }
            },
        )
        try {
            model.startSignIn()
            withTimeout(2000) { started.await() }
            assertEquals(SignIn.Code("WXYZ-9876"), model.signIn)

            model.go(Route.Home)
            withTimeout(2000) { cancelled.await() }
            assertEquals(Route.Home, model.route)
            assertEquals(SignIn.Preparing, model.signIn)
            assertNull(model.problem)
        } finally {
            scope.cancel()
        }
    }

    @Test fun routeAndProblemSurviveAcrossNonSignRoutes() {
        val model = MainViewModel()
        model.problem = R.string.denied
        model.go(Route.Diagnose)
        assertEquals(Route.Diagnose, model.route)
        assertEquals(R.string.denied, model.problem)

        model.go(Route.ExitNode)
        assertEquals(Route.ExitNode, model.route)
        assertEquals(1, Route.ExitNode.depth)
        assertEquals(R.string.denied, model.problem)

        model.go(Route.Scan())
        assertEquals(Route.Scan(), model.route)
        assertEquals(R.string.denied, model.problem)

        model.go(Route.Home)
        assertEquals(Route.Home, model.route)
        assertEquals(R.string.denied, model.problem)
    }

    @Test fun leavingSignClearsItsError() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val model = MainViewModel(
            testScope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            runLogin = { SignIn.Ready("latchet1.secret", "pixel-9", "Studio") },
        )
        try {
            model.startSignIn()
            model.problem = R.string.denied
            model.go(Route.Home)
            assertNull(model.problem)
        } finally {
            scope.cancel()
        }
    }

    @Test fun peerProbeValidatesPortAndNodeAndCompletesWithElapsedTime() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var clock = 1000L
        val model = MainViewModel(
            testScope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            nowMs = { clock },
        )
        try {
            model.go(Route.Peer("peer-1"))
            model.updatePort("peer-1", "a2b2c")
            assertEquals("22", model.peerProbe.port)

            // Non-active peer key update is ignored.
            model.updatePort("peer-other", "8080")
            assertEquals("22", model.peerProbe.port)

            // Invalid port fails without starting probe.
            model.updatePort("peer-1", "70000")
            assertFalse(model.startProbeWith("peer-1") { _, _ -> })
            assertEquals(ProbeOutcome.Message(R.string.port_invalid), model.peerProbe.outcome)
            assertFalse(model.peerProbe.testing)

            // Null dial (VPN off) fails with dial_off.
            model.updatePort("peer-1", "22")
            assertFalse(model.startProbeWith("peer-1", null))
            assertEquals(ProbeOutcome.Message(R.string.dial_off), model.peerProbe.outcome)
            assertFalse(model.peerProbe.testing)

            // Valid probe succeeds and records elapsed time.
            assertTrue(model.startProbeWith("peer-1") { _, _ -> clock += 42L })
            assertFalse(model.peerProbe.testing)
            assertEquals(ProbeOutcome.Reachable(22, 42L), model.peerProbe.outcome)
        } finally {
            scope.cancel()
        }
    }

    @Test fun testServicePortPopulatesPortAndRunsProbeImmediately() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var clock = 500L
        var dialedTarget: String? = null
        var dialedPort: Int? = null
        val model = MainViewModel(
            testScope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            nowMs = { clock },
        )
        try {
            model.go(Route.Peer("peer-1"))

            // Non-active peer key is ignored.
            assertFalse(model.testServicePortWith("peer-other", 443) { _, _ -> })
            assertEquals("", model.peerProbe.port)

            // Null dial (VPN off) populates port and reports dial_off.
            assertFalse(model.testServicePortWith("peer-1", 443, null))
            assertEquals("443", model.peerProbe.port)
            assertEquals(ProbeOutcome.Message(R.string.dial_off), model.peerProbe.outcome)
            assertFalse(model.peerProbe.testing)

            // Valid dial populates port, runs immediately, and records reachability.
            assertTrue(model.testServicePortWith("peer-1", 22) { target, port ->
                dialedTarget = target
                dialedPort = port
                clock += 14L
            })
            assertEquals("22", model.peerProbe.port)
            assertEquals("peer-1", dialedTarget)
            assertEquals(22, dialedPort)
            assertFalse(model.peerProbe.testing)
            assertEquals(ProbeOutcome.Reachable(22, 14L), model.peerProbe.outcome)
        } finally {
            scope.cancel()
        }
    }

    @Test fun leavingPeerOrSwitchingPeerCancelsInFlightProbeAndResetsState() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val probeStarted = CompletableDeferred<Unit>()
        val probeCancelled = CompletableDeferred<Unit>()
        val model = MainViewModel(
            testScope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Default,
            nowMs = { 0L },
        )
        try {
            model.go(Route.Peer("peer-a"))
            model.updatePort("peer-a", "443")
            assertTrue(model.startProbeWith("peer-a") { _, _ ->
                probeStarted.complete(Unit)
                try {
                    CompletableDeferred<Unit>().await()
                } catch (e: CancellationException) {
                    probeCancelled.complete(Unit)
                    throw e
                }
            })
            withTimeout(2000) { probeStarted.await() }
            assertTrue(model.peerProbe.testing)

            // Navigating to the same peer preserves in-flight probe state.
            model.go(Route.Peer("peer-a"))
            assertTrue(model.peerProbe.testing)
            assertEquals("443", model.peerProbe.port)

            // Navigating to a different peer cancels the probe and resets state.
            model.go(Route.Peer("peer-b"))
            withTimeout(2000) { probeCancelled.await() }
            assertEquals(PeerProbeState(key = "peer-b"), model.peerProbe)

            // Leaving Route.Peer clears peerProbe completely.
            model.updatePort("peer-b", "80")
            model.go(Route.Home)
            assertEquals(PeerProbeState(), model.peerProbe)
        } finally {
            scope.cancel()
        }
    }

    @Test fun forgetKeepsRunningInTheModelUntilTheTunnelIsIdle() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val model = MainViewModel(testScope = scope, mainDispatcher = Dispatchers.Unconfined)
        val screens = MutableStateFlow(Vpn(phase = Phase.CONNECTED))
        var stopped = 0
        var deleted = 0
        try {
            val stop = { stopped++; screens.value = screens.value.copy(phase = Phase.STOPPING) }
            model.forgetNetwork(screens, stop) { deleted++; false }
            model.forgetNetwork(screens, stop) { deleted++; false }
            assertTrue(model.forgetting)
            assertEquals(1, stopped)
            assertEquals(0, deleted)
            screens.value = Vpn()
            assertEquals(1, deleted)
            assertFalse(model.forgetting)
            assertEquals(R.string.forget_failed, model.problem)
        } finally {
            scope.cancel()
        }
    }

    @Test fun probePortMapsLatchetAndGenericErrorsToResourceBackedOutcomes() = runBlocking {
        val cases = listOf(
            "port_not_published" to ProbeOutcome.Message(R.string.dial_not_published),
            "service_unavailable" to ProbeOutcome.Message(R.string.dial_unavailable),
            "policy_denied" to ProbeOutcome.Message(R.string.dial_denied),
            "peer_paused" to ProbeOutcome.Message(R.string.dial_paused),
            "peer_unreachable" to ProbeOutcome.Message(R.string.dial_unreachable),
            "timeout" to ProbeOutcome.Message(R.string.dial_unreachable),
            "not_running" to ProbeOutcome.Message(R.string.dial_off),
            "weird_error" to ProbeOutcome.Message(R.string.dial_failed),
        )
        for ((code, expected) in cases) {
            val actual = probePort(
                dial = { _, _ -> throw LatchetException(1, code, "failed", "") },
                key = "peer-1",
                port = 22,
                nowMs = { 0L },
            )
            assertEquals(code, expected, actual)
            assertFalse(actual.good)
        }

        val generic = probePort(
            dial = { _, _ -> throw IllegalStateException("closed") },
            key = "peer-1",
            port = 22,
            nowMs = { 0L },
        )
        assertEquals(ProbeOutcome.Message(R.string.dial_off), generic)
        assertFalse(generic.good)
    }

    @Test fun peerFilterUpdatesAndSurvivesNavigationToPeerAndBack() {
        val model = MainViewModel()
        assertEquals(PeerFilter(), model.peerFilter)

        model.updatePeerQuery("prod")
        model.toggleOnlineOnly()
        assertEquals(
            PeerFilter(query = "prod", onlineOnly = true),
            model.peerFilter,
        )

        // Round-trip navigation to Route.Peer preserves search and filter selections.
        model.go(Route.Peer("peer-1"))
        model.go(Route.Home)
        assertEquals(
            PeerFilter(query = "prod", onlineOnly = true),
            model.peerFilter,
        )

        // Toggling onlineOnly off and clearing resets everything.
        model.toggleOnlineOnly()
        assertFalse(model.peerFilter.onlineOnly)
        model.clearPeerFilter()
        assertEquals(PeerFilter(), model.peerFilter)
    }

    @Test fun forgettingOneOfSeveralNetworksLeavesTheVpnOn() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val model = MainViewModel(testScope = scope, mainDispatcher = Dispatchers.Unconfined)
        val vpn = MutableStateFlow(Vpn(phase = Phase.CONNECTED))
        val order = mutableListOf<String>()
        try {
            model.forgetNetwork(vpn, { order += "stop" }, { order += "leave" }) { order += "delete"; true }
            assertEquals(listOf("leave", "delete"), order)

            // Without a running VPN there is no network to take off it.
            order.clear()
            vpn.value = Vpn()
            model.forgetNetwork(vpn, { order += "stop" }, { order += "leave" }) { order += "delete"; true }
            assertEquals(listOf("delete"), order)
        } finally {
            scope.cancel()
        }
    }

    @Test fun backLeadsToThePageADeviceOrAScanWasOpenedFrom() {
        val model = MainViewModel()
        val peer = PeerStatus(Peer(name = "db", key = "db-key", ip6 = "", tags = emptyList()), true, null, null)

        model.go(Route.Network("2"))
        model.updatePeerQuery("db")
        model.openPeer(peer, "2")
        assertEquals(Route.Peer("db-key", "2", Route.Network("2")), model.route)
        model.back()
        assertEquals(Route.Network("2"), model.route)
        assertEquals("db", model.peerFilter.query)

        // What was typed for one network means nothing in another.
        model.go(Route.Network(FIRST_NETWORK))
        assertEquals("", model.peerFilter.query)
        model.back()
        assertEquals(Route.Home, model.route)

        model.openPeer(peer)
        model.back()
        assertEquals(Route.Home, model.route)

        model.go(Route.Scan(Route.Add))
        model.back()
        assertEquals(Route.Add, model.route)
        model.back()
        assertEquals(Route.Home, model.route)
    }

    @Test fun forgetNetworkResetsPeerFilterOnSuccessOnly() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val model = MainViewModel(testScope = scope, mainDispatcher = Dispatchers.Unconfined)
        val screens = MutableStateFlow(Vpn(phase = Phase.OFFLINE))
        try {
            model.updatePeerQuery("api")
            model.toggleOnlineOnly()
            val active = PeerFilter(query = "api", onlineOnly = true)
            assertEquals(active, model.peerFilter)

            // Failed forget keeps current filter state.
            model.forgetNetwork(screens, stop = {}, delete = { false })
            assertEquals(R.string.forget_failed, model.problem)
            assertEquals(active, model.peerFilter)

            // Successful forget resets filter state.
            model.forgetNetwork(screens, stop = {}, delete = { true })
            assertNull(model.problem)
            assertEquals(PeerFilter(), model.peerFilter)
        } finally {
            scope.cancel()
        }
    }

    @Test fun peerSnapshotRetainsAcrossDisconnectAndResetsOnRouteChange() {
        val model = MainViewModel()
        val peerA = PeerStatus(
            peer = Peer(key = "peer-a", name = "studio-mac", ip6 = "fd00::1", tags = listOf("dev", "ssh")),
            online = true,
            path = "direct",
            rttMs = 12L,
        )
        val peerAUpdated = peerA.copy(
            peer = peerA.peer.copy(name = "studio-mac-pro", tags = listOf("prod")),
            rttMs = 8L,
        )
        val peerB = PeerStatus(
            peer = Peer(key = "peer-b", name = "build-box", ip6 = "fd00::2"),
            online = true,
            path = "relay",
            rttMs = 35L,
        )

        model.openPeer(peerA)
        assertEquals(Route.Peer("peer-a"), model.route)
        assertEquals(peerA, model.peerSnapshot)

        // Live peer list updates refresh the cached snapshot.
        model.syncPeerSnapshot(listOf(peerAUpdated, peerB))
        assertEquals(peerAUpdated, model.peerSnapshot)

        // Disconnect clears screen.peers, but the cached snapshot stays intact.
        model.syncPeerSnapshot(emptyList())
        assertEquals(peerAUpdated, model.peerSnapshot)

        // Re-navigating to the same peer preserves the snapshot.
        model.go(Route.Peer("peer-a"))
        assertEquals(peerAUpdated, model.peerSnapshot)

        // Switching to a different peer clears the previous snapshot until synced.
        model.go(Route.Peer("peer-b"))
        assertNull(model.peerSnapshot)
        model.syncPeerSnapshot(listOf(peerB))
        assertEquals(peerB, model.peerSnapshot)

        // Leaving Route.Peer clears the snapshot.
        model.go(Route.Home)
        assertNull(model.peerSnapshot)
        model.syncPeerSnapshot(listOf(peerA))
        assertNull(model.peerSnapshot)
    }

    @Test fun resolvePeerPageStateDistinguishesLiveDisconnectedReconnectingAndUnavailable() {
        val peer = PeerStatus(
            peer = Peer(key = "peer-1", name = "studio-mac", ip6 = "fd00::1", tags = listOf("ssh")),
            online = true,
            path = "direct",
            rttMs = 15L,
        )
        val otherPeer = PeerStatus(
            peer = Peer(key = "peer-2", name = "other-box", ip6 = "fd00::2"),
            online = true,
            path = "relay",
            rttMs = 40L,
        )

        // Live peer data takes precedence.
        val live = resolvePeerPageState(
            key = "peer-1",
            screen = Screen(phase = Phase.CONNECTED, peers = listOf(peer)),
            snapshot = null,
            hasSavedNetwork = true,
        )
        assertEquals(PeerPageState.Live(peer), live)
        assertEquals("studio-mac", peerTitle(live, "Device"))

        // VPN offline with saved network shows disconnected fallback with Reconnect enabled.
        val disconnected = resolvePeerPageState(
            key = "peer-1",
            screen = Screen(phase = Phase.OFFLINE, peers = emptyList()),
            snapshot = peer,
            hasSavedNetwork = true,
        )
        assertEquals(
            PeerPageState.Fallback(snapshot = peer, kind = PeerFallbackKind.DISCONNECTED, canReconnect = true),
            disconnected,
        )
        assertEquals("studio-mac", peerTitle(disconnected, "Device"))

        // Transient VPN error with saved network still allows Reconnect.
        val transientError = resolvePeerPageState(
            key = "peer-1",
            screen = Screen(phase = Phase.ERROR, code = "timeout", peers = emptyList()),
            snapshot = peer,
            hasSavedNetwork = true,
        )
        assertEquals(
            PeerPageState.Fallback(snapshot = peer, kind = PeerFallbackKind.DISCONNECTED, canReconnect = true),
            transientError,
        )

        // Errors requiring forget hide Reconnect.
        for (code in listOf("node_removed", "node_expired")) {
            val mustForget = resolvePeerPageState(
                key = "peer-1",
                screen = Screen(phase = Phase.ERROR, code = code, peers = emptyList()),
                snapshot = peer,
                hasSavedNetwork = true,
            )
            assertEquals(
                PeerPageState.Fallback(snapshot = peer, kind = PeerFallbackKind.DISCONNECTED, canReconnect = false),
                mustForget,
            )
        }

        // Forgotten network hides Reconnect.
        val noSaved = resolvePeerPageState(
            key = "peer-1",
            screen = Screen(phase = Phase.OFFLINE, peers = emptyList()),
            snapshot = peer,
            hasSavedNetwork = false,
        )
        assertEquals(
            PeerPageState.Fallback(snapshot = peer, kind = PeerFallbackKind.DISCONNECTED, canReconnect = false),
            noSaved,
        )

        // Stopping VPN is not idle, so Reconnect stays hidden.
        val stopping = resolvePeerPageState(
            key = "peer-1",
            screen = Screen(phase = Phase.STOPPING, peers = emptyList()),
            snapshot = peer,
            hasSavedNetwork = true,
        )
        assertEquals(
            PeerPageState.Fallback(snapshot = peer, kind = PeerFallbackKind.DISCONNECTED, canReconnect = false),
            stopping,
        )

        // Reconnecting VPN shows RECONNECTING fallback without Reconnect button.
        val reconnecting = resolvePeerPageState(
            key = "peer-1",
            screen = Screen(phase = Phase.CONNECTING, peers = emptyList()),
            snapshot = peer,
            hasSavedNetwork = true,
        )
        assertEquals(
            PeerPageState.Fallback(snapshot = peer, kind = PeerFallbackKind.RECONNECTING, canReconnect = false),
            reconnecting,
        )

        // Connected VPN where peer is missing shows UNAVAILABLE fallback without Reconnect button.
        val unavailable = resolvePeerPageState(
            key = "peer-1",
            screen = Screen(phase = Phase.CONNECTED, peers = listOf(otherPeer)),
            snapshot = peer,
            hasSavedNetwork = true,
        )
        assertEquals(
            PeerPageState.Fallback(snapshot = peer, kind = PeerFallbackKind.UNAVAILABLE, canReconnect = false),
            unavailable,
        )

        // Mismatched snapshot key is ignored and title falls back to generic label.
        val noMatch = resolvePeerPageState(
            key = "peer-1",
            screen = Screen(phase = Phase.OFFLINE, peers = emptyList()),
            snapshot = otherPeer,
            hasSavedNetwork = true,
        )
        assertEquals(
            PeerPageState.Fallback(snapshot = null, kind = PeerFallbackKind.DISCONNECTED, canReconnect = true),
            noMatch,
        )
        assertEquals("Device", peerTitle(noMatch, "Device"))
    }

    @Test fun reconnectWithoutPendingJoinStaysOnPeerAndExitNodeRoutes() {
        assertFalse(shouldReturnHomeOnConnect(Route.Peer("peer-1"), hasPendingJoin = false))
        assertTrue(shouldReturnHomeOnConnect(Route.Peer("peer-1"), hasPendingJoin = true))
        assertFalse(shouldReturnHomeOnConnect(Route.ExitNode, hasPendingJoin = false))
        assertTrue(shouldReturnHomeOnConnect(Route.ExitNode, hasPendingJoin = true))
        assertTrue(shouldReturnHomeOnConnect(Route.Home, hasPendingJoin = false))
        assertTrue(shouldReturnHomeOnConnect(Route.Diagnose, hasPendingJoin = false))
        assertTrue(shouldReturnHomeOnConnect(Route.Sign(), hasPendingJoin = true))
        assertTrue(shouldReturnHomeOnConnect(Route.Scan(), hasPendingJoin = false))
    }

    @Test fun offlineProbeProducesDialOffWhileSnapshotIsPreserved() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val model = MainViewModel(
            testScope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            nowMs = { 0L },
        )
        val peer = PeerStatus(
            peer = Peer(key = "peer-1", name = "studio-mac", ip6 = "fd00::1", tags = listOf("ssh")),
            online = true,
            path = "direct",
            rttMs = 10L,
        )
        try {
            model.openPeer(peer)
            model.updatePort("peer-1", "22")

            // VPN drops and peers list empties.
            val disconnectedScreen = Screen(phase = Phase.OFFLINE, peers = emptyList())
            model.syncPeerSnapshot(disconnectedScreen.peers)

            // Snapshot remains available for fallback rendering.
            val fallback = resolvePeerPageState(
                key = "peer-1",
                screen = disconnectedScreen,
                snapshot = model.peerSnapshot,
                hasSavedNetwork = true,
            )
            assertEquals(
                PeerPageState.Fallback(snapshot = peer, kind = PeerFallbackKind.DISCONNECTED, canReconnect = true),
                fallback,
            )

            // Probing while disconnected (null dial) yields R.string.dial_off without losing snapshot.
            assertFalse(model.startProbeWith("peer-1", null))
            assertEquals(ProbeOutcome.Message(R.string.dial_off), model.peerProbe.outcome)
            assertEquals(peer, model.peerSnapshot)

            // Probing when tunnel closes mid-flight also yields R.string.dial_off.
            assertTrue(model.startProbeWith("peer-1") { _, _ ->
                throw LatchetException(1, "not_running", "stopped", "")
            })
            assertEquals(ProbeOutcome.Message(R.string.dial_off), model.peerProbe.outcome)
            assertEquals(peer, model.peerSnapshot)

            // Reconnecting clears stale dial_off once the peer is live again.
            model.syncPeerSnapshot(listOf(peer))
            assertNull(model.peerProbe.outcome)
        } finally {
            scope.cancel()
        }
    }

    @Test fun probeOutcomeClearsWhenPeerStopsBeingLiveAndStaysClearedAfterReconnect() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var clock = 100L
        val model = MainViewModel(
            testScope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            nowMs = { clock },
        )
        val peer = PeerStatus(
            peer = Peer(key = "peer-1", name = "studio-mac", ip6 = "fd00::1", tags = listOf("ssh")),
            online = true,
            path = "direct",
            rttMs = 10L,
        )
        val otherPeer = PeerStatus(
            peer = Peer(key = "peer-2", name = "build-box", ip6 = "fd00::2"),
            online = true,
            path = "relay",
            rttMs = 25L,
        )
        try {
            model.openPeer(peer)
            model.updatePort("peer-1", "22")
            assertTrue(model.startProbeWith("peer-1") { _, _ -> clock += 15L })
            assertEquals(ProbeOutcome.Reachable(22, 15L), model.peerProbe.outcome)

            // Turning VPN off clears the previous green outcome while preserving port and snapshot.
            model.syncPeerSnapshot(emptyList())
            assertNull(model.peerProbe.outcome)
            assertFalse(model.peerProbe.testing)
            assertEquals("22", model.peerProbe.port)
            assertEquals(peer, model.peerSnapshot)

            // Reconnecting does not resurrect the old outcome.
            model.syncPeerSnapshot(listOf(peer))
            assertNull(model.peerProbe.outcome)

            // Run a fresh probe while live, then remove the peer while VPN remains connected.
            assertTrue(model.startProbeWith("peer-1") { _, _ -> clock += 20L })
            assertEquals(ProbeOutcome.Reachable(22, 20L), model.peerProbe.outcome)
            model.syncPeerSnapshot(listOf(otherPeer))
            assertNull(model.peerProbe.outcome)
            assertFalse(model.peerProbe.testing)
            assertEquals(peer, model.peerSnapshot)
        } finally {
            scope.cancel()
        }
    }

    @Test fun probeFinishingAfterPeerStopsBeingLiveIsIgnored() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var clock = 500L
        val model = MainViewModel(
            testScope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            nowMs = { clock },
        )
        val peer = PeerStatus(
            peer = Peer(key = "peer-1", name = "studio-mac", ip6 = "fd00::1"),
            online = true,
            path = "direct",
            rttMs = 10L,
        )
        try {
            model.openPeer(peer)
            model.updatePort("peer-1", "443")

            // Simulate a blocking dial whose result returns after the peer stops being live.
            assertTrue(model.startProbeWith("peer-1") { _, _ ->
                clock += 30L
                model.syncPeerSnapshot(emptyList())
            })
            assertFalse(model.peerProbe.testing)
            assertNull(model.peerProbe.outcome)
            assertEquals("443", model.peerProbe.port)
        } finally {
            scope.cancel()
        }
    }

    @Test fun peerFallbackErrorShowsDeclinedPermissionAndScreenErrors() {
        val offline = Screen(phase = Phase.OFFLINE)
        val timeout = Screen(phase = Phase.ERROR, code = "timeout")
        val connecting = Screen(phase = Phase.CONNECTING)
        val connected = Screen(phase = Phase.CONNECTED)

        assertEquals(R.string.denied, peerFallbackError(PeerFallbackKind.DISCONNECTED, offline, R.string.denied))
        assertEquals(R.string.denied, peerFallbackError(PeerFallbackKind.DISCONNECTED, timeout, R.string.denied))
        assertEquals(R.string.failure, peerFallbackError(PeerFallbackKind.DISCONNECTED, timeout, null))
        assertNull(peerFallbackError(PeerFallbackKind.DISCONNECTED, offline, null))
        assertNull(peerFallbackError(PeerFallbackKind.RECONNECTING, connecting, R.string.denied))
        assertNull(peerFallbackError(PeerFallbackKind.UNAVAILABLE, connected, R.string.denied))
    }

    @Test fun peerPingStreamsTenProbesTracksLatencyAndPathUpgradeAndRefreshes() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var clock = 1000L
        var refreshes = 0
        val waits = mutableListOf<Long>()
        val peer = PeerStatus(
            peer = Peer(key = "peer-1", name = "home-server", ip6 = "fd00::1"),
            online = true,
            path = "relay",
            rttMs = 40L,
        )
        val model = MainViewModel(
            testScope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            nowMs = { clock },
        )
        try {
            model.openPeer(peer)
            var count = 0
            var livePath: String? = "relay"
            val started = model.startPingWith(
                key = "peer-1",
                ping = {
                    count++
                    clock += if (count <= 2) 40L else 20L
                    // Simulate probe 3 moving the connection to direct before async refresh completes.
                    livePath = if (count <= 2) "relay" else "direct"
                },
                pathOf = {
                    clock += 5L // Status read time must not be counted in ping elapsedMs.
                    livePath
                },
                refresh = { refreshes++ },
                wait = { ms -> waits += ms },
            )
            assertTrue(started)
            assertTrue(model.peerPing.open)
            assertFalse(model.peerPing.running)
            assertEquals(PING_COUNT, model.peerPing.sent)
            assertEquals(PING_COUNT, refreshes)
            assertEquals(PING_COUNT - 1, waits.size)
            assertTrue(waits.all { it == PING_INTERVAL_MS })
            assertEquals(PING_COUNT, model.peerPing.probes.size)
            // Probes are stored newest-first; probe 3 must already record "direct" despite stale snapshot.
            assertEquals(10, model.peerPing.probes.first().index)
            assertEquals(1, model.peerPing.probes.last().index)
            assertEquals(
                listOf("direct", "direct", "direct", "direct", "direct", "direct", "direct", "direct", "relay", "relay"),
                model.peerPing.probes.map { it.path },
            )
            assertEquals(20L, model.peerPing.latestMs)
            assertEquals(24L, model.peerPing.avgMs)
            assertEquals(1f, model.peerPing.progress, 0.001f)
            assertNull(model.peerPing.errorRes)
        } finally {
            scope.cancel()
        }
    }

    @Test fun peerPingKeepsProbeWhenStatusReadFailsAndDoesNotPatchRowsInSyncPeerSnapshot() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var clock = 500L
        val peer = PeerStatus(
            peer = Peer(key = "peer-1", name = "home-server", ip6 = "fd00::1"),
            online = true,
            path = null,
            rttMs = null,
        )
        val model = MainViewModel(
            testScope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            nowMs = { clock },
        )
        try {
            model.openPeer(peer)
            var calls = 0
            assertTrue(model.startPingWith(
                key = "peer-1",
                ping = {
                    calls++
                    clock += 15L
                },
                pathOf = { throw IllegalStateException("status failed") },
                wait = { model.stopPing() },
            ))
            assertEquals(1, calls)
            assertEquals(1, model.peerPing.probes.size)
            assertEquals(PeerPingProbe(index = 1, elapsedMs = 15L, path = null), model.peerPing.probes.first())

            // Later snapshot updates must not retroactively patch recorded probe rows.
            model.syncPeerSnapshot(listOf(peer.copy(path = "direct", rttMs = 15L)))
            assertNull(model.peerPing.probes.first().path)
        } finally {
            scope.cancel()
        }
    }

    @Test fun peerPingMapsErrorsAndStopsOnDisconnectedVpn() = runBlocking {
        assertEquals(R.string.dial_paused, pingErrorMessage(LatchetException(1, "peer_paused", "paused", "")))
        assertEquals(R.string.dial_unreachable, pingErrorMessage(LatchetException(1, "peer_unreachable", "down", "")))
        assertEquals(R.string.ping_timeout, pingErrorMessage(LatchetException(3, "timeout", "timed out", "")))
        assertEquals(R.string.dial_off, pingErrorMessage(LatchetException(1, "not_running", "off", "")))
        assertEquals(R.string.dial_off, pingErrorMessage(LatchetException(1, "cancelled", "cancelled", "")))
        assertEquals(R.string.dial_failed, pingErrorMessage(LatchetException(1, "weird", "failed", "")))
        assertEquals(R.string.dial_off, pingErrorMessage(IllegalStateException("closed")))

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val model = MainViewModel(
            testScope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            nowMs = { 0L },
        )
        try {
            model.go(Route.Peer("peer-1"))

            // Null ping (VPN off) opens sheet with dial_off and runs no native probe.
            assertFalse(model.startPingWith("peer-1", null))
            assertTrue(model.peerPing.open)
            assertFalse(model.peerPing.running)
            assertEquals(R.string.dial_off, model.peerPing.errorRes)
            assertTrue(model.peerPing.probes.isEmpty())

            // Timeout and peer_paused are recorded per probe; not_running stops the loop early.
            var calls = 0
            assertTrue(model.startPingWith(
                key = "peer-1",
                ping = {
                    when (++calls) {
                        1 -> throw LatchetException(3, "timeout", "timed out", "")
                        2 -> throw LatchetException(1, "peer_paused", "paused", "")
                        else -> throw LatchetException(1, "not_running", "stopped", "")
                    }
                },
                wait = {},
            ))
            assertEquals(3, calls)
            assertFalse(model.peerPing.running)
            assertEquals(3, model.peerPing.sent)
            assertEquals(
                listOf(R.string.dial_off, R.string.dial_paused, R.string.ping_timeout),
                model.peerPing.probes.map { it.errorRes },
            )
            assertNull(model.peerPing.latestMs)
            assertNull(model.peerPing.avgMs)
        } finally {
            scope.cancel()
        }
    }

    @Test fun peerPingCancelsOnStopDismissNavigationAndPeerLoss() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val model = MainViewModel(
            testScope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Default,
            nowMs = { 0L },
        )
        val peerA = PeerStatus(Peer(key = "peer-a", name = "alpha", ip6 = "fd00::1"), online = true, path = "direct", rttMs = 10L)
        try {
            // 1. Stop cancels active ping but keeps sheet open with results so far.
            model.openPeer(peerA)
            val started1 = CompletableDeferred<Unit>()
            val cancelled1 = CompletableDeferred<Unit>()
            assertTrue(model.startPingWith(
                key = "peer-a",
                ping = {
                    started1.complete(Unit)
                    try {
                        CompletableDeferred<Unit>().await()
                    } catch (e: CancellationException) {
                        cancelled1.complete(Unit)
                        throw e
                    }
                },
            ))
            withTimeout(2000) { started1.await() }
            assertTrue(model.peerPing.open)
            assertTrue(model.peerPing.running)

            model.stopPing()
            withTimeout(2000) { cancelled1.await() }
            assertTrue(model.peerPing.open)
            assertFalse(model.peerPing.running)

            // 2. Dismiss cancels active ping and closes the sheet.
            val started2 = CompletableDeferred<Unit>()
            val cancelled2 = CompletableDeferred<Unit>()
            assertTrue(model.startPingWith(
                key = "peer-a",
                ping = {
                    started2.complete(Unit)
                    try {
                        CompletableDeferred<Unit>().await()
                    } catch (e: CancellationException) {
                        cancelled2.complete(Unit)
                        throw e
                    }
                },
            ))
            withTimeout(2000) { started2.await() }
            model.dismissPing()
            withTimeout(2000) { cancelled2.await() }
            assertFalse(model.peerPing.open)
            assertFalse(model.peerPing.running)

            // 3. Losing the live peer cancels ping and clears state.
            val started3 = CompletableDeferred<Unit>()
            val cancelled3 = CompletableDeferred<Unit>()
            assertTrue(model.startPingWith(
                key = "peer-a",
                ping = {
                    started3.complete(Unit)
                    try {
                        CompletableDeferred<Unit>().await()
                    } catch (e: CancellationException) {
                        cancelled3.complete(Unit)
                        throw e
                    }
                },
            ))
            withTimeout(2000) { started3.await() }
            model.syncPeerSnapshot(emptyList())
            withTimeout(2000) { cancelled3.await() }
            assertFalse(model.peerPing.open)
            assertFalse(model.peerPing.running)
            assertTrue(model.peerPing.probes.isEmpty())

            // 4. Switching peers or leaving PeerPage cancels ping and clears stale state.
            model.syncPeerSnapshot(listOf(peerA))
            val started4 = CompletableDeferred<Unit>()
            val cancelled4 = CompletableDeferred<Unit>()
            assertTrue(model.startPingWith(
                key = "peer-a",
                ping = {
                    started4.complete(Unit)
                    try {
                        CompletableDeferred<Unit>().await()
                    } catch (e: CancellationException) {
                        cancelled4.complete(Unit)
                        throw e
                    }
                },
            ))
            withTimeout(2000) { started4.await() }
            model.go(Route.Peer("peer-b"))
            withTimeout(2000) { cancelled4.await() }
            assertEquals(PeerPingState(key = "peer-b"), model.peerPing)

            model.go(Route.Home)
            assertEquals(PeerPingState(), model.peerPing)
        } finally {
            scope.cancel()
        }
    }

    private fun testStatus(
        networkId: String,
        peerKey: String,
        path: String?,
        rttMs: Long? = 20L,
        mapVersion: Long = 1L,
    ) = Status(
        state = "registered",
        nodeId = "self-$networkId",
        name = "pixel",
        ip6 = "fd00::10",
        network = Network(id = networkId, suffix = "$networkId.internal", name = "Net $networkId"),
        mapVersion = mapVersion,
        peers = listOf(
            PeerStatus(
                peer = Peer(key = peerKey, name = "home-server", ip6 = "fd00::1"),
                online = true,
                path = path,
                rttMs = rttMs,
            ),
        ),
        stats = NodeStats(0, 0, 0, 0, 0),
        attempt = 0,
        delayMs = 0,
        code = null,
    )

    @Test fun peerPingReadsStatusOncePerProbeAndDeliversSameSnapshotToCallback() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var clock = 1000L
        val peer = PeerStatus(
            peer = Peer(key = "peer-1", name = "home-server", ip6 = "fd00::1"),
            online = true,
            path = "relay",
            rttMs = 40L,
        )
        val model = MainViewModel(
            testScope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            nowMs = { clock },
        )
        val refreshEvents = AtomicInteger(0)
        val refreshCollector = launch(Dispatchers.Unconfined) {
            Connection.refreshRequests.collect { refreshEvents.incrementAndGet() }
        }
        try {
            model.openPeer(peer)
            var pingCalls = 0
            var statusCalls = 0
            val created = mutableListOf<Status>()
            val delivered = mutableListOf<Pair<String, Status>>()

            val started = model.startPingWith(
                key = "peer-1",
                ping = {
                    pingCalls++
                    clock += if (pingCalls <= 2) 40L else 20L
                },
                statusOf = {
                    statusCalls++
                    clock += 5L // Status read time must not be counted in elapsedMs.
                    val path = if (statusCalls <= 2) "relay" else "direct"
                    testStatus("net-1", "peer-1", path, mapVersion = statusCalls.toLong()).also { created += it }
                },
                onStatus = { status -> delivered += "net-1" to status },
                wait = {},
            )

            assertTrue(started)
            assertEquals(PING_COUNT, pingCalls)
            assertEquals(PING_COUNT, statusCalls)
            assertEquals(PING_COUNT, delivered.size)
            assertEquals(0, refreshEvents.get())
            for (i in 0 until PING_COUNT) {
                assertEquals("net-1", delivered[i].first)
                assertSame("Probe ${i + 1} must hand off the exact Status snapshot", created[i], delivered[i].second)
            }
            assertEquals(
                listOf("direct", "direct", "direct", "direct", "direct", "direct", "direct", "direct", "relay", "relay"),
                model.peerPing.probes.map { it.path },
            )
            assertEquals(20L, model.peerPing.latestMs)
            assertEquals(24L, model.peerPing.avgMs)

            // Failed ping or failed status read must not invoke onStatus.
            delivered.clear()
            var failProbeCalls = 0
            assertTrue(model.startPingWith(
                key = "peer-1",
                ping = {
                    if (++failProbeCalls == 1) throw LatchetException(3, "timeout", "timed out", "")
                    clock += 12L
                },
                statusOf = { throw IllegalStateException("status failed") },
                onStatus = { status -> delivered += "net-1" to status },
                wait = { if (failProbeCalls >= 2) model.stopPing() },
            ))
            assertTrue(delivered.isEmpty())
            assertEquals(2, model.peerPing.probes.size)
            assertEquals(PeerPingProbe(index = 2, elapsedMs = 12L, path = null), model.peerPing.probes[0])
            assertEquals(PeerPingProbe(index = 1, errorRes = R.string.ping_timeout), model.peerPing.probes[1])
        } finally {
            refreshCollector.cancel()
            scope.cancel()
        }
    }

    @Test fun peerPingAcrossEightActiveNetworksPerformsTenStatusCallsAndTenPublishes() = runBlocking {
        val networkIds = (1..MAX_NETWORKS).map { "net-$it" }
        val targetNetwork = networkIds.first()
        val uiVisible = MutableStateFlow(true)
        val screenInteractive = MutableStateFlow(true)
        val statusCalls = ConcurrentHashMap<String, AtomicInteger>()
        networkIds.forEach { statusCalls[it] = AtomicInteger(0) }
        val publishCalls = AtomicInteger(0)
        val initialDone = networkIds.associateWith { CompletableDeferred<Unit>() }
        val globalWakeDone = networkIds.associateWith { CompletableDeferred<Unit>() }

        val monitorJobs = networkIds.map { id ->
            launch {
                monitorStatus(
                    uiVisible = uiVisible,
                    screenInteractive = screenInteractive,
                    nativeEvents = emptyFlow(),
                    refreshRequests = Connection.refreshRequests.forNetwork(id),
                    wait = { awaitCancellation() },
                ) {
                    val count = statusCalls.getValue(id).incrementAndGet()
                    publishCalls.incrementAndGet()
                    if (count == 1) initialDone.getValue(id).complete(Unit)
                    if (count == 2) globalWakeDone.getValue(id).complete(Unit)
                }
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val model = MainViewModel(
            testScope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            nowMs = { 1000L },
        )
        val peer = PeerStatus(
            peer = Peer(key = "peer-1", name = "home-server", ip6 = "fd00::1"),
            online = true,
            path = "relay",
            rttMs = 30L,
        )
        Connection.applyStatus = { id, status ->
            if (id in networkIds && phase(status.state) != Phase.ERROR) {
                publishCalls.incrementAndGet()
            }
        }
        try {
            withTimeout(5_000) {
                initialDone.values.forEach { it.await() }
            }
            // Reset counters after initial startup refreshes so only ping-time activity is measured.
            networkIds.forEach { statusCalls.getValue(it).set(0) }
            publishCalls.set(0)

            model.openPeer(peer)
            var probe = 0
            val started = model.startPingWith(
                key = "peer-1",
                ping = { probe++ },
                statusOf = {
                    statusCalls.getValue(targetNetwork).incrementAndGet()
                    testStatus(targetNetwork, "peer-1", if (probe <= 2) "relay" else "direct")
                },
                onStatus = { status -> Connection.applyStatus?.invoke(targetNetwork, status) },
                wait = {},
            )
            assertTrue(started)
            delay(50)

            val totalStatusCalls = networkIds.sumOf { statusCalls.getValue(it).get() }
            assertEquals("10 probes across 8 networks must invoke node.status() exactly 10 times", PING_COUNT, totalStatusCalls)
            assertEquals(PING_COUNT, statusCalls.getValue(targetNetwork).get())
            for (other in networkIds.drop(1)) {
                assertEquals("Unrelated network $other must perform zero status calls during ping", 0, statusCalls.getValue(other).get())
            }
            assertTrue("10 probes across 8 networks must trigger at most 10 publishes", publishCalls.get() <= PING_COUNT)
            assertEquals(PING_COUNT, publishCalls.get())

            // Verify an unscoped global refresh still wakes all 8 networks (confirming the test catches regressions).
            networkIds.forEach { statusCalls.getValue(it).set(1) }
            Connection.requestRefresh()
            withTimeout(5_000) {
                globalWakeDone.values.forEach { it.await() }
            }
            for (id in networkIds) {
                assertEquals("Global refresh must wake network $id", 2, statusCalls.getValue(id).get())
            }
        } finally {
            Connection.applyStatus = null
            monitorJobs.forEach { it.cancel() }
            scope.cancel()
        }
    }
}
