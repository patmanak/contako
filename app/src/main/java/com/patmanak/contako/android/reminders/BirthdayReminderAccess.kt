package com.patmanak.contako.android.reminders

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.edit

/** Reads and requests the two Android access facts that the reminder settings page explains. */
object BirthdayReminderAccess {
    class Facts(val notificationsAllowed: Boolean, val exactAlarmsAllowed: Boolean)

    fun read(context: Context): Facts = Facts(
        notificationsAllowed = notificationsAllowed(context),
        exactAlarmsAllowed = context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms(),
    )

    /** Asks Android at most once; afterwards it opens the app's notification settings. */
    fun requestNotifications(activity: Activity, request: (String) -> Unit) {
        val preferences = activity.getPreferences(Context.MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= 33 &&
            activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !preferences.getBoolean(NOTIFICATIONS_REQUESTED, false)
        ) {
            preferences.edit { putBoolean(NOTIFICATIONS_REQUESTED, true) }
            request(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            notificationSettings(activity)
        }
    }

    /** Opens the system page for "Alarms & reminders"; this access cannot be requested with a dialog. */
    fun requestExactAlarms(context: Context) {
        context.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
            .setData(Uri.fromParts("package", context.packageName, null)))
    }

    fun notificationSettings(context: Context) {
        context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
    }

    private fun notificationsAllowed(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        return manager.areNotificationsEnabled() &&
            (Build.VERSION.SDK_INT < 33 ||
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
    }

    private const val NOTIFICATIONS_REQUESTED = "birthday-notifications-requested"
}
