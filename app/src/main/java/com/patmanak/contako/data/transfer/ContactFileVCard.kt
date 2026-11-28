package com.patmanak.contako.data.transfer

import com.patmanak.contako.data.proton.ProtonContactVCardCodec
import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.model.ContactValue
import com.patmanak.contako.domain.model.ContactValueKind
import ezvcard.Ezvcard
import ezvcard.VCardVersion
import java.io.FilterInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.util.Locale
import java.util.UUID

internal object ContactFileVCard {
    private const val MAX_FILE_BYTES = 32 * 1024 * 1024
    private const val MAX_CARD_CHARS = 10 * 1024 * 1024
    private const val MAX_CARDS = 5000
    private val codec = ProtonContactVCardCodec()

    fun selectableValues(contact: CanonicalContact): List<ContactValue> = contact.values.filter { value ->
        val label = value.label.orEmpty().uppercase(Locale.ROOT)
        value.kind != ContactValueKind.STRUCTURED_NAME && (value.kind != ContactValueKind.UNKNOWN_VCARD_PROPERTY ||
            value.preservationKey != null && !label.startsWith("X-PM-") && !label.startsWith("X-PROTON") &&
                !label.startsWith("X-CONTAKO-") && label !in setOf("UID", "REV", "SOURCE", "CLIENTPIDMAP", "PRODID"))
    }

    fun encode(contact: CanonicalContact, selectedValueIds: Set<String>? = null, includeName: Boolean = true): String {
        val wire = codec.exportFileCard(contact, selectedValueIds, includeName)
        return buildString(wire.length + 2) {
            for (line in wire.lineSequence()) {
                var width = 0
                var index = 0
                while (index < line.length) {
                    val cp = line.codePointAt(index)
                    val bytes = when { cp < 0x80 -> 1; cp < 0x800 -> 2; cp < 0x10000 -> 3; else -> 4 }
                    if (width + bytes > 75) {
                        append("\r\n ")
                        width = 1
                    }
                    appendCodePoint(cp)
                    width += bytes
                    index += Character.charCount(cp)
                }
                append("\r\n")
            }
        }
    }

    /** Parse the complete document before exposing any savable draft to the editor. */
    fun read(input: InputStream, accountId: String, newId: () -> String = { UUID.randomUUID().toString() }): List<CanonicalContact> {
        val bounded = object : FilterInputStream(input) {
            var count = 0L
            override fun read(): Int = super.read().also { if (it >= 0) add(1) }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                super.read(buffer, offset, length).also { if (it > 0) add(it) }
            private fun add(bytes: Int) { count += bytes; require(count <= MAX_FILE_BYTES) }
        }
        return InputStreamReader(bounded, Charsets.UTF_8.newDecoder()).buffered().use { reader ->
            val contacts = mutableListOf<CanonicalContact>()
            var record: StringBuilder? = null
            var first = true
            reader.forEachLine { raw ->
                val line = if (first) raw.removePrefix("\uFEFF") else raw
                first = false
                val current = record
                when {
                    line.equals("BEGIN:VCARD", true) -> {
                        require(current == null && contacts.size < MAX_CARDS)
                        record = StringBuilder("BEGIN:VCARD\r\n")
                    }
                    current == null -> require(line.isBlank())
                    line.equals("END:VCARD", true) -> {
                        val card = current.append("END:VCARD").toString()
                        val version = card.lineSequence().single { it.startsWith("VERSION:", true) }.substringAfter(':')
                        val normalized = when (version) {
                            "4.0" -> card
                            "2.1", "3.0" -> {
                                val parsed = requireNotNull(Ezvcard.parse(card).first())
                                Ezvcard.write(parsed).version(VCardVersion.V4_0).prodId(false).versionStrict(false).go()
                            }
                            else -> throw IllegalArgumentException("VCARD_VERSION")
                        }
                        contacts += codec.importFileCard(accountId, newId(), normalized)
                        record = null
                    }
                    else -> {
                        require(current.length.toLong() + line.length + 2 <= MAX_CARD_CHARS)
                        current.append(line).append("\r\n")
                    }
                }
            }
            require(record == null && contacts.isNotEmpty())
            contacts
        }
    }
}
