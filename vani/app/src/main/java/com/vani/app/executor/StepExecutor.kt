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
            var stable = 0L
            var elapsed = 0L
            while (elapsed < maxMs) {
                currentCoroutineContext().ensureActive()
                driver.pause(pollMs)
                elapsed += pollMs
                val cur = driver.root()?.signature()
                if (cur == prev) {
                    stable += pollMs
                    if (stable >= settleStableMs) return
                } else {
                    stable = 0L
                    prev = cur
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
                val m = locate(step)
                onResolved?.invoke(step, m)
                val before = driver.root()?.signature()
                val pkgBefore = driver.currentPackage()
                val ok = when (step.type) {
                    StepType.TAP -> tapNow(m)
                    StepType.LONG_PRESS -> (m.node?.longClick() ?: false) || driver.longPressAt(m.x, m.y)
                    StepType.HOLD -> driver.holdAt(m.x, m.y, step.holdMs.coerceIn(200, 10_000)) || (m.node?.longClick() ?: false)
                    else -> false
                }
                if (!ok) throw StepFailure("The system rejected the ${step.type.label.lowercase()} at (${m.x}, ${m.y})")
                val changed = waitFor(minOf(step.timeoutMs, 1200)) { driver.root()?.signature() != before || driver.currentPackage() != pkgBefore }
                if (changed == null && failOnNoEffect) throw StepFailure("${step.type.label} on ${step.target?.describe()} had no visible effect", acted = true)
                                if (changed != null) settleWait()
                                "${step.type.label} via ${m.how}" + if (changed == null) " (screen did not visibly change - NOT confirmed: do not tell the user it worked; read_screen and try another element or tap_coordinates before repeating)" else ""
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
                    // Re-find, set and verify on every poll: the field may still be animating in or be replaced right after a tap (e.g. WhatsApp search).
                    // Field choice: the target, else the focused input, else the first visible input.
                    val ok = waitFor(maxOf(step.timeoutMs, 4000)) {
                        val root = driver.root() ?: return@waitFor null
                        val m = step.target.takeIf { it.isSet() }?.let { NodeFinder.find(root, it, driver.screenSize()) }
                        val n = m?.node?.takeIf { it.editable }
                            ?: root.walk().firstOrNull { it.editable && it.focused && !it.password }
                            ?: root.walk().firstOrNull { it.editable && !it.password && it.visible }
                            ?: return@waitFor null
                        if (n.password) throw StepFailure("Refusing to set text in a password field")
                        val full = (if (append && !n.showingHint) (n.text ?: "") else "") + value
                        if (!n.setText(full)) return@waitFor null
                        driver.settle(250)
                        used = n
                        // verify without ever logging the text
                        if (full.isEmpty() || driver.root()?.walk()?.any { it.editable && it.text?.contains(value) == true } == true) true else null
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

    /** Biggest visible scrollable area = the main list, not a small carousel or tab strip. */
    private fun mainScrollable(root: UiNode): UiNode? = root.walk().filter { it.scrollable && it.visible }.maxByOrNull { (it.bounds.r - it.bounds.l).toLong() * (it.bounds.b - it.bounds.t) }

    /**
     * One scroll. Default: the list's own scroll action (a page at a time). With [amount] or [fast]: a drag inside the
     * scroll area (never from the screen edges, so no pull-to-refresh / back gesture). Returns true if the content moved.
     */
    private suspend fun scrollOnce(dir: String, amount: Float?, fast: Boolean): Boolean {
        val root = driver.root() ?: throw StepFailure("No window content available")
        val sc = mainScrollable(root)
        val before = root.signature()
        val fwd = dir == "down" || dir == "right"
        if (sc != null && amount == null && !fast) {
            if (!sc.scroll(fwd)) return false   // the list itself says it is at its end; swiping now would only pull-to-refresh
        } else {
            val (w, h) = driver.screenSize()
            val b = sc?.bounds ?: Bounds((w * 0.05).toInt(), (h * 0.15).toInt(), (w * 0.95).toInt(), (h * 0.85).toInt())
            val frac = (amount ?: if (fast) 0.8f else 0.55f).coerceIn(0.1f, 0.95f)
            val dur = if (fast) 110L else 350L
            fun cl(v: Int, lo: Int, hi: Int) = v.coerceIn(lo, hi)
            val ok = if (dir == "up" || dir == "down") {
                val half = ((b.b - b.t) * frac / 2).toInt(); val cy = (b.t + b.b) / 2
                val y1 = cl(if (fwd) cy + half else cy - half, (h * 0.07).toInt(), (h * 0.93).toInt()); val y2 = cl(if (fwd) cy - half else cy + half, (h * 0.07).toInt(), (h * 0.93).toInt())
                driver.swipeBy(b.cx, y1, b.cx, y2, dur) || driver.swipe(if (fwd) "up" else "down", gentle = true)
            } else {
                val half = ((b.r - b.l) * frac / 2).toInt(); val cx = (b.l + b.r) / 2
                val x1 = cl(if (fwd) cx + half else cx - half, (w * 0.07).toInt(), (w * 0.93).toInt()); val x2 = cl(if (fwd) cx - half else cx + half, (w * 0.07).toInt(), (w * 0.93).toInt())
                driver.swipeBy(x1, b.cy, x2, b.cy, dur) || driver.swipe(if (fwd) "left" else "right", gentle = true)
            }
            if (!ok) throw StepFailure("Nothing could be scrolled $dir")
        }
        return waitFor(if (fast) 700 else 1500) { driver.root()?.signature() != before } != null
    }

    private fun visibleText(root: UiNode?, q: String) = root?.walk()?.any { n -> n.visible && ((n.text?.contains(q, true) == true) || (n.contentDesc?.contains(q, true) == true)) } == true

    private suspend fun scrollStep(step: Step): String {
        val dir = (step.value ?: "down").lowercase()
        when (step.mode?.lowercase()) {
            "top", "bottom" -> {
                val d = if (step.mode.equals("top", true)) "up" else "down"; var stuck = 0; var n = 0
                while (n < 40 && stuck < 2) { n++; if (scrollOnce(d, step.amount, true)) stuck = 0 else stuck++ }
                return "Reached the ${if (d == "up") "top" else "bottom"} after $n scrolls"
            }
            "until" -> {
                val q = step.target?.text?.takeIf { it.isNotBlank() } ?: step.target?.contentDesc?.takeIf { it.isNotBlank() } ?: throw StepFailure("Scroll until needs the text to look for")
                var stuck = 0
                for (n in 0..25) {
                    if (visibleText(driver.root(), q)) return "Found \"$q\"" + if (n > 0) " after $n scrolls" else ""
                    if (scrollOnce(dir, step.amount, step.mode.equals("fast", true))) stuck = 0 else if (++stuck >= 2) break
                }
                throw StepFailure("Did not find \"$q\" while scrolling $dir (reached the end)")
            }
            else -> {
                val moved = scrollOnce(dir, step.amount, step.mode.equals("fast", true))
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
