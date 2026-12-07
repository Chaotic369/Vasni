package com.vani.app.executor

import com.vani.app.data.InputTemplate
import com.vani.app.data.Step
import com.vani.app.data.StepType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.system.measureTimeMillis

/** [acted] = the gesture/click WAS delivered (it just had no visible effect), so it must never be repeated automatically. */
class StepFailure(message: String, val acted: Boolean = false) : Exception(message)

/** Runs steps through a [ScreenDriver]. Cancelling the calling coroutine aborts immediately (Stop button). */
class StepExecutor(
    private val driver: ScreenDriver,
    private val pollMs: Long = 100,
    /** How long the screen must stay unchanged after an action before the next step runs. Skill replays use less. */
    private val settleStableMs: Long = 250,
    private val aiStepRunner: (suspend (goal: String, screenSnapshot: String) -> Boolean)? = null,
        /** Live mode sets this to false: a tap that left the screen unchanged is reported as a note, not a failure (many pages never change their accessibility tree). */
        private val failOnNoEffect: Boolean = true,
        /** Called with the element a TAP / HOLD / SET_TEXT really hit; Live mode uses it to learn reliable targets. */
        private val onResolved: (suspend (Step, Match) -> Unit)? = null,
) {

    /** @return null on success, otherwise the failure message. */
    suspend fun run(steps: List<Step>, inputs: Map<String, String>, onEvent: (StepEvent) -> Unit = {}): String? {
        val vars = inputs.toMutableMap()
        val missing = InputTemplate.missing(steps, vars)
        if (missing.isNotEmpty()) return "Missing inputs: ${missing.joinToString()}"
        var skipNextOnFalse = false
        var errorPolicy = "abort"
        // Control blocks: match every opener with its closer once before running.
                val endIfAt = HashMap<Int, Int>(); val elseAt = HashMap<Int, Int>(); val elseOwner = HashMap<Int, Int>()
                val loopEnd = HashMap<Int, Int>(); val loopStart = HashMap<Int, Int>(); val counters = HashMap<Int, Int>()
                val openers = ArrayDeque<Int>()
                steps.forEachIndexed { i, s ->
                    when (s.type) {
                        StepType.IF, StepType.LOOP -> openers.addLast(i)
                        StepType.ELSE -> openers.lastOrNull()?.let { elseAt[it] = i; elseOwner[i] = it }
                        StepType.END_IF -> openers.removeLastOrNull()?.let { endIfAt[it] = i }
                        StepType.END_LOOP -> openers.removeLastOrNull()?.let { loopEnd[it] = i; loopStart[i] = it }
                        else -> {}
                    }
                }
                var idx = 0
                while (idx < steps.size) {
            currentCoroutineContext().ensureActive()
            val raw = steps[idx]
            if (skipNextOnFalse) {
                skipNextOnFalse = false
                idx++
                continue
            }
            when (raw.type) {
                            StepType.IF -> {
                                if (conditionHolds(raw.value.orEmpty(), vars)) { idx++ } else { idx = (elseAt[idx] ?: endIfAt[idx] ?: idx) + 1 }
                                continue
                            }
                            StepType.ELSE -> { idx = (endIfAt[elseOwner[idx] ?: idx] ?: idx) + 1; continue }
                            StepType.END_IF -> { idx++; continue }
                            StepType.LOOP -> {
                                val done = counters.getOrDefault(idx, 0)
                                val times = raw.value?.trim()?.toIntOrNull() ?: 1
                                if (done >= times) { counters.remove(idx); idx = (loopEnd[idx] ?: idx) + 1 }
                                else { counters[idx] = done + 1; idx++ }
                                continue
                            }
                            StepType.END_LOOP -> { idx = loopStart[idx] ?: (idx + 1); continue }
                            StepType.END -> { onEvent(StepEvent.Finished); return null }
                            StepType.SET_VAR -> {
                                val kv = raw.value.orEmpty().split("=", limit = 2)
                                if (kv.size == 2 && kv[0].isNotBlank()) vars[kv[0].trim()] = kv[1].trim()
                                idx++; continue
                            }
                            else -> {}
                        }
                        val step = InputTemplate.apply(raw, vars)
                        onEvent(StepEvent.Started(idx, step, describeStep(step)))
                        try {
                            val note = runStep(
                                step = step,
                                vars = vars,
                                onSetSkipNext = { nextSkip -> skipNextOnFalse = nextSkip },
                                onSetErrorPolicy = { policy -> errorPolicy = policy },
                            )
                            val want = step.pkgAfter
                            if (!want.isNullOrBlank()) {
                                var waited = 0L
                                while (driver.currentPackage() != want && waited < 2500L) { driver.pause(150); waited += 150 }
                                val now = driver.currentPackage()
                                if (now != want) throw StepFailure("After this step $want should be in front but ${now ?: "another screen"} is. It did not end where it did when it was learned.", acted = true)
                            }
                            onEvent(StepEvent.Done(idx, note))
            } catch (e: CancellationException) {
                throw e
            } catch (e: StepFailure) {
                onEvent(StepEvent.Failed(idx, e.message ?: "Step failed"))
                if (errorPolicy == "continue" || errorPolicy == "skip_next") {
                    if (errorPolicy == "skip_next") skipNextOnFalse = true
                    idx++
                    continue
                }
                onEvent(StepEvent.Finished)
                return "Step ${idx + 1} (${step.type.label}) failed: ${e.message}"
            }
            idx++
        }
        onEvent(StepEvent.Finished)
        return null
    }

    /** IF conditions: "text" = visible on screen, "!text" = not visible, "name=value" = variable check. */
        private suspend fun conditionHolds(cond: String, vars: Map<String, String>): Boolean {
            val c = cond.trim()
            if (c.isEmpty()) return false
            if (c.contains('=') && !c.startsWith("!")) {
                val (k, v) = c.split("=", limit = 2).map { it.trim() }
                return vars[k] == v
            }
            val neg = c.startsWith("!")
            val q = c.removePrefix("!").trim()
            val root = driver.root()
            val visible = root != null && root.walk().any { n -> (n.text?.contains(q, true) == true) || (n.contentDesc?.contains(q, true) == true) }
            return if (neg) !visible else visible
        }

        /** Runs one step with retries and self-healing fallback; used by the per-step Test button. */
        suspend fun runStep(
            step: Step,
            vars: MutableMap<String, String> = mutableMapOf(),
            onSetSkipNext: (Boolean) -> Unit = {},
            onSetErrorPolicy: (String) -> Unit = {},
        ): String {
            var last = "unknown error"
                        var acted = false
            repeat(step.retries.coerceAtLeast(0) + 1) { attempt ->
                currentCoroutineContext().ensureActive()
                try { return attemptStep(step, vars, onSetSkipNext, onSetErrorPolicy) } catch (e: StepFailure) { last = e.message ?: last; acted = e.acted }
                                if (acted) throw StepFailure(last, true)   // the tap/swipe/back already happened: repeating it would double-tap or go back twice
                if (attempt < step.retries) driver.settle(400)
            }
            // Self-healing attempt: if targeting a missing node, search by label across all screen text
            val t = step.target
            val label = t?.text?.takeIf { it.isNotBlank() } ?: t?.contentDesc?.takeIf { it.isNotBlank() }
            if (label != null) {
                val root = driver.root()
                val match = root?.walk()?.firstOrNull { n ->
                    (n.text?.contains(label, true) == true) || (n.contentDesc?.contains(label, true) == true)
                }
                if (match != null) {
                    val ok = when (step.type) {
                        StepType.TAP -> match.click() || driver.tapAt(match.bounds.cx, match.bounds.cy)
                        StepType.LONG_PRESS -> match.longClick() || driver.longPressAt(match.bounds.cx, match.bounds.cy)
                        else -> false
                    }
                    if (ok) return "${step.type.label} via self-healing fallback"
                }
            }
            throw StepFailure(last)
        }

        private suspend fun settleWait(maxMs: Long = 900) {
                    if (driver.turbo && maxMs <= 900) return   // turbo steps: act on the next step at once (explicit Wait-until timeouts still apply)
                    var prev = driver.root()?.signature()
                    var prevEv = driver.lastUiEventMs()
                    var stable = 0L
                    var elapsed = 0L
                    while (elapsed < maxMs) {
                        currentCoroutineContext().ensureActive()
                        driver.pause(pollMs)
                        elapsed += pollMs
                        val cur = driver.root()?.signature()
                        val curEv = driver.lastUiEventMs()
                        if (cur == prev && curEv == prevEv) {
                            stable += pollMs
                            if (stable >= settleStableMs) return
                        } else {
                            stable = 0L
                            prev = cur
                            prevEv = curEv
                        }
                    }
                }

        private suspend fun attemptStep(
            step: Step,
            vars: MutableMap<String, String>,
            onSetSkipNext: (Boolean) -> Unit,
            onSetErrorPolicy: (String) -> Unit,
        ): String = when (step.type) {
            StepType.LAUNCH -> {
                val pkg = step.value ?: throw StepFailure("No package given")
                if (!driver.launch(pkg)) throw StepFailure("Could not launch $pkg (not installed or has no launcher activity)")
                val first = minOf(step.timeoutMs, 2500L)
                val up = waitFor(first) { driver.currentPackage() == pkg } != null ||
                    (driver.launchAlt(pkg) && waitFor(maxOf(step.timeoutMs - first, 3000L)) { driver.currentPackage() == pkg } != null)
                if (!up) throw StepFailure("$pkg did not come to the foreground (tried two ways). Tell the user it did not open; do not claim success.")
                if (step.mode != "nosettle") settleWait()   // nosettle: plain "open X" needs no wait for the UI to go still
                "Opened $pkg"
            }
            StepType.TAP, StepType.LONG_PRESS, StepType.HOLD -> {
                                        var m = locate(step)
                                        // If a non-input target is hidden behind an open soft keyboard, dismiss the keyboard first and re-locate so the tap never hits a key.
                                        val kbTop = driver.keyboardTop()
                                        val (_, sh) = driver.screenSize()
                                        val named = !step.target?.text.isNullOrBlank() || !step.target?.contentDesc.isNullOrBlank() || !step.target?.viewId.isNullOrBlank()
                                        if (named && kbTop < sh && m.y >= kbTop && m.node?.editable != true) {
                                            if (driver.back()) {
                                                driver.settle(350)
                                                m = runCatching { locate(step) }.getOrDefault(m)
                                            }
                                        }
                                        onResolved?.invoke(step, m)
                                        val before = driver.root()?.signature()
                                        val pkgBefore = driver.currentPackage()
                            val isDouble = step.type == StepType.TAP && step.mode.equals("double", true)
                            var usedNodeClick = false
                            val ok = when {
                                isDouble -> driver.doubleTapAt(m.x, m.y)
                                step.type == StepType.TAP -> {
                                    val (w, h) = driver.screenSize()
                                    val node = m.node?.takeIf { it.bounds.r > it.bounds.l }
                                    val onScreen = m.x in 1 until w && m.y in 1 until h
                                    if (onScreen) {
                                        if (driver.tapAt(m.x, m.y)) true
                                        else { usedNodeClick = true; node?.click() ?: false }
                                    } else { usedNodeClick = true; node?.click() ?: false }
                                }
                                step.type == StepType.LONG_PRESS -> {
                                    val (w, h) = driver.screenSize()
                                    val onScreen = m.x in 1 until w && m.y in 1 until h
                                    if (onScreen) driver.longPressAt(m.x, m.y) || (m.node?.longClick() ?: false)
                                    else (m.node?.longClick() ?: false) || driver.longPressAt(m.x, m.y)
                                }
                                step.type == StepType.HOLD -> driver.holdAt(m.x, m.y, step.holdMs.coerceIn(200, 10_000)) || (m.node?.longClick() ?: false)
                                else -> false
                            }
                            if (!ok) throw StepFailure("The system rejected the ${step.type.label.lowercase()} at (${m.x}, ${m.y})")
                            val checkLimit = minOf(step.timeoutMs, 1200)
                            var changed = waitFor(if (!isDouble && step.type == StepType.TAP && !usedNodeClick && m.node != null) minOf(checkLimit, 500) else checkLimit) {
                                driver.root()?.signature() != before || driver.currentPackage() != pkgBefore
                            }
                            // Escalation ladder: if a coordinate tap had no effect and we have a real node, try ACTION_CLICK before giving up.
                            if (changed == null && !isDouble && step.type == StepType.TAP && !usedNodeClick && m.node != null) {
                                if (m.node.click()) {
                                    changed = waitFor(minOf(checkLimit, 700)) { driver.root()?.signature() != before || driver.currentPackage() != pkgBefore }
                                }
                            }
                            if (changed == null && failOnNoEffect) throw StepFailure("${step.type.label} on ${step.target?.describe()} had no visible effect", acted = true)
                            if (changed != null) settleWait()
                            val lbl = if (isDouble) "Double-tap" else step.type.label
                            "$lbl via ${m.how}" + if (changed == null) " (screen did not visibly change - NOT confirmed: do not tell the user it worked; check the attached screen or try another element/tap_coordinates)" else ""
                        }
        StepType.IF, StepType.ELSE, StepType.END_IF, StepType.LOOP, StepType.END_LOOP, StepType.END, StepType.SET_VAR -> "Control step"
                StepType.SUBMIT -> {
            val before = driver.root()?.signature(); val pkgBefore = driver.currentPackage()
            if (!driver.submit()) throw StepFailure("Could not press Enter/Search (no focused field or search button found)")
            waitFor(minOf(step.timeoutMs, 2500)) { driver.root()?.signature() != before || driver.currentPackage() != pkgBefore }
                ?: throw StepFailure("Enter/Search had no visible effect")
            "Pressed Enter/Search"
        }
        StepType.OPEN_URL -> {
            val url = step.value?.takeIf { it.isNotBlank() } ?: throw StepFailure("Open URL needs an address")
            if (!driver.openUrl(url)) throw StepFailure("No app could open $url")
            driver.settle(600); "Opened $url"
        }
        StepType.WEB_SEARCH -> {
            val q = step.value?.takeIf { it.isNotBlank() } ?: throw StepFailure("Web search needs a query")
            if (!driver.webSearch(q)) throw StepFailure("No browser could run the search")
            driver.settle(600); "Searched the web"
        }
        StepType.SET_TEXT -> {
                            val value = step.value ?: ""
                            val append = step.mode.equals("append", true)
                            var used: UiNode? = null
                            var tappedFocus = false
                            // Re-find, focus, set (with clipboard-paste fallback for React/WebView forms) and verify on every poll.
                            // Field choice: the target, else the focused input, else the first visible input.
                            val ok = waitFor(maxOf(step.timeoutMs, 4000)) {
                                val root = driver.root() ?: return@waitFor null
                                val size = driver.screenSize()
                                val m = step.target.takeIf { it.isSet() }?.let { NodeFinder.find(root, it, size) }
                                val n = m?.node?.takeIf { it.editable }
                                    ?: root.walk().firstOrNull { it.editable && it.focused && !it.password }
                                    ?: root.walk().firstOrNull { it.editable && !it.password && it.visible }
                                    ?: return@waitFor null
                                if (n.password) throw StepFailure("Refusing to set text in a password field")
                                if (!n.focused && !tappedFocus && n.bounds.area > 0) {
                                    tappedFocus = true
                                    val c = n.bounds.clip(size.first, size.second)
                                    runCatching { driver.tapAt(c.cx, c.cy) }
                                    driver.settle(150)
                                }
                                val full = (if (append && !n.showingHint) (n.text ?: "") else "") + value
                                                        suspend fun verified(): Boolean = full.isEmpty() ||
                                                            driver.root()?.walk()?.any { it.editable && (it.text?.contains(value, true) == true || it.text?.contains(full, true) == true) } == true
                                val setOk = n.setText(full)
                                if (setOk) {
                                    driver.settle(250)
                                    if (verified()) { used = n; return@waitFor true }
                                }
                                // Fallback for JS/React/WebView inputs that ignore ACTION_SET_TEXT or silently discard it.
                                if (n.pasteText(full)) {
                                    driver.settle(250)
                                    if (verified()) { used = n; return@waitFor true }
                                }
                                null
                            } ?: throw StepFailure("Text was not accepted by the field")
                            used?.let { onResolved?.invoke(step, Match(it, it.bounds.cx, it.bounds.cy, "text field")) }
                            "Text set (${value.length} chars)"
                        }
        StepType.SCROLL -> scrollStep(step)
        StepType.PINCH -> pinchStep(step)
        StepType.SELECT_TEXT -> selectTextStep(step)
        StepType.GLOBAL -> {
            val a = step.value?.trim().orEmpty()
            if (!driver.global(a)) throw StepFailure("System action \"$a\" was rejected (unknown or not supported on this Android version)")
            driver.settle(600); "System action: $a"
        }
        StepType.SYSTEM -> {
            val raw = step.value?.trim().orEmpty()
            val k = raw.substringBefore('=').trim(); val v = if (raw.contains('=')) raw.substringAfter('=') else ""
            if (k.isEmpty()) throw StepFailure("SYSTEM needs key=value")
            driver.system(k, v)
        }
        StepType.SWIPE -> {
            val before = driver.root()?.signature()
            if (!driver.swipe(step.value ?: "up")) throw StepFailure("Swipe gesture was rejected")
            if (waitFor(1500) { driver.root()?.signature() != before } == null && failOnNoEffect) throw StepFailure("Swipe had no visible effect", acted = true)
            "Swiped ${step.value}"
        }
        StepType.BACK -> {
            val before = driver.root()?.signature(); val pkg = driver.currentPackage()
            if (!driver.back()) throw StepFailure("Back was rejected")
            if (waitFor(1500) { driver.root()?.signature() != before || driver.currentPackage() != pkg } == null && failOnNoEffect) throw StepFailure("Back had no visible effect", acted = true)
            "Back"
        }
        StepType.WAIT -> {
                    val ms = step.value?.toLongOrNull() ?: throw StepFailure("Wait needs a number of milliseconds")
                    driver.pause(ms.coerceIn(0, 60_000)); "Waited $ms ms"
                }
                StepType.WAIT_UNTIL -> {
                    val cond = step.value?.trim().orEmpty()
                    if (cond.isEmpty()) throw StepFailure("WAIT_UNTIL needs a condition or text")
                    if (cond.equals("settled", true)) {
                        settleWait(step.timeoutMs.coerceIn(500, 30_000))
                        "UI settled"
                    } else {
                        val found = waitFor(step.timeoutMs.coerceIn(500, 30_000)) {
                            val root = driver.root() ?: return@waitFor null
                            val matched = root.walk().any { n ->
                                (n.text?.contains(cond, true) == true) || (n.contentDesc?.contains(cond, true) == true)
                            }
                            if (matched) true else null
                        }
                        if (found == null) throw StepFailure("Timed out waiting for \"$cond\" within ${step.timeoutMs} ms")
                        vars["last_matched"] = cond
                        "Found \"$cond\""
                    }
                }
                StepType.IF_PRESENT -> {
                    val query = step.value?.trim().orEmpty()
                    val root = driver.root()
                    val present = query.isNotEmpty() && root != null && root.walk().any { n ->
                        (n.text?.contains(query, true) == true) || (n.contentDesc?.contains(query, true) == true)
                    }
                    if (!present && step.elseAction.equals("skip_next", true)) {
                        onSetSkipNext(true)
                    }
                    "Condition \"$query\" -> $present"
                }
                StepType.ON_ERROR -> {
                    val mode = step.value?.trim()?.lowercase() ?: "abort"
                    if (mode !in setOf("abort", "continue", "skip_next")) throw StepFailure("ON_ERROR mode must be abort, continue, or skip_next")
                    onSetErrorPolicy(mode)
                    "Error policy: $mode"
                }
                StepType.AI_STEP -> {
                    val goal = step.value?.trim()?.takeIf { it.isNotEmpty() } ?: throw StepFailure("AI_STEP needs a goal")
                    val runner = aiStepRunner ?: throw StepFailure("AI_STEP unavailable in this context")
                    val snap = driver.snapshot()
                    val ok = runner(goal, snap)
                    if (!ok) throw StepFailure("AI_STEP failed for goal: $goal")
                    settleWait()
                    "AI_STEP completed: $goal"
                }
            }

    /**
     * One real finger tap at the element's centre, like the user would do. Only when the point is off screen (or the gesture is
     * refused) the node's own click action is used: ACTION_CLICK often "succeeds" on a wrong or hidden ancestor and does nothing.
     */
    private suspend fun tapNow(m: Match): Boolean {
        val (w, h) = driver.screenSize()
        val node = m.node?.takeIf { it.bounds.r > it.bounds.l }
        val onScreen = m.x in 1 until w && m.y in 1 until h
        return if (onScreen) driver.tapAt(m.x, m.y) || (node?.click() ?: false) else (node?.click() ?: false)
    }

    /** Picks the best visible scrollable container for [dir] (or containing [target] if specified). */
        private suspend fun mainScrollable(root: UiNode, dir: String = "down", target: com.vani.app.data.Target? = null): UiNode? {
            val (w, h) = driver.screenSize()
            val scrollables = root.walk().filter { it.scrollable && it.visible && it.bounds.clip(w, h).area > 0 }.toList()
            if (target.isSet()) {
                val m = NodeFinder.find(root, target!!, w to h)
                if (m != null) {
                    val containing = scrollables.filter { it.bounds.l <= m.x && m.x <= it.bounds.r && it.bounds.t <= m.y && m.y <= it.bounds.b }
                        .minByOrNull { it.bounds.area }
                    if (containing != null) return containing
                }
            }
            val canDir = scrollables.filter {
                when (dir) {
                    "down" -> it.canScrollDown; "up" -> it.canScrollUp
                    "right" -> it.canScrollRight; "left" -> it.canScrollLeft
                    else -> true
                }
            }
            val pool = canDir.ifEmpty {
                if (dir == "left" || dir == "right") {
                    scrollables.filter { (it.bounds.r - it.bounds.l) >= (it.bounds.b - it.bounds.t) }.ifEmpty { scrollables }
                } else scrollables
            }
            return pool.maxByOrNull { it.bounds.clip(w, h).area }
        }

        /**
         * One scroll. Tries directional accessibility scroll first when applicable, then automatically falls back to a
         * safe-margin finger swipe (fixing WebViews, Chrome, Compose, Flutter, maps and custom lists where ACTION_SCROLL fails).
         */
        private suspend fun scrollOnce(dir: String, amount: Float?, fast: Boolean, container: com.vani.app.data.Target? = null): Boolean {
            val root = driver.root()
            val (w, h) = driver.screenSize()
            val sc = root?.let { mainScrollable(it, dir, container) }
            val before = root?.signature()
            val fwd = dir == "down" || dir == "right"
            if (sc != null && amount == null && !fast) {
                if (sc.scrollDir(dir)) {
                    if (waitFor(600) { driver.root()?.signature() != before } != null) return true
                }
            }
            val targetBounds = if (sc != null) sc.bounds.clip(w, h)
            else if (container.isSet() && root != null) NodeFinder.find(root, container!!, w to h)?.node?.bounds?.clip(w, h)
            else null
            val b = targetBounds?.takeIf { (it.r - it.l) > w * 0.15f && (it.b - it.t) > h * 0.12f }
                ?: Bounds((w * 0.10).toInt(), (h * 0.18).toInt(), (w * 0.90).toInt(), (h * 0.84).toInt())
            val frac = (amount ?: if (fast) 0.82f else 0.58f).coerceIn(0.12f, 0.92f)
            val dur = if (fast) 130L else 380L
            fun cl(v: Int, lo: Int, hi: Int) = v.coerceIn(lo, hi.coerceAtLeast(lo))
            val ok = if (dir == "up" || dir == "down") {
                val topSafe = maxOf(b.t + ((b.b - b.t) * 0.14).toInt(), (h * 0.18).toInt())
                val botSafe = minOf(b.b - ((b.b - b.t) * 0.10).toInt(), (h * 0.86).toInt())
                val span = ((botSafe - topSafe) * frac).toInt().coerceAtLeast((h * 0.12).toInt())
                val cy = (topSafe + botSafe) / 2
                val yLo = cl(cy - span / 2, topSafe, botSafe)
                val yHi = cl(cy + span / 2, topSafe, botSafe)
                // Keep downward finger drag (scroll up) below the top 26% of screen so pull-to-refresh isn't triggered accidentally.
                val y1 = if (fwd) yHi else maxOf(yLo, (h * 0.26).toInt().coerceAtMost(botSafe))
                val y2 = if (fwd) yLo else yHi
                driver.swipeBy(b.cx, y1, b.cx, y2, dur) || driver.swipe(if (fwd) "up" else "down", gentle = true)
            } else {
                // Stay away from Android's left/right system edge-back gesture zones (14%..86%).
                val leftSafe = maxOf(b.l + ((b.r - b.l) * 0.08).toInt(), (w * 0.14).toInt())
                val rightSafe = minOf(b.r - ((b.r - b.l) * 0.08).toInt(), (w * 0.86).toInt())
                val span = ((rightSafe - leftSafe) * frac).toInt().coerceAtLeast((w * 0.20).toInt())
                val cx = (leftSafe + rightSafe) / 2
                val xLo = cl(cx - span / 2, leftSafe, rightSafe)
                val xHi = cl(cx + span / 2, leftSafe, rightSafe)
                val x1 = if (fwd) xHi else xLo; val x2 = if (fwd) xLo else xHi
                driver.swipeBy(x1, b.cy, x2, b.cy, dur) || driver.swipe(if (fwd) "left" else "right", gentle = true)
            }
            if (!ok) throw StepFailure("Nothing could be scrolled $dir")
            if (root == null) { driver.settle(350); return true }
            return waitFor(if (fast) 700 else 1100) { driver.root()?.signature() != before } != null
        }

        private fun visibleText(root: UiNode?, q: String) = root?.walk()?.any { n -> n.visible && ((n.text?.contains(q, true) == true) || (n.contentDesc?.contains(q, true) == true)) } == true

        private suspend fun scrollStep(step: Step): String {
            val dir = (step.value ?: "down").lowercase()
            val container = if (step.mode.equals("until", true)) null else step.target
            when (step.mode?.lowercase()) {
                "top", "bottom" -> {
                    val d = if (step.mode.equals("top", true)) "up" else "down"; var stuck = 0; var n = 0
                    while (n < 40 && stuck < 2) { n++; if (scrollOnce(d, step.amount, true, container)) stuck = 0 else stuck++ }
                    return "Reached the ${if (d == "up") "top" else "bottom"} after $n scrolls"
                }
                "until" -> {
                    val q = step.target?.text?.takeIf { it.isNotBlank() } ?: step.target?.contentDesc?.takeIf { it.isNotBlank() } ?: throw StepFailure("Scroll until needs the text to look for")
                    var stuck = 0
                    for (n in 0..25) {
                        val curRoot = driver.root()
                        if (visibleText(curRoot, q) || (curRoot == null && driver.ocrFind(q) != null)) return "Found \"$q\"" + if (n > 0) " after $n scrolls" else ""
                        if (scrollOnce(dir, step.amount, false, null)) stuck = 0 else if (++stuck >= 2) break
                    }
                    throw StepFailure("Did not find \"$q\" while scrolling $dir (reached the end)")
                }
                else -> {
                    val moved = scrollOnce(dir, step.amount, step.mode.equals("fast", true), container)
                    val fwd = dir == "down" || dir == "right"
                    return if (moved) "Scrolled $dir" else "Already at the ${if (fwd) "end" else "start"}; nothing more to scroll $dir"
                }
            }
        }

    private suspend fun pinchStep(step: Step): String {
        val root = driver.root() ?: throw StepFailure("No window content available")
        val (w, h) = driver.screenSize()
        val m = step.target.takeIf { it.isSet() }?.let { NodeFinder.find(root, it, w to h) }
        val centre = m?.let { it.x to it.y } ?: mainScrollable(root)?.let { it.bounds.cx to it.bounds.cy } ?: (w / 2 to h / 2)
        val zoomIn = !(step.value ?: "in").trim().equals("out", true)
        val span = (minOf(w, h) * (step.amount ?: 0.45f).coerceIn(0.15f, 0.9f)).toInt()
        val before = root.signature()
        if (!driver.pinch(zoomIn, centre.first, centre.second, span, 450)) throw StepFailure("The pinch gesture was rejected (needs Android 7+ and the accessibility service)")
        waitFor(1000) { driver.root()?.signature() != before }
        return if (zoomIn) "Zoomed in" else "Zoomed out"
    }

    private suspend fun tapLabel(vararg labels: String): Boolean {
        repeat(6) {
            val root = driver.root()
            val hit = root?.walk()?.firstOrNull { n -> labels.any { l -> n.text.equals(l, true) || n.contentDesc.equals(l, true) } }
            if (hit != null && (hit.click() || driver.tapAt(hit.bounds.cx, hit.bounds.cy))) return true
            driver.pause(150)
        }
        return false
    }

    /** value: all | range:<text> | start | end | copy | cut | paste | clear. Works on inputs; on plain text it long-presses to open the selection toolbar. */
    private suspend fun selectTextStep(step: Step): String {
        val op = (step.value ?: "all").trim()
        val root = driver.root() ?: throw StepFailure("No window content available")
        val size = driver.screenSize()
        val named = step.target.takeIf { it.isSet() }?.let { NodeFinder.find(root, it, size) }
        val field = named?.node?.takeIf { it.editable } ?: root.walk().firstOrNull { it.editable && it.focused } ?: root.walk().firstOrNull { it.editable && !it.password && it.visible }
        val lower = op.lowercase()
        fun len(n: UiNode) = if (n.showingHint) 0 else (n.text?.length ?: 0)
        return when {
            lower == "copy" -> if ((field?.copy() == true) || tapLabel("Copy")) "Copied" else throw StepFailure("Nothing selected to copy")
            lower == "cut" -> if ((field?.cut() == true) || tapLabel("Cut")) "Cut" else throw StepFailure("Nothing selected to cut")
            lower == "paste" -> if ((field?.paste() == true) || tapLabel("Paste")) "Pasted" else throw StepFailure("Could not paste (no focused input)")
            lower == "clear" -> { val f = field ?: throw StepFailure("No input field to clear"); if (!f.setText("")) throw StepFailure("The field refused to be cleared"); "Cleared the field" }
            lower == "start" || lower == "end" -> { val f = field ?: throw StepFailure("No input field"); val p = if (lower == "start") 0 else len(f); if (!f.selectRange(p, p)) throw StepFailure("Cursor move was refused"); "Cursor at the $lower" }
            lower == "all" -> {
                if (field != null && field.selectRange(0, len(field))) "Selected all text in the field"
                else {
                    val t = named?.let { it.x to it.y } ?: field?.let { it.bounds.cx to it.bounds.cy } ?: throw StepFailure("Select all needs a target (text or field)")
                    driver.longPressAt(t.first, t.second); driver.settle(400)
                    if (tapLabel("Select all", "Select All")) "Selected all (via long-press toolbar)" else "Long-pressed; the selection toolbar did not offer Select all"
                }
            }
            lower.startsWith("range:") -> {
                val q = op.substring(6)
                val src = field ?: named?.node ?: throw StepFailure("Select range needs a field or a target text")
                val txt = src.text ?: ""; val at = txt.indexOf(q, ignoreCase = true)
                if (at < 0) throw StepFailure("\"$q\" is not in that text")
                if (src.editable && src.selectRange(at, at + q.length)) "Selected \"$q\""
                else {
                    val b = src.bounds; val frac = (at + q.length / 2f) / txt.length.coerceAtLeast(1)
                    driver.longPressAt((b.l + (b.r - b.l) * frac).toInt().coerceIn(b.l + 2, b.r - 2), b.cy)
                    "Long-pressed near \"$q\" to select that word; adjust the handles if the whole phrase is needed"
                }
            }
            else -> throw StepFailure("select_text op must be all, range:<text>, start, end, copy, cut, paste or clear")
        }
    }

    private suspend fun locate(step: Step): Match {
        val t = step.target ?: throw StepFailure("This step has no target")
        waitFor(step.timeoutMs) {
            val root = driver.root() ?: return@waitFor null
            NodeFinder.find(root, t, driver.screenSize())
        }?.let { return it }
        // Last resort: the text may be drawn without an accessibility node (canvas, game, web view). Read it off a screenshot.
        val label = t.text?.takeIf { it.isNotBlank() } ?: t.contentDesc?.takeIf { it.isNotBlank() }
        if (label != null) driver.ocrFind(label)?.let { (x, y) -> return Match(null, x, y, "on-screen text (OCR)") }
        throw StepFailure("Could not find ${t.describe()} within ${step.timeoutMs} ms")
    }

    /** Polls [check] until it returns a non-null/true value or the timeout passes. */
    private suspend fun <T : Any> waitFor(timeoutMs: Long, check: suspend () -> T?): T? {
        var waited = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val r = check()
            if (r != null && r != false) return r
            if (waited >= timeoutMs) return null
            driver.pause(pollMs); waited += pollMs
        }
    }
}
