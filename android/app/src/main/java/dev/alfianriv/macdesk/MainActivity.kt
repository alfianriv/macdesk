package dev.alfianriv.macdesk

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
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
    private var client: Client? = null
    private val prefs by lazy { getSharedPreferences("macdesk", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.attributes.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        showConnectForm()
    }

    private fun showConnectForm() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.insetsController?.show(WindowInsets.Type.systemBars())

        val maxFps = display?.supportedModes?.maxOf { it.refreshRate }?.toInt() ?: 60
        val number = InputType.TYPE_CLASS_NUMBER

        fun field(label: String, key: String, def: String, type: Int = InputType.TYPE_CLASS_TEXT) = EditText(this).apply {
            hint = label
            inputType = type
            setText(prefs.getString(key, def))
        }
        val host = field("Mac IP / Tailscale name", "host", "")
        val port = field("Port", "port", "7070", number)
        val token = field("Token (printed by agent)", "token", "")
        val scale = field("UI scale (2 = Retina, 3 = bigger)", "scale", "2", number)
        val quality = field("Quality % (50 = light, 100 = sharp)", "quality", "100", number)
        val fps = field("Max FPS (this phone: $maxFps)", "fps", "$maxFps", number)
        val cursor = CheckBox(this).apply {
            text = "Draw cursor locally (feels instant over VPN)"
            isChecked = prefs.getBoolean("localCursor", true)
        }
        val connect = Button(this).apply {
            text = "Connect"
            setOnClickListener {
                prefs.edit()
                    .putString("host", host.text.toString().trim()).putString("port", port.text.toString())
                    .putString("token", token.text.toString().trim()).putString("scale", scale.text.toString())
                    .putString("quality", quality.text.toString()).putString("fps", fps.text.toString())
                    .putBoolean("localCursor", cursor.isChecked)
                    .apply()
                start(
                    host.text.toString().trim(), port.text.toString().toIntOrNull() ?: 7070, token.text.toString().trim(),
                    StreamPrefs(
                        scale = (scale.text.toString().toIntOrNull() ?: 2).coerceIn(1, 3),
                        fps = (fps.text.toString().toIntOrNull() ?: maxFps).coerceIn(30, 120),
                        quality = (quality.text.toString().toIntOrNull() ?: 100).coerceIn(50, 100) / 100.0,
                        localCursor = cursor.isChecked,
                    )
                )
            }
        }
        setContentView(ScrollView(this).apply {
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(64, 96, 64, 64)
                addView(TextView(this@MainActivity).apply { text = "MacDesk"; textSize = 28f })
                listOf(host, port, token, scale, quality, fps, cursor, connect).forEach(::addView)
            })
        })
    }

    private fun start(host: String, port: Int, token: String, stream: StreamPrefs) {
        lateinit var desk: DeskView
        val c = Client(
            host, port, token, stream,
            onInfo = { json -> runOnUiThread { desk.onInfo(json) } },
            onError = { msg ->
                runOnUiThread {
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    disconnect()
                }
            },
        )
        desk = DeskView(this, c, stream)
        client = c
        c.connect()

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.insetsController?.apply {
            hide(WindowInsets.Type.systemBars())
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        setContentView(desk)
        desk.requestFocus()
    }

    private fun disconnect() {
        client?.close() ?: return
        client = null
        showConnectForm()
    }

    override fun onBackPressed() {
        if (client != null) disconnect() else super.onBackPressed()
    }

    override fun onDestroy() {
        client?.close()
        super.onDestroy()
    }
}
