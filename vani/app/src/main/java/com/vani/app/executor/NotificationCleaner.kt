package com.vani.app.executor

import android.service.notification.NotificationListenerService

/** Lets Vani clear notifications directly (no tapping the shade's "Clear all" button). Needs Notification access, granted once in Settings. */
class NotificationCleaner : NotificationListenerService() {
    companion object { @Volatile var instance: NotificationCleaner? = null }
    override fun onListenerConnected() { instance = this }
    override fun onListenerDisconnected() { if (instance === this) instance = null }
}
