package com.vani.app.recorder

import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.vani.app.data.*
import com.vani.app.data.Target
import com.vani.app.executor.VaniAccessibilityService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Turns accessibility events into steps. Password fields are never recorded (neither value nor event).
 * The recorder ignores events from Vani itself and from the system UI.
 */
class Recorder(private val ownPackage: String) {
    private val _steps = MutableStateFlow<List<Step>>(emptyList())
    val steps: StateFlow<List<Step>> = _steps
    val active = MutableStateFlow(false)
    /** Set to the target package when recording ends, so the UI opens the review sheet. */
    val review = MutableStateFlow<String?>(null)
    var targetPackage: String? = null
    private var lastEventAt = 0L
    private var lastPkg: String? = null
    private var pendingText: Pair<Target, String>? = null
    private var lastScroll = 0L
    private var lastTap: Pair<String, Long>? = null

    fun start(pkg: String?) { targetPackage = pkg; _steps.value = emptyList(); lastEventAt = System.currentTimeMillis(); lastPkg = null; pendingText = null; active.value = true
            VaniAccessibilityService.instance?.recorder = ::onEvent }
        fun stop(): List<Step> { flushText(); active.value = false; VaniAccessibilityService.instance?.recorder = null; return cleanRecordedSteps(_steps.value) }

        private fun add(s: Step) {
            val now = System.currentTimeMillis()
            val gap = now - lastEventAt
            if (gap > 1200 && _steps.value.isNotEmpty()) _steps.value = _steps.value + Step(StepType.WAIT_UNTIL, value = "settled", timeoutMs = gap.coerceIn(1500, 8000))
            _steps.value = _steps.value + s; lastEventAt = now
        }

        /** Cleans raw recorded steps by trimming duplicates, resolving semantic targets, and converting literal text to variables. */
        fun cleanRecordedSteps(raw: List<Step>): List<Step> {
            val out = mutableListOf<Step>()
            var textVarIndex = 1
            for (s in raw) {
                when (s.type) {
                    StepType.TAP, StepType.LONG_PRESS -> {
                        val cleanTarget = s.target?.let { t ->
                            fun stable(x: String?) = x?.takeIf { it.isNotBlank() && it.length <= 40 && it.none(Char::isDigit) }
                            val txt = stable(t.text); val dsc = stable(t.contentDesc)
                            val named = txt != null || dsc != null
                            Target(
                                viewId = if (named) null else t.viewId, text = txt, contentDesc = dsc,
                                relX = if (named || t.viewId != null) null else t.relX, relY = if (named || t.viewId != null) null else t.relY,
                            )
                        }
                        out += s.copy(target = cleanTarget)
                    }
                    StepType.SET_TEXT -> {
                        val literal = s.value?.trim().orEmpty()
                        if (literal.isNotEmpty() && !literal.startsWith("{")) {
                            val varName = "input_$textVarIndex"
                            textVarIndex++
                            out += s.copy(value = "{$varName}")
                        } else {
                            out += s
                        }
                    }
                    else -> out += s
                }
            }
            while (out.lastOrNull()?.type == StepType.WAIT_UNTIL) out.removeAt(out.lastIndex)
            return out.filterIndexed { i, s -> !(s.type == StepType.WAIT_UNTIL && i > 0 && out[i - 1].type == StepType.WAIT_UNTIL) }
        }
    private fun flushText() { pendingText?.let { (t, v) -> add(Step(StepType.SET_TEXT, t, v)) }; pendingText = null }

    private fun targetOf(n: AccessibilityNodeInfo?, screenW: Int, screenH: Int): Target {
        if (n == null) return Target()
        val r = android.graphics.Rect(); n.getBoundsInScreen(r)
        return Target(viewId = n.viewIdResourceName, text = n.text?.toString()?.take(60), contentDesc = n.contentDescription?.toString()?.take(60),
            relX = if (screenW > 0) r.exactCenterX() / screenW else null, relY = if (screenH > 0) r.exactCenterY() / screenH else null)
    }

    fun onEvent(e: AccessibilityEvent) {
        if (!active.value) return
        val pkg = e.packageName?.toString() ?: return
        if (pkg == ownPackage || pkg == "com.android.systemui" || (targetPackage != null && pkg != targetPackage)) return
        val svc = VaniAccessibilityService.instance ?: return
        val dm = svc.resources.displayMetrics
        val src = e.source
        if (src?.isPassword == true) return            // never record password fields
        when (e.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> if (pkg != lastPkg) { flushText(); lastPkg = pkg; if (_steps.value.isEmpty() || _steps.value.last().type != StepType.LAUNCH || _steps.value.last().value != pkg) add(Step(StepType.LAUNCH, value = pkg)) }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                if (src == null) return
                val tt = targetOf(src, dm.widthPixels, dm.heightPixels)
                val key = "${tt.viewId}|${tt.text}|${tt.contentDesc}"
                val nowTap = System.currentTimeMillis()
                val prevTap = lastTap
                if (prevTap != null && prevTap.first == key && nowTap - prevTap.second < 350) return
                lastTap = key to nowTap
                flushText(); add(Step(StepType.TAP, tt))
            }
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> { if (src == null) return; flushText(); add(Step(StepType.LONG_PRESS, targetOf(src, dm.widthPixels, dm.heightPixels))) }
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                if (e.isPassword) return
                val t = targetOf(src, dm.widthPixels, dm.heightPixels).copy(text = null, contentDesc = src?.hintText?.toString())
                val prevPending = pendingText
                if (prevPending != null && prevPending.first.viewId != t.viewId) flushText()   // a different field started: keep the first one's text
                pendingText = t to (e.text?.joinToString("") ?: "")   // keep only the latest value
            }
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                val now = System.currentTimeMillis(); if (now - lastScroll < 800) return; lastScroll = now; flushText()
                if (e.scrollDeltaY == 0) return   // ignore horizontal and zero-movement scroll events (they are noise)
                val dir = if (e.scrollDeltaY < 0) "up" else "down"
                add(Step(StepType.SCROLL, value = dir))
            }
        }
    }
    // Swipes and the Back key are not delivered as accessibility events to services; they can be added manually in the review screen.
    fun replace(steps: List<Step>) { _steps.value = steps }
}
