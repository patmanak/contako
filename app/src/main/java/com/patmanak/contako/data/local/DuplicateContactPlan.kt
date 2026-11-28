package com.patmanak.contako.data.local

import com.patmanak.contako.data.proton.PROTON_EMAIL_ID_KEY
import com.patmanak.contako.data.proton.PROTON_GROUP_IDS_KEY
import com.patmanak.contako.data.proton.ProtonContactVCardCodec
import com.patmanak.contako.data.proton.ContactValueSourceLines
import com.patmanak.contako.data.proton.unfoldBoundedVCard
import com.patmanak.contako.data.proton.valueSourceCards
import com.patmanak.contako.domain.duplicates.DuplicateMergePreview
import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.model.ContactValue
import com.patmanak.contako.domain.model.ContactValueKind
import com.patmanak.contako.domain.model.PreservationEnvelope
import com.patmanak.contako.domain.repository.ContactGroupAssignment
import java.util.Locale

/** Stable across repeated previews, independent of remote IDs and of each source card's line numbers. */
internal fun buildDuplicateMergePreview(
    survivor: CanonicalContact,
    other: CanonicalContact,
    survivorEdges: Set<ContactGroupAssignment>,
    otherEdges: Set<ContactGroupAssignment>,
    groupNames: Map<String, String>,
): DuplicateMergePreview? = try {
    require(survivor.accountId == other.accountId && survivor.id != other.id)
    require(listOf(survivor, other).all {
        !it.isDeleted && it.pendingMutationRevision == null && it.conflictState == null && it.actionRequiredReasons.isEmpty()
    })
    require(survivor.remoteContactId == null || survivor.remoteContactId != other.remoteContactId)
    val plan = DuplicateFieldPlan(survivor, other, survivorEdges, otherEdges, groupNames)
    val (merged, assignments) = plan.build()
    // Catch unrepresentable combinations before asking the user to confirm.
    ProtonContactVCardCodec().encode(merged)
    DuplicateMergePreview(survivor, other, merged, assignments, groupNames, survivorEdges, otherEdges)
} catch (_: IllegalArgumentException) {
    null
} catch (_: com.patmanak.contako.data.proton.ProtonMalformedContactResponse) {
    null
}

private class DuplicateFieldPlan(
    val survivor: CanonicalContact,
    val other: CanonicalContact,
    val survivorEdges: Set<ContactGroupAssignment>,
    val otherEdges: Set<ContactGroupAssignment>,
    val groupNames: Map<String, String>,
) {
    private val values = survivor.values.toMutableList()
    private val usedIds = survivor.values.mapTo(hashSetOf(), ContactValue::id)
    private val usedOrders = survivor.values.groupBy(ContactValue::kind)
        .mapValues { (_, family) -> family.maxOf(ContactValue::order) }.toMutableMap()
    private val edges = survivorEdges.toMutableSet()
    private val survivorCards = survivor.preservationEnvelope?.valueSourceCards().orEmpty()
    private val otherCards = other.preservationEnvelope?.valueSourceCards().orEmpty()
    private val survivorLines = ContactValueSourceLines(survivor.preservationEnvelope)
    private val otherLines = ContactValueSourceLines(other.preservationEnvelope)
    private val rekey = mutableMapOf<String, String>()
    private val survivorGroups = survivorEdges.groupBy({ it.emailValueId }, { it.groupId })
    private val otherGroups = otherEdges.groupBy({ it.emailValueId }, { it.groupId })
    private var nextId = 0

    fun build(): Pair<CanonicalContact, Set<ContactGroupAssignment>> {
        val envelope = mergedEnvelope()
        val originalValues = survivor.values.filter { it.kind != ContactValueKind.UNKNOWN_VCARD_PROPERTY }
            .groupBy { comparableValue(survivorLines, it, survivorGroups[it.id].orEmpty().toSet()) }
            .mapValues { (_, occurrences) -> ArrayDeque(occurrences) }
        val emailsBySourceGroup = other.valuesOf(ContactValueKind.EMAIL).filter { it.preservationKey != null }
            .groupBy { otherLines.read(it).second.vcardGroup() }
        val survivorName = survivor.valuesOf(ContactValueKind.STRUCTURED_NAME).singleOrNull()
        require(survivor.valuesOf(ContactValueKind.STRUCTURED_NAME).size <= 1 &&
            other.valuesOf(ContactValueKind.STRUCTURED_NAME).size <= 1)
        for (source in other.values) {
            if (source.kind == ContactValueKind.CATEGORY) {
                // An imported unbound category has no authoritative group or occurrence. Leave both cards intact.
                val group = otherLines.read(source).second.vcardGroup()
                val email = emailsBySourceGroup[group]?.singleOrNull()
                require(group != null && email != null &&
                    otherGroups[email.id].orEmpty().any { groupNames[it] == source.value })
                continue
            }
            val groups = otherGroups[source.id].orEmpty().toSet()
            val same = originalValues[comparableValue(otherLines, source, groups)]?.removeFirstOrNull()
            if (same != null) continue
            if (source.kind == ContactValueKind.STRUCTURED_NAME && survivorName != null) {
                // Both structured names cannot occupy N. Never discard additional components or decorations.
                val extra = source.components.filter { (key, value) -> key !in setOf("given", "family") && value.isNotBlank() }
                require(extra.all { (key, value) -> survivorName.components[key].isNullOrBlank() || survivorName.components[key] == value })
                require(source.preservationKey == null || ';' !in otherLines.read(source).second.substringBefore(':'))
                val index = values.indexOfFirst { it.id == survivorName.id }
                values[index] = survivorName.copy(components = survivorName.components + extra)
                continue
            }
            if (source.kind in setOf(ContactValueKind.BIRTHDAY, ContactValueKind.ANNIVERSARY) &&
                values.any { it.kind == source.kind }) {
                // The codec can retain an extra imported date verbatim only with its line provenance.
                requireNotNull(source.preservationKey)
                append(source.copy(kind = ContactValueKind.UNKNOWN_VCARD_PROPERTY,
                    label = if (source.kind == ContactValueKind.BIRTHDAY) "BDAY" else "ANNIVERSARY",
                    metadata = source.metadata + ("duplicateStandardDate" to "true")), groups)
            } else append(source, groups)
        }
        val first = survivor.firstName.ifBlank { other.firstName }
        val last = survivor.lastName.ifBlank { other.lastName }
        val display = survivor.displayName.ifBlank { other.displayName }
        val structured = values.indexOfFirst { it.kind == ContactValueKind.STRUCTURED_NAME }
        if (structured >= 0) {
            val value = values[structured]
            val components = value.components + mapOf("given" to first, "family" to last)
            values[structured] = value.copy(components = components,
                value = listOf("family", "given", "additional", "prefix", "suffix").joinToString(";") { components[it].orEmpty() })
        }
        val mergedNames = setOf(display.trim(), listOf(first.trim(), last.trim()).filter { it.isNotEmpty() }.joinToString(" "))
        for (alias in setOf(other.displayName.trim(), other.fullName)) {
            if (alias.isNotEmpty() && alias !in mergedNames && values.none { it.kind == ContactValueKind.NICKNAME && it.value == alias })
                append(ContactValue("", ContactValueKind.NICKNAME, alias, order = 0), emptySet())
        }
        return survivor.copy(firstName = first, lastName = last, displayName = display,
            values = values, preservationEnvelope = envelope, isFavorite = survivor.isFavorite || other.isFavorite) to edges
    }

    private fun append(source: ContactValue, groups: Set<String>) {
        val key = source.preservationKey?.let {
            val old = it.substringBefore("#line=")
            require(old != it)
            requireNotNull(rekey[old]) + it.removePrefix(old)
        }
        val id = if (key != null) {
            val kind = if (source.metadata["duplicateStandardDate"] == "true") source.label?.let {
                if (it == "BDAY") ContactValueKind.BIRTHDAY else ContactValueKind.ANNIVERSARY
            } ?: source.kind else source.kind
            "${kind.name.lowercase(Locale.ROOT)}@$key"
        } else generateSequence { "merge-value-${nextId++}" }.first { it !in usedIds }
        require(usedIds.add(id))
        val order = Math.addExact(usedOrders[source.kind] ?: -1, 1)
        val primary = source.isPrimary && values.none { it.kind == source.kind && it.isPrimary }
        usedOrders[source.kind] = order
        values.add(source.copy(id = id, order = order, isPrimary = primary, preservationKey = key,
            metadata = source.metadata - PROTON_EMAIL_ID_KEY - PROTON_GROUP_IDS_KEY))
        groups.forEach { edges.add(ContactGroupAssignment(it, id)) }
    }

    private fun mergedEnvelope(): PreservationEnvelope? {
        val existing = survivor.preservationEnvelope
        val incoming = other.preservationEnvelope ?: return existing
        require(incoming.remoteBaseline.isNullOrBlank() || incoming.remoteBaseline == existing?.remoteBaseline)
        require(incoming.rawProperties.keys.all { it.startsWith("proton-card-") || it.startsWith("pending-value-source/proton-card-") })
        val cards = survivorCards.toMutableMap()
        val raw = existing?.rawProperties.orEmpty().filterKeys { !it.startsWith("pending-value-source/") }.toMutableMap()
        val incomingCurrent = incoming.rawProperties.filterKeys { it.startsWith("proton-card-") }
        require(incomingCurrent.keys.all { it in otherCards })
        val existingGroups = (cards.values + raw.values).flatMap { original ->
            unfoldBoundedVCard(original).lines.mapNotNull { it.vcardGroup() }
        }.toSet()
        val prefix = generateSequence(1) { it + 1 }.map { "MERGE$it-" }
            .first { candidate -> existingGroups.none { it.startsWith(candidate) } }
        val allSourceCards = (otherCards.values + incomingCurrent.values).distinct()
        val linkedUnknown = other.values.filter { it.kind == ContactValueKind.UNKNOWN_VCARD_PROPERTY }
            .mapNotNull { otherLines.read(it).second.vcardGroup() }.toSet()
        // Rebuilding decorated managed fields may allocate new ITEM numbers. Do not detach a
        // grouped extension from an email/phone when its link cannot be represented by the codec.
        val linkedManaged = other.values.filter { it.kind != ContactValueKind.UNKNOWN_VCARD_PROPERTY }
            .mapNotNull { if (it.preservationKey != null) otherLines.read(it).second.vcardGroup() else null }.toSet()
        require(linkedUnknown.intersect(linkedManaged).isEmpty())
        // Distinct source namespaces prevent e.g. ITEM1.CATEGORIES from following the other
        // card's ITEM1.EMAIL. Keep line indices stable and unknown-only groups together.
        val renamed = allSourceCards.associateWith { original ->
            unfoldBoundedVCard(original).lines.joinToString("\r\n") { line ->
                if (line.vcardGroup() == null) line else prefix + line
            }
        }
        var index = 0
        for ((old, source) in otherCards) {
            val prefix = old.substringBeforeLast('-') + "-"
            require(prefix in setOf("proton-card-0-", "proton-card-1-", "proton-card-2-", "proton-card-3-"))
            val new = generateSequence { prefix + index++ }.first { it !in cards && it !in raw }
            rekey[old] = new
            cards[new] = renamed.getValue(source)
            raw[new] = renamed.getValue(incomingCurrent[old] ?: source)
        }
        if (cards != raw.filterKeys { it.startsWith("proton-card-") })
            cards.forEach { (key, value) -> raw["pending-value-source/$key"] = value }
        return PreservationEnvelope(raw, existing?.remoteBaseline)
    }
}

private fun String.vcardGroup(): String? = substringBefore(':').substringBefore(';').substringBeforeLast('.', "")
    .takeIf { it.isNotBlank() }?.uppercase(Locale.ROOT)

private data class MergeOccurrence(
    val value: ContactValue, val decoration: String?, val groups: Set<String>,
) { override fun toString() = "MergeOccurrence(REDACTED)" }

private fun comparableValue(lines: ContactValueSourceLines, value: ContactValue, groups: Set<String>): MergeOccurrence {
    val line = if (value.preservationKey != null) lines.read(value).second else null
    return MergeOccurrence(value.copy(id = "", order = 0, isPrimary = false, preservationKey = null,
        metadata = value.metadata - PROTON_EMAIL_ID_KEY - PROTON_GROUP_IDS_KEY),
        line?.let { original -> if (original.vcardGroup() == null) original else original.substringAfter('.') }, groups)
}
