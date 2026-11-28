package com.patmanak.contako.data.local

import com.patmanak.contako.domain.model.*
import org.junit.Assert.*
import org.junit.Test

class ContactConflictSnapshotCodecTest {
    @Test fun fullSnapshotPreservesUnicodeUnknownFieldsAndLargePhotos() {
        val contact = CanonicalContact("synthetic", "contact", "Éloïse", "范", "Alias", values = listOf(
            ContactValue("photo", ContactValueKind.PHOTO, "data:image/jpeg;base64," + "A".repeat(3 * 1024 * 1024), order = 0),
            ContactValue("note", ContactValueKind.NOTE, "Été\n東京", "custom", 1, true,
                mapOf("a" to "b"), mapOf("private" to "retained"), "binary", "property:1")),
            revision = 15, updatedAtEpochMillis = 10, remoteContactId = "remote", remoteVCardUid = "uid",
            remoteVersion = "v1", preservationEnvelope = PreservationEnvelope(mapOf("X-CUSTOM" to "è"), "baseline"),
            actionRequiredReasons = setOf("MISSING_NAME"), pendingMutationRevision = 15, conflictState = "conflict",
            isDeleted = true, isFavorite = true)
        assertEquals(contact, ContactConflictSnapshotCodec.decode(ContactConflictSnapshotCodec.encode(contact)))
    }

    @Test fun malformedVersionAndTruncationFailClosed() {
        val bytes = ContactConflictSnapshotCodec.encode(CanonicalContact("fixture", "contact"))
        assertTrue(runCatching { ContactConflictSnapshotCodec.decode(bytes.copyOf(bytes.size - 1)) }.isFailure)
        bytes[3] = 3
        assertTrue(runCatching { ContactConflictSnapshotCodec.decode(bytes) }.isFailure)
    }

    @Test fun previousSnapshotRecoversOnlyTheUnknownFavoriteFromItsSignedPrivateCard() {
        val valid = ContactValue("valid", ContactValueKind.UNKNOWN_VCARD_PROPERTY, "1", "X-CONTAKO-FAVORITE",
            order = 0, preservationKey = "proton-card-3-1#line=2#value=0")
        val unrelated = valid.copy(id = "public", order = 1, preservationKey = "proton-card-2-0#line=2#value=1")
        val grouped = valid.copy(id = "grouped", order = 2, preservationKey = "proton-card-3-1#line=3#value=2")
        val raw = "BEGIN:VCARD\r\nVERSION:4.0\r\nX-CONTAKO-FAVORITE:1\r\nitem.X-CONTAKO-FAVORITE:1\r\nEND:VCARD"
        val reordered = raw.replace("X-CONTAKO-FAVORITE:1\r\nitem.X-CONTAKO-FAVORITE:1",
            "item.X-CONTAKO-FAVORITE:1\r\nX-CONTAKO-FAVORITE:1")
        val contact = CanonicalContact("owner", "record", values = listOf(valid, unrelated, grouped),
            preservationEnvelope = PreservationEnvelope(mapOf("proton-card-2-0" to raw,
                "proton-card-3-1" to reordered, "pending-value-source/proton-card-3-1" to raw)))
        assertEquals(contact.copy(values = listOf(unrelated, grouped), isFavorite = true),
            ContactConflictSnapshotCodec.decode(previousFormat(contact)))
        val withoutPrivateField = contact.copy(values = listOf(unrelated))
        assertEquals(withoutPrivateField, ContactConflictSnapshotCodec.decode(previousFormat(withoutPrivateField)))
        // An explicit unstar saved by the updated app supersedes its earlier envelope.
        assertEquals(contact, ContactConflictSnapshotCodec.decode(ContactConflictSnapshotCodec.encode(contact)))
        assertFalse(sameContactContent(contact, contact.copy(isFavorite = true)))
    }

    private fun previousFormat(contact: CanonicalContact): ByteArray {
        // V2 appends one boolean after the unchanged V1 fields.
        val bytes = ContactConflictSnapshotCodec.encode(contact)
        return bytes.copyOf(bytes.size - 1).apply { this[3] = 1 }
    }
}
