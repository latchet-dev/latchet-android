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
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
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
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.latchet.Latchet
import dev.latchet.PeerStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

private fun stopTunnel(context: Context) {
    context.startService(Intent(context, Tunnel::class.java).setAction("stop"))
}

/** Removes the node's identity and settings. The tunnel must no longer be running. */
private fun deleteNetwork(context: Context): Boolean {
    if (!File(context.noBackupFilesDir, "node").deleteRecursively()) return false
    val prefs = context.networkPrefs()
    // Before Android 11, clear() does not tell listeners about the change.
    prefs.edit().apply { prefs.all.keys.forEach(::remove) }.apply()
    Connection.screen.value = Screen()
    return true
}

private data class SavedNetwork(
    val name: String,
    val displayName: String?,
    val suffix: String?,
    val exit: ExitSelection,
)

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
        else if (join.pending != null || prefs.contains(PREF_NAME)) connect()
    }

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) go(Route.Scan) else model.problem = R.string.camera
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
        Connection.screen.value = Connection.screen.value.copy(phase = Phase.CONNECTING, routes = emptyList())
        Connection.key = join.pending?.key
        Connection.requestedName = join.pending?.name
        Connection.networkName = join.pending?.network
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

    private fun forgetNetwork() {
        // The model outlives this activity, so the work must not hold on to it.
        val app = applicationContext
        model.forgetNetwork(Connection.screen, { stopTunnel(app) }, { deleteNetwork(app) })
    }

    private fun sign() {
        clearFailure()
        model.startSignIn()
    }

    private fun setExit(selection: ExitSelection): Boolean {
        val apply = Connection.applyExit
        if (apply != null) {
            return apply(selection)
        } else {
            writeExitSelection(prefs, selection)
            return true
        }
    }

    private fun readSaved() = SavedNetwork(
        prefs.getString(PREF_NAME, "").orEmpty(),
        prefs.getString(PREF_DISPLAY_NAME, null),
        prefs.getString(PREF_SUFFIX, null),
        readExitSelection(prefs),
    )

    /** While disconnected, the saved network is all that changes when it is forgotten, so the pages must observe it. */
    @Composable
    private fun savedNetwork(): State<SavedNetwork> = produceState(readSaved()) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> value = readSaved() }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        value = readSaved()
        awaitDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    @Composable
    private fun App() {
        val screen by Connection.screen.collectAsState()
        val saved by savedNetwork()
        val snack = remember { SnackbarHostState() }
        BackHandler(model.route != Route.Home) { go((model.route as? Route.Peer)?.backTo ?: Route.Home) }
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
                    val name = screen.name.ifEmpty { saved.name }
                    if (name.isEmpty() && !screen.active && screen.phase != Phase.STOPPING) Start(screen)
                    else Status(screen, name, networkLabel(screen, saved.displayName, saved.suffix), saved.suffix, saved.exit, snack)
                }
                is Route.Peer -> PeerPage(screen, current.key, current.backTo, saved.name.isNotEmpty(), saved.suffix, snack)
                Route.ExitNode -> ExitNodePage(screen, saved.exit, snack)
                Route.Routes -> RoutesPage(screen, snack)
                Route.Diagnose -> Diagnose(screen, saved.exit, snack)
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

    @Composable
    private fun exitSetter(snack: SnackbarHostState): (ExitSelection) -> Unit {
        val scope = rememberCoroutineScope()
        val failed = stringResource(R.string.exit_change_failed)
        return { selection ->
            if (!setExit(selection)) {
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
    private fun Status(screen: Screen, name: String, network: String, savedSuffix: String?, exitSelection: ExitSelection, snack: SnackbarHostState) {
        val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
        val copy = Copier(snack)
        var menu by rememberSaveable { mutableStateOf(false) }
        var confirming by rememberSaveable { mutableStateOf(false) }
        val idle = screen.idle
        val error = model.problem ?: if (screen.phase == Phase.ERROR) failure(screen.code) else null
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
                                enabled = !model.forgetting,
                                onClick = {
                                    menu = false
                                    if (!model.forgetting) confirming = true
                                },
                            )
                        }
                    },
                )
            },
        ) { padding ->
            LazyColumn(
                contentPadding = padding,
                modifier = Modifier.fillMaxSize().consumeWindowInsets(padding).imePadding(),
            ) {
                item { Switchboard(screen, error) { if (!model.forgetting) confirming = true } }
                val dnsName = peerDnsName(name, screen.suffix, savedSuffix)
                val address = screen.ip6.takeIf { screen.active && it.isNotEmpty() }
                item {
                    val primaryValue = dnsName ?: address
                    val primaryCopyLabel = stringResource(if (dnsName != null) R.string.copy_dns_name else R.string.copy_address)
                    ListItem(
                        overlineContent = { Text(stringResource(R.string.node)) },
                        headlineContent = { Text(name) },
                        supportingContent = primaryValue?.let { { Text(it) } },
                        leadingContent = { Glyph(R.drawable.ic_phone) },
                        trailingContent = if (primaryValue != null) {
                            { Glyph(R.drawable.ic_copy) }
                        } else null,
                        modifier = if (primaryValue != null) Modifier.clickable(onClickLabel = primaryCopyLabel) { copy(primaryValue) } else Modifier,
                    )
                }
                if (dnsName != null && address != null) {
                    item {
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
                item { ExitNode(screen, exitSelection, snack) }
                item { SubnetRoutesRow(screen) }
                if (screen.phase == Phase.CONNECTED) devices(screen.peers, model.peerFilter)
                item { HorizontalDivider(Modifier.padding(top = 8.dp)) }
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

    /** Only there when the network offers an exit node, or while exit routing is still enabled without one. */
    @Composable
    private fun ExitNode(screen: Screen, selection: ExitSelection, snack: SnackbarHostState) {
        val connected = screen.phase == Phase.CONNECTED
        val picker = useExitPicker(screen, selection)
        val chooseExit = exitSetter(snack)
        val (text, lost) = when (val exit = exitState(screen, selection)) {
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
            ExitState.Waiting -> when {
                !picker -> stringResource(R.string.exit_waiting)
                selection == ExitSelection.Auto -> stringResource(R.string.exit_waiting_auto)
                selection is ExitSelection.Pinned -> stringResource(
                    R.string.exit_waiting_pinned,
                    pinnedDisplayName(screen, selection),
                )
                else -> stringResource(R.string.exit_waiting)
            } to false
            null -> (if (picker) stringResource(R.string.exit_mode_off) else "") to false
        }
        val on = selection.enabled
        val onToggle: (Boolean) -> Unit = { chooseExit(if (it) ExitSelection.Auto else ExitSelection.None) }
        AnimatedVisibility(on || connected && screen.exits.isNotEmpty()) {
            ListItem(
                headlineContent = { Text(stringResource(if (picker) R.string.exit_node else R.string.exit_node_switch)) },
                supportingContent = {
                    Text(text, color = if (lost) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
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
    private fun SubnetRoutesRow(screen: Screen) {
        val visible = screen.phase == Phase.CONNECTED && screen.routes.isNotEmpty()
        AnimatedVisibility(visible) {
            val resolved = resolveRoutes(screen)
            val count = resolved.size
            val offlineCount = resolved.count { !it.routerOnline }
            val countText = if (count == 1) {
                stringResource(R.string.route_count_one)
            } else {
                stringResource(R.string.route_count_many, count)
            }
            val supporting = when (offlineCount) {
                0 -> countText
                1 -> stringResource(R.string.route_count_offline_one, countText)
                else -> stringResource(R.string.route_count_offline_many, countText, offlineCount)
            }
            val warn = offlineCount > 0
            ListItem(
                headlineContent = { Text(stringResource(R.string.subnet_routes)) },
                supportingContent = {
                    Text(
                        supporting,
                        color = if (warn) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                leadingContent = {
                    Glyph(
                        R.drawable.ic_routes,
                        if (warn) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                trailingContent = {
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                modifier = Modifier.clickable { go(Route.Routes) },
            )
        }
    }

    @Composable
    private fun RoutesPage(screen: Screen, snack: SnackbarHostState) {
        val copy = Copier(snack)
        val resolved = if (screen.phase == Phase.CONNECTED) resolveRoutes(screen) else emptyList()
        Scaffold(
            snackbarHost = { SnackbarHost(snack) },
            topBar = { Bar(stringResource(R.string.subnet_routes), { go(Route.Home) }) },
        ) { padding ->
            LazyColumn(
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = padding.calculateTopPadding() + 8.dp,
                    bottom = padding.calculateBottomPadding() + 24.dp,
                ),
                modifier = Modifier.fillMaxSize(),
            ) {
                if (resolved.isEmpty()) {
                    item(key = "routes_empty") {
                        Text(
                            stringResource(R.string.no_subnet_routes),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 16.dp),
                        )
                    }
                } else {
                    item(key = "routes_header") {
                        Text(
                            stringResource(R.string.active_routes_header, resolved.size),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = 4.dp, bottom = 12.dp),
                        )
                    }
                    items(resolved.size, key = { idx -> "route:${resolved[idx].route.name}:$idx" }) { index ->
                        if (index > 0) {
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                                modifier = Modifier.padding(vertical = 16.dp),
                            )
                        }
                        RouteCard(resolved[index], copy)
                    }
                }
            }
        }
    }

    @Composable
    private fun RouteCard(entry: ResolvedRoute, copy: (String) -> Unit) {
        val route = entry.route
        val copyCidrLabel = stringResource(R.string.copy_cidr)
        val online = entry.routerOnline
        val pillBg = if (online) okColor.copy(alpha = 0.16f) else MaterialTheme.colorScheme.errorContainer
        val pillFg = if (online) okColor else MaterialTheme.colorScheme.error
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        route.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(pillBg)
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(pillFg))
                        Text(
                            stringResource(if (online) R.string.route_status_active else R.string.route_status_offline),
                            style = MaterialTheme.typography.labelMedium,
                            color = pillFg,
                        )
                    }
                }
                if (route.targets.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column {
                            route.targets.forEachIndexed { idx, cidr ->
                                if (idx > 0) {
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable(onClickLabel = copyCidrLabel) { copy(cidr) }
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        cidr,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Icon(
                                        painterResource(R.drawable.ic_copy),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
                val routerPeer = entry.router
                val routerSubtitle = routerPeer?.let { summary(it, ::getString) } ?: stringResource(R.string.peer_offline)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .then(
                            if (routerPeer != null) {
                                Modifier.clickable { model.openPeer(routerPeer, backTo = Route.Routes) }
                            } else Modifier,
                        )
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            stringResource(R.string.route_router, entry.routerName),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            routerSubtitle,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = if (online) FontWeight.Normal else FontWeight.Medium,
                            color = if (online) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                        )
                    }
                    if (routerPeer != null) {
                        Icon(
                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val portsText = if (route.ports.isEmpty()) {
                        stringResource(R.string.route_allowed_ports_all)
                    } else {
                        stringResource(R.string.route_allowed_ports, route.ports.joinToString(", "))
                    }
                    Text(
                        portsText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (entry.standbys.isNotEmpty()) {
                        val onlineLabel = stringResource(R.string.online)
                        val offlineLabel = stringResource(R.string.peer_offline)
                        val standbyText = entry.standbys.joinToString(", ") { (id, peer) ->
                            val peerName = peer?.peer?.name?.takeIf { it.isNotBlank() } ?: id
                            val status = if (peer?.online == true) onlineLabel else offlineLabel
                            "$peerName ($status)"
                        }
                        Text(
                            stringResource(
                                if (entry.standbys.size == 1) R.string.route_standby_router else R.string.route_standby_routers,
                                standbyText,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun ExitNodePage(screen: Screen, selection: ExitSelection, snack: SnackbarHostState) {
        val chooseExit = exitSetter(snack)
        val firstOnline = screen.exits.firstOrNull { name -> exitPeer(screen, name)?.online == true }
        val rows = exitRows(screen, selection)
        Scaffold(
            topBar = { Bar(stringResource(R.string.exit_node), { go(Route.Home) }) },
            snackbarHost = { SnackbarHost(snack) },
        ) { padding ->
            LazyColumn(
                contentPadding = padding,
                modifier = Modifier.fillMaxSize().selectableGroup(),
            ) {
                item(key = "none") {
                    val selected = selection == ExitSelection.None
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.exit_none)) },
                        supportingContent = { Text(stringResource(R.string.exit_none_hint)) },
                        trailingContent = { RadioButton(selected = selected, onClick = null) },
                        modifier = Modifier.selectable(
                            selected = selected,
                            role = Role.RadioButton,
                            onClick = { chooseExit(ExitSelection.None) },
                        ),
                    )
                }
                item(key = "auto") {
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
                            onClick = { chooseExit(ExitSelection.Auto) },
                        ),
                    )
                }
                item(key = "divider") {
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                }
                item(key = "header") {
                    Subheader(R.string.exit_available)
                }
                if (rows.isEmpty()) {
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
                items(rows, key = { "exit:${it.key ?: it.name}" }) { row ->
                    val online = row.offered && row.peer?.online == true
                    val subtitle = exitRowSubtitle(
                        offered = row.offered,
                        peer = row.peer,
                        peerSummary = { summary(it, ::getString) },
                        withdrawn = { getString(R.string.exit_withdrawn) },
                        offline = { getString(R.string.peer_offline) },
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
                                    row.key?.let { chooseExit(ExitSelection.Pinned(it, row.name)) }
                                },
                            ),
                    )
                }
            }
        }
    }

    @Composable
    private fun Switchboard(screen: Screen, error: Int?, onForget: () -> Unit) {
        val on = screen.active
        val busy = screen.phase == Phase.CONNECTING || screen.phase == Phase.STOPPING
        val enabled = screen.phase != Phase.STOPPING && !model.forgetting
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

    private fun LazyListScope.devices(peers: List<PeerStatus>, filter: PeerFilter) {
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
                    leadingContent = { Avatar(peer) },
                    modifier = Modifier.clickable { model.openPeer(peer) }.animateItem(),
                )
            }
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
    private fun PeerPage(
        screen: Screen,
        key: String,
        backTo: Route,
        hasSavedNetwork: Boolean,
        savedSuffix: String?,
        snack: SnackbarHostState,
    ) {
        val livePeer = screen.peers.firstOrNull { it.peer.key == key }
        LaunchedEffect(key, livePeer) {
            model.syncPeerSnapshot(screen.peers)
        }
        val pageState = resolvePeerPageState(
            key = key,
            screen = screen,
            snapshot = model.peerSnapshot,
            hasSavedNetwork = hasSavedNetwork,
        )
        val title = peerTitle(pageState, stringResource(R.string.node))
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
        Scaffold(snackbarHost = { SnackbarHost(snack) }, topBar = { Bar(title, { go(backTo) }) }) { padding ->
            LazyColumn(
                contentPadding = padding,
                modifier = Modifier.fillMaxSize().consumeWindowInsets(padding).imePadding(),
            ) {
                when (pageState) {
                    is PeerPageState.Live -> {
                        val peer = pageState.peer
                        val dnsName = peerDnsName(peer.peer.name, screen.suffix, savedSuffix, shared = peer.peer.shared)
                        val advertised = peerRoutes(screen.routes, peer)
                        if (advertised.isNotEmpty()) {
                            val badgeLabel = if (advertised.any { it.role == RouterRole.ACTIVE }) {
                                R.string.peer_role_router
                            } else {
                                R.string.peer_role_standby
                            }
                            item(key = "peer_router_badge") {
                                Row(
                                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .background(MaterialTheme.colorScheme.primaryContainer)
                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        Icon(
                                            painterResource(R.drawable.ic_routes),
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Text(
                                            stringResource(badgeLabel),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        )
                                    }
                                }
                            }
                        }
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
                        if (advertised.isNotEmpty()) {
                            item(key = "peer_routes_header") { Subheader(R.string.subnet_routes) }
                            items(advertised, key = { "peer_route:${it.route.name}:${it.role}" }) { entry ->
                                val roleText = stringResource(
                                    if (entry.role == RouterRole.ACTIVE) R.string.route_role_active else R.string.route_role_standby,
                                )
                                val portsText = if (entry.route.ports.isEmpty()) {
                                    stringResource(R.string.route_allowed_ports_all)
                                } else {
                                    stringResource(R.string.route_allowed_ports, entry.route.ports.joinToString(", "))
                                }
                                val targets = entry.route.targets
                                val copyCidrLabel = stringResource(R.string.copy_cidr)
                                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            entry.route.name,
                                            style = MaterialTheme.typography.bodyLarge,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                                        )
                                        Text(
                                            roleText,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    targets.forEach { cidr ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(6.dp))
                                                .clickable(onClickLabel = copyCidrLabel) { copy(cidr) }
                                                .padding(vertical = 4.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                cidr,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontFamily = FontFamily.Monospace,
                                                color = MaterialTheme.colorScheme.onSurface,
                                            )
                                            Icon(
                                                painterResource(R.drawable.ic_copy),
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(16.dp),
                                            )
                                        }
                                    }
                                    Text(
                                        portsText,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 2.dp),
                                    )
                                }
                            }
                        }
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
                                            TextButton(onClick = { go(Route.Home) }) {
                                                Text(stringResource(R.string.back_to_devices))
                                            }
                                        } else {
                                            FilledTonalButton(onClick = { go(Route.Home) }) {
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
                            val dnsName = peerDnsName(snapshot.peer.name, screen.suffix, savedSuffix, shared = snapshot.peer.shared)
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
        label: Int,
        value: String,
        hint: String? = null,
        actionLabel: Int? = null,
        onAction: (() -> Unit)? = null,
    ) {
        ListItem(
            headlineContent = { Text(stringResource(label)) },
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
    private fun Diagnose(screen: Screen, exitSelection: ExitSelection, snack: SnackbarHostState) {
        val copy = Copier(snack)
        val chooseExit = exitSetter(snack)
        val networkState = rememberNetworkSnapshot()
        val network = networkState.value
        val online = screen.peers.count { it.online }
        val direct = screen.peers.count { it.online && it.path == "direct" }
        val exitCheck = exitDiagnostic(screen, exitSelection)
        val routesCheck = routesDiagnostic(screen)
        val version = Regex("""\d+\.\d+\.\d+\S*""").find(Latchet.version)?.value ?: Latchet.version
        Scaffold(snackbarHost = { SnackbarHost(snack) }, topBar = { Bar(stringResource(R.string.diagnose), { go(Route.Home) }) }) { padding ->
            LazyColumn(contentPadding = padding, modifier = Modifier.fillMaxSize()) {
                item {
                    when {
                        network.kind == null -> Check(
                            CheckLevel.FAIL,
                            R.string.check_network,
                            stringResource(R.string.net_none),
                            stringResource(R.string.net_none_hint),
                            R.string.open_settings,
                            ::openNetworkSettings,
                        )
                        !network.validated -> Check(
                            CheckLevel.WARN,
                            R.string.check_network,
                            stringResource(R.string.net_unchecked),
                            stringResource(R.string.net_unchecked_hint),
                            R.string.open_settings,
                            ::openNetworkSettings,
                        )
                        else -> Check(CheckLevel.PASS, R.string.check_network, stringResource(when (network.kind) {
                            "wifi" -> R.string.net_wifi
                            "cellular" -> R.string.net_cell
                            "ethernet" -> R.string.net_ethernet
                            else -> R.string.net_other
                        }))
                    }
                }
                item {
                    when (screen.phase) {
                        Phase.CONNECTED -> Check(CheckLevel.PASS, R.string.check_server, stringResource(R.string.connected))
                        Phase.CONNECTING -> Check(CheckLevel.WARN, R.string.check_server,
                            stringResource(if (screen.code == null) R.string.connecting else R.string.reconnecting),
                            reconnectCause(screen.code)?.let { stringResource(it) })
                        Phase.ERROR -> Check(CheckLevel.FAIL, R.string.check_server, stringResource(R.string.offline), stringResource(failure(screen.code)))
                        else -> Check(CheckLevel.IDLE, R.string.check_server, stringResource(R.string.offline), stringResource(R.string.check_off_hint))
                    }
                }
                if (screen.phase == Phase.CONNECTED) item {
                    when {
                        screen.peers.isEmpty() -> Check(CheckLevel.WARN, R.string.devices, stringResource(R.string.devices_none), stringResource(R.string.no_devices))
                        online == 0 -> Check(CheckLevel.WARN, R.string.devices, stringResource(R.string.devices_offline))
                        else -> Check(CheckLevel.PASS, R.string.devices, stringResource(R.string.devices_summary, online, direct),
                            if (direct == 0) stringResource(R.string.relay_hint) else null)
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
                            label = R.string.exit_node,
                            value = value,
                            hint = hint,
                            actionLabel = if (check.canTurnOff) R.string.exit_turn_off else null,
                            onAction = if (check.canTurnOff) {
                                { chooseExit(ExitSelection.None) }
                            } else null,
                        )
                    }
                }
                routesCheck?.let { check ->
                    item {
                        val value = if (check.offlineWithoutStandby > 0) {
                            if (check.offlineWithoutStandby == 1) {
                                stringResource(R.string.routes_check_offline_one, check.totalRoutes)
                            } else {
                                stringResource(
                                    R.string.routes_check_offline_many,
                                    check.offlineWithoutStandby,
                                    check.totalRoutes,
                                )
                            }
                        } else if (check.totalRoutes == 1) {
                            stringResource(R.string.routes_check_ok_one)
                        } else {
                            stringResource(R.string.routes_check_ok_many, check.totalRoutes)
                        }
                        val hint = if (check.offlineWithoutStandby > 0) {
                            stringResource(R.string.routes_check_offline_hint)
                        } else null
                        Check(
                            level = check.level,
                            label = R.string.subnet_routes,
                            value = value,
                            hint = hint,
                        )
                    }
                }
                network.privateDnsServer?.let { privateDns ->
                    item {
                        Check(
                            CheckLevel.WARN,
                            R.string.check_dns,
                            privateDns,
                            stringResource(R.string.dns_hint, privateDns),
                            R.string.open_settings,
                            ::openNetworkSettings,
                        )
                    }
                }
                item { HorizontalDivider(Modifier.padding(vertical = 8.dp)) }
                item { Detail(R.string.version, version) }
                item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.copy_report)) },
                        supportingContent = { Text(stringResource(R.string.report_hint)) },
                        leadingContent = { Glyph(R.drawable.ic_copy) },
                        modifier = Modifier.clickable {
                            val current = networkState.value
                            val report = listOf(
                                "Latchet ${Latchet.version} (${Latchet.commit}) Android app",
                                "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}",
                                "network: ${current.kind ?: "none"}, validated=${current.validated}",
                                "node: ${screen.phase.name.lowercase()}, code=${screen.code ?: "-"}",
                                "peers: ${screen.peers.size} visible, $online online, $direct direct, ${screen.peers.count { it.online && it.path == "relay" }} relay",
                                "private_dns: ${if (current.privateDnsServer != null) "strict" else "off_or_automatic"}",
                                "autostart: ${prefs.getBoolean(PREF_AUTOSTART, false)}",
                                exitReportLine(screen, exitSelection),
                                routesReportLine(screen),
                            ).joinToString("\n")
                            copy(report)
                        },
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
        LaunchedEffect(hintToken) {
            if (hintRes != null) {
                delay(INVALID_SCAN_HINT_MS)
                hintRes = null
            }
        }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(
                factory = { context ->
                    Scanner(context) { outcome ->
                        runOnUiThread {
                            when (val action = scanAction(outcome)) {
                                is ScanAction.Accept -> {
                                    go(Route.Home)
                                    model.problem = null
                                    join.open(action.key)
                                }
                                is ScanAction.ExitWithError -> {
                                    go(Route.Home)
                                    model.problem = action.errorRes
                                }
                                is ScanAction.Stay -> {
                                    hintRes = action.hintRes
                                    hintToken++
                                }
                            }
                        }
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            IconButton(onClick = { go(Route.Home) }, modifier = Modifier.statusBarsPadding().padding(8.dp)) {
                Icon(Icons.Default.Close, stringResource(R.string.cancel), tint = Color.White)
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
    private fun JoinDialog(form: JoinForm) {
        var invalid by remember { mutableStateOf(false) }
        val clipboard = LocalClipboardManager.current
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
