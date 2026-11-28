package com.patmanak.contako.data.local

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.patmanak.contako.data.transfer.ContactFileVCard
import com.patmanak.contako.domain.transfer.ContactImportResult
import com.patmanak.contako.domain.transfer.previewImport
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ContactFileImportDeviceTest {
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
