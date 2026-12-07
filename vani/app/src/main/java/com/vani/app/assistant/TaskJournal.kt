package com.vani.app.assistant

import android.content.Context
import com.vani.app.data.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One task Live mode worked on. It is written to disk after every step that worked, so it survives the session
 * ending, the app being killed and a brand new session starting. Targets are the ones resolved from the real
 * element (view id / text / description / position), so a replay taps the same place the same way.
 */
@Serializable
data class TaskRecord(
    val id: Long,
    val goal: String = "",
    val pkg: String? = null,
    /** Who the task was for, for example the person that was messaged. */
    val contact: String = "",
    val startedAt: Long = 0,
    val endedAt: Long = 0,
    val steps: List<Step> = emptyList(),
    val savedAs: String = "",
    val actionId: Long = 0,
)

object TaskJournal {
    private const val MAX = 40
    private val lock = Any()
    private fun file(c: Context) = java.io.File(c.filesDir, "live_tasks.json")
    private fun read(c: Context): List<TaskRecord> =
        runCatching { AppJson.decodeFromString<List<TaskRecord>>(file(c).readText()) }.getOrDefault(emptyList())
    private fun write(c: Context, l: List<TaskRecord>) {
        runCatching {
            val tmp = java.io.File(c.filesDir, "live_tasks.json.tmp")
            tmp.writeText(AppJson.encodeToString(l)); tmp.renameTo(file(c))
        }
    }

    fun load(c: Context): List<TaskRecord> = synchronized(lock) { read(c) }
    fun upsert(c: Context, r: TaskRecord) = synchronized(lock) {
        write(c, (listOf(r) + read(c).filter { it.id != r.id }).sortedByDescending { it.startedAt }.take(MAX))
    }
    fun latestUnsaved(c: Context): TaskRecord? = load(c).firstOrNull { it.steps.isNotEmpty() && it.savedAs.isBlank() }
    fun find(c: Context, q: String): TaskRecord? {
        val words = q.trim().lowercase().split(Regex("\\s+")).filter { it.length > 1 }
        if (words.isEmpty()) return null
        return load(c).firstOrNull { r ->
            r.steps.isNotEmpty() && (r.goal + " " + r.contact + " " + r.savedAs).lowercase().let { hay -> words.all { w -> w in hay } }
        }
    }
    fun markSaved(c: Context, id: Long, name: String, actionId: Long, contact: String) = synchronized(lock) {
        val all = read(c); val r = all.firstOrNull { it.id == id } ?: return@synchronized
        write(c, all.map { if (it.id == id) r.copy(savedAs = name, actionId = actionId, contact = contact.ifBlank { r.contact }) else it })
    }
    fun rename(c: Context, actionId: Long, name: String) = synchronized(lock) {
        write(c, read(c).map { if (it.actionId == actionId) it.copy(savedAs = name) else it })
    }
    fun clear(c: Context) { synchronized(lock) { runCatching { file(c).delete() } } }

    /** Short memory for the Live system prompt: what was done in earlier sessions. */
    fun summary(l: List<TaskRecord>, limit: Int = 8, fmt: (Long) -> String = { SimpleDateFormat("d MMM HH:mm", Locale.getDefault()).format(Date(it)) }): String =
        l.filter { it.steps.isNotEmpty() }.take(limit).joinToString("\n") { r ->
            "- ${fmt(r.startedAt)} · ${r.goal.ifBlank { "(untitled)" }.take(80)}" +
                (r.pkg?.let { " · app $it" } ?: "") + (if (r.contact.isNotBlank()) " · for ${r.contact}" else "") +
                " · ${r.steps.size} steps" + (if (r.savedAs.isNotBlank()) " · saved as \"${r.savedAs}\"" else " · not saved yet")
        }
}

/** Steps of the task Live mode is working on right now. Every step is also written to the journal on disk. */
class SkillTrace(private val ctx: Context) {
    private var cur: TaskRecord? = null
    private val io = java.util.concurrent.Executors.newSingleThreadExecutor()
    /** The last thing the user said, used as the goal when the model forgot to call task_start. */
    @Volatile var hint: String = ""
    val goal: String get() = cur?.goal.orEmpty()
    val startPkg: String? get() = cur?.pkg

    private fun persist(r: TaskRecord) { if (r.steps.isNotEmpty()) io.execute { TaskJournal.upsert(ctx, r) } }

    @Synchronized fun begin(goal: String, pkg: String?, contact: String = "") {
        close()
        val now = System.currentTimeMillis()
        cur = TaskRecord(id = now, goal = goal.take(120), pkg = pkg, contact = contact.trim(), startedAt = now)
    }
    @Synchronized fun add(s: Step, pkg: String?) {
        val now = System.currentTimeMillis()
        val c = cur ?: TaskRecord(id = now, goal = hint.take(120), pkg = pkg, startedAt = now)
        val next = c.copy(pkg = if (c.steps.isEmpty() && c.pkg == null) pkg else c.pkg, goal = c.goal.ifBlank { hint.take(120) }, steps = c.steps + s)
        cur = next; persist(next)
    }
    @Synchronized fun snapshot(): List<Step> = cur?.steps.orEmpty()
    @Synchronized fun size() = cur?.steps?.size ?: 0

    /** The task to save: the one in progress, otherwise the newest unsaved one from earlier (even from a previous session). */
    @Synchronized fun recall(): TaskRecord? = cur?.takeIf { it.steps.isNotEmpty() } ?: TaskJournal.latestUnsaved(ctx)

    @Synchronized fun markSaved(r: TaskRecord, name: String, actionId: Long, contact: String) {
        val done = r.copy(savedAs = name, actionId = actionId, contact = contact.ifBlank { r.contact })
        if (cur?.id == r.id) { cur = done; persist(done) } else io.execute { TaskJournal.markSaved(ctx, r.id, name, actionId, contact) }
    }

    /** Ends the current task but keeps it in the journal. */
    @Synchronized fun close() {
        cur?.let { if (it.steps.isNotEmpty()) persist(it.copy(endedAt = System.currentTimeMillis())) }
        cur = null
    }
    @Synchronized fun clear() = close()
}
