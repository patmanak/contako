package com.patmanak.contako.data.local

import android.content.Context
import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class BlockedDeleteProbeMigrationDeviceTest {
    @get:Rule val migrations = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), ContakoDatabase::class.java)

    @Test fun legacyDeleteIsEligibleForAReadWithoutGrantingAnotherWriteAttempt() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val name = "blocked-delete-probe-migration.db"
        context.deleteDatabase(name)
        try {
            migrations.createDatabase(name, 30).use { old ->
                old.execSQL("""INSERT INTO outbox_mutations(account_id,aggregate_type,aggregate_id,operation,revision,
                    created_at_epoch_millis,updated_at_epoch_millis,attempt_count,next_attempt_at_epoch_millis,
                    remote_identity,idempotency_key,state,blocked_reason,requires_reconciliation,
                    device_elapsed_realtime_millis,clock_jump_detected)
                    VALUES ('account','CONTACT','fixture','DELETE',7,1,2,3,9000,'remote','synthetic','ACTION_REQUIRED',
                    'VALIDATION_REJECTED',1,5,0)""")
            }
            migrations.runMigrationsAndValidate(name, 31, true, ContakoDatabase.MIGRATION_30_31).use { migrated ->
                migrated.query("""SELECT last_delete_probe_at_epoch_millis, next_attempt_at_epoch_millis, attempt_count, revision,
                    state, requires_reconciliation, idempotency_key FROM outbox_mutations""").use {
                    assertTrue(it.moveToFirst())
                    assertTrue(it.isNull(0))
                    assertEquals(9000L, it.getLong(1))
                    assertEquals(3, it.getInt(2))
                    assertEquals(7L, it.getLong(3))
                    assertEquals("ACTION_REQUIRED", it.getString(4))
                    assertEquals(1, it.getInt(5))
                    assertEquals("synthetic", it.getString(6))
                }
            }
        } finally { context.deleteDatabase(name) }
    }
}
