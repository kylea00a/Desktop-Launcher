package com.desklauncher

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

/**
 * Experiment: draws a Windows-style title bar (minimize, maximize, close) above each pop-up app
 * window. Android doesn't let one app control another app's window, so each button reveals
 * Samsung's own pop-up controls (by tapping the window's handle) and presses the matching one,
 * and dragging the bar drags Samsung's handle along with your finger. While it injects these
 * touches, the bar lets touches pass through so they reach Samsung's frame and not the bar.
 * Each attempt is written to a short report that Launcher settings can show and copy.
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
        var busy = false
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

    /** Samsung draws its frame (with the handle) just above what Android reports as the window's top. */
    private fun frameH() = dp(14f)
    private fun barH() = dp(34f)
    private fun handle(bar: Bar) = PointF(bar.bounds.centerX().toFloat(), (bar.bounds.top - dp(6f)).toFloat())

    private fun screen(): Rect =
        if (Build.VERSION.SDK_INT >= 30) wm.currentWindowMetrics.bounds
        else Rect(0, 0, resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)

    /** Finds the floating app windows on screen and keeps one bar above each. */
    private fun refresh() {
        if (!::wm.isInitialized) return
        val scr = screen()
        val seen = HashSet<Int>()
        val list = try { windows } catch (_: Exception) { emptyList<AccessibilityWindowInfo>() }
        for (w in list) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val b = Rect()
            w.getBoundsInScreen(b)
            if (b.width() >= scr.width() * 0.97f || b.height() < dp(120f)) continue
            val pkg = w.root?.packageName?.toString() ?: continue
            if (pkg == packageName) continue
            seen.add(w.id)
            val bar = bars[w.id] ?: makeBar().also { bars[w.id] = it }
            bar.pkg = pkg
            if (!bar.busy) {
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

    private fun place(bar: Bar) {
        val p = bar.params
        p.width = bar.bounds.width()
        p.height = barH()
        p.x = bar.bounds.left
        // Sit above Samsung's frame so its handle stays uncovered.
        p.y = maxOf(0, bar.bounds.top - frameH() - barH())
        update(bar)
    }

    private fun update(bar: Bar) {
        try {
            if (bar.view.parent == null) wm.addView(bar.view, bar.params) else wm.updateViewLayout(bar.view, bar.params)
        } catch (_: Exception) {}
    }

    /** While injecting touches, let them pass through the bar to Samsung's frame underneath. */
    private fun passThrough(bar: Bar, on: Boolean) {
        val f = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        bar.params.flags = if (on) bar.params.flags or f else bar.params.flags and f.inv()
        update(bar)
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
            dp(200f), barH(),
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

        // Drag the title to move the window live; double-tap it to maximize.
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var lastTap = 0L
        var dragging = false
        title.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    startX = bar.params.x; startY = bar.params.y
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!dragging && (abs(dx) > dp(8f) || abs(dy) > dp(8f))) {
                        dragging = true
                        startDrag(bar)
                    }
                    if (dragging) {
                        bar.params.x = startX + dx.toInt()
                        bar.params.y = startY + dy.toInt()
                        update(bar)
                        dragTo(dx, dy)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        endDrag()
                    } else {
                        val now = System.currentTimeMillis()
                        if (now - lastTap < 350) act(bar, "max")
                        lastTap = now
                    }
                }
            }
            true
        }
        return bar
    }

    // ---------- live drag: one continued injected stroke on Samsung's handle ----------

    private var dragBar: Bar? = null
    private var stroke: GestureDescription.StrokeDescription? = null
    private var strokeBusy = false
    private var strokeAt = PointF()
    private var origin = PointF()
    private var want: PointF? = null
    private var ending = false

    private fun startDrag(bar: Bar) {
        dragBar = bar
        bar.busy = true
        passThrough(bar, true)
        origin = handle(bar)
        strokeAt = PointF(origin.x, origin.y)
        want = null
        ending = false
        val hold = Path().apply { moveTo(origin.x, origin.y); lineTo(origin.x + 1, origin.y) }
        val s = GestureDescription.StrokeDescription(hold, 0, 250, true)
        strokeAt = PointF(origin.x + 1, origin.y)
        sendStroke(s)
    }

    private fun dragTo(dx: Float, dy: Float) {
        if (dragBar == null) return
        want = PointF(origin.x + dx, origin.y + dy)
        pump()
    }

    private fun endDrag() {
        if (dragBar == null) return
        ending = true
        pump()
    }

    private fun sendStroke(s: GestureDescription.StrokeDescription) {
        stroke = s
        strokeBusy = true
        val ok = dispatchGesture(GestureDescription.Builder().addStroke(s).build(), object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) { strokeBusy = false; pump() }
            override fun onCancelled(gestureDescription: GestureDescription) { strokeBusy = false; finishDrag() }
        }, null)
        if (!ok) { strokeBusy = false; finishDrag() }
    }

    private fun pump() {
        val prev = stroke ?: return
        if (strokeBusy || dragBar == null) return
        if (!prev.willContinue()) { finishDrag(); return }
        val target = want ?: if (ending) PointF(strokeAt.x, strokeAt.y) else return
        want = null
        val to = if (target.x == strokeAt.x && target.y == strokeAt.y) PointF(target.x + 1, target.y) else target
        val path = Path().apply { moveTo(strokeAt.x, strokeAt.y); lineTo(to.x, to.y) }
        val last = ending && want == null
        val next = prev.continueStroke(path, 0, 24, !last)
        strokeAt = to
        sendStroke(next)
    }

    private fun finishDrag() {
        val bar = dragBar ?: return
        dragBar = null
        stroke = null
        main.postDelayed({
            passThrough(bar, false)
            bar.busy = false
            refresh()
        }, 200)
    }

    // ---------- pressing Samsung's pop-up controls ----------

    private val words = mapOf(
        "min" to listOf("minimi", "minimise", "minimize", "minimal"),
        "max" to listOf("maximi", "full screen", "fullscreen", "full-screen", "expand", "maximise", "maximize"),
        "close" to listOf("close", "exit", "dismiss"),
    )

    private fun act(bar: Bar, kind: String) {
        if (bar.busy) return
        bar.busy = true
        passThrough(bar, true)
        val report = StringBuilder()
        report.append("Window ").append(bar.pkg).append(" bounds ").append(bar.bounds.toShortString())
            .append(" button ").append(kind).append('\n')
        if (clickControl(bar, kind, report)) { done(bar, report, true); return }
        // Samsung hides its buttons behind the handle on the frame: tap it, then look again.
        val h = handle(bar)
        report.append("tapped handle at ").append(h.x.toInt()).append(',').append(h.y.toInt()).append('\n')
        tap(h.x, h.y)
        main.postDelayed({
            val ok = clickControl(bar, kind, report)
            if (!ok) {
                dumpNear(bar, report)
                val name = when (kind) { "min" -> "minimize"; "max" -> "maximize"; else -> "close" }
                Toast.makeText(this, "Couldn't find Samsung's $name button. Launcher settings has a report to send me.", Toast.LENGTH_LONG).show()
            }
            done(bar, report, ok)
        }, 650)
    }

    private fun done(bar: Bar, report: StringBuilder, ok: Boolean) {
        report.append(if (ok) "result: pressed\n" else "result: not found\n")
        saveReport(report.toString())
        main.postDelayed({
            passThrough(bar, false)
            bar.busy = false
            refresh()
        }, 300)
    }

    private fun saveReport(text: String) {
        try {
            getSharedPreferences("bars", MODE_PRIVATE).edit().putString("report", text.take(6000)).apply()
        } catch (_: Exception) {}
    }

    private fun clickControl(bar: Bar, kind: String, report: StringBuilder): Boolean {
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
            b.centerY() in (top - dp(140f))..(top + dp(60f)) &&
                b.centerX() in (bar.bounds.left - dp(40f))..(bar.bounds.right + dp(40f))
        }
        report.append("matches for ").append(kind).append(": ").append(found.size)
            .append(", near the top: ").append(near.size).append('\n')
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
        report.append("pressing: ").append(describe(pick)).append('\n')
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

    /** Lists what is near the window's top edge, so a failed press can be fixed from the report. */
    private fun dumpNear(bar: Bar, report: StringBuilder) {
        val list = try { windows } catch (_: Exception) { emptyList<AccessibilityWindowInfo>() }
        report.append("windows:\n")
        for (w in list) {
            val b = Rect()
            w.getBoundsInScreen(b)
            report.append(" type ").append(w.type).append(" layer ").append(w.layer).append(' ')
                .append(b.toShortString()).append(' ').append(w.root?.packageName ?: "").append('\n')
        }
        report.append("nodes near the top:\n")
        var count = 0
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (depth > 30 || count > 60) return
            val b = Rect()
            n.getBoundsInScreen(b)
            val near = b.centerY() in (bar.bounds.top - dp(140f))..(bar.bounds.top + dp(60f)) &&
                b.centerX() in (bar.bounds.left - dp(40f))..(bar.bounds.right + dp(40f))
            if (near && (n.isClickable || n.contentDescription != null || n.text != null || n.viewIdResourceName != null)) {
                report.append(' ').append(describe(n)).append('\n')
                count++
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }
        for (w in list) w.root?.let { walk(it, 0) }
    }

    private fun describe(n: AccessibilityNodeInfo): String {
        val b = Rect()
        n.getBoundsInScreen(b)
        return listOf(
            n.packageName ?: "", n.className ?: "", n.viewIdResourceName ?: "",
            "desc=" + (n.contentDescription ?: ""), "text=" + (n.text ?: "").toString().take(30),
            if (n.isClickable) "clickable" else "", b.toShortString(),
        ).joinToString(" | ")
    }

    private fun tap(x: Float, y: Float) {
        val p = Path().apply { moveTo(x, y); lineTo(x + 1, y) }
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 60)).build()
        dispatchGesture(g, null, null)
    }
}
