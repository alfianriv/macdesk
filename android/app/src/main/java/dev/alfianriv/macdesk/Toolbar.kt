package dev.alfianriv.macdesk

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView

/** Overlay bar at the top (the soft keyboard would cover a bottom bar). 3-finger tap toggles it. */
class Toolbar(context: Context, private val desk: DeskView) : HorizontalScrollView(context) {

    private val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private val modButtons = mutableMapOf<String, TextView>()
    private lateinit var modeButton: TextView

    init {
        setBackgroundColor(Color.argb(170, 0, 0, 0))
        isHorizontalScrollBarEnabled = false
        isFocusable = false
        addView(row)

        modeButton = button("Touch") {
            desk.trackpad = !desk.trackpad
            modeButton.text = if (desk.trackpad) "Pad" else "Touch"
        }
        button("⌨") { desk.toggleKeyboard() }
        for ((label, mod) in listOf("⌘" to "cmd", "⌥" to "opt", "⌃" to "ctrl", "⇧" to "shift")) {
            modButtons[mod] = button(label) { desk.toggleSticky(mod) }
        }
        for ((label, key) in listOf("esc" to "esc", "tab" to "tab", "←" to "left", "↑" to "up", "↓" to "down", "→" to "right")) {
            button(label) { desk.press(key) }
        }
        button("⌘Tab") { desk.press("tab", "cmd") }
        button("Mission") { desk.press("up", "ctrl") }
        button("Spotlight") { desk.press("space", "cmd") }
        button("1:1") { desk.resetZoom() }
        button("📊") { desk.toggleStats() }
        button("✕") { toggle() }

        // stay clear of the camera cutout / rounded corners
        setOnApplyWindowInsetsListener { v, insets ->
            val c = insets.getInsets(WindowInsets.Type.displayCutout())
            v.setPadding(c.left, c.top, c.right, 0)
            insets
        }
    }

    fun toggle() {
        visibility = if (visibility == View.VISIBLE) View.GONE else View.VISIBLE
    }

    fun refresh() {
        for ((mod, b) in modButtons) b.background = chip(mod in desk.sticky)
    }

    private fun button(label: String, onClick: () -> Unit) = TextView(context).apply {
        text = label
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        gravity = Gravity.CENTER
        minWidth = dp(44)
        setPadding(dp(10), dp(8), dp(10), dp(8))
        background = chip(false)
        isFocusable = false  // keep keyboard focus on the desk view
        setOnClickListener { onClick() }
        row.addView(this, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { setMargins(dp(3), dp(4), dp(3), dp(4)) })
    }

    private fun chip(active: Boolean) = GradientDrawable().apply {
        cornerRadius = dp(8).toFloat()
        setColor(if (active) Color.rgb(10, 132, 255) else Color.argb(90, 255, 255, 255))
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
