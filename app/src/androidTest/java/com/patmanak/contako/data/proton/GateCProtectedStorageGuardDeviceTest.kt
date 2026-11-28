package com.patmanak.contako.data.proton

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.proton.core.crypto.android.context.AndroidCryptoContext
import me.proton.core.crypto.android.keystore.AndroidKeyStoreCrypto
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Local-only proof against the maintained Android Keystore primitive; no Proton API is built. */
@RunWith(AndroidJUnit4::class)
class GateCProtectedStorageGuardDeviceTest {
    @Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
    @Test fun cachedUnavailableResultCanBeRetriedWithoutReplacingTheKey() {
        val alias = "contako-qa-storage-retry-" + java.util.UUID.randomUUID()
        val crypto = AndroidKeyStoreCrypto(
            alias,
            { java.security.KeyStore.getInstance("AndroidKeyStore") },
            { javax.crypto.KeyGenerator.getInstance("AES", "AndroidKeyStore") },
            { javax.crypto.Cipher.getInstance("AES/GCM/NoPadding") },
        )
        try {
            GateCProtectedStorageGuard.requireAvailable(crypto)
            val encrypted = crypto.encrypt("synthetic storage retry")
            crypto.setSecretKeySync(null) // Reproduce Core's remembered failed lookup on this fixture only.
            org.junit.Assert.assertThrows(GateCProtectedStorageUnavailable::class.java) {
                GateCProtectedStorageGuard.requireAvailable(crypto)
            }
            GateCProtectedStorageGuard.requireAvailable(crypto)
            org.junit.Assert.assertEquals("synthetic storage retry", crypto.decrypt(encrypted))
        } finally {
            java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
        }
    }

    @Test
    fun maintainedKeystoreAdmissionPrecedesGateCDatabaseOpen() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.deleteDatabase(DATABASE_NAME)
        assertFalse(context.getDatabasePath(DATABASE_NAME).exists())

        val crypto = AndroidCryptoContext().keyStoreCrypto
        val proof = GateCProtectedStorageGuard.requireAvailable(crypto)
        assertFalse(context.getDatabasePath(DATABASE_NAME).exists())

        val database = ProtonGateCDatabase.build(context, proof, DATABASE_NAME)
        try {
            database.openHelper.writableDatabase
            assertTrue(database.isOpen)
        } finally {
            database.close()
            context.deleteDatabase(DATABASE_NAME)
        }
        assertFalse(context.getDatabasePath(DATABASE_NAME).exists())
    }

    private companion object {
        const val DATABASE_NAME = "gate-c-protected-storage-guard-test.db"
    }
}
