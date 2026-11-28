package com.patmanak.contako.data.local

import android.content.Context
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.patmanak.contako.domain.repository.SaveResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ContactFavoriteMigrationDeviceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    @get:Rule val migrations = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), ContakoDatabase::class.java)

    @Test fun oldPrivateFavoriteBecomesCanonicalWithoutChangingOtherAccountsFieldsOrPendingIntent() = runBlocking {
        val name = "contact-favorite-29-30.db"
        context.deleteDatabase(name)
        val signedPrivate = "BEGIN:VCARD\r\nVERSION:4.0\r\nX-CONTAKO-FAVORITE:1\r\n" +
            "item.X-CONTAKO-FAVORITE:1\r\nX-CONTAKO-FAVORITE;TYPE=home:1\r\nEND:VCARD"
        val reordered = signedPrivate.replace("X-CONTAKO-FAVORITE:1\r\nitem.X-CONTAKO-FAVORITE:1",
            "item.X-CONTAKO-FAVORITE:1\r\nX-CONTAKO-FAVORITE:1")
        // The stored map exceeds the platform cursor window, including independent private data.
        val envelope = StringMapCodec.encode(mapOf("proton-card-3-1" to reordered,
            "pending-value-source/proton-card-3-1" to signedPrivate,
            "proton-card-2-0" to "A".repeat(2 * 1024 * 1024)))
        try {
            migrations.createDatabase(name, 29).use { old ->
                seedContact(old, "account-a", envelope)
                seedContact(old, "account-b", null)
                old.execSQL("INSERT INTO outbox_mutations(account_id,aggregate_type,aggregate_id,operation,revision," +
                    "created_at_epoch_millis,updated_at_epoch_millis,attempt_count,next_attempt_at_epoch_millis," +
                    "idempotency_key,state,requires_reconciliation,device_elapsed_realtime_millis,clock_jump_detected) " +
                    "VALUES ('account-a','CONTACT','same-id','UPDATE',7,1,2,3,4,'fixture-key','PENDING',1,5,0)")
            }
            migrations.runMigrationsAndValidate(name, 30, true, ContakoDatabase.MIGRATION_29_30).close()
            val db = ContakoDatabase.create(context, name)
            try {
                val a = db.contactDao().get("account-a", "same-id")!!
                assertTrue(a.toDomain().isFavorite)
                assertEquals(7L, a.contact.revision)
                assertEquals(7L, a.contact.pendingMutationRevision)
                assertEquals(setOf("public", "grouped", "parameter"), a.values.map { it.id }.toSet())
                val pending = db.outboxDao().get("account-a", "CONTACT", "same-id")!!
                assertEquals(3, pending.attemptCount)
                assertTrue(pending.requiresReconciliation)
                assertEquals("fixture-key", pending.idempotencyKey)
                val b = db.contactDao().get("account-b", "same-id")!!
                assertFalse(b.toDomain().isFavorite)
                assertEquals(4, b.values.size)
                db.openHelper.readableDatabase.query("SELECT length(raw_properties_encoding) FROM contact_payloads").use {
                    assertTrue(it.moveToFirst())
                    assertEquals(envelope.length, it.getInt(0))
                }
                db.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                val repo = RoomContactRepository(db)
                val edit = repo.getContact("account-b", "same-id")!!.copy(isFavorite = true)
                val saved = repo.saveContact(edit)
                assertTrue("Save rejected: ${(saved as? SaveResult.Rejected)?.issues}", saved is SaveResult.Saved)
                assertTrue(repo.getContact("account-b", "same-id")!!.isFavorite)
                assertEquals(8L, db.outboxDao().get("account-b", "CONTACT", "same-id")!!.revision)
            } finally { db.close() }
        } finally { context.deleteDatabase(name) }
    }

    private fun seedContact(db: SupportSQLiteDatabase, account: String, envelope: String?) {
        val owner = ownerKey(account, "same-id")
        db.execSQL("INSERT INTO contacts(account_id,id,owner_key,first_name,last_name,display_name,sort_name," +
            "revision,updated_at_epoch_millis,remote_contact_id,action_required_reasons,pending_mutation_revision,is_deleted) " +
            "VALUES (?,'same-id',?,'','','Fixture','Fixture',7,1,'remote','',?,0)",
            arrayOf(account, owner, if (envelope == null) null else 7L))
        listOf("private" to "proton-card-3-1#line=2", "public" to "proton-card-2-0#line=2",
            "grouped" to "proton-card-3-1#line=3", "parameter" to "proton-card-3-1#line=4").forEachIndexed { position, (id, line) ->
            db.execSQL("INSERT INTO contact_values(account_id, contact_id, owner_key, id, kind, value, label, " +
                "position, is_primary, components_encoding, metadata_encoding, preservation_key) " +
                "VALUES (?,'same-id',?,?,'UNKNOWN_VCARD_PROPERTY','1','X-CONTAKO-FAVORITE',?,0,'','',?)",
                arrayOf(account, owner, id, position, "$line#value=0"))
        }
        if (envelope != null)
            db.execSQL("INSERT INTO contact_payloads(owner_key,raw_properties_encoding) VALUES (?,?)", arrayOf(owner, envelope))
    }
}
