package com.vani.app.assistant

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.provider.ContactsContract
import com.vani.app.data.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString

class InstalledApp(val packageName: String, val label: String, val icon: Drawable?)
data class DeviceContact(val name: String, val number: String)

class Repo(private val ctx: Context, private val dao: VaniDao) {
    val apps: Flow<List<AppDef>> = dao.apps().map { l -> l.map { AppDef(it.packageName, it.label, it.manual) } }
    val actions: Flow<List<ActionDef>> = dao.actions().map { l -> l.map { it.toDef() } }
    val aliases: Flow<List<ContactAlias>> = dao.aliases().map { l -> l.map { ContactAlias(it.alias, it.contactName, it.number) } }
    val runs = dao.runs()

    /** Every launchable app from PackageManager. Play flavor sees these via <queries>; personal flavor via QUERY_ALL_PACKAGES. */
    @Volatile private var appCache: List<InstalledApp>? = null
    private val pkgReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { appCache = null }   // an app was installed, removed or changed: rebuild on next use
    }
    init {
        runCatching {
            val f = android.content.IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED); addAction(Intent.ACTION_PACKAGE_REMOVED); addAction(Intent.ACTION_PACKAGE_CHANGED); addDataScheme("package")
            }
            ctx.applicationContext.registerReceiver(pkgReceiver, f)
        }
    }

    /** Cached: loading the label and icon of every launcher app costs hundreds of ms, so it is done once and refreshed only when packages change. */
    fun installedApps(): List<InstalledApp> {
        appCache?.let { return it }
        val pm = ctx.packageManager
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val l = pm.queryIntentActivities(i, 0).map {
            InstalledApp(it.activityInfo.packageName, it.loadLabel(pm).toString(), runCatching { it.loadIcon(pm) }.getOrNull())
        }.distinctBy { it.packageName }.sortedBy { it.label.lowercase() }
        appCache = l
        return l
    }

    /** Icon from PackageManager; falls back to the default activity icon. */
    fun iconFor(pkg: String): Drawable? = runCatching { ctx.packageManager.getApplicationIcon(pkg) }.getOrNull() ?: ctx.packageManager.defaultActivityIcon

    fun isInstalled(pkg: String) = runCatching { ctx.packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false)
    fun launchIntent(pkg: String): Intent? = ctx.packageManager.getLaunchIntentForPackage(pkg)

    suspend fun addApp(pkg: String, label: String, manual: Boolean) { dao.putApp(AppRow(pkg.trim(), label.trim().ifBlank { pkg.trim() }, manual)); invalidate() }
    suspend fun removeApp(pkg: String) { dao.delActionsOf(pkg); dao.delApp(pkg); invalidate() }
    suspend fun saveAction(a: ActionDef): Long { val id = dao.putAction(a.toRow()); invalidate(); return id }
    suspend fun deleteAction(id: Long) { dao.delAction(id); invalidate() }
    suspend fun saveAlias(a: ContactAlias) { dao.putAlias(AliasRow(a.alias.lowercase().trim(), a.contactName, a.number)); invalidate() }
    suspend fun deleteAlias(alias: String) { dao.delAlias(alias); invalidate() }
    suspend fun log(title: String, ok: Boolean, detail: String) = dao.putRun(RunRow(at = System.currentTimeMillis(), title = title, ok = ok, detail = detail))
    suspend fun clearRuns() = dao.clearRuns()

    // ---- in-memory copy of apps / actions / contact shortcuts, so a voice command never waits for the database ----
    private class Cached(val data: Triple<List<AppDef>, List<ActionDef>, List<ContactAlias>>, val matcher: IntentMatcher)
    @Volatile private var cached: Cached? = null
    private val version = java.util.concurrent.atomic.AtomicInteger()
    /** Called after every write (and safe to call from anywhere): the next command reloads from the database once. */
    fun invalidate() { version.incrementAndGet(); cached = null }

    private suspend fun cache(): Cached {
        cached?.let { return it }
        val v = version.get()
        val d = Triple(dao.appsNow().map { AppDef(it.packageName, it.label, it.manual) }, dao.actionsNow().map { it.toDef() }, dao.aliasesNow().map { ContactAlias(it.alias, it.contactName, it.number) })
        val c = Cached(d, IntentMatcher(d.first, d.second, d.third))
        if (version.get() == v) cached = c   // a write that happened while loading wins: do not keep the stale copy
        return c
    }

    suspend fun snapshot() = cache().data
    /** The matcher built from the cached snapshot (one object, reused until something is saved). */
    suspend fun matcher(): IntentMatcher = cache().matcher
    /** Loads the cache ahead of the first command. */
    suspend fun warm() { runCatching { cache() } }

    /** Live contact search. Needs READ_CONTACTS; returns empty if not granted. */
    fun searchContacts(q: String): List<DeviceContact> {
        if (ctx.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED || q.isBlank()) return emptyList()
        val out = mutableListOf<DeviceContact>()
        ctx.contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?", arrayOf("%$q%"),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} COLLATE NOCASE LIMIT 20")?.use { c ->
            while (c.moveToNext()) out += DeviceContact(c.getString(0) ?: "", c.getString(1) ?: "")
        }
        return out.distinctBy { it.name to it.number.filter(Char::isDigit) }
    }

    /**
     * Finds [name] in the contacts and returns (display name, full international number digits) for wa.me links.
     * Prefers the number WhatsApp itself stored for the contact; falls back to a phone number saved with a "+" country code.
     */
    fun whatsappNumber(name: String): Pair<String, String>? {
        if (ctx.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED || name.isBlank()) return null
        ctx.contentResolver.query(ContactsContract.Data.CONTENT_URI,
            arrayOf(ContactsContract.Data.DISPLAY_NAME, ContactsContract.Data.DATA1),
            "${ContactsContract.Data.MIMETYPE}=? AND ${ContactsContract.Data.DISPLAY_NAME} LIKE ?",
            arrayOf("vnd.android.cursor.item/vnd.com.whatsapp.profile", "%$name%"), null)?.use { c ->
            while (c.moveToNext()) {
                val digits = (c.getString(1) ?: continue).substringBefore("@").filter(Char::isDigit)
                if (digits.length >= 8) return (c.getString(0) ?: name) to digits
            }
        }
        return searchContacts(name).firstOrNull { it.number.trim().startsWith("+") }?.let { it.name to it.number.filter(Char::isDigit) }
    }

    // ---- versioned JSON export / import ----
    suspend fun exportJson(): String {
        val (a, ac, al) = snapshot()
        val root = AppJson.parseToJsonElement(AppJson.encodeToString(ExportBundle(1, a, ac, al))) as kotlinx.serialization.json.JsonObject
        return kotlinx.serialization.json.JsonObject(root + ("contactBook" to AppJson.encodeToJsonElement(Book.serializer(), ContactBook.load(ctx)))).toString()
    }

    /** @return human summary; throws on unsupported version. */
    suspend fun importJson(text: String): String {
        val root = AppJson.parseToJsonElement(text) as kotlinx.serialization.json.JsonObject
        root["contactBook"]?.let { cb -> runCatching { ContactBook.merge(ctx, AppJson.decodeFromJsonElement(Book.serializer(), cb)) } }
        val b = AppJson.decodeFromString<ExportBundle>(kotlinx.serialization.json.JsonObject(root - "contactBook").toString())
        require(b.version == 1) { "Unsupported export version ${b.version}" }
        b.apps.forEach { addApp(it.packageName, it.label, it.manual) }
        b.actions.forEach { saveAction(it.copy(id = 0)) }
        b.aliases.forEach { saveAlias(it) }
        return "Imported ${b.apps.size} apps, ${b.actions.size} actions, ${b.aliases.size} contact shortcuts"
    }
}
