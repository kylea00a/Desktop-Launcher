package com.desklauncher

import android.app.Activity
import android.app.ActivityOptions
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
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
import android.view.HapticFeedbackConstants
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

/**
 * The launcher is one full-screen WebView that draws the desktop, taskbar and Start menu
 * (assets/launcher.html). This activity gives that page what a web page can't do itself:
 * the list of installed apps, their icons, launching apps (full screen or in a pop-up window),
 * opening system screens, and hiding the status bar.
 */
class MainActivity : Activity() {

    private lateinit var web: WebView
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newFixedThreadPool(3)
    private var statusHidden = true
    private var lastInsets: WindowInsets? = null
    /** Whether the system took our request for a free-floating window on the last pop-up launch. */
    private var windowModeSet: Boolean? = null

    private val icons = object : LruCache<String, ByteArray>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray) = value.size
    }

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            icons.evictAll()
            js("window.reloadApps&&reloadApps()")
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

        web = WebView(this)
        web.setBackgroundColor(Color.TRANSPARENT)
        web.isVerticalScrollBarEnabled = false
        web.isHorizontalScrollBarEnabled = false
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.textZoom = 100
        web.settings.setSupportZoom(false)
        web.addJavascriptInterface(Bridge(), "Android")
        web.webViewClient = object : WebViewClient() {
            // The launcher page never navigates anywhere else.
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
                sendInsets()
            }
        }
        web.setOnApplyWindowInsetsListener { _, insets ->
            lastInsets = insets
            sendInsets()
            insets
        }
        setContentView(web)
        web.loadUrl("file:///android_asset/launcher.html")

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(packageReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(packageReceiver, filter)
    }

    override fun onResume() {
        super.onResume()
        applyStatus()
        js("window.onResume&&onResume()")
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyStatus()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (Intent.ACTION_MAIN == intent.action) js("window.onHome&&onHome()")
    }

    @Deprecated("Back is handled by the launcher page")
    override fun onBackPressed() {
        // A home screen never closes itself on Back: the page closes its menus instead.
        js("window.onBack&&onBack()")
    }

    override fun onDestroy() {
        try { unregisterReceiver(packageReceiver) } catch (_: Exception) {}
        web.destroy()
        io.shutdownNow()
        super.onDestroy()
    }

    private fun js(code: String) {
        main.post { if (::web.isInitialized) web.evaluateJavascript(code, null) }
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun start(intent: Intent) {
        main.post {
            try { startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            catch (_: Exception) { toast("Couldn't open that screen") }
        }
    }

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

    /** Tells the page how much room the status bar and the gesture bar or keyboard take, in CSS px. */
    @Suppress("DEPRECATION")
    private fun sendInsets() {
        val ins = lastInsets ?: return
        val d = resources.displayMetrics.density
        val top: Int
        val bottom: Int
        if (Build.VERSION.SDK_INT >= 30) {
            top = if (statusHidden) 0 else ins.getInsets(WindowInsets.Type.statusBars()).top
            bottom = ins.getInsets(WindowInsets.Type.navigationBars() or WindowInsets.Type.ime()).bottom
        } else {
            top = if (statusHidden) 0 else ins.systemWindowInsetTop
            bottom = ins.systemWindowInsetBottom
        }
        js("window.setInsets&&setInsets(${top / d},${bottom / d})")
    }

    private fun statusBarPanel(method: String) {
        try {
            val sb = getSystemService("statusbar")
            Class.forName("android.app.StatusBarManager").getMethod(method).invoke(sb)
        } catch (_: Throwable) {
            toast("Swipe down from the top edge to see notifications")
        }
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
                // Adaptive icon layers are 1.5x the visible area, so pad a quarter on each side.
                val pad = size / 4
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

    private fun launchApp(pkg: String, cls: String, popup: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val cn = ComponentName(pkg, cls)
        val bounds = if (popup && r > l && b > t) Rect(l, t, r, b) else null
        try {
            var opts: Bundle? = null
            if (bounds != null) {
                val o = ActivityOptions.makeBasic()
                o.setLaunchBounds(bounds)
                // Ask for a free-floating window where the system allows it (Samsung pop-up view).
                windowModeSet = try {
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

    // ---------- what the page can call ----------

    inner class Bridge {
        @JavascriptInterface
        fun loadApps() {
            io.execute {
                val json = appsJson()
                js("window.onApps&&onApps($json)")
            }
        }

        @JavascriptInterface
        fun launch(pkg: String, cls: String, popup: Boolean, l: Int, t: Int, r: Int, b: Int) {
            main.post { launchApp(pkg, cls, popup, l, t, r, b) }
        }

        @JavascriptInterface
        fun appInfo(pkg: String) =
            start(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")))

        @JavascriptInterface
        fun uninstall(pkg: String) = start(Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")))

        @JavascriptInterface
        fun openSettings() = start(Intent(Settings.ACTION_SETTINGS))

        @JavascriptInterface
        fun homeSettings() = start(Intent(Settings.ACTION_HOME_SETTINGS))

        @JavascriptInterface
        fun wallpaper() = start(Intent.createChooser(Intent(Intent.ACTION_SET_WALLPAPER), "Wallpaper"))

        @JavascriptInterface
        fun notifications() { main.post { statusBarPanel("expandNotificationsPanel") } }

        @JavascriptInterface
        fun quickSettings() { main.post { statusBarPanel("expandSettingsPanel") } }

        @JavascriptInterface
        fun setStatusBar(hidden: Boolean) {
            main.post {
                statusHidden = hidden
                applyStatus()
                sendInsets()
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

        /** What the phone says about free-floating app windows, for the settings screen. */
        @JavascriptInterface
        fun freeform(): String {
            fun global(name: String) = try { Settings.Global.getInt(contentResolver, name, 0) != 0 } catch (_: Exception) { false }
            return JSONObject()
                .put("feature", packageManager.hasSystemFeature(PackageManager.FEATURE_FREEFORM_WINDOW_MANAGEMENT))
                .put("setting", global("enable_freeform_support"))
                .put("force", global("force_resizable_activities"))
                .put("mode", windowModeSet ?: JSONObject.NULL)
                .put("brand", Build.MANUFACTURER)
                .put("sdk", Build.VERSION.SDK_INT)
                .toString()
        }

        @JavascriptInterface
        fun devOptions() = start(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))

        @JavascriptInterface
        fun vibrate() { main.post { web.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) } }

        @JavascriptInterface
        fun toast(message: String) { main.post { this@MainActivity.toast(message) } }
    }
}
