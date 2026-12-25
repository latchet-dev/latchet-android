package dev.latchet.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.latchet.Latchet
import dev.latchet.LatchetException
import dev.latchet.PeerStatus
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File
import kotlin.time.Duration.Companion.seconds

internal sealed interface Route {
    val depth: Int

    data object Home : Route { override val depth = 0 }
    data class Peer(val key: String) : Route { override val depth = 1 }
    data object Diagnose : Route { override val depth = 1 }
    data object Sign : Route { override val depth = 1 }
    data object Scan : Route { override val depth = 1 }
}

private sealed interface SignIn {
    data object Preparing : SignIn
    data class Code(val code: String) : SignIn
    data class Ready(val key: String, val name: String, val network: String) : SignIn
}

private data class Outcome(val text: String, val good: Boolean)

class Main : ComponentActivity() {
    private val prefs by lazy { getSharedPreferences("network", MODE_PRIVATE) }
    private var route by mutableStateOf<Route>(Route.Home)
    private var problem by mutableStateOf<Int?>(null)
    private val join by viewModels<Join>()
    private var signIn by mutableStateOf<SignIn>(SignIn.Preparing)
    private var loginJob: Job? = null
    private var forgetting by mutableStateOf(false)

    private val vpnConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode != RESULT_OK) {
            join.pending = null
            problem = R.string.denied
        }
        // If the process died while Android asked, the key went with it and there is nothing to connect.
        else if (join.pending != null || prefs.contains("name")) connect()
    }

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) go(Route.Scan) else problem = R.string.camera
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        enableEdgeToEdge()
        setContent { LatchetTheme { App() } }
    }

    override fun onStart() {
        super.onStart()
        Connection.uiVisible.value = true
    }

    override fun onStop() {
        Connection.uiVisible.value = false
        super.onStop()
    }

    private fun go(next: Route) {
        if (next != Route.Sign) {
            loginJob?.cancel()
            loginJob = null
        }
        route = next
    }

    private fun valid(key: String) = key.startsWith("latchet1.") || key.startsWith("latchet1_")

    private fun prepare(key: String?, name: String? = null, network: String? = null) {
        if (key != null && !valid(key)) {
            problem = R.string.invalid
            return
        }
        problem = null
        join.pending = key?.let { PendingJoin(it, name, network) }
        val prompt = VpnService.prepare(this)
        if (prompt == null) connect() else vpnConsent.launch(prompt)
    }

    private fun connect() {
        go(Route.Home)
        Connection.screen.value = Connection.screen.value.copy(phase = Phase.CONNECTING)
        Connection.key = join.pending?.key
        Connection.requestedName = join.pending?.name
        Connection.networkName = join.pending?.network
        join.pending = null
        startForegroundService(Intent(this, Tunnel::class.java))
    }

    private fun stop() = startService(Intent(this, Tunnel::class.java).setAction("stop"))

    /** Drops the last failure's message before another attempt to join. */
    private fun clearFailure() {
        problem = null
        if (Connection.screen.value.phase == Phase.ERROR) Connection.screen.value = Screen()
    }

    private fun scan() {
        clearFailure()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) go(Route.Scan)
        else cameraPermission.launch(Manifest.permission.CAMERA)
    }

    private fun forget(): Boolean {
        if (!File(noBackupFilesDir, "node").deleteRecursively()) return false
        prefs.edit().clear().apply()
        Connection.screen.value = Screen()
        return true
    }

    private fun forgetNetwork() {
        if (forgetting) return
        problem = null
        if (Connection.screen.value.idle) {
            problem = if (forget()) null else R.string.forget_failed
            return
        }
        forgetting = true
        lifecycleScope.launch {
            try {
                problem = if (disconnectAndForget(Connection.screen, ::stop, ::forget)) null else R.string.forget_failed
            } finally {
                forgetting = false
            }
        }
    }

    private fun sign() {
        clearFailure()
        signIn = SignIn.Preparing
        route = Route.Sign
        loginJob?.cancel()
        loginJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                val grant = login { code -> runOnUiThread { signIn = SignIn.Code(code) } }
                val ready = SignIn.Ready(grant.getString("join_key"), grant.getString("node_name"), grant.getString("network"))
                runOnUiThread { signIn = ready }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                runOnUiThread {
                    problem = R.string.login_error
                    route = Route.Home
                }
            }
        }
    }

    @Composable
    private fun App() {
        val screen by Connection.screen.collectAsState()
        val snack = remember { SnackbarHostState() }
        BackHandler(route != Route.Home) { go(Route.Home) }
        AnimatedContent(
            targetState = route,
            transitionSpec = {
                // Shared X axis: forward slides in from the end, back from the start.
                val forward = targetState.depth >= initialState.depth
                val shift = { width: Int -> (if (forward) 1 else -1) * width / 8 }
                (fadeIn(tween(180, delayMillis = 60)) + slideInHorizontally(tween(260)) { shift(it) }) togetherWith
                    (fadeOut(tween(120)) + slideOutHorizontally(tween(260)) { -shift(it) })
            },
            label = "route",
        ) { current ->
            when (current) {
                Route.Home -> {
                    val name = screen.name.ifEmpty { prefs.getString("name", "").orEmpty() }
                    if (name.isEmpty() && !screen.active && screen.phase != Phase.STOPPING) Start(screen)
                    else Status(screen, name, networkLabel(screen, prefs.getString("displayName", null), prefs.getString("suffix", null)), snack)
                }
                is Route.Peer -> PeerPage(screen, current.key, snack)
                Route.Diagnose -> Diagnose(screen, snack)
                Route.Sign -> Sign()
                Route.Scan -> Scan()
            }
        }
        join.form?.let { JoinDialog(it) }
    }

    @Composable
    private fun Copier(snack: SnackbarHostState): (String) -> Unit {
        val clipboard = LocalClipboardManager.current
        val scope = rememberCoroutineScope()
        val copied = stringResource(R.string.copied)
        return { value ->
            clipboard.setText(AnnotatedString(value))
            // Android 13 and later confirm copies on their own.
            if (Build.VERSION.SDK_INT < 33) scope.launch { snack.showSnackbar(copied) }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Bar(title: String, back: (() -> Unit)?, actions: @Composable RowScope.() -> Unit = {}) {
        TopAppBar(
            title = { Text(title) },
            navigationIcon = {
                if (back != null) IconButton(onClick = back) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                }
            },
            actions = actions,
        )
    }

    @Composable
    private fun Subheader(id: Int) {
        Text(
            stringResource(id),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 24.dp, bottom = 8.dp),
        )
    }

    @Composable
    private fun Glyph(id: Int, tint: Color = MaterialTheme.colorScheme.onSurfaceVariant) =
        Icon(painterResource(id), null, tint = tint)

    @Composable
    private fun Start(screen: Screen) {
        // A first join that failed leaves nothing saved, so its reason shows here.
        val error = problem ?: if (screen.phase == Phase.ERROR) failure(screen.code) else null
        Scaffold { padding ->
            Column(
                Modifier.fillMaxSize().padding(padding).padding(horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Spacer(Modifier.weight(1f))
                Box(
                    Modifier.size(88.dp).clip(RoundedCornerShape(24.dp)).background(Color(0xFF1C1815)),
                    contentAlignment = Alignment.Center,
                ) { Image(painterResource(R.drawable.mark), null, Modifier.size(132.dp)) }
                Spacer(Modifier.height(24.dp))
                Text("Latchet", style = MaterialTheme.typography.headlineMedium)
                Spacer(Modifier.weight(1f))
                Text(
                    stringResource(R.string.join),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                )
                Button(onClick = ::sign, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                    Icon(painterResource(R.drawable.ic_account), null, Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.sign))
                }
                Spacer(Modifier.height(12.dp))
                FilledTonalButton(onClick = ::scan, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                    Icon(painterResource(R.drawable.ic_scan), null, Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.scan))
                }
                Spacer(Modifier.height(4.dp))
                TextButton(onClick = { clearFailure(); join.open() }, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                    Text(stringResource(R.string.key_entry))
                }
                AnimatedVisibility(error != null) {
                    Text(
                        error?.let { stringResource(it) }.orEmpty(),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    )
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Status(screen: Screen, name: String, network: String, snack: SnackbarHostState) {
        val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
        val copy = Copier(snack)
        var menu by remember { mutableStateOf(false) }
        var confirming by remember { mutableStateOf(false) }
        val idle = screen.idle
        val error = problem ?: if (screen.phase == Phase.ERROR) failure(screen.code) else null
        Scaffold(
            modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
            snackbarHost = { SnackbarHost(snack) },
            topBar = {
                LargeTopAppBar(
                    title = { Text(network.ifBlank { "Latchet" }) },
                    scrollBehavior = scroll,
                    actions = {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, stringResource(R.string.more)) }
                        DropdownMenu(menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.forget)) },
                                enabled = !forgetting,
                                onClick = {
                                    menu = false
                                    if (!forgetting) confirming = true
                                },
                            )
                        }
                    },
                )
            },
        ) { padding ->
            LazyColumn(contentPadding = padding, modifier = Modifier.fillMaxSize()) {
                item { Switchboard(screen, error) { if (!forgetting) confirming = true } }
                item {
                    ListItem(
                        overlineContent = { Text(stringResource(R.string.node)) },
                        headlineContent = { Text(name) },
                        supportingContent = if (screen.active && screen.ip6.isNotEmpty()) {
                            { Text(screen.ip6) }
                        } else null,
                        leadingContent = { Glyph(R.drawable.ic_phone) },
                        modifier = if (screen.active && screen.ip6.isNotEmpty()) Modifier.clickable { copy(screen.ip6) } else Modifier,
                    )
                }
                item { ExitNode(screen) }
                if (screen.phase == Phase.CONNECTED) devices(screen.peers)
                item { HorizontalDivider(Modifier.padding(top = 8.dp)) }
                item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.diagnose)) },
                        leadingContent = { Glyph(R.drawable.ic_diagnose) },
                        modifier = Modifier.clickable { go(Route.Diagnose) },
                    )
                }
                item {
                    var on by remember { mutableStateOf(prefs.getBoolean("autostart", false)) }
                    val set = { value: Boolean ->
                        on = value
                        prefs.edit().putBoolean("autostart", value).apply()
                    }
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.autostart)) },
                        leadingContent = { Glyph(R.drawable.ic_power) },
                        trailingContent = { Switch(on, onCheckedChange = set) },
                        modifier = Modifier.clickable { set(!on) },
                    )
                }
            }
        }
        if (confirming) {
            AlertDialog(
                onDismissRequest = { confirming = false },
                title = { Text(stringResource(R.string.forget_title)) },
                text = { Text(stringResource(if (idle) R.string.forget_hint else R.string.forget_hint_active)) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            confirming = false
                            forgetNetwork()
                        },
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) { Text(stringResource(R.string.forget)) }
                },
                dismissButton = { TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.cancel)) } },
            )
        }
    }

    /** Only there when the network offers an exit node, or while the switch is still on without one. */
    @Composable
    private fun ExitNode(screen: Screen) {
        var on by remember { mutableStateOf(prefs.getBoolean("exit", false)) }
        val connected = screen.phase == Phase.CONNECTED
        val (text, lost) = when (val exit = exitState(screen, on)) {
            is ExitState.Through -> stringResource(R.string.exit_on, exit.name) to false
            is ExitState.Offered -> stringResource(R.string.exit_off, exit.name) to false
            is ExitState.Unreachable -> stringResource(R.string.exit_unreachable, exit.name) to true
            ExitState.Missing -> stringResource(R.string.exit_missing) to true
            ExitState.Waiting -> stringResource(R.string.exit_waiting) to false
            null -> "" to false
        }
        AnimatedVisibility(on || connected && screen.exits.isNotEmpty()) {
            val set = { value: Boolean ->
                on = value
                prefs.edit().putBoolean("exit", value).apply()
                Connection.reload()
            }
            ListItem(
                headlineContent = { Text(stringResource(R.string.exit_node)) },
                supportingContent = {
                    Text(text, color = if (lost) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                },
                leadingContent = { Glyph(R.drawable.ic_exit) },
                trailingContent = { Switch(on, onCheckedChange = set) },
                modifier = Modifier.clickable { set(!on) },
            )
        }
    }

    @Composable
    private fun Switchboard(screen: Screen, error: Int?, onForget: () -> Unit) {
        val on = screen.active
        val busy = screen.phase == Phase.CONNECTING || screen.phase == Phase.STOPPING
        val enabled = screen.phase != Phase.STOPPING && !forgetting
        val cause = if (screen.phase == Phase.CONNECTING) reconnectCause(screen.code) else null
        val inlineForget = requiresForget(screen)
        val subtitle = when (screen.phase) {
            Phase.CONNECTED -> R.string.connected
            Phase.CONNECTING -> if (cause != null) R.string.reconnecting else R.string.connecting
            Phase.STOPPING -> R.string.stopping
            else -> R.string.offline
        }
        val container by animateColorAsState(
            if (screen.phase == Phase.CONNECTED) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
            tween(260), label = "vpn",
        )
        val toggle: () -> Unit = {
            problem = null
            if (on) stop() else prepare(null)
        }
        Card(
            colors = CardDefaults.cardColors(containerColor = container),
            shape = RoundedCornerShape(28.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            onClick = toggle,
            enabled = enabled,
        ) {
            Row(Modifier.padding(horizontal = 24.dp, vertical = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.vpn), style = MaterialTheme.typography.titleLarge)
                    AnimatedContent(subtitle, transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) }, label = "phase") {
                        Text(
                            stringResource(it),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (it == R.string.reconnecting) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Switch(on, onCheckedChange = { toggle() }, enabled = enabled)
            }
            AnimatedVisibility(cause != null) {
                Text(
                    cause?.let { stringResource(it) }.orEmpty(),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 20.dp),
                )
            }
            AnimatedVisibility(error != null) {
                Column(Modifier.padding(start = 24.dp, end = 24.dp, bottom = if (inlineForget) 12.dp else 20.dp)) {
                    Text(
                        error?.let { stringResource(it) }.orEmpty(),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (inlineForget) {
                        TextButton(
                            onClick = onForget,
                            enabled = !forgetting,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.padding(top = 4.dp).offset(x = (-8).dp),
                        ) {
                            Text(stringResource(R.string.forget))
                        }
                    }
                }
            }
            AnimatedVisibility(busy) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(4.dp),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                )
            }
        }
    }

    private fun summary(peer: PeerStatus, text: (Int) -> String) = when {
        !peer.online -> text(if (peer.paused) R.string.paused else R.string.peer_offline)
        peer.rttMs != null -> pathText(peer.path, text) + " · " + getString(R.string.ms, peer.rttMs)
        else -> pathText(peer.path, text)
    }

    private fun pathText(path: String?, text: (Int) -> String) = text(when (path) {
        "direct" -> R.string.direct
        "relay" -> R.string.relayed
        else -> R.string.online
    })

    private fun LazyListScope.devices(peers: List<PeerStatus>) {
        item { Subheader(R.string.devices) }
        if (peers.isEmpty()) item {
            ListItem(headlineContent = { Text(stringResource(R.string.no_devices), color = MaterialTheme.colorScheme.onSurfaceVariant) })
        }
        items(peers.sortedWith(compareBy({ !it.online }, { it.peer.name })), key = { it.peer.key }) { peer ->
            ListItem(
                headlineContent = { Text(peer.peer.name, maxLines = 1) },
                supportingContent = { Text(summary(peer, ::getString)) },
                leadingContent = { Avatar(peer) },
                modifier = Modifier.clickable { go(Route.Peer(peer.peer.key)) }.animateItem(),
            )
        }
    }

    @Composable
    private fun Avatar(peer: PeerStatus) {
        Box {
            Box(
                Modifier.size(40.dp).clip(CircleShape).background(
                    if (peer.online) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest
                ),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    peer.peer.name.take(1).uppercase(),
                    style = MaterialTheme.typography.titleMedium,
                    color = if (peer.online) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (peer.online) Box(
                Modifier.align(Alignment.BottomEnd).size(14.dp).clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surface).padding(2.dp).clip(CircleShape).background(okColor)
            )
        }
    }

    @Composable
    private fun PeerPage(screen: Screen, key: String, snack: SnackbarHostState) {
        val peer = screen.peers.firstOrNull { it.peer.key == key }
        val copy = Copier(snack)
        var port by remember { mutableStateOf("") }
        var testing by remember { mutableStateOf(false) }
        var outcome by remember { mutableStateOf<Outcome?>(null) }
        val scope = rememberCoroutineScope()
        val keyboard = LocalSoftwareKeyboardController.current
        val run: () -> Unit = run@{
            val number = port.toIntOrNull()
            if (number == null || number !in 1..65535) {
                outcome = Outcome(getString(R.string.port_invalid), false)
                return@run
            }
            val node = Connection.node
            if (node == null) {
                outcome = Outcome(getString(R.string.dial_off), false)
                return@run
            }
            keyboard?.hide()
            testing = true
            outcome = null
            scope.launch {
                outcome = probe(node, key, number)
                testing = false
            }
        }
        Scaffold(snackbarHost = { SnackbarHost(snack) }, topBar = { Bar(peer?.peer?.name.orEmpty(), { go(Route.Home) }) }) { padding ->
            if (peer == null) return@Scaffold
            LazyColumn(contentPadding = padding, modifier = Modifier.fillMaxSize()) {
                item {
                    Detail(R.string.state, stringResource(when {
                        peer.online -> R.string.online
                        peer.paused -> R.string.paused
                        else -> R.string.peer_offline
                    }))
                }
                if (peer.online && peer.path != null) item { Detail(R.string.path, pathText(peer.path, ::getString)) }
                if (peer.online && peer.rttMs != null) item { Detail(R.string.latency, getString(R.string.ms, peer.rttMs)) }
                if (peer.peer.ip6.isNotEmpty()) item { Detail(R.string.address, peer.peer.ip6) { copy(peer.peer.ip6) } }
                if (peer.peer.tags.isNotEmpty()) item { Detail(R.string.tags, peer.peer.tags.joinToString(", ")) }
                item { Subheader(R.string.test_port) }
                item {
                    Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.Top) {
                        OutlinedTextField(
                            value = port,
                            onValueChange = { value -> port = value.filter(Char::isDigit).take(5) },
                            label = { Text(stringResource(R.string.port)) },
                            placeholder = { Text(stringResource(R.string.port_example)) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Go),
                            keyboardActions = KeyboardActions(onGo = { if (port.isNotEmpty() && !testing) run() }),
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(12.dp))
                        Button(
                            onClick = run,
                            enabled = port.isNotEmpty() && !testing,
                            modifier = Modifier.padding(top = 8.dp).height(48.dp),
                        ) { Text(stringResource(R.string.test)) }
                    }
                }
                item {
                    AnimatedVisibility(testing) {
                        LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 16.dp))
                    }
                    AnimatedVisibility(outcome != null) {
                        val shown = outcome
                        if (shown != null) ListItem(
                            headlineContent = { Text(shown.text) },
                            leadingContent = { Glyph(if (shown.good) R.drawable.ic_pass else R.drawable.ic_fail, if (shown.good) okColor else MaterialTheme.colorScheme.error) },
                        )
                    }
                }
            }
        }
    }

    private suspend fun probe(node: dev.latchet.Node, key: String, port: Int): Outcome {
        val started = SystemClock.elapsedRealtime()
        return try {
            node.dial(key, port, 10.seconds).close()
            Outcome(getString(R.string.dial_ok, port, SystemClock.elapsedRealtime() - started), true)
        } catch (e: LatchetException) {
            Outcome(when (e.code) {
                "port_not_published" -> getString(R.string.dial_not_published)
                "service_unavailable" -> getString(R.string.dial_unavailable)
                "policy_denied" -> getString(R.string.dial_denied)
                "peer_paused" -> getString(R.string.dial_paused)
                "peer_unreachable", "timeout" -> getString(R.string.dial_unreachable)
                "not_running" -> getString(R.string.dial_off)
                else -> getString(R.string.dial_failed, e.code)
            }, false)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The tunnel closed the node while the test was running.
            Outcome(getString(R.string.dial_off), false)
        }
    }

    @Composable
    private fun Detail(label: Int, value: String, action: (() -> Unit)? = null) {
        ListItem(
            headlineContent = { Text(stringResource(label)) },
            supportingContent = { Text(value) },
            modifier = if (action != null) Modifier.clickable(onClick = action) else Modifier,
        )
    }

    private enum class Level { PASS, WARN, FAIL, IDLE }

    @Composable
    private fun Check(level: Level, label: Int, value: String, hint: String? = null) {
        ListItem(
            headlineContent = { Text(stringResource(label)) },
            supportingContent = { Text(if (hint == null) value else "$value\n$hint") },
            leadingContent = {
                when (level) {
                    Level.PASS -> Glyph(R.drawable.ic_pass, okColor)
                    Level.WARN -> Glyph(R.drawable.ic_warn, warnColor)
                    Level.FAIL -> Glyph(R.drawable.ic_fail, MaterialTheme.colorScheme.error)
                    Level.IDLE -> Glyph(R.drawable.ic_idle)
                }
            },
        )
    }

    @Composable
    private fun Diagnose(screen: Screen, snack: SnackbarHostState) {
        val copy = Copier(snack)
        val connectivity = getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val networks = connectivity.allNetworks.mapNotNull { network ->
            connectivity.getNetworkCapabilities(network)?.takeIf {
                !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            }?.let { network to it }
        }
        val uplink = networks.firstOrNull { it.second.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) } ?: networks.firstOrNull()
        val kind = uplink?.second?.let {
            when {
                it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                else -> "other"
            }
        }
        val validated = uplink?.second?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        // Strict Private DNS sends every lookup to the chosen server, which cannot answer for network names.
        val privateDns = networks.firstNotNullOfOrNull { connectivity.getLinkProperties(it.first)?.privateDnsServerName }
        val online = screen.peers.count { it.online }
        val direct = screen.peers.count { it.online && it.path == "direct" }
        val version = Regex("""\d+\.\d+\.\d+\S*""").find(Latchet.version)?.value ?: Latchet.version
        val report = listOf(
            "Latchet ${Latchet.version} (${Latchet.commit}) Android app",
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}",
            "network: ${kind ?: "none"}, validated=$validated",
            "node: ${screen.phase.name.lowercase()}, code=${screen.code ?: "-"}",
            "peers: ${screen.peers.size} visible, $online online, $direct direct, ${screen.peers.count { it.online && it.path == "relay" }} relay",
            "private_dns: ${if (privateDns != null) "strict" else "off_or_automatic"}",
            "autostart: ${prefs.getBoolean("autostart", false)}",
        ).joinToString("\n")
        Scaffold(snackbarHost = { SnackbarHost(snack) }, topBar = { Bar(stringResource(R.string.diagnose), { go(Route.Home) }) }) { padding ->
            LazyColumn(contentPadding = padding, modifier = Modifier.fillMaxSize()) {
                item {
                    when {
                        uplink == null -> Check(Level.FAIL, R.string.check_network, stringResource(R.string.net_none), stringResource(R.string.net_none_hint))
                        !validated -> Check(Level.WARN, R.string.check_network, stringResource(R.string.net_unchecked), stringResource(R.string.net_unchecked_hint))
                        else -> Check(Level.PASS, R.string.check_network, stringResource(when (kind) {
                            "wifi" -> R.string.net_wifi
                            "cellular" -> R.string.net_cell
                            "ethernet" -> R.string.net_ethernet
                            else -> R.string.net_other
                        }))
                    }
                }
                item {
                    when (screen.phase) {
                        Phase.CONNECTED -> Check(Level.PASS, R.string.check_server, stringResource(R.string.connected))
                        Phase.CONNECTING -> Check(Level.WARN, R.string.check_server,
                            stringResource(if (screen.code == null) R.string.connecting else R.string.reconnecting),
                            reconnectCause(screen.code)?.let { stringResource(it) })
                        Phase.ERROR -> Check(Level.FAIL, R.string.check_server, stringResource(R.string.offline), stringResource(failure(screen.code)))
                        else -> Check(Level.IDLE, R.string.check_server, stringResource(R.string.offline), stringResource(R.string.check_off_hint))
                    }
                }
                if (screen.phase == Phase.CONNECTED) item {
                    when {
                        screen.peers.isEmpty() -> Check(Level.WARN, R.string.devices, stringResource(R.string.devices_none), stringResource(R.string.no_devices))
                        online == 0 -> Check(Level.WARN, R.string.devices, stringResource(R.string.devices_offline))
                        else -> Check(Level.PASS, R.string.devices, stringResource(R.string.devices_summary, online, direct),
                            if (direct == 0) stringResource(R.string.relay_hint) else null)
                    }
                }
                if (privateDns != null) item {
                    Check(Level.WARN, R.string.check_dns, privateDns, stringResource(R.string.dns_hint, privateDns))
                }
                item { HorizontalDivider(Modifier.padding(vertical = 8.dp)) }
                item { Detail(R.string.version, version) }
                item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.copy_report)) },
                        supportingContent = { Text(stringResource(R.string.report_hint)) },
                        leadingContent = { Glyph(R.drawable.ic_copy) },
                        modifier = Modifier.clickable { copy(report) },
                    )
                }
            }
        }
    }

    @Composable
    private fun Sign() {
        Scaffold(topBar = {
            @OptIn(ExperimentalMaterial3Api::class)
            TopAppBar(
                title = { Text(stringResource(R.string.sign_title)) },
                navigationIcon = { IconButton(onClick = { go(Route.Home) }) { Icon(Icons.Default.Close, stringResource(R.string.cancel)) } },
            )
        }) { padding ->
            AnimatedContent(signIn, transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) }, label = "sign",
                modifier = Modifier.padding(padding)) { step ->
                Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
                    when (step) {
                        SignIn.Preparing -> Row(Modifier.padding(vertical = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp)
                            Spacer(Modifier.width(16.dp))
                            Text(stringResource(R.string.preparing), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        is SignIn.Code -> {
                            Text(stringResource(R.string.code), style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 16.dp, bottom = 12.dp))
                            OutlinedCard(Modifier.fillMaxWidth()) {
                                SelectionContainer {
                                    Text(step.code, style = MaterialTheme.typography.displaySmall, fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.SemiBold, modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                                }
                            }
                            Text(stringResource(R.string.approve), style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 16.dp))
                            Spacer(Modifier.weight(1f))
                            Button(
                                onClick = {
                                    try {
                                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$HOST/device?code=${step.code}")))
                                    } catch (_: ActivityNotFoundException) {
                                        problem = R.string.login_error
                                        go(Route.Home)
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().height(52.dp),
                            ) { Text(stringResource(R.string.browser)) }
                            Spacer(Modifier.height(24.dp))
                        }
                        is SignIn.Ready -> {
                            ListItem(headlineContent = { Text(stringResource(R.string.network)) }, supportingContent = { Text(step.network) })
                            ListItem(headlineContent = { Text(stringResource(R.string.node)) }, supportingContent = { Text(step.name) })
                            Spacer(Modifier.weight(1f))
                            Button(onClick = { prepare(step.key, step.name, step.network) }, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                                Text(stringResource(R.string.join_action))
                            }
                            Spacer(Modifier.height(24.dp))
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun Scan() {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(
                factory = { context ->
                    Scanner(context) { value ->
                        runOnUiThread {
                            go(Route.Home)
                            val key = value?.trim()
                            when {
                                key == null -> problem = R.string.camera
                                !valid(key) -> problem = R.string.invalid
                                else -> { problem = null; join.open(key) }
                            }
                        }
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            IconButton(onClick = { go(Route.Home) }, modifier = Modifier.statusBarsPadding().padding(8.dp)) {
                Icon(Icons.Default.Close, stringResource(R.string.cancel), tint = Color.White)
            }
            Text(
                stringResource(R.string.aim),
                color = Color.White,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 40.dp)
                    .clip(RoundedCornerShape(20.dp)).background(Color(0x99000000)).padding(horizontal = 16.dp, vertical = 10.dp),
            )
        }
    }

    @Composable
    private fun JoinDialog(form: JoinForm) {
        var invalid by remember { mutableStateOf(false) }
        val preview = form.preview
        val dead = preview == Preview.Dead
        val submit = submit@{
            val key = form.key.trim()
            if (key.isEmpty() || dead) return@submit
            if (!valid(key)) invalid = true
            else {
                val name = deviceName(form.name)
                join.close()
                prepare(key, name, (preview as? Preview.Network)?.name)
            }
        }
        AlertDialog(
            onDismissRequest = join::close,
            title = { Text(stringResource(R.string.join)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    if (!form.scanned) OutlinedTextField(
                        value = form.key,
                        onValueChange = { join.type(it.take(16384)); invalid = false },
                        label = { Text(stringResource(R.string.key)) },
                        singleLine = true,
                        isError = invalid,
                        supportingText = if (invalid) { { Text(stringResource(R.string.invalid)) } } else null,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { submit() }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    when (preview) {
                        null -> Unit
                        Preview.Looking -> Target(R.string.network) {
                            CircularProgressIndicator(Modifier.padding(top = 4.dp).size(20.dp), strokeWidth = 2.dp)
                        }
                        is Preview.Network -> Target(R.string.network) { TargetName(preview.name) }
                        is Preview.Server -> Target(R.string.server) { TargetName(preview.host) }
                        Preview.Dead -> Text(stringResource(R.string.key_dead), color = MaterialTheme.colorScheme.error)
                    }
                    if (!dead) OutlinedTextField(
                        value = form.name,
                        onValueChange = { join.rename(it.take(63)) },
                        label = { Text(stringResource(R.string.node_name)) },
                        singleLine = true,
                        supportingText = {
                            Text(
                                if (preview is Preview.Network && preview.suffix.isNotEmpty())
                                    stringResource(R.string.node_address_hint, "${deviceName(form.name)}.${preview.suffix}")
                                else stringResource(R.string.node_name_hint)
                            )
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false, imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { submit() }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = submit, enabled = form.key.isNotBlank() && !dead) { Text(stringResource(R.string.join_action)) }
            },
            dismissButton = { TextButton(onClick = join::close) { Text(stringResource(R.string.cancel)) } },
        )
    }

    @Composable
    private fun Target(label: Int, value: @Composable () -> Unit) {
        Column {
            Text(stringResource(label), style = MaterialTheme.typography.labelMedium)
            value()
        }
    }

    @Composable
    private fun TargetName(text: String) =
        Text(text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
}
