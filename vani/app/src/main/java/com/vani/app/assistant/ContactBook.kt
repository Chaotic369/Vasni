package com.vani.app.assistant

import android.content.Context
import com.vani.app.VaniApp
import com.vani.app.data.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** A person the user told Vani about. [number] is used for calls; [whatsapp] / [telegram] are only set when they differ from it. */
@Serializable
data class BookContact(val name: String, val number: String = "", val whatsapp: String = "", val telegram: String = "")

/** "When I say [alias], open this exact app." */
@Serializable
data class BookApp(val alias: String, val packageName: String)

@Serializable
data class Book(val contacts: List<BookContact> = emptyList(), val apps: List<BookApp> = emptyList(), val cc: String = "91")

/** Contacts and app names the user taught Vani by talking or typing. Stored on the phone, read by every Live session. */
object ContactBook {
    private val lock = Any()
    private val EXTRA = Regex("^(wa|whatsapp|tg|telegram)\\s*[=:]\\s*(.+)$", RegexOption.IGNORE_CASE)
    private fun file(c: Context) = java.io.File(c.filesDir, "contact_book.json")
    private fun norm(s: String) = s.lowercase().replace(Regex("\\s+"), " ").trim()

    fun load(c: Context): Book = synchronized(lock) { runCatching { AppJson.decodeFromString<Book>(file(c).readText()) }.getOrDefault(Book()) }
    private fun write(c: Context, b: Book) { runCatching { file(c).writeText(AppJson.encodeToString(b)) } }

    fun save(c: Context, name: String, number: String, wa: String, tg: String): BookContact = synchronized(lock) {
        val b = load(c); val key = norm(name)
        val old = b.contacts.firstOrNull { norm(it.name) == key }
        val n = BookContact(
            name = old?.name ?: name.trim(),
            number = number.trim().ifBlank { old?.number.orEmpty() },
            whatsapp = wa.trim().ifBlank { old?.whatsapp.orEmpty() },
            telegram = tg.trim().ifBlank { old?.telegram.orEmpty() },
        )
        write(c, b.copy(contacts = b.contacts.filter { norm(it.name) != key } + n))
        n
    }

    /** Saves in the book and also as a call shortcut, so "call <name>" works without the AI too. */
    suspend fun remember(app: VaniApp, name: String, number: String, wa: String, tg: String): BookContact {
        val c = save(app, name, number, wa, tg)
        if (c.number.isNotBlank()) app.repo.saveAlias(ContactAlias(c.name, c.name, c.number))
        return c
    }

    private fun lev(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            for (j in 1..b.length) cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            prev = cur
        }
        return prev[b.length]
    }

    /** Exact name first, then a single unambiguous partial match (first name, prefix) or a one-letter slip in a long name. Ambiguous = null. */
    fun findContact(c: Context, q: String): BookContact? {
        val key = norm(q)
        if (key.isEmpty()) return null
        val all = load(c).contacts
        all.firstOrNull { norm(it.name) == key }?.let { return it }
        if (key.length < 2) return null
        val part = all.filter { val n = norm(it.name); n.startsWith(key) || n.split(' ').contains(key) }
        if (part.size == 1) return part[0]
        if (part.size > 1 || key.length < 5) return null
        return all.filter { lev(norm(it.name), key) <= 1 }.singleOrNull()
    }

    /** Removes a person (exact name). Returns the stored name, or null when nobody has that name. */
    fun forget(c: Context, name: String): String? = synchronized(lock) {
        val b = load(c); val key = norm(name)
        val old = b.contacts.firstOrNull { norm(it.name) == key } ?: return@synchronized null
        write(c, b.copy(contacts = b.contacts.filter { it !== old }))
        old.name
    }

    fun forgetApp(c: Context, alias: String): Boolean = synchronized(lock) {
        val b = load(c); val key = norm(alias)
        if (b.apps.none { norm(it.alias) == key }) return@synchronized false
        write(c, b.copy(apps = b.apps.filter { norm(it.alias) != key }))
        true
    }

    /** Adds the entries of [other] (from a backup); same names are replaced. */
    fun merge(c: Context, other: Book) = synchronized(lock) {
        val b = load(c)
        val cn = other.contacts.map { norm(it.name) }.toSet()
        val an = other.apps.map { norm(it.alias) }.toSet()
        write(c, b.copy(contacts = b.contacts.filter { norm(it.name) !in cn } + other.contacts, apps = b.apps.filter { norm(it.alias) !in an } + other.apps))
    }

    private fun digitsOf(raw0: String, cc: String): String? {
        val raw = raw0.trim()
        var d = raw.filter(Char::isDigit)
        if (!raw.startsWith("+") && d.length == 10) d = cc + d
        return d.takeIf { it.length >= 8 }
    }

    /** International digits for wa.me. A bare 10 digit number gets the country code [cc]. */
    fun waDigits(b: BookContact, cc: String = "91"): String? = digitsOf(b.whatsapp.ifBlank { b.number }, cc)

    fun tgDigits(b: BookContact, cc: String = "91"): String? = digitsOf(b.telegram.ifBlank { b.number }, cc)

    fun cc(c: Context): String = load(c).cc

    /** Sets the country code used for bare 10 digit numbers. Returns the digits kept, or "" when none were given. */
    fun setCc(c: Context, v: String): String = synchronized(lock) {
        val d = v.filter(Char::isDigit).trimStart('0')
        if (d.isEmpty()) return@synchronized ""
        write(c, load(c).copy(cc = d))
        d
    }

    fun saveApp(c: Context, alias: String, pkg: String) = synchronized(lock) {
        val b = load(c); val key = norm(alias)
        write(c, b.copy(apps = b.apps.filter { norm(it.alias) != key } + BookApp(alias.trim(), pkg)))
    }

    fun findApp(c: Context, alias: String): String? {
        val key = norm(alias)
        if (key.isEmpty()) return null
        return load(c).apps.firstOrNull { norm(it.alias) == key }?.packageName
    }

    /** "Mom=9876543210" or "Mom=+919876543210,wa=+919811111111,tg=+919822222222", entries separated by | , ; or new lines. */
    fun parseBulk(text: String): List<BookContact> = text.split('|', '\n', ';').mapNotNull { row ->
        val i = row.indexOf('=')
        if (i <= 0) return@mapNotNull null
        val name = row.substring(0, i).trim()
        val parts = row.substring(i + 1).split(',')
        var wa = ""; var tg = ""
        for (p in parts.drop(1)) {
            val m = EXTRA.find(p.trim()) ?: continue
            if (m.groupValues[1].lowercase().startsWith("w")) wa = m.groupValues[2].trim() else tg = m.groupValues[2].trim()
        }
        val num = parts[0].trim()
        if (name.isEmpty() || (num.isEmpty() && wa.isEmpty() && tg.isEmpty())) null else BookContact(name, num, wa, tg)
    }

    fun describe(b: BookContact): String =
        "Saved ${b.name}: number ${b.number.ifBlank { "(none)" }}; WhatsApp ${b.whatsapp.ifBlank { "same number" }}; Telegram ${b.telegram.ifBlank { "same number" }}."

    /** Prompt text: how to use the book, plus what is in it. */
    fun note(c: Context): String {
        val b = load(c)
        val sb = StringBuilder("\n\nCONTACTS AND APP NAMES (taught by the user, stored on the phone; never ask for them again):\n")
        sb.append("- When the user gives you a person's number, or many at once, call save_contact or save_contacts right away, exactly as said. The number is used for calls AND for WhatsApp and Telegram; fill whatsapp or telegram only when the user says they differ.\n")
        sb.append("- call X: use call with name. WhatsApp to X: whatsapp_message or send_media with contact. Telegram to X: telegram_message with contact and optional text. Always pass the saved NAME, never a number: the phone looks the number up itself.\n")
        sb.append("- Forget a person: forget_contact. Forget an app name: forget_app_name. If the user says which country bare 10 digit numbers belong to, call set_country_code. If two saved people match what the user said, ask which one.\n")
        sb.append("- When the user wants a name to always mean one app (two apps share a name): if unsure which, call find_apps, ask which one they mean, then call save_app_name with its packageName. launch_app uses it from then on.\n")
        if (b.contacts.isNotEmpty()) {
            sb.append("Saved contacts:\n")
            b.contacts.take(80).forEach {
                sb.append("- ${it.name}")
                if (it.number.isBlank()) sb.append(" (no call number)")
                if (it.whatsapp.isNotBlank()) sb.append(" (separate WhatsApp number)")
                if (it.telegram.isNotBlank()) sb.append(" (separate Telegram number)")
                sb.append('\n')
            }
        }
        if (b.apps.isNotEmpty()) {
            sb.append("Saved app names:\n")
            b.apps.take(40).forEach { sb.append("- \"${it.alias}\" = ${it.packageName}\n") }
        }
        return sb.toString()
    }
}
