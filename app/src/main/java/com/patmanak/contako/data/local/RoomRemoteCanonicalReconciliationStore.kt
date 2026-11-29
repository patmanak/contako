package com.patmanak.contako.data.local

import androidx.room.withTransaction
import com.patmanak.contako.data.gateway.AccountScope
import com.patmanak.contako.data.gateway.RemoteContactId
import com.patmanak.contako.data.gateway.VerifiedContactCard
import com.patmanak.contako.data.proton.ContactInventoryPlan
import com.patmanak.contako.data.proton.PROTON_GROUP_IDS_KEY
import com.patmanak.contako.data.sync.CanonicalReconciliationReceipt
import com.patmanak.contako.data.sync.RemoteCanonicalReconciliationStore
import com.patmanak.contako.data.sync.LocalReconciliationInvariant
import com.patmanak.contako.data.sync.checkLocalReconciliationInvariant
import com.patmanak.contako.data.android.AndroidAdoptionState
import com.patmanak.contako.data.android.AndroidProjectionWriteState
import com.patmanak.contako.data.android.AndroidTombstoneState
import com.patmanak.contako.data.android.RoomAndroidProjectionLedger
import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.model.ContactValueKind
import com.patmanak.contako.domain.model.GroupMembership

/** Room transaction implementing remote adoption and the single D-024/D-006 conflict policy. */
internal class RoomRemoteCanonicalReconciliationStore(
    private val database: ContakoDatabase,
    private val evidenceClock: () -> Long = System::currentTimeMillis,
) : RemoteCanonicalReconciliationStore {
    override suspend fun activeRemoteIds(account: AccountScope): Set<RemoteContactId> =
        database.contactDao().activeRemoteContactIds(account.value).mapTo(mutableSetOf(), ::RemoteContactId)

    override suspend fun identityRepairContacts(account: AccountScope): Set<RemoteContactId> = database.withTransaction {
        val result = mutableSetOf<RemoteContactId>()
        recoveryGroups(account.value).forEach { group ->
            group.memberships.forEach edgeLoop@ { edge ->
                val stored = database.contactDao().get(account.value, edge.contactId) ?: return@edgeLoop
                if (stored.contact.isDeleted || stored.contact.pendingMutationRevision != null) return@edgeLoop
                val emails = stored.toDomain().valuesOf(ContactValueKind.EMAIL)
                val value = emails.singleOrNull { it.id == edge.emailValueId } ?: return@edgeLoop
                if (value.metadata[com.patmanak.contako.data.proton.PROTON_EMAIL_ID_KEY].isNullOrBlank() &&
                    emails.count { it.value.trim().equals(value.value.trim(), ignoreCase = true) } > 1) {
                    stored.contact.remoteContactId?.let { result += RemoteContactId(it) }
                }
            }
        }
        // An import may have preceded group-catalog availability. Its per-email remote
        // metadata survives, but a later catalog-only refresh cannot create the missing
        // canonical edges without a targeted contact reconciliation.
        val knownGroups = database.contactGroupDao().getAll(account.value)
            .filter { !it.group.isDeleted && it.group.remoteLabelId != null }
            .groupBy { requireNotNull(it.group.remoteLabelId) }.values.mapNotNull { it.singleOrNull() }.filter {
            it.group.pendingMutationRevision == null && it.group.conflictState == null &&
                database.outboxDao().get(account.value, AggregateType.GROUP.name, it.group.id) == null
        }
        if (knownGroups.isNotEmpty()) {
            val groupIdsByRemoteLabel = knownGroups.groupBy { requireNotNull(it.group.remoteLabelId) }
                .mapValues { (_, groups) -> groups.map { it.group.id }.toSet() }
            val actualByContact = knownGroups.flatMap { group -> group.memberships.map { edge ->
                edge.contactId to (group.group.id to edge.emailValueId)
            } }.groupBy({ it.first }, { it.second }).mapValues { (_, edges) -> edges.toSet() }
            database.contactDao().getEmailMembershipRepairCandidates(account.value).groupBy { it.contactId }
                .forEach { (contactId, emails) ->
                    val desired = emails.flatMap { email ->
                        StringMapCodec.decode(email.metadataEncoding)[PROTON_GROUP_IDS_KEY].orEmpty()
                            .split(',').map(String::trim).filter(String::isNotEmpty)
                            .flatMap { groupIdsByRemoteLabel[it].orEmpty() }
                            .map { groupId -> groupId to email.valueId }
                    }.toSet()
                    // Extra canonical edges can reflect a more recent acknowledged assignment
                    // than this card's metadata. Only missing proved known edges need a GET.
                    if (!actualByContact[contactId].orEmpty().containsAll(desired)) {
                        result += RemoteContactId(emails.first().remoteContactId)
                    }
                }
        }
        result
    }

    private suspend fun recoveryGroups(accountId: String) = database.contactGroupDao().getAll(accountId).filter { stored ->
        !stored.group.isDeleted && database.outboxDao().get(accountId, AggregateType.GROUP.name, stored.group.id)
            ?.isRepeatedEmailRecoveryCandidate(stored.group.revision, stored.group.pendingMutationRevision) == true
    }

    /** Caller MUST hold the targeted transaction and its owner/revision/source-generation guards. */
    internal suspend fun reconcileTargetedVerified(account: AccountScope, verified: VerifiedContactCard,
        verifiedUniqueCreation: Boolean = false) {
        reconcileHydrated(account, verified, null, verifiedUniqueCreation)
    }

    override suspend fun commit(
        account: AccountScope,
        plan: ContactInventoryPlan,
        hydratedCards: List<VerifiedContactCard>,
        labelsToReconcile: Set<RemoteContactId>,
        deletionsToReconcile: Set<RemoteContactId>,
    ): CanonicalReconciliationReceipt {
        return database.withTransaction {
        val hydratedIds = hydratedCards.map(VerifiedContactCard::id).toSet()
        require(hydratedIds.size == hydratedCards.size && plan.hydrate.containsAll(hydratedIds))
        require(plan.labelOnly.containsAll(labelsToReconcile))
        require(plan.deleted.containsAll(deletionsToReconcile))
        val baselines = plan.nextCheckpoint.entries.associateBy { it.id }
        hydratedCards.forEach { verified ->
            val baseline = requireNotNull(baselines[verified.id])
            reconcileHydrated(account, verified, baseline.modifiedAtEpochSeconds)
        }
        deletionsToReconcile.forEach { remoteId -> reconcileRemoteDeletion(account, remoteId) }
        // Membership-only changes are durably classified here. The Android/group projection stage
        // performs the representation repair after the group inventory is available.
        CanonicalReconciliationReceipt(hydratedIds, labelsToReconcile, deletionsToReconcile)
        }
    }

    /**
     * @param remoteModifiedAtEpochSeconds server modification time, or `null` for a
     * public-directory inventory under `D-096`. Concurrent changes require an explicit user choice;
     * observation time MUST NOT be used to infer which version wins.
     */
    private suspend fun reconcileHydrated(
        account: AccountScope,
        verified: VerifiedContactCard,
        remoteModifiedAtEpochSeconds: Long?,
        verifiedUniqueCreation: Boolean = false,
    ) {
        val dao = database.contactDao()
        val remote = verified.contact
        // Proton IDs are authoritative. A vCard UID can be duplicated by imports;
        // use it only to recover one explicitly ambiguous, unbound local creation.
        val stored = dao.getByRemoteContactId(account.value, verified.id.value)
            ?: remote.remoteVCardUid?.let { uid ->
                dao.getUnboundCreateCandidates(account.value, uid).singleOrNull()
            }
        if (stored == null) {
            val adopted = remote.copy(
                    accountId = account.value,
                    // A remote opaque ID can equal an unrelated local draft ID. Neither
                    // that coincidence nor a shared UID authorizes replacing the draft.
                    id = if (dao.get(account.value, remote.id) == null) remote.id
                        else java.util.UUID.randomUUID().toString(),
                    revision = 1,
                    // No server time available: record observation time so the row is still ordered
                    // locally. It is never presented as server-attested evidence.
                    updatedAtEpochMillis = remoteModifiedAtEpochSeconds?.times(1_000L)
                        ?: System.currentTimeMillis(),
                    remoteContactId = verified.id.value,
                    remoteVersion = verified.version?.value,
                    pendingMutationRevision = null,
                    conflictState = null,
                    isDeleted = false,
                )
            replaceContact(adopted)
            recordProtonEvidence(adopted, com.patmanak.contako.domain.sync.ContactSyncEvidenceKind.VERIFIED_READ)
            return
        }

        val local = stored.toDomain().copy(
            preservationEnvelope = database.contactPayloadDao().get(stored.contact.ownerKey)?.toDomain(),
        )
        val outbox = local.pendingMutationRevision?.let {
            database.outboxDao().get(account.value, AggregateType.CONTACT.name, local.id)
        }
        if (local.pendingMutationRevision == null) {
            adoptRemote(local, remote, verified, remoteModifiedAtEpochSeconds)
            return
        }
        checkLocalReconciliationInvariant(outbox != null && outbox.revision == local.pendingMutationRevision,
            LocalReconciliationInvariant.INTENT_REVISION)
        checkNotNull(outbox)
        if (outbox.operation == MutationOperation.DELETE.name &&
            reopenChangedDuplicateSource(database, account, local.id, verified)) return
        if (acknowledgeVerifiedDuplicateMerge(database, local, outbox, verified)) return
        val acceptedIdentity = local.remoteContactId == verified.id.value && outbox.remoteIdentity == verified.id.value &&
            local.remoteVersion == null && local.conflictState == null && remote.remoteVCardUid == (local.remoteVCardUid ?: local.id)
        val verifyingCreation = (verifiedUniqueCreation || acceptedIdentity) && outbox.requiresReconciliation && outbox.remoteVersion == null
        val deliveredProjection = if (verifyingCreation) RoomContactUploadOverlays(database).wireProjection(local) else null
        if (verifyingCreation && verified.version != null &&
            outbox.operation == MutationOperation.UPSERT.name && !local.isDeleted &&
            deliveredProjection != null &&
            com.patmanak.contako.data.proton.equivalentContactSubmission(deliveredProjection, remote) &&
            canAdoptRemote(remote.copy(accountId = local.accountId, id = local.id))) {
            adoptRemote(local, remote, verified, remoteModifiedAtEpochSeconds)
            checkLocalReconciliationInvariant(database.outboxDao().deleteRevision(
                account.value, AggregateType.CONTACT.name, local.id, outbox.revision) == 1,
                LocalReconciliationInvariant.INTENT_REVISION)
            database.contactConflictDao().delete(account.value, local.id)
            return
        }
        if (local.remoteContactId == null) {
            // Recover only the stable vCard UID of an ambiguous creation, never a name match.
            checkLocalReconciliationInvariant(remote.remoteVCardUid != null &&
                (remote.remoteVCardUid == local.remoteVCardUid || remote.remoteVCardUid == local.id),
                LocalReconciliationInvariant.CREATION_UID)
            RoomContactConflictStore(database).capture(local.copy(remoteContactId = verified.id.value),
                outbox.copy(remoteIdentity = verified.id.value), verified)
            return
        }

        // Hydration (including post-write invalidation) is not evidence of a remote edit.
        // Compare against the durable intent's baseline, never against its local edited values.
        if (database.contactConflictDao().get(account.value, local.id) != null) {
            RoomContactConflictStore(database).capture(local, outbox, verified)
            return
        }
        if (verified.matchesBaseline(outbox.remoteVersion)) {
            if (outbox.state == DurableMutationState.ACTION_REQUIRED.name &&
                outbox.blockedReason == "EDIT_DELETE_RECOVERY_REQUIRED" &&
                database.outboxDao().resumeUnchangedDeleteConflict(account.value, local.id, outbox.revision) == 1
            ) {
                dao.upsert(local.copy(conflictState = null).toEntity())
            }
            return
        }

        RoomContactConflictStore(database).capture(local, outbox, verified)
    }

    private suspend fun reconcileRemoteDeletion(account: AccountScope, remoteId: RemoteContactId) {
        val stored = database.contactDao().getByRemoteContactId(account.value, remoteId.value) ?: return
        val local = stored.toDomain()
        val outbox = database.outboxDao().get(account.value, AggregateType.CONTACT.name, local.id)
        checkLocalReconciliationInvariant(outbox?.revision == local.pendingMutationRevision &&
            (outbox == null || outbox.revision == local.revision), LocalReconciliationInvariant.INTENT_REVISION)
        if (outbox != null) {
            if (outbox.operation == MutationOperation.DELETE.name) {
                database.contactConflictDao().delete(account.value, local.id)
                database.contactDao().upsert(
                    stored.contact.copy(
                        pendingMutationRevision = null,
                        conflictState = null,
                        isDeleted = true,
                    ),
                )
                check(
                    database.outboxDao().deleteRevision(
                        account.value,
                        AggregateType.CONTACT.name,
                        local.id,
                        outbox.revision,
                    ) == 1,
                )
                recordProtonEvidence(local.copy(pendingMutationRevision = null, conflictState = null, isDeleted = true),
                    com.patmanak.contako.domain.sync.ContactSyncEvidenceKind.CONFIRMED_ABSENCE)
                return
            }
            database.contactConflictDao().get(account.value, local.id)?.takeIf { !it.remoteDeleted || it.choice != null }?.let {
                database.contactConflictDao().upsert(it.copy(choice = null, remoteDeleted = true,
                    generation = java.util.UUID.randomUUID().toString()))
            }
            val reason = RoomDeletionRecoveryStore.REQUIRED
            if (local.conflictState != reason || outbox.blockedReason != reason ||
                outbox.state != DurableMutationState.ACTION_REQUIRED.name || outbox.errorCategory != "CONFLICT") {
                blockConflict(local, outbox, reason)
            }
            return
        }
        // Canonical absence may have committed before obligation cleanup or cursor acknowledgement.
        if (local.isDeleted) return
        val overlays = RoomContactUploadOverlays(database)
        if (overlays.has(account.value, local.id)) {
            // Withheld input remains durable user intent even after its wire projection was acknowledged.
            val revision = Math.incrementExact(local.revision)
            val retained = local.copy(revision = revision, pendingMutationRevision = revision, isDeleted = false)
            val now = evidenceClock()
            val retainedIntent = OutboxMutationEntity(account.value, AggregateType.CONTACT.name, local.id,
                MutationOperation.UPSERT.name, revision, now, now,
                remoteIdentity = local.remoteContactId, remoteVersion = local.remoteVersion,
                idempotencyKey = java.util.UUID.randomUUID().toString(), requiresReconciliation = true)
            overlays.advanceRevision(account.value, local.id, revision)
            blockConflict(retained, retainedIntent, "REMOTE_DELETION_RECOVERY_REQUIRED")
            RoomDeletionRecoveryStore(database).discover(account.value)
            return
        }
        database.contactDao().upsert(
            stored.contact.copy(
                revision = stored.contact.revision + 1,
                pendingMutationRevision = null,
                conflictState = null,
                isDeleted = true,
            ),
        )
        database.contactDao().deleteValues(account.value, local.id)
        recordProtonEvidence(local.copy(revision = local.revision + 1, pendingMutationRevision = null,
            conflictState = null, isDeleted = true), com.patmanak.contako.domain.sync.ContactSyncEvidenceKind.CONFIRMED_ABSENCE)
    }

    /** @param modifiedAtEpochSeconds `null` for a public-directory inventory; see `D-096`. */
    internal suspend fun adoptRemote(
        local: CanonicalContact,
        remote: CanonicalContact,
        verified: VerifiedContactCard,
        modifiedAtEpochSeconds: Long?,
    ) = database.withTransaction {
        val overlays = RoomContactUploadOverlays(database)
        val adopted = overlays.overlayRemote(local, retainLocalContactComplements(local, remote)).copy(
                accountId = local.accountId,
                id = local.id,
                revision = local.revision + 1,
                updatedAtEpochMillis = modifiedAtEpochSeconds?.times(1_000L)
                    ?: System.currentTimeMillis(),
                remoteContactId = verified.id.value,
                remoteVersion = verified.version?.value,
                pendingMutationRevision = null,
                conflictState = null,
                isDeleted = false,
            )
        replaceContact(adopted)
        overlays.advanceRevision(adopted.accountId, adopted.id, adopted.revision, adopted)
        advanceDuplicateSourceAfterRead(database, local, adopted, verified)
        // An acknowledged full-card fingerprint already proves an unchanged readback, even
        // when the codec materializes generated N/ORG/date forms absent from the local editor.
        // Unknown legacy baselines cannot prove a new remote field change; establish the
        // verified baseline first rather than invent an observation date during migration.
        val knownFullBaseline = local.remoteVersion?.let {
            it.startsWith("content-v3:") || it.startsWith("content-v1:")
        } == true
        val mayObserveChange = local.pendingMutationRevision != null ||
            (knownFullBaseline && !verified.matchesBaseline(local.remoteVersion))
        if (mayObserveChange && !sameContactContent(local, adopted)) {
            database.contactContentChangesDao().upsert(
                ContactContentChangeEntity(adopted.accountId, adopted.id, evidenceClock()),
            )
        }
        recordProtonEvidence(adopted, com.patmanak.contako.domain.sync.ContactSyncEvidenceKind.VERIFIED_READ)
    }

    private suspend fun recordProtonEvidence(contact: CanonicalContact, kind: com.patmanak.contako.domain.sync.ContactSyncEvidenceKind) {
        // The read/ack covers the wire projection, not the withheld local e-mail values.
        if (RoomContactUploadOverlays(database).has(contact.accountId, contact.id)) return
        val source = contact.remoteContactId ?: return
        RoomContactSyncEvidenceStore(database).recordProton(contact.accountId, contact.id, contact.revision, source,
            contact.remoteVersion, kind, evidenceClock())
    }

    internal suspend fun canAdoptRemote(contact: CanonicalContact, discardContactWriteMemberships: Boolean = false): Boolean {
        val local = database.contactDao().get(contact.accountId, contact.id)?.toDomain()
            ?: return pendingMembershipsFor(contact, discardContactWriteMemberships) != null
        return pendingMembershipsFor(RoomContactUploadOverlays(database).overlayRemote(local, contact), discardContactWriteMemberships) != null
    }

    private suspend fun pendingMembershipsFor(contact: CanonicalContact,
        discardContactWriteMemberships: Boolean = false): List<GroupMembershipEntity>? {
        val oldEmails = database.contactDao().get(contact.accountId, contact.id)?.toDomain()
            ?.valuesOf(ContactValueKind.EMAIL).orEmpty().associateBy { it.id }
        val newEmails = contact.valuesOf(ContactValueKind.EMAIL)
        return database.contactGroupDao().getAll(contact.accountId)
            .filter { it.group.pendingMutationRevision != null }
            .flatMap { stored ->
                val partial = RoomPartialGroupMutationStore(database)
                partial.ensureScoped(stored)
                val deferred = if (partial.isDeferredOnly(contact.accountId, stored.group.id, stored.group.revision))
                    partial.deferredMemberships(contact.accountId, stored.group.id,
                        includeContactWriteMemberships = !discardContactWriteMemberships) else null
                stored.memberships.filter { it.contactId == contact.id &&
                    (deferred == null || GroupMembership(it.contactId, it.emailValueId) in deferred) }
            }
            .map { membership ->
                val old = oldEmails[membership.emailValueId] ?: return null
                val replacement = repeatedEmailReplacement(old, oldEmails.values.toList(), newEmails)
                if (replacement == null) return null
                membership.copy(emailValueId = replacement.id)
            }
    }

    private suspend fun replaceContact(contact: CanonicalContact) {
        val dao = database.contactDao()
        // Only freshly proved repair of a missing identity on a repeated row can reopen
        // this legacy preparation failure. Never clear unrelated conflicts or denials.
        val oldEmails = dao.get(contact.accountId, contact.id)?.toDomain()?.valuesOf(ContactValueKind.EMAIL).orEmpty()
        val repairedOccurrences = oldEmails.filter { old ->
            old.metadata[com.patmanak.contako.data.proton.PROTON_EMAIL_ID_KEY].isNullOrBlank() &&
                oldEmails.count { it.value.trim().equals(old.value.trim(), ignoreCase = true) } > 1 &&
                !repeatedEmailReplacement(old, oldEmails, contact.valuesOf(ContactValueKind.EMAIL))
                    ?.metadata?.get(com.patmanak.contako.data.proton.PROTON_EMAIL_ID_KEY).isNullOrBlank()
        }.map { it.id }.toSet()
        val repairedGroups = recoveryGroups(contact.accountId).filter { group ->
            group.memberships.any { it.contactId == contact.id && it.emailValueId in repairedOccurrences }
        }.map { it.group.id }
        // An acknowledged contact write may need a fresh card while independent group intent
        // is still pending. Preserve those assignments across value-ID replacement/FK cleanup.
        val pendingMemberships = pendingMembershipsFor(contact)
        checkLocalReconciliationInvariant(pendingMemberships != null,
            LocalReconciliationInvariant.PENDING_GROUP_EMAIL_REMAP)
        checkNotNull(pendingMemberships)
        dao.upsert(contact.toEntity())
        dao.upsertValues(contact.values.map { it.toEntity(contact) })
        val retained = contact.values.map { it.id }
        if (retained.isEmpty()) dao.deleteValues(contact.accountId, contact.id)
        else dao.deleteValuesNotIn(contact.accountId, contact.id, retained)
        contact.preservationEnvelope?.let {
            database.contactPayloadDao().upsert(it.toEntity(contact.accountId, contact.id))
        }
        reconcileGroupMemberships(contact)
        RoomPartialGroupMutationStore(database).remapMemberships(contact.accountId, contact.id, pendingMemberships,
            oldEmails, contact.valuesOf(ContactValueKind.EMAIL))
        database.contactGroupDao().insertMemberships(pendingMemberships)
        repairedGroups.forEach { id ->
            val group = database.contactGroupDao().get(contact.accountId, id) ?: return@forEach
            val intent = database.outboxDao().get(contact.accountId, AggregateType.GROUP.name, id) ?: return@forEach
            if (!intent.isRepeatedEmailRecoveryCandidate(group.group.revision, group.group.pendingMutationRevision)) return@forEach
            val complete = group.memberships.all { edge ->
                val row = dao.getValue(contact.accountId, edge.contactId, edge.emailValueId)
                row != null && !StringMapCodec.decode(row.metadataEncoding)[com.patmanak.contako.data.proton.PROTON_EMAIL_ID_KEY].isNullOrBlank()
            }
            // Preparation still waits for contact writes; retaining ACTION_REQUIRED here
            // would strand the group after the repaired identities have been persisted.
            if (complete) {
                database.outboxDao().upsert(intent.copy(state = DurableMutationState.PENDING.name,
                    blockedReason = null, errorCategory = null, requiresReconciliation = true, nextAttemptAtEpochMillis = 0))
            }
        }
        RoomPartialGroupMutationStore(database).wakeForContact(contact.accountId, contact.id)
        attachToAndroidProjection(contact)
    }

    /**
     * Projects Proton's per-email group labels into canonical memberships.
     *
     * The vCard decoder already stores the label identifiers in each email value's metadata, but
     * nothing read them back, so every synchronized group stayed empty and the Groups screen showed
     * only zero-member entries. Per `D-007` membership is email-level on Proton, which is exactly
     * what the metadata carries.
     */
    private suspend fun reconcileGroupMemberships(contact: CanonicalContact) {
        val groupDao = database.contactGroupDao()
        // Proton labels are remote identifiers; canonical groups key on their own id.
        val byRemoteLabel = groupDao.getAll(contact.accountId)
            .filter { stored ->
                val partial = RoomPartialGroupMutationStore(database)
                partial.ensureScoped(stored)
                !stored.group.isDeleted && stored.group.conflictState == null &&
                    (stored.group.pendingMutationRevision == null ||
                        partial.isDeferredOnly(contact.accountId, stored.group.id, stored.group.revision))
            }
            .mapNotNull { stored -> stored.group.remoteLabelId?.let { it to stored.toDomain() } }
            .toMap()
        if (byRemoteLabel.isEmpty()) return

        val desired = contact.values
            .filter { it.kind == ContactValueKind.EMAIL }
            .flatMap { email ->
                email.metadata[PROTON_GROUP_IDS_KEY]
                    .orEmpty()
                    .split(',')
                    .map(String::trim)
                    .filter(String::isNotEmpty)
                    // A label absent from the group inventory is skipped; the next pass picks it
                    // up once the group stage has imported it.
                    .mapNotNull { labelId -> byRemoteLabel[labelId] }
                    .map { group -> group to GroupMembership(contact.id, email.id) }
            }
            .distinct()

        byRemoteLabel.values.forEach { group ->
            group.memberships
                .filter { it.contactId == contact.id }
                .forEach { existing ->
                    groupDao.deleteMembership(
                        accountId = contact.accountId,
                        groupId = group.id,
                        contactId = existing.contactId,
                        emailValueId = existing.emailValueId,
                    )
                }
        }
        if (desired.isEmpty()) return
        groupDao.insertMemberships(desired.map { (group, membership) -> membership.toEntity(group) })
    }

    /**
     * Registers the contact with the Android projection ledger.
     *
     * Only `RoomAndroidCreatedContactCommitter` attached contacts, which covers the Android-created
     * path alone. A contact adopted from Proton therefore never entered the ledger, the projection
     * page was always empty, and the pass reported success while writing nothing to the provider.
     *
     * A hydrated remote card may replace canonical value identities even when its visible values
     * are unchanged. An existing clean Android ledger must therefore become projectable again;
     * otherwise the provider keeps the old row identity and membership preferred-email context,
     * and the next ingestion correctly rejects the stale ledger. Both contact and membership
     * projection intents are invalidated in this caller-owned Room transaction.
     *
     * Conflicting pre-existing Android ownership remains a no-op under `D-062`. A persistence
     * failure is not swallowed: the outer reconciliation transaction MUST roll back rather than
     * commit only one side of the projection state.
     */
    private suspend fun attachToAndroidProjection(contact: CanonicalContact) {
        val sourceIdentity = contact.remoteContactId ?: return
        val ledgerDao = database.androidProjectionLedgerDao()
        val current = ledgerDao.get(contact.accountId, contact.id)
        if (current == null) {
            // The source identity is already known here, unlike the Android-created path.
            RoomAndroidProjectionLedger(database).attachCanonicalContact(
                AccountScope(contact.accountId),
                contact.id,
                sourceIdentity,
            )
            return
        }
        if (current.tombstoneState != AndroidTombstoneState.NONE.name) return
        val adoptionState = when {
            current.sourceIdentity == sourceIdentity -> current.adoptionState
            current.sourceIdentity == null &&
                current.adoptionState == AndroidAdoptionState.AWAITING_REMOTE_ID.name ->
                AndroidAdoptionState.SOURCE_ID_PENDING.name
            else -> return
        }
        checkLocalReconciliationInvariant(ledgerDao.update(current.copy(
            revision = Math.incrementExact(current.revision),
            sourceIdentity = sourceIdentity,
            pendingProjectionFingerprint = null,
            projectionState = AndroidProjectionWriteState.DETACHED.name,
            adoptionState = adoptionState,
        )) == 1, LocalReconciliationInvariant.CONTACT_PROJECTION_RECEIPT)

        val groupDao = database.androidGroupProjectionDao()
        groupDao.getMembership(contact.accountId, contact.id)?.let { membership ->
            checkLocalReconciliationInvariant(groupDao.updateMembership(membership.copy(
                revision = Math.incrementExact(membership.revision),
                pendingProjectionFingerprint = null,
                projectionState = AndroidProjectionWriteState.DETACHED.name,
            )) == 1, LocalReconciliationInvariant.MEMBERSHIP_PROJECTION_RECEIPT)
        }
    }

    private suspend fun blockConflict(
        local: CanonicalContact,
        outbox: OutboxMutationEntity,
        reason: String,
    ) {
        database.contactDao().upsert(local.copy(conflictState = reason).toEntity())
        database.outboxDao().upsert(outbox.copy(state = DurableMutationState.ACTION_REQUIRED.name,
            blockedReason = reason, errorCategory = "CONFLICT"))
    }
}
