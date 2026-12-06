package com.vani.app.assistant

/**
 * Chooses the words to search for when the user says "take a screenshot and search it".
 * Skips the clock, battery and percentages, numbers, and common UI labels, then keeps the first meaningful words, top of the screen first.
 * Pure Kotlin on purpose, so it is unit-tested without a phone.
 */
object ScreenQuery {
    private val noise = setOf(
        "search", "back", "share", "reply", "menu", "more", "send", "copy", "cancel", "ok", "done", "next", "home",
        "wifi", "battery", "signal", "all", "new", "edit", "delete", "options", "settings", "close", "save", "open",
        "yes", "no", "retry", "forward", "select", "details", "info",
    )
    private val clock = Regex("""^\d{1,2}[:.]\d{2}(\s?[ap]m)?$""", RegexOption.IGNORE_CASE)
    private val numeric = Regex("""^[\d\s%.,:/+-]+$""")

    /** Up to [maxWords] words from the screen text, in reading order. Empty when nothing useful is there. */
    fun build(lines: List<String>, maxWords: Int = 8): String {
        val words = ArrayList<String>()
        for (raw in lines) {
            val line = raw.trim()
            if (line.length < 3 || clock.matches(line) || numeric.matches(line)) continue
            for (part in line.split(Regex("\\s+"))) {
                val w = part.trim { !it.isLetterOrDigit() }
                if (w.length < 2 || w.all { it.isDigit() } || w.lowercase() in noise) continue
                if (words.lastOrNull().equals(w, ignoreCase = true)) continue
                words += w
                if (words.size >= maxWords) return words.joinToString(" ")
            }
        }
        return words.joinToString(" ")
    }
}
