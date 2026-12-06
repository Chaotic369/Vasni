package com.vani.app.executor

import android.accessibilityservice.AccessibilityService
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.view.Display
import com.vani.app.VaniApp
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * Fallback helpers that make automation survive apps with poor accessibility trees.
 * Ported from the "whole fix" project into the com.vani.app executor.
 */

/** Opens URLs and web searches straight through Intents, skipping the browser's address bar entirely. */
object IntentBypass {
    private fun normalize(url: String) = url.trim().let { if (it.startsWith("http://") || it.startsWith("https://")) it else "https://$it" }

    fun openUrl(ctx: Context, url: String, preferredPackage: String? = null): Boolean {
        val target = normalize(url)
        return try {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse(target)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (!preferredPackage.isNullOrBlank()) i.setPackage(preferredPackage)
            ctx.startActivity(i)
            true
        } catch (e: ActivityNotFoundException) {
            // preferred browser missing: retry with the system default
            if (!preferredPackage.isNullOrBlank()) openUrl(ctx, target, null) else false
        } catch (e: Exception) { false }
    }

    /** Web search in the user's default browser (plain https URL, no Google app or Google API). */
    fun searchWeb(ctx: Context, query: String, preferredPackage: String? = null): Boolean {
        val wantChrome = runCatching { VaniApp.get(ctx).latestPrefs.searchBrowser }.getOrDefault("chrome") != "default"
        val pkg = preferredPackage ?: if (wantChrome) CHROME else null
        return openUrl(ctx, "https://www.google.com/search?q=" + Uri.encode(query), pkg)
    }

    /** Chrome. When it is missing, openUrl retries with the default browser. */
    const val CHROME = "com.android.chrome"
}

/** Clipboard helper used when ACTION_SET_TEXT is refused by a field. The text is never logged. */
object ClipboardPaste {
    fun copy(ctx: Context, text: String): Boolean = try {
        (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.setPrimaryClip(ClipData.newPlainText("vani_input", text)) != null
    } catch (e: Exception) { false }
}

/** Screenshot + on-device OCR so a tap can still find text that has no accessibility node. Needs Android 11+. */
object ScreenOcr {
    private val executor = Executors.newSingleThreadExecutor()

    suspend fun screenshot(service: AccessibilityService): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return suspendCancellableCoroutine { c ->
            try {
                service.takeScreenshot(Display.DEFAULT_DISPLAY, executor, object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        val bmp = try {
                            Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                        } catch (e: Exception) { null } finally { runCatching { result.hardwareBuffer.close() } }
                        if (c.isActive) c.resume(bmp)
                    }
                    override fun onFailure(errorCode: Int) { if (c.isActive) c.resume(null) }
                })
            } catch (e: Exception) { if (c.isActive) c.resume(null) }
        }
    }

    /** Every recognised text line with its centre in screen pixels (reading order). */
    suspend fun lines(bmp: Bitmap, max: Int = 80): List<OcrLine> {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        return try {
            suspendCancellableCoroutine { c ->
                recognizer.process(InputImage.fromBitmap(bmp, 0))
                    .addOnSuccessListener { text ->
                        val out = text.textBlocks.flatMap { it.lines }.mapNotNull { l -> l.boundingBox?.let { OcrLine(l.text, it.centerX(), it.centerY()) } }
                        if (c.isActive) c.resume(out.take(max))
                    }
                    .addOnFailureListener { if (c.isActive) c.resume(emptyList()) }
            }
        } finally { recognizer.close() }
    }

    /** Downscaled JPEG (base64) for sending the screen to a vision model. */
    fun jpegBase64(bmp: Bitmap, maxSide: Int = 768, quality: Int = 60): String {
        val k = maxSide.toFloat() / maxOf(bmp.width, bmp.height)
        val small = if (k < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * k).toInt(), (bmp.height * k).toInt(), true) else bmp
        val bo = java.io.ByteArrayOutputStream()
        small.compress(Bitmap.CompressFormat.JPEG, quality, bo)
        return android.util.Base64.encodeToString(bo.toByteArray(), android.util.Base64.NO_WRAP)
    }

    /** Centre of the first on-screen text line or word that contains [label], in screen pixels. */
    suspend fun find(service: AccessibilityService, label: String): Pair<Int, Int>? {
        val bmp = screenshot(service) ?: return null
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        return try {
            suspendCancellableCoroutine { c ->
                recognizer.process(InputImage.fromBitmap(bmp, 0))
                    .addOnSuccessListener { text ->
                        var box: Rect? = null
                        loop@ for (b in text.textBlocks) for (l in b.lines) {
                            if (l.text.contains(label, true)) { box = l.boundingBox; break@loop }
                            val el = l.elements.firstOrNull { it.text.contains(label, true) }
                            if (el != null) { box = el.boundingBox; break@loop }
                        }
                        if (c.isActive) c.resume(box?.let { it.centerX() to it.centerY() })
                    }
                    .addOnFailureListener { if (c.isActive) c.resume(null) }
            }
        } finally { recognizer.close() }
    }
}
