package com.patmanak.contako.domain.duplicates

import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.repository.ContactGroupAssignment
import com.patmanak.contako.domain.transfer.contactMatchKeys

internal data class DuplicateCandidateGroup(val contacts: List<CanonicalContact>) {
    override fun toString() = "DuplicateCandidateGroup(REDACTED)"
}

/** Contacts must share an actual match key. A common name makes one bucket, not n² pairs. */
internal fun duplicateCandidates(contacts: List<CanonicalContact>): List<DuplicateCandidateGroup> {
    val buckets = linkedMapOf<Pair<String, String>, MutableList<CanonicalContact>>()
    for (contact in contacts) {
        if (contact.isDeleted) continue
        for (key in contactMatchKeys(contact)) buckets.getOrPut(contact.accountId to key) { mutableListOf() }.add(contact)
    }
    return buckets.values.asSequence().filter { it.size > 1 }
        .distinctBy { bucket -> bucket.first().accountId to bucket.map { it.id } }
        .map { DuplicateCandidateGroup(it) }.toList()
}

/** Only Room can construct an actionable preview. Confirm rechecks both original records and their edges. */
@ConsistentCopyVisibility
data class DuplicateMergePreview internal constructor(
    val survivor: CanonicalContact,
    val other: CanonicalContact,
    val merged: CanonicalContact,
    val assignments: Set<ContactGroupAssignment>,
    val groupNames: Map<String, String>,
    internal val originalSurvivorAssignments: Set<ContactGroupAssignment>,
    internal val originalOtherAssignments: Set<ContactGroupAssignment>,
) {
    override fun toString() = "DuplicateMergePreview(REDACTED)"
}

enum class DuplicateMergeState { VERIFYING, RETIRING, REVIEW_REQUIRED }

data class PendingDuplicateMerge(
    val survivorId: String,
    val otherId: String,
    val state: DuplicateMergeState,
) {
    override fun toString() = "PendingDuplicateMerge(REDACTED)"
}
