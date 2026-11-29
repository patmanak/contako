package com.patmanak.contako.data.local

import androidx.room.withTransaction
import com.patmanak.contako.data.gateway.VerifiedContactCard
import com.patmanak.contako.data.proton.PROTON_EMAIL_ID_KEY
import com.patmanak.contako.data.sync.RemoteMutationAcknowledgement
import com.patmanak.contako.data.sync.mergeCardDigest
import com.patmanak.contako.data.sync.mergeGroupDigest
import com.patmanak.contako.data.sync.verifiedMergeGroupDigest
import com.patmanak.contako.domain.duplicates.DuplicateMergePreview
import com.patmanak.contako.domain.duplicates.DuplicateMergeState
import com.patmanak.contako.domain.duplicates.PendingDuplicateMerge
import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.model.ContactValueKind
import com.patmanak.contako.domain.repository.ContactEditBaseline
import com.patmanak.contako.domain.repository.ContactGroupAssignment
import com.patmanak.contako.domain.repository.SaveResult
import com.patmanak.contako.domain.transfer.contactMatchKeys
import kotlinx.coroutines.flow.map

internal class RoomDuplicateContactMerges(private val db: ContakoDatabase, private val repository: RoomContactRepository) {
    private val dao = db.duplicateContactMergeDao()

    fun observe(account: String) = dao.observe(account).map { rows ->
        rows.map { PendingDuplicateMerge(it.survivorId, it.otherId, DuplicateMergeState.valueOf(it.state)) }
    }

    suspend fun keepBoth(account: String, survivor: String): Boolean = db.withTransaction {
        val intent = dao.get(account, survivor) ?: return@withTransaction false
        intent.state != DuplicateMergeState.RETIRING.name && dao.remove(account, survivor) == 1
    }

    suspend fun preview(account: String, survivor: String, other: String): DuplicateMergePreview? =
        db.withTransaction { plan(account, survivor, other) }

    private suspend fun plan(account: String, survivor: String, other: String): DuplicateMergePreview? {
        val ids = listOf(survivor, other)
        if (survivor == other || dao.overlaps(account, ids) || ids.any {
                db.outboxDao().get(account, AggregateType.CONTACT.name, it) != null ||
                    RoomContactUploadOverlays(db).has(account, it) || db.contactConflictDao().get(account, it) != null
            }) return null
        val keep = readContact(account, survivor) ?: return null
        val remove = readContact(account, other) ?: return null
        if (contactMatchKeys(keep).intersect(contactMatchKeys(remove)).isEmpty()) return null
        val groups = dao.edges(account, ids)
        if (groups.any { it.labelId == null || it.pendingRevision != null || it.groupConflictState != null }) return null
        return buildDuplicateMergePreview(keep, remove, groups.assignments(survivor), groups.assignments(other),
            groups.associate { it.groupId to it.groupName })
    }

    suspend fun confirm(opened: DuplicateMergePreview): Boolean = db.withTransaction {
        val account = opened.survivor.accountId
        val fresh = plan(account, opened.survivor.id, opened.other.id) ?: return@withTransaction false
        if (fresh != opened) return@withTransaction false
        val groupRows = dao.edges(account, listOf(opened.survivor.id, opened.other.id))
        val labels = groupRows.associate { it.groupId to requireNotNull(it.labelId) }
        val expectedCard = mergeCardDigest(fresh.merged) ?: return@withTransaction false
        val otherCard = mergeCardDigest(fresh.other) ?: return@withTransaction false
        val expectedGroups = assignmentsDigest(fresh.merged, fresh.assignments, labels) ?: return@withTransaction false
        val otherGroups = assignmentsDigest(fresh.other, fresh.originalOtherAssignments, labels) ?: return@withTransaction false
        val result = repository.saveContactWithGroupAssignments(fresh.merged, fresh.assignments, fresh.groupNames.keys,
            ContactEditBaseline(fresh.survivor, fresh.originalSurvivorAssignments))
        if (result !is SaveResult.Saved) return@withTransaction false
        dao.insert(DuplicateContactMergeEntity(account, result.value.id, fresh.other.id, result.value.revision,
            fresh.other.revision, fresh.other.remoteContactId, fresh.other.remoteVersion, expectedCard, otherCard,
            expectedGroups, otherGroups, DuplicateMergeState.VERIFYING.name))
        true
    }

    /** Includes the private positional envelope, which directory rows intentionally omit. */
    suspend fun readContact(account: String, id: String): CanonicalContact? {
        val stored = db.contactDao().get(account, id) ?: return null
        return stored.toDomain().copy(preservationEnvelope = db.contactPayloadDao().get(stored.contact.ownerKey)?.toDomain())
    }

    suspend fun groupsDigest(contact: CanonicalContact, allowPending: Boolean = false): String? {
        val rows = dao.edges(contact.accountId, listOf(contact.id))
        if (rows.any { (!allowPending && it.pendingRevision != null) || it.groupConflictState != null || it.labelId == null }) return null
        return assignmentsDigest(contact, rows.assignments(contact.id), rows.associate { it.groupId to requireNotNull(it.labelId) })
    }

    /** Only an unchanged source can be retired. A fresh remote proof is checked just before this CAS. */
    suspend fun retire(intent: DuplicateContactMergeEntity, survivor: CanonicalContact, other: CanonicalContact): Boolean =
        db.withTransaction {
            if (dao.get(intent.accountId, intent.survivorId) != intent ||
                readContact(intent.accountId, intent.survivorId) != survivor || readContact(intent.accountId, intent.otherId) != other ||
                groupsDigest(survivor) != intent.survivorGroupsDigest || groupsDigest(other) != intent.otherGroupsDigest)
                return@withTransaction false
            if (repository.applyDeletionInCurrentTransaction(other.revision, intent.accountId, other.id, retainMergeSource = true)
                !is RoomCanonicalContactMutationResult.Applied) return@withTransaction false
            dao.markRetiring(intent.accountId, intent.survivorId)
            true
        }

    suspend fun hold(intent: DuplicateContactMergeEntity) = db.withTransaction {
        if (dao.get(intent.accountId, intent.survivorId) == intent) dao.requireReview(intent.accountId, intent.survivorId)
    }

    suspend fun stillRetiring(intent: DuplicateContactMergeEntity, survivor: CanonicalContact, source: CanonicalContact): Boolean =
        db.withTransaction {
            val pending = db.outboxDao().get(intent.accountId, AggregateType.CONTACT.name, intent.otherId)
            dao.get(intent.accountId, intent.survivorId) == intent &&
                pending?.operation == MutationOperation.DELETE.name && pending.revision == source.revision &&
                pending.state == DurableMutationState.IN_FLIGHT.name && source.isDeleted &&
                readContact(intent.accountId, intent.survivorId) == survivor &&
                readContact(intent.accountId, intent.otherId) == source &&
                groupsDigest(survivor, allowPending = true) == intent.survivorGroupsDigest
        }

    /** The separate source still exists on Proton. Reopen its retained Room fields after a stale final proof. */
    suspend fun reopenSource(intent: DuplicateContactMergeEntity, source: CanonicalContact): Boolean = db.withTransaction {
        val current = readContact(intent.accountId, intent.otherId)
        val pending = db.outboxDao().get(intent.accountId, AggregateType.CONTACT.name, intent.otherId)
        if (dao.get(intent.accountId, intent.survivorId) != intent || current != source || !source.isDeleted ||
            pending?.operation != MutationOperation.DELETE.name || pending.remoteIdentity != intent.otherRemoteId ||
            pending.revision != source.revision || source.revision != intent.otherRevision + 1) return@withTransaction false
        check(db.outboxDao().deleteRevision(intent.accountId, AggregateType.CONTACT.name, intent.otherId, pending.revision) == 1)
        db.contactDao().upsert(source.copy(isDeleted = false, revision = Math.incrementExact(source.revision),
            pendingMutationRevision = null, conflictState = null).toEntity())
        db.contactConflictDao().delete(intent.accountId, intent.otherId)
        dao.requireReview(intent.accountId, intent.survivorId)
        true
    }
}

/** Inside the remote adoption transaction, carry the preview forward only across this verified read. */
internal suspend fun advanceDuplicateSourceAfterRead(
    db: ContakoDatabase, before: CanonicalContact, adopted: CanonicalContact, verified: VerifiedContactCard,
) {
    if (before.isDeleted || before.pendingMutationRevision != null || before.conflictState != null ||
        before.remoteVersion == null || before.remoteVersion != verified.version?.value ||
        before.remoteContactId != verified.id.value || verified.contact.remoteContactId != verified.id.value ||
        verified.contact.accountId != before.accountId ||
        verified.contact.remoteVCardUid != (before.remoteVCardUid ?: before.id)) return
    val dao = db.duplicateContactMergeDao()
    val job = dao.verifyingSource(before.accountId, before.id, before.revision) ?: return
    if (job.otherRemoteId != before.remoteContactId || job.otherRemoteVersion != before.remoteVersion ||
        mergeCardDigest(before) != job.otherCardDigest || mergeCardDigest(adopted) != job.otherCardDigest ||
        verifiedMergeGroupDigest(verified.contact) != job.otherGroupsDigest) return
    check(dao.advanceVerifiedSourceRevision(before.accountId, before.id, before.revision, adopted.revision) == 1)
}

/** A changed, verified source belongs to its owner. Retain it and let ordinary remote adoption update it. */
internal suspend fun reopenChangedDuplicateSource(
    db: ContakoDatabase, account: com.patmanak.contako.data.gateway.AccountScope, id: String, verified: VerifiedContactCard,
): Boolean = db.withTransaction {
    val intent = db.duplicateContactMergeDao().retiring(account.value, id) ?: return@withTransaction false
    if (verified.contact.accountId != account.value || verified.id.value != intent.otherRemoteId ||
        verified.contact.remoteContactId != intent.otherRemoteId) return@withTransaction false
    val store = RoomDuplicateContactMerges(db, RoomContactRepository(db))
    val source = store.readContact(account.value, id) ?: return@withTransaction false
    if (verified.contact.remoteVCardUid == (source.remoteVCardUid ?: source.id) &&
        mergeCardDigest(verified.contact) == intent.otherCardDigest &&
        verifiedMergeGroupDigest(verified.contact) == intent.otherGroupsDigest) return@withTransaction false
    if (!store.reopenSource(intent, source)) return@withTransaction false
    RoomRemoteCanonicalReconciliationStore(db).reconcileTargetedVerified(account, verified)
    true
}

private fun List<DuplicateMergeGroupRow>.assignments(contactId: String) =
    filter { it.contactId == contactId }.mapTo(mutableSetOf()) { ContactGroupAssignment(it.groupId, it.valueId) }

private fun assignmentsDigest(contact: CanonicalContact, assignments: Set<ContactGroupAssignment>, labels: Map<String, String>): String? {
    val groups = assignments.groupBy({ it.emailValueId }, { it.groupId })
    return mergeGroupDigest(contact) { email -> groups[email.id].orEmpty().mapTo(mutableSetOf()) { labels.getValue(it) } }
}

/** A verified read can recover a lost survivor PUT ACK without replacing locally staged group edges. */
internal suspend fun acknowledgeVerifiedDuplicateMerge(
    db: ContakoDatabase, local: CanonicalContact, outbox: OutboxMutationEntity, verified: VerifiedContactCard,
): Boolean = db.withTransaction {
    if (!outbox.requiresReconciliation || outbox.operation != MutationOperation.UPSERT.name ||
        local.isDeleted || local.pendingMutationRevision != outbox.revision || local.remoteContactId != verified.id.value ||
        outbox.remoteIdentity != verified.id.value || verified.version == null ||
        verified.contact.remoteContactId != verified.id.value || verified.contact.accountId != local.accountId ||
        verified.contact.remoteVCardUid != (local.remoteVCardUid ?: local.id)) return@withTransaction false
    val job = db.duplicateContactMergeDao().get(local.accountId, local.id) ?: return@withTransaction false
    if (job.state != DuplicateMergeState.VERIFYING.name || job.survivorRevision != outbox.revision ||
        db.outboxDao().get(local.accountId, AggregateType.CONTACT.name, local.id) != outbox ||
        db.contactConflictDao().get(local.accountId, local.id)?.choice != null ||
        mergeCardDigest(local) != job.survivorCardDigest || mergeCardDigest(verified.contact) != job.survivorCardDigest)
        return@withTransaction false
    val desired = local.valuesOf(ContactValueKind.EMAIL)
    val remote = verified.contact.valuesOf(ContactValueKind.EMAIL)
    if (desired.size != remote.size || desired.zip(remote).any { (left, right) -> left.value != right.value })
        return@withTransaction false
    val emailIds = desired.zip(remote).mapNotNull { (left, right) ->
        right.metadata[PROTON_EMAIL_ID_KEY]?.takeIf { it.isNotBlank() }?.let { left.id to it }
    }.toMap()
    // ACK finalization and its state precondition run in this single transaction. No network write is authorized.
    if (outbox.state != DurableMutationState.IN_FLIGHT.name)
        db.outboxDao().upsert(outbox.copy(state = DurableMutationState.IN_FLIGHT.name))
    val receipt = RemoteMutationAcknowledgement(verified.id.value, verified.version.value, emailIdsByValueId = emailIds)
    check(RoomMutationExecutionStore(db).acknowledgeAndFinish(outbox.toCommand(), receipt))
    true
}
