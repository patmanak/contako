package com.patmanak.contako.data.sync

import androidx.room.withTransaction
import com.patmanak.contako.data.android.AndroidAdoptionState
import com.patmanak.contako.data.android.AndroidProjectionWriteState
import com.patmanak.contako.data.android.AndroidTombstoneState
import com.patmanak.contako.data.android.RoomAndroidProjectionLedger
import com.patmanak.contako.data.android.mapping.AndroidContactSnapshotBinaryCodec
import com.patmanak.contako.data.android.mapping.CanonicalAndroidContactMapper
import com.patmanak.contako.data.android.provider.AndroidOwnedRawContact
import com.patmanak.contako.data.local.AndroidCanonicalMutationResult
import com.patmanak.contako.data.local.AndroidProjectionBaselineEntity
import com.patmanak.contako.data.local.AndroidProjectionLedgerEntity
import com.patmanak.contako.data.local.ContakoDatabase
import com.patmanak.contako.data.local.RoomAndroidCanonicalMutationStore
import com.patmanak.contako.data.local.legacyFavoriteReferences
import com.patmanak.contako.data.local.ownerKey
import com.patmanak.contako.data.local.toDomain
import com.patmanak.contako.domain.model.CanonicalContact

internal class AndroidFavoriteAdoption(val contact: CanonicalContact, val ledger: AndroidProjectionLedgerEntity)

internal suspend fun ContakoDatabase.hasPendingSignedFavoriteRemoval(contact: CanonicalContact): Boolean {
    if (contact.isFavorite || contact.pendingMutationRevision == null) return false
    val envelope = contactPayloadDao().get(ownerKey(contact.accountId, contact.id))?.toDomain()
    return legacyFavoriteReferences(envelope).isNotEmpty()
}

/** A v1 receipt recorded no STARRED value. Preserve an existing owned star before the first v2 write. */
internal suspend fun adoptLegacyAndroidFavorite(
    database: ContakoDatabase,
    context: AndroidInteroperabilityContext,
    ledger: AndroidProjectionLedgerEntity,
    contact: CanonicalContact,
    raw: AndroidOwnedRawContact,
    reread: () -> AndroidOwnedRawContact?,
): AndroidFavoriteAdoption? {
    val unchanged = AndroidFavoriteAdoption(contact, ledger)
    if (!raw.isFavorite || contact.isFavorite || ledger.androidBaselineFingerprint == null) return unchanged
    val id = contact.id
    val accountId = context.account.value
    val dao = database.androidProjectionLedgerDao()
    if (id in observedAndroidFavorites(database, context.account, listOf(id))) return unchanged
    if (contact.accountId != accountId || ledger.accountId != accountId || ledger.canonicalContactId != id ||
        ledger.adoptionState != AndroidAdoptionState.ADOPTED.name || ledger.tombstoneState != AndroidTombstoneState.NONE.name ||
        raw.dirty || raw.deleted || raw.rawContactId != ledger.rawContactLocator || raw.canonicalContactIdClaim != id ||
        raw.sourceIdentity == null || raw.sourceIdentity != ledger.sourceIdentity || raw.sourceIdentity != contact.remoteContactId ||
        ledger.providerEpoch != context.providerEpoch || raw != reread()) return null
    return database.withTransaction {
        val account = dao.getAccount(accountId) ?: return@withTransaction null
        val stored = database.contactDao().getEntity(accountId, id)
        if (account.androidAccountName != context.androidAccountName || account.providerEpoch != context.providerEpoch ||
            account.revision != context.accountRevision || dao.get(accountId, id) != ledger ||
            stored == null || stored.isDeleted || stored.conflictState != null || stored.isFavorite ||
            stored.remoteContactId != raw.sourceIdentity || stored.revision != contact.revision) return@withTransaction null
        val baseline = RoomAndroidProjectionLedger(database).loadBaseline(context.account, id)
            ?: return@withTransaction null
        if (baseline.hasFavoriteObservation) return@withTransaction null
        // A pending removal of a previously signed favorite is an explicit newer local choice.
        val adopted = if (database.hasPendingSignedFavoriteRemoval(contact)) contact else {
            val result = RoomAndroidCanonicalMutationStore(database, context.account)
                .applyContactDelta(contact.revision, contact.copy(isFavorite = true))
            (result as? AndroidCanonicalMutationResult.Applied)?.contact ?: return@withTransaction null
        }
        // Only the raw STARRED observation is new. Keep the old rows, pending projection and
        // all membership receipts. A subsequent user removal must not re-adopt this old star.
        val observed = baseline.copy(isFavorite = true, hasFavoriteObservation = true)
        val fingerprint = CanonicalAndroidContactMapper().fingerprint(observed).sha256Hex
        val next = ledger.copy(
            revision = Math.incrementExact(ledger.revision),
            androidBaselineFingerprint = fingerprint,
            // Updating one observed field cannot certify the old whole-contact projection.
            projectionState = if (ledger.projectionState == AndroidProjectionWriteState.CLEAN.name)
                AndroidProjectionWriteState.REPAIR_REQUIRED.name else ledger.projectionState,
        )
        check(dao.compareAndSetRevision(accountId, id, ledger.revision) == 1 && dao.update(next) == 1)
        dao.upsertBaseline(AndroidProjectionBaselineEntity(accountId, id, fingerprint, AndroidContactSnapshotBinaryCodec.encode(observed)))
        AndroidFavoriteAdoption(adopted, next)
    }
}
