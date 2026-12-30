package dev.latchet.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import dev.latchet.Latchet
import dev.latchet.PeerService
import dev.latchet.PeerStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

private fun stopTunnel(context: Context) {
    context.startService(Intent(context, Tunnel::class.java).setAction("stop"))
}

/** Removes the identity and settings this device has in one network. Its node must no longer be running. */
private fun deleteNetwork(context: Context, id: String): Boolean {
    if (!networkDir(context.noBackupFilesDir, id).deleteRecursively()) return false
    val prefs = context.networkPrefs()
    val othersRun = Connection.vpn.value.hasOthers(id)
    removeNetwork(prefs, id, othersRun)
    if (savedNetworks(prefs).isEmpty() && !othersRun) {
        File(context.noBackupFilesDir, "interface").deleteRecursively()
        // What joins that were cut short left behind.
        File(context.noBackupFilesDir, "networks").deleteRecursively()
        Connection.vpn.value = Vpn()
    }
    return true
}

private data class Saved(val networks: List<SavedNetwork>, val exit: ExitChoice)

class Main : ComponentActivity() {
    private val prefs by lazy { networkPrefs() }
    private val model by viewModels<MainViewModel>()
    private val join by viewModels<Join>()

    private val vpnConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode != RESULT_OK) {
            join.pending = null
            model.problem = R.string.denied
        }
        // If the process died while Android asked, the key went with it and there is nothing to connect.
        else if (join.pending != null || savedNetworks(prefs).isNotEmpty()) connect()
    }

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) go(Route.Scan(model.route)) else model.problem = R.string.camera
    }

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // Everything continues working if notifications are declined.
        if (granted) Connection.repostNotification?.invoke()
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

    override fun onResume() {
        super.onResume()
        syncAlwaysOnState()
        Connection.requestRefresh()
    }

    override fun onStop() {
        Connection.uiVisible.value = false
        if (!isChangingConfigurations) model.stopPing()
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

    private fun connect() {
        join.close()
        if (shouldReturnHomeOnConnect(model.route, join.pending != null)) go(Route.Home)
        Connection.joinCode.value = null
        if (Connection.vpn.value.idle) {
            Connection.vpn.value = Connection.vpn.value.copy(phase = Phase.CONNECTING, code = null, networks = emptyList())
        }
        Connection.join = join.pending
        join.pending = null
        startForegroundService(Intent(this, Tunnel::class.java))
    }

    private fun openAppSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            // Keep the camera permission message visible when Settings cannot be opened.
        }
    }

    private fun syncAlwaysOnState() {
        val current = Connection.vpn.value
        if (current.idle) {
            if (current.alwaysOn || current.lockdown) {
                Connection.vpn.value = current.copy(alwaysOn = false, lockdown = false)
            }
            return
        }
        // VpnService.isAlwaysOn() and isLockdownEnabled() return false whenever no TUN interface
        // is established, so only query live values while connected.
        if (current.phase != Phase.CONNECTED) return
        val (alwaysOn, lockdown) = try {
            val service = VpnService()
            service.isAlwaysOn to service.isLockdownEnabled
        } catch (_: RuntimeException) {
            return
        }
        if (current.alwaysOn != alwaysOn || current.lockdown != lockdown) {
            Connection.vpn.value = current.copy(alwaysOn = alwaysOn, lockdown = lockdown)
        }
    }

    private fun requestNotificationPermissionOnce(phase: Phase) {
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!shouldRequestNotificationPermission(
                sdkInt = Build.VERSION.SDK_INT,
                phase = phase,
                alreadyGranted = granted,
                alreadyAsked = prefs.getBoolean(PREF_ASKED_NOTIFICATIONS, false),
            )
        ) {
            return
        }
        prefs.edit().putBoolean(PREF_ASKED_NOTIFICATIONS, true).apply()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun openVpnSettings() {
        for (action in listOf(Settings.ACTION_VPN_SETTINGS, Settings.ACTION_WIRELESS_SETTINGS, Settings.ACTION_SETTINGS)) {
            try {
                startActivity(Intent(action))
                return
            } catch (_: ActivityNotFoundException) {
                // Try the next settings fallback.
            }
        }
    }

    private fun openNetworkSettings() {
        try {
            startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS))
        } catch (_: ActivityNotFoundException) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (_: ActivityNotFoundException) {
                // Keep Diagnose open when no Settings activity is available.
            }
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

    private fun shareDiagnostics(report: String, snack: SnackbarHostState) {
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, getString(R.string.share_report_subject))
            putExtra(Intent.EXTRA_TEXT, report)
        }
        try {
            startActivity(Intent.createChooser(sendIntent, getString(R.string.share_report)))
        } catch (_: ActivityNotFoundException) {
            lifecycleScope.launch { snack.showSnackbar(getString(R.string.share_report_unavailable)) }
        }
    }

    private fun stop() = stopTunnel(this)

    /** Drops the last failure's message before another attempt to join. */
    private fun clearFailure() {
        model.problem = null
        Connection.joinCode.value = null
        if (Connection.vpn.value.phase == Phase.ERROR) {
            Connection.vpn.value = Connection.vpn.value.copy(phase = Phase.OFFLINE, code = null, networks = emptyList())
        }
    }

    private fun scan() {
        clearFailure()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) go(Route.Scan(model.route))
        else cameraPermission.launch(Manifest.permission.CAMERA)
    }

    private fun toggleNetwork(id: String, enabled: Boolean) {
        val app = applicationContext
        model.toggleNetwork(
            id = id,
            enabled = enabled,
            vpn = Connection.vpn,
            persist = { setNetworkEnabled(app.networkPrefs(), id, enabled) },
            leave = { Connection.leave?.invoke(id) },
            resume = { Connection.resume?.invoke(id) },
        )
    }

    private fun forgetNetwork(id: String) {
        // The model outlives this activity, so the work must not hold on to it.
        val app = applicationContext
        val others = savedNetworks(prefs).any { it.id != id } || Connection.vpn.value.hasOthers(id)
        val leave = Connection.leave.takeIf { others }
        Connection.joinCode.value = null
        if (model.forgetting) return
        Starting.leaving += id
        model.forgetNetwork(Connection.vpn, { stopTunnel(app) }, leave?.let { { it(id) } }, { Starting.leaving -= id }) {
            Starting.ended(id)
            deleteNetwork(app, id)
        }
    }

    private fun sign() {
        clearFailure()
        model.startSignIn()
    }

    private fun setExit(choice: ExitChoice): Boolean {
        val apply = Connection.applyExit
        if (apply != null) return apply(choice)
        writeExitChoice(prefs, choice)
        return true
    }

    private fun readSaved() = Saved(savedNetworks(prefs), readExitChoice(prefs))

    /** While disconnected, the saved networks are all that changes when one is forgotten, so the pages must observe them. */
    @Composable
    private fun saved(): State<Saved> = produceState(readSaved()) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> value = readSaved() }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        value = readSaved()
        awaitDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    @Composable
    private fun App() {
        val vpn by Connection.vpn.collectAsState()
        val visible by Connection.uiVisible.collectAsState()
        val saved by saved()
        val networks = networkScreens(vpn, saved.networks)
        val snack = remember { SnackbarHostState() }
        LaunchedEffect(vpn.phase, visible) {
            if (visible) requestNotificationPermissionOnce(vpn.phase)
        }
        BackHandler(model.route != Route.Home) { model.back() }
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
                Route.Home ->
                    if (networks.isEmpty() && !vpn.active && vpn.phase != Phase.STOPPING) Start(vpn)
                    else Status(vpn, networks, saved, snack)
                is Route.Network -> NetworkPage(
                    screen = networks.firstOrNull { it.id == current.id },
                    several = networks.size > 1,
                    vpn = vpn,
                    savedNetworks = saved.networks,
                    snack = snack,
                )
                is Route.Peer -> PeerPage(
                    networks.firstOrNull { it.id == current.network } ?: Screen(vpn.phase),
                    current.key,
                    vpn,
                    saved.networks.any { it.id == current.network },
                    snack,
                )
                Route.ExitNode -> ExitNodePage(networks, saved.exit, snack)
                Route.Diagnose -> Diagnose(vpn, networks, saved.exit, snack)
                Route.Add -> Add()
                is Route.Sign -> Sign(saved.networks)
                is Route.Scan -> Scan()
            }
        }
        join.form?.let { JoinDialog(it, saved.networks) }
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

    @Composable
    private fun exitSetter(snack: SnackbarHostState): (ExitChoice) -> Unit {
        val scope = rememberCoroutineScope()
        val failed = stringResource(R.string.exit_change_failed)
        return { choice ->
            if (!setExit(choice)) {
                scope.launch { snack.showSnackbar(failed) }
            }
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
    private fun Glyph(
        id: Int,
        tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier: Modifier = Modifier,
    ) = Icon(painterResource(id), null, tint = tint, modifier = modifier)

    @Composable
    private fun Start(vpn: Vpn) {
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
                        // A first join that failed leaves nothing saved, so its reason shows here.
                        JoinOptions(if (vpn.phase == Phase.ERROR) failure(vpn.code) else null, vpn.code)
                        Spacer(Modifier.height(24.dp))
                    }
                }
            }
        }
    }

    /** The ways to join a network, with the reason the last attempt gave. */
    @Composable
    private fun JoinOptions(failure: Int?, code: String?) {
        val problem = if (join.form == null) model.problem else null
        val error = problem ?: failure
        val errorCode = code.takeIf { problem == null && failure != null && it != UNENROLLED }
        Column(Modifier.fillMaxWidth()) {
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
        }
    }

    @Composable
    private fun Add() {
        Scaffold(topBar = { Bar(stringResource(R.string.join), model::back) }) { padding ->
            Column(
                Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 16.dp),
            ) {
                Text(
                    stringResource(R.string.join_another_hint),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 24.dp),
                )
                JoinOptions(null, null)
            }
        }
    }

    /** The home page: one network as it is, or a list when there are several. */
    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Status(vpn: Vpn, networks: List<Screen>, saved: Saved, snack: SnackbarHostState) {
        val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
        val single = networks.singleOrNull()
        val joinCode by Connection.joinCode.collectAsState()
        var menu by rememberSaveable { mutableStateOf(false) }
        var confirmingId by rememberSaveable { mutableStateOf<String?>(null) }
        val error = switchboardError(vpn, networks, model.problem)
        val canAdd = networks.size < MAX_NETWORKS && !model.forgetting
        Scaffold(
            modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
            snackbarHost = { SnackbarHost(snack) },
            topBar = {
                LargeTopAppBar(
                    title = { Text(single?.label?.ifBlank { null } ?: "Latchet") },
                    scrollBehavior = scroll,
                    actions = {
                        if (single != null) {
                            IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, stringResource(R.string.more)) }
                            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.join_another)) },
                                    enabled = canAdd && saved.networks.isNotEmpty(),
                                    onClick = {
                                        menu = false
                                        add()
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.forget)) },
                                    enabled = !model.forgetting,
                                    onClick = {
                                        menu = false
                                        if (!model.forgetting) confirmingId = single.id
                                    },
                                )
                            }
                        }
                    },
                )
            },
        ) { padding ->
            LazyColumn(
                contentPadding = padding,
                modifier = Modifier.fillMaxSize().consumeWindowInsets(padding).imePadding(),
            ) {
                item {
                    Switchboard(vpn, networks, error) {
                        single?.let { if (!model.forgetting) confirmingId = it.id }
                    }
                }
                val failedJoin = joinCode
                if (failedJoin != null) {
                    item(key = "join_error") {
                        JoinErrorBanner(
                            code = failedJoin,
                            onDismiss = { Connection.joinCode.value = null },
                            onRetry = ::add,
                            onTroubleshooting = { openTroubleshooting(failedJoin.takeUnless { it == UNKNOWN_FAILURE }) },
                            modifier = Modifier.animateItem(),
                        )
                    }
                }
                if (single != null) item { ThisDevice(single, snack) }
                if (networks.size > 1) {
                    item(key = "networks") { Subheader(R.string.networks) }
                    items(networks, key = { "network:${it.id}" }) { network ->
                        val isSaved = saved.networks.any { it.id == network.id }
                        NetworkRow(
                            screen = network,
                            showSwitch = isSaved,
                            canToggle = isSaved && vpn.phase != Phase.STOPPING && !model.forgetting && network.id !in model.togglingNetworks,
                            modifier = Modifier.animateItem(),
                            onToggle = { enabled -> toggleNetwork(network.id, enabled) },
                            onForget = { if (!model.forgetting) confirmingId = network.id },
                        )
                    }
                    if (canAdd) item(key = "add") {
                        ListItem(
                            headlineContent = { Text(stringResource(R.string.join_another)) },
                            leadingContent = {
                                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                                    Icon(Icons.Default.Add, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            },
                            modifier = Modifier.clickable(onClick = ::add).animateItem(),
                        )
                    }
                    item(key = "networks_end") { HorizontalDivider(Modifier.padding(vertical = 8.dp)) }
                }
                item { ExitNode(vpn, networks, saved.exit, snack) }
                if (single?.phase == Phase.CONNECTED) devices(single, model.peerFilter)
                if (networks.size <= 1) item { HorizontalDivider(Modifier.padding(top = 8.dp)) }
                item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.diagnose)) },
                        leadingContent = { Glyph(R.drawable.ic_diagnose) },
                        modifier = Modifier.clickable { go(Route.Diagnose) },
                    )
                }
                item {
                    var on by remember { mutableStateOf(prefs.getBoolean(PREF_AUTOSTART, false)) }
                    val set = { value: Boolean ->
                        on = value
                        prefs.edit().putBoolean(PREF_AUTOSTART, value).apply()
                    }
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.autostart)) },
                        leadingContent = { Glyph(R.drawable.ic_power) },
                        trailingContent = { Switch(on, onCheckedChange = set) },
                        modifier = Modifier.clickable { set(!on) },
                    )
                }
                item {
                    val alwaysOnWarning = vpn.code == UNENROLLED || isLockdownWithoutExit(vpn, saved.exit.selection)
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.always_on_vpn)) },
                        supportingContent = {
                            Text(
                                stringResource(alwaysOnStatusRes(vpn, saved.exit.selection)),
                                color = if (alwaysOnWarning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        leadingContent = {
                            Glyph(
                                R.drawable.ic_shield,
                                if (alwaysOnWarning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        trailingContent = {
                            Icon(
                                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        modifier = Modifier.clickable { openVpnSettings() },
                    )
                }
            }
        }
        val confirming = confirmingId?.let { id -> networks.firstOrNull { it.id == id } }
        if (confirming != null) {
            val multi = networks.size > 1
            val label = if (multi) confirming.label.ifBlank { stringResource(R.string.network) } else null
            ForgetDialog(label, !multi && vpn.active, { confirmingId = null }) { forgetNetwork(confirming.id) }
        }
    }

    private fun add() {
        clearFailure()
        go(Route.Add)
    }

    /** This device as the network knows it. */
    @Composable
    private fun ThisDevice(screen: Screen, snack: SnackbarHostState) {
        val copy = Copier(snack)
        val dnsName = peerDnsName(screen.name, screen.suffix)
        val address = screen.ip6.takeIf { screen.active && it.isNotEmpty() }
        val value = dnsName ?: address
        val copyName = stringResource(if (dnsName != null) R.string.copy_dns_name else R.string.copy_address)
        ListItem(
            overlineContent = { Text(stringResource(R.string.node)) },
            headlineContent = { Text(screen.name) },
            supportingContent = value?.let { { Text(it) } },
            leadingContent = { Glyph(R.drawable.ic_phone) },
            trailingContent = value?.let { { Glyph(R.drawable.ic_copy) } },
            modifier = value?.let { Modifier.clickable(onClickLabel = copyName) { copy(it) } } ?: Modifier,
        )
        if (dnsName != null && address != null) {
            val copyAddress = stringResource(R.string.copy_address)
            ListItem(
                headlineContent = { Text(stringResource(R.string.address)) },
                supportingContent = { Text(address) },
                leadingContent = { Spacer(Modifier.size(24.dp)) },
                trailingContent = { Glyph(R.drawable.ic_copy) },
                modifier = Modifier.clickable(onClickLabel = copyAddress) { copy(address) },
            )
        }
    }

    @Composable
    private fun networkSummary(screen: Screen): String = when {
        !screen.enabled -> stringResource(R.string.paused)
        screen.phase == Phase.CONNECTED ->
            if (screen.peers.isEmpty()) stringResource(R.string.connected)
            else stringResource(R.string.devices_online, screen.peers.count { it.online && !it.paused }, screen.peers.size)
        screen.phase == Phase.CONNECTING -> stringResource(if (reconnectCause(screen.code) != null) R.string.reconnecting else R.string.connecting)
        screen.phase == Phase.STOPPING -> stringResource(R.string.stopping)
        screen.phase == Phase.ERROR -> stringResource(failure(screen.code))
        else -> stringResource(R.string.offline)
    }

    @Composable
    private fun NetworkRow(
        screen: Screen,
        showSwitch: Boolean,
        canToggle: Boolean,
        modifier: Modifier,
        onToggle: (Boolean) -> Unit,
        onForget: () -> Unit,
    ) {
        val label = screen.label.ifBlank { stringResource(R.string.network) }
        val connected = screen.enabled && screen.phase == Phase.CONNECTED
        val hasConflicts = screen.enabled && hasNetworkConflicts(screen)
        val cause = if (screen.enabled && screen.phase == Phase.CONNECTING) reconnectCause(screen.code) else null
        val forget = screen.enabled && requiresForget(screen)
        ListItem(
            headlineContent = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            supportingContent = {
                when {
                    hasConflicts -> {
                        val base = networkSummary(screen)
                        val conflict = pluralStringResource(R.plurals.refused_count, screen.refused.size, screen.refused.size)
                        val warn = warnColor
                        Text(
                            buildAnnotatedString {
                                append(base)
                                append(" · ")
                                withStyle(SpanStyle(color = warn)) {
                                    append(conflict)
                                }
                            },
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    cause != null -> {
                        Column {
                            Text(
                                stringResource(R.string.reconnecting),
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                stringResource(cause),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    else -> {
                        Text(
                            networkSummary(screen),
                            color = if (screen.enabled && screen.phase == Phase.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            leadingContent = { Initial(label, connected, warn = hasConflicts) },
            trailingContent = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (forget) {
                        TextButton(
                            onClick = onForget,
                            enabled = !model.forgetting,
                        ) {
                            Text(stringResource(R.string.forget_short))
                        }
                    } else if (showSwitch) {
                        Switch(
                            checked = screen.enabled,
                            onCheckedChange = onToggle,
                            enabled = canToggle,
                        )
                    }
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            modifier = modifier.clickable { go(Route.Network(screen.id)) },
        )
    }

    /** One of several networks: what the home page shows when there is only this one. */
    @Composable
    private fun NetworkPage(
        screen: Screen?,
        several: Boolean,
        vpn: Vpn,
        savedNetworks: List<SavedNetwork>,
        snack: SnackbarHostState,
    ) {
        // The network can go while its page is open: forgotten, or never joined after all.
        LaunchedEffect(screen == null || !several) { if (screen == null || !several) go(Route.Home) }
        if (screen == null) return
        var menu by rememberSaveable { mutableStateOf(false) }
        var confirming by rememberSaveable { mutableStateOf(false) }
        val label = screen.label.ifBlank { stringResource(R.string.network) }
        val saved = savedNetworks.any { it.id == screen.id }
        val canToggle = saved && vpn.phase != Phase.STOPPING && !model.forgetting && screen.id !in model.togglingNetworks
        Scaffold(
            snackbarHost = { SnackbarHost(snack) },
            topBar = {
                Bar(label, model::back) {
                    if (saved) {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, stringResource(R.string.more)) }
                        DropdownMenu(menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(if (screen.enabled) R.string.pause_network else R.string.resume_network)) },
                                enabled = canToggle,
                                onClick = {
                                    menu = false
                                    toggleNetwork(screen.id, !screen.enabled)
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.forget)) },
                                enabled = !model.forgetting,
                                onClick = {
                                    menu = false
                                    confirming = true
                                },
                            )
                        }
                    }
                }
            },
        ) { padding ->
            LazyColumn(
                contentPadding = padding,
                modifier = Modifier.fillMaxSize().consumeWindowInsets(padding).imePadding(),
            ) {
                if (screen.phase != Phase.CONNECTED) item(key = "phase") {
                    val paused = !screen.enabled
                    val failed = !paused && screen.phase == Phase.ERROR
                    val cause = if (!paused && screen.phase == Phase.CONNECTING) reconnectCause(screen.code) else null
                    ListItem(
                        headlineContent = {
                            Text(if (failed) stringResource(R.string.offline) else networkSummary(screen))
                        },
                        supportingContent = when {
                            paused -> { { Text(stringResource(R.string.network_paused_hint)) } }
                            failed -> { { Text(stringResource(failure(screen.code)), color = MaterialTheme.colorScheme.error) } }
                            cause != null -> { { Text(stringResource(cause)) } }
                            else -> null
                        },
                        leadingContent = {
                            Glyph(
                                if (failed) R.drawable.ic_fail else R.drawable.ic_idle,
                                if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        trailingContent = when {
                            paused && saved -> {
                                {
                                    TextButton(
                                        onClick = { toggleNetwork(screen.id, true) },
                                        enabled = canToggle,
                                    ) {
                                        Text(stringResource(R.string.resume))
                                    }
                                }
                            }
                            !paused && requiresForget(screen) -> {
                                { TextButton(onClick = { confirming = true }, enabled = !model.forgetting) { Text(stringResource(R.string.forget)) } }
                            }
                            else -> null
                        },
                    )
                }
                item(key = "device") { ThisDevice(screen, snack) }
                val refusalGroups = groupRefusals(screen.refused)
                if (refusalGroups.isNotEmpty()) {
                    itemsIndexed(refusalGroups, key = { index, group -> "refused:${group.ownerId ?: group.owner ?: ""}:$index" }) { _, group ->
                        val ipv6 = stringResource(R.string.refused_ipv6)
                        val refused = group.values.joinToString("\n") { it ?: ipv6 }
                        val headline = if (group.owner != null) {
                            stringResource(R.string.refused_by, group.owner)
                        } else {
                            stringResource(R.string.refused)
                        }
                        val hint = when {
                            group.owner == null -> stringResource(R.string.refused_hint)
                            group.ipv6Only -> stringResource(R.string.refused_by_ipv6_hint, group.owner)
                            else -> stringResource(R.string.refused_by_hint, group.owner)
                        }
                        val ownerId = group.ownerId?.takeIf { id -> savedNetworks.any { it.id == id && it.enabled } }
                        ListItem(
                            headlineContent = { Text(headline) },
                            supportingContent = {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(refused)
                                    Text(
                                        hint,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            },
                            leadingContent = { Glyph(R.drawable.ic_warn, warnColor) },
                            trailingContent = ownerId?.let { id ->
                                {
                                    TextButton(
                                        onClick = { toggleNetwork(id, false) },
                                        enabled = vpn.phase != Phase.STOPPING && !model.forgetting && id !in model.togglingNetworks,
                                    ) {
                                        Text(stringResource(R.string.pause))
                                    }
                                }
                            },
                        )
                    }
                    if (screen.phase == Phase.CONNECTED) {
                        item(key = "refused_end") { HorizontalDivider(Modifier.padding(top = 8.dp)) }
                    }
                }
                if (screen.phase == Phase.CONNECTED) devices(screen, model.peerFilter)
            }
        }
        if (confirming) ForgetDialog(label, false, { confirming = false }) { forgetNetwork(screen.id) }
    }

    /** With [network], one of several that is named and whose VPN goes on. */
    @Composable
    private fun ForgetDialog(network: String?, active: Boolean, dismiss: () -> Unit, forget: () -> Unit) {
        AlertDialog(
            onDismissRequest = dismiss,
            title = {
                Text(if (network == null) stringResource(R.string.forget_title) else stringResource(R.string.forget_title_named, network))
            },
            text = { Text(stringResource(if (active) R.string.forget_hint_active else R.string.forget_hint)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        dismiss()
                        forget()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text(stringResource(R.string.forget)) }
            },
            dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } },
        )
    }

    /** Only there when a network offers an exit node, or while exit routing is still enabled without one. */
    @Composable
    private fun ExitNode(vpn: Vpn, networks: List<Screen>, choice: ExitChoice, snack: SnackbarHostState) {
        val screen = exitScreen(networks, choice)
        val shown = screen ?: Screen(vpn.phase)
        val selection = choice.on(shown.id)
        val connected = vpn.phase == Phase.CONNECTED
        // With an exit node in more than one network there is a network to choose as well.
        val picker = useExitPicker(shown, selection) || networks.count { it.exits.isNotEmpty() } > 1 ||
            selection.enabled && networks.any { it.id != shown.id && it.exits.isNotEmpty() }
        val chooseExit = exitSetter(snack)
        val exit = exitState(shown, selection)
        val (text, lost) = when (exit) {
            is ExitState.Through -> stringResource(
                if (picker && selection == ExitSelection.Auto) R.string.exit_on_auto else R.string.exit_on,
                exit.name,
            ) to false
            is ExitState.Offered -> (
                if (picker) stringResource(R.string.exit_mode_off) else stringResource(R.string.exit_off, exit.name)
            ) to false
            is ExitState.Unreachable -> stringResource(
                if (picker) R.string.exit_unreachable_picker else R.string.exit_unreachable,
                exit.name,
            ) to true
            is ExitState.Withdrawn -> stringResource(R.string.exit_withdrawn_status, exit.name) to true
            ExitState.Missing -> stringResource(R.string.exit_missing) to true
            ExitState.Lost -> stringResource(R.string.exit_lost) to true
            ExitState.Forgotten -> stringResource(R.string.exit_forgotten) to true
            ExitState.Paused -> stringResource(R.string.exit_paused) to true
            ExitState.Waiting -> when {
                selection is ExitSelection.Pinned -> stringResource(
                    R.string.exit_waiting_pinned,
                    pinnedDisplayName(shown, selection),
                )
                picker && selection == ExitSelection.Auto -> stringResource(R.string.exit_waiting_auto)
                else -> stringResource(R.string.exit_waiting)
            } to false
            null -> (if (picker) stringResource(R.string.exit_mode_off) else "") to false
        }
        val on = selection.enabled
        val onToggle: (Boolean) -> Unit = {
            chooseExit(if (it) ExitChoice(shown.id, ExitSelection.Auto) else ExitChoice())
        }
        AnimatedVisibility(on || connected && screen != null) {
            ListItem(
                headlineContent = { Text(stringResource(if (picker) R.string.exit_node else R.string.exit_node_switch)) },
                supportingContent = {
                    Column {
                        Text(text, color = if (lost) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                        if (exit == ExitState.Paused) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.padding(top = 4.dp),
                            ) {
                                TextButton(
                                    onClick = { toggleNetwork(shown.id, true) },
                                    enabled = vpn.phase != Phase.STOPPING && !model.forgetting && shown.id !in model.togglingNetworks,
                                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp),
                                ) {
                                    Text(stringResource(R.string.resume))
                                }
                                TextButton(
                                    onClick = { chooseExit(ExitChoice()) },
                                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp),
                                ) {
                                    Text(stringResource(R.string.exit_turn_off))
                                }
                            }
                        }
                    }
                },
                leadingContent = { Glyph(R.drawable.ic_exit, if (lost) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant) },
                trailingContent = {
                    if (picker) {
                        Icon(
                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Switch(on, onCheckedChange = onToggle)
                    }
                },
                modifier = Modifier.clickable {
                    if (picker) go(Route.ExitNode) else onToggle(!on)
                },
            )
        }
    }

    @Composable
    private fun ExitNodePage(networks: List<Screen>, choice: ExitChoice, snack: SnackbarHostState) {
        val chooseExit = exitSetter(snack)
        val offering = networks.filter {
            (!(it.idle || it.phase == Phase.STOPPING) && it.exits.isNotEmpty()) || choice.on(it.id).enabled
        }
        Scaffold(
            topBar = { Bar(stringResource(R.string.exit_node), model::back) },
            snackbarHost = { SnackbarHost(snack) },
        ) { padding ->
            LazyColumn(
                contentPadding = padding,
                modifier = Modifier.fillMaxSize().selectableGroup(),
            ) {
                item(key = "none") {
                    val selected = !choice.selection.enabled
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.exit_none)) },
                        supportingContent = { Text(stringResource(R.string.exit_none_hint)) },
                        trailingContent = { RadioButton(selected = selected, onClick = null) },
                        modifier = Modifier.selectable(
                            selected = selected,
                            role = Role.RadioButton,
                            onClick = { chooseExit(ExitChoice()) },
                        ),
                    )
                }
                if (offering.isEmpty() && networks.any { it.phase == Phase.CONNECTED }) {
                    item(key = "divider") {
                        HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                    }
                    item(key = "empty") {
                        ListItem(
                            headlineContent = {
                                Text(
                                    stringResource(R.string.exit_none_available),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                        )
                    }
                }
                offering.forEach { exitChoices(it, choice.on(it.id), networks.size > 1, chooseExit) }
            }
        }
    }

    /** The exit nodes of one network, under its name when there are several networks. */
    private fun LazyListScope.exitChoices(
        screen: Screen,
        selection: ExitSelection,
        named: Boolean,
        chooseExit: (ExitChoice) -> Unit,
    ) {
        val disconnected = screen.idle || screen.phase == Phase.STOPPING
        val firstOnline = if (!disconnected) screen.exits.firstOrNull { name -> exitPeer(screen, name)?.online == true } else null
        val rows = exitRows(screen, selection)
        if (named) item(key = "network:${screen.id}") {
            Text(
                screen.label.ifBlank { stringResource(R.string.network) },
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 24.dp, bottom = 8.dp),
            )
        }
        item(key = "auto:${screen.id}") {
            val selected = selection == ExitSelection.Auto
            val autoHint = if (firstOnline != null) {
                stringResource(R.string.exit_auto_hint_active, firstOnline)
            } else {
                stringResource(R.string.exit_auto_hint)
            }
            ListItem(
                headlineContent = { Text(stringResource(R.string.exit_auto)) },
                supportingContent = { Text(autoHint) },
                trailingContent = { RadioButton(selected = selected, onClick = null) },
                modifier = Modifier.selectable(
                    selected = selected,
                    role = Role.RadioButton,
                    onClick = { chooseExit(ExitChoice(screen.id, ExitSelection.Auto)) },
                ),
            )
        }
        if (!named && (screen.phase == Phase.CONNECTED || rows.isNotEmpty())) {
            item(key = "divider") {
                HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            }
            item(key = "header") {
                Subheader(R.string.exit_available)
            }
        }
        if (screen.phase == Phase.CONNECTED && rows.isEmpty()) {
            item(key = "empty:${screen.id}") {
                ListItem(
                    headlineContent = {
                        Text(
                            stringResource(R.string.exit_none_available),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                )
            }
        }
        items(rows, key = { "exit:${screen.id}:${it.key ?: it.name}" }) { row ->
            val online = row.offered && !row.waiting && row.peer?.online == true
            val subtitle = exitRowSubtitle(
                offered = row.offered,
                peer = row.peer,
                peerSummary = { summary(it, ::getString) },
                withdrawn = { getString(R.string.exit_withdrawn) },
                offline = { getString(R.string.peer_offline) },
                waiting = row.waiting,
                waitingText = { getString(R.string.exit_waiting) },
            )
            val enabled = online && row.key != null
            ListItem(
                headlineContent = {
                    Text(row.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                },
                supportingContent = { Text(subtitle) },
                trailingContent = {
                    RadioButton(
                        selected = row.selected,
                        onClick = null,
                        enabled = enabled || row.selected,
                    )
                },
                modifier = Modifier
                    .then(if (!enabled && !row.selected) Modifier.alpha(0.5f) else Modifier)
                    .selectable(
                        selected = row.selected,
                        enabled = enabled,
                        role = Role.RadioButton,
                        onClick = {
                            row.key?.let { chooseExit(ExitChoice(screen.id, ExitSelection.Pinned(it, row.name))) }
                        },
                    ),
            )
        }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun JoinErrorBanner(
        code: String,
        onDismiss: () -> Unit,
        onRetry: () -> Unit,
        onTroubleshooting: () -> Unit,
        modifier: Modifier = Modifier,
    ) {
        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
            ),
            shape = RoundedCornerShape(28.dp),
            modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Column(Modifier.padding(start = 24.dp, end = 24.dp, top = 20.dp, bottom = 12.dp)) {
                Text(
                    stringResource(joinFailure(code)),
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodyMedium,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(top = 4.dp).offset(x = (-8).dp),
                ) {
                    TextButton(
                        onClick = onDismiss,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(stringResource(R.string.dismiss))
                    }
                    TextButton(
                        onClick = onRetry,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(stringResource(R.string.login_retry))
                    }
                    TextButton(
                        onClick = onTroubleshooting,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(stringResource(R.string.troubleshooting))
                    }
                }
            }
        }
    }

    @Composable
    private fun Switchboard(vpn: Vpn, networks: List<Screen>, error: Int?, onForget: () -> Unit) {
        val on = vpn.active
        val busy = vpn.phase == Phase.CONNECTING || vpn.phase == Phase.STOPPING
        val enabled = vpn.phase != Phase.STOPPING && !model.forgetting && (on || networks.isEmpty() || networks.any { it.enabled })
        val single = networks.singleOrNull()
        val reconnect = reconnectSummary(vpn, networks)
        val cause = reconnect.cause
        val inlineForget = single != null && requiresForget(single)
        val subtitle = when (vpn.phase) {
            Phase.CONNECTED -> R.string.connected
            Phase.CONNECTING -> if (reconnect.reconnecting) R.string.reconnecting else R.string.connecting
            Phase.STOPPING -> R.string.stopping
            else -> R.string.offline
        }
        val container by animateColorAsState(
            if (vpn.phase == Phase.CONNECTED) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
            tween(260), label = "vpn",
        )
        var confirmingDisconnect by rememberSaveable { mutableStateOf(false) }
        LaunchedEffect(on, vpn.lockdown) {
            if (!on || !vpn.lockdown) confirmingDisconnect = false
        }
        val toggle: () -> Unit = {
            model.problem = null
            when {
                on && vpn.lockdown -> confirmingDisconnect = true
                on -> stop()
                else -> prepare(null)
            }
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
                val errorCode = if (model.problem == null && vpn.phase == Phase.ERROR) vpn.code else null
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
        if (confirmingDisconnect && on && vpn.lockdown) {
            AlertDialog(
                onDismissRequest = { confirmingDisconnect = false },
                title = { Text(stringResource(R.string.disconnect_lockdown_title)) },
                text = { Text(stringResource(R.string.disconnect_lockdown_hint)) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            confirmingDisconnect = false
                            stop()
                        },
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) { Text(stringResource(R.string.disconnect)) }
                },
                dismissButton = {
                    TextButton(onClick = { confirmingDisconnect = false }) { Text(stringResource(R.string.cancel)) }
                },
            )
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

    private fun LazyListScope.devices(screen: Screen, filter: PeerFilter) {
        val peers = screen.peers
        val filtered = filterPeers(peers, filter)
        item(key = "devices_header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 24.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    stringResource(R.string.devices),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                if (filtered.totalCount > 0) {
                    val summaryText = if (filtered.hasActiveFilters) {
                        stringResource(R.string.devices_shown, filtered.peers.size, filtered.totalCount)
                    } else {
                        stringResource(R.string.devices_online, filtered.onlineCount, filtered.totalCount)
                    }
                    Text(
                        summaryText,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (peers.isEmpty()) {
            item(key = "devices_none") {
                ListItem(headlineContent = { Text(stringResource(R.string.no_devices), color = MaterialTheme.colorScheme.onSurfaceVariant) })
            }
            return
        }
        if (filtered.showSearch) {
            item(key = "devices_search") {
                val keyboard = LocalSoftwareKeyboardController.current
                OutlinedTextField(
                    value = filter.query,
                    onValueChange = model::updatePeerQuery,
                    placeholder = { Text(stringResource(R.string.search_devices)) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    trailingIcon = if (filter.query.isNotEmpty()) {
                        {
                            IconButton(onClick = { model.updatePeerQuery("") }) {
                                Icon(Icons.Default.Close, contentDescription = stringResource(R.string.clear_search))
                            }
                        }
                    } else null,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            item(key = "devices_online_chip") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    FilterChip(
                        selected = filter.onlineOnly,
                        onClick = model::toggleOnlineOnly,
                        label = { Text(stringResource(R.string.online)) },
                        leadingIcon = if (filter.onlineOnly) {
                            { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(FilterChipDefaults.IconSize)) }
                        } else null,
                    )
                }
            }
        }
        if (filtered.peers.isEmpty()) {
            item(key = "devices_empty_filter") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        stringResource(R.string.no_matching_devices),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FilledTonalButton(onClick = model::clearPeerFilter) {
                        Text(stringResource(R.string.clear_filters))
                    }
                }
            }
        } else {
            items(filtered.peers, key = { it.peer.key }) { peer ->
                ListItem(
                    headlineContent = { Text(peer.peer.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    supportingContent = { Text(summary(peer, ::getString)) },
                    leadingContent = { Initial(peer.peer.name, peer.online) },
                    modifier = Modifier.clickable { model.openPeer(peer, screen.id) }.animateItem(),
                )
            }
        }
    }

    @Composable
    private fun Initial(name: String, online: Boolean, warn: Boolean = false) {
        Box {
            Box(
                Modifier.size(40.dp).clip(CircleShape).background(
                    if (online) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest
                ),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    name.take(1).uppercase(),
                    style = MaterialTheme.typography.titleMedium,
                    color = if (online) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (online) Box(
                Modifier.align(Alignment.BottomEnd).size(14.dp).clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surface).padding(2.dp).clip(CircleShape)
                    .background(if (warn) warnColor else okColor)
            )
        }
    }

    @Composable
    private fun PeerPage(screen: Screen, key: String, vpn: Vpn, hasSavedNetwork: Boolean, snack: SnackbarHostState) {
        val livePeer = screen.peers.firstOrNull { it.peer.key == key }
        LaunchedEffect(key, livePeer) {
            model.syncPeerSnapshot(screen.peers)
        }
        val pageState = resolvePeerPageState(
            key = key,
            screen = screen,
            snapshot = model.peerSnapshot,
            hasSavedNetwork = hasSavedNetwork && vpn.idle,
        )
        val title = peerTitle(pageState, stringResource(R.string.node))
        val copy = Copier(snack)
        val probeState = model.peerProbe
        val active = probeState.key == key
        val port = if (active) probeState.port else ""
        val testing = active && probeState.testing
        val testingServicePort = if (active) probeState.testingServicePort else null
        val serviceOutcomes = if (active) probeState.serviceOutcomes else emptyMap()
        val anyTesting = active && probeState.anyTesting
        val outcome = if (active) probeState.outcome else null
        val pingState = model.peerPing
        val keyboard = LocalSoftwareKeyboardController.current
        val activeNode = Connection.nodes[screen.id]
        val canTestService = pageState is PeerPageState.Live && activeNode != null
        val run: () -> Unit = {
            if (model.startProbe(key, activeNode)) keyboard?.hide()
        }
        val runService: (Int) -> Unit = { servicePort ->
            if (model.testServicePort(key, servicePort, activeNode)) keyboard?.hide()
        }
        val runPing: () -> Unit = {
            keyboard?.hide()
            model.startPing(key, activeNode, screen.id)
        }
        val shownPeer = pageState.snapshot
        val shownDnsName = shownPeer?.let { peerDnsName(it.peer.name, screen.suffix, shared = it.peer.shared) }
        Scaffold(
            snackbarHost = { SnackbarHost(snack) },
            topBar = {
                Bar(
                    title = title,
                    back = model::back,
                    actions = {
                        if (pageState is PeerPageState.Live) {
                            IconButton(onClick = runPing) {
                                Icon(
                                    painterResource(R.drawable.ic_ping),
                                    contentDescription = stringResource(R.string.ping_device),
                                )
                            }
                        }
                    },
                )
            },
        ) { padding ->
            LazyColumn(
                contentPadding = padding,
                modifier = Modifier.fillMaxSize().consumeWindowInsets(padding).imePadding(),
            ) {
                when (pageState) {
                    is PeerPageState.Live -> {
                        val peer = pageState.peer
                        val dnsName = peerDnsName(peer.peer.name, screen.suffix, shared = peer.peer.shared)
                        item {
                            Detail(R.string.state, stringResource(when {
                                peer.online -> R.string.online
                                peer.paused -> R.string.paused
                                else -> R.string.peer_offline
                            }))
                        }
                        if (peer.online && peer.path != null) item { Detail(R.string.path, pathText(peer.path, ::getString)) }
                        if (peer.online && peer.rttMs != null) item { Detail(R.string.latency, getString(R.string.ms, peer.rttMs)) }
                        if (dnsName != null) item { Detail(R.string.dns_name, dnsName, R.string.copy_dns_name) { copy(dnsName) } }
                        if (peer.peer.ip6.isNotEmpty()) item { Detail(R.string.address, peer.peer.ip6, R.string.copy_address) { copy(peer.peer.ip6) } }
                        if (peer.peer.tags.isNotEmpty()) item { Detail(R.string.tags, peer.peer.tags.joinToString(", ")) }
                    }
                    is PeerPageState.Fallback -> {
                        item(key = "peer_fallback_notice") {
                            val noticeTitle = when (pageState.kind) {
                                PeerFallbackKind.DISCONNECTED ->
                                    if (screen.phase == Phase.STOPPING) R.string.stopping else R.string.offline
                                PeerFallbackKind.RECONNECTING ->
                                    if (reconnectCause(screen.code) != null) R.string.reconnecting else R.string.connecting
                                PeerFallbackKind.UNAVAILABLE -> R.string.peer_unavailable_title
                            }
                            val fallbackError = peerFallbackError(pageState.kind, screen, model.problem)
                            val noticeBody = when (pageState.kind) {
                                PeerFallbackKind.DISCONNECTED ->
                                    stringResource(fallbackError ?: R.string.peer_disconnected_notice)
                                PeerFallbackKind.RECONNECTING ->
                                    stringResource(reconnectCause(screen.code) ?: R.string.peer_reconnecting_notice)
                                PeerFallbackKind.UNAVAILABLE ->
                                    stringResource(R.string.peer_unavailable_notice)
                            }
                            val showErrorColor = fallbackError != null
                            val busy = pageState.kind == PeerFallbackKind.RECONNECTING || screen.phase == Phase.STOPPING
                            Card(
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                                shape = RoundedCornerShape(20.dp),
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                            ) {
                                Column(Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
                                    Text(
                                        stringResource(noticeTitle),
                                        style = MaterialTheme.typography.titleMedium,
                                    )
                                    Text(
                                        noticeBody,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = if (showErrorColor) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 6.dp),
                                    )
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier.padding(top = 12.dp),
                                    ) {
                                        if (pageState.canReconnect) {
                                            Button(
                                                onClick = { prepare(null) },
                                                enabled = !model.forgetting,
                                            ) {
                                                Text(stringResource(R.string.reconnect))
                                            }
                                            TextButton(onClick = model::back) {
                                                Text(stringResource(R.string.back_to_devices))
                                            }
                                        } else {
                                            FilledTonalButton(onClick = model::back) {
                                                Text(stringResource(R.string.back_to_devices))
                                            }
                                        }
                                    }
                                }
                                if (busy) {
                                    LinearProgressIndicator(
                                        modifier = Modifier.fillMaxWidth().height(4.dp),
                                        color = MaterialTheme.colorScheme.primary,
                                        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                                    )
                                }
                            }
                        }
                        val snapshot = pageState.snapshot
                        if (snapshot != null) {
                            val dnsName = peerDnsName(snapshot.peer.name, screen.suffix, shared = snapshot.peer.shared)
                            val hasDnsName = dnsName != null
                            val hasAddress = snapshot.peer.ip6.isNotEmpty()
                            val hasTags = snapshot.peer.tags.isNotEmpty()
                            if (pageState.kind == PeerFallbackKind.UNAVAILABLE && (hasDnsName || hasAddress || hasTags)) {
                                item { Subheader(R.string.last_seen) }
                            }
                            if (dnsName != null) {
                                item { Detail(R.string.dns_name, dnsName, R.string.copy_dns_name) { copy(dnsName) } }
                            }
                            if (hasAddress) {
                                item { Detail(R.string.address, snapshot.peer.ip6, R.string.copy_address) { copy(snapshot.peer.ip6) } }
                            }
                            if (hasTags) {
                                item { Detail(R.string.tags, snapshot.peer.tags.joinToString(", ")) }
                            }
                        }
                    }
                }
                if (shownPeer != null && shownPeer.services.isNotEmpty()) {
                    item(key = "published_services_header") { Subheader(R.string.published_services) }
                    item(key = "published_services_list") {
                        PublishedServicesSection(
                            services = shownPeer.services,
                            dnsName = shownDnsName,
                            ip6 = shownPeer.peer.ip6,
                            canTest = canTestService,
                            testingServicePort = testingServicePort,
                            serviceOutcomes = serviceOutcomes,
                            anyTesting = anyTesting,
                            onCopy = copy,
                            onTest = runService,
                        )
                    }
                }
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
                            keyboardActions = KeyboardActions(onGo = { if (port.isNotEmpty() && !anyTesting) run() }),
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(12.dp))
                        Button(
                            onClick = run,
                            enabled = port.isNotEmpty() && !anyTesting,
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
        if (pageState is PeerPageState.Live && pingState.open && pingState.key == key) {
            PeerPingSheet(
                peer = pageState.peer,
                state = pingState,
                onStop = model::stopPing,
                onPingAgain = runPing,
                onDismiss = model::dismissPing,
            )
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun PeerPingSheet(
        peer: PeerStatus,
        state: PeerPingState,
        onStop: () -> Unit,
        onPingAgain: () -> Unit,
        onDismiss: () -> Unit,
    ) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val pathLabel = when {
            peer.path != null -> pathText(peer.path, ::getString)
            peer.online -> stringResource(R.string.online)
            peer.paused -> stringResource(R.string.paused)
            else -> stringResource(R.string.peer_offline)
        }
        val pathColor = when {
            peer.path == "direct" -> okColor
            !peer.online -> MaterialTheme.colorScheme.error
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            dragHandle = { BottomSheetDefaults.DragHandle() },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 24.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.ping_title, peer.peer.name),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = pathLabel,
                        style = MaterialTheme.typography.labelLarge,
                        color = pathColor,
                    )
                }
                Spacer(Modifier.height(16.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    val latest = state.latestMs
                    Text(
                        text = if (latest != null) stringResource(R.string.ms, latest) else "—",
                        style = MaterialTheme.typography.headlineLarge.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.alignByBaseline(),
                    )
                    val avg = state.avgMs
                    val summary = if (avg != null) {
                        stringResource(R.string.ping_progress_avg, state.sent, state.total, avg)
                    } else {
                        stringResource(R.string.ping_progress, state.sent, state.total)
                    }
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.alignByBaseline(),
                    )
                }
                Spacer(Modifier.height(12.dp))
                if (state.running && state.sent == 0) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().height(4.dp).clip(CircleShape),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    )
                } else {
                    LinearProgressIndicator(
                        progress = { state.progress },
                        modifier = Modifier.fillMaxWidth().height(4.dp).clip(CircleShape),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    )
                }
                Spacer(Modifier.height(20.dp))
                if (state.probes.isEmpty() && state.errorRes != null) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Glyph(R.drawable.ic_fail, MaterialTheme.colorScheme.error)
                            Text(
                                text = stringResource(state.errorRes),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                    Spacer(Modifier.height(20.dp))
                } else if (state.probes.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                    ) {
                        LazyColumn(
                            modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp),
                        ) {
                            items(state.probes, key = { it.index }) { probe ->
                                val rowText = when {
                                    probe.errorRes != null -> stringResource(
                                        R.string.ping_row_error,
                                        probe.index,
                                        stringResource(probe.errorRes),
                                    )
                                    probe.path != null -> stringResource(
                                        R.string.ping_row_with_path,
                                        probe.index,
                                        pathText(probe.path, ::getString),
                                        probe.elapsedMs ?: 0L,
                                    )
                                    else -> stringResource(
                                        R.string.ping_row_no_path,
                                        probe.index,
                                        probe.elapsedMs ?: 0L,
                                    )
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = rowText,
                                        style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                                        color = if (probe.ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                                        modifier = Modifier.weight(1f).padding(end = 12.dp),
                                    )
                                    Glyph(
                                        if (probe.ok) R.drawable.ic_pass else R.drawable.ic_fail,
                                        if (probe.ok) okColor else MaterialTheme.colorScheme.error,
                                    )
                                }
                                if (probe != state.probes.last()) {
                                    HorizontalDivider(
                                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                                    )
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(20.dp))
                }
                FilledTonalButton(
                    onClick = if (state.running) onStop else onPingAgain,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ),
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                ) {
                    Text(
                        text = stringResource(if (state.running) R.string.ping_stop else R.string.ping_again),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
    }

    @Composable
    private fun PublishedServicesSection(
        services: List<PeerService>,
        dnsName: String?,
        ip6: String,
        canTest: Boolean,
        testingServicePort: Int?,
        serviceOutcomes: Map<Int, ProbeOutcome>,
        anyTesting: Boolean,
        onCopy: (String) -> Unit,
        onTest: (Int) -> Unit,
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        ) {
            Column {
                services.forEachIndexed { index, service ->
                    if (index > 0) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    }
                    val label = peerServiceLabel(service)
                    val endpoint = peerServiceEndpoint(dnsName, ip6, service.port)
                    val isTcp = isTcpService(service)
                    val isTestingThis = isTcp && service.port == testingServicePort
                    val serviceOutcome = if (isTcp) serviceOutcomes[service.port] else null
                    val udpLabel = stringResource(R.string.service_udp)
                    val subtitle = when {
                        endpoint != null && !isTcp -> "$endpoint · $udpLabel"
                        endpoint != null -> endpoint
                        !isTcp -> udpLabel
                        else -> null
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = if (serviceOutcome != null) Alignment.Top else Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                label,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (subtitle != null) {
                                Text(
                                    subtitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (service.available == false) {
                                Text(
                                    stringResource(R.string.service_unavailable),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = warnColor,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                            if (serviceOutcome != null) {
                                val outcomeColor = if (serviceOutcome.good) okColor else MaterialTheme.colorScheme.error
                                Row(
                                    modifier = Modifier.padding(top = 6.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.Top,
                                ) {
                                    Glyph(
                                        id = if (serviceOutcome.good) R.drawable.ic_pass else R.drawable.ic_fail,
                                        tint = outcomeColor,
                                        modifier = Modifier.padding(top = 1.dp).size(16.dp),
                                    )
                                    Text(
                                        text = probeOutcomeText(serviceOutcome),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = outcomeColor,
                                    )
                                }
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (endpoint != null) {
                                IconButton(onClick = { onCopy(endpoint) }) {
                                    Icon(
                                        painterResource(R.drawable.ic_copy),
                                        contentDescription = stringResource(R.string.copy_service_endpoint, label),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            if (isTcp) {
                                FilledTonalButton(
                                    onClick = { onTest(service.port) },
                                    enabled = canTest && !anyTesting,
                                    shape = RoundedCornerShape(12.dp),
                                    colors = if (isTestingThis) {
                                        ButtonDefaults.filledTonalButtonColors(
                                            disabledContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                                            disabledContentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                        )
                                    } else {
                                        ButtonDefaults.filledTonalButtonColors()
                                    },
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            stringResource(R.string.test),
                                            modifier = if (isTestingThis) {
                                                Modifier.alpha(0f)
                                            } else {
                                                Modifier
                                            },
                                        )
                                        if (isTestingThis) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(16.dp),
                                                strokeWidth = 2.dp,
                                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun probeOutcomeText(outcome: ProbeOutcome): String = when (outcome) {
        is ProbeOutcome.Reachable -> stringResource(R.string.dial_ok, outcome.port, outcome.elapsedMs)
        is ProbeOutcome.Message -> stringResource(outcome.messageRes)
    }

    @Composable
    private fun Detail(label: Int, value: String, actionLabel: Int? = null, action: (() -> Unit)? = null) {
        val onClickLabel = actionLabel?.let { stringResource(it) }
        ListItem(
            headlineContent = { Text(stringResource(label)) },
            supportingContent = { Text(value) },
            trailingContent = if (action != null) {
                { Glyph(R.drawable.ic_copy) }
            } else null,
            modifier = if (action != null) Modifier.clickable(onClickLabel = onClickLabel, onClick = action) else Modifier,
        )
    }

    @Composable
    private fun Check(
        level: CheckLevel,
        label: String,
        value: String,
        hint: String? = null,
        actionLabel: Int? = null,
        onAction: (() -> Unit)? = null,
    ) {
        ListItem(
            headlineContent = { Text(label) },
            supportingContent = {
                Column {
                    Text(if (hint == null) value else "$value\n$hint")
                    if (actionLabel != null && onAction != null) {
                        TextButton(
                            onClick = onAction,
                            contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp),
                        ) {
                            Text(stringResource(actionLabel))
                        }
                    }
                }
            },
            leadingContent = {
                when (level) {
                    CheckLevel.PASS -> Glyph(R.drawable.ic_pass, okColor)
                    CheckLevel.WARN -> Glyph(R.drawable.ic_warn, warnColor)
                    CheckLevel.FAIL -> Glyph(R.drawable.ic_fail, MaterialTheme.colorScheme.error)
                    CheckLevel.IDLE -> Glyph(R.drawable.ic_idle)
                }
            },
        )
    }

    private fun readObservedNetwork(
        connectivity: ConnectivityManager,
        network: Network,
        capabilities: NetworkCapabilities? = null,
        linkProperties: LinkProperties? = null,
    ): ObservedNetwork? {
        val caps = capabilities ?: connectivity.getNetworkCapabilities(network) ?: return null
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            return null
        }
        val kind = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        // Strict Private DNS sends every lookup to the chosen server, which cannot answer for network names.
        val privateDns = (linkProperties ?: connectivity.getLinkProperties(network))
            ?.privateDnsServerName
            ?.takeIf(String::isNotBlank)
        return ObservedNetwork(kind = kind, validated = validated, privateDnsServer = privateDns)
    }

    @Composable
    private fun rememberNetworkSnapshot(): State<NetworkSnapshot> {
        val connectivity = remember { getSystemService(ConnectivityManager::class.java) }
        val lifecycleOwner = LocalLifecycleOwner.current
        val snapshot = remember {
            mutableStateOf(
                connectivity?.activeNetwork
                    ?.let { readObservedNetwork(connectivity, it) }
                    ?.let { summarizeNetworks(listOf(it)) }
                    ?: NetworkSnapshot()
            )
        }
        DisposableEffect(connectivity, lifecycleOwner) {
            if (connectivity == null) return@DisposableEffect onDispose {}
            val tracked = LinkedHashMap<Network, ObservedNetwork>()
            fun publish() {
                snapshot.value = summarizeNetworks(tracked.values)
            }
            fun update(network: Network, caps: NetworkCapabilities? = null, link: LinkProperties? = null) {
                val observed = readObservedNetwork(connectivity, network, caps, link)
                if (observed != null) tracked[network] = observed else tracked.remove(network)
                publish()
            }
            fun refreshTracked() {
                val candidates = LinkedHashSet<Network>(tracked.keys)
                connectivity.activeNetwork?.let { candidates.add(it) }
                for (network in candidates) {
                    val observed = readObservedNetwork(connectivity, network)
                    if (observed != null) tracked[network] = observed else tracked.remove(network)
                }
                publish()
            }
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = update(network)
                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) =
                    update(network, caps = networkCapabilities)
                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
                    update(network, link = linkProperties)
                override fun onLost(network: Network) {
                    tracked.remove(network)
                    publish()
                }
            }
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            val mainHandler = Handler(Looper.getMainLooper())
            var registered = false
            try {
                connectivity.registerNetworkCallback(request, callback, mainHandler)
                registered = true
            } catch (_: RuntimeException) {
                // Fall back to activeNetwork refresh if callback registration is rejected.
            }
            refreshTracked()
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) refreshTracked()
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose {
                lifecycleOwner.lifecycle.removeObserver(observer)
                if (registered) {
                    try {
                        connectivity.unregisterNetworkCallback(callback)
                    } catch (_: IllegalArgumentException) {
                        // Already unregistered.
                    }
                }
            }
        }
        return snapshot
    }

    @Composable
    private fun Diagnose(vpn: Vpn, networks: List<Screen>, exit: ExitChoice, snack: SnackbarHostState) {
        val copy = Copier(snack)
        val chooseExit = exitSetter(snack)
        val networkState = rememberNetworkSnapshot()
        val network = networkState.value
        // Without a network yet there is still the state of the VPN to show.
        val shown = networks.ifEmpty { listOf(Screen(vpn.phase, code = vpn.code)) }
        val exitScreen = exitScreen(networks, exit)
        val exitCheck = exitScreen?.let { exitDiagnostic(it, exit.on(it.id)) }
        val alwaysOnCheck = alwaysOnDiagnostic(vpn, networks, exit)
        val version = Regex("""\d+\.\d+\.\d+\S*""").find(Latchet.version)?.value ?: Latchet.version
        Scaffold(snackbarHost = { SnackbarHost(snack) }, topBar = { Bar(stringResource(R.string.diagnose), { go(Route.Home) }) }) { padding ->
            LazyColumn(contentPadding = padding, modifier = Modifier.fillMaxSize()) {
                item {
                    when {
                        network.kind == null -> Check(
                            CheckLevel.FAIL,
                            stringResource(R.string.check_network),
                            stringResource(R.string.net_none),
                            stringResource(R.string.net_none_hint),
                            R.string.open_settings,
                            ::openNetworkSettings,
                        )
                        !network.validated -> Check(
                            CheckLevel.WARN,
                            stringResource(R.string.check_network),
                            stringResource(R.string.net_unchecked),
                            stringResource(R.string.net_unchecked_hint),
                            R.string.open_settings,
                            ::openNetworkSettings,
                        )
                        else -> Check(CheckLevel.PASS, stringResource(R.string.check_network), stringResource(when (network.kind) {
                            "wifi" -> R.string.net_wifi
                            "cellular" -> R.string.net_cell
                            "ethernet" -> R.string.net_ethernet
                            else -> R.string.net_other
                        }))
                    }
                }
                items(shown, key = { it.id }) { screen ->
                    Column {
                        // With several networks, each one is a check of its own.
                        val label = screen.label.takeIf { shown.size > 1 } ?: stringResource(R.string.check_server)
                        val online = screen.peers.count { it.online }
                        val direct = screen.peers.count { it.online && it.path == "direct" }
                        when {
                            !screen.enabled -> Check(
                                CheckLevel.IDLE,
                                label,
                                stringResource(R.string.paused),
                                stringResource(R.string.network_paused_hint),
                            )
                            screen.phase == Phase.CONNECTED -> {
                                val hasConflicts = hasNetworkConflicts(screen)
                                val devicesSummary = if (shown.size > 1) stringResource(R.string.devices_summary, online, direct) else null
                                val conflictHint = formatDiagnoseConflicts(
                                    refused = screen.refused,
                                    countText = { n -> resources.getQuantityString(R.plurals.refused_count, n, n) },
                                    withOwners = { count, owners -> getString(R.string.diagnose_refused_by, count, owners) },
                                    withoutOwners = { count -> getString(R.string.diagnose_refused, count) },
                                )
                                val hint = listOfNotNull(devicesSummary, conflictHint).joinToString("\n").ifEmpty { null }
                                Check(
                                    if (hasConflicts) CheckLevel.WARN else CheckLevel.PASS,
                                    label,
                                    stringResource(R.string.connected),
                                    hint,
                                )
                            }
                            screen.phase == Phase.CONNECTING -> Check(CheckLevel.WARN, label,
                                stringResource(if (screen.code == null) R.string.connecting else R.string.reconnecting),
                                reconnectCause(screen.code)?.let { stringResource(it) })
                            screen.phase == Phase.ERROR -> Check(CheckLevel.FAIL, label, stringResource(R.string.offline), stringResource(failure(screen.code)))
                            else -> Check(CheckLevel.IDLE, label, stringResource(R.string.offline), stringResource(R.string.check_off_hint))
                        }
                        if (screen.phase == Phase.CONNECTED && shown.size == 1) {
                            val devices = stringResource(R.string.devices)
                            when {
                                screen.peers.isEmpty() -> Check(CheckLevel.WARN, devices, stringResource(R.string.devices_none), stringResource(R.string.no_devices))
                                online == 0 -> Check(CheckLevel.WARN, devices, stringResource(R.string.devices_offline))
                                else -> Check(CheckLevel.PASS, devices, stringResource(R.string.devices_summary, online, direct),
                                    if (direct == 0) stringResource(R.string.relay_hint) else null)
                            }
                        }
                    }
                }
                exitCheck?.let { check ->
                    item {
                        val value = check.valueArg?.let { stringResource(check.valueRes, it) }
                            ?: stringResource(check.valueRes)
                        val hint = check.hintRes?.let { res ->
                            check.hintArg?.let { stringResource(res, it) } ?: stringResource(res)
                        }
                        Check(
                            level = check.level,
                            label = stringResource(R.string.exit_node),
                            value = value,
                            hint = hint,
                            actionLabel = if (check.canTurnOff) R.string.exit_turn_off else null,
                            onAction = if (check.canTurnOff) {
                                { chooseExit(ExitChoice()) }
                            } else null,
                        )
                    }
                }
                alwaysOnCheck?.let { check ->
                    item {
                        Check(
                            level = check.level,
                            label = stringResource(R.string.always_on_vpn),
                            value = stringResource(check.valueRes),
                            hint = stringResource(check.hintRes),
                            actionLabel = check.actionLabelRes,
                            onAction = when (check.action) {
                                AlwaysOnAction.CHOOSE_EXIT -> {
                                    { go(Route.ExitNode) }
                                }
                                AlwaysOnAction.OPEN_VPN_SETTINGS -> ::openVpnSettings
                            },
                        )
                    }
                }
                network.privateDnsServer?.let { privateDns ->
                    item {
                        Check(
                            CheckLevel.WARN,
                            stringResource(R.string.check_dns),
                            privateDns,
                            stringResource(R.string.dns_hint, privateDns),
                            R.string.open_settings,
                            ::openNetworkSettings,
                        )
                    }
                }
                item { HorizontalDivider(Modifier.padding(vertical = 8.dp)) }
                item { Detail(R.string.version, version) }
                val diagnosticsReport = {
                    formatDiagnosticsReport(
                        version = Latchet.version,
                        commit = Latchet.commit,
                        androidRelease = Build.VERSION.RELEASE,
                        sdkInt = Build.VERSION.SDK_INT,
                        manufacturer = Build.MANUFACTURER,
                        model = Build.MODEL,
                        network = networkState.value,
                        vpn = vpn,
                        networkCount = networks.size,
                        autostart = prefs.getBoolean(PREF_AUTOSTART, false),
                        shown = shown,
                        exit = exit,
                    )
                }
                item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.share_report)) },
                        supportingContent = { Text(stringResource(R.string.report_hint)) },
                        leadingContent = {
                            Icon(Icons.Default.Share, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        },
                        modifier = Modifier.clickable { shareDiagnostics(diagnosticsReport(), snack) },
                    )
                }
                item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.copy_report)) },
                        supportingContent = { Text(stringResource(R.string.report_hint)) },
                        leadingContent = { Glyph(R.drawable.ic_copy) },
                        modifier = Modifier.clickable { copy(diagnosticsReport()) },
                    )
                }
                item {
                    val code = shown.firstOrNull { it.phase == Phase.ERROR }?.code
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
    private fun Sign(saved: List<SavedNetwork>) {
        Scaffold(topBar = {
            @OptIn(ExperimentalMaterial3Api::class)
            TopAppBar(
                title = { Text(stringResource(R.string.sign_title)) },
                navigationIcon = { IconButton(onClick = model::back) { Icon(Icons.Default.Close, stringResource(R.string.cancel)) } },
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
                                var noBrowser by rememberSaveable(step.code) { mutableStateOf(false) }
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
                                    AnimatedVisibility(noBrowser) {
                                        Text(
                                            stringResource(R.string.login_no_browser, "${HOST.removePrefix("https://")}/device"),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.padding(top = 12.dp),
                                        )
                                    }
                                }
                                Column(Modifier.padding(top = 16.dp)) {
                                    Button(
                                        onClick = {
                                            try {
                                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$HOST/device?code=${step.code}")))
                                            } catch (_: ActivityNotFoundException) {
                                                noBrowser = true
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
                                    val known = alreadyJoined(saved, step.suffix)
                                    val problem = if (known) R.string.already_joined else model.problem
                                    Button(
                                        onClick = { prepare(step.key, step.name, step.network) },
                                        modifier = Modifier.fillMaxWidth().height(52.dp),
                                    ) {
                                        Text(stringResource(R.string.join_action))
                                    }
                                    AnimatedVisibility(problem != null) {
                                        Text(
                                            problem?.let { stringResource(it) }.orEmpty(),
                                            color = MaterialTheme.colorScheme.error,
                                            style = MaterialTheme.typography.bodyMedium,
                                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                                        )
                                    }
                                    Spacer(Modifier.height(24.dp))
                                }
                            }
                            is SignIn.Failed -> {
                                Column(Modifier.padding(top = 16.dp)) {
                                    Text(
                                        stringResource(step.messageRes),
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                                Column(Modifier.padding(top = 16.dp)) {
                                    Button(
                                        onClick = { model.startSignIn() },
                                        modifier = Modifier.fillMaxWidth().height(52.dp),
                                    ) { Text(stringResource(R.string.login_retry)) }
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
        var hintRes by remember { mutableStateOf<Int?>(null) }
        var hintToken by remember { mutableIntStateOf(0) }
        var torchSupported by remember { mutableStateOf(false) }
        var torchEnabled by remember { mutableStateOf(false) }
        var scanner by remember { mutableStateOf<Scanner?>(null) }
        val view = LocalView.current
        DisposableEffect(view) {
            val controller = WindowCompat.getInsetsController(window, view)
            val previousLightStatus = controller.isAppearanceLightStatusBars
            val previousLightNavigation = controller.isAppearanceLightNavigationBars
            controller.isAppearanceLightStatusBars = false
            controller.isAppearanceLightNavigationBars = false
            onDispose {
                controller.isAppearanceLightStatusBars = previousLightStatus
                controller.isAppearanceLightNavigationBars = previousLightNavigation
            }
        }
        LaunchedEffect(hintToken) {
            if (hintRes != null) {
                delay(INVALID_SCAN_HINT_MS)
                hintRes = null
            }
        }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(
                factory = { context ->
                    Scanner(
                        context = context,
                        onTorchAvailabilityChanged = { available ->
                            torchSupported = available
                            if (!available) torchEnabled = false
                        },
                        onTorchStateChanged = { enabled ->
                            torchEnabled = enabled
                        },
                    ) { outcome ->
                        runOnUiThread {
                            when (val action = scanAction(outcome)) {
                                is ScanAction.Accept -> {
                                    model.back()
                                    model.problem = null
                                    join.open(action.key)
                                }
                                is ScanAction.ExitWithError -> {
                                    model.back()
                                    model.problem = action.errorRes
                                }
                                is ScanAction.Stay -> {
                                    hintRes = action.hintRes
                                    hintToken++
                                }
                            }
                        }
                    }.also { scanner = it }
                },
                modifier = Modifier.fillMaxSize(),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = { model.back() },
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(Color(0x99000000)),
                ) {
                    Icon(Icons.Default.Close, stringResource(R.string.cancel), tint = Color.White)
                }
                if (torchSupported) {
                    IconButton(
                        onClick = {
                            scanner?.setTorchEnabled(!torchEnabled)
                        },
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(if (torchEnabled) Color.White else Color(0x99000000)),
                    ) {
                        Icon(
                            painter = painterResource(if (torchEnabled) R.drawable.ic_flash_on else R.drawable.ic_flash_off),
                            contentDescription = stringResource(if (torchEnabled) R.string.torch_off else R.string.torch_on),
                            tint = if (torchEnabled) Color.Black else Color.White,
                        )
                    }
                }
            }
            AnimatedContent(
                targetState = hintRes,
                transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) },
                label = "scan_hint",
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 36.dp),
            ) { errorRes ->
                if (errorRes != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(24.dp))
                            .background(Color(0xFF8C1D18))
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_warn),
                            contentDescription = null,
                            tint = Color(0xFFFFDAD6),
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = stringResource(errorRes),
                            color = Color.White,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                } else {
                    Text(
                        stringResource(R.string.aim),
                        color = Color.White,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color(0x99000000))
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                    )
                }
            }
        }
    }

    @Composable
    private fun JoinDialog(form: JoinForm, saved: List<SavedNetwork>) {
        var invalid by remember { mutableStateOf(false) }
        val clipboard = LocalClipboardManager.current
        val preview = form.preview
        val known = preview is Preview.Network && alreadyJoined(saved, preview.suffix)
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
                        onValueChange = { join.type(it.take(MAX_JOIN_KEY_INPUT)); invalid = false; model.problem = null },
                        label = { Text(stringResource(R.string.key)) },
                        singleLine = true,
                        isError = invalid,
                        supportingText = if (invalid) { { Text(stringResource(R.string.invalid)) } } else null,
                        trailingIcon = {
                            if (form.key.isEmpty()) {
                                IconButton(onClick = {
                                    joinKeyClipboardInput(clipboard.getText())?.let { pasted ->
                                        join.type(pasted)
                                        invalid = false
                                        model.problem = null
                                    }
                                }) {
                                    Icon(painterResource(R.drawable.ic_paste), stringResource(R.string.paste_key))
                                }
                            } else {
                                IconButton(onClick = {
                                    join.type("")
                                    invalid = false
                                    model.problem = null
                                }) {
                                    Icon(Icons.Default.Close, stringResource(R.string.clear_key))
                                }
                            }
                        },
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
                    if (known) Text(stringResource(R.string.already_joined), color = MaterialTheme.colorScheme.error)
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
