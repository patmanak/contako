package com.patmanak.contako.data.android.mapping

import com.patmanak.contako.domain.policy.PostalAddressPolicy

internal fun AndroidContactRow.postalComponents(): Map<String, String> {
    val parts = mapOf(
        PostalAddressPolicy.PO_BOX to components[AndroidComponent.PO_BOX].orEmpty(),
        PostalAddressPolicy.EXTENDED to components[AndroidComponent.EXTENDED_ADDRESS].orEmpty(),
        PostalAddressPolicy.STREET to components[AndroidComponent.STREET].orEmpty(),
        PostalAddressPolicy.LOCALITY to components[AndroidComponent.LOCALITY].orEmpty(),
        PostalAddressPolicy.REGION to components[AndroidComponent.REGION].orEmpty(),
        PostalAddressPolicy.POSTAL_CODE to components[AndroidComponent.POSTCODE].orEmpty(),
        PostalAddressPolicy.COUNTRY to components[AndroidComponent.COUNTRY].orEmpty(),
    )
    return if (parts.values.all(String::isBlank) && value.isNotBlank()) parts + (PostalAddressPolicy.STREET to value)
        else parts
}

/** A collision requires distinct edits of the same owned occurrence since its last Android readback. */
internal fun hasConcurrentAndroidFieldEdit(
    baseline: AndroidContactSnapshot,
    observed: AndroidContactSnapshot,
    desired: AndroidContactSnapshot,
): Boolean {
    val baseRows = baseline.rows.associateBy { it.identity.canonicalValueId }
    val nativeRows = observed.rows.associateBy { it.identity.canonicalValueId }
    val currentRows = desired.rows.associateBy { it.identity.canonicalValueId }
    for ((id, before) in baseRows) {
        val after = nativeRows[id]
        val current = currentRows[id]
        if (after == null || current == null) {
            val survivor = after ?: current ?: continue
            if (!sameEditableFields(before, survivor)) return true
            continue
        }
        if (editableFieldsCollide(before, after, current)) return true
    }
    return nativeRows.any { (id, after) ->
        id !in baseRows && currentRows[id]?.let { !sameEditableFields(after, it) } == true
    }
}

private fun sameEditableFields(a: AndroidContactRow, b: AndroidContactRow): Boolean =
    a.kind == b.kind && a.value == b.value && a.semanticType == b.semanticType &&
        a.customLabel == b.customLabel && a.binaryReference == b.binaryReference &&
        a.components.filterValues(String::isNotEmpty) == b.components.filterValues(String::isNotEmpty)

private fun <T> collide(before: T, after: T, current: T): Boolean =
    before != after && before != current && current != after

private fun editableFieldsCollide(base: AndroidContactRow, native: AndroidContactRow, current: AndroidContactRow): Boolean {
    if (base.kind != native.kind || base.kind != current.kind) return true
    if (collide(base.semanticType to base.customLabel, native.semanticType to native.customLabel,
            current.semanticType to current.customLabel)) return true
    return when (base.kind) {
        AndroidRowKind.POSTAL_ADDRESS -> {
            val previous = base.postalComponents()
            val observation = native.postalComponents()
            val desired = current.postalComponents()
            PostalAddressPolicy.componentKeys.any { collide(previous[it], observation[it], desired[it]) }
        }
        AndroidRowKind.ORGANIZATION, AndroidRowKind.STRUCTURED_NAME -> {
            (base.components.keys + native.components.keys + current.components.keys).any { key ->
                collide(base.components[key].orEmpty(), native.components[key].orEmpty(), current.components[key].orEmpty())
            }
        }
        AndroidRowKind.PHOTO -> collide(base.binaryReference, native.binaryReference, current.binaryReference)
        else -> collide(base.value, native.value, current.value)
    }
}
