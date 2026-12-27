package dev.latchet.app

import android.view.Surface
import dev.latchet.NativeEvent
import dev.latchet.Peer
import dev.latchet.PeerStatus
import dev.latchet.PowerMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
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
        assertEquals(ExitState.Through("gw2"), exitState(up, ExitSelection.Auto))
        assertEquals(ExitState.Offered("gw2"), exitState(up.copy(exiting = false), ExitSelection.None))
        assertEquals(ExitState.Waiting, exitState(up.copy(exiting = false), ExitSelection.Auto))
        assertEquals(ExitState.Unreachable("gw1"), exitState(screen, ExitSelection.Auto))
        assertEquals(ExitState.Missing, exitState(Screen(Phase.CONNECTED), ExitSelection.Auto))
        assertEquals(ExitState.Missing, exitState(Screen(Phase.CONNECTED, exiting = true), ExitSelection.Auto))
        assertEquals(ExitState.Waiting, exitState(Screen(), ExitSelection.Auto))
        assertNull(exitState(Screen(Phase.CONNECTED), ExitSelection.None))
    }

    @Test fun notificationWarnsOnlyWhenExitBlocksInternetTraffic() {
        fun peer(name: String, online: Boolean) = PeerStatus(Peer(name = name, key = name, ip6 = "", tags = emptyList()), online, null, null)
        val through = Screen(Phase.CONNECTED, exits = listOf("gw1"), exiting = true, peers = listOf(peer("gw1", true)))
        val unreachable = through.copy(peers = listOf(peer("gw1", false)))
        val missing = Screen(Phase.CONNECTED, exits = emptyList(), exiting = true)

        assertEquals(R.string.notify, notificationText(Screen(Phase.CONNECTED), ExitSelection.None))
        assertEquals(R.string.notify, notificationText(through, ExitSelection.Auto))
        assertEquals(R.string.notify, notificationText(Screen(Phase.CONNECTING, exits = emptyList(), exiting = true), ExitSelection.Auto))
        assertEquals(R.string.notify_exit_blocked, notificationText(missing, ExitSelection.Auto))
        assertEquals(R.string.notify_exit_blocked, notificationText(unreachable, ExitSelection.Auto))
        // Exit recovery returns to the normal notification.
        assertEquals(R.string.notify, notificationText(through, ExitSelection.Auto))
        // Turning the exit switch off returns to the normal notification even while no exit exists.
        assertEquals(R.string.notify, notificationText(missing.copy(exiting = false), ExitSelection.None))
        assertEquals(R.string.notify, notificationText(unreachable.copy(exiting = false), ExitSelection.None))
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
        assertEquals(R.string.notify, notificationText(screen, pinnedEu))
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
        assertEquals(R.string.notify_exit_blocked, notificationText(euOffline, pinnedEu))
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
        assertEquals(R.string.notify_exit_blocked, notificationText(euWithdrawn, pinnedEu))
        val withdrawnRows = exitRows(euWithdrawn, pinnedEu)
        assertEquals(2, withdrawnRows.size)
        assertTrue(withdrawnRows[1].selected)
        assertFalse(withdrawnRows[1].offered)
        assertEquals("eu-central-1", withdrawnRows[1].name)

        // No exits offered at all reports Missing.
        val noExits = screen.copy(exits = emptyList())
        assertEquals(ExitState.Missing, exitState(noExits, pinnedEu))
        assertTrue(isExitBlocked(noExits, pinnedEu))
    }

    @Test fun applyExitSelectionPassesNodeKeyAndDoesNotPersistOrReloadOnFailure() {
        val euKey = "bb".repeat(32)
        val pinnedEu = ExitSelection.Pinned(euKey, "eu-central-1")
        val persisted = mutableListOf<ExitSelection>()
        var reloads = 0
        val notified = mutableListOf<ExitSelection>()

        val failed = applyExitSelection(
            selection = pinnedEu,
            currentlyExiting = true,
            applyNative = { false },
            persist = { persisted += it },
            reload = { reloads++ },
            updateNotification = { notified += it },
        )
        assertFalse(failed)
        assertTrue(persisted.isEmpty())
        assertEquals(0, reloads)
        assertTrue(notified.isEmpty())

        // Succeeding while already exiting passes the node key (not the name) and updates notification without rebuilding TUN.
        val switched = applyExitSelection(
            selection = pinnedEu,
            currentlyExiting = true,
            applyNative = { it == euKey },
            persist = { persisted += it },
            reload = { reloads++ },
            updateNotification = { notified += it },
        )
        assertTrue(switched)
        assertEquals(listOf(pinnedEu), persisted)
        assertEquals(0, reloads)
        assertEquals(listOf(pinnedEu), notified)

        // Turning exit off persists before triggering reload.
        val order = mutableListOf<String>()
        val turnedOff = applyExitSelection(
            selection = ExitSelection.None,
            currentlyExiting = true,
            applyNative = { order += "native:$it"; true },
            persist = { order += "persist:$it" },
            reload = { order += "reload" },
            updateNotification = { order += "notify:$it" },
        )
        assertTrue(turnedOff)
        assertEquals(listOf("native:null", "persist:None", "reload"), order)
    }

    @Test fun exitPickerOpensOnlyWhenSeveralExitsExistOrPinnedWasWithdrawn() {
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
        val noExits = Screen(Phase.CONNECTED, exits = emptyList())

        assertFalse(useExitPicker(noExits, ExitSelection.None))
        assertFalse(useExitPicker(noExits, ExitSelection.Auto))
        assertFalse(useExitPicker(noExits, ExitSelection.Pinned(key1, "gw1")))
        assertFalse(useExitPicker(oneExit, ExitSelection.None))
        assertFalse(useExitPicker(oneExit, ExitSelection.Auto))
        assertFalse(useExitPicker(oneExit, ExitSelection.Pinned(key1, "gw1")))
        // A renamed single exit still matches by node key, keeping the simple switch.
        assertFalse(useExitPicker(renamedOneExit, ExitSelection.Pinned(key1, "gw1")))
        // If the pinned exit was withdrawn while another exit is offered, picker lets user switch.
        assertTrue(useExitPicker(oneExit, ExitSelection.Pinned(key2, "gw2")))
        assertTrue(useExitPicker(twoExits, ExitSelection.None))
        assertTrue(useExitPicker(twoExits, ExitSelection.Auto))
        assertTrue(useExitPicker(twoExits, ExitSelection.Pinned(key1, "gw1")))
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
            addressV6 = "fd88:833a:6602:7b4e:61b8:69b4:5cb:a128",
            overlayV6 = "fd88:833a:6602::/48",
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
            addressV6 = "fd88:833a:6602:7b4e:61b8:69b4:5cb:a128",
            overlayV6 = "fd88:833a:6602::/48",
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
            addressV6 = null,
            overlayV6 = null,
            exiting = false,
        )
        assertEquals(listOf(Cidr("100.127.0.1", 32)), normal.addresses)
        assertEquals(listOf(Cidr("100.127.0.0", 16)), normal.routes)
        assertTrue(normal.allowIpv6)

        val partial = vpnPlan(
            addressV4 = "100.127.0.1",
            routesV4 = listOf("100.127.0.0/16"),
            addressV6 = "fd88:833a:6602:7b4e:61b8:69b4:5cb:a128",
            overlayV6 = null,
            exiting = false,
        )
        assertEquals(listOf(Cidr("100.127.0.1", 32)), partial.addresses)
        assertEquals(listOf(Cidr("100.127.0.0", 16)), partial.routes)
        assertTrue(partial.allowIpv6)

        val exiting = vpnPlan(
            addressV4 = "100.127.0.1",
            routesV4 = listOf("100.127.0.0/16"),
            addressV6 = null,
            overlayV6 = null,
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

    @Test fun connectedRttAndPathUpdatesRunZeroProbesAndSingleTileUpdate() = runBlocking {
        val emissions = 100
        fun connectedScreen(index: Int) = Screen(
            phase = Phase.CONNECTED,
            network = "Studio",
            suffix = "studio-2",
            exits = listOf("gw1"),
            exiting = false,
            peers = listOf(
                PeerStatus(
                    peer = Peer(name = "gw1", key = "k1", ip6 = "fd7a:115c::1", tags = emptyList()),
                    online = true,
                    path = if (index % 2 == 0) "direct" else "relay",
                    rttMs = 10L + index,
                ),
            ),
        )

        var enrollmentProbes = 0
        var consentProbes = 0
        var exitProbes = 0
        var tileUpdates = 0
        val updater = TileUpdater()

        val screens = flow {
            repeat(emissions) { i -> emit(connectedScreen(i)) }
        }
        screens
            .tileSnapshots(
                exitSelection = { ExitSelection.None },
                isBlocked = { screen, selection ->
                    exitProbes++
                    isExitBlocked(screen, selection)
                },
            )
            .collect { snapshot ->
                val presentation = tilePresentation(
                    snapshot = snapshot,
                    savedName = "Studio",
                    savedSuffix = "studio-2",
                    isEnrolled = { enrollmentProbes++; true },
                    isVpnConsented = { consentProbes++; true },
                )
                updater.applyIfChanged(presentation) { tileUpdates++ }
            }

        assertEquals(0, enrollmentProbes)
        assertEquals(0, consentProbes)
        assertEquals(0, exitProbes)
        assertEquals(1, tileUpdates)

        // Even with exit routing active, RTT/path-only changes still run 0 enrollment/consent probes and 1 tile update.
        var autoTileUpdates = 0
        val autoUpdater = TileUpdater()
        val exitingScreens = flow {
            repeat(emissions) { i -> emit(connectedScreen(i).copy(exiting = true)) }
        }
        exitingScreens
            .tileSnapshots(exitSelection = { ExitSelection.Auto })
            .collect { snapshot ->
                val presentation = tilePresentation(
                    snapshot = snapshot,
                    savedName = "Studio",
                    savedSuffix = "studio-2",
                    isEnrolled = { enrollmentProbes++; true },
                    isVpnConsented = { consentProbes++; true },
                )
                autoUpdater.applyIfChanged(presentation) { autoTileUpdates++ }
            }

        assertEquals(0, enrollmentProbes)
        assertEquals(0, consentProbes)
        assertEquals(1, autoTileUpdates)
    }

    @Test fun tileClickActionGatesEnrollmentAndConsentChecksLazily() {
        fun check(
            screen: Screen,
            enrolled: Boolean,
            consented: Boolean,
            expectedAction: TileAction,
            expectedEnrollCalls: Int,
            expectedConsentCalls: Int,
        ) {
            var enrollCalls = 0
            var consentCalls = 0
            val action = tileClickAction(
                screen = screen,
                isEnrolled = { enrollCalls++; enrolled },
                isVpnConsented = { consentCalls++; consented },
            )
            assertEquals(expectedAction, action)
            assertEquals(expectedEnrollCalls, enrollCalls)
            assertEquals(expectedConsentCalls, consentCalls)
        }

        // Active, stopping, and terminal error states perform zero disk or Binder probes.
        check(Screen(phase = Phase.CONNECTED), enrolled = true, consented = true, TileAction.STOP, 0, 0)
        check(Screen(phase = Phase.CONNECTING), enrolled = true, consented = false, TileAction.STOP, 0, 0)
        check(Screen(phase = Phase.STOPPING), enrolled = true, consented = true, TileAction.NONE, 0, 0)
        check(Screen(phase = Phase.ERROR, code = "node_removed"), enrolled = true, consented = true, TileAction.OPEN_APP, 0, 0)
        check(Screen(phase = Phase.ERROR, code = "node_expired"), enrolled = true, consented = true, TileAction.OPEN_APP, 0, 0)

        // Unenrolled idle states skip VPN consent check.
        check(Screen(phase = Phase.OFFLINE), enrolled = false, consented = true, TileAction.OPEN_APP, 1, 0)
        check(Screen(phase = Phase.ERROR, code = "timeout"), enrolled = false, consented = true, TileAction.OPEN_APP, 1, 0)

        // Enrolled idle states check both enrollment and VPN consent.
        check(Screen(phase = Phase.OFFLINE), enrolled = true, consented = true, TileAction.START, 1, 1)
        check(Screen(phase = Phase.OFFLINE), enrolled = true, consented = false, TileAction.OPEN_APP, 1, 1)
        check(Screen(phase = Phase.ERROR, code = "timeout"), enrolled = true, consented = true, TileAction.START, 1, 1)
        check(Screen(phase = Phase.ERROR, code = "timeout"), enrolled = true, consented = false, TileAction.OPEN_APP, 1, 1)
    }

    @Test fun tilePresentationGatesChecksLazilyAndSkipsExitScanUnlessConnectedAndEnabled() {
        fun checkPresentation(
            screen: Screen,
            exitSelection: ExitSelection,
            enrolled: Boolean,
            consented: Boolean,
            expected: TilePresentation,
            expectedEnrollCalls: Int,
            expectedConsentCalls: Int,
            expectedExitCalls: Int,
        ) {
            var enrollCalls = 0
            var consentCalls = 0
            var exitCalls = 0
            val snapshot = tileSnapshot(screen, exitSelection) { s, sel ->
                exitCalls++
                isExitBlocked(s, sel)
            }
            val presentation = tilePresentation(
                snapshot = snapshot,
                savedName = "Studio",
                savedSuffix = "studio-2",
                isEnrolled = { enrollCalls++; enrolled },
                isVpnConsented = { consentCalls++; consented },
            )
            assertEquals(expected, presentation)
            assertEquals(expectedEnrollCalls, enrollCalls)
            assertEquals(expectedConsentCalls, consentCalls)
            assertEquals(expectedExitCalls, exitCalls)
        }

        // Non-offline phases never probe enrollment or VPN consent.
        checkPresentation(
            screen = Screen(phase = Phase.CONNECTED, network = "Studio"),
            exitSelection = ExitSelection.None,
            enrolled = true,
            consented = true,
            expected = TilePresentation(TileStatus.ACTIVE, subtitleText = "Studio"),
            expectedEnrollCalls = 0,
            expectedConsentCalls = 0,
            expectedExitCalls = 0,
        )
        checkPresentation(
            screen = Screen(phase = Phase.CONNECTING),
            exitSelection = ExitSelection.Auto,
            enrolled = true,
            consented = true,
            expected = TilePresentation(TileStatus.ACTIVE, subtitleRes = R.string.tile_connecting),
            expectedEnrollCalls = 0,
            expectedConsentCalls = 0,
            expectedExitCalls = 0,
        )
        checkPresentation(
            screen = Screen(phase = Phase.STOPPING),
            exitSelection = ExitSelection.Auto,
            enrolled = true,
            consented = true,
            expected = TilePresentation(TileStatus.INACTIVE, subtitleRes = R.string.tile_stopping),
            expectedEnrollCalls = 0,
            expectedConsentCalls = 0,
            expectedExitCalls = 0,
        )
        checkPresentation(
            screen = Screen(phase = Phase.ERROR, code = "timeout"),
            exitSelection = ExitSelection.Auto,
            enrolled = true,
            consented = true,
            expected = TilePresentation(TileStatus.INACTIVE, subtitleRes = R.string.tile_error),
            expectedEnrollCalls = 0,
            expectedConsentCalls = 0,
            expectedExitCalls = 0,
        )

        // Offline skips VPN consent when unenrolled, and probes both when enrolled.
        checkPresentation(
            screen = Screen(phase = Phase.OFFLINE),
            exitSelection = ExitSelection.Auto,
            enrolled = false,
            consented = false,
            expected = TilePresentation(TileStatus.INACTIVE, subtitleRes = R.string.tile_setup),
            expectedEnrollCalls = 1,
            expectedConsentCalls = 0,
            expectedExitCalls = 0,
        )
        checkPresentation(
            screen = Screen(phase = Phase.OFFLINE),
            exitSelection = ExitSelection.Auto,
            enrolled = true,
            consented = false,
            expected = TilePresentation(TileStatus.INACTIVE, subtitleRes = R.string.tile_permission),
            expectedEnrollCalls = 1,
            expectedConsentCalls = 1,
            expectedExitCalls = 0,
        )
        checkPresentation(
            screen = Screen(phase = Phase.OFFLINE),
            exitSelection = ExitSelection.Auto,
            enrolled = true,
            consented = true,
            expected = TilePresentation(TileStatus.INACTIVE, subtitleRes = R.string.tile_offline),
            expectedEnrollCalls = 1,
            expectedConsentCalls = 1,
            expectedExitCalls = 0,
        )
    }

    @Test fun connectedChangesToExitReachabilityNameSuffixOrExitSelectionTriggerTileUpdate() = runBlocking {
        fun peer(online: Boolean) =
            PeerStatus(Peer(name = "gw1", key = "k1", ip6 = "fd7a:115c::1", tags = emptyList()), online, "direct", 12)

        val updater = TileUpdater()
        val applied = mutableListOf<TilePresentation>()
        var savedName: String? = null
        var savedSuffix: String? = null
        var selection: ExitSelection = ExitSelection.Auto

        fun sync(screen: Screen) {
            val snapshot = tileSnapshot(screen, selection)
            val presentation = tilePresentation(
                snapshot = snapshot,
                savedName = savedName,
                savedSuffix = savedSuffix,
                isEnrolled = { fail("connected sync must not probe enrollment"); false },
                isVpnConsented = { fail("connected sync must not probe VPN consent"); false },
            )
            updater.applyIfChanged(presentation) { applied += it }
        }

        val onlineExit = Screen(
            phase = Phase.CONNECTED,
            network = "",
            suffix = "",
            exits = listOf("gw1"),
            exiting = true,
            peers = listOf(peer(online = true)),
        )

        // 1. Initial connected render (no name/suffix -> default connected subtitle).
        sync(onlineExit)
        assertEquals(listOf(TilePresentation(TileStatus.ACTIVE, subtitleRes = R.string.tile_connected)), applied)

        // 2. Saved suffix changes -> triggers updateTile().
        savedSuffix = "studio-2"
        sync(onlineExit)
        assertEquals(TilePresentation(TileStatus.ACTIVE, subtitleText = "studio-2"), applied.last())
        assertEquals(2, applied.size)

        // 3. Saved displayName changes -> triggers updateTile().
        savedName = "Studio"
        sync(onlineExit)
        assertEquals(TilePresentation(TileStatus.ACTIVE, subtitleText = "Studio"), applied.last())
        assertEquals(3, applied.size)

        // 4. Exit becomes unreachable -> triggers updateTile() with exit blocked subtitle.
        val offlineExit = onlineExit.copy(peers = listOf(peer(online = false)))
        sync(offlineExit)
        assertEquals(TilePresentation(TileStatus.ACTIVE, subtitleRes = R.string.tile_exit_blocked), applied.last())
        assertEquals(4, applied.size)

        // 5. ExitSelection changes to None while exit peer is still offline -> restores network subtitle.
        selection = ExitSelection.None
        sync(offlineExit)
        assertEquals(TilePresentation(TileStatus.ACTIVE, subtitleText = "Studio"), applied.last())
        assertEquals(5, applied.size)

        // 6. Resetting updater (as in onStartListening/onTileAdded) forces an initial render even when unchanged.
        updater.reset()
        sync(offlineExit)
        assertEquals(6, applied.size)
        assertEquals(TilePresentation(TileStatus.ACTIVE, subtitleText = "Studio"), applied.last())
    }

    @Test fun benchmarkConnectedEmissionsEliminatesRedundantProbesExitScansAndTileUpdates() = runBlocking {
        val emissions = 100
        val peers = (1..20).map { i ->
            PeerStatus(
                peer = Peer(name = "peer-$i", key = "k$i", ip6 = "fd7a:115c::$i", tags = emptyList()),
                online = true,
                path = "direct",
                rttMs = 15,
            )
        }
        val screens = (0 until emissions).map { tick ->
            Screen(
                phase = Phase.CONNECTED,
                network = "Studio",
                suffix = "studio-2",
                exits = listOf("peer-1", "peer-2"),
                exiting = false,
                peers = peers.mapIndexed { idx, status ->
                    if (idx == 0) status.copy(rttMs = 15L + tick, path = if (tick % 2 == 0) "direct" else "relay")
                    else status
                },
            )
        }

        // Baseline: eager enrollment + VPN consent + exitState() scan + unconditional updateTile() on every emission.
        var baselineEnroll = 0
        var baselineConsent = 0
        var baselineExitScans = 0
        var baselineTileUpdates = 0
        for (screen in screens) {
            val enrolled = run { baselineEnroll++; true }
            val consented = run { baselineConsent++; true }
            baselineExitScans++
            exitState(screen, ExitSelection.None)
            tilePresentation(
                screen = screen,
                enrolled = enrolled,
                savedName = "Studio",
                savedSuffix = "studio-2",
                vpnConsented = consented,
                exitSelection = ExitSelection.None,
            )
            baselineTileUpdates++
        }

        // Post-fix: narrowed flow + lazy enrollment/consent + gated exit check + presentation diffing.
        var postFixEnroll = 0
        var postFixConsent = 0
        var postFixExitScans = 0
        var postFixTileUpdates = 0
        val updater = TileUpdater()
        flow { screens.forEach { emit(it) } }
            .tileSnapshots(
                exitSelection = { ExitSelection.None },
                isBlocked = { screen, selection ->
                    postFixExitScans++
                    isExitBlocked(screen, selection)
                },
            )
            .collect { snapshot ->
                val presentation = tilePresentation(
                    snapshot = snapshot,
                    savedName = "Studio",
                    savedSuffix = "studio-2",
                    isEnrolled = { postFixEnroll++; true },
                    isVpnConsented = { postFixConsent++; true },
                )
                updater.applyIfChanged(presentation) { postFixTileUpdates++ }
            }

        assertEquals(emissions, baselineEnroll)
        assertEquals(emissions, baselineConsent)
        assertEquals(emissions, baselineExitScans)
        assertEquals(emissions, baselineTileUpdates)

        assertEquals(0, postFixEnroll)
        assertEquals(0, postFixConsent)
        assertEquals(0, postFixExitScans)
        assertEquals(1, postFixTileUpdates)
    }
}
