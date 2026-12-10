package dev.alfianriv.macdesk

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.SystemClock
import android.util.Base64
import android.util.TypedValue
import android.text.InputType
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Video surface + all input.
 *
 * The SurfaceView buffer is pinned to the screen size (setFixedSize), so local pinch-zoom only
 * resizes/moves the view and never triggers a new hello (= no virtual display rebuild on the Mac).
 *
 * Touch mode:    tap = click, drag = drag, long-press / 2-finger tap = right click
 * Trackpad mode: move = cursor, tap = click, tap-then-drag = drag, double-tap = double click
 * Both:          2-finger drag = scroll, pinch = local zoom, 3-finger tap = toolbar
 */
class DeskView(context: Context, private var client: Client, private val prefs: StreamPrefs) : FrameLayout(context) {

    private val scale = prefs.scale
    private val surface = SurfaceView(context)
    private val cursorView = ImageView(context).apply { visibility = GONE }
    private val stats = TextView(context).apply {
        setTextColor(Color.WHITE)
        setBackgroundColor(Color.argb(150, 0, 0, 0))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setPadding(16, 8, 16, 8)
        visibility = GONE
    }
    private val status = TextView(context).apply {
        setTextColor(Color.WHITE)
        setBackgroundColor(Color.argb(170, 0, 0, 0))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setPadding(32, 16, 32, 16)
        visibility = GONE
    }
    private val toolbar = Toolbar(context, this)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    var trackpad = false
    /** One-shot modifiers armed from the toolbar; cleared after the next key or click. */
    val sticky = linkedSetOf<String>()

    // local zoom viewport
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f

    // trackpad cursor, normalized 0..1
    private var curX = 0.5f
    private var curY = 0.5f

    init {
        addView(surface, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        // cursor: size = Mac points * scale (phone px per point) * zoom
        addView(cursorView, LayoutParams(0, 0))
        addView(stats, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START))
        addView(status, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        addView(toolbar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP))
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {}
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
                // Debounced: dragging a DeX/split-screen window edge would otherwise rebuild the Mac display per frame.
                removeCallbacks(attach)
                postDelayed(attach, RESIZE_SETTLE_MS)
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                removeCallbacks(attach)
                client.detach()
            }
        })
        isFocusable = true
        isFocusableInTouchMode = true
    }

    private val attach = Runnable {
        val holder = surface.holder
        if (holder.surface.isValid && width > 0) client.attach(holder.surface, width, height)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        surface.holder.setFixedSize(w, h)  // rotation => new size => surfaceChanged => new hello
        resetZoom()
    }

    /** Reconnect: swap in a fresh connection and re-send hello for the current surface. */
    fun setClient(c: Client) {
        client = c
        attach.run()
    }

    /** null hides the status banner. */
    fun showStatus(text: String?) {
        status.text = text
        status.visibility = if (text == null) GONE else VISIBLE
    }

    // --- zoom -------------------------------------------------------------------------------

    fun resetZoom() {
        zoom = 1f; panX = 0f; panY = 0f
        applyZoom()
    }

    private fun applyZoom() {
        if (width == 0) return
        panX = panX.coerceIn(width - width * zoom, 0f)
        panY = panY.coerceIn(height - height * zoom, 0f)
        surface.layoutParams = LayoutParams((width * zoom).toInt(), (height * zoom).toInt())
        surface.translationX = panX
        surface.translationY = panY
        placeCursor()
    }

    /** Keep the trackpad cursor on screen while zoomed. */
    private fun followCursor() {
        if (zoom <= 1f) return
        val sx = panX + curX * width * zoom
        val sy = panY + curY * height * zoom
        if (sx < 0) panX -= sx else if (sx > width) panX -= sx - width
        if (sy < 0) panY -= sy else if (sy > height) panY -= sy - height
        applyZoom()
    }

    private fun nx(x: Float) = ((x - panX) / (width * zoom)).coerceIn(0f, 1f)
    private fun ny(y: Float) = ((y - panY) / (height * zoom)).coerceIn(0f, 1f)

    // --- touch ------------------------------------------------------------------------------

    private enum class Multi { NONE, SCROLL, ZOOM }

    private var downX = 0f; private var downY = 0f
    private var lastX = 0f; private var lastY = 0f
    private var moved = false; private var dragging = false; private var longFired = false
    private var maxPointers = 1
    private var multi = Multi.NONE
    private var startSpan = 0f; private var startZoom = 1f
    private var startFocusX = 0f; private var startFocusY = 0f
    private var startPanX = 0f; private var startPanY = 0f
    private var lastTapUp = 0L
    private var dragArmed = false

    private val longPress = Runnable {
        if (!moved && maxPointers == 1) {
            longFired = true
            if (trackpad) clickAtCursor(1) else click(nx(downX), ny(downY), 1)
        }
    }
    private val pendingClick = Runnable { clickAtCursor(0) }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE) return onMouse(e)

        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; lastX = e.x; lastY = e.y
                moved = false; dragging = false; longFired = false; maxPointers = 1; multi = Multi.NONE
                dragArmed = trackpad && e.eventTime - lastTapUp < TAP_GAP && hasPendingClick()
                if (dragArmed) removeCallbacks(pendingClick)
                postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                if (!trackpad) send(pos("mv", nx(e.x), ny(e.y)))
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                maxPointers = maxOf(maxPointers, e.pointerCount)
                removeCallbacks(longPress)
                if (dragging) { send(pos("up", lastNx(), lastNy()).put("b", 0)); dragging = false }
                if (e.pointerCount == 2) {
                    startSpan = span(e); startZoom = zoom
                    startFocusX = cx(e); startFocusY = cy(e); startPanX = panX; startPanY = panY
                    lastX = startFocusX; lastY = startFocusY
                }
            }
            MotionEvent.ACTION_MOVE -> when {
                e.pointerCount >= 2 -> onMultiMove(e)
                maxPointers > 1 || longFired -> {}
                trackpad -> onPadMove(e)
                else -> onTouchMove(e)
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                when {
                    dragging -> send(pos("up", lastNx(), lastNy()).put("b", 0))
                    moved || longFired || multi != Multi.NONE -> {}
                    maxPointers == 2 -> if (trackpad) clickAtCursor(1) else click(nx(downX), ny(downY), 1)
                    maxPointers >= 3 -> toolbar.toggle()
                    trackpad && dragArmed -> { clickAtCursor(0); clickAtCursor(0) }  // double-tap = double click
                    trackpad -> { lastTapUp = e.eventTime; postDelayed(pendingClick, TAP_GAP) }
                    else -> click(nx(e.x), ny(e.y), 0)
                }
                if (dragging) clearSticky()
                dragging = false
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                if (dragging) send(pos("up", lastNx(), lastNy()).put("b", 0))
                dragging = false
            }
        }
        return true
    }

    private fun onTouchMove(e: MotionEvent) {
        if (!moved && hypot(e.x - downX, e.y - downY) > slop) {
            moved = true
            removeCallbacks(longPress)
            send(pos("dn", nx(downX), ny(downY)).put("b", 0))
            dragging = true
        }
        lastX = e.x; lastY = e.y
        if (dragging) send(pos("mv", nx(e.x), ny(e.y)))
    }

    private fun onPadMove(e: MotionEvent) {
        val dx = e.x - lastX
        val dy = e.y - lastY
        lastX = e.x; lastY = e.y
        if (!moved && hypot(e.x - downX, e.y - downY) > slop) {
            moved = true
            removeCallbacks(longPress)
            if (dragArmed) { send(pos("dn", curX, curY).put("b", 0)); dragging = true }
        }
        if (!moved) return
        // ponytail: simple speed-based acceleration; PAD_GAIN is the knob to tune feel
        val gain = PAD_GAIN * (1f + minOf(hypot(dx, dy) / 25f, 2f))
        curX = (curX + dx * gain / (width * zoom)).coerceIn(0f, 1f)
        curY = (curY + dy * gain / (height * zoom)).coerceIn(0f, 1f)
        send(pos("mv", curX, curY))
        followCursor()
    }

    private fun onMultiMove(e: MotionEvent) {
        if (e.pointerCount != 2 || maxPointers > 2) return
        val fx = cx(e); val fy = cy(e)
        if (multi == Multi.NONE) {
            multi = when {
                abs(span(e) - startSpan) > slop * 2 -> Multi.ZOOM
                hypot(fx - startFocusX, fy - startFocusY) > slop -> Multi.SCROLL
                else -> return
            }
        }
        if (multi == Multi.ZOOM) {
            zoom = (startZoom * span(e) / startSpan).coerceIn(1f, MAX_ZOOM)
            // keep the content under the fingers pinned while zooming/panning
            panX = fx - (startFocusX - startPanX) * zoom / startZoom
            panY = fy - (startFocusY - startPanY) * zoom / startZoom
            applyZoom()
        } else {
            // finger-follows-content; flip the sign if it feels inverted on your Mac
            send(pos("sc", nx(fx), ny(fy)).put("dx", ((fx - lastX) / scale).toDouble()).put("dy", ((fy - lastY) / scale).toDouble()))
        }
        lastX = fx; lastY = fy
    }

    // --- physical mouse (Bluetooth / DeX) ---------------------------------------------------

    private fun onMouse(e: MotionEvent): Boolean {
        val mods = mods(e.metaState)
        when (e.actionMasked) {
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> {
                val b = when (e.actionButton) {
                    MotionEvent.BUTTON_PRIMARY -> 0
                    MotionEvent.BUTTON_SECONDARY -> 1
                    else -> return true
                }
                val t = if (e.actionMasked == MotionEvent.ACTION_BUTTON_PRESS) "dn" else "up"
                send(pos(t, nx(e.x), ny(e.y), mods).put("b", b))
                if (t == "up") clearSticky()
            }
            MotionEvent.ACTION_MOVE -> send(pos("mv", nx(e.x), ny(e.y), mods))
        }
        return true  // consuming also stops Android turning right-click into Back
    }

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        if (!e.isFromSource(InputDevice.SOURCE_CLASS_POINTER)) return super.onGenericMotionEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_HOVER_MOVE -> send(pos("mv", nx(e.x), ny(e.y), mods(e.metaState)))
            MotionEvent.ACTION_SCROLL -> send(
                pos("sc", nx(e.x), ny(e.y), mods(e.metaState))
                    .put("dx", (-e.getAxisValue(MotionEvent.AXIS_HSCROLL) * WHEEL_STEP).toDouble())
                    .put("dy", (e.getAxisValue(MotionEvent.AXIS_VSCROLL) * WHEEL_STEP).toDouble())
            )
            else -> return super.onGenericMotionEvent(e)
        }
        return true
    }

    /** Only the Mac's cursor should be visible. */
    override fun onResolvePointerIcon(event: MotionEvent, pointerIndex: Int): PointerIcon =
        PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL)

    // --- keyboard (soft + physical) ---------------------------------------------------------

    fun toggleKeyboard() {
        val imm = context.getSystemService(InputMethodManager::class.java)
        requestFocus()  // keep focus either way: physical keyboards deliver keys to the focused view
        if (rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true) imm.hideSoftInputFromWindow(windowToken, 0)
        else imm.showSoftInput(this, 0)
    }

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(out: EditorInfo): InputConnection {
        // Visible-password: keyboards commit characters directly instead of composing words.
        out.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        out.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                when {
                    text == "\n" -> press("enter")
                    sticky.isEmpty() -> send(JSONObject().put("t", "txt").put("s", text.toString()))
                    else -> {
                        // shortcut from the soft keyboard, e.g. ⌘ armed + "c"
                        for (ch in text) {
                            val extra = if (ch.isUpperCase()) listOf("shift") else emptyList()
                            send(JSONObject().put("t", "key").put("c", ch.lowercase()).put("m", JSONArray(sticky + extra)))
                        }
                        clearSticky()
                    }
                }
                return true
            }
            override fun deleteSurroundingText(before: Int, after: Int): Boolean {
                repeat(maxOf(before, 1)) { press("back") }
                return true
            }
            override fun sendKeyEvent(event: KeyEvent): Boolean = dispatchKeyEvent(event)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent) = onKey(keyCode, event, true) || super.onKeyDown(keyCode, event)
    override fun onKeyUp(keyCode: Int, event: KeyEvent) = onKey(keyCode, event, false) || super.onKeyUp(keyCode, event)

    private fun onKey(keyCode: Int, e: KeyEvent, down: Boolean): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) return false  // Back = disconnect (handled by the activity)
        val msg = JSONObject().put("t", "key").put("d", down).put("m", JSONArray(mods(e.metaState) + sticky))
        val name = KEY_NAMES[keyCode]
        val char = keyChar(keyCode)
        when {
            name != null -> msg.put("k", name)
            char != null -> msg.put("c", char)
            down && e.unicodeChar != 0 -> { send(JSONObject().put("t", "txt").put("s", e.unicodeChar.toChar().toString())); return true }
            else -> return false
        }
        send(msg)
        if (!down && name !in MODIFIER_NAMES) clearSticky()
        return true
    }

    // --- actions used by the toolbar --------------------------------------------------------

    /** Full key press (modifiers wrapped around it on the Mac side). */
    fun press(k: String, vararg extra: String) {
        send(JSONObject().put("t", "key").put("k", k).put("m", JSONArray(sticky + extra)))
        clearSticky()
    }

    fun toggleSticky(mod: String) {
        if (!sticky.remove(mod)) sticky.add(mod)
        toolbar.refresh()
    }

    private fun clearSticky() {
        if (sticky.isEmpty()) return
        sticky.clear()
        toolbar.refresh()
    }

    // --- local cursor + stats (agent info) ---------------------------------------------------

    private var lastLocalMove = 0L
    private var cursorHidden = false
    private var hotX = 0f; private var hotY = 0f
    private var cursorW = 0f; private var cursorH = 0f

    /** Agent JSON (UI thread): cursor position/shape and once-a-second stats. */
    fun onInfo(json: JSONObject) {
        if (json.has("cx")) {
            val x = json.getDouble("cx").toFloat()
            if (x < 0) { cursorHidden = true; placeCursor(); return }
            // Mac-side moves (apps, other inputs) sync back unless the user is driving right now.
            if (SystemClock.uptimeMillis() - lastLocalMove > LOCAL_WINS_MS) {
                curX = x; curY = json.getDouble("cy").toFloat()
                cursorHidden = false
                placeCursor()
            }
        }
        if (json.has("cur")) {
            val png = Base64.decode(json.getString("cur"), Base64.DEFAULT)
            cursorView.setImageBitmap(BitmapFactory.decodeByteArray(png, 0, png.size))
            hotX = json.getDouble("hx").toFloat(); hotY = json.getDouble("hy").toFloat()
            cursorW = json.getDouble("cw").toFloat(); cursorH = json.getDouble("ch").toFloat()
            placeCursor()
        }
        if (json.has("rtt")) {
            stats.text = "${json.optString("codec")}  ${client.takeDecodedFrames()} fps (enc ${json.getInt("efps")})  " +
                "${json.getInt("rtt")} ms  ${json.getInt("kbps") / 1000.0} Mbps"
        }
    }

    fun toggleStats() {
        stats.visibility = if (stats.visibility == VISIBLE) GONE else VISIBLE
    }

    private fun placeCursor() {
        if (!prefs.localCursor || cursorW == 0f || cursorHidden || width == 0) {
            cursorView.visibility = GONE
            return
        }
        val k = scale * zoom  // phone px per Mac point
        val lp = cursorView.layoutParams
        val w = (cursorW * k).toInt(); val h = (cursorH * k).toInt()
        if (lp.width != w || lp.height != h) { lp.width = w; lp.height = h; cursorView.layoutParams = lp }
        cursorView.translationX = panX + curX * width * zoom - hotX * k
        cursorView.translationY = panY + curY * height * zoom - hotY * k
        cursorView.visibility = VISIBLE
    }

    // --- helpers ----------------------------------------------------------------------------

    private fun click(x: Float, y: Float, button: Int) {
        send(pos("dn", x, y).put("b", button))
        send(pos("up", x, y).put("b", button))
        clearSticky()
    }

    private fun clickAtCursor(button: Int) = click(curX, curY, button)

    private fun hasPendingClick() = handler?.hasCallbacks(pendingClick) == true

    private fun lastNx() = if (trackpad) curX else nx(lastX)
    private fun lastNy() = if (trackpad) curY else ny(lastY)

    private fun pos(t: String, x: Float, y: Float, mods: List<String> = emptyList()) =
        JSONObject().put("t", t).put("x", x.toDouble()).put("y", y.toDouble()).put("m", JSONArray(mods + sticky))

    private fun send(msg: JSONObject) {
        if (msg.optString("t") in POINTER_MSGS) {
            curX = msg.getDouble("x").toFloat(); curY = msg.getDouble("y").toFloat()
            lastLocalMove = SystemClock.uptimeMillis()
            cursorHidden = false
            placeCursor()
        }
        client.send(msg)
    }

    private fun span(e: MotionEvent) = hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))
    private fun cx(e: MotionEvent) = (0 until e.pointerCount).map { e.getX(it) }.average().toFloat()
    private fun cy(e: MotionEvent) = (0 until e.pointerCount).map { e.getY(it) }.average().toFloat()

    companion object {
        private const val TAP_GAP = 250L
        private const val RESIZE_SETTLE_MS = 300L
        private const val LOCAL_WINS_MS = 300L  // after local input, ignore the Mac's (older) cursor position
        private val POINTER_MSGS = setOf("mv", "dn", "up", "sc")
        private const val MAX_ZOOM = 4f
        private const val PAD_GAIN = 1.2f
        private const val WHEEL_STEP = 40f

        private fun mods(meta: Int) = buildList {
            if (meta and KeyEvent.META_META_ON != 0) add("cmd")
            if (meta and KeyEvent.META_ALT_ON != 0) add("opt")
            if (meta and KeyEvent.META_CTRL_ON != 0) add("ctrl")
            if (meta and KeyEvent.META_SHIFT_ON != 0) add("shift")
        }

        private val MODIFIER_NAMES = setOf("cmd", "opt", "ctrl", "shift", "caps")

        private val KEY_NAMES: Map<Int, String> = buildMap {
            put(KeyEvent.KEYCODE_ENTER, "enter"); put(KeyEvent.KEYCODE_NUMPAD_ENTER, "enter")
            put(KeyEvent.KEYCODE_TAB, "tab"); put(KeyEvent.KEYCODE_DEL, "back"); put(KeyEvent.KEYCODE_FORWARD_DEL, "del")
            put(KeyEvent.KEYCODE_ESCAPE, "esc"); put(KeyEvent.KEYCODE_CAPS_LOCK, "caps")
            put(KeyEvent.KEYCODE_DPAD_LEFT, "left"); put(KeyEvent.KEYCODE_DPAD_RIGHT, "right")
            put(KeyEvent.KEYCODE_DPAD_UP, "up"); put(KeyEvent.KEYCODE_DPAD_DOWN, "down")
            put(KeyEvent.KEYCODE_MOVE_HOME, "home"); put(KeyEvent.KEYCODE_MOVE_END, "end")
            put(KeyEvent.KEYCODE_PAGE_UP, "pgup"); put(KeyEvent.KEYCODE_PAGE_DOWN, "pgdn")
            put(KeyEvent.KEYCODE_META_LEFT, "cmd"); put(KeyEvent.KEYCODE_META_RIGHT, "cmd")
            put(KeyEvent.KEYCODE_ALT_LEFT, "opt"); put(KeyEvent.KEYCODE_ALT_RIGHT, "opt")
            put(KeyEvent.KEYCODE_CTRL_LEFT, "ctrl"); put(KeyEvent.KEYCODE_CTRL_RIGHT, "ctrl")
            put(KeyEvent.KEYCODE_SHIFT_LEFT, "shift"); put(KeyEvent.KEYCODE_SHIFT_RIGHT, "shift")
            for (i in 0 until 12) put(KeyEvent.KEYCODE_F1 + i, "f${i + 1}")
        }

        private val PUNCT = mapOf(
            KeyEvent.KEYCODE_SPACE to " ", KeyEvent.KEYCODE_COMMA to ",", KeyEvent.KEYCODE_PERIOD to ".",
            KeyEvent.KEYCODE_MINUS to "-", KeyEvent.KEYCODE_EQUALS to "=", KeyEvent.KEYCODE_LEFT_BRACKET to "[",
            KeyEvent.KEYCODE_RIGHT_BRACKET to "]", KeyEvent.KEYCODE_BACKSLASH to "\\", KeyEvent.KEYCODE_SEMICOLON to ";",
            KeyEvent.KEYCODE_APOSTROPHE to "'", KeyEvent.KEYCODE_SLASH to "/", KeyEvent.KEYCODE_GRAVE to "`",
        )

        /** Physical key -> base (unshifted) US character; shift travels as a modifier. */
        private fun keyChar(code: Int): String? = when (code) {
            in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> ('a' + (code - KeyEvent.KEYCODE_A)).toString()
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> ('0' + (code - KeyEvent.KEYCODE_0)).toString()
            else -> PUNCT[code]
        }
    }
}
