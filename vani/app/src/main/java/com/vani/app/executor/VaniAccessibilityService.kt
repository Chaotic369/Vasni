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
        override val longClickable get() = n.isLongClickable
        override val checked: Boolean? get() = if (n.isCheckable) n.isChecked else null
        override val focused get() = n.isFocused
        override val enabled get() = n.isEnabled
        override val visible get() = n.isVisibleToUser
        override val showingHint get() = Build.VERSION.SDK_INT >= 26 && n.isShowingHintText
        override val canScrollFwd get() = n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }
        override val canScrollBack get() = n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD }
        override val canScrollUp get() = n.actionList.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id || it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD }
        override val canScrollDown get() = n.actionList.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id || it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }
        override val canScrollLeft get() = n.actionList.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id }
        override val canScrollRight get() = n.actionList.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id }
        override fun selectRange(start: Int, end: Int): Boolean {
            n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            return n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start); putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end) })
        }
        override fun copy() = n.performAction(AccessibilityNodeInfo.ACTION_COPY)
        override fun cut() = n.performAction(AccessibilityNodeInfo.ACTION_CUT)
        override fun paste() = n.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        private fun clickableAncestor(): AccessibilityNodeInfo? { var c: AccessibilityNodeInfo? = n; while (c != null && !c.isClickable) c = c.parent; return c }
        private fun longClickableAncestor(): AccessibilityNodeInfo? { var c: AccessibilityNodeInfo? = n; while (c != null && !c.isLongClickable) c = c.parent; return c }
        override fun click() = clickableAncestor()?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false
        override fun longClick() = (longClickableAncestor() ?: n).performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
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
            override fun pasteText(value: String): Boolean {
                val c = ctx ?: return false
                if (!ClipboardPaste.copy(c, value)) return false
                n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                val len = if (showingHint) 0 else (n.text?.length ?: 0)
                if (len > 0) {
                    n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len)
                    })
                }
                return n.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            }
            override fun imeEnter(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
    override fun scroll(forward: Boolean) = n.performAction(if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        override fun scrollDir(direction: String): Boolean {
            val specific = when (direction.lowercase()) {
                "down" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
                "up" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id
                "right" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
                "left" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
                else -> 0
            }
            if (specific != 0 && n.performAction(specific)) return true
            return scroll(direction.equals("down", true) || direction.equals("right", true))
        }
    }

    /** Merges multiple visible non-Vani windows (e.g. popup dialog / dropdown / split screen over the app) into one UiNode tree. */
    private class WindowCompositeNode(override val children: List<UiNode>, w: Int, h: Int) : UiNode {
        override val viewId: String? = null
        override val text: String? = null
        override val contentDesc: String? = null
        override val bounds = Bounds(0, 0, w, h)
        override val editable = false
        override val password = false
        override val scrollable = false
        override fun click() = false
        override fun longClick() = false
        override fun setText(value: String) = false
        override fun scroll(forward: Boolean) = false
    }

    class VaniAccessibilityService : AccessibilityService() {
        companion object {
            @Volatile var instance: VaniAccessibilityService? = null
            val connected get() = instance != null
        }
        private var lastDown = 0L
        private var lastUpDownCombo = 0L
        @Volatile var lastUiEventMs: Long = 0L
        @Volatile var recorder: ((AccessibilityEvent) -> Unit)? = null

        override fun onServiceConnected() { instance = this; VaniApp.get(this).overlay.attach(this) }
        override fun onUnbind(intent: Intent?): Boolean { instance = null; VaniApp.get(this).overlay.detach(); return super.onUnbind(intent) }
        override fun onInterrupt() {}
        override fun onAccessibilityEvent(e: AccessibilityEvent) {
            if (e.packageName?.toString() != packageName && (e.eventType and (
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                    AccessibilityEvent.TYPE_VIEW_SCROLLED or
                    AccessibilityEvent.TYPE_VIEW_CLICKED or
                    AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED or
                    AccessibilityEvent.TYPE_WINDOWS_CHANGED
                )) != 0) {
                lastUiEventMs = System.currentTimeMillis()
            }
            runCatching { recorder?.invoke(e) }
        }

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
            private fun realScreenSize(): Pair<Int, Int> {
                val wm = getSystemService(android.view.WindowManager::class.java)
                if (Build.VERSION.SDK_INT >= 30 && wm != null) {
                    val b = wm.currentWindowMetrics.bounds
                    if (b.width() > 0 && b.height() > 0) return b.width() to b.height()
                }
                val dm = android.util.DisplayMetrics()
                @Suppress("DEPRECATION") wm?.defaultDisplay?.getRealMetrics(dm)
                return if (dm.widthPixels > 0 && dm.heightPixels > 0) dm.widthPixels to dm.heightPixels
                else resources.displayMetrics.let { it.widthPixels to it.heightPixels }
            }

            private fun clampPt(x: Int, y: Int, w: Int, h: Int): Pair<Float, Float> =
                x.toFloat().coerceIn(1f, (w - 2).coerceAtLeast(1).toFloat()) to y.toFloat().coerceIn(1f, (h - 2).coerceAtLeast(1).toFloat())

            // Collect all visible non-Vani interactive windows (popups, dialogs, sheets, split-screen + app) topmost first; never drive Vani's own UI.
            override suspend fun root(): UiNode? {
                val (w, h) = realScreenSize()
                val roots = ArrayList<AccessibilityNodeInfo>()
                val active = rootInActiveWindow
                val winList = runCatching { windows }.getOrDefault(emptyList())
                val ordered = winList.filter { win ->
                    win.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION ||
                        win.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM
                }.sortedByDescending { it.layer }
                for (win in ordered) {
                    val r = runCatching { win.root }.getOrNull() ?: continue
                    if (r.packageName?.toString() == packageName) continue
                    if (win.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM) {
                        val rb = Rect(); win.getBoundsInScreen(rb)
                        if (rb.height() < h * 0.25f) continue   // skip thin status/nav bars
                    }
                    roots += r
                }
                if (roots.isEmpty() && active != null && active.packageName?.toString() != packageName) roots += active
                return when (roots.size) {
                    0 -> null
                    1 -> RealNode(roots[0], this@VaniAccessibilityService)
                    else -> WindowCompositeNode(roots.map { RealNode(it, this@VaniAccessibilityService) }, w, h)
                }
            }

            override suspend fun currentPackage(): String? {
                val activePkg = rootInActiveWindow?.packageName?.toString()
                if (activePkg != null && activePkg != packageName) return activePkg
                val topApp = runCatching {
                    windows.filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
                        .sortedByDescending { it.layer }
                        .firstNotNullOfOrNull { it.root?.packageName?.toString()?.takeIf { p -> p != packageName } }
                }.getOrNull()
                return topApp ?: activePkg
            }

            override suspend fun screenSize(): Pair<Int, Int> = realScreenSize()
                        override fun lastUiEventMs(): Long = this@VaniAccessibilityService.lastUiEventMs
                        override suspend fun keyboardTop(): Int {
                            val kb = runCatching {
                                windows.firstOrNull { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                            }.getOrNull() ?: return Int.MAX_VALUE
                            val r = Rect(); kb.getBoundsInScreen(r)
                            return if (r.height() > 50 && r.top > 0) r.top else Int.MAX_VALUE
                        }

            override suspend fun tapAt(x: Int, y: Int): Boolean {
                val (w, h) = realScreenSize()
                val (fx, fy) = clampPt(x, y, w, h)
                return gesture(Path().apply { moveTo(fx, fy) }, 70)
            }

            override suspend fun doubleTapAt(x: Int, y: Int): Boolean {
                val (w, h) = realScreenSize()
                val (fx, fy) = clampPt(x, y, w, h)
                if (!gesture(Path().apply { moveTo(fx, fy) }, 55)) return false
                delay(85)
                return gesture(Path().apply { moveTo(fx, fy) }, 55)
            }

            override suspend fun longPressAt(x: Int, y: Int): Boolean {
                val (w, h) = realScreenSize()
                val (fx, fy) = clampPt(x, y, w, h)
                return gesture(Path().apply { moveTo(fx, fy) }, 700)
            }

            override suspend fun holdAt(x: Int, y: Int, durationMs: Long): Boolean {
                val (w, h) = realScreenSize()
                val (fx, fy) = clampPt(x, y, w, h)
                return gesture(Path().apply { moveTo(fx, fy) }, durationMs.coerceIn(200, 10_000))
            }

            override suspend fun swipe(direction: String, gentle: Boolean): Boolean {
                val (w, h) = realScreenSize(); val p = Path()
                // Stay inside safe margins: away from top pull-to-refresh, bottom home bar, and left/right edge-back zones.
                val a = if (gentle) .35f else .24f; val b = if (gentle) .65f else .76f
                val hL = if (gentle) .22f else .18f; val hR = if (gentle) .78f else .82f
                when (direction) {
                    "up" -> { p.moveTo(w / 2f, h * b); p.lineTo(w / 2f, h * a) }
                    "down" -> { p.moveTo(w / 2f, h * a); p.lineTo(w / 2f, h * b) }
                    "left" -> { p.moveTo(w * hR, h / 2f); p.lineTo(w * hL, h / 2f) }
                    else -> { p.moveTo(w * hL, h / 2f); p.lineTo(w * hR, h / 2f) }
                }
                return gesture(p, 320)
            }

            override suspend fun back() = performGlobalAction(GLOBAL_ACTION_BACK)

            override suspend fun swipeBy(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
                val (w, h) = realScreenSize()
                val (fx1, fy1) = clampPt(x1, y1, w, h)
                val (fx2, fy2) = clampPt(x2, y2, w, h)
                return gesture(Path().apply { moveTo(fx1, fy1); lineTo(fx2, fy2) }, durationMs.coerceIn(60, 3500))
            }

            override suspend fun dragHold(x1: Int, y1: Int, x2: Int, y2: Int, holdMs: Long, moveMs: Long): Boolean =
                dragDrop(listOf(x1 to y1, x2 to y2), holdMs = holdMs, moveMs = moveMs, dropHoldMs = 220L)

            override suspend fun dragDrop(points: List<Pair<Int, Int>>, holdMs: Long, moveMs: Long, dropHoldMs: Long): Boolean {
                if (points.size < 2) return false
                val (w, h) = realScreenSize()
                val pts = points.map { (x, y) -> clampPt(x, y, w, h) }
                val moveDur = moveMs.coerceIn(120, 4000)
                // Plain drag/swipe with no lift-hold or drop-settle: dispatch as one smooth multi-point stroke.
                if (holdMs <= 0L && dropHoldMs <= 0L) {
                    val p = Path().apply { moveTo(pts[0].first, pts[0].second); for (i in 1 until pts.size) lineTo(pts[i].first, pts[i].second) }
                    return gesture(p, moveDur)
                }
                val ov = runCatching { VaniApp.get(this@VaniAccessibilityService).overlay }.getOrNull()
                ov?.setGesturePassThrough(true)
                return try {
                    val sx = pts.first().first; val sy = pts.first().second
                    val ex = pts.last().first; val ey = pts.last().second
                    var prev: GestureDescription.StrokeDescription? = null
                    var curX = sx; var curY = sy
                    // Phase 1: Lift / Hold stationary (< 1px jitter so touch slop is never broken).
                    if (holdMs > 0L) {
                        val hx = (sx + 0.2f).coerceAtMost((w - 2).toFloat())
                        val hold = GestureDescription.StrokeDescription(Path().apply { moveTo(sx, sy); lineTo(hx, sy) }, 0, holdMs.coerceIn(150, 5000), true)
                        if (!dispatchStrokesRaw(listOf(hold))) return false
                        prev = hold; curX = hx; curY = sy
                    }
                    // Phase 2: Smooth Move through all waypoints.
                    val movePath = Path().apply {
                        moveTo(curX, curY)
                        for (i in 1 until pts.size) lineTo(pts[i].first, pts[i].second)
                    }
                    val keepForDrop = dropHoldMs > 0L
                    val move = if (prev != null) prev.continueStroke(movePath, 0, moveDur, keepForDrop)
                        else GestureDescription.StrokeDescription(movePath, 0, moveDur, keepForDrop)
                    if (!dispatchStrokesRaw(listOf(move))) return false
                    // Phase 3: Settle-Hold at destination so folders, drop slots and reorder lists lock in before finger lift.
                    if (keepForDrop) {
                        val dx = (ex + 0.2f).coerceAtMost((w - 2).toFloat())
                        val drop = move.continueStroke(Path().apply { moveTo(ex, ey); lineTo(dx, ey) }, 0, dropHoldMs.coerceIn(80, 2000), false)
                        if (!dispatchStrokesRaw(listOf(drop))) return false
                    }
                    true
                } finally {
                    ov?.setGesturePassThrough(false)
                }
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

    private suspend fun dispatchStrokesRaw(strokes: List<GestureDescription.StrokeDescription>): Boolean = suspendCancellableCoroutine { c ->
            val b = GestureDescription.Builder(); strokes.forEach { b.addStroke(it) }
            val ok = dispatchGesture(b.build(), object : GestureResultCallback() {
                override fun onCompleted(d: GestureDescription?) { if (c.isActive) c.resume(true) }
                override fun onCancelled(d: GestureDescription?) { if (c.isActive) c.resume(false) }
            }, null)
            if (!ok && c.isActive) c.resume(false)
        }

        private suspend fun withPassThrough(block: suspend () -> Boolean): Boolean {
            val ov = runCatching { VaniApp.get(this).overlay }.getOrNull()
            ov?.setGesturePassThrough(true)
            return try { block() } finally { ov?.setGesturePassThrough(false) }
        }

        private suspend fun gestureMulti(paths: List<Path>, durMs: Long): Boolean = withPassThrough {
            dispatchStrokesRaw(paths.map { GestureDescription.StrokeDescription(it, 0, durMs) })
        }

        /** Dispatches ready-made strokes as one gesture (used for continued strokes). */
        private suspend fun gestureStrokes(strokes: List<GestureDescription.StrokeDescription>): Boolean = withPassThrough {
            dispatchStrokesRaw(strokes)
        }

        private suspend fun gesture(path: Path, durMs: Long): Boolean = withPassThrough {
            dispatchStrokesRaw(listOf(GestureDescription.StrokeDescription(path, 0, durMs)))
        }
}
