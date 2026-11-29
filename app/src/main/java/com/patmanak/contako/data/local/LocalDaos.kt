package com.patmanak.contako.data.local

import androidx.room.Dao
import androidx.room.ColumnInfo
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Relation
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

internal data class ContactWithValues(
    val contact: ContactEntity,
    val values: List<ContactValueEntity>,
)

internal data class EmailMembershipRepairCandidate(
    @ColumnInfo(name = "contact_id") val contactId: String,
    @ColumnInfo(name = "remote_contact_id") val remoteContactId: String,
    @ColumnInfo(name = "value_id") val valueId: String,
    @ColumnInfo(name = "metadata_encoding") val metadataEncoding: String,
) {
    override fun toString() = "EmailMembershipRepairCandidate(REDACTED)"
}

/** Private presentation data only; never serialized to logs or diagnostic reports. */
internal data class BlockedSyncItemRecord(
    @ColumnInfo(name = "aggregate_type") val aggregateType: String,
    @ColumnInfo(name = "aggregate_id") val aggregateId: String,
    @ColumnInfo(name = "display_name") val displayName: String?,
    @ColumnInfo(name = "is_deleted") val isDeleted: Boolean,
    @ColumnInfo(name = "blocked_reason") val blockedReason: String?,
    @ColumnInfo(name = "error_category") val errorCategory: String?,
) {
    override fun toString() = "BlockedSyncItemRecord(REDACTED, aggregateType=$aggregateType)"
}

@Dao
internal interface ContactDao : ContactValueReader {
    @Query("""SELECT id, substr(sort_name, 1, 48) AS label FROM contacts
        WHERE account_id = :accountId AND is_deleted = 0 AND is_favorite = 1
        ORDER BY sort_name COLLATE NOCASE, id LIMIT :limit""")
    suspend fun favoriteShortcuts(accountId: String, limit: Int): List<FavoriteShortcutContact>

    @Query("""SELECT id, substr(sort_name, 1, 48) AS label FROM contacts
        WHERE account_id = :accountId AND is_deleted = 0 AND is_favorite = 1 AND id IN (:contactIds)""")
    suspend fun pinnedFavoriteShortcuts(accountId: String, contactIds: List<String>): List<FavoriteShortcutContact>

    @Query("""SELECT EXISTS(SELECT 1 FROM contacts WHERE account_id = :accountId AND id = :contactId
        AND is_deleted = 0 AND is_favorite = 1)""")
    suspend fun isShortcutFavorite(accountId: String, contactId: String): Boolean

    @Query("""
        SELECT c.display_name AS displayName, trim(c.first_name || ' ' || c.last_name) AS fullName,
               v.kind, v.value
        FROM contacts c LEFT JOIN contact_values v ON v.account_id=c.account_id AND v.contact_id=c.id
             AND v.kind IN ('EMAIL','PHONE')
        WHERE c.account_id=:accountId AND c.is_deleted=0
    """)
    suspend fun getImportMatchFields(accountId: String): List<ContactImportMatchRow>

    @Query("SELECT DISTINCT remote_contact_id FROM contacts WHERE account_id=:accountId AND remote_contact_id IS NOT NULL AND is_deleted=0")
    suspend fun activeRemoteContactIds(accountId: String): List<String>

    @Query("SELECT * FROM contacts WHERE account_id=:accountId AND remote_contact_id=:remoteId LIMIT 2")
    suspend fun getEntitiesByRemoteContactId(accountId: String, remoteId: String): List<ContactEntity>
    @Query("SELECT * FROM contacts WHERE account_id=:accountId AND (remote_vcard_uid=:uid OR id=:uid) LIMIT 2")
    suspend fun getEntitiesByStableCreateUid(accountId: String, uid: String): List<ContactEntity>
    @Query("""
        SELECT c.id AS contact_id, c.remote_contact_id, v.id AS value_id, v.metadata_encoding
        FROM contacts c JOIN contact_values v ON v.account_id = c.account_id AND v.contact_id = c.id
        WHERE c.account_id = :accountId AND c.is_deleted = 0 AND c.remote_contact_id IS NOT NULL
          AND c.pending_mutation_revision IS NULL AND c.conflict_state IS NULL AND v.kind = 'EMAIL'
          AND NOT EXISTS (
              SELECT 1 FROM outbox_mutations o WHERE o.account_id = c.account_id
                AND o.aggregate_type = 'CONTACT' AND o.aggregate_id = c.id
          )
    """)
    suspend fun getEmailMembershipRepairCandidates(accountId: String): List<EmailMembershipRepairCandidate>
    @Query("SELECT EXISTS(SELECT 1 FROM contacts WHERE account_id=:accountId) " +
        "OR EXISTS(SELECT 1 FROM contact_values WHERE account_id=:accountId)")
    fun observeContactTables(accountId: String): Flow<Boolean>

    fun observeActive(accountId: String): Flow<List<ContactWithValues>> =
        observeContactTables(accountId).map { readActive(accountId) }

    @Transaction
    suspend fun readActive(accountId: String): List<ContactWithValues> =
        withValues(accountId, activeHeaders(accountId))

    @Query(
        """
        SELECT * FROM contacts
        WHERE account_id = :accountId AND is_deleted = 0
        ORDER BY sort_name COLLATE NOCASE, id
        """,
    )
    suspend fun activeHeaders(accountId: String): List<ContactEntity>

    @Transaction
    suspend fun get(accountId: String, contactId: String): ContactWithValues? = withValues(getEntity(accountId, contactId))

    /** Metadata-only lookups must not materialize photo/vCard values. */
    @Query("SELECT * FROM contacts WHERE account_id = :accountId AND id = :contactId")
    suspend fun getEntity(accountId: String, contactId: String): ContactEntity?

    @Transaction
    suspend fun getForProjectionPage(accountId: String, contactIds: List<String>): List<ContactWithValues> =
        withValues(accountId, projectionHeaders(accountId, contactIds))

    @Query("SELECT * FROM contacts WHERE account_id = :accountId AND id IN (:contactIds)")
    suspend fun projectionHeaders(accountId: String, contactIds: List<String>): List<ContactEntity>

    @Transaction
    suspend fun getByRemoteContactId(accountId: String, remoteContactId: String): ContactWithValues? =
        withValues(getEntitiesByRemoteContactId(accountId, remoteContactId).firstOrNull())

    @Transaction
    suspend fun getByRemoteVCardUid(accountId: String, remoteVCardUid: String): ContactWithValues? =
        withValues(remoteVCardHeader(accountId, remoteVCardUid))

    @Query("SELECT * FROM contacts WHERE account_id = :accountId AND remote_vcard_uid = :remoteVCardUid LIMIT 1")
    suspend fun remoteVCardHeader(accountId: String, remoteVCardUid: String): ContactEntity?

    /** UID matching is restricted to an ambiguous, still-unbound creation at its exact revision. */
    @Transaction
    suspend fun getUnboundCreateCandidates(accountId: String, uid: String): List<ContactWithValues> =
        withValues(accountId, unboundCreateHeaders(accountId, uid))

    @Query(
        """
        SELECT c.* FROM contacts c JOIN outbox_mutations o
        ON o.account_id = c.account_id AND o.aggregate_id = c.id
        WHERE c.account_id = :accountId AND c.remote_contact_id IS NULL
        AND o.aggregate_type = 'CONTACT' AND o.operation IN ('UPSERT', 'DELETE')
        AND o.remote_identity IS NULL AND o.requires_reconciliation = 1
        AND c.pending_mutation_revision = o.revision AND c.revision = o.revision
        AND (c.remote_vcard_uid = :uid OR c.id = :uid)
        """,
    )
    suspend fun unboundCreateHeaders(accountId: String, uid: String): List<ContactEntity>

    @Upsert
    suspend fun upsert(contact: ContactEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(contact: ContactEntity): Long

    @Query(
        "UPDATE contacts SET revision = revision + 1 " +
            "WHERE account_id = :accountId AND id = :contactId AND revision = :expectedRevision",
    )
    suspend fun compareAndSetRevision(accountId: String, contactId: String, expectedRevision: Long): Int

    @Query("SELECT id FROM contact_values WHERE account_id = :accountId AND contact_id = :contactId")
    suspend fun getValueIds(accountId: String, contactId: String): List<String>

    @Transaction
    suspend fun getValue(accountId: String, contactId: String, valueId: String): ContactValueEntity? =
        storedValue(accountId, contactId, valueId)?.materialize(this)

    @Query(CONTACT_VALUE_COLUMNS + "FROM contact_values AS v " +
        "WHERE v.account_id=:accountId AND v.contact_id=:contactId AND v.id=:valueId")
    suspend fun storedValue(accountId: String, contactId: String, valueId: String): StoredContactValue?

    @Query("DELETE FROM contact_values WHERE account_id = :accountId AND contact_id = :contactId")
    suspend fun deleteValues(accountId: String, contactId: String)

    @Query(
        """
        DELETE FROM contact_values
        WHERE account_id = :accountId AND contact_id = :contactId AND id NOT IN (:retainedIds)
        """,
    )
    suspend fun deleteValuesNotIn(accountId: String, contactId: String, retainedIds: List<String>)

    @Upsert
    suspend fun upsertValues(values: List<ContactValueEntity>)
}

private suspend fun ContactDao.withValues(accountId: String, contacts: List<ContactEntity>): List<ContactWithValues> {
    val values = valuesByOwner(accountId, contacts)
    return contacts.map { ContactWithValues(it, values[it.ownerKey].orEmpty()) }
}

private suspend fun ContactDao.withValues(contact: ContactEntity?): ContactWithValues? =
    contact?.let { withValues(it.accountId, listOf(it)).single() }

@Dao
internal interface ContactPayloadDao {
    @Transaction
    suspend fun get(ownerKey: String): ContactPayloadEntity? {
        val prefixes = prefixes(ownerKey) ?: return null
        val raw = readPayloadText(prefixes.rawSize, prefixes.rawPrefix) { start, count ->
            rawSlice(ownerKey, start, count)
        }
        val baseline = prefixes.baselineSize?.let { size ->
            readPayloadText(size, prefixes.baselinePrefix) { start, count -> baselineSlice(ownerKey, start, count) }
        }
        return ContactPayloadEntity(ownerKey, raw, baseline)
    }

    @Query(CONTACT_PAYLOAD_PREFIXES)
    suspend fun prefixes(ownerKey: String): ContactPayloadPrefixes?

    @Query(RAW_PROPERTIES_SLICE)
    suspend fun rawSlice(ownerKey: String, start: Int, count: Int): ByteArray

    @Query(REMOTE_BASELINE_SLICE)
    suspend fun baselineSlice(ownerKey: String, start: Int, count: Int): ByteArray

    @Upsert
    suspend fun upsert(payload: ContactPayloadEntity)
}

@Dao
internal interface ContactGroupDao {
    @Transaction
    @Query(
        """
        SELECT * FROM contact_groups
        WHERE account_id = :accountId AND is_deleted = 0
        ORDER BY name COLLATE NOCASE, id
        """,
    )
    fun observeActive(accountId: String): Flow<List<ContactGroupWithMemberships>>

    @Transaction
    @Query("SELECT * FROM contact_groups WHERE account_id = :accountId AND id = :groupId")
    suspend fun get(accountId: String, groupId: String): ContactGroupWithMemberships?

    @Transaction
    @Query("SELECT * FROM contact_groups WHERE account_id = :accountId ORDER BY id")
    suspend fun getAll(accountId: String): List<ContactGroupWithMemberships>

    @Query("SELECT COUNT(*) FROM contact_groups WHERE account_id = :accountId")
    suspend fun countForProjection(accountId: String): Int

    @Query("""
        SELECT m.* FROM group_memberships m
        JOIN contact_groups g ON g.account_id = m.account_id AND g.id = m.group_id
        WHERE m.account_id = :accountId AND m.contact_id IN (:contactIds) AND g.is_deleted = 0
    """)
    suspend fun getActiveMembershipsForContacts(accountId: String, contactIds: List<String>): List<GroupMembershipEntity>

    @Query("SELECT DISTINCT remote_label_id FROM contact_groups " +
        "WHERE account_id = :accountId AND is_deleted = 0 AND remote_label_id IS NOT NULL")
    suspend fun knownActiveRemoteIds(accountId: String): List<String>

    @Query("""
        SELECT g.remote_label_id FROM contact_groups g
        JOIN outbox_mutations o ON o.account_id = g.account_id AND o.aggregate_id = g.id
            AND o.revision = g.pending_mutation_revision AND o.aggregate_type = 'GROUP'
        WHERE g.account_id = :accountId AND g.is_deleted = 1 AND g.remote_label_id IS NOT NULL
            AND o.operation = 'DELETE' AND o.blocked_reason IS NULL
            AND (o.state = 'IN_FLIGHT' OR (o.state = 'PENDING' AND o.requires_reconciliation = 1))
    """)
    suspend fun interruptedDeleteRemoteIds(accountId: String): List<String>

    @Transaction
    @Query("SELECT * FROM contact_groups WHERE account_id = :accountId AND remote_label_id = :remoteLabelId LIMIT 1")
    suspend fun getByRemoteLabelId(accountId: String, remoteLabelId: String): ContactGroupWithMemberships?

    @Upsert
    suspend fun upsert(group: ContactGroupEntity)

    @Query(
        "UPDATE contact_groups SET revision = revision + 1 " +
            "WHERE account_id = :accountId AND id = :groupId AND revision = :expectedRevision",
    )
    suspend fun compareAndSetRevision(
        accountId: String,
        groupId: String,
        expectedRevision: Long,
    ): Int

    @Query("DELETE FROM group_memberships WHERE account_id = :accountId AND group_id = :groupId")
    suspend fun deleteMemberships(accountId: String, groupId: String)

    @Query(
        "SELECT COUNT(*) FROM group_memberships WHERE account_id = :accountId AND group_id = :groupId",
    )
    suspend fun countMembershipsForGroup(accountId: String, groupId: String): Int

    @Query(
        "DELETE FROM group_memberships " +
            "WHERE account_id = :accountId AND group_id = :groupId " +
            "AND contact_id = :contactId AND email_value_id = :emailValueId",
    )
    suspend fun deleteMembership(
        accountId: String,
        groupId: String,
        contactId: String,
        emailValueId: String,
    ): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMemberships(memberships: List<GroupMembershipEntity>)

    @Query(
        """
        SELECT DISTINCT group_id FROM group_memberships
        WHERE account_id = :accountId AND contact_id = :contactId
          AND email_value_id IN (:emailValueIds)
        """,
    )
    suspend fun findGroupIdsForEmailValues(
        accountId: String,
        contactId: String,
        emailValueIds: List<String>,
    ): List<String>
}

internal data class ContactGroupWithMemberships(
    @Embedded val group: ContactGroupEntity,
    @Relation(
        parentColumn = "owner_key",
        entityColumn = "group_owner_key",
    )
    val memberships: List<GroupMembershipEntity>,
)

@Dao
internal interface OutboxDao {
    @Query(
        """
        SELECT * FROM outbox_mutations
        WHERE account_id = :accountId AND aggregate_type = :aggregateType
          AND aggregate_id = :aggregateId
        """,
    )
    suspend fun get(
        accountId: String,
        aggregateType: String,
        aggregateId: String,
    ): OutboxMutationEntity?

    @Upsert
    suspend fun upsert(mutation: OutboxMutationEntity)

    @Query("SELECT COUNT(*) FROM outbox_mutations WHERE account_id = :accountId AND state != 'PARTIAL'")
    fun observePendingCount(accountId: String): Flow<Int>

    @Query("SELECT * FROM outbox_mutations WHERE account_id = :accountId ORDER BY created_at_epoch_millis")
    suspend fun getAll(accountId: String): List<OutboxMutationEntity>

    @Query("""
        SELECT * FROM outbox_mutations
        WHERE account_id = :accountId AND aggregate_type = 'CONTACT' AND operation = 'DELETE'
            AND state = 'ACTION_REQUIRED' AND remote_identity IS NOT NULL
            AND (last_delete_probe_at_epoch_millis IS NULL
                OR last_delete_probe_at_epoch_millis <= :cutoff OR last_delete_probe_at_epoch_millis > :now)
        ORDER BY last_delete_probe_at_epoch_millis, aggregate_id LIMIT :limit
    """)
    suspend fun dueBlockedDeleteProbes(accountId: String, cutoff: Long, now: Long, limit: Int): List<OutboxMutationEntity>

    @Query("""
        SELECT EXISTS(
            SELECT 1 FROM outbox_mutations AS intent
            JOIN contacts AS contact ON contact.account_id = intent.account_id
                AND contact.id = intent.aggregate_id
            WHERE intent.account_id = :accountId AND intent.aggregate_type = 'CONTACT'
                AND contact.pending_mutation_revision = intent.revision
        )
    """)
    suspend fun hasPendingContactWrite(accountId: String): Boolean

    @Query(
        """
        SELECT * FROM outbox_mutations
        WHERE account_id = :accountId AND (state = 'ACTION_REQUIRED' OR blocked_reason IS NOT NULL)
        ORDER BY created_at_epoch_millis, aggregate_type, aggregate_id
        """,
    )
    suspend fun getActionRequired(accountId: String): List<OutboxMutationEntity>

    @Query("""
        SELECT aggregate_id FROM outbox_mutations
        WHERE account_id = :accountId AND aggregate_type = 'CONTACT'
          AND (state = 'ACTION_REQUIRED' OR blocked_reason IS NOT NULL)
        ORDER BY created_at_epoch_millis, aggregate_id
    """)
    fun observeBlockedContactIds(accountId: String): Flow<List<String>>

    @Query("""
        SELECT o.aggregate_type, o.aggregate_id,
            CASE WHEN o.aggregate_type = 'CONTACT'
                THEN COALESCE(NULLIF(c.display_name, ''), TRIM(c.first_name || ' ' || c.last_name)) ELSE g.name END AS display_name,
            COALESCE(CASE WHEN o.aggregate_type = 'CONTACT' THEN c.is_deleted ELSE g.is_deleted END, 0) AS is_deleted,
            o.blocked_reason, o.error_category
        FROM outbox_mutations o
        LEFT JOIN contacts c ON o.account_id = c.account_id AND o.aggregate_id = c.id
            AND o.aggregate_type = 'CONTACT'
        LEFT JOIN contact_groups g ON o.account_id = g.account_id AND o.aggregate_id = g.id
            AND o.aggregate_type = 'GROUP'
        WHERE o.account_id = :accountId AND (o.state = 'ACTION_REQUIRED' OR o.blocked_reason IS NOT NULL)
        ORDER BY o.created_at_epoch_millis, o.aggregate_type, o.aggregate_id
    """)
    fun observeBlockedItems(accountId: String): Flow<List<BlockedSyncItemRecord>>

    @Query(
        """
        SELECT * FROM outbox_mutations
        WHERE account_id = :accountId AND state = 'PENDING' AND blocked_reason IS NULL
          AND next_attempt_at_epoch_millis <= :nowEpochMillis
          AND NOT (aggregate_type = 'GROUP' AND operation = 'ASSIGNMENTS' AND EXISTS (
              SELECT 1 FROM remote_group_dependency_baselines b
              JOIN contact_groups g ON g.account_id=b.account_id AND g.id=b.group_id
              WHERE b.account_id=outbox_mutations.account_id AND b.group_id=outbox_mutations.aggregate_id
                  AND b.complete=1 AND b.remote_label_id=g.remote_label_id
          ) AND EXISTS (
              SELECT 1 FROM outbox_mutations AS intent
              JOIN contacts AS contact ON contact.account_id = intent.account_id
                  AND contact.id = intent.aggregate_id
              WHERE intent.account_id = :accountId AND intent.aggregate_type = 'CONTACT'
                  AND contact.pending_mutation_revision = intent.revision
                  AND (EXISTS (SELECT 1 FROM group_memberships m
                      WHERE m.account_id=:accountId AND m.group_id=outbox_mutations.aggregate_id AND m.contact_id=contact.id)
                    OR EXISTS (SELECT 1 FROM remote_group_dependency_edges e
                      WHERE e.account_id=:accountId AND e.group_id=outbox_mutations.aggregate_id AND e.contact_id=contact.id))
          ))
        ORDER BY CASE WHEN aggregate_type='CONTACT' THEN 0 WHEN operation='ASSIGNMENTS' THEN 2 ELSE 1 END,
            created_at_epoch_millis, aggregate_type, aggregate_id
        LIMIT :limit
        """,
    )
    suspend fun getEligible(accountId: String, nowEpochMillis: Long, limit: Int): List<OutboxMutationEntity>

    @Query(
        """
        UPDATE outbox_mutations
        SET state = 'IN_FLIGHT', last_attempt_at_epoch_millis = :nowEpochMillis
        WHERE account_id = :accountId AND aggregate_type = :aggregateType
          AND aggregate_id = :aggregateId AND revision = :revision
          AND state = 'PENDING' AND blocked_reason IS NULL
          AND next_attempt_at_epoch_millis <= :nowEpochMillis
        """,
    )
    suspend fun claim(
        accountId: String,
        aggregateType: String,
        aggregateId: String,
        revision: Long,
        nowEpochMillis: Long,
    ): Int

    @Query(
        """
        UPDATE outbox_mutations
        SET state = 'PENDING', attempt_count = :attemptCount,
          next_attempt_at_epoch_millis = :nextAttemptAtEpochMillis,
          error_category = :errorCategory,
          requires_reconciliation = (requires_reconciliation OR :requiresReconciliation)
        WHERE account_id = :accountId AND aggregate_type = :aggregateType
          AND aggregate_id = :aggregateId AND revision = :revision AND state = 'IN_FLIGHT'
        """,
    )
    suspend fun markRetry(
        accountId: String,
        aggregateType: String,
        aggregateId: String,
        revision: Long,
        attemptCount: Int,
        nextAttemptAtEpochMillis: Long,
        errorCategory: String?,
        requiresReconciliation: Boolean,
    ): Int

    @Query(
        """
        UPDATE outbox_mutations
        SET state = 'ACTION_REQUIRED', blocked_reason = :blockedReason,
          error_category = :errorCategory,
          next_attempt_at_epoch_millis = MAX(next_attempt_at_epoch_millis, COALESCE(:nextAttemptAtEpochMillis, next_attempt_at_epoch_millis)),
          requires_reconciliation = (requires_reconciliation OR :requiresReconciliation)
        WHERE account_id = :accountId AND aggregate_type = :aggregateType
          AND aggregate_id = :aggregateId AND revision = :revision AND state = 'IN_FLIGHT'
        """,
    )
    suspend fun markActionRequired(
        accountId: String,
        aggregateType: String,
        aggregateId: String,
        revision: Long,
        blockedReason: String,
        errorCategory: String,
        nextAttemptAtEpochMillis: Long? = null,
        requiresReconciliation: Boolean = false,
    ): Int

    @Query(
        """
        UPDATE outbox_mutations
        SET state = 'ACKNOWLEDGED', remote_identity = :remoteIdentity,
          remote_version = :remoteVersion, error_category = NULL,
          requires_reconciliation = 0
        WHERE account_id = :accountId AND aggregate_type = :aggregateType
          AND aggregate_id = :aggregateId AND revision = :revision AND state = 'IN_FLIGHT'
        """,
    )
    suspend fun acknowledge(
        accountId: String,
        aggregateType: String,
        aggregateId: String,
        revision: Long,
        remoteIdentity: String?,
        remoteVersion: String?,
    ): Int

    @Query(
        """
        DELETE FROM outbox_mutations
        WHERE account_id = :accountId AND aggregate_type = :aggregateType
          AND aggregate_id = :aggregateId AND revision = :revision AND state = 'ACKNOWLEDGED'
        """,
    )
    suspend fun deleteAcknowledged(
        accountId: String,
        aggregateType: String,
        aggregateId: String,
        revision: Long,
    ): Int

    @Query(
        """
        UPDATE outbox_mutations
        SET state = 'PENDING', requires_reconciliation = 1, error_category = 'UNKNOWN',
          next_attempt_at_epoch_millis = :nowEpochMillis
        WHERE account_id = :accountId AND state = 'IN_FLIGHT'
        """,
    )
    suspend fun recoverInterrupted(accountId: String, nowEpochMillis: Long): Int

    @Query(
        """
        UPDATE outbox_mutations
        SET remote_identity = :remoteIdentity, remote_version = :remoteVersion
        WHERE account_id = :accountId AND aggregate_type = :aggregateType
          AND aggregate_id = :aggregateId AND revision = :revision
          AND (state = 'PENDING' OR (state = 'PARTIAL' AND aggregate_type = 'GROUP' AND operation = 'ASSIGNMENTS'))
        """,
    )
    suspend fun updateCheckedRemoteBaseline(
        accountId: String,
        aggregateType: String,
        aggregateId: String,
        revision: Long,
        remoteIdentity: String?,
        remoteVersion: String?,
    ): Int

    /** Metadata readback does not retry or acknowledge a revision-scoped deferred link. */
    @Query("""UPDATE outbox_mutations SET remote_version=:remoteVersion
        WHERE account_id=:accountId AND aggregate_type='GROUP' AND aggregate_id=:groupId
        AND operation='ASSIGNMENTS' AND revision=:revision AND state=:expectedState
        AND state IN ('PENDING','IN_FLIGHT','PARTIAL','ACTION_REQUIRED')
        AND remote_identity=:remoteIdentity AND remote_version IS :expectedRemoteVersion
        AND EXISTS (SELECT 1 FROM remote_group_dependency_baselines b
            WHERE b.account_id=:accountId AND b.group_id=:groupId
            AND b.remote_label_id=:remoteIdentity AND b.deferred_only_revision=:revision)
        AND EXISTS (SELECT 1 FROM contact_groups g WHERE g.account_id=:accountId AND g.id=:groupId
            AND g.revision=:revision AND g.pending_mutation_revision=:revision
            AND g.remote_label_id=:remoteIdentity AND g.is_deleted=0 AND g.conflict_state IS NULL)
        """)
    suspend fun updateDeferredGroupRemoteBaseline(accountId: String, groupId: String, revision: Long,
        expectedState: String, expectedRemoteVersion: String?, remoteIdentity: String, remoteVersion: String): Int

    @Query(
        """
        UPDATE outbox_mutations
        SET state = 'PENDING', blocked_reason = NULL, error_category = NULL,
          next_attempt_at_epoch_millis = 0
        WHERE account_id = :accountId AND aggregate_type = 'CONTACT'
          AND aggregate_id = :contactId AND revision = :revision AND operation = 'DELETE'
          AND state = 'ACTION_REQUIRED' AND error_category = 'CONFLICT'
          AND blocked_reason = 'EDIT_DELETE_RECOVERY_REQUIRED'
        """,
    )
    suspend fun resumeUnchangedDeleteConflict(accountId: String, contactId: String, revision: Long): Int

    @Query(
        """
        UPDATE outbox_mutations
        SET state = 'ACTION_REQUIRED', blocked_reason = :blockedReason,
          error_category = 'CONFLICT'
        WHERE account_id = :accountId AND aggregate_type = :aggregateType
          AND aggregate_id = :aggregateId AND revision = :revision
          AND (state IN ('PENDING', 'IN_FLIGHT') OR (state = 'PARTIAL' AND aggregate_type = 'GROUP' AND operation = 'ASSIGNMENTS'))
        """,
    )
    suspend fun blockConflict(
        accountId: String,
        aggregateType: String,
        aggregateId: String,
        revision: Long,
        blockedReason: String,
    ): Int

    @Query(
        """
        DELETE FROM outbox_mutations
        WHERE account_id = :accountId AND aggregate_type = :aggregateType
          AND aggregate_id = :aggregateId AND revision = :revision
        """,
    )
    suspend fun deleteRevision(
        accountId: String,
        aggregateType: String,
        aggregateId: String,
        revision: Long,
    ): Int

    @Query(
        """
        UPDATE outbox_mutations
        SET state = 'PENDING', next_attempt_at_epoch_millis = :nowEpochMillis,
          error_category = NULL, requires_reconciliation = 0, operation = :operation,
          remote_identity = :remoteIdentity, remote_version = :remoteVersion
        WHERE account_id = :accountId AND aggregate_type = :aggregateType
          AND aggregate_id = :aggregateId AND revision = :revision AND state = 'IN_FLIGHT'
        """,
    )
    suspend fun markProgressPending(
        accountId: String,
        aggregateType: String,
        aggregateId: String,
        revision: Long,
        nowEpochMillis: Long,
        operation: String,
        remoteIdentity: String?,
        remoteVersion: String?,
    ): Int
}

/** One atomic SQL observation, without contact payloads or private names/locators. */
internal data class InitialImportProgressCounts(
    val inventoryEstablished: Boolean,
    val localContactCount: Int,
    val inventoryContactCount: Int?,
    val deferredContactCount: Int,
    val androidPendingContactCount: Int,
    val androidSynchronizedContactCount: Int,
) {
    override fun toString() = "InitialImportProgressCounts(REDACTED)"
}

@Dao
internal interface ContactInventoryCheckpointDao {
    @Query("""
        SELECT
            EXISTS(SELECT 1 FROM contact_inventory_checkpoints WHERE account_id=:accountId) AS inventoryEstablished,
            (SELECT COUNT(*) FROM contacts WHERE account_id=:accountId AND is_deleted=0) AS localContactCount,
            CASE WHEN EXISTS(SELECT 1 FROM contact_inventory_checkpoints WHERE account_id=:accountId)
                THEN (SELECT COUNT(*) FROM contact_inventory_entries WHERE account_id=:accountId)
                ELSE NULL END AS inventoryContactCount,
            (SELECT COUNT(*) FROM remote_hydration_obligations WHERE account_id=:accountId
                AND ignored_baseline_version IS NULL) AS deferredContactCount,
            (SELECT COUNT(*) FROM contacts c LEFT JOIN android_projection_ledger l
                ON l.account_id=c.account_id AND l.canonical_contact_id=c.id
                WHERE c.account_id=:accountId AND (
                    (c.is_deleted=0 AND (l.canonical_contact_id IS NULL OR l.projection_state<>'CLEAN'
                        OR l.pending_projection_fingerprint IS NOT NULL))
                    OR EXISTS(SELECT 1 FROM android_contact_issues issue
                        JOIN android_projection_accounts account ON account.account_id=issue.account_id
                            AND account.provider_epoch=issue.provider_epoch
                        WHERE issue.account_id=c.account_id AND issue.canonical_contact_id=c.id
                            AND issue.origin='PROJECTION'))) AS androidPendingContactCount,
            (SELECT COUNT(*) FROM contacts c JOIN android_projection_ledger l
                ON l.account_id=c.account_id AND l.canonical_contact_id=c.id
                JOIN android_projection_accounts account ON account.account_id=l.account_id
                    AND account.provider_epoch=l.provider_epoch
                WHERE c.account_id=:accountId AND c.is_deleted=0 AND account.provider_repair_pending=0
                    AND l.projection_state='CLEAN' AND l.pending_projection_fingerprint IS NULL
                    AND l.raw_contact_locator IS NOT NULL AND l.canonical_projection_fingerprint IS NOT NULL
                    AND l.android_baseline_fingerprint IS NOT NULL AND l.tombstone_state='NONE'
                    AND NOT EXISTS(SELECT 1 FROM android_contact_issues issue
                        WHERE issue.account_id=c.account_id AND issue.canonical_contact_id=c.id
                            AND issue.provider_epoch=l.provider_epoch)) AS androidSynchronizedContactCount
    """)
    fun observeInitialImportProgress(accountId: String): Flow<InitialImportProgressCounts>

    @Query("SELECT * FROM contact_inventory_checkpoints WHERE account_id = :accountId")
    suspend fun getCheckpoint(accountId: String): ContactInventoryCheckpointEntity?

    @Query("SELECT COUNT(*) FROM contact_inventory_entries WHERE account_id = :accountId")
    suspend fun countEntries(accountId: String): Int

    @Query("SELECT * FROM contact_inventory_entries WHERE account_id = :accountId ORDER BY contact_id")
    suspend fun getEntries(accountId: String): List<ContactInventoryEntryEntity>

    @Query(
        "SELECT * FROM contact_inventory_groups " +
            "WHERE account_id = :accountId ORDER BY contact_id, group_id",
    )
    suspend fun getGroups(accountId: String): List<ContactInventoryGroupEntity>

    @Query(
        "SELECT * FROM contact_inventory_email_memberships " +
            "WHERE account_id = :accountId ORDER BY contact_id, email_id",
    )
    suspend fun getEmailMemberships(accountId: String): List<ContactInventoryEmailMembershipEntity>

    @Query(
        "SELECT * FROM contact_inventory_email_groups " +
            "WHERE account_id = :accountId ORDER BY contact_id, email_id, group_id",
    )
    suspend fun getEmailGroups(accountId: String): List<ContactInventoryEmailGroupEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertInitialCheckpoint(checkpoint: ContactInventoryCheckpointEntity): Long

    @Query(
        "UPDATE contact_inventory_checkpoints SET generation = :nextGeneration, event_cursor = :eventCursor, " +
            "event_strategy_version = :eventStrategyVersion, last_full_scan_at_epoch_millis = :lastFullScanAtEpochMillis " +
            "WHERE account_id = :accountId AND generation = :expectedGeneration",
    )
    suspend fun compareAndSetGeneration(
        accountId: String,
        expectedGeneration: Long,
        nextGeneration: Long,
        eventCursor: String? = null,
        eventStrategyVersion: Int = 0,
        lastFullScanAtEpochMillis: Long? = null,
    ): Int

    @Query("DELETE FROM contact_inventory_entries WHERE account_id = :accountId")
    suspend fun deleteEntries(accountId: String)

    @Query("DELETE FROM contact_inventory_entries WHERE account_id = :accountId AND contact_id IN (:ids)")
    suspend fun deleteChangedEntries(accountId: String, ids: List<String>)

    @Insert
    suspend fun insertEntries(entries: List<ContactInventoryEntryEntity>)

    @Insert
    suspend fun insertGroups(groups: List<ContactInventoryGroupEntity>)

    @Insert
    suspend fun insertEmailMemberships(memberships: List<ContactInventoryEmailMembershipEntity>)

    @Insert
    suspend fun insertEmailGroups(groups: List<ContactInventoryEmailGroupEntity>)
}

@Dao
internal interface SyncAccountStatusDao {
    @Query("SELECT * FROM sync_account_status WHERE account_id = :accountId")
    fun observe(accountId: String): Flow<SyncAccountStatusEntity?>

    @Query("SELECT * FROM sync_account_status WHERE account_id = :accountId")
    suspend fun get(accountId: String): SyncAccountStatusEntity?

    @Upsert
    suspend fun upsert(status: SyncAccountStatusEntity)

    @Query(
        """
        UPDATE sync_account_status
        SET notification_claimed_for_block_epoch_millis = :blockedSinceEpochMillis
        WHERE account_id = :accountId AND state = 'ACTION_REQUIRED'
          AND blocked_since_epoch_millis = :blockedSinceEpochMillis
          AND notification_claimed_for_block_epoch_millis IS NULL
        """,
    )
    suspend fun claimNotification(accountId: String, blockedSinceEpochMillis: Long): Int

    @Query("DELETE FROM sync_account_status WHERE account_id = :accountId")
    suspend fun delete(accountId: String): Int
}

@Dao
internal interface FullRepairProgressDao {
    @Query("SELECT * FROM full_repair_progress WHERE account_id = :accountId")
    fun observe(accountId: String): Flow<FullRepairProgressEntity?>

    @Query("SELECT * FROM full_repair_progress WHERE account_id = :accountId")
    suspend fun get(accountId: String): FullRepairProgressEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(progress: FullRepairProgressEntity): Long

    @Query(
        """
        UPDATE full_repair_progress
        SET revision = revision + 1, phase = :phase, phase_rank = :phaseRank,
          completed_units = :completedUnits, total_units = :totalUnits,
          updated_at_epoch_millis = :updatedAtEpochMillis
        WHERE account_id = :accountId AND revision = :expectedRevision
          AND cancellation_requested = 0
        """,
    )
    suspend fun checkpoint(
        accountId: String,
        expectedRevision: Long,
        phase: String,
        phaseRank: Int,
        completedUnits: Long,
        totalUnits: Long?,
        updatedAtEpochMillis: Long,
    ): Int

    @Query(
        """
        UPDATE full_repair_progress
        SET revision = revision + 1, cancellation_requested = 1,
          updated_at_epoch_millis = :updatedAtEpochMillis
        WHERE account_id = :accountId AND revision = :expectedRevision
          AND cancellation_requested = 0
        """,
    )
    suspend fun requestCancellation(
        accountId: String,
        expectedRevision: Long,
        updatedAtEpochMillis: Long,
    ): Int

    @Query(
        """
        DELETE FROM full_repair_progress
        WHERE account_id = :accountId AND revision = :expectedRevision
          AND cancellation_requested = 1
        """,
    )
    suspend fun clearCancelled(accountId: String, expectedRevision: Long): Int

    @Query(
        """
        DELETE FROM full_repair_progress
        WHERE account_id = :accountId AND revision = :expectedRevision
          AND cancellation_requested = 0 AND phase = 'PUBLISHING'
          AND total_units IS NOT NULL AND completed_units = total_units
        """,
    )
    suspend fun clearPublished(accountId: String, expectedRevision: Long): Int
}

internal class AndroidFavoriteObservation(val contactId: String, val isFavorite: Boolean)

@Dao
internal interface AndroidProjectionLedgerDao {
    @Query("SELECT * FROM android_projection_accounts WHERE account_id = :accountId")
    suspend fun getAccount(accountId: String): AndroidProjectionAccountEntity?

    @Query(
        "SELECT COUNT(*) FROM android_projection_accounts " +
            "WHERE android_account_name = :androidAccountName AND account_id != :accountId",
    )
    suspend fun countOtherAccountsBoundToAndroidName(
        accountId: String,
        androidAccountName: String,
    ): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAccount(account: AndroidProjectionAccountEntity): Long

    @Query(
        "UPDATE android_projection_accounts " +
            "SET revision = revision + 1, android_account_name = :androidAccountName " +
            "WHERE account_id = :accountId AND revision = :expectedRevision " +
            "AND android_account_name IS NULL",
    )
    suspend fun bindAndroidAccountName(
        accountId: String,
        expectedRevision: Long,
        androidAccountName: String,
    ): Int

    @Query(
        "UPDATE android_projection_accounts " +
            "SET revision = revision + 1, provider_epoch = provider_epoch + 1, provider_repair_pending = 1 " +
            "WHERE account_id = :accountId AND revision = :expectedRevision",
    )
    suspend fun advanceProviderEpoch(accountId: String, expectedRevision: Long): Int

    @Query(
        "UPDATE android_projection_accounts SET revision = revision + 1, " +
            "provider_epoch = provider_epoch + 1, provider_repair_pending = 1 " +
            "WHERE account_id = :accountId AND revision = :expectedRevision " +
            "AND provider_repair_pending = 0",
    )
    suspend fun beginProviderRepair(accountId: String, expectedRevision: Long): Int

    @Query(
        "UPDATE android_projection_accounts SET revision = revision + 1, provider_repair_pending = 0 " +
            "WHERE account_id = :accountId AND revision = :expectedRevision " +
            "AND provider_epoch = :expectedProviderEpoch AND provider_repair_pending = 1",
    )
    suspend fun completeProviderRepair(
        accountId: String,
        expectedRevision: Long,
        expectedProviderEpoch: Long,
    ): Int

    @Query(
        "UPDATE android_projection_accounts SET revision = revision + 1 " +
            "WHERE account_id = :accountId AND revision = :expectedRevision " +
            "AND provider_epoch = :expectedProviderEpoch",
    )
    suspend fun compareAndSetAccountRevisionAtProviderEpoch(
        accountId: String,
        expectedRevision: Long,
        expectedProviderEpoch: Long,
    ): Int

    @Query(
        "SELECT * FROM android_projection_ledger " +
            "WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId",
    )
    suspend fun get(accountId: String, canonicalContactId: String): AndroidProjectionLedgerEntity?

    @Query(
        "SELECT * FROM android_projection_ledger " +
            "WHERE account_id = :accountId AND source_identity = :sourceIdentity LIMIT 1",
    )
    suspend fun getBySourceIdentity(accountId: String, sourceIdentity: String): AndroidProjectionLedgerEntity?

    @Query(
        "SELECT * FROM android_projection_ledger " +
            "WHERE account_id = :accountId AND provider_epoch = :providerEpoch " +
            "AND raw_contact_locator = :rawContactLocator LIMIT 1",
    )
    suspend fun getByRawContactLocator(
        accountId: String,
        providerEpoch: Long,
        rawContactLocator: Long,
    ): AndroidProjectionLedgerEntity?

    @Query(
        "SELECT * FROM android_projection_ledger " +
            "WHERE account_id = :accountId ORDER BY canonical_contact_id",
    )
    suspend fun getAll(accountId: String): List<AndroidProjectionLedgerEntity>

    @Query(
        "SELECT c.id FROM contacts c LEFT JOIN android_projection_ledger l " +
            "ON l.account_id=c.account_id AND l.canonical_contact_id=c.id " +
            "WHERE c.account_id=:accountId AND c.is_deleted=0 " +
            "AND (l.canonical_contact_id IS NULL OR l.projection_state<>'CLEAN' " +
            "OR l.pending_projection_fingerprint IS NOT NULL)",
    )
    fun observePendingContactIds(accountId: String): Flow<List<String>>

    @Query(
        "SELECT c.* FROM contacts c LEFT JOIN android_projection_ledger l " +
            "ON l.account_id=c.account_id AND l.canonical_contact_id=c.id " +
            "WHERE c.account_id=:accountId AND c.id>:afterCanonicalContactId " +
            "AND c.is_deleted=0 AND c.remote_contact_id IS NOT NULL AND c.conflict_state IS NULL " +
            "AND l.canonical_contact_id IS NULL ORDER BY c.id LIMIT :limit",
    )
    suspend fun getContactsMissingProjectionLedger(
        accountId: String, afterCanonicalContactId: String, limit: Int,
    ): List<ContactEntity>

    @Query(
        "SELECT * FROM android_projection_ledger " +
            "WHERE account_id = :accountId AND canonical_contact_id > :afterCanonicalContactId " +
            "ORDER BY canonical_contact_id LIMIT :limit",
    )
    suspend fun getProjectionPage(
        accountId: String,
        afterCanonicalContactId: String,
        limit: Int,
    ): List<AndroidProjectionLedgerEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(entry: AndroidProjectionLedgerEntity): Long

    @Query(
        "UPDATE android_projection_ledger SET revision = revision + 1 " +
            "WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId " +
            "AND revision = :expectedRevision",
    )
    suspend fun compareAndSetRevision(
        accountId: String,
        canonicalContactId: String,
        expectedRevision: Long,
    ): Int

    @Update
    suspend fun update(entry: AndroidProjectionLedgerEntity): Int

    @Update
    suspend fun update(entries: List<AndroidProjectionLedgerEntity>): Int

    @Query(
        "SELECT * FROM android_projection_baselines " +
            "WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId",
    )
    suspend fun getBaseline(
        accountId: String,
        canonicalContactId: String,
    ): AndroidProjectionBaselineEntity?

    /** Read only the versioned header and the trailing STARRED byte of a bounded receipt page. */
    @Query(
        """
        SELECT b.canonical_contact_id AS contactId, substr(b.encoded_snapshot, -1) = X'01' AS isFavorite
        FROM android_projection_baselines b JOIN android_projection_ledger l
            ON b.account_id = l.account_id AND b.canonical_contact_id = l.canonical_contact_id
            AND b.fingerprint = l.android_baseline_fingerprint
        WHERE b.account_id = :accountId AND b.canonical_contact_id IN (:contactIds)
          AND substr(b.encoded_snapshot, 1, 8) = :header AND substr(b.encoded_snapshot, -1) IN (X'00', X'01')
        """,
    )
    suspend fun getFavoriteObservations(accountId: String, contactIds: List<String>, header: ByteArray):
        List<AndroidFavoriteObservation>

    @Upsert
    suspend fun upsertBaseline(baseline: AndroidProjectionBaselineEntity)

    @Query(
        "DELETE FROM android_projection_baselines " +
            "WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId",
    )
    suspend fun deleteBaseline(accountId: String, canonicalContactId: String): Int

    @Query("DELETE FROM android_projection_baselines WHERE account_id = :accountId")
    suspend fun deleteBaselines(accountId: String): Int

    @Query(
        "SELECT * FROM android_unified_observation_commit_receipts " +
            "WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId",
    )
    suspend fun getUnifiedObservationCommitReceipt(
        accountId: String,
        canonicalContactId: String,
    ): AndroidUnifiedObservationCommitReceiptEntity?

    @Upsert
    suspend fun upsertUnifiedObservationCommitReceipt(receipt: AndroidUnifiedObservationCommitReceiptEntity)

    @Query("DELETE FROM android_unified_observation_commit_receipts WHERE account_id = :accountId")
    suspend fun deleteUnifiedObservationCommitReceipts(accountId: String): Int
}

@Dao
internal interface AccountRemovalDao {
    @Query("DELETE FROM remote_request_backoffs WHERE account_id=:accountId")
    suspend fun deleteRemoteRequestBackoff(accountId: String)
    @Query("DELETE FROM mutation_retry_requests WHERE account_id=:accountId")
    suspend fun deleteMutationRetryRequests(accountId: String)
    @Query("DELETE FROM contact_email_upload_overlays WHERE account_id=:accountId")
    suspend fun deleteEmailUploadOverlays(accountId: String)
    @Query("DELETE FROM remote_group_dependency_edges WHERE account_id=:accountId")
    suspend fun deleteRemoteGroupDependencyEdges(accountId: String)
    @Query("DELETE FROM remote_group_dependency_baselines WHERE account_id=:accountId")
    suspend fun deleteRemoteGroupDependencyBaselines(accountId: String)
    @Query("DELETE FROM contact_sync_evidence WHERE account_id=:accountId")
    suspend fun deleteContactSyncEvidence(accountId: String)
    @Query("DELETE FROM targeted_recovery_requests WHERE account_id=:accountId")
    suspend fun deleteTargetedRecovery(accountId: String)
    @Query("DELETE FROM remote_hydration_obligations WHERE account_id = :accountId")
    suspend fun deleteHydrationObligations(accountId: String)
    @Query("""SELECT (SELECT COUNT(*) FROM outbox_mutations WHERE account_id = :accountId)
        + (SELECT COUNT(*) FROM duplicate_contact_merges m WHERE m.account_id=:accountId
            AND NOT EXISTS (SELECT 1 FROM outbox_mutations o WHERE o.account_id=m.account_id
                AND o.aggregate_type='CONTACT' AND o.aggregate_id=m.survivor_id))
        + (SELECT COUNT(DISTINCT contact_id) FROM contact_email_upload_overlays f WHERE f.account_id=:accountId
            AND NOT EXISTS (SELECT 1 FROM outbox_mutations o WHERE o.account_id=f.account_id
                AND o.aggregate_type='CONTACT' AND o.aggregate_id=f.contact_id))
        + (SELECT COUNT(*) FROM deletion_recoveries WHERE account_id=:accountId
            AND (has_draft=1 OR state IN ('QUEUED','CLEANUP_PENDING','BLOCKED','STALE'))
            AND state NOT IN ('RECREATED','DISCARDED'))""")
    suspend fun countPending(accountId: String): Int

    @Query("SELECT COUNT(*) FROM deletion_recoveries WHERE account_id=:accountId AND has_draft=1 AND state NOT IN ('RECREATED','DISCARDED')")
    suspend fun countRetainedDrafts(accountId: String): Int

    @Query("DELETE FROM deletion_recoveries WHERE account_id=:accountId")
    suspend fun deleteDeletionRecoveries(accountId: String)

    @Query("DELETE FROM outbox_mutations WHERE account_id = :accountId")
    suspend fun deleteOutbox(accountId: String)

    @Query("DELETE FROM sync_account_status WHERE account_id = :accountId")
    suspend fun deleteSyncStatus(accountId: String)

    @Query("DELETE FROM full_repair_progress WHERE account_id = :accountId")
    suspend fun deleteFullRepair(accountId: String)

    @Query("DELETE FROM contact_inventory_checkpoints WHERE account_id = :accountId")
    suspend fun deleteInventory(accountId: String)

    @Query("DELETE FROM android_projection_accounts WHERE account_id = :accountId")
    suspend fun deleteAndroidProjection(accountId: String)

    @Query("DELETE FROM contact_groups WHERE account_id = :accountId")
    suspend fun deleteGroups(accountId: String)

    @Query("DELETE FROM contacts WHERE account_id = :accountId")
    suspend fun deleteContacts(accountId: String)

    @Transaction
    suspend fun deleteAccount(accountId: String) {
        require(accountId.isNotBlank())
        deleteContactSyncEvidence(accountId)
        deleteRemoteRequestBackoff(accountId)
        deleteMutationRetryRequests(accountId)
        deleteEmailUploadOverlays(accountId)
        deleteRemoteGroupDependencyEdges(accountId)
        deleteRemoteGroupDependencyBaselines(accountId)
        deleteTargetedRecovery(accountId)
        deleteDeletionRecoveries(accountId)
        deleteOutbox(accountId)
        deleteHydrationObligations(accountId)
        deleteSyncStatus(accountId)
        deleteFullRepair(accountId)
        deleteInventory(accountId)
        deleteAndroidProjection(accountId)
        deleteGroups(accountId)
        deleteContacts(accountId)
    }
}

@Dao
internal interface AndroidGroupProjectionDao {
    @Query(
        "SELECT * FROM android_group_projection_ledger " +
            "WHERE account_id = :accountId AND canonical_group_id = :canonicalGroupId",
    )
    suspend fun getGroup(
        accountId: String,
        canonicalGroupId: String,
    ): AndroidGroupProjectionLedgerEntity?

    @Query(
        "SELECT * FROM android_group_projection_ledger " +
            "WHERE account_id = :accountId AND source_identity = :sourceIdentity LIMIT 1",
    )
    suspend fun getGroupBySourceIdentity(
        accountId: String,
        sourceIdentity: String,
    ): AndroidGroupProjectionLedgerEntity?

    @Query(
        "SELECT * FROM android_group_projection_ledger " +
            "WHERE account_id = :accountId AND provider_epoch = :providerEpoch " +
            "AND group_row_locator = :groupRowLocator LIMIT 1",
    )
    suspend fun getGroupByLocator(
        accountId: String,
        providerEpoch: Long,
        groupRowLocator: Long,
    ): AndroidGroupProjectionLedgerEntity?

    @Query(
        "SELECT * FROM android_group_projection_ledger " +
            "WHERE account_id = :accountId ORDER BY canonical_group_id",
    )
    suspend fun getAllGroups(accountId: String): List<AndroidGroupProjectionLedgerEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertGroup(entry: AndroidGroupProjectionLedgerEntity): Long

    @Query(
        "UPDATE android_group_projection_ledger SET revision = revision + 1 " +
            "WHERE account_id = :accountId AND canonical_group_id = :canonicalGroupId " +
            "AND revision = :expectedRevision",
    )
    suspend fun compareAndSetGroupRevision(
        accountId: String,
        canonicalGroupId: String,
        expectedRevision: Long,
    ): Int

    @Update
    suspend fun updateGroup(entry: AndroidGroupProjectionLedgerEntity): Int

    @Update
    suspend fun updateGroups(entries: List<AndroidGroupProjectionLedgerEntity>): Int

    @Query(
        "SELECT * FROM android_group_projection_baselines " +
            "WHERE account_id = :accountId AND canonical_group_id = :canonicalGroupId",
    )
    suspend fun getGroupBaseline(
        accountId: String,
        canonicalGroupId: String,
    ): AndroidGroupProjectionBaselineEntity?

    @Upsert
    suspend fun upsertGroupBaseline(baseline: AndroidGroupProjectionBaselineEntity)

    @Query(
        "DELETE FROM android_group_projection_baselines " +
            "WHERE account_id = :accountId AND canonical_group_id = :canonicalGroupId",
    )
    suspend fun deleteGroupBaseline(accountId: String, canonicalGroupId: String): Int

    @Query("DELETE FROM android_group_projection_baselines WHERE account_id = :accountId")
    suspend fun deleteGroupBaselines(accountId: String): Int

    @Query(
        "SELECT * FROM android_group_membership_projection_ledger " +
            "WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId",
    )
    suspend fun getMembership(
        accountId: String,
        canonicalContactId: String,
    ): AndroidGroupMembershipProjectionLedgerEntity?

    @Query(
        "SELECT * FROM android_group_membership_projection_ledger " +
            "WHERE account_id = :accountId ORDER BY canonical_contact_id",
    )
    suspend fun getAllMemberships(accountId: String): List<AndroidGroupMembershipProjectionLedgerEntity>

    @Query(
        "SELECT * FROM android_group_membership_projection_ledger " +
            "WHERE account_id = :accountId AND canonical_contact_id IN (:contactIds)",
    )
    suspend fun getMembershipsForProjectionPage(
        accountId: String,
        contactIds: List<String>,
    ): List<AndroidGroupMembershipProjectionLedgerEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMembership(entry: AndroidGroupMembershipProjectionLedgerEntity): Long

    @Query(
        "UPDATE android_group_membership_projection_ledger SET revision = revision + 1 " +
            "WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId " +
            "AND revision = :expectedRevision",
    )
    suspend fun compareAndSetMembershipRevision(
        accountId: String,
        canonicalContactId: String,
        expectedRevision: Long,
    ): Int

    @Update
    suspend fun updateMembership(entry: AndroidGroupMembershipProjectionLedgerEntity): Int

    @Query(
        "DELETE FROM android_group_membership_commit_receipts " +
            "WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId",
    )
    suspend fun deleteMembershipCommitReceipt(accountId: String, canonicalContactId: String): Int

    @Update
    suspend fun updateMemberships(entries: List<AndroidGroupMembershipProjectionLedgerEntity>): Int

    @Query(
        "SELECT * FROM android_group_membership_baselines " +
            "WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId",
    )
    suspend fun getMembershipBaseline(
        accountId: String,
        canonicalContactId: String,
    ): AndroidGroupMembershipBaselineEntity?

    @Query(
        "SELECT * FROM android_group_membership_baselines " +
            "WHERE account_id = :accountId AND canonical_contact_id IN (:contactIds)",
    )
    suspend fun getMembershipBaselinesForProjectionPage(
        accountId: String,
        contactIds: List<String>,
    ): List<AndroidGroupMembershipBaselineEntity>

    @Upsert
    suspend fun upsertMembershipBaseline(baseline: AndroidGroupMembershipBaselineEntity)

    @Query(
        "DELETE FROM android_group_membership_baselines " +
            "WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId",
    )
    suspend fun deleteMembershipBaseline(accountId: String, canonicalContactId: String): Int

    @Query("DELETE FROM android_group_membership_baselines WHERE account_id = :accountId")
    suspend fun deleteMembershipBaselines(accountId: String): Int

    @Query(
        "SELECT * FROM android_group_membership_commit_receipts " +
            "WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId",
    )
    suspend fun getMembershipCommitReceipt(
        accountId: String,
        canonicalContactId: String,
    ): AndroidGroupMembershipCommitReceiptEntity?

    @Upsert
    suspend fun upsertMembershipCommitReceipt(receipt: AndroidGroupMembershipCommitReceiptEntity)

    @Query("DELETE FROM android_group_membership_commit_receipts WHERE account_id = :accountId")
    suspend fun deleteMembershipCommitReceipts(accountId: String): Int

    @Query(
        "SELECT * FROM android_group_observation_commit_receipts " +
            "WHERE account_id = :accountId AND canonical_group_id = :canonicalGroupId",
    )
    suspend fun getGroupObservationCommitReceipt(
        accountId: String,
        canonicalGroupId: String,
    ): AndroidGroupObservationCommitReceiptEntity?

    @Upsert
    suspend fun upsertGroupObservationCommitReceipt(receipt: AndroidGroupObservationCommitReceiptEntity)

    @Query("DELETE FROM android_group_observation_commit_receipts WHERE account_id = :accountId")
    suspend fun deleteGroupObservationCommitReceipts(accountId: String): Int

    @Query(
        "SELECT * FROM android_group_provider_write_journal " +
            "WHERE account_id = :accountId AND canonical_group_id = :canonicalGroupId",
    )
    suspend fun getGroupProviderWriteJournal(
        accountId: String,
        canonicalGroupId: String,
    ): AndroidGroupProviderWriteJournalEntity?

    @Upsert
    suspend fun upsertGroupProviderWriteJournal(journal: AndroidGroupProviderWriteJournalEntity)

    @Query(
        "DELETE FROM android_group_provider_write_journal " +
            "WHERE account_id = :accountId AND canonical_group_id = :canonicalGroupId " +
            "AND command_fingerprint = :commandFingerprint AND state = :state",
    )
    suspend fun deleteGroupProviderWriteJournal(
        accountId: String,
        canonicalGroupId: String,
        commandFingerprint: String,
        state: String,
    ): Int

    @Query("DELETE FROM android_group_provider_write_journal WHERE account_id = :accountId")
    suspend fun deleteGroupProviderWriteJournals(accountId: String): Int

    @Query(
        "SELECT * FROM android_photo_provider_write_journal " +
            "WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId",
    )
    suspend fun getPhotoProviderWriteJournal(
        accountId: String,
        canonicalContactId: String,
    ): AndroidPhotoProviderWriteJournalEntity?

    @Upsert
    suspend fun upsertPhotoProviderWriteJournal(journal: AndroidPhotoProviderWriteJournalEntity)

    @Query(
        "SELECT * FROM android_photo_projection_receipts " +
            "WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId",
    )
    suspend fun getPhotoProjectionReceipt(
        accountId: String,
        canonicalContactId: String,
    ): AndroidPhotoProjectionReceiptEntity?

    @Upsert
    suspend fun upsertPhotoProjectionReceipt(receipt: AndroidPhotoProjectionReceiptEntity)

    @Query(
        "DELETE FROM android_photo_projection_receipts " +
            "WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId",
    )
    suspend fun deletePhotoProjectionReceipt(accountId: String, canonicalContactId: String): Int

    @Query(
        "DELETE FROM android_photo_provider_write_journal " +
            "WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId " +
            "AND content_sha256 = :contentSha256 AND state = 'COMMITTED'",
    )
    suspend fun deleteCommittedPhotoProviderWriteJournal(
        accountId: String,
        canonicalContactId: String,
        contentSha256: String,
    ): Int
}

@Dao
internal interface AndroidProviderIdentityDao {
    @Query(
        "SELECT * FROM android_projection_ledger " +
            "WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId " +
            "AND provider_epoch = :providerEpoch AND raw_contact_locator = :rawContactLocator",
    )
    fun getLedgerScope(
        accountId: String,
        canonicalContactId: String,
        providerEpoch: Long,
        rawContactLocator: Long,
    ): AndroidProjectionLedgerEntity?

    @Query(
        "SELECT * FROM android_provider_identity_owners " +
            "WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId " +
            "AND canonical_value_id = :canonicalValueId",
    )
    fun getOwner(
        accountId: String,
        canonicalContactId: String,
        canonicalValueId: String,
    ): AndroidProviderIdentityOwnerEntity?

    @Query(
        "SELECT * FROM android_provider_row_bindings " +
            "WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId " +
            "AND provider_epoch = :providerEpoch AND canonical_value_id = :canonicalValueId LIMIT 1",
    )
    fun getBindingByCanonicalValueId(
        accountId: String,
        canonicalContactId: String,
        providerEpoch: Long,
        canonicalValueId: String,
    ): AndroidProviderRowBindingEntity?

    @Query(
        "SELECT * FROM android_provider_row_bindings " +
            "WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId " +
            "AND provider_epoch = :providerEpoch AND raw_contact_locator = :rawContactLocator " +
            "AND binding_primary_id = :bindingPrimaryId ORDER BY role",
    )
    fun getBindingGroup(
        accountId: String,
        canonicalContactId: String,
        providerEpoch: Long,
        rawContactLocator: Long,
        bindingPrimaryId: String,
    ): List<AndroidProviderRowBindingEntity>

    @Query(
        "SELECT * FROM android_provider_row_bindings " +
            "WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId " +
            "AND provider_epoch = :providerEpoch AND raw_contact_locator = :rawContactLocator " +
            "AND data_row_locator = :dataRowLocator AND state = 'ATTACHED' ORDER BY role",
    )
    fun getAttachedBindingGroup(
        accountId: String,
        canonicalContactId: String,
        providerEpoch: Long,
        rawContactLocator: Long,
        dataRowLocator: Long,
    ): List<AndroidProviderRowBindingEntity>

    @Query("""
        SELECT EXISTS(SELECT 1 FROM android_provider_row_bindings
            WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId
                AND provider_epoch = :providerEpoch AND raw_contact_locator = :rawContactLocator
                AND data_row_locator IN (:dataRowLocators) AND state = 'ATTACHED')
    """)
    fun hasAttachedBindingsAtLocators(
        accountId: String, canonicalContactId: String, providerEpoch: Long,
        rawContactLocator: Long, dataRowLocators: List<Long>,
    ): Boolean

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertOwners(owners: List<AndroidProviderIdentityOwnerEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertBindings(bindings: List<AndroidProviderRowBindingEntity>)

    @Query(
        "UPDATE android_provider_row_bindings SET data_row_locator = :dataRowLocator, state = 'ATTACHED' " +
            "WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId " +
            "AND provider_epoch = :providerEpoch AND raw_contact_locator = :rawContactLocator " +
            "AND binding_primary_id = :bindingPrimaryId AND state = 'PENDING' AND data_row_locator IS NULL",
    )
    fun attachPendingBindingGroup(
        accountId: String,
        canonicalContactId: String,
        providerEpoch: Long,
        rawContactLocator: Long,
        bindingPrimaryId: String,
        dataRowLocator: Long,
    ): Int

    @Query(
        "UPDATE android_provider_row_bindings SET data_row_locator = :newLocator " +
            "WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId " +
            "AND provider_epoch = :providerEpoch AND raw_contact_locator = :rawContactLocator " +
            "AND canonical_value_id = :canonicalValueId AND binding_primary_id = :canonicalValueId " +
            "AND role = 'PRIMARY' AND kind = 'PHOTO' AND state = 'ATTACHED' AND data_row_locator = :oldLocator",
    )
    fun relocateCommittedPhotoBinding(
        accountId: String, canonicalContactId: String, providerEpoch: Long, rawContactLocator: Long,
        canonicalValueId: String, oldLocator: Long, newLocator: Long,
    ): Int

    @Query(
        "UPDATE android_provider_row_bindings SET data_row_locator = :newLocator " +
            "WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId " +
            "AND provider_epoch = :providerEpoch AND raw_contact_locator = :rawContactLocator " +
            "AND binding_primary_id = :bindingPrimaryId AND kind = :kind AND kind != 'PHOTO' " +
            "AND role IN ('PRIMARY', 'PHONETIC_NAME', 'TITLE', 'ROLE') " +
            "AND state = 'ATTACHED' AND data_row_locator = :oldLocator",
    )
    fun relocateProjectionBindingGroup(
        accountId: String, canonicalContactId: String, providerEpoch: Long, rawContactLocator: Long,
        bindingPrimaryId: String, kind: String, oldLocator: Long, newLocator: Long,
    ): Int

    @Query("""
        DELETE FROM android_provider_row_bindings
        WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId
            AND provider_epoch = :providerEpoch AND raw_contact_locator = :rawContactLocator
            AND binding_primary_id = :bindingPrimaryId AND canonical_value_id = :canonicalValueId
            AND role = :role AND role != 'PRIMARY' AND kind = :kind
            AND android_account_name = :androidAccountName AND state = 'ATTACHED'
            AND data_row_locator = :dataRowLocator
    """)
    fun deleteAttachedCompanion(
        accountId: String, canonicalContactId: String, providerEpoch: Long, rawContactLocator: Long,
        bindingPrimaryId: String, canonicalValueId: String, role: String, kind: String,
        androidAccountName: String, dataRowLocator: Long,
    ): Int

    @Query(
        "SELECT * FROM android_provider_row_bindings " +
            "WHERE account_id = :accountId AND canonical_contact_id = :canonicalContactId " +
            "ORDER BY provider_epoch, raw_contact_locator, binding_primary_id, role",
    )
    fun getAllForContact(accountId: String, canonicalContactId: String): List<AndroidProviderRowBindingEntity>
}
