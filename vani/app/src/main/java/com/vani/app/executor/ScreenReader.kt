package com.vani.app.executor

import com.vani.app.data.Target

/** One numbered element from the last screen description. Lets the AI say "tap #7" instead of guessing text. */
data class IndexedNode(
    val idx: Int,
    val target: Target,
    val cx: Int,
    val cy: Int,
    val label: String,
    val editable: Boolean,
    val bounds: Bounds = Bounds(cx, cy, cx, cy),
    val clickable: Boolean = false,
)

object ScreenIndex {
    @Volatile var last: List<IndexedNode> = emptyList()
    fun get(i: Int): IndexedNode? = last.firstOrNull { it.idx == i }
}

/**
 * Turns the accessibility tree into a short, numbered list the model can act on:
 * `#7 [btn] "Send" id=send @0.92,0.93 focused`. Coordinates are normalised 0..1 (same as tap_coordinates).
 * Invisible nodes are skipped, clickable containers without text take their children's text,
 * password fields never show their content.
 */
object ScreenReader {
    private const val MAX_VISIT = 600
    private const val MAX_OUT = 150
    private const val MAX_CHARS = 8000

    private fun clean(s: String?) = (s ?: "").replace(Regex("\\s+"), " ").trim()
    private fun own(n: UiNode) = clean(n.text).ifEmpty { clean(n.contentDesc) }.take(80)

    private fun role(n: UiNode): String {
        val c = n.className?.substringAfterLast('.') ?: ""
        return when {
            n.editable -> if (n.password) "password" else "edit"
            c.contains("Switch") || c.contains("Toggle") -> "switch"
            c.contains("CheckBox") -> "check"
            c.contains("Radio") -> "radio"
            c.contains("Button") -> "btn"
            c.contains("Image") -> "img"
            c.contains("WebView") -> "web"
            c.contains("Seek") || c.contains("Slider") -> "slider"
            n.scrollable -> "list"
            n.clickable -> "tap"
            else -> "text"
        }
    }

    private fun descendantLabels(n: UiNode, max: Int): List<String> {
        val out = ArrayList<String>(); var budget = 25
        fun go(x: UiNode) {
            if (out.size >= max || budget-- <= 0) return
            for (c in x.children) { val l = own(c); if (l.isNotEmpty()) out += l; go(c); if (out.size >= max) return }
        }
        go(n); return out.distinct()
    }

    suspend fun describe(d: ScreenDriver, maxOut: Int = MAX_OUT): String {
        val root = d.root()
        val (w, h) = d.screenSize()
        val pkg = d.currentPackage() ?: "?"
        val info = d.deviceInfo()
        val head = "app=$pkg screen=${w}x$h $info".trim()
        if (root == null) {
            ScreenIndex.last = emptyList()
            return "$head\n(no readable window content: the app blocks accessibility, is a game/canvas, Vani itself is in front, or the screen is off/locked. Use look_screen.)"
        }
        val out = ArrayList<IndexedNode>(); val sb = StringBuilder(); var visited = 0; var omitted = 0; var focusLabel = ""
        fun visit(n: UiNode) {
            if (visited++ > MAX_VISIT) return
            if (!n.visible) return
            var label = own(n)
                        val interactive = n.clickable || n.longClickable || n.editable || n.scrollable || n.checked != null
                        var mergedKids = false
                        if (label.isEmpty() && (n.clickable || n.longClickable) && !n.editable) {
                            val parts = descendantLabels(n, 3)
                            if (parts.isNotEmpty()) { label = parts.joinToString(" · ").take(80); mergedKids = true }
                        }
                        val rawB = n.bounds
                        val onScreen = rawB.r > rawB.l && rawB.b > rawB.t && rawB.r > 0 && rawB.l < w && rawB.b > 0 && rawB.t < h
                        val b = if (onScreen) rawB.clip(w, h) else rawB
                        if ((label.isNotEmpty() || interactive) && onScreen) {
                            if (out.size >= maxOut) omitted++ else {
                                val idx = out.size + 1
                                val nx = "%.2f".format(b.cx.toFloat() / w); val ny = "%.2f".format(b.cy.toFloat() / h)
                                val id = n.viewId?.substringAfter(":id/")
                                val flags = buildList {
                                    if (n.focused) { add("focused"); if (n.editable) focusLabel = label.ifEmpty { "input" } }
                                    n.checked?.let { add(if (it) "checked" else "unchecked") }
                                    if (!n.enabled) add("disabled")
                                    if (n.editable && n.showingHint) add("empty")
                                    if (n.scrollable) {
                                        val arrows = (if (n.canScrollUp) "↑" else "") + (if (n.canScrollDown) "↓" else "") +
                                            (if (n.canScrollLeft) "←" else "") + (if (n.canScrollRight) "→" else "")
                                        add("${arrows}scroll")
                                    }
                                }
                                val shown = if (n.password) "" else label
                                sb.append("#$idx [${role(n)}]")
                                if (shown.isNotEmpty()) sb.append(" \"$shown\"")
                                if (!id.isNullOrBlank()) sb.append(" id=$id")
                                sb.append(" @$nx,$ny")
                                if (flags.isNotEmpty()) sb.append(" ").append(flags.joinToString(","))
                                sb.append('\n')
                                out += IndexedNode(idx, Target(viewId = n.viewId, text = shown.ifEmpty { null }, contentDesc = n.contentDesc?.takeIf { it.isNotBlank() },
                                    relX = b.cx.toFloat() / w, relY = b.cy.toFloat() / h), b.cx, b.cy, shown, n.editable, b, n.clickable || n.longClickable || n.checked != null)
                            }
                        }
            if (!mergedKids) for (c in n.children) visit(c)
        }
        visit(root)
        ScreenIndex.last = out
        val foot = buildString {
            if (omitted > 0) append("(+$omitted more elements not listed; scroll or ask for a narrower look)\n")
            if (out.size < 5) append("(few elements readable: this screen may be a canvas, video, game or image. Call look_screen.)\n")
        }
        val text = (head + (if (focusLabel.isNotEmpty()) " focus=\"$focusLabel\"" else "") + "\n" + sb + foot)
        return if (text.length <= MAX_CHARS) text else text.take(MAX_CHARS) + "\n(truncated)"
    }
}
