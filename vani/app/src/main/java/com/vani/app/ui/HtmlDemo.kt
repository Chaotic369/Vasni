package com.vani.app.ui

import android.annotation.SuppressLint
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface

/**
 * Full-screen preview of the original HTML design (assets/ui-demo.html, also in /design/vani-ui-demo.html).
 * Use it side by side with the native screens to spot differences. It is a visual reference only: editing the HTML
 * does not change the Compose UI.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable fun HtmlDemo(onClose: () -> Unit) {
    Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().systemBarsPadding()) {
                Row(Modifier.padding(12.dp)) { Pill("Close demo", primary = true) { onClose() } }
                AndroidView(factory = { c ->
                    WebView(c).apply {
                        settings.javaScriptEnabled = true; settings.domStorageEnabled = true
                        webViewClient = WebViewClient()
                        loadUrl("file:///android_asset/ui-demo.html")
                    }
                }, modifier = Modifier.weight(1f).fillMaxWidth())
            }
        }
    }
}
