package com.vani.app.assistant

import com.vani.app.data.*

sealed interface LocalIntent {
    data class RunAction(val action: ActionDef, val inputs: Map<String, String>) : LocalIntent
    data class NeedInputs(val action: ActionDef, val known: Map<String, String>, val missing: List<String>) : LocalIntent
    data class OpenApp(val app: AppDef) : LocalIntent
    /** "message <contact> <text>": [rest] still holds contact + text together; the Controller splits it using the phone's contacts. */
    data class Message(val packageName: String, val rest: String) : LocalIntent
    data class CallContact(val alias: ContactAlias) : LocalIntent
        /** "send photo to <contact>": [kind] is photo/video/screenshot..., [rest] is the contact name. */
        data class SendMedia(val kind: String, val rest: String) : LocalIntent
        /** "email <name or address> <text>". */
        data class Email(val rest: String) : LocalIntent
    /** A phone control with no AI: runs the Live tool [tool] with [args]. [say] is spoken on success (empty = speak the tool's note). */
    data class Control(val tool: String, val args: Map<String, String>, val say: String) : LocalIntent
    data class NeedsSetup(val action: ActionDef) : LocalIntent
    data object None : LocalIntent
}

/** Local, AI-free matching: saved actions, "open <app>", and contact shortcuts. */
class IntentMatcher(
    private val apps: List<AppDef>, private val actions: List<ActionDef>, private val aliases: List<ContactAlias>,
) {
    private companion object {
        val NON_WORD = Regex("[^\\p{L}\\p{N}\\{\\} ]")
        val SPACES = Regex("\\s+")
        val CALL_RX = Regex("^(call|phone|ring)\\s+(.+)$")
        val OPEN_RX = Regex("^(open|launch|start|switch to)\\s+(.+)$")
        val OPEN_LEAD = Regex("^(the|my|app|application)\\s+")
        val OPEN_TAIL = Regex("\\s+app$")
                val OPEN_COMPOUND = Regex("\\b(and|then|search|find|check|download|save|play|scroll|tap|click|type|send|book|order|watch|show|read|message|call|go|for|about|from|into)\\b")
                val VAR_RX = Regex("\\{([^}]+)\\}")
                val ON_APP = Regex("^(?:on\\s+)?(?:whatsapp|wa)\\s+(?:to\\s+)?", RegexOption.IGNORE_CASE)
                val DIGIT_SEP = Regex("[\\s\\-]")
                val SAVE_NUM_A = Regex("""^(?:save|remember|add|store)\s+(?:the\s+)?(?:contact\s+)?(.+?)\s+(?:as|number|is|at)\s+(?:number\s+)?(\+?\d[\d\s\-]{5,17}\d)\s*$""", RegexOption.IGNORE_CASE)
                val SAVE_NUM_B = Regex("""^(?:save|remember|add|store)\s+(?:the\s+)?(?:number\s+)?(\+?\d[\d\s\-]{5,17}\d)\s+as\s+(?:contact\s+)?(.+)$""", RegexOption.IGNORE_CASE)
                val SAVE_APP_A = Regex("""^(?:when|whenever|if)\s+i\s+say\s+(.+?)\s*,?\s+(?:open|launch|start)\s+(?:the\s+)?(.+?)(?:\s+app)?\s*$""", RegexOption.IGNORE_CASE)
                val SAVE_APP_B = Regex("""^(?:remember|save)\s+(.+?)\s+(?:means|as)\s+(?:the\s+)?(.+?)\s+app\s*$""", RegexOption.IGNORE_CASE)
    }
    private val rxCache = java.util.concurrent.ConcurrentHashMap<String, Regex>()
    private fun norm(s: String) = s.lowercase().replace(NON_WORD, " ").replace(SPACES, " ").trim()
    /** Same cleanup as [norm] but keeps the user's capitalisation, so extracted inputs (names, message text) stay as typed. */
    private fun normKeep(s: String) = s.replace(NON_WORD, " ").replace(SPACES, " ").trim()
    private val fillers = Regex("^(vani|hey vani|ok vani|please|can you|could you)\\s+")
    private val rawFillers = Regex("""^(?:(?:hey |ok )?vani[,\s]+)?(?:(?:please|can you|could you)\s+)*""", RegexOption.IGNORE_CASE)
    private val messageRx = Regex("""^(?:(?:open|launch|start)\s+(\w+)\s+(?:and\s+)?)?(?:send\s+(?:(?:a\s+)?(?:message|msg|text)\s+)?(?:to\s+)?|(?:message|msg|text|whatsapp)\s+(?:to\s+)?)(.+)$""", RegexOption.IGNORE_CASE)
        private val mediaRx = Regex("""^(?:(?:open|launch|start)\s+\w+\s+(?:and\s+)?)?send\s+(?:(?:my|the|a|an|last|latest|recent|new)\s+)*(photo|picture|pic|image|video|screenshot|selfie)s?\s+(?:to\s+)?(.+)$""", RegexOption.IGNORE_CASE)
        private val emailRx = Regex("""^(?:send\s+(?:an?\s+)?)?(?:email|e-mail|mail|gmail)\s+(?:to\s+)?(.+)$""", RegexOption.IGNORE_CASE)

    fun match(raw: String): LocalIntent {
        var c = norm(raw)
        val c0Len = c.length
        val keepFull = normKeep(raw)
        while (fillers.containsMatchIn(c)) c = c.replace(fillers, "")
        if (c.isBlank()) return LocalIntent.None
        // original-case twin of c (only a prefix was removed, so it is the same-length suffix)
        val cKeep = if (keepFull.length == c0Len) keepFull.takeLast(c.length) else c

        // 1. contact shortcuts: "call mom"
        CALL_RX.find(c)?.let { m ->
            val who = m.groupValues[2]
            val hit = aliases.firstOrNull { norm(it.alias) == who } ?: aliases.firstOrNull { norm(it.contactName) == who }
                ?: fuzzyPick(who, aliases) { listOf(it.alias, it.contactName) }
            if (hit != null) return LocalIntent.CallContact(hit)
        }
        // 1b. teaching by voice or typing: "save Mom as 9876543210", "when I say insta open Instagram"
        val teachRaw = raw.trim().replace(SPACES, " ").replace(rawFillers, "")
        SAVE_NUM_A.find(teachRaw)?.let { m -> return LocalIntent.Control("save_contact", mapOf("name" to m.groupValues[1].trim(), "number" to m.groupValues[2].replace(DIGIT_SEP, "")), "") }
        SAVE_NUM_B.find(teachRaw)?.let { m -> return LocalIntent.Control("save_contact", mapOf("name" to m.groupValues[2].trim(), "number" to m.groupValues[1].replace(DIGIT_SEP, "")), "") }
        SAVE_APP_A.find(teachRaw)?.let { m -> return LocalIntent.Control("save_app_name", mapOf("alias" to m.groupValues[1].trim(), "appName" to m.groupValues[2].trim()), "") }
        SAVE_APP_B.find(teachRaw)?.let { m -> return LocalIntent.Control("save_app_name", mapOf("alias" to m.groupValues[1].trim(), "appName" to m.groupValues[2].trim()), "") }
        // 2. saved actions: phrase or "<name> [on|in <app>]", extracting {inputs} from the remainder
        var best: Triple<ActionDef, Map<String, String>, Int>? = null
        for (a in actions) {
            val app = apps.firstOrNull { it.packageName == a.packageName }
            for (phrase in listOf(a.name) + a.phrases) {
                val p = norm(phrase)
                if (p.isBlank()) continue
                val (ok, inputs) = matchPhrase(p, c, cKeep, a, app)
                if (ok && (best == null || p.length > best.third)) best = Triple(a, inputs, p.length)
            }
        }
        best?.let { (a, known, _) ->
            if (!a.isDefined) return LocalIntent.NeedsSetup(a)
            val missing = a.inputs.filter { known[it].isNullOrBlank() }
            return if (missing.isEmpty()) LocalIntent.RunAction(a, known) else LocalIntent.NeedInputs(a, known, missing)
        }
        // 2b. built-in WhatsApp message (case of the text is kept): "message RCB hi", "open WhatsApp message RCB hi"
        val rawClean = raw.trim().replace(SPACES, " ").replace(rawFillers, "")
        mediaRx.find(rawClean)?.let { m -> return LocalIntent.SendMedia(m.groupValues[1].lowercase(), m.groupValues[2].trim()) }
                emailRx.find(rawClean)?.let { m -> return LocalIntent.Email(m.groupValues[1].trim()) }
                messageRx.find(rawClean)?.let { m ->
                    val hint = m.groupValues[1].lowercase()
                    if (hint.isEmpty() || hint == "whatsapp" || hint == "wa") return LocalIntent.Message("com.whatsapp", m.groupValues[2].trim().replace(ON_APP, ""))
                }
        // 2c. built-in phone controls: volume, flashlight, wifi, screenshot, timers...
        LocalControls.match(c)?.let { return it }
        // 3. "open <app>" (only when the utterance is just an app launch, never a compound command like "open Chrome search ...")
                OPEN_RX.find(c)?.let { m ->
                    val q = m.groupValues[2].replace(OPEN_LEAD, "").replace(OPEN_TAIL, "").trim()
                    val direct = apps.firstOrNull { norm(it.label) == q }
                        ?: apps.firstOrNull { norm(it.label).startsWith(q) }
                        ?: apps.firstOrNull { it.packageName == q }
                    val hit = direct ?: if (q.split(' ').size <= 3 && !OPEN_COMPOUND.containsMatchIn(q)) {
                        fuzzyPick(q, apps) { listOf(it.label) }?.takeIf { q.length <= norm(it.label).length + 5 }
                    } else null
                    hit?.let { return LocalIntent.OpenApp(it) }
                }
        return LocalIntent.None
    }


    // ---- tolerant matching: the offline recogniser often mishears ("crome", "krome" for Chrome) ----
    private fun lev(a: String, b: String): Int {
        if (a == b) return 0
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1); cur[0] = i
            for (j in 1..b.length) cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            prev = cur
        }
        return prev[b.length]
    }
    private fun sim(a: String, b: String): Double = if (a.isEmpty() && b.isEmpty()) 1.0 else 1.0 - lev(a, b).toDouble() / maxOf(a.length, b.length)
    /** Rough sound-alike key: ch/ph/ck/c/q become k or f, vowels after the first letter drop out, repeats collapse. */
    private fun phon(s: String): String {
        val t = norm(s).replace(" ", "").replace("ph", "f").replace("ch", "k").replace("ck", "k").replace("c", "k").replace("q", "k").replace("x", "ks").replace("z", "s")
        val sb = StringBuilder()
        for ((i, ch) in t.withIndex()) {
            if (i > 0 && ch in "aeiouyh") continue
            if (sb.isNotEmpty() && sb.last() == ch) continue
            sb.append(ch)
        }
        return sb.toString()
    }
    private fun score(q: String, name: String): Double {
        val a = norm(q); val b = norm(name)
        if (a.isBlank() || b.isBlank()) return 0.0
        var best = sim(a, b)
        val pa = phon(a); val pb = phon(b)
        if (pa.length >= 3 && pa == pb) best = maxOf(best, 0.9)
        else if (pa.length >= 3 && pb.length >= 3) best = maxOf(best, sim(pa, pb) * 0.85)
        if (a.length >= 4 && (b.startsWith(a) || b.contains(" $a"))) best = maxOf(best, 0.85)
        if (b.length >= 4 && a.contains(b)) best = maxOf(best, 0.85)
        return best
    }
    /** Best sound-alike among [items], only when it is clearly better than the runner-up. */
    private fun <T> fuzzyPick(q: String, items: List<T>, names: (T) -> List<String>): T? {
        val scored = items.map { it to (names(it).maxOfOrNull { n -> score(q, n) } ?: 0.0) }.sortedByDescending { it.second }
        val top = scored.firstOrNull() ?: return null
        if (top.second < 0.72) return null
        if (scored.size > 1 && top.second - scored[1].second < 0.05) return null
        return top.first
    }

    private fun matchPhrase(p: String, c: String, cKeep: String, a: ActionDef, app: AppDef?): Pair<Boolean, Map<String, String>> {
        val vars = a.inputs
        if (vars.isEmpty()) {
            val suffix = app?.let { norm(it.label) }
            val ok = c == p || (suffix != null && (c == "$p on $suffix" || c == "$p in $suffix" || c == "$suffix $p"))
            return ok to emptyMap()
        }
        // Build a regex from the phrase: each {var} becomes a capture group; literal text must match.
        val parts = VAR_RX.split(p)
        val names = VAR_RX.findAll(p).map { it.groupValues[1].trim() }.toList()
        val rxKey = p + "\u0000" + (app?.label ?: "")
        val rx = rxCache.getOrPut(rxKey) { Regex("^" + parts.joinToString("(.+?)") { Regex.escape(it) } + "(?: (?:on|in) ${Regex.escape(app?.let { norm(it.label) } ?: "")})?$") }
        val m = rx.find(c)
        if (m != null && names.isNotEmpty()) return true to names.indices.associate { i ->
            val g = m.groups[i + 1]!!
            names[i] to (if (cKeep.length == c.length) cKeep.substring(g.range.first, g.range.last + 1) else g.value).trim()
        }
        // action named without variables in the sentence ("send message"): match literal prefix, inputs missing
        val literal = parts.joinToString(" ").trim()
        if (literal.isNotBlank() && (c == literal || c.startsWith("$literal "))) return true to emptyMap()
        return false to emptyMap()
    }
}
