package dev.alfianriv.macdesk

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
        handlePairIntent(intent)
        showHome()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handlePairIntent(intent)
        if (client == null) showHome()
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
        // read at connect time so edits apply without a separate save button
        streamPrefsReader = {
            prefs.edit().putString("scale", scale.text.toString()).putString("quality", quality.text.toString())
                .putString("fps", fps.text.toString()).putBoolean("localCursor", cursor.isChecked).apply()
            StreamPrefs(
                scale = (scale.text.toString().toIntOrNull() ?: 2).coerceIn(1, 3),
                fps = (fps.text.toString().toIntOrNull() ?: maxFps).coerceIn(30, 120),
                quality = (quality.text.toString().toIntOrNull() ?: 100).coerceIn(50, 100) / 100.0,
                localCursor = cursor.isChecked,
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
                addView(heading("Stream", 18f)); listOf(scale, quality, fps, cursor).forEach(::addView)
            })
        })
        renderHostList()
    }

    private var streamPrefsReader: () -> StreamPrefs = { StreamPrefs(2, 60, 1.0, true) }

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
                AlertDialog.Builder(this@MainActivity).setTitle("Forget ${h.name}?")
                    .setPositiveButton("Forget") { _, _ -> hosts.remove(h); renderHostList() }
                    .setNegativeButton("Cancel", null).show()
                true
            }
        })
    }

    private fun heading(text: String, size: Float) = TextView(this).apply {
        this.text = text
        textSize = size
        setPadding(0, 32, 0, 8)
    }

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
        c.connect()
        network = null
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(netCallback)
    }

    private fun newClient(): Client {
        val h = host!!
        // Bonjour-found LAN address first (DHCP may have moved the Mac), then the paired ones.
        val addresses = (listOfNotNull(discovery.found[h.id]) + h.addresses).distinct()
        lateinit var c: Client
        c = Client(
            addresses, h.port, SecureChannel.decodeToken(h.token)!!, stream!!,
            onInfo = { json ->
                runOnUiThread {
                    if (client !== c) return@runOnUiThread
                    if (json.has("w")) { desk?.showStatus(null); attempt = 0 }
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
