package com.patmanak.contako.domain.policy

import com.patmanak.contako.domain.model.CanonicalContact
import java.time.LocalDate
import java.time.LocalDateTime

/** One user-defined reminder: [daysBefore] the birthday, at the local [hour]:[minute]. */
data class BirthdayReminderRule(val daysBefore: Int, val hour: Int, val minute: Int) {
    init {
        require(daysBefore in 0..MAX_DAYS_BEFORE) { "daysBefore must be between 0 and $MAX_DAYS_BEFORE" }
        require(hour in 0..23) { "hour must be between 0 and 23" }
        require(minute in 0..59) { "minute must be between 0 and 59" }
    }

    /** Stable identity of one firing of this rule for the birthday on [targetDate]. */
    fun deliveryKey(targetDate: LocalDate): String = "$daysBefore:$hour:$minute|$targetDate"

    companion object {
        const val MAX_DAYS_BEFORE = 365
    }
}

/** The moment [rule] announces the birthday on [targetDate]. */
data class BirthdayReminderTrigger(
    val rule: BirthdayReminderRule,
    val at: LocalDateTime,
    val targetDate: LocalDate,
)

/**
 * Everyone whose birthday falls on [targetDate], with the firing keys that announced it.
 * Carries contact data: its text form is redacted.
 */
data class BirthdayReminderGroup(
    val targetDate: LocalDate,
    val daysUntil: Int,
    val contacts: List<UpcomingBirthday>,
    val deliveryKeys: List<String>,
) {
    override fun toString(): String = "BirthdayReminderGroup(REDACTED)"
}

/** Stores rules as plain text. An unreadable entry is dropped rather than failing the whole set. */
object BirthdayReminderRuleCodec {
    fun encode(rules: List<BirthdayReminderRule>): String = BirthdayReminderPolicy.canonical(rules)
        .joinToString(",") { "${it.daysBefore}:${it.hour}:${it.minute}" }

    fun decode(raw: String?): List<BirthdayReminderRule> = BirthdayReminderPolicy.canonical(
        raw.orEmpty().split(',').mapNotNull { entry ->
            val parts = entry.split(':').mapNotNull(String::toIntOrNull)
            if (parts.size != 3) null else parts.let { (daysBefore, hour, minute) -> rule(daysBefore, hour, minute) }
        },
    )

    private fun rule(daysBefore: Int, hour: Int, minute: Int): BirthdayReminderRule? = try {
        BirthdayReminderRule(daysBefore, hour, minute)
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** Pure timing rules. Callers supply the current time; nothing here reads a clock. */
object BirthdayReminderPolicy {
    /** Missed firings older than this are dropped instead of being announced long after the fact. */
    const val CATCH_UP_WINDOW_DAYS = 7L

    /** Deterministic order for storage and display: the soonest reminder first, then the time. */
    fun canonical(rules: List<BirthdayReminderRule>): List<BirthdayReminderRule> = rules.distinct()
        .sortedWith(compareBy<BirthdayReminderRule> { it.daysBefore }.thenBy { it.hour }.thenBy { it.minute })

    /** The earliest firing strictly after [now]. Every rule fires daily for some birthday, so it is within a day. */
    fun nextTrigger(rules: List<BirthdayReminderRule>, now: LocalDateTime): BirthdayReminderTrigger? =
        canonical(rules).map { rule ->
            val today = now.toLocalDate()
            val laterToday = rule.hour > now.hour || (rule.hour == now.hour && rule.minute > now.minute)
            trigger(rule, if (laterToday) today else today.plusDays(1))
        }.minByOrNull { it.at }

    /**
     * Firings after [since] and up to [now] that were not delivered and whose birthday has not passed.
     * [since] is the previous delivery run; null means nothing was missed. One rule can be due for
     * several birthdays when the device was off across more than one of its firing times.
     */
    fun dueTriggers(
        rules: List<BirthdayReminderRule>,
        since: LocalDateTime?,
        now: LocalDateTime,
        delivered: Set<String>,
    ): List<BirthdayReminderTrigger> {
        if (since == null) return emptyList()
        val windowStart = maxOf(since, now.minusDays(CATCH_UP_WINDOW_DAYS))
        val today = now.toLocalDate()
        return canonical(rules).flatMap { rule ->
            (0..rule.daysBefore).mapNotNull { remaining ->
                val targetDate = today.plusDays(remaining.toLong())
                val candidate = trigger(rule, targetDate.minusDays(rule.daysBefore.toLong()))
                val due = candidate.at > windowStart && candidate.at <= now && rule.deliveryKey(targetDate) !in delivered
                if (due) candidate else null
            }
        }
    }

    /** One group per birthday date that has at least one contact; dates without anyone are left out. */
    fun groups(
        due: List<BirthdayReminderTrigger>,
        contacts: List<CanonicalContact>,
        today: LocalDate,
    ): List<BirthdayReminderGroup> {
        val byDate = BirthdayCalendarPolicy.upcoming(contacts, today).groupBy { it.occurrence }
        return due.groupBy { it.targetDate }.mapNotNull { (targetDate, triggers) ->
            byDate[targetDate]?.let { celebrated ->
                BirthdayReminderGroup(
                    targetDate = targetDate,
                    daysUntil = celebrated.first().daysUntil,
                    contacts = celebrated,
                    deliveryKeys = triggers.map { it.rule.deliveryKey(targetDate) },
                )
            }
        }.sortedBy { it.targetDate }
    }

    private fun trigger(rule: BirthdayReminderRule, firingDay: LocalDate): BirthdayReminderTrigger =
        BirthdayReminderTrigger(rule, firingDay.atTime(rule.hour, rule.minute), firingDay.plusDays(rule.daysBefore.toLong()))
}
