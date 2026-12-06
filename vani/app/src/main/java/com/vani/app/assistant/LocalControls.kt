package com.vani.app.assistant

/**
 * Fast, AI-free phone controls (English and a little Hinglish). Input is already normalised:
 * lowercase, punctuation removed, single spaces, leading "please / vani ..." stripped.
 * Returns a tool call for the Live tool set (system_action, global_action, open_settings, scroll, clipboard, ...).
 * [LocalIntent.Control.say] is spoken on success; empty means "speak the tool's own note" (battery level, time...).
 */
object LocalControls {
    private fun sys(key: String, value: String = "", say: String = "") =
        LocalIntent.Control("system_action", mapOf("key" to key, "value" to value), say)
    private fun glob(action: String, say: String) = LocalIntent.Control("global_action", mapOf("action" to action), say)

    private val noise = setOf("turn", "switch", "set", "the", "my", "please", "pls", "mode", "kar", "karo", "do", "dena", "de", "ko", "ka", "ki", "phone", "hai", "toggle", "a", "to", "now")
    private val onW = setOf("on", "enable", "start", "chalu", "chalao", "jalao", "jala", "activate")
    private val offW = setOf("off", "disable", "band", "bandh", "bujhao", "bujha", "deactivate", "stop")

    /** spoken name -> (system_action key, default value when no on/off was said) */
    private val toggles: Map<String, Pair<String, String>> = buildMap {
        for (n in listOf("wifi", "wi fi")) put(n, "wifi" to "toggle")
        for (n in listOf("bluetooth", "bt", "blue tooth")) put(n, "bluetooth" to "toggle")
        for (n in listOf("airplane", "aeroplane", "flight", "airplane mode", "flight mode")) put(n, "airplane" to "toggle")
        put("nfc", "nfc" to "toggle")
        for (n in listOf("location", "gps")) put(n, "location" to "toggle")
        for (n in listOf("dnd", "do not disturb", "dont disturb", "do not disturb mode")) put(n, "dnd" to "on")
        for (n in listOf("flashlight", "flash light", "torch", "flash")) put(n, "flashlight" to "toggle")
        for (n in listOf("rotation", "auto rotate", "autorotate", "auto rotation", "screen rotation", "rotate")) put(n, "rotation" to "auto")
        for (n in listOf("hotspot", "hot spot", "tethering")) put(n, "hotspot" to "toggle")
        for (n in listOf("battery saver", "power saving", "power saver", "battery saving")) put(n, "battery_saver" to "toggle")
        for (n in listOf("dark", "dark theme", "dark mode")) put(n, "dark_mode" to "on")
    }
    private val labels = mapOf("wifi" to "Wi-Fi", "bluetooth" to "Bluetooth", "airplane" to "Airplane mode", "nfc" to "NFC", "location" to "Location", "dnd" to "Do not disturb",
        "flashlight" to "Flashlight", "rotation" to "Rotation", "hotspot" to "Hotspot", "battery_saver" to "Battery saver", "dark_mode" to "Dark mode")

    private val pages = mapOf(
        "wifi" to "wifi", "wi fi" to "wifi", "bluetooth" to "bluetooth", "airplane" to "airplane", "airplane mode" to "airplane", "flight mode" to "airplane",
        "display" to "display", "brightness" to "display", "sound" to "sound", "sounds" to "sound", "volume" to "volume", "sound and vibration" to "sound",
        "battery" to "battery", "battery optimization" to "battery_optimization", "apps" to "apps", "app" to "apps", "default apps" to "default_apps",
        "location" to "location", "security" to "security", "storage" to "storage", "date" to "date", "date and time" to "date", "time" to "date",
        "language" to "language", "languages" to "language", "about" to "about", "about phone" to "about", "developer" to "developer", "developer options" to "developer",
        "vpn" to "vpn", "data" to "data", "mobile data" to "data", "data usage" to "data", "accessibility" to "accessibility", "nfc" to "nfc", "internet" to "internet", "network" to "internet",
        "usage access" to "usage_access", "notification access" to "notification_access",
    )

    private fun streamOf(w: String?): String = when (w) { "ring", "ringer" -> "ring"; "alarm" -> "alarm"; "notification" -> "notification"; "call" -> "call"; else -> "music" }

    private fun unitSeconds(n: Double, u: String): Int = (n * when (u.take(1)) { "h" -> 3600; "m" -> 60; else -> 1 }).toInt()

    private fun hhmm(h0: Int, m: Int, ap: String?): String? {
        var h = h0
        val a = ap?.replace(" ", "")
        if (a == "pm" && h < 12) h += 12
        if (a == "am" && h == 12) h = 0
        if (h !in 0..23 || m !in 0..59) return null
        return "%02d:%02d".format(h, m)
    }

    private val rx0 = Regex("""^(?:go )?home(?: screen)?$|^go to home$""")
    private val rx1 = Regex("""^(?:go )?back$|^peeche(?: jao)?$""")
    private val rx2 = Regex("""^(?:recents?|recent apps|show recent apps|open recent apps|overview|app switcher)$""")
    private val rx3 = Regex("""^(?:open |show |pull down )?(?:the )?notifications?(?: panel| shade| bar)?$""")
    private val rx4 = Regex("""^(?:open |show |pull down )?(?:the )?quick settings(?: panel)?$""")
    private val rx5 = Regex("""^(?:close|dismiss|hide) (?:the )?(?:notifications?|shade|panel|quick settings)$""")
    private val rx6 = Regex("""^(?:open |show )?(?:the )?power (?:menu|dialog)$""")
    private val rx7 = Regex("""^(?:lock(?: the)?(?: phone| screen)?|screen off|turn off(?: the)? screen|sleep|screen band(?: karo)?)$""")
    private val rx8 = Regex("""^(?:take (?:a )?)?screen ?shot(?: lo| le)?$""")
    private val rx9 = Regex("""^(?:split screen|split the screen)$""")
    private val rx10 = Regex("""^(?:all apps|app drawer|open app drawer|show all apps)$""")
    private val rx11 = Regex("""^(copy|cut|paste)(?: this| it| that| text)?$""")
    private val rx12 = Regex("""^select all$""")
    private val rx13 = Regex("""^scroll (up|down|left|right)$""")
    private val rx14 = Regex("""^scroll (?:to )?(?:the )?(top|bottom)$""")
    private val rx15 = Regex("""^(?:set )?(?:(media|music|ring|ringer|alarm|notification|call) )?volume(?: to| at)? (up|down|max|maximum|full|min|minimum|mute|\d{1,3})(?: percent)?$""")
    private val rx16 = Regex("""^(increase|raise|turn up|decrease|lower|reduce|turn down)(?: the)?(?: (media|music|ring|ringer|alarm|notification|call))? volume$""")
    private val rx17 = Regex("""^(?:louder|volume badhao|awaaz badhao|volume up kar(?:o)?|volume increase)$""")
    private val rx18 = Regex("""^(?:quieter|softer|volume kam kar(?:o)?|awaaz kam kar(?:o)?|volume ghatao|volume decrease)$""")
    private val rx19 = Regex("""^(mute|unmute)(?: the)?(?: phone| sound| volume| music| media)?$""")
    private val rx20 = Regex("""^(?:(?:turn on|switch to|set|put(?: the phone)? (?:on|in)|go (?:on|to)|enable) )?(silent|vibrate|vibration|normal|general)(?: mode)?$""")
    private val rx21 = Regex("""^(play|pause|resume|stop|next|skip|previous)(?: the)?(?: song| track| music| video| audio| playback)?$|^(?:gana|gaana|song|music) (?:band|ruko|roko|rok do|chalu|chalao)(?: karo| kar do)?$""")
    private val rx22 = Regex("""^(?:clear|dismiss|remove|delete|hata do|hatao|saaf karo)(?: all| sab| saare| sare)?(?: the)? notifications?(?: clear| hata do| hatao)?$|^notifications? (?:clear|hatao|hata do|saaf karo)(?: karo)?$""")
    private val rx23 = Regex("""^(?:set )?brightness(?: to| at)? (\d{1,3})(?: percent)?$""")
    private val rx24 = Regex("""^(?:set )?brightness(?: to)? (max|maximum|full|min|minimum|low|auto|up|down)$""")
    private val rx25 = Regex("""^(increase|raise|turn up|decrease|lower|reduce|turn down) (?:the )?brightness$""")
    private val rx26 = Regex("""^(?:auto brightness|automatic brightness)(?: on)?$""")
    private val rx27 = Regex("""^(?:set |start )?(?:a |an )?(\d+(?:\.\d+)?) ?(second|sec|minute|min|hour|hr)s? timer$""")
    private val rx28 = Regex("""^(?:set |start )?(?:a |an )?timer(?: for| of)? (\d+(?:\.\d+)?) ?(second|sec|minute|min|hour|hr)s?$""")
    private val rx29 = Regex("""^(?:set |make )?(?:an? )?alarm(?: for| at)? (\d{1,2})(?: (\d{2}))?\s*(a m|am|p m|pm)?$|^wake me(?: up)?(?: at)? (\d{1,2})(?: (\d{2}))?\s*(a m|am|p m|pm)?$""")
    private val rx30 = Regex("""^(?:show|open) (?:my )?alarms$""")
    private val rx31 = Regex("""^(?:show|open) (?:my )?timers$""")
    private val rx32 = Regex("""^(?:what(?: s| is)?(?: the)? )?(?:my )?(?:battery(?: level| percentage| status| left)?|how much battery(?: is left| do i have)?)$|^kitni battery(?: hai| bachi hai)?$""")
    private val rx33 = Regex("""^(?:what(?: s| is)?(?: the)? )?(?:current )?time(?: is it| now)?$|^what time is it$|^kitne baje(?: hain?)?$""")
    private val rx34 = Regex("""^(?:what(?: s| is)?(?: the)? )?(?:today s |todays |current )?date(?: today)?$|^what day is it(?: today)?$""")
    private val rx35 = Regex("""^(?:take|click|capture) (?:a |an )?(photo|picture|pic|selfie)$""")
    private val rx36 = Regex("""^(?:record|shoot|take) (?:a )?video$""")
    private val rx37 = Regex("""^(?:call|dial) ((?:\d ?){5,15})$""")
    private val rx38 = Regex("""^(?:open |show |go to |take me to )?(?:the )?(.+?) settings?$""")

    // ---- patterns, compiled once (they used to be rebuilt on every spoken command). rx0..rx38 are the original controls, in order of appearance in match().
    private val rxOrient = Regex("""^(?:(?:rotate|turn|switch|go|set)(?: the)?(?: screen)?(?: to)? )?(landscape|portrait)(?: mode)?$""")
    private val rxTimeoutSecs = Regex("""^(?:set )?(?:the )?screen (?:timeout|time out)(?: to| at)? (\d+) ?(second|sec|minute|min)s?$""")
    private val rxNeverSleep = Regex("""^(?:never sleep|keep (?:the )?screen on|stay awake|dont sleep|screen never sleeps?)$""")
    private val rxWake = Regex("""^(?:wake(?: up)?(?: the)? (?:screen|phone)|screen on|turn on(?: the)? screen|wake up)$""")
    private val rxTextSize1 = Regex("""^(?:make )?(?:the )?(?:text|font|font size|text size)(?: a little)? (bigger|larger|smaller|small|big|large)$""")
    private val rxTextSize2 = Regex("""^(increase|decrease|reduce|raise|lower|bigger|larger|smaller)(?: the)? (?:text|font)(?: size)?$""")
    private val rxPlayPause = Regex("""^(?:play pause|play or pause|play slash pause|toggle (?:the )?(?:media|music|playback|song))$""")
    private val rxOpenGeneric = Regex("""^(?:open|launch|start) (?:the )?(camera|clock|calculator|calendar|contacts|messages|gallery|browser|maps|music|email)(?: app)?$""")
    private val rxAllSettings = Regex("""^(?:open |show )?(?:all |the )?settings$""")
    private val rxStopTimer = Regex("""^(?:stop|cancel|dismiss|delete|turn off)(?: the| my)? timer$""")
    private val rxStopAlarm = Regex("""^(?:cancel|dismiss|delete|stop|turn off)(?: the| my| next)? alarm$""")
    private val rxSwipe = Regex("""^swipe (left|right|up|down)$""")
    private val rxRefresh = Regex("""^(?:refresh|reload|pull to refresh|refresh (?:the )?(?:page|screen))$""")
    private val rxTop = Regex("""^(?:go to |jump to )?(?:the )?top$""")
    private val rxZoom = Regex("""^zoom (in|out)$""")
    private val rxPressKey = Regex("""^(?:press|hit) (enter|search)$""")
    private val rxEnter = Regex("""^enter$""")
    private val rxHold = Regex("""^(?:long press|long tap|long click|hold)(?: on)?(?: the)? (.+)$""")
    private val rxTap = Regex("""^(?:tap|click)(?: on)?(?: the)? (.+)$""")
    private val rxWhichApp = Regex("""^(?:which|what) app (?:is |am i )?(?:open|this|running|in front|using|on screen)$|^current app$""")
    private val rxWifiState = Regex("""^(?:am i (?:on|connected to) (?:the )?wi ?fi|is (?:the |my )?wi ?fi (?:on|connected|enabled))$""")
    private val rxBtState = Regex("""^is (?:the |my )?(?:bluetooth|bt|blue tooth) (?:on|connected|enabled)$""")
    private val rxStorage = Regex("""^(?:how much )?(?:storage|space)(?: is)?(?: left| free| available)?$|^how much (?:storage|space) (?:is )?(?:left|free|available)$""")
    private val rxCharging = Regex("""^(?:am i charging|is (?:my )?phone charging|charging status|is it charging)$""")
    private val rxCalc = Regex("""^(?:calculate |calculator |what s |what is |whats )?(\d+(?:\.\d+)?) (plus|minus|times|multiplied by|x|into|divided by|over) (\d+(?:\.\d+)?)$""")
    private val rxYoutube = Regex("""^(?:search |find |play )(.+?) (?:on|in) youtube$""")
    private val rxMaps = Regex("""^(?:search |find )(.+?) (?:on|in) (?:google )?maps$|^(?:navigate|directions?) to (.+)$""")
    private val rxSite = Regex("""^(?:open|go to|visit) (?:www )?([a-z0-9-]+)(?: dot | )(com|org|net|io|edu|gov)$""")
    private val rxGoogle = Regex("""^(?:google|search(?: google)?(?: for)?) (.+)$""")
    private val rxNum = Regex("""\b(?:zero|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety|hundred)\b""")
    private val rxNonWord = Regex("[^\\p{L}\\p{N} ]")
    private val rxSpaces = Regex("\\s+")

    private val UP_WORDS = setOf("bigger", "larger", "big", "large", "increase", "raise")
    private val NOT_QUERY = setOf("this", "screen", "the screen", "this screen", "it", "that")
    private val ONES = mapOf("zero" to 0, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9,
        "ten" to 10, "eleven" to 11, "twelve" to 12, "thirteen" to 13, "fourteen" to 14, "fifteen" to 15, "sixteen" to 16, "seventeen" to 17, "eighteen" to 18, "nineteen" to 19)
    private val TENS = mapOf("twenty" to 20, "thirty" to 30, "forty" to 40, "fifty" to 50, "sixty" to 60, "seventy" to 70, "eighty" to 80, "ninety" to 90)

    private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")

    /** Spoken numbers to digits: "fifty" -> 50, "twenty five" -> 25, "seven thirty" -> "7 30" (two numbers), "one hundred twenty" -> 120. */
    internal fun digitize(c: String): String {
        if (!rxNum.containsMatchIn(c)) return c
        val out = ArrayList<String>(); var cur = 0; var open = false; var last = 0   // last: 1 ones, 2 teen, 3 tens, 4 hundred
        fun flush() { if (open) { out += cur.toString(); cur = 0; open = false; last = 0 } }
        for (t in c.split(' ')) {
            val o = ONES[t]; val te = TENS[t]
            when {
                o != null && o < 10 -> { if (open && last != 3 && last != 4) flush(); cur += o; open = true; last = 1 }
                o != null -> { if (open && last != 4) flush(); cur += o; open = true; last = 2 }
                te != null -> { if (open && last != 4) flush(); cur += te; open = true; last = 3 }
                t == "hundred" && open && last == 1 -> { cur *= 100; last = 4 }
                else -> { flush(); out += t }
            }
        }
        flush()
        return out.joinToString(" ")
    }

    private fun calc(a: String, op: String, b: String): String? {
        val x = a.toDoubleOrNull() ?: return null; val y = b.toDoubleOrNull() ?: return null
        val r = when (op) { "plus" -> x + y; "minus" -> x - y; "times", "multiplied by", "x", "into" -> x * y
            else -> { if (y == 0.0) return "I cannot divide by zero."; x / y } }
        fun f(d: Double) = if (d == Math.floor(d) && Math.abs(d) < 1e12) d.toLong().toString() else "%.4f".format(d).trimEnd('0').trimEnd('.')
        return "${f(x)} $op ${f(y)} is ${f(r)}."
    }

    // ---- early firing: run a command while the user is still finishing the sentence ----
    private val FILLER = setOf("vani", "hey", "ok", "please", "can", "you", "could")
    /** One-word commands that people often continue into a longer sentence ("play despacito", "next week"): wait a little longer for those. */
    private val SLOW_WORDS = setOf("play", "resume", "stop", "next", "skip", "previous", "mute", "unmute", "silent", "normal", "vibrate", "copy", "cut", "paste")
    private val NUM_WORDS = ONES.keys + TENS.keys + "hundred"
    const val EARLY_FAST_MS = 150
    const val EARLY_SLOW_MS = 500

    /**
     * How long the recognised text must stay unchanged before [c] may run without waiting for the end-of-speech pause,
     * or null when it must wait for the end of the sentence (a number or free text could still be coming).
     * Commands ending in a number wait longer so "volume to 5" is not run before "0" arrives.
     */
    fun earlyDelayMs(spoken: String, c: LocalIntent.Control): Int? {
        val key = c.args["key"]
        if (c.tool.startsWith("save_") || c.tool == "call" || c.tool == "tap_element" || c.tool == "hold_element" || c.tool == "web_search" || c.tool == "open_url") return null
        if (c.tool == "system_action" && key == "say") return null
        val toks = spoken.lowercase().replace(rxNonWord, " ").replace(rxSpaces, " ").trim().split(" ").filter { it.isNotEmpty() && it !in FILLER }
        if (toks.isEmpty()) return null
        val last = toks.last()
        if (key == "alarm") return if (last == "am" || last == "pm" || last == "m") EARLY_SLOW_MS else null
        if (last.all { it.isDigit() } || last in NUM_WORDS) return EARLY_SLOW_MS
        if (toks.size == 1 && toks[0] in SLOW_WORDS) return EARLY_SLOW_MS
        return EARLY_FAST_MS
    }

    fun match(c0: String): LocalIntent.Control? {
        if (c0.isBlank() || c0.length > 80) return null
        val c = digitize(c0)   // "volume to fifty" -> "volume to 50", "alarm seven thirty" -> "alarm 7 30"

        // ---- navigation / system gestures
        when {
            rx0.matches(c) -> return glob("home", "Home.")
            rx1.matches(c) -> return glob("back", "Back.")
            rx2.matches(c) -> return glob("recents", "Recent apps.")
            rx3.matches(c) -> return glob("notifications", "Notifications.")
            rx4.matches(c) -> return glob("quick_settings", "Quick settings.")
            rx5.matches(c) -> return glob("dismiss_shade", "Closed.")
            rx6.matches(c) -> return glob("power_dialog", "Power menu.")
            rx7.matches(c) -> return glob("lock_screen", "Screen off.")
            rx8.matches(c) -> return glob("screenshot", "Screenshot taken.")
            rx9.matches(c) -> return glob("split_screen", "Split screen.")
            rx10.matches(c) -> return glob("all_apps", "All apps.")
        }

        // ---- text and scrolling
        rx11.find(c)?.let { return LocalIntent.Control("clipboard", mapOf("action" to it.groupValues[1]), "Done.") }
        if (rx12.matches(c)) return LocalIntent.Control("select_text", mapOf("op" to "all"), "Selected.")
        rx13.find(c)?.let { return LocalIntent.Control("scroll", mapOf("direction" to it.groupValues[1]), "") }
        rx14.find(c)?.let { return LocalIntent.Control("scroll", mapOf("direction" to if (it.groupValues[1] == "top") "up" else "down", "mode" to it.groupValues[1]), "") }

        // ---- volume, mute, ringer, media
        rx15.find(c)?.let { m ->
            val w = m.groupValues[2]; val st = streamOf(m.groupValues[1].ifBlank { null })
            val v = when (w) { "max", "maximum", "full" -> "max"; "min", "minimum", "mute" -> "min"; "up", "down" -> w; else -> w.toInt().coerceIn(0, 100).toString() + "%" }
            return sys("volume", "$st:$v")
        }
        rx16.find(c)?.let { m ->
            val up = m.groupValues[1] in setOf("increase", "raise", "turn up")
            return sys("volume", streamOf(m.groupValues[2].ifBlank { null }) + ":" + if (up) "up" else "down")
        }
        if (rx17.matches(c)) return sys("volume", "music:up")
        if (rx18.matches(c)) return sys("volume", "music:down")
        rx19.find(c)?.let { return sys("mute", if (it.groupValues[1] == "mute") "on" else "off", if (it.groupValues[1] == "mute") "Muted." else "Unmuted.") }
        rx20.find(c)?.let { return sys("ringer", it.groupValues[1].let { w -> if (w == "general") "normal" else w }) }
        rx21.find(c)?.let { m ->
            val w = m.groupValues[1].ifBlank { if (c.contains("chalu") || c.contains("chalao")) "play" else "pause" }
            val v = when (w) { "next", "skip" -> "next"; "previous" -> "previous"; "play", "resume" -> "play"; else -> "pause" }
            return sys("media", v, "")
        }

        if (rx22.matches(c)) return sys("clear_notifications", "", "")

        // ---- brightness
        rx23.find(c)?.let { return sys("brightness", it.groupValues[1].toInt().coerceIn(0, 100).toString()) }
        rx24.find(c)?.let { m ->
            return sys("brightness", when (m.groupValues[1]) { "maximum" -> "max"; "minimum" -> "min"; else -> m.groupValues[1] })
        }
        rx25.find(c)?.let { m ->
            return sys("brightness", if (m.groupValues[1] in setOf("increase", "raise", "turn up")) "up" else "down")
        }
        if (rx26.matches(c)) return sys("brightness", "auto")

        // ---- timers, alarms, clock facts
        rx27.find(c)?.let { m ->
            val s = unitSeconds(m.groupValues[1].toDouble(), m.groupValues[2]); return sys("timer", s.toString(), "Timer set.")
        }
        rx28.find(c)?.let { m ->
            val s = unitSeconds(m.groupValues[1].toDouble(), m.groupValues[2]); return sys("timer", s.toString(), "Timer set.")
        }
        rx29.find(c)?.let { m ->
            val g = m.groupValues
            val h = (g[1].ifBlank { g[4] }).toInt(); val mi = (g[2].ifBlank { g[5] }).ifBlank { "0" }.toInt(); val ap = g[3].ifBlank { g[6] }.ifBlank { null }
            hhmm(h, mi, ap)?.let { t -> return sys("alarm", t, "Alarm set for $t.") }
        }
        if (rx30.matches(c)) return sys("show_alarms", "", "Alarms.")
        if (rx31.matches(c)) return sys("show_timers", "", "Timers.")
        if (rx32.matches(c)) return sys("battery")
        if (rx33.matches(c)) return sys("time")
        if (rx34.matches(c)) return sys("date")

        // ---- camera and calls by number
        rx35.find(c)?.let { return sys("camera", if (it.groupValues[1] == "selfie") "selfie" else "still") }
        if (rx36.matches(c)) return sys("camera", "video")
        rx37.find(c)?.let { return LocalIntent.Control("call", mapOf("number" to it.groupValues[1].replace(" ", "")), "") }

        // ---- quick wins on existing actions
        rxOrient.find(c)?.let { return sys("rotation", it.groupValues[1], "Rotation: ${it.groupValues[1]}.") }
        rxTimeoutSecs.find(c)?.let { m -> val s = unitSeconds(m.groupValues[1].toDouble(), m.groupValues[2]); return sys("screen_timeout", s.toString(), "Screen timeout $s seconds.") }
        if (rxNeverSleep.matches(c)) return sys("screen_timeout", "1800", "Screen stays on for 30 minutes.")
        if (rxWake.matches(c)) return sys("wake_screen", "", "Screen on.")
        rxTextSize1.find(c)?.let { return sys("font_scale", if (it.groupValues[1] in UP_WORDS) "up" else "down", "") }
        rxTextSize2.find(c)?.let { return sys("font_scale", if (it.groupValues[1] in UP_WORDS) "up" else "down", "") }
        if (rxPlayPause.matches(c)) return sys("media", "play_pause", "")
        rxOpenGeneric.find(c)?.let { m -> val n = m.groupValues[1]; return LocalIntent.Control("launch_app", mapOf("appName" to n, "fast" to "true"), "Opening $n.") }
        if (rxAllSettings.matches(c)) return LocalIntent.Control("open_settings", mapOf("page" to "settings"), "Settings.")
        if (rxStopTimer.matches(c)) return sys("dismiss_timer", "", "Timer stopped.")
        if (rxStopAlarm.matches(c)) return sys("dismiss_alarm", "", "Alarm dismissed.")

        // ---- gestures
        rxSwipe.find(c)?.let { m ->
            val (x1, y1, x2, y2) = when (m.groupValues[1]) { "left" -> listOf(0.8, 0.5, 0.2, 0.5); "right" -> listOf(0.2, 0.5, 0.8, 0.5); "up" -> listOf(0.5, 0.75, 0.5, 0.25); else -> listOf(0.5, 0.3, 0.5, 0.75) }
            return LocalIntent.Control("drag", mapOf("x1" to "$x1", "y1" to "$y1", "x2" to "$x2", "y2" to "$y2", "durationMs" to "250"), "")
        }
        if (rxRefresh.matches(c)) return LocalIntent.Control("drag", mapOf("x1" to "0.5", "y1" to "0.3", "x2" to "0.5", "y2" to "0.8", "durationMs" to "450"), "Refreshing.")
        if (rxTop.matches(c)) return LocalIntent.Control("scroll", mapOf("direction" to "up", "mode" to "top"), "")
        rxZoom.find(c)?.let { return LocalIntent.Control("pinch", mapOf("zoom" to it.groupValues[1]), "") }
        rxPressKey.find(c)?.let { return LocalIntent.Control("press_key", mapOf("key" to it.groupValues[1].uppercase()), "") }
        if (rxEnter.matches(c)) return LocalIntent.Control("press_key", mapOf("key" to "ENTER"), "")
        rxHold.find(c)?.let { return LocalIntent.Control("hold_element", mapOf("query" to it.groupValues[1].trim()), "") }
        rxTap.find(c)?.let { m -> val q = m.groupValues[1].trim(); if (q.isNotEmpty()) return LocalIntent.Control("tap_element", mapOf("query" to q), "") }

        // ---- spoken answers (no screen, no AI)
        if (rxWhichApp.matches(c)) return sys("current_app")
        if (rxWifiState.matches(c)) return sys("wifi_state")
        if (rxBtState.matches(c)) return sys("bluetooth_state")
        if (rxStorage.matches(c)) return sys("storage")
        if (rxCharging.matches(c)) return sys("battery")
        rxCalc.find(c)?.let { m -> calc(m.groupValues[1], m.groupValues[2], m.groupValues[3])?.let { r -> return sys("say", r) } }

        // ---- settings pages: "wifi settings", "open display settings"
        rx38.find(c)?.let { m ->
            pages[m.groupValues[1].trim()]?.let { p -> return LocalIntent.Control("open_settings", mapOf("page" to p), "Opening $p settings.") }
        }

        // ---- web: "search cats on youtube", "navigate to the airport", "open youtube dot com", "search for pizza"
        rxYoutube.find(c)?.let { return LocalIntent.Control("open_url", mapOf("url" to "https://www.youtube.com/results?search_query=" + enc(it.groupValues[1])), "Searching YouTube.") }
        rxMaps.find(c)?.let { m -> val q = m.groupValues.drop(1).firstOrNull { it.isNotBlank() }.orEmpty().trim(); if (q.isNotEmpty()) return LocalIntent.Control("open_url", mapOf("url" to "https://www.google.com/maps/search/?api=1&query=" + enc(q)), "Opening Maps.") }
        rxSite.find(c)?.let { return LocalIntent.Control("open_url", mapOf("url" to "https://${it.groupValues[1]}.${it.groupValues[2]}"), "Opening ${it.groupValues[1]}.${it.groupValues[2]}.") }
        rxGoogle.find(c)?.let { m -> val q = m.groupValues[1].trim(); if (q.isNotEmpty() && q !in NOT_QUERY) return LocalIntent.Control("web_search", mapOf("query" to q), "Searching.") }

        // ---- on/off switches: "turn off wifi", "wifi on", "flashlight chalu karo", "airplane mode"
        val toks = c.split(" ")
        if (toks.size <= 7) {
            val on = toks.any { it in onW }; val off = toks.any { it in offW }
            val rem = toks.filter { it !in noise && it !in onW && it !in offW }.joinToString(" ")
            toggles[rem]?.let { (key, def) ->
                val v = when { on && !off -> "on"; off && !on -> "off"; else -> def }
                return sys(key, v)
            }
        }
        return null
    }
}
