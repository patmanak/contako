package com.patmanak.contako.android.reminders

import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.policy.BirthdayReminderGroup

/** Where a delivery run finds contacts, and whether an account is ready. Production reads the local store. */
interface BirthdayReminderEnvironment {
    suspend fun isAccountReady(): Boolean
    suspend fun contacts(): List<CanonicalContact>
}

/** What a publisher did with the reminders of one run. Closed values only; never contact data. */
enum class BirthdayReminderOutcome { SHOWN, NOTIFICATIONS_DISABLED, PUBLICATION_FAILED }

/** Shows one notification per birthday date and never throws for an expected Android failure. */
interface BirthdayReminderPublisher {
    suspend fun publish(groups: List<BirthdayReminderGroup>): BirthdayReminderOutcome
}

/** Arms one alarm for the next firing. */
interface BirthdayReminderAlarmScheduler {
    fun schedule(atEpochMillis: Long)
    fun cancel()
}

/** Narrow access for the reminder receiver; the application class implements it. */
internal interface ContakoBirthdayReminderRuntime {
    val birthdayReminders: BirthdayReminderCoordinator
    val birthdayReminderScope: kotlinx.coroutines.CoroutineScope
}
