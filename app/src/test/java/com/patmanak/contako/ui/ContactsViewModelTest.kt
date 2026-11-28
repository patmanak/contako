package com.patmanak.contako.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import com.patmanak.contako.android.account.AccountLifecycleAdmission
import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.model.ContactGroup
import com.patmanak.contako.domain.model.ContactValue
import com.patmanak.contako.domain.model.ContactValueKind
import com.patmanak.contako.domain.model.GroupMembership
import com.patmanak.contako.domain.model.EmailGroupAssignmentAvailability
import com.patmanak.contako.domain.policy.CanonicalPrimaryValuePolicy
import com.patmanak.contako.domain.policy.OrganizationPolicy
import com.patmanak.contako.data.android.mapping.AndroidComponent
import com.patmanak.contako.data.android.mapping.AndroidRowKind
import com.patmanak.contako.data.android.mapping.CanonicalAndroidContactMapper
import com.patmanak.contako.data.proton.ProtonContactVCardCodec
import com.patmanak.contako.data.proton.ProtonPlainContactCard
import me.proton.core.contact.domain.entity.Contact
import me.proton.core.contact.domain.entity.ContactId
import me.proton.core.contact.domain.entity.ContactCardType
import me.proton.core.domain.entity.UserId
import com.patmanak.contako.domain.policy.DirectoryFilter
import com.patmanak.contako.domain.repository.ContactDirectorySnapshot
import com.patmanak.contako.domain.repository.ContactGroupAssignment
import com.patmanak.contako.domain.repository.ContactRepository
import com.patmanak.contako.domain.repository.SaveResult
import com.patmanak.contako.domain.sync.SyncAndroidContactIssue
import com.patmanak.contako.domain.sync.SyncAndroidContactIssueKind
import com.patmanak.contako.domain.sync.ContactConflictChoice
import com.patmanak.contako.domain.sync.ContactConflictDetail
import com.patmanak.contako.domain.sync.ContactConflictSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ContactsViewModelTest {
    @Test fun shortcutWaitsForDiscardAndKeepEditingCancelsTheNavigation() = runTest(dispatcher) {
        val first = contact("original", "Original", "email", "one@example.test")
        val favorite = contact("favorite", "Star", "email", "two@example.test").copy(isFavorite = true)
        val model = ContactsViewModel(FakeRepository(listOf(first, favorite)), directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        runCurrent()
        model.selectContact(first)
        model.editContact(first)
        runCurrent()
        model.updateContactEditor(requireNotNull(model.uiState.value.contactEditor).copy(displayName = "Unsaved"))
        model.openFavoriteShortcut(favorite.id)
        runCurrent()
        assertTrue(model.uiState.value.showUnsavedConfirmation)
        model.keepEditing()
        runCurrent()
        assertEquals("Unsaved", model.uiState.value.contactEditor?.displayName)
        assertEquals(first.id, model.uiState.value.navigation.current.selectedId)
        model.openFavoriteShortcut(favorite.id)
        model.discardEditor()
        runCurrent()
        assertNull(model.uiState.value.contactEditor)
        assertEquals(favorite.id, model.uiState.value.navigation.current.selectedId)
    }

    @Test fun favoriteCanBeRemovedThroughAnExistingContactEditorWithoutLosingOtherValues() = runTest(dispatcher) {
        val original = contact("favorite", "Fixture", "email", "fixture@example.test").copy(isFavorite = true)
        val repository = FakeRepository(listOf(original))
        val model = ContactsViewModel(repository, FakeSyncRecoveryDataSource(), directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        runCurrent()
        model.editContact(original)
        runCurrent()
        val draft = requireNotNull(model.uiState.value.contactEditor)
        assertTrue(draft.isFavorite)
        model.updateContactEditor(draft.copy(isFavorite = false))
        model.saveContact()
        runCurrent()
        val saved = requireNotNull(repository.savedContact)
        assertFalse(saved.isFavorite)
        assertEquals(original.valuesOf(ContactValueKind.EMAIL).map { it.value }, saved.valuesOf(ContactValueKind.EMAIL).map { it.value })
    }

    @Test fun compatibilityHelpAndBackPreserveDraftValidationAndPendingIntentWithoutSaving() = runTest(dispatcher) {
        val original = contact("help", "Synthetic", "email", "fixture@example.test").copy(revision = 7, pendingMutationRevision = 7,
            values = listOf(ContactValue("date", ContactValueKind.BIRTHDAY, "2000-01-02", order = 0)))
        val repository = FakeRepository(listOf(original))
        val recovery = FakeSyncRecoveryDataSource()
        var committed = 0
        val model = ContactsViewModel(repository, recovery, onMutationCommitted = { committed++ }, directoryDispatcher = dispatcher)
        val subscription = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        runCurrent()
        model.editContact(original)
        runCurrent()
        model.updateContactValue("date", "not a valid date")
        runCurrent()
        model.saveContact()
        runCurrent()
        val invalidDraft = requireNotNull(model.uiState.value.contactEditor)
        assertEquals("not a valid date", invalidDraft.values.single().value)
        assertEquals(UiMessage.INVALID_DATE, invalidDraft.fieldErrors["date"])
        model.openFieldCompatibility(ContactValueKind.BIRTHDAY, "date")
        runCurrent()
        assertEquals(FieldCompatibilityTarget(ContactValueKind.BIRTHDAY, "date"), model.fieldCompatibility.value)
        assertEquals(invalidDraft, model.uiState.value.contactEditor)
        assertTrue(model.handleBack())
        runCurrent()
        assertNull(model.fieldCompatibility.value)
        assertEquals(invalidDraft, model.uiState.value.contactEditor)
        assertFalse(model.uiState.value.showUnsavedConfirmation)
        assertNull(repository.savedContact)
        assertEquals(listOf(original), repository.contacts.value)
        assertEquals(7L, repository.contacts.value.single().pendingMutationRevision)
        assertTrue(recovery.syncRequestedAccounts.isEmpty())
        assertEquals(0, committed)
        subscription.cancel()
    }

    @Test fun compatibilityCapabilityUpdatesPreserveTheOpenDraftWithoutSchedulingWork() = runTest(dispatcher) {
        val original = contact("help", "Synthetic", "email", "fixture@example.test")
        val repository = FakeRepository(listOf(original))
        val recovery = FakeSyncRecoveryDataSource()
        val availability = MutableStateFlow(EmailGroupAssignmentAvailability.UNKNOWN)
        val model = ContactsViewModel(repository, recovery, groupAssignmentAvailability = availability, directoryDispatcher = dispatcher)
        val ui = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        val capability = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.groupAssignmentAvailability.collect {} }
        runCurrent()
        model.editContact(original)
        runCurrent()
        model.updateContactEditor(requireNotNull(model.uiState.value.contactEditor).copy(firstName = "Unsaved synthetic name"))
        runCurrent()
        val draft = requireNotNull(model.uiState.value.contactEditor)
        model.openFieldCompatibility(ContactValueKind.EMAIL, "email", groups = true)
        runCurrent()
        assertEquals(EmailGroupAssignmentAvailability.UNKNOWN, model.groupAssignmentAvailability.value)
        availability.value = EmailGroupAssignmentAvailability.DENIED
        runCurrent()
        assertEquals(EmailGroupAssignmentAvailability.DENIED, model.groupAssignmentAvailability.value)
        assertEquals(draft, model.uiState.value.contactEditor)
        assertEquals(FieldCompatibilityTarget(ContactValueKind.EMAIL, "email", groups = true), model.fieldCompatibility.value)
        assertTrue(recovery.syncRequestedAccounts.isEmpty())
        assertNull(repository.savedContact)
        assertEquals(0, repository.groupSaveCount)
        model.dismissFieldCompatibility()
        ui.cancel(); capability.cancel()
    }

    @Test fun losingTheOwnerClosesCompatibilityAndRejectsLateCapabilityAndHelpRequests() = runTest(dispatcher) {
        val original = contact("help", "Synthetic", "email", "fixture@example.test")
        val repository = FakeRepository(listOf(original))
        val availability = MutableStateFlow(EmailGroupAssignmentAvailability.AVAILABLE)
        val gate = AccountLifecycleAdmission()
        val model = ContactsViewModel(repository, mutationAdmission = gate, groupAssignmentAvailability = availability, directoryDispatcher = dispatcher)
        val ui = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        val capability = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.groupAssignmentAvailability.collect {} }
        runCurrent()
        model.editContact(original)
        runCurrent()
        model.openFieldCompatibility(ContactValueKind.EMAIL, "email", groups = true)
        runCurrent()
        assertEquals(EmailGroupAssignmentAvailability.AVAILABLE, model.groupAssignmentAvailability.value)
        gate.cleanup {}
        runCurrent()
        availability.value = EmailGroupAssignmentAvailability.DENIED
        model.openFieldCompatibility(ContactValueKind.URL)
        runCurrent()
        assertNull(model.fieldCompatibility.value)
        assertNull(model.uiState.value.contactEditor)
        assertEquals(EmailGroupAssignmentAvailability.UNKNOWN, model.groupAssignmentAvailability.value)
        assertNull(repository.savedContact)
        assertEquals(0, repository.deleteCount)
        ui.cancel(); capability.cancel()
    }

    @Test fun conflictInspectionReloadsTheWholeDetailForNewSnapshotGroupAndLocalRevision() = runTest(dispatcher) {
        val local = contact("compared", "Synthetic", "email", "fixture@example.test").copy(revision = 7)
        val repository = FakeRepository(listOf(local))
        val recovery = ConflictDetails(conflictDetail(local))
        val model = ContactsViewModel(repository, recovery, directoryDispatcher = dispatcher)
        model.openConflict(local.id)
        runCurrent()
        val before = recovery.loads
        val newer = requireNotNull(recovery.current).copy(summary = requireNotNull(recovery.current).summary.copy(
            generation = "new-generation", remoteVersion = "new-version"), proton = local.copy(firstName = "Remote changed"))
        recovery.current = newer
        recovery.rows.value = listOf(newer.summary)
        runCurrent()
        assertEquals(newer, model.conflictPanel.value.detail)
        assertTrue(recovery.loads > before)
        val group = ContactGroup(LOCAL_ACCOUNT_ID, "group", "Synthetic current group")
        recovery.current = newer.copy(groups = listOf(group))
        repository.groups.value = listOf(group)
        runCurrent()
        assertEquals(listOf(group), model.conflictPanel.value.detail?.groups)
        recovery.current = requireNotNull(recovery.current).copy(isCurrent = false, localPreview = null, protonPreview = null)
        repository.contacts.value = listOf(local.copy(revision = 8))
        runCurrent()
        assertTrue(model.conflictPanel.value.failed)
        model.chooseConflict(ContactConflictChoice.LOCAL)
        runCurrent()
        assertEquals(0, recovery.choices)
        assertNull(repository.savedContact)
        assertEquals(0, repository.deleteCount)
        model.dismissConflict()
    }

    @Test fun suspendedConflictChoiceCannotBeSubmittedTwiceAndDisappearanceIsNotConfirmation() = runTest(dispatcher) {
        val local = contact("compared", "Synthetic", "email", "fixture@example.test").copy(revision = 7)
        val repository = FakeRepository(listOf(local))
        val recovery = ConflictDetails(conflictDetail(local))
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        recovery.beforeChoice = { entered.complete(Unit); resume.await() }
        val model = ContactsViewModel(repository, recovery, directoryDispatcher = dispatcher)
        model.openConflict(local.id)
        runCurrent()
        model.chooseConflict(ContactConflictChoice.LOCAL)
        entered.await()
        repository.groups.value = listOf(ContactGroup(LOCAL_ACCOUNT_ID, "other-group", "Unrelated synthetic group"))
        runCurrent()
        assertTrue(model.conflictPanel.value.busy)
        model.chooseConflict(ContactConflictChoice.PROTON)
        runCurrent()
        assertEquals(1, recovery.choices)
        resume.complete(Unit)
        runCurrent()
        assertEquals(ContactConflictChoice.LOCAL, model.conflictPanel.value.detail?.summary?.choice)
        assertEquals(local.id, model.conflictPanel.value.contactId)
        model.chooseConflict(ContactConflictChoice.PROTON)
        runCurrent()
        assertEquals(1, recovery.choices)
        recovery.current = null
        recovery.rows.value = emptyList()
        runCurrent()
        assertNull(model.conflictPanel.value.detail)
        assertTrue(model.conflictPanel.value.unavailable)
        assertFalse(model.conflictPanel.value.failed)
        assertNull(repository.savedContact)
        assertEquals(0, repository.deleteCount)
        model.dismissConflict()
    }

    @Test fun conflictSnapshotOfAnotherOwnerIsNeverPublishedOrChosen() = runTest(dispatcher) {
        val local = contact("compared", "Synthetic", "email", "fixture@example.test")
        val recovery = ConflictDetails(conflictDetail(local).let {
            it.copy(proton = it.proton.copy(accountId = "another-synthetic-owner"))
        })
        val repository = FakeRepository(listOf(local))
        val model = ContactsViewModel(repository, recovery, directoryDispatcher = dispatcher)
        model.openConflict(local.id)
        runCurrent()
        assertNull(model.conflictPanel.value.detail)
        model.chooseConflict(ContactConflictChoice.PROTON)
        runCurrent()
        assertEquals(0, recovery.choices)
        model.dismissConflict()
    }

    @Test fun directoryFiltersApplyOnceKeepSearchAndNeverHideSyncWork() = runTest(dispatcher) {
        val a = contact("a", "Ana", "email", "a@example.invalid").copy(values = listOf(
            ContactValue("org", ContactValueKind.ORGANIZATION, "École", order = 0),
            ContactValue("blank", ContactValueKind.PHONE, "  ", order = 0),
        ))
        val b = contact("b", "Bob", "email", "b@example.invalid").copy(values = listOf(
            ContactValue("org", ContactValueKind.ORGANIZATION, "ECOLE", order = 0),
            ContactValue("invalid", ContactValueKind.PHONE, "invalid-but-present", order = 0),
        ), actionRequiredReasons = setOf("INVALID_EMAIL"), pendingMutationRevision = 2)
        val repository = FakeRepository(listOf(a, b))
        val recovery = FakeSyncRecoveryDataSource()
        val model = ContactsViewModel(repository, recovery, directoryDispatcher = dispatcher)
        val subscription = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        runCurrent()
        model.updateQuery("Ana")
        model.openDirectoryFilters()
        model.updateDirectoryFilterDraft(DirectoryFilter(withoutPhone = true, recentDays = 30))
        runCurrent()
        assertFalse(model.uiState.value.directoryFilter.isActive)
        assertTrue(model.handleBack())
        model.openDirectoryFilters()
        runCurrent()
        assertFalse(model.uiState.value.directoryFilterDraft.isActive)
        model.updateDirectoryFilterDraft(DirectoryFilter(withoutPhone = true, recentDays = 30))
        model.applyDirectoryFilters()
        runCurrent()
        assertEquals(listOf("a"), model.uiState.value.directoryContacts.map { it.id })
        assertEquals(30, model.uiState.value.directoryFilter.recentDays)
        model.selectDestination(RootDestination.SYNC)
        runCurrent()
        assertEquals(listOf("b"), model.uiState.value.actionContacts.map { it.id })
        assertEquals(listOf("b"), model.uiState.value.pendingContacts.map { it.id })
        model.selectDestination(RootDestination.CONTACTS)
        model.clearDirectoryFilters()
        runCurrent()
        assertEquals("Ana", model.uiState.value.query)
        assertFalse(model.uiState.value.directoryFilter.isActive)
        assertNull(repository.savedContact)
        assertEquals(0, repository.deleteCount)
        assertTrue(recovery.syncRequestedAccounts.isEmpty())
        subscription.cancel()
    }

    @Test fun aliasFilterIsReadOnlyAndKeepsAllSyncIssuesAndSearchState() = runTest(dispatcher) {
        val alias = contact("alias", "synthetic@dralias.com", "email", "synthetic@dralias.com").copy(
            firstName = "Generated", lastName = "Alias", displayName = "Generated alias",
            pendingMutationRevision = 2, actionRequiredReasons = setOf("NETWORK_ERROR"))
        val named = contact("named", "Useful name", "email", "other@passmail.net").let {
            it.copy(values = it.values + ContactValue("alias-note", ContactValueKind.NOTE, "Useful note", order = 0))
        }
        val ordinary = contact("ordinary", "Other name", "email", "person@example.test")
        val repository = FakeRepository(listOf(alias, named, ordinary))
        val recovery = FakeSyncRecoveryDataSource()
        val model = ContactsViewModel(repository, recovery, directoryDispatcher = dispatcher)
        val subscription = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        runCurrent()
        model.openDirectoryFilters()
        model.updateDirectoryFilterDraft(DirectoryFilter(hideAliasOnly = true))
        runCurrent()
        assertEquals(3, model.uiState.value.directoryContacts.size)
        model.dismissDirectoryFilters()
        model.openDirectoryFilters()
        runCurrent()
        assertFalse(model.uiState.value.directoryFilterDraft.hideAliasOnly)
        model.updateDirectoryFilterDraft(DirectoryFilter(hideAliasOnly = true))
        model.applyDirectoryFilters()
        runCurrent()
        assertEquals(setOf("named", "ordinary"), model.uiState.value.directoryContacts.map { it.id }.toSet())
        model.selectDestination(RootDestination.SYNC)
        runCurrent()
        assertEquals(listOf("alias"), model.uiState.value.actionContacts.map { it.id })
        assertEquals(listOf("alias"), model.uiState.value.pendingContacts.map { it.id })
        model.selectDestination(RootDestination.CONTACTS)
        model.updateQuery("synthetic@dralias.com")
        runCurrent()
        assertTrue(model.uiState.value.directoryContacts.isEmpty())
        model.clearDirectoryFilters()
        runCurrent()
        assertEquals("synthetic@dralias.com", model.uiState.value.query)
        assertEquals(listOf("alias"), model.uiState.value.directoryContacts.map { it.id })
        assertNull(repository.savedContact)
        assertEquals(0, repository.deleteCount)
        assertTrue(recovery.syncRequestedAccounts.isEmpty())
        subscription.cancel()
    }

    @Test fun filteredOutContactKeepsItsDetailAndSecondaryEmailGroupSearch() = runTest(dispatcher) {
        val a = contact("a", "Ana", "secondary", "a@example.invalid")
        val group = ContactGroup(LOCAL_ACCOUNT_ID, "g", "Amis",
            memberships = listOf(GroupMembership("a", "secondary")))
        val repository = FakeRepository(listOf(a), listOf(group))
        val model = ContactsViewModel(repository, directoryDispatcher = dispatcher)
        val subscription = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        runCurrent()
        model.updateQuery("amis")
        model.setDirectoryFilter(DirectoryFilter(withoutPhone = true))
        model.selectContact(a)
        runCurrent()
        assertEquals(listOf("a"), model.uiState.value.directoryContacts.map { it.id })
        repository.contacts.value = listOf(a.copy(values = a.values + ContactValue("phone", ContactValueKind.PHONE, "+15550000", order = 0)))
        runCurrent()
        assertTrue(model.uiState.value.directoryContacts.isEmpty())
        assertEquals("a", model.uiState.value.selectedContact?.id)
        assertEquals("a", model.uiState.value.navigation.current.selectedId)
        model.handleBack()
        runCurrent()
        assertTrue(model.uiState.value.directoryContacts.isEmpty())
        assertEquals("amis", model.uiState.value.query)
        assertTrue(model.uiState.value.directoryFilter.withoutPhone)
        subscription.cancel()
    }

    @Test fun recentFilterUsesFreshSnapshotTimeAndDoesNotSurviveANewModel() = runTest(dispatcher) {
        var now = 1_000_000_000L
        val repository = FakeRepository(listOf(contact("a", "Ana", "email", "a@example.invalid")))
        val model = ContactsViewModel(repository, directoryClock = { now }, directoryDispatcher = dispatcher)
        val subscription = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        runCurrent()
        model.setDirectoryFilter(DirectoryFilter(recentChanges = true))
        runCurrent()
        assertTrue(model.uiState.value.directoryContacts.isEmpty())
        now += 5_000
        repository.changes.value = mapOf("a" to now)
        runCurrent()
        assertEquals(1, model.uiState.value.directoryContacts.size)
        now += 7L * 24 * 60 * 60 * 1_000 + 1
        advanceTimeBy(60_000)
        runCurrent()
        assertTrue(model.uiState.value.directoryContacts.isEmpty())
        model.openDirectoryFilters()
        model.updateDirectoryFilterDraft(DirectoryFilter(recentChanges = true, recentDays = 30))
        runCurrent()
        assertTrue(model.uiState.value.directoryContacts.isEmpty())
        model.applyDirectoryFilters()
        runCurrent()
        assertEquals(1, model.uiState.value.directoryContacts.size)
        model.openDirectoryFilters()
        model.updateDirectoryFilterDraft(DirectoryFilter(recentChanges = true, recentDays = 1))
        model.dismissDirectoryFilters()
        runCurrent()
        assertEquals(30, model.uiState.value.directoryFilter.recentDays)
        assertEquals(1, model.uiState.value.directoryContacts.size)
        model.clearDirectoryFilters()
        runCurrent()
        val next = ContactsViewModel(repository, directoryDispatcher = dispatcher)
        val other = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { next.uiState.collect {} }
        runCurrent()
        assertFalse(next.uiState.value.directoryFilter.isActive)
        subscription.cancel(); other.cancel()
    }

    @Test fun directoryReadFailureIsExplicitAndRetryOnlyReadsLocalState() = runTest(dispatcher) {
        val repository = FakeRepository(listOf(contact("a", "Ana", "email", "a@example.invalid")))
        var fail = true
        val boundary = object : ContactRepository by repository {
            override fun observeDirectory(accountId: String): Flow<ContactDirectorySnapshot> =
                if (fail) kotlinx.coroutines.flow.flow { error("synthetic-local-read-failure") }
                else repository.observeDirectory(accountId)
        }
        val model = ContactsViewModel(boundary, directoryDispatcher = dispatcher)
        val subscription = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        runCurrent()
        assertTrue(model.uiState.value.directoryReadFailed)
        assertFalse(model.uiState.value.directoryLoading)
        fail = false
        model.retryDirectoryRead()
        runCurrent()
        assertFalse(model.uiState.value.directoryReadFailed)
        assertEquals(1, model.uiState.value.directoryContacts.size)
        assertNull(repository.savedContact)
        subscription.cancel()
    }

    @Test fun cleanupDestroysAccountDraftsAndStoreBeforeAnotherOwnerUsesTheSamePartition() = runTest(dispatcher) {
        val original = contact("owner-a", "Owner A", "email", "fixture@example.test").let {
            it.copy(values = it.values + ContactValue("org", ContactValueKind.ORGANIZATION, "Owner A company", order = 0))
        }
        val repository = FakeRepository(listOf(original))
        val gate = AccountLifecycleAdmission()
        val stores = AccountContactsViewModelStore()
        val scopeA = stores.forGeneration(gate.access.value.generation)
        val model = ViewModelProvider(scopeA, ContactsViewModel.factory(repository,
            mutationAdmission = gate, navigationState = scopeA.navigationState, directoryDispatcher = dispatcher))[ContactsViewModel::class.java]
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        runCurrent()
        model.editContact(original)
        model.editGroup()
        model.requestContactDeletion(original)
        model.updateQuery("Owner A private query")
        model.selectContact(original)
        model.setDirectoryFilter(DirectoryFilter(withoutPhone = true, recentDays = 30))
        model.openDirectoryFilters()
        runCurrent()
        val oldDraft = requireNotNull(model.uiState.value.contactEditor)
        // The Activity-retained owner keeps the exact same model and navigation on rotation.
        assertTrue(scopeA === stores.forGeneration(gate.access.value.generation))
        assertEquals("Owner A private query", scopeA.navigationState.get<String>("navigation.CONTACTS.query"))
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val cleanup = async { gate.cleanup { entered.complete(Unit); resume.await(); repository.contacts.value = emptyList() } }
        entered.await()
        runCurrent()
        assertNull(model.uiState.value.contactEditor)
        assertNull(model.uiState.value.groupEditor)
        assertNull(model.uiState.value.pendingContactDeletion)
        assertFalse(model.uiState.value.directoryFilter.isActive)
        assertFalse(model.uiState.value.directoryFilterDraft.isActive)
        assertFalse(model.uiState.value.showDirectoryFilters)
        assertEquals(NavigationState(), model.uiState.value.navigation)
        model.editContact(original)
        model.updateContactEditor(oldDraft)
        model.editGroup()
        model.requestContactDeletion(original)
        runCurrent()
        assertNull(model.uiState.value.contactEditor)
        assertNull(model.uiState.value.groupEditor)
        assertNull(model.uiState.value.pendingContactDeletion)
        resume.complete(Unit)
        cleanup.await()
        val scopeB = stores.forGeneration(gate.access.value.generation)
        assertFalse(scopeA === scopeB)
        val next = ViewModelProvider(scopeB, ContactsViewModel.factory(repository,
            mutationAdmission = gate, navigationState = scopeB.navigationState, directoryDispatcher = dispatcher))[ContactsViewModel::class.java]
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { next.uiState.collect {} }
        runCurrent()
        assertTrue(next.uiState.value.contacts.isEmpty())
        assertNull(next.uiState.value.contactEditor)
        assertEquals(NavigationState(), next.uiState.value.navigation)
        model.updateContactEditor(oldDraft)
        model.saveContact()
        runCurrent()
        assertNull(repository.savedContact)
        next.editContact()
        runCurrent()
        next.updateContactEditor(requireNotNull(next.uiState.value.contactEditor).copy(displayName = "Owner B"))
        next.saveContact()
        runCurrent()
        assertEquals("Owner B", repository.savedContact?.displayName)
        scopeB.viewModelStore.clear()
    }

    @Test fun admittedSuspendedSaveCompletesBeforePurgeAndCannotRestoreOldEditorOrWakeNextOwner() = runTest(dispatcher) {
        val repository = FakeRepository(emptyList())
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        repository.contactSave = { entered.complete(Unit); resume.await(); SaveResult.Saved(it) }
        val gate = AccountLifecycleAdmission()
        var wakeUps = 0
        val model = ContactsViewModel(repository, mutationAdmission = gate, onMutationCommitted = { wakeUps++ }, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        model.editContact()
        runCurrent()
        model.updateContactEditor(requireNotNull(model.uiState.value.contactEditor).copy(displayName = "Draft A"))
        model.saveContact()
        entered.await()
        var purged = false
        val cleanup = async { gate.cleanup { repository.savedContact = null; purged = true } }
        runCurrent()
        assertFalse(purged)
        assertNull(model.uiState.value.contactEditor)
        resume.complete(Unit)
        cleanup.await()
        runCurrent()
        assertTrue(purged)
        assertNull(repository.savedContact)
        assertNull(model.uiState.value.contactEditor)
        assertNull(model.uiState.value.navigation.current.selectedId)
        assertEquals(0, wakeUps)
    }

    @Test fun queuedCreateGroupAndDeletesAreRejectedWhenCleanupClosesTheirGeneration() = runTest(dispatcher) {
        for (operation in 0..3) {
            val original = contact("synthetic-contact", "Synthetic", "email", "fixture@example.test")
            val group = ContactGroup(accountId = LOCAL_ACCOUNT_ID, id = "synthetic-group", name = "Synthetic group")
            val repository = FakeRepository(listOf(original), listOf(group))
            val gate = AccountLifecycleAdmission()
            val model = ContactsViewModel(repository, mutationAdmission = gate, directoryDispatcher = dispatcher)
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
            val entered = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val provisioning = async { gate.authenticated(Unit) { entered.complete(Unit); resume.await() } }
            entered.await()
            when (operation) {
                0 -> { model.editContact(); runCurrent(); model.saveContact() }
                1 -> { model.editGroup(group); runCurrent(); model.saveGroup() }
                2 -> { model.requestContactDeletion(original); model.confirmContactDeletion() }
                3 -> { model.requestGroupDeletion(group); model.confirmGroupDeletion() }
            }
            runCurrent()
            val cleanup = async { gate.cleanup {} }
            runCurrent()
            resume.complete(Unit)
            provisioning.await()
            cleanup.await()
            runCurrent()
            assertNull(repository.savedContact)
            assertEquals(0, repository.groupSaveCount)
            assertEquals(0, repository.deleteCount)
            assertNull(model.uiState.value.contactEditor)
            assertNull(model.uiState.value.groupEditor)
            assertNull(model.uiState.value.pendingContactDeletion)
            assertNull(model.uiState.value.pendingGroupDeletion)
        }
    }

    @Test fun queuedConflictChoiceCannotBecomeAnIntentOfTheNextOwner() = runTest(dispatcher) {
        val local = contact("conflict", "Local A", "email", "fixture@example.test")
        val detail = com.patmanak.contako.domain.sync.ContactConflictDetail(
            com.patmanak.contako.domain.sync.ContactConflictSummary(local.id, "synthetic-generation", 1, "synthetic-remote", null),
            local, local.copy(displayName = "Proton A"),
        )
        var choices = 0
        val recovery = object : SyncRecoveryDataSource by EmptySyncRecoveryDataSource {
            override suspend fun loadConflict(accountId: String, contactId: String) = detail
            override suspend fun chooseConflict(accountId: String,
                expected: com.patmanak.contako.domain.sync.ContactConflictSummary,
                choice: com.patmanak.contako.domain.sync.ContactConflictChoice): Boolean {
                choices++
                return true
            }
        }
        val gate = AccountLifecycleAdmission()
        val model = ContactsViewModel(FakeRepository(listOf(local)), syncRecoveryDataSource = recovery, mutationAdmission = gate, directoryDispatcher = dispatcher)
        model.openConflict(local.id)
        runCurrent()
        assertEquals(detail, model.conflictPanel.value.detail)
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val held = async { gate.authenticated(Unit) { entered.complete(Unit); resume.await() } }
        entered.await()
        model.chooseConflict(com.patmanak.contako.domain.sync.ContactConflictChoice.LOCAL)
        runCurrent()
        val cleanup = async { gate.cleanup {} }
        runCurrent()
        resume.complete(Unit)
        held.await()
        cleanup.await()
        runCurrent()
        assertEquals(0, choices)
        assertNull(model.conflictPanel.value.detail)
        assertNull(model.conflictPanel.value.contactId)
    }

    @Test fun clearingTheOwnerStoreCancelsAnAdmittedSaveBeforeCleanupCanPurge() = runTest(dispatcher) {
        val gate = AccountLifecycleAdmission()
        val stores = AccountContactsViewModelStore()
        val scope = stores.forGeneration(gate.access.value.generation)
        val repository = FakeRepository(emptyList())
        val entered = CompletableDeferred<Unit>()
        val neverResume = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        repository.contactSave = {
            entered.complete(Unit)
            try { neverResume.await(); SaveResult.Saved(it) } finally { order += "save-released" }
        }
        val model = ViewModelProvider(scope, ContactsViewModel.factory(repository,
            mutationAdmission = gate, navigationState = scope.navigationState, directoryDispatcher = dispatcher))[ContactsViewModel::class.java]
        model.editContact()
        model.saveContact()
        entered.await()
        val cleanup = async { gate.cleanup { order += "purge"; repository.savedContact = null } }
        runCurrent()
        assertTrue(order.isEmpty())
        // MainActivity does exactly this when it observes cleanup's new generation.
        stores.forGeneration(gate.access.value.generation)
        runCurrent()
        cleanup.await()
        assertEquals(listOf("save-released", "purge"), order)
        assertNull(repository.savedContact)
    }

    @Test fun unreadableAdmissionPreservesEditableDraftInsteadOfCrashingOrLeavingSavingForever() = runTest(dispatcher) {
        val gate = AccountLifecycleAdmission(isAuthenticated = { throw java.io.IOException("Synthetic failure") })
        val repository = FakeRepository(emptyList())
        val model = ContactsViewModel(repository, mutationAdmission = gate, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        model.editContact()
        runCurrent()
        model.updateContactEditor(requireNotNull(model.uiState.value.contactEditor).copy(displayName = "Retained draft"))
        model.saveContact()
        runCurrent()
        assertNull(repository.savedContact)
        assertEquals("Retained draft", model.uiState.value.contactEditor?.displayName)
        assertEquals(false, model.uiState.value.contactEditor?.saving)
        assertEquals(UiMessage.SAVE_FAILED, model.uiState.value.contactEditor?.validationError)
    }

    @Test fun deniedGroupCreationDoesNotBlockContactSaveAndRefreshRestoresAction() = runTest(dispatcher) {
        val original = contact("capability", "Original", "email", "fixture@example.test")
        val repository = FakeRepository(listOf(original))
        val denied = MutableStateFlow(setOf(com.patmanak.contako.domain.model.GroupOperation.CREATE))
        val model = ContactsViewModel(repository, deniedGroupOperations = denied, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        advanceUntilIdle()
        model.editGroup()
        advanceUntilIdle()
        assertNull(model.uiState.value.groupEditor)
        model.editContact(original)
        advanceUntilIdle()
        model.saveContact()
        advanceUntilIdle()
        assertEquals(original.id, repository.savedContact?.id)
        denied.value = emptySet()
        advanceUntilIdle()
        model.editGroup()
        advanceUntilIdle()
        assertTrue(model.uiState.value.groupEditor != null)
    }
    @Test fun contactSaveFreezesDraftAndRetainsItOnConcurrentEditRejection() = runTest(dispatcher) {
        val original = contact("edit-freeze", "Original", "email", "fixture@example.test")
        val repository = FakeRepository(listOf(original))
        val result = CompletableDeferred<SaveResult<CanonicalContact>>()
        repository.contactSave = { result.await() }
        val model = ContactsViewModel(repository, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        model.editContact(original)
        advanceUntilIdle()
        val draft = requireNotNull(model.uiState.value.contactEditor).copy(firstName = "Draft")
        model.updateContactEditor(draft)
        model.saveContact()
        advanceUntilIdle()
        model.updateContactEditor(draft.copy(firstName = "Must not be accepted"))
        model.updateContactValue("email", "changed@example.test")
        model.dismissContactEditor()
        advanceUntilIdle()
        assertEquals("Draft", model.uiState.value.contactEditor?.firstName)
        assertTrue(model.uiState.value.contactEditor?.saving == true)
        result.complete(SaveResult.Rejected(setOf(com.patmanak.contako.domain.repository.SaveValidationIssue.STALE_CONTACT_EDIT)))
        advanceUntilIdle()
        assertEquals("Draft", model.uiState.value.contactEditor?.firstName)
        assertEquals(UiMessage.STALE_CONTACT_EDIT, model.uiState.value.contactEditor?.validationError)
        assertEquals(original, repository.savedBaseline?.contact)
    }
    @Test
    fun blankDisplayNameIsPersistedFromNamePartsOnCreateAndEdit() = runTest(dispatcher) {
        val cases = listOf(
            Triple(" Ada ", " Lovelace ", "Ada Lovelace"),
            Triple("Ada", "", "Ada"),
            Triple("", "Lovelace", "Lovelace"),
            Triple(" ", " ", ""),
        )
        for (editing in listOf(false, true)) {
            for ((given, family, expected) in cases) {
                val original = CanonicalContact(accountId = LOCAL_ACCOUNT_ID, id = "contact",
                    firstName = "Previous", displayName = "Old display name").takeIf { editing }
                val repository = FakeRepository(listOfNotNull(original))
                val model = ContactsViewModel(repository, directoryDispatcher = dispatcher)
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
                model.editContact(original)
                advanceUntilIdle()
                model.updateContactEditor(requireNotNull(model.uiState.value.contactEditor).copy(
                    firstName = given, lastName = family, displayName = "  ",
                ))
                model.saveContact()
                advanceUntilIdle()
                val saved = requireNotNull(repository.savedContact)
                assertEquals(expected, saved.displayName)
                assertEquals(given, saved.firstName)
                assertEquals(family, saved.lastName)
                model.editContact(saved)
                advanceUntilIdle()
                model.updateContactEditor(requireNotNull(model.uiState.value.contactEditor).copy(displayName = "Nickname"))
                model.saveContact()
                advanceUntilIdle()
                assertEquals("Nickname", requireNotNull(repository.savedContact).displayName)
            }
        }
    }

    @Test
    fun explicitNameEditsUpdateImportedStructuredNameWithoutLosingHiddenComponents() = runTest(dispatcher) {
        val name = ContactValue("name", ContactValueKind.STRUCTURED_NAME, ";;Middle;Dr;Jr", order = 0,
            components = mapOf("given" to "", "family" to "", "additional" to "Middle",
                "prefix" to "Dr", "suffix" to "Jr"), preservationKey = "preserved-name")
        val original = CanonicalContact(accountId = LOCAL_ACCOUNT_ID, id = "contact",
            displayName = "Display only", values = listOf(name))
        val repository = FakeRepository(listOf(original))
        val model = ContactsViewModel(repository, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        model.editContact(original)
        advanceUntilIdle()
        model.updateContactEditor(requireNotNull(model.uiState.value.contactEditor)
            .copy(firstName = "Given", lastName = "Family"))
        model.saveContact()
        advanceUntilIdle()
        val saved = requireNotNull(repository.savedContact)
        val structured = saved.values.single()
        assertEquals("Given", saved.firstName)
        assertEquals("Family", saved.lastName)
        assertEquals(name.components + mapOf("given" to "Given", "family" to "Family"), structured.components)
        assertEquals(name.preservationKey, structured.preservationKey)
        assertEquals("Family;Given;Middle;Dr;Jr", structured.value)
        model.editContact(saved)
        advanceUntilIdle()
        model.updateContactEditor(requireNotNull(model.uiState.value.contactEditor).copy(firstName = "", lastName = ""))
        model.saveContact()
        advanceUntilIdle()
        assertEquals(name, requireNotNull(repository.savedContact).values.single())
    }

    @Test
    fun deletionFailureRetainsTargetAndRetryIsSingleFlightForContactsAndGroups() = runTest(dispatcher) {
        for (isGroup in listOf(false, true)) {
            val repository = FakeRepository(emptyList())
            repository.deleteAction = { throw java.io.IOException("synthetic private failure") }
            var committed = 0
            val model = ContactsViewModel(repository, onMutationCommitted = { committed++ }, directoryDispatcher = dispatcher)
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
            val contact = CanonicalContact(accountId = LOCAL_ACCOUNT_ID, id = "target", firstName = "Target")
            val group = ContactGroup(LOCAL_ACCOUNT_ID, "target", "Target")
            fun request() { if (isGroup) model.requestGroupDeletion(group) else model.requestContactDeletion(contact) }
            fun confirm() { if (isGroup) model.confirmGroupDeletion() else model.confirmContactDeletion() }
            fun status() = if (isGroup) model.uiState.value.groupDeletionStatus else model.uiState.value.contactDeletionStatus
            fun target() = if (isGroup) model.uiState.value.pendingGroupDeletion?.id else model.uiState.value.pendingContactDeletion?.id
            request()
            confirm()
            advanceUntilIdle()
            assertEquals(DeletionStatus(failed = true), status())
            assertEquals("target", target())
            assertEquals(0, committed)
            val completion = CompletableDeferred<Unit>()
            repository.deleteAction = { completion.await() }
            confirm()
            confirm()
            if (isGroup) {
                model.cancelGroupDeletion()
                model.requestGroupDeletion(group.copy(id = "other"))
            } else {
                model.cancelContactDeletion()
                model.requestContactDeletion(contact.copy(id = "other"))
            }
            advanceUntilIdle()
            assertEquals(2, repository.deleteCount)
            assertEquals(DeletionStatus(inProgress = true), status())
            assertEquals("target", target())
            completion.complete(Unit)
            advanceUntilIdle()
            assertNull(target())
            assertEquals(DeletionStatus(), status())
            assertEquals(1, committed)
        }
    }

    @Test
    fun deletionCancellationDoesNotBecomeFailureOrLeaveSubmissionLocked() = runTest(dispatcher) {
        for (isGroup in listOf(false, true)) {
            val repository = FakeRepository(emptyList())
            repository.deleteAction = { throw kotlinx.coroutines.CancellationException("cancelled") }
            val model = ContactsViewModel(repository, directoryDispatcher = dispatcher)
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
            if (isGroup) model.requestGroupDeletion(ContactGroup(LOCAL_ACCOUNT_ID, "target", "Target"))
            else model.requestContactDeletion(CanonicalContact(accountId = LOCAL_ACCOUNT_ID, id = "target", firstName = "Target"))
            if (isGroup) model.confirmGroupDeletion() else model.confirmContactDeletion()
            advanceUntilIdle()
            assertEquals(DeletionStatus(), if (isGroup) model.uiState.value.groupDeletionStatus else model.uiState.value.contactDeletionStatus)
            assertEquals("target", if (isGroup) model.uiState.value.pendingGroupDeletion?.id else model.uiState.value.pendingContactDeletion?.id)
            repository.deleteAction = {}
            if (isGroup) model.confirmGroupDeletion() else model.confirmContactDeletion()
            advanceUntilIdle()
            assertEquals(2, repository.deleteCount)
            assertNull(if (isGroup) model.uiState.value.pendingGroupDeletion else model.uiState.value.pendingContactDeletion)
        }
    }

    @Test
    fun dispatchFailureAfterDurableDeletionDoesNotPresentFalseDeleteFailure() = runTest(dispatcher) {
        for (isGroup in listOf(false, true)) {
            val repository = FakeRepository(emptyList())
            val model = ContactsViewModel(repository, onMutationCommitted = { throw java.io.IOException("scheduler") }, directoryDispatcher = dispatcher)
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
            if (isGroup) model.requestGroupDeletion(ContactGroup(LOCAL_ACCOUNT_ID, "target", "Target"))
            else model.requestContactDeletion(CanonicalContact(accountId = LOCAL_ACCOUNT_ID, id = "target", firstName = "Target"))
            if (isGroup) model.confirmGroupDeletion() else model.confirmContactDeletion()
            advanceUntilIdle()
            assertNull(if (isGroup) model.uiState.value.pendingGroupDeletion else model.uiState.value.pendingContactDeletion)
            assertEquals(DeletionStatus(), if (isGroup) model.uiState.value.groupDeletionStatus else model.uiState.value.contactDeletionStatus)
            if (isGroup) model.confirmGroupDeletion() else model.confirmContactDeletion()
            advanceUntilIdle()
            assertEquals(1, repository.deleteCount)
        }
    }

    @Test
    fun rejectedStaleGroupKeepsTheDraftAndUsesTheOpeningBaseline() = runTest(dispatcher) {
        val repository = FakeRepository(emptyList())
        val original = ContactGroup(LOCAL_ACCOUNT_ID, "target", "Original", revision = 5)
        repository.groupSave = { SaveResult.Rejected(setOf(com.patmanak.contako.domain.repository.SaveValidationIssue.STALE_GROUP_EDIT)) }
        val model = ContactsViewModel(repository, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        model.editGroup(original)
        advanceUntilIdle()
        model.updateGroupEditor(requireNotNull(model.uiState.value.groupEditor).copy(name = "Renamed"))
        model.saveGroup()
        advanceUntilIdle()
        assertEquals(original, repository.savedGroupBaseline)
        assertEquals("Renamed", model.uiState.value.groupEditor?.name)
        assertEquals(UiMessage.STALE_GROUP_EDIT, model.uiState.value.groupEditor?.validationError)
    }

    @Test
    fun groupSaveIsSingleFlightAndDoesNotNavigateOverNewDraft() = runTest(dispatcher) {
        val repository = FakeRepository(emptyList())
        val completion = CompletableDeferred<SaveResult<ContactGroup>>()
        repository.groupSave = { completion.await() }
        var committed = 0
        val model = ContactsViewModel(repository, onMutationCommitted = { committed++ }, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        model.editGroup()
        advanceUntilIdle()
        model.updateGroupEditor(requireNotNull(model.uiState.value.groupEditor).copy(name = "First"))
        advanceUntilIdle()
        val first = requireNotNull(model.uiState.value.groupEditor)
        model.saveGroup()
        model.saveGroup()
        // A stale recomposition must not reset the synchronous submission guard.
        model.updateGroupEditor(first.copy(name = "Changed during save"))
        model.saveGroup()
        advanceUntilIdle()
        assertEquals(1, repository.groupSaveCount)
        assertTrue(requireNotNull(model.uiState.value.groupEditor).saving)
        assertEquals("First", model.uiState.value.groupEditor?.name)
        model.editGroup(ContactGroup(LOCAL_ACCOUNT_ID, "second", "Second"))
        model.selectDestination(RootDestination.CONTACTS)
        advanceUntilIdle()
        val second = requireNotNull(model.uiState.value.groupEditor)
        completion.complete(SaveResult.Saved(ContactGroup(LOCAL_ACCOUNT_ID, "first", "First")))
        advanceUntilIdle()
        assertEquals(second, model.uiState.value.groupEditor)
        assertEquals(RootDestination.CONTACTS, model.uiState.value.navigation.destination)
        assertEquals(1, committed)
    }

    @Test
    fun groupSaveFailurePreservesDraftAndAllowsRetry() = runTest(dispatcher) {
        val repository = FakeRepository(emptyList())
        repository.groupSave = { throw java.io.IOException("synthetic storage failure") }
        val model = ContactsViewModel(repository, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        model.editGroup(ContactGroup(LOCAL_ACCOUNT_ID, "group", "Draft"))
        model.saveGroup()
        advanceUntilIdle()
        assertEquals(UiMessage.SAVE_FAILED, model.uiState.value.groupEditor?.validationError)
        assertFalse(requireNotNull(model.uiState.value.groupEditor).saving)
        assertEquals("Draft", model.uiState.value.groupEditor?.name)
        repository.groupSave = { SaveResult.Saved(it) }
        model.saveGroup()
        advanceUntilIdle()
        assertEquals(2, repository.groupSaveCount)
        assertNull(model.uiState.value.groupEditor)
    }

    @Test
    fun staleGroupFailureDoesNotOverwriteNewEditor() = runTest(dispatcher) {
        val repository = FakeRepository(emptyList())
        val completion = CompletableDeferred<SaveResult<ContactGroup>>()
        repository.groupSave = { completion.await() }
        val model = ContactsViewModel(repository, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        model.editGroup(ContactGroup(LOCAL_ACCOUNT_ID, "first", "First"))
        model.saveGroup()
        advanceUntilIdle()
        model.editGroup(ContactGroup(LOCAL_ACCOUNT_ID, "second", "Second"))
        advanceUntilIdle()
        val second = model.uiState.value.groupEditor
        completion.completeExceptionally(java.io.IOException("synthetic storage failure"))
        advanceUntilIdle()
        assertEquals(second, model.uiState.value.groupEditor)
    }

    @Test
    fun D132EmailEditPreservesUntouchedImportedValueButRejectsItsModification() = runTest(dispatcher) {
        val imported = CanonicalContact(accountId = LOCAL_ACCOUNT_ID, id = "imported", remoteContactId = "remote",
            displayName = "Imported", values = listOf(
                ContactValue("a", ContactValueKind.EMAIL, "first@example.test", order = 0),
                ContactValue("b", ContactValueKind.EMAIL, "second@example.test", order = 1),
                ContactValue("date", ContactValueKind.BIRTHDAY, "circa 1980", order = 0,
                    preservationKey = "proton-card-1-0"),
            ))
        val repository = FakeRepository(listOf(imported))
        val model = ContactsViewModel(repository, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        advanceUntilIdle()
        model.editContact(imported)
        model.deleteContactValue("a")
        model.updateContactValue("b", "updated@example.test")
        model.saveContact()
        advanceUntilIdle()
        val saved = requireNotNull(repository.savedContact)
        assertEquals(listOf("updated@example.test"), saved.valuesOf(ContactValueKind.EMAIL).map { it.value })
        assertEquals(imported.values.last(), saved.valuesOf(ContactValueKind.BIRTHDAY).single())
        assertNull(model.uiState.value.contactEditor)
        model.editContact(saved)
        model.updateContactValue("date", "still not a date")
        model.saveContact()
        advanceUntilIdle()
        assertEquals(UiMessage.INVALID_DATE, model.uiState.value.contactEditor?.fieldErrors?.get("date"))
        assertFalse(requireNotNull(model.uiState.value.contactEditor).saving)
    }

    @Test
    fun D132SyncDetailsRemainVisibleOutsideDirectorySearch() = runTest(dispatcher) {
        val pending = contact("pending", "Pending", "a", "a@example.test").copy(pendingMutationRevision = 3)
        val android = contact("android", "Android", "b", "b@example.test")
        val repository = FakeRepository(listOf(pending, android))
        val recovery = FakeSyncRecoveryDataSource()
        recovery.status.value = SyncDashboardSnapshot(SyncDashboardState.ANDROID_PARTIAL,
            androidPendingContactIds = setOf(android.id))
        val model = ContactsViewModel(repository, recovery, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        advanceUntilIdle()
        assertEquals(listOf(pending), model.uiState.value.pendingContacts)
        model.updateQuery("no-match")
        advanceUntilIdle()
        assertTrue(model.uiState.value.contacts.isEmpty())
        assertEquals(2, model.uiState.value.totalContactCount)
        assertEquals(listOf(pending), model.uiState.value.pendingContacts)
        assertEquals(listOf(android), model.uiState.value.androidPendingContacts)
        assertEquals(listOf(android), model.uiState.value.actionContacts)
    }

    @Test
    fun D129GlobalProblemSurvivesWithNoPendingContactAndConflictsRemainVisible() = runTest(dispatcher) {
        val conflict = contact("conflict", "Conflict", "email", "synthetic@example.test")
            .copy(conflictState = "EDIT_DELETE_RECOVERY_REQUIRED")
        val repository = FakeRepository(listOf(conflict))
        val recovery = FakeSyncRecoveryDataSource()
        recovery.status.value = SyncDashboardSnapshot(
            SyncDashboardState.ANDROID_DEGRADED,
            actionRequiredCount = 1,
            problem = com.patmanak.contako.domain.sync.SyncProblem.ANDROID_INTEROPERABILITY_DEGRADED,
        )
        val model = ContactsViewModel(repository, recovery, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        advanceUntilIdle()
        assertEquals(listOf(conflict), model.uiState.value.actionContacts)
        repository.contacts.value = emptyList()
        advanceUntilIdle()
        assertTrue(model.uiState.value.actionContacts.isEmpty())
        assertEquals(0, model.uiState.value.syncDashboard.pendingMutationCount)
        assertEquals(1, model.uiState.value.syncDashboard.actionRequiredCount)
        assertEquals(recovery.status.value?.problem, model.uiState.value.syncDashboard.problem)
    }

    @Test
    fun blockedProtonMutationIdentifiesContactEvenWithoutCanonicalActionReason() = runTest(dispatcher) {
        val blocked = contact("fixture-outbox-id", "Blocked fixture", "email", "blocked@example.test")
            .copy(pendingMutationRevision = 2)
        val repository = FakeRepository(listOf(blocked))
        val recovery = FakeSyncRecoveryDataSource()
        recovery.status.value = SyncDashboardSnapshot(SyncDashboardState.BLOCKED,
            actionRequiredCount = 1, blockedMutationContactIds = setOf(blocked.id))
        val model = ContactsViewModel(repository, recovery, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        model.updateQuery("no-match")
        advanceUntilIdle()
        assertTrue(model.uiState.value.contacts.isEmpty())
        assertEquals(listOf(blocked), model.uiState.value.actionContacts)
        assertFalse(model.uiState.value.syncDashboard.toString().contains(blocked.id))
        recovery.status.value = SyncDashboardSnapshot(SyncDashboardState.CURRENT)
        advanceUntilIdle()
        assertTrue(model.uiState.value.actionContacts.isEmpty())
    }

    @Test
    fun explicitAndroidIngestIssueIdentifiesContactWithoutOutboxOrPendingCopyRegardlessOfGlobalProblem() = runTest(dispatcher) {
        val affected = contact("ingest-fixture", "Affected", "affected-email", "affected@example.test")
        val untouched = contact("untouched-fixture", "Untouched", "untouched-email", "untouched@example.test")
        val recovery = FakeSyncRecoveryDataSource()
        val model = ContactsViewModel(FakeRepository(listOf(affected, untouched)), recovery, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }

        for (globalState in listOf(SyncDashboardState.ANDROID_DEGRADED, SyncDashboardState.BLOCKED,
            SyncDashboardState.AUTHENTICATION_REQUIRED)) {
            recovery.status.value = SyncDashboardSnapshot(globalState,
                actionRequiredCount = 1,
                androidContactIssues = listOf(SyncAndroidContactIssue(affected.id, SyncAndroidContactIssueKind.ANDROID_INGEST)))
            advanceUntilIdle()

            assertTrue(model.uiState.value.pendingContacts.isEmpty())
            assertTrue(model.uiState.value.androidPendingContacts.isEmpty())
            assertEquals(0, model.uiState.value.syncDashboard.pendingMutationCount)
            assertEquals(listOf(affected), model.uiState.value.actionContacts)
            assertEquals(globalState, model.uiState.value.syncDashboard.state)
        }
    }

    @Test
    fun explicitProjectionIssueRemainsVisibleWhenNoPendingCopyAndRemoteProblemIsBlocked() = runTest(dispatcher) {
        val affected = contact("clean-ledger-fixture", "Projection fixture", "fixture-email", "fixture@example.test")
        val recovery = FakeSyncRecoveryDataSource()
        recovery.status.value = SyncDashboardSnapshot(SyncDashboardState.BLOCKED,
            actionRequiredCount = 1,
            problem = com.patmanak.contako.domain.sync.SyncProblem.GROUP_CAPABILITY_REQUIRED,
            androidContactIssues = listOf(SyncAndroidContactIssue(affected.id, SyncAndroidContactIssueKind.ANDROID_PROJECTION)))
        val model = ContactsViewModel(FakeRepository(listOf(affected)), recovery, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        advanceUntilIdle()

        assertTrue(model.uiState.value.androidPendingContacts.isEmpty())
        assertEquals(listOf(affected), model.uiState.value.actionContacts)
        assertEquals(com.patmanak.contako.domain.sync.SyncProblem.GROUP_CAPABILITY_REQUIRED,
            model.uiState.value.syncDashboard.problem)
    }

    @Test
    fun explicitAndroidIssuesDoNotPromoteEveryOrdinaryPendingCopyToAttention() = runTest(dispatcher) {
        val affected = contact("failed-copy", "Affected", "affected-email", "affected@example.test")
        val waiting = contact("ordinary-copy", "Waiting", "waiting-email", "waiting@example.test")
        val recovery = FakeSyncRecoveryDataSource()
        recovery.status.value = SyncDashboardSnapshot(SyncDashboardState.ANDROID_PARTIAL,
            androidPendingContactIds = setOf(affected.id, waiting.id),
            androidContactIssues = listOf(SyncAndroidContactIssue(affected.id, SyncAndroidContactIssueKind.ANDROID_PROJECTION)))
        val model = ContactsViewModel(FakeRepository(listOf(affected, waiting)), recovery, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        advanceUntilIdle()

        assertEquals(listOf(affected, waiting), model.uiState.value.androidPendingContacts)
        assertEquals(listOf(affected), model.uiState.value.actionContacts)
        assertEquals(1, model.uiState.value.syncDashboard.actionRequiredCount)
    }

    @Test
    fun multipleAndroidIssueOriginsForOneContactProduceOneAttentionItem() = runTest(dispatcher) {
        val affected = contact("duplicate-origin-fixture", "Affected", "fixture-email", "fixture@example.test")
        val recovery = FakeSyncRecoveryDataSource()
        recovery.status.value = SyncDashboardSnapshot(SyncDashboardState.ANDROID_DEGRADED,
            androidContactIssues = listOf(
                SyncAndroidContactIssue(affected.id, SyncAndroidContactIssueKind.ANDROID_INGEST),
                SyncAndroidContactIssue(affected.id, SyncAndroidContactIssueKind.ANDROID_PROJECTION),
                SyncAndroidContactIssue(affected.id, SyncAndroidContactIssueKind.ANDROID_INGEST),
            ))
        val model = ContactsViewModel(FakeRepository(listOf(affected)), recovery, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        advanceUntilIdle()

        assertEquals(listOf(affected), model.uiState.value.actionContacts)
        assertEquals(1, model.uiState.value.syncDashboard.actionRequiredCount)
        assertFalse(model.uiState.value.syncDashboard.toString().contains(affected.id))
        assertTrue(recovery.status.value!!.androidContactIssues.none { it.toString().contains(affected.id) })
    }

    @Test
    fun recoveredAndroidIssueDisappearsWhenCurrentSnapshotHasNoIssue() = runTest(dispatcher) {
        val affected = contact("recovered-fixture", "Recovered", "fixture-email", "fixture@example.test")
        val recovery = FakeSyncRecoveryDataSource()
        recovery.status.value = SyncDashboardSnapshot(SyncDashboardState.ANDROID_DEGRADED,
            actionRequiredCount = 1,
            androidContactIssues = listOf(SyncAndroidContactIssue(affected.id, SyncAndroidContactIssueKind.ANDROID_INGEST)))
        val model = ContactsViewModel(FakeRepository(listOf(affected)), recovery, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        advanceUntilIdle()
        assertEquals(listOf(affected), model.uiState.value.actionContacts)

        recovery.status.value = SyncDashboardSnapshot(SyncDashboardState.CURRENT)
        advanceUntilIdle()

        assertTrue(model.uiState.value.actionContacts.isEmpty())
        assertEquals(0, model.uiState.value.syncDashboard.actionRequiredCount)
        assertEquals(listOf(affected), model.uiState.value.contacts)
    }

    @Test
    fun directorySearchCannotHideExplicitAndroidContactIssue() = runTest(dispatcher) {
        val affected = contact("search-hidden-issue", "Affected fixture", "fixture-email", "fixture@example.test")
        val recovery = FakeSyncRecoveryDataSource()
        recovery.status.value = SyncDashboardSnapshot(SyncDashboardState.ANDROID_DEGRADED,
            androidContactIssues = listOf(SyncAndroidContactIssue(affected.id, SyncAndroidContactIssueKind.ANDROID_INGEST)))
        val model = ContactsViewModel(FakeRepository(listOf(affected)), recovery, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        model.updateQuery("no-matching-directory-entry")
        advanceUntilIdle()

        assertTrue(model.uiState.value.contacts.isEmpty())
        assertEquals(1, model.uiState.value.totalContactCount)
        assertEquals(listOf(affected), model.uiState.value.actionContacts)
    }

    private val dispatcher = StandardTestDispatcher()

    @Test
    fun attentionCountIncludesEveryAffectedContactOnceAndClearsAfterRecovery() = runTest(dispatcher) {
        val first = contact("fixture-first", "First", "email-first", "first@example.test")
        val second = contact("fixture-second", "Second", "email-second", "second@example.test")
        val repository = FakeRepository(listOf(first, second))
        val recovery = FakeSyncRecoveryDataSource()
        recovery.status.value = SyncDashboardSnapshot(
            SyncDashboardState.ANDROID_PARTIAL, actionRequiredCount = 1,
            androidPendingContactIds = setOf(first.id, second.id),
            blockedMutationContactIds = setOf(first.id),
        )
        val model = ContactsViewModel(repository, recovery, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        model.updateQuery("no-matching-contact")
        advanceUntilIdle()
        assertTrue(model.uiState.value.contacts.isEmpty())
        assertEquals(listOf(first, second), model.uiState.value.actionContacts)
        assertEquals(2, model.uiState.value.syncDashboard.actionRequiredCount)
        recovery.status.value = SyncDashboardSnapshot(SyncDashboardState.CURRENT)
        advanceUntilIdle()
        assertTrue(model.uiState.value.actionContacts.isEmpty())
        assertEquals(0, model.uiState.value.syncDashboard.actionRequiredCount)
    }

    @Test
    fun initialAndroidCopiesRemainPendingWithoutCreatingAttentionItems() = runTest(dispatcher) {
        val first = contact("first-copy", "First", "first-email", "first@example.test")
        val second = contact("second-copy", "Second", "second-email", "second@example.test")
        val repository = FakeRepository(listOf(first, second))
        val recovery = FakeSyncRecoveryDataSource()
        val pending = SyncDashboardSnapshot(SyncDashboardState.PENDING,
            androidPendingContactIds = setOf(first.id, second.id))
        recovery.status.value = pending
        val model = ContactsViewModel(repository, recovery, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }

        for (activity in listOf(SyncActivity.SCHEDULED, SyncActivity.RUNNING, SyncActivity.IDLE)) {
            recovery.activity.value = activity
            advanceUntilIdle()
            assertEquals(listOf(first, second), model.uiState.value.androidPendingContacts)
            assertTrue(model.uiState.value.actionContacts.isEmpty())
            assertEquals(0, model.uiState.value.syncDashboard.actionRequiredCount)
        }

        recovery.status.value = pending.copy(state = SyncDashboardState.ANDROID_PARTIAL, actionRequiredCount = 1)
        advanceUntilIdle()
        assertEquals(listOf(first, second), model.uiState.value.actionContacts)
        assertEquals(2, model.uiState.value.syncDashboard.actionRequiredCount)

        // A later successful pass followed by new pending copies is not the old failure.
        recovery.status.value = pending
        advanceUntilIdle()
        assertEquals(listOf(first, second), model.uiState.value.androidPendingContacts)
        assertTrue(model.uiState.value.actionContacts.isEmpty())
        assertEquals(0, model.uiState.value.syncDashboard.actionRequiredCount)
    }

    @Test
    fun pendingAndroidCopiesDoNotHideRealConflictsOrBlockedUploads() = runTest(dispatcher) {
        val waiting = contact("waiting-copy", "Waiting", "waiting-email", "waiting@example.test")
        val blocked = contact("blocked-copy", "Blocked", "blocked-email", "blocked@example.test")
            .copy(conflictState = "EDIT_DELETE_RECOVERY_REQUIRED")
        val repository = FakeRepository(listOf(waiting, blocked))
        val recovery = FakeSyncRecoveryDataSource()
        recovery.activity.value = SyncActivity.RUNNING
        recovery.status.value = SyncDashboardSnapshot(SyncDashboardState.PENDING,
            androidPendingContactIds = setOf(waiting.id, blocked.id),
            blockedMutationContactIds = setOf(blocked.id))
        val model = ContactsViewModel(repository, recovery, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        advanceUntilIdle()

        assertEquals(listOf(waiting, blocked), model.uiState.value.androidPendingContacts)
        assertEquals(listOf(blocked), model.uiState.value.actionContacts)
        assertEquals(1, model.uiState.value.syncDashboard.actionRequiredCount)
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun RF08QueuedLocalIntentCannotBeShownAsCurrentWhileAndroidDefersThePass() = runTest(dispatcher) {
        val repository = FakeRepository(emptyList())
        val recovery = FakeSyncRecoveryDataSource()
        recovery.status.value = SyncDashboardSnapshot(SyncDashboardState.CURRENT)
        val viewModel = ContactsViewModel(repository, recovery, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        advanceUntilIdle()
        repository.pending.value = 1
        advanceUntilIdle()
        assertEquals(SyncDashboardState.PENDING, viewModel.uiState.value.syncDashboard.state)
        assertEquals(1, viewModel.uiState.value.syncDashboard.pendingMutationCount)
        recovery.status.value = SyncDashboardSnapshot(SyncDashboardState.AUTHENTICATION_REQUIRED)
        advanceUntilIdle()
        assertEquals(SyncDashboardState.AUTHENTICATION_REQUIRED, viewModel.uiState.value.syncDashboard.state)
        assertEquals(1, viewModel.uiState.value.syncDashboard.pendingMutationCount)
        repository.pending.value = 0
        recovery.status.value = SyncDashboardSnapshot(SyncDashboardState.CURRENT)
        advanceUntilIdle()
        assertEquals(SyncDashboardState.CURRENT, viewModel.uiState.value.syncDashboard.state)
        assertEquals(0, viewModel.uiState.value.syncDashboard.pendingMutationCount)
    }

    @Test
    fun RF08ExternalDeletionClosesDetailWithoutDiscardingDirectoryContext() = runTest(dispatcher) {
        val selected = contact("selected", "Selected", "email", "selected@example.test")
        val group = ContactGroup(LOCAL_ACCOUNT_ID, "group", "Selected group")
        val repository = FakeRepository(listOf(selected), listOf(group))
        val viewModel = ContactsViewModel(repository, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        advanceUntilIdle()
        viewModel.updateQuery("Selected")
        viewModel.updateScroll(12, 4)
        viewModel.selectContact(selected)
        repository.contacts.value = emptyList()
        advanceUntilIdle()
        assertNull(viewModel.uiState.value.navigation.current.selectedId)
        assertEquals("Selected", viewModel.uiState.value.query)
        assertEquals(12, viewModel.uiState.value.navigation.current.scrollIndex)
        viewModel.selectDestination(RootDestination.GROUPS)
        viewModel.selectGroup(group)
        repository.groups.value = emptyList()
        advanceUntilIdle()
        assertNull(viewModel.uiState.value.navigation.current.selectedId)

        val delayedContacts = kotlinx.coroutines.flow.MutableSharedFlow<List<CanonicalContact>>()
        val delayedRepository = object : ContactRepository by repository {
            override fun observeContacts(accountId: String): Flow<List<CanonicalContact>> = delayedContacts
            override fun observeDirectory(accountId: String): Flow<ContactDirectorySnapshot> =
                kotlinx.coroutines.flow.combine(delayedContacts, repository.changes) { contacts, changes ->
                    ContactDirectorySnapshot(contacts, changes)
                }
        }
        val restored = ContactsViewModel(delayedRepository, savedStateHandle = SavedStateHandle(mapOf(
            "navigation.CONTACTS.selection" to selected.id,
        )), directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { restored.uiState.collect {} }
        advanceUntilIdle()
        assertEquals(selected.id, restored.uiState.value.navigation.current.selectedId)
        delayedContacts.emit(listOf(selected))
        advanceUntilIdle()
        assertEquals(selected.id, restored.uiState.value.navigation.current.selectedId)
        delayedContacts.emit(emptyList())
        advanceUntilIdle()
        assertNull(restored.uiState.value.navigation.current.selectedId)
    }

    @Test
    fun RF08CreatedContactIsVisibleWithoutLosingTheDirectoryFilter() = runTest(dispatcher) {
        val alice = contact("alice", "Alice", "email", "alice@example.test")
        val group = ContactGroup(LOCAL_ACCOUNT_ID, "group", "Friends",
            memberships = listOf(GroupMembership(alice.id, "email")))
        val repository = FakeRepository(listOf(alice), listOf(group))
        val viewModel = ContactsViewModel(repository, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        advanceUntilIdle()
        viewModel.updateQuery("Alice")
        viewModel.selectContact(alice)
        advanceUntilIdle()
        assertEquals(listOf(group), viewModel.uiState.value.groups)
        viewModel.handleBack()
        viewModel.editContact()
        advanceUntilIdle()
        viewModel.updateContactEditor(requireNotNull(viewModel.uiState.value.contactEditor).copy(displayName = "Zed"))
        viewModel.saveContact()
        advanceUntilIdle()
        val saved = requireNotNull(repository.savedContact)
        repository.contacts.value = listOf(alice, saved)
        advanceUntilIdle()
        assertEquals(saved.id, viewModel.uiState.value.navigation.current.selectedId)
        assertEquals("Alice", viewModel.uiState.value.query)
        assertTrue(viewModel.uiState.value.contacts.contains(saved))
        viewModel.handleBack()
        advanceUntilIdle()
        assertEquals(listOf(alice), viewModel.uiState.value.contacts)
        assertEquals("Alice", viewModel.uiState.value.query)
    }

    @Test
    fun RF02UnchangedPopulatedEditorsCloseButActualEditsKeepDiscardProtection() = runTest(dispatcher) {
        val base = contact("member", "Member", "member-email", "member@example.test")
        val member = base.copy(values = base.values + listOf(
            ContactValue("logo", ContactValueKind.LOGO, "", order = 0, binaryReference = "logo-reference"),
            ContactValue("photo-2", ContactValueKind.PHOTO, "", order = 1, binaryReference = "photo-reference-2"),
            ContactValue("photo-1", ContactValueKind.PHOTO, "", order = 0, binaryReference = "photo-reference-1"),
        ))
        val group = ContactGroup(
            accountId = LOCAL_ACCOUNT_ID,
            id = "group",
            name = "Group",
            color = "#5252CC",
            memberships = listOf(GroupMembership(member.id, "member-email")),
        )
        val viewModel = ContactsViewModel(FakeRepository(listOf(member), listOf(group)), directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        advanceUntilIdle()

        viewModel.editGroup(group)
        viewModel.dismissGroupEditor()
        advanceUntilIdle()
        assertNull(viewModel.uiState.value.groupEditor)
        assertFalse(viewModel.uiState.value.showUnsavedConfirmation)

        viewModel.editGroup(group)
        advanceUntilIdle()
        viewModel.updateGroupEditor(requireNotNull(viewModel.uiState.value.groupEditor).copy(name = "Changed"))
        viewModel.dismissGroupEditor()
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.showUnsavedConfirmation)
        assertEquals("Changed", viewModel.uiState.value.groupEditor?.name)
        viewModel.discardEditor()

        viewModel.editContact(member)
        viewModel.dismissContactEditor()
        advanceUntilIdle()
        assertNull(viewModel.uiState.value.contactEditor)
        assertFalse(viewModel.uiState.value.showUnsavedConfirmation)

        viewModel.editContact(member)
        advanceUntilIdle()
        viewModel.updateContactEditor(requireNotNull(viewModel.uiState.value.contactEditor).copy(firstName = "Changed"))
        viewModel.dismissContactEditor()
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.showUnsavedConfirmation)
        assertEquals("Changed", viewModel.uiState.value.contactEditor?.firstName)
    }

    @Test
    fun groupEditorUsesAllCanonicalContactsWhenDirectoryIsFiltered() = runTest(dispatcher) {
        val repository = FakeRepository(
            listOf(
                contact("alice", "Alice", "alice-email", "alice@example.test"),
                contact("bob", "Bob", "bob-email", "bob@example.test"),
            ),
        )
        val viewModel = ContactsViewModel(repository, directoryDispatcher = dispatcher)
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }
        advanceUntilIdle()

        viewModel.updateQuery("Alice")
        advanceUntilIdle()
        assertEquals(listOf("alice"), viewModel.uiState.value.contacts.map { it.id })

        viewModel.editGroup(ContactGroup(LOCAL_ACCOUNT_ID, "friends", "Friends"))
        advanceUntilIdle()

        assertEquals(
            setOf("alice-email", "bob-email"),
            viewModel.uiState.value.groupEditor?.emailOptions?.map { it.emailValueId }?.toSet(),
        )
        collection.cancel()
    }

    @Test
    fun groupEditorOffersEveryEmailAndExplainsNoEmailContacts() = runTest(dispatcher) {
        val multiEmail = CanonicalContact(
            accountId = LOCAL_ACCOUNT_ID,
            id = "multi",
            displayName = "Multi",
            values = listOf(
                ContactValue("secondary", ContactValueKind.EMAIL, "secondary@example.test", order = 0),
                ContactValue(
                    "preferred",
                    ContactValueKind.EMAIL,
                    "preferred@example.test",
                    order = 1,
                    metadata = mapOf("vcardPref" to "1"),
                ),
            ),
        )
        val repository = FakeRepository(
            listOf(multiEmail, CanonicalContact(LOCAL_ACCOUNT_ID, "no-email", displayName = "No email")),
        )
        val viewModel = ContactsViewModel(repository, directoryDispatcher = dispatcher)
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }
        advanceUntilIdle()

        viewModel.editGroup()
        advanceUntilIdle()

        val editor = requireNotNull(viewModel.uiState.value.groupEditor)
        assertEquals(listOf("secondary", "preferred"), editor.emailOptions.map(EmailMembershipOption::emailValueId))
        assertEquals(1, editor.contactsWithoutEmailCount)
        assertTrue(editor.selectedMemberships.isEmpty())
        collection.cancel()
    }

    @Test
    fun groupEditorPersistsTheSelectedColorWithItsMemberships() = runTest(dispatcher) {
        val member = contact("member", "Member", "member-email", "member@example.test")
        val original = ContactGroup(
            accountId = LOCAL_ACCOUNT_ID,
            id = "colored",
            name = "Colored",
            color = "#8080FF",
        )
        val repository = FakeRepository(contacts = listOf(member), groups = listOf(original))
        val viewModel = ContactsViewModel(repository, directoryDispatcher = dispatcher)
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }
        advanceUntilIdle()

        viewModel.editGroup(original)
        advanceUntilIdle()
        val option = requireNotNull(viewModel.uiState.value.groupEditor).emailOptions.single()
        viewModel.toggleGroupMembership(option)
        advanceUntilIdle()
        viewModel.updateGroupEditor(requireNotNull(viewModel.uiState.value.groupEditor).copy(color = "#5252CC"))
        viewModel.saveGroup()
        advanceUntilIdle()

        assertEquals("#5252CC", repository.savedGroup?.color)
        assertEquals(setOf(option.membership), repository.savedGroup?.memberships?.toSet())
        collection.cancel()
    }

    @Test
    fun contactEditorEditsProtonGroupsPerEmailAndSavesOneCompleteAssignmentVector() = runTest(dispatcher) {
        val editedContact = CanonicalContact(
            accountId = LOCAL_ACCOUNT_ID,
            id = "edited",
            displayName = "Edited",
            values = listOf(
                ContactValue("primary", ContactValueKind.EMAIL, "primary@example.test", order = 0),
                ContactValue("secondary", ContactValueKind.EMAIL, "secondary@example.test", order = 1),
            ),
        )
        val repository = FakeRepository(
            contacts = listOf(editedContact),
            groups = listOf(
                ContactGroup(
                    LOCAL_ACCOUNT_ID,
                    "friends",
                    "Friends",
                    memberships = listOf(GroupMembership("edited", "primary")),
                ),
                ContactGroup(LOCAL_ACCOUNT_ID, "work", "Work"),
            ),
        )
        val viewModel = ContactsViewModel(repository, directoryDispatcher = dispatcher)
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }
        advanceUntilIdle()

        viewModel.editContact(editedContact)
        advanceUntilIdle()
        val opened = requireNotNull(viewModel.uiState.value.contactEditor)
        assertEquals(listOf("Friends", "Work"), opened.groupOptions.map(ContactGroupOption::name))
        assertEquals(
            setOf(ContactGroupAssignment("friends", "primary")),
            opened.selectedGroupAssignments,
        )

        viewModel.addContactValue(ContactValueKind.EMAIL)
        advanceUntilIdle()
        val blankEmailId = requireNotNull(viewModel.uiState.value.contactEditor).values
            .single { it.kind == ContactValueKind.EMAIL && it.value.isBlank() }.id
        viewModel.toggleContactGroupAssignment("work", blankEmailId)
        assertFalse(
            ContactGroupAssignment("work", blankEmailId) in
                requireNotNull(viewModel.uiState.value.contactEditor).selectedGroupAssignments,
        )
        viewModel.toggleContactGroupAssignment("friends", "primary")
        viewModel.toggleContactGroupAssignment("work", "secondary")
        viewModel.saveContact()
        advanceUntilIdle()

        assertEquals(
            setOf(ContactGroupAssignment("work", "secondary")),
            repository.savedContactGroupAssignments,
        )
        assertEquals(setOf("friends", "work"), repository.savedManagedGroupIds)
        assertEquals("edited", repository.savedContact?.id)
        assertNull(viewModel.uiState.value.contactEditor)
        collection.cancel()
    }

    @Test
    fun imageEditorReordersPrefersEditsAndDeletesPhotoWithoutTouchingLogos() = runTest(dispatcher) {
        val photoA = ContactValue("photo-a", ContactValueKind.PHOTO, "https://img.example.test/a.png", order = 0)
        val photoB = ContactValue("photo-b", ContactValueKind.PHOTO, "https://img.example.test/b.png", order = 1)
        val logo = ContactValue("logo", ContactValueKind.LOGO, "https://img.example.test/logo.png", order = 0)
        val repository = FakeRepository(listOf(contact("image", "Image", "email", "image@example.test")
            .copy(values = listOf(photoA, photoB, logo))))
        val viewModel = ContactsViewModel(repository, directoryDispatcher = dispatcher)
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }
        advanceUntilIdle()

        viewModel.editContact(repository.contacts.value.single())
        viewModel.moveImage(photoB.id, -1)
        viewModel.preferImage(photoB.id)
        viewModel.updateImage(photoB.id, "https://img.example.test/edited.png")
        viewModel.deleteImage(photoA.id)
        advanceUntilIdle()
        val editor = requireNotNull(viewModel.uiState.value.contactEditor)

        assertEquals(listOf(photoB.id), editor.images.filter { it.kind == ContactValueKind.PHOTO }.map { it.id })
        assertEquals("https://img.example.test/edited.png", editor.images.single { it.id == photoB.id }.value)
        assertTrue(editor.images.single { it.id == photoB.id }.isPrimary)
        assertEquals(logo.copy(isPrimary = true), editor.images.single { it.id == logo.id })
        assertFalse(editor.images.any { it.id == photoA.id })
        collection.cancel()
    }

    @Test
    fun advancedEditorCreatesEditsDeletesValidatesAndPreservesUnknownRawState() = runTest(dispatcher) {
        val unknown = ContactValue(
            "raw-canary", ContactValueKind.UNKNOWN_VCARD_PROPERTY, "opaque", order = 0,
            preservationKey = "raw-canary",
        )
        val original = contact("advanced", "Advanced", "email", "advanced@example.test").copy(
            values = listOf(
                ContactValue("lang", ContactValueKind.LANGUAGE, "en", order = 0),
                ContactValue("gender", ContactValueKind.GENDER, "U", order = 0),
                unknown,
            ),
            preservationEnvelope = com.patmanak.contako.domain.model.PreservationEnvelope(
                rawProperties = mapOf("raw-canary" to "X-CANARY:opaque"),
            ),
        )
        val repository = FakeRepository(listOf(original))
        val viewModel = ContactsViewModel(repository, directoryDispatcher = dispatcher)
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }
        advanceUntilIdle()

        viewModel.editContact(original)
        viewModel.updateContactValue("lang", "fr-CA")
        viewModel.deleteContactValue("gender")
        viewModel.addContactValue(ContactValueKind.CATEGORY)
        advanceUntilIdle()
        val categoryId = requireNotNull(viewModel.uiState.value.contactEditor).values
            .single { it.kind == ContactValueKind.CATEGORY }.id
        viewModel.updateContactValue(categoryId, "Friends")
        viewModel.saveContact()
        advanceUntilIdle()

        val saved = requireNotNull(repository.savedContact)
        assertEquals("fr-CA", saved.values.single { it.kind == ContactValueKind.LANGUAGE }.value)
        assertEquals("Friends", saved.values.single { it.kind == ContactValueKind.CATEGORY }.value)
        assertFalse(saved.values.any { it.kind == ContactValueKind.GENDER })
        assertEquals(unknown, saved.values.single { it.kind == ContactValueKind.UNKNOWN_VCARD_PROPERTY })
        assertEquals(original.preservationEnvelope, saved.preservationEnvelope)
        assertNull(viewModel.uiState.value.contactEditor)
        collection.cancel()
    }

    @Test
    fun importedOrganizationEditsKeepCompanyDepartmentWireAndGeneratedNameConsistentAcrossEchoes() = runTest(dispatcher) {
        val codec = ProtonContactVCardCodec()
        val remote = Contact(UserId("synthetic-user"), ContactId("organization-fixture"), "Remote name", emptyList())
        fun card(fields: String) = "BEGIN:VCARD\r\nVERSION:4.0\r\nUID:organization-fixture\r\n$fields\r\nEND:VCARD\r\n"
        fun decode(signed: String, privateCard: String) = codec.decode(LOCAL_ACCOUNT_ID, remote, listOf(
            ProtonPlainContactCard(ContactCardType.Signed, signed),
            ProtonPlainContactCard(ContactCardType.EncryptedAndSigned, privateCard)))
        val original = decode(card("FN:Before / Sales / Europe / Squad"),
            card("X-CONTAKO-AUTO-FN:Before / Sales / Europe / Squad\r\nORG;X-KEEP=opaque:Before;Sales;Europe;Squad"))
        val organization = original.valuesOf(ContactValueKind.ORGANIZATION).single()
        val repository = FakeRepository(listOf(original))
        val model = ContactsViewModel(repository, directoryDispatcher = dispatcher)
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        advanceUntilIdle()
        model.editContact(original)
        // Legacy callers edit the company, never the flattened multi-unit summary.
        model.updateContactValue(organization.id, "Café / Studio-Next")
        model.updateOrganizationComponent(organization.id, OrganizationPolicy.DEPARTMENT, "Research")
        model.saveContact()
        advanceUntilIdle()
        var saved = requireNotNull(repository.savedContact)
        val edited = saved.valuesOf(ContactValueKind.ORGANIZATION).single()
        assertEquals(organization.id, edited.id)
        assertEquals(organization.preservationKey, edited.preservationKey)
        assertEquals(organization.metadata, edited.metadata)
        assertEquals("Europe", edited.components["component_2"])
        assertEquals("Squad", edited.components["component_3"])
        for (department in listOf("Research", "")) {
            val expected = listOf("Café / Studio-Next", department, "Europe", "Squad")
                .filter(String::isNotEmpty).joinToString(" / ")
            repeat(2) {
                val wire = codec.encode(saved)
                val orgLine = wire.encryptedPrivate.lineSequence().single { it.startsWith("ORG") }.trimEnd('\r')
                assertTrue(orgLine.substringBefore(':').contains("X-KEEP=opaque"))
                assertEquals("Café / Studio-Next;$department;Europe;Squad", orgLine.substringAfter(':'))
                assertTrue(wire.signed.contains("FN;PREF=1:$expected"))
                val projected = CanonicalAndroidContactMapper().project(saved).rows.single { it.kind == AndroidRowKind.ORGANIZATION }
                assertEquals("Café / Studio-Next", projected.components[AndroidComponent.COMPANY])
                assertEquals(department, projected.components[AndroidComponent.DEPARTMENT])
                saved = decode(wire.signed, wire.encryptedPrivate)
                assertEquals("", saved.displayName)
                assertEquals(expected, saved.resolvedDisplayName)
                assertEquals(expected, saved.valuesOf(ContactValueKind.ORGANIZATION).single().value)
            }
            if (department.isNotEmpty()) {
                model.editContact(saved)
                model.updateOrganizationComponent(saved.valuesOf(ContactValueKind.ORGANIZATION).single().id,
                    OrganizationPolicy.DEPARTMENT, "")
                model.saveContact()
                advanceUntilIdle()
                saved = requireNotNull(repository.savedContact)
            }
        }
        collection.cancel()
    }

    @Test
    fun repeatableValuesSupportCustomLabelsAndReordering() = runTest(dispatcher) {
        val contact = contact("repeat", "Repeat", "email-a", "a@example.test").copy(
            values = listOf(
                ContactValue("email-a", ContactValueKind.EMAIL, "a@example.test", order = 0),
                ContactValue("email-b", ContactValueKind.EMAIL, "b@example.test", order = 1),
            ),
        )
        val repository = FakeRepository(listOf(contact))
        val viewModel = ContactsViewModel(repository, directoryDispatcher = dispatcher)
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        advanceUntilIdle()

        viewModel.editContact(contact)
        viewModel.updateContactValueLabel("email-b", "Other")
        viewModel.moveContactValue("email-b", -1)
        advanceUntilIdle()
        val edited = viewModel.uiState.value.contactEditor!!.values
        assertEquals(listOf("email-b", "email-a"), edited.sortedBy(ContactValue::order).map { it.id })
        assertEquals("Other", edited.single { it.id == "email-b" }.label)

        collection.cancel()
    }

    @Test
    fun hiddenCategorySurvivesAnUnrelatedEditorSave() = runTest(dispatcher) {
        val category = ContactValue("category", ContactValueKind.CATEGORY, "Friends", order = 0)
        val original = contact("category-contact", "Before", "email", "category@example.test").copy(
            values = listOf(
                ContactValue("email", ContactValueKind.EMAIL, "category@example.test", order = 0),
                category,
            ),
        )
        val repository = FakeRepository(listOf(original))
        val viewModel = ContactsViewModel(repository, directoryDispatcher = dispatcher)
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }
        advanceUntilIdle()

        viewModel.editContact(original)
        advanceUntilIdle()
        val editor = requireNotNull(viewModel.uiState.value.contactEditor)
        viewModel.updateContactEditor(editor.copy(displayName = "After"))
        viewModel.saveContact()
        advanceUntilIdle()

        val saved = requireNotNull(repository.savedContact)
        assertEquals("After", saved.displayName)
        assertEquals(category, saved.values.single { it.kind == ContactValueKind.CATEGORY })
        collection.cancel()
    }

    @Test
    fun repeatableValuesCanPromoteOneExplicitPreferredValueWithoutLosingOrder() = runTest(dispatcher) {
        val contact = contact("preferred", "Preferred", "email-a", "a@example.test").copy(
            values = listOf(
                ContactValue(
                    "email-a",
                    ContactValueKind.EMAIL,
                    "a@example.test",
                    order = 0,
                    metadata = mapOf(CanonicalPrimaryValuePolicy.VCARD_PREF_METADATA to "1"),
                ),
                ContactValue("email-b", ContactValueKind.EMAIL, "b@example.test", order = 1),
            ),
        )
        val repository = FakeRepository(listOf(contact))
        val viewModel = ContactsViewModel(repository, directoryDispatcher = dispatcher)
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }
        advanceUntilIdle()

        viewModel.editContact(contact)
        advanceUntilIdle()
        viewModel.preferContactValue("email-b")
        advanceUntilIdle()
        val values = requireNotNull(viewModel.uiState.value.contactEditor).values

        assertEquals(listOf("email-a", "email-b"), values.sortedBy(ContactValue::order).map(ContactValue::id))
        assertEquals("1", values.single { it.id == "email-b" }.metadata[CanonicalPrimaryValuePolicy.VCARD_PREF_METADATA])
        assertEquals("2", values.single { it.id == "email-a" }.metadata[CanonicalPrimaryValuePolicy.VCARD_PREF_METADATA])
        collection.cancel()
    }

    @Test
    fun postalAddressEditorDerivesDisplayValueAndPreservesUneditedComponents() = runTest(dispatcher) {
        val address = ContactValue(
            id = "address",
            kind = ContactValueKind.POSTAL_ADDRESS,
            value = "Building A, 1 Main Street, Paris, France",
            order = 0,
            components = mapOf(
                "extended" to "Building A",
                "street" to "1 Main Street",
                "locality" to "Paris",
                "country" to "France",
            ),
        )
        val original = contact("address-contact", "Address", "email", "address@example.test")
            .copy(values = listOf(address))
        val repository = FakeRepository(listOf(original))
        val viewModel = ContactsViewModel(repository, directoryDispatcher = dispatcher)
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }
        advanceUntilIdle()

        viewModel.editContact(original)
        viewModel.updatePostalAddressComponent("address", "locality", "Lyon")
        viewModel.saveContact()
        advanceUntilIdle()

        val saved = requireNotNull(repository.savedContact).values.single()
        assertEquals("Building A", saved.components["extended"])
        assertEquals("1 Main Street", saved.components["street"])
        assertEquals("Lyon", saved.components["locality"])
        assertEquals("France", saved.components["country"])
        assertEquals("Building A, 1 Main Street, Lyon, France", saved.value)
        collection.cancel()
    }

    @Test
    fun advancedEditorRejectsPrivateKeyWithoutSavingOrDiscardingDraft() = runTest(dispatcher) {
        val repository = FakeRepository(emptyList())
        val viewModel = ContactsViewModel(repository, directoryDispatcher = dispatcher)
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }
        advanceUntilIdle()

        viewModel.editContact()
        viewModel.addContactValue(ContactValueKind.PUBLIC_KEY)
        advanceUntilIdle()
        val keyId = requireNotNull(viewModel.uiState.value.contactEditor).values.single().id
        viewModel.updateContactValue(keyId, "-----BEGIN PRIVATE KEY-----")
        viewModel.saveContact()
        advanceUntilIdle()

        val editor = requireNotNull(viewModel.uiState.value.contactEditor)
        assertEquals(UiMessage.INVALID_PUBLIC_KEY, editor.fieldErrors.getValue(keyId))
        assertEquals("-----BEGIN PRIVATE KEY-----", editor.values.single().value)
        assertNull(repository.savedContact)
        collection.cancel()
    }

    @Test
    fun privateKeyDraftIsNotPersistedInSavedStateOrProcessRecreation() = runTest(dispatcher) {
        val savedState = SavedStateHandle()
        val repository = FakeRepository(emptyList())
        val viewModel = ContactsViewModel(repository, savedStateHandle = savedState, directoryDispatcher = dispatcher)
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }
        advanceUntilIdle()

        viewModel.editContact()
        viewModel.addContactValue(ContactValueKind.PUBLIC_KEY)
        advanceUntilIdle()
        val keyId = requireNotNull(viewModel.uiState.value.contactEditor).values.single().id
        viewModel.updateContactValue(keyId, "-----BEGIN PRIVATE KEY-----")
        viewModel.saveContact()
        advanceUntilIdle()

        assertNull(repository.savedContact)
        assertFalse(savedState.keys().any { key -> savedState.get<Any?>(key).toString().contains("PRIVATE KEY") })
        val recreated = ContactsViewModel(repository, savedStateHandle = savedState, directoryDispatcher = dispatcher)
        val recreatedCollection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            recreated.uiState.collect {}
        }
        advanceUntilIdle()
        assertNull(recreated.uiState.value.contactEditor)
        collection.cancel()
        recreatedCollection.cancel()
    }

    @Test
    fun advancedFamilyMatrixCreatesEditsDeletesAndRetainsInvalidDrafts() = runTest(dispatcher) {
        val cases = listOf(
            AdvancedCase(ContactValueKind.LANGUAGE, "en", "fr-CA", "not_a_tag"),
            AdvancedCase(ContactValueKind.TIME_ZONE, "+01:00", "Europe/Paris", "Europe;Paris"),
            AdvancedCase(ContactValueKind.GENDER, "F", "O;nonbinary", "X"),
            AdvancedCase(ContactValueKind.PUBLIC_KEY, "https://keys.example.test/a", "https://keys.example.test/b", "http://keys.example.test/a"),
            AdvancedCase(ContactValueKind.MEMBER, "urn:uuid:00000000-0000-0000-0000-000000000001", "member-value", "bad\u202Evalue"),
            AdvancedCase(ContactValueKind.CATEGORY, "Friends", "Work", "bad\u202Evalue"),
            AdvancedCase(ContactValueKind.ROLE, "Researcher", "Reviewer", "bad\u202Evalue"),
            AdvancedCase(ContactValueKind.LOGO, "https://img.example.test/a.png", "https://img.example.test/b.png", "http://img.example.test/a.png"),
        )

        cases.forEach { case ->
            val repository = FakeRepository(emptyList())
            val viewModel = ContactsViewModel(repository, directoryDispatcher = dispatcher)
            val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                viewModel.uiState.collect {}
            }
            advanceUntilIdle()
            viewModel.editContact()
            if (case.kind == ContactValueKind.LOGO) viewModel.addImage(case.kind) else viewModel.addContactValue(case.kind)
            advanceUntilIdle()
            val created = requireNotNull(viewModel.uiState.value.contactEditor).let { editor ->
                (editor.values + editor.images).single { it.kind == case.kind }
            }
            if (case.kind == ContactValueKind.LOGO) {
                viewModel.updateImage(created.id, case.created)
                viewModel.preferImage(created.id)
                viewModel.updateImage(created.id, case.edited)
            } else {
                viewModel.updateContactValue(created.id, case.created)
                viewModel.updateContactValue(created.id, case.edited)
            }
            viewModel.saveContact()
            advanceUntilIdle()
            assertEquals(case.edited, requireNotNull(repository.savedContact).values.single().value)

            val saved = requireNotNull(repository.savedContact)
            repository.savedContact = null
            viewModel.editContact(saved)
            if (case.kind == ContactValueKind.LOGO) {
                viewModel.updateImage(created.id, case.invalid)
            } else {
                viewModel.updateContactValue(created.id, case.invalid)
            }
            viewModel.saveContact()
            advanceUntilIdle()
            val rejected = requireNotNull(viewModel.uiState.value.contactEditor)
            assertTrue("${case.kind} must reject its invalid fixture", created.id in rejected.fieldErrors)
            assertEquals(case.invalid, (rejected.values + rejected.images).single().value)
            assertNull(repository.savedContact)

            if (case.kind == ContactValueKind.LOGO) viewModel.deleteImage(created.id) else viewModel.deleteContactValue(created.id)
            viewModel.saveContact()
            advanceUntilIdle()
            assertTrue(requireNotNull(repository.savedContact).values.none { it.kind == case.kind })
            collection.cancel()
        }
    }

    @Test
    fun delayedImageResultCannotMutateANewerContactDraft() = runTest(dispatcher) {
        val viewModel = ContactsViewModel(FakeRepository(emptyList()), directoryDispatcher = dispatcher)
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }
        advanceUntilIdle()

        viewModel.editContact()
        advanceUntilIdle()
        val oldGeneration = requireNotNull(viewModel.uiState.value.contactEditor).draftGeneration
        viewModel.discardEditor()
        viewModel.editContact()
        advanceUntilIdle()
        val currentGeneration = requireNotNull(viewModel.uiState.value.contactEditor).draftGeneration

        viewModel.applySelectedImage(
            draftGeneration = oldGeneration,
            kind = ContactValueKind.PHOTO,
            imageId = null,
            value = "data:image/png;base64,AA==",
        )
        advanceUntilIdle()
        assertTrue(requireNotNull(viewModel.uiState.value.contactEditor).images.isEmpty())

        viewModel.applySelectedImage(
            draftGeneration = currentGeneration,
            kind = ContactValueKind.PHOTO,
            imageId = null,
            value = "data:image/png;base64,AA==",
        )
        advanceUntilIdle()
        assertEquals(1, requireNotNull(viewModel.uiState.value.contactEditor).images.size)
        collection.cancel()
    }

    @Test
    fun delayedReplacementCannotMutateAnotherImageAfterItsTargetWasDeleted() = runTest(dispatcher) {
        val removed = ContactValue("photo-a", ContactValueKind.PHOTO, "data:image/png;base64,AA==", order = 0)
        val retained = ContactValue("photo-b", ContactValueKind.PHOTO, "data:image/png;base64,BB==", order = 1)
        val viewModel = ContactsViewModel(FakeRepository(emptyList()), directoryDispatcher = dispatcher)
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }
        advanceUntilIdle()

        viewModel.editContact(
            CanonicalContact(
                accountId = LOCAL_ACCOUNT_ID,
                id = "image-target",
                values = listOf(removed, retained),
            ),
        )
        advanceUntilIdle()
        val generation = requireNotNull(viewModel.uiState.value.contactEditor).draftGeneration
        viewModel.deleteImage(removed.id)
        advanceUntilIdle()

        viewModel.applySelectedImage(
            draftGeneration = generation,
            kind = ContactValueKind.PHOTO,
            imageId = removed.id,
            value = "data:image/png;base64,CC==",
        )
        advanceUntilIdle()

        val editor = requireNotNull(viewModel.uiState.value.contactEditor)
        assertEquals(listOf(retained.id), editor.images.map(ContactValue::id))
        assertEquals(retained.value, editor.images.single().value)
        assertEquals(UiMessage.INVALID_IMAGE, editor.validationError)
        collection.cancel()
    }

    @Test
    fun newCustomDateIsMarkedLocalOnlyBeforeAndAfterSave() = runTest(dispatcher) {
        val repository = FakeRepository(emptyList())
        val viewModel = ContactsViewModel(repository, directoryDispatcher = dispatcher)
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }
        advanceUntilIdle()
        viewModel.editContact()
        viewModel.addContactValue(ContactValueKind.CUSTOM_DATE)
        advanceUntilIdle()
        val customDate = requireNotNull(viewModel.uiState.value.contactEditor).values.single()
        assertEquals("LOCAL_ONLY", customDate.metadata["syncDisposition"])
        viewModel.updateContactValue(customDate.id, "2026-08-04")
        viewModel.saveContact()
        advanceUntilIdle()
        assertEquals("LOCAL_ONLY", requireNotNull(repository.savedContact).values.single().metadata["syncDisposition"])
        collection.cancel()
    }

    @Test
    fun dirtyEditorBackRequiresConfirmationAndPreservesDraft() = runTest(dispatcher) {
        val viewModel = ContactsViewModel(FakeRepository(emptyList()), directoryDispatcher = dispatcher)
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }
        advanceUntilIdle()
        viewModel.editContact()
        advanceUntilIdle()
        viewModel.updateContactEditor(requireNotNull(viewModel.uiState.value.contactEditor).copy(firstName = "Draft"))
        advanceUntilIdle()

        assertTrue(viewModel.handleBack())
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.showUnsavedConfirmation)
        assertEquals("Draft", viewModel.uiState.value.contactEditor?.firstName)
        viewModel.keepEditing()
        advanceUntilIdle()
        assertFalse(viewModel.uiState.value.showUnsavedConfirmation)
        assertEquals("Draft", viewModel.uiState.value.contactEditor?.firstName)
        viewModel.requestEditorDismiss()
        viewModel.discardEditor()
        advanceUntilIdle()
        assertNull(viewModel.uiState.value.contactEditor)
        collection.cancel()
    }

    @Test
    fun syncRecoveryBoundaryPublishesDashboardAndControlsRepair() = runTest(dispatcher) {
        val recovery = FakeSyncRecoveryDataSource()
        val viewModel = ContactsViewModel(FakeRepository(emptyList()), recovery, directoryDispatcher = dispatcher)
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }

        SyncDashboardState.entries.forEach { dashboardState ->
            recovery.status.value = SyncDashboardSnapshot(dashboardState, pendingMutationCount = 3)
            advanceUntilIdle()
            assertEquals(dashboardState, viewModel.uiState.value.syncDashboard.state)
        }

        recovery.requireConfirmation = true
        viewModel.startRepair()
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.showRepairConfirmation)
        viewModel.confirmRepair()
        advanceUntilIdle()
        assertEquals(listOf(false, true), recovery.repairConfirmations)

        recovery.repair.value = RepairProgress(RepairPhase.ANDROID_PROJECTION, 2, 4, false)
        advanceUntilIdle()
        assertEquals(2L, viewModel.uiState.value.repairProgress?.completedUnits)
        viewModel.cancelRepair()
        advanceUntilIdle()
        assertEquals(1, recovery.cancelCount)
        collection.cancel()
    }

    @Test
    fun syncNowRequestsAnOrdinaryPassOnTheInjectedAccountScope() = runTest(dispatcher) {
        val recovery = FakeSyncRecoveryDataSource()
        val viewModel = ContactsViewModel(
            repository = FakeRepository(emptyList()),
            syncRecoveryDataSource = recovery,
            accountId = "engine-scope", directoryDispatcher = dispatcher
        )

        viewModel.syncNow()
        advanceUntilIdle()

        // A manual pass MUST reach the runner, and it MUST be scoped to the account the
        // synchronization engine actually runs on rather than the local UI alias.
        assertEquals(listOf("engine-scope"), recovery.syncRequestedAccounts)
        assertEquals(0, recovery.repairConfirmations.size)
    }

    @Test
    fun openingAContactFromAGroupSwitchesToContactsAndSelectsIt() = runTest(dispatcher) {
        val contact = contact("contact-1", "Ada", "email-1", "ada@example.test")
        val viewModel = ContactsViewModel(repository = FakeRepository(listOf(contact)), directoryDispatcher = dispatcher)
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }
        viewModel.selectDestination(RootDestination.GROUPS)
        advanceUntilIdle()

        viewModel.openContactFromGroup(contact)
        advanceUntilIdle()

        // Group members are contacts, so opening one must land on the same detail screen the
        // Contacts directory uses rather than a second, divergent presentation.
        val navigation = viewModel.uiState.value.navigation
        assertEquals(RootDestination.CONTACTS, navigation.destination)
        assertEquals("contact-1", navigation.current.selectedId)
        collection.cancel()
    }

    @Test
    fun androidDegradationIsReportedSeparatelyFromPendingChanges() = runTest(dispatcher) {
        val recovery = FakeSyncRecoveryDataSource()
        val viewModel = ContactsViewModel(
            repository = FakeRepository(emptyList()),
            syncRecoveryDataSource = recovery, directoryDispatcher = dispatcher
        )
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }

        // Android degradation with an empty outbox previously surfaced as a generic blocked state
        // claiming changes needed attention, which was untrue and unactionable.
        recovery.status.value = SyncDashboardSnapshot(
            state = SyncDashboardState.ANDROID_DEGRADED,
            pendingMutationCount = 0,
        )
        advanceUntilIdle()

        val dashboard = viewModel.uiState.value.syncDashboard
        assertEquals(SyncDashboardState.ANDROID_DEGRADED, dashboard.state)
        assertEquals(0, dashboard.pendingMutationCount)
        collection.cancel()
    }

    @Test
    fun syncActivityIsSurfacedSoARequestedPassIsVisible() = runTest(dispatcher) {
        val recovery = FakeSyncRecoveryDataSource()
        val viewModel = ContactsViewModel(
            repository = FakeRepository(emptyList()),
            syncRecoveryDataSource = recovery, directoryDispatcher = dispatcher
        )
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }

        assertEquals(SyncActivity.IDLE, viewModel.uiState.value.syncActivity)

        // A pass may start and finish in the same durable state; activity is what proves it ran.
        recovery.activity.value = SyncActivity.RUNNING
        advanceUntilIdle()
        assertEquals(SyncActivity.RUNNING, viewModel.uiState.value.syncActivity)

        recovery.activity.value = SyncActivity.IDLE
        advanceUntilIdle()
        assertEquals(SyncActivity.IDLE, viewModel.uiState.value.syncActivity)
        collection.cancel()
    }

    @Test
    fun contactsPermissionRequestUsesUiBoundary() = runTest(dispatcher) {
        val permission = FakeContactsPermissionBoundary(false)
        val viewModel = ContactsViewModel(
            repository = FakeRepository(emptyList()),
            contactsPermissionBoundary = permission, directoryDispatcher = dispatcher
        )
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }
        advanceUntilIdle()
        assertFalse(viewModel.uiState.value.contactsPermissionGranted)
        assertEquals(ContactsPermissionAction.REQUEST, viewModel.uiState.value.contactsPermissionAction)
        viewModel.requestContactsPermission()
        assertEquals(1, permission.requestCount)
        permission.action.value = ContactsPermissionAction.OPEN_SETTINGS
        advanceUntilIdle()
        assertEquals(ContactsPermissionAction.OPEN_SETTINGS, viewModel.uiState.value.contactsPermissionAction)
        permission.granted.value = true
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.contactsPermissionGranted)
        collection.cancel()
    }

    @Test
    fun sectionNavigationPreservesLocalQueryAndDoesNotTouchRepository() = runTest(dispatcher) {
        val repository = FakeRepository(listOf(contact("alice", "Alice", "email", "alice@example.test")))
        val viewModel = ContactsViewModel(repository, directoryDispatcher = dispatcher)
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }
        advanceUntilIdle()

        viewModel.updateQuery("ali")
        viewModel.updateScroll(12, 4)
        advanceUntilIdle()

        assertEquals("ali", viewModel.uiState.value.query)
        assertEquals(12, viewModel.uiState.value.navigation.current.scrollIndex)
        assertEquals(1, repository.contactsObserveCount)
        collection.cancel()
    }

    @Test
    fun confirmedDeletionClearsTheMatchingDestinationSelection() = runTest(dispatcher) {
        val contact = contact("selected-contact", "Selected", "email", "selected@example.test")
        val group = ContactGroup(
            accountId = LOCAL_ACCOUNT_ID,
            id = "selected-group",
            name = "Selected group",
        )
        val viewModel = ContactsViewModel(FakeRepository(listOf(contact), listOf(group)), directoryDispatcher = dispatcher)
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }
        advanceUntilIdle()

        viewModel.selectContact(contact)
        viewModel.requestContactDeletion(contact)
        viewModel.confirmContactDeletion()
        advanceUntilIdle()
        assertNull(viewModel.uiState.value.navigation.current.selectedId)

        viewModel.selectDestination(RootDestination.GROUPS)
        viewModel.selectGroup(group)
        viewModel.requestGroupDeletion(group)
        viewModel.confirmGroupDeletion()
        advanceUntilIdle()
        assertNull(viewModel.uiState.value.navigation.current.selectedId)
        collection.cancel()
    }

    private fun contact(id: String, name: String, emailId: String, email: String) = CanonicalContact(
        accountId = LOCAL_ACCOUNT_ID,
        id = id,
        firstName = name,
        values = listOf(ContactValue(emailId, ContactValueKind.EMAIL, email, order = 0)),
    )

    private data class AdvancedCase(
        val kind: ContactValueKind,
        val created: String,
        val edited: String,
        val invalid: String,
    )

    @Test fun affectedGroupReviewRemainsAvailableOutsideTheSearchFilter() = runTest(dispatcher) {
        val group = ContactGroup(LOCAL_ACCOUNT_ID, "hidden-group", "Synthetic group")
        val recovery = FakeSyncRecoveryDataSource()
        recovery.status.value = SyncDashboardSnapshot(SyncDashboardState.BLOCKED,
            blockedItems = listOf(com.patmanak.contako.domain.sync.SyncBlockedItem(group.id,
                com.patmanak.contako.domain.sync.SyncBlockedItemType.GROUP, group.name, false,
                com.patmanak.contako.domain.sync.SyncProblem.VALIDATION_REJECTED)))
        val model = ContactsViewModel(FakeRepository(emptyList(), listOf(group)), recovery, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        model.selectDestination(RootDestination.GROUPS)
        model.updateQuery("nonmatching")
        model.openSecondary(SecondaryDestination.ACTIONS)
        advanceUntilIdle()
        assertTrue(model.uiState.value.groups.isEmpty())
        assertEquals(listOf(group), model.uiState.value.actionGroups)
        assertEquals(com.patmanak.contako.domain.sync.SyncIssueAction.REVIEW_ITEM,
            currentSyncIssues(model.uiState.value, emptyList()).single().advice.action)
        model.openAffectedGroup(group.id)
        advanceUntilIdle()
        assertEquals(RootDestination.GROUPS, model.uiState.value.navigation.destination)
        assertEquals(group.id, model.uiState.value.navigation.current.selectedId)
    }

    @Test fun reviewingABlockedLegacyGroupDoesNotSaveOrRetryUntilAnExplicitSave() = runTest(dispatcher) {
        val group = ContactGroup(LOCAL_ACCOUNT_ID, "legacy-group", "Synthetic group", revision = 7, pendingMutationRevision = 7)
        val repository = FakeRepository(emptyList(), listOf(group))
        val recovery = FakeSyncRecoveryDataSource()
        val before = SyncDashboardSnapshot(SyncDashboardState.BLOCKED,
            blockedItems = listOf(com.patmanak.contako.domain.sync.SyncBlockedItem(group.id,
                com.patmanak.contako.domain.sync.SyncBlockedItemType.GROUP, group.name, false,
                com.patmanak.contako.domain.sync.SyncProblem.GROUP_REVIEW_REQUIRED)))
        recovery.status.value = before
        val model = ContactsViewModel(repository, recovery, directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        advanceUntilIdle()
        model.openAffectedGroup(group.id)
        advanceUntilIdle()
        assertEquals(group.id, model.uiState.value.navigation.current.selectedId)
        assertEquals(0, repository.groupSaveCount)
        assertEquals(before, recovery.status.value)
        assertTrue(recovery.syncRequestedAccounts.isEmpty())
        model.editGroup(group)
        advanceUntilIdle()
        assertEquals(0, repository.groupSaveCount)
        model.saveGroup()
        advanceUntilIdle()
        assertEquals(1, repository.groupSaveCount)
        assertEquals(group, repository.savedGroup)
    }

    @Test fun lateGroupReviewCannotNavigateToAnotherOwnerOrADeletedGroup() = runTest(dispatcher) {
        for (group in listOf(ContactGroup("foreign-owner", "group", "Foreign group"),
            ContactGroup(LOCAL_ACCOUNT_ID, "group", "Deleted group", isDeleted = true))) {
            val model = ContactsViewModel(FakeRepository(emptyList(), listOf(group)), directoryDispatcher = dispatcher)
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
            advanceUntilIdle()
            val before = model.uiState.value.navigation
            model.openAffectedGroup(group.id)
            advanceUntilIdle()
            assertEquals(before, model.uiState.value.navigation)
        }
        val group = ContactGroup(LOCAL_ACCOUNT_ID, "retired-owner-group", "Previous group")
        val gate = AccountLifecycleAdmission()
        val model = ContactsViewModel(FakeRepository(emptyList(), listOf(group)), mutationAdmission = gate,
            directoryDispatcher = dispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        advanceUntilIdle()
        gate.cleanup { }
        advanceUntilIdle()
        val before = model.uiState.value.navigation
        model.openAffectedGroup(group.id)
        advanceUntilIdle()
        assertEquals(before, model.uiState.value.navigation)
    }

    @Test fun targetedPreviewIsReadOnlyAndRepeatedConfirmQueuesTheExactPreviewOnce() = runTest(dispatcher) {
        val kind = com.patmanak.contako.domain.sync.TargetedRecoveryKind.ANDROID_COPY
        val preview = com.patmanak.contako.domain.sync.TargetedRecoveryPreview(kind, "target", "proof", 4, 2)
        val finish = CompletableDeferred<Unit>()
        var queued = 0
        val recovery = object : SyncRecoveryDataSource by EmptySyncRecoveryDataSource {
            override suspend fun previewTargetedRecovery(accountId: String,
                kind: com.patmanak.contako.domain.sync.TargetedRecoveryKind, targetId: String) = preview
            override suspend fun requestTargetedRecovery(accountId: String,
                expected: com.patmanak.contako.domain.sync.TargetedRecoveryPreview): com.patmanak.contako.domain.sync.TargetedRecoveryQueueResult {
                assertEquals(preview, expected)
                queued++
                finish.await()
                return com.patmanak.contako.domain.sync.TargetedRecoveryQueueResult.QUEUED
            }
            override suspend fun requestSync(accountId: String) = error("Preview must not start ordinary synchronization")
        }
        val model = ContactsViewModel(FakeRepository(emptyList()), recovery, directoryDispatcher = dispatcher)
        model.openTargetedRecovery(kind, "target")
        runCurrent()
        assertEquals(0, queued)
        assertEquals(preview, model.targetedRecoveryPanel.value.preview)
        model.confirmTargetedRecovery()
        model.confirmTargetedRecovery()
        runCurrent()
        assertEquals(1, queued)
        assertTrue(model.targetedRecoveryPanel.value.submitting)
        finish.complete(Unit)
        runCurrent()
        assertNull(model.targetedRecoveryPanel.value.kind)
    }

    @Test fun staleTargetedPreviewCannotReappearAfterOwnerCleanup() = runTest(dispatcher) {
        val kind = com.patmanak.contako.domain.sync.TargetedRecoveryKind.PROTON_CARD
        val finish = CompletableDeferred<Unit>()
        val gate = AccountLifecycleAdmission()
        val recovery = object : SyncRecoveryDataSource by EmptySyncRecoveryDataSource {
            override suspend fun previewTargetedRecovery(accountId: String,
                kind: com.patmanak.contako.domain.sync.TargetedRecoveryKind, targetId: String): com.patmanak.contako.domain.sync.TargetedRecoveryPreview {
                finish.await()
                return com.patmanak.contako.domain.sync.TargetedRecoveryPreview(kind, "old-owner", "proof", null, null)
            }
            override suspend fun requestTargetedRecovery(accountId: String,
                expected: com.patmanak.contako.domain.sync.TargetedRecoveryPreview): com.patmanak.contako.domain.sync.TargetedRecoveryQueueResult =
                error("Old owner must not queue recovery")
        }
        val model = ContactsViewModel(FakeRepository(emptyList()), recovery, mutationAdmission = gate, directoryDispatcher = dispatcher)
        model.openTargetedRecovery(kind, "old-owner")
        runCurrent()
        gate.cleanup { }
        runCurrent()
        finish.complete(Unit)
        runCurrent()
        assertNull(model.targetedRecoveryPanel.value.kind)
        model.confirmTargetedRecovery()
    }

    @Test fun unmetTargetedPrerequisiteCannotBeConfirmed() = runTest(dispatcher) {
        val kind = com.patmanak.contako.domain.sync.TargetedRecoveryKind.ANDROID_COPY
        val recovery = object : SyncRecoveryDataSource by EmptySyncRecoveryDataSource {
            override suspend fun previewTargetedRecovery(accountId: String,
                kind: com.patmanak.contako.domain.sync.TargetedRecoveryKind, targetId: String) =
                com.patmanak.contako.domain.sync.TargetedRecoveryPreview(kind, "target", "proof", 4, 2,
                    prerequisite = com.patmanak.contako.domain.sync.TargetedRecoveryPrerequisite.ANDROID_CONTEXT)
            override suspend fun requestTargetedRecovery(accountId: String,
                expected: com.patmanak.contako.domain.sync.TargetedRecoveryPreview): com.patmanak.contako.domain.sync.TargetedRecoveryQueueResult =
                error("Unmet prerequisite cannot queue work")
        }
        val model = ContactsViewModel(FakeRepository(emptyList()), recovery, directoryDispatcher = dispatcher)
        model.openTargetedRecovery(kind, "target")
        runCurrent()
        assertFalse(requireNotNull(model.targetedRecoveryPanel.value.preview).canQueue)
        model.confirmTargetedRecovery()
        runCurrent()
        assertFalse(model.targetedRecoveryPanel.value.submitting)
    }

    @Test fun aPreviewForADifferentTargetCannotAuthorizeRecovery() = runTest(dispatcher) {
        val kind = com.patmanak.contako.domain.sync.TargetedRecoveryKind.ANDROID_COPY
        val recovery = object : SyncRecoveryDataSource by EmptySyncRecoveryDataSource {
            override suspend fun previewTargetedRecovery(accountId: String,
                kind: com.patmanak.contako.domain.sync.TargetedRecoveryKind, targetId: String) =
                com.patmanak.contako.domain.sync.TargetedRecoveryPreview(kind, "other-target", "proof", 4, 2)
            override suspend fun requestTargetedRecovery(accountId: String,
                expected: com.patmanak.contako.domain.sync.TargetedRecoveryPreview): com.patmanak.contako.domain.sync.TargetedRecoveryQueueResult =
                error("A different target must never be queued")
        }
        val model = ContactsViewModel(FakeRepository(emptyList()), recovery, directoryDispatcher = dispatcher)
        model.openTargetedRecovery(kind, "selected-target")
        runCurrent()
        assertNull(model.targetedRecoveryPanel.value.preview)
        assertTrue(model.targetedRecoveryPanel.value.failed)
        model.confirmTargetedRecovery()
        runCurrent()
        assertFalse(model.targetedRecoveryPanel.value.submitting)
    }

    private fun conflictDetail(local: CanonicalContact) = ContactConflictDetail(
        ContactConflictSummary(local.id, "synthetic-generation", local.revision, "synthetic-remote-version", null),
        local, local.copy(firstName = "Proton synthetic"), localPreview = local,
        protonPreview = local.copy(firstName = "Proton synthetic"),
    )

    private class ConflictDetails(initial: ContactConflictDetail) : SyncRecoveryDataSource by EmptySyncRecoveryDataSource {
        var current: ContactConflictDetail? = initial
        val rows = MutableStateFlow(listOf(initial.summary))
        var loads = 0
        var choices = 0
        var beforeChoice: suspend () -> Unit = {}
        override fun observeConflicts(accountId: String) = rows
        override suspend fun loadConflict(accountId: String, contactId: String): ContactConflictDetail? {
            loads++
            return current
        }
        override suspend fun chooseConflict(accountId: String, expected: ContactConflictSummary,
            choice: ContactConflictChoice): Boolean {
            choices++
            beforeChoice()
            val actual = current ?: return false
            if (actual.summary != expected) return false
            current = actual.copy(summary = actual.summary.copy(choice = choice))
            rows.value = listOf(requireNotNull(current).summary)
            return true
        }
    }

    private class FakeRepository(
        contacts: List<CanonicalContact>,
        groups: List<ContactGroup> = emptyList(),
    ) : ContactRepository {
        val contacts = MutableStateFlow(contacts)
        var contactsObserveCount = 0
        var savedContact: CanonicalContact? = null
        var contactSave: suspend (CanonicalContact) -> SaveResult<CanonicalContact> = { SaveResult.Saved(it) }
        var savedBaseline: com.patmanak.contako.domain.repository.ContactEditBaseline? = null
        var savedGroup: ContactGroup? = null
        var savedGroupBaseline: ContactGroup? = null
        var groupSaveCount = 0
        var deleteCount = 0
        var deleteAction: suspend () -> Unit = {}
        var groupSave: suspend (ContactGroup) -> SaveResult<ContactGroup> = { SaveResult.Saved(it) }
        var savedContactGroupAssignments: Set<ContactGroupAssignment>? = null
        var savedManagedGroupIds: Set<String>? = null
        val groups = MutableStateFlow(groups)
        val pending = MutableStateFlow(0)
        val changes = MutableStateFlow<Map<String, Long>>(emptyMap())
        override fun observeContentChanges(accountId: String): Flow<Map<String, Long>> = changes

        override fun observeContacts(accountId: String): Flow<List<CanonicalContact>> {
            contactsObserveCount++
            return contacts
        }
        override fun observeGroups(accountId: String): Flow<List<ContactGroup>> = groups
        override fun observePendingMutationCount(accountId: String): Flow<Int> = pending
        override suspend fun getContact(accountId: String, contactId: String): CanonicalContact? =
            contacts.value.firstOrNull { it.id == contactId }

        override suspend fun saveContact(contact: CanonicalContact): SaveResult<CanonicalContact> {
            savedContact = contact
            return contactSave(contact)
        }

        override suspend fun saveContactWithGroupAssignments(
            contact: CanonicalContact,
            assignments: Set<ContactGroupAssignment>,
            managedGroupIds: Set<String>,
            baseline: com.patmanak.contako.domain.repository.ContactEditBaseline?,
        ): SaveResult<CanonicalContact> {
            savedContactGroupAssignments = assignments
            savedBaseline = baseline
            savedManagedGroupIds = managedGroupIds
            return saveContact(contact)
        }

        override suspend fun deleteContact(accountId: String, contactId: String) {
            deleteCount++
            deleteAction()
        }

        override suspend fun saveGroup(group: ContactGroup, baseline: ContactGroup?): SaveResult<ContactGroup> {
            groupSaveCount++
            savedGroupBaseline = baseline
            savedGroup = group
            return groupSave(group)
        }

        override suspend fun deleteGroup(accountId: String, groupId: String) {
            deleteCount++
            deleteAction()
        }
    }

    private class FakeSyncRecoveryDataSource : SyncRecoveryDataSource {
        val status = MutableStateFlow<SyncDashboardSnapshot?>(null)
        val repair = MutableStateFlow<RepairProgress?>(null)
        val activity = MutableStateFlow(SyncActivity.IDLE)
        val repairConfirmations = mutableListOf<Boolean>()
        var requireConfirmation = false
        var cancelCount = 0
        val syncRequestedAccounts = mutableListOf<String>()

        override fun observeStatus(accountId: String): Flow<SyncDashboardSnapshot?> = status
        override fun observeRepair(accountId: String): Flow<RepairProgress?> = repair
        override fun observeActivity(accountId: String): Flow<SyncActivity> = activity
        override suspend fun beginRepair(accountId: String, mobileDataConfirmed: Boolean): RepairStartResult {
            repairConfirmations += mobileDataConfirmed
            return if (requireConfirmation && !mobileDataConfirmed) {
                RepairStartResult.CONFIRMATION_REQUIRED
            } else {
                RepairStartResult.STARTED
            }
        }
        override suspend fun cancelRepair(accountId: String): Boolean {
            cancelCount++
            return true
        }
        override suspend fun requestSync(accountId: String) {
            syncRequestedAccounts += accountId
        }
    }

    private class FakeContactsPermissionBoundary(initiallyGranted: Boolean) : ContactsPermissionBoundary {
        override val granted = MutableStateFlow(initiallyGranted)
        override val action = MutableStateFlow(ContactsPermissionAction.REQUEST)
        var requestCount = 0
        override fun requestPermission() { requestCount++ }
    }
}
