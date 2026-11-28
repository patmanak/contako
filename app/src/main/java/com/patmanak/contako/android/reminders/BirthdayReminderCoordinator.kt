package com.patmanak.contako.android.reminders

import com.patmanak.contako.domain.policy.BirthdayReminderPolicy
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Arms the alarm for the next rule and shows due reminders. All timing comes from the injected
 * clock and zone; nothing here decides what the device clock is.
 *
 * Public because the application class exposes it to the receiver; every constructor type is an
 * interface with production and test implementations.
 */
class BirthdayReminderCoordinator(
    private val store: BirthdayReminderStore,
    private val scheduler: BirthdayReminderAlarmScheduler,
    private val publisher: BirthdayReminderPublisher,
    private val environment: BirthdayReminderEnvironment,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    private val mutex = Mutex()

    /** Arms the alarm for the next firing, or clears it when there is no rule or no ready account. */
    suspend fun refresh() = mutex.withLock { refreshLocked() }

    /**
     * One delivery run: shows what is due since the previous run, records it and re-arms the alarm.
     * A run that could not show anything leaves the window open, so the next run retries.
     */
    suspend fun deliver() = mutex.withLock {
        val nowEpochMillis = clock()
        val now = local(nowEpochMillis)
        val since = store.lastCheckEpochMillis()?.let(::local)
        var delivered: List<String> = emptyList()
        val outcome = try {
            if (!environment.isAccountReady()) {
                null
            } else {
                val due = BirthdayReminderPolicy.dueTriggers(store.rules.value, since, now, store.deliveredKeys())
                val groups = if (due.isEmpty()) {
                    emptyList()
                } else {
                    BirthdayReminderPolicy.groups(due, environment.contacts(), now.toLocalDate())
                }
                delivered = groups.flatMap { it.deliveryKeys }
                if (groups.isEmpty()) BirthdayReminderOutcome.SHOWN else publisher.publish(groups)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            BirthdayReminderOutcome.PUBLICATION_FAILED
        }
        if (outcome != null) {
            // Only a run with nothing left to show closes the window. The settings page shows the failure.
            if (outcome == BirthdayReminderOutcome.SHOWN) {
                store.recordRun(nowEpochMillis, delivered, now.toLocalDate().toEpochDay())
            }
            store.recordFailure(outcome.failure())
        }
        refreshLocked()
    }

    /** Ends reminders for the signed-out account: alarm off and a fresh window; the rules themselves stay. */
    fun cancel() {
        scheduler.cancel()
        store.resetDelivery(clock())
    }

    private suspend fun refreshLocked() {
        val next = if (environment.isAccountReady()) {
            BirthdayReminderPolicy.nextTrigger(store.rules.value, local(clock()))
        } else {
            null
        }
        if (next == null) scheduler.cancel() else scheduler.schedule(next.at.atZone(zone()).toInstant().toEpochMilli())
    }

    private fun local(epochMillis: Long): LocalDateTime =
        LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), zone())

    private fun BirthdayReminderOutcome.failure(): BirthdayReminderFailure? = when (this) {
        BirthdayReminderOutcome.SHOWN -> null
        BirthdayReminderOutcome.NOTIFICATIONS_DISABLED -> BirthdayReminderFailure.NOTIFICATIONS_DISABLED
        BirthdayReminderOutcome.PUBLICATION_FAILED -> BirthdayReminderFailure.PUBLICATION_FAILED
    }
}
