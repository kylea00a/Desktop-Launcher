package com.desklauncher

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebResourceRequest

/** Launcher settings as its own screen, so it opens above any app windows. */
class SettingsActivity : Activity() {
    private lateinit var web: WebView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.setBackgroundColor(Color.TRANSPARENT)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.textZoom = 100
        web.addJavascriptInterface(BaseBridge(this, "settings"), "Android")
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true
        }
        setContentView(web)
        Hub.views["settings"] = web
        web.loadUrl("file:///android_asset/launcher.html?mode=settings")
    }

    override fun onResume() {
        super.onResume()
        web.evaluateJavascript("window.onResume&&onResume()", null)
    }

    override fun onDestroy() {
        Hub.views.remove("settings")
        web.destroy()
        super.onDestroy()
    }
}
