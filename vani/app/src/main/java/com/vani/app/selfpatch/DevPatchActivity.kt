package com.vani.app.selfpatch

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.AppOpsManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import com.vani.app.BuildConfig

class DevPatchActivity : Activity() {

    private lateinit var engine: PatchEngine
    private lateinit var updater: GitHubUpdater
    private lateinit var clipboard: ClipboardManager

    private val mainHandler = Handler(Looper.getMainLooper())
    private var dp = 1f

    // Patch bar state
        private var autoMode = true
        @Volatile private var busy = false
        private var eventFlushPending = false
        private var tries = 0
    private var savedReq = ""
    private val collectedTags = mutableListOf<String>()
    private val sentTags = mutableListOf<String>()
    private var lastSeenClip: String? = null
    private var previewSource = "ASSET"
    private val previewMain = false   // legacy switch, always off: the page now previews any workspace HTML file itself
    private val uiPrefs by lazy { getSharedPreferences("selfpatch_ui", MODE_PRIVATE) }
    private var loadedSig: String? = null      // fingerprint of the page currently shown in the preview
    @Volatile private var previewDirty = false // the shown page was edited in Code view and not reloaded yet
    private val previewJsErrors = mutableListOf<String>()
    private var overlayView: View? = null

    // UI references
        private lateinit var previewWeb: WebView
        private lateinit var nativeBar: LinearLayout
    private lateinit var insInput: EditText
    private lateinit var statusLine: TextView
    private lateinit var bAuto: Button
    private lateinit var bUndo: Button
    private lateinit var bRedo: Button
    private lateinit var bPush: Button
    private lateinit var bDiff: Button
    private lateinit var flashLayer: FrameLayout
    private lateinit var flashBox: LinearLayout
    private lateinit var flashTitle: TextView
    private lateinit var flashSub: TextView
    private var flashRunnable: Runnable? = null

    private val watchRunnable = object : Runnable {
        override fun run() {
            if (autoMode && !busy && hasWindowFocus()) {
                checkClipboardForAuto()
            }
            mainHandler.postDelayed(this, 800)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dp = resources.displayMetrics.density
        engine = PatchEngine(this)
        updater = GitHubUpdater(this)
        clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

        setContentView(buildRootLayout())

        MyAccessibilityService.onEventCallback = {
                    if (!eventFlushPending) {
                        eventFlushPending = true
                        mainHandler.postDelayed({
                            eventFlushPending = false
                            if (!isDestroyed && ::previewWeb.isInitialized) {
                                previewWeb.evaluateJavascript("window.onNativeEvent && window.onNativeEvent();", null)
                            }
                        }, 250)
                    }
                }

        loadLivePreview()
        refreshStatus()

        if (updater.isConfigured() && engine.isWorkspaceEmpty()) {
            doSyncFromGitHub()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        if (::previewWeb.isInitialized) {
            previewWeb.evaluateJavascript("window.onNativeEvent && window.onNativeEvent();", null)
        }
        mainHandler.removeCallbacks(watchRunnable)
        mainHandler.postDelayed(watchRunnable, 600)
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(watchRunnable)
    }

    override fun onDestroy() {
            super.onDestroy()
            MyAccessibilityService.onEventCallback = null
            mainHandler.removeCallbacksAndMessages(null)
            removeOverlayBadge()
            if (::previewWeb.isInitialized) {
                previewWeb.removeJavascriptInterface("NativeBridge")
                previewWeb.destroy()
            }
        }

    // ---------- Layout Builder: Full Edge-to-Edge Preview Above + Unified Bottom Toolbar ----------
    private fun boxBg(fill: Int, stroke: Int = Color.WHITE, radiusDp: Float = 4f): GradientDrawable =
        GradientDrawable().apply {
                    setColor(
                        when (fill) {
                            0xFF0A0F5A.toInt() -> 0xFF1E1E24.toInt()
                            0xFF000432.toInt() -> 0xFF050505.toInt()
                            else -> fill
                        }
                    )
                    if (stroke != Color.WHITE) setStroke((1.5f * dp).toInt().coerceAtLeast(2), stroke)
                    cornerRadius = maxOf(radiusDp, 16f) * dp
                }

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    private fun buildRootLayout(): View {
        val gap = (2 * dp).toInt().coerceAtLeast(2)

        val root = FrameLayout(this).apply {
                    setBackgroundColor(Color.parseColor("#050505"))
        }

        val mainCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // 100% Top & Middle Area: Edge-to-Edge Live Interactive Simulation Preview
        previewWeb = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#050505"))
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.allowFileAccessFromFileURLs = true
            settings.allowUniversalAccessFromFileURLs = true
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            addJavascriptInterface(NativeBridge(), "NativeBridge")
            webViewClient = WebViewClient()
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(cm: ConsoleMessage?): Boolean {
                    if (cm != null && cm.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                        val err = "${cm.message()} (line ${cm.lineNumber()})"
                        previewJsErrors.add(err)
                        if (previewJsErrors.size > 10) previewJsErrors.removeAt(0)
                        engine.log("JS_ERR", err)
                        flash("PREVIEW JS ERROR", err, "err", 3200)
                        // Recovery: if the patcher page itself is broken (not the app being previewed), show the native bar again.
                        if (::nativeBar.isInitialized && (cm.sourceId() ?: "").contains("selfpatch/index.html")) {
                            mainHandler.post { nativeBar.visibility = View.VISIBLE }
                        }
                    }
                    return super.onConsoleMessage(cm)
                }
            }
        }
        mainCol.addView(previewWeb)

        // Divider between Preview and Bottom Patching Toolbar
        mainCol.addView(View(this).apply {
            setBackgroundColor(Color.parseColor("#1E1E24"))
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp.toInt().coerceAtLeast(1))
        })

        // Unified Bottom Patching & Controls Toolbar
                val padH = gap * 2
                val padTop = gap * 2
                val padBottomBase = (8 * dp).toInt()
                val bar = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(Color.parseColor("#050505"))
                    setPadding(padH, padTop, padH, padBottomBase)
                    setOnApplyWindowInsetsListener { v, insets ->
                        val navBottom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            insets.getInsets(
                                android.view.WindowInsets.Type.navigationBars() or
                                    android.view.WindowInsets.Type.ime()
                            ).bottom
                        } else {
                            @Suppress("DEPRECATION")
                            insets.systemWindowInsetBottom
                        }
                        v.setPadding(padH, padTop, padH, navBottom + padBottomBase)
                        insets
                    }
                }

        // Row 1: Prompt Input + Primary Patch Actions
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = gap }
        }
        insInput = EditText(this).apply {
                    hint = "What should change? (@part / @name)"
                    setHintTextColor(Color.parseColor("#99FFFFFF"))
                    setTextColor(Color.WHITE)
                    textSize = 10f
                    typeface = Typeface.MONOSPACE
                    isSingleLine = true
                    background = boxBg(Color.parseColor("#0A0F5A"), Color.WHITE, 4f)
                    setPadding((6 * dp).toInt(), (1 * dp).toInt(), (6 * dp).toInt(), (1 * dp).toInt())
                    layoutParams = LinearLayout.LayoutParams(0, (26 * dp).toInt(), 1f).apply {
                        marginEnd = gap
                    }
                }
                row1.addView(insInput)

                val bPay = barBtn("▲", 26) { doPayload(forceFull = false) }
                bPay.setOnLongClickListener { doPayload(forceFull = true); true }
                row1.addView(bPay)

                bAuto = barBtn("⚡", 26) {
                    autoMode = !autoMode
                    lastSeenClip = null
                    refreshStatus()
                    flash(
                        if (autoMode) "AUTO MODE ON" else "AUTO MODE OFF",
                        if (autoMode) "Clipboard patch -> Instant Preview (manual ⬆ push)" else "Manual apply mode",
                        if (autoMode) "ok" else "warn",
                        1800
                    )
                }
                row1.addView(bAuto)
                row1.addView(barBtn("⌘", 26) { doApplyClipboard() })

                bPush = barBtn("⬆", 30) { doPushStagedAndBuild(forceAll = false) }
        bPush.setOnLongClickListener { doPushStagedAndBuild(forceAll = true); true }
        row1.addView(bPush)
        bar.addView(row1)

        // Row 2: All Secondary Controls & Settings in a Scrollable Strip
        val ctlScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = gap }
        }
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        bUndo = pillBtn("↶") { doStepHistory(undo = true) }
        row2.addView(bUndo)
        bRedo = pillBtn("↷") { doStepHistory(undo = false) }
        row2.addView(bRedo)
        bDiff = pillBtn("👁 DIFF") { showDiffDialog() }
        row2.addView(bDiff)
        row2.addView(pillBtn("✕ EXIT") { finish() })
        row2.addView(pillBtn("↻ RELOAD") {
            loadLivePreview()
            flash("PREVIEW RELOADED", previewSource, "info", 1400)
        })
        row2.addView(pillBtn("SYNC") { doSyncFromGitHub() })
        row2.addView(pillBtn("UPD") { doCheckUpdate() })

        row2.addView(pillBtn("CFG") { showConfigDialog() })
        row2.addView(pillBtn("☰ LOG") { showLogDialog() })

        ctlScroll.addView(row2)
        bar.addView(ctlScroll)

        // Compact Status Strip
        statusLine = TextView(this).apply {
            setTextColor(Color.parseColor("#D0FFFFFF"))
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setPadding((2 * dp).toInt(), 0, (2 * dp).toInt(), 0)
        }
        bar.addView(statusLine)

        mainCol.addView(bar)
                nativeBar = bar
                nativeBar.visibility = if (previewMain) View.VISIBLE else View.GONE
                root.addView(mainCol)

        // Full-app Visual Flash Banner
        flashLayer = FrameLayout(this).apply {
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#B0000000"))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        flashBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding((20 * dp).toInt(), (16 * dp).toInt(), (20 * dp).toInt(), (16 * dp).toInt())
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ).apply {
                setMargins((20 * dp).toInt(), (20 * dp).toInt(), (20 * dp).toInt(), (20 * dp).toInt())
            }
        }
        flashTitle = TextView(this).apply {
            textSize = 20f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        flashSub = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, (6 * dp).toInt(), 0, 0)
        }
        flashBox.addView(flashTitle)
        flashBox.addView(flashSub)
        flashLayer.addView(flashBox)
        root.addView(flashLayer)

        return root
    }

        private fun previewAssetRel(): String = if (previewMain) "ui/index.html" else "selfpatch/index.html"

        private fun previewWorkspaceKey(): String = "vani/app/src/main/assets/${previewAssetRel()}"

        /**
         * Guard against lock-out: a synced / patched workspace copy of selfpatch/index.html only replaces the baked page
         * if it is still the IDE page (it defines window.onWorkspaceChanged and uses NativeBridge). Otherwise (an old
         * test sandbox, a broken edit, an empty file) the baked IDE is shown so the patch controls never disappear.
         */
        private fun workspacePageIsIde(): Boolean {
            if (previewMain) return true
            val f = File(engine.wsDir, previewWorkspaceKey())
            if (!f.exists()) return false
            return try {
                val txt = f.readText()
                txt.contains("onWorkspaceChanged") && txt.contains("NativeBridge") && txt.contains("SelfPatch IDE")
            } catch (e: Exception) { false }
        }

        /** Fingerprint of the page the preview should show: the staged workspace copy, or the copy baked into the APK. */
        private fun previewSignature(): String {
            val key = previewWorkspaceKey()
            val f = File(engine.wsDir, key)
            if (!f.exists() || !workspacePageIsIde()) return "B"
            val txt = engine.getFile(key)
            return if (txt != null) "W:${txt.length}:${txt.hashCode()}" else "D:${f.length()}"
        }

        /**
         * force = true always reloads the page (RELOAD, VIEW, first load).
         * force = false reloads only when the page that is shown actually changed, so a patch, undo or sync of some other
         * file does not throw the user out of Code view; the page is told through window.onWorkspaceChanged instead.
         */
        private fun loadLivePreview(force: Boolean = true) {
            mainHandler.post {
                if (isDestroyed || !::previewWeb.isInitialized) return@post
                if (::nativeBar.isInitialized) {
                    nativeBar.visibility = if (previewMain) View.VISIBLE else View.GONE
                }
                val rel = previewAssetRel()
                val wsUi = File(engine.wsDir, previewWorkspaceKey())
                val tag = if (previewMain) "VANI UI" else "SANDBOX"
                val sig = previewSignature()
                previewDirty = false
                if (!force && sig == loadedSig) {
                    notifyWorkspaceChanged()
                    return@post
                }
                loadedSig = sig
                previewJsErrors.clear()
                previewWeb.clearCache(true)
                if (wsUi.exists() && workspacePageIsIde()) {
                    previewSource = "$tag (WORKSPACE)"
                    previewWeb.loadUrl("file://${wsUi.absolutePath}?t=${System.currentTimeMillis()}")
                } else {
                    previewSource = if (wsUi.exists()) "$tag (BAKED - workspace copy is not the IDE page, ignored)" else "$tag (BAKED)"
                    previewWeb.loadUrl("file:///android_asset/$rel")
                }
            }
        }

        /** Tells the sandbox page that files / history changed so it can refresh its file tree, status and open file. */
        private fun notifyWorkspaceChanged() {
            mainHandler.post {
                if (!isDestroyed && ::previewWeb.isInitialized) {
                    previewWeb.evaluateJavascript("window.onWorkspaceChanged && window.onWorkspaceChanged();", null)
                }
            }
        }

    // ---------- Native Bridge for Live Pre-Push Interaction ----------
    inner class NativeBridge {
        @JavascriptInterface
        fun getStatusJson(): String {
            val dirty = engine.getDirtyFiles()
            return JSONObject().apply {
                put("versionName", BuildConfig.VERSION_NAME)
                put("versionCode", BuildConfig.VERSION_CODE)
                put("previewSource", previewSource)
                put("accessibilityRunning", isAccessibilityEnabled())
                put("eventCount", MyAccessibilityService.eventCount)
                put("lastPackage", MyAccessibilityService.lastPackage)
                put("lastEventText", MyAccessibilityService.lastEventText)
                put("dirtyCount", dirty.size)
                                put("dirtyFiles", JSONArray(dirty))
                                put("hasNativeStaged", engine.hasNativeFiles(dirty))
                                put("autoMode", autoMode)
                                put("undoCount", engine.undoCount())
                                put("redoCount", engine.redoCount())
                                put("ghLabel", if (updater.isConfigured()) "${updater.repo}@${updater.branch}" else "CFG NOT SET")
                                put("perms", buildPermsJson())
                            }.toString()
                        }

        @JavascriptInterface
        fun getRecentEventsJson(): String = MyAccessibilityService.getRecentEventsJson()

        @JavascriptInterface
        fun performGlobalAction(actionId: Int): Boolean = MyAccessibilityService.triggerGlobalAction(actionId)

        @JavascriptInterface
        fun openApp(pkg: String): Boolean {
            return try {
                val i = packageManager.getLaunchIntentForPackage(pkg) ?: return false
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                mainHandler.post {
                    try { startActivity(i) } catch (e: Exception) { flash("OPEN APP ERR", e.message ?: pkg, "err", 2200) }
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        @Suppress("DEPRECATION")
        fun vibrate(ms: Long) {
            try {
                val vib = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                vib.vibrate(VibrationEffect.createOneShot(ms.coerceIn(10L, 1000L), VibrationEffect.DEFAULT_AMPLITUDE))
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun toast(title: String, msg: String, tone: String) {
            flash(title, msg, tone.ifBlank { "info" }, 1800)
        }

        @JavascriptInterface
        fun copyText(text: String) {
            mainHandler.post { this@DevPatchActivity.copyText(text) }
        }

        @JavascriptInterface
        fun readClipboard(): String = this@DevPatchActivity.readClipboard()

        @JavascriptInterface
        fun showOverlayBadge(label: String) {
            mainHandler.post { showSystemOverlay(label) }
        }

        @JavascriptInterface
                fun hideOverlayBadge() {
                    mainHandler.post { removeOverlayBadge() }
                }

                @JavascriptInterface
                fun makePayload(ins: String, forceFull: Boolean) {
                    mainHandler.post { doPayload(forceFull, ins) }
                }

                @JavascriptInterface
                fun toggleAuto() {
                    mainHandler.post {
                        autoMode = !autoMode
                        lastSeenClip = null
                        refreshStatus()
                        flash(
                            if (autoMode) "AUTO MODE ON" else "AUTO MODE OFF",
                            if (autoMode) "Clipboard patch -> Instant Preview (manual ⬆ push)" else "Manual apply mode",
                            if (autoMode) "ok" else "warn",
                            1800
                        )
                    }
                }

                @JavascriptInterface
                fun applyClipboard() {
                    mainHandler.post { doApplyClipboard() }
                }

                @JavascriptInterface
                fun pushStaged(forceAll: Boolean) {
                    mainHandler.post { doPushStagedAndBuild(forceAll) }
                }

                @JavascriptInterface
                fun undo() {
                    mainHandler.post { doStepHistory(undo = true) }
                }

                @JavascriptInterface
                fun redo() {
                    mainHandler.post { doStepHistory(undo = false) }
                }

                @JavascriptInterface
                fun openDiff() {
                    mainHandler.post { showDiffDialog() }
                }

                @JavascriptInterface
                fun exitPatcher() {
                    mainHandler.post { finish() }
                }

                @JavascriptInterface
                fun reloadPreview() {
                    mainHandler.post {
                        loadLivePreview()
                        flash("PREVIEW RELOADED", previewSource, "info", 1400)
                    }
                }

                @JavascriptInterface
                fun syncRepo() {
                    mainHandler.post { doSyncFromGitHub() }
                }

                @JavascriptInterface
                fun checkUpdate() {
                    mainHandler.post { doCheckUpdate() }
                }

                @JavascriptInterface
                fun openConfig() {
                    mainHandler.post { showConfigDialog() }
                }

                @JavascriptInterface
                fun openLog() {
                    mainHandler.post { showLogDialog() }
                }

                @JavascriptInterface
                fun requestPerm(name: String) {
                    mainHandler.post { openPermissionSetting(name) }
                }

                // ---- 2-step chunk patcher (Step 1 = index, Step 2 = the parts the AI asked for) ----
                @JavascriptInterface
                fun step1Index(ins: String) {
                    mainHandler.post { doStep1Index(ins) }
                }

                @JavascriptInterface
                fun step2Chunks(ins: String) {
                    mainHandler.post { doStep2Chunks(ins) }
                }

                // ---- File View / Code View ----
                /** JSON array of {path, dirty} for every file in the workspace. */
                @JavascriptInterface
                fun getWorkspaceFilesJson(): String = try {
                    val arr = JSONArray()
                    engine.listFiles().forEach { (path, dirty) ->
                        arr.put(JSONObject().put("path", path).put("dirty", dirty))
                    }
                    arr.toString()
                } catch (_: Exception) {
                    "[]"
                }

                /** Text of one workspace file, or "" when the file is not in the workspace. */
                @JavascriptInterface
                fun readWorkspaceFile(path: String): String = try {
                    engine.getFile(engine.safeRel(path)) ?: ""
                } catch (_: Exception) {
                    ""
                }

                /** Saves edited text as a staged change (undoable). Returns JSON {ok, noop, error, code}. */
                @JavascriptInterface
                fun writeWorkspaceFile(path: String, content: String): String {
                    val r = try {
                        engine.writeFile(path, content)
                    } catch (e: Exception) {
                        PatchEngine.ApplyResult(false, error = e.message ?: "Save failed", reasonCode = "EXCEPTION")
                    }
                    val out = JSONObject()
                    out.put("ok", r.ok)
                    out.put("noop", r.noop)
                    out.put("error", r.error)
                    out.put("code", r.reasonCode)
                    mainHandler.post {
                        if (r.ok) {
                            if (engine.safeRel(path) == previewWorkspaceKey()) previewDirty = true
                            refreshStatus()
                            flash("SAVED", "${r.label} — staged. Tap ⬆ Push when ready", "ok", 1800)
                        } else if (r.noop) {
                            flash("NO CHANGES", "File already matches", "warn", 1400)
                        } else {
                            flash("SAVE REJECTED", r.error, "err", 3200)
                        }
                    }
                    return out.toString()
                }

                // ---- Preview file (the HTML file shown in the page's preview area) ----
                @JavascriptInterface
                fun getPreviewFile(): String = uiPrefs.getString("preview_file", "") ?: ""

                @JavascriptInterface
                fun setPreviewFile(path: String) {
                    uiPrefs.edit().putString("preview_file", engine.safeRel(path)).apply()
                }

                /** file:// URL of a workspace file (so its relative CSS/JS/images load too), or "" if it is not on disk. */
                @JavascriptInterface
                fun getFileUrl(path: String): String = try {
                    val rel = engine.safeRel(path)
                    val f = File(engine.wsDir, rel)
                    if (rel.isNotEmpty() && f.isFile) Uri.fromFile(f).toString() + "?t=" + System.currentTimeMillis() else ""
                } catch (_: Exception) {
                    ""
                }

                /** Called by the page when it leaves Code view: reloads the preview if the page itself was edited. */
                @JavascriptInterface
                fun refreshPreviewIfStale() {
                    mainHandler.post { if (previewDirty) loadLivePreview(force = true) }
                }
            }

    private fun showSystemOverlay(label: String) {
        if (!Settings.canDrawOverlays(this)) {
            flash("OVERLAY PERM NEEDED", "Tap PERM -> OVERLAY in bottom bar to allow", "warn", 2600)
            return
        }
        removeOverlayBadge()
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val tv = TextView(this).apply {
            text = label
            setTextColor(Color.parseColor("#000432"))
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            background = boxBg(Color.parseColor("#00FF85"), Color.WHITE, 6f)
            setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
            setOnClickListener { removeOverlayBadge() }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = (10 * dp).toInt()
            y = (70 * dp).toInt()
        }
        try {
            wm.addView(tv, params)
            overlayView = tv
        } catch (e: Exception) {
            flash("OVERLAY ERR", e.message ?: "Failed", "err", 2400)
        }
    }

    private fun removeOverlayBadge() {
        val v = overlayView ?: return
        overlayView = null
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.removeView(v)
        } catch (_: Exception) {}
    }

    private fun barBtn(label: String, widthDp: Int, onClick: () -> Unit): Button {
            val gap = (2 * dp).toInt().coerceAtLeast(2)
            return Button(this).apply {
                text = label
                setTextColor(Color.WHITE)
                textSize = 10.5f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                background = boxBg(Color.TRANSPARENT, Color.WHITE, 4f)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(0, 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams((widthDp * dp).toInt(), (26 * dp).toInt()).apply {
                    marginStart = gap
                }
                setOnClickListener { onClick() }
            }
        }

        private fun pillBtn(label: String, onClick: () -> Unit): Button {
            val gap = (2 * dp).toInt().coerceAtLeast(2)
            return Button(this).apply {
                text = label
                setTextColor(Color.WHITE)
                textSize = 9f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                background = boxBg(Color.parseColor("#0A0F5A"), Color.WHITE, 4f)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding((6 * dp).toInt(), 0, (6 * dp).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    (22 * dp).toInt()
                ).apply { marginEnd = gap }
                setOnClickListener { onClick() }
            }
        }

    private fun flash(title: String, sub: String, tone: String = "info", ms: Long = 2400L) {
        mainHandler.post {
            val col = when (tone) {
                "ok" -> Color.parseColor("#00FF85")
                "warn" -> Color.parseColor("#FFD400")
                "err" -> Color.parseColor("#FF3D5A")
                else -> Color.parseColor("#00E5FF")
            }
            flashBox.background = boxBg(Color.parseColor("#F0141418"), col, 20f)
            flashTitle.setTextColor(col)
            flashTitle.text = title.uppercase()
            flashSub.text = sub
            flashSub.visibility = if (sub.isBlank()) View.GONE else View.VISIBLE
            flashLayer.visibility = View.VISIBLE
            flashRunnable?.let { mainHandler.removeCallbacks(it) }
            val hide = Runnable { flashLayer.visibility = View.GONE }
            flashRunnable = hide
            mainHandler.postDelayed(hide, ms)
        }
    }

    // ---------- Native Permissions (Now Inside Bottom Toolbar Drawer) ----------
    private fun isAccessibilityEnabled(): Boolean {
        if (MyAccessibilityService.isRunning) return true
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return enabled.contains("$packageName/${MyAccessibilityService::class.java.name}") ||
            enabled.contains("$packageName/.selfpatch.MyAccessibilityService")
    }

    @Suppress("DEPRECATION")
    private fun isUsageAccessGranted(): Boolean {
        val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName)
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun isBatteryIgnored(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun isNotifyGranted(): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            } else true
        }

        private fun buildPermsJson(): JSONArray {
            val arr = JSONArray()
            listOf(
                "ACCESSIBILITY" to isAccessibilityEnabled(),
                "INSTALL APK" to packageManager.canRequestPackageInstalls(),
                "OVERLAY" to Settings.canDrawOverlays(this),
                "USAGE" to isUsageAccessGranted(),
                "BATTERY" to isBatteryIgnored(),
                "NOTIFY" to isNotifyGranted()
            ).forEach { (name, granted) ->
                arr.put(JSONObject().apply {
                    put("name", name)
                    put("granted", granted)
                })
            }
            return arr
        }

        private fun openPermissionSetting(name: String) {
            try {
                when (name) {
                    "ACCESSIBILITY" -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    "INSTALL APK" -> startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                    "OVERLAY" -> startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                    "USAGE" -> startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                    "BATTERY" -> startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                    "NOTIFY" -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
                        }
                    }
                }
            } catch (e: Exception) {
                flash("PERM ERR", e.message ?: "Cannot open setting", "err", 2400)
            }
        }

    // ---------- Clipboard & Staged Pre-Push Patch Flow ----------
    private fun copyText(text: String) {
        lastSeenClip = text
        clipboard.setPrimaryClip(ClipData.newPlainText("selfpatch", text))
    }

    private fun readClipboard(): String {
        val clip = clipboard.primaryClip ?: return ""
        if (clip.itemCount == 0) return ""
        return clip.getItemAt(0)?.coerceToText(this)?.toString() ?: ""
    }

    private fun refreshStatus() {
        mainHandler.post {
            val dirty = engine.getDirtyFiles()
            val ghTxt = if (updater.isConfigured()) "${updater.repo}@${updater.branch}" else "CFG NOT SET"
            val stageTxt = if (dirty.isNotEmpty()) " | STAGED ${dirty.size}" else ""
            statusLine.text = "v${BuildConfig.VERSION_NAME} | $previewSource$stageTxt | $ghTxt | undo ${engine.undoStack.size}" +
                if (autoMode) " | AUTO" else ""

            bUndo.isEnabled = engine.undoStack.isNotEmpty()
            bUndo.alpha = if (bUndo.isEnabled) 1f else 0.35f
            bRedo.isEnabled = engine.redoStack.isNotEmpty()
            bRedo.alpha = if (bRedo.isEnabled) 1f else 0.35f

            bAuto.background = boxBg(if (autoMode) Color.parseColor("#00FF85") else Color.TRANSPARENT, Color.WHITE, 4f)
            bAuto.setTextColor(if (autoMode) Color.parseColor("#000432") else Color.WHITE)

            if (dirty.isNotEmpty()) {
                bPush.text = "⬆${dirty.size}"
                bPush.background = boxBg(Color.parseColor("#FFD400"), Color.WHITE, 4f)
                bPush.setTextColor(Color.parseColor("#000432"))
                bDiff.text = "👁 DIFF(${dirty.size})"
                bDiff.background = boxBg(Color.parseColor("#00E5FF"), Color.WHITE, 4f)
                bDiff.setTextColor(Color.parseColor("#000432"))
            } else {
                bPush.text = "⬆"
                bPush.background = boxBg(Color.TRANSPARENT, Color.WHITE, 4f)
                bPush.setTextColor(Color.WHITE)
                bDiff.text = "👁 DIFF"
                bDiff.background = boxBg(Color.parseColor("#0A0F5A"), Color.WHITE, 4f)
                                bDiff.setTextColor(Color.WHITE)
                            }
                            if (::previewWeb.isInitialized && !previewMain) {
                                previewWeb.evaluateJavascript("window.onNativeEvent && window.onNativeEvent();", null)
                            }
                        }
                    }

                    private fun doPayload(forceFull: Boolean, overrideIns: String? = null) {
                        val ins = (overrideIns ?: insInput.text.toString()).trim()
        val typed = Regex("@[\\w$-]+").findAll(ins).map { it.value }.filter { !it.equals("@auto", ignoreCase = true) }.toList()
        val fresh = typed.filter { !sentTags.contains(it) }
        val followUp = !forceFull && sentTags.isNotEmpty() && typed.isNotEmpty()
        val r = if (followUp) {
            engine.makePayload((if (fresh.isNotEmpty()) fresh else typed).joinToString(" "), deltaOnly = true, previewErrors = previewJsErrors)
        } else {
            engine.makePayload(ins, deltaOnly = false, previewErrors = previewJsErrors)
        }
        if (!r.ok) {
            flash("PAYLOAD FAILED", r.error, "err", 3200)
            return
        }
        copyText(r.text)
        when {
            r.idx -> flash("INDEX COPIED", if (autoMode) "Paste to AI & copy its reply — Auto handles the rest" else "Paste to AI, copy its @part reply, then tap Step 2", "info", 2600)
            followUp -> flash("NEW PARTS COPIED", (if (fresh.isNotEmpty()) fresh else typed).joinToString(" "), "info", 2200)
            else -> flash("PAYLOAD COPIED", if (typed.isNotEmpty()) typed.joinToString(" ") else "Full prompt ready to paste into AI", "info", 2200)
        }
        if (r.hasTags) {
            insInput.setText(ins.replace(Regex("\\s*@[\\w$-]+"), "").trim())
        }
        if (r.idx) {
            savedReq = ins
            collectedTags.clear()
            sentTags.clear()
        } else if (!r.hasTags) {
            savedReq = ""
            collectedTags.clear()
            sentTags.clear()
        } else {
            typed.forEach { if (!sentTags.contains(it)) sentTags.add(it) }
        }
        tries = 0
    }

    private fun doApplyClipboard() {
        val text = readClipboard()
        if (text.contains(PatchEngine.DEV_SPLIT)) {
            doApply(text)
            return
        }
        // Not a patch: if it is the AI asking for @parts, answer it (same as Step 2) instead of a dead-end warning.
        val c = engine.classify(text)
        if (c.kind == "tags") {
            handleTagsReply(c, "APPLY")
            return
        }
        flash("NO PATCH FOUND", "Copy an AI patch reply to clipboard first", "warn", 2400)
    }

    // ---------- 2-step chunk patcher ----------
    /** Step 1: copies the prompt + an index of the project parts (or, for a small project, the source itself). */
    private fun doStep1Index(ins: String) {
        val text = ins.trim()
        if (text.isEmpty()) {
            flash("TYPE YOUR REQUEST", "Write what should change in the box, then tap Step 1", "warn", 2800)
            return
        }
        doPayload(forceFull = true, overrideIns = text)
    }

    /** Step 2: reads the AI's @part reply from the clipboard and copies exactly those parts. */
    private fun doStep2Chunks(ins: String) {
        val clip = try { readClipboard() } catch (_: Exception) { "" }
        val c = engine.classify(clip)
        if (c.kind == "patch") {
            flash("THAT IS A PATCH", "Tap ⚡ Apply to stage it", "warn", 2600)
            return
        }
        if (c.kind == "tags") {
            handleTagsReply(c, "STEP 2")
            return
        }
        // Nothing usable on the clipboard: fall back to @names typed in the box.
        val typed = Regex("@[\\w$-]+").findAll(ins).map { it.value }
            .filter { !it.equals("@auto", ignoreCase = true) && engine.devKnownTag(it) }
            .distinct().toList()
        if (typed.isEmpty()) {
            flash("NO @PARTS FOUND", "Copy the AI's @part reply first, or type @part1 @name in the box", "warn", 3200)
            return
        }
        typed.forEach { if (!collectedTags.contains(it)) collectedTags.add(it) }
        if (savedReq.isBlank()) savedReq = ins.replace(Regex("\\s*@[\\w$-]+"), "").trim()
        sendTagParts(typed, "STEP 2")
    }

    private fun handleTagsReply(c: PatchEngine.ClassifyResult, label: String) {
        if (c.req.isNotBlank()) savedReq = c.req
        c.tags.forEach { if (!collectedTags.contains(it)) collectedTags.add(it) }
        sendTagParts(c.tags, label)
    }

    /** Copies the requested parts: the first reply gets the full prompt, later ones only the parts not sent yet. */
    private fun sendTagParts(tags: List<String>, label: String) {
        val fresh = tags.filter { !sentTags.contains(it) }
        val ask = if (fresh.isNotEmpty()) fresh else tags
        val followUp = sentTags.isNotEmpty()
        val r = if (followUp) {
            engine.makePayload(ask.joinToString(" "), deltaOnly = true, previewErrors = previewJsErrors)
        } else {
            engine.makePayload("$savedReq ${collectedTags.joinToString(" ")}".trim(), deltaOnly = false, previewErrors = previewJsErrors)
        }
        if (!r.ok) {
            flash("PAYLOAD FAILED", r.error, "err", 3200)
            return
        }
        ask.forEach { if (!sentTags.contains(it)) sentTags.add(it) }
        copyText(r.text)
        flash("$label: ${ask.size} PART(S) COPIED", ask.joinToString(" "), "info", 2400)
    }

    private fun doApply(text: String) {
        if (busy) return
        busy = true
        val r = engine.applyPatch(text)
        busy = false
        refreshStatus()
        if (r.ok) {
            tries = 0
            savedReq = ""
            collectedTags.clear()
            sentTags.clear()
            loadLivePreview(force = false)
            val hasNative = engine.hasNativeFiles(r.changed)
            if (hasNative) {
                flash(
                    "STAGED (NATIVE + LIVE)",
                    "${r.label} — Tap 👁 DIFF, ↶ undo, or ⬆ to build APK",
                    "warn",
                    3600
                )
            } else {
                flash(
                    "LIVE PREVIEW UPDATED",
                    "${r.label} — Test interactively now! Tap ⬆ when ready",
                    "ok",
                    2600
                )
            }
        } else if (r.noop) {
            flash("NO CHANGES", r.error, "warn", 2400)
        } else {
            if (autoMode && r.report.isNotEmpty() && tries < 3) {
                tries++
                copyText(r.report)
                flash("ERROR REPORT COPIED", "Try $tries/3 [${r.reasonCode}] — paste to AI", "err", 3600)
            } else {
                flash("PATCH REJECTED", "[${r.reasonCode}] ${r.error}", "err", 4000)
            }
        }
    }

    private fun checkClipboardForAuto() {
        val text = try { readClipboard() } catch (_: Exception) { return }
        if (lastSeenClip == null) {
            lastSeenClip = text
            return
        }
        if (text == lastSeenClip) return
        lastSeenClip = text
        if (text.isBlank()) return

        val c = engine.classify(text)
        if (c.kind == "patch") {
            doApply(text)
            return
        }
        if (c.kind == "tags") {
            handleTagsReply(c, "AUTO")
        }
    }

    private fun doStepHistory(undo: Boolean) {
        val r = engine.stepHistory(undo)
        refreshStatus()
        if (!r.ok) {
            flash(if (undo) "UNDO FAILED" else "REDO FAILED", r.error, "err", 2500)
            return
        }
        loadLivePreview(force = false)
        flash(if (undo) "UNDONE" else "REDONE", "${r.label} — Live preview refreshed", "ok", 2200)
    }

    private fun doPushStagedAndBuild(forceAll: Boolean) {
        if (busy) return
        val targets = if (forceAll) engine.workspacePaths() else engine.getDirtyFiles()
        if (targets.isEmpty()) {
            flash("NOTHING STAGED", "Apply a patch first (or long-press ⬆ to force push all)", "warn", 2600)
            return
        }
        busy = true
        val msg = "SelfPatch: " + targets.take(4).joinToString(", ") { it.substringAfterLast("/") } +
            if (targets.size > 4) " +${targets.size - 4} more" else ""
        updater.pushChangedAndAutoUpdate(
            engine,
            targets,
            msg,
            onProgress = { t, s -> flash(t, s, "warn", 15000) },
            onDone = { ok, info ->
                            mainHandler.post {
                                busy = false
                                if (ok) engine.markPushed(targets)
                                loadLivePreview(force = false)
                                refreshStatus()
                                flash(if (ok) "APK READY" else "PUSH FAILED", info, if (ok) "ok" else "err", if (ok) 4200 else 14000)
                            }
                        }
                    )
                }

                private fun doSyncFromGitHub() {
                    if (busy) return
                    busy = true
                    updater.pullWorkspace(
                        engine,
                        onProgress = { s -> flash("SYNCING REPO", s, "info", 15000) },
                        onDone = { ok, msg ->
                            mainHandler.post {
                                busy = false
                                if (ok) loadLivePreview(force = false)
                                flash(if (ok) "SYNCED" else "SYNC FAILED", msg, if (ok) "ok" else "err", 3000)
                                refreshStatus()
                            }
                        }
                    )
                }

                private fun doCheckUpdate() {
                    if (busy) return
                    busy = true
                    updater.checkLatestRelease(
                        engine,
                        onProgress = { t, s -> flash(t, s, "info", 15000) },
                        onDone = { ok, msg ->
                            mainHandler.post {
                                busy = false
                                flash(if (ok) "UPDATE" else "UPDATE FAILED", msg, if (ok) "ok" else "err", 3600)
                            }
                        }
                    )
                }

    // ---------- Dialogs ----------
    private fun showDiffDialog() {
        val diffTxt = engine.getStagedDiffSummary()
        AlertDialog.Builder(this)
            .setTitle("Staged Pre-Push Diff (${engine.getDirtyFiles().size} files)")
            .setMessage(diffTxt)
            .setPositiveButton("Push & Build APK") { _, _ -> doPushStagedAndBuild(forceAll = false) }
            .setNeutralButton("Copy Diff") { _, _ ->
                copyText(diffTxt)
                flash("COPIED", "Diff copied to clipboard", "info", 1500)
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showConfigDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * dp).toInt(), (10 * dp).toInt(), (16 * dp).toInt(), (6 * dp).toInt())
        }
        val repoIn = EditText(this).apply {
            hint = "owner/repo (e.g. Chaotic369/Meow)"
            setText(updater.repo)
        }
        val branchIn = EditText(this).apply {
            hint = "branch (default: main)"
            setText(updater.branch)
        }
        val tokenIn = EditText(this).apply {
            hint = "GitHub PAT (contents + actions write)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(updater.token)
        }
        val previewIn = EditText(this).apply {
            hint = "preview file (e.g. vani/app/src/main/assets/ui/index.html)"
            setText(uiPrefs.getString("preview_file", "") ?: "")
        }
        box.addView(repoIn)
        box.addView(branchIn)
        box.addView(tokenIn)
        box.addView(previewIn)

        val isDo = updater.isDeviceOwner()
        val doInfo = TextView(this).apply {
            setTextIsSelectable(true)
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setPadding(0, (10 * dp).toInt(), 0, 0)
            text = if (isDo) {
                "Device owner: ACTIVE - updates install silently.\nLast install: " +
                    updater.lastInstallResult().ifBlank { "(none yet)" }
            } else {
                "Device owner: not set - each update needs one tap.\nTo make updates silent, run on a PC with USB debugging:\n" +
                    "adb shell dpm set-device-owner $packageName/com.vani.app.selfpatch.VaniAdminReceiver"
            }
        }
        box.addView(doInfo)

        val dlg = AlertDialog.Builder(this)
            .setTitle("GitHub Self-Patch Config")
            .setView(box)
            .setPositiveButton("Save & Sync") { _, _ ->
                updater.repo = repoIn.text.toString()
                updater.branch = branchIn.text.toString()
                updater.token = tokenIn.text.toString()
                uiPrefs.edit().putString("preview_file", engine.safeRel(previewIn.text.toString().trim())).apply()
                refreshStatus()
                notifyWorkspaceChanged()
                doSyncFromGitHub()
            }
            .setNegativeButton("Cancel", null)
        if (isDo) {
            dlg.setNeutralButton("Remove device owner") { _, _ ->
                val ok = updater.releaseDeviceOwner()
                flash(if (ok) "DEVICE OWNER REMOVED" else "NOT REMOVED", if (ok) "Updates need a tap again." else "Could not clear device owner.", if (ok) "ok" else "err", 3000)
            }
        }
        dlg.show()
    }

    private fun showLogDialog() {
            val recent = engine.getRecentLogs(40)
            val txt = if (recent.isEmpty()) "(log empty)" else recent.joinToString("\n")
        AlertDialog.Builder(this)
            .setTitle("SelfPatch Log")
            .setMessage(txt)
            .setPositiveButton("Copy Log") { _, _ ->
                copyText(txt)
                flash("COPIED", "Log copied to clipboard", "info", 1600)
            }
            .setNegativeButton("Close", null)
            .show()
    }
}