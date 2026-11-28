package com.patmanak.contako.android.reminders

import com.patmanak.contako.domain.policy.BirthdayReminderRule
import kotlinx.coroutines.flow.StateFlow

/** Why a delivery run could not show a reminder. Closed values only; never contact data. */
enum class BirthdayReminderFailure { NOTIFICATIONS_DISABLED, PUBLICATION_FAILED }

/**
 * Durable reminder state kept outside the contact database: the user's rules plus the bookkeeping
 * that prevents a repeated notification. Times are epoch milliseconds.
 */
interface BirthdayReminderStore {
    val rules: StateFlow<List<BirthdayReminderRule>>
    val failure: StateFlow<BirthdayReminderFailure?>

    /** Replaces the rules and starts a fresh delivery window, so nothing older than [nowEpochMillis] is caught up. */
    fun setRules(rules: List<BirthdayReminderRule>, nowEpochMillis: Long)

    fun deliveredKeys(): Set<String>

    /** Start of the previous delivery run's window, or null when no run has been recorded. */
    fun lastCheckEpochMillis(): Long?

    /** Records one delivery run and forgets markers of birthdays before [minTargetEpochDay]. */
    fun recordRun(nowEpochMillis: Long, delivered: Collection<String>, minTargetEpochDay: Long)

    fun recordFailure(failure: BirthdayReminderFailure?)

    /** Ends reminders for the signed-out account and starts a fresh window; the rules themselves stay. */
    fun resetDelivery(nowEpochMillis: Long)
}
