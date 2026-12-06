package com.vani.app.selfpatch

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class PatchEngine(context: Context) {

    companion object {
        const val DEV_SPLIT = "===SPLIT==="
        const val DEV_BLOCK = "===BLOCK==="
        const val DEV_DELETE = "===DELETE==="
        const val LITE_SMALL = 45000
        const val PART_SOFT = 6000
        const val PART_HARD = 12000
        const val MAX_LINE = 3000

        val PROTECTED_RE = Regex(
            "(^|/)(" +
                "MainActivity\\.kt|" +
                "DevPatchActivity\\.kt|" +
                "PatchEngine\\.kt|" +
                "GitHubUpdater\\.kt|" +
                "build-apk\\.yml|" +
                "dev-signing\\.jks|" +
                "file_paths\\.xml" +
                ")$|^(\\.git/|\\.gradle/|build/|app/build/)"
        )

        val TEXT_RE = Regex("\\.(kt|java|xml|kts|gradle|properties|json|yml|yaml|html|js|css|txt|md)$", RegexOption.IGNORE_CASE)
        val NATIVE_RE = Regex("\\.(kt|java|xml|kts|gradle|properties)$", RegexOption.IGNORE_CASE)

        val SUPER_PROMPT = listOf(
            "[Give me the result as Find-and-Replace blocks for a multi-file Android Kotlin + Live WebView project (SelfPatch APK).",
            "INSTANT PRE-PUSH PREVIEW ARCHITECTURE: Interactive UI, buttons, live widgets, dashboards, and feature logic live in vani/app/src/main/assets/selfpatch/index.html and run INSTANTLY in the app before pushing to GitHub. They access real Android hardware & OS capabilities via window.NativeBridge (getStatusJson(), getRecentEventsJson(), performGlobalAction(id), openApp(pkg), vibrate(ms), showOverlayBadge(text), hideOverlayBadge(), copyText(s), readClipboard(), toast(title,msg,tone)). Prefer patching vani/app/src/main/assets/selfpatch/index.html for instant 0-second interactive preview, and patch MyAccessibilityService.kt or AndroidManifest.xml only when low-level OS hooks or permissions are needed.",
            "FORMAT: the WHOLE patch goes in ONE fenced code block (triple backticks). The first line inside the fence is the FILE header, and the fence contains ONLY headers, OLD code, $DEV_SPLIT lines, NEW code and $DEV_BLOCK lines, never a sentence:",
            "==== FILE: vani/app/src/main/assets/selfpatch/index.html ====",
            "(OLD code, copied exactly from the code shown, unique inside that file, with 6-8 lines of unchanged context)",
            DEV_SPLIT,
            "(NEW code, same context lines kept)",
            "Several independent fixes: keep them all inside the same single fenced code block and separate the blocks with $DEV_BLOCK on its own line. Every block needs its own FILE header. If any block fails, NOTHING is applied.",
            "New file: put its path in the FILE header, leave the OLD part empty and write the whole file after the $DEV_SPLIT line. Delete a file: empty OLD and the single line $DEV_DELETE after the split line.",
            "PROTECTED RECOVERY LAYER: Never touch MainActivity.kt, PatchEngine.kt, GitHubUpdater.kt, build-apk.yml, dev-signing.jks, or file_paths.xml. They are protected.",
            "Never emit a no-op block where NEW equals OLD (rejected by engine). Never put a line longer than 3000 characters or a base64 blob in a patch.",
            "OUTPUT RULE (strict, the tool reads your reply by machine): your reply is exactly ONE fenced code block with the whole patch in it, preceded by at most ONE plain sentence naming the confirmed cause. Nothing at all after the fence and nothing between fences. Never put prose, warnings, or comments about the patch inside the fence.",
            "ROOT-CAUSE RULE: never patch from a guess. If any needed file/part is not shown yet, reply with ONLY the @names of the parts you need and NO patch.",
            "Before you give me the solution, double-check HTML/JS/Kotlin/XML syntax and verify no bracket } or parenthesis ) is left unclosed.]"
        ).joinToString("\n") + "\n"
    }

    data class PatchBlock(
        val filename: String,
        val oldCode: String,
        val newCode: String,
        val error: String = ""
    )

    data class Chunk(
        val n: Int,
        val file: String,
        val s: Int,
        val e: Int,
        val t: String,
        val names: List<String>
    )

    data class HistoryEntry(
        val label: String,
        val before: Map<String, String?>,
        val after: Map<String, String?>
    )

    data class PayloadResult(
        val ok: Boolean,
        val text: String = "",
        val idx: Boolean = false,
        val big: Boolean = false,
        val hasTags: Boolean = false,
        val error: String = ""
    )

    data class ClassifyResult(
        val kind: String,
        val tags: List<String> = emptyList(),
        val req: String = ""
    )

    data class ApplyResult(
        val ok: Boolean,
        val changed: List<String> = emptyList(),
        val label: String = "",
        val error: String = "",
        val reasonCode: String = "",
        val report: String = "",
        val noop: Boolean = false
    )

    val wsDir = File(context.filesDir, "workspace")
    private val baseDir = File(context.filesDir, "baseline")
    val workspace: MutableMap<String, String> = LinkedHashMap()
    private val baseline: MutableMap<String, String> = LinkedHashMap()
    val undoStack: MutableList<HistoryEntry> = mutableListOf()
    val redoStack: MutableList<HistoryEntry> = mutableListOf()
    val logs: MutableList<String> = mutableListOf()
        private var failOld: String = ""
        private val lock = Any()

    init {
        loadFromDisk()
    }

    fun log(kind: String, msg: String) {
            val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            synchronized(lock) {
                logs.add("$ts $kind ${msg.take(400)}")
                if (logs.size > 200) logs.removeAt(0)
            }
        }

        fun getRecentLogs(limit: Int = 40): List<String> = synchronized(lock) {
            logs.takeLast(limit)
        }

        fun getFile(path: String): String? = synchronized(lock) {
            workspace[path]
        }

        /** Thread-safe helpers for the JS bridge and the activity (never touch [workspace] directly from another thread). */
        fun isWorkspaceEmpty(): Boolean = synchronized(lock) { workspace.isEmpty() }

        fun workspacePaths(): List<String> = synchronized(lock) { workspace.keys.toList() }

        fun undoCount(): Int = synchronized(lock) { undoStack.size }

        fun redoCount(): Int = synchronized(lock) { redoStack.size }

        /** Every workspace file as (path, hasUnpushedChanges), sorted by path. */
        fun listFiles(): List<Pair<String, Boolean>> = synchronized(lock) {
            val dirty = getDirtyFiles().toSet()
            workspace.keys.sorted().map { it to dirty.contains(it) }
        }

        /**
         * Saves hand-edited text for a file that is already in the workspace. It goes through the same guards and the same
         * undo / redo history as an AI patch, so the edit is staged (dirty) until pushed and can be undone.
         */
        fun writeFile(rawPath: String, content: String): ApplyResult = synchronized(lock) {
            fun refuse(msg: String, code: String): ApplyResult {
                log("EDIT-REJECT", "[$code] $msg")
                return ApplyResult(false, error = msg, reasonCode = code)
            }
            if (workspace.isEmpty()) return refuse("Workspace empty. Tap SYNC first.", "WORKSPACE_EMPTY")
            val rel = safeRel(rawPath)
            if (rel.isEmpty()) return refuse("Invalid file path.", "BAD_PATH")
            if (PROTECTED_RE.containsMatchIn(rel)) return refuse("$rel is protected.", "PROTECTED")
            if (!isPatchable(rel)) return refuse("$rel is not an editable text file.", "NOT_EDITABLE")
            val old = workspace[rel] ?: return refuse("$rel is not in the workspace. Tap SYNC.", "NOT_IN_WORKSPACE")
            val clean = normNL(content)
            if (clean.length > 2_000_000) return refuse("File is too large to save (over 2 MB).", "TOO_LARGE")
            if (clean == old) return ApplyResult(false, error = "No changes.", reasonCode = "NOOP", noop = true)
            val syn = basicSyntaxProblem(rel, clean)
            if (syn.isNotEmpty()) return refuse("SYNTAX GUARD: $rel $syn. Nothing was saved.", "SYNTAX_GUARD")

            workspace[rel] = clean
            writeDiskFile(wsDir, rel, clean)
            val label = "edit " + rel.substringAfterLast("/")
            undoStack.add(HistoryEntry(label, mapOf<String, String?>(rel to old), mapOf<String, String?>(rel to clean)))
            if (undoStack.size > 15) undoStack.removeAt(0)
            redoStack.clear()
            log("EDIT", "STAGED: $label")
            ApplyResult(true, listOf(rel), label)
        }

    fun isPatchable(rel: String): Boolean = TEXT_RE.containsMatchIn(rel) && !PROTECTED_RE.containsMatchIn(rel)

    fun hasNativeFiles(files: List<String>): Boolean = files.any { NATIVE_RE.containsMatchIn(it) }

    fun safeRel(rel: String): String {
        val r = rel.replace("\\", "/").removePrefix("./").removePrefix("/").trim()
        if (r.isEmpty() || r.split("/").any { it == ".." || it.isEmpty() }) return ""
        return r
    }

    fun normNL(s: String?): String = (s ?: "").replace("\r\n", "\n").replace("\r", "\n")

    private fun trimBlankEdges(s: String): String =
        s.replace(Regex("^(?:[ \\t]*\\n)+"), "").replace(Regex("(?:\\n[ \\t]*)+$"), "")

    private fun lineNorm(s: String): String = s.replace(Regex("\\s+"), " ").trim()

    private fun countOcc(hay: String, needle: String): Int {
        if (needle.isEmpty()) return 0
        var n = 0
        var i = 0
        while (true) {
            val found = hay.indexOf(needle, i)
            if (found < 0) break
            n++
            i = found + 1
        }
        return n
    }

    private fun loadDirInto(dir: File, map: MutableMap<String, String>) {
        map.clear()
        if (!dir.exists()) return
        dir.walkTopDown().filter { it.isFile }.forEach { f ->
            val rel = f.relativeTo(dir).path.replace("\\", "/")
            if (isPatchable(rel) && f.length() <= 2_000_000L) {
                map[rel] = normNL(f.readText(Charsets.UTF_8))
            }
        }
    }

    fun loadFromDisk() {
        loadDirInto(wsDir, workspace)
        loadDirInto(baseDir, baseline)
        if (baseline.isEmpty() && workspace.isNotEmpty()) {
            workspace.forEach { (k, v) ->
                baseline[k] = v
                writeDiskFile(baseDir, k, v)
            }
        }
    }

    fun replaceWorkspace(files: Map<String, String>) {
            val count = synchronized(lock) {
                if (wsDir.exists()) wsDir.deleteRecursively()
                if (baseDir.exists()) baseDir.deleteRecursively()
                wsDir.mkdirs()
                baseDir.mkdirs()
                workspace.clear()
                baseline.clear()
                undoStack.clear()
                redoStack.clear()
                files.forEach { (rawPath, content) ->
                    val rel = safeRel(rawPath)
                    if (rel.isNotEmpty() && isPatchable(rel)) {
                        val clean = normNL(content)
                        workspace[rel] = clean
                        baseline[rel] = clean
                        writeDiskFile(wsDir, rel, clean)
                        writeDiskFile(baseDir, rel, clean)
                    }
                }
                workspace.size
            }
            log("SYNC", "Loaded $count patchable file(s) from GitHub")
        }

        fun markPushed(pushedFiles: List<String>) = synchronized(lock) {
            pushedFiles.forEach { f ->
                val cur = workspace[f]
                if (cur == null) {
                    baseline.remove(f)
                    writeDiskFile(baseDir, f, null)
                } else {
                    baseline[f] = cur
                    writeDiskFile(baseDir, f, cur)
                }
            }
        }

        fun getDirtyFiles(): List<String> = synchronized(lock) {
            val allKeys = (workspace.keys + baseline.keys).distinct().sorted()
            allKeys.filter { workspace[it] != baseline[it] }
        }

    fun getStagedDiffSummary(): String = synchronized(lock) { stagedDiffLocked() }

        private fun stagedDiffLocked(): String {
        val dirty = getDirtyFiles()
        if (dirty.isEmpty()) return "No staged unpushed changes."
        val sb = StringBuilder()
        dirty.forEach { f ->
            val oldTxt = baseline[f]
            val newTxt = workspace[f]
            sb.appendLine("==== $f ====")
            when {
                oldTxt == null -> sb.appendLine("  [NEW FILE] ${newTxt?.split("\n")?.size ?: 0} lines")
                newTxt == null -> sb.appendLine("  [DELETED FILE]")
                else -> {
                    val oL = oldTxt.split("\n")
                    val nL = newTxt.split("\n")
                    var p = 0
                    while (p < oL.size && p < nL.size && oL[p] == nL[p]) p++
                    var s = 0
                    while (s < oL.size - p && s < nL.size - p && oL[oL.size - 1 - s] == nL[nL.size - 1 - s]) s++
                    val rem = oL.subList(p, oL.size - s)
                    val add = nL.subList(p, nL.size - s)
                    sb.appendLine("  Near line ${p + 1} (-${rem.size} / +${add.size})")
                    rem.take(12).forEach { sb.appendLine("  - $it") }
                    if (rem.size > 12) sb.appendLine("  ... (${rem.size - 12} more removed)")
                    add.take(16).forEach { sb.appendLine("  + $it") }
                    if (add.size > 16) sb.appendLine("  ... (${add.size - 16} more added)")
                }
            }
            sb.appendLine()
        }
        return sb.toString().trim()
    }

    private fun writeDiskFile(root: File, rel: String, content: String?) {
        val target = File(root, rel)
        if (content == null) {
            if (target.exists()) target.delete()
            return
        }
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(content, Charsets.UTF_8)
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
            }

    // ---------- Parsing (devpatch.js compatible) ----------
    private fun extractFences(text: String): List<String> {
        val out = mutableListOf<String>()
        var cur: MutableList<String>? = null
        normNL(text).split("\n").forEach { ln ->
            val t = ln.trim()
            if (cur == null) {
                if (t.startsWith("```")) cur = mutableListOf()
            } else if (t == "```") {
                out.add(cur!!.joinToString("\n"))
                cur = null
            } else {
                cur!!.add(ln)
            }
        }
        if (cur != null && cur!!.isNotEmpty()) out.add(cur!!.joinToString("\n"))
        return out
    }

    fun parseAllBlocks(text: String): List<PatchBlock> {
        val norm = normNL(text)
        val fenced = extractFences(norm).filter { it.contains(DEV_SPLIT) }
        val body = if (fenced.isNotEmpty()) {
            fenced.joinToString("\n$DEV_BLOCK\n")
        } else {
            val hdrMatch = Regex("(?im)^[ \\t]*={2,}[ \\t]*FILE:").find(norm)
            if (hdrMatch != null && hdrMatch.range.first > 0) norm.substring(hdrMatch.range.first) else norm
        }

        val hdrRe = Regex("^\\s*={2,}\\s*FILE:\\s*(.+?)\\s*={2,}\\s*$", RegexOption.IGNORE_CASE)
        val blocks = mutableListOf<PatchBlock>()
        var curFile = ""
        var curOld = mutableListOf<String>()
        var curNew = mutableListOf<String>()
        var curSplit = false
        var curErr = ""
        var active = false

        fun open(fn: String) {
            active = true
            curFile = fn
            curOld = mutableListOf()
            curNew = mutableListOf()
            curSplit = false
            curErr = ""
        }

        fun flush() {
            if (!active) return
            val o = trimBlankEdges(curOld.joinToString("\n"))
            val n = trimBlankEdges(curNew.joinToString("\n"))
            when {
                curErr.isNotEmpty() -> blocks.add(PatchBlock(curFile, o, n, curErr))
                curSplit -> blocks.add(PatchBlock(curFile, o, n))
                o.trim().isNotEmpty() -> blocks.add(PatchBlock(curFile, o, "", "This block has no $DEV_SPLIT line."))
            }
            active = false
        }

        body.split("\n").forEach { ln ->
            val t = ln.trim()
            if (t == DEV_BLOCK) {
                flush()
                return@forEach
            }
            val m = hdrRe.matchEntire(ln)
            if (m != null) {
                flush()
                open(m.groupValues[1].replace("\\", "/").removePrefix("./"))
                return@forEach
            }
            if (t == DEV_SPLIT) {
                if (!active) open("")
                if (curSplit) {
                    curErr = "Malformed block: duplicate $DEV_SPLIT line without $DEV_BLOCK."
                    return@forEach
                }
                curSplit = true
                return@forEach
            }
            if (!active) {
                if (t.isEmpty()) return@forEach
                open("")
            }
            if (curSplit) curNew.add(ln) else curOld.add(ln)
        }
        flush()
        return blocks
    }

    // ---------- Chunks & Lite / Index Mode ----------
    private fun isBoundary(cur: String, next: String): Boolean {
        val nextRe = Regex("^(?:fun|private\\s+fun|function|class|object|interface|val|var|const|let|//|/\\*|<[a-zA-Z]|</)")
        if (!nextRe.containsMatchIn(next.trimStart())) return false
        return cur.isBlank() || Regex("^[}\\])]").containsMatchIn(cur.trimStart()) || cur.trimStart().startsWith("</")
    }

    private fun partNames(lines: List<String>, s: Int, e: Int): List<String> {
        val out = mutableListOf<String>()
        val fnRe = Regex("^\\s{0,8}(?:(?:private|public|override|suspend|async)\\s+)*(?:fun|function|class|object|val|var|const|let)\\s+([A-Za-z_$][\\w$]*)")
        for (i in s..e) {
            if (out.size >= 40) break
            val m = fnRe.find(lines[i])
            if (m != null) {
                val nm = m.groupValues[1]
                if (!out.contains(nm)) out.add(nm)
            }
        }
        return out
    }

    fun buildChunks(): List<Chunk> = synchronized(lock) { buildChunksLocked() }

        private fun buildChunksLocked(): List<Chunk> {
        val files = workspace.keys.sorted()
        val chunks = mutableListOf<Chunk>()
        var n = 0
        files.forEach { f ->
            val lines = workspace[f]!!.split("\n")
            var s = 0
            var size = 0
            fun push(e: Int) {
                n++
                chunks.add(Chunk(n, f, s + 1, e + 1, lines.subList(s, e + 1).joinToString("\n"), partNames(lines, s, e)))
                s = e + 1
                size = 0
            }
            for (i in lines.indices) {
                size += lines[i].length + 1
                if (i == lines.lastIndex) {
                    push(i)
                    break
                }
                if (size >= PART_HARD || (size >= PART_SOFT && isBoundary(lines[i], lines[i + 1]))) {
                    push(i)
                }
            }
        }
        return chunks
    }

    fun liteBuild(): List<Chunk> = synchronized(lock) {
        val total = workspace.values.sumOf { it.length }
        if (total <= LITE_SMALL) emptyList() else buildChunksLocked()
    }

    fun liteTags(s: String): List<String> {
        val out = mutableListOf<String>()
        Regex("@[\\w$-]+").findAll(s).forEach { m ->
            val nm = m.value.substring(1)
            if (!out.contains(nm)) out.add(nm)
        }
        return out
    }

    private fun tagChunks(tags: List<String>, chunks: List<Chunk>): List<Chunk> {
        val pick = mutableSetOf<Int>()
        tags.forEach { t ->
            val lo = t.lowercase(Locale.US)
            val m = Regex("^p(?:art)?(\\d+)$").matchEntire(lo)
            if (m != null) {
                val num = m.groupValues[1].toInt()
                chunks.filter { it.n == num }.forEach { pick.add(it.n) }
                return@forEach
            }
            var hit = false
            chunks.forEach { c ->
                val base = c.file.substringAfterLast("/")
                val stem = base.substringBeforeLast(".")
                if (lo == base.lowercase(Locale.US) || lo == stem.lowercase(Locale.US)) {
                    pick.add(c.n)
                    hit = true
                }
            }
            if (hit) return@forEach
            chunks.forEach { c ->
                if (c.names.any { it.equals(t, ignoreCase = true) }) pick.add(c.n)
            }
        }
        return chunks.filter { pick.contains(it.n) }
    }

    fun devKnownTag(t: String): Boolean {
        val name = t.removePrefix("@")
        if (name.equals("auto", ignoreCase = true)) return true
        return tagChunks(listOf(name), buildChunks()).isNotEmpty()
    }

    private fun outline(chunks: List<Chunk>): String = chunks.joinToString("\n") { c ->
        val kb = Math.round(c.t.length / 100.0) / 10.0
        val namesStr = if (c.names.isNotEmpty()) {
            " : " + c.names.take(10).joinToString(", ") +
                if (c.names.size > 10) ", +${c.names.size - 10} more" else ""
        } else ""
        "@part${c.n}  ${c.file} lines ${c.s}-${c.e} (${kb}k chars)$namesStr"
    }

    private fun liteIndex(): String {
        val ch = buildChunks()
        return "INDEX MODE: the code is NOT included, only a map of its parts. Read the request, then reply with ONLY the @names of the parts you need to see (for example @part1 @part2), nothing else and NO patch.\n\nPARTS:\n" + outline(ch)
    }

    fun liteSource(arg: String): String {
        val ch = buildChunks()
        if (ch.isEmpty()) return "(no project files — tap SYNC first)"
        val tags = liteTags(arg).filter { !it.equals("auto", ignoreCase = true) }
        var sel = when {
            tags.isNotEmpty() -> tagChunks(tags, ch)
            arg.isBlank() || Regex("@auto\\b", RegexOption.IGNORE_CASE).containsMatchIn(arg) -> ch
            else -> emptyList()
        }
        if (sel.isEmpty() && arg.isNotBlank()) {
            val want = arg.split("\n").map { it.trim() }.filter { it.length >= 12 }.distinct()
                .sortedByDescending { it.length }.take(12)
            sel = ch.map { c -> c to want.count { c.t.contains(it) } }
                .filter { it.second > 0 }.sortedByDescending { it.second }.take(3)
                .map { it.first }.sortedBy { it.n }
        }
        if (sel.isEmpty()) {
            val total = ch.sumOf { it.t.length }
            if (total <= LITE_SMALL) sel = ch else return liteIndex()
        }
        var out = "LITE MODE: only the requested parts are shown in full.\n\n" +
            sel.joinToString("\n\n") { c -> "=== PART ${c.n} ${c.file} (lines ${c.s}-${c.e}) @part${c.n} ===\n${c.t}" }
        val rest = ch.filter { !sel.contains(it) }
        if (rest.isNotEmpty()) {
            out += "\n\nOTHER PARTS (not shown):\n" + outline(rest) +
                "\nIf you need another part, reply with ONLY its @name and NO patch."
        }
        return out
    }

    fun makePayload(instruction: String, deltaOnly: Boolean = false, previewErrors: List<String> = emptyList()): PayloadResult =
        synchronized(lock) { makePayloadLocked(instruction, deltaOnly, previewErrors) }

        private fun makePayloadLocked(instruction: String, deltaOnly: Boolean, previewErrors: List<String>): PayloadResult {
        if (workspace.isEmpty()) {
            return PayloadResult(false, error = "Workspace empty. Configure GitHub (CFG) and tap SYNC first.")
        }
        val parts = mutableListOf<String>()
        val tg = liteTags(instruction)
        val isAuto = tg.any { it.equals("auto", ignoreCase = true) }
        val hasTags = tg.any { !it.equals("auto", ignoreCase = true) }
        val chunks = liteBuild()
        val big = chunks.isNotEmpty()
        val idx = big && !deltaOnly && instruction.isNotBlank() && !hasTags && !isAuto

        if (!deltaOnly && !idx) parts.add(SUPER_PROMPT)
        if (!deltaOnly && instruction.isNotBlank()) parts.add("User Instruction: $instruction")

        when {
            idx -> parts.add(liteIndex())
            big -> parts.add(liteSource(instruction))
            else -> {
                val all = workspace.entries.sortedBy { it.key }
                    .joinToString("\n\n") { (f, txt) -> "==== FILE: $f ====\n$txt" }
                parts.add(all)
            }
        }
        if (!idx && undoStack.isNotEmpty()) {
            parts.add("RECENT PATCHES:\n" + undoStack.takeLast(3).joinToString("\n") { "- ${it.label}" })
        }
        if (previewErrors.isNotEmpty()) {
            parts.add("RUNTIME ERRORS IN LIVE PREVIEW:\n" + previewErrors.takeLast(5).joinToString("\n") { "- $it" })
        }
        return PayloadResult(true, parts.joinToString("\n\n"), idx, big, hasTags || isAuto)
    }

    fun classify(text: String): ClassifyResult {
        if (Regex("Protected Recovery Layer|^\\s*(LITE MODE|INDEX MODE|PATCH ERROR|RUNTIME ERRORS)", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
            return ClassifyResult("other")
        }
        if (text.contains(DEV_SPLIT)) return ClassifyResult("patch")
        if (text.isBlank() || text.length > 4000) return ClassifyResult("other")
        val found = Regex("@[\\w$-]+").findAll(text).map { it.value }.distinct().filter { devKnownTag(it) }.toList()
        if (found.isEmpty()) return ClassifyResult("other")
        val req = text.replace(Regex("@[\\w$-]+"), " ").replace(Regex("\\s+"), " ").trim()
        return ClassifyResult("tags", found, req)
    }

    // ---------- Apply, Guard, Undo/Redo ----------
    private fun basicSyntaxProblem(file: String, text: String): String {
        if (file.endsWith(".xml", ignoreCase = true)) {
            val openTags = Regex("<([A-Za-z_][\\w.-]*)[^>]*>").findAll(text).count()
            if (openTags == 0) return "appears to have no valid XML tags"
        }
        if (file.endsWith(".html", ignoreCase = true)) {
            val noComments = text.replace(Regex("<!--[\\s\\S]*?-->"), "")
            val stripped = noComments.replace(Regex("<script\\b[^>]*>[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), "")
            if (Regex("<script\\b", RegexOption.IGNORE_CASE).containsMatchIn(stripped)) return "has an unclosed <script> tag"
            if (Regex("</script>", RegexOption.IGNORE_CASE).containsMatchIn(stripped)) return "has an unexpected </script> tag"
        }
        if (file.endsWith(".kt", ignoreCase = true) || file.endsWith(".kts", ignoreCase = true)) {
                    var depth = 0
                    var i = 0
                    val len = text.length
                    var inStr = false
                    var inRawStr = false
                    var inChar = false
                    var inLineComment = false
                    var blockCommentDepth = 0
                    while (i < len) {
                        val ch = text[i]
                        val next = if (i + 1 < len) text[i + 1] else '\u0000'
                        when {
                            inLineComment -> {
                                if (ch == '\n') inLineComment = false
                                i++
                            }
                            blockCommentDepth > 0 -> {
                                if (ch == '/' && next == '*') { blockCommentDepth++; i += 2 }
                                else if (ch == '*' && next == '/') { blockCommentDepth--; i += 2 }
                                else i++
                            }
                            inRawStr -> {
                                if (ch == '"' && i + 2 < len && text[i + 1] == '"' && text[i + 2] == '"') {
                                    while (i + 3 < len && text[i + 3] == '"') i++
                                    inRawStr = false
                                    i += 3
                                } else i++
                            }
                            inStr -> {
                                if (ch == '\\') i += 2
                                else if (ch == '"') { inStr = false; i++ }
                                else i++
                            }
                            inChar -> {
                                if (ch == '\\') i += 2
                                else if (ch == '\'') { inChar = false; i++ }
                                else i++
                            }
                            ch == '/' && next == '/' -> { inLineComment = true; i += 2 }
                            ch == '/' && next == '*' -> { blockCommentDepth = 1; i += 2 }
                            ch == '"' && i + 2 < len && text[i + 1] == '"' && text[i + 2] == '"' -> { inRawStr = true; i += 3 }
                            ch == '"' -> { inStr = true; i++ }
                            ch == '\'' -> { inChar = true; i++ }
                            ch == '{' -> { depth++; i++ }
                            ch == '}' -> {
                                depth--
                                if (depth < 0) return "has an extra closing '}' brace"
                                i++
                            }
                            else -> i++
                        }
                    }
                    if (depth != 0) return "has $depth unclosed '{' brace(s)"
                }
        return ""
    }

    private fun patchErrorReport(msg: String): String {
        val sb = StringBuilder()
        sb.append("PATCH ERROR: your last patch was NOT applied and nothing was changed.\n\nError: ")
        sb.append(msg)
        if (Regex("Chunk not found|Ambiguous|Low confidence").containsMatchIn(msg) && failOld.isNotEmpty()) {
            sb.append("\n\nCURRENT CODE (copy OLD exactly from here):\n\n")
            sb.append(liteSource(failOld))
        }
        sb.append("\n\nFix it and resend ALL blocks in ONE fenced code block (==== FILE: name ====, OLD, $DEV_SPLIT, NEW, $DEV_BLOCK between blocks).")
        return sb.toString()
    }

    private fun fail(msg: String, code: String): ApplyResult {
        log("REJECT", "[$code] $msg")
        return ApplyResult(false, error = msg, reasonCode = code, report = patchErrorReport(msg))
    }

    fun applyPatch(text: String): ApplyResult = synchronized(lock) { applyPatchLocked(text) }

        private fun applyPatchLocked(text: String): ApplyResult {
        if (workspace.isEmpty()) return fail("Workspace empty. Pull from GitHub first.", "WORKSPACE_EMPTY")
        val blocks = parseAllBlocks(text)
        if (blocks.isEmpty()) {
            return fail("No valid patch found. Expected ==== FILE: path ====, OLD, $DEV_SPLIT, NEW.", "PARSE_ERROR")
        }

        val work = LinkedHashMap(workspace)
        failOld = ""

        for (i in blocks.indices) {
            val b = blocks[i]
            if (b.error.isNotEmpty()) return fail("Block ${i + 1} failed: ${b.error}", "PARSE_ERROR")
            val worstLine = b.newCode.split("\n").maxOfOrNull { it.length } ?: 0
            if (worstLine > MAX_LINE || Regex("base64,[A-Za-z0-9+/=]{2000,}").containsMatchIn(b.newCode)) {
                return fail("Block ${i + 1} blocked: line too long or base64 blob.", "BLOCKED_PAYLOAD")
            }
            if (Regex("(?m)^(?:<<<<<<< |=======$|>>>>>>> )").containsMatchIn(b.newCode)) {
                return fail("Block ${i + 1} contains git merge-conflict markers.", "CONFLICT_MARKER")
            }
            val fnm = safeRel(b.filename)
            if (b.filename.isNotBlank() && (fnm.isEmpty() || PROTECTED_RE.containsMatchIn(fnm))) {
                return fail("Block ${i + 1} blocked: ${b.filename} is PROTECTED (recovery layer).", "PROTECTED")
            }
            if (b.oldCode.trim().isNotEmpty() && normNL(b.oldCode) == normNL(b.newCode)) {
                return fail("Block ${i + 1} failed: NO-OP BLOCK (NEW equals OLD).", "NOOP_BLOCK")
            }
        }

        for (i in blocks.indices) {
            val b = blocks[i]
            val old = normNL(b.oldCode)
            val neu = normNL(b.newCode)
            var f = safeRel(b.filename)

            if (old.trim().isEmpty()) {
                if (f.isEmpty() || !isPatchable(f)) {
                    return fail("Block ${i + 1}: cannot create/delete $f (protected or invalid).", "PROTECTED")
                }
                if (neu.trim() == DEV_DELETE) {
                    if (!work.containsKey(f)) return fail("Block ${i + 1}: cannot delete $f (not found).", "FILE_NOT_FOUND")
                    work.remove(f)
                } else {
                    if (work.containsKey(f)) return fail("Block ${i + 1}: $f already exists. Provide OLD code to edit.", "FILE_EXISTS")
                    if (neu.trim().isEmpty()) return fail("Block ${i + 1}: new file $f is empty.", "PARSE_ERROR")
                    work[f] = neu.trimEnd('\n') + "\n"
                }
                continue
            }

            if (f.isEmpty()) {
                val hits = work.keys.filter { work[it]!!.contains(old) }
                if (hits.size == 1) f = hits[0]
                else if (hits.size > 1) return fail("Block ${i + 1}: Ambiguous OLD code in ${hits.joinToString()}", "AMBIGUOUS")
                else {
                    failOld = old
                    return fail("Block ${i + 1}: Chunk not found in any file.", "NOT_FOUND")
                }
            }
            if (!work.containsKey(f)) return fail("Block ${i + 1}: File not found: $f", "FILE_NOT_FOUND")

            val fileText = work[f]!!
            failOld = old
            val exactCount = countOcc(fileText, old)
            if (exactCount == 1) {
                val idx = fileText.indexOf(old)
                work[f] = fileText.substring(0, idx) + neu + fileText.substring(idx + old.length)
                failOld = ""
                continue
            }
            if (exactCount > 1) {
                return fail("Block ${i + 1}: Ambiguous OLD code appears $exactCount times in $f. Add more context.", "AMBIGUOUS")
            }

            val oL = old.split("\n")
            val tL = fileText.split("\n").toMutableList()
            val oS = oL.map { lineNorm(it) }.filter { it.isNotEmpty() }
            val tN = tL.map { lineNorm(it) }
            val nonBlankIdx = tN.indices.filter { tN[it].isNotEmpty() }

            val hits = mutableListOf<Int>()
            for (s in 0..(nonBlankIdx.size - oS.size)) {
                var ok = true
                for (k in oS.indices) {
                    if (tN[nonBlankIdx[s + k]] != oS[k]) { ok = false; break }
                }
                if (ok) hits.add(s)
            }
            if (hits.size > 1) return fail("Block ${i + 1}: Ambiguous (ignoring spaces) in $f.", "AMBIGUOUS")
            if (hits.size == 1) {
                if (oS.size < 3 && oS.joinToString("").length < 40) {
                    return fail("Block ${i + 1}: Low confidence match in $f. Add more exact context.", "LOW_CONFIDENCE")
                }
                val a = nonBlankIdx[hits[0]]
                val z = nonBlankIdx[hits[0] + oS.size - 1]
                val fi = Regex("^[ \\t]*").find(tL[a])?.value ?: ""
                val firstNonBlankOld = oL.firstOrNull { it.trim().isNotEmpty() } ?: ""
                                val oi = Regex("^[ \\t]*").find(firstNonBlankOld)?.value ?: ""
                                var nl = if (neu.isEmpty()) emptyList() else neu.split("\n")
                if (fi != oi) {
                    if (fi.startsWith(oi)) {
                        val add = fi.substring(oi.length)
                        nl = nl.map { if (it.trim().isNotEmpty()) add + it else it }
                    } else if (oi.startsWith(fi)) {
                        val cut = oi.substring(fi.length)
                        nl = nl.map { if (it.startsWith(cut)) it.substring(cut.length) else it }
                    }
                }
                val replaced = tL.subList(0, a) + nl + tL.subList(z + 1, tL.size)
                work[f] = replaced.joinToString("\n")
                failOld = ""
                continue
            }
            return fail("Block ${i + 1}: Chunk not found in $f. Copy OLD code exactly.", "NOT_FOUND")
        }

        val allKeys = (work.keys + workspace.keys).distinct()
        val changed = allKeys.filter { work[it] != workspace[it] }
        if (changed.isEmpty()) {
            return ApplyResult(false, error = "No changes (NEW equals OLD).", reasonCode = "NOOP", noop = true)
        }

        for (f in changed) {
            if (PROTECTED_RE.containsMatchIn(f)) return fail("$f is protected.", "PROTECTED")
            val newContent = work[f] ?: continue
            val syn = basicSyntaxProblem(f, newContent)
            if (syn.isNotEmpty()) return fail("SYNTAX GUARD: $f $syn. Nothing was changed.", "SYNTAX_GUARD")
        }

        val beforeSnap = mutableMapOf<String, String?>()
        val afterSnap = mutableMapOf<String, String?>()
        changed.forEach { f ->
            beforeSnap[f] = workspace[f]
            afterSnap[f] = work[f]
            if (work[f] == null) workspace.remove(f) else workspace[f] = work[f]!!
            writeDiskFile(wsDir, f, work[f])
        }

        val label = changed.joinToString(" | ") { it.substringAfterLast("/") }
        undoStack.add(HistoryEntry(label, beforeSnap, afterSnap))
        if (undoStack.size > 15) undoStack.removeAt(0)
        redoStack.clear()
        log("PATCH", "STAGED (${blocks.size} block): $label")
        return ApplyResult(true, changed, label)
    }

    fun stepHistory(undo: Boolean): ApplyResult = synchronized(lock) { stepHistoryLocked(undo) }

        private fun stepHistoryLocked(undo: Boolean): ApplyResult {
        val from = if (undo) undoStack else redoStack
        val to = if (undo) redoStack else undoStack
        if (from.isEmpty()) return ApplyResult(false, error = "Nothing to ${if (undo) "undo" else "redo"}.")
        val entry = from.removeAt(from.lastIndex)
        val targetMap = if (undo) entry.before else entry.after
        val changed = targetMap.keys.toList()
        targetMap.forEach { (f, content) ->
            if (content == null) workspace.remove(f) else workspace[f] = content
            writeDiskFile(wsDir, f, content)
        }
        to.add(entry)
        log(if (undo) "UNDO" else "REDO", entry.label)
        return ApplyResult(true, changed, entry.label)
    }
}