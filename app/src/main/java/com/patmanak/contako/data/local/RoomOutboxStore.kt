package com.patmanak.contako.data.local

import androidx.room.withTransaction
import com.patmanak.contako.data.android.AndroidAdoptionState
import com.patmanak.contako.data.android.AndroidLedgerCasResult
import com.patmanak.contako.data.android.RoomAndroidProjectionLedger
import com.patmanak.contako.data.gateway.AccountScope
import com.patmanak.contako.data.gateway.GatewayFailureCategory
import com.patmanak.contako.data.sync.RemoteMutationOperation
import com.patmanak.contako.data.sync.DurableMutationCommand
import com.patmanak.contako.data.sync.RetryDecision

/** Durable compare-and-set lifecycle boundary used by the synchronization engine. */
internal class RoomOutboxStore(private val database: ContakoDatabase) {
    suspend fun eligible(accountId: String, nowEpochMillis: Long, limit: Int): List<OutboxMutationEntity> {
        require(accountId.isNotBlank())
        require(limit in 1..MAX_BATCH_SIZE)
        return database.outboxDao().getEligible(accountId, nowEpochMillis, limit)
    }

    suspend fun claim(mutation: OutboxMutationEntity, nowEpochMillis: Long): Boolean =
        database.outboxDao().claim(
            mutation.accountId,
            mutation.aggregateType,
            mutation.aggregateId,
            mutation.revision,
            nowEpochMillis,
        ) == 1

    suspend fun applyRetryDecision(
        mutation: OutboxMutationEntity,
        category: GatewayFailureCategory,
        decision: RetryDecision,
    ): Boolean = when (decision) {
        is RetryDecision.RetryAt -> database.outboxDao().markRetry(
            mutation.accountId,
            mutation.aggregateType,
            mutation.aggregateId,
            mutation.revision,
            decision.attemptCount,
            decision.nextEligibleEpochMillis,
            category.name,
            decision.reconcileBeforeReplay,
        ) == 1
        RetryDecision.ActionRequired -> database.outboxDao().markActionRequired(
            mutation.accountId,
            mutation.aggregateType,
            mutation.aggregateId,
            mutation.revision,
            blockedReason = mutation.blockedReasonFor(category),
            errorCategory = category.name,
        ) == 1
        is RetryDecision.Exhausted -> database.withTransaction {
            val updated = database.outboxDao().markActionRequired(mutation.accountId, mutation.aggregateType,
                mutation.aggregateId, mutation.revision, mutation.blockedReasonFor(category), category.name,
                decision.nextEligibleEpochMillis, decision.reconcileBeforeReplay) == 1
            if (updated) database.mutationRetryRequestDao().upsert(MutationRetryRequestEntity(
                mutation.accountId, mutation.aggregateType, mutation.aggregateId, mutation.revision,
                decision.failedAtEpochMillis,
                if (decision.failedAtEpochMillis > Long.MAX_VALUE - RoomMutationRetryRequestStore.COOLDOWN_MILLIS)
                    Long.MAX_VALUE else decision.failedAtEpochMillis + RoomMutationRetryRequestStore.COOLDOWN_MILLIS,
                consumedAtEpochMillis = decision.failedAtEpochMillis))
            updated
        }
        RetryDecision.Cancelled -> database.outboxDao().markRetry(
            mutation.accountId,
            mutation.aggregateType,
            mutation.aggregateId,
            mutation.revision,
            mutation.attemptCount,
            mutation.nextAttemptAtEpochMillis,
            GatewayFailureCategory.CANCELLED.name,
            mutation.requiresReconciliation,
        ) == 1
        RetryDecision.DeleteConverged -> acknowledge(mutation, mutation.remoteIdentity, mutation.remoteVersion)
    }

    suspend fun acknowledge(
        mutation: OutboxMutationEntity,
        remoteIdentity: String?,
        remoteVersion: String?,
    ): Boolean = database.outboxDao().acknowledge(
        mutation.accountId,
        mutation.aggregateType,
        mutation.aggregateId,
        mutation.revision,
        remoteIdentity,
        remoteVersion,
    ) == 1

    suspend fun finishAcknowledged(mutation: OutboxMutationEntity): Boolean = database.withTransaction {
        val current = database.outboxDao().get(mutation.accountId, mutation.aggregateType, mutation.aggregateId)
            ?: return@withTransaction true
        if (current.revision != mutation.revision || current.state != DurableMutationState.ACKNOWLEDGED.name) {
            return@withTransaction false
        }
        val canonicalReconciled = when (AggregateType.valueOf(current.aggregateType)) {
            AggregateType.CONTACT -> reconcileContact(current)
            AggregateType.GROUP -> reconcileGroup(current)
        }
        if (!canonicalReconciled) return@withTransaction false
        if (current.aggregateType == AggregateType.CONTACT.name) {
            database.contactConflictDao().delete(current.accountId, current.aggregateId)
        }
        database.outboxDao().deleteAcknowledged(
            current.accountId,
            current.aggregateType,
            current.aggregateId,
            current.revision,
        ) == 1
    }

    suspend fun recoverInterrupted(accountId: String, nowEpochMillis: Long): Int =
        database.outboxDao().recoverInterrupted(accountId, nowEpochMillis)

    /** A successful POST proves the identity only. The revision stays pending until verified. */
    suspend fun bindAcceptedCreate(command: DurableMutationCommand, submittedUid: String, remoteId: String) =
        database.withTransaction {
            check(command.aggregateType == AggregateType.CONTACT.name && command.operation == RemoteMutationOperation.CREATE)
            val contact = checkNotNull(database.contactDao().getEntity(command.accountId, command.aggregateId))
            val intent = checkNotNull(database.outboxDao().get(command.accountId, command.aggregateType, command.aggregateId))
            check((contact.remoteVCardUid ?: contact.id) == submittedUid &&
                contact.revision == intent.revision && contact.pendingMutationRevision == intent.revision)
            check((intent.revision == command.revision && intent.state == DurableMutationState.IN_FLIGHT.name) ||
                (intent.revision > command.revision && intent.state == DurableMutationState.PENDING.name &&
                    intent.requiresReconciliation))
            // A newer draft may have a validation block of its own. Binding the accepted
            // identity cannot clear that block or acknowledge the newer contents.
            check(contact.remoteContactId == null && intent.remoteIdentity == null)
            check(database.contactDao().getEntitiesByRemoteContactId(command.accountId, remoteId).isEmpty())
            check(attachContactIdentity(command.accountId, command.aggregateId, remoteId, contact.isDeleted))
            database.contactDao().upsert(contact.copy(remoteContactId = remoteId))
            database.outboxDao().upsert(intent.copy(remoteIdentity = remoteId, requiresReconciliation = true))
        }

    private suspend fun reconcileContact(mutation: OutboxMutationEntity): Boolean {
        val stored = database.contactDao().get(mutation.accountId, mutation.aggregateId) ?: return false
        if (stored.contact.revision != mutation.revision) return false
        if (stored.contact.remoteContactId == null && mutation.remoteIdentity != null) {
            if (!attachContactIdentity(mutation.accountId, mutation.aggregateId, mutation.remoteIdentity, stored.contact.isDeleted)) return false
        }
        database.contactDao().upsert(
            stored.contact.copy(
                remoteContactId = mutation.remoteIdentity,
                remoteVersion = mutation.remoteVersion,
                pendingMutationRevision = null,
                conflictState = null,
            ),
        )
        return true
    }

    /** Caller owns the canonical transaction. Never rebind an existing foreign source. */
    internal suspend fun attachContactIdentity(accountId: String, contactId: String, identity: String, deleted: Boolean): Boolean {
        val ledger = database.androidProjectionLedgerDao().get(accountId, contactId)
        if (ledger == null && !deleted) {
            RoomAndroidProjectionLedger(database).attachCanonicalContact(AccountScope(accountId), contactId, identity)
        } else if (ledger != null) {
            when {
                ledger.sourceIdentity == identity -> Unit
                ledger.sourceIdentity != null || ledger.adoptionState != AndroidAdoptionState.AWAITING_REMOTE_ID.name -> return false
                RoomAndroidProjectionLedger(database).attachSourceIdentity(AccountScope(accountId), contactId,
                    ledger.revision, identity) !is AndroidLedgerCasResult.Updated -> return false
            }
        }
        return true
    }

    private suspend fun reconcileGroup(mutation: OutboxMutationEntity): Boolean {
        val stored = database.contactGroupDao().get(mutation.accountId, mutation.aggregateId) ?: return false
        if (stored.group.revision != mutation.revision) return false
        database.contactGroupDao().upsert(
            stored.group.copy(
                remoteLabelId = mutation.remoteIdentity,
                remoteVersion = mutation.remoteVersion,
                pendingMutationRevision = null,
                conflictState = null,
            ),
        )
        return true
    }

    companion object {
        const val MAX_BATCH_SIZE = 100
    }
}

/** Gateway failures do not identify a denied sub-operation inside a contact upload. */
internal fun OutboxMutationEntity.blockedReasonFor(category: GatewayFailureCategory): String = when (category) {
    GatewayFailureCategory.AUTHENTICATION_REQUIRED -> "AUTHENTICATION_REQUIRED"
    GatewayFailureCategory.HUMAN_VERIFICATION_REQUIRED -> "INTERACTIVE_AUTHENTICATION_REQUIRED"
    GatewayFailureCategory.PERMISSION_OR_PLAN_DENIED -> when (AggregateType.valueOf(aggregateType)) {
        AggregateType.GROUP -> "GROUP_CAPABILITY_REQUIRED"
        AggregateType.CONTACT -> "REMOTE_PERMISSION_REQUIRED"
    }
    GatewayFailureCategory.VALIDATION_REJECTED -> "VALIDATION_REJECTED"
    GatewayFailureCategory.CRYPTOGRAPHIC_VERIFICATION_FAILED -> "CRYPTOGRAPHIC_VERIFICATION_FAILED"
    GatewayFailureCategory.CONFLICT, GatewayFailureCategory.NOT_FOUND -> "CONFLICT_RECOVERY_REQUIRED"
    else -> "REMOTE_ACTION_REQUIRED"
}

internal fun OutboxMutationEntity.remoteOperation(): RemoteMutationOperation = when (MutationOperation.valueOf(operation)) {
    MutationOperation.DELETE -> RemoteMutationOperation.DELETE
    MutationOperation.ASSIGNMENTS -> RemoteMutationOperation.ASSIGNMENTS
    MutationOperation.UPSERT -> if (remoteIdentity == null) RemoteMutationOperation.CREATE else RemoteMutationOperation.UPDATE
}
