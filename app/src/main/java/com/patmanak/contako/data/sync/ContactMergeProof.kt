package com.patmanak.contako.data.sync

import com.patmanak.contako.data.proton.PROTON_EMAIL_ID_KEY
import com.patmanak.contako.data.proton.PROTON_GROUP_IDS_KEY
import com.patmanak.contako.data.proton.ProtonContactVCardCodec
import com.patmanak.contako.data.proton.ProtonPlainContactCard
import com.patmanak.contako.data.proton.comparableContactCards
import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.model.ContactValue
import com.patmanak.contako.domain.model.ContactValueKind
import me.proton.core.contact.domain.entity.ContactCardType
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale

/** Deterministic encoding includes opaque properties and UID. Category edges are checked independently. */
internal fun mergeCardDigest(contact: CanonicalContact): String? = try {
    val ordered = contact.copy(values = contact.values.sortedWith(compareBy({ it.kind.ordinal }, { it.order })))
    val card = ProtonContactVCardCodec(omitDefaultTelephoneTextType = true).encode(ordered)
    val comparable = comparableContactCards(listOf(
        ProtonPlainContactCard(ContactCardType.EncryptedAndSigned, card.encryptedPrivate),
        ProtonPlainContactCard(ContactCardType.Signed, card.signed),
        ProtonPlainContactCard(ContactCardType.ClearText, card.clear)))
    mergeProofDigest(comparable.flatMap { listOf(it.type.value.toString(), it.vCard) })
} catch (_: IllegalArgumentException) { null }
catch (_: com.patmanak.contako.data.proton.ProtonMalformedContactResponse) { null }

/** Occurrence order distinguishes identical addresses with different label sets. IDs may rebind on PUT. */
internal fun mergeGroupDigest(contact: CanonicalContact, groups: (ContactValue) -> Set<String>?): String? {
    val items = mutableListOf<String>()
    for (email in contact.valuesOf(ContactValueKind.EMAIL)) {
        val groupIds = groups(email)?.sorted() ?: return null
        items.add(email.value.trim().lowercase(Locale.ROOT))
        items.add(groupIds.size.toString())
        items.addAll(groupIds)
    }
    return mergeProofDigest(items)
}

internal fun verifiedMergeGroupDigest(remote: CanonicalContact): String? = mergeGroupDigest(remote) { email ->
    if (email.metadata[PROTON_EMAIL_ID_KEY].isNullOrBlank() || PROTON_GROUP_IDS_KEY !in email.metadata) null
    else email.metadata.getValue(PROTON_GROUP_IDS_KEY).split(',').filter(String::isNotEmpty).toSet()
}

private fun mergeProofDigest(values: List<String>): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (value in values) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
        digest.update(bytes)
    }
    return digest.digest().joinToString("") { byte -> "%02x".format(Locale.ROOT, byte) }
}
