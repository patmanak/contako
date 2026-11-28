package com.patmanak.contako.android.reminders

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.patmanak.contako.MainActivity
import com.patmanak.contako.R
import com.patmanak.contako.domain.policy.BirthdayReminderGroup
import kotlinx.coroutines.CancellationException

/**
 * One notification per birthday date. Names appear only on an unlocked device; the lock screen
 * gets a generic version. Contact data goes into the notification and nowhere else.
 */
internal class BirthdayReminderNotifier(context: Context) : BirthdayReminderPublisher {
    private val context = context.applicationContext
    private val manager = this.context.getSystemService(NotificationManager::class.java)

    override suspend fun publish(groups: List<BirthdayReminderGroup>): BirthdayReminderOutcome = try {
        manager.createNotificationChannel(NotificationChannel(CHANNEL,
            context.getString(R.string.birthday_notification_channel), NotificationManager.IMPORTANCE_DEFAULT))
        if (!BirthdayReminderAccess.read(context).notificationsAllowed ||
            manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE
        ) {
            BirthdayReminderOutcome.NOTIFICATIONS_DISABLED
        } else {
            val opened = PendingIntent.getActivity(
                context,
                REQUEST_CODE,
                Intent(context, MainActivity::class.java).setAction(OPEN_BIRTHDAYS_ACTION)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            groups.forEach { group -> manager.notify(group.targetDate.toEpochDay().toInt(), notification(group, opened)) }
            BirthdayReminderOutcome.SHOWN
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // The coordinator records the failure; a reminder must not crash a background process.
        BirthdayReminderOutcome.PUBLICATION_FAILED
    }

    private fun notification(group: BirthdayReminderGroup, opened: PendingIntent): Notification {
        val title = title(group)
        val names = names(group)
        val locked = context.getString(R.string.birthday_notification_locked)
        return base().setContentTitle(title).setContentText(names)
            .setStyle(Notification.BigTextStyle().bigText(names))
            .setContentIntent(opened).setAutoCancel(true)
            .setPublicVersion(base().setContentTitle(title).setContentText(locked)
                .setStyle(Notification.BigTextStyle().bigText(locked))
                .setContentIntent(opened).setAutoCancel(true).build())
            .build()
    }

    private fun base(): Notification.Builder = Notification.Builder(context, CHANNEL)
        .setSmallIcon(R.drawable.ic_birthday_notification).setOnlyAlertOnce(true)
        .setVisibility(Notification.VISIBILITY_PRIVATE)

    private fun title(group: BirthdayReminderGroup): String = when (group.daysUntil) {
        0 -> context.getString(R.string.birthday_notification_today)
        1 -> context.getString(R.string.birthday_notification_tomorrow)
        else -> context.resources.getQuantityString(R.plurals.birthday_notification_in_days, group.daysUntil, group.daysUntil)
    }

    /** A few names on screen; the rest as a count, so a large day stays readable. */
    private fun names(group: BirthdayReminderGroup): String {
        val shown = group.contacts.take(MAX_NAMES).joinToString(", ") { it.displayName }
        val more = group.contacts.size - MAX_NAMES
        return if (more <= 0) shown else {
            shown + " " + context.resources.getQuantityString(R.plurals.birthday_notification_more, more, more)
        }
    }

    companion object {
        const val OPEN_BIRTHDAYS_ACTION = "com.patmanak.contako.OPEN_BIRTHDAYS"
        const val CHANNEL = "birthday_reminders"
        private const val REQUEST_CODE = 0
        private const val MAX_NAMES = 5
    }
}
