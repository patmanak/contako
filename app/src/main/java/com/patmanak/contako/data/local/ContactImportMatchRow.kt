package com.patmanak.contako.data.local

internal data class ContactImportMatchRow(val displayName: String, val fullName: String, val kind: String?, val value: String?) {
    override fun toString() = "ContactImportMatchRow(REDACTED)"
}
