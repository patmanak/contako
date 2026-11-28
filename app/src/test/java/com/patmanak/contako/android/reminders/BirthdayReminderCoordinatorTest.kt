package com.patmanak.contako.android.reminders

import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.model.ContactValue
import com.patmanak.contako.domain.model.ContactValueKind
import com.patmanak.contako.domain.policy.BirthdayReminderGroup
import com.patmanak.contako.domain.policy.BirthdayReminderRule
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every port is a fake; the coordinator itself never touches Android. */
@OptIn(ExperimentalCoroutinesApi::class)
class BirthdayReminderCoordinatorTest {
    private val dispatcher = StandardTestDispatcher()
    /** Saturday 2026-11-28 09:05 UTC: today's 9:00 reminders have just fired. */
    private var now = Instant.parse("2026-11-28T09:05:00Z").toEpochMilli()
    private val today = LocalDate.of(2026, 11, 28)
    private val yesterdayEvening = Instant.parse("2026-11-27T18:00:00Z").toEpochMilli()
    private val store = FakeStore()
    private val scheduler = FakeScheduler()
    private val publisher = FakePublisher()
    private val environment = FakeEnvironment()
    private val coordinator = BirthdayReminderCoordinator(store, scheduler, publisher, environment, { now }, { ZoneOffset.UTC })

    private fun onTheDay() = BirthdayReminderRule(0, 9, 0)

    private fun epoch(dateTime: String) = Instant.parse(dateTime).toEpochMilli()

    private fun contact(id: String, daysUntil: Long) = CanonicalContact(
        accountId = "synthetic-account", id = id, displayName = "Example $id",
        values = listOf(ContactValue("$id-birthday", ContactValueKind.BIRTHDAY, today.plusDays(daysUntil).toString(), order = 0)),
    )

    private fun announcedIds(run: List<BirthdayReminderGroup>) = run.map { group -> group.contacts.map { it.contactId } }

    @Test fun refreshArmsTheNextFiringAndClearsItWithoutRulesOrAccount() = runTest(dispatcher) {
        store.rules.value = listOf(onTheDay())
        coordinator.refresh()
        assertEquals(epoch("2026-11-29T09:00:00Z"), scheduler.scheduledAt)

        store.rules.value = emptyList()
        coordinator.refresh()
        assertNull(scheduler.scheduledAt)
        assertEquals(1, scheduler.cancelled)

        store.rules.value = listOf(onTheDay())
        environment.ready = false
        coordinator.refresh()
        assertEquals(2, scheduler.cancelled)
    }

    @Test fun aFiringShowsOneNotificationPerBirthdayDateAndIsNotRepeated() = runTest(dispatcher) {
        environment.contacts = listOf(contact("today-a", 0), contact("today-b", 0), contact("tomorrow", 1))
        store.rules.value = listOf(onTheDay())
        store.lastCheck = yesterdayEvening

        coordinator.deliver()

        assertEquals(listOf(listOf("today-a", "today-b")), announcedIds(publisher.lastRun()))
        assertEquals(setOf(onTheDay().deliveryKey(today)), store.delivered)
        assertEquals(now, store.lastCheck)
        assertNull(store.failure.value)
        assertEquals(epoch("2026-11-29T09:00:00Z"), scheduler.scheduledAt)

        publisher.runs.clear()
        coordinator.deliver()
        assertTrue(publisher.runs.isEmpty())
    }

    @Test fun aMissedFiringIsCaughtUpOnlyWhileTheBirthdayHasNotPassed() = runTest(dispatcher) {
        environment.contacts = listOf(contact("today", 0), contact("three-days-ago", -3))
        store.rules.value = listOf(onTheDay())

        // The device was off for three days: only the birthday that has not passed is announced.
        store.lastCheck = epoch("2026-11-25T09:00:00Z")
        coordinator.deliver()
        assertEquals(listOf(listOf("today")), announcedIds(publisher.lastRun()))
    }

    @Test fun severalRulesOnOneDayProduceOneNotificationPerDate() = runTest(dispatcher) {
        environment.contacts = listOf(contact("today", 0), contact("in-two-days", 2))
        val twoDaysBefore = BirthdayReminderRule(2, 9, 0)
        store.rules.value = listOf(onTheDay(), twoDaysBefore)
        store.lastCheck = yesterdayEvening

        coordinator.deliver()

        assertEquals(listOf(today, today.plusDays(2)), publisher.lastRun().map { it.targetDate })
        assertEquals(setOf(onTheDay().deliveryKey(today), twoDaysBefore.deliveryKey(today.plusDays(2))), store.delivered)
    }

    @Test fun withoutAReadyAccountNothingIsShownRecordedOrArmed() = runTest(dispatcher) {
        store.rules.value = listOf(onTheDay())
        store.lastCheck = yesterdayEvening
        environment.ready = false

        coordinator.deliver()

        assertTrue(publisher.runs.isEmpty())
        assertEquals(yesterdayEvening, store.lastCheck)
        assertEquals(0, store.runs)
        assertNull(scheduler.scheduledAt)
    }

    @Test fun aBlockedOrFailedRunKeepsTheWindowOpenAndRecordsTheFailure() = runTest(dispatcher) {
        environment.contacts = listOf(contact("today", 0))
        store.rules.value = listOf(onTheDay())
        store.lastCheck = yesterdayEvening

        publisher.outcome = BirthdayReminderOutcome.NOTIFICATIONS_DISABLED
        coordinator.deliver()
        assertEquals(BirthdayReminderFailure.NOTIFICATIONS_DISABLED, store.failure.value)
        assertTrue(store.delivered.isEmpty())
        assertEquals(yesterdayEvening, store.lastCheck)

        publisher.outcome = BirthdayReminderOutcome.PUBLICATION_FAILED
        coordinator.deliver()
        assertEquals(BirthdayReminderFailure.PUBLICATION_FAILED, store.failure.value)
        assertEquals(yesterdayEvening, store.lastCheck)

        // The next run shows the reminder that is still due.
        publisher.outcome = BirthdayReminderOutcome.SHOWN
        coordinator.deliver()
        assertEquals(listOf(listOf("today")), announcedIds(publisher.lastRun()))
        assertNull(store.failure.value)
        assertEquals(now, store.lastCheck)
    }

    @Test fun aFailingContactReadIsReportedAndRetriedByTheNextRun() = runTest(dispatcher) {
        environment.contacts = listOf(contact("today", 0))
        environment.failure = IllegalStateException("Synthetic read failure")
        store.rules.value = listOf(onTheDay())
        store.lastCheck = yesterdayEvening

        coordinator.deliver()
        assertEquals(BirthdayReminderFailure.PUBLICATION_FAILED, store.failure.value)
        assertEquals(yesterdayEvening, store.lastCheck)

        environment.failure = null
        coordinator.deliver()
        assertEquals(listOf(listOf("today")), announcedIds(publisher.lastRun()))
        assertNull(store.failure.value)
    }

    @Test fun aDueDateWithoutABirthdayClosesTheWindowWithoutANotification() = runTest(dispatcher) {
        environment.contacts = listOf(contact("today", 0))
        store.rules.value = listOf(BirthdayReminderRule(5, 9, 0))
        store.lastCheck = yesterdayEvening

        coordinator.deliver()

        assertTrue(publisher.runs.isEmpty())
        assertEquals(now, store.lastCheck)
    }

    @Test fun cancelClearsTheAlarmAndRestartsTheWindowButKeepsTheRules() = runTest(dispatcher) {
        store.rules.value = listOf(onTheDay())
        store.delivered = setOf(onTheDay().deliveryKey(today))
        store.failure.value = BirthdayReminderFailure.PUBLICATION_FAILED

        coordinator.cancel()

        assertEquals(1, scheduler.cancelled)
        assertTrue(store.delivered.isEmpty())
        assertNull(store.failure.value)
        assertEquals(now, store.lastCheck)
        assertEquals(listOf(onTheDay()), store.rules.value)
    }

    @Test fun nothingIsDueBeforeTheFirstRunAfterTheRulesChanged() = runTest(dispatcher) {
        environment.contacts = listOf(contact("today", 0))
        store.setRules(listOf(onTheDay()), now)

        coordinator.deliver()

        assertTrue(publisher.runs.isEmpty())
    }

    private class FakeStore : BirthdayReminderStore {
        override val rules = MutableStateFlow<List<BirthdayReminderRule>>(emptyList())
        override val failure = MutableStateFlow<BirthdayReminderFailure?>(null)
        var lastCheck: Long? = null
        var delivered: Set<String> = emptySet()
        var runs = 0

        override fun setRules(rules: List<BirthdayReminderRule>, nowEpochMillis: Long) {
            this.rules.value = rules
            delivered = emptySet()
            lastCheck = nowEpochMillis
            failure.value = null
        }

        override fun deliveredKeys() = delivered

        override fun lastCheckEpochMillis() = lastCheck

        override fun recordRun(nowEpochMillis: Long, delivered: Collection<String>, minTargetEpochDay: Long) {
            runs++
            lastCheck = nowEpochMillis
            this.delivered = (this.delivered + delivered)
                .filter { key -> LocalDate.parse(key.substringAfterLast('|')).toEpochDay() >= minTargetEpochDay }.toSet()
        }

        override fun recordFailure(failure: BirthdayReminderFailure?) {
            this.failure.value = failure
        }

        override fun resetDelivery(nowEpochMillis: Long) {
            delivered = emptySet()
            lastCheck = nowEpochMillis
            failure.value = null
        }
    }

    private class FakeScheduler : BirthdayReminderAlarmScheduler {
        var scheduledAt: Long? = null
        var cancelled = 0
        override fun schedule(atEpochMillis: Long) { scheduledAt = atEpochMillis }
        override fun cancel() { cancelled++; scheduledAt = null }
    }

    /** Records only the runs that were shown, one entry per publication. */
    private class FakePublisher(var outcome: BirthdayReminderOutcome = BirthdayReminderOutcome.SHOWN) : BirthdayReminderPublisher {
        val runs = mutableListOf<List<BirthdayReminderGroup>>()
        override suspend fun publish(groups: List<BirthdayReminderGroup>): BirthdayReminderOutcome {
            if (outcome == BirthdayReminderOutcome.SHOWN) runs += groups
            return outcome
        }

        fun lastRun(): List<BirthdayReminderGroup> = runs.last()
    }

    private class FakeEnvironment : BirthdayReminderEnvironment {
        var ready = true
        var contacts: List<CanonicalContact> = emptyList()
        var failure: Exception? = null
        override suspend fun isAccountReady() = ready
        override suspend fun contacts(): List<CanonicalContact> = failure?.let { throw it } ?: contacts
    }
}
