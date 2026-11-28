package com.patmanak.contako.data.proton

import com.patmanak.contako.data.gateway.GatewayFailureCategory
import me.proton.core.network.domain.ApiResult
import me.proton.core.network.domain.ResponseCodes

/** Interpret Core's structured error at the network boundary. Server text never leaves this call. */
internal fun ApiResult.Error.Http.toAuthenticationFailureCategory(): GatewayFailureCategory = when (proton?.code) {
    ResponseCodes.BANNED, ResponseCodes.ACCOUNT_DISABLED, ResponseCodes.ACCOUNT_DELETED ->
        GatewayFailureCategory.SIGN_IN_RESTRICTED
    ResponseCodes.HUMAN_VERIFICATION_REQUIRED -> GatewayFailureCategory.HUMAN_VERIFICATION_REQUIRED
    ResponseCodes.PASSWORD_WRONG -> GatewayFailureCategory.VALIDATION_REJECTED
    else -> when {
        httpCode in 400..499 && proton?.error?.let { accountRestriction.containsMatchIn(it.take(128)) } == true ->
            GatewayFailureCategory.SIGN_IN_RESTRICTED
        httpCode == 401 -> GatewayFailureCategory.AUTHENTICATION_REQUIRED
        httpCode == 403 -> GatewayFailureCategory.PERMISSION_OR_PLAN_DENIED
        httpCode == 409 -> GatewayFailureCategory.CONFLICT
        httpCode == 429 -> GatewayFailureCategory.RATE_LIMITED
        httpCode in 500..599 -> GatewayFailureCategory.REMOTE_SERVICE_FAILURE
        else -> GatewayFailureCategory.UNKNOWN
    }
}

// Some responses use a generic code and explicitly describe the account status in Error.
// Unknown text (including other languages) is never evidence that the password is wrong.
private val accountRestriction = Regex(
    """^(?:(?:(?:this|your|the) )?account (?:has been |is )?(?:disabled|suspended|banned)|to prevent (?:a )?potential breach, our system suspended your account)\b""",
    RegexOption.IGNORE_CASE,
)
