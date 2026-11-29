package com.patmanak.contako.data.local

import android.content.Context
import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.patmanak.contako.data.gateway.*
import com.patmanak.contako.data.sync.*
import com.patmanak.contako.domain.duplicates.DuplicateMergeState
import com.patmanak.contako.domain.model.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class DuplicateContactMergeDeviceTest {
    @get:Rule val migrations = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), ContakoDatabase::class.java)
    private lateinit var context: Context
    private lateinit var database: ContakoDatabase
    private val account = AccountScope("merge-fixture-account")
    private val remote = FakeRemoteMutations()
    private var now = 1_000L
    private val repository get() = RoomContactRepository(database, clock = { now }, elapsedRealtimeClock = { now })
    private val stage get() = DuplicateContactMergeStage(account, database, remote, { now })
    private val name = "duplicate-merge-instrumentation.db"

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(name)
        database = ContakoDatabase.create(context, name)
    }

    @After fun tearDown() { database.close(); context.deleteDatabase(name) }

    private fun runner(): DurableMutationOrchestrator {
        val existence = ProtonContactExistenceGateway { scope, id ->
            GatewayOutcome.Success(if (remote.fetch(scope, id) is GatewayOutcome.Success) RemoteContactPresence.PRESENT
                else RemoteContactPresence.CONFIRMED_ABSENT)
        }
        return DurableMutationOrchestrator(RoomMutationExecutionStore(database, existence),
            RoomBackedMutationPreparationGateway(account, database, remote, remote, existence),
            RoomBackedMutationUploadGateway(account, database, remote, remote, remote, remote, stage))
    }

    private suspend fun seed(id: String, field: ContactValueKind, value: String): CanonicalContact {
        val row = CanonicalContact(account.value, id, displayName = "Same name", revision = 1,
            remoteContactId = "peer-$id", remoteVCardUid = "uid-$id", remoteVersion = "before-$id",
            values = listOf(ContactValue("v", field, value, order = 0)), isFavorite = id == "source")
        database.contactDao().upsert(row.toEntity())
        database.contactDao().upsertValues(row.values.map { it.toEntity(row) })
        remote.seedVerifiedContact(row)
        return row
    }

    @Test fun lostPutAcknowledgementAndRestartRetireOnlyTheVerifiedSourceExactlyOnce() = runBlocking {
        val keep = seed("keep", ContactValueKind.NOTE, "one")
        val source = seed("source", ContactValueKind.PHONE, "12345678")
        val opened = requireNotNull(repository.previewDuplicateMerge(account.value, keep.id, source.id))
        assertTrue(repository.confirmDuplicateMerge(opened))
        assertFalse(repository.confirmDuplicateMerge(opened))
        assertEquals(listOf(keep.id), database.outboxDao().getAll(account.value).map { it.aggregateId })
        assertFalse(requireNotNull(repository.getContact(account.value, source.id)).isDeleted)
        remote.dropNextContactPutAcknowledgement = true
        val first = runner().drain(account.value, { now })
        stage.advance(first) { false }
        assertEquals(listOf(keep.id), database.outboxDao().getAll(account.value).map { it.aggregateId })
        val retryAt = database.outboxDao().getAll(account.value).single().nextAttemptAtEpochMillis
        assertTrue(retryAt > now)
        database.close()
        database = ContakoDatabase.create(context, name)
        now = retryAt + 1
        val afterRestart = runner().drain(account.value, { now })
        stage.advance(afterRestart) { false }
        assertEquals(listOf(source.id), database.outboxDao().getAll(account.value).map { it.aggregateId })
        assertEquals(1, remote.contactMutations.filterIsInstance<ContactMutation.Update>().size)
        assertEquals(0, remote.contactMutations.filterIsInstance<ContactMutation.Delete>().size)
        stage.advance(runner().drain(account.value, { now })) { false }
        assertEquals(1, remote.contactMutations.filterIsInstance<ContactMutation.Delete>().size)
        assertTrue(repository.observeDuplicateMerges(account.value).first().isEmpty())
        assertTrue(remote.fetch(account, RemoteContactId(source.remoteContactId!!)) is GatewayOutcome.Failure)
        val wire = (remote.fetch(account, RemoteContactId(keep.remoteContactId!!)) as GatewayOutcome.Success).value.contact
        assertTrue(wire.isFavorite)
        assertEquals("one", wire.valuesOf(ContactValueKind.NOTE).single().value)
        assertEquals("12345678", wire.valuesOf(ContactValueKind.PHONE).single().value)
    }

    @Test fun stalePreviewAndRemoteDivergenceKeepTheSourceAndItsValues() = runBlocking {
        val keep = seed("keep", ContactValueKind.NOTE, "one")
        val source = seed("source", ContactValueKind.PHONE, "12345678")
        val old = requireNotNull(repository.previewDuplicateMerge(account.value, keep.id, source.id))
        database.contactDao().upsert(source.copy(revision = 2).toEntity())
        assertFalse(repository.confirmDuplicateMerge(old))
        val fresh = requireNotNull(repository.previewDuplicateMerge(account.value, keep.id, source.id))
        assertTrue(repository.confirmDuplicateMerge(fresh))
        val uploaded = runner().drain(account.value, { now })
        remote.seedVerifiedContact(keep.copy(displayName = "Concurrent verified edit", remoteVersion = "later"))
        stage.advance(uploaded) { false }
        assertEquals(DuplicateMergeState.REVIEW_REQUIRED, repository.observeDuplicateMerges(account.value).first().single().state)
        assertFalse(requireNotNull(repository.getContact(account.value, source.id)).isDeleted)
        assertTrue(remote.contactMutations.none { it is ContactMutation.Delete })
        assertTrue(repository.keepBothAfterMerge(account.value, keep.id))
        assertTrue(repository.observeDuplicateMerges(account.value).first().isEmpty())
    }

    @Test fun sourceReadAfterCreateAcknowledgementCanMaterializeItsUidAndStillMergeAcrossRestart() = runBlocking {
        val keep = seed("keep", ContactValueKind.NOTE, "one")
        val source = seed("source", ContactValueKind.PHONE, "12345678").copy(remoteVCardUid = null)
        database.contactDao().upsert(source.toEntity())
        remote.seedVerifiedContact(source.copy(remoteVCardUid = source.id))
        assertTrue(repository.confirmDuplicateMerge(
            requireNotNull(repository.previewDuplicateMerge(account.value, keep.id, source.id))))

        val store = RoomRemoteCanonicalReconciliationStore(database)
        val verified = (remote.fetch(account, RemoteContactId(source.remoteContactId!!)) as GatewayOutcome.Success).value
        store.adoptRemote(source, verified.contact, verified, null)
        val adopted = requireNotNull(repository.getContact(account.value, source.id))
        assertEquals(source.id, adopted.remoteVCardUid)
        assertEquals(source.revision + 1, adopted.revision)
        database.close()
        database = ContakoDatabase.create(context, name)
        assertEquals(adopted.revision, database.duplicateContactMergeDao().get(account.value, keep.id)?.otherRevision)

        stage.advance(runner().drain(account.value, { now })) { false }
        stage.advance(runner().drain(account.value, { now })) { false }
        assertTrue(repository.observeDuplicateMerges(account.value).first().isEmpty())
        assertEquals(1, remote.contactMutations.filterIsInstance<ContactMutation.Delete>().size)
        val merged = (remote.fetch(account, RemoteContactId(keep.remoteContactId!!)) as GatewayOutcome.Success).value.contact
        assertEquals("12345678", merged.valuesOf(ContactValueKind.PHONE).single().value)
    }

    @Test fun aRemoteRereadCannotCoverAnIndependentLocalRevisionOfTheSource() = runBlocking {
        val keep = seed("keep", ContactValueKind.NOTE, "one")
        val source = seed("source", ContactValueKind.PHONE, "12345678")
        assertTrue(repository.confirmDuplicateMerge(
            requireNotNull(repository.previewDuplicateMerge(account.value, keep.id, source.id))))
        // Even with identical wire data, the preview did not authorize an intervening local revision.
        val localEdit = source.copy(revision = source.revision + 1)
        database.contactDao().upsert(localEdit.toEntity())
        val verified = (remote.fetch(account, RemoteContactId(source.remoteContactId!!)) as GatewayOutcome.Success).value
        RoomRemoteCanonicalReconciliationStore(database).adoptRemote(localEdit, verified.contact, verified, null)

        stage.advance(runner().drain(account.value, { now })) { false }
        val job = requireNotNull(database.duplicateContactMergeDao().get(account.value, keep.id))
        assertEquals(source.revision, job.otherRevision)
        assertEquals(DuplicateMergeState.REVIEW_REQUIRED.name, job.state)
        assertFalse(requireNotNull(repository.getContact(account.value, source.id)).isDeleted)
        assertTrue(remote.contactMutations.none { it is ContactMutation.Delete })
    }

    @Test fun aMatchingVersionAloneCannotAuthorizeAChangedSourceAfterHydration() = runBlocking {
        val keep = seed("keep", ContactValueKind.NOTE, "one")
        val source = seed("source", ContactValueKind.PHONE, "12345678")
        assertTrue(repository.confirmDuplicateMerge(
            requireNotNull(repository.previewDuplicateMerge(account.value, keep.id, source.id))))
        remote.seedVerifiedContact(source.copy(values = source.values.map { it.copy(value = "87654321") }))
        val verified = (remote.fetch(account, RemoteContactId(source.remoteContactId!!)) as GatewayOutcome.Success).value
        RoomRemoteCanonicalReconciliationStore(database).adoptRemote(source, verified.contact, verified, null)

        stage.advance(runner().drain(account.value, { now })) { false }
        val job = requireNotNull(database.duplicateContactMergeDao().get(account.value, keep.id))
        assertEquals(source.revision, job.otherRevision)
        assertEquals(DuplicateMergeState.REVIEW_REQUIRED.name, job.state)
        val retained = requireNotNull(repository.getContact(account.value, source.id))
        assertFalse(retained.isDeleted)
        assertEquals("87654321", retained.valuesOf(ContactValueKind.PHONE).single().value)
        assertTrue(remote.contactMutations.none { it is ContactMutation.Delete })
    }

    @Test fun remoteEditBetweenVerificationAndTheDeleteReopensTheIntactSource() = runBlocking {
        val keep = seed("keep", ContactValueKind.NOTE, "one")
        val source = seed("source", ContactValueKind.PHONE, "12345678")
        val preview = requireNotNull(repository.previewDuplicateMerge(account.value, keep.id, source.id))
        assertTrue(repository.confirmDuplicateMerge(preview))
        stage.advance(runner().drain(account.value, { now })) { false }
        assertEquals(DuplicateMergeState.RETIRING, repository.observeDuplicateMerges(account.value).first().single().state)
        remote.seedVerifiedContact(keep.copy(displayName = "Changed after preview", remoteVersion = "latest"))
        stage.advance(runner().drain(account.value, { now })) { false }
        assertTrue(remote.contactMutations.none { it is ContactMutation.Delete })
        assertEquals(DuplicateMergeState.REVIEW_REQUIRED, repository.observeDuplicateMerges(account.value).first().single().state)
        val restored = requireNotNull(repository.getContact(account.value, source.id))
        assertFalse(restored.isDeleted)
        assertNull(restored.pendingMutationRevision)
        assertEquals("12345678", restored.valuesOf(ContactValueKind.PHONE).single().value)
    }

    @Test fun aSourceEditedOnProtonAfterVerificationIsKeptWithItsNewContent() = runBlocking {
        val keep = seed("keep", ContactValueKind.NOTE, "one")
        val source = seed("source", ContactValueKind.PHONE, "12345678")
        assertTrue(repository.confirmDuplicateMerge(requireNotNull(repository.previewDuplicateMerge(account.value, keep.id, source.id))))
        stage.advance(runner().drain(account.value, { now })) { false }
        val changed = source.copy(remoteVersion = "changed-source",
            values = source.values.map { it.copy(value = "87654321") })
        remote.seedVerifiedContact(changed)
        stage.advance(runner().drain(account.value, { now })) { false }
        assertTrue(remote.contactMutations.none { it is ContactMutation.Delete })
        val reopened = requireNotNull(repository.getContact(account.value, source.id))
        assertFalse(reopened.isDeleted)
        assertEquals("87654321", reopened.valuesOf(ContactValueKind.PHONE).single().value)
        assertEquals(DuplicateMergeState.REVIEW_REQUIRED, repository.observeDuplicateMerges(account.value).first().single().state)
    }

    @Test fun bothRolesAreExclusiveEvenWhenTheOtherOpenPreviewWasReadEarlier() = runBlocking {
        val a = seed("a", ContactValueKind.NOTE, "one")
        val b = seed("b", ContactValueKind.NOTE, "two")
        val c = seed("c", ContactValueKind.NOTE, "three")
        val first = requireNotNull(repository.previewDuplicateMerge(account.value, a.id, b.id))
        val crossed = requireNotNull(repository.previewDuplicateMerge(account.value, b.id, c.id))
        assertTrue(repository.confirmDuplicateMerge(first))
        assertFalse(repository.confirmDuplicateMerge(crossed))
        assertNull(repository.previewDuplicateMerge(account.value, b.id, c.id))
        assertNull(repository.previewDuplicateMerge(account.value, c.id, b.id))
        assertEquals(1, repository.observeDuplicateMerges(account.value).first().size)
    }

    @Test fun version31PendingWorkSurvivesAndNewMergeJobsCanBeStoredAfterReopening() = runBlocking {
        val migrationName = "merge-migration-fixture.db"
        context.deleteDatabase(migrationName)
        try {
            migrations.createDatabase(migrationName, 31).use { old ->
                old.execSQL("""INSERT INTO outbox_mutations(account_id,aggregate_type,aggregate_id,operation,revision,
                    created_at_epoch_millis,updated_at_epoch_millis,attempt_count,next_attempt_at_epoch_millis,
                    idempotency_key,state,requires_reconciliation,device_elapsed_realtime_millis,clock_jump_detected)
                    VALUES ('scope','CONTACT','existing','UPSERT',3,10,11,1,6000,'fixture','PENDING',1,9,0)""")
            }
            migrations.runMigrationsAndValidate(migrationName, 32, true, ContakoDatabase.MIGRATION_31_32).close()
            val upgraded = ContakoDatabase.create(context, migrationName)
            try {
                assertEquals(6000L, upgraded.outboxDao().getAll("scope").single().nextAttemptAtEpochMillis)
                upgraded.contactDao().upsert(CanonicalContact("scope", "keep", displayName = "Fixture").toEntity())
                val row = DuplicateContactMergeEntity("scope", "keep", "other", 4, 2, "peer", "v2",
                    "expected", "original", "groups1", "groups2", DuplicateMergeState.VERIFYING.name)
                upgraded.duplicateContactMergeDao().insert(row)
                assertEquals(row, upgraded.duplicateContactMergeDao().get("scope", "keep"))
            } finally { upgraded.close() }
            val reopened = ContakoDatabase.create(context, migrationName)
            try {
                assertEquals("fixture", reopened.outboxDao().getAll("scope").single().idempotencyKey)
                assertEquals("other", reopened.duplicateContactMergeDao().get("scope", "keep")?.otherId)
            } finally { reopened.close() }
        } finally { context.deleteDatabase(migrationName) }
    }
}
