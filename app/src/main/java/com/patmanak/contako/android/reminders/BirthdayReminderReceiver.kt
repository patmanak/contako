package com.patmanak.contako.android.reminders

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.launch

/**
 * Not exported: only Android and the app itself can reach it. System events re-arm the alarm;
 * the alarm's own intent runs one delivery.
 */
internal class BirthdayReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val runtime = context.applicationContext as? ContakoBirthdayReminderRuntime ?: return
        if (intent.action != ACTION_DELIVER) {
            if (intent.action !in REARM_ACTIONS) return
            val pending = goAsync()
            runtime.birthdayReminderScope.launch {
                try { runtime.birthdayReminders.refresh() } finally { pending.finish() }
            }
            return
        }
        val pending = goAsync()
        runtime.birthdayReminderScope.launch {
            try { runtime.birthdayReminders.deliver() } finally { pending.finish() }
        }
    }

    companion object {
        const val ACTION_DELIVER = "com.patmanak.contako.birthday.reminder.DELIVER"

        /** Each of these can move the next firing or change whether an exact alarm is allowed. */
        private val REARM_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
        )
    }
}
