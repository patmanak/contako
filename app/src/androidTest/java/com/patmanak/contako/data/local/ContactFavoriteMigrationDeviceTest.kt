package com.patmanak.contako.data.local

import android.content.Context
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.patmanak.contako.data.gateway.AccountScope
import com.patmanak.contako.data.gateway.ContactMutation
import com.patmanak.contako.data.gateway.GatewayOutcome
import com.patmanak.contako.data.proton.ProtonContactVCardCodec
import com.patmanak.contako.data.proton.unfoldBoundedVCard
import com.patmanak.contako.data.sync.MutationPreparation
import com.patmanak.contako.data.sync.RoomBackedMutationPreparationGateway
import com.patmanak.contako.data.sync.RoomBackedMutationUploadGateway
import com.patmanak.contako.domain.model.CanonicalContact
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
        val value = "a".repeat(4096)
        val opaqueLines = (0 until 512).map { "X-MIGRATION-$it:$value" }
        val publicCard = (listOf("BEGIN:VCARD", "VERSION:4.0", "X-CONTAKO-FAVORITE:1", "FN:Fixture") +
            opaqueLines + "END:VCARD").joinToString("\r\n")
        val rawProperties = mapOf("proton-card-3-1" to reordered,
            "pending-value-source/proton-card-3-1" to signedPrivate, "proton-card-2-0" to publicCard)
        val envelope = StringMapCodec.encode(rawProperties)
        val baseline = "BEGIN:VCARD\r\nVERSION:4.0\r\nX-LEGACY:Straße\r\nEND:VCARD"
        try {
            migrations.createDatabase(name, 29).use { old ->
                seedContact(old, "account-a", envelope, baseline)
                seedContact(old, "account-b", null)
                old.execSQL("INSERT INTO outbox_mutations(account_id,aggregate_type,aggregate_id,operation,revision," +
                    "created_at_epoch_millis,updated_at_epoch_millis,attempt_count,next_attempt_at_epoch_millis," +
                    "idempotency_key,state,requires_reconciliation,device_elapsed_realtime_millis,clock_jump_detected) " +
                    "VALUES ('account-a','CONTACT','same-id','UPSERT',7,1,2,3,4,'fixture-key','PENDING',1,5,0)")
            }
            migrations.runMigrationsAndValidate(name, 30, true, ContakoDatabase.MIGRATION_29_30).close()
            var db = ContakoDatabase.create(context, name)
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
                val original = repo.getContact("account-a", "same-id")!!
                assertTrue(rawProperties == original.preservationEnvelope?.rawProperties)
                val saved = repo.saveContact(original.copy(displayName = "Edited fixture", preservationEnvelope = null))
                assertTrue(saved is SaveResult.Saved)
                db.close()
                db = ContakoDatabase.create(context, name)
                val stored = db.contactPayloadDao().get(ownerKey("account-a", "same-id"))!!
                assertTrue("Encoded bytes changed", envelope == stored.rawPropertiesEncoding)
                assertEquals(baseline, stored.remoteBaseline)
                val account = AccountScope("account-a")
                val execution = RoomMutationExecutionStore(db)
                val now = System.currentTimeMillis()
                val command = execution.eligible(account.value, now, 1).single()
                assertEquals(8L, command.revision)
                assertEquals(command.revision, db.contactDao().getEntity(account.value, "same-id")?.pendingMutationRevision)
                val remote = FakeRemoteMutations().apply { seedVerifiedContact(original) }
                assertTrue(execution.claim(command, now))
                val prepared = RoomBackedMutationPreparationGateway(account, db, remote, remote).prepare(command)
                assertEquals(MutationPreparation.UploadAllowed, (prepared as GatewayOutcome.Success).value)
                assertTrue(RoomBackedMutationUploadGateway(account, db, remote, remote, remote, remote)
                    .upload(command) is GatewayOutcome.Success)
                val sent = (remote.contactMutations.single() as ContactMutation.Update).contact
                assertTrue(rawProperties == sent.preservationEnvelope?.rawProperties)
                assertEquals(baseline, sent.preservationEnvelope?.remoteBaseline)
                assertEquals("Edited fixture", sent.displayName)
                val encoded = ProtonContactVCardCodec().encode(sent)
                assertTrue(opaqueLines == unfoldBoundedVCard(encoded.signed).lines.filter { it.startsWith("X-MIGRATION-") })
                assertTrue("X-LEGACY:Straße" in unfoldBoundedVCard(encoded.encryptedPrivate).lines)
                assertEquals(b.contact, db.contactDao().getEntity("account-b", "same-id"))
                assertNull(db.outboxDao().get("account-b", "CONTACT", "same-id"))
            } finally { db.close() }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun upgradeFrom102RechecksOnlyUnboundPendingWorkWithDeliveryEvidence() {
        val name = "legacy-shared-create-proof.db"
        data class Case(val account: String, val cause: String?, val operation: String = "UPSERT",
            val bound: Boolean = false, val stale: Boolean = false, val state: String = "PENDING", val attempted: Long? = null)
        val cases = listOf(
            Case("uncertain-create", "TIMEOUT"), Case("uncertain-delete", "RECONCILIATION_INCOMPLETE", "DELETE"),
            Case("cancelled-attempt", "CANCELLED", attempted = 112),
            Case("edited-uncertain", null, attempted = 105), Case("attempt-after-edit", null, attempted = 120),
            Case("ordinary", null), Case("throttled", "RATE_LIMITED"),
            Case("confirmed", "AMBIGUOUS_CREATE_ANYWAY_CONFIRMED"), Case("bound", "UNKNOWN", bound = true),
            Case("stale", "UNKNOWN", stale = true), Case("blocked", "UNKNOWN", state = "ACTION_REQUIRED"),
        )
        fun rows(db: SupportSQLiteDatabase): Map<String, Map<String, String?>> =
            db.query("SELECT * FROM outbox_mutations ORDER BY account_id").use { cursor ->
                buildMap {
                    while (cursor.moveToNext()) {
                        put(cursor.getString(cursor.getColumnIndexOrThrow("account_id")),
                            cursor.columnNames.associateWith { cursor.getString(cursor.getColumnIndexOrThrow(it)) })
                    }
                }
            }
        context.deleteDatabase(name)
        try {
            val before = migrations.createDatabase(name, 29).use { old ->
                for (case in cases) {
                    seedContact(old, case.account, null)
                    old.execSQL("""UPDATE contacts SET remote_contact_id=?, remote_version=NULL,
                        pending_mutation_revision=?, is_deleted=? WHERE account_id=? AND id='same-id'""",
                        arrayOf(if (case.bound) "known-id" else null, if (case.stale) 6 else 7,
                            if (case.operation == "DELETE") 1 else 0, case.account))
                    old.execSQL("""INSERT INTO outbox_mutations(account_id,aggregate_type,aggregate_id,operation,
                        revision,created_at_epoch_millis,updated_at_epoch_millis,attempt_count,next_attempt_at_epoch_millis,
                        last_attempt_at_epoch_millis,error_category,idempotency_key,state,requires_reconciliation,
                        device_elapsed_realtime_millis,clock_jump_detected)
                        VALUES (?,'CONTACT','same-id',?,7,100,110,?,17000,?,?,?,?,?,32,0)""",
                        arrayOf(case.account, case.operation, if (case.cause == null) 0 else 2, case.attempted, case.cause,
                            "revision-7-" + case.account, case.state, if (case.account == "confirmed") 1 else 0))
                }
                rows(old)
            }
            val expected = before.mapValues { (account, row) ->
                if (account in setOf("uncertain-create", "uncertain-delete", "cancelled-attempt", "edited-uncertain"))
                    row + ("requires_reconciliation" to "1")
                else row
            }
            migrations.runMigrationsAndValidate(name, 30, true, ContakoDatabase.MIGRATION_29_30).use { upgraded ->
                assertEquals(expected, rows(upgraded))
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun legacyBaselinePreservesSplitUtf8EmbeddedNulEmptyAndNull() = runBlocking {
        val name = "payload-baseline-bytes.db"
        val db = ContakoDatabase.create(context, name)
        try {
            val contact = CanonicalContact("byte-owner", "fixture", displayName = "Synthetic")
            val owner = ownerKey(contact.accountId, contact.id)
            db.contactDao().upsert(contact.toEntity())
            val dao = db.contactPayloadDao()
            assertNull(dao.get(owner))
            val splitUtf8 = "a".repeat(128 * 1024 - 1) + "🌱\u0000é" + "b".repeat(128 * 1024)
            for (baseline in listOf(splitUtf8, "", null)) {
                val payload = ContactPayloadEntity(owner, "", baseline)
                dao.upsert(payload)
                assertTrue(payload == dao.get(owner))
            }
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    private fun seedContact(db: SupportSQLiteDatabase, account: String, envelope: String?, baseline: String? = null) {
        val owner = ownerKey(account, "same-id")
        db.execSQL("INSERT INTO contacts(account_id,id,owner_key,first_name,last_name,display_name,sort_name," +
            "revision,updated_at_epoch_millis,remote_contact_id,remote_version,action_required_reasons,pending_mutation_revision,is_deleted) " +
            "VALUES (?,'same-id',?,'','','Fixture','Fixture',7,1,'remote','version-7','',?,0)",
            arrayOf(account, owner, if (envelope == null) null else 7L))
        listOf("private" to "proton-card-3-1#line=2", "public" to "proton-card-2-0#line=2",
            "grouped" to "proton-card-3-1#line=3", "parameter" to "proton-card-3-1#line=4").forEachIndexed { position, (id, line) ->
            db.execSQL("INSERT INTO contact_values(account_id, contact_id, owner_key, id, kind, value, label, " +
                "position, is_primary, components_encoding, metadata_encoding, preservation_key) " +
                "VALUES (?,'same-id',?,?,'UNKNOWN_VCARD_PROPERTY','1','X-CONTAKO-FAVORITE',?,0,'','',?)",
                arrayOf(account, owner, id, position, "$line#value=0"))
        }
        if (envelope != null)
            db.execSQL("INSERT INTO contact_payloads(owner_key,raw_properties_encoding,remote_baseline) VALUES (?,?,?)",
                arrayOf(owner, envelope, baseline))
    }
}
