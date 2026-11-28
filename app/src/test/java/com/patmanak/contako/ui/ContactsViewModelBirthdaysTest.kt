package com.patmanak.contako.ui

import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.model.ContactGroup
import com.patmanak.contako.domain.model.ContactValue
import com.patmanak.contako.domain.model.ContactValueKind
import com.patmanak.contako.domain.repository.ContactEditBaseline
import com.patmanak.contako.domain.repository.ContactGroupAssignment
import com.patmanak.contako.domain.repository.ContactRepository
import com.patmanak.contako.domain.repository.SaveResult
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The overview derives from the unfiltered directory, the injected clock and the injected zone only.
 *
 * These tests settle with `runCurrent()` rather than `advanceUntilIdle()`: an observed overview re-reads
 * the reference day once a minute forever, so a clock that runs until idle would never return.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ContactsViewModelBirthdaysTest {
    private val main = StandardTestDispatcher()
    /** 2026-01-02 09:30 UTC, a fixed day that does not depend on the device running the test. */
    private val now = Instant.parse("2026-01-02T09:30:00Z").toEpochMilli()

    @Before fun setup() { Dispatchers.setMain(main) }
    @After fun cleanup() { Dispatchers.resetMain() }

    @Test fun upcomingBirthdaysIgnoreSearchAndFollowTheInjectedDay() = runTest(main) {
        var clock = now
        val model = model(ReadOnlyRepository(listOf(
            contact("later", "Example Later", "2000-02-01"),
            contact("today", "Example Today", "2000-01-02"),
            contact("tomorrow", "Example Tomorrow", "--01-03"),
            contact("text", "Example Text", "Early spring"),
            contact("none", "Example None", null),
        ))) { clock }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.upcomingBirthdays.collect {} }

        runCurrent()
        assertEquals(listOf("today", "tomorrow", "later"), model.upcomingBirthdays.value.map { it.contactId })
        assertEquals(listOf(0, 1, 30), model.upcomingBirthdays.value.map { it.daysUntil })
        assertEquals(listOf(26, null, 26), model.upcomingBirthdays.value.map { it.age })

        // An active search narrows the directory but never the birthday overview.
        model.updateQuery("later")
        runCurrent()
        assertEquals(listOf("later"), model.uiState.value.directoryContacts.map { it.id })
        assertEquals(listOf("today", "tomorrow", "later"), model.upcomingBirthdays.value.map { it.contactId })

        clock += Duration.ofDays(1).toMillis()
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(listOf("tomorrow", "later", "today"), model.upcomingBirthdays.value.map { it.contactId })
        assertEquals(listOf(0, 29, 364), model.upcomingBirthdays.value.map { it.daysUntil })
    }

    @Test fun theOverviewReadsTheDayOnlyWhileObserved() = runTest(main) {
        var reads = 0
        val model = model(ReadOnlyRepository(listOf(contact("one", "Example One", "2000-01-02")))) { reads++; now }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        runCurrent()
        assertTrue(model.upcomingBirthdays.value.isEmpty())
        val settled = reads
        advanceTimeBy(3 * 60_000)
        runCurrent()
        assertEquals("No overview tick while the page is closed", settled, reads)

        val subscription = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.upcomingBirthdays.collect {} }
        runCurrent()
        assertEquals(listOf("one"), model.upcomingBirthdays.value.map { it.contactId })
        val observed = reads
        advanceTimeBy(3 * 60_000)
        runCurrent()
        assertTrue("One tick per minute while the page is open", reads - observed >= 3)

        subscription.cancel()
        runCurrent()
        val closed = reads
        advanceTimeBy(3 * 60_000)
        runCurrent()
        assertEquals("The tick stops with the subscription", closed, reads)
    }

    @Test fun aFailedDirectoryReadLeavesTheOverviewEmptyInsteadOfGuessing() = runTest(main) {
        val repository = ReadOnlyRepository(listOf(contact("one", "Example One", "2000-01-02")))
        repository.fail = true
        val model = model(repository) { now }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.upcomingBirthdays.collect {} }

        runCurrent()
        assertTrue(model.uiState.value.directoryReadFailed)
        assertTrue(model.upcomingBirthdays.value.isEmpty())
    }

    @Test fun openingABirthdayLeavesTheOverviewForTheDirectoryDetail() = runTest(main) {
        val model = model(ReadOnlyRepository(listOf(contact("one", "Example One", "2000-01-02")))) { now }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        model.openSecondary(SecondaryDestination.BIRTHDAYS)
        runCurrent()
        assertEquals(SecondaryDestination.BIRTHDAYS, model.uiState.value.navigation.secondary)

        model.openUpcomingBirthday("one")
        runCurrent()

        assertEquals(RootDestination.CONTACTS, model.uiState.value.navigation.destination)
        assertNull(model.uiState.value.navigation.secondary)
        assertEquals("one", model.uiState.value.navigation.current.selectedId)
    }

    private fun model(repository: ContactRepository, clock: () -> Long) = ContactsViewModel(
        repository,
        // The ViewModel keeps only contacts of its own account partition.
        accountId = ACCOUNT,
        directoryClock = clock,
        birthdayZone = ZoneOffset.UTC,
        directoryDispatcher = main,
        searchDispatcher = main,
    )

    private class ReadOnlyRepository(initial: List<CanonicalContact>) : ContactRepository {
        var fail = false
        val contacts = MutableStateFlow(initial)
        override fun observeContacts(accountId: String) = if (fail) flow<Nothing> { throw IllegalStateException("Synthetic read failure") } else contacts
        override fun observeGroups(accountId: String) = flowOf(emptyList<ContactGroup>())
        override fun observePendingMutationCount(accountId: String) = flowOf(0)
        override suspend fun getContact(accountId: String, contactId: String): CanonicalContact? = error("Unexpected contact read")
        override suspend fun saveContact(contact: CanonicalContact): SaveResult<CanonicalContact> = error("Unexpected write")
        override suspend fun saveContactWithGroupAssignments(contact: CanonicalContact,
            assignments: Set<ContactGroupAssignment>, managedGroupIds: Set<String>, baseline: ContactEditBaseline?): SaveResult<CanonicalContact> =
            error("Unexpected write")
        override suspend fun deleteContact(accountId: String, contactId: String): Unit = error("Unexpected delete")
        override suspend fun saveGroup(group: ContactGroup): SaveResult<ContactGroup> = error("Unexpected write")
        override suspend fun deleteGroup(accountId: String, groupId: String): Unit = error("Unexpected delete")
    }

    private fun contact(id: String, name: String, birthday: String?) = CanonicalContact(
        accountId = ACCOUNT,
        id = id,
        displayName = name,
        values = listOfNotNull(birthday?.let { ContactValue("$id-birthday", ContactValueKind.BIRTHDAY, it, order = 0) }),
    )

    companion object { private const val ACCOUNT = "birthday-overview-owner" }
}
