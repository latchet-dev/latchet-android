package dev.latchet.app

import dev.latchet.NativeEvent
import dev.latchet.Peer
import dev.latchet.PeerStatus
import dev.latchet.PowerMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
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
        assertEquals("Studio", networkLabel(Screen(network = "Studio", suffix = "studio-2"), null, null))
        assertEquals("Studio", networkLabel(Screen(suffix = "studio-2"), "Studio", "studio-2"))
        assertEquals("studio-2", networkLabel(Screen(suffix = "studio-2"), null, null))
        assertEquals("studio-2", networkLabel(Screen(), null, "studio-2"))
        assertEquals("", networkLabel(Screen(), null, null))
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

    @Test fun exitSwitchSaysWhereTrafficGoes() {
        fun peer(name: String, online: Boolean) = PeerStatus(Peer(name = name, key = name, ip6 = "", tags = emptyList()), online, null, null)
        val screen = Screen(Phase.CONNECTED, exits = listOf("gw1", "gw2"), exiting = true)
        val up = screen.copy(peers = listOf(peer("gw1", false), peer("gw2", true)))
        assertEquals(ExitState.Through("gw2"), exitState(up, true))
        assertEquals(ExitState.Offered("gw2"), exitState(up.copy(exiting = false), false))
        assertEquals(ExitState.Waiting, exitState(up.copy(exiting = false), true))
        assertEquals(ExitState.Unreachable("gw1"), exitState(screen, true))
        assertEquals(ExitState.Missing, exitState(Screen(Phase.CONNECTED), true))
        assertEquals(ExitState.Missing, exitState(Screen(Phase.CONNECTED, exiting = true), true))
        assertEquals(ExitState.Waiting, exitState(Screen(), true))
        assertNull(exitState(Screen(Phase.CONNECTED), false))
    }

    @Test fun notificationWarnsOnlyWhenExitBlocksInternetTraffic() {
        fun peer(name: String, online: Boolean) = PeerStatus(Peer(name = name, key = name, ip6 = "", tags = emptyList()), online, null, null)
        val through = Screen(Phase.CONNECTED, exits = listOf("gw1"), exiting = true, peers = listOf(peer("gw1", true)))
        val unreachable = through.copy(peers = listOf(peer("gw1", false)))
        val missing = Screen(Phase.CONNECTED, exits = emptyList(), exiting = true)

        assertEquals(R.string.notify, notificationText(Screen(Phase.CONNECTED), wanted = false))
        assertEquals(R.string.notify, notificationText(through, wanted = true))
        assertEquals(R.string.notify, notificationText(Screen(Phase.CONNECTING, exits = emptyList(), exiting = true), wanted = true))
        assertEquals(R.string.notify_exit_blocked, notificationText(missing, wanted = true))
        assertEquals(R.string.notify_exit_blocked, notificationText(unreachable, wanted = true))
        // Exit recovery returns to the normal notification.
        assertEquals(R.string.notify, notificationText(through, wanted = true))
        // Turning the exit switch off returns to the normal notification even while no exit exists.
        assertEquals(R.string.notify, notificationText(missing.copy(exiting = false), wanted = false))
        assertEquals(R.string.notify, notificationText(unreachable.copy(exiting = false), wanted = false))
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
                pollInterval = { visible, interactive -> if (visible && interactive) 40L else null },
            ) {
                if (refreshes.incrementAndGet() == 1) firstRefresh.complete(Unit)
            }
        }
        withTimeout(1_000) { firstRefresh.await() }
        // Wait several poll intervals while backgrounded with screen on: zero timer wake-ups allowed.
        delay(200)
        job.cancel()
        assertEquals(1, refreshes.get())
    }

    @Test fun backgroundMonitorRefreshesOnControlNetmapAndLaggedEventsOnly() = runBlocking {
        val uiVisible = MutableStateFlow(false)
        val screenInteractive = MutableStateFlow(true)
        val events = MutableSharedFlow<NativeEvent>(extraBufferCapacity = 16)
        val refreshes = AtomicInteger(0)
        var gate = CompletableDeferred<Unit>()
        val job = launch {
            monitorStatus(
                uiVisible = uiVisible,
                screenInteractive = screenInteractive,
                nativeEvents = events,
                refreshRequests = emptyFlow(),
                pollInterval = { visible, interactive -> if (visible && interactive) 40L else null },
            ) {
                refreshes.incrementAndGet()
                gate.complete(Unit)
            }
        }
        withTimeout(1_000) { gate.await() }
        assertEquals(1, refreshes.get())

        // Non-state-changing events must not trigger status refreshes.
        events.tryEmit(NativeEvent(kind = "path"))
        events.tryEmit(NativeEvent(kind = "connection"))
        events.tryEmit(NativeEvent(kind = "udp_drop"))
        delay(100)
        assertEquals(1, refreshes.get())

        for ((index, kind) in listOf("control", "netmap", "lagged").withIndex()) {
            gate = CompletableDeferred()
            events.tryEmit(NativeEvent(kind = kind))
            withTimeout(1_000) { gate.await() }
            assertEquals(index + 2, refreshes.get())
        }
        job.cancel()
    }

    @Test fun rapidBurstOfNativeEventsCoalescesIntoSingleFollowUpRefresh() = runBlocking {
        val uiVisible = MutableStateFlow(false)
        val screenInteractive = MutableStateFlow(true)
        val events = MutableSharedFlow<NativeEvent>(extraBufferCapacity = 64)
        val refreshes = AtomicInteger(0)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondDone = CompletableDeferred<Unit>()
        val job = launch {
            monitorStatus(
                uiVisible = uiVisible,
                screenInteractive = screenInteractive,
                nativeEvents = events,
                refreshRequests = emptyFlow(),
                pollInterval = { visible, interactive -> if (visible && interactive) 40L else null },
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
        withTimeout(1_000) { firstStarted.await() }
        repeat(20) { i ->
            val kind = when (i % 3) {
                0 -> "netmap"
                1 -> "control"
                else -> "lagged"
            }
            events.tryEmit(NativeEvent(kind = kind))
        }
        delay(50)
        releaseFirst.complete(Unit)
        withTimeout(1_000) { secondDone.await() }
        delay(100)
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
        val job = launch {
            monitorStatus(
                uiVisible = uiVisible,
                screenInteractive = screenInteractive,
                nativeEvents = emptyFlow(),
                refreshRequests = emptyFlow(),
                pollInterval = { visible, interactive -> if (visible && interactive) 80L else null },
            ) {
                when (refreshes.incrementAndGet()) {
                    1 -> initialDone.complete(Unit)
                    2 -> resumeDone.complete(Unit)
                    3 -> pollTickDone.complete(Unit)
                }
            }
        }
        withTimeout(1_000) { initialDone.await() }
        delay(120)
        assertEquals(1, refreshes.get())

        // Entering foreground triggers an immediate refresh without waiting for the poll timer.
        uiVisible.value = true
        withTimeout(50) { resumeDone.await() }
        // Staying visible triggers periodic polling.
        withTimeout(1_000) { pollTickDone.await() }

        // Returning to background stops periodic polling immediately.
        uiVisible.value = false
        delay(40)
        val countAfterBackground = refreshes.get()
        delay(200)
        job.cancel()
        assertEquals(countAfterBackground, refreshes.get())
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
                pollInterval = { visible, interactive -> if (visible && interactive) 40L else null },
            ) {
                when (refreshes.incrementAndGet()) {
                    1 -> initialDone.complete(Unit)
                    2 -> tileRefreshDone.complete(Unit)
                }
            }
        }
        withTimeout(1_000) { initialDone.await() }
        assertTrue(refreshRequests.tryEmit(Unit))
        withTimeout(1_000) { tileRefreshDone.await() }
        job.cancel()
        assertEquals(2, refreshes.get())
    }

    @Test fun cancellingMonitorClosesNativeEventSubscriptionCleanly() = runBlocking {
        val uiVisible = MutableStateFlow(false)
        val screenInteractive = MutableStateFlow(true)
        val subscribed = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        val nativeEvents = flow<NativeEvent> {
            subscribed.complete(Unit)
            try {
                delay(Long.MAX_VALUE)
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
        withTimeout(1_000) { subscribed.await() }
        job.cancel()
        withTimeout(1_000) { closed.await() }
    }

    @Test fun exitStateSetLookupMatchesNestedScanAcrossDuplicatesAndScale() {
        fun peer(name: String, key: String, online: Boolean) =
            PeerStatus(Peer(name = name, key = key, ip6 = "", tags = emptyList()), online, null, null)

        // Duplicate peer name where the first entry is offline and the second is online.
        val dupScreen = Screen(
            phase = Phase.CONNECTED,
            exits = listOf("gw1", "gw2"),
            exiting = true,
            peers = listOf(peer("gw1", "k1", false), peer("gw1", "k2", true), peer("gw2", "k3", true)),
        )
        assertEquals(ExitState.Through("gw1"), exitState(dupScreen, true))

        // Preference order picks the first online exit even when later exits are also online.
        val largePeers = (0 until 500).map { i -> peer("peer-$i", "key-$i", online = i % 7 == 0) }
        val largeExits = listOf("peer-1", "peer-2", "peer-49", "peer-7")
        val largeScreen = Screen(phase = Phase.CONNECTED, exits = largeExits, exiting = true, peers = largePeers)
        assertEquals(ExitState.Through("peer-49"), exitState(largeScreen, true))
        assertEquals(ExitState.Offered("peer-49"), exitState(largeScreen.copy(exiting = false), false))

        // All exits offline falls back to the first preferred exit name.
        val offlineExits = Screen(
            phase = Phase.CONNECTED,
            exits = listOf("peer-1", "peer-2", "peer-3"),
            exiting = true,
            peers = largePeers,
        )
        assertEquals(ExitState.Unreachable("peer-1"), exitState(offlineExits, true))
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
        assertFalse(requiresForget(Screen(phase = Phase.ERROR, code = "node_limit")))
        assertFalse(requiresForget(Screen(phase = Phase.ERROR, code = null)))
        assertFalse(requiresForget(Screen(phase = Phase.CONNECTING, code = "node_removed")))
        assertFalse(requiresForget(Screen(phase = Phase.OFFLINE, code = "node_expired")))
    }

    @Test fun disconnectAndForgetDeletesImmediatelyWhenAlreadyIdle() = runBlocking {
        for (phase in listOf(Phase.OFFLINE, Phase.ERROR)) {
            val screens = MutableStateFlow(Screen(phase = phase))
            var stopped = 0
            var deleted = 0
            assertTrue(disconnectAndForget(screens, stop = { stopped++ }, delete = { deleted++; true }))
            assertEquals(0, stopped)
            assertEquals(1, deleted)
        }
    }

    @Test fun disconnectAndForgetWaitsForIdleBeforeDeletingWhenActive() = runBlocking {
        val screens = MutableStateFlow(Screen(phase = Phase.CONNECTED, name = "pixel-9"))
        var stopped = 0
        var deleted = 0
        val job = launch {
            assertTrue(disconnectAndForget(screens, stop = {
                stopped++
                screens.value = screens.value.copy(phase = Phase.STOPPING)
            }, delete = {
                assertTrue(screens.value.idle)
                deleted++
                screens.value = Screen()
                true
            }))
        }
        delay(30)
        assertEquals(1, stopped)
        assertEquals(0, deleted)
        screens.value = screens.value.copy(phase = Phase.OFFLINE)
        job.join()
        assertEquals(1, deleted)
        assertEquals(Screen(), screens.value)
    }

    @Test fun disconnectAndForgetWaitsWithoutRestoppingWhenAlreadyStopping() = runBlocking {
        val screens = MutableStateFlow(Screen(phase = Phase.STOPPING, name = "pixel-9"))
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

    @Test fun scannerFailureUsesUnavailableMessageInsteadOfPermissionMessage() {
        assertEquals(R.string.camera_unavailable, scanProblem(ScanResult.Unavailable))
        assertNotEquals(R.string.camera, scanProblem(ScanResult.Unavailable))
        assertEquals(R.string.invalid, scanProblem(ScanResult.Decoded("not-a-key")))
        assertNull(scanProblem(ScanResult.Decoded("  latchet1.payload  ")))
        assertNull(scanProblem(ScanResult.Decoded("latchet1_token")))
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
            tilePresentation(through, enrolled = true, savedName = null, savedSuffix = null, vpnConsented = true, exitWanted = true),
        )
        assertEquals(
            TilePresentation(TileStatus.ACTIVE, subtitleRes = R.string.tile_exit_blocked),
            tilePresentation(unreachable, enrolled = true, savedName = null, savedSuffix = null, vpnConsented = true, exitWanted = true),
        )
        assertEquals(
            TilePresentation(TileStatus.ACTIVE, subtitleRes = R.string.tile_exit_blocked),
            tilePresentation(missing, enrolled = true, savedName = null, savedSuffix = null, vpnConsented = true, exitWanted = true),
        )
        // Turning off the exit node restores normal connected tile presentation without disconnecting VPN.
        assertEquals(
            TilePresentation(TileStatus.ACTIVE, subtitleText = "Studio"),
            tilePresentation(unreachable.copy(exiting = false), enrolled = true, savedName = null, savedSuffix = null, vpnConsented = true, exitWanted = false),
        )
        assertEquals(
            TilePresentation(TileStatus.ACTIVE, subtitleText = "Studio"),
            tilePresentation(missing.copy(exiting = false), enrolled = true, savedName = null, savedSuffix = null, vpnConsented = true, exitWanted = false),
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

            val screen = Connection.screen.value
            assertEquals(Screen(), screen)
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
}
