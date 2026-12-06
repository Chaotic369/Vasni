package com.vani.app.selfpatch

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MyAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var instance: MyAccessibilityService? = null
        @Volatile var isRunning: Boolean = false
        @Volatile var lastPackage: String = "(none)"
        @Volatile var lastEventText: String = "(waiting for events)"
        @Volatile var eventCount: Long = 0L
                @Volatile var onEventCallback: (() -> Unit)? = null

        private val recentEvents = ArrayDeque<JSONObject>()

        fun getRecentEventsJson(): String = synchronized(recentEvents) {
            val arr = JSONArray()
            recentEvents.forEach { arr.put(it) }
            arr.toString()
        }

        fun triggerGlobalAction(action: Int): Boolean {
            return instance?.performGlobalAction(action) ?: false
        }

        private fun pushEvent(pkg: String, text: String) {
            val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            val obj = JSONObject().apply {
                put("ts", ts)
                put("pkg", pkg)
                put("text", text)
            }
            synchronized(recentEvents) {
                recentEvents.addLast(obj)
                while (recentEvents.size > 30) recentEvents.removeFirst()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        isRunning = true
        lastEventText = "Accessibility service connected"
        pushEvent("system", lastEventText)
        onEventCallback?.invoke()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        eventCount++
        val pkg = event.packageName?.toString()?.ifBlank { "(unknown)" } ?: "(unknown)"
        lastPackage = pkg
        val txt = event.text?.joinToString(" ")?.trim()
        lastEventText = if (!txt.isNullOrBlank()) {
            txt.take(120)
        } else {
            AccessibilityEvent.eventTypeToString(event.eventType)
        }
        pushEvent(pkg, lastEventText)
        onEventCallback?.invoke()
    }

    override fun onInterrupt() {
        lastEventText = "Service interrupted"
        pushEvent("system", lastEventText)
        onEventCallback?.invoke()
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        isRunning = false
        onEventCallback?.invoke()
    }
}