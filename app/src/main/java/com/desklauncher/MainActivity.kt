package com.desklauncher

import android.app.Activity
import android.app.ActivityOptions
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.LauncherApps
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.AdaptiveIconDrawable
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.util.LruCache
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.math.min

/**
 * The home screen. The desktop is a full-screen WebView (assets/launcher.html). When the user
 * allows "Appear on top", the taskbar, Start menu and calendar move into a second WebView in an
 * overlay window, so they stay above app windows the way a Windows taskbar does.
 */
class MainActivity : Activity() {

    private lateinit var web: WebView
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newFixedThreadPool(3)
    private var statusHidden = true
    private var lastInsets: WindowInsets? = null
    private var navPx = 0
    /** Gesture navigation leaves only a thin strip at the bottom, so the taskbar can sit on it. */
    private val gestureNav get() = navPx < 32 * resources.displayMetrics.density
    /** How high the taskbar sits above the bottom edge: 0 with gestures, above the buttons otherwise. */
    private val barY get() = if (gestureNav) 0 else navPx

    // Taskbar overlay
    private var bar: WebView? = null
    private var barParams: WindowManager.LayoutParams? = null
    private var barDp = 48f
    private var barOpen = false

    // What each app last did, from usage access: package -> (event type, time)
    private val usage = HashMap<String, Pair<Int, Long>>()
    private var usageSince = 0L

    private val icons = object : LruCache<String, ByteArray>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray) = value.size
    }

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            icons.evictAll()
            for (v in Hub.views.values) v.post { v.evaluateJavascript("window.reloadApps&&reloadApps()", null) }
        }
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        } else {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }

        web = makeWeb("desk")
        web.setOnApplyWindowInsetsListener { _, insets ->
            lastInsets = insets
            sendInsets()
            insets
        }
        setContentView(web)
        web.loadUrl("file:///android_asset/launcher.html?mode=desk")

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(packageReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(packageReceiver, filter)
    }

    private fun makeWeb(who: String): WebView {
        val v = WebView(this)
        v.setBackgroundColor(Color.TRANSPARENT)
        v.isVerticalScrollBarEnabled = false
        v.isHorizontalScrollBarEnabled = false
        v.overScrollMode = View.OVER_SCROLL_NEVER
        v.settings.javaScriptEnabled = true
        v.settings.domStorageEnabled = true
        v.settings.textZoom = 100
        v.settings.setSupportZoom(false)
        v.addJavascriptInterface(MainBridge(who), "Android")
        v.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url
                if (url.host != "desk.icons") return null
                val seg = url.pathSegments
                if (seg.size < 2) return null
                val bytes = iconBytes(seg[0], seg[1], url.getQueryParameter("sq") == "1")
                    ?: return WebResourceResponse("image/png", null, 404, "Not found",
                        mapOf<String, String>(), ByteArrayInputStream(ByteArray(0)))
                return WebResourceResponse("image/png", null, ByteArrayInputStream(bytes))
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (who == "desk") sendInsets() else layoutBar()
            }
        }
        Hub.views[who] = v
        return v
    }

    override fun onResume() {
        super.onResume()
        applyStatus()
        for (v in Hub.views.values) v.post { v.evaluateJavascript("window.onResume&&onResume()", null) }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyStatus()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (Intent.ACTION_MAIN == intent.action) {
            js(web, "window.onHome&&onHome()")
            bar?.let { js(it, "window.onHome&&onHome()") }
        }
    }

    @Deprecated("Back is handled by the launcher page")
    override fun onBackPressed() {
        // A home screen never closes itself on Back: the page closes its menus instead.
        js(web, "window.onBack&&onBack()")
    }

    override fun onDestroy() {
        try { unregisterReceiver(packageReceiver) } catch (_: Exception) {}
        removeBar()
        Hub.views.remove("desk")
        web.destroy()
        io.shutdownNow()
        super.onDestroy()
    }

    private fun js(v: WebView, code: String) {
        main.post { v.evaluateJavascript(code, null) }
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    // ---------- system bars ----------

    private fun applyStatus() {
        if (Build.VERSION.SDK_INT >= 30) {
            val c = window.insetsController ?: return
            if (statusHidden) {
                c.hide(WindowInsets.Type.statusBars())
                c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            } else {
                c.show(WindowInsets.Type.statusBars())
            }
        } else {
            if (statusHidden) window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        }
    }

    /** Tells the desktop page how much room the status bar and the gesture bar or keyboard take, in CSS px. */
    @Suppress("DEPRECATION")
    private fun sendInsets() {
        val ins = lastInsets ?: return
        val d = resources.displayMetrics.density
        val top: Int
        val bottom: Int
        if (Build.VERSION.SDK_INT >= 30) {
            top = if (statusHidden) 0 else ins.getInsets(WindowInsets.Type.statusBars()).top
            navPx = ins.getInsets(WindowInsets.Type.navigationBars()).bottom
            val ime = ins.getInsets(WindowInsets.Type.ime()).bottom
            // The desktop runs to the very bottom edge; only the keyboard or 3-button navigation pushes it up.
            bottom = if (ime > 0) ime else barY
        } else {
            top = if (statusHidden) 0 else ins.systemWindowInsetTop
            navPx = ins.systemWindowInsetBottom
            bottom = barY
        }
        js(web, "window.setInsets&&setInsets(${top / d},${bottom / d})")
        layoutBar()
    }

    private fun statusBarPanel(method: String) {
        try {
            val sb = getSystemService("statusbar")
            Class.forName("android.app.StatusBarManager").getMethod(method).invoke(sb)
        } catch (_: Throwable) {
            toast("Swipe down from the top edge to see notifications")
        }
    }

    // ---------- taskbar overlay ----------

    private fun setOverlay(on: Boolean) {
        val active = if (on && Settings.canDrawOverlays(this)) { addBar(); bar != null } else { removeBar(); false }
        js(web, "window.onOverlay&&onOverlay($active)")
    }

    private fun addBar() {
        if (bar != null) return
        try {
            val v = makeWeb("bar")
            v.setOnKeyListener { _, code, e ->
                if (code == KeyEvent.KEYCODE_BACK && e.action == KeyEvent.ACTION_UP) {
                    v.evaluateJavascript("window.onBack&&onBack()", null)
                    true
                } else false
            }
            val p = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                (barDp * resources.displayMetrics.density).toInt(),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT)
            p.gravity = Gravity.BOTTOM or Gravity.START
            p.y = barY
            p.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            if (Build.VERSION.SDK_INT >= 28) {
                p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            windowManager.addView(v, p)
            bar = v
            barParams = p
            v.loadUrl("file:///android_asset/launcher.html?mode=bar")
        } catch (_: Exception) {
            Hub.views.remove("bar")
            bar = null
            toast("Couldn't put the taskbar on top of apps")
        }
    }

    private fun removeBar() {
        val v = bar ?: return
        try { windowManager.removeView(v) } catch (_: Exception) {}
        Hub.views.remove("bar")
        v.destroy()
        bar = null
        barParams = null
        barOpen = false
    }

    /** Collapsed: just the taskbar strip above the gesture bar. Open: the whole screen, for Start and menus. */
    private fun layoutBar() {
        val v = bar ?: return
        val p = barParams ?: return
        val d = resources.displayMetrics.density
        if (barOpen) {
            p.height = WindowManager.LayoutParams.MATCH_PARENT
            p.y = 0
            p.flags = p.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            p.height = (barDp * d).toInt()
            p.y = barY
            p.flags = p.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        try { windowManager.updateViewLayout(v, p) } catch (_: Exception) {}
        v.evaluateJavascript("window.setInsets&&setInsets(0,${if (barOpen) barY / d else 0f})", null)
    }

    // ---------- apps ----------

    private fun appsJson(): String {
        val la = getSystemService(LauncherApps::class.java)
        val arr = JSONArray()
        for (info in la.getActivityList(null, Process.myUserHandle())) {
            val cn = info.componentName
            if (cn.packageName == packageName) continue
            arr.put(JSONObject()
                .put("pkg", cn.packageName)
                .put("cls", cn.className)
                .put("label", info.label.toString()))
        }
        return arr.toString()
    }

    /** Draws an app's icon as a PNG. Square mode draws an adaptive icon's layers without the round mask. */
    private fun iconBytes(pkg: String, cls: String, square: Boolean): ByteArray? {
        val key = "$pkg/$cls/$square"
        icons.get(key)?.let { return it }
        return try {
            val la = getSystemService(LauncherApps::class.java)
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(ComponentName(pkg, cls))
            val info = la.resolveActivity(intent, Process.myUserHandle()) ?: return null
            val drawable = info.getIcon(resources.displayMetrics.densityDpi)
            val size = 192
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            if (square && drawable is AdaptiveIconDrawable) {
                                // Draw slightly more than the standard visible area so Samsung's larger glyphs aren't clipped.
                val pad = size / 6
                drawable.background?.let { it.setBounds(-pad, -pad, size + pad, size + pad); it.draw(canvas) }
                drawable.foreground?.let { it.setBounds(-pad, -pad, size + pad, size + pad); it.draw(canvas) }
            } else {
                drawable.setBounds(0, 0, size, size)
                drawable.draw(canvas)
            }
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            bmp.recycle()
            out.toByteArray().also { icons.put(key, it) }
        } catch (_: Exception) {
            null
        }
    }

    /** Where a pop-up window goes: a share of the screen above the taskbar, stepped so windows don't stack exactly. */
    private fun popupBounds(size: String, slot: Int): Rect {
        val d = resources.displayMetrics.density
        val full = if (Build.VERSION.SDK_INT >= 30) windowManager.currentWindowMetrics.bounds
                   else Rect(0, 0, resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        val w0 = full.width()
        val h0 = full.height() - (barDp * d).toInt() - barY
        val land = w0 > h0
        val z = when (size) {
            "S" -> floatArrayOf(.55f, .36f, .28f, .7f)
            "L" -> floatArrayOf(.9f, .62f, .48f, .95f)
            else -> floatArrayOf(.7f, .46f, .36f, .9f)
        }
        val w = (if (land) w0 * z[2] else w0 * z[0]).toInt()
        val h = (if (land) min(h0 - 20 * d, h0 * z[3]) else h0 * z[1]).toInt()
        val x = min(w0 - w - (8 * d).toInt(), ((12 + slot * 28) * d).toInt())
        val y = min(h0 - h - (8 * d).toInt(), (((if (land) 10 else 60) + slot * 36) * d).toInt())
        return Rect(x, y, x + w, y + h)
    }

    private fun launchApp(pkg: String, cls: String, popup: Boolean, size: String, slot: Int) {
        val cn = ComponentName(pkg, cls)
        val bounds = if (popup) popupBounds(size, slot) else null
        try {
            var opts: Bundle? = null
            if (bounds != null) {
                val o = ActivityOptions.makeBasic()
                o.setLaunchBounds(bounds)
                // Ask for a free-floating window where the system allows it (Samsung pop-up view).
                Hub.windowModeSet = try {
                    ActivityOptions::class.java
                        .getMethod("setLaunchWindowingMode", Int::class.javaPrimitiveType)
                        .invoke(o, 5)
                    true
                } catch (_: Throwable) { false }
                opts = o.toBundle()
            }
            getSystemService(LauncherApps::class.java)
                .startMainActivity(cn, Process.myUserHandle(), bounds, opts)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    .setComponent(cn)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
            } catch (_: Exception) {
                toast("Couldn't open that app")
            }
        }
    }

    /** Apps used in the last 3 hours and whether each is in front now, from usage access. */
    private fun runningJson(): String {
        if (!usageGranted(this)) return "null"
        val now = System.currentTimeMillis()
        val span = 3 * 3600_000L
        synchronized(usage) {
            try {
                val um = getSystemService(UsageStatsManager::class.java)
                val from = if (usageSince == 0L) now - span else usageSince
                val events = um.queryEvents(from, now)
                val e = UsageEvents.Event()
                while (events.hasNextEvent()) {
                    events.getNextEvent(e)
                    val t = e.eventType
                    // 1 = resumed (in front), 2 = paused, 23 = stopped (in the background)
                    if (t == 1 || t == 2 || t == 23) usage[e.packageName] = Pair(t, e.timeStamp)
                }
                usageSince = now
            } catch (_: Exception) {}
            val arr = JSONArray()
            for ((pkg, st) in usage) {
                if (now - st.second > span || pkg == packageName) continue
                arr.put(JSONObject().put("pkg", pkg).put("fg", st.first == 1).put("t", st.second))
            }
            return arr.toString()
        }
    }

    // ---------- what the pages can call ----------

    inner class MainBridge(private val who: String) : BaseBridge(this@MainActivity, who) {
        @JavascriptInterface
        fun loadApps() {
            io.execute {
                val json = appsJson()
                Hub.views[who]?.let { js(it, "window.onApps&&onApps($json)") }
            }
        }

        @JavascriptInterface
        fun launch(pkg: String, cls: String, popup: Boolean, size: String, slot: Int) {
            main.post { launchApp(pkg, cls, popup, size, slot) }
        }

        @JavascriptInterface fun running(): String = runningJson()

        /** Opens the phone's calendar app on a day (milliseconds since 1970, as text). */
        @JavascriptInterface
        fun openCalendar(ms: String) =
            start(Intent(Intent.ACTION_VIEW, Uri.parse("content://com.android.calendar/time/" + ms.toLongOrNull())))

        @JavascriptInterface
        fun openLauncherSettings() = start(Intent(this@MainActivity, SettingsActivity::class.java))

        @JavascriptInterface
        fun wallpaper() = start(Intent.createChooser(Intent(Intent.ACTION_SET_WALLPAPER), "Wallpaper"))

        @JavascriptInterface fun notifications() { main.post { statusBarPanel("expandNotificationsPanel") } }
        @JavascriptInterface fun quickSettings() { main.post { statusBarPanel("expandSettingsPanel") } }

        @JavascriptInterface
        fun setStatusBar(hidden: Boolean) {
            main.post {
                statusHidden = hidden
                applyStatus()
                sendInsets()
            }
        }

        @JavascriptInterface fun setOverlay(on: Boolean) { main.post { this@MainActivity.setOverlay(on) } }

        @JavascriptInterface
        fun barExpand(open: Boolean) {
            main.post {
                if (barOpen != open) {
                    barOpen = open
                    layoutBar()
                }
            }
        }

        @JavascriptInterface
        fun barHeight(dp: Float) {
            main.post {
                if (dp > 0 && dp != barDp) {
                    barDp = dp
                    layoutBar()
                }
            }
        }

        @JavascriptInterface
        fun battery(): String {
            val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val status = i?.getIntExtra(BatteryManager.EXTRA_STATUS, 0) ?: 0
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            return JSONObject()
                .put("pct", if (level >= 0 && scale > 0) level * 100 / scale else -1)
                .put("chg", charging)
                .toString()
        }

        @JavascriptInterface
        fun vibrate() { main.post { (Hub.views[who] ?: web).performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) } }
    }
}
