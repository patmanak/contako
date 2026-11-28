package com.patmanak.contako.data.proton

import android.content.Context
import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.proton.core.crypto.android.context.AndroidCryptoContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProtonSessionSchemaMigrationDeviceTest {
    @get:Rule val migrations = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), ProtonGateCDatabase::class.java)

    @Test fun productionBuilderPreservesReleasedAccountAndOpaqueSessionValues() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "synthetic-proton-session-migration.db"
        val opaqueBytes = byteArrayOf(3, 1, 4, 1, 5)
        context.deleteDatabase(name)
        try {
            migrations.createDatabase(name, 1).use { old ->
                old.execSQL("INSERT INTO AccountEntity(userId,state) VALUES('user','Ready')")
                old.execSQL("""
                    INSERT INTO SessionEntity(userId,sessionId,accessToken,refreshToken,scopes,product)
                    VALUES('user','session','opaque-a','opaque-b','[]','Mail')
                """)
                old.execSQL("UPDATE AccountEntity SET sessionId='session' WHERE userId='user'")
                old.execSQL("""
                    INSERT INTO SessionDetailsEntity(sessionId,requiredAccountType,secondFactorEnabled,twoPassModeEnabled,passphrase)
                    VALUES('session','Internal',0,0,?)
                """, arrayOf(opaqueBytes))
            }
            val proof = GateCProtectedStorageGuard.requireAvailable(AndroidCryptoContext().keyStoreCrypto)
            val database = ProtonGateCDatabase.build(context, proof, name)
            try {
                val db = database.openHelper.writableDatabase
                db.query("""
                    SELECT a.userId,s.accessToken,s.refreshToken,d.passphrase FROM AccountEntity a
                    JOIN SessionEntity s ON s.sessionId=a.sessionId AND s.userId=a.userId
                    JOIN SessionDetailsEntity d ON d.sessionId=s.sessionId
                """).use { row ->
                    assertTrue(row.moveToFirst())
                    assertEquals("user", row.getString(0))
                    assertEquals("opaque-a", row.getString(1))
                    assertEquals("opaque-b", row.getString(2))
                    assertArrayEquals(opaqueBytes, row.getBlob(3))
                    assertFalse(row.moveToNext())
                }
                db.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
            } finally {
                database.close()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }
}
