package com.patmanak.contako.data.proton

import com.patmanak.contako.data.gateway.AccountScope
import com.patmanak.contako.data.gateway.AuthenticationState
import com.patmanak.contako.data.gateway.GatewayFailureCategory
import com.patmanak.contako.data.gateway.GatewayOutcome
import com.patmanak.contako.data.gateway.OperationSecret
import com.patmanak.contako.domain.auth.AuthenticationFailure
import com.patmanak.contako.domain.auth.AuthenticationSecret
import com.patmanak.contako.domain.auth.AuthenticationStep
import java.lang.reflect.Proxy
import java.nio.file.Files
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import me.proton.core.account.domain.entity.Account
import me.proton.core.account.domain.entity.AccountState
import me.proton.core.account.domain.entity.SessionState
import me.proton.core.account.domain.repository.AccountRepository
import me.proton.core.auth.domain.entity.SecondFactor
import me.proton.core.auth.domain.entity.SecondFactorMethod
import me.proton.core.auth.domain.entity.Fido2Info
import me.proton.core.auth.domain.entity.ScopeInfo
import me.proton.core.auth.domain.entity.SessionInfo
import me.proton.core.auth.domain.repository.AuthRepository
import me.proton.core.domain.entity.UserId
import me.proton.core.network.domain.ApiBackend
import me.proton.core.network.domain.ApiException
import me.proton.core.network.domain.ApiManager
import me.proton.core.network.domain.ApiResult
import me.proton.core.network.domain.handlers.TokenErrorHandler
import me.proton.core.network.domain.session.Session
import me.proton.core.network.domain.session.SessionId
import me.proton.core.user.domain.UserManager
import org.junit.Assert.*
import org.junit.Test

/** Uses the production session coordinator, retaining ownership across session-store destruction. */
class ProtonAccountOwnerIsolationTest {
    @Test fun cancelledInitialTotpLoginReleasesOnlyItsEmptyReservation() = runTest {
        val storage = MemoryOwnerStorage()
        val accounts = FakeAccounts()
        val coordinator = ProtonCoreSessionCoordinator(accounts.proxy, owner = DurableAccountOwner(storage) { false })
        val core = LoginCore(login("owner-a", "session-a", secondFactor(SecondFactorMethod.Totp)))
        val authentication = ProtonCoreAuthenticationAdapter(SCOPE, core, coordinator)
        assertTrue((authentication.signIn(SCOPE, secret(), secret()) as GatewayOutcome.Success).value is AuthenticationState.SecondFactorRequired)
        assertEquals(GateCStoredSessionState.SECOND_FACTOR_REQUIRED, coordinator.state())
        assertEquals(UserId("owner-a"), coordinator.currentUserId())
        authentication.cancel(SCOPE)
        assertNull(storage.value)
        assertEquals(listOf("session-a"), core.revoked)
        core.next = login("owner-b", "session-b")
        assertEquals(GatewayOutcome.Success(AuthenticationState.Ready), authentication.signIn(SCOPE, secret(), secret()))
        assertEquals("owner-b", storage.value)
    }

    @Test fun unsupportedInitialSecurityKeyLoginDoesNotClaimAnEmptyPartition() = runTest {
        val storage = MemoryOwnerStorage()
        val coordinator = ProtonCoreSessionCoordinator(FakeAccounts().proxy, owner = DurableAccountOwner(storage) { false })
        val core = LoginCore(login("owner-a", "session-a", secondFactor(SecondFactorMethod.Authenticator)))
        val authentication = ProtonCoreAuthenticationAdapter(SCOPE, core, coordinator)
        assertEquals(GatewayOutcome.Success(AuthenticationState.SecurityKeyOnlyUnsupported),
            authentication.signIn(SCOPE, secret(), secret()))
        assertNull(storage.value)
        core.next = login("owner-b", "session-b")
        assertEquals(GatewayOutcome.Success(AuthenticationState.Ready), authentication.signIn(SCOPE, secret(), secret()))
    }

    @Test fun pendingInitialLoginRestorationReleasesDurableReservationAfterRestart() = runTest {
        val directory = Files.createTempDirectory("contako-login-reservation").toFile()
        val file = java.io.File(directory, "owner")
        try {
            val accounts = FakeAccounts()
            val first = ProtonCoreSessionCoordinator(accounts.proxy, owner = DurableAccountOwner(FileAccountOwnerStorage(file)) { false })
            first.persistLogin(login("owner-a", "session-a", secondFactor(SecondFactorMethod.Totp)))
            val restored = ProtonCoreSessionCoordinator(accounts.proxy, owner = DurableAccountOwner(FileAccountOwnerStorage(file)) { false })
            val core = LoginCore(login("owner-b", "session-b"))
            assertEquals(GatewayOutcome.Success(com.patmanak.contako.data.gateway.SessionState.AUTHENTICATION_REQUIRED),
                ProtonCoreSessionAdapter(SCOPE, core, restored).restore(SCOPE))
            assertFalse(file.exists())
            assertEquals(GatewayOutcome.Success(AuthenticationState.Ready),
                ProtonCoreAuthenticationAdapter(SCOPE, core, restored).signIn(SCOPE, secret(), secret()))
        } finally {
            file.delete()
            java.io.File(directory, "owner.pending").delete()
            directory.delete()
        }
    }

    @Test fun crashBeforeCorePersistenceCanReleaseAnOrphanReservationButNeverEstablishedOwnership() = runTest {
        val storage = MemoryOwnerStorage()
        DurableAccountOwner(storage) { false }.reserveForLogin(UserId("owner-a"))
        val restarted = ProtonCoreSessionCoordinator(FakeAccounts().proxy, owner = DurableAccountOwner(storage) { false })
        assertTrue(restarted.beginLoginAttempt())
        restarted.persistLogin(login("owner-b", "session-b"))
        restarted.endLoginAttempt()
        restarted.activate(UserId("owner-b"))
        restarted.clearLocal(UserId("owner-b"))
        assertEquals("owner-b", storage.value)
        assertTrue(restarted.beginLoginAttempt())
        try { restarted.persistLogin(login("owner-c", "session-c")); fail("An established empty owner still survives revocation") }
        catch (_: LocalAccountOwnerMismatch) { }
        finally { restarted.endLoginAttempt() }
    }

    @Test fun abortedReauthenticationKeepsEstablishedOwnerAndPendingData() = runTest {
        val storage = MemoryOwnerStorage()
        var hasData = false
        val coordinator = ProtonCoreSessionCoordinator(FakeAccounts().proxy, owner = DurableAccountOwner(storage) { hasData })
        coordinator.persistLogin(login("owner-a", "old-session"))
        coordinator.activate(UserId("owner-a"))
        hasData = true
        coordinator.clearLocal(UserId("owner-a"))
        val core = LoginCore(login("owner-a", "session-a", secondFactor(SecondFactorMethod.Totp)))
        val authentication = ProtonCoreAuthenticationAdapter(SCOPE, core, coordinator)
        authentication.signIn(SCOPE, secret(), secret())
        authentication.cancel(SCOPE)
        assertEquals("owner-a", storage.value)
        assertTrue(hasData)
        core.next = login("owner-b", "session-b")
        assertEquals(GatewayOutcome.Failure(GatewayFailureCategory.ACCOUNT_ALREADY_CONNECTED),
            authentication.signIn(SCOPE, secret(), secret()))
        assertEquals("owner-a", storage.value)
    }

    @Test fun reservationWithUnexpectedLocalDataCannotBeReleasedOrReassigned() = runTest {
        val storage = MemoryOwnerStorage()
        var hasData = false
        val owner = DurableAccountOwner(storage) { hasData }
        owner.reserveForLogin(UserId("owner-a"))
        hasData = true
        owner.releaseAbandonedReservation()
        try { owner.reserveForLogin(UserId("owner-b")); fail("Data forbids releasing a reservation") }
        catch (_: LocalAccountOwnerMismatch) { }
        owner.requireOwner(UserId("owner-a"))
    }

    @Test fun legacyIncompleteTotpSessionWithoutOwnerCanBeAbandonedBeforeFirstActivation() = runTest {
        val accounts = FakeAccounts()
        ProtonCoreSessionCoordinator(accounts.proxy).persistLogin(login("owner-a", "legacy-session", secondFactor(SecondFactorMethod.Totp)))
        val storage = MemoryOwnerStorage()
        val restored = ProtonCoreSessionCoordinator(accounts.proxy, owner = DurableAccountOwner(storage) { false })
        val core = LoginCore(login("owner-b", "session-b"))
        assertEquals(GatewayOutcome.Success(com.patmanak.contako.data.gateway.SessionState.AUTHENTICATION_REQUIRED),
            ProtonCoreSessionAdapter(SCOPE, core, restored).restore(SCOPE))
        assertNull(storage.value)
        assertEquals(GatewayOutcome.Success(AuthenticationState.Ready),
            ProtonCoreAuthenticationAdapter(SCOPE, core, restored).signIn(SCOPE, secret(), secret()))
    }

    @Test fun legacyIncompleteSessionCannotClaimAnUnownedNonemptyPartition() = runTest {
        val accounts = FakeAccounts()
        ProtonCoreSessionCoordinator(accounts.proxy).persistLogin(login("unproven-owner", "legacy-session", secondFactor(SecondFactorMethod.Totp)))
        val storage = MemoryOwnerStorage()
        val restored = ProtonCoreSessionCoordinator(accounts.proxy, owner = DurableAccountOwner(storage) { true })
        try { restored.state(); fail("An incomplete legacy session does not prove ownership of retained data") }
        catch (_: LocalAccountOwnerMismatch) { }
        assertNull(storage.value)
        assertEquals(1, accounts.accounts.value.size)
    }

    @Test fun ownerSurvivesMetadataStoreReconstructionAndCorruptionFailsClosed() = runTest {
        val directory = Files.createTempDirectory("contako-owner-fixture").toFile()
        val file = java.io.File(directory, "owner")
        try {
            DurableAccountOwner(FileAccountOwnerStorage(file)) { false }.requireOwner(UserId("owner-a"))
            val restored = DurableAccountOwner(FileAccountOwnerStorage(file)) { false }
            restored.requireOwner(UserId("owner-a"))
            try { restored.requireOwner(UserId("owner-b")); fail("Persisted owner must survive restart") }
            catch (_: LocalAccountOwnerMismatch) { }
            file.writeText("")
            try { restored.requireOwner(UserId("owner-b")); fail("Corrupt metadata must not permit rebinding") }
            catch (_: IllegalArgumentException) { }
        } finally {
            file.delete()
            java.io.File(directory, "owner.pending").delete()
            directory.delete()
        }
    }

    @Test fun rejectedRefreshCompletesConcurrentCallersAndRetainsOwnershipOfPendingIntent() = runTest {
        val metadata = MemoryOwnerStorage()
        val repository = FakeAccounts()
        val durableIntent = mutableListOf<String>()
        fun coordinator() = ProtonCoreSessionCoordinator(repository.proxy, owner =
            DurableAccountOwner(metadata) { durableIntent.isNotEmpty() })
        val first = coordinator()
        first.persistLogin(login("owner-a", "session-a"))
        first.activate(UserId("owner-a"))
        durableIntent += listOf("CREATE", "UPDATE", "DELETE")
        val original = requireNotNull(first.getSession(SessionId("session-a")))
        val sent = CompletableDeferred<Unit>()
        val rejected = CompletableDeferred<Unit>()
        var requests = 0
        val auth = object : AuthRepository by unusedProxy<AuthRepository>() {
            override suspend fun refreshSession(session: Session): ApiResult<Session> {
                requests++
                sent.complete(Unit)
                rejected.await()
                val error = ApiResult.Error.Http(httpCode = 401, message = "unauthorized")
                val handler = TokenErrorHandler<Unit>(session.sessionId, first, first)
                return handler.invoke(unusedProxy<ApiBackend<Unit>>(), error, ApiManager.Call(0L) { session })
            }
        }
        first.bindAuthRepository(auth)
        var keyCleanups = 0
        first.bindForcedLogoutCleanup { keyCleanups++ }
        withTimeout(5_000) {
            coroutineScope {
                val explicit = async { ProtonCoreSessionAdapter(SCOPE, LoginCore(login("owner-a", "unused")), first).refresh(SCOPE) }
                sent.await()
                val otherCaller = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { first.refreshSession(original) }
                assertFalse(otherCaller.isCompleted)
                rejected.complete(Unit)
                assertEquals(GatewayOutcome.Failure(GatewayFailureCategory.AUTHENTICATION_REQUIRED), explicit.await())
                assertFalse(otherCaller.await())
            }
        }
        assertEquals(1, requests)
        assertEquals(1, keyCleanups)
        assertEquals(GateCStoredSessionState.ABSENT, first.state())

        val restarted = coordinator()
        try {
            restarted.persistLogin(login("owner-b", "session-b"))
            fail("A foreign owner MUST NOT acquire the local partition")
        } catch (_: LocalAccountOwnerMismatch) { }
        assertNull(restarted.currentUserId())
        assertEquals(GateCStoredSessionState.ABSENT, restarted.state())
        assertEquals(listOf("CREATE", "UPDATE", "DELETE"), durableIntent)
        assertEquals("owner-a", metadata.value)

        restarted.persistLogin(login("owner-a", "session-a-new"))
        restarted.activate(UserId("owner-a"))
        assertEquals(UserId("owner-a"), restarted.currentUserId())
        assertEquals(GateCStoredSessionState.READY, restarted.state())
        assertEquals(listOf("CREATE", "UPDATE", "DELETE"), durableIntent)
    }

    @Test fun legacyDataWithoutRetainedIdentityCannotBeClaimedByFreshLogin() = runTest {
        val storage = MemoryOwnerStorage()
        val coordinator = ProtonCoreSessionCoordinator(FakeAccounts().proxy, owner = DurableAccountOwner(storage) { true })
        try {
            coordinator.persistLogin(login("new-owner", "new-session"))
            fail("Unowned legacy data MUST remain quarantined")
        } catch (_: LocalAccountOwnerMismatch) { }
        assertNull(storage.value)
        assertNull(coordinator.currentUserId())
    }

    @Test fun rejectedRefreshWithFailedOrCancelledSessionReadFinishesWaitersAndAllowsTheNextRefresh() = runTest {
        for (failure in listOf(IllegalStateException("read failure"), CancellationException("read cancelled"))) {
            val accounts = FakeAccounts()
            val seed = ProtonCoreSessionCoordinator(accounts.proxy)
            seed.persistLogin(login("owner", "session"))
            val original = requireNotNull(seed.getSession(SessionId("session")))
            val coordinator = ProtonCoreSessionCoordinator(accounts.proxy)
            val release = CompletableDeferred<Unit>()
            var calls = 0
            coordinator.bindAuthRepository(object : AuthRepository by unusedProxy<AuthRepository>() {
                override suspend fun refreshSession(session: Session): ApiResult<Session> {
                    if (++calls > 1) return ApiResult.Success(session)
                    release.await()
                    return ApiResult.Error.Http(401, "fixture")
                }
            })
            withTimeout(5_000) {
                val first = async(start = CoroutineStart.UNDISPATCHED) { coordinator.refreshSession(original) }
                val second = async(start = CoroutineStart.UNDISPATCHED) { coordinator.refreshSession(original) }
                accounts.sessionReadFailure = failure
                release.complete(Unit)
                assertFalse(first.await())
                assertFalse(second.await())
                accounts.sessionReadFailure = null
                assertTrue(coordinator.refreshSession(original))
            }
            assertEquals(2, calls)
            assertEquals(UserId("owner"), coordinator.currentUserId())
        }
    }

    @Test fun cancelledRefreshPropagatesToTheWaiterAndReleasesTheFlightForRetry() = runTest {
        val accounts = FakeAccounts()
        val coordinator = ProtonCoreSessionCoordinator(accounts.proxy)
        coordinator.persistLogin(login("owner", "session"))
        val original = requireNotNull(coordinator.getSession(SessionId("session")))
        var calls = 0
        coordinator.bindAuthRepository(object : AuthRepository by unusedProxy<AuthRepository>() {
            override suspend fun refreshSession(session: Session): ApiResult<Session> {
                if (++calls == 1) kotlinx.coroutines.awaitCancellation()
                return ApiResult.Success(session)
            }
        })
        withTimeout(5_000) {
            val first = async(start = CoroutineStart.UNDISPATCHED) { coordinator.refreshSession(original) }
            val second = async(start = CoroutineStart.UNDISPATCHED) { coordinator.refreshSession(original) }
            first.cancel()
            assertTrue(runCatching { second.await() }.exceptionOrNull() is CancellationException)
            first.join()
            assertTrue(coordinator.refreshSession(original))
        }
        assertEquals(2, calls)
    }

    @Test fun identicalSecondFactor401FromCoreRetriesOnlyWhileTheOriginalChallengeSurvives() = runTest {
        for (refreshAccepted in listOf(false, true)) {
            val coordinator = ProtonCoreSessionCoordinator(FakeAccounts().proxy)
            val login = LoginCore(login("owner", "session", secondFactor(SecondFactorMethod.Totp)))
            var refreshes = 0
            var cleanups = 0
            coordinator.bindForcedLogoutCleanup { cleanups++ }
            coordinator.bindAuthRepository(object : AuthRepository by unusedProxy<AuthRepository>() {
                override suspend fun refreshSession(session: Session): ApiResult<Session> {
                    refreshes++
                    return if (refreshAccepted) ApiResult.Success(session) else ApiResult.Error.Http(401, "fixture")
                }
            })
            val refusal = ApiResult.Error.Http(401, "fixture", ApiResult.Error.ProtonData(8002, "fixture"))
            var retryCalls = 0
            val backend = object : ApiBackend<Unit> by unusedProxy<ApiBackend<Unit>>() {
                override suspend fun <T> invoke(call: ApiManager.Call<Unit, T>): ApiResult<T> {
                    retryCalls++
                    return refusal
                }
            }
            val core = object : GateCCoreOperations by login {
                override suspend fun secondFactor(sessionId: SessionId, code: String): ScopeInfo {
                    val success = ScopeInfo(scopes = listOf("full"))
                    if (code == "accepted") return success
                    return TokenErrorHandler<Unit>(sessionId, coordinator, coordinator)
                        .invoke(backend, refusal, ApiManager.Call(0L) { success }).valueOrThrow
                }
            }
            val port = ProtonAuthenticationFlowAdapter(SCOPE, ProtonCoreAuthenticationAdapter(SCOPE, core, coordinator),
                ProtonCoreSessionAdapter(SCOPE, core, coordinator))
            fun input(text: String) = AuthenticationSecret.takeAndClear(text.toCharArray())
            assertEquals(AuthenticationStep.CodeRequired, port.signIn(input("fixture"), input("fixture")))
            val next = port.submitCode(input("refused"))
            assertEquals(1, refreshes)
            if (refreshAccepted) {
                assertEquals(AuthenticationFailure.REJECTED, (next as AuthenticationStep.Failure).category)
                assertEquals(1, retryCalls)
                assertEquals(0, cleanups)
                assertEquals(AuthenticationStep.Ready, port.submitCode(input("accepted")))
            } else {
                assertEquals(AuthenticationStep.SignIn, next)
                assertEquals(0, retryCalls)
                assertEquals(1, cleanups)
                assertEquals(GateCStoredSessionState.ABSENT, coordinator.state())
            }
        }
    }

    @Test fun lateSecondFactorResponseCannotInvalidateOrUnlockAReplacementChallenge() = runTest {
        for (failure in listOf(null, ApiResult.Error.Http(401, "fixture"),
            ApiResult.Error.Http(401, "fixture", ApiResult.Error.ProtonData(8002, "fixture")))) {
            val coordinator = ProtonCoreSessionCoordinator(FakeAccounts().proxy)
            val totp = secondFactor(SecondFactorMethod.Totp)
            val loginCore = LoginCore(login("same-owner", "old", totp))
            val release = CompletableDeferred<Unit>()
            val core = object : GateCCoreOperations by loginCore {
                override suspend fun secondFactor(sessionId: SessionId, code: String): ScopeInfo {
                    if (sessionId == SessionId("old")) {
                        release.await()
                        if (failure != null) throw ApiException(failure)
                    }
                    return ScopeInfo(scopes = listOf("full"))
                }
            }
            val auth = ProtonCoreAuthenticationAdapter(SCOPE, core, coordinator)
            auth.signIn(SCOPE, secret(), secret())
            val old = async(start = CoroutineStart.UNDISPATCHED) { auth.submitSecondFactor(SCOPE, secret()) }
            coordinator.clearLocal(UserId("same-owner"))
            loginCore.next = login("same-owner", "replacement", totp)
            auth.signIn(SCOPE, secret(), secret())
            release.complete(Unit)
            assertEquals(GatewayOutcome.Failure(GatewayFailureCategory.AUTHENTICATION_REQUIRED), old.await())
            assertEquals(GateCSessionRef(UserId("same-owner"), SessionId("replacement")), coordinator.secondFactorSession())
            assertEquals(GatewayOutcome.Success(AuthenticationState.Ready), auth.submitSecondFactor(SCOPE, secret()))
        }
    }

    @Test fun secondFactorReadFailureAfterRejectionDoesNotClaimTheSessionExpired() = runTest {
        val accounts = FakeAccounts()
        val coordinator = ProtonCoreSessionCoordinator(accounts.proxy)
        val loginCore = LoginCore(login("owner", "session", secondFactor(SecondFactorMethod.Totp)))
        val core = object : GateCCoreOperations by loginCore {
            override suspend fun secondFactor(sessionId: SessionId, code: String): ScopeInfo {
                accounts.sessionReadFailure = IllegalStateException("fixture")
                throw ApiException(ApiResult.Error.Http(401, "fixture", ApiResult.Error.ProtonData(8002, "fixture")))
            }
        }
        val authentication = ProtonCoreAuthenticationAdapter(SCOPE, core, coordinator)
        authentication.signIn(SCOPE, secret(), secret())
        val code = secret()
        assertEquals(GatewayOutcome.Failure(GatewayFailureCategory.UNKNOWN), authentication.submitSecondFactor(SCOPE, code))
        assertTrue(code.isClosed)
        accounts.sessionReadFailure = null
        assertEquals(GateCSessionRef(UserId("owner"), SessionId("session")), coordinator.secondFactorSession())
    }

    @Test fun legacyRetainedSessionEstablishesOwnerAndExplicitEmptyCleanupCanReleaseIt() = runTest {
        val repository = FakeAccounts()
        ProtonCoreSessionCoordinator(repository.proxy).apply {
            persistLogin(login("legacy-owner", "legacy-session"))
            activate(UserId("legacy-owner"))
        }
        val storage = MemoryOwnerStorage()
        var data = true
        val owner = DurableAccountOwner(storage) { data }
        val coordinator = ProtonCoreSessionCoordinator(repository.proxy, owner = owner)
        assertEquals(GateCStoredSessionState.READY, coordinator.state())
        assertEquals("legacy-owner", storage.value)
        try { owner.releaseAfterLocalDataCleared(); fail("Must retain nonempty partition") } catch (_: IllegalStateException) { }
        assertEquals("legacy-owner", storage.value)
        coordinator.clearLocal(UserId("legacy-owner"))
        data = false
        owner.releaseAfterLocalDataCleared()
        coordinator.persistLogin(login("next-owner", "next-session"))
        coordinator.activate(UserId("next-owner"))
        assertEquals("next-owner", storage.value)
    }

    @Test fun revokedActivationCannotResurrectReadySessionAndRevisionIsObservable() = runTest {
        val repository = FakeAccounts()
        val coordinator = ProtonCoreSessionCoordinator(repository.proxy,
            owner = DurableAccountOwner(MemoryOwnerStorage()) { false })
        coordinator.persistLogin(login("owner", "session"))
        val before = coordinator.sessionRevision.value
        coordinator.clearLocal(UserId("owner"))
        assertTrue(coordinator.sessionRevision.value > before)
        try { coordinator.activate(UserId("owner")); fail("Late activation must fail") } catch (_: IllegalStateException) { }
        assertNull(coordinator.currentUserId())
    }

    @Test fun deferredForcedCleanupCannotRaceReauthenticationOrEraseTheReplacementSession() = runTest {
        val accounts = FakeAccounts()
        val coordinator = ProtonCoreSessionCoordinator(accounts.proxy,
            owner = DurableAccountOwner(MemoryOwnerStorage()) { true })
        // Seed a retained legacy session so ownership can be established from the actual session.
        ProtonCoreSessionCoordinator(accounts.proxy).persistLogin(login("owner", "old-session"))
        coordinator.activate(UserId("owner"))
        val old = requireNotNull(coordinator.getSession(SessionId("old-session")))
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var cleanups = 0
        coordinator.bindForcedLogoutCleanup { cleanups++; entered.complete(Unit); resume.await() }
        val cleanup = launch { coordinator.onSessionForceLogout(old, 401) }
        entered.await()
        assertEquals(GateCStoredSessionState.ABSENT, coordinator.state())
        // Explicit reauthentication may clear Core while the older callback is still suspended.
        coordinator.clearLocal(UserId("owner"))
        assertFalse(coordinator.beginLoginAttempt())
        try { coordinator.persistLogin(login("owner", "too-early")); fail("Key cleanup must finish before login persistence") }
        catch (_: IllegalStateException) { }
        resume.complete(Unit)
        cleanup.join()
        assertTrue(coordinator.beginLoginAttempt())
        coordinator.persistLogin(login("owner", "replacement-session"))
        coordinator.endLoginAttempt()
        coordinator.activate(UserId("owner"))
        coordinator.onSessionForceLogout(old, 401)
        assertEquals(1, cleanups)
        assertNotNull(coordinator.getSession(SessionId("replacement-session")))
        assertEquals(GateCStoredSessionState.READY, coordinator.state())
    }

    @Test fun cleanupOfAnOlderUserDoesNotInvalidateAnotherUsersSessionTokens() = runTest {
        val accounts = FakeAccounts()
        val coordinator = ProtonCoreSessionCoordinator(accounts.proxy)
        coordinator.persistLogin(login("owner-b", "session-b"))
        coordinator.activate(UserId("owner-b"))
        coordinator.clearLocal(UserId("owner-a"))
        assertNotNull(coordinator.getSession(SessionId("session-b")))
        assertEquals(GateCStoredSessionState.READY, coordinator.state())
    }

    @Test fun delayedForcedLogoutForAnOldAccessTokenDoesNotRevokeAFreshToken() = runTest {
        val accounts = FakeAccounts()
        val coordinator = ProtonCoreSessionCoordinator(accounts.proxy)
        coordinator.persistLogin(login("owner", "session"))
        coordinator.activate(UserId("owner"))
        val old = requireNotNull(coordinator.getSession(SessionId("session"))) as Session.Authenticated
        coordinator.onSessionTokenRefreshed(old.copy(accessToken = "synthetic-new-access", refreshToken = "synthetic-new-refresh"))
        coordinator.onSessionForceLogout(old, 401)
        assertEquals("synthetic-new-access", coordinator.getSession(SessionId("session"))?.accessToken)
        assertEquals(GateCStoredSessionState.READY, coordinator.state())
    }

    private class MemoryOwnerStorage : AccountOwnerStorage {
        var value: String? = null
        override suspend fun read() = value
        override suspend fun write(record: String) { value = record }
        override suspend fun clear() { value = null }
    }

    private class FakeAccounts {
        val accounts = MutableStateFlow<List<Account>>(emptyList())
        val sessions = MutableStateFlow<List<Session>>(emptyList())
        var sessionReadFailure: RuntimeException? = null
        val proxy = Proxy.newProxyInstance(AccountRepository::class.java.classLoader,
            arrayOf(AccountRepository::class.java)) { _, method, args ->
            when {
                method.name == "getAccounts" -> accounts
                method.name == "getSessions" -> sessions
                method.name.startsWith("createOrUpdateAccountSession") -> {
                    accounts.value = listOf(args!![0] as Account)
                    sessions.value = listOf(args[1] as Session)
                    Unit
                }
                method.name.startsWith("getSessionOrNull") -> {
                    sessionReadFailure?.let { throw it }
                    sessions.value.singleOrNull { it.sessionId == args!![0] }
                }
                method.name.startsWith("updateSessionState") -> {
                    accounts.value = accounts.value.map { it.copy(sessionState = args!![1] as SessionState) }; Unit
                }
                method.name.startsWith("updateAccountState") -> {
                    accounts.value = accounts.value.map { it.copy(state = args!![1] as AccountState) }; Unit
                }
                method.name.startsWith("deleteAccount") -> {
                    accounts.value = accounts.value.filterNot { it.userId == args!![0] }
                    sessions.value = sessions.value.filterNot { (it as? Session.Authenticated)?.userId == args!![0] }; Unit
                }
                method.name.startsWith("updateSessionToken") -> {
                    sessions.value = sessions.value.map { session ->
                        if (session.sessionId != args!![0]) session else when (session) {
                            is Session.Authenticated -> session.copy(accessToken = args[1] as String, refreshToken = args[2] as String)
                            is Session.Unauthenticated -> session.copy(accessToken = args[1] as String, refreshToken = args[2] as String)
                        }
                    }; Unit
                }
                method.name.startsWith("updateSessionScopes") -> Unit
                else -> error("Unexpected repository operation: ${method.name}")
            }
        } as AccountRepository
    }

    private class LoginCore(var next: SessionInfo) : GateCCoreOperations {
        val revoked = mutableListOf<String>()
        override suspend fun login(username: String, password: ByteArray) = next
        override suspend fun secondFactor(sessionId: SessionId, code: String) = ScopeInfo(scopes = listOf("full"))
        override suspend fun unlock(userId: UserId, password: ByteArray) = UserManager.UnlockResult.Success
        override suspend fun restoreProtectedUnlock(userId: UserId) = UserManager.UnlockResult.Success
        override suspend fun lockAndClear(userId: UserId) = Unit
        override suspend fun revoke(sessionId: SessionId): Boolean { revoked += sessionId.id; return true }
    }

    private fun secret() = OperationSecret.takeAndClear("synthetic".toCharArray())
    private inline fun <reified T> unusedProxy(): T = Proxy.newProxyInstance(
        T::class.java.classLoader, arrayOf(T::class.java),
    ) { _, method, _ -> error("Unexpected SDK callback: ${method.name}") } as T
    private fun secondFactor(method: SecondFactorMethod) = SecondFactor.Enabled(setOf(method), Fido2Info(null, emptyList()))
    private val SCOPE = AccountScope("primary")
    private fun login(owner: String, session: String, secondFactor: SecondFactor = SecondFactor.Disabled) = SessionInfo(
        username = "synthetic-user", accessToken = "synthetic-access", tokenType = "Bearer",
        scopes = listOf("full"), sessionId = SessionId(session), userId = UserId(owner),
        refreshToken = "synthetic-refresh", eventId = "synthetic-event", serverProof = null,
        localId = 1, passwordMode = 1, secondFactor = secondFactor, temporaryPassword = false,
    )
}
