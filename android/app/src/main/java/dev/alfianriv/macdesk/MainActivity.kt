package dev.alfianriv.macdesk

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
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

        fun field(hint: String, key: String, def: String, type: Int = InputType.TYPE_CLASS_TEXT) = EditText(this).apply {
            this.hint = hint
            inputType = type
            setText(prefs.getString(key, def))
        }
        val host = field("Mac IP / Tailscale name", "host", "")
        val port = field("Port", "port", "7070", InputType.TYPE_CLASS_NUMBER)
        val token = field("Token (printed by agent)", "token", "")
        val scale = field("Scale (2 = Retina)", "scale", "2", InputType.TYPE_CLASS_NUMBER)
        val connect = Button(this).apply {
            text = "Connect"
            setOnClickListener {
                prefs.edit()
                    .putString("host", host.text.toString().trim()).putString("port", port.text.toString())
                    .putString("token", token.text.toString().trim()).putString("scale", scale.text.toString())
                    .apply()
                start(host.text.toString().trim(), port.text.toString().toIntOrNull() ?: 7070,
                    token.text.toString().trim(), (scale.text.toString().toIntOrNull() ?: 2).coerceIn(1, 3))
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(64, 64, 64, 64)
            listOf(host, port, token, scale, connect).forEach(::addView)
        })
    }

    private fun start(host: String, port: Int, token: String, scale: Int) {
        val c = Client(host, port, token, scale) { msg ->
            runOnUiThread {
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                disconnect()
            }
        }
        client = c
        c.connect()

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.insetsController?.apply {
            hide(WindowInsets.Type.systemBars())
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        setContentView(DeskView(this, c, scale).also { it.requestFocus() })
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
