package com.patmanak.contako.data.local

import com.patmanak.contako.data.proton.*
import com.patmanak.contako.data.sync.mergeCardDigest
import com.patmanak.contako.domain.duplicates.duplicateCandidates
import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.model.ContactValue
import com.patmanak.contako.domain.model.ContactValueKind
import com.patmanak.contako.domain.model.PreservationEnvelope
import com.patmanak.contako.domain.repository.ContactGroupAssignment
import me.proton.core.contact.domain.entity.Contact
import me.proton.core.contact.domain.entity.ContactCardType
import me.proton.core.contact.domain.entity.ContactId
import me.proton.core.domain.entity.UserId
import org.junit.Assert.*
import org.junit.Test

class DuplicateContactPlanTest {
    private val codec = ProtonContactVCardCodec()
    private fun card(vararg lines: String) = (listOf("BEGIN:VCARD", "VERSION:4.0") + lines + "END:VCARD").joinToString("\r\n")
    private fun remote(id: String) = Contact(userId = UserId("fixture-user"), id = ContactId(id),
        name = "Fixture", contactEmails = emptyList())

    @Test fun largeSharedKeysGiveOneBucketPerAccountAndExcludeTombstones() {
        val contacts = (1..10_000).map { CanonicalContact("a", it.toString(), firstName = "Shared", displayName = "Shared") }
        val second = contacts.take(2).map { it.copy(accountId = "b") }
        val result = duplicateCandidates(contacts + second + contacts.first().copy(id = "deleted", isDeleted = true))
        assertEquals(listOf(10_000, 2), result.map { it.contacts.size })
        assertTrue(result.all { bucket -> bucket.contacts.map { it.accountId }.distinct().size == 1 })
    }

    @Test fun repeatedPositionalReadsUnfoldEachPinnedCardOnceAndKeepOccurrenceOrder() {
        val keys = listOf("proton-card-3-0", "proton-card-2-1")
        val count = 1_000
        fun line(cardIndex: Int, occurrence: Int) = "X-FIXTURE-$cardIndex:occurrence-$occurrence"
        val raw = buildMap {
            for ((index, key) in keys.withIndex()) {
                put(key, card("X-FIXTURE:reordered"))
                put("pending-value-source/$key", card(*(0 until count).map { line(index, it) }.toTypedArray()))
            }
        }
        var unfolds = 0
        val source = ContactValueSourceLines(PreservationEnvelope(raw)) {
            unfolds++
            unfoldBoundedVCard(it).lines
        }
        for (occurrence in count - 1 downTo 0) {
            for ((index, key) in keys.withIndex()) {
                val ref = "$key#line=${occurrence + 2}#value=0"
                val value = ContactValue("opaque@$ref", ContactValueKind.UNKNOWN_VCARD_PROPERTY, "fixture",
                    order = occurrence, preservationKey = ref)
                assertEquals(key to line(index, occurrence), source.read(value))
            }
        }
        assertEquals(2, unfolds)
    }

    @Test fun duplicateEmailOccurrencesRetainDistinctGroupsAndOpaqueParametersKeepTheirPrivacyPartition() {
        val a = codec.decode("scope", remote("a"), listOf(
            ProtonPlainContactCard(ContactCardType.Signed, card("FN:Fixture", "UID:a", "ITEM1.EMAIL:alias@example.test",
                "X-PUBLIC;X-OPTION=kept:first")),
            ProtonPlainContactCard(ContactCardType.EncryptedAndSigned, card("NOTE:First"))))
        val b = codec.decode("scope", remote("b"), listOf(
            ProtonPlainContactCard(ContactCardType.Signed, card("FN:Fixture", "UID:b", "ITEM1.EMAIL:alias@example.test",
                "ITEM2.EMAIL;TYPE=work:alias@example.test")),
            ProtonPlainContactCard(ContactCardType.EncryptedAndSigned, card("X-CONTAKO-FAVORITE:1",
                "X-PRIVATE;X-OPTION=kept:second", "TEL;X-OPAQUE=value:12345"))))
        val aEmail = a.valuesOf(ContactValueKind.EMAIL).single()
        val bEmails = b.valuesOf(ContactValueKind.EMAIL)
        val opened = requireNotNull(buildDuplicateMergePreview(a, b, setOf(ContactGroupAssignment("g1", aEmail.id)),
            setOf(ContactGroupAssignment("g2", bEmails[0].id), ContactGroupAssignment("g1", bEmails[1].id)),
            mapOf("g1" to "First", "g2" to "Second")))
        assertEquals(3, opened.merged.valuesOf(ContactValueKind.EMAIL).size)
        assertEquals(listOf("g1", "g2", "g1"), opened.merged.valuesOf(ContactValueKind.EMAIL).map { email ->
            opened.assignments.single { it.emailValueId == email.id }.groupId })
        assertTrue(opened.merged.isFavorite)
        val encoded = codec.encode(opened.merged)
        assertTrue(encoded.signed.contains("X-PUBLIC;X-OPTION=kept:first"))
        assertTrue(encoded.encryptedPrivate.contains("X-PRIVATE;X-OPTION=kept:second"))
        assertTrue(encoded.encryptedPrivate.contains("X-OPAQUE=value"))
        assertFalse(encoded.signed.contains("X-PRIVATE"))
        assertFalse(encoded.signed.contains("UID:b"))
        val replay = codec.decode("scope", remote("a"), listOf(
            ProtonPlainContactCard(ContactCardType.Signed, encoded.signed),
            ProtonPlainContactCard(ContactCardType.EncryptedAndSigned, encoded.encryptedPrivate),
            ProtonPlainContactCard(ContactCardType.ClearText, encoded.clear)))
        assertNotNull(mergeCardDigest(opened.merged))
        assertEquals(mergeCardDigest(opened.merged), mergeCardDigest(replay))
    }
}
