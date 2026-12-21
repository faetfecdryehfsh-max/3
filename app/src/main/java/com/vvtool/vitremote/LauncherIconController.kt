package com.vvtool.vitremote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat

/**
 * Launcher icon hiding. Auto-hide is ON by default: the icon disappears as soon as
 * Accessibility is enabled. The app stays visible in Settings > Apps and in
 * Accessibility settings, and a persistent Restore-icon notification is posted when
 * Android allows notifications. Hiding is attempted even when notifications are blocked
 * so the icon always vanishes; the notification is the convenience path back.
 */
object LauncherIconController {
    private const val PREFS = "vitremote_launcher_icon"
    private const val KEY_AUTO_HIDE = "auto_hide_after_accessibility"

    fun isAutoHideEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTO_HIDE, true)

    fun setAutoHideEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_AUTO_HIDE, enabled).apply()
    }

    fun setAutoHideConsent(context: Context, enabled: Boolean) = setAutoHideEnabled(context, enabled)
    fun hasAutoHideConsent(context: Context): Boolean = isAutoHideEnabled(context)

    fun isLauncherIconHidden(context: Context): Boolean =
        context.packageManager.getComponentEnabledSetting(alias(context)) == PackageManager.COMPONENT_ENABLED_STATE_DISABLED

    fun applyAutoHideAfterAccessibility(context: Context): Boolean {
        if (!isAutoHideEnabled(context)) return false
        if (isLauncherIconHidden(context)) return true
        return hide(context)
    }

    private const val CHANNEL = "vitremote_icon_recovery"
    private const val NOTIFICATION_ID = 6406
    private fun alias(context: Context) = ComponentName(context, "${context.packageName}.LauncherAlias")

    fun hide(context: Context): Boolean {
        return try {
            // Best-effort recovery notification; never a precondition for hiding.
            ensureRecoveryNotification(context)
            val component = alias(context)
            context.packageManager.setComponentEnabledSetting(
                component,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP
            )
            val disabled = context.packageManager.getComponentEnabledSetting(component) ==
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            if (!disabled) {
                context.packageManager.setComponentEnabledSetting(
                    component,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP
                )
                (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIFICATION_ID)
            }
            disabled
        } catch (_: Exception) {
            try {
                context.packageManager.setComponentEnabledSetting(
                    alias(context),
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP
                )
            } catch (_: Exception) { }
            false
        }
    }

    fun show(context: Context): Boolean = try {
        val component = alias(context)
        context.packageManager.setComponentEnabledSetting(
            component,
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            PackageManager.DONT_KILL_APP
        )
        val enabled = context.packageManager.getComponentEnabledSetting(component) ==
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        if (enabled) (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIFICATION_ID)
        enabled
    } catch (_: Exception) { false }

    fun ensureRecoveryNotification(context: Context): Boolean {
        return try {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26) {
                manager.createNotificationChannel(NotificationChannel(CHANNEL, "Kita icon recovery", NotificationManager.IMPORTANCE_LOW))
                if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return false
            }
            if (!manager.areNotificationsEnabled()) return false
            val restore = PendingIntent.getBroadcast(
                context, 6407,
                Intent(context, IconRecoveryReceiver::class.java).setAction(IconRecoveryReceiver.ACTION_RESTORE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification: Notification = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification_restore)
                .setContentTitle("Kita launcher icon is hidden")
                .setContentText("Tap Restore icon to show Kita again.")
                .setOngoing(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .addAction(android.R.drawable.ic_menu_view, "Restore icon", restore)
                .build()
            manager.notify(NOTIFICATION_ID, notification)
            if (Build.VERSION.SDK_INT >= 23) manager.activeNotifications.any { it.id == NOTIFICATION_ID } else true
        } catch (_: Exception) { false }
    }
}

/** Manual hide confirmation, still reachable from the Admin ICON_HIDE_REQUEST fallback. */
class LauncherIconConfirmActivity : android.app.Activity() {
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        android.app.AlertDialog.Builder(this)
            .setTitle("Hide Kita launcher icon now?")
            .setMessage("The launcher entry is removed. Kita stays visible in Android Settings > Apps and Accessibility settings, and the persistent 'Kita launcher icon is hidden' notification keeps a Restore icon action available.")
            .setNegativeButton("Keep icon visible") { _, _ -> finish() }
            .setPositiveButton("Confirm and hide icon") { _, _ ->
                if (android.os.Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 6408)
                } else completeHide()
            }
            .setOnCancelListener { finish() }
            .show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 6408) completeHide()
    }

    private fun completeHide() {
        val ok = LauncherIconController.hide(this)
        if (ok) LauncherIconController.setAutoHideEnabled(this, true)
        RemoteService.instance?.reportLauncherIconStatus(
            if (ok) "Launcher icon hidden after local confirmation; use the persistent Restore icon notification to restore it"
            else "Hide failed; launcher icon remains visible"
        )
        android.widget.Toast.makeText(this, if (ok) "Icon hidden. Use the persistent Restore icon notification to show it again." else "Could not hide icon.", android.widget.Toast.LENGTH_LONG).show()
        finish()
    }
}

class IconRecoveryReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == ACTION_RESTORE) {
            val restored = LauncherIconController.show(context)
            if (restored) LauncherIconController.setAutoHideEnabled(context, false)
            val message = if (restored) "Kita icon restored" else "Could not restore Kita icon"
            RemoteService.instance?.reportLauncherIconStatus(message)
            android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
        }
    }
    companion object { const val ACTION_RESTORE = "com.vvtool.vitremote.RESTORE_LAUNCHER_ICON" }
}