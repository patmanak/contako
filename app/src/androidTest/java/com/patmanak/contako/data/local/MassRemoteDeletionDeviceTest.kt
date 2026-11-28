package com.patmanak.contako.data.local

import android.content.Context
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.patmanak.contako.data.gateway.*
import com.patmanak.contako.data.proton.*
import com.patmanak.contako.data.sync.EventDrivenRemoteReadSession
import com.patmanak.contako.data.sync.IncrementalRemoteContactStage
import com.patmanak.contako.data.sync.IncrementalRemoteGroupStage
import com.patmanak.contako.data.sync.RemoteContactStageResult
import com.patmanak.contako.data.sync.RemoteGroupStageResult
import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.repository.SaveResult
import com.patmanak.contako.domain.sync.ContactConflictChoice
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MassRemoteDeletionDeviceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val account = AccountScope("mass-delete-owner")
    private val other = AccountScope("mass-delete-other")
    private val version = RemoteVersion("synthetic-version")

    @Test fun largeResolvedSetStaysWithinSqliteLimitAndOnlyDeletesRequestedOwnedObligations() = runBlocking {
        val name = "mass-obligation-bindings.db"
        val db = ContakoDatabase.create(context, name)
        try {
            val maxVariables = db.openHelper.readableDatabase.query("PRAGMA compile_options").use { options ->
                generateSequence { if (options.moveToNext()) options.getString(0) else null }
                    .firstOrNull { it.startsWith("MAX_VARIABLE_NUMBER=") }?.substringAfter('=')?.toInt()
            } ?: 32_766
            val count = minOf(maxVariables, ContactInventoryPage.MAX_INVENTORY_TOTAL - 1) + 1
            val ids = (1..count).mapTo(linkedSetOf()) { RemoteContactId("delete-$it") }
            val dao = db.remoteHydrationObligationDao()
            for (id in listOf(ids.first(), ids.last(), RemoteContactId("retained"))) {
                dao.upsert(obligation(account, id))
                dao.upsert(obligation(other, id))
            }
            val foreign = dao.getAll(other.value)
            RoomRemoteHydrationObligationStore(db).resolved(account, ids)
            assertEquals(listOf(obligation(account, RemoteContactId("retained"))), dao.getAll(account.value))
            assertEquals(foreign, dao.getAll(other.value))
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun interruptedMassDeletionRollsBackAllObligationsAndReplaysWithoutChangingDraftOrTombstone() = runBlocking {
        val name = "mass-delete-replay.db"
        var db = ContakoDatabase.create(context, name)
        val ids = (0..1200).map { RemoteContactId("deleted-${it.toString().padStart(4, '0')}") }.toSet()
        val cleanId = ids.first()
        val draftId = ids.elementAt(1)
        val pendingDeleteId = ids.last()
        val baseline = ContactInventoryCheckpoint(ids.map {
            ContactInventoryBaseline(it, null, version, null, null, emptyList(), emptyList())
        }, "before", EventDrivenRemoteReadSession.STRATEGY_VERSION, 1_000)
        try {
            assertTrue(RoomContactInventoryCheckpointStore(db).compareAndSet(account, null, baseline))
            assertTrue(RoomContactInventoryCheckpointStore(db).compareAndSet(other, null, baseline))
            val clean = contact(account, cleanId)
            val editable = contact(account, draftId)
            val foreign = contact(other, draftId)
            db.withTransaction {
                listOf(clean, editable, contact(account, pendingDeleteId), foreign).forEach { db.contactDao().upsert(it.toEntity()) }
                for (id in ids) db.remoteHydrationObligationDao().upsert(obligation(account, id))
                db.remoteHydrationObligationDao().upsert(obligation(other, draftId))
            }
            val repo = RoomContactRepository(db)
            val updated = (repo.saveContact(editable.copy(displayName = "Retained local edit")) as SaveResult.Saved).value
            repo.deleteContact(account.value, pendingDeleteId.value)
            val deleteRevision = db.contactDao().getEntity(account.value, pendingDeleteId.value)!!.revision
            val conflicts = RoomContactConflictStore(db)
            db.withTransaction {
                val intent = db.outboxDao().get(account.value, "CONTACT", updated.id)!!
                conflicts.capture(updated, intent, VerifiedContactCard(draftId, RemoteVersion("changed-remote"),
                    editable.copy(displayName = "Concurrent remote edit")))
            }
            val conflict = conflicts.detail(account.value, updated.id)!!.summary
            assertTrue(conflicts.choose(account.value, conflict, ContactConflictChoice.PROTON))
            db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER interrupt_late_delete BEFORE DELETE ON remote_hydration_obligations
                WHEN OLD.remote_contact_id = 'deleted-1100' BEGIN SELECT RAISE(ABORT, 'synthetic interruption'); END""")

            val confirmations = mutableListOf<RemoteContactId>()
            assertEquals(RemoteContactStageResult.LocalPersistenceFailure, pass(db, ids, confirmations))
            assertEquals(ids, confirmations.toSet())
            assertEquals(ids.size, confirmations.size)
            assertEquals(ids.size, db.remoteHydrationObligationDao().getAll(account.value).size)
            assertEquals("before", RoomContactInventoryCheckpointStore(db).loadHeader(account)!!.checkpoint.eventCursor)
            val firstTombstone = db.contactDao().getEntity(account.value, clean.id)!!
            assertTrue(firstTombstone.isDeleted)
            assertEquals(clean.revision + 1L, firstTombstone.revision)
            val confirmedLocalDelete = db.contactDao().getEntity(account.value, pendingDeleteId.value)!!
            assertTrue(confirmedLocalDelete.isDeleted)
            assertEquals(deleteRevision, confirmedLocalDelete.revision)
            assertNull(confirmedLocalDelete.pendingMutationRevision)
            assertNull(db.outboxDao().get(account.value, "CONTACT", pendingDeleteId.value))
            val deletedConflict = db.contactConflictDao().get(account.value, updated.id)!!
            assertTrue(deletedConflict.remoteDeleted)
            assertNull(deletedConflict.choice)
            assertNotEquals(conflict.generation, deletedConflict.generation)
            val retainedIntent = db.outboxDao().get(account.value, "CONTACT", updated.id)!!
            assertEquals(RoomDeletionRecoveryStore.REQUIRED, retainedIntent.blockedReason)

            db.close()
            db = ContakoDatabase.create(context, name)
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER interrupt_late_delete")
            confirmations.clear()
            val complete = pass(db, ids, confirmations) as RemoteContactStageResult.Success
            assertEquals(ids.size, complete.deletedCount)
            assertEquals(ids, confirmations.toSet())
            assertEquals(ids.size, confirmations.size)
            val afterReplay = RoomContactInventoryCheckpointStore(db).loadHeader(account)!!.checkpoint
            assertEquals("after", afterReplay.eventCursor)
            assertEquals(EventDrivenRemoteReadSession.STRATEGY_VERSION, afterReplay.eventStrategyVersion)
            assertTrue(db.remoteHydrationObligationDao().getAll(account.value).isEmpty())
            confirmations.clear()
            assertEquals(0, (pass(db, ids, confirmations) as RemoteContactStageResult.Success).deletedCount)
            assertTrue(confirmations.isEmpty())
            assertEquals(firstTombstone, db.contactDao().getEntity(account.value, clean.id))
            assertEquals(confirmedLocalDelete, db.contactDao().getEntity(account.value, pendingDeleteId.value))
            assertEquals(deletedConflict, db.contactConflictDao().get(account.value, updated.id))
            assertEquals(retainedIntent, db.outboxDao().get(account.value, "CONTACT", updated.id))
            assertEquals(updated.displayName, db.contactDao().getEntity(account.value, updated.id)!!.displayName)
            assertEquals(foreign.toEntity(), db.contactDao().getEntity(other.value, foreign.id))
            assertEquals(listOf(obligation(other, draftId)), db.remoteHydrationObligationDao().getAll(other.value))
            assertEquals("before", RoomContactInventoryCheckpointStore(db).loadHeader(other)!!.checkpoint.eventCursor)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    private suspend fun pass(db: ContakoDatabase, ids: Set<RemoteContactId>, confirmations: MutableList<RemoteContactId>): RemoteContactStageResult {
        val planner = PersistentContactInventoryPlanner(RoomContactInventoryCheckpointStore(db))
        val session = EventDrivenRemoteReadSession(planner, ProtonContactEventsGateway { owner, cursor ->
            check(owner == account && cursor in setOf("before", "after"))
            GatewayOutcome.Success(ContactEventsDelta("after", emptySet(), false,
                deletedContacts = if (cursor == "before") ids else emptySet()))
        }, object : ProtonContactEventResourceGateway {
            override suspend fun contact(account: AccountScope, id: RemoteContactId) = error("Unexpected contact lookup")
            override suspend fun emailOwner(account: AccountScope, id: RemoteEmailId) = error("Unexpected email lookup")
            override suspend fun groups(account: AccountScope, ids: Set<RemoteGroupId>): GatewayOutcome<AvailableContactGroups> {
                check(account == this@MassRemoteDeletionDeviceTest.account && ids.isEmpty())
                return GatewayOutcome.Success(AvailableContactGroups(emptyList()))
            }
        }, clock = { 1_001L })
        // As in the shared sync runner, the group stage must commit this same event interval first.
        // Skipping it deliberately leaves a durable full-rescan obligation for the next pass.
        val groups = IncrementalRemoteGroupStage(object : ProtonContactGroupGateway {
            override fun capabilities() = ContactGroupCapabilities.PROTON_CORE_36_6_2_SURFACE
            override suspend fun list(account: AccountScope) = error("Unexpected full group catalog")
            override suspend fun create(account: AccountScope, mutation: ContactGroupMutation.Create) = error("Unexpected group write")
            override suspend fun update(account: AccountScope, mutation: ContactGroupMutation.Update) = error("Unexpected group write")
            override suspend fun delete(account: AccountScope, mutation: ContactGroupMutation.Delete) = error("Unexpected group write")
        }, RoomRemoteGroupReconciliationStore(db), eventSession = session)
        assertEquals(RemoteGroupStageResult.Success(0), groups.run(account))
        return IncrementalRemoteContactStage(ProtonContactInventoryGateway { _, _ -> error("Unexpected full inventory") },
            ProtonVerifiedContactCardGateway { _, _ -> error("Unexpected card hydration") }, planner,
            RoomRemoteCanonicalReconciliationStore(db), existenceGateway = ProtonContactExistenceGateway { owner, id ->
                check(owner == account && id in ids)
                confirmations += id
                GatewayOutcome.Success(RemoteContactPresence.CONFIRMED_ABSENT)
            }, obligations = RoomRemoteHydrationObligationStore(db), eventSession = session).run(account)
    }

    private fun contact(owner: AccountScope, id: RemoteContactId) = CanonicalContact(owner.value, id.value,
        displayName = "Synthetic", revision = 5L, remoteContactId = id.value, remoteVersion = version.value)

    private fun obligation(owner: AccountScope, id: RemoteContactId) =
        RemoteHydrationObligationEntity(owner.value, id.value, null, "MALFORMED_RESPONSE", null)
}
