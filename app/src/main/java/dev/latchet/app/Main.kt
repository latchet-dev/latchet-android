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
import android.os.Bundle
import android.text.*
import android.view.*
import android.widget.*
import kotlinx.coroutines.*
import java.io.File

class Main : Activity() {
    private val dark get() = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private val ink get() = getColor(R.color.ink)
    private val ink2 get() = getColor(R.color.ink2)
    private val accent get() = getColor(R.color.accent)
    private val bad get() = getColor(R.color.bad)
    private val prefs by lazy { getSharedPreferences("network", MODE_PRIVATE) }
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var loginJob: Job? = null
    private lateinit var scroll: ScrollView
    private lateinit var column: LinearLayout
    private var secondary = false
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
                runOnUiThread { if (!secondary && !isDestroyed) render(screen) }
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

    private fun row(card: LinearLayout, value: String, icon: Int = 0, color: Int = ink, action: (() -> Unit)? = null) =
        text(value, 17f, color).apply {
            divider(card, if (icon != 0) 56 else 16)
            minHeight = dp(56)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            if (icon != 0) {
                setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
                compoundDrawablePadding = dp(16)
            }
            if (action != null) {
                foreground = ripple()
                setOnClickListener { action() }
            } else isEnabled = false
            card.addView(this, LinearLayout.LayoutParams(-1, -2))
        }

    private fun valueRow(card: LinearLayout, label: Int, value: String) {
        divider(card, 16)
        card.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            addView(text(getString(label), 17f, ink), LinearLayout.LayoutParams(-2, -2))
            addView(text(value, 17f, ink2).apply { gravity = Gravity.END; maxLines = 2; ellipsize = TextUtils.TruncateAt.END },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(16) })
        }, LinearLayout.LayoutParams(-1, -2))
    }

    private fun render(screen: Screen = Connection.screen.value, error: Int = 0) {
        secondary = false
        loginJob?.cancel()
        loginJob = null
        val name = screen.name.ifEmpty { prefs.getString("name", "").orEmpty() }
        val network = screen.network.ifEmpty { prefs.getString("displayName", "").orEmpty() }
        val problem = if (error != 0) error else if (screen.phase == Phase.ERROR) R.string.failure else 0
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
        if (problem != 0) footer(getString(problem), bad) else footer(getString(R.string.intro))
    }

    private fun status(screen: Screen, name: String, network: String, problem: Int) {
        val idle = !screen.active && screen.phase != Phase.STOPPING
        title(network.ifBlank { "Latchet" })
        val toggle = Switch(this).apply {
            isChecked = screen.active
            isEnabled = screen.phase != Phase.STOPPING
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            thumbTintList = ColorStateList(states, intArrayOf(getColor(R.color.ok), if (dark) 0xffb2afab.toInt() else 0xfffafafa.toInt()))
            trackTintList = ColorStateList(states, intArrayOf(getColor(R.color.ok), ink2))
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
        else footer(getString(when (screen.phase) {
            Phase.CONNECTED -> R.string.scope
            Phase.CONNECTING -> R.string.establish
            Phase.STOPPING -> R.string.disconnect
            else -> R.string.enable
        }))
        if (name.isNotEmpty()) valueRow(card(24), R.string.node, name)
        val forget = card(24)
        if (idle) row(forget, getString(R.string.forget), color = bad) { confirmForget() }
        else {
            row(forget, getString(R.string.forget), color = ink2).alpha = 0.6f
            footer(getString(R.string.forget_off))
        }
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
        val hint = text(getString(R.string.key_hint), 14f, ink2)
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
                hint.setText(R.string.key_hint)
                hint.setTextColor(ink2)
            }
        })
        join.setOnClickListener {
            val value = key.text.toString().trim()
            if (!valid(value)) {
                hint.setText(R.string.invalid)
                hint.setTextColor(bad)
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
        AlertDialog.Builder(this).setTitle(R.string.forget).setMessage(R.string.forget_hint)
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
                        footer(getString(R.string.confirm_hint))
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
