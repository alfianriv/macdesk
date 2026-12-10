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
import android.widget.Button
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
        window.insetsController?.show(WindowInsets.Type.systemBars())

        val maxFps = display?.supportedModes?.maxOf { it.refreshRate }?.toInt() ?: 60
        val number = InputType.TYPE_CLASS_NUMBER
        fun field(label: String, key: String?, def: String = "", type: Int = InputType.TYPE_CLASS_TEXT) = EditText(this).apply {
            hint = label
            inputType = type
            setText(key?.let { prefs.getString(it, def) } ?: def)
        }

        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        hostList = list

        val link = field("Paste pairing link (macdesk://pair?…)", null)
        val pairButton = Button(this).apply {
            text = "Pair"
            setOnClickListener { if (pair(Uri.parse(link.text.toString().trim()))) { link.setText(""); renderHostList() } }
        }

        val name = field("Name", null)
        val addrs = field("Addresses, LAN first (192.168.1.5, 100.64.0.2)", null)
        val port = field("Port", null, "7070", number)
        val token = field("Token (from ~/.macdesk/secret)", null)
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

        val scale = field("UI scale (2 = Retina, 3 = bigger)", "scale", "2", number)
        val quality = field("Quality % (50 = light, 100 = sharp)", "quality", "100", number)
        val fps = field("Max FPS (this phone: $maxFps)", "fps", "$maxFps", number)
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
            prefs.edit().putString("scale", scale.text.toString()).putString("quality", quality.text.toString())
                .putString("fps", fps.text.toString()).putBoolean("localCursor", cursor.isChecked)
                .putBoolean("audio", audio.isChecked).apply()
            StreamPrefs(
                scale = (scale.text.toString().toIntOrNull() ?: 2).coerceIn(1, 3),
                fps = (fps.text.toString().toIntOrNull() ?: maxFps).coerceIn(30, 120),
                quality = (quality.text.toString().toIntOrNull() ?: 100).coerceIn(50, 100) / 100.0,
                localCursor = cursor.isChecked,
                audio = audio.isChecked,
            )
        }

        setContentView(ScrollView(this).apply {
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(64, 96, 64, 64)
                addView(heading("MacDesk", 28f))
                addView(list)
                addView(heading("Pair", 18f)); addView(link); addView(pairButton)
                addView(heading("Add manually", 18f)); listOf(name, addrs, port, token, add).forEach(::addView)
                addView(heading("Stream", 18f)); listOf(scale, quality, fps, cursor, audio).forEach(::addView)
            })
        })
        renderHostList()
    }

    private var streamPrefsReader: () -> StreamPrefs = { StreamPrefs(2, 60, 1.0, true, true) }

    private fun renderHostList() {
        val list = hostList ?: return
        list.removeAllViews()
        val all = hosts.all()
        if (all.isEmpty()) list.addView(TextView(this).apply {
            text = "No Mac paired yet. Run macdesk-agent on the Mac and scan its QR code with the camera."
            setPadding(0, 16, 0, 16)
        })
        for (h in all) list.addView(Button(this).apply {
            val nearby = discovery.found[h.id]
            text = if (nearby != null) "${h.name}  ● nearby" else h.name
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
        })
    }

    private fun heading(text: String, size: Float) = TextView(this).apply {
        this.text = text
        textSize = size
        setPadding(0, 32, 0, 8)
    }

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
        window.insetsController?.apply {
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
