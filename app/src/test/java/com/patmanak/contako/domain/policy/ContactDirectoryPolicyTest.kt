package com.patmanak.contako.domain.policy

import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.model.ContactValue
import com.patmanak.contako.domain.model.ContactValueKind
import com.patmanak.contako.domain.model.PreservationEnvelope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class ContactDirectoryPolicyTest {
    private val now = 1_800_000_000_000L
    private val week = 7L * 24 * 60 * 60 * 1_000

    @Test fun defaultFilterIsInactiveAndEachCriterionActivatesIt() {
        assertFalse(DirectoryFilter().isActive)
        listOf(DirectoryFilter(withoutPhone = true), DirectoryFilter(withoutEmail = true),
            DirectoryFilter(localOnly = true), DirectoryFilter(favoritesOnly = true),
            DirectoryFilter(recentChanges = true), DirectoryFilter(hideAliasOnly = true)).forEach { assertTrue(it.isActive) }
        assertTrue(matches(contact(), DirectoryFilter()))
    }

    @Test fun favoritesCanBeCombinedWithOtherCriteria() {
        val filter = DirectoryFilter(favoritesOnly = true, withoutPhone = true)
        assertFalse(matches(contact(), filter))
        assertTrue(matches(contact().copy(isFavorite = true), filter))
        assertFalse(matches(contact(value(ContactValueKind.PHONE, "555")).copy(isFavorite = true), filter))
        assertFalse(matches(contact().copy(isFavorite = true, isDeleted = true), filter))
    }



    @Test fun withoutEmailAndPhoneExamineEveryOccurrenceIncludingInvalidNonblankValues() {
        for ((kind, filter) in listOf(ContactValueKind.EMAIL to DirectoryFilter(withoutEmail = true),
                ContactValueKind.PHONE to DirectoryFilter(withoutPhone = true))) {
            val blankPreferred = value(kind, " \t", primary = true)
            val secondary = value(kind, "invalid-but-present", order = 1)
            assertFalse(matches(contact(blankPreferred, secondary), filter))
            assertTrue(matches(contact(blankPreferred), filter))
            assertTrue(matches(contact(), filter))
        }
    }


    @Test fun localOnlyRequiresContentAndDoesNotInferRepresentationFromPendingOrUnknownFields() {
        val filter = DirectoryFilter(localOnly = true)
        val customDate = value(ContactValueKind.CUSTOM_DATE, "--10-25")
        assertTrue(matches(contact(customDate), filter))
        assertTrue(matches(contact(value(ContactValueKind.PHONETIC_NAME, "", components = mapOf("family" to "Phonetic"))), filter))
        assertFalse(matches(contact(value(ContactValueKind.CUSTOM_DATE, " \t"),
            value(ContactValueKind.PHONETIC_NAME, "", components = mapOf("family" to " "))), filter))
        assertFalse(matches(contact(value(ContactValueKind.EMAIL, "person@example.test")).copy(
            pendingMutationRevision = 2, actionRequiredReasons = setOf("NETWORK_ERROR")), filter))
        assertFalse(matches(contact(value(ContactValueKind.UNKNOWN_VCARD_PROPERTY, "opaque",
            metadata = mapOf("syncDisposition" to "LOCAL_ONLY"))).copy(
            preservationEnvelope = PreservationEnvelope(mapOf("opaque" to "private preserved data"))), filter))
        assertFalse(matches(contact(value(ContactValueKind.URL, "", label = "Profile")), filter))
        assertTrue(matches(contact(value(ContactValueKind.POSTAL_ADDRESS, "", label = "Cabin",
            components = mapOf("street" to "Example Street"))), filter))
    }

    @Test fun allCriteriaCanBeAppliedTogetherWithoutChangingCanonicalValues() {
        val values = listOf(value(ContactValueKind.ORGANIZATION, "Example"),
            value(ContactValueKind.CUSTOM_DATE, "--10-25", metadata = mapOf("fixture" to "preserve")))
        val original = CanonicalContact("synthetic-account", "synthetic-contact", values = values)
        val snapshot = original.copy(values = values.map { it.copy(components = it.components.toMap(), metadata = it.metadata.toMap()) })
        val filter = DirectoryFilter(withoutPhone = true, withoutEmail = true,
            localOnly = true, recentChanges = true)
        assertTrue(matches(original, filter, now))
        assertEquals(snapshot, original)
        assertSame(values, original.values)
        assertSame(values.last(), original.values.last())
        assertFalse(matches(original, filter, null))
    }

    @Test fun recentChangesIncludeBothSevenDayBoundariesAndExcludeFutureUnknownAndStaleDates() {
        val filter = DirectoryFilter(recentChanges = true)
        val imported = contact().copy(updatedAtEpochMillis = now)
        assertTrue(matches(imported, filter, now))
        assertTrue(matches(imported, filter, now - week))
        assertFalse(matches(imported, filter, now - week - 1))
        assertFalse(matches(imported, filter, now + 1))
        assertFalse(matches(imported, filter, null))
        assertFalse(ContactDirectoryPolicy.matches(imported, filter, now, now - 1))
        assertTrue(matches(imported, DirectoryFilter(), null))
    }

    @Test fun extremeClockValuesDoNotWrapTheInclusiveWindow() {
        val filter = DirectoryFilter(recentChanges = true)
        assertTrue(ContactDirectoryPolicy.matches(contact(), filter, Long.MIN_VALUE, Long.MIN_VALUE))
        assertFalse(ContactDirectoryPolicy.matches(contact(), filter, Long.MAX_VALUE, Long.MIN_VALUE))
        assertTrue(ContactDirectoryPolicy.matches(contact(), filter, Long.MIN_VALUE, Long.MIN_VALUE + week))
        assertFalse(ContactDirectoryPolicy.matches(contact(), filter, Long.MIN_VALUE, Long.MIN_VALUE + week + 1))
        assertTrue(ContactDirectoryPolicy.matches(contact(), filter, Long.MAX_VALUE - week, Long.MAX_VALUE))
        assertFalse(ContactDirectoryPolicy.matches(contact(), filter, Long.MIN_VALUE, Long.MAX_VALUE))
    }

    @Test fun tombstonesDoNotMatch() {
        val deleted = contact(value(ContactValueKind.ORGANIZATION, "Deleted Company")).copy(isDeleted = true)
        assertFalse(matches(deleted, DirectoryFilter()))
    }


    @Test fun companiesRemainSearchableWithCaseAndAccentEquivalence() {
        val original = contact(value(ContactValueKind.ORGANIZATION, "Société Démo"),
            value(ContactValueKind.ORGANIZATION, "Second Company", order = 1))
        assertTrue(ContactSearch.matches(original, "SOCIETE DEMO"))
        assertTrue(ContactSearch.matches(original, "second company"))
        assertFalse(ContactSearch.matches(original, "other company"))
        assertEquals("Société Démo", original.values.first().value)
    }

    @Test fun recentWindowUsesTheChosenPositiveDayCountWithoutOverflow() {
        val day = week / 7
        listOf(1, 7, 30, 365, Int.MAX_VALUE).forEach { days ->
            val filter = DirectoryFilter(recentChanges = true, recentDays = days)
            val duration = days.toLong() * day
            assertTrue(matches(contact(), filter, now - duration))
            assertFalse(matches(contact(), filter, now - duration - 1))
            assertTrue(ContactDirectoryPolicy.matches(contact(), filter, Long.MIN_VALUE, Long.MIN_VALUE + duration))
            assertFalse(ContactDirectoryPolicy.matches(contact(), filter, Long.MIN_VALUE, Long.MIN_VALUE + duration + 1))
        }
        assertFalse(DirectoryFilter(recentDays = 30).isActive)
        assertThrows(IllegalArgumentException::class.java) { DirectoryFilter(recentDays = 0) }
        assertThrows(IllegalArgumentException::class.java) { DirectoryFilter(recentDays = -1) }
        assertEquals("DirectoryFilter(redacted)", DirectoryFilter(recentChanges = true, recentDays = 30).toString())
    }

    private fun matches(contact: CanonicalContact, filter: DirectoryFilter, changedAt: Long? = null): Boolean =
        ContactDirectoryPolicy.matches(contact, filter, changedAt, now)

    private fun contact(vararg values: ContactValue) = CanonicalContact("synthetic-account", "synthetic-contact", values = values.toList())

    private fun value(kind: ContactValueKind, text: String, order: Int = 0, primary: Boolean = false,
        label: String? = null, components: Map<String, String> = emptyMap(), metadata: Map<String, String> = emptyMap()) =
        ContactValue("${kind.name}-$order", kind, text, label, order, primary, components, metadata)
}
