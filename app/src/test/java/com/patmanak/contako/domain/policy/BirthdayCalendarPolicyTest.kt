package com.patmanak.contako.domain.policy

import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.model.ContactValue
import com.patmanak.contako.domain.model.ContactValueKind
import java.time.LocalDate
import java.time.MonthDay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BirthdayCalendarPolicyTest {
    private val today = LocalDate.of(2026, 1, 2)

    @Test fun parsesTheFourStoredShapes() {
        assertEquals(BirthdayDate(MonthDay.of(2, 29), 2000), BirthdayCalendarPolicy.parse("20000229"))
        assertEquals(BirthdayDate(MonthDay.of(2, 29), 2000), BirthdayCalendarPolicy.parse("2000-02-29"))
        assertEquals(BirthdayDate(MonthDay.of(2, 29), null), BirthdayCalendarPolicy.parse("--0229"))
        assertEquals(BirthdayDate(MonthDay.of(2, 29), null), BirthdayCalendarPolicy.parse("--02-29"))
    }

    @Test fun unsupportedOrInvalidValuesAreNotBirthdays() {
        listOf("Early spring", "circa spring 2000", "29/02/2000", "2000", "2000-02", "--02", "---29",
            "20200230", "2023-02-29", "--02-30", "02-29", "2020-2-01",
            "2000-02-29T12:30:00Z", "20000229T123000Z", "", " ", "2000-02-29 ").forEach {
            assertNull(it, BirthdayCalendarPolicy.parse(it))
        }
    }

    @Test fun aYearOutsideTheEditableRangeKeepsTheDayButYieldsNoAge() {
        assertEquals(BirthdayDate(MonthDay.of(1, 1), null), BirthdayCalendarPolicy.parse("00000101"))
    }

    @Test fun nextOccurrenceCountsTodayAndWrapsAtTheEndOfTheYear() {
        val birthday = BirthdayDate(MonthDay.of(12, 31), 1990)
        assertEquals(LocalDate.of(2026, 12, 31), birthday.nextOccurrence(LocalDate.of(2026, 12, 31)))
        assertEquals(LocalDate.of(2027, 12, 31), birthday.nextOccurrence(LocalDate.of(2027, 1, 1)))
    }

    @Test fun february29FallsBackToFebruary28OutsideLeapYears() {
        val leapDay = BirthdayDate(MonthDay.of(2, 29), 2000)
        assertEquals(LocalDate.of(2028, 2, 29), leapDay.nextOccurrence(LocalDate.of(2028, 2, 28)))
        assertEquals(LocalDate.of(2027, 2, 28), leapDay.nextOccurrence(LocalDate.of(2027, 2, 1)))
    }

    @Test fun ageNeedsAYearAndIsNeverNegative() {
        assertEquals(36, BirthdayDate(MonthDay.of(4, 12), 1990).ageOn(LocalDate.of(2026, 4, 12)))
        assertNull(BirthdayDate(MonthDay.of(4, 12), null).ageOn(LocalDate.of(2026, 4, 12)))
        assertNull(BirthdayDate(MonthDay.of(4, 12), 2030).ageOn(LocalDate.of(2026, 4, 12)))
    }

    @Test fun upcomingSkipsDeletedUnreadableAndBirthdayFreeContactsAndSortsByDayThenName() {
        val contacts = listOf(
            contact("end-of-year", "Example New Year", "1990-01-01"),
            contact("tomorrow-b", "Example Tomorrow B", "--01-03"),
            contact("no-birthday", "Example None", null),
            contact("today", "Example Today", "2000-01-02"),
            contact("text", "Example Text", "Early spring"),
            contact("tomorrow-a", "Example Tomorrow A", "--0103"),
            contact("deleted", "Example Deleted", "2000-01-02").copy(isDeleted = true),
        )

        val result = BirthdayCalendarPolicy.upcoming(contacts, today)

        assertEquals(listOf("today", "tomorrow-a", "tomorrow-b", "end-of-year"), result.map { it.contactId })
        assertEquals(listOf(0, 1, 1, 364), result.map { it.daysUntil })
        assertEquals(listOf(26, null, null, 37), result.map { it.age })
        assertEquals(LocalDate.of(2027, 1, 1), result.last().occurrence)
        assertEquals("Example Today", result.first().displayName)
    }

    @Test fun upcomingUsesTheCallerSuppliedNameOrderForSameDayTies() {
        val contacts = listOf(contact("a", "Example A", "--01-02"), contact("b", "Example B", "--0102"))

        assertEquals(listOf("b", "a"), BirthdayCalendarPolicy.upcoming(contacts, today, reverseOrder<String>()).map { it.contactId })
        assertEquals(listOf("a", "b"), BirthdayCalendarPolicy.upcoming(contacts, today).map { it.contactId })
    }

    @Test fun upcomingIgnoresDemotedDuplicateBirthdaysAndDerivesTheDayFromTheCaller() {
        val duplicate = ContactValue("opaque", ContactValueKind.UNKNOWN_VCARD_PROPERTY, "2001-03-01", label = "BDAY", order = 1)
        val contact = contact("one", "Example One", "2000-01-02").let { it.copy(values = it.values + duplicate) }

        val result = BirthdayCalendarPolicy.upcoming(listOf(contact), today)
        assertEquals(listOf(LocalDate.of(2026, 1, 2)), result.map { it.occurrence })
        assertEquals(listOf(LocalDate.of(2027, 1, 2)), BirthdayCalendarPolicy.upcoming(listOf(contact), today.plusDays(1)).map { it.occurrence })
    }

    @Test fun contactDerivedValuesNeverPrintTheirContent() {
        val result = BirthdayCalendarPolicy.upcoming(listOf(contact("one", "Example One", "2000-01-02")), today)

        assertEquals("UpcomingBirthday(REDACTED)", result.single().toString())
        assertEquals("BirthdayDate(REDACTED)", result.single().birthday.toString())
    }

    private fun contact(id: String, name: String, birthday: String?): CanonicalContact = CanonicalContact(
        accountId = "synthetic-account",
        id = id,
        displayName = name,
        values = listOfNotNull(birthday?.let { ContactValue("$id-birthday", ContactValueKind.BIRTHDAY, it, order = 0) }),
    )
}
