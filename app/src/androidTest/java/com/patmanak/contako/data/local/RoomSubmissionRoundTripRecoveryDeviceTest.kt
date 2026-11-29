package com.patmanak.contako.data.local

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.patmanak.contako.data.gateway.*
import com.patmanak.contako.data.proton.*
import com.patmanak.contako.data.sync.*
import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.model.ContactValue
import com.patmanak.contako.domain.model.ContactValueKind
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Real isolated Room state and codec; no Android accounts, provider operations, or Proton requests. */
@RunWith(AndroidJUnit4::class)
class RoomSubmissionRoundTripRecoveryDeviceTest {
    private lateinit var context: Context
    private lateinit var database: ContakoDatabase
    private val remote = mutableListOf<VerifiedContactCard>()
    private var inventoryReads = 0
    private var cardReads = 0

    @Before fun before() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(DB)
        database = ContakoDatabase.create(context, DB)
    }
    @After fun after() { database.close(); context.deleteDatabase(DB) }

    @Test fun crashBeforeTheSecondPendingClaimCannotReuseTheFirstContactsAbsenceProof() = runBlocking {
        val first = seed("first", inFlight = true)
        val second = seed("second")
        val pendingBeforeScan = intent(second.id)
        assertSame(MutationPreparation.UploadAllowed, success(helper().prepare(command(first.id))))
        assertFalse(intent(first.id).requiresReconciliation)
        val pendingBeforeCrash = intent(second.id)
        remote += delivered(first, "accepted-before-crash")
        database.close()
        database = ContakoDatabase.create(context, DB)
        remote += delivered(second, "arrived-after-first-proof")
        var posts = 0
        val result = runner(helper()) {
            posts++
            GatewayOutcome.Failure(GatewayFailureCategory.CONFLICT)
        }.drain(ACCOUNT.value, 10_000)
        assertEquals(0, posts)
        assertEquals(0, result.actionRequired)
        assertEquals(pendingBeforeScan, pendingBeforeCrash)
        for ((local, remoteId) in listOf(first to "accepted-before-crash", second to "arrived-after-first-proof")) {
            val actual = database.contactDao().get(ACCOUNT.value, local.id)!!.toDomain()
            assertEquals(remoteId, actual.remoteContactId)
            assertEquals(local.displayName, actual.displayName)
            assertEquals(local.values.single().value, actual.valuesOf(ContactValueKind.NOTE).single().value)
            assertNull(actual.pendingMutationRevision)
        }
        assertTrue(database.outboxDao().getAll(ACCOUNT.value).isEmpty())
        assertEquals(2, database.contactDao().observeActive(ACCOUNT.value).first().size)
        assertEquals(4, inventoryReads)
        assertEquals(2, cardReads)
    }

    @Test fun duplicateRemoteUidNeverAutoAcknowledgesAnEquivalentDeliveredContact() = runBlocking {
        val local = seed("duplicate", inFlight = true)
        remote += delivered(local, "remote-one")
        remote += delivered(local, "remote-two")
        val result = success(helper().prepare(command(local.id))) as MutationPreparation.ActionRequired
        assertEquals(MutationPreparationActionRequiredReason.RECONCILIATION_REMOTE_IDENTITY_MISSING, result.reason)
        assertNull(database.contactDao().getEntity(ACCOUNT.value, local.id)!!.remoteContactId)
        assertTrue(intent(local.id).requiresReconciliation)
        assertNotNull(database.contactDao().getEntity(ACCOUNT.value, local.id)!!.pendingMutationRevision)
    }

    @Test fun siblingAbsenceRequiresTheCapturedIntentCanonicalValuesEnvelopeAndUniqueOwnerAtClaim() = runBlocking {
        val first = seed("first", inFlight = true)
        val unchanged = seed("unchanged")
        val changed = listOf("intent", "values", "envelope").map { seed(it) }
        val collision = seed("collision")
        val recovery = helper()
        assertSame(MutationPreparation.UploadAllowed, success(recovery.prepare(command(first.id))))

        database.outboxDao().upsert(intent("intent").copy(idempotencyKey = "replacement-intent"))
        val values = database.contactDao().get(ACCOUNT.value, "values")!!.values
        database.contactDao().upsertValues(listOf(values.single().copy(value = "Revised during the pass")))
        database.contactPayloadDao().upsert(ContactPayloadEntity(ownerKey(ACCOUNT.value, "envelope"),
            StringMapCodec.encode(mapOf("X-SYNTHETIC" to "new value")), null))
        database.contactDao().upsert(collision.copy(id = "second-uid-owner").toEntity())

        val store = RoomMutationExecutionStore(database)
        for (local in changed) {
            val command = command(local.id)
            assertTrue(store.claim(command, 11_000))
            assertSame(MutationPreparation.WaitingForDependencies, success(recovery.prepare(command)))
            assertTrue(intent(local.id).requiresReconciliation)
        }
        val collisionCommand = command(collision.id)
        assertTrue(store.claim(collisionCommand, 11_000))
        val duplicate = success(recovery.prepare(collisionCommand)) as MutationPreparation.ActionRequired
        assertEquals(MutationPreparationActionRequiredReason.RECONCILIATION_REMOTE_IDENTITY_MISSING, duplicate.reason)
        assertTrue(intent(collision.id).requiresReconciliation)

        val valid = command(unchanged.id)
        val unclaimed = success(recovery.prepare(valid)) as MutationPreparation.ActionRequired
        assertEquals(MutationPreparationActionRequiredReason.REVISION_MISMATCH, unclaimed.reason)
        val foreign = DurableMutationCommand("another-account", "CONTACT", unchanged.id, valid.revision, valid.operation,
            valid.attemptCount, valid.nextEligibleEpochMillis, requiresReconciliation = true)
        assertEquals(GatewayFailureCategory.AUTHENTICATION_REQUIRED, (recovery.prepare(foreign) as GatewayOutcome.Failure).category)
        assertTrue(intent(unchanged.id).requiresReconciliation)
        assertTrue(store.claim(valid, 11_000))
        val claimed = intent(unchanged.id)
        assertSame(MutationPreparation.UploadAllowed, success(recovery.prepare(valid)))
        assertEquals(claimed.copy(requiresReconciliation = false), intent(unchanged.id))
        assertEquals(2, inventoryReads)
    }

    @Test fun anotherPassOnTheSameRuntimeRechecksTheUidBeforeAuthorizingASibling() = runBlocking {
        val first = seed("first", inFlight = true)
        val second = seed("second")
        val recovery = helper()
        recovery.beginPass()
        assertSame(MutationPreparation.UploadAllowed, success(recovery.prepare(command(first.id))))
        assertTrue(intent(second.id).requiresReconciliation)
        remote += delivered(second, "arrived-between-passes")
        recovery.finishPass()

        recovery.beginPass()
        val command = command(second.id)
        assertTrue(RoomMutationExecutionStore(database).claim(command, 11_000))
        assertSame(MutationPreparation.ResolvedWithoutUpload, success(recovery.prepare(command)))
        assertEquals("arrived-between-passes", database.contactDao().getEntity(ACCOUNT.value, second.id)?.remoteContactId)
        assertNull(database.outboxDao().get(ACCOUNT.value, "CONTACT", second.id))
        assertEquals(4, inventoryReads)
        assertEquals(1, cardReads)
    }

    @Test fun oneScanPerPassResolvesTwentyFiveThenTheLastDueCreateWithoutSpendingItsRetryBudget() = runBlocking {
        val due = 10_000L
        val expected = (1..26).map { seed("pending-$it", due = due) }.associateBy { it.id }
        val before = database.outboxDao().getAll(ACCOUNT.value).associateBy { it.aggregateId }
        val recovery = helper()
        val uploaded = mutableListOf<String>()
        val runner = runner(recovery) { request ->
            val local = database.contactDao().get(ACCOUNT.value, request.aggregateId)!!.toDomain()
            assertEquals(expected.getValue(local.id).values, local.values)
            assertEquals(expected.getValue(local.id).displayName, local.displayName)
            val card = delivered(local, "created-${local.id}")
            remote += card
            uploaded += local.id
            GatewayOutcome.Success(RemoteMutationAcknowledgement(card.id.value, card.version!!.value))
        }
        recovery.beginPass()
        assertEquals(0, runner.drain(ACCOUNT.value, due - 1).examined)
        assertEquals(0, inventoryReads)
        val firstPass = runner.drain(ACCOUNT.value, due)
        assertEquals(25, firstPass.uploaded)
        assertEquals(0, firstPass.actionRequired)
        val remaining = database.outboxDao().getAll(ACCOUNT.value).single()
        assertEquals(before.getValue(remaining.aggregateId).copy(lastAttemptAtEpochMillis = due), remaining)
        assertEquals(0, runner.drain(ACCOUNT.value, due).uploaded)
        assertEquals(2, inventoryReads)
        assertEquals(0, cardReads)
        recovery.finishPass()

        recovery.beginPass()
        val secondPass = runner.drain(ACCOUNT.value, due + 1)
        assertEquals(1, secondPass.uploaded)
        assertEquals(0, secondPass.actionRequired)
        assertEquals(4, inventoryReads)
        assertEquals(25, cardReads)
        assertEquals(26, uploaded.size)
        assertEquals(expected.keys, uploaded.toSet())
        assertTrue(database.outboxDao().getAll(ACCOUNT.value).isEmpty())
        recovery.finishPass()
    }

    private fun runner(recovery: RoomAmbiguousContactCreateRecovery, upload: MutationUploadGateway) =
        DurableMutationOrchestrator(RoomMutationExecutionStore(database),
            RoomBackedMutationPreparationGateway(ACCOUNT, database,
                ProtonEmailGroupMembershipReader { _, _ -> error("No group request belongs to this fixture") },
                createRecovery = recovery), upload)

    private fun helper() = RoomAmbiguousContactCreateRecovery(ACCOUNT, database,
        ProtonContactInventoryGateway { _, cursor ->
            assertNull(cursor)
            inventoryReads++
            GatewayOutcome.Success(ContactInventoryPage(remote.map { value -> ContactInventoryMetadata(
                value.id, value.contact.displayName, RemoteVersion("public-${value.id.value}"), null, null,
                emptyList(), emptyList(), ContactInventoryVersionProvenance.LOCAL_INDEX_FINGERPRINT,
                ContactInventoryCoverage.PUBLIC_DIRECTORY_FIELDS_ONLY,
            ) }, null, null, remote.size, ContactInventorySnapshotAuthority.COMPLETE_PUBLIC_DIRECTORY))
        }, ProtonVerifiedContactCardGateway { _, id -> cardReads++; GatewayOutcome.Success(remote.single { it.id == id }) })

    private suspend fun seed(id: String, inFlight: Boolean = false, due: Long = 0): CanonicalContact {
        val contact = CanonicalContact(ACCOUNT.value, id, displayName = "Synthetic $id", revision = 1,
            pendingMutationRevision = 1, remoteVCardUid = "uid-$id", values = listOf(
                ContactValue("note-$id", ContactValueKind.NOTE, "Private note ë ß 東京", order = 0)))
        database.contactDao().upsert(contact.toEntity())
        database.contactDao().upsertValues(contact.values.map { it.toEntity(contact) })
        database.outboxDao().upsert(OutboxMutationEntity(ACCOUNT.value, "CONTACT", id, "UPSERT", 1, 0, 0,
            attemptCount = 2, nextAttemptAtEpochMillis = due, idempotencyKey = "synthetic-create-$id", requiresReconciliation = true,
            state = if (inFlight) "IN_FLIGHT" else "PENDING"))
        return contact
    }

    private fun delivered(local: CanonicalContact, id: String): VerifiedContactCard {
        val codec = ProtonContactVCardCodec()
        val encoded = codec.encode(local)
        val dto = me.proton.core.contact.domain.entity.Contact(me.proton.core.domain.entity.UserId("synthetic-user"),
            me.proton.core.contact.domain.entity.ContactId(id), local.displayName, emptyList())
        val readback = codec.decode(ACCOUNT.value, dto, listOf(
            ProtonPlainContactCard(me.proton.core.contact.domain.entity.ContactCardType.EncryptedAndSigned, encoded.encryptedPrivate),
            ProtonPlainContactCard(me.proton.core.contact.domain.entity.ContactCardType.Signed, encoded.signed),
            ProtonPlainContactCard(me.proton.core.contact.domain.entity.ContactCardType.ClearText, encoded.clear),
        ))
        return VerifiedContactCard(RemoteContactId(id), RemoteVersion("verified-$id"), readback)
    }

    private suspend fun intent(id: String) = database.outboxDao().get(ACCOUNT.value, "CONTACT", id)!!
    private suspend fun command(id: String) = intent(id).let { value -> DurableMutationCommand(ACCOUNT.value,
        "CONTACT", id, value.revision, value.remoteOperation(), value.attemptCount, value.nextAttemptAtEpochMillis,
        value.requiresReconciliation) }
    private fun success(value: GatewayOutcome<MutationPreparation>) = (value as GatewayOutcome.Success).value

    companion object {
        private val ACCOUNT = AccountScope("synthetic-roundtrip-owner")
        private const val DB = "synthetic-roundtrip-recovery.db"
    }
}
