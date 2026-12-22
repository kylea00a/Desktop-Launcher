package com.desklauncher

import android.app.Activity
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Toast
import org.json.JSONObject

/** The launcher's WebViews (desktop, taskbar overlay, settings screen), so they can message each other. */
object Hub {
    val views = HashMap<String, WebView>()

    /** Whether the system accepted our request for a free-floating window on the last pop-up launch. */
    var windowModeSet: Boolean? = null

    fun send(from: String, msg: String) {
        val q = JSONObject.quote(msg)
        for ((name, view) in views) {
            if (name != from) view.post { view.evaluateJavascript("window.onMsg&&onMsg($q)", null) }
        }
    }
}

@Suppress("DEPRECATION")
fun usageGranted(ctx: Context): Boolean = try {
    val ops = ctx.getSystemService(AppOpsManager::class.java)
    val mode = if (Build.VERSION.SDK_INT >= 29)
        ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
    else
        ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
    mode == AppOpsManager.MODE_ALLOWED
} catch (_: Exception) {
    false
}

/** What every launcher page can ask of Android. */
open class BaseBridge(protected val act: Activity, private val who: String) {
    protected val main = Handler(Looper.getMainLooper())

    protected fun start(i: Intent) {
        main.post {
            try { act.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            catch (_: Exception) { Toast.makeText(act, "Couldn't open that screen", Toast.LENGTH_SHORT).show() }
        }
    }

    @JavascriptInterface fun mode(): String = who
    @JavascriptInterface fun post(msg: String) = Hub.send(who, msg)
    @JavascriptInterface fun toast(m: String) { main.post { Toast.makeText(act, m, Toast.LENGTH_SHORT).show() } }
    @JavascriptInterface fun openSettings() = start(Intent(Settings.ACTION_SETTINGS))
    @JavascriptInterface fun homeSettings() = start(Intent(Settings.ACTION_HOME_SETTINGS))
    @JavascriptInterface fun devOptions() = start(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
    @JavascriptInterface fun canOverlay(): Boolean = Settings.canDrawOverlays(act)
    @JavascriptInterface fun overlaySettings() =
        start(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + act.packageName)))
    @JavascriptInterface fun usageGranted(): Boolean = usageGranted(act)
    @JavascriptInterface fun usageSettings() = start(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
    @JavascriptInterface fun appInfo(pkg: String) =
        start(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")))
    @JavascriptInterface fun uninstall(pkg: String) = start(Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")))
    @JavascriptInterface fun close() { main.post { act.finish() } }
    @JavascriptInterface fun barsEnabled(): Boolean {
        val s = Settings.Secure.getString(act.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return s.contains(act.packageName + "/")
    }
    @JavascriptInterface fun barsAvailable(): Boolean = try {
        act.packageManager.getServiceInfo(android.content.ComponentName(act, WindowBarService::class.java), 0)
        true
    } catch (_: Exception) { false }
    @JavascriptInterface fun barsReport(): String =
        act.getSharedPreferences("bars", Context.MODE_PRIVATE).getString("report", "") ?: ""
    @JavascriptInterface fun copyText(text: String) {
        main.post {
            try {
                val cm = act.getSystemService(android.content.ClipboardManager::class.java)
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Desk Launcher report", text))
                Toast.makeText(act, "Copied", Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {}
        }
    }
    /** Opens Desk Launcher's own title-bar switch in Accessibility, or the Accessibility list where that page isn't available. */
    @JavascriptInterface fun accessibilitySettings() {
        main.post {
            val cn = android.content.ComponentName(act, WindowBarService::class.java).flattenToString()
            try {
                if (Build.VERSION.SDK_INT < 30) throw IllegalStateException()
                act.startActivity(Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
                    .putExtra(Intent.EXTRA_COMPONENT_NAME, cn)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {
                start(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }
    }
    @JavascriptInterface fun ownAppInfo() = appInfo(act.packageName)

    @JavascriptInterface
    fun freeform(): String {
        fun global(name: String) = try { Settings.Global.getInt(act.contentResolver, name, 0) != 0 } catch (_: Exception) { false }
        return JSONObject()
            .put("feature", act.packageManager.hasSystemFeature(PackageManager.FEATURE_FREEFORM_WINDOW_MANAGEMENT))
            .put("setting", global("enable_freeform_support"))
            .put("force", global("force_resizable_activities"))
            .put("mode", Hub.windowModeSet ?: JSONObject.NULL)
            .toString()
    }
}
