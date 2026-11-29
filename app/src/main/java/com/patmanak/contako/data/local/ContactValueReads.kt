package com.patmanak.contako.data.local

import androidx.room.ColumnInfo
import androidx.room.Embedded
import androidx.room.Query

internal class StoredValueKey(
    @ColumnInfo(name = "account_id") val accountId: String,
    @ColumnInfo(name = "contact_id") val contactId: String,
    @ColumnInfo(name = "owner_key") val ownerKey: String,
    val id: String,
)

// NULL defers an oversized column; the presence bits distinguish an actual SQL NULL.
internal const val CONTACT_VALUE_COLUMNS = "SELECT v.account_id, v.contact_id, v.owner_key, v.id, v.kind, " +
    "v.position, v.is_primary, " +
    "CASE WHEN length(CAST(v.value AS BLOB)) <= $PAYLOAD_CHUNK_BYTES THEN v.value END AS value, " +
    "CASE WHEN length(CAST(v.label AS BLOB)) <= $PAYLOAD_CHUNK_BYTES THEN v.label END AS label, " +
    "CASE WHEN length(CAST(v.components_encoding AS BLOB)) <= $PAYLOAD_CHUNK_BYTES THEN v.components_encoding END AS components, " +
    "CASE WHEN length(CAST(v.metadata_encoding AS BLOB)) <= $PAYLOAD_CHUNK_BYTES THEN v.metadata_encoding END AS metadata, " +
    "CASE WHEN length(CAST(v.binary_reference AS BLOB)) <= $PAYLOAD_CHUNK_BYTES THEN v.binary_reference END AS binary, " +
    "CASE WHEN length(CAST(v.preservation_key AS BLOB)) <= $PAYLOAD_CHUNK_BYTES THEN v.preservation_key END AS preservation, " +
    "v.label IS NOT NULL AS hasLabel, v.binary_reference IS NOT NULL AS hasBinary, v.preservation_key IS NOT NULL AS hasPreservation "

internal class StoredContactValue(
    @Embedded val key: StoredValueKey,
    val kind: String,
    val position: Int,
    @ColumnInfo(name = "is_primary") val isPrimary: Boolean,
    val value: String?, val label: String?, val components: String?, val metadata: String?,
    val binary: String?, val preservation: String?,
    val hasLabel: Boolean, val hasBinary: Boolean, val hasPreservation: Boolean,
) {
    suspend fun materialize(reader: ContactValueReader): ContactValueEntity = ContactValueEntity(
        accountId = key.accountId, contactId = key.contactId, ownerKey = key.ownerKey, id = key.id,
        kind = kind, position = position, isPrimary = isPrimary,
        value = value ?: reader.readLargeText(key, "value"),
        label = if (hasLabel) label ?: reader.readLargeText(key, "label") else null,
        componentsEncoding = components ?: reader.readLargeText(key, "components_encoding"),
        metadataEncoding = metadata ?: reader.readLargeText(key, "metadata_encoding"),
        binaryReference = if (hasBinary) binary ?: reader.readLargeText(key, "binary_reference") else null,
        preservationKey = if (hasPreservation) preservation ?: reader.readLargeText(key, "preservation_key") else null,
    )
}

private const val FIELD_BYTES = "CAST(CASE :field WHEN 'value' THEN value WHEN 'label' THEN label " +
    "WHEN 'components_encoding' THEN components_encoding WHEN 'metadata_encoding' THEN metadata_encoding " +
    "WHEN 'binary_reference' THEN binary_reference WHEN 'preservation_key' THEN preservation_key END AS BLOB)"
private const val EXACT_VALUE = " FROM contact_values WHERE account_id=:accountId AND contact_id=:contactId " +
    "AND owner_key=:ownerKey AND id=:valueId"

internal class StoredTextPrefix(val size: Int, val prefix: ByteArray)

internal interface ContactValueReader {
    @Query(CONTACT_VALUE_COLUMNS + "FROM contact_values AS v INDEXED BY index_contact_values_owner_key " +
        "WHERE v.account_id=:accountId AND v.owner_key IN (:ownerKeys) ORDER BY v.owner_key, v.rowid")
    suspend fun valueRowsForOwners(accountId: String, ownerKeys: List<String>): List<StoredContactValue>

    @Query("SELECT length($FIELD_BYTES) AS size, substr($FIELD_BYTES, 1, $PAYLOAD_CHUNK_BYTES) AS prefix" + EXACT_VALUE)
    suspend fun valuePrefix(accountId: String, contactId: String, ownerKey: String, valueId: String, field: String): StoredTextPrefix

    @Query("SELECT substr($FIELD_BYTES, :start, :count)" + EXACT_VALUE)
    suspend fun valueSlice(accountId: String, contactId: String, ownerKey: String, valueId: String, field: String,
        start: Int, count: Int): ByteArray
}

/** Called inside the same transaction that selected the size-bounded value row. */
internal suspend fun ContactValueReader.readLargeText(key: StoredValueKey, field: String): String {
    val prefix = valuePrefix(key.accountId, key.contactId, key.ownerKey, key.id, field)
    return readPayloadText(prefix.size, prefix.prefix) { start, count ->
        valueSlice(key.accountId, key.contactId, key.ownerKey, key.id, field, start, count)
    }
}

internal suspend fun ContactValueReader.valuesByOwner(accountId: String, contacts: List<ContactEntity>): Map<String, List<ContactValueEntity>> {
    val headers = contacts.associateBy(ContactEntity::ownerKey)
    val values = mutableMapOf<String, MutableList<ContactValueEntity>>()
    for (batch in contacts.chunked(ContactContentChangesDao.DIRECTORY_OWNER_BATCH_SIZE)) {
        for (row in valueRowsForOwners(accountId, batch.map(ContactEntity::ownerKey))) {
            val key = row.key
            val header = headers[key.ownerKey] ?: continue
            // The database FK covers only owner_key. Check the account and contact before reading any deferred text.
            if (header.accountId == accountId && key.accountId == accountId && key.contactId == header.id) {
                values.getOrPut(key.ownerKey) { mutableListOf() }.add(row.materialize(this))
            }
        }
    }
    return values
}
