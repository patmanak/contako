package com.patmanak.contako.domain.transfer

import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.model.ContactValueKind
import java.util.Locale

private val nameWhitespace = Regex("\\s+")
private val phoneSeparators = Regex("[\\s().\\-]")

internal fun contactNameMatchKey(name: String): String? = name.trim().replace(nameWhitespace, " ")
    .lowercase(Locale.ROOT).takeIf(String::isNotEmpty)?.let { "name:$it" }

internal fun contactValueMatchKey(kind: String?, value: String?): String? {
    val text = value?.trim()?.takeIf(String::isNotEmpty) ?: return null
    return when (kind) {
        "EMAIL" -> "email:" + text.lowercase(Locale.ROOT)
        "PHONE" -> text.removePrefix("tel:").replace(phoneSeparators, "")
            .takeIf { it.count(Char::isDigit) >= 5 }?.let { "tel:$it" }
        else -> null
    }
}

internal fun contactMatchKeys(contact: CanonicalContact): Set<String> = buildSet {
    contactNameMatchKey(contact.displayName)?.let(::add)
    contactNameMatchKey(contact.fullName)?.let(::add)
    for (value in contact.values) {
        if (value.kind == ContactValueKind.EMAIL || value.kind == ContactValueKind.PHONE) {
            contactValueMatchKey(value.kind.name, value.value)?.let(::add)
        }
    }
}

data class ContactImportItem(val contact: CanonicalContact, val possibleDuplicate: Boolean) {
    override fun toString() = "ContactImportItem(REDACTED)"
}

data class ContactImportResult(val imported: Int, val skipped: Int)

internal fun previewImport(contacts: List<CanonicalContact>, existing: Collection<CanonicalContact>): List<ContactImportItem> {
    val seen = existing.flatMapTo(hashSetOf(), ::contactMatchKeys)
    return contacts.map { contact ->
        val keys = contactMatchKeys(contact)
        val duplicate = keys.any(seen::contains)
        seen.addAll(keys)
        ContactImportItem(contact, duplicate)
    }
}
