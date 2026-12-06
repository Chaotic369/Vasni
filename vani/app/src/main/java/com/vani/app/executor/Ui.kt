package com.vani.app.executor

import com.vani.app.data.Step
import com.vani.app.data.StepType
import com.vani.app.data.Target

data class Bounds(val l: Int, val t: Int, val r: Int, val b: Int) {
    val cx get() = (l + r) / 2
    val cy get() = (t + b) / 2
    val area get() = (r - l).coerceAtLeast(0).toLong() * (b - t).coerceAtLeast(0).toLong()
    /** Clips bounds to the visible screen so partially off-screen cards still tap inside the viewport. */
    fun clip(w: Int, h: Int): Bounds {
        val nl = l.coerceIn(0, w); val nt = t.coerceIn(0, h)
        val nr = r.coerceIn(0, w); val nb = b.coerceIn(0, h)
        return if (nr > nl && nb > nt) Bounds(nl, nt, nr, nb) else this
    }
}

/** Abstraction over AccessibilityNodeInfo so the executor can be tested with a fake tree. */
interface UiNode {
    val viewId: String?
    val text: String?
    val contentDesc: String?
    val bounds: Bounds
    val editable: Boolean
    val password: Boolean
    val scrollable: Boolean
    val children: List<UiNode>
    val className: String? get() = null
    val clickable: Boolean get() = false
    val longClickable: Boolean get() = false
    /** null = not a checkable control. */
    val checked: Boolean? get() = null
    val focused: Boolean get() = false
    val enabled: Boolean get() = true
    val visible: Boolean get() = true
    /** The text shown is only the field's hint (the field is empty). */
    val showingHint: Boolean get() = false
    val canScrollFwd: Boolean get() = scrollable
    val canScrollBack: Boolean get() = scrollable
    val canScrollUp: Boolean get() = canScrollBack
    val canScrollDown: Boolean get() = canScrollFwd
    val canScrollLeft: Boolean get() = false
    val canScrollRight: Boolean get() = false
    fun selectRange(start: Int, end: Int): Boolean = false
    fun copy(): Boolean = false
    fun cut(): Boolean = false
    fun paste(): Boolean = false
    fun click(): Boolean
        fun longClick(): Boolean
        fun setText(value: String): Boolean
        /** Clipboard-paste fallback for React/Angular/WebView inputs that ignore ACTION_SET_TEXT. */
        fun pasteText(value: String): Boolean = false
        fun scroll(forward: Boolean): Boolean
    /** Directional scroll (up/down/left/right); falls back to forward/backward. */
    fun scrollDir(direction: String): Boolean = scroll(direction == "down" || direction == "right")
    /** Fires the keyboard's Enter/Search action on this field (Android 11+). */
    fun imeEnter(): Boolean = false
}

interface ScreenDriver {
    suspend fun root(): UiNode?
    suspend fun currentPackage(): String?
    suspend fun screenSize(): Pair<Int, Int>
    suspend fun tapAt(x: Int, y: Int): Boolean
        suspend fun doubleTapAt(x: Int, y: Int): Boolean = tapAt(x, y) && tapAt(x, y)
        suspend fun longPressAt(x: Int, y: Int): Boolean
        suspend fun holdAt(x: Int, y: Int, durationMs: Long = 700): Boolean = longPressAt(x, y)
        suspend fun swipe(direction: String, gentle: Boolean = false): Boolean
        suspend fun back(): Boolean
        suspend fun launch(packageName: String): Boolean
        /** Second way to open an app when [launch] did not bring it to the front (some phones ignore plain startActivity from a service). */
        suspend fun launchAlt(packageName: String): Boolean = false
        suspend fun pause(ms: Long)
        /** Fixed settle pause after an action. Turbo mode shortens it; polling loops and explicit Wait steps keep using [pause]. */
        suspend fun settle(ms: Long) = pause(ms)
        /** Turbo steps: skip the wait-for-screen-to-go-still after each action. */
        val turbo: Boolean get() = false
        /** Timestamp of the last external accessibility UI event (0 if unavailable). */
                fun lastUiEventMs(): Long = 0L
                /** Top Y pixel of the visible soft keyboard window, or Int.MAX_VALUE when closed. */
                suspend fun keyboardTop(): Int = Int.MAX_VALUE
                /** Indexed, role-tagged text view of the screen for the AI (see [ScreenReader]). */
        suspend fun snapshot(): String = ScreenReader.describe(this)
        /** Two-finger gesture around (cx, cy). zoomIn = fingers move apart. */
        suspend fun pinch(zoomIn: Boolean, cx: Int, cy: Int, span: Int, durationMs: Long = 450): Boolean = false
        /** Straight finger drag; short durations behave like a fling. */
        suspend fun swipeBy(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean = false
        /** Long-press at (x1,y1) for [holdMs], then drag to (x2,y2) over [moveMs]: the gesture that picks up an item for drag and drop. */
        suspend fun dragHold(x1: Int, y1: Int, x2: Int, y2: Int, holdMs: Long, moveMs: Long): Boolean = false
        /** Full lift -> multi-waypoint drag -> settle-drop gesture. */
        suspend fun dragDrop(points: List<Pair<Int, Int>>, holdMs: Long = 0L, moveMs: Long = 450L, dropHoldMs: Long = 0L): Boolean {
            if (points.size < 2) return false
            val (x1, y1) = points.first(); val (x2, y2) = points.last()
            return if (holdMs > 0) dragHold(x1, y1, x2, y2, holdMs, moveMs) else swipeBy(x1, y1, x2, y2, moveMs)
        }
        /** home, back, recents, notifications, quick_settings, power_dialog, lock_screen, screenshot, split_screen, all_apps, dismiss_shade */
        suspend fun global(action: String): Boolean = false
        /** System settings and device controls (brightness, volume, flashlight, wifi...). Returns a note; throws [StepFailure]. */
        suspend fun system(key: String, value: String): String = throw StepFailure("System control is not available here")
        /** One line: screen on/off, locked, keyboard, battery, open windows. */
        suspend fun deviceInfo(): String = ""
        /** Screenshot + OCR lines (for canvas / game / video screens that have no accessibility nodes). */
        suspend fun ocrLines(): List<OcrLine> = emptyList()
        /** Presses Enter/Search: IME action on the focused field, then a search/go button, then a tap near the keyboard's action key. */
        suspend fun submit(): Boolean = false
        suspend fun openUrl(url: String, packageName: String? = null): Boolean = false
        suspend fun webSearch(query: String, packageName: String? = null): Boolean = false
        /** Screenshot + OCR lookup of visible text; returns its centre in screen pixels, or null. */
        suspend fun ocrFind(label: String): Pair<Int, Int>? = null
    }

data class OcrLine(val text: String, val cx: Int, val cy: Int)

fun com.vani.app.data.Target?.isSet(): Boolean = this != null && (!viewId.isNullOrBlank() || !text.isNullOrBlank() || !contentDesc.isNullOrBlank() || (relX != null && relY != null))

fun UiNode.walk(): Sequence<UiNode> = sequence { yield(this@walk); for (c in children) yieldAll(c.walk()) }

fun UiNode.signature(): Int = walk().fold(17) { h, n -> 31 * h + (n.text ?: "").hashCode() + 7 * (n.viewId ?: "").hashCode() + n.bounds.hashCode() + 13 * (n.contentDesc ?: "").hashCode() + 3 * (n.checked?.hashCode() ?: 0) }

data class Match(val node: UiNode?, val x: Int, val y: Int, val how: String)

object NodeFinder {
    /** viewId -> exact text/desc -> partial text/desc -> relative position, always preferring visible on-screen interactive nodes. */
    fun find(root: UiNode, t: Target, screen: Pair<Int, Int>): Match? {
        val (w, h) = screen
        val all = root.walk().toList()
        fun onScreen(n: UiNode) = n.visible && n.bounds.r > n.bounds.l && n.bounds.b > n.bounds.t && n.bounds.r > 0 && n.bounds.l < w && n.bounds.b > 0 && n.bounds.t < h
        fun pick(cands: List<UiNode>): UiNode? = cands.minWithOrNull(compareBy(
            { if (onScreen(it)) 0 else if (it.visible) 1 else 2 },
            { if (it.enabled) 0 else 1 },
            { if (it.clickable || it.editable || it.checked != null || it.longClickable) 0 else 1 },
            { if (it.bounds.area > 0) it.bounds.area else Long.MAX_VALUE },
        ))
        fun toMatch(n: UiNode, how: String): Match {
            val c = n.bounds.clip(w, h)
            return Match(n, c.cx, c.cy, how)
        }
        t.viewId?.takeIf { it.isNotBlank() }?.let { id ->
            val short = id.substringAfter(":id/")
            pick(all.filter { it.viewId == id }) ?: pick(all.filter { n -> n.viewId?.endsWith(":id/$short") == true })
        }?.let { return toMatch(it, "view id") }

        val txt = t.text?.takeIf { it.isNotBlank() }
        val desc = t.contentDesc?.takeIf { it.isNotBlank() }
        // Exact matches across text and description win before any substring match (so desc="Search" beats text="Search settings").
        if (txt != null) pick(all.filter { it.text.equals(txt, true) })?.let { return toMatch(it, "text") }
        if (desc != null) pick(all.filter { it.contentDesc.equals(desc, true) })?.let { return toMatch(it, "description") }
        if (txt != null) {
            (pick(all.filter { it.text?.startsWith(txt, true) == true }) ?: pick(all.filter { it.text?.contains(txt, true) == true }))
                ?.let { return toMatch(it, "text") }
        }
        if (desc != null) {
            (pick(all.filter { it.contentDesc?.startsWith(desc, true) == true }) ?: pick(all.filter { it.contentDesc?.contains(desc, true) == true }))
                ?.let { return toMatch(it, "description") }
        }
        if (t.relX != null && t.relY != null) {
            val x = (t.relX * w).toInt().coerceIn(1, (w - 2).coerceAtLeast(1))
            val y = (t.relY * h).toInt().coerceIn(1, (h - 2).coerceAtLeast(1))
            val under = all.filter { it.visible && it.bounds.l <= x && x <= it.bounds.r && it.bounds.t <= y && y <= it.bounds.b }
            // Smallest visible node under the point (a hidden or off-screen node behind it must never win).
            val hit = under.filter { it.clickable || it.checked != null || it.editable || it.longClickable }.minByOrNull { it.bounds.area }
                ?: under.minByOrNull { it.bounds.area }
            return Match(hit, x, y, "position")
        }
        return null
    }
}

sealed interface StepEvent {
    data class Started(val index: Int, val step: Step, val label: String) : StepEvent
    data class Done(val index: Int, val note: String) : StepEvent
    data class Failed(val index: Int, val message: String) : StepEvent
    data object Finished : StepEvent
}

fun describeStep(s: Step): String = when (s.type) {
    StepType.LAUNCH -> "Launch ${s.value}"
    StepType.TAP -> "Tap ${s.target?.describe()}"
    StepType.LONG_PRESS -> "Long-press ${s.target?.describe()}"
    StepType.HOLD -> "Hold ${s.target?.describe()} (${s.holdMs} ms)"
    // never echo text into the log: it may be a secret
    StepType.SET_TEXT -> "Type text into ${s.target?.describe()} (${s.value?.length ?: 0} chars)"
    StepType.SCROLL -> "Scroll ${s.value}${s.mode?.let { " ($it)" } ?: ""}"
    StepType.SWIPE -> "Swipe ${s.value}"
    StepType.BACK -> "Press Back"
    StepType.WAIT -> "Wait ${s.value} ms"
    StepType.WAIT_UNTIL -> "Wait until \"${s.value}\""
    StepType.IF_PRESENT -> "If present \"${s.value}\""
    StepType.ON_ERROR -> "On error -> ${s.value}"
    StepType.AI_STEP -> "AI step: \"${s.value}\""
    StepType.SUBMIT -> "Press Enter / Search"
    StepType.OPEN_URL -> "Open ${s.value}"
    StepType.WEB_SEARCH -> "Search the web for \"${s.value}\""
        StepType.IF -> "If ${s.value}"
        StepType.ELSE -> "Else"
        StepType.END_IF -> "End if"
        StepType.LOOP -> "Repeat ${s.value} times"
        StepType.END_LOOP -> "End repeat"
        StepType.END -> "End (stop action)"
        StepType.SET_VAR -> "Set variable ${s.value}"
        StepType.PINCH -> "Pinch ${if (s.value == "out") "out (zoom out)" else "in (zoom in)"}"
        StepType.SELECT_TEXT -> "Text: ${s.value ?: "all"}"
        StepType.GLOBAL -> "System: ${s.value}"
        StepType.SYSTEM -> "Setting: ${s.value}"
}
