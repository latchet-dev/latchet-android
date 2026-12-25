package dev.latchet.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.provider.Settings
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
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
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
import dev.latchet.PeerStatus
import kotlinx.coroutines.launch
import java.io.File

private fun stopTunnel(context: Context) {
    context.startService(Intent(context, Tunnel::class.java).setAction("stop"))
}

/** Removes one saved profile's identity and settings. The tunnel must no longer be running. */
private fun deleteProfile(context: Context, profileId: String): Boolean {
    val store = ProfileStore.from(context)
    if (!store.deleteProfile(profileId)) return false
    Connection.screen.value = Screen()
    return true
}

class Main : ComponentActivity() {
    private val profilePrefs by lazy { getSharedPreferences(PROFILES_PREFS_NAME, MODE_PRIVATE) }
    private val profileStore by lazy { ProfileStore.from(this) }
    private val model by viewModels<MainViewModel>()
    private val join by viewModels<Join>()

    private val vpnConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode != RESULT_OK) {
            join.pending = null
            model.problem = R.string.denied
        }
        // If the process died while Android asked, the key went with it and there is nothing to connect.
        else if (join.pending != null || profileStore.activeProfile()?.name?.isNotBlank() == true) connect()
    }

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) go(Route.Scan) else model.problem = R.string.camera
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        profileStore.migrateLegacyIfNeeded()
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

    private fun go(next: Route) = model.go(next)

    private fun valid(key: String) = validJoinKey(key)

    private fun prepare(key: String?, name: String? = null, network: String? = null) {
        if (key != null && !valid(key)) {
            model.problem = R.string.invalid
            return
        }
        model.problem = null
        join.pending = key?.let { PendingJoin(it, name, network) }
        val prompt = VpnService.prepare(this)
        if (prompt == null) connect() else vpnConsent.launch(prompt)
    }

    private fun launchTunnel(pending: PendingJoin?, profileId: String?) {
        Connection.screen.value = Screen(phase = Phase.CONNECTING)
        Connection.key = pending?.key
        Connection.requestedName = pending?.name
        Connection.networkName = pending?.network
        Connection.profileId = profileId
        val intent = Intent(this, Tunnel::class.java)
        if (profileId != null) intent.putExtra(Tunnel.EXTRA_PROFILE_ID, profileId)
        startForegroundService(intent)
    }

    private fun connect() {
        val pending = join.pending
        join.pending = null
        join.close()
        go(Route.Home)
        val targetId = if (pending != null) null else profileStore.activeProfile()?.id
        if (!Connection.screen.value.idle) {
            val app = applicationContext
            model.connectAfterStop(Connection.screen, { stopTunnel(app) }) {
                launchTunnel(pending, targetId)
            }
        } else {
            launchTunnel(pending, targetId)
        }
    }

    private fun openAppSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            // Keep the camera permission message visible when Settings cannot be opened.
        }
    }

    private fun openTroubleshooting(code: String?) {
        openUrl(troubleshootingUrl(getString(R.string.troubleshooting_url), code))
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            // Ignore when no browser handler is installed on the device.
        }
    }

    private fun stop() = stopTunnel(this)

    /** Drops the last failure's message before another attempt to join. */
    private fun clearFailure() {
        model.problem = null
        if (Connection.screen.value.phase == Phase.ERROR) Connection.screen.value = Screen()
    }

    private fun scan() {
        clearFailure()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) go(Route.Scan)
        else cameraPermission.launch(Manifest.permission.CAMERA)
    }

    private fun forgetNetwork(profileId: String) {
        // The model outlives this activity, so the work must not hold on to it.
        val app = applicationContext
        model.forgetNetwork(Connection.screen, { stopTunnel(app) }, { deleteProfile(app, profileId) })
    }

    private fun switchProfile(profileId: String) {
        val app = applicationContext
        model.switchProfile(
            screens = Connection.screen,
            stop = { stopTunnel(app) },
            switchTo = {
                val switched = ProfileStore.from(app).setActive(profileId)
                if (switched) Connection.screen.value = Screen()
                switched
            },
            restart = {
                if (VpnService.prepare(app) == null) {
                    Connection.screen.value = Screen(phase = Phase.CONNECTING)
                    Connection.profileId = profileId
                    app.startForegroundService(
                        Intent(app, Tunnel::class.java).putExtra(Tunnel.EXTRA_PROFILE_ID, profileId),
                    )
                }
            },
        )
    }

    private fun sign() {
        clearFailure()
        model.startSignIn()
    }

    /** Observes the profile registry so switching, adding, or forgetting a profile updates the UI immediately. */
    @Composable
    private fun profileRegistry(): State<ProfileRegistryState> = produceState(profileStore.state()) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> value = profileStore.state() }
        profilePrefs.registerOnSharedPreferenceChangeListener(listener)
        value = profileStore.state()
        awaitDispose { profilePrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    @Composable
    private fun App() {
        val screen by Connection.screen.collectAsState()
        val registry by profileRegistry()
        val active = registry.active
        val snack = remember { SnackbarHostState() }
        BackHandler(model.route != Route.Home) { go(Route.Home) }
        AnimatedContent(
            targetState = model.route,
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
                    val name = screen.name.ifEmpty { active?.name.orEmpty() }
                    if (name.isEmpty() && !screen.active && screen.phase != Phase.STOPPING) Start(screen)
                    else Status(
                        screen = screen,
                        registry = registry,
                        active = active,
                        name = name,
                        network = networkLabel(screen, active?.displayName, active?.suffix),
                        snack = snack,
                    )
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
        val error = (if (join.form == null) model.problem else null) ?: if (screen.phase == Phase.ERROR) failure(screen.code) else null
        val errorCode = if (join.form == null && model.problem == null && screen.phase == Phase.ERROR) screen.code else null
        Scaffold { padding ->
            BoxWithConstraints(Modifier.fillMaxSize().padding(padding)) {
                Column(
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight).padding(horizontal = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Spacer(Modifier.height(0.dp))
                    Column(Modifier.padding(vertical = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(
                            Modifier.size(88.dp).clip(RoundedCornerShape(24.dp)).background(Color(0xFF1C1815)),
                            contentAlignment = Alignment.Center,
                        ) { Image(painterResource(R.drawable.mark), null, Modifier.size(132.dp)) }
                        Spacer(Modifier.height(24.dp))
                        Text("Latchet", style = MaterialTheme.typography.headlineMedium)
                    }
                    Column(Modifier.fillMaxWidth()) {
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
                            Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                                Text(
                                    error?.let { stringResource(it) }.orEmpty(),
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    if (showCameraSettings(error)) {
                                        TextButton(
                                            onClick = ::openAppSettings,
                                            contentPadding = PaddingValues(horizontal = 0.dp),
                                        ) {
                                            Text(stringResource(R.string.open_settings))
                                        }
                                    }
                                    TextButton(
                                        onClick = { openTroubleshooting(errorCode) },
                                        contentPadding = PaddingValues(horizontal = 0.dp),
                                    ) {
                                        Text(stringResource(R.string.troubleshooting))
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(24.dp))
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Status(
        screen: Screen,
        registry: ProfileRegistryState,
        active: Profile?,
        name: String,
        network: String,
        snack: SnackbarHostState,
    ) {
        val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
        val copy = Copier(snack)
        var menu by rememberSaveable { mutableStateOf(false) }
        var confirming by rememberSaveable { mutableStateOf(false) }
        var switcherOpen by rememberSaveable { mutableStateOf(false) }
        val idle = screen.idle
        val busy = model.forgetting || model.switching
        val error = model.problem ?: if (screen.phase == Phase.ERROR) failure(screen.code) else null
        Scaffold(
            modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
            snackbarHost = { SnackbarHost(snack) },
            topBar = {
                LargeTopAppBar(
                    title = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .clickable(enabled = !busy) { switcherOpen = true }
                                .padding(end = 4.dp),
                        ) {
                            Text(network.ifBlank { "Latchet" })
                            Spacer(Modifier.width(4.dp))
                            Icon(
                                Icons.Default.ArrowDropDown,
                                contentDescription = stringResource(R.string.switch_network),
                            )
                        }
                    },
                    scrollBehavior = scroll,
                    actions = {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, stringResource(R.string.more)) }
                        DropdownMenu(menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.switch_network)) },
                                enabled = !busy,
                                onClick = {
                                    menu = false
                                    switcherOpen = true
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.forget)) },
                                enabled = !busy && active != null,
                                onClick = {
                                    menu = false
                                    if (!busy && active != null) confirming = true
                                },
                            )
                        }
                    },
                )
            },
        ) { padding ->
            LazyColumn(contentPadding = padding, modifier = Modifier.fillMaxSize()) {
                item { Switchboard(screen, error) { if (!busy && active != null) confirming = true } }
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
                item { ExitNode(screen, active) }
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
                    var on by remember(active?.id, active?.autostart) { mutableStateOf(active?.autostart ?: false) }
                    val set: (Boolean) -> Unit = { value ->
                        on = value
                        active?.let { profileStore.updateAutostart(it.id, value) }
                    }
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.autostart)) },
                        leadingContent = { Glyph(R.drawable.ic_power) },
                        trailingContent = { Switch(on, onCheckedChange = set, enabled = active != null) },
                        modifier = Modifier.clickable(enabled = active != null) { set(!on) },
                    )
                }
            }
        }
        if (switcherOpen) {
            ProfileSwitcherSheet(
                registry = registry,
                activeId = active?.id,
                busy = busy,
                onDismiss = { switcherOpen = false },
                onSelect = { profileId ->
                    switcherOpen = false
                    if (profileId != active?.id) switchProfile(profileId)
                },
                onSignIn = {
                    switcherOpen = false
                    sign()
                },
                onScan = {
                    switcherOpen = false
                    scan()
                },
                onJoinKey = {
                    switcherOpen = false
                    clearFailure()
                    join.open()
                },
            )
        }
        if (confirming && active != null) {
            AlertDialog(
                onDismissRequest = { confirming = false },
                title = { Text(stringResource(R.string.forget_title)) },
                text = { Text(stringResource(if (idle) R.string.forget_hint else R.string.forget_hint_active)) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            confirming = false
                            forgetNetwork(active.id)
                        },
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) { Text(stringResource(R.string.forget)) }
                },
                dismissButton = { TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.cancel)) } },
            )
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun ProfileSwitcherSheet(
        registry: ProfileRegistryState,
        activeId: String?,
        busy: Boolean,
        onDismiss: () -> Unit,
        onSelect: (String) -> Unit,
        onSignIn: () -> Unit,
        onScan: () -> Unit,
        onJoinKey: () -> Unit,
    ) {
        ModalBottomSheet(onDismissRequest = onDismiss) {
            Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
                Text(
                    stringResource(R.string.networks),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                )
                registry.profiles.forEach { profile ->
                    val isActive = profile.id == activeId
                    ListItem(
                        headlineContent = {
                            Text(
                                profile.label,
                                fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                            )
                        },
                        supportingContent = profile.name.takeIf { it.isNotBlank() }?.let { nodeName ->
                            { Text(nodeName) }
                        },
                        trailingContent = if (isActive) {
                            {
                                Icon(
                                    Icons.Default.Check,
                                    contentDescription = stringResource(R.string.active_network),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                        } else null,
                        colors = ListItemDefaults.colors(
                            containerColor = if (isActive) {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                            } else {
                                Color.Transparent
                            },
                        ),
                        modifier = Modifier.clickable(enabled = !busy) { onSelect(profile.id) },
                    )
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Text(
                    stringResource(R.string.add_network),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                )
                ListItem(
                    headlineContent = { Text(stringResource(R.string.sign)) },
                    leadingContent = { Glyph(R.drawable.ic_account) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable(enabled = !busy, onClick = onSignIn),
                )
                ListItem(
                    headlineContent = { Text(stringResource(R.string.scan)) },
                    leadingContent = { Glyph(R.drawable.ic_scan) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable(enabled = !busy, onClick = onScan),
                )
                ListItem(
                    headlineContent = { Text(stringResource(R.string.key_entry)) },
                    leadingContent = { Glyph(R.drawable.ic_phone) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable(enabled = !busy, onClick = onJoinKey),
                )
            }
        }
    }

    /** Only there when the network offers an exit node, or while the switch is still on without one. */
    @Composable
    private fun ExitNode(screen: Screen, active: Profile?) {
        var on by remember(active?.id, active?.exit) { mutableStateOf(active?.exit ?: false) }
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
            val set: (Boolean) -> Unit = { value ->
                on = value
                active?.let { profileStore.updateExit(it.id, value) }
                Connection.reload()
            }
            ListItem(
                headlineContent = { Text(stringResource(R.string.exit_node)) },
                supportingContent = {
                    Text(text, color = if (lost) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                },
                leadingContent = { Glyph(R.drawable.ic_exit) },
                trailingContent = { Switch(on, onCheckedChange = set, enabled = active != null) },
                modifier = Modifier.clickable(enabled = active != null) { set(!on) },
            )
        }
    }

    @Composable
    private fun Switchboard(screen: Screen, error: Int?, onForget: () -> Unit) {
        val on = screen.active
        val busy = screen.phase == Phase.CONNECTING || screen.phase == Phase.STOPPING
        val enabled = screen.phase != Phase.STOPPING && !model.forgetting && !model.switching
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
            model.problem = null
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
                val errorCode = if (model.problem == null && screen.phase == Phase.ERROR) screen.code else null
                Column(Modifier.padding(start = 24.dp, end = 24.dp, bottom = 12.dp)) {
                    Text(
                        error?.let { stringResource(it) }.orEmpty(),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.padding(top = 4.dp).offset(x = (-8).dp),
                    ) {
                        if (inlineForget) {
                            TextButton(
                                onClick = onForget,
                                enabled = !model.forgetting,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            ) {
                                Text(stringResource(R.string.forget))
                            }
                        }
                        TextButton(
                            onClick = { openTroubleshooting(errorCode) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Text(stringResource(R.string.troubleshooting))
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
        val probeState = model.peerProbe
        val active = probeState.key == key
        val port = if (active) probeState.port else ""
        val testing = active && probeState.testing
        val outcome = if (active) probeState.outcome else null
        val keyboard = LocalSoftwareKeyboardController.current
        val run: () -> Unit = {
            if (model.startProbe(key, Connection.node)) keyboard?.hide()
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
                            onValueChange = { value -> model.updatePort(key, value) },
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
                            headlineContent = { Text(probeOutcomeText(shown)) },
                            leadingContent = { Glyph(if (shown.good) R.drawable.ic_pass else R.drawable.ic_fail, if (shown.good) okColor else MaterialTheme.colorScheme.error) },
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun probeOutcomeText(outcome: ProbeOutcome): String = when (outcome) {
        is ProbeOutcome.Reachable -> stringResource(R.string.dial_ok, outcome.port, outcome.elapsedMs)
        is ProbeOutcome.Message -> stringResource(outcome.messageRes)
        is ProbeOutcome.Failed -> stringResource(R.string.dial_failed, outcome.code)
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
            "autostart: ${profileStore.activeProfile()?.autostart ?: false}",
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
                item {
                    val code = if (screen.phase == Phase.ERROR) screen.code else null
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.troubleshooting)) },
                        supportingContent = { Text(stringResource(R.string.troubleshooting_hint)) },
                        leadingContent = { Glyph(R.drawable.ic_diagnose) },
                        modifier = Modifier.clickable { openTroubleshooting(code) },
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
            AnimatedContent(model.signIn, transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) }, label = "sign",
                modifier = Modifier.padding(padding)) { step ->
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    Column(
                        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight).padding(horizontal = 24.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        when (step) {
                            SignIn.Preparing -> Row(Modifier.padding(vertical = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp)
                                Spacer(Modifier.width(16.dp))
                                Text(stringResource(R.string.preparing), color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            is SignIn.Code -> {
                                Column {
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
                                }
                                Column(Modifier.padding(top = 16.dp)) {
                                    Button(
                                        onClick = {
                                            try {
                                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$HOST/device?code=${step.code}")))
                                            } catch (_: ActivityNotFoundException) {
                                                go(Route.Home)
                                                model.problem = R.string.login_error
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth().height(52.dp),
                                    ) { Text(stringResource(R.string.browser)) }
                                    Spacer(Modifier.height(24.dp))
                                }
                            }
                            is SignIn.Ready -> {
                                Column {
                                    ListItem(headlineContent = { Text(stringResource(R.string.network)) }, supportingContent = { Text(step.network) })
                                    ListItem(headlineContent = { Text(stringResource(R.string.node)) }, supportingContent = { Text(step.name) })
                                }
                                Column(Modifier.padding(top = 16.dp)) {
                                    Button(onClick = { prepare(step.key, step.name, step.network) }, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                                        Text(stringResource(R.string.join_action))
                                    }
                                    AnimatedVisibility(model.problem != null) {
                                        Text(
                                            model.problem?.let { stringResource(it) }.orEmpty(),
                                            color = MaterialTheme.colorScheme.error,
                                            style = MaterialTheme.typography.bodyMedium,
                                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                                        )
                                    }
                                    Spacer(Modifier.height(24.dp))
                                }
                            }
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
                    Scanner(context) { outcome ->
                        runOnUiThread {
                            go(Route.Home)
                            val error = scanProblem(outcome)
                            if (error != null) model.problem = error
                            else if (outcome is ScanResult.Decoded) {
                                model.problem = null
                                join.open(outcome.text.trim())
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
        val dismiss = {
            model.problem = null
            join.close()
        }
        val submit = submit@{
            val key = form.key.trim()
            if (key.isEmpty() || dead) return@submit
            if (!valid(key)) {
                invalid = true
                model.problem = null
            } else {
                val name = deviceName(form.name)
                prepare(key, name, (preview as? Preview.Network)?.name)
            }
        }
        AlertDialog(
            onDismissRequest = dismiss,
            title = { Text(stringResource(R.string.join)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    if (!form.scanned) OutlinedTextField(
                        value = form.key,
                        onValueChange = { join.type(it.take(16384)); invalid = false; model.problem = null },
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
                        onValueChange = { join.rename(it.take(63)); model.problem = null },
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
                    AnimatedVisibility(model.problem != null) {
                        Text(
                            model.problem?.let { stringResource(it) }.orEmpty(),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = submit, enabled = form.key.isNotBlank() && !dead) { Text(stringResource(R.string.join_action)) }
            },
            dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } },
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
