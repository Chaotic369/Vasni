package com.vani.app.selfpatch

import android.app.admin.DeviceAdminReceiver

/** Device-owner hook. Declares no policies; it only lets the app install its own updates without the system prompt. */
class VaniAdminReceiver : DeviceAdminReceiver()
