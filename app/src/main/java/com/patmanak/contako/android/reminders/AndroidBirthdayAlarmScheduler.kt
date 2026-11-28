package com.patmanak.contako.android.reminders

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

/** One alarm for the next firing. Exact only while Android grants "Alarms & reminders". */
internal class AndroidBirthdayAlarmScheduler(context: Context) : BirthdayReminderAlarmScheduler {
    private val alarmManager = context.getSystemService(AlarmManager::class.java)
    private val deliver = PendingIntent.getBroadcast(
        context,
        REQUEST_CODE,
        Intent(context, BirthdayReminderReceiver::class.java).setAction(BirthdayReminderReceiver.ACTION_DELIVER),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    override fun schedule(atEpochMillis: Long) {
        if (alarmManager.canScheduleExactAlarms()) {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atEpochMillis, deliver)
        } else {
            // Without the access the system may delay the firing; the settings page says so.
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atEpochMillis, deliver)
        }
    }

    override fun cancel() = alarmManager.cancel(deliver)

    private companion object {
        const val REQUEST_CODE = 0
    }
}
