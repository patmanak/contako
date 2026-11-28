package com.patmanak.contako.data.transfer

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.BitMatrix
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.model.ContactValue
import com.patmanak.contako.domain.model.ContactValueKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactShareQrTest {
    private val contact = CanonicalContact("owner", "contact", displayName = "Private name", values = listOf(
        ContactValue("first", ContactValueKind.EMAIL, "one@example.invalid", order = 0),
        ContactValue("second", ContactValueKind.EMAIL, "two@example.invalid", order = 1),
        ContactValue("number", ContactValueKind.PHONE, "+1-555-0100", order = 0),
        ContactValue("note", ContactValueKind.NOTE, "Grüße 東京", order = 0),
    ))

    @Test fun perOccurrenceSelectionProducesTheSameCompleteUtf8CardInQrAndFile() {
        val candidates = ContactFileVCard.selectableValues(contact)
        assertEquals(setOf("first", "second", "number"), defaultShareValueIds(candidates))
        val file = ContactFileVCard.encode(contact, setOf("second", "note"), includeName = false)
        val matrix = requireNotNull(ContactShareQr.encode(file))
        assertEquals(file, decoded(matrix))
        assertTrue(file.contains("FN:Contact\r\n"))
        assertTrue(file.contains("two@example.invalid"))
        assertTrue(file.contains("Grüße 東京"))
        assertFalse(file.contains("Private name"))
        assertFalse(file.contains("one@example.invalid"))
        assertFalse(file.contains("555-0100"))
    }

    @Test fun actualQrCapacityDependsOnEncodingAndNeverTruncatesTheFile() {
        fun card(note: String) = ContactFileVCard.encode(contact.copy(values = listOf(
            ContactValue("note", ContactValueKind.NOTE, note, order = 0),
        )), setOf("note"), includeName = false)
        val ascii = card("a".repeat(1700))
        val unicode = card("漢".repeat(1700))
        assertNotNull(ContactShareQr.encode(ascii))
        assertNull(ContactShareQr.encode(unicode))
        assertEquals(1700, unicode.count { it == '漢' })
        assertTrue(unicode.endsWith("END:VCARD\r\n"))
    }

    @Test fun mediaAndUrisAreOptInAndOnlyTheChosenReferenceOrInlineImageIsIncluded() {
        val image = "data:image/png;base64,iVBORw0KGgo="
        val remoteImage = "https://media.example.invalid/contact.png"
        val site = "https://example.invalid/private"
        val fields = listOf(
            ContactValue("email", ContactValueKind.EMAIL, "share@example.invalid", order = 0),
            ContactValue("photo", ContactValueKind.PHOTO, image, order = 0),
            ContactValue("logo", ContactValueKind.LOGO, remoteImage, order = 0),
            ContactValue("url", ContactValueKind.URL, site, order = 0),
        )
        val enriched = contact.copy(firstName = "Private", lastName = "Surname", values = fields,
            remoteContactId = "privateProtonId", remoteVCardUid = "privateUid", isFavorite = true)
        fun selected(ids: Set<String>): String {
            val card = ContactFileVCard.encode(enriched, ids, includeName = false)
            assertFalse(card.contains("privateProtonId"))
            assertFalse(card.contains("privateUid"))
            assertFalse(card.contains("Private name"))
            assertFalse(card.contains("Surname"))
            assertFalse(card.contains("X-CONTAKO-"))
            val scanned = decoded(requireNotNull(ContactShareQr.encode(card)))
            assertEquals(card, scanned)
            return scanned.replace("\r\n ", "")
        }
        val defaults = defaultShareValueIds(ContactFileVCard.selectableValues(enriched))
        assertEquals(setOf("email"), defaults)
        val minimal = selected(defaults)
        assertFalse(minimal.contains(image))
        assertFalse(minimal.contains(remoteImage))
        assertFalse(minimal.contains(site))
        assertTrue(minimal.contains("share@example.invalid"))
        val chosenImage = selected(setOf("photo"))
        assertTrue(chosenImage.contains(image))
        assertFalse(chosenImage.contains(remoteImage))
        assertFalse(chosenImage.contains(site))
        assertFalse(chosenImage.contains("share@example.invalid"))
        val links = selected(setOf("logo", "url"))
        assertTrue(links.contains(remoteImage))
        assertTrue(links.contains(site))
        assertFalse(links.contains(image))
    }

    @Test fun sharingAnImportedEmailCannotCopyTheOriginalEnvelopeOrPrivateParameters() {
        val fixture = listOf("BEGIN:VCARD", "VERSION:4.0", "UID:private-source-id", "FN:Private fixture",
            "EMAIL;X-PM-PRIVATE=hidden:share@example.invalid", "NOTE:Confidential note",
            "PHOTO;VALUE=uri:https://media.example.invalid/private.png", "X-CUSTOM:Confidential extension",
            "X-PM-PRIVATE:hidden-wire-field", "END:VCARD").joinToString("\r\n")
        val imported = ContactFileVCard.read(fixture.byteInputStream(), "owner", { "local" }).single()
        val email = imported.values.single { it.kind == ContactValueKind.EMAIL }
        val fields = ContactFileVCard.selectableValues(imported)
        assertTrue(fields.any { it.kind == ContactValueKind.PHOTO })
        val custom = fields.single { it.label.equals("X-CUSTOM", ignoreCase = true) }
        val card = ContactFileVCard.encode(imported, setOf(email.id), includeName = false)
        assertEquals(card, decoded(requireNotNull(ContactShareQr.encode(card))))
        assertTrue(card.contains("share@example.invalid"))
        for (unselected in listOf("private-source-id", "Private fixture", "Confidential", "private.png", "X-PM-", "hidden")) {
            assertFalse(card.contains(unselected))
        }
        val onlyCustom = ContactFileVCard.encode(imported, setOf(custom.id), includeName = false)
        assertTrue(onlyCustom.contains("X-CUSTOM:Confidential extension"))
        assertFalse(onlyCustom.contains("Confidential note"))
        assertFalse(onlyCustom.contains("share@example.invalid"))
    }

    private fun decoded(matrix: BitMatrix): String {
        val scale = 3
        val side = matrix.width * scale
        val pixels = IntArray(side * side) { index ->
            if (matrix[index % side / scale, index / side / scale]) 0xff000000.toInt() else 0xffffffff.toInt()
        }
        val source = RGBLuminanceSource(side, side, pixels)
        return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)), mapOf(DecodeHintType.PURE_BARCODE to true)).text
    }
}
