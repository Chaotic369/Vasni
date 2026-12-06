package com.vani.app.selfpatch

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.widget.Toast

/** Receives the result of a PackageInstaller session started by GitHubUpdater.silentInstall(). */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""
        val prefs = context.getSharedPreferences("selfpatch_cfg", Context.MODE_PRIVATE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // The system still wants a tap (device owner not active): show the normal installer prompt.
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(confirm)
                }
                prefs.edit().putString("last_install_result", "Needs user confirmation (tap Update)").apply()
            }
            PackageInstaller.STATUS_SUCCESS ->
                prefs.edit().putString("last_install_result", "Installed OK").apply()
            else -> {
                prefs.edit().putString("last_install_result", "FAILED ($status): $msg").apply()
                Toast.makeText(context, "Update install failed: $msg", Toast.LENGTH_LONG).show()
            }
        }
    }
}
