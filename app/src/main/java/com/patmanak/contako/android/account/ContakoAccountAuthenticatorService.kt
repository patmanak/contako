package com.patmanak.contako.android.account

import android.accounts.AbstractAccountAuthenticator
import android.accounts.Account
import android.accounts.AccountAuthenticatorResponse
import android.accounts.AccountManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Framework authenticator only; Proton credentials and tokens never cross this boundary. */
internal class ContakoAccountAuthenticator(private val context: Context) :
    AbstractAccountAuthenticator(context) {

    override fun editProperties(
        response: AccountAuthenticatorResponse?,
        accountType: String?,
    ): Bundle = unsupported()

    override fun addAccount(
        response: AccountAuthenticatorResponse?,
        accountType: String?,
        authTokenType: String?,
        requiredFeatures: Array<out String>?,
        options: Bundle?,
    ): Bundle = unsupported()

    override fun confirmCredentials(
        response: AccountAuthenticatorResponse?,
        account: Account?,
        options: Bundle?,
    ): Bundle = unsupported()

    override fun getAuthToken(
        response: AccountAuthenticatorResponse?,
        account: Account?,
        authTokenType: String?,
        options: Bundle?,
    ): Bundle = unsupported()

    override fun getAuthTokenLabel(authTokenType: String?): String? = null

    override fun updateCredentials(
        response: AccountAuthenticatorResponse?,
        account: Account?,
        authTokenType: String?,
        options: Bundle?,
    ): Bundle = unsupported()

    override fun hasFeatures(
        response: AccountAuthenticatorResponse?,
        account: Account?,
        features: Array<out String>?,
    ): Bundle = Bundle().apply {
        putBoolean(AccountManager.KEY_BOOLEAN_RESULT, false)
    }

    override fun getAccountRemovalAllowed(
        response: AccountAuthenticatorResponse?,
        account: Account?,
    ): Bundle? {
        val runtime = context.applicationContext as? ContakoAccountRemovalRuntime
        if (response == null || account?.type != ContakoAndroidAccountContract.ACCOUNT_TYPE || runtime == null) {
            return removalDecision(false)
        }
        // A null return transfers completion to AccountAuthenticatorResponse. The application's
        // cleanup remains serialized and checkpointed even if the service is unbound.
        runtime.requestAccountRemoval(account) { allowed -> response.onResult(removalDecision(allowed)) }
        return null
    }

    private fun removalDecision(allowed: Boolean) = Bundle().apply {
        putBoolean(AccountManager.KEY_BOOLEAN_RESULT, allowed)
    }

    private fun unsupported(): Bundle = Bundle().apply {
        putInt(AccountManager.KEY_ERROR_CODE, AccountManager.ERROR_CODE_UNSUPPORTED_OPERATION)
    }
}

internal fun CoroutineScope.completeAccountRemoval(remove: suspend () -> Boolean, onResult: (Boolean) -> Unit) {
    var allowed = false
    launch(Dispatchers.IO) {
        try {
            allowed = remove()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // An incomplete or unverifiable cleanup cannot authorize Android account removal.
        }
    }.invokeOnCompletion { cause -> onResult(cause == null && allowed) }
}

class ContakoAccountAuthenticatorService : Service() {
    private lateinit var authenticator: ContakoAccountAuthenticator

    override fun onCreate() {
        super.onCreate()
        authenticator = ContakoAccountAuthenticator(applicationContext)
    }

    override fun onBind(intent: Intent?): IBinder? =
        authenticator.iBinder.takeIf {
            intent?.action == ContakoAndroidAccountContract.AUTHENTICATOR_ACTION
        }
}
