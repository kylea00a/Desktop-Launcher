package com.desklauncher

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

/**
 * Experiment: draws a Windows-style title bar (minimize, maximize, close) on top of each
 * pop-up app window. Android doesn't let one app control another app's window, so each button
 * looks for Samsung's own pop-up control with the same meaning and presses it, and dragging the
 * bar drags Samsung's handle. If Samsung changes its pop-up frame, this can stop working.
 */
class WindowBarService : AccessibilityService() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private val bars = HashMap<Int, Bar>()
    private var pending = false

    private inner class Bar(
        val view: LinearLayout,
        val title: TextView,
        val params: WindowManager.LayoutParams,
    ) {
        var pkg = ""
        val bounds = Rect()
        var dragging = false
    }

    override fun onServiceConnected() {
        wm = getSystemService(WindowManager::class.java)
        refresh()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (pending) return
        pending = true
        main.postDelayed({
            pending = false
            refresh()
        }, 120)
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        for (b in bars.values) remove(b)
        bars.clear()
        super.onDestroy()
    }

    private fun dp(v: Float) = (v * resources.displayMetrics.density).toInt()

    private fun screen(): Rect =
        if (Build.VERSION.SDK_INT >= 30) wm.currentWindowMetrics.bounds
        else Rect(0, 0, resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)

    /** Finds the floating app windows on screen and keeps one bar on top of each. */
    private fun refresh() {
        if (!::wm.isInitialized) return
        val scr = screen()
        val seen = HashSet<Int>()
        val list = try { windows } catch (_: Exception) { emptyList<AccessibilityWindowInfo>() }
        for (w in list) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val b = Rect()
            w.getBoundsInScreen(b)
            // Only windows that float: narrower than the screen and not tiny.
            if (b.width() >= scr.width() * 0.97f || b.height() < dp(120f)) continue
            val pkg = w.root?.packageName?.toString() ?: continue
            if (pkg == packageName) continue
            seen.add(w.id)
            val bar = bars[w.id] ?: makeBar().also { bars[w.id] = it }
            bar.pkg = pkg
            if (!bar.dragging) {
                bar.bounds.set(b)
                bar.title.text = label(pkg)
                place(bar)
            }
        }
        for (id in bars.keys.toList()) {
            if (id !in seen) bars.remove(id)?.let { remove(it) }
        }
    }

    private fun label(pkg: String): String = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) { pkg }

    private fun barHeight() = dp(36f)

    private fun place(bar: Bar) {
        val p = bar.params
        p.width = bar.bounds.width()
        p.height = barHeight()
        p.x = bar.bounds.left
        // Sit just above the window; if there is no room, overlap its top edge.
        p.y = if (bar.bounds.top - barHeight() >= 0) bar.bounds.top - barHeight() else bar.bounds.top
        try {
            if (bar.view.parent == null) wm.addView(bar.view, p) else wm.updateViewLayout(bar.view, p)
        } catch (_: Exception) {}
    }

    private fun remove(bar: Bar) {
        try { wm.removeView(bar.view) } catch (_: Exception) {}
    }

    private fun makeBar(): Bar {
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val bg = if (night) Color.parseColor("#F0202020") else Color.parseColor("#F0F3F3F3")
        val fg = if (night) Color.WHITE else Color.parseColor("#1A1A1A")

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        val r = dp(8f).toFloat()
        row.background = GradientDrawable().apply {
            setColor(bg)
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }

        val title = TextView(this)
        title.setTextColor(fg)
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        title.maxLines = 1
        title.ellipsize = TextUtils.TruncateAt.END
        title.setPadding(dp(12f), 0, dp(8f), 0)
        title.gravity = Gravity.CENTER_VERTICAL
        row.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))

        val params = WindowManager.LayoutParams(
            dp(200f), barHeight(),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT)
        params.gravity = Gravity.TOP or Gravity.START
        val bar = Bar(row, title, params)

        fun button(glyph: String, desc: String, closeStyle: Boolean, onTap: () -> Unit) {
            val b = TextView(this)
            b.text = glyph
            b.contentDescription = desc
            b.setTextColor(fg)
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            b.gravity = Gravity.CENTER
            b.setOnTouchListener { v, e ->
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> v.setBackgroundColor(if (closeStyle) Color.parseColor("#C42B1C") else Color.parseColor("#33888888"))
                    MotionEvent.ACTION_UP -> { v.setBackgroundColor(Color.TRANSPARENT); onTap() }
                    MotionEvent.ACTION_CANCEL -> v.setBackgroundColor(Color.TRANSPARENT)
                }
                true
            }
            row.addView(b, LinearLayout.LayoutParams(dp(46f), LinearLayout.LayoutParams.MATCH_PARENT))
        }
        button("\u2014", "Minimize", false) { act(bar, "min") }
        button("\u2610", "Maximize", false) { act(bar, "max") }
        button("\u2715", "Close", true) { act(bar, "close") }

        // Drag the title to move the window; double-tap it to maximize.
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var lastTap = 0L
        title.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    startX = params.x; startY = params.y
                    bar.dragging = true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = startX + (e.rawX - downX).toInt()
                    params.y = startY + (e.rawY - downY).toInt()
                    try { wm.updateViewLayout(row, params) } catch (_: Exception) {}
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (abs(dx) < dp(8f) && abs(dy) < dp(8f)) {
                        bar.dragging = false
                        val now = System.currentTimeMillis()
                        if (now - lastTap < 350) act(bar, "max")
                        lastTap = now
                    } else {
                        moveWindow(bar, dx, dy)
                    }
                }
            }
            true
        }
        return bar
    }

    // ---------- acting on Samsung's pop-up frame ----------

    private val words = mapOf(
        "min" to listOf("minimi", "minimise", "minimize", "minimal"),
        "max" to listOf("maximi", "full screen", "fullscreen", "full-screen", "expand", "maximise", "maximize"),
        "close" to listOf("close", "exit", "dismiss"),
    )

    private fun act(bar: Bar, kind: String) {
        if (clickControl(bar, kind)) return
        // Samsung hides the buttons behind the handle at the top of the window: tap it, then look again.
        tap(bar.bounds.centerX().toFloat(), (bar.bounds.top + dp(10f)).toFloat())
        main.postDelayed({
            if (!clickControl(bar, kind)) {
                val name = when (kind) { "min" -> "minimize"; "max" -> "maximize"; else -> "close" }
                Toast.makeText(this, "Couldn't find Samsung's $name button for this window", Toast.LENGTH_SHORT).show()
            }
        }, 500)
    }

    private fun clickControl(bar: Bar, kind: String): Boolean {
        val keys = words[kind] ?: return false
        val found = ArrayList<AccessibilityNodeInfo>()
        val list = try { windows } catch (_: Exception) { emptyList<AccessibilityWindowInfo>() }
        for (w in list) {
            val root = w.root ?: continue
            collect(root, keys, found, 0)
        }
        val top = bar.bounds.top
        val near = found.filter {
            val b = Rect()
            it.getBoundsInScreen(b)
            b.centerY() in (top - dp(90f))..(top + dp(90f)) &&
                b.centerX() in (bar.bounds.left - dp(24f))..(bar.bounds.right + dp(24f))
        }
        // Prefer controls that look like the window frame's own, not the app's.
        val frameWords = listOf("caption", "decor", "multiwindow", "freeform", "popup", "pop_up", "header")
        val pick = near.sortedBy { n ->
            val id = (n.viewIdResourceName ?: "").lowercase()
            val pkg = (n.packageName ?: "").toString()
            when {
                frameWords.any { id.contains(it) } -> 0
                pkg == "android" || pkg.startsWith("com.android.systemui") || pkg.startsWith("com.samsung") -> 1
                else -> 2
            }
        }.firstOrNull() ?: return false
        var node: AccessibilityNodeInfo? = pick
        while (node != null && !node.isClickable) node = node.parent
        return (node ?: pick).performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun collect(n: AccessibilityNodeInfo, keys: List<String>, out: MutableList<AccessibilityNodeInfo>, depth: Int) {
        if (depth > 30 || out.size > 40) return
        val s = ((n.contentDescription ?: "").toString() + " " + (n.text ?: "").toString() + " " +
            (n.viewIdResourceName ?: "")).lowercase()
        if (keys.any { s.contains(it) }) out.add(n)
        for (i in 0 until n.childCount) n.getChild(i)?.let { collect(it, keys, out, depth + 1) }
    }

    private fun tap(x: Float, y: Float) {
        val p = Path().apply { moveTo(x, y); lineTo(x + 1, y) }
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 60)).build()
        dispatchGesture(g, null, null)
    }

    /** Drags Samsung's handle by the same amount the user dragged our bar: hold it first, then move. */
    private fun moveWindow(bar: Bar, dx: Float, dy: Float) {
        val x = bar.bounds.centerX().toFloat()
        val y = (bar.bounds.top + dp(10f)).toFloat()
        val hold = Path().apply { moveTo(x, y); lineTo(x + 1, y) }
        val first = GestureDescription.StrokeDescription(hold, 0, 350, true)
        val move = Path().apply { moveTo(x + 1, y); lineTo(x + dx, y + dy) }
        val done = Runnable {
            main.postDelayed({
                bar.dragging = false
                refresh()
            }, 250)
        }
        val finish = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) { done.run() }
            override fun onCancelled(gestureDescription: GestureDescription) { done.run() }
        }
        dispatchGesture(GestureDescription.Builder().addStroke(first).build(), object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) {
                dispatchGesture(GestureDescription.Builder().addStroke(first.continueStroke(move, 0, 400, false)).build(), finish, null)
            }
            override fun onCancelled(gestureDescription: GestureDescription) { done.run() }
        }, null)
    }
}
