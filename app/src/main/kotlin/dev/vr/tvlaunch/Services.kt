package dev.vr.tvlaunch

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent

/**
 * Apps cannot sleep the device directly, and TV boxes usually lack the device-admin feature lockNow() needs. The lock-screen
 * global action is the one path left. The service is only switched on for that moment: while any accessibility service
 * runs, the system wakes the screensaver straight away.
 */
class SleepService : AccessibilityService() {
    override fun onServiceConnected() {
        performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        disableSelf()
    }
    override fun onAccessibilityEvent(e: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    companion object {
        fun canSleep(c: Context) = c.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) == android.content.pm.PackageManager.PERMISSION_GRANTED

        /** Needs WRITE_SECURE_SETTINGS, granted once over adb; false without it. */
        fun sleep(c: Context) = try {
            val r = c.contentResolver
            val me = "${c.packageName}/${SleepService::class.java.name}"
            val on = Settings.Secure.getString(r, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)?.split(':')?.filter { it.isNotEmpty() }.orEmpty()
            Settings.Secure.putString(r, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, (on - me + me).joinToString(":"))
            Settings.Secure.putInt(r, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            true
        } catch (_: SecurityException) { false }
    }
}

/** Sleep timer: one alarm that survives the launcher being closed, so it works while a film plays. */
class SleepTimer : android.content.BroadcastReceiver() {
    override fun onReceive(c: Context, i: android.content.Intent) {
        prefs(c).edit().remove(KEY).apply()
        SleepService.sleep(c)
    }

    companion object {
        private const val KEY = "sleep_at"
        private const val MAX_MS = 121 * 60_000L  // a minute over the longest choice in the menu
        private fun prefs(c: Context) = c.getSharedPreferences("launcher", Context.MODE_PRIVATE)
        private fun pending(c: Context) = android.app.PendingIntent.getBroadcast(c, 0, android.content.Intent(c, SleepTimer::class.java),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)

        /** Whole minutes left, or 0 when no timer runs. */
        fun left(c: Context) = ((prefs(c).getLong(KEY, 0) - System.currentTimeMillis() + 59_999) / 60_000).coerceAtLeast(0).toInt()

        fun set(c: Context, minutes: Int) {
            val at = if (minutes == 0) 0L else System.currentTimeMillis() + minutes * 60_000L
            prefs(c).edit().putLong(KEY, at).apply()
            arm(c)
        }

        /** Matches the alarm to the saved time. Also called when Home starts, since a reboot drops alarms. */
        fun arm(c: Context) {
            val am = c.getSystemService(android.app.AlarmManager::class.java)
            val at = prefs(c).getLong(KEY, 0)
            val now = System.currentTimeMillis()
            // Too far ahead means the clock was wrong when it was read, as on a box that just lost power.
            if (at <= now || at > now + MAX_MS) { prefs(c).edit().remove(KEY).apply(); am.cancel(pending(c)); return }
            // Android 12 can take the exact-alarm permission away; without it the alarm may run up to an hour late.
            val exact = android.os.Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
            if (exact) am.setExactAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pending(c))
            else am.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pending(c))
        }
    }
}
