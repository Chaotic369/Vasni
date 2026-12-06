package com.vani.app.assistant

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Model files for Local live mode (Silero VAD + sherpa-onnx NeMo Parakeet TDT-CTC 110M): silero_vad.onnx, model.onnx, tokens.txt.
 * They live in files/sherpa/. They can be imported from Settings (file picker) or bundled in app/src/main/assets/sherpa/.
 */
object LocalModel {
    val NAMES = listOf("silero_vad.onnx", "model.onnx", "tokens.txt")

    fun dir(c: Context) = File(c.filesDir, "sherpa").apply { mkdirs() }

    /** Copies bundled files from assets/sherpa into files/sherpa for any file not imported yet. */
    fun ensure(c: Context) {
        val have = dir(c)
        val bundled = runCatching { c.assets.list("sherpa")?.toList() }.getOrNull().orEmpty()
        for (n in bundled) {
            val canon = canonical(n) ?: continue
            val out = File(have, canon)
            if (out.exists() && out.length() > 0) continue
            runCatching { c.assets.open("sherpa/$n").use { i -> out.outputStream().use { o -> i.copyTo(o) } } }
        }
    }

    /** Maps any downloaded file name (e.g. silero_vad.onnx, model.int8.onnx, "tokens (1).txt") to its fixed name. */
        fun canonical(name: String): String? {
            val n = name.lowercase()
            return when {
                n.endsWith(".onnx") && n.contains("vad") -> "silero_vad.onnx"
                n.endsWith(".onnx") && (n.contains("model") || n.contains("parakeet") || n.contains("nemo")) -> "model.onnx"
                n.endsWith(".txt") && n.contains("tokens") -> "tokens.txt"
                else -> null
            }
        }

    fun file(c: Context, canon: String) = File(dir(c), canon)
    fun present(c: Context): Map<String, Long> = NAMES.associateWith { file(c, it).let { f -> if (f.exists()) f.length() else -1L } }
    fun ready(c: Context): Boolean { ensure(c); return present(c).values.all { it > 0 } }
    fun missing(c: Context): List<String> { ensure(c); return present(c).filterValues { it <= 0 }.keys.toList() }

    /** Copies the picked files in. Returns a short message for the toast. */
    suspend fun import(c: Context, uris: List<Uri>): String = withContext(Dispatchers.IO) {
        var ok = 0; val skipped = mutableListOf<String>()
        for (u in uris) {
            val shown = runCatching {
                c.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
            }.getOrNull() ?: u.lastPathSegment.orEmpty()
            val canon = canonical(shown)
            if (canon == null) { skipped += shown; continue }
            val tmp = File(dir(c), "$canon.part")
            runCatching {
                c.contentResolver.openInputStream(u)!!.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
                val dst = file(c, canon); dst.delete(); check(tmp.renameTo(dst))
                ok++
            }.onFailure { tmp.delete(); skipped += shown }
        }
        val miss = NAMES.filter { file(c, it).length() <= 0 }
        buildString {
            append("Imported $ok file${if (ok == 1) "" else "s"}.")
            if (skipped.isNotEmpty()) append(" Skipped: ${skipped.joinToString()}.")
            append(if (miss.isEmpty()) " Local model is ready." else " Still missing: ${miss.joinToString()}.")
        }
    }

    fun clear(c: Context) { dir(c).listFiles()?.forEach { it.delete() } }
}
