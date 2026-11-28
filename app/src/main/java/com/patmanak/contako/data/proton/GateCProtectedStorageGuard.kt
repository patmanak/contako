package com.patmanak.contako.data.proton

import me.proton.core.crypto.android.keystore.AndroidKeyStoreCrypto
import me.proton.core.crypto.common.keystore.KeyStoreCrypto

/**
 * Fail-closed admission for Proton Core's account, session, and derived-passphrase store.
 *
 * Proton Core's Android implementation intentionally falls back to copying plaintext when no
 * Android Keystore key can be obtained. Contako does not permit that compatibility fallback. A
 * proof returned here is therefore required before the Gate C database can be opened.
 */
internal object GateCProtectedStorageGuard {
    private data object Issuer

    internal class Proof private constructor() {
        internal companion object {
            fun issue(issuer: Any): Proof {
                check(issuer === Issuer) { "PROTECTED_STORAGE_PROOF_ISSUER_REJECTED" }
                return Proof()
            }
        }
    }

    fun requireAvailable(keyStoreCrypto: KeyStoreCrypto): Proof {
        val available = try {
            keyStoreCrypto.isUsingKeyStore()
        } catch (_: Exception) {
            false
        }
        if (!available) {
            if (keyStoreCrypto is AndroidKeyStoreCrypto) forgetFailedLookup(keyStoreCrypto)
            throw GateCProtectedStorageUnavailable()
        }
        return Proof.issue(Issuer)
    }

    // Core 36.8 caches even a null result in its process-wide default instance. This internal
    // call only resets that in-memory lookup. It never deletes or replaces the Android key.
    @Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
    private fun forgetFailedLookup(crypto: AndroidKeyStoreCrypto) = crypto.clearKeySync()
}

/** Stable, sanitized failure: provider exceptions and device details never cross this boundary. */
internal class GateCProtectedStorageUnavailable : SecurityException("PROTECTED_STORAGE_UNAVAILABLE")

/** The foreground and Android services retry the same protected startup after the device is unlocked. */
internal class ProtectedRuntimeStartup(private val start: () -> Unit) {
    private var started = false

    @Synchronized fun startIfAvailable(): Boolean {
        if (started) return true
        try {
            start()
        } catch (_: GateCProtectedStorageUnavailable) {
            return false
        }
        started = true
        return true
    }
}
