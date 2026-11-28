package com.patmanak.contako.data.local

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.patmanak.contako.data.transfer.ContactFileVCard
import com.patmanak.contako.domain.transfer.ContactImportResult
import com.patmanak.contako.domain.transfer.previewImport
import com.patmanak.contako.domain.model.ContactValueKind
import com.patmanak.contako.ui.ContactTools
import com.patmanak.contako.ui.UnrestrictedContactMutationAdmission
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ContactFileImportDeviceTest {
    @Test fun scopedDocumentExportUsesFullCardsAndNeverStartsAnIncompleteSelection() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "contact-document-transfer.db"
        val db = ContakoDatabase.create(context, name)
        try {
            val owner = "document-owner"
            val repository = RoomContactRepository(db)
            var scheduled = 0
            val tools = ContactTools(owner, 0, UnrestrictedContactMutationAdmission, repository) { scheduled++ }
            val source = listOf("BEGIN:VCARD", "VERSION:4.0", "FN:Zoë", "X-SYNTHETIC:opaque", "END:VCARD",
                "BEGIN:VCARD", "VERSION:4.0", "FN:Other", "END:VCARD").joinToString("\r\n")
            val planned = tools.preview { source.byteInputStream() }
            assertEquals(0, scheduled)
            assertEquals(2, tools.import(planned).imported)
            assertEquals(1, scheduled)
            val id = planned.first().contact.id
            val stream = ByteArrayOutputStream()
            tools.export(listOf(id), context.cacheDir) { stream }
            val restored = ContactFileVCard.read(stream.toByteArray().inputStream(), owner).single()
            assertEquals("Zoë", restored.displayName)
            assertEquals("opaque", restored.valuesOf(ContactValueKind.UNKNOWN_VCARD_PROPERTY).single().value)
            var opened = false
            val failed = runCatching { tools.export(listOf(id, "no-longer-present"), context.cacheDir) {
                opened = true
                ByteArrayOutputStream()
            } }
            assertTrue(failed.isFailure)
            assertFalse(opened)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun confirmationRechecksConcurrentDuplicatesAndReplayKeepsOneIntentPerNewContact() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "contact-file-confirmation.db"
        var db = ContakoDatabase.create(context, name)
        val owner = "import-owner"
        try {
            var repository = RoomContactRepository(db)
            val file = "BEGIN:VCARD\r\nVERSION:4.0\r\nFN:Example\r\nEMAIL:fixture@example.invalid\r\nEND:VCARD\r\n"
            val drafts = ContactFileVCard.read((file + file).byteInputStream(), owner)
            val preview = previewImport(drafts, emptyList())
            assertEquals(listOf(false, true), preview.map { it.possibleDuplicate })
            assertEquals(0, repository.observePendingMutationCount(owner).first())
            assertTrue(repository.observeContacts(owner).first().isEmpty())
            repository.saveContact(drafts.first().copy(id = "concurrent"))
            assertEquals(ContactImportResult(1, 1), repository.importContacts(owner, preview))
            db.close()
            db = ContakoDatabase.create(context, name)
            repository = RoomContactRepository(db)
            assertEquals(ContactImportResult(0, 2), repository.importContacts(owner, preview))
            assertEquals(setOf("concurrent", drafts[1].id), repository.observeContacts(owner).first().map { it.id }.toSet())
            assertEquals(2, repository.observePendingMutationCount(owner).first())
            assertTrue(repository.observeContacts("another-owner").first().isEmpty())
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
