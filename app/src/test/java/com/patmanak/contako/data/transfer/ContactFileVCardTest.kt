package com.patmanak.contako.data.transfer

import com.patmanak.contako.data.proton.ProtonContactVCardCodec
import com.patmanak.contako.domain.model.ContactValueKind
import com.patmanak.contako.domain.transfer.previewImport
import org.junit.Assert.*
import org.junit.Test

class ContactFileVCardTest {
    private fun card(vararg lines: String, version: String = "4.0") =
        (listOf("BEGIN:VCARD", "VERSION:$version") + lines + "END:VCARD").joinToString("\r\n", postfix = "\r\n")
    private fun parse(text: String) = ContactFileVCard.read(text.byteInputStream(), "file-test")

    @Test fun fileRoundTripPreservesOccurrencesAndUnicodeWithoutReusingProtonIdentity() {
        val note = "Straße 🌍 ".repeat(30)
        val text = card("FN:Zoë Weiß", "N:Weiß;Zoë;;;", "UID:private-uid",
            "i1.EMAIL;TYPE=work;X-PM-PRIVATE=hidden:foo@example.invalid",
            "i2.EMAIL;TYPE=home:foo@example.invalid", "NOTE:$note", "X-SYNTHETIC;LANGUAGE=de:größe",
            "X-PM-ENCRYPT:private-setting", "X-CONTAKO-FAVORITE:1", "date1.X-ABDATE:2025-05-05",
            "date1.X-ABLabel:Graduation", "X-PHONETIC-FIRST-NAME:Zo", "X-PHONETIC-LAST-NAME:Weiss")
        val source = parse(text).single()
        val wire = ContactFileVCard.encode(source)
        assertTrue(wire.split("\r\n").all { it.toByteArray().size <= 75 })
        for (forbidden in listOf("private-uid", "X-PM-", "private-setting", source.id)) assertFalse(wire.contains(forbidden))
        val reopened = parse(wire).single()
        assertNotEquals(source.id, reopened.id)
        assertNull(reopened.remoteContactId)
        assertNull(reopened.remoteVCardUid)
        assertEquals("Zoë Weiß", reopened.displayName)
        assertEquals("Weiß", reopened.lastName)
        assertEquals(2, reopened.valuesOf(ContactValueKind.EMAIL).size)
        assertEquals(note, reopened.valuesOf(ContactValueKind.NOTE).single().value)
        assertEquals("größe", reopened.valuesOf(ContactValueKind.UNKNOWN_VCARD_PROPERTY).single().value)
        assertEquals("Graduation", reopened.valuesOf(ContactValueKind.CUSTOM_DATE).single().label)
        assertEquals("Weiss", reopened.valuesOf(ContactValueKind.PHONETIC_NAME).single().components["family"])
        assertTrue(reopened.isFavorite)
        val submit = ProtonContactVCardCodec().encode(reopened)
        assertTrue(submit.encryptedPrivate.contains("X-SYNTHETIC"))
        assertFalse(submit.signed.contains("private-uid"))
    }

    @Test fun multipleLegacyCardsArePreviewedAndDuplicatesStartUnchecked() {
        val one = card("FN:Example", "N:Example;;;;", "TEL;TYPE=CELL:+49 100 20000", version = "3.0")
        val two = card("FN:Different", "TEL:+49-100-20000")
        val three = card("FN:Another", "EMAIL:one@example.invalid")
        val contacts = parse("\uFEFF" + one + two + three)
        assertEquals(listOf(false, true, false), previewImport(contacts, emptyList()).map { it.possibleDuplicate })
        assertTrue(previewImport(contacts, contacts).all { it.possibleDuplicate })
    }

    @Test fun incompleteSecondCardAndInvalidEncodingFailTheWholePreview() {
        val valid = card("FN:Test")
        assertThrows(Exception::class.java) { parse(valid + "BEGIN:VCARD\r\nVERSION:4.0\r\n") }
        assertThrows(Exception::class.java) { ContactFileVCard.read(
            ("BEGIN:VCARD\nVERSION:4.0\nFN:".toByteArray() + byteArrayOf(0xff.toByte()) + "\nEND:VCARD".toByteArray()).inputStream(), "file-test") }
    }
}
