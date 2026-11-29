package com.patmanak.contako.data.sync

import com.patmanak.contako.data.proton.ProtonContactVCardCodec
import com.patmanak.contako.data.transfer.ContactFileVCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactMergeProofTest {
    private fun contact(vararg fields: String) = ContactFileVCard.read(
        (listOf("BEGIN:VCARD", "VERSION:4.0", "FN:Example") + fields + "END:VCARD")
            .joinToString("\r\n", postfix = "\r\n").byteInputStream(), "test-account",
    ) { "test-contact" }.single()

    private fun digest(vararg fields: String) = requireNotNull(mergeCardDigest(contact(*fields)))

    @Test fun implicitAndExplicitTextOnTelephoneHaveOneProofWhileWritesKeepTheDeclaration() {
        val implicit = digest("TEL;TYPE=work:+123")
        for (declaration in listOf("VALUE=text", "value=\"TEXT\"")) {
            val line = "TEL;TYPE=work;$declaration:+123"
            assertEquals(implicit, digest(line))
            val uploaded = ProtonContactVCardCodec().encode(contact(line)).encryptedPrivate
            assertTrue(uploaded.contains(declaration, ignoreCase = true))
        }
    }

    @Test fun telephoneNumberLabelUriTypeAndUnknownParameterStillChangeTheProof() {
        val original = digest("TEL;TYPE=work;X-EXAMPLE=red:+123")
        assertNotEquals(original, digest("TEL;TYPE=work;X-EXAMPLE=red:+456"))
        assertNotEquals(original, digest("TEL;TYPE=home;X-EXAMPLE=red:+123"))
        assertNotEquals(original, digest("TEL;TYPE=work;X-EXAMPLE=blue:+123"))
        assertNotEquals(digest("TEL:tel:+123"), digest("TEL;VALUE=uri:tel:+123"))
        assertNotEquals(digest("TEL:+123", "X-EXAMPLE;VALUE=text:unchanged"),
            digest("TEL:+123", "X-EXAMPLE:unchanged"))
    }
}
