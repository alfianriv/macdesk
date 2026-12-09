package dev.alfianriv.macdesk

import android.content.Context
import android.text.InputType
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewConfiguration
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import org.json.JSONObject
import kotlin.math.hypot

/**
 * Full-screen video + touch-to-mouse.
 *  tap = click (double-tap = double-click), drag = left-drag, long-press = right click,
 *  2-finger drag = scroll, 2-finger tap = right click, 3-finger tap = toggle keyboard.
 */
class DeskView(context: Context, private val client: Client, private val scale: Int) :
    SurfaceView(context), SurfaceHolder.Callback {

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f; private var downY = 0f
    private var lastX = 0f; private var lastY = 0f
    private var moved = false; private var dragging = false; private var longFired = false
    private var maxPointers = 1
    private val longPress = Runnable {
        if (!moved && maxPointers == 1) { longFired = true; click(downX, downY, 1) }
    }

    init {
        holder.addCallback(this)
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun surfaceCreated(holder: SurfaceHolder) {}
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) = client.attach(holder.surface, w, h)
    override fun surfaceDestroyed(holder: SurfaceHolder) = client.detach()

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y
                moved = false; dragging = false; longFired = false; maxPointers = 1
                postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                mouse("mv", e.x, e.y)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                maxPointers = maxOf(maxPointers, e.pointerCount)
                removeCallbacks(longPress)
                if (dragging) { mouse("up", e.x, e.y); dragging = false }
                lastX = centroidX(e); lastY = centroidY(e)
            }
            MotionEvent.ACTION_MOVE -> when {
                e.pointerCount >= 2 -> {
                    val cx = centroidX(e); val cy = centroidY(e)
                    val dx = cx - lastX; val dy = cy - lastY
                    if (hypot(cx - downX, cy - downY) > slop) moved = true
                    lastX = cx; lastY = cy
                    // ponytail: finger-follows-content; flip the sign here if it feels inverted on your Mac
                    client.send(pos("sc", cx, cy).put("dx", (dx / scale).toDouble()).put("dy", (dy / scale).toDouble()))
                }
                maxPointers > 1 || longFired -> {}
                else -> {
                    if (!moved && hypot(e.x - downX, e.y - downY) > slop) {
                        moved = true
                        removeCallbacks(longPress)
                        mouse("dn", downX, downY)
                        dragging = true
                    }
                    if (dragging) mouse("mv", e.x, e.y)
                }
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                when {
                    dragging -> mouse("up", e.x, e.y)
                    moved || longFired -> {}
                    maxPointers == 1 -> click(e.x, e.y, 0)
                    maxPointers == 2 -> click(downX, downY, 1)
                    maxPointers >= 3 -> toggleKeyboard()
                }
                dragging = false
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                if (dragging) mouse("up", e.x, e.y)
                dragging = false
            }
        }
        return true
    }

    private fun click(x: Float, y: Float, button: Int) {
        client.send(pos("dn", x, y).put("b", button))
        client.send(pos("up", x, y).put("b", button))
    }

    private fun mouse(t: String, x: Float, y: Float) = client.send(pos(t, x, y).put("b", 0))

    private fun pos(t: String, x: Float, y: Float) =
        JSONObject().put("t", t).put("x", (x / width).toDouble()).put("y", (y / height).toDouble())

    private fun centroidX(e: MotionEvent) = (0 until e.pointerCount).map { e.getX(it) }.average().toFloat()
    private fun centroidY(e: MotionEvent) = (0 until e.pointerCount).map { e.getY(it) }.average().toFloat()

    // --- keyboard ---------------------------------------------------------------------------

    private var keyboardShown = false

    private fun toggleKeyboard() {
        val imm = context.getSystemService(InputMethodManager::class.java)
        keyboardShown = !keyboardShown
        if (keyboardShown) { requestFocus(); imm.showSoftInput(this, 0) } else imm.hideSoftInputFromWindow(windowToken, 0)
    }

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(out: EditorInfo): InputConnection {
        // Visible-password: keyboards commit characters directly instead of composing words.
        out.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        out.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                if (text == "\n") key("enter") else client.send(JSONObject().put("t", "txt").put("s", text.toString()))
                return true
            }
            override fun deleteSurroundingText(before: Int, after: Int): Boolean {
                repeat(maxOf(before, 1)) { key("back") }
                return true
            }
            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN) onKeyDown(event.keyCode, event)
                return true
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val k = KEYS[keyCode]
        when {
            k != null -> key(k)
            event.unicodeChar != 0 -> client.send(JSONObject().put("t", "txt").put("s", event.unicodeChar.toChar().toString()))
            else -> return super.onKeyDown(keyCode, event)
        }
        return true
    }

    private fun key(k: String) = client.send(JSONObject().put("t", "key").put("k", k))

    companion object {
        private val KEYS = mapOf(
            KeyEvent.KEYCODE_DEL to "back", KeyEvent.KEYCODE_FORWARD_DEL to "del",
            KeyEvent.KEYCODE_ENTER to "enter", KeyEvent.KEYCODE_TAB to "tab", KeyEvent.KEYCODE_ESCAPE to "esc",
            KeyEvent.KEYCODE_DPAD_LEFT to "left", KeyEvent.KEYCODE_DPAD_RIGHT to "right",
            KeyEvent.KEYCODE_DPAD_UP to "up", KeyEvent.KEYCODE_DPAD_DOWN to "down",
        )
    }
}
