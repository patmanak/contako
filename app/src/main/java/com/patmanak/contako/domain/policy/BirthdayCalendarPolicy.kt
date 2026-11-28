package com.patmanak.contako.domain.policy

import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.model.ContactValueKind
import java.time.DateTimeException
import java.time.LocalDate
import java.time.MonthDay
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/** A birthday reduced to its month and day; [year] is null for a stored date without a year. */
data class BirthdayDate(val monthDay: MonthDay, val year: Int?) {
    /** The next occurrence on or after [today]. February 29 falls back to February 28 outside leap years. */
    fun nextOccurrence(today: LocalDate): LocalDate {
        val thisYear = monthDay.atYear(today.year)
        return if (thisYear.isBefore(today)) monthDay.atYear(today.year + 1) else thisYear
    }

    /** Age reached on [occurrence]; null without a usable year or when the year lies after the occurrence. */
    fun ageOn(occurrence: LocalDate): Int? = year?.let { occurrence.year - it }?.takeIf { it >= 0 }

    override fun toString(): String = "BirthdayDate(REDACTED)"
}

/** Read-only view of one contact's next birthday. Reference dates come from the caller, never the system clock. */
data class UpcomingBirthday(
    val contactId: String,
    val displayName: String,
    val birthday: BirthdayDate,
    val occurrence: LocalDate,
    val daysUntil: Int,
    val age: Int?,
) {
    override fun toString(): String = "UpcomingBirthday(REDACTED)"
}

/** Parses stored BIRTHDAY values and orders contacts by their next occurrence. Nothing here changes contact data. */
object BirthdayCalendarPolicy {
    /** Accepts the four stored shapes; imported text, partial or invalid dates yield null instead of a guess. */
    fun parse(value: String): BirthdayDate? = try {
        when {
            value.matches(Regex("[0-9]{8}")) -> from(LocalDate.parse(value, DateTimeFormatter.BASIC_ISO_DATE))
            value.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")) -> from(LocalDate.parse(value))
            value.matches(Regex("--[0-9]{4}")) -> BirthdayDate(MonthDay.parse("${value.take(4)}-${value.takeLast(2)}"), null)
            value.matches(Regex("--[0-9]{2}-[0-9]{2}")) -> BirthdayDate(MonthDay.parse(value), null)
            else -> null
        }
    } catch (_: DateTimeException) {
        null
    }

    /** Excludes deleted contacts and unreadable values. Ties within one day follow [nameOrder]. */
    fun upcoming(
        contacts: List<CanonicalContact>,
        today: LocalDate,
        nameOrder: Comparator<in String> = naturalOrder<String>(),
    ): List<UpcomingBirthday> = contacts.asSequence()
        .filterNot { it.isDeleted }
        .mapNotNull { contact ->
            val birthday = contact.valuesOf(ContactValueKind.BIRTHDAY)
                .firstNotNullOfOrNull { parse(it.value) } ?: return@mapNotNull null
            val occurrence = birthday.nextOccurrence(today)
            UpcomingBirthday(
                contactId = contact.id,
                displayName = contact.resolvedDisplayName,
                birthday = birthday,
                occurrence = occurrence,
                daysUntil = ChronoUnit.DAYS.between(today, occurrence).toInt(),
                age = birthday.ageOn(occurrence),
            )
        }
        .sortedWith(compareBy<UpcomingBirthday> { it.daysUntil }.thenBy(nameOrder, UpcomingBirthday::displayName))
        .toList()

    /** A year outside the editable 1..9999 range keeps the day but yields no age. */
    private fun from(date: LocalDate): BirthdayDate =
        BirthdayDate(MonthDay.from(date), date.year.takeIf { it in 1..9999 })
}
