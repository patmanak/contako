package com.patmanak.contako.data.local

internal const val PAYLOAD_CHUNK_BYTES = 128 * 1024
private const val RAW_BYTES = "CAST(raw_properties_encoding AS BLOB)"
private const val BASELINE_BYTES = "CAST(remote_baseline AS BLOB)"

internal const val CONTACT_PAYLOAD_PREFIXES = "SELECT length($RAW_BYTES) AS rawSize, " +
    "coalesce(substr($RAW_BYTES, 1, $PAYLOAD_CHUNK_BYTES), X'') AS rawPrefix, " +
    "length($BASELINE_BYTES) AS baselineSize, " +
    "coalesce(substr($BASELINE_BYTES, 1, $PAYLOAD_CHUNK_BYTES), X'') AS baselinePrefix " +
    "FROM contact_payloads WHERE owner_key = :ownerKey"
internal const val RAW_PROPERTIES_SLICE = "SELECT substr($RAW_BYTES, :start, :count) " +
    "FROM contact_payloads WHERE owner_key = :ownerKey"
internal const val REMOTE_BASELINE_SLICE = "SELECT substr($BASELINE_BYTES, :start, :count) " +
    "FROM contact_payloads WHERE owner_key = :ownerKey"

internal class ContactPayloadPrefixes(
    val rawSize: Int,
    val rawPrefix: ByteArray,
    val baselineSize: Int?,
    val baselinePrefix: ByteArray,
)

/** Reads one TEXT column in the caller's transaction. Decode only after reassembling the UTF-8 bytes. */
internal inline fun readPayloadText(size: Int, prefix: ByteArray, read: (Int, Int) -> ByteArray): String {
    check(prefix.size == minOf(size, PAYLOAD_CHUNK_BYTES))
    if (prefix.size == size) return prefix.toString(Charsets.UTF_8)
    val bytes = ByteArray(size)
    prefix.copyInto(bytes)
    var offset = prefix.size
    while (offset < size) {
        val count = minOf(size - offset, PAYLOAD_CHUNK_BYTES)
        val part = read(offset + 1, count)
        check(part.size == count)
        part.copyInto(bytes, offset)
        offset += count
    }
    return bytes.toString(Charsets.UTF_8)
}
