package com.vani.app.executor

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.AlarmClock
import android.provider.Settings
import android.view.KeyEvent
import kotlinx.coroutines.delay

/**
 * Device controls that do not need a tap: audio, brightness, torch, DND, alarms, settings pages and raw settings.
 * Anything Android forbids to third-party apps (Wi-Fi, Bluetooth, airplane mode on 10+) is done by opening the
 * real Settings page and flipping its switch through accessibility.
 * Permissions that are special ("Modify system settings", DND access, WRITE_SECURE_SETTINGS) are checked first and the
 * failure message says exactly what to grant.
 */
object SystemControl {
    @Volatile private var torchOn = false
    private val blockedKeys = setOf("enabled_accessibility_services", "accessibility_enabled", "device_provisioned", "user_setup_complete")

    private fun start(ctx: Context, i: Intent): Boolean = try { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true } catch (e: Exception) { false }

    private fun needWriteSettings(ctx: Context) {
        if (Settings.System.canWrite(ctx)) return
        start(ctx, Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${ctx.packageName}")))
        throw StepFailure("Vani needs 'Modify system settings'. I opened that page; ask the user to switch it on, then retry.")
    }

    private fun settingsIntent(page: String, ctx: Context): Intent? {
        if (page.startsWith("app:")) return Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + page.removePrefix("app:")))
        val pkgUri = Uri.parse("package:${ctx.packageName}")
        return when (page.lowercase().replace(' ', '_')) {
            "settings", "main" -> Intent(Settings.ACTION_SETTINGS)
            "wifi" -> Intent(Settings.ACTION_WIFI_SETTINGS)
            "internet" -> Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
            "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            "airplane" -> Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS)
            "nfc" -> Intent(Settings.ACTION_NFC_SETTINGS)
            "location" -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            "display" -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
            "sound" -> Intent(Settings.ACTION_SOUND_SETTINGS)
            "volume" -> Intent(Settings.Panel.ACTION_VOLUME)
            "battery" -> Intent(Intent.ACTION_POWER_USAGE_SUMMARY)
            "battery_optimization" -> Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            "apps" -> Intent(Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS)
            "default_apps" -> Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
            "accessibility" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            "security" -> Intent(Settings.ACTION_SECURITY_SETTINGS)
            "storage" -> Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)
            "date" -> Intent(Settings.ACTION_DATE_SETTINGS)
            "language" -> Intent(Settings.ACTION_LOCALE_SETTINGS)
            "about" -> Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)
            "developer" -> Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            "vpn" -> Intent(Settings.ACTION_VPN_SETTINGS)
            "data" -> Intent(Settings.ACTION_DATA_USAGE_SETTINGS)
            "notifications" -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
            "write_settings" -> Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, pkgUri)
            "overlay" -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkgUri)
            "dnd_access" -> Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            "usage_access" -> Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
            "notification_access" -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            "all_files" -> Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
            else -> null
        }
    }

    suspend fun run(svc: AccessibilityService, driver: ScreenDriver, key: String, value: String): String {
        val ctx: Context = svc
        val v = value.trim()
        return when (key.trim().lowercase()) {
            "brightness" -> {
                needWriteSettings(ctx)
                val cr = ctx.contentResolver
                if (v.equals("auto", true)) {
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC); "Auto brightness on"
                } else {
                    val curPct = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128) * 100 / 255
                    val pct = when (v.lowercase()) {
                        "up" -> curPct + 15; "down" -> curPct - 15; "max", "full" -> 100; "min", "low" -> 5
                        else -> v.trimEnd('%').toIntOrNull() ?: throw StepFailure("brightness needs 0-100, up, down, max, min or auto")
                    }
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, (pct.coerceIn(0, 100) * 255 / 100).coerceAtLeast(1)); "Brightness set to ${pct.coerceIn(0, 100)}%"
                }
            }
            "volume" -> {
                val am = ctx.getSystemService(AudioManager::class.java)
                val parts = if (v.contains(':')) v.split(":", limit = 2) else listOf("music", v)
                // The model sometimes sends volume=mute:on / volume=mute / volume=unmute: that is the mute control, not a stream.
                val p0 = parts[0].trim().lowercase(); val p1 = parts[1].trim().lowercase()
                if (p0 == "mute" || p0 == "unmute" || p1 == "mute" || p1 == "unmute") {
                    val off = p0 == "unmute" || p1 == "unmute" || (p0 == "mute" && p1 in setOf("off", "false", "no"))
                    return run(svc, driver, "mute", if (off) "off" else "on")
                }
                val stream = when (parts[0].lowercase()) {
                    "music", "media" -> AudioManager.STREAM_MUSIC; "ring", "ringer" -> AudioManager.STREAM_RING; "alarm" -> AudioManager.STREAM_ALARM
                    "notification" -> AudioManager.STREAM_NOTIFICATION; "call" -> AudioManager.STREAM_VOICE_CALL; "system" -> AudioManager.STREAM_SYSTEM
                    else -> throw StepFailure("Unknown volume stream ${parts[0]}")
                }
                val max = am.getStreamMaxVolume(stream); val cur = am.getStreamVolume(stream); val a = parts[1].trim().lowercase()
                val level = when {
                    a == "up" -> cur + 1; a == "down" -> cur - 1; a == "max" -> max; a == "min" || a == "0" -> 0
                    a.endsWith("%") -> (a.trimEnd('%').toIntOrNull() ?: throw StepFailure("bad volume")) * max / 100
                    else -> a.toIntOrNull() ?: throw StepFailure("volume needs a number, %, up, down, max or min")
                }.coerceIn(0, max)
                try { am.setStreamVolume(stream, level, AudioManager.FLAG_SHOW_UI) } catch (e: SecurityException) { throw StepFailure("Do Not Disturb blocks changing this volume.") }
                "${parts[0]} volume is now ${am.getStreamVolume(stream)}/$max"
            }
            "mute" -> {
                val am = ctx.getSystemService(AudioManager::class.java)
                val off = v.equals("off", true) || v.equals("false", true) || v.equals("unmute", true)
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (off) AudioManager.ADJUST_UNMUTE else AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                val nowMuted = if (Build.VERSION.SDK_INT >= 23) am.isStreamMute(AudioManager.STREAM_MUSIC) else !off
                "Media is now ${if (nowMuted) "muted" else "unmuted"} (volume ${am.getStreamVolume(AudioManager.STREAM_MUSIC)}/${am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}). The player itself keeps playing silently; use media pause to stop it."
            }
            "media" -> {
                val am = ctx.getSystemService(AudioManager::class.java)
                fun key(code: Int) { am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)); am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code)) }
                when (v.lowercase()) {
                    "pause", "stop" -> {
                        if (!am.isMusicActive) "Nothing is playing right now."
                        else {
                            // Players ignore different keys; escalate until the audio really stops, then say what happened.
                            key(KeyEvent.KEYCODE_MEDIA_PAUSE); delay(350)
                            if (am.isMusicActive) { key(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE); delay(350) }
                            if (am.isMusicActive) { key(KeyEvent.KEYCODE_MEDIA_STOP); delay(350) }
                            if (am.isMusicActive) { takeAudioFocus(am); delay(400) }
                            if (am.isMusicActive) "Sent pause, play/pause, stop and an audio-focus grab, but audio is STILL playing. Do not say it stopped: open the player (or pull down the media notification), read the screen and tap its pause button."
                            else "Paused: nothing is playing now."
                        }
                    }
                    "play", "resume" -> {
                        key(KeyEvent.KEYCODE_MEDIA_PLAY); delay(400)
                        if (!am.isMusicActive) { key(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE); delay(400) }
                        if (am.isMusicActive) "Playing now." else "Sent play but nothing is playing: no player app has a session. Open the music app and tap play."
                    }
                    "play_pause", "toggle" -> { key(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE); delay(400); "Toggled; audio is now ${if (am.isMusicActive) "playing" else "not playing"}." }
                    "next" -> { key(KeyEvent.KEYCODE_MEDIA_NEXT); "Skipped to the next track." }
                    "previous", "prev" -> { key(KeyEvent.KEYCODE_MEDIA_PREVIOUS); "Went to the previous track." }
                    else -> throw StepFailure("media needs pause, play, play_pause, next, previous or stop")
                }
            }
            "flashlight", "torch" -> {
                val cm = ctx.getSystemService(CameraManager::class.java)
                val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true } ?: throw StepFailure("This phone has no flashlight")
                val want = when (v.lowercase()) { "on", "true" -> true; "off", "false" -> false; else -> !torchOn }
                cm.setTorchMode(id, want); torchOn = want; "Flashlight ${if (want) "on" else "off"}"
            }
            "dnd" -> {
                val nm = ctx.getSystemService(NotificationManager::class.java)
                if (!nm.isNotificationPolicyAccessGranted) { start(ctx, Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)); throw StepFailure("Vani needs Do Not Disturb access. I opened that page; ask the user to allow it, then retry.") }
                val on = v.equals("on", true) || v.equals("true", true)
                nm.setInterruptionFilter(if (on) NotificationManager.INTERRUPTION_FILTER_PRIORITY else NotificationManager.INTERRUPTION_FILTER_ALL); "Do Not Disturb ${if (on) "on" else "off"}"
            }
            "rotation" -> {
                needWriteSettings(ctx); val cr = ctx.contentResolver
                when (v.lowercase()) {
                    "auto", "on" -> Settings.System.putInt(cr, Settings.System.ACCELEROMETER_ROTATION, 1)
                    "portrait" -> { Settings.System.putInt(cr, Settings.System.ACCELEROMETER_ROTATION, 0); Settings.System.putInt(cr, Settings.System.USER_ROTATION, 0) }
                    "landscape" -> { Settings.System.putInt(cr, Settings.System.ACCELEROMETER_ROTATION, 0); Settings.System.putInt(cr, Settings.System.USER_ROTATION, 1) }
                    "off", "lock" -> Settings.System.putInt(cr, Settings.System.ACCELEROMETER_ROTATION, 0)
                    else -> throw StepFailure("rotation needs auto, portrait, landscape or lock")
                }
                "Rotation: $v"
            }
            "screen_timeout" -> { needWriteSettings(ctx); val s = v.removeSuffix("s").toIntOrNull() ?: throw StepFailure("screen_timeout needs seconds"); Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, s.coerceIn(5, 1800) * 1000); "Screen timeout ${s}s" }
            "wake_screen" -> {
                val pm = ctx.getSystemService(PowerManager::class.java)
                @Suppress("DEPRECATION") val wl = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE, "vani:wake")
                wl.acquire(15000); "Screen woken (a PIN/pattern lock still has to be unlocked by the user)"
            }
            "timer" -> { val s = v.toIntOrNull() ?: throw StepFailure("timer needs seconds"); if (!start(ctx, Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, s).putExtra(AlarmClock.EXTRA_SKIP_UI, true))) throw StepFailure("No clock app could set the timer"); "Timer set for ${s}s" }
            "alarm" -> {
                val hm = v.split(":"); val hh = hm.getOrNull(0)?.trim()?.toIntOrNull(); val mm = hm.getOrNull(1)?.trim()?.toIntOrNull() ?: 0
                if (hh == null) throw StepFailure("alarm needs HH:MM (24h)")
                if (!start(ctx, Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, hh).putExtra(AlarmClock.EXTRA_MINUTES, mm).putExtra(AlarmClock.EXTRA_SKIP_UI, true))) throw StepFailure("No clock app could set the alarm"); "Alarm set for %02d:%02d".format(hh, mm)
            }
            "battery" -> {
                val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val lvl = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1; val sc = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
                val st = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
                val chg = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
                if (lvl < 0) "Battery level is not available" else "Battery is at ${lvl * 100 / sc} percent${if (chg) " and charging" else ""}"
            }
            "time", "date" -> java.text.SimpleDateFormat(if (key.trim().equals("time", true)) "h:mm a" else "EEEE, d MMMM yyyy", java.util.Locale.getDefault()).format(java.util.Date())
            "ringer" -> {
                val am = ctx.getSystemService(AudioManager::class.java)
                val mode = when (v.lowercase()) { "silent", "mute" -> AudioManager.RINGER_MODE_SILENT; "vibrate", "vibration" -> AudioManager.RINGER_MODE_VIBRATE; "normal", "ring", "sound", "on" -> AudioManager.RINGER_MODE_NORMAL
                    else -> throw StepFailure("ringer needs normal, vibrate or silent") }
                try { am.ringerMode = mode } catch (e: SecurityException) { start(ctx, Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)); throw StepFailure("Vani needs Do Not Disturb access to change the ringer. I opened that page; ask the user to allow it, then retry.") }
                "Ringer: ${v.lowercase()}"
            }
            "camera" -> {
                val i = when (v.lowercase()) {
                    "video" -> Intent(MediaStore.INTENT_ACTION_VIDEO_CAMERA)
                    "selfie", "front" -> Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).putExtra("android.intent.extras.CAMERA_FACING", 1).putExtra("android.intent.extra.USE_FRONT_CAMERA", true)
                    else -> Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
                }
                if (!start(ctx, i)) throw StepFailure("No camera app found"); driver.pause(500); "Camera opened (${v.ifBlank { "photo" }}). The shutter is yours to press"
            }
            "clear_notifications" -> {
                val n = NotificationCleaner.instance
                if (n == null) { start(ctx, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)); throw StepFailure("Vani needs Notification access to clear notifications. I opened that page; tell the user to switch Vani on, then retry.") }
                val before = n.activeNotifications.size
                n.cancelAllNotifications(); delay(300)
                val left = n.activeNotifications.size
                if (left == 0) "Cleared $before notifications." else "Cleared ${before - left} of $before; $left ongoing ones cannot be dismissed."
            }
            "show_alarms" -> { if (!start(ctx, Intent(AlarmClock.ACTION_SHOW_ALARMS))) throw StepFailure("No clock app found"); "Showing alarms" }
            "show_timers" -> { if (!start(ctx, Intent(AlarmClock.ACTION_SHOW_TIMERS))) throw StepFailure("No clock app found"); "Showing timers" }
            "font_scale" -> {
                needWriteSettings(ctx)
                val cur = Settings.System.getFloat(ctx.contentResolver, Settings.System.FONT_SCALE, 1.0f)
                val f = when (v.lowercase()) { "up", "bigger", "larger" -> cur + 0.15f; "down", "smaller" -> cur - 0.15f
                    else -> v.toFloatOrNull() ?: throw StepFailure("font_scale needs a number like 1.0 (0.85 small, 1.3 large), or up / down") }
                val g = f.coerceIn(0.85f, 1.5f)
                Settings.System.putFloat(ctx.contentResolver, Settings.System.FONT_SCALE, g)
                if (g == cur) (if (f > g) "Text is already at its largest." else "Text is already at its smallest.") else "Text size ${"%.2f".format(g)}"
            }
            "say" -> v
            "dismiss_timer" -> { if (!start(ctx, Intent(AlarmClock.ACTION_DISMISS_TIMER))) throw StepFailure("No clock app could stop the timer"); "Timer stopped" }
            "dismiss_alarm" -> {
                if (!start(ctx, Intent(AlarmClock.ACTION_DISMISS_ALARM).putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE, AlarmClock.ALARM_SEARCH_MODE_NEXT))) throw StepFailure("No clock app could dismiss the alarm")
                "Next alarm dismissed"
            }
            "wifi_state" -> {
                val wm = ctx.applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
                val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
                val caps = runCatching { cm.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
                val on = runCatching { wm.isWifiEnabled }.getOrDefault(false)
                when {
                    caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true -> "Yes, you are connected to Wi-Fi."
                    on -> "Wi-Fi is on but you are not connected to a network."
                    else -> "No, Wi-Fi is off."
                }
            }
            "bluetooth_state" -> {
                val on = runCatching { ctx.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter?.isEnabled }.getOrNull()
                when (on) { true -> "Yes, Bluetooth is on."; false -> "No, Bluetooth is off."; else -> "This phone has no Bluetooth." }
            }
            "storage" -> {
                val st = android.os.StatFs(android.os.Environment.getDataDirectory().path)
                fun gb(b: Long) = "%.1f".format(b / 1_073_741_824.0)
                "${gb(st.availableBytes)} gigabytes free of ${gb(st.totalBytes)}."
            }
            "current_app" -> {
                val pkg = driver.currentPackage() ?: throw StepFailure("I cannot see which app is open right now.")
                val label = runCatching { ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
                "$label is open."
            }
            "battery_saver" -> toggleViaSettings(ctx, driver, Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS), v, "Battery saver")
            "hotspot" -> toggleViaSettings(ctx, driver, Intent("android.settings.TETHER_SETTINGS"), v, "Hotspot")
            "dark_mode" -> {
                val on = !(v.equals("off", true) || v.equals("false", true))
                if (ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED) {
                    Settings.Secure.putInt(ctx.contentResolver, "ui_night_mode", if (on) 2 else 1); "Dark mode ${if (on) "on" else "off"}"
                } else { start(ctx, Intent(Settings.ACTION_DISPLAY_SETTINGS)); driver.pause(700); "Opened Display settings. Dark mode needs WRITE_SECURE_SETTINGS to flip by itself (adb shell pm grant ${ctx.packageName} android.permission.WRITE_SECURE_SETTINGS), or tap the Dark theme switch" }
            }
            "wifi" -> toggleViaSettings(ctx, driver, Intent(Settings.ACTION_WIFI_SETTINGS), v, "Wi-Fi")
            "bluetooth" -> toggleViaSettings(ctx, driver, Intent(Settings.ACTION_BLUETOOTH_SETTINGS), v, "Bluetooth")
            "airplane" -> toggleViaSettings(ctx, driver, Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS), v, "Airplane mode")
            "nfc" -> toggleViaSettings(ctx, driver, Intent(Settings.ACTION_NFC_SETTINGS), v, "NFC")
            "location" -> toggleViaSettings(ctx, driver, Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS), v, "Location")
            "open_settings" -> {
                val i = settingsIntent(v, ctx) ?: throw StepFailure("Unknown settings page \"$v\". Use wifi, bluetooth, display, sound, battery, apps, accessibility, location, security, storage, developer, about, app:<package>, write_settings, dnd_access, notification_access...")
                if (!start(ctx, i)) throw StepFailure("This phone has no screen for \"$v\""); driver.pause(700); "Opened settings: $v"
            }
            "setting_put" -> {
                val (ns, k, value2) = parseSetting(v, true)
                if (k in blockedKeys) throw StepFailure("Changing $k is blocked for safety")
                val cr = ctx.contentResolver
                when (ns) {
                    "system" -> { needWriteSettings(ctx); Settings.System.putString(cr, k, value2) }
                    "secure", "global" -> {
                        if (ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED)
                            throw StepFailure("Needs WRITE_SECURE_SETTINGS. One-time, from a PC: adb shell pm grant ${ctx.packageName} android.permission.WRITE_SECURE_SETTINGS")
                        if (ns == "secure") Settings.Secure.putString(cr, k, value2) else Settings.Global.putString(cr, k, value2)
                    }
                    else -> throw StepFailure("namespace must be system, secure or global")
                }
                "Set $ns.$k"
            }
            "setting_get" -> {
                val (ns, k, _) = parseSetting(v, false); val cr = ctx.contentResolver
                val r = when (ns) { "system" -> Settings.System.getString(cr, k); "secure" -> Settings.Secure.getString(cr, k); "global" -> Settings.Global.getString(cr, k); else -> throw StepFailure("namespace must be system, secure or global") }
                "$ns.$k = ${r ?: "(not set)"}"
            }
            else -> throw StepFailure("Unknown system setting \"$key\". Known: brightness, volume, mute, media, flashlight, dnd, rotation, screen_timeout, wake_screen, timer, alarm, ringer, battery, time, date, camera, show_alarms, show_timers, font_scale, battery_saver, hotspot, dark_mode, wifi, bluetooth, airplane, nfc, location, open_settings, setting_put, setting_get")
        }
    }

    /** Asks for permanent audio focus: well-behaved players pause themselves when another app takes it. Released again at once. */
    private suspend fun takeAudioFocus(am: AudioManager) {
        runCatching {
            if (Build.VERSION.SDK_INT >= 26) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setOnAudioFocusChangeListener { }.build()
                am.requestAudioFocus(req); delay(250); am.abandonAudioFocusRequest(req)
            } else {
                @Suppress("DEPRECATION") am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
            }
        }
    }

    private fun parseSetting(v: String, needValue: Boolean): Triple<String, String, String> {
        val ns = v.substringBefore(':', "").trim().lowercase()
        val rest = v.substringAfter(':', "")
        val k = rest.substringBefore('=').trim()
        if (ns.isEmpty() || k.isEmpty()) throw StepFailure("Format: namespace:key=value (namespace = system, secure or global)")
        val value = rest.substringAfter('=', "")
        if (needValue && !rest.contains('=')) throw StepFailure("Format: namespace:key=value")
        return Triple(ns, k, value)
    }

    /** Opens a settings page, finds its first on/off switch, flips it if needed and goes back. */
    private suspend fun toggleViaSettings(ctx: Context, driver: ScreenDriver, i: Intent, want: String, label: String): String {
        val w = when (want.lowercase()) { "on", "true", "enable" -> true; "off", "false", "disable" -> false; "toggle", "" -> null; else -> throw StepFailure("$label needs on, off or toggle") }
        if (!start(ctx, i)) throw StepFailure("No settings page for $label")
        var sw: UiNode? = null
        for (n in 0 until 40) { driver.pause(100); sw = driver.root()?.walk()?.firstOrNull { it.checked != null && it.visible }; if (sw != null) break }
        if (sw == null) return "Opened $label settings but found no switch. Use read_screen and tap it."
        val now = sw.checked == true
        if (w == null || w != now) { if (!sw.click() && !driver.tapAt(sw.bounds.cx, sw.bounds.cy)) throw StepFailure("Could not press the $label switch"); driver.pause(350) }
        val after = driver.root()?.walk()?.firstOrNull { it.checked != null && it.visible }?.checked
        driver.back()
        return "$label is now ${if (after == true) "on" else "off"}"
    }

    /** Places a call (CALL_PHONE granted) or opens the dialer with the number filled in. */
    fun call(ctx: Context, number: String): String {
        val granted = ctx.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        val ok = start(ctx, Intent(if (granted) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(number))))
        if (!ok) throw StepFailure("No phone app could place the call")
        return if (granted) "Calling $number" else "Opened the dialer with $number (grant the Phone permission for direct calls)"
    }
}
