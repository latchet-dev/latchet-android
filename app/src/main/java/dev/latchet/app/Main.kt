package dev.latchet.app

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.net.*
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.*
import android.view.*
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import dev.latchet.Latchet
import dev.latchet.LatchetException
import dev.latchet.PeerStatus
import kotlinx.coroutines.*
import java.io.File
import kotlin.time.Duration.Companion.seconds

class Main : Activity() {
    private val dark get() = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private val ink get() = getColor(R.color.ink)
    private val ink2 get() = getColor(R.color.ink2)
    private val accent get() = getColor(R.color.accent)
    private val bad get() = getColor(R.color.bad)
    private val ok get() = getColor(R.color.ok)
    private val prefs by lazy { getSharedPreferences("network", MODE_PRIVATE) }
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var loginJob: Job? = null
    private lateinit var scroll: ScrollView
    private lateinit var column: LinearLayout
    private var secondary = false
    /** Redraws the open secondary page when the node reports new state; null for pages with input. */
    private var live: (() -> Unit)? = null
    private var testJob: Job? = null
    private var pending: String? = null
    private var networkName: String? = null
    private var requested: String? = null
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(32))
        }
        scroll = ScrollView(this).apply { isFillViewport = true; addView(column) }
        setContentView(scroll)
        scope.launch {
            Connection.screen.collect { screen ->
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    if (!secondary) render(screen) else live?.invoke()
                }
            }
        }
    }

    // Grouped rows on warm paper, laid out like the system settings.

    private fun clear() {
        if (scroll.parent == null) {
            setContentView(scroll)
            bars(camera = false)
        }
        column.removeAllViews()
    }

    private fun bars(camera: Boolean) {
        val color = if (camera) Color.BLACK else getColor(R.color.canvas)
        window.statusBarColor = color
        window.navigationBarColor = color
        val flags = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (!camera && !dark) flags else 0, flags)
    }

    private fun add(view: View, gap: Int) {
        column.addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(gap) })
    }

    private fun text(value: CharSequence, size: Float, color: Int, medium: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (medium) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private fun ripple() = obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground)).run {
        getDrawable(0).also { recycle() }
    }

    private fun title(value: String) {
        add(text(value, 32f, ink, true).apply { setPadding(dp(4), 0, dp(4), 0) }, if (column.childCount == 0) 48 else 8)
    }

    private fun header(id: Int) {
        add(text(getString(id), 14f, ink2).apply { setPadding(dp(16), 0, dp(16), 0) }, 24)
    }

    private fun footer(value: String, color: Int = ink2) {
        add(text(value, 14f, color).apply { setPadding(dp(16), 0, dp(16), 0) }, 8)
    }

    private fun card(gap: Int = 8) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(getColor(R.color.surface))
            cornerRadius = dp(18).toFloat()
        }
        clipToOutline = true
        add(this, gap)
    }

    private fun divider(card: LinearLayout, inset: Int) {
        if (card.childCount == 0) return
        card.addView(View(this).apply { setBackgroundColor(getColor(R.color.line)) },
            LinearLayout.LayoutParams(-1, 1).apply { marginStart = dp(inset) })
    }

    private fun row(card: LinearLayout, value: String, icon: Int = 0, color: Int = ink, more: Boolean = false, action: (() -> Unit)? = null) =
        text(value, 17f, color).apply {
            divider(card, if (icon != 0) 56 else 16)
            minHeight = dp(56)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            if (icon != 0 || more) {
                setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, if (more) R.drawable.ic_chevron else 0, 0)
                compoundDrawablePadding = dp(16)
            }
            if (action != null) {
                foreground = ripple()
                setOnClickListener { action() }
            } else isEnabled = false
            card.addView(this, LinearLayout.LayoutParams(-1, -2))
        }

    private fun valueRow(card: LinearLayout, label: Int, value: String, action: (() -> Unit)? = null) {
        divider(card, 16)
        card.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            addView(text(getString(label), 17f, ink), LinearLayout.LayoutParams(-2, -2))
            addView(text(value, 17f, ink2).apply { gravity = Gravity.END; maxLines = 2; ellipsize = TextUtils.TruncateAt.END },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(16) })
            if (action != null) {
                foreground = ripple()
                setOnClickListener { action() }
            }
        }, LinearLayout.LayoutParams(-1, -2))
    }

    private fun switch(checked: Boolean) = Switch(this).apply {
        isChecked = checked
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        thumbTintList = ColorStateList(states, intArrayOf(ok, if (dark) 0xffb2afab.toInt() else 0xfffafafa.toInt()))
        trackTintList = ColorStateList(states, intArrayOf(ok, ink2))
    }

    private fun switchRow(card: LinearLayout, label: Int, checked: Boolean, changed: (Boolean) -> Unit) {
        divider(card, 16)
        val toggle = switch(checked).apply { setOnCheckedChangeListener { _, value -> changed(value) } }
        card.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            addView(text(getString(label), 17f, ink), LinearLayout.LayoutParams(0, -2, 1f))
            addView(toggle)
            foreground = ripple()
            setOnClickListener { toggle.toggle() }
        }, LinearLayout.LayoutParams(-1, -2))
    }

    private enum class Level(val icon: Int) { PASS(R.drawable.ic_pass), WARN(R.drawable.ic_warn), FAIL(R.drawable.ic_fail), IDLE(R.drawable.ic_idle) }

    private fun checkRow(card: LinearLayout, level: Level, label: Int, value: String, hint: String? = null) {
        divider(card, 54)
        card.addView(LinearLayout(this).apply {
            minimumHeight = dp(56)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            addView(ImageView(this@Main).apply { setImageResource(level.icon) },
                LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(16) })
            addView(LinearLayout(this@Main).apply {
                orientation = LinearLayout.VERTICAL
                addView(LinearLayout(this@Main).apply {
                    addView(text(getString(label), 17f, ink), LinearLayout.LayoutParams(-2, -2))
                    addView(text(value, 17f, ink2).apply { gravity = Gravity.END; maxLines = 1; ellipsize = TextUtils.TruncateAt.END },
                        LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(16) })
                })
                if (hint != null) addView(text(hint, 14f, ink2), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }, LinearLayout.LayoutParams(-1, -2))
    }

    private fun page(heading: String) {
        secondary = true
        live = null
        testJob?.cancel()
        clear()
        column.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_back)
            contentDescription = getString(R.string.back)
            scaleType = ImageView.ScaleType.CENTER
            background = obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackgroundBorderless)).run { getDrawable(0).also { recycle() } }
            setOnClickListener { render() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { topMargin = dp(4); marginStart = -dp(8) })
        title(heading)
    }

    private fun copy(value: String) {
        getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Latchet", value))
        // Android 13 and later confirm copies on their own.
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
    }

    private fun failure(code: String?) = when (code) {
        "node_removed" -> R.string.removed
        "node_expired" -> R.string.expired
        "join_secret_required", "join_secret_invalid", "join_secret_expired", "join_secret_revoked",
        "join_secret_exhausted", "invalid_join_token" -> R.string.key_dead
        "node_limit" -> R.string.full
        "version_unsupported" -> R.string.outdated
        else -> R.string.failure
    }

    private fun pathText(path: String?) = getString(when (path) {
        "direct" -> R.string.direct
        "relay" -> R.string.relayed
        else -> R.string.online
    })

    private fun summary(peer: PeerStatus) = when {
        !peer.online -> getString(if (peer.paused) R.string.paused else R.string.peer_offline)
        peer.rttMs != null -> pathText(peer.path) + " · " + getString(R.string.ms, peer.rttMs)
        else -> pathText(peer.path)
    }

    private fun render(screen: Screen = Connection.screen.value, error: Int = 0) {
        secondary = false
        live = null
        testJob?.cancel()
        loginJob?.cancel()
        loginJob = null
        val name = screen.name.ifEmpty { prefs.getString("name", "").orEmpty() }
        val network = screen.network.ifEmpty { prefs.getString("displayName", "").orEmpty() }
        val problem = if (error != 0) error else if (screen.phase == Phase.ERROR) failure(screen.code) else 0
        clear()
        if (name.isEmpty() && !screen.active && screen.phase != Phase.STOPPING) start(problem)
        else status(screen, name, network, problem)
    }

    private fun start(problem: Int) {
        title("Latchet")
        header(R.string.join)
        val options = card()
        row(options, getString(R.string.sign), R.drawable.ic_account) { sign() }
        row(options, getString(R.string.scan), R.drawable.ic_scan) {
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) scan()
            else requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        }
        row(options, getString(R.string.key_entry), R.drawable.ic_key) { enterKey() }
        if (problem != 0) footer(getString(problem), bad)
    }

    private fun status(screen: Screen, name: String, network: String, problem: Int) {
        val idle = !screen.active && screen.phase != Phase.STOPPING
        title(network.ifBlank { "Latchet" })
        val toggle = switch(screen.active).apply {
            isEnabled = screen.phase != Phase.STOPPING
            setOnClickListener {
                if (screen.active) startService(Intent(this@Main, Tunnel::class.java).setAction("stop"))
                else prepare(null)
            }
        }
        card(16).addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            addView(LinearLayout(this@Main).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(getString(R.string.vpn), 17f, ink))
                addView(text(getString(when (screen.phase) {
                    Phase.CONNECTED -> R.string.connected
                    Phase.CONNECTING -> R.string.connecting
                    Phase.STOPPING -> R.string.stopping
                    else -> R.string.offline
                }), 14f, ink2))
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(toggle)
            if (toggle.isEnabled) {
                foreground = ripple()
                setOnClickListener { toggle.performClick() }
            }
        }, LinearLayout.LayoutParams(-1, -2))
        if (problem != 0) footer(getString(problem), bad)
        if (name.isNotEmpty()) {
            val me = card(24)
            valueRow(me, R.string.node, name)
            if (screen.active && screen.ip6.isNotEmpty()) valueRow(me, R.string.address, screen.ip6) { copy(screen.ip6) }
        }
        if (screen.phase == Phase.CONNECTED) devices(screen.peers)
        val more = card(24)
        row(more, getString(R.string.diagnose), more = true) { diagnose() }
        switchRow(more, R.string.autostart, prefs.getBoolean("autostart", false)) {
            prefs.edit().putBoolean("autostart", it).apply()
        }
        val forget = card(24)
        if (idle) row(forget, getString(R.string.forget), color = bad) { confirmForget() }
        else {
            row(forget, getString(R.string.forget), color = ink2).alpha = 0.6f
            footer(getString(R.string.forget_off))
        }
    }

    private fun devices(peers: List<PeerStatus>) {
        header(R.string.devices)
        val list = card()
        if (peers.isEmpty()) {
            list.addView(text(getString(R.string.no_devices), 15f, ink2).apply { setPadding(dp(16), dp(14), dp(16), dp(14)) })
            return
        }
        val faint = (ink2 and 0xffffff) or 0x66000000
        for (peer in peers.sortedWith(compareBy({ !it.online }, { it.peer.name }))) {
            divider(list, 36)
            list.addView(LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(56)
                setPadding(dp(16), dp(10), dp(12), dp(10))
                addView(View(this@Main).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(if (peer.online) ok else faint)
                    }
                }, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(12) })
                addView(text(peer.peer.name, 17f, ink).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END },
                    LinearLayout.LayoutParams(0, -2, 1f))
                addView(text(summary(peer), 15f, ink2).apply { maxLines = 1 },
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12); marginEnd = dp(4) })
                addView(ImageView(this@Main).apply { setImageResource(R.drawable.ic_chevron) })
                foreground = ripple()
                setOnClickListener { peerPage(peer.peer.key) }
            }, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun peerPage(key: String) {
        val peer = Connection.screen.value.peers.firstOrNull { it.peer.key == key } ?: return render()
        page(peer.peer.name)
        val info = card(16)
        valueRow(info, R.string.state, getString(when {
            peer.online -> R.string.online
            peer.paused -> R.string.paused
            else -> R.string.peer_offline
        }))
        if (peer.online && peer.path != null) valueRow(info, R.string.path, pathText(peer.path))
        if (peer.online && peer.rttMs != null) valueRow(info, R.string.latency, getString(R.string.ms, peer.rttMs))
        val ip6 = peer.peer.ip6
        if (ip6.isNotEmpty()) valueRow(info, R.string.address, ip6) { copy(ip6) }
        if (peer.peer.tags.isNotEmpty()) valueRow(info, R.string.tags, peer.peer.tags.joinToString(", "))
        header(R.string.test_port)
        val port = EditText(this).apply {
            setHint(R.string.port)
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(5))
            imeOptions = EditorInfo.IME_ACTION_GO
            background = null
            textSize = 17f
            setTextColor(ink)
            setHintTextColor(ink2)
            setPadding(0, dp(14), 0, dp(14))
        }
        val go = text(getString(R.string.test), 17f, accent, true).apply {
            setPadding(dp(16), dp(14), dp(16), dp(14))
            foreground = ripple()
        }
        card().addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(16), 0, 0, 0)
            addView(port, LinearLayout.LayoutParams(0, -2, 1f))
            addView(go)
        }, LinearLayout.LayoutParams(-1, -2))
        val result = text("", 14f, ink2).apply { setPadding(dp(16), 0, dp(16), 0); visibility = View.GONE }
        add(result, 8)
        go.isEnabled = false
        go.setTextColor(ink2)
        port.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (testJob?.isActive == true) return
                go.isEnabled = !s.isNullOrEmpty()
                go.setTextColor(if (go.isEnabled) accent else ink2)
            }
        })
        go.setOnClickListener { test(peer.peer.key, port, go, result) }
        port.setOnEditorActionListener { _, _, _ -> if (go.isEnabled) test(peer.peer.key, port, go, result); true }
    }

    private fun test(key: String, field: EditText, go: TextView, result: TextView) {
        fun show(message: String, color: Int) {
            result.text = message
            result.setTextColor(color)
            result.visibility = View.VISIBLE
        }
        val port = field.text.toString().toIntOrNull()
        if (port == null || port !in 1..65535) return show(getString(R.string.port_invalid), bad)
        val node = Connection.node ?: return show(getString(R.string.dial_off), bad)
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(field.windowToken, 0)
        go.isEnabled = false
        go.setTextColor(ink2)
        show(getString(R.string.testing), ink2)
        testJob?.cancel()
        testJob = scope.launch {
            val started = SystemClock.elapsedRealtime()
            val (message, color) = try {
                node.dial(key, port, 10.seconds).close()
                getString(R.string.dial_ok, port, SystemClock.elapsedRealtime() - started) to ok
            } catch (e: LatchetException) {
                when (e.code) {
                    "port_not_published" -> getString(R.string.dial_not_published)
                    "service_unavailable" -> getString(R.string.dial_unavailable)
                    "policy_denied" -> getString(R.string.dial_denied)
                    "peer_paused" -> getString(R.string.dial_paused)
                    "peer_unreachable", "timeout" -> getString(R.string.dial_unreachable)
                    "not_running" -> getString(R.string.dial_off)
                    else -> getString(R.string.dial_failed, e.code)
                } to bad
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The tunnel closed the node while the test was running.
                getString(R.string.dial_off) to bad
            }
            runOnUiThread {
                if (!isDestroyed && result.isAttachedToWindow) {
                    show(message, color)
                    go.isEnabled = true
                    go.setTextColor(accent)
                }
            }
        }
    }

    private fun diagnose() {
        page(getString(R.string.diagnose))
        live = ::diagnose
        val screen = Connection.screen.value
        val checks = card(16)
        val connectivity = getSystemService(ConnectivityManager::class.java)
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
        when {
            uplink == null -> checkRow(checks, Level.FAIL, R.string.check_network, getString(R.string.net_none), getString(R.string.net_none_hint))
            !validated -> checkRow(checks, Level.WARN, R.string.check_network, getString(R.string.net_unchecked), getString(R.string.net_unchecked_hint))
            else -> checkRow(checks, Level.PASS, R.string.check_network, getString(when (kind) {
                "wifi" -> R.string.net_wifi
                "cellular" -> R.string.net_cell
                "ethernet" -> R.string.net_ethernet
                else -> R.string.net_other
            }))
        }
        when (screen.phase) {
            Phase.CONNECTED -> checkRow(checks, Level.PASS, R.string.check_server, getString(R.string.connected))
            Phase.CONNECTING -> checkRow(checks, Level.WARN, R.string.check_server,
                getString(if (screen.code == null) R.string.connecting else R.string.reconnecting),
                screen.code?.let { if (failure(it) == R.string.failure) getString(R.string.server_unreachable) else getString(failure(it)) })
            Phase.ERROR -> checkRow(checks, Level.FAIL, R.string.check_server, getString(R.string.offline), getString(failure(screen.code)))
            else -> checkRow(checks, Level.IDLE, R.string.check_server, getString(R.string.offline), getString(R.string.check_off_hint))
        }
        val online = screen.peers.count { it.online }
        val direct = screen.peers.count { it.online && it.path == "direct" }
        if (screen.phase == Phase.CONNECTED) when {
            screen.peers.isEmpty() -> checkRow(checks, Level.WARN, R.string.devices, getString(R.string.devices_none), getString(R.string.no_devices))
            online == 0 -> checkRow(checks, Level.WARN, R.string.devices, getString(R.string.devices_offline))
            else -> checkRow(checks, Level.PASS, R.string.devices, getString(R.string.devices_summary, online, direct),
                if (direct == 0) getString(R.string.relay_hint) else null)
        }
        // Strict Private DNS sends every lookup to the chosen server, which cannot answer for network names.
        val privateDns = networks.firstNotNullOfOrNull { connectivity.getLinkProperties(it.first)?.privateDnsServerName }
        if (privateDns != null) checkRow(checks, Level.WARN, R.string.check_dns, privateDns, getString(R.string.dns_hint, privateDns))
        val report = listOf(
            "Latchet ${Latchet.version} (${Latchet.commit}) Android app",
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}",
            "network: ${kind ?: "none"}, validated=$validated",
            "node: ${screen.phase.name.lowercase()}, code=${screen.code ?: "-"}",
            "peers: ${screen.peers.size} visible, $online online, $direct direct, ${screen.peers.count { it.online && it.path == "relay" }} relay",
            "private_dns: ${if (privateDns != null) "strict" else "off_or_automatic"}",
            "autostart: ${prefs.getBoolean("autostart", false)}",
        ).joinToString("\n")
        val about = card(24)
        valueRow(about, R.string.version, Regex("""\d+\.\d+\.\d+\S*""").find(Latchet.version)?.value ?: Latchet.version)
        row(about, getString(R.string.copy_report), color = accent) { copy(report) }
        footer(getString(R.string.report_hint))
    }

    private fun enterKey() {
        val key = EditText(this).apply {
            setHint(R.string.key)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            typeface = Typeface.DEFAULT
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            isSaveEnabled = false
            filters = arrayOf(InputFilter.LengthFilter(16384))
            backgroundTintList = ColorStateList.valueOf(accent)
        }
        val hint = text("", 14f, bad).apply { visibility = View.GONE }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(key)
            addView(hint, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4); marginStart = dp(4) })
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.key_entry)
            .setView(body)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.join_action, null)
            .create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        style(dialog)
        val join = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        join.isEnabled = false
        key.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                join.isEnabled = !s.isNullOrBlank()
                hint.visibility = View.GONE
            }
        })
        join.setOnClickListener {
            val value = key.text.toString().trim()
            if (!valid(value)) {
                hint.setText(R.string.invalid)
                hint.visibility = View.VISIBLE
                return@setOnClickListener
            }
            key.text.clear()
            dialog.dismiss()
            prepare(value)
        }
        key.requestFocus()
    }

    // System dialogs default to the platform's blue and cool grey; give them the app's paper and persimmon.
    private fun style(dialog: AlertDialog, confirm: Int = accent) {
        dialog.window?.setBackgroundDrawable(InsetDrawable(GradientDrawable().apply {
            setColor(getColor(R.color.surface))
            cornerRadius = dp(28).toFloat()
        }, dp(24)))
        val states = arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf())
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(accent)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(ColorStateList(states, intArrayOf(ink2, confirm)))
    }

    private fun valid(key: String) = key.startsWith("latchet1.") || key.startsWith("latchet1_")

    private fun confirmForget() {
        AlertDialog.Builder(this).setTitle(R.string.forget_title).setMessage(R.string.forget_hint)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.forget) { _, _ ->
                if (File(noBackupFilesDir, "node").deleteRecursively()) {
                    prefs.edit().clear().apply()
                    Connection.screen.value = Screen()
                    render()
                } else {
                    render(error = R.string.forget_failed)
                }
            }.show().also { style(it, bad) }
    }

    private fun prepare(key: String?, name: String? = null, network: String? = null) {
        if (key != null && !valid(key)) {
            render(error = R.string.invalid)
            return
        }
        pending = key
        requested = name
        networkName = network
        val prompt = VpnService.prepare(this)
        if (prompt == null) connect() else startActivityForResult(prompt, 2)
    }

    private fun connect() {
        secondary = false
        Connection.screen.value = Connection.screen.value.copy(phase = Phase.CONNECTING)
        Connection.key = pending
        Connection.requestedName = requested
        Connection.networkName = networkName
        pending = null
        startForegroundService(Intent(this, Tunnel::class.java))
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (resultCode == RESULT_OK && (pending != null || prefs.contains("name"))) connect()
        else {
            pending = null
            render(error = R.string.denied)
        }
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<String>, results: IntArray) {
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) scan()
        else render(error = R.string.camera)
    }

    private fun scan() {
        secondary = true
        val frame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        frame.addView(Scanner(this) { value ->
            if (value == null) render(error = R.string.camera)
            else { render(); prepare(value.trim()) }
        }, FrameLayout.LayoutParams(-1, -1))
        frame.addView(text(getString(R.string.cancel), 17f, Color.WHITE).apply {
            setPadding(dp(20), dp(16), dp(20), dp(16))
            background = ripple()
            setOnClickListener { render() }
        }, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
        frame.addView(text(getString(R.string.aim), 15f, Color.WHITE).apply {
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply { setColor(0x99000000.toInt()); cornerRadius = dp(20).toFloat() }
        }, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(40) })
        (scroll.parent as? ViewGroup)?.removeView(scroll)
        setContentView(frame)
        bars(camera = true)
    }

    private fun signPage() {
        clear()
        column.addView(text(getString(R.string.cancel), 17f, accent).apply {
            setPadding(dp(4), dp(12), dp(12), dp(12))
            background = ripple()
            setOnClickListener { render() }
        }, LinearLayout.LayoutParams(-2, -2))
        title(getString(R.string.sign_title))
    }

    private fun sign() {
        secondary = true
        signPage()
        card(16).addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            addView(ProgressBar(this@Main).apply { indeterminateTintList = ColorStateList.valueOf(ink2) }, LinearLayout.LayoutParams(dp(20), dp(20)))
            addView(text(getString(R.string.preparing), 17f, ink2), LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) })
        })
        loginJob = scope.launch {
            val current = coroutineContext.job
            try {
                val grant = login { code ->
                    runOnUiThread {
                        if (loginJob === current && !isDestroyed) {
                            signPage()
                            header(R.string.code)
                            card().addView(text(code, 28f, ink).apply {
                                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                                gravity = Gravity.CENTER
                                letterSpacing = 0.06f
                                setPadding(dp(16), dp(20), dp(16), dp(20))
                                setTextIsSelectable(true)
                            })
                            footer(getString(R.string.approve))
                            row(card(24), getString(R.string.browser), color = accent) {
                                try {
                                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$HOST/device?code=$code")))
                                } catch (_: ActivityNotFoundException) { render(error = R.string.login_error) }
                            }
                        }
                    }
                }
                val key = grant.getString("join_key")
                val name = grant.getString("node_name")
                val network = grant.getString("network")
                runOnUiThread {
                    if (loginJob === current && secondary && !isDestroyed) {
                        signPage()
                        val details = card(16)
                        valueRow(details, R.string.network, network)
                        valueRow(details, R.string.node, name)
                        row(card(24), getString(R.string.join_action), color = accent) { prepare(key, name, network) }
                    }
                }
            } catch (_: Exception) {
                if (isActive) runOnUiThread {
                    if (loginJob === current && !isDestroyed) render(error = R.string.login_error)
                }
            }
        }
    }

    override fun onBackPressed() {
        if (secondary) render() else super.onBackPressed()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
