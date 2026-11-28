package com.patmanak.contako.data.local

import androidx.sqlite.db.SupportSQLiteDatabase
import com.patmanak.contako.data.proton.protonFavoritePreservationKeys
import com.patmanak.contako.domain.model.ContactValue
import com.patmanak.contako.domain.model.ContactValueKind
import com.patmanak.contako.domain.model.PreservationEnvelope

/** Older imports kept the private favorite as an unknown property with its source line. */
internal fun ContactValue.wasPreservedFavorite(references: Set<String>): Boolean =
    kind == ContactValueKind.UNKNOWN_VCARD_PROPERTY && label == "X-CONTAKO-FAVORITE" && value == "1" &&
        preservationKey?.substringBefore("#value=") in references

internal fun legacyFavoriteReferences(envelope: PreservationEnvelope?): Set<String> = try {
    protonFavoritePreservationKeys(envelope)
} catch (_: IllegalArgumentException) {
    // Keep the old opaque value if its private source card cannot be interpreted.
    emptySet()
}

internal fun migratePreservedContactFavorites(db: SupportSQLiteDatabase) {
    val candidates = """
        SELECT c.account_id, c.id FROM contacts c WHERE EXISTS (
          SELECT 1 FROM contact_values v WHERE v.account_id = c.account_id AND v.contact_id = c.id
          AND v.kind = 'UNKNOWN_VCARD_PROPERTY' AND v.label = 'X-CONTAKO-FAVORITE' AND v.value = '1'
          AND v.preservation_key LIKE 'proton-card-3-%'
        )
    """.trimIndent()
    val consume = """
        DELETE FROM contact_values WHERE account_id = ? AND contact_id = ?
        AND kind = 'UNKNOWN_VCARD_PROPERTY' AND label = 'X-CONTAKO-FAVORITE' AND value = '1'
        AND substr(preservation_key, 1, instr(preservation_key || '#value=', '#value=') - 1) = ?
    """.trimIndent()
    db.compileStatement(consume).use { delete ->
        db.query(candidates).use { contacts ->
            while (contacts.moveToNext()) {
                val account = contacts.getString(0)
                val id = contacts.getString(1)
                val references = legacyFavoriteReferences(readLegacyEnvelope(db, ownerKey(account, id)))
                delete.bindString(1, account)
                delete.bindString(2, id)
                var consumed = 0
                for (line in references) {
                    delete.bindString(3, line)
                    consumed += delete.executeUpdateDelete()
                }
                if (consumed > 0) {
                    db.execSQL("UPDATE contacts SET is_favorite = 1 WHERE account_id = ? AND id = ?", arrayOf(account, id))
                }
            }
        }
    }
}

private fun readLegacyEnvelope(db: SupportSQLiteDatabase, ownerKey: String): PreservationEnvelope? {
    // A photo can put a complete encoded envelope over Android's cursor window. Read the
    // existing ASCII map in slices only for contacts with a candidate private property.
    val chunkSize = 128 * 1024
    val encoded = buildString {
        do {
            val chunk = db.query(
                "SELECT substr(raw_properties_encoding, ?, ?) FROM contact_payloads WHERE owner_key = ?",
                arrayOf(length + 1, chunkSize, ownerKey),
            ).use { if (it.moveToFirst()) it.getString(0) else return null }
            append(chunk)
        } while (chunk.length == chunkSize)
    }
    return try {
        PreservationEnvelope(StringMapCodec.decode(encoded))
    } catch (_: IllegalArgumentException) {
        // An undecodable legacy envelope supplies no evidence to reinterpret its unknown field.
        null
    }
}
