package com.vani.app.ui

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.vani.app.BuildConfig
import com.vani.app.VaniApp
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import java.io.File

/** Hosts the HTML UI (assets/ui/index.html, or a custom file pushed to the app's files/ui folder) and the native bridge. */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    lateinit var web: WebView
    private lateinit var bridge: WebBridge

    val permLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { bridge.emit("resume", JsonNull) }
    val ppnLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) bridge.onPpn(u) }
    val localModelLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { us -> if (us.isNotEmpty()) bridge.onLocalModel(us) }
    val exportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { u -> if (u != null) bridge.onExport(u) }
    val importLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) bridge.onImport(u) }

    val customUi: File get() = File(getExternalFilesDir("ui"), "index.html")
    val isDark: Boolean get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
                if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
                else @Suppress("DEPRECATION") window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
                super.onCreate(savedInstanceState)
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)   // chrome://inspect to edit the UI live
        val bg = if (isDark) Color.parseColor("#050505") else Color.parseColor("#F6F3F4")
        window.decorView.setBackgroundColor(bg)
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = !isDark
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightNavigationBars = !isDark
        if (Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.also { it.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES }
        hideBars()
        web = WebView(this).apply {
            settings.javaScriptEnabled = true; settings.domStorageEnabled = true; settings.allowFileAccess = true
            setBackgroundColor(bg); overScrollMode = WebView.OVER_SCROLL_NEVER
            webViewClient = WebViewClient(); webChromeClient = WebChromeClient()
        }
        bridge = WebBridge(this)
        web.addJavascriptInterface(bridge, "VaniNative")
        setContentView(web)
        ViewCompat.setOnApplyWindowInsetsListener(web) { v, i ->
            val b = i.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom); i
        }
        loadUi()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("(window.__back&&window.__back())===true") { r ->
                    if (r != "true") { isEnabled = false; onBackPressedDispatcher.onBackPressed(); isEnabled = true }
                }
            }
        })
        val app = VaniApp.get(this)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { app.controller.state.map { bridge.assistantJson(it) }.distinctUntilChanged().collect { bridge.emit("assistant", it) } }
                launch { app.recorder.review.collect { pkg -> if (pkg != null) { bridge.emit("recording", bridge.recordingJson(pkg)); app.recorder.review.value = null } } }
                                launch { app.live.active.collect { bridge.emit("live", kotlinx.serialization.json.JsonPrimitive(it)) } }
                launch { app.live.micOn.collect { bridge.emit("liveMic", kotlinx.serialization.json.JsonPrimitive(it)) } }
                launch { app.live.chat.collect { bridge.emit("liveChat", com.vani.app.assistant.LiveHistory.chatJson(it)) } }
                launch { com.vani.app.executor.LiveStatus.text.collect { bridge.emit("liveStatus", kotlinx.serialization.json.JsonPrimitive(it)) } }
            }
        }
        handleIntent(intent)
    }

    fun loadUi() { if (customUi.exists()) web.loadUrl("file://" + customUi.absolutePath) else web.loadUrl("file:///android_asset/ui/index.html") }
    private fun hideBars() {
        val c = WindowCompat.getInsetsController(window, window.decorView)
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        c.hide(WindowInsetsCompat.Type.systemBars())
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus) hideBars() }
    override fun onResume() { super.onResume(); hideBars(); if (::bridge.isInitialized) bridge.emit("resume", JsonNull) }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleIntent(intent) }
    private fun handleIntent(i: Intent?) { i?.getStringExtra("listen")?.let { src -> window.decorView.post { VaniApp.get(this).live.start(src) } } }
    override fun onDestroy() { web.removeJavascriptInterface("VaniNative"); web.destroy(); super.onDestroy() }
}
