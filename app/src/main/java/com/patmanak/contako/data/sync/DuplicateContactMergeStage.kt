package com.patmanak.contako.data.sync

import androidx.room.withTransaction
import com.patmanak.contako.data.gateway.*
import com.patmanak.contako.data.local.*
import com.patmanak.contako.domain.duplicates.DuplicateMergeState
import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.sync.ContactSyncEvidenceKind

/** Invoked only inside the serialized outbox stage. All remote calls are reads. */
internal class DuplicateContactMergeStage(
    private val account: AccountScope,
    private val database: ContakoDatabase,
    private val cards: ProtonVerifiedContactCardGateway,
    private val clock: () -> Long = System::currentTimeMillis,
    private val retry: MutationRetryPolicy = MutationRetryPolicy(),
) {
    private val dao = database.duplicateContactMergeDao()
    private val store = RoomDuplicateContactMerges(database, RoomContactRepository(database, clock = clock))

    suspend fun advance(drained: MutationDrainResult, isCancelled: () -> Boolean): MutationDrainResult {
        if (drained.cancelled || isCancelled()) return drained.copy(cancelled = true)
        finishAcknowledgedSources()
        if (drained.failureCategories.any { it in sharedFailures }) return drained
        val failures = mutableSetOf<GatewayFailureCategory>()
        for (intent in dao.verifying(account.value, clock())) {
            if (isCancelled()) return drained.copy(cancelled = true)
            when (val result = verifyBoth(intent)) {
                is GatewayOutcome.Success -> if (!result.value) {
                    // Waiting for a real local upload or for its group assignments.
                    val now = clock()
                    dao.defer(account.value, intent.survivorId, intent.verifyAttempts, now + 5_000L)
                }
                is GatewayOutcome.Failure -> {
                    failures += result.category
                    when (val decision = retry.decide(result.category, RemoteMutationOperation.UPDATE,
                        intent.verifyAttempts, clock(), result.retryAfterMillis, dispatched = false)) {
                        is RetryDecision.RetryAt ->
                            dao.defer(account.value, intent.survivorId, decision.attemptCount, decision.nextEligibleEpochMillis)
                        RetryDecision.Cancelled -> return drained.copy(cancelled = true)
                        else -> store.hold(intent)
                    }
                    if (result.category in sharedFailures) break
                }
            }
        }
        val waiting = dao.count(account.value, DuplicateMergeState.VERIFYING.name) +
            dao.count(account.value, DuplicateMergeState.RETIRING.name)
        return drained.copy(progressPending = drained.progressPending + waiting,
            actionRequired = drained.actionRequired + dao.count(account.value, DuplicateMergeState.REVIEW_REQUIRED.name),
            failureCategories = drained.failureCategories + failures)
    }

    private suspend fun verifyBoth(intent: DuplicateContactMergeEntity): GatewayOutcome<Boolean> {
        val survivor = store.readContact(account.value, intent.survivorId)
        val other = store.readContact(account.value, intent.otherId)
        if (survivor == null || other == null || survivor.isDeleted || other.isDeleted ||
            survivor.conflictState != null || other.conflictState != null || other.revision != intent.otherRevision ||
            other.remoteContactId != intent.otherRemoteId || other.remoteVersion != intent.otherRemoteVersion ||
            other.pendingMutationRevision != null ||
            (survivor.pendingMutationRevision != null && survivor.revision != intent.survivorRevision) ||
            mergeCardDigest(other) != intent.otherCardDigest) return conflict()
        if (survivor.pendingMutationRevision != null || store.groupsDigest(survivor) == null ||
            store.groupsDigest(other) == null) return GatewayOutcome.Success(false)
        if (mergeCardDigest(survivor) != intent.survivorCardDigest ||
            store.groupsDigest(survivor) != intent.survivorGroupsDigest ||
            store.groupsDigest(other) != intent.otherGroupsDigest || survivor.remoteContactId == null)
            return conflict()
        val remoteSurvivor = readProof(survivor, intent.survivorCardDigest, intent.survivorGroupsDigest)
        if (remoteSurvivor is GatewayOutcome.Failure) return remoteSurvivor
        if (other.remoteContactId != null) {
            val source = readProof(other, intent.otherCardDigest, intent.otherGroupsDigest)
            if (source is GatewayOutcome.Failure) return source
        }
        return GatewayOutcome.Success(store.retire(intent, survivor, other))
    }

    /** Guard every DELETE transmission, including after a process restart or a lost acknowledgement. */
    suspend fun guardSourceDelete(intent: DuplicateContactMergeEntity, command: DurableMutationCommand): GatewayOutcome<Unit> {
        if (intent.accountId != account.value || command.accountId != account.value ||
            command.aggregateId != intent.otherId || command.expectedRemoteIdentity != intent.otherRemoteId ||
            command.revision != intent.otherRevision + 1) return conflict()
        val survivor = store.readContact(account.value, intent.survivorId)
        val proof = if (survivor == null || survivor.isDeleted || survivor.pendingMutationRevision != null ||
            survivor.conflictState != null || mergeCardDigest(survivor) != intent.survivorCardDigest ||
            store.groupsDigest(survivor, allowPending = true) != intent.survivorGroupsDigest) conflict()
        else readProof(survivor, intent.survivorCardDigest, intent.survivorGroupsDigest)
        if (proof is GatewayOutcome.Failure && proof.category != GatewayFailureCategory.CONFLICT) return proof
        val source = store.readContact(account.value, intent.otherId) ?: return conflict()
        val currentSource = readProof(source, intent.otherCardDigest, intent.otherGroupsDigest) { changed ->
            reopenChangedDuplicateSource(database, account, source.id, changed)
        }
        if (currentSource is GatewayOutcome.Failure) return currentSource
        if (proof is GatewayOutcome.Failure) {
            store.reopenSource(intent, source)
            return proof
        }
        return if (survivor != null && store.stillRetiring(intent, survivor, source)) proof else conflict()
    }

    private suspend fun readProof(local: CanonicalContact, cardDigest: String, groupDigest: String,
        onDifference: suspend (VerifiedContactCard) -> Unit = {}): GatewayOutcome<Unit> {
        val remoteId = local.remoteContactId ?: return conflict()
        return when (val result = cards.fetch(account, RemoteContactId(remoteId))) {
            is GatewayOutcome.Failure -> result
            is GatewayOutcome.Success -> {
                val verified = result.value
                if (verified.id.value != remoteId || verified.contact.accountId != account.value ||
                    verified.contact.remoteContactId != remoteId) conflict()
                else if (verified.contact.remoteVCardUid != (local.remoteVCardUid ?: local.id) ||
                    mergeCardDigest(verified.contact) != cardDigest ||
                    verifiedMergeGroupDigest(verified.contact) != groupDigest) {
                    onDifference(verified)
                    conflict()
                }
                else GatewayOutcome.Success(Unit)
            }
        }
    }

    private suspend fun finishAcknowledgedSources() = database.withTransaction {
        for (intent in dao.awaitingAbsence(account.value)) {
            val source = database.contactDao().getEntity(account.value, intent.otherId) ?: continue
            if (!source.isDeleted || source.pendingMutationRevision != null || source.revision != intent.otherRevision + 1 ||
                database.outboxDao().get(account.value, AggregateType.CONTACT.name, intent.otherId) != null) continue
            val proof = database.contactSyncEvidenceDao().get(account.value, intent.otherId, "PROTON")
            if (intent.otherRemoteId == null || (proof?.kind == ContactSyncEvidenceKind.CONFIRMED_ABSENCE.name &&
                    proof.canonicalRevision == source.revision && proof.sourceIdentity == intent.otherRemoteId)) {
                database.contactDao().deleteValues(account.value, source.id)
                dao.remove(account.value, intent.survivorId)
            }
        }
    }

    private fun conflict() = GatewayOutcome.Failure(GatewayFailureCategory.CONFLICT)

    private companion object {
        val sharedFailures = setOf(GatewayFailureCategory.RATE_LIMITED, GatewayFailureCategory.AUTHENTICATION_REQUIRED,
            GatewayFailureCategory.HUMAN_VERIFICATION_REQUIRED, GatewayFailureCategory.NETWORK_UNAVAILABLE,
            GatewayFailureCategory.TIMEOUT, GatewayFailureCategory.REMOTE_SERVICE_FAILURE,
            GatewayFailureCategory.LOCAL_REQUEST_BUDGET_EXHAUSTED)
    }
}
