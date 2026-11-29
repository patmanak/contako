package com.patmanak.contako.data.local

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/** One logical intent. Only the survivor is edited until both peers and their memberships are verified. */
@Entity(tableName = "duplicate_contact_merges", primaryKeys = ["account_id", "survivor_id"],
    foreignKeys = [ForeignKey(entity = ContactEntity::class, parentColumns = ["account_id", "id"],
        childColumns = ["account_id", "survivor_id"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["account_id", "other_id"], unique = true)])
internal data class DuplicateContactMergeEntity(
    @ColumnInfo(name = "account_id") val accountId: String,
    @ColumnInfo(name = "survivor_id") val survivorId: String,
    @ColumnInfo(name = "other_id") val otherId: String,
    @ColumnInfo(name = "survivor_revision") val survivorRevision: Long,
    @ColumnInfo(name = "other_revision") val otherRevision: Long,
    @ColumnInfo(name = "other_remote_id") val otherRemoteId: String?,
    @ColumnInfo(name = "other_remote_version") val otherRemoteVersion: String?,
    @ColumnInfo(name = "survivor_card_digest") val survivorCardDigest: String,
    @ColumnInfo(name = "other_card_digest") val otherCardDigest: String,
    @ColumnInfo(name = "survivor_groups_digest") val survivorGroupsDigest: String,
    @ColumnInfo(name = "other_groups_digest") val otherGroupsDigest: String,
    val state: String,
    @ColumnInfo(name = "verify_attempts", defaultValue = "0") val verifyAttempts: Int = 0,
    @ColumnInfo(name = "next_probe_at", defaultValue = "0") val nextProbeAt: Long = 0,
) { override fun toString() = "DuplicateContactMergeEntity(REDACTED)" }

internal data class DuplicateMergeGroupRow(
    val contactId: String, val valueId: String, val groupId: String, val groupName: String,
    val labelId: String?, val pendingRevision: Long?, val groupConflictState: String?,
) { override fun toString() = "DuplicateMergeGroupRow(REDACTED)" }

@Dao
internal interface DuplicateContactMergeDao {
    @Query("SELECT * FROM duplicate_contact_merges WHERE account_id=:accountId ORDER BY survivor_id")
    fun observe(accountId: String): Flow<List<DuplicateContactMergeEntity>>
    @Query("SELECT * FROM duplicate_contact_merges WHERE account_id=:accountId AND state='VERIFYING' AND next_probe_at<=:now ORDER BY next_probe_at,survivor_id LIMIT 4")
    suspend fun verifying(accountId: String, now: Long): List<DuplicateContactMergeEntity>
    @Query("SELECT COUNT(*) FROM duplicate_contact_merges WHERE account_id=:account AND state=:state")
    suspend fun count(account: String, state: String): Int
    @Query("UPDATE duplicate_contact_merges SET verify_attempts=:attempts,next_probe_at=:next WHERE account_id=:account AND survivor_id=:id AND state='VERIFYING'")
    suspend fun defer(account: String, id: String, attempts: Int, next: Long)
    @Query("""SELECT m.contact_id AS contactId, m.email_value_id AS valueId, m.group_id AS groupId, g.name AS groupName,
        g.remote_label_id AS labelId, g.pending_mutation_revision AS pendingRevision, g.conflict_state AS groupConflictState
        FROM group_memberships m JOIN contact_groups g ON m.account_id=g.account_id AND m.group_id=g.id
        WHERE m.account_id=:account AND m.contact_id IN (:ids) AND g.is_deleted=0""")
    suspend fun edges(account: String, ids: List<String>): List<DuplicateMergeGroupRow>
    @Query("SELECT * FROM duplicate_contact_merges WHERE account_id=:account AND other_id=:other AND state='RETIRING'")
    suspend fun retiring(account: String, other: String): DuplicateContactMergeEntity?
    @Query("SELECT * FROM duplicate_contact_merges WHERE account_id=:account AND other_id=:other AND state='VERIFYING' AND other_revision=:revision")
    suspend fun verifyingSource(account: String, other: String, revision: Long): DuplicateContactMergeEntity?
    @Query("""UPDATE duplicate_contact_merges SET other_revision=:adopted WHERE account_id=:account
        AND other_id=:other AND state='VERIFYING' AND other_revision=:previous""")
    suspend fun advanceVerifiedSourceRevision(account: String, other: String, previous: Long, adopted: Long): Int
    @Query("SELECT * FROM duplicate_contact_merges WHERE account_id=:account AND state='RETIRING'")
    suspend fun awaitingAbsence(account: String): List<DuplicateContactMergeEntity>
    @Query("SELECT * FROM duplicate_contact_merges WHERE account_id=:accountId AND survivor_id=:survivor")
    suspend fun get(accountId: String, survivor: String): DuplicateContactMergeEntity?
    @Query("SELECT EXISTS(SELECT 1 FROM duplicate_contact_merges WHERE account_id=:accountId AND " +
        "(survivor_id IN (:ids) OR other_id IN (:ids)))")
    suspend fun overlaps(accountId: String, ids: List<String>): Boolean
    @Insert suspend fun insert(intent: DuplicateContactMergeEntity)
    @Query("UPDATE duplicate_contact_merges SET state='REVIEW_REQUIRED' WHERE account_id=:account AND survivor_id=:id")
    suspend fun requireReview(account: String, id: String)
    @Query("UPDATE duplicate_contact_merges SET state='RETIRING' WHERE account_id=:account AND survivor_id=:id")
    suspend fun markRetiring(account: String, id: String)
    @Query("DELETE FROM duplicate_contact_merges WHERE account_id=:account AND survivor_id=:id")
    suspend fun remove(account: String, id: String): Int
}
