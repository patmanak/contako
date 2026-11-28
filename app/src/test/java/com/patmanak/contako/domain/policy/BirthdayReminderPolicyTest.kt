package com.patmanak.contako.domain.policy

import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.model.ContactValue
import com.patmanak.contako.domain.model.ContactValueKind
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.MonthDay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BirthdayReminderPolicyTest {
    /** A Saturday morning: the day's 9:00 reminder has already passed, the evening one is still ahead. */
    private val now = LocalDateTime.of(2026, 11, 28, 10, 0)
    private val onTheDay = BirthdayReminderRule(0, 9, 0)
    private val threeDaysBefore = BirthdayReminderRule(3, 18, 30)

    @Test fun rulesRejectImpossibleValues() {
        assertThrows(IllegalArgumentException::class.java) { BirthdayReminderRule(-1, 9, 0) }
        assertThrows(IllegalArgumentException::class.java) { BirthdayReminderRule(366, 9, 0) }
        assertThrows(IllegalArgumentException::class.java) { BirthdayReminderRule(0, 24, 0) }
        assertThrows(IllegalArgumentException::class.java) { BirthdayReminderRule(0, 9, 60) }
        BirthdayReminderRule(365, 23, 59)
        BirthdayReminderRule(0, 0, 0)
    }

    @Test fun codecRoundTripsInCanonicalOrderAndDropsUnreadableEntries() {
        assertEquals(listOf(onTheDay, threeDaysBefore),
            BirthdayReminderRuleCodec.decode(BirthdayReminderRuleCodec.encode(listOf(threeDaysBefore, onTheDay, onTheDay))))
        assertEquals("0:9:0,3:18:30", BirthdayReminderRuleCodec.encode(listOf(threeDaysBefore, onTheDay)))
        assertEquals(listOf(onTheDay), BirthdayReminderRuleCodec.decode("0:9:0,junk,3:18:60,-1:8:0,a:b:c,3:18"))
        assertEquals(emptyList<BirthdayReminderRule>(), BirthdayReminderRuleCodec.decode(null))
        assertEquals(emptyList<BirthdayReminderRule>(), BirthdayReminderRuleCodec.decode(""))
    }

    @Test fun nextTriggerIsLaterTodayOrTomorrowAndCarriesTheBirthdayDate() {
        val evening = BirthdayReminderPolicy.nextTrigger(listOf(threeDaysBefore), now)!!
        assertEquals(LocalDateTime.of(2026, 11, 28, 18, 30), evening.at)
        assertEquals(LocalDate.of(2026, 12, 1), evening.targetDate)

        val tomorrowMorning = BirthdayReminderPolicy.nextTrigger(listOf(onTheDay), now)!!
        assertEquals(LocalDateTime.of(2026, 11, 29, 9, 0), tomorrowMorning.at)
        assertEquals(LocalDate.of(2026, 11, 29), tomorrowMorning.targetDate)

        // A firing time that is exactly now counts as passed.
        assertEquals(LocalDateTime.of(2026, 11, 29, 18, 30),
            BirthdayReminderPolicy.nextTrigger(listOf(threeDaysBefore), LocalDateTime.of(2026, 11, 28, 18, 30))!!.at)
        assertNull(BirthdayReminderPolicy.nextTrigger(emptyList(), now))
    }

    @Test fun nextTriggerPicksTheEarliestRule() {
        val next = BirthdayReminderPolicy.nextTrigger(listOf(threeDaysBefore, BirthdayReminderRule(7, 7, 15)), now)!!

        assertEquals(threeDaysBefore, next.rule)
        assertEquals(LocalDateTime.of(2026, 11, 28, 18, 30), next.at)

        val withNearLunch = BirthdayReminderPolicy.nextTrigger(
            listOf(threeDaysBefore, BirthdayReminderRule(7, 7, 15), BirthdayReminderRule(1, 11, 0)), now)!!
        assertEquals(BirthdayReminderRule(1, 11, 0), withNearLunch.rule)
        assertEquals(LocalDate.of(2026, 11, 29), withNearLunch.targetDate)
    }

    @Test fun nothingIsDueWithoutAnEarlierRun() {
        assertEquals(emptyList<BirthdayReminderTrigger>(),
            BirthdayReminderPolicy.dueTriggers(listOf(onTheDay, threeDaysBefore), null, now, emptySet()))
    }

    @Test fun dueTriggersCoverMissedAndCurrentFiringsAndSkipDeliveredOnes() {
        val since = LocalDateTime.of(2026, 11, 27, 8, 0)

        val due = BirthdayReminderPolicy.dueTriggers(listOf(threeDaysBefore, onTheDay), since, now, emptySet())
        assertEquals(listOf(onTheDay to LocalDate.of(2026, 11, 28), threeDaysBefore to LocalDate.of(2026, 11, 30)),
            due.map { it.rule to it.targetDate })
        assertEquals(LocalDateTime.of(2026, 11, 27, 18, 30), due.last().at)

        val alreadyShown = setOf(onTheDay.deliveryKey(LocalDate.of(2026, 11, 28)))
        assertEquals(listOf(threeDaysBefore),
            BirthdayReminderPolicy.dueTriggers(listOf(threeDaysBefore, onTheDay), since, now, alreadyShown).map { it.rule })
    }

    @Test fun catchUpIsBoundedToSevenDaysAndNeverAnnouncesAPassedBirthday() {
        // Thirty days before, with the device off for four weeks: only firings from the last seven days count.
        val due = BirthdayReminderPolicy.dueTriggers(listOf(BirthdayReminderRule(30, 9, 0)),
            LocalDateTime.of(2026, 11, 1, 0, 0), now, emptySet())

        assertEquals(7, due.size)
        assertEquals(LocalDate.of(2026, 12, 22), due.first().targetDate)
        assertEquals(LocalDate.of(2026, 12, 28), due.last().targetDate)
        assertTrue(due.all { !it.targetDate.isBefore(LocalDate.of(2026, 11, 28)) })
    }

    @Test fun firingTimesAtTheWindowEdgesAreCountedOnce() {
        val firing = LocalDateTime.of(2026, 11, 28, 9, 0)
        val rule = listOf(onTheDay)

        // The same firing that the previous run already handled is not repeated.
        assertEquals(emptyList<BirthdayReminderTrigger>(), BirthdayReminderPolicy.dueTriggers(rule, firing, now, emptySet()))
        // A firing exactly at now belongs to this run.
        assertEquals(listOf(LocalDate.of(2026, 11, 28)),
            BirthdayReminderPolicy.dueTriggers(rule, LocalDateTime.of(2026, 11, 28, 8, 0), firing, emptySet()).map { it.targetDate })
    }

    @Test fun deliveryKeysSeparateRulesAndDates() {
        assertEquals("3:18:30|2026-12-01", threeDaysBefore.deliveryKey(LocalDate.of(2026, 12, 1)))
        assertNotEquals(threeDaysBefore.deliveryKey(LocalDate.of(2026, 12, 1)), threeDaysBefore.deliveryKey(LocalDate.of(2026, 12, 2)))
        assertNotEquals(threeDaysBefore.deliveryKey(LocalDate.of(2026, 12, 1)), onTheDay.deliveryKey(LocalDate.of(2026, 12, 1)))
    }

    @Test fun groupsCollectEveryoneOfOneBirthdayDateAndSkipDatesWithoutAContact() {
        val today = LocalDate.of(2026, 11, 28)
        fun birthday(id: String, daysUntil: Long, year: Int?) = ContactValue("demo-$id-birthday", ContactValueKind.BIRTHDAY,
            if (year == null) MonthDay.from(today.plusDays(daysUntil)).toString()
            else today.plusDays(daysUntil).withYear(year).toString(), order = 0)
        fun contact(id: String, vararg values: ContactValue) =
            CanonicalContact("synthetic-account", id, displayName = "Example $id", values = values.toList())
        val contacts = listOf(
            contact("today-a", birthday("today-a", 0, 1990)),
            contact("today-b", birthday("today-b", 0, null)),
            contact("later", birthday("later", 3, 2000)),
            contact("none"),
            // Yesterday's birthday counts as next year and is not announced as today's.
            contact("passed", birthday("passed", -1, 1990)),
        )
        val rules = listOf(BirthdayReminderRule(0, 9, 0), BirthdayReminderRule(3, 9, 0), BirthdayReminderRule(5, 9, 0))
        val due = BirthdayReminderPolicy.dueTriggers(rules, LocalDateTime.of(2026, 11, 28, 8, 0), LocalDateTime.of(2026, 11, 28, 9, 5), emptySet())

        val groups = BirthdayReminderPolicy.groups(due, contacts, today)

        assertEquals(listOf(today, today.plusDays(3)), groups.map { it.targetDate })
        assertEquals(listOf(listOf("today-a", "today-b"), listOf("later")), groups.map { it.contacts.map { it.contactId } })
        assertEquals(listOf(0, 3), groups.map { it.daysUntil })
        assertEquals(listOf(rules[0].deliveryKey(today)), groups[0].deliveryKeys)
        assertEquals("BirthdayReminderGroup(REDACTED)", groups[0].toString())
    }
}
