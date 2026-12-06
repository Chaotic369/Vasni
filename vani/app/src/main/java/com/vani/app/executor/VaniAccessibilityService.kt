package com.vani.app.executor

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.vani.app.VaniApp
import kotlinx.coroutines.*
import kotlin.coroutines.resume

/** Wraps AccessibilityNodeInfo as UiNode. Children are read lazily. */
class RealNode(private val n: AccessibilityNodeInfo, private val ctx: Context? = null) : UiNode {
    override val viewId get() = n.viewIdResourceName
    override val text get() = n.text?.toString()
    override val contentDesc get() = n.contentDescription?.toString()
    override val bounds: Bounds get() { val r = Rect(); n.getBoundsInScreen(r); return Bounds(r.left, r.top, r.right, r.bottom) }
    override val editable get() = n.isEditable
    override val password get() = n.isPassword
    override val scrollable get() = n.isScrollable
    override val children: List<UiNode> get() = (0 until n.childCount).mapNotNull { n.getChild(it)?.let { c -> RealNode(c, ctx) } }
    override val className get() = n.className?.toString()
    override val clickable get() = n.isClickable
    override val checked: Boolean? get() = if (n.isCheckable) n.isChecked else null
    override val focused get() = n.isFocused
    override val enabled get() = n.isEnabled
    override val visible get() = n.isVisibleToUser
    override val showingHint get() = Build.VERSION.SDK_INT >= 26 && n.isShowingHintText
    override val canScrollFwd get() = n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }
    override val canScrollBack get() = n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD }
    override fun selectRange(start: Int, end: Int): Boolean {
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        return n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start); putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end) })
    }
    override fun copy() = n.performAction(AccessibilityNodeInfo.ACTION_COPY)
    override fun cut() = n.performAction(AccessibilityNodeInfo.ACTION_CUT)
    override fun paste() = n.performAction(AccessibilityNodeInfo.ACTION_PASTE)
    private fun clickableAncestor(): AccessibilityNodeInfo? { var c: AccessibilityNodeInfo? = n; while (c != null && !c.isClickable) c = c.parent; return c }
    override fun click() = clickableAncestor()?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false
    override fun longClick() = n.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
    override fun setText(value: String): Boolean {
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        n.performAction(AccessibilityNodeInfo.ACTION_CLICK) // some fields (browser address bars) only accept text once tapped into
        val b = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
        if (n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)) return true
        // Fallback: clipboard paste, for fields that refuse ACTION_SET_TEXT.
        val c = ctx ?: return false
        if (!ClipboardPaste.copy(c, value)) return false
        n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, n.text?.length ?: 0)
        })
        return n.performAction(AccessibilityNodeInfo.ACTION_PASTE)
    }
    override fun imeEnter(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
    override fun scroll(forward: Boolean) = n.performAction(if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
}

class VaniAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile var instance: VaniAccessibilityService? = null
        val connected get() = instance != null
    }
    private var lastDown = 0L
    private var lastUpDownCombo = 0L
    @Volatile var recorder: ((AccessibilityEvent) -> Unit)? = null

    override fun onServiceConnected() { instance = this; VaniApp.get(this).overlay.attach(this) }
    override fun onUnbind(intent: Intent?): Boolean { instance = null; VaniApp.get(this).overlay.detach(); return super.onUnbind(intent) }
    override fun onInterrupt() {}
    override fun onAccessibilityEvent(e: AccessibilityEvent) { recorder?.invoke(e) }

    /** Volume-key triggers. Power button cannot be observed by any third-party app. */
    override fun onKeyEvent(ev: KeyEvent): Boolean {
        if (ev.action != KeyEvent.ACTION_DOWN) return false
        val app = VaniApp.get(this); val p = app.latestPrefs
        val now = System.currentTimeMillis()
        if (ev.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && p.volumeDoubleDown) {
            if (now - lastDown < 450) { lastDown = 0; app.live.trigger("Volume Down ×2"); return true }
            lastDown = now
        }
        if (p.volumeUpDown && (ev.keyCode == KeyEvent.KEYCODE_VOLUME_UP || ev.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            if (now - lastUpDownCombo < 350 && ev.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) { lastUpDownCombo = 0; app.live.trigger("Volume Up + Down"); return true }
            if (ev.keyCode == KeyEvent.KEYCODE_VOLUME_UP) lastUpDownCombo = now
        }
        return false
    }

    fun driver(): ScreenDriver = object : ScreenDriver {
        // Never drive Vani's own window: text and taps meant for another app must not land in Vani's own UI.
                override suspend fun root(): UiNode? = rootInActiveWindow?.takeIf { it.packageName?.toString() != packageName }?.let { RealNode(it, this@VaniAccessibilityService) }
        override suspend fun currentPackage(): String? = rootInActiveWindow?.packageName?.toString()
        override suspend fun screenSize(): Pair<Int, Int> = resources.displayMetrics.let { it.widthPixels to it.heightPixels }
        override suspend fun tapAt(x: Int, y: Int) = gesture(Path().apply { moveTo(x.toFloat(), y.toFloat()) }, 60)
                override suspend fun longPressAt(x: Int, y: Int) = gesture(Path().apply { moveTo(x.toFloat(), y.toFloat()) }, 700)
                override suspend fun holdAt(x: Int, y: Int, durationMs: Long) = gesture(Path().apply { moveTo(x.toFloat(), y.toFloat()) }, durationMs.coerceIn(200, 10_000))
        override suspend fun swipe(direction: String, gentle: Boolean): Boolean {
            val (w, h) = screenSize(); val p = Path()
                        // gentle (used by scroll): stay in the middle band, away from the top edge (pull-to-refresh) and the bottom gesture bar
                        val a = if (gentle) .35f else .25f; val b = if (gentle) .65f else .75f
            when (direction) {
                "up" -> { p.moveTo(w / 2f, h * b); p.lineTo(w / 2f, h * a) }
                                "down" -> { p.moveTo(w / 2f, h * a); p.lineTo(w / 2f, h * b) }
                "left" -> { p.moveTo(w * .8f, h / 2f); p.lineTo(w * .2f, h / 2f) }
                else -> { p.moveTo(w * .2f, h / 2f); p.lineTo(w * .8f, h / 2f) }
            }
            return gesture(p, 300)
        }
        override suspend fun back() = performGlobalAction(GLOBAL_ACTION_BACK)
        override suspend fun swipeBy(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) =
            gesture(Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }, durationMs.coerceIn(60, 3000))
        override suspend fun dragHold(x1: Int, y1: Int, x2: Int, y2: Int, holdMs: Long, moveMs: Long): Boolean {
            // Stroke 1 keeps the finger down in place (a long press); stroke 2 continues from there and moves to the target.
            val holdEndX = x1 + 1f
            val hold = GestureDescription.StrokeDescription(Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(holdEndX, y1.toFloat()) }, 0, holdMs.coerceIn(150, 5000), true)
            // Android contract: a stroke with willContinue=true ends its gesture with the finger still down, and the continuation
            // goes out as a SEPARATE gesture dispatched after the first one completes (never in the same gesture).
            if (!gestureStrokes(listOf(hold))) return false
            val move = hold.continueStroke(Path().apply { moveTo(holdEndX, y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }, 0, moveMs.coerceIn(150, 3000), false)
            return gestureStrokes(listOf(move))
        }
        override suspend fun pinch(zoomIn: Boolean, cx: Int, cy: Int, span: Int, durationMs: Long): Boolean {
            val (w, h) = screenSize()
            val far = span / 2f; val near = (span * 0.08f).coerceAtLeast(24f)
            val (r0, r1) = if (zoomIn) near to far else far to near
            val k = 0.7071f   // diagonal fingers
            fun px(v: Float) = v.coerceIn(8f, w - 8f)
            fun py(v: Float) = v.coerceIn(8f, h - 8f)
            val a = Path().apply { moveTo(px(cx - r0 * k), py(cy + r0 * k)); lineTo(px(cx - r1 * k), py(cy + r1 * k)) }
            val b = Path().apply { moveTo(px(cx + r0 * k), py(cy - r0 * k)); lineTo(px(cx + r1 * k), py(cy - r1 * k)) }
            return gestureMulti(listOf(a, b), durationMs.coerceIn(150, 2000))
        }
        override suspend fun global(action: String): Boolean {
            val a = when (action.trim().lowercase().replace(' ', '_')) {
                "home" -> GLOBAL_ACTION_HOME; "back" -> GLOBAL_ACTION_BACK; "recents" -> GLOBAL_ACTION_RECENTS
                "notifications" -> GLOBAL_ACTION_NOTIFICATIONS; "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS; "power_dialog" -> GLOBAL_ACTION_POWER_DIALOG
                "split_screen" -> GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN
                "lock_screen", "screen_off" -> if (Build.VERSION.SDK_INT >= 28) GLOBAL_ACTION_LOCK_SCREEN else return false
                "screenshot" -> if (Build.VERSION.SDK_INT >= 28) GLOBAL_ACTION_TAKE_SCREENSHOT else return false
                "dismiss_shade" -> if (Build.VERSION.SDK_INT >= 31) GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE else return false
                "all_apps" -> if (Build.VERSION.SDK_INT >= 32) GLOBAL_ACTION_ACCESSIBILITY_ALL_APPS else return false
                else -> return false
            }
            return performGlobalAction(a)
        }
        override suspend fun system(key: String, value: String) = SystemControl.run(this@VaniAccessibilityService, this, key, value)
        override suspend fun ocrLines(): List<OcrLine> { val bmp = ScreenOcr.screenshot(this@VaniAccessibilityService) ?: return emptyList(); return ScreenOcr.lines(bmp) }
        override suspend fun deviceInfo(): String {
            val pm = getSystemService(android.os.PowerManager::class.java); val km = getSystemService(android.app.KeyguardManager::class.java)
            val kb = windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            val bat = getSystemService(android.os.BatteryManager::class.java)?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
            // No per-window root fetch here: this line is built for every screen read and each fetch is a slow cross-process call.
            return "screen=${if (pm.isInteractive) "on" else "off"} locked=${if (km.isKeyguardLocked) "yes" else "no"} keyboard=${if (kb) "open" else "closed"} battery=${bat ?: "?"}%"
        }
        override suspend fun launch(packageName: String): Boolean {
            val i = packageManager.getLaunchIntentForPackage(packageName) ?: return false
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            return runCatching { startActivity(i); true }.getOrDefault(false)
        }
        override suspend fun launchAlt(packageName: String): Boolean {
            val i = packageManager.getLaunchIntentForPackage(packageName) ?: return false
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            return runCatching {
                val pi = android.app.PendingIntent.getActivity(this@VaniAccessibilityService, 0, i, android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
                if (Build.VERSION.SDK_INT >= 34) {
                    val o = android.app.ActivityOptions.makeBasic().setPendingIntentBackgroundActivityStartMode(android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                    pi.send(this@VaniAccessibilityService, 0, null, null, null, null, o.toBundle())
                } else pi.send()
                true
            }.getOrDefault(false)
        }
        override suspend fun pause(ms: Long) = delay(ms)
        override val turbo: Boolean get() = VaniApp.get(this@VaniAccessibilityService).latestPrefs.turboSteps
        override suspend fun settle(ms: Long) = if (turbo) delay((ms / 5).coerceAtLeast(20)) else delay(ms)

        override suspend fun submit(): Boolean {
            val root = rootInActiveWindow ?: return tapKeyboardAction()
            // 1) the keyboard's own Enter/Search action on the focused field
            val field = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (field != null && RealNode(field, this@VaniAccessibilityService).imeEnter()) return true
            // 2) an on-screen Search / Go button
            val labels = listOf("Search", "Go", "Done")
            for (l in labels) {
                val hit = root.findAccessibilityNodeInfosByText(l)?.firstOrNull { (it.isClickable || it.parent?.isClickable == true) && (it.text?.toString().equals(l, true) || it.contentDescription?.toString().equals(l, true)) }
                if (hit != null && RealNode(hit, this@VaniAccessibilityService).click()) return true
            }
            // 3) last resort: tap where the keyboard's action key normally sits
            return tapKeyboardAction()
        }
        override suspend fun openUrl(url: String, packageName: String?) = IntentBypass.openUrl(this@VaniAccessibilityService, url, packageName)
        override suspend fun webSearch(query: String, packageName: String?) = IntentBypass.searchWeb(this@VaniAccessibilityService, query, packageName)
        override suspend fun ocrFind(label: String) = ScreenOcr.find(this@VaniAccessibilityService, label)

        private suspend fun tapKeyboardAction(): Boolean {
                    // Only when a keyboard is really on screen; otherwise this blind tap lands on the app's bottom-right (tabs, reload, nav buttons).
                    if (windows.none { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }) return false
            val (w, h) = screenSize()
            return tapAt((w * 0.91f).toInt(), (h * 0.95f).toInt())
        }
    }

    private suspend fun gestureMulti(paths: List<Path>, durMs: Long): Boolean = suspendCancellableCoroutine { c ->
        val b = GestureDescription.Builder()
        paths.forEach { b.addStroke(GestureDescription.StrokeDescription(it, 0, durMs)) }
        val ok = dispatchGesture(b.build(), object : GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) { if (c.isActive) c.resume(true) }
            override fun onCancelled(d: GestureDescription?) { if (c.isActive) c.resume(false) }
        }, null)
        if (!ok && c.isActive) c.resume(false)
    }

    /** Dispatches ready-made strokes as one gesture (used for continued strokes). */
    private suspend fun gestureStrokes(strokes: List<GestureDescription.StrokeDescription>): Boolean = suspendCancellableCoroutine { c ->
        val b = GestureDescription.Builder(); strokes.forEach { b.addStroke(it) }
        val ok = dispatchGesture(b.build(), object : GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) { if (c.isActive) c.resume(true) }
            override fun onCancelled(d: GestureDescription?) { if (c.isActive) c.resume(false) }
        }, null)
        if (!ok && c.isActive) c.resume(false)
    }

    private suspend fun gesture(path: Path, durMs: Long): Boolean = suspendCancellableCoroutine { c ->
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, durMs)).build()
        val ok = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) { if (c.isActive) c.resume(true) }
            override fun onCancelled(d: GestureDescription?) { if (c.isActive) c.resume(false) }
        }, null)
        if (!ok && c.isActive) c.resume(false)
    }
}
