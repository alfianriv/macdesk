package dev.alfianriv.macdesk

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.InputType
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("macdesk", MODE_PRIVATE) }
    private val hosts by lazy { HostStore(prefs) }
    private val discovery by lazy { Discovery(this) { runOnUiThread { renderHostList() } } }
    private val handler = Handler(Looper.getMainLooper())
    private var hostList: LinearLayout? = null
    private val clipboard by lazy { getSystemService(ClipboardManager::class.java) }
    private var lastClip: String? = null
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        if (text != null && text != lastClip) { lastClip = text; client?.sendClip(text) }
    }

    // active session
    private var host: Host? = null
    private var stream: StreamPrefs? = null
    private var client: Client? = null
    private var desk: DeskView? = null
    private var attempt = 0
    private var network: Network? = null
    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        // Wi-Fi <-> mobile data switch: the old socket is dead even if it doesn't know yet.
        override fun onAvailable(n: Network) = runOnUiThread {
            val changed = network != null && network != n
            network = n
            if (changed && client != null) reconnectNow()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.attributes.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        discovery.start()
        showHome()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (handleIntent(intent) && client == null) showHome()
    }

    /** true when it changed the host list (a pairing link). */
    private fun handleIntent(intent: Intent?): Boolean = when (intent?.action) {
        Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> { handleShare(intent); false }
        else -> { handlePairIntent(intent); intent?.data != null }
    }

    /** macdesk://pair?... from the QR code (camera app) or a pasted link. */
    private fun handlePairIntent(intent: Intent?) {
        val uri = intent?.data ?: return
        pair(uri)
    }

    private fun pair(uri: Uri): Boolean {
        val h = Host.fromPairUri(uri) ?: return false.also { toast("Not a MacDesk pairing link") }
        hosts.save(h)
        toast("Paired with ${h.name}")
        return true
    }

    // --- home screen ------------------------------------------------------------------------

    private fun showHome() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.windowInsetsController?.show(WindowInsets.Type.systemBars())
        actionBar?.show()

        val maxFps = display?.supportedModes?.maxOf { it.refreshRate }?.toInt() ?: 60
        fun field(label: String, def: String = "", type: Int = InputType.TYPE_CLASS_TEXT) = EditText(this).apply {
            hint = label
            inputType = type
            setText(def)
        }

        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        hostList = list

        val link = field("Paste pairing link (macdesk://pair?…)")
        val pairButton = Button(this).apply {
            text = "Pair"
            setOnClickListener { if (pair(Uri.parse(link.text.toString().trim()))) { link.setText(""); renderHostList() } }
        }

        val name = field("Name")
        val addrs = field("Addresses, LAN first (192.168.1.5, 100.64.0.2)")
        val port = field("Port", "7070", InputType.TYPE_CLASS_NUMBER)
        val token = field("Token (from ~/.macdesk/secret)")
        val add = Button(this).apply {
            text = "Add Mac"
            setOnClickListener {
                val t = token.text.toString().trim()
                if (SecureChannel.decodeToken(t) == null) return@setOnClickListener toast("Token looks wrong")
                val a = addrs.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() }
                if (a.isEmpty()) return@setOnClickListener toast("Add at least one address")
                hosts.save(Host(name.text.toString().ifBlank { "Mac" }, a, port.text.toString().toIntOrNull() ?: 7070, t))
                renderHostList()
            }
        }

        // Stream settings: plain choices instead of numbers to type
        val scale = choice("UI size", "scale", "auto",
            "auto" to "Auto", "1" to "Native (more space)", "2" to "Retina", "3" to "Bigger")
        val fps = choice("Frame rate", "fps", "$maxFps",
            *listOf(60, maxFps).distinct().map { "$it" to "$it fps" }.toTypedArray())
        val qualityLabel = TextView(this)
        val quality = SeekBar(this).apply {
            max = 5  // 50..100 in steps of 10
            progress = ((prefs.getString("quality", "100")!!.toIntOrNull() ?: 100) - 50) / 10
            fun label() { qualityLabel.text = "Quality: ${50 + progress * 10}%" + if (progress < 5) " (lighter on slow links)" else "" }
            label()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) = label()
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
        }
        val cursor = CheckBox(this).apply {
            text = "Draw cursor locally (feels instant over VPN)"
            isChecked = prefs.getBoolean("localCursor", true)
        }
        val audio = CheckBox(this).apply {
            text = "Play Mac audio (~1.5 Mbps)"
            isChecked = prefs.getBoolean("audio", true)
        }
        // read at connect time so edits apply without a separate save button
        streamPrefsReader = {
            val q = 50 + quality.progress * 10
            prefs.edit().putString("scale", scale.value()).putString("quality", "$q").putString("fps", fps.value())
                .putBoolean("localCursor", cursor.isChecked).putBoolean("audio", audio.isChecked).apply()
            StreamPrefs(
                // Auto: Retina on phones/tablets, native on DeX/external monitors (low density)
                scale = scale.value().toIntOrNull() ?: if (resources.displayMetrics.density >= 2f) 2 else 1,
                fps = fps.value().toIntOrNull() ?: maxFps,
                quality = q / 100.0,
                localCursor = cursor.isChecked,
                audio = audio.isChecked,
            )
        }

        setContentView(ScrollView(this).apply {
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(16), dp(20), dp(32))
                addView(list)
                addView(heading("Pair a Mac"))
                addView(hint("Run MacDesk Agent on the Mac and scan its QR code with the camera, or paste the link:"))
                addView(link); addView(pairButton)
                addView(section("Add manually", false, name, addrs, port, token, add))
                addView(section("Stream settings", false, scale.view, fps.view, qualityLabel, quality, cursor, audio))
            })
        })
        renderHostList()
    }

    private var streamPrefsReader: () -> StreamPrefs = { StreamPrefs(2, 60, 1.0, true, true) }

    private fun renderHostList() {
        val list = hostList ?: return
        list.removeAllViews()
        list.addView(heading("Your Macs"))
        val all = hosts.all()
        if (all.isEmpty()) list.addView(hint("No Mac paired yet."))
        for (h in all) list.addView(hostCard(h))
    }

    /** Tap = connect, long-press = Wake / Forget. */
    private fun hostCard(h: Host) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(14))
        background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(Color.argb(28, 128, 128, 128))
        }
        foreground = obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground)).use { it.getDrawable(0) }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = dp(10) }
        addView(TextView(context).apply { text = h.name; textSize = 18f })
        val nearby = discovery.found[h.id]
        addView(TextView(context).apply {
            text = if (nearby != null) "● On this network ($nearby)" else h.addresses.joinToString(" · ")
            alpha = 0.7f
        })
        setOnClickListener { start(h, streamPrefsReader()) }
        setOnLongClickListener {
            AlertDialog.Builder(this@MainActivity).setTitle(h.name)
                .setItems(arrayOf("Wake (Wake-on-LAN)", "Forget")) { _, which ->
                    if (which == 0) wake(h)
                    else AlertDialog.Builder(this@MainActivity).setTitle("Forget ${h.name}?")
                        .setPositiveButton("Forget") { _, _ -> hosts.remove(h); renderHostList() }
                        .setNegativeButton("Cancel", null).show()
                }.show()
            true
        }
    }

    private class Choice(val view: View, val value: () -> String)

    /** Labelled radio group bound to a string pref. */
    private fun choice(label: String, key: String, def: String, vararg options: Pair<String, String>): Choice {
        val current = prefs.getString(key, def)
        val group = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val ids = options.map { (value, text) ->
            RadioButton(this).apply {
                id = View.generateViewId()
                this.text = text
                group.addView(this)
                if (value == current) group.check(id)
            }.id to value
        }
        if (group.checkedRadioButtonId == -1) group.check(ids.first().first)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)
            addView(TextView(context).apply { text = label })
            addView(HorizontalScrollView(context).apply { addView(group) })
        }
        return Choice(box) { ids.first { it.first == group.checkedRadioButtonId }.second }
    }

    /** Collapsible section: a header row that shows/hides its children. */
    private fun section(title: String, open: Boolean, vararg children: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            children.forEach(::addView)
            visibility = if (open) View.VISIBLE else View.GONE
        }
        val header = heading((if (open) "▾ " else "▸ ") + title)
        header.setOnClickListener {
            val show = body.visibility != View.VISIBLE
            body.visibility = if (show) View.VISIBLE else View.GONE
            header.text = (if (show) "▾ " else "▸ ") + title
        }
        addView(header)
        addView(body)
    }

    private fun heading(text: String) = TextView(this).apply {
        this.text = text
        textSize = 20f
        setPadding(0, dp(24), 0, dp(8))
    }

    private fun hint(text: String) = TextView(this).apply {
        this.text = text
        alpha = 0.7f
        setPadding(0, 0, 0, dp(8))
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // --- share sheet: files -> ~/Downloads/MacDesk, text -> Mac clipboard -----------------------

    @Suppress("DEPRECATION")  // typed getParcelable* overloads need API 33
    private fun handleShare(intent: Intent) {
        val uris: List<Uri> = if (intent.action == Intent.ACTION_SEND_MULTIPLE)
            intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
        else listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM))
        val text = intent.getStringExtra(Intent.EXTRA_TEXT).takeIf { uris.isEmpty() }
        if (uris.isEmpty() && text == null) return

        client?.let { return share(it, uris, text) }  // already connected: reuse the session
        val all = hosts.all()
        when (all.size) {
            0 -> toast("Pair a Mac first")
            1 -> shareVia(all[0], uris, text)
            else -> AlertDialog.Builder(this).setTitle("Send to")
                .setItems(all.map { it.name }.toTypedArray()) { _, i -> shareVia(all[i], uris, text) }.show()
        }
    }

    private fun share(c: Client, uris: List<Uri>, text: String?) {
        text?.let { c.sendClip(it); toast("Copied to the Mac clipboard") }
        for (uri in uris) {
            val (name, size) = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) to it.getLong(1) else null } ?: ("file" to -1L)
            val input = contentResolver.openInputStream(uri) ?: continue
            if (size < 0) { toast("Can't send $name: unknown size"); input.close(); continue }
            c.sendFile(name, size, input)
        }
        if (uris.isNotEmpty()) toast("Sending ${uris.size} file(s) to the Mac…")
    }

    /** No session open: a short-lived connection (no hello, so no virtual display) just for the upload. */
    private fun shareVia(h: Host, uris: List<Uri>, text: String?) {
        var pending = uris.size
        lateinit var c: Client
        c = Client(
            addressesFor(h), h.port, SecureChannel.decodeToken(h.token)!!, streamPrefsReader(), null,
            onInfo = { json ->
                if (json.has("saved")) runOnUiThread {
                    val name = json.getString("saved")
                    toast(if (name.isEmpty()) "A file failed to send" else "Saved to the Mac: Downloads/MacDesk/$name")
                    if (--pending <= 0) c.close()
                }
            },
            onError = { msg, _ -> runOnUiThread { toast(msg) } },
        )
        WakeOnLan.send(h.mac ?: "", h.addresses)
        c.connect()
        share(c, uris, text)
        if (uris.isEmpty()) handler.postDelayed({ c.close() }, 3000)  // text only: give it time to go out
    }

    private fun wake(h: Host) {
        if (h.mac == null) return toast("MAC unknown: connect once on the LAN, or re-pair")
        WakeOnLan.send(h.mac, (listOfNotNull(discovery.found[h.id]) + h.addresses))
        toast("Wake packet sent to ${h.name}")
    }

    private fun addressesFor(h: Host) = (listOfNotNull(discovery.found[h.id]) + h.addresses).distinct()

    // --- session ----------------------------------------------------------------------------

    private fun start(h: Host, s: StreamPrefs) {
        host = h; stream = s; attempt = 0
        val c = newClient()
        val d = DeskView(this, c, s)
        client = c; desk = d; hostList = null

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        actionBar?.hide()
        window.decorView.windowInsetsController?.apply {
            hide(WindowInsets.Type.systemBars())
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        setContentView(d)
        d.requestFocus()
        d.showStatus("Connecting to ${h.name}…")
        h.mac?.let { WakeOnLan.send(it, addressesFor(h)) }  // harmless if it's awake; wakes it if asleep on the LAN
        c.connect()
        clipboard.addPrimaryClipChangedListener(clipListener)
        network = null
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(netCallback)
    }

    private fun newClient(): Client {
        val h = host!!
        lateinit var c: Client
        // Bonjour-found LAN address first (DHCP may have moved the Mac), then the paired ones.
        c = Client(
            addressesFor(h), h.port, SecureChannel.decodeToken(h.token)!!, stream!!,
            Downloads(this) { name -> runOnUiThread { toast("Saved to Download/MacDesk/$name") } },
            onInfo = { json ->
                runOnUiThread {
                    if (client !== c) return@runOnUiThread
                    if (json.has("w")) { desk?.showStatus(null); attempt = 0 }
                    json.optString("clip").takeIf { json.has("clip") }?.let {
                        lastClip = it
                        clipboard.setPrimaryClip(ClipData.newPlainText("Mac", it))
                    }
                    json.optString("mac").takeIf { it.isNotEmpty() && it != h.mac }?.let {
                        host = h.copy(mac = it).also(hosts::save)
                    }
                    json.optString("saved").takeIf { json.has("saved") }?.let {
                        toast(if (it.isEmpty()) "A file failed to send" else "Saved to the Mac: Downloads/MacDesk/$it")
                    }
                    desk?.onInfo(json)
                }
            },
            onError = { msg, retry -> runOnUiThread { onClientError(c, msg, retry) } },
        )
        return c
    }

    private fun onClientError(c: Client, msg: String, retry: Boolean) {
        if (client !== c) return  // stale connection we already replaced
        if (!retry) {
            toast(msg)
            disconnect()
            return
        }
        // ponytail: plain exponential backoff, capped; retries until the user presses Back
        val delay = minOf(500L shl minOf(attempt, 4), 5000L)
        attempt++
        desk?.showStatus("Reconnecting… ($msg)")
        handler.postDelayed({ if (client === c) reconnectNow() }, delay)
    }

    private fun reconnectNow() {
        client?.close()
        val c = newClient()
        client = c
        desk?.setClient(c)  // queues hello behind the handshake
        c.connect()
    }

    private fun disconnect(goHome: Boolean = true) {
        val c = client ?: return
        client = null
        c.close()
        handler.removeCallbacksAndMessages(null)
        clipboard.removePrimaryClipChangedListener(clipListener)
        runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(netCallback) }
        desk = null
        if (goHome) showHome()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    override fun onBackPressed() {
        if (client != null) disconnect() else super.onBackPressed()
    }

    override fun onDestroy() {
        disconnect(goHome = false)
        discovery.stop()
        super.onDestroy()
    }
}
