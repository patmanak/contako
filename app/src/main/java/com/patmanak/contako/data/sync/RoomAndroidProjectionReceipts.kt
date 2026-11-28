package com.patmanak.contako.data.sync

import androidx.room.withTransaction
import com.patmanak.contako.data.android.AndroidAdoptionState
import com.patmanak.contako.data.android.AndroidProjectionWriteState
import com.patmanak.contako.data.android.mapping.AndroidContactSnapshotBinaryCodec
import com.patmanak.contako.data.android.mapping.AndroidGroupMembershipSnapshotBinaryCodec
import com.patmanak.contako.data.android.mapping.AndroidGroupProjectionPolicy
import com.patmanak.contako.data.android.mapping.CanonicalAndroidContactMapper
import com.patmanak.contako.data.gateway.AccountScope
import com.patmanak.contako.data.local.AndroidProjectionLedgerEntity
import com.patmanak.contako.data.local.ContakoDatabase
import com.patmanak.contako.data.local.toDomain
import com.patmanak.contako.domain.model.GroupMembership

internal const val MAX_ANDROID_RECEIPT_PAGE_SIZE = 100

internal suspend fun observedAndroidFavorites(database: ContakoDatabase, account: AccountScope, contactIds: List<String>): Map<String, Boolean> {
    require(contactIds.size <= MAX_ANDROID_RECEIPT_PAGE_SIZE)
    if (contactIds.isEmpty()) return emptyMap()
    return database.androidProjectionLedgerDao().getFavoriteObservations(
        account.value, contactIds, AndroidContactSnapshotBinaryCodec.favoriteFormatHeader,
    ).associate { it.contactId to it.isFavorite }
}

/** Complete local receipt proof shared by projection and durable recovery settlement. */
internal suspend fun currentAndroidProjectionReceiptIds(
    database: ContakoDatabase,
    account: AccountScope,
    providerEpoch: Long,
    page: List<AndroidProjectionLedgerEntity>,
    canonicalMapper: CanonicalAndroidContactMapper = CanonicalAndroidContactMapper(),
    favoriteObservations: Map<String, Boolean>? = null,
): Set<String> = database.withTransaction {
    require(page.size <= MAX_ANDROID_RECEIPT_PAGE_SIZE)
    if (page.isEmpty()) return@withTransaction emptySet()
    val ids = page.map { it.canonicalContactId }
    val favorites = favoriteObservations ?: observedAndroidFavorites(database, account, ids)
    val contacts = database.contactDao().getForProjectionPage(account.value, ids).associateBy { it.contact.id }
    val memberships = database.androidGroupProjectionDao()
        .getMembershipsForProjectionPage(account.value, ids).associateBy { it.canonicalContactId }
    val baselines = database.androidGroupProjectionDao()
        .getMembershipBaselinesForProjectionPage(account.value, ids).associateBy { it.canonicalContactId }
    val groupDao = database.contactGroupDao()
    val groupCount = groupDao.countForProjection(account.value)
    val activeGroupsByEmail = if (groupCount in 1..AndroidGroupProjectionPolicy.MAX_GROUPS) {
        groupDao.getActiveMembershipsForContacts(account.value, ids).groupBy(
            { GroupMembership(it.contactId, it.emailValueId) }, { it.groupId })
    } else emptyMap()
    val policy = AndroidGroupProjectionPolicy()
    page.mapNotNull { ledger ->
        val canonical = contacts[ledger.canonicalContactId]?.toDomain() ?: return@mapNotNull null
        if (hasCompletedAndroidContactDeletion(contacts.getValue(ledger.canonicalContactId).contact,
                ledger, providerEpoch)) return@mapNotNull ledger.canonicalContactId
        if (ledger.projectionState != AndroidProjectionWriteState.CLEAN.name ||
            ledger.adoptionState != AndroidAdoptionState.ADOPTED.name ||
            ledger.pendingProjectionFingerprint != null || ledger.rawContactLocator == null ||
            ledger.tombstoneState != "NONE"
        ) return@mapNotNull null
        if (groupCount > AndroidGroupProjectionPolicy.MAX_GROUPS ||
            canonical.isDeleted || canonical.remoteContactId != ledger.sourceIdentity ||
            favorites[canonical.id] != canonical.isFavorite) return@mapNotNull null
        try {
            if (canonicalMapper.fingerprint(canonicalMapper.project(canonical)).sha256Hex !=
                ledger.canonicalProjectionFingerprint) return@mapNotNull null
            val membership = memberships[ledger.canonicalContactId] ?: return@mapNotNull null
            if (membership.projectionState != AndroidProjectionWriteState.CLEAN.name ||
                membership.pendingProjectionFingerprint != null || membership.providerEpoch != providerEpoch ||
                membership.rawContactLocator != ledger.rawContactLocator) return@mapNotNull null
            val baseline = baselines[ledger.canonicalContactId] ?: return@mapNotNull null
            if (AndroidGroupMembershipSnapshotBinaryCodec.integrityFingerprint(baseline.encodedSnapshot)
                    .sha256Hex != baseline.fingerprint) return@mapNotNull null
            val observed = AndroidGroupMembershipSnapshotBinaryCodec.decode(baseline.encodedSnapshot)
            observed.requireCurrentCanonicalContext(canonical)
            val desired = policy.projectMemberships(canonical) { emailId ->
                activeGroupsByEmail[GroupMembership(canonical.id, emailId)].orEmpty().toSortedSet()
            }
            if (observed.semanticFingerprint().sha256Hex != membership.androidBaselineFingerprint ||
                observed.canonicalGroupIds.toSet() != desired.canonicalGroupIds ||
                observed.membershipAvailability != desired.availability) return@mapNotNull null
            ledger.canonicalContactId
        } catch (_: IllegalArgumentException) {
            null // The guarded executor supplies the bounded failure reason; never claim CLEAN.
        }
    }.toSet()
}
